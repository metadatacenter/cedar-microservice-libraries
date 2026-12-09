package org.metadatacenter.server.logging.agg;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Read-side DTOs returned by {@link org.metadatacenter.server.logging.dao.agg.AggregationQueryDAO}
 * and serialized straight to JSON by the monitor-server resources. Durations are nanos (the UI divides).
 */
public final class AggQueryResults {

  private AggQueryResults() {
  }

  public record EndpointStat(@Nullable String component, @Nullable String className, @Nullable String methodName, @Nullable String httpMethod,
                             long reqCount, long errorCount, long p50Nanos, long p95Nanos,
                             long p99Nanos, long maxNanos) {
  }

  public record CypherStat(@Nullable String operation, @Nullable String runnableHash, @Nullable String sample, long execCount,
                           long p50Nanos, long p95Nanos, long p99Nanos, long maxNanos) {
  }

  public record UserStat(@Nullable String userId, @Nullable String authSource, @Nullable String apiKeyHash, long reqCount,
                         long errorCount) {
  }

  public record TimeBucket(@Nullable String hourUtc, long reqCount, long errorCount) {
  }

  public record UsageTotals(long reqCount, long errorCount, long p50Nanos, long p95Nanos, long p99Nanos) {
  }

  /** The bundle powering the Insights strip (pattern detection), all for one time range. */
  public record Insights(List<CypherStat> slowestCypher, List<EndpointStat> slowestEndpoints,
                         List<UserStat> heaviestUsers, List<EndpointStat> errorHotspots) {
  }
}
