package org.metadatacenter.server.dao;

/**
 * How many saved artifacts of each kind refer to one value-constraint revision, and how many writes that may
 * add a reference are still unresolved. A document counts once however often it refers to the revision.
 *
 * <p>The counts span all users and all stored versions. They are for the deletion decision and for operators.
 * A caller-facing reverse-use answer must apply the caller's permissions first, counts included.
 */
public record ValueConstraintUsage(long fields, long elements, long templates, long valueConstraints,
                                   long pendingWrites) {

  public long total() {
    return fields + elements + templates + valueConstraints + pendingWrites;
  }
}
