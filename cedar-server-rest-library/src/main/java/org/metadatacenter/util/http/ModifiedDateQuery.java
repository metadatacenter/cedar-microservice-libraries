package org.metadatacenter.util.http;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.model.request.ModifiedDateRange;

import java.util.List;

/**
 * Reads the modified-date window of a listing from its query parameters. Each bound is an ISO-8601 instant
 * with a UTC designator or a numeric offset, such as 2026-11-25T00:00:00Z or 2026-11-25T01:00:00+01:00.
 * {@code modified_after} is inclusive and {@code modified_before} exclusive. A refusal identifies the
 * parameter at fault and says what was wrong with it.
 */
public final class ModifiedDateQuery {

  /** The description each route gives {@code modified_after}. */
  public static final String AFTER_DESCRIPTION = "Inclusive last-modified lower bound, as an ISO-8601 instant "
      + "such as 2026-11-25T00:00:00Z. An offset such as +01:00 is accepted in place of Z, percent-encoded as "
      + "%2B01:00. A number is refused.";
  /** The description each route gives {@code modified_before}. */
  public static final String BEFORE_DESCRIPTION = "Exclusive last-modified upper bound, as an ISO-8601 instant "
      + "such as 2026-11-25T00:00:00Z. An offset such as +01:00 is accepted in place of Z, percent-encoded as "
      + "%2B01:00. A number is refused.";

  private ModifiedDateQuery() {}

  /**
   * Reads the window from every value given for each bound, so that a bound given twice is refused rather
   * than read as its first value. A null or empty list means the bound is absent.
   */
  public static ModifiedDateRange parse(@Nullable List<String> afterValues,
                                        @Nullable List<String> beforeValues) throws CedarException {
    return DateRangeQuery.parseModified(afterValues, beforeValues);
  }

  /** A bound as the instant a link to the next page carries, in UTC. */
  public static String format(long milliseconds) {
    return DateRangeQuery.format(milliseconds);
  }
}
