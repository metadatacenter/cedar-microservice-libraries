package org.metadatacenter.neo4j.harness;

import org.neo4j.configuration.GraphDatabaseInternalSettings;
import org.neo4j.configuration.connectors.BoltConnectorInternalSettings;
import org.neo4j.harness.Neo4jBuilder;
import org.neo4j.harness.Neo4jBuilders;

/**
 * Starts every embedded Neo4j a CEDAR suite uses. Each module that needs an in-process database builds it here
 * rather than through {@link Neo4jBuilders} directly, so all of them share the settings below.
 * <p>
 * The builder serves Bolt over TCP only, on a port the operating system assigns. Neo4j also starts an in-JVM Bolt
 * connector by default, which registers a Netty {@code LocalServerChannel} on the server's event loop. Netty 4.2
 * binds each event loop to one transport through its I/O handler, and the kqueue, epoll and NIO handlers all
 * refuse a local channel with {@code IoHandle of type LocalServerChannel$LocalServerUnsafe not supported}, so the
 * harness cannot start on Netty 4.2 with that connector enabled. CEDAR suites reach the database only through
 * {@code boltURI()}, over TCP, and never through the local connector, so it is disabled.
 * <p>
 * The HTTP server is disabled because no suite uses it. Closing the harness shuts Bolt's event-loop group down
 * gracefully, and every loop then waits out a five-second quiet period after its connections have closed. A zero
 * period changes nothing a client can observe and brings a close from about six seconds to under one.
 */
public final class CedarNeo4jBuilders {

  private CedarNeo4jBuilders() {
  }

  /** An in-process builder with the HTTP server and the in-JVM Bolt connector disabled. */
  public static Neo4jBuilder newInProcessBuilder() {
    return Neo4jBuilders.newInProcessBuilder()
        .withDisabledServer()
        .withConfig(BoltConnectorInternalSettings.enable_local_connector, false)
        .withConfig(GraphDatabaseInternalSettings.netty_server_shutdown_quiet_period, 0);
  }
}
