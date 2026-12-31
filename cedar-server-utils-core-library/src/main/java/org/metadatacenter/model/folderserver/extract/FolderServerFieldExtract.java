package org.metadatacenter.model.folderserver.extract;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.info.FolderServerNodeInfo;

public class FolderServerFieldExtract extends FolderServerSchemaArtifactExtract {

  /**
   * The datatype the field carries, as its search document records it. An extract read from the graph, a static or
   * attribute-value field, or a document indexed before field datatypes were recorded omits the key.
   */
  private @Nullable String datatype;

  public FolderServerFieldExtract() {
    super(CedarResourceType.FIELD);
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
