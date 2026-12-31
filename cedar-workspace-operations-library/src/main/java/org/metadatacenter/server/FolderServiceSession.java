package org.metadatacenter.server;

import org.metadatacenter.model.request.ModifiedDateRange;
import org.metadatacenter.id.*;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.model.folderserver.extract.FolderServerArtifactExtract;
import org.metadatacenter.model.request.NodeListRequest;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

public interface FolderServiceSession {

  /** The first character of a folder name that no folder name may hold, or null when the name is allowed. */
  @Nullable String refusedFolderNameCharacter(String name);

  String normalizePath(String path);

  String getRootPath();

  FolderServerFolder findFolderById(CedarFolderId folderId);

  VersionedResource<FolderServerFolder> findVersionedFolderById(CedarFolderId folderId);

  List<FolderServerResourceExtract> findAllNodes(int limit, int offset, List<String> sortList);

  /** Internal index enumeration in immutable identifier order, strictly after the supplied id. */
  List<FileSystemResource> findAllNodesAfter(String afterId, int limit);

  long findAllNodesCount();

  FolderServerArtifact findArtifactById(CedarArtifactId artifactId);

  /**
   * The artifacts with these identifiers, keyed by identifier; an identifier nothing holds is left out. The graph
   * session answers in one read. This default reads them one by one, for a session that has no batched read.
   */
  default java.util.Map<String, FolderServerArtifact> findArtifactsByIds(
      java.util.Collection<CedarArtifactId> artifactIds) {
    java.util.Map<String, FolderServerArtifact> found = new java.util.LinkedHashMap<>();
    for (CedarArtifactId artifactId : artifactIds) {
      FolderServerArtifact artifact = findArtifactById(artifactId);
      if (artifact != null) {
        found.put(artifact.getId(), artifact);
      }
    }
    return found;
  }

  VersionedResource<FolderServerArtifact> findVersionedArtifactById(CedarArtifactId artifactId);

  FolderServerSchemaArtifact findSchemaArtifactById(CedarSchemaArtifactId artifactId);

  FileSystemResource findResourceById(CedarFilesystemResourceId resourceId);

  FolderServerFolder createFolderAsChildOfId(FolderServerFolder newFolder, @Nullable CedarFolderId parentFolderId, CedarFolderId newFolderId);

  FolderServerFolder createFolderAsChildOfId(FolderServerFolder newFolder, @Nullable CedarFolderId parentFolderId, CedarFolderId newFolderId, CedarUserId userId);

  /** As above, for the calling user, with {@code alongside} committed in the same transaction. */
  FolderServerFolder createFolderAsChildOfId(FolderServerFolder newFolder, @Nullable CedarFolderId parentFolderId,
                                             CedarFolderId newFolderId, GraphWrite alongside);

  /** As above, for the given user, with {@code alongside} committed in the same transaction. */
  FolderServerFolder createFolderAsChildOfId(FolderServerFolder newFolder, @Nullable CedarFolderId parentFolderId,
                                             CedarFolderId newFolderId, CedarUserId userId, GraphWrite alongside);

  FolderServerArtifact createResourceAsChildOfId(FolderServerArtifact newResource, CedarFolderId parentFolderId);

  FolderServerArtifact createResourceAsChildOfId(FolderServerArtifact newResource, CedarFolderId parentFolderId, @Nullable CedarUserId userId);

  /** Background clones must still belong to the enumerated owner when registered. */
  FolderServerArtifact createInstanceCloneAsChildOfId(FolderServerArtifact clone, CedarArtifactId sourceId,
                                                      CedarFolderId parentId, CedarUserId expectedOwner);

  default FolderServerArtifact createResourceWithCleanup(FolderServerArtifact artifact, CedarFolderId parentId,
                                                         String jobId) {
    return createResourceWithCleanup(artifact, parentId, jobId, null);
  }

  /** Registers a stored document, with the node carrying the times the document states when given. */
  default FolderServerArtifact createResourceWithCleanup(FolderServerArtifact artifact, CedarFolderId parentId, String jobId,
                                                         @Nullable ArtifactCreationProvenance stated) {
    return createResourceWithCleanup(artifact, parentId, jobId, stated, null);
  }

  /**
   * As above, with the document given for the projection the registration commits, so that what is
   * derived from the document survives a failure after the commit.
   */
  FolderServerArtifact createResourceWithCleanup(FolderServerArtifact artifact, CedarFolderId parentId, String jobId,
                                                 @Nullable ArtifactCreationProvenance stated,
                                                 @Nullable String projectionContent);

  /**
   * Retires the projection a registration committed, once the caller has indexed the new artifact
   * itself. A projection that has other work to do stays.
   */
  void retireRegistrationProjection(CedarArtifactId artifactId);

