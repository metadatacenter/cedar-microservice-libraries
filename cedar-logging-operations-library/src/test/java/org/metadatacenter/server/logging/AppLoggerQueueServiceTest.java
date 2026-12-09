package org.metadatacenter.server.logging;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.metadatacenter.config.CacheServerPersistent;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.server.logging.model.AppLogMessage;
import org.metadatacenter.server.logging.model.AppLogParam;
import org.metadatacenter.server.logging.model.AppLogSubType;
import org.metadatacenter.server.logging.model.AppLogType;
import org.metadatacenter.server.queue.util.EmbeddedRedis;
import org.metadatacenter.server.queue.util.QueueService;
import org.metadatacenter.server.queue.util.QueueTestConfig;
import org.metadatacenter.util.json.JsonMapper;
import redis.clients.jedis.Jedis;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The application log queue against a real Redis.
 * <p>
 * This is the highest-volume queue in the system - normally three messages per HTTP request through
 * every server - so both halves of its behaviour matter: what it enqueues has to survive the round
 * trip intact, and a Redis that is not there has to cost the request nothing.
 */
@Timeout(30)
@Tag("integration")
class AppLoggerQueueServiceTest {

  private static class ExhaustibleAppLoggerQueueService extends AppLoggerQueueService {

    ExhaustibleAppLoggerQueueService(CacheServerPersistent cacheConfig) {
      super(cacheConfig);
    }

    List<Jedis> borrowEveryConnection() {
      List<Jedis> connections = new ArrayList<>();
      for (int i = 0; i < pool.getMaxTotal(); i++) {
        connections.add(pool.getResource());
      }
      return connections;
    }
  }

  private static EmbeddedRedis redis;
  private static CacheServerPersistent config;

  private ExhaustibleAppLoggerQueueService appLogQueue;

  @BeforeAll
  static void startRedis() {
    redis = EmbeddedRedis.start();
    config = QueueTestConfig.onPort(redis.port());
  }

  @AfterAll
  static void stopRedis() {
    redis.close();
  }

  @BeforeEach
  void setUp() {
    appLogQueue = new ExhaustibleAppLoggerQueueService(config);
    try (Jedis jedis = new Jedis("127.0.0.1", redis.port())) {
      jedis.flushAll();
    }
  }

  @AfterEach
  void tearDown() {
    appLogQueue.close();
  }

  private static AppLogMessage message(String globalRequestId) {
    return new AppLogMessage(SystemComponent.SERVER_RESOURCE, AppLogType.REQUEST_FILTER,
        AppLogSubType.END, globalRequestId, "local-" + globalRequestId);
  }

  @Test
  void anEnqueuedLogMessageComesBackIntact() throws Exception {
    appLogQueue.enqueueEvent(message("request-1"));

    appLogQueue.initializeBlockingQueue();
    List<String> popped = appLogQueue.waitForMessages();

    assertNotNull(popped);
    assertEquals(QueueTestConfig.queueName(QueueService.APP_LOG_QUEUE_ID), popped.get(0));

    AppLogMessage read = JsonMapper.STRICT_MAPPER.readValue(popped.get(1), AppLogMessage.class);
    assertEquals("request-1", read.getGlobalRequestId());
    assertEquals("local-request-1", read.getLocalRequestId());
    assertEquals(SystemComponent.SERVER_RESOURCE, read.getSystemComponent());
    assertEquals(AppLogType.REQUEST_FILTER, read.getType());
    assertEquals(AppLogSubType.END, read.getSubType());
    assertNotNull(read.getLogTime(), "the log time should survive the round trip");
  }

  @Test
  void logMessagesQueueInTheOrderTheyWereWritten() throws Exception {
    appLogQueue.enqueueEvent(message("first"));
    appLogQueue.enqueueEvent(message("second"));

    appLogQueue.initializeBlockingQueue();
    assertEquals("first", JsonMapper.STRICT_MAPPER
        .readValue(appLogQueue.waitForMessages().get(1), AppLogMessage.class).getGlobalRequestId());
    assertEquals("second", JsonMapper.STRICT_MAPPER
        .readValue(appLogQueue.waitForMessages().get(1), AppLogMessage.class).getGlobalRequestId());
  }

  @Test
  void nothingIsDroppedWhileRedisIsReachable() {
    appLogQueue.enqueueEvent(message("delivered"));

    assertEquals(0, appLogQueue.getDroppedEventCount());
    appLogQueue.initializeBlockingQueue();
    assertEquals(1, appLogQueue.messageCount());
  }

