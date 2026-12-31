package org.metadatacenter.server.neo4j.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.id.CedarArtifactId;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.model.CedarResource;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.server.neo4j.CypherQuery;
import org.metadatacenter.server.neo4j.CypherQueryWithParameters;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.neo4j.cypher.parameter.CypherParamBuilderArtifact;
import org.metadatacenter.server.neo4j.cypher.parameter.CypherParamBuilderFolder;
import org.metadatacenter.server.neo4j.cypher.parameter.CypherParamBuilderUser;
import org.metadatacenter.server.neo4j.cypher.query.CypherQueryBuilderFolder;
import org.metadatacenter.server.neo4j.parameter.CypherParameters;
import org.metadatacenter.server.GraphWrite;
import org.metadatacenter.server.RevisionConflictException;
import org.metadatacenter.server.RevisionPrecondition;
import org.metadatacenter.server.VersionedResource;
import org.metadatacenter.util.json.JsonMapper;
import org.neo4j.driver.Record;
import org.neo4j.driver.Result;
import org.neo4j.driver.Transaction;
import org.neo4j.driver.types.Node;

import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.jspecify.annotations.Nullable;

public class Neo4JProxyFolder extends AbstractNeo4JProxy {

  Neo4JProxyFolder(Neo4JProxies proxies, CedarConfig cedarConfig) {
    super(proxies, cedarConfig);
  }

  boolean moveFolder(CedarFolderId sourceFolderId, CedarFolderId targetFolderId) {
    return moveFolder(sourceFolderId, targetFolderId, RevisionPrecondition.any()) != null;
  }

  @Nullable VersionedResource<FolderServerFolder> moveFolder(CedarFolderId sourceFolderId,
                                                    CedarFolderId targetFolderId,
                                                    RevisionPrecondition precondition) {
    return moveFolder(sourceFolderId, targetFolderId, precondition, GraphWrite.NONE);
  }

  @Nullable VersionedResource<FolderServerFolder> moveFolder(CedarFolderId sourceFolderId,
                                                    CedarFolderId targetFolderId,
                                                    RevisionPrecondition precondition,
                                                    GraphWrite alongside) {
    if (sourceFolderId.getId().equals(targetFolderId.getId())) {
      return null;
    }
    return executeInWriteTransaction(tx -> {
      Result locked = run(tx, new CypherQueryWithParameters(
          CypherQueryBuilderFolder.lockFolderRevision(), CypherParamBuilderFolder.matchId(sourceFolderId)));
      if (!locked.hasNext()) {
        return null;
      }
      long currentRevision = locked.next().get("revision").asLong();
      if (!precondition.matches(currentRevision)) {
        throw new RevisionConflictException(currentRevision);
      }
      CypherParameters params = CypherParamBuilderFolder.matchFolderIdAndParentFolderId(
          sourceFolderId, targetFolderId);
      try {
        return readVersionedFolder(run(tx, new CypherQueryWithParameters(
            CypherQueryBuilderFolder.moveFolder(), params)));
      } catch (org.neo4j.driver.exceptions.ClientException e) {
        if ("Neo.ClientError.Statement.EntityNotFound".equals(e.code())) {
          return null;
        }
        throw e;
      }
    }, alongside, "moving a versioned folder");
  }

  @Nullable FolderServerFolder updateFolderById(CedarFolderId folderId, Map<NodeProperty, String> updateFields,
                                      CedarUserId updatedBy) {
    String cypher = CypherQueryBuilderFolder.updateFolderById(updateFields);
    CypherParameters params = CypherParamBuilderFolder.updateFolderById(folderId, updateFields, updatedBy);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeWriteGetOne(q, FolderServerFolder.class);
  }

  VersionedResource<FolderServerFolder> updateFolderById(CedarFolderId folderId,
                                                          Map<NodeProperty, String> updateFields,
                                                          CedarUserId updatedBy,
                                                          RevisionPrecondition precondition,
                                                          GraphWrite alongside) {
    return executeInWriteTransaction(tx -> {
      Result locked = run(tx, new CypherQueryWithParameters(
          CypherQueryBuilderFolder.lockFolderRevision(), CypherParamBuilderFolder.matchId(folderId)));
      OptionalLong lockedRevision = readLockedRevision(locked);
      if (lockedRevision.isEmpty()) {
        return null;
      }
      long currentRevision = lockedRevision.getAsLong();
      if (!precondition.matches(currentRevision)) {
        throw new RevisionConflictException(currentRevision);
      }
      CypherParameters params = CypherParamBuilderFolder.updateFolderById(folderId, updateFields, updatedBy);
      return readVersionedFolder(run(tx, new CypherQueryWithParameters(
          CypherQueryBuilderFolder.updateFolderById(updateFields), params)));
    }, alongside, "updating a versioned folder");
  }

