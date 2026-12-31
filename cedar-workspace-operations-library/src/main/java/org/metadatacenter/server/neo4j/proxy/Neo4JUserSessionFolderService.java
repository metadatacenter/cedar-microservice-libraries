package org.metadatacenter.server.neo4j.proxy;

import org.metadatacenter.server.ArtifactCreationProvenance;
import org.metadatacenter.server.ArtifactGraphUpdateResult;

import org.metadatacenter.model.request.ModifiedDateRange;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.id.*;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact;
import org.metadatacenter.model.folderserver.extract.FolderServerArtifactExtract;
import org.metadatacenter.model.folderserver.extract.FolderServerFolderExtract;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.model.request.NodeListRequest;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.GraphWrite;
import org.metadatacenter.server.RevisionPrecondition;
import org.metadatacenter.server.SiblingNameConflictException;
import org.metadatacenter.server.VersionedResource;
import org.metadatacenter.server.neo4j.AbstractNeo4JUserSession;
import org.metadatacenter.server.neo4j.Neo4jConfig;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;
import org.metadatacenter.util.CedarUserNameUtil;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

public class Neo4JUserSessionFolderService extends AbstractNeo4JUserSession implements FolderServiceSession {

  /** How many people sharing one display name get a home folder before the name counts as unusable. */
  private static final int MAX_HOMES_PER_DISPLAY_NAME = 1000;

  private Neo4JUserSessionFolderService(CedarConfig cedarConfig, Neo4JProxies proxies, @Nullable CedarUser cu,
                                        @Nullable String globalRequestId, @Nullable String localRequestId) {
    super(cedarConfig, proxies, cu, globalRequestId, localRequestId);
  }

  public static FolderServiceSession get(CedarConfig cedarConfig, Neo4JProxies proxies, @Nullable CedarUser cedarUser,
                                         @Nullable String globalRequestId, @Nullable String localRequestId) {
    return new Neo4JUserSessionFolderService(cedarConfig, proxies, cedarUser, globalRequestId, localRequestId);
  }

  @Override
  public FolderServerArtifact createResourceAsChildOfId(FolderServerArtifact newResource,
                                                        CedarFolderId parentFolderId) {
    return createResourceAsChildOfId(newResource, parentFolderId, cu.getResourceId());
  }

  public FolderServerArtifact createResourceAsChildOfId(FolderServerArtifact newResource,
                                                        CedarFolderId parentFolderId, CedarUserId userId) {
    newResource.setCreatedByTotal(userId);
    return proxies.artifact().createResourceAsChildOfId(newResource, parentFolderId);
  }

  @Override
  public FolderServerArtifact createInstanceCloneAsChildOfId(FolderServerArtifact clone, CedarArtifactId sourceId,
                                                             CedarFolderId parentId, CedarUserId expectedOwner) {
    clone.setCreatedByTotal(expectedOwner);
    return proxies.artifact().createInstanceCloneAsChildOfId(clone, sourceId, parentId, expectedOwner);
  }

  @Override
  public FolderServerArtifact createResourceWithCleanup(FolderServerArtifact artifact, CedarFolderId parentId, String jobId,
                                                        @Nullable ArtifactCreationProvenance stated,
                                                        @Nullable String projectionContent) {
    artifact.setCreatedByTotal(cu.getResourceId());
    return proxies.artifact().createResourceAsChildOfId(artifact, parentId, jobId, stated, projectionContent);
  }

  @Override
  public void retireRegistrationProjection(CedarArtifactId artifactId) {
    proxies.artifact().retireRegistrationProjection(artifactId);
  }

  @Override
  public FolderServerArtifact createDraftWithCleanup(FolderServerArtifact draft, CedarFolderId parentId,
                                                     boolean sharing, String jobId,
                                                     @Nullable ArtifactCreationProvenance stated,
                                                     @Nullable String projectionContent) {
    draft.setCreatedByTotal(cu.getResourceId());
    return proxies.artifact().createDraftAsChildOfId(draft, parentId, sharing, jobId, stated, projectionContent);
  }

