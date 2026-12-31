package org.metadatacenter.server.search.elasticsearch.worker;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.rest.exception.CedarAssertionException;
import org.opensearch.index.query.BoolQueryBuilder;
import org.opensearch.index.query.QueryBuilders;
import org.opensearch.index.query.RangeQueryBuilder;

import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.metadatacenter.constant.CedarQueryParameters.QP_MAX_VERSION;
import static org.metadatacenter.constant.CedarQueryParameters.QP_MIN_VERSION;
import static org.metadatacenter.constant.ElasticsearchConstants.VERSION_KEY;

/**
 * Inclusive semantic-version bounds normalized under Option A to zero-padded {@code versionKey} strings
 * ({@code "%010d.%010d.%010d"}).
 *
 * <p>Omitted minor/patch segments pad with {@code 0} on the lower bound and {@code Integer.MAX_VALUE} on the upper
 * bound, so {@code min_version=1&max_version=1} matches all {@code 1.x.x} versions and {@code max_version=0} matches
 * all pre-1.0 versions. Because {@code range(versionKey)} requires {@code versionKey} to exist, non-versioned
 * resources (folders and template instances) are excluded whenever either bound is set.
 */
public record VersionRangeFilter(@Nullable String minKey, @Nullable String maxKey) {

  public static final VersionRangeFilter ALL = new VersionRangeFilter(null, null);

  private static final Pattern VERSION_BOUND =
      Pattern.compile("^(0|[1-9]\\d{0,9})(?:\\.(0|[1-9]\\d{0,9})(?:\\.(0|[1-9]\\d{0,9}))?)?$");

  public VersionRangeFilter {
    if (minKey != null && maxKey != null && minKey.compareTo(maxKey) > 0) {
      throw new IllegalArgumentException("min_version must not exceed max_version");
    }
  }

  public static VersionRangeFilter parse(Optional<String> minVersion, Optional<String> maxVersion)
      throws CedarException {
    return parse(minVersion.orElse(null), maxVersion.orElse(null));
  }

  public static VersionRangeFilter parse(@Nullable String minVersion, @Nullable String maxVersion)
      throws CedarException {
    String minKey = minVersion == null ? null : normalizeLowerBound(minVersion);
    String maxKey = maxVersion == null ? null : normalizeUpperBound(maxVersion);
    if (minKey != null && maxKey != null && minKey.compareTo(maxKey) > 0) {
      throw new CedarAssertionException(QP_MIN_VERSION + " (" + minVersion + ") must not exceed "
          + QP_MAX_VERSION + " (" + maxVersion + ").")
          .badRequest()
          .parameter(QP_MIN_VERSION, minVersion)
          .parameter(QP_MAX_VERSION, maxVersion);
    }
    return minKey == null && maxKey == null ? ALL : new VersionRangeFilter(minKey, maxKey);
  }

  public static String normalizeLowerBound(String raw) throws CedarException {
    return normalizeBound(QP_MIN_VERSION, raw, 0);
  }

  public static String normalizeUpperBound(String raw) throws CedarException {
    return normalizeBound(QP_MAX_VERSION, raw, Integer.MAX_VALUE);
  }

  private static String normalizeBound(String paramName, String raw, int padValue) throws CedarException {
    Matcher matcher = VERSION_BOUND.matcher(raw);
    if (!matcher.matches()) {
      throw invalidBound(paramName, raw);
    }
    int major = parseSegment(paramName, raw, matcher.group(1));
    String minorGroup = matcher.group(2);
    String patchGroup = matcher.group(3);
    int minor = minorGroup == null ? padValue : parseSegment(paramName, raw, minorGroup);
    int patch = patchGroup == null ? padValue : parseSegment(paramName, raw, patchGroup);
    return String.format(Locale.ROOT, "%010d.%010d.%010d", major, minor, patch);
  }

  private static int parseSegment(String paramName, String raw, String segment) throws CedarException {
    long parsed = Long.parseLong(segment);
    if (parsed > Integer.MAX_VALUE) {
      throw invalidBound(paramName, raw);
    }
    return (int) parsed;
  }

  private static CedarException invalidBound(String paramName, String raw) {
    return new CedarAssertionException(paramName + " must have the form M, M.m or M.m.p with integer segments "
        + "from 0 to " + Integer.MAX_VALUE + " and no leading zeros, not '" + raw + "'.")
        .badRequest()
        .parameter(paramName, raw);
  }

  public boolean isUnbounded() {
    return minKey == null && maxKey == null;
  }

  public void apply(BoolQueryBuilder mainQuery) {
    if (isUnbounded()) {
      return;
    }
    RangeQueryBuilder range = QueryBuilders.rangeQuery(VERSION_KEY);
    if (minKey != null) {
      range.gte(minKey);
    }
    if (maxKey != null) {
      range.lte(maxKey);
    }
    mainQuery.filter(range);
  }

  public String fingerprintValue() {
    if (isUnbounded()) {
      return "";
    }
    return (minKey == null ? "" : minKey) + ":" + (maxKey == null ? "" : maxKey);
  }
}
