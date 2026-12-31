package org.metadatacenter.model.request;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;

import java.util.List;

@SuppressWarnings("NullAway.Init")
public class NodeListRequest {

  private ModifiedDateRange modified = ModifiedDateRange.ALL;
  private ModifiedDateRange created = ModifiedDateRange.ALL;

  @com.fasterxml.jackson.annotation.JsonIgnore
  public ModifiedDateRange getModified() { return modified; }
  public void setModified(ModifiedDateRange modified) { this.modified = modified; }

  @com.fasterxml.jackson.annotation.JsonIgnore
  public ModifiedDateRange getCreated() { return created; }
  public void setCreated(ModifiedDateRange created) { this.created = created; }

  private List<CedarResourceType> resourceTypes;
  private ResourceVersionFilter version;
  private ResourcePublicationStatusFilter publicationStatus;
  private int limit;
  private int offset;
  private List<String> sort;
  private @Nullable String q;
  private @Nullable String id;
  private @Nullable String categoryId;
  private @Nullable String mode;
  private @Nullable String isBasedOn;

  public List<CedarResourceType> getResourceTypes() {
    return resourceTypes;
  }

  public void setResourceTypes(List<CedarResourceType> resourceTypes) {
    this.resourceTypes = resourceTypes;
  }

  public ResourceVersionFilter getVersion() {
    return version;
  }

  public void setVersion(ResourceVersionFilter version) {
    this.version = version;
  }

  public ResourcePublicationStatusFilter getPublicationStatus() {
    return publicationStatus;
  }

  public void setPublicationStatus(ResourcePublicationStatusFilter publicationStatus) {
    this.publicationStatus = publicationStatus;
  }

  public int getLimit() {
    return limit;
  }

  public void setLimit(int limit) {
    this.limit = limit;
  }

  public int getOffset() {
    return offset;
  }

  public void setOffset(int offset) {
    this.offset = offset;
  }

  public List<String> getSort() {
    return sort;
  }

  public void setSort(List<String> sort) {
    this.sort = sort;
  }

  public @Nullable String getQ() {
    return q;
  }

  public void setQ(@Nullable String q) {
    this.q = q;
  }

  public @Nullable String getId() {
    return id;
  }

  public void setId(@Nullable String id) {
    this.id = id;
  }

  public @Nullable String getIsBasedOn() {
    return isBasedOn;
  }

  public void setIsBasedOn(@Nullable String isBasedOn) {
    this.isBasedOn = isBasedOn;
  }

  public @Nullable String getCategoryId() {
    return categoryId;
  }

  public void setCategoryId(@Nullable String categoryId) {
    this.categoryId = categoryId;
  }

  public @Nullable String getMode() {
    return mode;
  }

  public void setMode(@Nullable String mode) {
    this.mode = mode;
  }
}
