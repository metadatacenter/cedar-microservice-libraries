package org.metadatacenter.server.dao;

/**
 * The value-constraint store refused to delete a revision because a saved artifact refers to it. The message
 * names only the revision being deleted, never a referrer, since the caller may not be allowed to see one.
 *
 * <p>It is a revision conflict as well, so code that handles only conflicts keeps refusing the deletion. A
 * retry is refused again until every reference is gone.
 */
public class ValueConstraintReferencedException extends ArtifactRevisionConflictException {

  public ValueConstraintReferencedException(String id) {
    super("Saved artifacts refer to the value constraint revision " + id, null);
  }
}
