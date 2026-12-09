package org.metadatacenter.server.service;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.exception.ArtifactServerResourceNotFoundException;
import org.metadatacenter.server.dao.ArtifactWithRevision;

import java.io.IOException;
import java.util.List;

public interface TemplateService<K, T> {

  T createTemplate(T template) throws IOException;

  default ArtifactWithRevision<T> createTemplateWithRevision(T template) throws IOException {
    throw new UnsupportedOperationException("The implementation must return the revision assigned by insertion");
  }

  List<T> findAllTemplates() throws IOException;

  List<T> findAllTemplates(@Nullable List<String> fieldNames, FieldNameInEx includeExclude) throws IOException;

  List<T> findAllTemplates(@Nullable Integer limit, @Nullable Integer offset, @Nullable List<String> fieldNames, FieldNameInEx includeExclude)
      throws IOException;

  @Nullable T findTemplate(K templateId) throws IOException;

  @Nullable ArtifactWithRevision<T> findTemplateWithRevision(K templateId) throws IOException;

  long getTemplateRevision(K templateId) throws ArtifactServerResourceNotFoundException;

  T updateTemplate(K templateId, T content, long expectedRevision)
      throws ArtifactServerResourceNotFoundException, IOException;

  default T updateTemplateIfUnreferenced(K templateId, T content, long expectedRevision)
      throws ArtifactServerResourceNotFoundException, IOException {
    throw new UnsupportedOperationException("This operation requires storage-level reference fencing");
  }

  void deleteTemplate(K templateId) throws ArtifactServerResourceNotFoundException, IOException;

  void deleteTemplate(K templateId, long expectedRevision) throws ArtifactServerResourceNotFoundException, IOException;

  boolean existsTemplate(K templateId) throws IOException;

  void deleteAllTemplates();

  long count();
}
