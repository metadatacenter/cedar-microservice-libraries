package org.metadatacenter.server.service;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.exception.ArtifactServerResourceNotFoundException;
import org.metadatacenter.server.dao.ArtifactWithRevision;

import java.io.IOException;
import java.util.List;

public interface TemplateElementService<K, T> {

  T createTemplateElement(T templateElement) throws IOException;

  default ArtifactWithRevision<T> createTemplateElementWithRevision(T templateElement) throws IOException {
    throw new UnsupportedOperationException("The implementation must return the revision assigned by insertion");
  }

  List<T> findAllTemplateElements() throws IOException;

  List<T> findAllTemplateElements(@Nullable List<String> fieldName, FieldNameInEx includeExclude) throws IOException;

  List<T> findAllTemplateElements(@Nullable Integer limit, @Nullable Integer offset, @Nullable List<String> fieldName, FieldNameInEx
      includeExclude) throws IOException;

  @Nullable T findTemplateElement(K templateElementId) throws IOException;

  @Nullable ArtifactWithRevision<T> findTemplateElementWithRevision(K templateElementId) throws IOException;

  long getTemplateElementRevision(K templateElementId) throws ArtifactServerResourceNotFoundException;

  T updateTemplateElement(K templateElementId, T content, long expectedRevision)
      throws ArtifactServerResourceNotFoundException, IOException;

  void deleteTemplateElement(K templateElementId) throws ArtifactServerResourceNotFoundException, IOException;

  void deleteTemplateElement(K templateElementId, long expectedRevision)
      throws ArtifactServerResourceNotFoundException, IOException;

  boolean existsTemplateElement(K templateElementId) throws IOException;

  void deleteAllTemplateElements();

  long count();
}