  @Override
  public FolderServerArtifact createInstanceCloneWithCleanup(FolderServerArtifact clone, CedarArtifactId sourceId,
      CedarFolderId parentId, CedarUserId owner, String jobId, ArtifactCreationProvenance stated) {
    clone.setCreatedByTotal(owner);
    return proxies.artifact().createInstanceCloneAsChildOfId(clone, sourceId, parentId, owner, jobId, stated);
  }

  @Override
  public @Nullable FolderServerFolder updateFolderById(CedarFolderId folderId, Map<NodeProperty, String> updateFields) {
    return proxies.folder().updateFolderById(folderId, updateFields, cu.getResourceId());
  }

  @Override
  public VersionedResource<FolderServerFolder> updateFolderById(CedarFolderId folderId,
                                                                 Map<NodeProperty, String> updateFields,
                                                                 RevisionPrecondition precondition) {
    return updateFolderById(folderId, updateFields, precondition, GraphWrite.NONE);
  }

  @Override
  public VersionedResource<FolderServerFolder> updateFolderById(CedarFolderId folderId,
                                                                 Map<NodeProperty, String> updateFields,
                                                                 RevisionPrecondition precondition,
                                                                 GraphWrite alongside) {
    return proxies.folder().updateFolderById(folderId, updateFields, cu.getResourceId(), precondition, alongside);
  }

  @Override
  public FolderServerArtifact updateArtifactById(CedarArtifactId artifactId, CedarResourceType resourceType,
                                                 Map<NodeProperty, String> updateFields) {
    return proxies.artifact().updateArtifactById(artifactId, updateFields, cu.getResourceId());
  }

  @Override
  public ArtifactGraphUpdateResult updateArtifactById(CedarArtifactId artifactId, CedarResourceType resourceType,
      Map<NodeProperty, String> updateFields, @Nullable String restoreJobId) {
    return proxies.artifact().updateArtifactById(artifactId, updateFields, cu.getResourceId(), restoreJobId);
  }

  @Override
  public ArtifactGraphUpdateResult updateArtifactById(CedarArtifactId artifactId, CedarResourceType resourceType,
      Map<NodeProperty, String> updateFields, @Nullable String restoreJobId, @Nullable String projectionContent) {
    return proxies.artifact().updateArtifactById(artifactId, updateFields, cu.getResourceId(), restoreJobId, projectionContent);
  }

  @Override
  public ArtifactGraphUpdateResult updateArtifactById(CedarArtifactId artifactId, CedarResourceType resourceType,
      Map<NodeProperty, String> updateFields, String restoreJobId, String projectionContent,
      org.metadatacenter.server.@Nullable ArtifactModificationProvenance modificationProvenance) {
    return proxies.artifact().updateArtifactById(artifactId, updateFields, cu.getResourceId(), restoreJobId,
        projectionContent, modificationProvenance);
  }

  @Override
  public VersionedResource<FolderServerArtifact> findVersionedArtifactById(CedarArtifactId artifactId) {
    return proxies.artifact().findVersionedArtifactById(artifactId);
  }

  @Override
  public boolean deleteFolderById(CedarFolderId folderId) {
    return proxies.folder().deleteFolderById(folderId);
  }

  @Override
  public boolean deleteFolderById(CedarFolderId folderId, RevisionPrecondition precondition) {
    return deleteFolderById(folderId, precondition, GraphWrite.NONE);
  }

  @Override
  public boolean deleteFolderById(CedarFolderId folderId, RevisionPrecondition precondition, GraphWrite alongside) {
    return proxies.folder().deleteFolderById(folderId, precondition, alongside);
  }

  @Override
  public boolean deleteResourceById(CedarArtifactId artifactId) {
    return proxies.artifact().deleteArtifactById(artifactId);
  }

  private void setPaths(FileSystemResource node, List<? extends FileSystemResource> path) {
    node.setPath(getPathString(path));
    node.setParentPath(getParentPathString(path));
  }

  @Override
  public void addPathAndParentId(FolderServerFolder folder) {
    if (folder != null) {
      List<FolderServerFolder> path = findFolderPath(folder);
      if (path != null) {
        setPaths(folder, path);
      }
    }
  }

