package org.metadatacenter.server.logging.dbmodel;

import com.fasterxml.jackson.core.JsonProcessingException;
import org.metadatacenter.server.logging.model.AppLogMessage;
import org.metadatacenter.server.logging.model.AppLogParam;
import org.metadatacenter.server.logging.model.AppLogSubType;
import org.metadatacenter.server.logging.model.AppLogType;
import org.metadatacenter.util.json.JsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.persistence.*;
import org.hibernate.Length;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

@Entity
@Table(name = "log_request",
    uniqueConstraints = @UniqueConstraint(columnNames = {"localRequestId"}, name = "UK_localRequestId"),
    indexes = {
        @Index(columnList = "globalRequestId", name = "IDX_log_request_globalRequestId"),
        @Index(columnList = "localRequestId", name = "IDX_log_request_localRequestId"),
        @Index(columnList = "systemComponentName", name = "IDX_log_request_systemComponentName"),
        @Index(columnList = "type", name = "IDX_log_request_type"),
        @Index(columnList = "subType", name = "IDX_log_request_subType"),
        @Index(columnList = "globalRequestIdSource", name = "IDX_log_request_globalRequestIdSource"),
        @Index(columnList = "userId", name = "IDX_log_request_userId"),
        @Index(columnList = "requestTime", name = "IDX_log_request_requestTime"),
        @Index(columnList = "startTime", name = "IDX_log_request_startTime"),
        @Index(columnList = "endTime", name = "IDX_log_request_endTime"),
        @Index(columnList = "handlerDuration", name = "IDX_log_request_handlerDuration"),
        @Index(columnList = "methodName", name = "IDX_log_request_methodName"),
        @Index(columnList = "className", name = "IDX_log_request_className"),
        @Index(columnList = "httpMethod", name = "IDX_log_request_httpMethod"),
        @Index(columnList = "status", name = "IDX_log_request_status"),
        @Index(columnList = "apiKeyHash", name = "IDX_log_request_apiKeyHash"),
        @Index(columnList = "aggregatedAt", name = "IDX_log_request_aggregatedAt"),
        // Drives the live aggregator: its earliest-unaggregated lookup (ORDER BY requestTime LIMIT 1) and
        // its batch reads. The single-column aggregatedAt index has a cardinality of 2, so neither could use
        // it. The name matches the index built by hand on prod on 2026-10-20, so hbm2ddl finds it there and
        // does not build it again.
        @Index(columnList = "aggregatedAt, requestTime", name = "IDX_log_request_aggregatedAt_requestTime"),
    })
public class ApplicationRequestLog {

  private static final Logger log = LoggerFactory.getLogger(ApplicationRequestLog.class);

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(length = 36)
  private @Nullable String globalRequestId;

  @Column(length = 36)
  private @Nullable String localRequestId;

  @Column(length = 16)
  private String systemComponentName;

  @Column(length = 14)
  private String type;

  @Column(length = 5)
  private String subType;

  @Column(length = 7)
  private @Nullable String globalRequestIdSource;

  @Column(length = 70)
  private @Nullable String userId;

  @Column(length = 36)
  private @Nullable String clientSessionId;

  @Column(length = 32)
  private @Nullable String jwtTokenHash;

  @Column(length = 32)
  private @Nullable String apiKeyHash;

  @Column(length = 9)
  private @Nullable String authSource;

  // HTTP response status code. Nullable: unknown for legacy rows and for requests that never
  // produced a response-filter END event (e.g. the process died mid-request).
  private Integer status;

  private Instant requestTime;

  private Instant startTime;

  private Instant endTime;

  private long handlerDuration;

  private long preHandlerDuration;

  @Column(length = 60)
  private @Nullable String methodName;

  @Column(length = 85)
  private @Nullable String className;

  private int lineNumber;

  @Column(length = 6)
  private @Nullable String httpMethod;

  @Column(length = 350)
  private @Nullable String path;

  // A query string has no length a caller is held to, and this holds the whole parameter map as
  // pretty-printed JSON, so any fixed width only moves the cliff. A search carrying several filters
  // passed 350 and MySQL refused the insert, which dead-lettered the app-log message rather than
  // losing one field of it. Sized like errorPack below, for the same reason.
  @Lob
  @Column(length = Length.LONG32)
  private String queryParameters;

  // Hibernate 6 sizes a @Lob String from its column length, and the default 255 makes MySQL
  // pick tinytext - which silently truncated every entry longer than that. Hibernate 5 gave
  // longtext regardless. LONG32 restores it. Existing databases keep the columns they have.
  @Lob
  @Column(length = Length.LONG32)
  private String errorPack;

  // Set by the aggregation job (not the logging path) once this row has been folded into the hourly
  // rollups. The prune job deletes only rows where this is non-null and past the retention window.
  // A fragment that arrives after this is set still merges into the row, but the rollups keep what
  // the row held when it was folded; see AppLoggerExecutorService.
  private Instant aggregatedAt;

