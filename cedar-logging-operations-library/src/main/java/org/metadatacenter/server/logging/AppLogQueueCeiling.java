package org.metadatacenter.server.logging;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.Function;

/**
 * How many messages the application log queue and its dead-letter queue may hold.
 * <p>
 * The application log is the one queue whose loss costs nothing but a report. Without a ceiling, a period in which the
 * stack logs faster than the worker writes grows Redis until it degrades every service reading through it, the
 * permission and clone queues included. With one, the queue stops taking messages at the ceiling and counts each one it
 * refuses. It refuses the newest message rather than trimming the oldest: a request's START fragment is the oldest of
 * its messages, and trimming it would leave the request's later fragments with no row to merge into.
 * <p>
 * The pending ceiling is read on the enqueue path of every service, and the dead-letter ceiling by the worker, which
 * alone dead-letters. Both are read from the environment rather than from {@code CedarConfig}, as
 * {@link CypherLogFilter} is, so that an unset or malformed value leaves a service on the default instead of
 * stopping it from booting.
 */
public record AppLogQueueCeiling(long maxPending, long maxDeadLetter) {

  private static final Logger log = LoggerFactory.getLogger(AppLogQueueCeiling.class);

  static final String MAX_PENDING_VARIABLE = "CEDAR_LOG_QUEUE_MAX_PENDING";
  static final String MAX_DEAD_LETTER_VARIABLE = "CEDAR_LOG_QUEUE_MAX_DEAD_LETTER";

  /**
   * Half a million messages. A message averaged 1.6 KB in the backlog measured on 2026-08-31, so this holds Redis to
   * about 800 MB for the log. The worker drained a full queue in under four minutes on the native workstation on
   * 2026-12-07.
   */
  static final long DEFAULT_MAX_PENDING = 500_000;

  /**
   * Fifty thousand messages. A dead-lettered message waits for an operator to inspect or replay it, so this queue only
   * grows; production parked 54 during the 2026-09-14 database resize.
   */
  static final long DEFAULT_MAX_DEAD_LETTER = 50_000;

  public AppLogQueueCeiling {
    if (maxPending < 1 || maxDeadLetter < 1) {
      throw new IllegalArgumentException("A queue ceiling must be at least one message");
    }
  }

  /** The ceiling the environment sets, each value falling back to its default when unset or malformed. */
  public static AppLogQueueCeiling fromEnvironment() {
    return fromVariables(System::getenv);
  }

  static AppLogQueueCeiling fromVariables(Function<String, String> environment) {
    return new AppLogQueueCeiling(read(environment, MAX_PENDING_VARIABLE, DEFAULT_MAX_PENDING),
        read(environment, MAX_DEAD_LETTER_VARIABLE, DEFAULT_MAX_DEAD_LETTER));
  }

  private static long read(Function<String, String> environment, String variable, long fallback) {
    String value = environment.apply(variable);
    if (value == null || value.isBlank()) {
      return fallback;
    }
    try {
      long parsed = Long.parseLong(value.trim());
      if (parsed >= 1) {
        return parsed;
      }
    } catch (NumberFormatException ignored) {
      // Reported below, with the value that could not be read.
    }
    log.warn("{}={} is not a positive whole number of messages; using {}", variable, value, fallback);
    return fallback;
  }
}
