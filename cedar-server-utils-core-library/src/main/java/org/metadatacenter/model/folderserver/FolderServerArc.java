package org.metadatacenter.model.folderserver;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.model.RelationLabel;

public class FolderServerArc {

  private String sourceId;
  private @Nullable RelationLabel label;
  private String targetId;

  public FolderServerArc(String sourceId, @Nullable RelationLabel label, String targetId) {
    this.sourceId = sourceId;
    this.label = label;
    this.targetId = targetId;
  }

  public String getSourceId() {
    return sourceId;
  }

  public @Nullable RelationLabel getLabel() {
    return label;
  }

  public String getTargetId() {
    return targetId;
  }
}
