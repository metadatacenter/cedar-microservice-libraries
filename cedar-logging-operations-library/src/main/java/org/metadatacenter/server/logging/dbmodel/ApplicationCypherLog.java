package org.metadatacenter.server.logging.dbmodel;

import java.time.Duration;
import com.fasterxml.jackson.core.JsonProcessingException;
import org.metadatacenter.server.logging.model.AppLogMessage;
import org.metadatacenter.server.logging.model.AppLogParam;
import org.metadatacenter.util.json.JsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.persistence.*;
import org.hibernate.Length;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

@Entity
@Table(name = "log_cypher",
    indexes = {
        @Index(columnList = "globalRequestId", name = "IDX_log_cypher_globalRequestId"),
        @Index(columnList = "localRequestId", name = "IDX_log_cypher_localRequestId"),
        @Index(columnList = "systemComponentName", name = "IDX_log_cypher_systemComponentName"),
        @Index(columnList = "duration", name = "IDX_log_cypher_duration"),
        @Index(columnList = "logTime", name = "IDX_log_cypher_logTime"),
        @Index(columnList = "startTime", name = "IDX_log_cypher_startTime"),
        @Index(columnList = "endTime", name = "IDX_log_cypher_endTime"),
        @Index(columnList = "methodName", name = "IDX_log_cypher_methodName"),
        @Index(columnList = "className", name = "IDX_log_cypher_className"),
        @Index(columnList = "operation", name = "IDX_log_cypher_operation"),
        @Index(columnList = "runnableHash", name = "IDX_log_cypher_runnableHash"),
        @Index(columnList = "parametersHash", name = "IDX_log_cypher_parametersHash"),
        @Index(columnList = "aggregatedAt", name = "IDX_log_cypher_aggregatedAt"),
        // The Cypher counterpart of IDX_log_request_aggregatedAt_requestTime, built by hand on prod the same day.
        @Index(columnList = "aggregatedAt, logTime", name = "IDX_log_cypher_aggregatedAt_logTime")
    })
public class ApplicationCypherLog {

  private static final Logger log = LoggerFactory.getLogger(ApplicationCypherLog.class);

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(length = 36)
  private @Nullable String globalRequestId;

  @Column(length = 36)
  private @Nullable String localRequestId;

  @Column(length = 16)
  private String systemComponentName;

  private long duration;

  private Instant logTime;

  private @Nullable Instant startTime;

  private @Nullable Instant endTime;

  // Hibernate 6 sizes a @Lob String from its column length, and the default 255 makes MySQL
  // pick tinytext - which silently truncated every entry longer than that. Hibernate 5 gave
  // longtext regardless. LONG32 restores it. Existing databases keep the columns they have.
  @Lob
  @Column(length = Length.LONG32)
  private @Nullable String original;

  @Lob
  @Column(length = Length.LONG32)
  private @Nullable String runnable;

  @Lob
  @Column(length = Length.LONG32)
  private @Nullable String interpolated;

  @Lob
  @Column(length = Length.LONG32)
  private String parameters;

  @Column(length = 60)
  private @Nullable String methodName;

  @Column(length = 85)
  private @Nullable String className;

  private int lineNumber;

  @Column(length = 13)
  private @Nullable String operation;

  @Column(length = 32)
  private @Nullable String runnableHash;

  @Column(length = 32)
  private @Nullable String parametersHash;

  // Set by the aggregation job (not the logging path) once this row has been folded into the hourly
  // rollups. The prune job deletes only rows where this is non-null and past the retention window.
  private Instant aggregatedAt;

  /** Every column the log writer sets on a new row: all but the generated id and the aggregator's {@code aggregatedAt}. */
  public static final List<LogColumn<ApplicationCypherLog>> WRITTEN_COLUMNS = List.of(
      new LogColumn<>("globalRequestId", String.class, l -> l.globalRequestId),
      new LogColumn<>("localRequestId", String.class, l -> l.localRequestId),
      new LogColumn<>("systemComponentName", String.class, l -> l.systemComponentName),
      new LogColumn<>("duration", Long.class, l -> l.duration),
      new LogColumn<>("logTime", Instant.class, l -> l.logTime),
      new LogColumn<>("startTime", Instant.class, l -> l.startTime),
      new LogColumn<>("endTime", Instant.class, l -> l.endTime),
      new LogColumn<>("original", String.class, l -> l.original),
      new LogColumn<>("runnable", String.class, l -> l.runnable),
      new LogColumn<>("interpolated", String.class, l -> l.interpolated),
      new LogColumn<>("parameters", String.class, l -> l.parameters),
      new LogColumn<>("methodName", String.class, l -> l.methodName),
      new LogColumn<>("className", String.class, l -> l.className),
      new LogColumn<>("lineNumber", Integer.class, l -> l.lineNumber),
      new LogColumn<>("operation", String.class, l -> l.operation),
      new LogColumn<>("runnableHash", String.class, l -> l.runnableHash),
      new LogColumn<>("parametersHash", String.class, l -> l.parametersHash));

  public static ApplicationCypherLog fromAppCypherLog(AppLogMessage appLog) {
    ApplicationCypherLog l = new ApplicationCypherLog();
    l.globalRequestId = ApplicationRequestLog.truncate(appLog.getGlobalRequestId(), 36);
    l.localRequestId = ApplicationRequestLog.truncate(appLog.getLocalRequestId(), 36);
    l.systemComponentName = appLog.requireSystemComponent().getStringValue();
    l.original = appLog.getParamAsString(AppLogParam.ORIGINAL_QUERY);
    l.runnable = appLog.getParamAsString(AppLogParam.RUNNABLE_QUERY);
    l.interpolated = appLog.getParamAsString(AppLogParam.INTERPOLATED_QUERY);
    l.runnableHash = appLog.getParamAsString(AppLogParam.RUNNABLE_QUERY_HASH);
    l.parametersHash = appLog.getParamAsString(AppLogParam.QUERY_PARAMETERS_HASH);
    l.logTime = appLog.getLogTime();
    Duration duration = appLog.getDuration();
    if (duration == null) {
      throw new IllegalArgumentException("The Cypher log " + appLog.getLocalRequestId() + " carries no duration");
    }
    l.duration = duration.toNanos();
    l.startTime = appLog.getStartTime();
    l.endTime = appLog.getEndTime();
    l.className = appLog.getParamAsString(AppLogParam.CLASS_NAME);
    l.methodName = appLog.getParamAsString(AppLogParam.METHOD_NAME);
    l.lineNumber = appLog.getParamAsInt(AppLogParam.LINE_NUMBER);
    l.operation = appLog.getParamAsString(AppLogParam.OPERATION);
    Map<String, Object> parameters = appLog.getParamAsMap(AppLogParam.QUERY_PARAMETERS);
    try {
      l.parameters = JsonMapper.PRETTY_MAPPER.writeValueAsString(parameters);
    } catch (JsonProcessingException e) {
      log.error("Error serializing parameters", e);
    }
    return l;
  }

  public Long getId() {
    return id;
  }
}
