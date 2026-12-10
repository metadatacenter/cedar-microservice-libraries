package org.metadatacenter.server.logging.query;


import com.fasterxml.jackson.annotation.JsonIgnore;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.ArraySchema;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The wire contract for {@code POST /logs/query} — see
 * {@code cedar-development/ops/LOG-EXPLORER-UI-PLAN.md} §3.
 * <p>
 * Deliberately structured rather than SQL text: every column name is resolved through
 * {@link LogQueryColumns} and every value is bound as a parameter, so there is no injection surface
 * and the set of answerable questions is documented by the allowlist.
 * <p>
 * {@code groupBy} and {@code metrics} both empty means raw-row mode (keyset-paged, newest first);
 * non-empty {@code groupBy} or {@code metrics} means an aggregate/pivot (or single-row totals when
 * {@code groupBy} is empty). Nulls are tolerated everywhere and normalized by
 * {@link LogQueryBuilder}.
 * <p>
 * {@code source} selects {@code raw} (the log tables: exact, row-level, but only as far back as the
 * retention window) or {@code rollup} (the hourly agg_* tables: cheap, kept forever, hourly grain and
 * histogram-approximate percentiles). The rest of the spec is identical either way — that is the
 * point.
 */
@Schema(additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
public record LogQuerySpec(String table,
                           @Schema(nullable = true) @Nullable String from,
                           @Schema(nullable = true) @Nullable String to,
                           @ArraySchema(arraySchema = @Schema(nullable = true)) @Nullable List<Filter> filters,
                           @ArraySchema(arraySchema = @Schema(nullable = true)) @Nullable List<String> groupBy,
                           @ArraySchema(arraySchema = @Schema(nullable = true)) @Nullable List<String> metrics,
                           @ArraySchema(arraySchema = @Schema(nullable = true)) @Nullable List<Sort> orderBy,
                           @Schema(nullable = true) @Nullable Integer limit,
                           @Schema(nullable = true) @Nullable String cursor,
                           @ArraySchema(arraySchema = @Schema(nullable = true)) @Nullable List<Having> having,
                           @Schema(nullable = true) @Nullable String source) {

  /** Convenience for the common case of no HAVING and the raw source (keeps call sites readable). */
  public LogQuerySpec(String table, @Nullable String from, @Nullable String to, @Nullable List<Filter> filters,
                      @Nullable List<String> groupBy, @Nullable List<String> metrics, @Nullable List<Sort> orderBy,
                      @Nullable Integer limit, @Nullable String cursor) {
    this(table, from, to, filters, groupBy, metrics, orderBy, limit, cursor, null, null);
  }

  public LogQuerySpec(String table, @Nullable String from, @Nullable String to, @Nullable List<Filter> filters,
                      @Nullable List<String> groupBy, @Nullable List<String> metrics, @Nullable List<Sort> orderBy,
                      @Nullable Integer limit, @Nullable String cursor, @Nullable List<Having> having) {
    this(table, from, to, filters, groupBy, metrics, orderBy, limit, cursor, having, null);
  }

  /**
   * One predicate. {@code vals} is used by {@code in}/{@code notin}/{@code between}, {@code val} by
   * everything else; {@code isnull}/{@code notnull} need neither.
   */
  public record Filter(String col, String op, @Schema(nullable = true) @Nullable String val, @ArraySchema(arraySchema = @Schema(nullable = true)) @Nullable List<String> vals) {
  }

  /**
   * Sort key: a dimension key in raw mode, or a dimension/metric key ("count", "sum:duration") in
   * grouped mode. {@code dir} is asc|desc (default desc).
   */
  public record Sort(String key, String dir) {
  }

  /**
   * A post-aggregation threshold on one of the requested metrics — the "only groups with more than k"
   * half of a pattern query (e.g. the N+1 detector: group by (globalRequestId, runnableHash) having
   * count &gt; 5). {@code op} is gt|gte|lt|lte|eq|ne.
   */
  public record Having(String key, String op, String val) {
  }

  /**
   * Derived, not part of the wire contract. Jackson picks up bean-style accessors on a record, so
   * without this the catalog served a {@code "grouped"} field that the same endpoint then refused
   * as an unknown property — the boards page POSTs the spec it was given straight back, so every
   * board answered 400.
   */
  @JsonIgnore
  public boolean isGrouped() {
    return groupBy != null && !groupBy.isEmpty();
  }
}
