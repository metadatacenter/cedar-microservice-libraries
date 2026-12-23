package org.metadatacenter.server.logging.query;

import org.metadatacenter.server.logging.dao.LogSqlTime;
import org.metadatacenter.server.logging.query.LogQueryColumns.ColumnDef;
import org.metadatacenter.server.logging.query.LogQueryColumns.Kind;
import org.metadatacenter.server.logging.query.LogQueryColumns.MeasureDef;
import org.metadatacenter.server.logging.query.LogQueryColumns.TableDef;
import org.metadatacenter.server.logging.query.LogQueryColumns.ValType;
import org.metadatacenter.server.logging.query.LogQueryResults.ColumnMeta;
import org.metadatacenter.server.logging.query.LogQueryResults.ColumnType;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Translates a {@link LogQuerySpec} into parameterized MySQL. Pure function, no session — that is the
 * point: the whole SQL-generation contract is unit-testable without a database, and it is the only
 * place SQL text is assembled.
 * <p>
 * Safety model: identifiers and expressions come exclusively from {@link LogQueryColumns}; every
 * caller-supplied value becomes a named bind parameter. Nothing from the request body is ever
 * concatenated into SQL.
 * <p>
 * Two shapes are emitted (see {@code LOG-EXPLORER-UI-PLAN.md} §3):
 * <ul>
 *   <li><b>raw</b> ({@code groupBy} and {@code metrics} both empty) — the display columns, newest
 *       first, keyset-paged on (timeColumn, id) so page N costs the same as page 1.</li>
 *   <li><b>grouped</b> — GROUP BY the requested dimensions with the requested metrics. When a
 *       percentile is asked for, the query is wrapped: an inner SELECT adds
 *       {@code ROW_NUMBER()/COUNT() OVER (PARTITION BY dims)} and the outer picks the
 *       ceil(p·n)-th row. MySQL 8 has no PERCENTILE_CONT, and this is exact rather than
 *       histogram-approximate.</li>
 * </ul>
 */
public final class LogQueryBuilder {

  public static final int DEFAULT_LIMIT = 100;
  public static final int MAX_RAW_LIMIT = 2000;
  public static final int MAX_GROUPED_LIMIT = 500;
  /** Guard against an accidentally unbounded scan; raw retention is 30d anyway. */
  public static final int MAX_SPAN_DAYS = 400;
  /** Mirrors LatencyHistogram.BUCKETS; the merged h0..h14 columns trail a rollup percentile query. */
  private static final int HISTOGRAM_BUCKETS = 15;
  private static final Duration DEFAULT_SPAN = Duration.ofHours(24);

  private static final Set<String> OPS = Set.of(
      "eq", "ne", "in", "notin", "like", "notlike", "startswith", "gte", "lte", "between", "isnull", "notnull");
  private static final Set<String> PERCENTILES = Set.of("p50", "p90", "p95", "p99");
  private static final Set<String> PLAIN_AGGS = Set.of("sum", "avg", "min", "max");

  private LogQueryBuilder() {
  }

  /**
   * SQL plus everything the DAO and the UI need to interpret the result.
   *
   * @param sqlValueCount        how many leading result cells map 1:1 to {@code columns}. On the rollup
   *                             source the trailing 15 cells are the merged histogram, which the DAO
   *                             turns into the remaining percentile columns — they have no SQL column
   *                             of their own.
   * @param percentileFractions  the percentiles to read out of that histogram, in column order
   * @param approximate          true when any value came from the histogram rather than the rows
   */
  public record BuiltQuery(String sql,
                           Map<String, Object> params,
                           List<ColumnMeta> columns,
                           TableDef table,
                           boolean grouped,
                           boolean keysetPageable,
                           int limit,
                           Instant from,
                           Instant to,
                           List<String> notes,
                           int sqlValueCount,
                           List<Double> percentileFractions,
                           boolean approximate) {

    /** Raw-source queries map every column to a SQL cell and are always exact. */
    public BuiltQuery(String sql, Map<String, Object> params, List<ColumnMeta> columns, TableDef table,
                      boolean grouped, boolean keysetPageable, int limit, Instant from, Instant to,
                      List<String> notes) {
      this(sql, params, columns, table, grouped, keysetPageable, limit, from, to, notes,
          columns.size(), List.of(), false);
    }
  }

  /** A parsed metric: {@code count}, {@code sum:duration}, {@code p95:handlerDuration}, … */
  private record Metric(String key, String fn, @Nullable String col) {
  }