  @Override
  public void addPathAndParentId(FolderServerArtifact artifact) {
    if (artifact != null) {
      List<FileSystemResource> path = proxies.filesystemResource().findResourcePathById(artifact.getResourceId());
      if (path != null) {
        setPaths(artifact, path);
      }
    }
  }

  private @Nullable String getParentPathString(List<? extends FileSystemResource> path) {
    List<FileSystemResource> p = new ArrayList<>(path);
    if (path.size() > 0) {
      p.removeLast();
    } else {
      return null;
    }
    return getPathString(p);
  }

  @Override
  public void addPathAndParentId(FileSystemResource resource, List<FolderServerResourceExtract> path) {
    if (resource == null || path == null) return;
    StringBuilder text = new StringBuilder();
    boolean separator = false;
    String parent = null;
    for (var entry : path) {
      parent = text.length() == 0 ? null : text.toString();
      if (separator) text.append(proxies.pathUtil.getSeparator());
      if (entry instanceof FolderServerFolderExtract folder
          && !folder.isRoot()) separator = true;
      text.append(entry.getName());
    }
    resource.setPath(text.length() == 0 ? null : text.toString());
    resource.setParentPath(parent);
  }

  private @Nullable String getPathString(List<? extends FileSystemResource> path) {
    StringBuilder sb = new StringBuilder();
    boolean addSeparator = false;
    for (FileSystemResource node : path) {
      if (addSeparator) {
        sb.append(proxies.pathUtil.getSeparator());
      }
      if (node instanceof FolderServerFolder) {
        if (!((FolderServerFolder) node).isRoot()) {
          addSeparator = true;
        }
      }
      sb.append(node.getName());
    }
    return sb.length() == 0 ? null : sb.toString();
  }

  @Override
  public @Nullable String refusedFolderNameCharacter(String name) {
    return proxies.pathUtil.refusedCharacter(name);
  }

  @Override
  public long findFolderContentsCount(CedarFolderId folderId, NodeListRequest req) {
    return proxies.resource().findFolderContentsCount(folderId, req.getResourceTypes(), req.getVersion(),
        req.getPublicationStatus(), req.getModified(), req.getCategoryId());
  }

  @Override
  public long findFolderContentsUnfilteredCount(CedarFolderId folderId) {
    return proxies.resource().findFolderContentsUnfilteredCount(folderId);
  }

  @Override
  public @Nullable FolderServerArtifact findArtifactById(CedarArtifactId artifactId) {
    return proxies.artifact().findArtifactById(artifactId);
  }

  @Override
  public java.util.Map<String, FolderServerArtifact> findArtifactsByIds(
      java.util.Collection<CedarArtifactId> artifactIds) {
    return proxies.artifact().findArtifactsByIds(artifactIds);
  }

  @Override
  public @Nullable FolderServerSchemaArtifact findSchemaArtifactById(CedarSchemaArtifactId artifactId) {
    return proxies.artifact().findSchemaArtifactById(artifactId);
  }

  @Override
  public @Nullable FileSystemResource findResourceById(CedarFilesystemResourceId resourceId) {
    return proxies.filesystemResource().findResourceById(resourceId);
  }

  @Override
  public List<FolderServerResourceExtract> findAllNodes(int limit, int offset, List<String> sortList) {
    return proxies.resource().findAllNodes(limit, offset, sortList);
  }

  @Override
  public List<FileSystemResource> findAllNodesAfter(String afterId, int limit) {
    return proxies.resource().findAllNodesAfter(afterId, limit);
  }

  @Override
  public long findAllNodesCount() {
    return proxies.filesystemResource().findAllNodesCount();
  }

  @Override
  public List<FileSystemResource> findFolderContentsFiltered(CedarFolderId folderId,
                                                             List<CedarResourceType> resourceTypeList,
                                                             ResourceVersionFilter version,
                                                             ResourcePublicationStatusFilter publicationStatus,
                                                             int limit, int offset, List<String> sortList) {
    return proxies.resource().findFolderContentsFiltered(folderId, resourceTypeList, version, publicationStatus,
        limit, offset, sortList);
  }

