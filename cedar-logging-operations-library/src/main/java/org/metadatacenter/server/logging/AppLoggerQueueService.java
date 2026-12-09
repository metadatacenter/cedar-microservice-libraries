package org.metadatacenter.server.logging;

import com.fasterxml.jackson.core.JsonProcessingException;
import org.metadatacenter.config.CacheServerPersistent;
import org.metadatacenter.server.logging.model.AppLogMessage;
import org.metadatacenter.server.queue.util.QueueServiceWithBlockingQueue;
import org.metadatacenter.util.json.JsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.Jedis;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

public class AppLoggerQueueService extends QueueServiceWithBlockingQueue {

  private static final Logger log = LoggerFactory.getLogger(AppLoggerQueueService.class);

  /**
   * Appends the message while the queue is below its ceiling, and otherwise counts it as shed. One script, so two
   * services cannot both read a length below the ceiling and both push past it.
   */
  static final String CAPPED_ENQUEUE_SCRIPT = """
      if redis.call('LLEN', KEYS[1]) >= tonumber(ARGV[2]) then
        redis.call('INCR', KEYS[2])
        return 0
      end
      redis.call('RPUSH', KEYS[1], ARGV[1])
      return 1
      """;

  /**
   * The dead-letter move, except that a full dead-letter queue takes the message off the processing list without
   * keeping it, and counts it. Returns 1 when the message was parked, 2 when it was shed and 0 when it was not in
   * flight.
   */
  static final String CAPPED_DEAD_LETTER_SCRIPT = TRANSFER_HELPERS + """
      requireType(KEYS[1], 'list'); requireType(KEYS[2], 'list')
      if not contains(KEYS[1], ARGV[1]) then return 0 end
      if redis.call('LLEN', KEYS[2]) >= tonumber(ARGV[2]) then
        redis.call('LREM', KEYS[1], 1, ARGV[1])
        redis.call('INCR', KEYS[3])
        return 2
      end
      redis.call('RPUSH', KEYS[2], ARGV[1])
      return redis.call('LREM', KEYS[1], 1, ARGV[1])
      """;

  /**
   * Claims up to {@code ARGV[1]} messages from the head of the queue into the tail of the processing list in one script,
   * appending before trimming, as every transfer here does, so a failure leaves each message in one list or the other.
   */
  static final String CLAIM_BATCH_SCRIPT = TRANSFER_HELPERS + """
      requireType(KEYS[1], 'list'); requireType(KEYS[2], 'list')
      local messages = redis.call('LRANGE', KEYS[1], 0, tonumber(ARGV[1]) - 1)
      if #messages > 0 then
        redis.call('RPUSH', KEYS[2], unpack(messages))
        redis.call('LTRIM', KEYS[1], #messages, -1)
      end
      return messages
      """;

  /** Removes one occurrence of each message from the processing list, and returns how many it removed. */
  static final String ACKNOWLEDGE_BATCH_SCRIPT = """
      local removed = 0
      for _, message in ipairs(ARGV) do
        removed = removed + redis.call('LREM', KEYS[1], 1, message)
      end
      return removed
      """;

  /** What became of a message the worker could not write. */
  public enum DeadLetterOutcome {
    /** Parked on the dead-letter queue for inspection or replay. */
    PARKED,
    /** Dropped and counted, because the dead-letter queue was at its ceiling. */
    SHED,
    /** Still in flight, where the consumer's next start recovers it. */
    IN_FLIGHT
  }

  private final CypherLogFilter cypherLogFilter;
  private final AppLogQueueCeiling ceiling;
  private final AtomicLong shed = new AtomicLong();

  /** A full queue sheds as fast as the stack logs, so after the first message one line reports each 10,000 more. */
  private static final long SHED_REPORT_EVERY = 10_000;

  public AppLoggerQueueService(CacheServerPersistent cacheConfig) {
    this(cacheConfig, new CypherLogFilter(), AppLogQueueCeiling.fromEnvironment());
  }

  AppLoggerQueueService(CacheServerPersistent cacheConfig, CypherLogFilter cypherLogFilter) {
    this(cacheConfig, cypherLogFilter, AppLogQueueCeiling.fromEnvironment());
  }

  public AppLoggerQueueService(CacheServerPersistent cacheConfig, CypherLogFilter cypherLogFilter,
                               AppLogQueueCeiling ceiling) {
    super(cacheConfig, APP_LOG_QUEUE_ID);
    this.cypherLogFilter = cypherLogFilter;
    this.ceiling = ceiling;
  }

