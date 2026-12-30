package org.metadatacenter.neo4j.harness;

import io.netty.channel.epoll.Epoll;
import io.netty.channel.kqueue.KQueue;
import io.netty.util.Version;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.neo4j.configuration.Config;
import org.neo4j.configuration.connectors.BoltConnectorInternalSettings;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Session;
import org.neo4j.harness.Neo4j;
import org.neo4j.kernel.internal.GraphDatabaseAPI;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Starts the harness the way every CEDAR suite starts it, through {@link CedarNeo4jBuilders}, on the Netty
 * cedar-parent manages, then writes and reads through the Neo4j driver over Bolt TCP. Netty 4.2 refuses the
 * in-JVM Bolt connector's local channel on a kqueue, epoll or NIO event loop, so the harness starts on 4.2 only
 * with that connector disabled. The suite runs on macOS, where Bolt serves on kqueue, and on Linux, where it
 * serves on epoll.
 */
@Tag("integration")
class Neo4jHarnessBoltTcpTest {

  private static final int NODES = 200;

  private static Neo4j neo4j;

  @BeforeAll
  static void start() {
    neo4j = CedarNeo4jBuilders.newInProcessBuilder().build();
  }

  @AfterAll
  static void stop() {
    if (neo4j != null) {
      neo4j.close();
    }
  }

  @Test
  void runsOnTheNetty42Line() {
    String transport = Version.identify().get("netty-transport").artifactVersion();
    assertTrue(transport.startsWith("4.2."), "Expected the Netty 4.2 line, found netty-transport " + transport);
    for (Version artifact : Version.identify().values()) {
      if (artifact.artifactId().startsWith("netty-transport")) {
        assertEquals(transport, artifact.artifactVersion(), artifact.artifactId() + " is not aligned");
      }
    }
  }

  @Test
  void servesBoltOnTheNativeTransportWithoutTheLocalConnector() {
    Config config = ((GraphDatabaseAPI) neo4j.defaultDatabaseService()).getDependencyResolver()
        .resolveDependency(Config.class);
    assertFalse(config.get(BoltConnectorInternalSettings.enable_local_connector));
    assertTrue(config.get(BoltConnectorInternalSettings.use_native_transport));

    String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
    if (os.contains("mac")) {
      assertTrue(KQueue.isAvailable(), () -> "kqueue is unavailable: " + KQueue.unavailabilityCause());
    } else if (os.contains("linux")) {
      assertTrue(Epoll.isAvailable(), () -> "epoll is unavailable: " + Epoll.unavailabilityCause());
    }
  }

  @Test
  void writesAndReadsOverBoltTcp() {
    assertEquals("bolt", neo4j.boltURI().getScheme());
    List<Integer> ids = IntStream.range(0, NODES).boxed().toList();
    try (Driver driver = GraphDatabase.driver(neo4j.boltURI(), AuthTokens.none())) {
      driver.verifyConnectivity();
      try (Session session = driver.session()) {
        session.executeWrite(tx -> tx.run("UNWIND $ids AS id CREATE (:BoltTcp {id: id})", Map.of("ids", ids))
            .consume());
      }
      try (Session session = driver.session()) {
        long count = session.executeRead(tx -> tx.run("MATCH (n:BoltTcp) RETURN count(n) AS c").single()
            .get("c").asLong());
        assertEquals(NODES, count);
        long sum = session.executeRead(tx -> tx.run("MATCH (n:BoltTcp) RETURN sum(n.id) AS s").single()
            .get("s").asLong());
        assertEquals((long) NODES * (NODES - 1) / 2, sum);
      }
    }
  }
}