  @Override
  public List<FolderServerResourceExtract> findFolderContentsExtract(CedarFolderId folderId, NodeListRequest req) {
    return proxies.resource().findFolderContentsExtract(folderId, req.getResourceTypes(), req.getVersion(),
        req.getPublicationStatus(),
        req.getLimit(), req.getOffset(), req.getSort(), req.getModified(), req.getCategoryId());
  }

  @Override
  public List<Map<String, Object>> findFolderContentsExtractMap(CedarFolderId folderId, NodeListRequest req,
                                                                List<String> fieldNameList) {
    return proxies.resource().findFolderContentsExtractMap(folderId, req.getResourceTypes(), req.getVersion(),
        req.getPublicationStatus(),
        req.getLimit(), req.getOffset(), req.getSort(), cu.getResourceId(), fieldNameList, req.getModified(), req.getCategoryId());
  }

  @Override
  public String getRootPath() {
    return proxies.pathUtil.getRootPath();
  }

  @Override
  public @Nullable FolderServerFolder findFolderById(CedarFolderId folderId) {
    return proxies.folder().findFolderById(folderId);
  }

  @Override
  public VersionedResource<FolderServerFolder> findVersionedFolderById(CedarFolderId folderId) {
    return proxies.folder().findVersionedFolderById(folderId);
  }

  @Override
  public @Nullable FolderServerFolder findFolderByPath(String path) {
    return proxies.folder().findFolderByPath(path);
  }

  @Override
  public @Nullable FileSystemResource findFilesystemResourceByParentFolderIdAndName(CedarFolderId parentFolderId, String name) {
    return proxies.resource().findFilesystemResourceByParentFolderIdAndName(parentFolderId, name);
  }

  @Override
  public @Nullable FolderServerFolder createFolderAsChildOfId(FolderServerFolder newFolder, @Nullable CedarFolderId parentFolderId,
                                                    CedarFolderId newFolderId) {
    return createFolderAsChildOfId(newFolder, parentFolderId, newFolderId, cu.getResourceId());
  }

  public @Nullable FolderServerFolder createFolderAsChildOfId(FolderServerFolder newFolder, @Nullable CedarFolderId parentFolderId,
                                                    CedarFolderId newFolderId, CedarUserId userId) {
    return createFolderAsChildOfId(newFolder, parentFolderId, newFolderId, userId, GraphWrite.NONE);
  }

  @Override
  public @Nullable FolderServerFolder createFolderAsChildOfId(FolderServerFolder newFolder, @Nullable CedarFolderId parentFolderId,
                                                    CedarFolderId newFolderId, GraphWrite alongside) {
    return createFolderAsChildOfId(newFolder, parentFolderId, newFolderId, cu.getResourceId(), alongside);
  }

  @Override
  public @Nullable FolderServerFolder createFolderAsChildOfId(FolderServerFolder newFolder, @Nullable CedarFolderId parentFolderId,
                                                    CedarFolderId newFolderId, CedarUserId userId, GraphWrite alongside) {
    newFolder.setCreatedByTotal(userId);
    return proxies.folder().createFolderAsChildOfId(newFolder, parentFolderId, newFolderId, alongside);
  }

  @Override
  public boolean moveResource(CedarArtifactId sourceArtifactId, CedarFolderId targetFolderId) {
    return proxies.artifact().moveArtifact(sourceArtifactId, targetFolderId);
  }

  @Override
  public @Nullable VersionedResource<FolderServerArtifact> moveResource(CedarArtifactId sourceArtifactId,
                                                                        CedarFolderId targetFolderId,
                                                                        RevisionPrecondition precondition,
                                                                        GraphWrite alongside) {
    return proxies.artifact().moveArtifact(sourceArtifactId, targetFolderId, precondition, alongside);
  }

  @Override
  public boolean moveFolder(CedarFolderId sourceFolderId, CedarFolderId targetFolderId) {
    return proxies.folder().moveFolder(sourceFolderId, targetFolderId);
  }