  private record Cursor(Instant ts, long id) {
  }

  // ---- entry point -------------------------------------------------------------------------------

  public static BuiltQuery build(LogQuerySpec spec) {
    if (spec == null) {
      throw new IllegalArgumentException("Missing query spec.");
    }
    TableDef table = LogQueryColumns.table(spec.table(), spec.source());

    Instant to = spec.to() == null ? Instant.now() : parseInstant(spec.to(), "to");
    Instant from = spec.from() == null ? to.minus(DEFAULT_SPAN) : parseInstant(spec.from(), "from");
    if (!from.isBefore(to)) {
      throw new IllegalArgumentException("'from' must be before 'to' (got from=" + from + ", to=" + to + ").");
    }
    if (Duration.between(from, to).toDays() > MAX_SPAN_DAYS) {
      throw new IllegalArgumentException("Range too wide: " + Duration.between(from, to).toDays()
          + " days, maximum is " + MAX_SPAN_DAYS + ". Narrow the range.");
    }

    List<String> notes = new ArrayList<>();
    Map<String, Object> params = new LinkedHashMap<>();
    params.put("from", LogSqlTime.bind(from));
    params.put("to", LogSqlTime.bind(to));

    StringBuilder where = new StringBuilder(table.timeColumn() + " >= :from AND " + table.timeColumn() + " < :to");
    appendFilters(spec, table, where, params, notes);

    // Metrics without groupBy is the totals shape (one row, no GROUP BY) — that is what the KPI tiles
    // on a board are. Only a spec with neither is a raw-row query.
    boolean aggregate = spec.isGrouped() || (spec.metrics() != null && !spec.metrics().isEmpty());
    return aggregate
        ? grouped(spec, table, where.toString(), params, from, to, notes)
        : raw(spec, table, where, params, from, to, notes);
  }

  // ---- raw rows ----------------------------------------------------------------------------------

  private static BuiltQuery raw(LogQuerySpec spec, TableDef table, StringBuilder where,
                                Map<String, Object> params, Instant from, Instant to, List<String> notes) {
    if (table.rollup()) {
      throw new IllegalArgumentException("The rollup source has no raw rows — it stores hourly "
          + "aggregates. Add groupBy/metrics, or switch source to 'raw'.");
    }
    if (spec.having() != null && !spec.having().isEmpty()) {
      throw new IllegalArgumentException(
          "Having needs metrics; it filters aggregated groups, not raw rows.");
    }
    int limit = boundedLimit(spec.limit(), MAX_RAW_LIMIT, "A raw query");

    // Custom sort and keyset paging are mutually exclusive: the cursor only means something under the
    // (time, id) ordering it was produced by.
    boolean defaultSort = spec.orderBy() == null || spec.orderBy().isEmpty();
    if (!defaultSort && spec.cursor() != null) {
      throw new IllegalArgumentException(
          "A cursor is only valid with the default sort; drop orderBy to page, or drop the cursor to sort.");
    }
    if (spec.cursor() != null) {
      Cursor cursor = parseCursor(spec.cursor());
      where.append(" AND (").append(table.timeColumn()).append(" < :curTs OR (")
          .append(table.timeColumn()).append(" = :curTs AND ").append(table.idColumn()).append(" < :curId))");
      params.put("curTs", LogSqlTime.bind(cursor.ts()));
      params.put("curId", cursor.id());
    }

    List<ColumnMeta> columns = new ArrayList<>();
    StringBuilder select = new StringBuilder("SELECT ").append(table.idColumn()).append(" AS `_id`");
    columns.add(new ColumnMeta("_id", "Row id", ColumnType.NUMBER, "internal, used for paging"));
    for (String key : table.rowColumns()) {
      ColumnDef def = table.column(key);
      select.append(", ").append(def.selectSql()).append(" AS ").append(quote(key));
      columns.add(meta(key, def));
    }

    String order;
    if (defaultSort) {
      order = table.timeColumn() + " DESC, " + table.idColumn() + " DESC";
    } else {
      order = orderClause(spec, table, Set.of(), List.of(), true);
      notes.add("Custom sort in raw mode: paging is disabled (no cursor is returned).");
    }

    String sql = select + " FROM " + table.sqlTable() + " WHERE " + where + " ORDER BY " + order + " LIMIT :lim";
    params.put("lim", limit);
    return new BuiltQuery(sql, params, columns, table, false, defaultSort, limit, from, to, notes);
  }

  // ---- grouped / pivot ---------------------------------------------------------------------------

