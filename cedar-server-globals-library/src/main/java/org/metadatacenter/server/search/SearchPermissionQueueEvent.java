package org.metadatacenter.server.search;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.constant.CedarConstants;

import java.time.Instant;

public class SearchPermissionQueueEvent {

  private String id;
  private SearchPermissionQueueEventType eventType;
  private String createdAt;
  private long createdAtTS;
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private @Nullable String outboxId;

  @SuppressWarnings("NullAway.Init")
  public SearchPermissionQueueEvent() {
  }

  public SearchPermissionQueueEvent(String id, SearchPermissionQueueEventType eventType) {
    this(id, eventType, null);
  }

  public SearchPermissionQueueEvent(String id, SearchPermissionQueueEventType eventType, @Nullable String outboxId) {
    this.id = id;
    this.eventType = eventType;
    this.outboxId = outboxId;
    Instant now = Instant.now();
    this.createdAt = CedarConstants.xsdDateTimeFormatter.format(now);
    this.createdAtTS = now.getEpochSecond();
  }

  public String getId() {
    return id;
  }

  public SearchPermissionQueueEventType getEventType() {
    return eventType;
  }

  public String getCreatedAt() {
    return createdAt;
  }

  public long getCreatedAtTS() {
    return createdAtTS;
  }

  public @Nullable String getOutboxId() {
    return outboxId;
  }

}
