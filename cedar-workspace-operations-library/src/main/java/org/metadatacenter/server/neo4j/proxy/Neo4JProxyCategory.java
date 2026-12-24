package org.metadatacenter.server.neo4j.proxy;

import java.util.HashMap;
import java.util.Collection;
import org.metadatacenter.server.neo4j.parameter.ParameterPlaceholder;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedCategories;
import org.metadatacenter.server.GraphReadBatch;
import org.metadatacenter.server.neo4j.VersionChainTransaction;

import com.fasterxml.jackson.databind.JsonNode;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.id.CedarArtifactId;
import org.metadatacenter.id.CedarCategoryId;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.model.folderserver.basic.FolderServerCategory;
import org.metadatacenter.model.folderserver.basic.FolderServerUser;
import org.metadatacenter.server.neo4j.CypherQuery;
import org.metadatacenter.server.neo4j.CypherQueryWithParameters;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.neo4j.cypher.parameter.CypherParamBuilderArtifact;
import org.metadatacenter.server.neo4j.cypher.parameter.CypherParamBuilderCategory;
import org.metadatacenter.server.neo4j.cypher.parameter.CypherParamBuilderFilesystemResource;
import org.metadatacenter.server.neo4j.cypher.query.CypherQueryBuilderCategory;
import org.metadatacenter.server.neo4j.cypher.query.CypherQueryBuilderGroup;
import org.metadatacenter.server.neo4j.parameter.CypherParameters;
import org.metadatacenter.server.RevisionConflictException;
import org.metadatacenter.server.RevisionPrecondition;
import org.metadatacenter.server.VersionedResource;
import org.metadatacenter.server.CategoryHierarchyConflictException;
import org.metadatacenter.server.CategoryNotEmptyException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Predicate;
import org.metadatacenter.util.json.JsonMapper;
import org.neo4j.driver.Record;
import org.neo4j.driver.Result;
import org.neo4j.driver.Transaction;
import org.neo4j.driver.types.Node;

import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.jspecify.annotations.Nullable;

public class Neo4JProxyCategory extends AbstractNeo4JProxy {

  Map<String, CedarNodeMaterializedCategories> getMaterializedCategoriesBatch(
      Collection<CedarArtifactId> ids) {
    var identifiers = GraphReadBatch.identifiers(ids);
    if (identifiers.isEmpty()) return Map.of();
    var params = new CypherParameters();
    params.put(ParameterPlaceholder.ID_LIST, identifiers);
    var query = new CypherQueryWithParameters(CypherQueryBuilderCategory.getMaterializedCategoriesBatch(), params);
    return executeInReadTransaction(tx -> {
      var result = new HashMap<String, CedarNodeMaterializedCategories>();
      for (var row : run(tx, query).list()) {
        var id = row.get("id").asString();
        var categories = new CedarNodeMaterializedCategories(id);
        row.get("categories").asList(value -> value.asString()).forEach(categories::addCategory);
        result.put(id, categories);
      }
      return result;
    }, "materializing category batch");
  }

  Neo4JProxyCategory(Neo4JProxies proxies, CedarConfig cedarConfig) {
    super(proxies, cedarConfig);
  }

  public @Nullable FolderServerCategory getRootCategory() {
    String cypher = CypherQueryBuilderCategory.getRootCategory();
    CypherParameters params = new CypherParameters();
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetOne(q, FolderServerCategory.class);
  }

  public @Nullable FolderServerCategory createCategory(@Nullable CedarCategoryId parentCategoryId, CedarCategoryId newCategoryId, String categoryName,
                                             String categoryDescription, String categoryIdentifier, CedarUserId userId) {
    return createCategory(parentCategoryId, newCategoryId, categoryName, categoryDescription, categoryIdentifier, userId,
        parentCategoryId != null);
  }

  public @Nullable FolderServerCategory createCategory(@Nullable CedarCategoryId parentCategoryId, CedarCategoryId newCategoryId, String categoryName,
                                             String categoryDescription, String categoryIdentifier, CedarUserId userId,
                                             boolean attachable) {
    String cypher = CypherQueryBuilderCategory.createCategory(parentCategoryId, userId);
    CypherParameters params = CypherParamBuilderCategory.createCategory(parentCategoryId, newCategoryId, categoryName, categoryDescription,
        categoryIdentifier, userId, attachable);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeWriteGetOne(q, FolderServerCategory.class);
  }