  private static BuiltQuery grouped(LogQuerySpec spec, TableDef table, String where,
                                    Map<String, Object> params, Instant from, Instant to, List<String> notes) {
    // groupBy may be null/empty — that is the totals shape (metrics over the whole range, one row)
    List<String> dims = spec.groupBy() == null
        ? new ArrayList<>() : new ArrayList<>(new LinkedHashSet<>(spec.groupBy()));
    for (String key : dims) {
      if (key == null || key.isBlank()) {
        throw new IllegalArgumentException("Empty groupBy column.");
      }
      ColumnDef def = table.column(key);
      if (!def.groupable()) {
        throw new IllegalArgumentException("Column '" + key + "' is " + def.kind()
            + " and cannot be grouped." + (def.kind() == Kind.TIME ? " Group by tsMinute/tsHour/tsDay instead." : "")
            + (def.kind() == Kind.TEXT ? " It is a LONGTEXT; filter it instead." : ""));
      }
    }

    List<Metric> metrics = parseMetrics(spec.metrics(), table);
    int limit = groupedLimit(spec.limit());

    // On the rollup source percentiles come from the merged histogram and are computed in Java, so
    // they are not SQL columns at all; everything else aggregates in SQL as usual.
    List<Metric> sqlMetrics = new ArrayList<>();
    List<Metric> histMetrics = new ArrayList<>();
    for (Metric m : metrics) {
      if (table.rollup() && PERCENTILES.contains(m.fn())) {
        histMetrics.add(m);
      } else {
        sqlMetrics.add(m);
      }
    }
    validateHistogramMetrics(table, histMetrics);
    if (sqlMetrics.isEmpty()) {
      sqlMetrics.add(new Metric("count", "count", null));   // always need at least one SQL measure
    }

    List<String> pctCols = new ArrayList<>();
    for (Metric m : sqlMetrics) {
      if (PERCENTILES.contains(m.fn()) && !pctCols.contains(m.col())) {
        pctCols.add(m.col());
      }
    }

    List<ColumnMeta> columns = new ArrayList<>();
    for (String key : dims) {
      columns.add(meta(key, table.column(key)));
    }
    for (Metric m : sqlMetrics) {
      columns.add(metricMeta(m, table));
    }
    int sqlValueCount = columns.size();
    List<Double> fractions = new ArrayList<>();
    for (Metric m : histMetrics) {
      columns.add(metricMeta(m, table));
      fractions.add(Integer.parseInt(m.fn().substring(1)) / 100.0);
    }

    String sql = pctCols.isEmpty()
        ? flatGrouped(table, dims, sqlMetrics, where, limit, !histMetrics.isEmpty())
        : windowedGrouped(table, dims, sqlMetrics, pctCols, where, limit);
    if (!pctCols.isEmpty()) {
      notes.add("Percentiles are exact (window function over the raw rows), not histogram estimates.");
    }
    if (!histMetrics.isEmpty()) {
      notes.add("Percentiles are approximate: interpolated from the 15-bucket rollup histogram.");
    }
    if (table.rollup()) {
      notes.add("Rollup source: hourly grain, so sub-hour ranges are rounded to the hours they touch.");
    }

    String order = orderClause(spec, table, metricKeys(sqlMetrics), dims, false);
    sql = sql.replace("/*HAVING*/", havingClause(spec, metricKeys(sqlMetrics), params))
        .replace("/*ORDER*/", order);
    params.put("lim", limit);
    return new BuiltQuery(sql, params, columns, table, true, false, limit, from, to, notes,
        sqlValueCount, List.copyOf(fractions), !histMetrics.isEmpty());
  }

  /**
   * A rollup row carries exactly one histogram, so every percentile in a query has to describe the
   * same measure — and that measure has to be one the aggregator actually folded a histogram for.
   */
  private static void validateHistogramMetrics(TableDef table, List<Metric> histMetrics) {
    String target = null;
    for (Metric m : histMetrics) {
      if (!table.measure(m.col()).histogram()) {
        throw new IllegalArgumentException("No rollup histogram for '" + m.col()
            + "', so percentiles are unavailable on it. Use sum/min/max, or query the raw source.");
      }
      if (target == null) {
        target = m.col();
      } else if (!target.equals(m.col())) {
        throw new IllegalArgumentException("Percentiles on the rollup source must all describe the same "
            + "column (a rollup row stores one histogram); got '" + target + "' and '" + m.col() + "'.");
      }
    }
  }