  boolean deleteFolderById(CedarFolderId folderId) {
    return deleteFolderById(folderId, RevisionPrecondition.any(), GraphWrite.NONE);
  }

  boolean deleteFolderById(CedarFolderId folderId, RevisionPrecondition precondition, GraphWrite alongside) {
    return executeInWriteTransaction(tx -> {
      CypherQueryWithParameters lock = new CypherQueryWithParameters(
          CypherQueryBuilderFolder.lockFolderRevision(), CypherParamBuilderFolder.matchId(folderId));
      Result locked = run(tx, lock);
      OptionalLong lockedRevision = readLockedRevision(locked);
      if (lockedRevision.isEmpty()) {
        return false;
      }
      long currentRevision = lockedRevision.getAsLong();
      if (!precondition.matches(currentRevision)) {
        throw new RevisionConflictException(currentRevision);
      }

      CypherQueryWithParameters delete = new CypherQueryWithParameters(
          CypherQueryBuilderFolder.deleteEmptyFolderById(), CypherParamBuilderFolder.matchId(folderId));
      return run(tx, delete).hasNext();
    }, alongside, "deleting a versioned empty folder");
  }

  VersionedResource<FolderServerFolder> findVersionedFolderById(CedarFolderId folderId) {
    CypherQueryWithParameters query = new CypherQueryWithParameters(
        CypherQueryBuilderFolder.getVersionedFolderById(), CypherParamBuilderFolder.matchId(folderId));
    return executeInReadTransaction(tx -> readVersionedFolder(run(tx, query)), "reading a versioned folder");
  }

  VersionedResource<FolderServerFolder> setOpen(CedarFolderId folderId, RevisionPrecondition precondition,
                                                GraphWrite alongside) {
    return setOpenState(folderId, precondition, true, alongside);
  }

  VersionedResource<FolderServerFolder> setNotOpen(CedarFolderId folderId, RevisionPrecondition precondition,
                                                   GraphWrite alongside) {
    return setOpenState(folderId, precondition, false, alongside);
  }

  private VersionedResource<FolderServerFolder> setOpenState(CedarFolderId folderId,
                                                              RevisionPrecondition precondition,
                                                              boolean open,
                                                              GraphWrite alongside) {
    return executeInWriteTransaction(tx -> {
      CypherParameters params = CypherParamBuilderFolder.matchId(folderId);
      Result locked = run(tx, new CypherQueryWithParameters(
          CypherQueryBuilderFolder.lockFolderRevision(), params));
      if (!locked.hasNext()) {
        return null;
      }
      long currentRevision = locked.next().get("revision").asLong();
      if (!precondition.matches(currentRevision)) {
        throw new RevisionConflictException(currentRevision);
      }
      String cypher = open ? CypherQueryBuilderFolder.setOpen() : CypherQueryBuilderFolder.setNotOpen();
      return readVersionedFolder(run(tx, new CypherQueryWithParameters(cypher, params)));
    }, alongside, open ? "making a folder open" : "making a folder not open");
  }

  private Result run(Transaction tx, CypherQueryWithParameters query) {
    return tx.run(query.getRunnableQuery(), query.getParameterMap());
  }

  private @Nullable VersionedResource<FolderServerFolder> readVersionedFolder(Result result) {
    if (!result.hasNext()) {
      return null;
    }
    Record record = result.next();
    Node node = record.get("resource").asNode();
    JsonNode json = JsonMapper.STRICT_MAPPER.valueToTree(node.asMap());
    return new VersionedResource<>(buildClass(json, FolderServerFolder.class), record.get("revision").asLong());
  }

  List<FolderServerFolder> findFolderPathByPath(String path) {
    int cnt = proxies.pathUtil.getPathDepth(path);
    String cypher = CypherQueryBuilderFolder.getFolderLookupQueryByDepth(cnt);
    CypherParameters params = CypherParamBuilderFolder.getFolderLookupByDepthParameters(proxies.pathUtil, path);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetList(q, FolderServerFolder.class);
  }