  public void enqueueEvent(AppLogMessage message)
  {
    // Cypher logging used to be all-or-nothing here, and the "nothing" arm was commented out with a
    // note that the volume was not worth carrying on an ongoing basis. CypherLogFilter replaces that
    // switch: it excludes the named authentication lookups, which are one message in four and the
    // same query every time, and keeps every other Cypher query for the rollups and the outlier
    // tables that read them. See CypherLogFilter for the configuration.
    if (!cypherLogFilter.accepts(message)) {
      return;
    }
    // Enqueueing is best-effort: a failure is logged and the message dropped, so an unreachable
    // queue (Redis) can not fail the request that produced the log message
    String json;
    try {
      json = JsonMapper.STRICT_MAPPER.writeValueAsString(message);
    } catch (JsonProcessingException e) {
      log.error("The log message could not be serialized. Dropping it.", e);
      return;
    }
    // A full connection pool still drops the message here, before Redis is reached. That bound protects the request
    // threads, which the ceiling does not: the ceiling protects Redis's memory.
    try (Jedis jedis = pool.getResource()) {
      Object pushed = jedis.eval(CAPPED_ENQUEUE_SCRIPT, List.of(queueName, getShedCounterName()),
          List.of(json, Long.toString(ceiling.maxPending())));
      if (Long.valueOf(0).equals(pushed)) {
        long total = shed.incrementAndGet();
        if (total == 1 || total % SHED_REPORT_EVERY == 0) {
          log.warn("The application log queue {} is at its ceiling of {} messages; shedding new messages until the "
              + "worker catches up ({} shed by this service since startup)", queueName, ceiling.maxPending(), total);
        }
      }
    } catch (Exception e) {
      reportDroppedEvent(log, "log message", e);
    }
  }

  /**
   * Claims an immediately available batch in one round trip to Redis. The inherited claim moves one message per script
   * call, which cost the consumer about a fifth of its time at 200 messages a batch.
   */
  @Override
  @SuppressWarnings("unchecked")
  public List<String> claimAvailableMessages(int limit) {
    if (limit < 0 || limit > 512) throw new IllegalArgumentException("Claim limit must be between 0 and 512");
    if (limit == 0) {
      return List.of();
    }
    Object claimed = blockingQueue().eval(CLAIM_BATCH_SCRIPT, List.of(queueName, processingQueueName),
        List.of(Integer.toString(limit)));
    return claimed instanceof List<?> messages ? (List<String>) messages : List.of();
  }

  /**
   * Acknowledges a handled batch in one round trip to Redis, and returns whether every message was still in flight. The
   * single acknowledgement costs a round trip per message.
   */
  public boolean acknowledgeAll(List<String> rawMessages) {
    if (rawMessages.isEmpty()) {
      return true;
    }
    try (Jedis jedis = pool.getResource()) {
      Object removed = jedis.eval(ACKNOWLEDGE_BATCH_SCRIPT, List.of(processingQueueName), rawMessages);
      return Long.valueOf(rawMessages.size()).equals(removed);
    }
  }

  /**
   * Moves a message the worker could not write onto the dead-letter queue, unless that queue is at its ceiling, in
   * which case the message is dropped and counted. Either way it leaves the processing list in one script.
   */
  public DeadLetterOutcome deadLetterWithinCeiling(String rawMessage) {
    if (rawMessage == null) {
      return DeadLetterOutcome.IN_FLIGHT;
    }
    try (Jedis jedis = pool.getResource()) {
      Object outcome = jedis.eval(CAPPED_DEAD_LETTER_SCRIPT,
          List.of(processingQueueName, getDeadLetterQueueName(), getDeadLetterShedCounterName()),
          List.of(rawMessage, Long.toString(ceiling.maxDeadLetter())));
      if (Long.valueOf(1).equals(outcome)) {
        return DeadLetterOutcome.PARKED;
      }
      if (Long.valueOf(2).equals(outcome)) {
        return DeadLetterOutcome.SHED;
      }
      return DeadLetterOutcome.IN_FLIGHT;
    } catch (Exception e) {
      log.error("Could not move an unprocessable message from {} to {}; it remains in-flight for recovery",
          processingQueueName, getDeadLetterQueueName(), e);
      return DeadLetterOutcome.IN_FLIGHT;
    }
  }

  public String getShedCounterName() {
    return queueName + SHED_SUFFIX;
  }

  public String getDeadLetterShedCounterName() {
    return queueName + DEAD_LETTER_SHED_SUFFIX;
  }

  public AppLogQueueCeiling getCeiling() {
    return ceiling;
  }

  /** Messages this service found the queue full for, since it started. Redis counts them across every service. */
  public long getShedEventCount() {
    return shed.get();
  }

  /**
   * How many Cypher log messages the filter has excluded. Distinct from the dropped count, which
   * counts messages lost to a failure: these were never meant to be carried.
   */
  public long getSuppressedEventCount() {
    return cypherLogFilter.getSuppressedEventCount();
  }

}
