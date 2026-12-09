package org.metadatacenter.server.logging;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.metadatacenter.config.CacheServerPersistent;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.server.logging.AppLoggerQueueService.DeadLetterOutcome;
import org.metadatacenter.server.logging.model.AppLogMessage;
import org.metadatacenter.server.logging.model.AppLogSubType;
import org.metadatacenter.server.logging.model.AppLogType;
import org.metadatacenter.server.queue.util.EmbeddedRedis;
import org.metadatacenter.server.queue.util.QueueTestConfig;
import org.metadatacenter.util.json.JsonMapper;
import redis.clients.jedis.Jedis;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The application log queue stops at a ceiling instead of growing Redis without limit, and counts what it refuses. It
 * refuses the newest message, so the requests already queued keep every fragment, and it never passes the ceiling
 * however many services enqueue at once. Its dead-letter queue is capped the same way.
 */
@Timeout(60)
@Tag("integration")
class AppLogQueueCeilingTest {

  private static EmbeddedRedis redis;
  private static CacheServerPersistent config;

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
  void emptyRedis() {
    try (Jedis jedis = jedis()) {
      jedis.flushAll();
    }
  }

  @Test
  void aFullQueueShedsTheNewestMessageAndCountsIt() throws Exception {
    AppLoggerQueueService queue = queue(3, 10);
    try {
      for (String id : List.of("1", "2", "3", "4", "5")) {
        queue.enqueueEvent(message(id));
      }

      try (Jedis jedis = jedis()) {
        List<String> queued = jedis.lrange(queueName(queue), 0, -1);
        assertEquals(List.of("1", "2", "3"), queued.stream().map(AppLogQueueCeilingTest::globalId).toList(),
            "the oldest messages stay");
        assertEquals("2", jedis.get(queue.getShedCounterName()), "Redis counts every refusal");
      }
      assertEquals(2, queue.getShedEventCount());
      assertEquals(0, queue.getDroppedEventCount(), "a shed message is not a dropped one");
    } finally {
      queue.close();
    }
  }

  @Test
  void manyServicesEnqueueingAtOnceNeverPassTheCeiling() throws Exception {
    int services = 8;
    int messagesEach = 500;
    List<AppLoggerQueueService> queues = new java.util.ArrayList<>();
    for (int s = 0; s < services; s++) {
      queues.add(queue(1_000, 10));
    }
    ExecutorService pool = Executors.newFixedThreadPool(services);
    try {
      for (AppLoggerQueueService queue : queues) {
        pool.submit(() -> {
          for (int m = 0; m < messagesEach; m++) {
            queue.enqueueEvent(message("m-" + m));
          }
        });
      }
      pool.shutdown();
      assertTrue(pool.awaitTermination(50, TimeUnit.SECONDS));

      try (Jedis jedis = jedis()) {
        long depth = jedis.llen(queueName(queues.get(0)));
        long shed = Long.parseLong(jedis.get(queues.get(0).getShedCounterName()));
        assertEquals(1_000, depth, "the queue fills exactly to its ceiling");
        assertEquals(services * messagesEach - 1_000, shed, "and every message past it is counted");
        long dropped = queues.stream().mapToLong(AppLoggerQueueService::getDroppedEventCount).sum();
        assertEquals(0, dropped, "no enqueue found the connection pool full");
      }
    } finally {
      queues.forEach(AppLoggerQueueService::close);
    }
  }

  @Test
  void aFullDeadLetterQueueDropsTheMessageAndCountsIt() {
    AppLoggerQueueService queue = queue(10, 1);
    try {
      queue.enqueueEvent(message("parked"));
      queue.enqueueEvent(message("shed"));
      queue.initializeBlockingQueue();

      String first = queue.waitForMessages().get(1);
      assertEquals(DeadLetterOutcome.PARKED, queue.deadLetterWithinCeiling(first));
      String second = queue.waitForMessages().get(1);
      assertEquals(DeadLetterOutcome.SHED, queue.deadLetterWithinCeiling(second));
      assertEquals(DeadLetterOutcome.IN_FLIGHT, queue.deadLetterWithinCeiling(second),
          "a message no longer in flight is not moved again");

      try (Jedis jedis = jedis()) {
        assertEquals(List.of("parked"), jedis.lrange(queue.getDeadLetterQueueName(), 0, -1).stream()
            .map(AppLogQueueCeilingTest::globalId).toList());
        assertEquals(0, queue.inFlightCount(), "both messages left the processing list");
        assertEquals("1", jedis.get(queue.getDeadLetterShedCounterName()));
      }
    } finally {
      queue.close();
    }
  }

  @Test
  void theCeilingComesFromTheEnvironmentAndFallsBackToItsDefaults() {
    assertEquals(new AppLogQueueCeiling(AppLogQueueCeiling.DEFAULT_MAX_PENDING,
        AppLogQueueCeiling.DEFAULT_MAX_DEAD_LETTER), AppLogQueueCeiling.fromVariables(Map.<String, String>of()::get));
    assertEquals(new AppLogQueueCeiling(1_000, 20), AppLogQueueCeiling.fromVariables(Map.of(
        AppLogQueueCeiling.MAX_PENDING_VARIABLE, " 1000 ",
        AppLogQueueCeiling.MAX_DEAD_LETTER_VARIABLE, "20")::get));
    for (String malformed : List.of("0", "-5", "lots", "1e6")) {
      assertEquals(AppLogQueueCeiling.DEFAULT_MAX_PENDING, AppLogQueueCeiling.fromVariables(
          Map.of(AppLogQueueCeiling.MAX_PENDING_VARIABLE, malformed)::get).maxPending(), malformed);
    }
    assertThrows(IllegalArgumentException.class, () -> new AppLogQueueCeiling(0, 1));
  }

  private static AppLoggerQueueService queue(long maxPending, long maxDeadLetter) {
    return new AppLoggerQueueService(config, new CypherLogFilter(CypherLogFilter.EXCLUDE_NONE),
        new AppLogQueueCeiling(maxPending, maxDeadLetter));
  }

  private static String queueName(AppLoggerQueueService queue) {
    return queue.getShedCounterName().substring(0, queue.getShedCounterName().length() - "-shed".length());
  }

  private static Jedis jedis() {
    return new Jedis("127.0.0.1", redis.port());
  }

  private static AppLogMessage message(String globalRequestId) {
    return new AppLogMessage(SystemComponent.SERVER_RESOURCE, AppLogType.REQUEST_FILTER, AppLogSubType.END,
        globalRequestId, "local-" + globalRequestId);
  }

  private static String globalId(String json) {
    try {
      return JsonMapper.STRICT_MAPPER.readValue(json, AppLogMessage.class).getGlobalRequestId();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}
