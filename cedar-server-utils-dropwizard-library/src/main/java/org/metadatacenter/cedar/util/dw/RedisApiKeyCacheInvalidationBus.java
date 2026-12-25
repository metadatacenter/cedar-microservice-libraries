package org.metadatacenter.cedar.util.dw;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.config.CacheServerConnection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisClientConfig;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;
import redis.clients.jedis.JedisPubSub;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Best-effort Redis pub/sub bus that broadcasts {@code ApiKeyLookupCache} invalidations across all
 * CEDAR microservices whenever a user's API keys, roles, or profile change.
 *
 * <p>Each instance tags messages with its own process UUID so it does not redundantly clear its own
 * cache after a local mutation. If Redis is unavailable, publication and subscription fail open and
 * each service falls back to {@code ApiKeyLookupCache}'s local 10-second TTL.
 */
public final class RedisApiKeyCacheInvalidationBus implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(RedisApiKeyCacheInvalidationBus.class);

  public static final String CHANNEL = "cedar:auth:api-key-cache:invalidate";
  private static final int PUBLISH_TIMEOUT_MILLIS = 500;
  private static final int SUBSCRIBE_TIMEOUT_MILLIS = 0; // blocking pub/sub socket
  // Jedis never negotiates RESP3, and warns on every connection that leaves negotiation on.
  private static final JedisClientConfig SUBSCRIBE_CONFIG = DefaultJedisClientConfig.builder()
      .timeoutMillis(SUBSCRIBE_TIMEOUT_MILLIS)
      .serverDefaultProtocol()
      .build();
  private static final long RECONNECT_INITIAL_MILLIS = 1_000L;
  private static final long RECONNECT_MAX_MILLIS = 5_000L;

  private final String host;
  private final int port;
  private final Runnable onRemoteInvalidation;
  private final String instanceId = UUID.randomUUID().toString();
  private final JedisPool publishPool;
  private final AtomicBoolean closed = new AtomicBoolean(false);
  private volatile @Nullable JedisPubSub activePubSub;
  private volatile @Nullable Jedis subscriberJedis;
  private @Nullable Thread subscriberThread;

  public RedisApiKeyCacheInvalidationBus(CacheServerConnection connection, Runnable onRemoteInvalidation) {
    this(connection.getHost(), connection.getPort(), onRemoteInvalidation);
  }

  public RedisApiKeyCacheInvalidationBus(String host, int port, Runnable onRemoteInvalidation) {
    this.host = host;
    this.port = port;
    this.onRemoteInvalidation = onRemoteInvalidation;
    JedisPoolConfig config = new JedisPoolConfig();
    config.setMaxTotal(4);
    config.setMaxIdle(2);
    config.setMaxWait(java.time.Duration.ofMillis(PUBLISH_TIMEOUT_MILLIS));
    this.publishPool = new JedisPool(config, host, port, PUBLISH_TIMEOUT_MILLIS);
  }

  public synchronized void start() {
    if (closed.get() || subscriberThread != null) {
      return;
    }
    Thread thread = new Thread(this::subscribeLoop, "cedar-apikey-cache-invalidation");
    thread.setDaemon(true);
    subscriberThread = thread;
    thread.start();
  }

  public void publishInvalidation() {
    if (closed.get()) {
      return;
    }
    try (Jedis jedis = publishPool.getResource()) {
      jedis.publish(CHANNEL, instanceId);
    } catch (Exception e) {
      log.debug("Could not broadcast API key cache invalidation to Redis ({}:{}): {}", host, port, e.getMessage());
    }
  }

  private void subscribeLoop() {
    long backoffMillis = RECONNECT_INITIAL_MILLIS;
    while (!closed.get()) {
      JedisPubSub pubSub = new JedisPubSub() {
        @Override
        public void onMessage(String channel, String message) {
          if (!instanceId.equals(message)) {
            try {
              onRemoteInvalidation.run();
            } catch (RuntimeException e) {
              log.warn("Error applying remote API key cache invalidation", e);
            }
          }
        }
      };
      activePubSub = pubSub;
      try (Jedis jedis = new Jedis(new HostAndPort(host, port), SUBSCRIBE_CONFIG)) {
        subscriberJedis = jedis;
        backoffMillis = RECONNECT_INITIAL_MILLIS;
        jedis.subscribe(pubSub, CHANNEL);
      } catch (Exception e) {
        if (!closed.get()) {
          log.debug("Redis API key invalidation subscriber disconnected ({}:{}): {}", host, port, e.getMessage());
          try {
            Thread.sleep(backoffMillis);
          } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            break;
          }
          backoffMillis = Math.min(backoffMillis * 2, RECONNECT_MAX_MILLIS);
        }
      } finally {
        subscriberJedis = null;
        activePubSub = null;
      }
    }
  }

  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    JedisPubSub pubSub = activePubSub;
    if (pubSub != null && pubSub.isSubscribed()) {
      try {
        pubSub.unsubscribe();
      } catch (Exception e) {
        log.debug("Could not unsubscribe while closing the invalidation bus: {}", e.getMessage());
      }
    }
    Jedis sub = subscriberJedis;
    if (sub != null) {
      try {
        sub.close();
      } catch (Exception e) {
        log.debug("Could not close the subscriber connection while closing the invalidation bus: {}", e.getMessage());
      }
    }
    Thread t = subscriberThread;
    if (t != null) {
      t.interrupt();
    }
    try {
      publishPool.close();
    } catch (Exception e) {
      log.debug("Could not close the publisher pool while closing the invalidation bus: {}", e.getMessage());
    }
  }
}