  private <T extends CedarResource> List<T> findFolderPathGenericById(CedarFolderId id, Class<T> klazz) {
    String cypher = CypherQueryBuilderFolder.getFolderLookupQueryById();
    CypherParameters params = CypherParamBuilderFolder.getFolderLookupByIdParameters(proxies.pathUtil.getRootPath(),
        id);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetList(q, klazz);
  }

  List<FolderServerFolder> findFolderPathById(CedarFolderId id) {
    return findFolderPathGenericById(id, FolderServerFolder.class);
  }

  @Nullable FolderServerFolder findFolderByPath(String path) {
    List<FolderServerFolder> folderPath = findFolderPathByPath(path);
    if (folderPath != null && folderPath.size() > 0) {
      return folderPath.getLast();
    }
    return null;
  }

  @Nullable FolderServerFolder createFolderAsChildOfId(FolderServerFolder newFolder, @Nullable CedarFolderId parentFolderId,
                                                       CedarFolderId newFolderId, GraphWrite alongside) {
    String cypher = CypherQueryBuilderFolder.createFolderAsChildOfId(newFolder);
    CypherParameters params = CypherParamBuilderFolder.createFolder(newFolder, parentFolderId, newFolderId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeInWriteTransaction(tx -> runInTransactionGetOne(tx, q, FolderServerFolder.class), alongside,
        "creating a folder");
  }

  public boolean setOwner(CedarFolderId folderId, CedarUserId userId) {
    String cypher = CypherQueryBuilderFolder.setFolderOwner();
    CypherParameters params = CypherParamBuilderFolder.matchFolderAndUser(folderId, userId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeWrite(q, "setting owner");
  }

  @Nullable FolderServerFolder createRootFolder(CedarUserId creatorId, CedarFolderId rootFolderId) {
    FolderServerFolder newRoot = new FolderServerFolder();
    newRoot.setName(proxies.config.getRootFolderPath());
    newRoot.setDescription(proxies.config.getRootFolderDescription());
    newRoot.setCreatedByTotal(creatorId);
    newRoot.setRoot(true);
    newRoot.setSystem(true);
    newRoot.setUserHome(false);
    String cypher = CypherQueryBuilderFolder.createRootFolder(newRoot);
    CypherParameters params = CypherParamBuilderFolder.createFolder(newRoot, null, rootFolderId);

    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeWriteGetOne(q, FolderServerFolder.class);
  }

  public @Nullable FolderServerFolder findHomeFolderOf(CedarUserId userId) {
    String cypher = CypherQueryBuilderFolder.getHomeFolderOf();
    CypherParameters params = CypherParamBuilderUser.matchUserId(userId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetOne(q, FolderServerFolder.class);
  }

  public @Nullable FolderServerFolder findFolderById(CedarFolderId folderId) {
    String cypher = CypherQueryBuilderFolder.getFolderById();
    CypherParameters params = CypherParamBuilderFolder.matchId(folderId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetOne(q, FolderServerFolder.class);
  }

  public List<FileSystemResource> findAllChildArtifactsOfFolder(CedarFolderId id) {
    String cypher = CypherQueryBuilderFolder.getAllChildArtifacts();
    CypherParameters params = CypherParamBuilderFolder.matchId(id);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetList(q, FileSystemResource.class);
  }

  public long getFolderCount() {
    String cypher = CypherQueryBuilderFolder.getTotalCount();
    CypherParameters params = new CypherParameters();
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetLong(q);
  }

  public long getUserHomeFolderCount() {
    String cypher = CypherQueryBuilderFolder.getUserHomeFolderCount();
    CypherParameters params = new CypherParameters();
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetLong(q);
  }

  public long getRegularFolderCount() {
    String cypher = CypherQueryBuilderFolder.getRegularFolderCount();
    CypherParameters params = new CypherParameters();
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetLong(q);
  }

  public long getSystemFolderCount() {
    String cypher = CypherQueryBuilderFolder.getSystemFolderCount();
    CypherParameters params = new CypherParameters();
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetLong(q);
  }

  public @Nullable FolderServerFolder getParentFolder(CedarArtifactId artifactId) {
    String cypher = CypherQueryBuilderFolder.getParentFolderById();
    CypherParameters params = CypherParamBuilderArtifact.matchId(artifactId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetOne(q, FolderServerFolder.class);
  }
}