  @Override
  public @Nullable VersionedResource<FolderServerFolder> moveFolder(CedarFolderId sourceFolderId,
                                                                    CedarFolderId targetFolderId,
                                                                    RevisionPrecondition precondition,
                                                                    GraphWrite alongside) {
    return proxies.folder().moveFolder(sourceFolderId, targetFolderId, precondition, alongside);
  }

  @Override
  public String normalizePath(String path) {
    return proxies.pathUtil.normalizePath(path);
  }

  @Override
  public List<FolderServerFolder> findFolderPath(FolderServerFolder folder) {
    if (folder.isRoot()) {
      List<FolderServerFolder> pathInfo = new ArrayList<>();
      pathInfo.add(folder);
      return pathInfo;
    } else {
      return proxies.folder().findFolderPathById(folder.getResourceId());
    }
  }

  @Override
  public List<FolderServerResourceExtract> findNodePathExtract(FileSystemResource node) {
    if (node instanceof FolderServerFolder && ((FolderServerFolder) node).isRoot()) {
      List<FolderServerResourceExtract> pathInfo = new ArrayList<>();
      pathInfo.add(FolderServerFolderExtract.fromFolder((FolderServerFolder) node));
      return pathInfo;
    } else {
      return proxies.filesystemResource().findFilesystemResourcePathExtractById(node.getResourceId());
    }
  }

  @Override
  public Map<String, String> findParentFolderIds(Collection<CedarFilesystemResourceId> resourceIds) {
    return proxies.filesystemResource().findParentFolderIds(resourceIds);
  }

  @Override
  public Map<String, List<String>> findAncestorFolderIds(Collection<CedarFilesystemResourceId> resourceIds) {
    return proxies.filesystemResource().findAncestorFolderIds(resourceIds);
  }

  @Override
  public FolderServerFolder ensureUserHomeExists() {
    FolderServerFolder currentUserHomeFolder = findHomeFolderOf();
    if (currentUserHomeFolder == null) {
      currentUserHomeFolder = createUserHomeFolder();
      cu.setHomeFolderId(currentUserHomeFolder.getId());
      proxies.user().setHomeFolderId(cu.getResourceId(), currentUserHomeFolder.getId());
    }
    return currentUserHomeFolder;
  }

  @Override
  public List<FolderServerResourceExtract> viewSharedWithMe(List<CedarResourceType> resourceTypeList,
                                                            ResourceVersionFilter version,
                                                            ResourcePublicationStatusFilter publicationStatus,
                                                            int limit, int offset,
                                                            List<String> sortList) {
    return viewSharedWithMe(resourceTypeList, version, publicationStatus, limit, offset, sortList, ModifiedDateRange.ALL);
  }

  public List<FolderServerResourceExtract> viewSharedWithMe(List<CedarResourceType> resourceTypeList,
                                                            ResourceVersionFilter version,
                                                            ResourcePublicationStatusFilter publicationStatus,
                                                            int limit, int offset,
                                                            List<String> sortList, ModifiedDateRange modified) {
    return proxies.resource().viewSharedWithMeFiltered(resourceTypeList, version, publicationStatus, limit, offset,
        sortList, cu.getResourceId(), modified);
  }

  @Override
  public List<FolderServerResourceExtract> viewSharedWithEverybody(List<CedarResourceType> resourceTypeList,
                                                                   ResourceVersionFilter version,
                                                                   ResourcePublicationStatusFilter publicationStatus,
                                                                   int limit, int offset,
                                                                   List<String> sortList) {
    return viewSharedWithEverybody(resourceTypeList, version, publicationStatus, limit, offset, sortList, ModifiedDateRange.ALL);
  }

  public List<FolderServerResourceExtract> viewSharedWithEverybody(List<CedarResourceType> resourceTypeList,
                                                                   ResourceVersionFilter version,
                                                                   ResourcePublicationStatusFilter publicationStatus,
                                                                   int limit, int offset,
                                                                   List<String> sortList, ModifiedDateRange modified) {
    return proxies.resource().viewSharedWithEverybodyFiltered(resourceTypeList, version, publicationStatus, limit,
        offset, sortList,
        cu.getResourceId(), modified);
  }