  default FolderServerArtifact createDraftWithCleanup(FolderServerArtifact draft, CedarFolderId parentId,
                                                      boolean propagateSharing, String jobId) {
    return createDraftWithCleanup(draft, parentId, propagateSharing, jobId, null);
  }

  default FolderServerArtifact createDraftWithCleanup(FolderServerArtifact draft, CedarFolderId parentId,
                                                      boolean propagateSharing, String jobId,
                                                      @Nullable ArtifactCreationProvenance stated) {
    return createDraftWithCleanup(draft, parentId, propagateSharing, jobId, stated, null);
  }

  /** As above, with the draft's document given for the projection the registration commits. */
  FolderServerArtifact createDraftWithCleanup(FolderServerArtifact draft, CedarFolderId parentId,
                                              boolean propagateSharing, String jobId,
                                              @Nullable ArtifactCreationProvenance stated,
                                              @Nullable String projectionContent);

  default FolderServerArtifact createInstanceCloneWithCleanup(FolderServerArtifact clone, CedarArtifactId sourceId,
                                                              CedarFolderId parentId, CedarUserId owner, String jobId) {
    return createInstanceCloneWithCleanup(clone, sourceId, parentId, owner, jobId, null);
  }

  FolderServerArtifact createInstanceCloneWithCleanup(FolderServerArtifact clone, CedarArtifactId sourceId,
                                                      CedarFolderId parentId, CedarUserId owner, String jobId,
                                                      ArtifactCreationProvenance stated);

  FolderServerFolder updateFolderById(CedarFolderId folderId, Map<NodeProperty, String> updateFields);

  VersionedResource<FolderServerFolder> updateFolderById(CedarFolderId folderId,
                                                           Map<NodeProperty, String> updateFields,
                                                           RevisionPrecondition precondition);

  /** As above, with {@code alongside} committed in the same transaction. */
  VersionedResource<FolderServerFolder> updateFolderById(CedarFolderId folderId,
                                                           Map<NodeProperty, String> updateFields,
                                                           RevisionPrecondition precondition,
                                                           GraphWrite alongside);

  FolderServerArtifact updateArtifactById(CedarArtifactId artifactId, CedarResourceType resourceType, Map<NodeProperty, String> updateFields);

  ArtifactGraphUpdateResult updateArtifactById(CedarArtifactId artifactId, CedarResourceType resourceType,
      Map<NodeProperty, String> updateFields, @Nullable String restoreJobId);

  /** Commits the document-derived work with the graph update, including on the compensation fallback path. */
  ArtifactGraphUpdateResult updateArtifactById(CedarArtifactId artifactId, CedarResourceType resourceType,
      Map<NodeProperty, String> updateFields, @Nullable String restoreJobId, @Nullable String projectionContent);

  /** A verbatim replacement projects its stated modification provenance, including explicit nulls. */
  ArtifactGraphUpdateResult updateArtifactById(CedarArtifactId artifactId, CedarResourceType resourceType,
      Map<NodeProperty, String> updateFields, @Nullable String restoreJobId, @Nullable String projectionContent,
      @Nullable ArtifactModificationProvenance modificationProvenance);

  boolean deleteFolderById(CedarFolderId folderId);

  boolean deleteFolderById(CedarFolderId folderId, RevisionPrecondition precondition);

  /** As above, with {@code alongside} committed in the same transaction. */
  boolean deleteFolderById(CedarFolderId folderId, RevisionPrecondition precondition, GraphWrite alongside);

  boolean deleteResourceById(CedarArtifactId resourceId);

  FolderServerFolder findFolderByPath(String path);

  FileSystemResource findFilesystemResourceByParentFolderIdAndName(CedarFolderId parentFolderId, String name);

  List<FolderServerFolder> findFolderPath(FolderServerFolder folder);

  List<FolderServerResourceExtract> findNodePathExtract(FileSystemResource node);

  /** Parent IDs for at most {@link GraphReadBatch#MAX_SIZE} resources, omitting those without a root-connected parent. */
  Map<String, String> findParentFolderIds(Collection<CedarFilesystemResourceId> resourceIds);

  /**
   * Every folder above each of at most {@link GraphReadBatch#MAX_SIZE} resources, from the root down to the
   * parent, and never the resource itself. A resource without a root-connected parent, the root among them, is
   * omitted.
   */
  Map<String, List<String>> findAncestorFolderIds(Collection<CedarFilesystemResourceId> resourceIds);

  List<FileSystemResource> findFolderContentsFiltered(CedarFolderId folderId, List<CedarResourceType> resourceTypeList, ResourceVersionFilter version,
                                                      ResourcePublicationStatusFilter publicationStatus, int limit, int offset,
                                                      List<String> sortList);

