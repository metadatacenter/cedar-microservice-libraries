package org.metadatacenter.util.http;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.model.request.ModifiedDateRange;
import org.metadatacenter.rest.exception.CedarAssertionException;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;

import static org.metadatacenter.constant.CedarQueryParameters.QP_CREATED_AFTER;
import static org.metadatacenter.constant.CedarQueryParameters.QP_CREATED_BEFORE;
import static org.metadatacenter.constant.CedarQueryParameters.QP_MODIFIED_AFTER;
import static org.metadatacenter.constant.CedarQueryParameters.QP_MODIFIED_BEFORE;

/**
 * Reads an inclusive-lower, exclusive-upper instant window from paired query parameters such as
 * {@code modified_after}/{@code modified_before} or {@code created_after}/{@code created_before}.
 * Each bound is an ISO-8601 instant with a UTC designator or numeric offset, such as
 * {@code 2026-11-25T00:00:00Z} or {@code 2026-11-25T01:00:00+01:00}. A refusal identifies the
 * parameter at fault and states what was wrong with it.
 */
public final class DateRangeQuery {

  /** The description each route gives {@code created_after}. */
  public static final String CREATED_AFTER_DESCRIPTION = "Inclusive creation-time lower bound, as an ISO-8601 instant "
      + "such as 2026-11-25T00:00:00Z. An offset such as +01:00 is accepted in place of Z, percent-encoded as "
      + "%2B01:00. A number is refused.";
  /** The description each route gives {@code created_before}. */
  public static final String CREATED_BEFORE_DESCRIPTION = "Exclusive creation-time upper bound, as an ISO-8601 instant "
      + "such as 2026-11-25T00:00:00Z. An offset such as +01:00 is accepted in place of Z, percent-encoded as "
      + "%2B01:00. A number is refused.";

  private DateRangeQuery() {}

  /** Parses {@code modified_after} (inclusive) and {@code modified_before} (exclusive). */
  public static ModifiedDateRange parseModified(@Nullable List<String> afterValues,
                                                @Nullable List<String> beforeValues) throws CedarException {
    return parse(QP_MODIFIED_AFTER, QP_MODIFIED_BEFORE, afterValues, beforeValues);
  }

  /** Parses {@code created_after} (inclusive) and {@code created_before} (exclusive). */
  public static ModifiedDateRange parseCreated(@Nullable List<String> afterValues,
                                               @Nullable List<String> beforeValues) throws CedarException {
    return parse(QP_CREATED_AFTER, QP_CREATED_BEFORE, afterValues, beforeValues);
  }

  /**
   * Reads a date window from every value given for each bound, so that a bound given twice is refused rather
   * than read as its first value. A null or empty list means the bound is absent.
   */
  public static ModifiedDateRange parse(String afterParam, String beforeParam,
                                        @Nullable List<String> afterValues,
                                        @Nullable List<String> beforeValues) throws CedarException {
    ParsedBound after = bound(afterParam, afterValues);
    ParsedBound before = bound(beforeParam, beforeValues);
    if (after != null && before != null && after.milliseconds() >= before.milliseconds()) {
      throw new CedarAssertionException(beforeParam + " must be later than " + afterParam + ", and "
          + format(before.milliseconds()) + " is not later than " + format(after.milliseconds()) + ".")
          .badRequest()
          .parameter(afterParam, after.raw())
          .parameter(beforeParam, before.raw());
    }
    return new ModifiedDateRange(
        after == null ? null : after.milliseconds(),
        before == null ? null : before.milliseconds());
  }

  /** A bound as the instant a link to the next page carries, in UTC. */
  public static String format(long milliseconds) {
    return Instant.ofEpochMilli(milliseconds).toString();
  }

  private record ParsedBound(String raw, long milliseconds) {}

  private static @Nullable ParsedBound bound(String name, @Nullable List<String> values) throws CedarException {
    if (values == null || values.isEmpty()) {
      return null;
    }
    if (values.size() != 1) {
      throw new CedarAssertionException(name + " may be given once, and it was given " + values.size() + " times.")
          .badRequest()
          .parameter(name, values);
    }
    String value = values.get(0);
    Instant instant;
    try {
      instant = Instant.parse(value);
    } catch (DateTimeParseException e) {
      String reason = value.matches("-?\\d+")
          ? "' is a number. A time in epoch milliseconds or seconds is no longer accepted."
          : "' is not one.";
      throw new CedarAssertionException(name + " must be an ISO-8601 instant such as 2026-11-25T00:00:00Z, and '"
          + value + reason)
          .badRequest()
          .parameter(name, value);
    }
    try {
      // The stores hold milliseconds. Rounding a finer bound up keeps both bounds' meaning: a stored
      // millisecond is in the window exactly when its instant is.
      long milliseconds = instant.toEpochMilli();
      long rounded = instant.getNano() % 1_000_000 == 0 ? milliseconds : Math.addExact(milliseconds, 1);
      return new ParsedBound(value, rounded);
    } catch (ArithmeticException | DateTimeException e) {
      throw new CedarAssertionException(name + " must be an instant CEDAR can compare, and '" + value
          + "' is too far from the present.")
          .badRequest()
          .parameter(name, value);
    }
  }
}