  @Override
  public long viewSharedWithMeCount(List<CedarResourceType> resourceTypeList, ResourceVersionFilter version,
                                    ResourcePublicationStatusFilter publicationStatus) {
    return viewSharedWithMeCount(resourceTypeList, version, publicationStatus, ModifiedDateRange.ALL);
  }

  public long viewSharedWithMeCount(List<CedarResourceType> resourceTypeList, ResourceVersionFilter version,
                                    ResourcePublicationStatusFilter publicationStatus, ModifiedDateRange modified) {
    return proxies.resource().viewSharedWithMeFilteredCount(resourceTypeList, version, publicationStatus,
        cu.getResourceId(), modified);
  }

  @Override
  public List<String> ownedElsewhereIds() {
    return proxies.resource().ownedElsewhereIds(cu.getResourceId());
  }

  @Override
  public List<String> ownedElsewhereRootIds() {
    return proxies.resource().ownedElsewhereRootIds(cu.getResourceId());
  }

  @Override
  public long viewSharedWithEverybodyCount(List<CedarResourceType> resourceTypeList, ResourceVersionFilter version,
                                           ResourcePublicationStatusFilter publicationStatus) {
    return viewSharedWithEverybodyCount(resourceTypeList, version, publicationStatus, ModifiedDateRange.ALL);
  }

  public long viewSharedWithEverybodyCount(List<CedarResourceType> resourceTypeList, ResourceVersionFilter version,
                                           ResourcePublicationStatusFilter publicationStatus, ModifiedDateRange modified) {
    return proxies.resource().viewSharedWithEverybodyFilteredCount(resourceTypeList, version, publicationStatus,
        cu.getResourceId(), modified);
  }

  @Override
  public List<FolderServerResourceExtract> viewAll(List<CedarResourceType> resourceTypeList,
                                                   ResourceVersionFilter version,
                                                   ResourcePublicationStatusFilter publicationStatus, int limit,
                                                   int offset, List<String> sortList) {
    return viewAll(resourceTypeList, version, publicationStatus, limit, offset, sortList, ModifiedDateRange.ALL);
  }

  public List<FolderServerResourceExtract> viewAll(List<CedarResourceType> resourceTypeList,
                                                   ResourceVersionFilter version,
                                                   ResourcePublicationStatusFilter publicationStatus, int limit,
                                                   int offset, List<String> sortList, ModifiedDateRange modified) {
    return proxies.resource().viewAllFiltered(resourceTypeList, version, publicationStatus, limit, offset, sortList,
        cu, modified);
  }

  @Override
  public long viewAllCount(List<CedarResourceType> resourceTypeList, ResourceVersionFilter version,
                           ResourcePublicationStatusFilter publicationStatus) {
    return viewAllCount(resourceTypeList, version, publicationStatus, ModifiedDateRange.ALL);
  }

  public long viewAllCount(List<CedarResourceType> resourceTypeList, ResourceVersionFilter version,
                           ResourcePublicationStatusFilter publicationStatus, ModifiedDateRange modified) {
    return proxies.resource().viewAllFilteredCount(resourceTypeList, version, publicationStatus, cu, modified);
  }

  @Override
  public List<FolderServerResourceExtract> viewSpecialFolders(int limit, int offset, List<String> sortList) {
    return viewSpecialFolders(limit, offset, sortList, ModifiedDateRange.ALL);
  }

  public List<FolderServerResourceExtract> viewSpecialFolders(int limit, int offset, List<String> sortList, ModifiedDateRange modified) {
    return proxies.resource().viewSpecialFoldersFiltered(limit, offset, sortList, cu, modified);
  }

  @Override
  public long viewSpecialFoldersCount() {
    return viewSpecialFoldersCount(ModifiedDateRange.ALL);
  }

  public long viewSpecialFoldersCount(ModifiedDateRange modified) {
    return proxies.resource().viewSpecialFoldersFilteredCount(cu, modified);
  }

