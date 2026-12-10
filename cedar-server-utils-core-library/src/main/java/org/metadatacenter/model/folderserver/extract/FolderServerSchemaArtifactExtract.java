package org.metadatacenter.model.folderserver.extract;

import org.jspecify.annotations.Nullable;
import com.fasterxml.jackson.annotation.JsonIgnore;
import org.metadatacenter.id.CedarSchemaArtifactId;
import org.metadatacenter.model.BiboStatus;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.ResourceVersion;
import org.metadatacenter.model.folderserver.datagroup.ResourceWithVersionData;
import org.metadatacenter.model.folderserver.datagroup.VersionDataGroup;
import org.metadatacenter.server.security.model.NodeWithPublicationStatus;

public class FolderServerSchemaArtifactExtract extends FolderServerArtifactExtract implements NodeWithPublicationStatus, ResourceWithVersionData {

  protected VersionDataGroup versionData;

  public FolderServerSchemaArtifactExtract(CedarResourceType resourceType) {
    super(resourceType);
    versionData = new VersionDataGroup();
  }

  @Override
  public ResourceVersion getVersion() {
    return versionData.getVersion();
  }

  @Override
  public void setVersion(String versionString) {
    versionData.setVersion(ResourceVersion.forValue(versionString));
  }

  @Override
  public Boolean isLatestVersion() {
    return versionData.isLatestVersion();
  }

  @Override
  public void setLatestVersion(Boolean latestVersion) {
    versionData.setLatestVersion(latestVersion);
  }

  @Override
  public Boolean isLatestDraftVersion() {
    return versionData.isLatestDraftVersion();
  }

  @Override
  public void setLatestDraftVersion(Boolean latestDraftVersion) {
    versionData.setLatestDraftVersion(latestDraftVersion);
  }

  @Override
  public Boolean isLatestPublishedVersion() {
    return versionData.isLatestPublishedVersion();
  }

  @Override
  public void setLatestPublishedVersion(Boolean latestPublishedVersion) {
    versionData.setLatestPublishedVersion(latestPublishedVersion);
  }

  @Override
  public @Nullable BiboStatus getPublicationStatus() {
    return versionData.getPublicationStatus();
  }

  @Override
  public void setPublicationStatus(@Nullable String s) {
    versionData.setPublicationStatus(BiboStatus.forValue(s));
  }

  @Override
  @JsonIgnore
  public CedarSchemaArtifactId getResourceId() {
    CedarSchemaArtifactId resourceId = CedarSchemaArtifactId.build(getId(), getType());
    if (resourceId == null) {
      throw new IllegalStateException(
          "The resource " + getId() + " has the type " + getType() + ", which has no CedarSchemaArtifactId");
    }
    return resourceId;
  }
}