  /** No SQL percentiles: aggregate straight over the table, optionally merging the histogram too. */
  private static String flatGrouped(TableDef table, List<String> dims, List<Metric> metrics,
                                    String where, int limit, boolean withHistogram) {
    StringBuilder select = new StringBuilder("SELECT ");
    for (String key : dims) {
      select.append(table.column(key).selectSql()).append(" AS ").append(quote(key)).append(", ");
    }
    appendMetricExprs(select, metrics, table, null);
    if (withHistogram) {
      // Merging histograms is a column-wise SUM; the interpolation happens in Java (LatencyHistogram).
      for (int i = 0; i < HISTOGRAM_BUCKETS; i++) {
        select.append(", SUM(h").append(i).append(")");
      }
    }

    StringBuilder sql = new StringBuilder(select).append(" FROM ").append(table.sqlTable())
        .append(" WHERE ").append(where);
    if (!dims.isEmpty()) {
      sql.append(" GROUP BY ");
      for (int i = 0; i < dims.size(); i++) {
        sql.append(i == 0 ? "" : ", ").append(table.column(dims.get(i)).selectSql());
      }
    }
    return sql.append("/*HAVING*/ ORDER BY /*ORDER*/ LIMIT :lim").toString();
  }

  /**
   * With percentiles: the inner SELECT ranks every row inside its group, the outer picks the
   * ceil(p·n)-th. One ROW_NUMBER/COUNT pair per distinct percentile target column.
   */
  private static String windowedGrouped(TableDef table, List<String> dims, List<Metric> metrics,
                                        List<String> pctCols, String where, int limit) {
    String partition = partitionClause(table, dims);

    StringBuilder inner = new StringBuilder("SELECT ");
    for (String key : dims) {
      inner.append(table.column(key).selectSql()).append(" AS ").append(quote(key)).append(", ");
    }
    // every column any metric touches must survive into the derived table
    Set<String> carried = new LinkedHashSet<>();
    for (Metric m : metrics) {
      if (m.col() != null) {
        carried.add(m.col());
      }
    }
    for (String col : carried) {
      inner.append(table.column(col).sql()).append(" AS ").append(quote(valAlias(col))).append(", ");
    }
    for (int i = 0; i < pctCols.size(); i++) {
      String col = pctCols.get(i);
      String colSql = table.column(col).sql();
      inner.append("ROW_NUMBER() OVER (").append(partition).append(" ORDER BY ").append(colSql)
          .append(") AS ").append(quote(rnAlias(col))).append(", ")
          .append("COUNT(*) OVER (").append(partition).append(") AS ").append(quote(cntAlias(col)))
          .append(i == pctCols.size() - 1 ? "" : ", ");
    }
    inner.append(" FROM ").append(table.sqlTable()).append(" WHERE ").append(where);

    StringBuilder outer = new StringBuilder("SELECT ");
    for (String key : dims) {
      outer.append(quote(key)).append(", ");
    }
    appendMetricExprs(outer, metrics, table, LogQueryBuilder::valAlias);

    outer.append(" FROM (").append(inner).append(") `x`");
    if (!dims.isEmpty()) {
      outer.append(" GROUP BY ");
      for (int i = 0; i < dims.size(); i++) {
        outer.append(i == 0 ? "" : ", ").append(quote(dims.get(i)));
      }
    }
    return outer.append("/*HAVING*/ ORDER BY /*ORDER*/ LIMIT :lim").toString();
  }

  private static String partitionClause(TableDef table, List<String> dims) {
    if (dims.isEmpty()) {
      return "";
    }
    StringBuilder sb = new StringBuilder("PARTITION BY ");
    for (int i = 0; i < dims.size(); i++) {
      sb.append(i == 0 ? "" : ", ").append(table.column(dims.get(i)).sql());
    }
    return sb.toString();
  }

