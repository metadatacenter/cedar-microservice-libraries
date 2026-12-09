package org.metadatacenter.model.folderserver.datagroup;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.id.CedarTemplateId;

public class IsBasedOnGroup {

  private @Nullable CedarTemplateId isBasedOn;

  public IsBasedOnGroup() {
  }

  public @Nullable CedarTemplateId getIsBasedOn() {
    return isBasedOn;
  }

  public void setIsBasedOn(@Nullable CedarTemplateId isBasedOn) {
    this.isBasedOn = isBasedOn;
  }
}
