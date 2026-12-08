package org.metadatacenter.server.logging.agg;

import io.swagger.v3.oas.annotations.media.Schema;
/**
 * Read-side DTOs for the Live Log Explorer — row-level detail over the RAW log tables (last ≤30 days,
 * before the prune), the forensic complement to the aggregated {@link AggQueryResults}. Serialized
 * straight to JSON by the monitor-server. Durations are nanos.
 */
public final class LogExplorerResults {

  private LogExplorerResults() {
  }

  public record RequestRow(@Schema(nullable = true) String globalRequestId,
                           @Schema(format = "date-time") String requestTime,
                           String component,
                           String httpMethod, String path, @Schema(nullable = true) String handler, @Schema(nullable = true) String userId,
                           @Schema(nullable = true) String authSource, @Schema(nullable = true) String apiKeyHash, @Schema(nullable = true) Integer status, long durationNanos,
                           @Schema(nullable = true) String errorPack) {
  }

  public record CypherRow(@Schema(format = "date-time") String logTime,
                          String component, String operation, String runnableHash,
                          long durationNanos, String runnable, String parameters, @Schema(nullable = true) String handler) {
  }
}
