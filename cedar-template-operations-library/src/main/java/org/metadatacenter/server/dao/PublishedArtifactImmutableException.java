package org.metadatacenter.server.dao;

/**
 * The store refused to replace an artifact because the stored revision is published. A published revision
 * is locked: fields bind it by identity and version, so changing it would silently change every use.
 *
 * <p>It is a revision conflict as well, so code that handles only conflicts keeps refusing the write. A retry
 * is refused again, since publication is final; a change needs a successor draft with its own identity.
 */
public class PublishedArtifactImmutableException extends ArtifactRevisionConflictException {

  public PublishedArtifactImmutableException(String id) {
    super("The stored revision is published and can not be changed: id=" + id, null);
  }
}
