package org.metadatacenter.model.folderserver.datagroup;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.jspecify.annotations.Nullable;

public interface ResourceWithIsBasedOn {

  @JsonProperty(NodeProperty.Label.IS_BASED_ON)
  @Nullable CedarTemplateId getIsBasedOn();

  @JsonProperty(NodeProperty.Label.IS_BASED_ON)
  void setIsBasedOn(@Nullable CedarTemplateId isBasedOn);

}
