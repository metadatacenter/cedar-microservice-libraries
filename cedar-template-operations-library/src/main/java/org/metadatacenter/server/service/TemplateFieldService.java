package org.metadatacenter.server.service;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.exception.ArtifactServerResourceNotFoundException;
import org.metadatacenter.server.dao.ArtifactWithRevision;

import java.io.IOException;
import java.util.List;

public interface TemplateFieldService<K, T> {

  T createTemplateField(T templateField) throws IOException;

  default ArtifactWithRevision<T> createTemplateFieldWithRevision(T templateField) throws IOException {
    throw new UnsupportedOperationException("The implementation must return the revision assigned by insertion");
  }

  List<T> findAllTemplateFields(@Nullable Integer limit, @Nullable Integer offset, @Nullable List<String> fieldName, FieldNameInEx includeExclude)
      throws IOException;

  @Nullable T findTemplateField(String templateFieldId) throws IOException;

  @Nullable ArtifactWithRevision<T> findTemplateFieldWithRevision(K templateFieldId) throws IOException;

  long getTemplateFieldRevision(K templateFieldId) throws ArtifactServerResourceNotFoundException;

  T updateTemplateField(K templateFieldId, T content, long expectedRevision)
      throws ArtifactServerResourceNotFoundException, IOException;

  void deleteTemplateField(K templateFieldId) throws ArtifactServerResourceNotFoundException, IOException;

  void deleteTemplateField(K templateFieldId, long expectedRevision)
      throws ArtifactServerResourceNotFoundException, IOException;

  void deleteAllTemplateFields();

  long count();

}
