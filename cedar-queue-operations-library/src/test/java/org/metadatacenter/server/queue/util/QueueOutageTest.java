package org.metadatacenter.server.queue.util;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.metadatacenter.config.CacheServerPersistent;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.server.resource.CloneInstancesQueueEvent;
import org.metadatacenter.server.search.SearchPermissionQueueEvent;
import org.metadatacenter.server.search.SearchPermissionQueueEventType;
import redis.clients.jedis.Jedis;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What happens to the producer side when Redis is not there.
 * <p>
 * Enqueueing is best-effort: it must never fail the request that produced the event, every drop
 * must be counted, and the service must come back on its own once Redis does - a queue outage is
 * supposed to suspend enqueueing, not disable it for the life of the process. These run against a
 * real server with outages injected through a loopback fault proxy that resets connections, because
 * a stub cannot reproduce a pool full of connections to a server that has gone away.
 */
@Timeout(60)
@Tag("integration")
class QueueOutageTest {

  /** Privileged, so nothing a test run starts can listen on it, and a connection is refused at once. */
  private static final int UNREACHABLE_PORT = 1;

  private static SearchPermissionQueueEvent event(String id) {
    return new SearchPermissionQueueEvent(id, SearchPermissionQueueEventType.RESOURCE_MOVED);
  }

  @Test
  void enqueueingToAnUnreachableQueueDoesNotFailTheCaller() {
    CacheServerPersistent config = QueueTestConfig.onPort(UNREACHABLE_PORT);
    PermissionQueueService queue = new PermissionQueueService(config);
    try {
      assertDoesNotThrow(() -> queue.enqueueEvent(event("dropped-1")),
          "a queue outage must not propagate into the request that produced the event");
      assertFalse(queue.enqueueEvent(event("dropped-2")),
          "the durable producer needs an explicit signal that Redis did not accept the event");
    } finally {
      queue.close();
    }
  }

  @Test
  void everyDropIsCounted() {
    CacheServerPersistent config = QueueTestConfig.onPort(UNREACHABLE_PORT);
    PermissionQueueService queue = new PermissionQueueService(config);
    try {
      queue.enqueueEvent(event("a"));
      queue.enqueueEvent(event("b"));
      queue.enqueueEvent(event("c"));

      assertEquals(3, queue.getDroppedEventCount());
    } finally {
      queue.close();
    }
  }

  @Test
  void aCloneRequestThatCannotBeEnqueuedIsCountedAsDropped() {
    CloneInstancesQueueService queue = new CloneInstancesQueueService(QueueTestConfig.onPort(UNREACHABLE_PORT));
    try {
      assertDoesNotThrow(() -> queue.enqueueEvent(new CloneInstancesQueueEvent(
          CedarTemplateId.build("https://repo.metadatacenter.org/templates/old"),
          CedarTemplateId.build("https://repo.metadatacenter.org/templates/new"), "Copies")));

      assertEquals(1, queue.getDroppedEventCount());
    } finally {
      queue.close();
    }
  }

  @Test
  void nothingIsDroppedWhileTheQueueIsReachable() {
    try (EmbeddedRedis redis = EmbeddedRedis.start()) {
      PermissionQueueService queue = new PermissionQueueService(QueueTestConfig.onPort(redis.port()));
      try {
        assertTrue(queue.enqueueEvent(event("delivered")));

        assertEquals(0, queue.getDroppedEventCount());
        queue.initializeBlockingQueue();
        assertEquals(1, queue.messageCount(), "the event should be on the queue");
      } finally {
        queue.close();
      }
    }
  }

  @Test
  void dropCountsAreKeptPerService() {
    CacheServerPersistent config = QueueTestConfig.onPort(UNREACHABLE_PORT);
    PermissionQueueService one = new PermissionQueueService(config);
    PermissionQueueService two = new PermissionQueueService(config);
    try {
      one.enqueueEvent(event("a"));
      one.enqueueEvent(event("b"));
      two.enqueueEvent(event("c"));

      assertEquals(2, one.getDroppedEventCount());
      assertEquals(1, two.getDroppedEventCount(), "one service's outage is not another's");
    } finally {
      one.close();
      two.close();
    }
  }

  /**
   * The outage ends. The service holds a pool whose connections all point at a server that went
   * away, so recovering means those connections are discarded rather than handed back out. Without
   * that, a single outage would disable enqueueing until the process restarted. The service reaches
   * Redis through a proxy that keeps its port throughout, so the outage cannot lose the address to
   * another process the way a stopped and restarted server could.
   */
  @Test
  void theServiceRecoversWhenTheQueueComesBack() throws Exception {
    try (EmbeddedRedis redis = EmbeddedRedis.start();
         LoopbackFaultProxy proxy = new LoopbackFaultProxy(redis.port())) {
      PermissionQueueService queue = new PermissionQueueService(QueueTestConfig.onPort(proxy.port()));
      try {
        queue.enqueueEvent(event("before-the-outage"));
        assertEquals(0, queue.getDroppedEventCount(), "nothing should drop while Redis is up");

        proxy.failConnections();
        queue.enqueueEvent(event("during-the-outage"));
        assertEquals(1, queue.getDroppedEventCount(), "the event sent during the outage is dropped");

        proxy.restoreConnections();
        queue.enqueueEvent(event("after-the-outage"));

        assertEquals(1, queue.getDroppedEventCount(),
            "once Redis is back, enqueueing should succeed again rather than keep dropping");
        try (Jedis jedis = new Jedis("127.0.0.1", redis.port())) {
          assertEquals(2, jedis.llen(QueueTestConfig.queueName(QueueService.SEARCH_PERMISSION_QUEUE_ID)),
              "the events sent before and after the outage should be on the queue");
        }
      } finally {
        queue.close();
      }
    }
  }

  /**
   * When Redis restarts while the relay is idle, the pool still holds connections to the dead
   * server. The first permission event afterwards must discard those stale sockets and succeed
   * immediately rather than dropping the event and waiting for a relay backoff.
   */
  @Test
  void stalePooledConnectionsAfterARedisRestartHealWithoutDroppingTheEvent() throws Exception {
    try (EmbeddedRedis redis = EmbeddedRedis.start();
         LoopbackFaultProxy proxy = new LoopbackFaultProxy(redis.port())) {
      PermissionQueueService queue = new PermissionQueueService(QueueTestConfig.onPort(proxy.port()));
      try {
        assertTrue(queue.enqueueEvent(event("before-restart")));

        proxy.failConnections();
        proxy.restoreConnections();

        assertTrue(queue.enqueueEvent(event("after-restart")),
            "a stale pooled connection from before Redis restarted must not fail the enqueue");
        assertEquals(0, queue.getDroppedEventCount(), "healed stale sockets must not be reported as dropped events");
        try (Jedis jedis = new Jedis("127.0.0.1", redis.port())) {
          assertEquals(2, jedis.llen(QueueTestConfig.queueName(QueueService.SEARCH_PERMISSION_QUEUE_ID)));
        }
      } finally {
        queue.close();
      }
    }
  }
}
