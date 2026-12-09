package org.metadatacenter.server.logging.agg;

import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;
/**
 * Read-side DTOs for the Live Log Explorer — row-level detail over the RAW log tables (last ≤30 days,
 * before the prune), the forensic complement to the aggregated {@link AggQueryResults}. Serialized
 * straight to JSON by the monitor-server. Durations are nanos.
 */
public final class LogExplorerResults {

  private LogExplorerResults() {
  }

  public record RequestRow(@Schema(nullable = true) @Nullable String globalRequestId,
                           @Schema(format = "date-time") @Nullable String requestTime,
                           @Nullable String component,
                           @Nullable String httpMethod, @Nullable String path, @Schema(nullable = true) @Nullable String handler, @Schema(nullable = true) @Nullable String userId,
                           @Schema(nullable = true) @Nullable String authSource, @Schema(nullable = true) @Nullable String apiKeyHash, @Schema(nullable = true) @Nullable Integer status, long durationNanos,
                           @Schema(nullable = true) @Nullable String errorPack) {
  }

  public record CypherRow(@Schema(format = "date-time") @Nullable String logTime,
                          @Nullable String component, @Nullable String operation, @Nullable String runnableHash,
                          long durationNanos, @Nullable String runnable, @Nullable String parameters, @Schema(nullable = true) @Nullable String handler) {
  }
}
