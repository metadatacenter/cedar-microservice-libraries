package org.metadatacenter.model.folderserver.datagroup;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.model.BiboStatus;
import org.metadatacenter.model.ResourceVersion;

public class VersionDataGroup {

  private ResourceVersion version;
  private Boolean latestVersion;
  private Boolean latestDraftVersion;
  private Boolean latestPublishedVersion;
  private @Nullable BiboStatus publicationStatus;

  @SuppressWarnings("NullAway.Init")
  public VersionDataGroup() {
  }

  public ResourceVersion getVersion() {
    return version;
  }

  public void setVersion(ResourceVersion version) {
    this.version = version;
  }

  public Boolean isLatestVersion() {
    return latestVersion;
  }

  public void setLatestVersion(Boolean latestVersion) {
    this.latestVersion = latestVersion;
  }

  public Boolean isLatestDraftVersion() {
    return latestDraftVersion;
  }

  public void setLatestDraftVersion(Boolean latestDraftVersion) {
    this.latestDraftVersion = latestDraftVersion;
  }

  public Boolean isLatestPublishedVersion() {
    return latestPublishedVersion;
  }

  public void setLatestPublishedVersion(Boolean latestPublishedVersion) {
    this.latestPublishedVersion = latestPublishedVersion;
  }

  public @Nullable BiboStatus getPublicationStatus() {
    return publicationStatus;
  }

  public void setPublicationStatus(@Nullable BiboStatus publicationStatus) {
    this.publicationStatus = publicationStatus;
  }
  
}