  /**
   * The filter that produces these messages runs on every request. If an unreachable Redis threw
   * from here it would turn a cache outage into a site outage.
   */
  @Test
  void anUnreachableRedisCostsTheRequestNothing() {
    AppLoggerQueueService offline =
        new AppLoggerQueueService(QueueTestConfig.onPort(1)); // privileged: nothing listens there
    try {
      assertDoesNotThrow(() -> offline.enqueueEvent(message("dropped")));
      assertDoesNotThrow(() -> offline.enqueueEvent(message("dropped-again")));

      assertEquals(2, offline.getDroppedEventCount(), "each dropped log message is counted");
    } finally {
      offline.close();
    }
  }

  /**
   * The filter has to take effect before the message reaches Redis, not after: the point of it is
   * that the excluded queries never occupy the queue the consumer drains at ~6 rows/s.
   */
  @Test
  void anExcludedCypherMessageNeverReachesTheQueue() {
    AppLoggerQueueService filtered =
        new AppLoggerQueueService(config, new CypherLogFilter("Neo4JProxyUser.findUserByApiKey"));
    try {
      AppLogMessage authLookup = new AppLogMessage(SystemComponent.SERVER_RESOURCE,
          AppLogType.CYPHER_QUERY, AppLogSubType.FULL, "request-1", "local-request-1");
      authLookup.param(AppLogParam.CLASS_NAME, "org.metadatacenter.server.neo4j.proxy.Neo4JProxyUser");
      authLookup.param(AppLogParam.METHOD_NAME, "findUserByApiKey");

      filtered.enqueueEvent(authLookup);

      filtered.initializeBlockingQueue();
      assertEquals(0, filtered.messageCount(), "the excluded message should not be queued");
      assertEquals(1, filtered.getSuppressedEventCount());
      assertEquals(0, filtered.getDroppedEventCount(), "suppressed is not dropped");
    } finally {
      filtered.close();
    }
  }

  @Test
  void aRequestMessageIsUnaffectedByTheCypherFilter() {
    AppLoggerQueueService filtered =
        new AppLoggerQueueService(config, new CypherLogFilter(CypherLogFilter.EXCLUDE_ALL));
    try {
      filtered.enqueueEvent(message("request-1"));

      filtered.initializeBlockingQueue();
      assertEquals(1, filtered.messageCount());
      assertEquals(0, filtered.getSuppressedEventCount());
    } finally {
      filtered.close();
    }
  }

  /** A batch is claimed and acknowledged in one round trip each, in queue order, and nothing is lost between them. */
  @Test
  void aBatchIsClaimedInOrderAndAcknowledgedTogether() throws Exception {
    for (int i = 1; i <= 5; i++) {
      appLogQueue.enqueueEvent(message("m-" + i));
    }
    appLogQueue.initializeBlockingQueue();

    List<String> claimed = appLogQueue.claimAvailableMessages(3);

    assertEquals(List.of("m-1", "m-2", "m-3"), globalIds(claimed));
    assertEquals(3, appLogQueue.inFlightCount());
    assertEquals(2, appLogQueue.messageCount());
    assertEquals(List.of("m-4", "m-5"), globalIds(appLogQueue.claimAvailableMessages(10)), "a short queue gives what it has");
    assertEquals(List.of(), appLogQueue.claimAvailableMessages(10));

    assertTrue(appLogQueue.acknowledgeAll(claimed));
    assertEquals(2, appLogQueue.inFlightCount(), "only the acknowledged messages leave the processing list");
    assertFalse(appLogQueue.acknowledgeAll(claimed), "a batch no longer in flight is not acknowledged twice");
  }

  private static List<String> globalIds(List<String> rawMessages) throws Exception {
    List<String> ids = new ArrayList<>();
    for (String raw : rawMessages) {
      ids.add(JsonMapper.STRICT_MAPPER.readValue(raw, AppLogMessage.class).getGlobalRequestId());
    }
    return ids;
  }

  /**
   * A slow Redis can occupy every connection without failing one. The next request must shed its
   * best-effort log message on a short deadline instead of inheriting commons-pool's infinite wait.
   */
  @Test
  void anExhaustedPoolCannotParkTheRequestThread() {
    List<Jedis> borrowed = appLogQueue.borrowEveryConnection();
    try {
      assertTimeoutPreemptively(Duration.ofSeconds(1),
          () -> appLogQueue.enqueueEvent(message("dropped-while-busy")));

      assertEquals(1, appLogQueue.getDroppedEventCount(),
          "the borrow timeout should be handled as a dropped best-effort log message");
    } finally {
      borrowed.forEach(Jedis::close);
    }
  }
}
