package org.metadatacenter.model.folderserver.basic;

import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.datagroup.ResourceWithIsBasedOn;
import org.jspecify.annotations.Nullable;

public abstract class FolderServerInstanceArtifact extends FolderServerArtifact implements ResourceWithIsBasedOn {

  public FolderServerInstanceArtifact(CedarResourceType resourceType) {
    super(resourceType);
  }

  private @Nullable CedarTemplateId isBasedOn;

  @Override
  public @Nullable CedarTemplateId getIsBasedOn() {
    return isBasedOn;
  }

  @Override
  public void setIsBasedOn(@Nullable CedarTemplateId isBasedOn) {
    this.isBasedOn = isBasedOn;
  }

}
