package org.metadatacenter.server;

import org.metadatacenter.id.CedarArtifactId;
import org.metadatacenter.id.CedarCategoryId;
import org.metadatacenter.model.folderserver.basic.FolderServerCategory;
import org.metadatacenter.model.folderserver.extract.FolderServerCategoryExtract;
import org.metadatacenter.model.folderserver.extract.FolderServerCategoryExtractWithChildren;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedCategories;

import java.util.List;
import java.util.Collection;
import java.util.Map;

public interface CategoryServiceSession {

  /** Category ancestors for at most {@link GraphReadBatch#MAX_SIZE} artifacts; missing artifacts are omitted. */
  Map<String, CedarNodeMaterializedCategories> getArtifactsMaterializedCategories(Collection<CedarArtifactId> ids);

  FolderServerCategory createCategory(CedarCategoryId parentId, String name, String description, String identifier);

  FolderServerCategory createCategory(CedarCategoryId parentId, String name, String description, String identifier,
                                      boolean attachable);

  FolderServerCategory getCategoryById(CedarCategoryId categoryId);

  VersionedResource<FolderServerCategory> getVersionedCategoryById(CedarCategoryId categoryId);

  FolderServerCategory getCategoryByParentAndName(CedarCategoryId parentId, String name);

  List<FolderServerCategory> getAllCategories(int limit, int offset);

  long getCategoryCount();

  FolderServerCategory updateCategoryById(CedarCategoryId categoryId, Map<NodeProperty, ?> updateFields);

  VersionedResource<FolderServerCategory> updateCategoryById(CedarCategoryId categoryId,
                                                               Map<NodeProperty, ?> updateFields,
                                                               RevisionPrecondition precondition);

  boolean deleteCategoryById(CedarCategoryId categoryId);

  boolean deleteCategoryById(CedarCategoryId categoryId, RevisionPrecondition precondition);

  FolderServerCategory getRootCategory();

  FolderServerCategoryExtractWithChildren getCategoryTree();

  boolean attachCategoryToArtifact(CedarCategoryId categoryId, CedarArtifactId artifactId);

  boolean attachCategoriesToArtifact(List<CedarCategoryId> categoryIds, CedarArtifactId artifactId);

  /**
   * Restores historical category assignments during archive import without applying live
   * attachability or hierarchy-replacement checks.
   */
  boolean restoreCategoriesOnArtifact(List<CedarCategoryId> categoryIds, CedarArtifactId artifactId);

  boolean detachCategoryFromArtifact(CedarCategoryId categoryId, CedarArtifactId artifactId);

  CedarNodeMaterializedCategories getArtifactMaterializedCategories(CedarArtifactId artifactId);

  List<List<FolderServerCategoryExtract>> getAttachedCategoryPaths(CedarArtifactId artifactId);

  List<CedarCategoryId> getAttachedCategoryIds(CedarArtifactId artifactId);

  List<FolderServerCategoryExtract> getCategoryPath(CedarCategoryId cid);
}
