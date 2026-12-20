package org.metadatacenter.model.folderserver.extract;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.info.FolderServerNodeInfo;

public class FolderServerValueConstraintExtract extends FolderServerSchemaArtifactExtract {

  /**
   * The datatype the value constraint states, as its search document records it. An extract read from the graph,
   * and one read from a document indexed before the datatype was recorded, has none, and omits the key.
   */
  private @Nullable String datatype;

  public FolderServerValueConstraintExtract() {
    super(CedarResourceType.VALUE_CONSTRAINT);
  }

  @JsonProperty(FolderServerNodeInfo.DATATYPE)
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable String getDatatype() {
    return datatype;
  }

  @JsonProperty(FolderServerNodeInfo.DATATYPE)
  public void setDatatype(@Nullable String datatype) {
    this.datatype = datatype;
  }

}