  @Override
  public List<FileSystemResource> findAllDescendantNodesById(CedarFolderId folderId) {
    return proxies.resource().findAllDescendantResourcesByFolderId(folderId);
  }

  @Override
  public List<FileSystemResource> findAllChildArtifactsOfFolder(CedarFolderId id) {
    return proxies.folder().findAllChildArtifactsOfFolder(id);
  }

  @Override
  public List<FileSystemResource> findAllNodesVisibleByGroupId(CedarGroupId id) {
    return proxies.resource().findAllFilesystemResourcesVisibleByGroupId(id);
  }

  @Override
  public @Nullable FolderServerFolder findHomeFolderOf() {
    return proxies.folder().findHomeFolderOf(cu.getResourceId());
  }

  public @Nullable FolderServerFolder findHomeFolderOfUser(CedarUserId userId) {
    return proxies.folder().findHomeFolderOf(userId);
  }

  /**
   * Creates the caller's home folder, named after the caller. Two people can share a display name while
   * the folders of the users folder cannot, so a name already taken is followed by the first free number,
   * as in "Jane Smith (2)".
   */
  @Override
  public FolderServerFolder createUserHomeFolder() {
    CedarUserId userId = cu.getResourceId();
    Neo4jConfig config = proxies.config;
    FolderServerFolder usersFolder = findFolderByPath(config.getUsersFolderPath());
    if (usersFolder == null) {
      throw new IllegalStateException("The users folder " + config.getUsersFolderPath() + " does not exist");
    }
    String name = CedarUserNameUtil.getDisplayName(cedarConfig, cu);
    String description = CedarUserNameUtil.getHomeFolderDescription(cedarConfig, cu);
    if (name == null || description == null) {
      throw new IllegalStateException("The user " + cu.getId() + " has no display name or home folder description");
    }
    for (int ordinal = 1; ordinal <= MAX_HOMES_PER_DISPLAY_NAME; ordinal++) {
      FolderServerFolder newUserHome = new FolderServerFolder();
      newUserHome.setName(ordinal == 1 ? name : name + " (" + ordinal + ")");
      newUserHome.setDescription(description);
      newUserHome.setRoot(false);
      newUserHome.setSystem(false);
      newUserHome.setUserHome(true);
      newUserHome.setCreatedByTotal(userId);
      newUserHome.setHomeOf(userId.getId());
      CedarFolderId newHomeFolderId = linkedDataUtil.buildNewLinkedDataIdObject(CedarFolderId.class);
      try {
        FolderServerFolder created = createFolderAsChildOfId(newUserHome, usersFolder.getResourceId(), newHomeFolderId);
        if (created == null) {
          throw new IllegalStateException("The home folder of " + userId.getId() + " could not be created");
        }
        return created;
      } catch (SiblingNameConflictException taken) {
        // The folder holding the name can be this user's own, created by a sign-in running beside this one.
        FolderServerFolder ownHome = findHomeFolderOf();
        if (ownHome != null) {
          return ownHome;
        }
      }
    }
    throw new IllegalStateException("The home folder of " + userId.getId() + " could not be created: "
        + MAX_HOMES_PER_DISPLAY_NAME + " folders already carry the user's display name");
  }

  @Override
  public boolean setDerivedFrom(CedarArtifactId newId, CedarArtifactId oldId) {
    return proxies.artifact().setDerivedFrom(newId, oldId);
  }

  @Override
  public boolean setOpen(CedarArtifactId artifactId) {
    return proxies.artifact().setOpen(artifactId);
  }

  @Override
  public VersionedResource<FolderServerArtifact> setOpen(CedarArtifactId artifactId,
                                                          RevisionPrecondition precondition) {
    return proxies.artifact().setOpen(artifactId, precondition);
  }

  @Override
  public boolean setNotOpen(CedarArtifactId artifactId) {
    return proxies.artifact().setNotOpen(artifactId);
  }

  @Override
  public VersionedResource<FolderServerArtifact> setNotOpen(CedarArtifactId artifactId,
                                                             RevisionPrecondition precondition) {
    return proxies.artifact().setNotOpen(artifactId, precondition);
  }

