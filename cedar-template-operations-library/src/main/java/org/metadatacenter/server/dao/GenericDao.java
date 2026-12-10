package org.metadatacenter.server.dao;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.exception.ArtifactServerResourceNotFoundException;
import org.metadatacenter.server.service.FieldNameInEx;

import java.io.IOException;
import java.util.List;

public interface GenericDao<K, T> {

  T create(T element) throws IOException;

  List<T> findAll() throws IOException;

  List<T> findAll(@Nullable Integer count, @Nullable Integer page, @Nullable List<String> fieldNames,
                  FieldNameInEx includeExclude) throws
      IOException;

  List<T> findAll(@Nullable List<String> fieldNames, FieldNameInEx includeExclude) throws IOException;

  @Nullable T find(K id) throws IOException;

  @Nullable ArtifactWithRevision<T> findWithRevision(K id) throws IOException;

  long getRevision(K id) throws ArtifactServerResourceNotFoundException;

  T update(K id, T content, long expectedRevision) throws ArtifactServerResourceNotFoundException, IOException;

  void delete(K id) throws ArtifactServerResourceNotFoundException, IOException;

  void delete(K id, long expectedRevision) throws ArtifactServerResourceNotFoundException, IOException;

  boolean exists(K id) throws IOException;

  void deleteAll();

  long count();
}
