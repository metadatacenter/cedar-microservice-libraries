package org.metadatacenter.model.folderserver.extract;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.info.FolderServerNodeInfo;

import java.util.List;

public class FolderServerValueConstraintExtract extends FolderServerSchemaArtifactExtract {

  /**
   * The datatype the value constraint states, as its search document records it. An extract read from the graph,
   * and one read from a document indexed before the datatype was recorded, has none, and omits the key.
   */
  private @Nullable String datatype;

  /** Rule kinds recorded for this constraint by search. Graph and older index results omit them. */
  private @Nullable List<String> ruleKinds;

  public FolderServerValueConstraintExtract() {
    super(CedarResourceType.VALUE_CONSTRAINT);
  }

  @JsonInclude(JsonInclude.Include.NON_EMPTY)
  public @Nullable List<String> getRuleKinds() {
    return ruleKinds;
  }

  public void setRuleKinds(@Nullable List<String> ruleKinds) {
    this.ruleKinds = ruleKinds;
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
