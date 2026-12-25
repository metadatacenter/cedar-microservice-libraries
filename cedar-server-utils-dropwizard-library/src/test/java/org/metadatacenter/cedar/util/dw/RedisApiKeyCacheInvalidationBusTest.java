package org.metadatacenter.cedar.util.dw;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.server.queue.util.EmbeddedRedis;
import redis.clients.jedis.Jedis;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The broadcast runs against a Redis of its own. The running servers use the same channel, so on a
 * developer's Redis their invalidations would reach this test, and this test's would reach them.
 */
@Tag("integration")
class RedisApiKeyCacheInvalidationBusTest {

  /** Guards against a hang. It does not measure speed. */
  private static final int HANG_BOUND_SECONDS = 30;

  @Test
  void failsOpenWhenRedisIsUnavailable() {
    AtomicInteger received = new AtomicInteger();
    try (RedisApiKeyCacheInvalidationBus bus = new RedisApiKeyCacheInvalidationBus("127.0.0.1", 1, received::incrementAndGet)) {
      bus.start();
      bus.publishInvalidation(); // must not throw
      assertEquals(0, received.get());
    }
  }

  @Test
  void broadcastsInvalidationToPeerWithoutEchoingSelf() throws Exception {
    Semaphore senderReceived = new Semaphore(0);
    Semaphore peerReceived = new Semaphore(0);
    try (EmbeddedRedis redis = EmbeddedRedis.start();
         RedisApiKeyCacheInvalidationBus sender = new RedisApiKeyCacheInvalidationBus("127.0.0.1", redis.port(), senderReceived::release);
         RedisApiKeyCacheInvalidationBus peer = new RedisApiKeyCacheInvalidationBus("127.0.0.1", redis.port(), peerReceived::release)) {
      sender.start();
      peer.start();
      awaitSubscribers(redis.port(), 2);

      sender.publishInvalidation();
      assertTrue(peerReceived.tryAcquire(HANG_BOUND_SECONDS, TimeUnit.SECONDS), "peer must receive cross-service invalidation");

      // Redis delivers a channel's messages in order, so an echo of the sender's own broadcast would come
      // before the peer's, and the peer's would then be a second invalidation.
      peer.publishInvalidation();
      assertTrue(senderReceived.tryAcquire(HANG_BOUND_SECONDS, TimeUnit.SECONDS), "sender must receive the peer's invalidation");
      assertFalse(senderReceived.tryAcquire(200, TimeUnit.MILLISECONDS), "sender must ignore its own broadcast echo");
    }
  }

  private static void awaitSubscribers(int port, long expected) throws InterruptedException {
    String channel = RedisApiKeyCacheInvalidationBus.CHANNEL;
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(HANG_BOUND_SECONDS);
    try (Jedis jedis = new Jedis("127.0.0.1", port)) {
      while (jedis.pubsubNumSub(channel).get(channel) < expected) {
        assertTrue(System.nanoTime() < deadline, "both buses must subscribe");
        Thread.sleep(10);
      }
    }
  }
}