  @Override
  public boolean setOpen(CedarFolderId folderId) {
    return proxies.artifact().setOpen(folderId);
  }

  @Override
  public VersionedResource<FolderServerFolder> setOpen(CedarFolderId folderId,
                                                        RevisionPrecondition precondition,
                                                        GraphWrite alongside) {
    return proxies.folder().setOpen(folderId, precondition, alongside);
  }

  @Override
  public boolean setNotOpen(CedarFolderId folderId) {
    return proxies.artifact().setNotOpen(folderId);
  }

  @Override
  public VersionedResource<FolderServerFolder> setNotOpen(CedarFolderId folderId,
                                                           RevisionPrecondition precondition,
                                                           GraphWrite alongside) {
    return proxies.folder().setNotOpen(folderId, precondition, alongside);
  }

  @Override
  public long getNumberOfInstances(CedarTemplateId templateId) {
    return proxies.artifact().getIsBasedOnCount(templateId);
  }

  @Override
  public @Nullable FolderServerArtifactExtract findResourceExtractById(CedarArtifactId artifactId) {
    return proxies.artifact().findResourceExtractById(artifactId);
  }

  @Override
  public List<FolderServerArtifactExtract> getVersionHistory(CedarSchemaArtifactId artifactId) {
    return proxies.artifact().getVersionHistory(artifactId);
  }

  @Override
  public List<FolderServerArtifactExtract> getVersionHistoryWithPermission(CedarSchemaArtifactId artifactId) {
    return proxies.artifact().getVersionHistoryWithPermission(artifactId, cu.getResourceId());
  }

  @Override
  public List<FolderServerResourceExtract> searchIsBasedOn(List<CedarResourceType> resourceTypeList,
                                                           CedarTemplateId isBasedOnId, int limit,
                                                           int offset, List<String> sortList) {
    return searchIsBasedOn(resourceTypeList, isBasedOnId, limit, offset, sortList, ModifiedDateRange.ALL);
  }

  public List<FolderServerResourceExtract> searchIsBasedOn(List<CedarResourceType> resourceTypeList,
                                                           CedarTemplateId isBasedOnId, int limit,
                                                           int offset, List<String> sortList, ModifiedDateRange modified) {
    return proxies.resource().searchIsBasedOn(resourceTypeList, isBasedOnId, limit, offset, sortList, cu, modified);
  }

  @Override
  public long searchIsBasedOnCount(List<CedarResourceType> resourceTypeList, CedarTemplateId isBasedOnId) {
    return searchIsBasedOnCount(resourceTypeList, isBasedOnId, ModifiedDateRange.ALL);
  }

  public long searchIsBasedOnCount(List<CedarResourceType> resourceTypeList, CedarTemplateId isBasedOnId, ModifiedDateRange modified) {
    return proxies.resource().searchIsBasedOnCount(resourceTypeList, isBasedOnId, cu, modified);
  }

  @Override
  public @Nullable CedarResourceType getResourceType(CedarResourceId resourceId) {
    return proxies.resource().getResourceType(resourceId, cu.getResourceId());
  }

  @Override
  public boolean isArtifactOpenImplicitly(CedarArtifactId artifactId) {
    return proxies.resource().isFileSystemResourceOpenImplicitly(artifactId);
  }

  @Override
  public Set<String> findResourcesOpenThroughAFolder(Collection<String> resourceIds) {
    return proxies.resource().findResourcesOpenThroughAFolder(resourceIds);
  }

  @Override
  public long getFolderCount() {
    return proxies.folder().getFolderCount();
  }

  @Override
  public long getUserHomeFolderCount() {
    return proxies.folder().getUserHomeFolderCount();
  }

  @Override
  public long getRegularFolderCount() {
    return proxies.folder().getRegularFolderCount();
  }

  @Override
  public long getSystemFolderCount() {
    return proxies.folder().getSystemFolderCount();
  }

  @Override
  public @Nullable FolderServerFolder getParentFolder(CedarArtifactId artifactId) {
    return proxies.folder().getParentFolder(artifactId);
  }
}
