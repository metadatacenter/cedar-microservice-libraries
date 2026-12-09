package org.metadatacenter.server.logging.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.server.logging.AppLogger;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

public class AppLogMessage {

  private String eventId;
  private @Nullable String globalRequestId;
  private @Nullable String localRequestId;
  private @Nullable SystemComponent systemComponent;
  private AppLogType type;
  private AppLogSubType subType;
  private Instant logTime;
  private @Nullable Instant startTime;
  private @Nullable Instant endTime;
  private @Nullable Duration duration;
  private Map<String, Object> parameters = new HashMap<>();

  @SuppressWarnings("NullAway.Init")
  public AppLogMessage() {
  }

  public AppLogMessage(@Nullable SystemComponent systemComponent, AppLogType type, AppLogSubType subType,
                       @Nullable String globalRequestId, @Nullable String localRequestId) {
    this.eventId = UUID.randomUUID().toString();
    this.logTime = Instant.now();
    this.systemComponent = systemComponent;
    this.globalRequestId = globalRequestId;
    this.localRequestId = localRequestId;
    this.type = type;
    this.subType = subType;
  }

  public AppLogMessage param(AppLogParam param, @Nullable Object value) {
    this.parameters.put(param.getValue(), value);
    return this;
  }

  public void setStartTime(@Nullable Instant startTime) {
    this.startTime = startTime;
  }

  public void setEndTime(@Nullable Instant endTime) {
    this.endTime = endTime;
  }

  public void setDuration(Duration duration) {
    this.duration = duration;
  }

  public void enqueue() {
    AppLogger.enqueue(this);
  }

  public String getEventId() {
    return eventId;
  }

  public @Nullable String getGlobalRequestId() {
    return globalRequestId;
  }

  public @Nullable String getLocalRequestId() {
    return localRequestId;
  }

  public @Nullable SystemComponent getSystemComponent() {
    return systemComponent;
  }

  /** The component that logged the message, which every enqueued message names. */
  public SystemComponent requireSystemComponent() {
    SystemComponent component = systemComponent;
    if (component == null) {
      throw new IllegalStateException("The log message names no system component");
    }
    return component;
  }

  public AppLogType getType() {
    return type;
  }

  public AppLogSubType getSubType() {
    return subType;
  }

  public Instant getLogTime() {
    return logTime;
  }

  public @Nullable Instant getStartTime() {
    return startTime;
  }

  public @Nullable Instant getEndTime() {
    return endTime;
  }

  public @Nullable Duration getDuration() {
    return duration;
  }

  public Map<String, Object> getParameters() {
    return parameters;
  }

  @JsonIgnore
  public @Nullable String getParamAsString(AppLogParam paramName) {
    return (String) parameters.get(paramName.getValue());
  }

  @JsonIgnore
  public @Nullable Instant getParamAsInstant(AppLogParam paramName) {
    return (Instant) parameters.get(paramName.getValue());
  }

  @JsonIgnore
  public @Nullable Map<String, Object> getParamAsMap(AppLogParam paramName) {
    return (Map<String, Object>) parameters.get(paramName.getValue());
  }

  @JsonIgnore
  public int getParamAsInt(AppLogParam paramName) {
    Object o = parameters.get(paramName.getValue());
    if (o == null) {
      return 0;
    } else {
      return (Integer) o;
    }
  }

}