  public @Nullable FolderServerCategory reparentCategory(CedarCategoryId categoryId, CedarCategoryId newParentId) {
    String cypher = CypherQueryBuilderCategory.reparentCategory();
    CypherParameters params = CypherParamBuilderCategory.reparentCategory(categoryId, newParentId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeWriteGetOne(q, FolderServerCategory.class);
  }

  public @Nullable FolderServerCategory getCategoryByParentAndName(CedarCategoryId parentId, String name) {
    String cypher = CypherQueryBuilderCategory.getCategoryByParentAndName();
    CypherParameters params = CypherParamBuilderCategory.getCategoryByParentAndName(parentId, name);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetOne(q, FolderServerCategory.class);
  }

  public @Nullable FolderServerCategory getCategoryById(CedarCategoryId categoryId) {
    String cypher = CypherQueryBuilderCategory.getCategoryById();
    CypherParameters params = CypherParamBuilderCategory.matchId(categoryId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetOne(q, FolderServerCategory.class);
  }

  public VersionedResource<FolderServerCategory> getVersionedCategoryById(CedarCategoryId categoryId) {
    CypherQueryWithParameters query = new CypherQueryWithParameters(
        CypherQueryBuilderCategory.getVersionedCategoryById(), CypherParamBuilderCategory.matchId(categoryId));
    return executeInReadTransaction(tx -> readVersionedCategory(run(tx, query)), "reading a versioned category");
  }

  public @Nullable FolderServerCategory getCategoryByIdentifier(String identifier) {
    String cypher = CypherQueryBuilderCategory.getCategoryByIdentifier();
    CypherParameters params = CypherParamBuilderCategory.matchIdentifier(identifier);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetOne(q, FolderServerCategory.class);
  }

  public List<FolderServerCategory> getAllCategories(int limit, int offset) {
    String cypher = CypherQueryBuilderCategory.getAllCategories();
    CypherParameters params = CypherParamBuilderCategory.getAllCategories(limit, offset);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetList(q, FolderServerCategory.class);
  }

  public long getCategoryCount() {
    String cypher = CypherQueryBuilderCategory.getTotalCount();
    CypherParameters params = new CypherParameters();
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetLong(q);
  }

  public @Nullable FolderServerCategory updateCategoryById(CedarCategoryId categoryId, Map<NodeProperty, ?> updateFields, CedarUserId updatedBy) {
    String cypher = CypherQueryBuilderGroup.updateCategoryById(updateFields);
    CypherParameters params = CypherParamBuilderCategory.updateCategoryById(categoryId, updateFields, updatedBy);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeWriteGetOne(q, FolderServerCategory.class);
  }

  public VersionedResource<FolderServerCategory> updateCategoryById(CedarCategoryId categoryId,
                                                                     Map<NodeProperty, ?> updateFields,
                                                                     CedarUserId updatedBy,
                                                                     RevisionPrecondition precondition) {
    return executeInWriteTransaction(tx -> {
      Result locked = run(tx, new CypherQueryWithParameters(
          CypherQueryBuilderCategory.lockCategoryRevision(), CypherParamBuilderCategory.matchId(categoryId)));
      OptionalLong lockedRevision = readLockedRevision(locked);
      if (lockedRevision.isEmpty()) {
        return null;
      }
      long currentRevision = lockedRevision.getAsLong();
      if (!precondition.matches(currentRevision)) {
        throw new RevisionConflictException(currentRevision);
      }
      CypherParameters params = CypherParamBuilderCategory.updateCategoryById(categoryId, updateFields, updatedBy);
      return readVersionedCategory(run(tx, new CypherQueryWithParameters(
          CypherQueryBuilderGroup.updateCategoryById(updateFields), params)));
    }, "updating a versioned category");
  }

  public boolean deleteCategoryById(CedarCategoryId categoryId) {
    return deleteCategoryById(categoryId, RevisionPrecondition.any());
  }

  public boolean deleteCategoryById(CedarCategoryId categoryId, RevisionPrecondition precondition) {
    return executeInWriteTransaction(tx -> {
      CypherQueryWithParameters lock = new CypherQueryWithParameters(
          CypherQueryBuilderCategory.lockCategoryRevision(), CypherParamBuilderCategory.matchId(categoryId));
      Result locked = run(tx, lock);
      OptionalLong lockedRevision = readLockedRevision(locked);
      if (lockedRevision.isEmpty()) {
        return false;
      }
      long currentRevision = lockedRevision.getAsLong();
      if (!precondition.matches(currentRevision)) {
        throw new RevisionConflictException(currentRevision);
      }
      CypherQueryWithParameters blockersQuery = new CypherQueryWithParameters(
          CypherQueryBuilderCategory.getCategoryDeletionBlockers(), CypherParamBuilderCategory.matchId(categoryId));
      Record blockers = run(tx, blockersQuery).single();
      long childCategoryCount = blockers.get("childCategoryCount").asLong();
      long artifactCount = blockers.get("artifactCount").asLong();
      if (childCategoryCount > 0 || artifactCount > 0) {
        throw new CategoryNotEmptyException(childCategoryCount, artifactCount);
      }
      CypherQueryWithParameters delete = new CypherQueryWithParameters(
          CypherQueryBuilderCategory.deleteCategoryById(), CypherParamBuilderCategory.matchId(categoryId));
      return run(tx, delete).hasNext();
    }, "deleting a versioned category");
  }

  private Result run(Transaction tx, CypherQueryWithParameters query) {
    return tx.run(query.getRunnableQuery(), query.getParameterMap());
  }

  private @Nullable VersionedResource<FolderServerCategory> readVersionedCategory(Result result) {
    if (!result.hasNext()) {
      return null;
    }
    Record record = result.next();
    Node node = record.get("resource").asNode();
    JsonNode json = JsonMapper.STRICT_MAPPER.valueToTree(node.asMap());
    return new VersionedResource<>(buildClass(json, FolderServerCategory.class), record.get("revision").asLong());
  }

  public @Nullable FolderServerUser getCategoryOwner(CedarCategoryId categoryId) {
    String cypher = CypherQueryBuilderCategory.getCategoryOwner();
    CypherParameters params = CypherParamBuilderFilesystemResource.matchId(categoryId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetOne(q, FolderServerUser.class);
  }

  private boolean projectionsInitialized;

  private synchronized void initializeProjections() {
    if (!projectionsInitialized) {
      VersionChainTransaction.initialize(driver);
      projectionsInitialized = true;
    }
  }

  public boolean attachCategoryToArtifact(CedarCategoryId categoryId, CedarArtifactId artifactId) {
    return attachCategoriesToArtifact(List.of(categoryId), artifactId, ignored -> true);
  }

  public boolean attachCategoryToArtifact(CedarCategoryId categoryId, CedarArtifactId artifactId,
                                          Predicate<CedarCategoryId> canDetachAncestor) {
    return attachCategoriesToArtifact(List.of(categoryId), artifactId, canDetachAncestor);
  }

  public boolean attachCategoriesToArtifact(List<CedarCategoryId> categoryIds, CedarArtifactId artifactId) {
    return attachCategoriesToArtifact(categoryIds, artifactId, ignored -> true);
  }

  public boolean attachCategoriesToArtifact(List<CedarCategoryId> categoryIds, CedarArtifactId artifactId,
                                            Predicate<CedarCategoryId> canDetachAncestor) {
    if (categoryIds == null || categoryIds.isEmpty()) {
      return false;
    }
    Set<String> seen = new LinkedHashSet<>();
    for (CedarCategoryId categoryId : categoryIds) {
      String id = categoryId.getId();
      if (!seen.add(id)) {
        throw new CategoryHierarchyConflictException(
            CategoryHierarchyConflictException.Reason.DUPLICATE_IN_REQUEST,
            id, null, id, null,
            "A category cannot be attached more than once to the same artifact");
      }
    }
    List<String> requestedIds = new ArrayList<>(seen);
    CypherParameters batchParams = CypherParamBuilderCategory.categoryIdsAndArtifactId(requestedIds, artifactId);
    CypherQueryWithParameters metadataQuery = new CypherQueryWithParameters(
        CypherQueryBuilderCategory.getCategoriesMetadataByIdsForArtifact(), batchParams);
    CypherQueryWithParameters internalConflictQuery = new CypherQueryWithParameters(
        CypherQueryBuilderCategory.findHierarchyConflictInCategoryList(), batchParams);
    CypherQueryWithParameters alreadyAttachedQuery = new CypherQueryWithParameters(
        CypherQueryBuilderCategory.findAlreadyAttachedCategories(), batchParams);
    CypherQueryWithParameters attachedDescendantQuery = new CypherQueryWithParameters(
        CypherQueryBuilderCategory.findAttachedDescendantsOfRequested(), batchParams);
    CypherQueryWithParameters attachedAncestorsQuery = new CypherQueryWithParameters(
        CypherQueryBuilderCategory.findAttachedAncestorsOfRequested(), batchParams);
    CypherQueryWithParameters attachQuery = new CypherQueryWithParameters(
        CypherQueryBuilderCategory.attachCategoriesToArtifact(), batchParams);

    initializeProjections();
    return executeInWriteTransaction(tx -> {
      VersionChainTransaction.lock(tx);

      List<Record> metadataRows = run(tx, metadataQuery).list();
      if (metadataRows.size() != requestedIds.size()) {
        return false;
      }
      for (Record row : metadataRows) {
        boolean isRoot = row.get("parentCategoryId").isNull();
        boolean attachable = !isRoot && row.get("attachable").asBoolean(true);
        if (!attachable) {
          String id = row.get("id").asString();
          String name = row.get("name").asString("");
          throw new CategoryHierarchyConflictException(
              CategoryHierarchyConflictException.Reason.NOT_ATTACHABLE,
              id, name, null, null,
              "Category \"" + name + "\" only groups others and cannot be attached to artifacts");
        }
      }

      Result internalConflict = run(tx, internalConflictQuery);
      if (internalConflict.hasNext()) {
        Record row = internalConflict.next();
        String ancId = row.get("ancestorId").asString();
        String ancName = row.get("ancestorName").asString("");
        String descId = row.get("descendantId").asString();
        String descName = row.get("descendantName").asString("");
        throw new CategoryHierarchyConflictException(
            CategoryHierarchyConflictException.Reason.HIERARCHY_CONFLICT_IN_REQUEST,
            ancId, ancName, descId, descName,
            "Cannot attach both \"" + ancName + "\" and its subcategory \"" + descName + "\" to the same artifact");
      }

      Result alreadyAttached = run(tx, alreadyAttachedQuery);
      if (alreadyAttached.hasNext()) {
        Record row = alreadyAttached.next();
        String id = row.get("id").asString();
        String name = row.get("name").asString("");
        throw new CategoryHierarchyConflictException(
            CategoryHierarchyConflictException.Reason.ALREADY_ATTACHED,
            id, name, id, name,
            "Category \"" + name + "\" is already attached to this artifact");
      }

      Result attachedDescendant = run(tx, attachedDescendantQuery);
      if (attachedDescendant.hasNext()) {
        Record row = attachedDescendant.next();
        String reqId = row.get("reqId").asString();
        String reqName = row.get("reqName").asString("");
        String existingId = row.get("existingId").asString();
        String existingName = row.get("existingName").asString("");
        throw new CategoryHierarchyConflictException(
            CategoryHierarchyConflictException.Reason.ANCESTOR_OF_ATTACHED,
            reqId, reqName, existingId, existingName,
            "Cannot attach \"" + reqName + "\" because its subcategory \"" + existingName + "\" is already attached to this artifact");
      }

      List<Record> attachedAncestors = run(tx, attachedAncestorsQuery).list();
      if (!attachedAncestors.isEmpty()) {
        List<String> ancestorIdsToDetach = new ArrayList<>();
        for (Record row : attachedAncestors) {
          String ancId = row.get("ancestorId").asString();
          String ancName = row.get("ancestorName").asString("");
          if (!canDetachAncestor.test(CedarCategoryId.build(ancId))) {
            throw new CategoryHierarchyConflictException(
                CategoryHierarchyConflictException.Reason.DETACH_PERMISSION_REQUIRED,
                ancId, ancName, ancId, ancName,
                "Cannot replace \"" + ancName + "\" without permission to remove it from this artifact");
          }
          ancestorIdsToDetach.add(ancId);
        }
        CypherParameters detachParams = CypherParamBuilderCategory.categoryIdsAndArtifactId(ancestorIdsToDetach, artifactId);
        run(tx, new CypherQueryWithParameters(CypherQueryBuilderCategory.detachCategoriesFromArtifactByIds(), detachParams)).consume();
      }

      Result result = run(tx, attachQuery);
      if (!result.hasNext()) {
        return false;
      }
      boolean attached = result.next().get("attachedCount").asLong() == requestedIds.size();
      if (attached) VersionChainTransaction.enqueue(tx, artifactId.getId(), false);
      return attached;
    }, "attaching categories to artifact");
  }

  public boolean restoreCategoriesOnArtifact(List<CedarCategoryId> categoryIds, CedarArtifactId artifactId) {
    List<String> distinctCategoryIds = categoryIds.stream()
        .map(CedarCategoryId::getId)
        .distinct()
        .toList();
    if (distinctCategoryIds.isEmpty()) {
      return false;
    }
    String cypher = CypherQueryBuilderCategory.attachCategoriesToArtifact();
    CypherParameters params = CypherParamBuilderCategory.categoryIdsAndArtifactId(distinctCategoryIds, artifactId);
    CypherQueryWithParameters query = new CypherQueryWithParameters(cypher, params);
    initializeProjections();
    return executeInWriteTransaction(tx -> {
      VersionChainTransaction.lock(tx);
      Result result = run(tx, query);
      if (!result.hasNext()) {
        return false;
      }
      boolean attached = result.next().get("attachedCount").asLong() == distinctCategoryIds.size();
      if (attached) VersionChainTransaction.enqueue(tx, artifactId.getId(), false);
      return attached;
    }, "restoring categories on artifact");
  }

  public boolean detachCategoryFromArtifact(CedarCategoryId categoryId, CedarArtifactId artifactId) {
    String cypher = CypherQueryBuilderCategory.detachCategoryFromArtifact();
    CypherParameters params = CypherParamBuilderCategory.categoryIdAndArtifactId(categoryId, artifactId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    initializeProjections();
    return executeInWriteTransaction(tx -> {
      VersionChainTransaction.lock(tx);
      var category = runInTransactionGetOne(tx, q, FolderServerCategory.class);
      if (category != null) VersionChainTransaction.enqueue(tx, artifactId.getId(), false);
      return category != null;
    }, "changing artifact categories and recording reindex work");
  }

  public List<FolderServerCategory> getCategoryPaths(CedarArtifactId artifactId) {
    String cypher = CypherQueryBuilderCategory.getCategoryPathsByArtifactId();
    CypherParameters params = CypherParamBuilderArtifact.matchId(artifactId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetList(q, FolderServerCategory.class);
  }

  public List<CedarCategoryId> getCategoryPathIds(CedarArtifactId artifactId) {
    String cypher = CypherQueryBuilderCategory.getCategoryPathIdsByArtifactId();
    CypherParameters params = CypherParamBuilderArtifact.matchId(artifactId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetIdList(q, CedarCategoryId.class);
  }

  public List<CedarCategoryId> getCategoryIds(CedarArtifactId artifactId) {
    String cypher = CypherQueryBuilderCategory.getCategoryIdsByArtifactId();
    CypherParameters params = CypherParamBuilderArtifact.matchId(artifactId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetIdList(q, CedarCategoryId.class);
  }


  public List<FolderServerCategory> getCategoryPath(CedarCategoryId categoryId) {
    String cypher = CypherQueryBuilderCategory.getCategoryPath();
    CypherParameters params = CypherParamBuilderCategory.getCategoryById(categoryId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetList(q, FolderServerCategory.class);
  }
}
