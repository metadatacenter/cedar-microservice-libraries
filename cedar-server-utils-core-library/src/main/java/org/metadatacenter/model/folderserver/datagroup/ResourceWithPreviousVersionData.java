package org.metadatacenter.model.folderserver.datagroup;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import org.metadatacenter.id.CedarUntypedSchemaArtifactId;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;

public interface ResourceWithPreviousVersionData {

  @JsonProperty(NodeProperty.Label.PREVIOUS_VERSION)
  @JsonSerialize(using = ToStringSerializer.class)
  CedarUntypedSchemaArtifactId getPreviousVersion();

  @JsonProperty(NodeProperty.Label.PREVIOUS_VERSION)
  void setPreviousVersion(CedarUntypedSchemaArtifactId pv);

}