  List<FolderServerResourceExtract> findFolderContentsExtract(CedarFolderId folderId, NodeListRequest req);

  List<Map<String, Object>> findFolderContentsExtractMap(CedarFolderId folderId, NodeListRequest req, List<String> fieldNameList);

  long findFolderContentsCount(CedarFolderId folderId, NodeListRequest req);

  long findFolderContentsUnfilteredCount(CedarFolderId folderId);

  void addPathAndParentId(FolderServerFolder folder);

  void addPathAndParentId(FolderServerArtifact resource);

  /** Reuse an already read root-to-resource path when assembling a response. */
  void addPathAndParentId(FileSystemResource resource, List<FolderServerResourceExtract> path);

  boolean moveResource(CedarArtifactId sourceArtifactId, CedarFolderId targetFolderId);

  default VersionedResource<FolderServerArtifact> moveResource(CedarArtifactId sourceArtifactId,
                                                               CedarFolderId targetFolderId,
                                                               RevisionPrecondition precondition) {
    return moveResource(sourceArtifactId, targetFolderId, precondition, GraphWrite.NONE);
  }

  /** As above, with {@code alongside} committed in the same transaction. */
  VersionedResource<FolderServerArtifact> moveResource(CedarArtifactId sourceArtifactId,
                                                       CedarFolderId targetFolderId,
                                                       RevisionPrecondition precondition,
                                                       GraphWrite alongside);

  boolean moveFolder(CedarFolderId sourceFolderId, CedarFolderId targetFolderId);

  default VersionedResource<FolderServerFolder> moveFolder(CedarFolderId sourceFolderId,
                                                           CedarFolderId targetFolderId,
                                                           RevisionPrecondition precondition) {
    return moveFolder(sourceFolderId, targetFolderId, precondition, GraphWrite.NONE);
  }

  /** As above, with {@code alongside} committed in the same transaction. */
  VersionedResource<FolderServerFolder> moveFolder(CedarFolderId sourceFolderId,
                                                   CedarFolderId targetFolderId,
                                                   RevisionPrecondition precondition,
                                                   GraphWrite alongside);

  FolderServerFolder ensureUserHomeExists();

  List<FolderServerResourceExtract> viewSharedWithMe(List<CedarResourceType> resourceTypeList, ResourceVersionFilter version,
                                                     ResourcePublicationStatusFilter publicationStatus, int limit, int offset, List<String> sortList);

  List<FolderServerResourceExtract> viewSharedWithMe(List<CedarResourceType> resourceTypeList, ResourceVersionFilter version,
                                                     ResourcePublicationStatusFilter publicationStatus, int limit, int offset, List<String> sortList, ModifiedDateRange modified);

  List<FolderServerResourceExtract> viewSharedWithEverybody(List<CedarResourceType> resourceTypeList, ResourceVersionFilter version,
                                                            ResourcePublicationStatusFilter publicationStatus, int limit, int offset,
                                                            List<String> sortList);

  List<FolderServerResourceExtract> viewSharedWithEverybody(List<CedarResourceType> resourceTypeList, ResourceVersionFilter version,
                                                            ResourcePublicationStatusFilter publicationStatus, int limit, int offset,
                                                            List<String> sortList, ModifiedDateRange modified);

  long viewSharedWithMeCount(List<CedarResourceType> resourceTypeList, ResourceVersionFilter version,
                             ResourcePublicationStatusFilter publicationStatus);

  long viewSharedWithMeCount(List<CedarResourceType> resourceTypeList, ResourceVersionFilter version,
                             ResourcePublicationStatusFilter publicationStatus, ModifiedDateRange modified);

  /**
   * The identifiers of what the user owns inside folders they cannot open, with what they own below it. Shared
   * with Me lists these, and a search of it is given them.
   */
  List<String> ownedElsewhereIds();

  /**
   * The identifiers of what the user owns directly inside folders they cannot open (without descendants of
   * folders they own there), for the plain Shared with Me root listing.
   */
  default List<String> ownedElsewhereRootIds() {
    return ownedElsewhereIds();
  }

  long viewSharedWithEverybodyCount(List<CedarResourceType> resourceTypeList, ResourceVersionFilter version,
                                    ResourcePublicationStatusFilter publicationStatus);

  long viewSharedWithEverybodyCount(List<CedarResourceType> resourceTypeList, ResourceVersionFilter version,
                                    ResourcePublicationStatusFilter publicationStatus, ModifiedDateRange modified);

  List<FolderServerResourceExtract> viewAll(List<CedarResourceType> resourceTypeList, ResourceVersionFilter version,
                                            ResourcePublicationStatusFilter publicationStatus, int limit, int offset, List<String> sortList);