  /**
   * Emit the metric select list. {@code ref} maps a column key to how it is referenced: null means
   * "use the table expression" (flat mode), otherwise the carried alias (windowed mode).
   */
  private static void appendMetricExprs(StringBuilder select, List<Metric> metrics, TableDef table,
                                        java.util.function.@Nullable Function<String, String> ref) {
    for (int i = 0; i < metrics.size(); i++) {
      Metric m = metrics.get(i);
      String colRef = m.col() == null ? null : (ref == null ? table.column(m.col()).sql() : quote(ref.apply(m.col())));
      String expr;
      if (table.rollup()) {
        expr = rollupMetricExpr(table, m);
      } else if ("count".equals(m.fn())) {
        expr = "COUNT(*)";
      } else if ("distinct".equals(m.fn())) {
        expr = "COUNT(DISTINCT " + colRef + ")";
      } else if (PLAIN_AGGS.contains(m.fn())) {
        expr = m.fn().toUpperCase(Locale.ROOT) + "(" + colRef + ")";
      } else {
        // percentile: only reachable in windowed mode, where rn/cnt aliases exist
        double p = Integer.parseInt(m.fn().substring(1)) / 100.0;
        expr = "MAX(CASE WHEN " + quote(rnAlias(m.col())) + " = GREATEST(1, CEIL(" + p + " * "
            + quote(cntAlias(m.col())) + ")) THEN " + colRef + " END)";
      }
      select.append(expr).append(" AS ").append(quote(sqlAlias(m.key())))
          .append(i == metrics.size() - 1 ? "" : ", ");
    }
  }

  // ---- filters -----------------------------------------------------------------------------------

  private static void appendFilters(LogQuerySpec spec, TableDef table, StringBuilder where,
                                    Map<String, Object> params, List<String> notes) {
    if (spec.filters() == null) {
      return;
    }
    int n = 0;
    for (LogQuerySpec.Filter f : spec.filters()) {
      if (f == null || f.col() == null) {
        throw new IllegalArgumentException("Filter is missing 'col'.");
      }
      ColumnDef def = table.column(f.col());
      String op = f.op() == null ? "eq" : f.op().toLowerCase(Locale.ROOT);
      if (!OPS.contains(op)) {
        throw new IllegalArgumentException("Unknown filter op '" + op + "'. Expected one of: "
            + String.join(", ", new java.util.TreeSet<>(OPS)));
      }
      String sql = def.sql();
      String p = "f" + n++;

      switch (op) {
        case "isnull" -> where.append(" AND ").append(sql).append(" IS NULL");
        case "notnull" -> where.append(" AND ").append(sql).append(" IS NOT NULL");
        case "in", "notin" -> {
          List<String> vals = requireVals(f, op);
          where.append(" AND ").append(sql).append("notin".equals(op) ? " NOT IN (" : " IN (");
          for (int i = 0; i < vals.size(); i++) {
            String pi = p + "_" + i;
            where.append(i == 0 ? "" : ", ").append(":").append(pi);
            params.put(pi, coerce(def, vals.get(i)));
          }
          where.append(")");
        }
        case "between" -> {
          List<String> vals = requireVals(f, op);
          if (vals.size() != 2) {
            throw new IllegalArgumentException("Op 'between' needs exactly 2 values, got " + vals.size() + ".");
          }
          where.append(" AND ").append(sql).append(" BETWEEN :").append(p).append("_lo AND :").append(p).append("_hi");
          params.put(p + "_lo", coerce(def, vals.get(0)));
          params.put(p + "_hi", coerce(def, vals.get(1)));
        }
        case "like", "notlike" -> {
          where.append(" AND ").append(sql).append("notlike".equals(op) ? " NOT LIKE :" : " LIKE :").append(p);
          params.put(p, "%" + requireVal(f, op) + "%");
          if (def.kind() != Kind.TEXT) {
            notes.add("Leading-wildcard LIKE on '" + f.col() + "' cannot use an index; consider 'startswith' or a facet.");
          }
        }
        case "startswith" -> {
          where.append(" AND ").append(sql).append(" LIKE :").append(p);
          params.put(p, requireVal(f, op) + "%");
        }
        default -> {
          String cmp = switch (op) {
            case "eq" -> " = :";
            case "ne" -> " <> :";
            case "gte" -> " >= :";
            case "lte" -> " <= :";
            default -> throw new IllegalStateException("unreachable op " + op);
          };
          where.append(" AND ").append(sql).append(cmp).append(p);
          params.put(p, coerce(def, requireVal(f, op)));
        }
      }
    }
  }

