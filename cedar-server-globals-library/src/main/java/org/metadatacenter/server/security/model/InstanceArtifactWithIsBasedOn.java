package org.metadatacenter.server.security.model;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.id.CedarTemplateId;

public interface InstanceArtifactWithIsBasedOn {

  @Nullable CedarTemplateId getIsBasedOn();

  void setIsBasedOn(CedarTemplateId isBasedOn);
}
