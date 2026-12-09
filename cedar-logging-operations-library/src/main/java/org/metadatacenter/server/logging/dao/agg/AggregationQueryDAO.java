package org.metadatacenter.server.logging.dao.agg;

import io.dropwizard.hibernate.AbstractDAO;
import org.hibernate.SessionFactory;
import org.metadatacenter.server.logging.agg.AggQueryResults.CypherStat;
import org.metadatacenter.server.logging.agg.AggQueryResults.EndpointStat;
import org.metadatacenter.server.logging.agg.AggQueryResults.TimeBucket;
import org.metadatacenter.server.logging.agg.AggQueryResults.UsageTotals;
import org.metadatacenter.server.logging.agg.AggQueryResults.UserStat;
import org.metadatacenter.server.logging.agg.LatencyHistogram;
import org.metadatacenter.server.logging.dao.LogSqlTime;
import org.metadatacenter.server.logging.dbmodel.agg.AggRequestHourly;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Read-side queries over the hourly rollups. A date range is answered by SUMming the covered hour rows
 * (and the histogram bucket columns), then computing percentiles from the merged histogram in Java —
 * the merge-then-percentile contract. Timezone-day/week reports are just different [from,to) bounds the
 * caller supplies. Methods assume an active session (the resource is {@code @UnitOfWork}).
 * <p>
 * Times cross as text ({@link LogSqlTime}): {@code hourUtc} holds UTC wall-clock, and a {@code Timestamp} would be
 * converted through the connection's Los Angeles zone, shifting every bound and every bucket.
 */
public class AggregationQueryDAO extends AbstractDAO<AggRequestHourly> {

  private static final int NB = LatencyHistogram.BUCKETS;
  private static final String SUM_H = sumH();          // "SUM(h0), SUM(h1), ... SUM(h14)"

  public AggregationQueryDAO(SessionFactory factory) {
    super(factory);
  }

