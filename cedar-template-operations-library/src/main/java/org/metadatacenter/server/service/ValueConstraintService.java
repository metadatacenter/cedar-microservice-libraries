package org.metadatacenter.server.service;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.exception.ArtifactServerResourceNotFoundException;
import org.metadatacenter.server.dao.ArtifactWithRevision;
import org.metadatacenter.server.dao.ValueConstraintReferenceCheck;

import java.io.IOException;
import java.util.List;

/**
 * Persistence of standalone value constraints. It follows the field service, with three differences: a
 * published revision can not be replaced, an exact published revision can be looked up by identity and
 * version, and a revision is deleted only after an authoritative reference check. There is no unconditional
 * or bulk deletion.
 */
public interface ValueConstraintService<K, T> {

  ArtifactWithRevision<T> createValueConstraintWithRevision(T valueConstraint) throws IOException;

  List<T> findAllValueConstraints(@Nullable Integer limit, @Nullable Integer offset, @Nullable List<String> fieldNames,
                                  FieldNameInEx includeExclude) throws IOException;

  @Nullable T findValueConstraint(K valueConstraintId) throws IOException;

  @Nullable ArtifactWithRevision<T> findValueConstraintWithRevision(K valueConstraintId) throws IOException;

  /** The published revision with exactly this identity and version, or null; see the store for what answers null. */
  @Nullable ArtifactWithRevision<T> findPublishedValueConstraint(K valueConstraintId, String version) throws IOException;

  long getValueConstraintRevision(K valueConstraintId) throws ArtifactServerResourceNotFoundException;

  boolean existsValueConstraint(K valueConstraintId) throws IOException;

  T updateValueConstraint(K valueConstraintId, T content, long expectedRevision)
      throws ArtifactServerResourceNotFoundException, IOException;

  void deleteValueConstraint(K valueConstraintId, long expectedRevision, ValueConstraintReferenceCheck referenceCheck)
      throws ArtifactServerResourceNotFoundException, IOException;

  /**
   * Whether any stored revision names this one as its predecessor in {@code pav:previousVersion}. A store answers
   * from an index on that key and never by scanning. A store that can not answer that way refuses.
   *
   * @throws IOException when the store can not answer from such an index
   */
  default boolean hasSuccessor(String previousId) throws IOException {
    throw new IOException("This value constraint store can not look up successors");
  }

  long count();
}
