package org.metadatacenter.model.folderserver.extract;

import com.fasterxml.jackson.annotation.JsonIgnore;
import org.metadatacenter.id.CedarInstanceArtifactId;
import org.metadatacenter.model.CedarResourceType;

public class FolderServerTemplateInstanceExtract extends FolderServerInstanceArtifactExtract {

  public FolderServerTemplateInstanceExtract() {
    super(CedarResourceType.INSTANCE);
  }

  @Override
  @JsonIgnore
  public CedarInstanceArtifactId getResourceId() {
    CedarInstanceArtifactId resourceId = CedarInstanceArtifactId.build(getId(), getType());
    if (resourceId == null) {
      throw new IllegalStateException(
          "The resource " + getId() + " has the type " + getType() + ", which has no CedarInstanceArtifactId");
    }
    return resourceId;
  }
}
