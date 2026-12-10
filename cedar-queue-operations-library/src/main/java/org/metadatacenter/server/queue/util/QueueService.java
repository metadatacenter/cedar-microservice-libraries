package org.metadatacenter.server.queue.util;

import org.metadatacenter.config.CacheServerPersistent;
import org.slf4j.Logger;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

public abstract class QueueService {

  public static final String SEARCH_PERMISSION_QUEUE_ID = "searchPermission";
  public static final String APP_LOG_QUEUE_ID = "appLog";
  public static final String CLONE_INSTANCES_QUEUE_ID = "cloneInstances";

  // Public because the Monitor reports these depths beside the pending one, and a reader that spelled
  // the suffixes itself would drift from the queues it is reporting on.
  public static final String DEAD_LETTER_SUFFIX = "-dead-letter";
  public static final String PROCESSING_SUFFIX = "-processing";
  // Counters of the messages a capped queue refused, kept in Redis beside the queue so that every
  // service's refusals add up in one place the Monitor can read. Only the application log is capped.
  public static final String SHED_SUFFIX = "-shed";
  public static final String DEAD_LETTER_SHED_SUFFIX = DEAD_LETTER_SUFFIX + SHED_SUFFIX;

  // Queue writes can happen on request threads. Keep Redis as a small bulkhead and, critically, put
  // a deadline on borrowing from it: the Jedis defaults are eight connections, blocking enabled and
  // an infinite wait, which lets a reporting-only queue exhaust every request thread.
  private static final int POOL_MAX_TOTAL = 8;
  private static final Duration POOL_MAX_WAIT = Duration.ofMillis(100);

  /**
   * The oldest Redis these queues can drive.
   * <p>
   * Every move below is a Lua script, and EVAL has been available since 2.6. The same moves are
   * single commands from 6.2 onwards, as LMOVE and BLMOVE, but CEDAR runs against servers older
   * than that, and a deployment discovers the difference as a rejected command rather than as a
   * failure to start. Raise this only alongside the commands the scripts call.
   */
  public static final RedisServerVersion MINIMUM_SERVER_VERSION = new RedisServerVersion(2, 6, 0);

  // Redis scripts exclude other clients, but do not roll back commands preceding a runtime error.
  // Validate all participating types before mutation and append before removing the source.
  protected static final String TRANSFER_HELPERS = """
      local function requireType(key, expected)
        local actual = redis.call('TYPE', key).ok
        if actual ~= 'none' and actual ~= expected then
          error('WRONGTYPE expected ' .. expected .. ' for ' .. key)
        end
      end
      local function contains(key, value)
        for _, item in ipairs(redis.call('LRANGE', key, 0, -1)) do
          if item == value then return true end
        end
        return false
      end
      """;

  private static final String HEAD_TO_TAIL_SCRIPT = TRANSFER_HELPERS + """
      requireType(KEYS[1], 'list'); requireType(KEYS[2], 'list')
      local message = redis.call('LINDEX', KEYS[1], 0)
      if message then
        redis.call('RPUSH', KEYS[2], message)
        redis.call('LPOP', KEYS[1])
      end
      return message
      """;

  private static final String TAIL_TO_HEAD_SCRIPT = TRANSFER_HELPERS + """
      requireType(KEYS[1], 'list'); requireType(KEYS[2], 'list')
      local message = redis.call('LINDEX', KEYS[1], -1)
      if message then
        redis.call('LPUSH', KEYS[2], message)
        redis.call('RPOP', KEYS[1])
      end
      return message
      """;

  protected static final String DEAD_LETTER_SCRIPT = TRANSFER_HELPERS + """
      requireType(KEYS[1], 'list'); requireType(KEYS[2], 'list')
      if not contains(KEYS[1], ARGV[1]) then return 0 end
      redis.call('RPUSH', KEYS[2], ARGV[1])
      return redis.call('LREM', KEYS[1], 1, ARGV[1])
      """;

  protected final CacheServerPersistent cacheConfig;
  protected JedisPool pool;

  private final RepeatedFailureLogger droppedEventLogger = new RepeatedFailureLogger();

  public QueueService(CacheServerPersistent cacheConfig) {
    this.cacheConfig = cacheConfig;
    JedisPoolConfig poolConfig = new JedisPoolConfig();
    poolConfig.setMaxTotal(POOL_MAX_TOTAL);
    poolConfig.setBlockWhenExhausted(true);
    poolConfig.setMaxWait(POOL_MAX_WAIT);
    pool = new JedisPool(poolConfig, cacheConfig.getConnection().getHost(),
        cacheConfig.getConnection().getPort(), cacheConfig.getConnection().getTimeout());
  }

  /**
   * Records and logs a dropped event. Enqueueing is best-effort, so a drop does not fail the
   * request that produced the event; this keeps drops visible instead of silent: every drop is
   * logged with a running total per service, so log monitoring can alert on the pattern, and
   * the count is available programmatically. Only the first drop carries a stack trace - see
   * {@link RepeatedFailureLogger}.
   */
  protected void reportDroppedEvent(Logger log, String eventNoun, Exception cause) {
    droppedEventLogger.report(log, "The " + eventNoun + " could not be enqueued. "
        + "The queue (Redis) may be unreachable or overloaded. Dropping it.", "dropped", cause);
  }

  public long getDroppedEventCount() {
    return droppedEventLogger.getCount();
  }

  public void verifyConnectivity() {
    try (var jedis = pool.getResource()) {
      String response = jedis.ping();
      if (!"PONG".equals(response == null ? null : response.toUpperCase(Locale.ROOT))) {
        throw new IllegalStateException("Redis ping returned " + response);
      }
      requireSupportedServer(jedis);
    }
  }

  /**
   * Rejects a server that answers but cannot run what the queues issue.
   * <p>
   * Left to the consumers, that server appears as an unknown-command error inside a retry loop no
   * retry can clear, reported as an outage of a queue that is in fact reachable. Naming it here
   * puts it in the health check every server already registers.
   */
  private void requireSupportedServer(Jedis jedis) {
    Optional<RedisServerVersion> version = RedisServerVersion.parse(jedis.info("server"));
    if (version.isPresent() && !version.get().isAtLeast(MINIMUM_SERVER_VERSION)) {
      throw new IllegalStateException("Redis " + version.get() + " is older than the "
          + MINIMUM_SERVER_VERSION + " these queues require");
    }
  }

  /**
   * Claims the message at the head of {@code source} into the tail of {@code destination}.
   *
   * @return the message, or null when {@code source} is empty
   */
  protected static @Nullable String moveHeadToTail(Jedis jedis, String source, String destination) {
    return movedMessage(jedis.eval(HEAD_TO_TAIL_SCRIPT, List.of(source, destination), List.of()));
  }

  /**
   * Returns the message at the tail of {@code source} to the head of {@code destination}.
   *
   * @return the message, or null when {@code source} is empty
   */
  protected static @Nullable String moveTailToHead(Jedis jedis, String source, String destination) {
    return movedMessage(jedis.eval(TAIL_TO_HEAD_SCRIPT, List.of(source, destination), List.of()));
  }

  /** An empty list yields a nil reply, which is the signal that there was nothing to move. */
  private static @Nullable String movedMessage(Object reply) {
    return reply instanceof String message ? message : null;
  }

  public abstract void close();

  public abstract long messageCount();
}
