package org.metadatacenter.server.neo4j.proxy;

import org.metadatacenter.model.request.ModifiedDateRange;
import org.metadatacenter.server.neo4j.cypher.query.ModifiedDateConditions;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.id.*;
import org.metadatacenter.model.CedarResource;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.server.neo4j.GraphTransactionTimeouts;
import org.metadatacenter.server.neo4j.CypherQuery;
import org.metadatacenter.server.neo4j.CypherQueryWithParameters;
import org.metadatacenter.server.neo4j.cypher.parameter.*;
import org.metadatacenter.server.neo4j.cypher.query.CypherQueryBuilderFilesystemResource;
import org.metadatacenter.server.neo4j.cypher.query.CypherQueryBuilderFolderContent;
import org.metadatacenter.server.neo4j.cypher.query.CypherQueryBuilderResource;
import org.metadatacenter.server.neo4j.parameter.CypherParameters;
import org.metadatacenter.server.neo4j.parameter.ParameterPlaceholder;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.metadatacenter.server.security.model.auth.CedarPermission.READ_NOT_READABLE_NODE;
import org.jspecify.annotations.Nullable;

public class Neo4JProxyResource extends AbstractNeo4JProxy {

  /** The most owned resources a search of what is shared with a user is given, well within what one search clause takes. */
  private static final int OWNED_ELSEWHERE_LIMIT = 10_000;

  Neo4JProxyResource(Neo4JProxies proxies, CedarConfig cedarConfig) {
    super(proxies, cedarConfig);
  }

  long findFolderContentsCount(CedarFolderId folderId, List<CedarResourceType> resourceTypeList, ResourceVersionFilter version,
                               ResourcePublicationStatusFilter publicationStatus) {
    return findFolderContentsCount(folderId, resourceTypeList, version, publicationStatus, ModifiedDateRange.ALL, null);
  }