  /**
   * The same logical metric against pre-folded columns: a rollup row already holds the sum, the min,
   * the max and the count for its key, so {@code sum:handlerDuration} is {@code SUM(sumHandlerNanos)}
   * and {@code max:handlerDuration} is {@code MAX(maxHandlerNanos)} — folding folded values again.
   */
  private static String rollupMetricExpr(TableDef table, Metric m) {
    if ("count".equals(m.fn())) {
      return table.countExpr();
    }
    if ("distinct".equals(m.fn())) {
      throw new IllegalArgumentException("distinct:" + m.col() + " needs row-level data; the rollup "
          + "source has already folded rows away. Query the raw source for distinct counts.");
    }
    MeasureDef measure = table.measure(m.col());
    return switch (m.fn()) {
      case "sum" -> "SUM(" + measure.sumCol() + ")";
      case "min" -> requireBound(measure.minCol(), m, "min") ;
      case "max" -> requireBound(measure.maxCol(), m, "max");
      // the rollup keeps a total and a count, so the mean is exact even though percentiles are not
      case "avg" -> "SUM(" + measure.sumCol() + ") / NULLIF(" + table.countExpr() + ", 0)";
      default -> throw new IllegalArgumentException(
          "Metric '" + m.key() + "' is not available on the rollup source.");
    };
  }

  private static String requireBound(@Nullable String col, Metric m, String fn) {
    if (col == null) {
      throw new IllegalArgumentException("The rollup does not keep a " + fn + " for '" + m.col()
          + "' — only a running total. Use sum/avg, or query the raw source.");
    }
    return fn.toUpperCase(Locale.ROOT) + "(" + col + ")";
  }

  // ---- having ------------------------------------------------------------------------------------

  /**
   * Post-aggregation thresholds on the requested metrics. This is what makes pattern boards possible
   * without bespoke SQL — the N+1 detector is "group by (globalRequestId, runnableHash) having count
   * &gt; 5". The key must be one of the metrics actually selected, since HAVING references its alias.
   */
  private static String havingClause(LogQuerySpec spec, Set<String> metricKeys, Map<String, Object> params) {
    if (spec.having() == null || spec.having().isEmpty()) {
      return "";
    }
    StringBuilder sb = new StringBuilder(" HAVING ");
    int n = 0;
    for (LogQuerySpec.Having h : spec.having()) {
      if (h == null || h.key() == null) {
        throw new IllegalArgumentException("Having entry is missing 'key'.");
      }
      if (!metricKeys.contains(h.key())) {
        throw new IllegalArgumentException("Cannot filter on '" + h.key()
            + "': having must reference one of the requested metrics (" + String.join(", ", metricKeys) + ").");
      }
      String op = h.op() == null ? "gt" : h.op().toLowerCase(Locale.ROOT);
      String cmp = switch (op) {
        case "gt" -> " > :";
        case "gte" -> " >= :";
        case "lt" -> " < :";
        case "lte" -> " <= :";
        case "eq" -> " = :";
        case "ne" -> " <> :";
        default -> throw new IllegalArgumentException(
            "Unknown having op '" + op + "'. Expected one of: eq, gt, gte, lt, lte, ne.");
      };
      if (h.val() == null) {
        throw new IllegalArgumentException("Having on '" + h.key() + "' needs 'val'.");
      }
      String p = "h" + n;
      sb.append(n++ == 0 ? "" : " AND ").append(quote(sqlAlias(h.key()))).append(cmp).append(p);
      params.put(p, parseNumber(h.val(), h.key()));
    }
    return sb.toString();
  }

  // ---- ordering ----------------------------------------------------------------------------------

  /**
   * Raw mode sorts by the column expression (the select list only aliases the display columns, so an
   * alias is not guaranteed to exist); grouped mode sorts by alias, and the key must therefore be one
   * of the requested metrics or grouped dimensions — anything else has no alias to order by.
   */
  private static String orderClause(LogQuerySpec spec, TableDef table, Set<String> metricKeys,
                                    List<String> dims, boolean raw) {
    if (spec.orderBy() == null || spec.orderBy().isEmpty()) {
      return raw
          ? table.timeColumn() + " DESC, " + table.idColumn() + " DESC"
          : quote(sqlAlias(metricKeys.iterator().next())) + " DESC";
    }
    StringBuilder sb = new StringBuilder();
    int i = 0;
    for (LogQuerySpec.Sort s : spec.orderBy()) {
      if (s == null || s.key() == null) {
        throw new IllegalArgumentException("Sort entry is missing 'key'.");
      }
      String term;
      if (raw) {
        term = table.column(s.key()).sql();
      } else if (metricKeys.contains(s.key()) || dims.contains(s.key())) {
        term = quote(sqlAlias(s.key()));
      } else {
        throw new IllegalArgumentException("Cannot sort by '" + s.key()
            + "': in grouped mode order by one of the requested metrics (" + String.join(", ", metricKeys)
            + ") or grouped dimensions (" + String.join(", ", dims) + ").");
      }
      boolean desc = s.dir() == null || !"asc".equalsIgnoreCase(s.dir());
      sb.append(i++ == 0 ? "" : ", ").append(term).append(desc ? " DESC" : " ASC");
    }
    return sb.toString();
  }