  List<FolderServerResourceExtract> viewAll(List<CedarResourceType> resourceTypeList, ResourceVersionFilter version,
                                            ResourcePublicationStatusFilter publicationStatus, int limit, int offset, List<String> sortList, ModifiedDateRange modified);

  long viewAllCount(List<CedarResourceType> resourceTypeList, ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus);

  long viewAllCount(List<CedarResourceType> resourceTypeList, ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus, ModifiedDateRange modified);

  List<FolderServerResourceExtract> viewSpecialFolders(int limit, int offset, List<String> sortList);

  List<FolderServerResourceExtract> viewSpecialFolders(int limit, int offset, List<String> sortList, ModifiedDateRange modified);

  long viewSpecialFoldersCount();

  long viewSpecialFoldersCount(ModifiedDateRange modified);

  List<FileSystemResource> findAllDescendantNodesById(CedarFolderId id);

  List<FileSystemResource> findAllChildArtifactsOfFolder(CedarFolderId id);

  List<FileSystemResource> findAllNodesVisibleByGroupId(CedarGroupId id);

  FolderServerFolder findHomeFolderOf();

  FolderServerFolder findHomeFolderOfUser(CedarUserId userId);

  FolderServerFolder createUserHomeFolder();

  /** Links an artifact to the one it was copied from, and commits the work of showing that in search. */
  boolean setDerivedFrom(CedarArtifactId newId, CedarArtifactId oldId);

  boolean setOpen(CedarArtifactId id);

  VersionedResource<FolderServerArtifact> setOpen(CedarArtifactId id, RevisionPrecondition precondition);

  boolean setOpen(CedarFolderId folderId);

  default VersionedResource<FolderServerFolder> setOpen(CedarFolderId folderId, RevisionPrecondition precondition) {
    return setOpen(folderId, precondition, GraphWrite.NONE);
  }

  /** As above, with {@code alongside} committed in the same transaction. */
  VersionedResource<FolderServerFolder> setOpen(CedarFolderId folderId, RevisionPrecondition precondition,
                                                GraphWrite alongside);

  boolean setNotOpen(CedarArtifactId id);

  VersionedResource<FolderServerArtifact> setNotOpen(CedarArtifactId id, RevisionPrecondition precondition);

  boolean setNotOpen(CedarFolderId id);

  default VersionedResource<FolderServerFolder> setNotOpen(CedarFolderId id, RevisionPrecondition precondition) {
    return setNotOpen(id, precondition, GraphWrite.NONE);
  }

  /** As above, with {@code alongside} committed in the same transaction. */
  VersionedResource<FolderServerFolder> setNotOpen(CedarFolderId id, RevisionPrecondition precondition,
                                                   GraphWrite alongside);

  long getNumberOfInstances(CedarTemplateId templateId);

  FolderServerArtifactExtract findResourceExtractById(CedarArtifactId id);

  List<FolderServerArtifactExtract> getVersionHistory(CedarSchemaArtifactId id);

  List<FolderServerArtifactExtract> getVersionHistoryWithPermission(CedarSchemaArtifactId id);

  List<FolderServerResourceExtract> searchIsBasedOn(List<CedarResourceType> resourceTypeList, CedarTemplateId isBasedOn, int limit, int offset,
                                                    List<String> sortList);

  List<FolderServerResourceExtract> searchIsBasedOn(List<CedarResourceType> resourceTypeList, CedarTemplateId isBasedOn, int limit, int offset,
                                                    List<String> sortList, ModifiedDateRange modified);

  long searchIsBasedOnCount(List<CedarResourceType> resourceTypeList, CedarTemplateId isBasedOn);

  long searchIsBasedOnCount(List<CedarResourceType> resourceTypeList, CedarTemplateId isBasedOn, ModifiedDateRange modified);

  @Nullable CedarResourceType getResourceType(CedarResourceId resourceId);

  boolean isArtifactOpenImplicitly(CedarArtifactId artifactId);

  /** The identifiers, among those given, of resources inside an open folder at any depth. */
  Set<String> findResourcesOpenThroughAFolder(Collection<String> resourceIds);

  long getFolderCount();

  /**
   * How many of {@link #getFolderCount()} are user home folders, and how many are system folders.
   *
   * <p>The search index never holds either kind, by the rule in {@code IndexUtils.needsIndexing}.
   * Anything comparing the graph's folder count with the index's needs these two to know what the
   * index is supposed to hold.
   */
  long getUserHomeFolderCount();

  long getSystemFolderCount();

  /**
   * The rest: folders that are neither, which is exactly what the search index holds. Counted in
   * its own right rather than derived, so that the three parts accounting for the total is
   * something that can be checked instead of something that is true by construction.
   */
  long getRegularFolderCount();

  FolderServerFolder getParentFolder(CedarArtifactId artifactId);

}
