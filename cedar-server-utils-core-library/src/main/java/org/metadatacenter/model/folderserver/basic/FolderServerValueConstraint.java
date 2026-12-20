package org.metadatacenter.model.folderserver.basic;

import org.metadatacenter.model.CedarResourceType;

/**
 * A reusable value constraint in the workspace graph. It is a versioned schema artifact with its own
 * folder membership, grants and categories. A field that uses a constraint never makes it a form child.
 */
public class FolderServerValueConstraint extends FolderServerSchemaArtifact {

  public FolderServerValueConstraint() {
    super(CedarResourceType.VALUE_CONSTRAINT);
  }

}