  // ---- metrics -----------------------------------------------------------------------------------

  private static List<Metric> parseMetrics(@Nullable List<String> raw, TableDef table) {
    List<String> keys = (raw == null || raw.isEmpty()) ? List.of("count") : raw;
    List<Metric> out = new ArrayList<>();
    Set<String> seen = new LinkedHashSet<>();
    for (String key : keys) {
      if (key == null || key.isBlank()) {
        throw new IllegalArgumentException("Empty metric.");
      }
      String k = key.trim();
      // the function is read without case and MySQL compares aliases without case, so "SUM:x" repeats "sum:x"
      int fnEnd = k.indexOf(':') < 0 ? k.length() : k.indexOf(':');
      if (!seen.add(k.substring(0, fnEnd).toLowerCase(Locale.ROOT) + k.substring(fnEnd))) {
        continue;
      }
      if ("count".equalsIgnoreCase(k)) {
        out.add(new Metric("count", "count", null));
        continue;
      }
      int colon = k.indexOf(':');
      if (colon < 0) {
        throw new IllegalArgumentException("Malformed metric '" + k
            + "'. Expected 'count' or '<fn>:<column>' where fn is distinct|sum|avg|min|max|p50|p90|p95|p99.");
      }
      String fn = k.substring(0, colon).toLowerCase(Locale.ROOT);
      String col = k.substring(colon + 1);
      ColumnDef def = table.column(col);
      if ("distinct".equals(fn)) {
        if (def.kind() == Kind.TEXT) {
          throw new IllegalArgumentException("distinct on '" + col + "' is not allowed (LONGTEXT).");
        }
      } else if (PLAIN_AGGS.contains(fn) || PERCENTILES.contains(fn)) {
        if (!def.aggregatable()) {
          throw new IllegalArgumentException("Column '" + col + "' is " + def.kind()
              + " and cannot be used with '" + fn + "'. Numeric columns only.");
        }
      } else {
        throw new IllegalArgumentException("Unknown metric function '" + fn + "' in '" + k + "'.");
      }
      out.add(new Metric(k, fn, col));
    }
    return out;
  }

  private static Set<String> metricKeys(List<Metric> metrics) {
    Set<String> keys = new LinkedHashSet<>();
    for (Metric m : metrics) {
      keys.add(m.key());
    }
    return keys;
  }

  // ---- cursors -----------------------------------------------------------------------------------

  public static String formatCursor(Instant ts, long id) {
    return ts.toString() + "," + id;
  }

  private static Cursor parseCursor(String cursor) {
    int comma = cursor.lastIndexOf(',');
    if (comma <= 0) {
      throw new IllegalArgumentException("Malformed cursor '" + cursor + "'. Expected '<iso-instant>,<id>'.");
    }
    try {
      return new Cursor(Instant.parse(cursor.substring(0, comma)), Long.parseLong(cursor.substring(comma + 1)));
    } catch (DateTimeParseException | NumberFormatException e) {
      throw new IllegalArgumentException("Malformed cursor '" + cursor + "'. Expected '<iso-instant>,<id>'.");
    }
  }

  // ---- helpers -----------------------------------------------------------------------------------

  private static ColumnMeta meta(String key, ColumnDef def) {
    return new ColumnMeta(key, def.label(), uiType(def), def.note());
  }

  private static ColumnMeta metricMeta(Metric m, TableDef table) {
    if (m.col() == null) {
      return new ColumnMeta(m.key(), "Count", ColumnType.NUMBER, null);
    }
    ColumnDef def = table.column(m.col());
    boolean nanos = "nanos".equals(def.note()) && !"distinct".equals(m.fn());
    String label = switch (m.fn()) {
      case "distinct" -> "Distinct " + def.label().toLowerCase(Locale.ROOT);
      case "sum" -> "Total " + def.label().toLowerCase(Locale.ROOT);
      case "avg" -> "Avg " + def.label().toLowerCase(Locale.ROOT);
      case "min" -> "Min " + def.label().toLowerCase(Locale.ROOT);
      case "max" -> "Max " + def.label().toLowerCase(Locale.ROOT);
      default -> m.fn() + " " + def.label().toLowerCase(Locale.ROOT);
    };
    return new ColumnMeta(m.key(), label, nanos ? ColumnType.NANOS : ColumnType.NUMBER, def.note());
  }