  private static String sumH() {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < NB; i++) {
      sb.append(i == 0 ? "" : ", ").append("SUM(h").append(i).append(")");
    }
    return sb.toString();
  }

  // ---- endpoints ---------------------------------------------------------------------------------

  public List<EndpointStat> endpointBreakdown(Instant from, Instant to, int limit) {
    return endpointBreakdown(from, to, limit, 0);
  }

  /** A page of endpoints by request volume. The grouping columns break ties, so pages are stable. */
  public List<EndpointStat> endpointBreakdown(Instant from, Instant to, int limit, int offset) {
    String sql = "SELECT systemComponentName, className, methodName, httpMethod, "
        + "SUM(reqCount), SUM(errorCount), MAX(maxHandlerNanos), " + SUM_H + " "
        + "FROM agg_request_hourly WHERE hourUtc >= :from AND hourUtc < :to "
        + "GROUP BY systemComponentName, className, methodName, httpMethod "
        + "ORDER BY SUM(reqCount) DESC, systemComponentName, className, methodName, httpMethod "
        + "LIMIT :lim OFFSET :off";
    List<EndpointStat> out = new ArrayList<>();
    for (Object[] r : rows(sql, from, to, limit, offset)) {
      long[] h = readHist(r, 7);
      out.add(new EndpointStat(str(r[0]), str(r[1]), str(r[2]), str(r[3]), num(r[4]), num(r[5]),
          LatencyHistogram.percentileNanos(h, 0.50), LatencyHistogram.percentileNanos(h, 0.95),
          LatencyHistogram.percentileNanos(h, 0.99), num(r[6])));
    }
    return out;
  }

  // ---- cypher ------------------------------------------------------------------------------------

  public List<CypherStat> cypherBreakdown(Instant from, Instant to, int limit) {
    return cypherBreakdown(from, to, limit, 0);
  }

  /** A page of Cypher statements by execution count, with the grouping columns breaking ties. */
  public List<CypherStat> cypherBreakdown(Instant from, Instant to, int limit, int offset) {
    String sql = "SELECT c.operation, c.runnableHash, SUM(c.execCount), MAX(c.maxNanos), "
        + sumHPrefixed("c")
        // MAX, not ANY_VALUE: the log DB is MariaDB, which has never implemented ANY_VALUE.
        // Grouping is by runnableHash and the catalog holds one row per hash, so every row in a
        // group carries the same runnableSample and MAX returns exactly that value -- while also
        // satisfying ONLY_FULL_GROUP_BY on MySQL. Portable across both engines.
        + ", MAX(LEFT(cat.runnableSample, 2000)) "
        + "FROM agg_cypher_hourly c LEFT JOIN agg_cypher_query_catalog cat ON cat.runnableHash = c.runnableHash "
        + "WHERE c.hourUtc >= :from AND c.hourUtc < :to "
        + "GROUP BY c.operation, c.runnableHash ORDER BY SUM(c.execCount) DESC, c.operation, c.runnableHash "
        + "LIMIT :lim OFFSET :off";
    List<CypherStat> out = new ArrayList<>();
    for (Object[] r : rows(sql, from, to, limit, offset)) {
      long[] h = readHist(r, 4);
      String sample = str(r[4 + NB]);
      out.add(new CypherStat(str(r[0]), str(r[1]), sample, num(r[2]),
          LatencyHistogram.percentileNanos(h, 0.50), LatencyHistogram.percentileNanos(h, 0.95),
          LatencyHistogram.percentileNanos(h, 0.99), num(r[3])));
    }
    return out;
  }

  // ---- users / keys ------------------------------------------------------------------------------

  public List<UserStat> userBreakdown(Instant from, Instant to, int limit) {
    return userBreakdown(from, to, limit, 0);
  }

  /** A page of callers by request volume, with the grouping columns breaking ties. */
  public List<UserStat> userBreakdown(Instant from, Instant to, int limit, int offset) {
    String sql = "SELECT userId, authSource, apiKeyHash, SUM(reqCount), SUM(errorCount) "
        + "FROM agg_request_user_hourly WHERE hourUtc >= :from AND hourUtc < :to "
        + "GROUP BY userId, authSource, apiKeyHash ORDER BY SUM(reqCount) DESC, userId, authSource, apiKeyHash "
        + "LIMIT :lim OFFSET :off";
    List<UserStat> out = new ArrayList<>();
    for (Object[] r : rows(sql, from, to, limit, offset)) {
      out.add(new UserStat(str(r[0]), str(r[1]), str(r[2]), num(r[3]), num(r[4])));
    }
    return out;
  }

  // ---- counts ------------------------------------------------------------------------------------

  /** How many distinct endpoints the range covers: the total behind {@link #endpointBreakdown}. */
  public long countEndpoints(Instant from, Instant to) {
    return count("SELECT COUNT(*) FROM (SELECT 1 FROM agg_request_hourly WHERE hourUtc >= :from AND hourUtc < :to "
        + "GROUP BY systemComponentName, className, methodName, httpMethod) g", from, to);
  }

  /** How many distinct Cypher statements the range covers: the total behind {@link #cypherBreakdown}. */
  public long countCypherStatements(Instant from, Instant to) {
    return count("SELECT COUNT(*) FROM (SELECT 1 FROM agg_cypher_hourly WHERE hourUtc >= :from AND hourUtc < :to "
        + "GROUP BY operation, runnableHash) g", from, to);
  }

  /** How many distinct callers the range covers: the total behind {@link #userBreakdown}. */
  public long countUsers(Instant from, Instant to) {
    return count("SELECT COUNT(*) FROM (SELECT 1 FROM agg_request_user_hourly WHERE hourUtc >= :from AND hourUtc < :to "
        + "GROUP BY userId, authSource, apiKeyHash) g", from, to);
  }

  // ---- volume series -----------------------------------------------------------------------------

  public List<TimeBucket> volumeSeries(Instant from, Instant to) {
    String sql = "SELECT " + LogSqlTime.asText("hourUtc") + ", SUM(reqCount), SUM(errorCount) FROM agg_request_hourly "
        + "WHERE hourUtc >= :from AND hourUtc < :to GROUP BY hourUtc ORDER BY hourUtc";
    List<TimeBucket> out = new ArrayList<>();
    for (Object[] r : rows(sql, from, to, Integer.MAX_VALUE)) {
      out.add(new TimeBucket(LogSqlTime.iso(r[0]), num(r[1]), num(r[2])));
    }
    return out;
  }

  // ---- totals ------------------------------------------------------------------------------------

  public UsageTotals totals(Instant from, Instant to) {
    String sql = "SELECT SUM(reqCount), SUM(errorCount), " + SUM_H
        + " FROM agg_request_hourly WHERE hourUtc >= :from AND hourUtc < :to";
    List<Object[]> rows = rows(sql, from, to, 1);
    if (rows.isEmpty() || rows.get(0)[0] == null) {
      return new UsageTotals(0, 0, 0, 0, 0);
    }
    Object[] r = rows.get(0);
    long[] h = readHist(r, 2);
    return new UsageTotals(num(r[0]), num(r[1]),
        LatencyHistogram.percentileNanos(h, 0.50), LatencyHistogram.percentileNanos(h, 0.95),
        LatencyHistogram.percentileNanos(h, 0.99));
  }

  // ---- helpers -----------------------------------------------------------------------------------

  private List<Object[]> rows(String sql, Instant from, Instant to, int limit) {
    return rows(sql, from, to, limit, 0);
  }

  @SuppressWarnings("unchecked")
  private List<Object[]> rows(String sql, Instant from, Instant to, int limit, int offset) {
    var q = currentSession().createNativeQuery(sql)
        .setParameter("from", LogSqlTime.bind(from)).setParameter("to", LogSqlTime.bind(to));
    if (sql.contains(":lim")) {
      q.setParameter("lim", limit);
    }
    if (sql.contains(":off")) {
      q.setParameter("off", offset);
    }
    return q.getResultList();
  }

  private long count(String sql, Instant from, Instant to) {
    Object result = currentSession().createNativeQuery(sql)
        .setParameter("from", LogSqlTime.bind(from)).setParameter("to", LogSqlTime.bind(to))
        .getSingleResult();
    return num(result);
  }

  private static String sumHPrefixed(String alias) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < NB; i++) {
      sb.append(i == 0 ? "" : ", ").append("SUM(").append(alias).append(".h").append(i).append(")");
    }
    return sb.toString();
  }

  private static long[] readHist(Object[] r, int offset) {
    long[] h = new long[NB];
    for (int i = 0; i < NB; i++) {
      h[i] = num(r[offset + i]);
    }
    return h;
  }

  private static long num(Object o) {
    return o == null ? 0L : ((Number) o).longValue();
  }

  private static @Nullable String str(Object o) {
    return o == null ? null : o.toString();
  }
}