  /**
   * Every column the log writer sets, which is every column but {@code aggregatedAt}: the aggregator sets that one, and
   * the writer holds the row's lock while it writes, so the value it read is still the stored one.
   */
  public static final List<LogColumn<ApplicationRequestLog>> WRITTEN_COLUMNS = List.of(
      new LogColumn<>("id", Long.class, l -> l.id),
      new LogColumn<>("globalRequestId", String.class, l -> l.globalRequestId),
      new LogColumn<>("localRequestId", String.class, l -> l.localRequestId),
      new LogColumn<>("systemComponentName", String.class, l -> l.systemComponentName),
      new LogColumn<>("type", String.class, l -> l.type),
      new LogColumn<>("subType", String.class, l -> l.subType),
      new LogColumn<>("globalRequestIdSource", String.class, l -> l.globalRequestIdSource),
      new LogColumn<>("userId", String.class, l -> l.userId),
      new LogColumn<>("clientSessionId", String.class, l -> l.clientSessionId),
      new LogColumn<>("jwtTokenHash", String.class, l -> l.jwtTokenHash),
      new LogColumn<>("apiKeyHash", String.class, l -> l.apiKeyHash),
      new LogColumn<>("authSource", String.class, l -> l.authSource),
      new LogColumn<>("status", Integer.class, l -> l.status),
      new LogColumn<>("requestTime", Instant.class, l -> l.requestTime),
      new LogColumn<>("startTime", Instant.class, l -> l.startTime),
      new LogColumn<>("endTime", Instant.class, l -> l.endTime),
      new LogColumn<>("handlerDuration", Long.class, l -> l.handlerDuration),
      new LogColumn<>("preHandlerDuration", Long.class, l -> l.preHandlerDuration),
      new LogColumn<>("methodName", String.class, l -> l.methodName),
      new LogColumn<>("className", String.class, l -> l.className),
      new LogColumn<>("lineNumber", Integer.class, l -> l.lineNumber),
      new LogColumn<>("httpMethod", String.class, l -> l.httpMethod),
      new LogColumn<>("path", String.class, l -> l.path),
      new LogColumn<>("queryParameters", String.class, l -> l.queryParameters),
      new LogColumn<>("errorPack", String.class, l -> l.errorPack));

  public static ApplicationRequestLog fromAppRequestFilter(AppLogMessage appLog) {
    ApplicationRequestLog l = new ApplicationRequestLog();
    l.mergeFilterStartLog(appLog);
    return l;
  }

  static @Nullable String truncate(@Nullable String value, int maxLength) {
    if (value == null || value.length() <= maxLength) {
      return value;
    }
    int cut = maxLength;
    if (cut > 0 && Character.isHighSurrogate(value.charAt(cut - 1))) {
      cut--;
    }
    return value.substring(0, cut);
  }

  /** Each merge returns whether the fragment changed the row: a phase merges once, a repeat is ignored. */
  public boolean mergeFilterStartLog(AppLogMessage appLog) {
    if (requestTime != null) return false;
    globalRequestId = truncate(appLog.getGlobalRequestId(), 36);
    localRequestId = truncate(appLog.getLocalRequestId(), 36);
    systemComponentName = appLog.requireSystemComponent().getStringValue();
    requestTime = appLog.getLogTime();
    if (endTime == null) {
      type = appLog.getType().getValue();
      subType = appLog.getSubType().getValue();
    }
    globalRequestIdSource = truncate(appLog.getParamAsString(AppLogParam.GLOBAL_REQUEST_ID_SOURCE), 7);
    httpMethod = truncate(appLog.getParamAsString(AppLogParam.HTTP_METHOD), 6);
    path = truncate(appLog.getParamAsString(AppLogParam.PATH), 350);
    Map<String, Object> parameters = appLog.getParamAsMap(AppLogParam.QUERY_PARAMETERS);
    try {
      queryParameters = JsonMapper.PRETTY_MAPPER.writeValueAsString(parameters);
    } catch (JsonProcessingException e) {
      log.error("Error serializing parameters", e);
    }
    recalculateDurations();
    return true;
  }

  public boolean wasAggregated() {
    return aggregatedAt != null;
  }

  public Long getId() {
    return id;
  }

  public @Nullable String getLocalRequestId() {
    return localRequestId;
  }

  public boolean mergeStartLog(AppLogMessage appLog) {
    if (startTime != null) return false;
    className = appLog.getParamAsString(AppLogParam.CLASS_NAME);
    methodName = appLog.getParamAsString(AppLogParam.METHOD_NAME);
    lineNumber = appLog.getParamAsInt(AppLogParam.LINE_NUMBER);
    userId = truncate(appLog.getParamAsString(AppLogParam.USER_ID), 70);
    clientSessionId = truncate(appLog.getParamAsString(AppLogParam.CLIENT_SESSION_ID), 36);
    jwtTokenHash = appLog.getParamAsString(AppLogParam.JWT_TOKEN_HASH);
    apiKeyHash = appLog.getParamAsString(AppLogParam.API_KEY_HASH);
    authSource = appLog.getParamAsString(AppLogParam.AUTH_SOURCE);
    startTime = appLog.getLogTime();
    recalculateDurations();
    return true;
  }

  public boolean mergeEndLog(AppLogMessage appLog) {
    if (endTime != null) return false;
    type = AppLogType.REQUEST_HANDLER.getValue();
    subType = AppLogSubType.FULL.getValue();
    // HTTP status is only known at response time (the response-filter END event). A real status is
    // always > 0, so treat a missing/zero param as "unknown" and leave the field null.
    int responseStatus = appLog.getParamAsInt(AppLogParam.STATUS);
    if (responseStatus > 0) {
      status = responseStatus;
    }
    endTime = appLog.getLogTime();
    recalculateDurations();
    return true;
  }

  private void recalculateDurations() {
    if (startTime != null && endTime != null) {
      handlerDuration = Duration.between(startTime, endTime).toNanos();
    }
    if (requestTime != null && startTime != null) {
      preHandlerDuration = Duration.between(requestTime, startTime).toNanos();
    }
  }

  public void setErrorPack(String errorPack) {
    this.errorPack = errorPack;
  }
}