  long findFolderContentsCount(CedarFolderId folderId, List<CedarResourceType> resourceTypeList, ResourceVersionFilter version,
                               ResourcePublicationStatusFilter publicationStatus, ModifiedDateRange modified,
                               @Nullable String categoryId) {
    String cypher = CypherQueryBuilderFolderContent.getFolderContentsFilteredCountQuery(version, publicationStatus, modified, categoryId);
    CypherParameters params = CypherParamBuilderFolderContent.getFolderContentsFilteredCountParameters(folderId, resourceTypeList, publicationStatus);
    ModifiedDateConditions.parameters(params, modified);
    if (categoryId != null) params.put(ParameterPlaceholder.CATEGORY_ID, categoryId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetLong(q);
  }

  long findFolderContentsUnfilteredCount(CedarFolderId folderId) {
    String cypher = CypherQueryBuilderFolderContent.getFolderContentsUnfilteredCountQuery();
    CypherParameters params = CypherParamBuilderFolder.matchId(folderId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetLong(q);
  }

  List<FileSystemResource> findAllNodesAfter(String afterId, int limit) {
    var params = new CypherParameters();
    params.put(ParameterPlaceholder.ID, afterId);
    params.put(ParameterPlaceholder.LIMIT, limit);
    var query = new CypherQueryWithParameters(
        CypherQueryBuilderFilesystemResource.getAllResourcesAfterQuery(), params);
    return executeReadGetList(query, FileSystemResource.class);
  }

  List<FolderServerResourceExtract> findAllNodes(long limit, long offset, List<String> sortList) {
    String cypher = CypherQueryBuilderFilesystemResource.getAllResourcesLookupQuery(sortList);
    CypherParameters params = CypherParamBuilderFilesystemResource.getAllResourcesLookupParameters(limit, offset);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetList(q, FolderServerResourceExtract.class);
  }

  private <T extends CedarResource> List<T> findFolderContentsFilteredGeneric(CedarFolderId folderId, Collection<CedarResourceType> resourceTypes,
                                                                              ResourceVersionFilter version,
                                                                              ResourcePublicationStatusFilter publicationStatus, int limit,
                                                                              int offset, List<String> sortList, Class<T> klazz) {
    String cypher = CypherQueryBuilderFolderContent.getFolderContentsFilteredLookupQuery(sortList, version, publicationStatus);
    CypherParameters params = CypherParamBuilderFolderContent.getFolderContentsFilteredLookupParameters(folderId, resourceTypes, publicationStatus,
        limit, offset);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetList(q, klazz);
  }

  List<FileSystemResource> findFolderContentsFiltered(CedarFolderId folderId, Collection<CedarResourceType> resourceTypes,
                                                      ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus, int limit,
                                                      int offset, List<String> sortList) {
    return findFolderContentsFilteredGeneric(folderId, resourceTypes, version, publicationStatus, limit, offset, sortList,
        FileSystemResource.class);
  }

  List<FolderServerResourceExtract> findFolderContentsExtract(CedarFolderId folderId, Collection<CedarResourceType> resourceTypes,
                                                              ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus,
                                                              long limit, long offset, List<String> sortList) {
    return findFolderContentsExtract(folderId, resourceTypes, version, publicationStatus, limit, offset, sortList, ModifiedDateRange.ALL, null);
  }

  List<FolderServerResourceExtract> findFolderContentsExtract(CedarFolderId folderId, Collection<CedarResourceType> resourceTypes,
                                                              ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus,
                                                              long limit, long offset, List<String> sortList, ModifiedDateRange modified,
                                                              @Nullable String categoryId) {
    String cypher = CypherQueryBuilderFolderContent.getFolderContentsFilteredLookupQuery(sortList, version, publicationStatus, modified, categoryId);
    CypherParameters params = CypherParamBuilderFolderContent.getFolderContentsFilteredLookupParameters(folderId, resourceTypes, publicationStatus,
        limit, offset);
    ModifiedDateConditions.parameters(params, modified);
    if (categoryId != null) params.put(ParameterPlaceholder.CATEGORY_ID, categoryId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetList(q, FolderServerResourceExtract.class);
  }

  List<Map<String, Object>> findFolderContentsExtractMap(CedarFolderId folderId, Collection<CedarResourceType> resourceTypes,
                                                         ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus,
                                                         long limit, long offset, List<String> sortList, CedarUserId ownerId,
                                                         List<String> fieldNameList) {
    return findFolderContentsExtractMap(folderId, resourceTypes, version, publicationStatus, limit, offset, sortList, ownerId, fieldNameList, ModifiedDateRange.ALL, null);
  }

  List<Map<String, Object>> findFolderContentsExtractMap(CedarFolderId folderId, Collection<CedarResourceType> resourceTypes,
                                                         ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus,
                                                         long limit, long offset, List<String> sortList, CedarUserId ownerId,
                                                         List<String> fieldNameList, ModifiedDateRange modified,
                                                         @Nullable String categoryId) {
    String cypher = CypherQueryBuilderFolderContent.getFolderContentsFilteredLookupQuery(sortList, version, publicationStatus, modified, categoryId);
    CypherParameters params = CypherParamBuilderFolderContent.getFolderContentsFilteredLookupParameters(folderId, resourceTypes, publicationStatus,
        limit, offset);
    ModifiedDateConditions.parameters(params, modified);
    if (categoryId != null) params.put(ParameterPlaceholder.CATEGORY_ID, categoryId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetMapList(q, fieldNameList);
  }

  @Nullable FileSystemResource findFilesystemResourceByParentFolderIdAndName(CedarFolderId parentId, String name) {
    String cypher = CypherQueryBuilderFilesystemResource.getResourceByParentIdAndName();
    CypherParameters params = CypherParamBuilderFilesystemResource.getResourceByParentIdAndName(parentId, name);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetOne(q, FileSystemResource.class);
  }

  public List<FolderServerResourceExtract> viewSharedWithMeFiltered(List<CedarResourceType> resourceTypes, ResourceVersionFilter version,
                                                                    ResourcePublicationStatusFilter publicationStatus
      , int limit, int offset, List<String> sortList, CedarUserId ownerId) {
    return viewSharedWithMeFiltered(resourceTypes, version, publicationStatus, limit, offset, sortList, ownerId, ModifiedDateRange.ALL);
  }

  public List<FolderServerResourceExtract> viewSharedWithMeFiltered(List<CedarResourceType> resourceTypes, ResourceVersionFilter version,
                                                                    ResourcePublicationStatusFilter publicationStatus
      , int limit, int offset, List<String> sortList, CedarUserId ownerId, ModifiedDateRange modified) {
    String cypher = CypherQueryBuilderResource.getSharedWithMeLookupQuery(version, publicationStatus, sortList, modified);
    CypherParameters params = CypherParamBuilderFilesystemResource.getSharedWithMeLookupParameters(resourceTypes, version, publicationStatus, limit
        , offset, ownerId);
    ModifiedDateConditions.parameters(params, modified);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetList(q, FolderServerResourceExtract.class);
  }

  public List<FolderServerResourceExtract> viewSharedWithEverybodyFiltered(List<CedarResourceType> resourceTypes, ResourceVersionFilter version,
                                                                           ResourcePublicationStatusFilter publicationStatus, int limit, int offset,
                                                                           List<String> sortList, CedarUserId ownerId) {
    return viewSharedWithEverybodyFiltered(resourceTypes, version, publicationStatus, limit, offset, sortList, ownerId, ModifiedDateRange.ALL);
  }

  public List<FolderServerResourceExtract> viewSharedWithEverybodyFiltered(List<CedarResourceType> resourceTypes, ResourceVersionFilter version,
                                                                           ResourcePublicationStatusFilter publicationStatus, int limit, int offset,
                                                                           List<String> sortList, CedarUserId ownerId, ModifiedDateRange modified) {
    String cypher = CypherQueryBuilderFilesystemResource.getSharedWithEverybodyLookupQuery(version, publicationStatus, sortList, modified);
    CypherParameters params = CypherParamBuilderFilesystemResource.getSharedWithEverybodyLookupParameters(resourceTypes, version, publicationStatus
        , limit, offset, ownerId);
    ModifiedDateConditions.parameters(params, modified);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetList(q, FolderServerResourceExtract.class);
  }

  public long viewSharedWithMeFilteredCount(List<CedarResourceType> resourceTypes, ResourceVersionFilter version,
                                            ResourcePublicationStatusFilter publicationStatus, CedarUserId ownerId) {
    return viewSharedWithMeFilteredCount(resourceTypes, version, publicationStatus, ownerId, ModifiedDateRange.ALL);
  }

  public long viewSharedWithMeFilteredCount(List<CedarResourceType> resourceTypes, ResourceVersionFilter version,
                                            ResourcePublicationStatusFilter publicationStatus, CedarUserId ownerId, ModifiedDateRange modified) {
    String cypher = CypherQueryBuilderResource.getSharedWithMeCountQuery(version, publicationStatus, modified);
    CypherParameters params = CypherParamBuilderFilesystemResource.getSharedWithMeCountParameters(resourceTypes, version, publicationStatus, ownerId);
    ModifiedDateConditions.parameters(params, modified);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetLong(q);
  }

  public List<String> ownedElsewhereIds(CedarUserId userId) {
    return ownedElsewhereIds(userId, CypherQueryBuilderResource.getOwnedElsewhereIdsQuery());
  }

  public List<String> ownedElsewhereRootIds(CedarUserId userId) {
    return ownedElsewhereIds(userId, CypherQueryBuilderResource.getOwnedElsewhereRootIdsQuery());
  }

  private List<String> ownedElsewhereIds(CedarUserId userId, String cypher) {
    CypherParameters params = new CypherParameters();
    params.put(ParameterPlaceholder.USER_ID, userId);
    params.put(ParameterPlaceholder.LIMIT, OWNED_ELSEWHERE_LIMIT);
    List<String> ids = executeReadGetStringList(new CypherQueryWithParameters(cypher, params));
    if (ids.size() == OWNED_ELSEWHERE_LIMIT) {
      log.warn("A user owns at least {} resources inside folders they cannot open. A search of what is shared with"
          + " them finds only these: {}", OWNED_ELSEWHERE_LIMIT, userId.getId());
    }
    return ids;
  }

  public long viewSharedWithEverybodyFilteredCount(List<CedarResourceType> resourceTypes, ResourceVersionFilter version,
                                                   ResourcePublicationStatusFilter publicationStatus, CedarUserId ownerId) {
    return viewSharedWithEverybodyFilteredCount(resourceTypes, version, publicationStatus, ownerId, ModifiedDateRange.ALL);
  }

  public long viewSharedWithEverybodyFilteredCount(List<CedarResourceType> resourceTypes, ResourceVersionFilter version,
                                                   ResourcePublicationStatusFilter publicationStatus, CedarUserId ownerId, ModifiedDateRange modified) {
    String cypher = CypherQueryBuilderFilesystemResource.getSharedWithEverybodyCountQuery(version, publicationStatus, modified);
    CypherParameters params = CypherParamBuilderFilesystemResource.getSharedWithEverybodyCountParameters(resourceTypes, version, publicationStatus,
        ownerId);
    ModifiedDateConditions.parameters(params, modified);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetLong(q);
  }

  public List<FolderServerResourceExtract> viewSpecialFoldersFiltered(int limit, int offset, List<String> sortList, CedarUser cu) {
    return viewSpecialFoldersFiltered(limit, offset, sortList, cu, ModifiedDateRange.ALL);
  }

  public List<FolderServerResourceExtract> viewSpecialFoldersFiltered(int limit, int offset, List<String> sortList, CedarUser cu, ModifiedDateRange modified) {
    boolean addPermissionConditions = true;
    if (cu.has(READ_NOT_READABLE_NODE)) {
      addPermissionConditions = false;
    }
    String cypher = CypherQueryBuilderResource.getSpecialFoldersLookupQuery(sortList, addPermissionConditions, modified);
    CypherParameters params = CypherParamBuilderFilesystemResource.getSpecialFoldersLookupParameters(limit, offset, cu.getResourceId());
    ModifiedDateConditions.parameters(params, modified);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetList(q, FolderServerResourceExtract.class);
  }

  public long viewSpecialFoldersFilteredCount(CedarUser cu) {
    return viewSpecialFoldersFilteredCount(cu, ModifiedDateRange.ALL);
  }

  public long viewSpecialFoldersFilteredCount(CedarUser cu, ModifiedDateRange modified) {
    boolean addPermissionConditions = true;
    if (cu.has(READ_NOT_READABLE_NODE)) {
      addPermissionConditions = false;
    }
    String cypher = CypherQueryBuilderResource.getSpecialFoldersCountQuery(addPermissionConditions, modified);
    CypherParameters params = CypherParamBuilderFilesystemResource.getSpecialFoldersCountParameters(cu.getResourceId());
    ModifiedDateConditions.parameters(params, modified);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetLong(q);
  }

  public List<FolderServerResourceExtract> viewAllFiltered(List<CedarResourceType> resourceTypes, ResourceVersionFilter version,
                                                           ResourcePublicationStatusFilter publicationStatus, long limit, long offset,
                                                           List<String> sortList, CedarUser cu) {
    return viewAllFiltered(resourceTypes, version, publicationStatus, limit, offset, sortList, cu, ModifiedDateRange.ALL);
  }

  public List<FolderServerResourceExtract> viewAllFiltered(List<CedarResourceType> resourceTypes, ResourceVersionFilter version,
                                                           ResourcePublicationStatusFilter publicationStatus, long limit, long offset,
                                                           List<String> sortList, CedarUser cu, ModifiedDateRange modified) {
    boolean addPermissionConditions = true;
    if (cu.has(READ_NOT_READABLE_NODE)) {
      addPermissionConditions = false;
    }
    String cypher = CypherQueryBuilderResource.getAllLookupQuery(version, publicationStatus, sortList, addPermissionConditions, modified);
    CypherParameters params = CypherParamBuilderFilesystemResource.getAllLookupParameters(resourceTypes, version, publicationStatus, limit, offset,
        cu.getResourceId(), addPermissionConditions);
    ModifiedDateConditions.parameters(params, modified);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetList(q, FolderServerResourceExtract.class);
  }

  public long viewAllFilteredCount(List<CedarResourceType> resourceTypes, ResourceVersionFilter version,
                                   ResourcePublicationStatusFilter publicationStatus, CedarUser cu) {
    return viewAllFilteredCount(resourceTypes, version, publicationStatus, cu, ModifiedDateRange.ALL);
  }

  public long viewAllFilteredCount(List<CedarResourceType> resourceTypes, ResourceVersionFilter version,
                                   ResourcePublicationStatusFilter publicationStatus, CedarUser cu, ModifiedDateRange modified) {
    boolean addPermissionConditions = true;
    if (cu.has(READ_NOT_READABLE_NODE)) {
      addPermissionConditions = false;
    }
    String cypher = CypherQueryBuilderResource.getAllCountQuery(version, publicationStatus, addPermissionConditions, modified);
    CypherParameters params = CypherParamBuilderFilesystemResource.getAllCountParameters(resourceTypes, version, publicationStatus,
        cu.getResourceId(), addPermissionConditions);
    ModifiedDateConditions.parameters(params, modified);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetLong(q);
  }

  public List<FileSystemResource> findAllDescendantResourcesByFolderId(CedarFolderId folderId) {
    String cypher = CypherQueryBuilderFilesystemResource.getAllDescendantResources();
    CypherParameters params = CypherParamBuilderFilesystemResource.matchId(folderId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetList(q, FileSystemResource.class);
  }

  public List<FileSystemResource> findAllFilesystemResourcesVisibleByGroupId(CedarGroupId id) {
    String cypher = CypherQueryBuilderFilesystemResource.getAllVisibleByGroupQuery();
    CypherParameters params = CypherParamBuilderGroup.matchId(id);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    // Only the worker's permission recalculation runs this, and it took up to 49 seconds in production.
    return executeReadGetList(q, FileSystemResource.class, GraphTransactionTimeouts.longRunning());
  }

  public List<FolderServerResourceExtract> searchIsBasedOn(List<CedarResourceType> resourceTypes, CedarTemplateId isBasedOnId, int limit, int offset,
                                                           List<String> sortList, CedarUser cu) {
    return searchIsBasedOn(resourceTypes, isBasedOnId, limit, offset, sortList, cu, ModifiedDateRange.ALL);
  }

  public List<FolderServerResourceExtract> searchIsBasedOn(List<CedarResourceType> resourceTypes, CedarTemplateId isBasedOnId, int limit, int offset,
                                                           List<String> sortList, CedarUser cu, ModifiedDateRange modified) {
    boolean addPermissionConditions = true;
    if (cu.has(READ_NOT_READABLE_NODE)) {
      addPermissionConditions = false;
    }
    String cypher = CypherQueryBuilderResource.getSearchIsBasedOnLookupQuery(sortList, addPermissionConditions, modified);
    CypherParameters params = CypherParamBuilderFilesystemResource.getSearchIsBasedOnLookupParameters(resourceTypes, isBasedOnId, limit, offset,
        cu.getResourceId(), addPermissionConditions);
    ModifiedDateConditions.parameters(params, modified);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetList(q, FolderServerResourceExtract.class);
  }

  public long searchIsBasedOnCount(List<CedarResourceType> resourceTypes, CedarTemplateId isBasedOn, CedarUser cu) {
    return searchIsBasedOnCount(resourceTypes, isBasedOn, cu, ModifiedDateRange.ALL);
  }

  public long searchIsBasedOnCount(List<CedarResourceType> resourceTypes, CedarTemplateId isBasedOn, CedarUser cu, ModifiedDateRange modified) {
    boolean addPermissionConditions = true;
    if (cu.has(READ_NOT_READABLE_NODE)) {
      addPermissionConditions = false;
    }
    String cypher = CypherQueryBuilderResource.getSearchIsBasedOnCountQuery(addPermissionConditions, modified);
    CypherParameters params = CypherParamBuilderFilesystemResource.getSearchIsBasedOnCountParameters(resourceTypes, isBasedOn, cu.getResourceId(),
        addPermissionConditions);
    ModifiedDateConditions.parameters(params, modified);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetLong(q);
  }

  public @Nullable CedarResourceType getResourceType(CedarResourceId resourceId, CedarUserId ownerId) {
    String cypher = CypherQueryBuilderResource.getResourceTypeById();
    CypherParameters params = CypherParamBuilderResource.matchId(resourceId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    String typeString = executeReadGetString(q);
    return CedarResourceType.forValue(typeString);
  }

  public Set<String> findResourcesOpenThroughAFolder(Collection<String> resourceIds) {
    if (resourceIds.isEmpty()) {
      return Set.of();
    }
    CypherParameters params = new CypherParameters();
    params.put(ParameterPlaceholder.ID_LIST, List.copyOf(resourceIds));
    CypherQuery q = new CypherQueryWithParameters(CypherQueryBuilderFilesystemResource.findResourcesOpenThroughAFolder(),
        params);
    return Set.copyOf(executeReadGetStringList(q));
  }

  public boolean isFileSystemResourceOpenImplicitly(CedarFilesystemResourceId cedarFilesystemResourceIdId) {
    String cypher = CypherQueryBuilderFilesystemResource.isFileSystemResourceOpenImplicitly();
    CypherParameters params = CypherParamBuilderFilesystemResource.getResourceByIdParameters(proxies.pathUtil.getRootPath(), cedarFilesystemResourceIdId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    List<FileSystemResource> fileSystemResources = executeReadGetList(q, FileSystemResource.class);
    return fileSystemResources.size() > 0;
  }
}
