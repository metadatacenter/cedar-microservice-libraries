package org.metadatacenter.server.neo4j.log;

import java.time.Instant;
import java.util.Map;
import org.jspecify.annotations.Nullable;

public class CypherQueryLog {

  private String operation;
  private String originalQuery;
  private String runnableQuery;
  private @Nullable Map<String, Object> parameterMap;
  private String interpolatedParamsQuery;
  private @Nullable Instant start;
  private @Nullable Instant end;

  public CypherQueryLog(String operation, String originalQuery, String runnableQuery,
                        @Nullable Map<String, Object> parameterMap, String interpolatedParamsQuery) {
    this.operation = operation;
    this.originalQuery = originalQuery;
    this.runnableQuery = runnableQuery;
    this.parameterMap = parameterMap;
    this.interpolatedParamsQuery = interpolatedParamsQuery;
  }

  public void setStart(Instant start) {
    this.start = start;
  }

  public void setEnd(Instant end) {
    this.end = end;
  }

  public String getOperation() {
    return operation;
  }

  public String getOriginalQuery() {
    return originalQuery;
  }

  public String getRunnableQuery() {
    return runnableQuery;
  }

  public @Nullable Map<String, Object> getParameterMap() {
    return parameterMap;
  }

  public String getInterpolatedParamsQuery() {
    return interpolatedParamsQuery;
  }

  public @Nullable Instant getStart() {
    return start;
  }

  public @Nullable Instant getEnd() {
    return end;
  }

}
