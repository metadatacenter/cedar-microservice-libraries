package org.metadatacenter.model.folderserver.extract;

import org.metadatacenter.model.CedarResourceType;
import org.jspecify.annotations.Nullable;

public abstract class FolderServerArtifactExtract extends FolderServerResourceExtract {

  protected @Nullable String trustedBy;

  public FolderServerArtifactExtract(CedarResourceType resourceType) {
    super(resourceType);
  }

  public @Nullable String getTrustedBy() {
    return trustedBy;
  }

  public void setTrustedBy(@Nullable String trustedBy) {
    this.trustedBy = trustedBy;
  }

}
