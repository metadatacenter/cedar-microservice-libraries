package org.metadatacenter.cedar.util.dw;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.Jedis;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@Tag("integration")
class RedisApiKeyCacheInvalidationBusTest {

  @Test
  void failsOpenWhenRedisIsUnavailable() throws Exception {
    int unusedPort;
    try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      unusedPort = socket.getLocalPort();
    }
    AtomicInteger received = new AtomicInteger();
    try (RedisApiKeyCacheInvalidationBus bus = new RedisApiKeyCacheInvalidationBus("127.0.0.1", unusedPort, received::incrementAndGet)) {
      bus.start();
      bus.publishInvalidation(); // must not throw
      assertEquals(0, received.get());
    }
  }

  @Test
  void broadcastsInvalidationToPeerWithoutEchoingSelf() throws Exception {
    boolean redisUp = false;
    try (Jedis ping = new Jedis("127.0.0.1", 6379, 300)) {
      redisUp = "PONG".equalsIgnoreCase(ping.ping());
    } catch (Exception ignored) {
    }
    assumeTrue(redisUp, "Local Redis not running on 127.0.0.1:6379");

    AtomicInteger senderReceived = new AtomicInteger();
    CountDownLatch peerReceived = new CountDownLatch(1);
    try (RedisApiKeyCacheInvalidationBus sender = new RedisApiKeyCacheInvalidationBus("127.0.0.1", 6379, senderReceived::incrementAndGet);
         RedisApiKeyCacheInvalidationBus peer = new RedisApiKeyCacheInvalidationBus("127.0.0.1", 6379, peerReceived::countDown)) {
      sender.start();
      peer.start();
      Thread.sleep(150);

      sender.publishInvalidation();

      assertTrue(peerReceived.await(3, TimeUnit.SECONDS), "peer must receive cross-service invalidation");
      Thread.sleep(100);
      assertEquals(0, senderReceived.get(), "sender must ignore its own broadcast echo");
    }
  }
}
