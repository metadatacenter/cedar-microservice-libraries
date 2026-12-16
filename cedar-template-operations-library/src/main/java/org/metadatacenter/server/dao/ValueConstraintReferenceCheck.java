package org.metadatacenter.server.dao;

import java.io.IOException;

/**
 * The authoritative answer to whether any saved artifact refers to one value-constraint revision. A reference
 * can sit in a field, element or template binding, or in another value constraint's operand or exclusion, in
 * any stored version and for any user.
 *
 * <p>The store deletes a revision only when this answers zero while the revision is fenced against new
 * resolution. An implementation that can not give a definitive answer must throw rather than guess, so an
 * unavailable check refuses the deletion. An eventually consistent search index is not authoritative.
 */
@FunctionalInterface
public interface ValueConstraintReferenceCheck {

  /**
   * @param valueConstraintId the revision IRI being deleted
   * @return how many saved artifacts refer to that revision
   * @throws IOException when the answer can not be established
   */
  long countReferences(String valueConstraintId) throws IOException;
}