  private static ColumnType uiType(ColumnDef def) {
    return switch (def.kind()) {
      case NUM -> "nanos".equals(def.note()) ? ColumnType.NANOS : ColumnType.NUMBER;
      case TIME -> ColumnType.TIMESTAMP;
      case TEXT -> ColumnType.TEXT;
      case DIM -> def.type() == ValType.LONG ? ColumnType.NUMBER : ColumnType.STRING;
    };
  }

  private static @Nullable Object coerce(ColumnDef def, String value) {
    if (value == null) {
      throw new IllegalArgumentException("Null value for column '" + def.key() + "'.");
    }
    return switch (def.type()) {
      case STRING -> value;
      case LONG -> parseLong(value, def.key());
      case TIMESTAMP -> LogSqlTime.bind(parseInstant(value, def.key()));
    };
  }

  /** Metric thresholds may be fractional (avg, a ratio), so accept both. */
  private static Number parseNumber(String value, String what) {
    try {
      String v = value.trim();
      return v.indexOf('.') >= 0 ? (Number) Double.valueOf(v) : (Number) Long.valueOf(v);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("Value '" + value + "' for '" + what + "' is not a number.");
    }
  }

  private static long parseLong(String value, String what) {
    try {
      return Long.parseLong(value.trim());
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("Value '" + value + "' for '" + what + "' is not a number.");
    }
  }

  private static Instant parseInstant(String value, String what) {
    try {
      return Instant.parse(value);
    } catch (DateTimeParseException e) {
      throw new IllegalArgumentException("Value '" + value + "' for '" + what
          + "' is not an ISO-8601 instant (e.g. 2026-07-31T12:00:00Z).");
    }
  }

  private static String requireVal(LogQuerySpec.Filter f, String op) {
    if (f.val() == null) {
      throw new IllegalArgumentException("Op '" + op + "' on '" + f.col() + "' needs 'val'.");
    }
    return f.val();
  }

  private static List<String> requireVals(LogQuerySpec.Filter f, String op) {
    if (f.vals() == null || f.vals().isEmpty()) {
      throw new IllegalArgumentException("Op '" + op + "' on '" + f.col() + "' needs a non-empty 'vals'.");
    }
    return f.vals();
  }

  /**
   * A limit outside 1 to {@code max} is refused rather than adjusted, as an offset-paged listing
   * refuses one, so a caller never mistakes a shortened answer for the one it asked for. An absent
   * limit takes {@link #DEFAULT_LIMIT}.
   */
  private static int boundedLimit(@Nullable Integer limit, int max, String what) {
    if (limit == null) {
      return Math.min(DEFAULT_LIMIT, max);
    }
    if (limit < 1 || limit > max) {
      throw new IllegalArgumentException(what + " returns 1 to " + max + " rows; 'limit' was " + limit + ".");
    }
    return limit;
  }

  /** A grouped result is one page of at most {@link #MAX_GROUPED_LIMIT} rows. */
  private static int groupedLimit(@Nullable Integer limit) {
    return boundedLimit(limit, MAX_GROUPED_LIMIT, "A grouped query");
  }

  /**
   * Aliases are backticked because some keys collide with SQL keywords ("count", "status").
   * <p>
   * A colon must never survive into the SQL text — not even inside backticks or a string literal.
   * These queries run as Hibernate <em>native</em> queries, and Hibernate scans the text for
   * {@code :name} parameters before MySQL sees it, so a colon in an alias becomes a phantom bind
   * parameter and the query fails with "Named parameter not bound". Bind parameters are the only
   * legitimate colons here.
   */
  private static String quote(String alias) {
    if (alias.indexOf('`') >= 0 || alias.indexOf(':') >= 0) {
      throw new IllegalArgumentException("Illegal alias '" + alias + "'.");
    }
    return "`" + alias + "`";
  }

  /**
   * The SQL alias for a metric. The public key keeps its readable "fn:column" form in the response
   * columns (rows are assembled positionally, so the two need not match) while the SQL alias is
   * colon-free — see {@link #quote(String)}.
   */
  private static String sqlAlias(String metricKey) {
    return metricKey.replace(':', '_');
  }

  private static String valAlias(String col) {
    return "v_" + col;
  }

  private static String rnAlias(@Nullable String col) {
    return "rn_" + col;
  }

  private static String cntAlias(@Nullable String col) {
    return "cnt_" + col;
  }
}
