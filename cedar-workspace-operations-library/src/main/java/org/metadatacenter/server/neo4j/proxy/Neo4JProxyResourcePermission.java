package org.metadatacenter.server.neo4j.proxy;

import org.metadatacenter.server.GraphReadBatch;
import com.fasterxml.jackson.databind.JsonNode;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.id.CedarFilesystemResourceId;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.model.CedarResource;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.RelationLabel;
import org.metadatacenter.model.folderserver.ResourceIdEverybodyPermissionTuple;
import org.metadatacenter.model.folderserver.basic.FolderServerGroup;
import org.metadatacenter.model.folderserver.basic.FolderServerUser;
import org.metadatacenter.server.GraphWrite;
import org.metadatacenter.server.ResourceAccess;
import org.metadatacenter.server.RevisionConflictException;
import org.metadatacenter.server.RevisionPrecondition;
import org.metadatacenter.server.VersionedResourcePermissions;
import org.metadatacenter.server.neo4j.CypherQuery;
import org.metadatacenter.server.neo4j.CypherQueryWithParameters;
import org.metadatacenter.server.neo4j.cypher.parameter.CypherParamBuilderFilesystemResource;
import org.metadatacenter.server.neo4j.cypher.query.CypherQueryBuilderFilesystemResourcePermission;
import org.metadatacenter.server.neo4j.parameter.CypherParameters;
import org.metadatacenter.server.neo4j.parameter.ParameterPlaceholder;
import org.metadatacenter.server.security.model.auth.CedarNodeGroupPermission;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedPermissions;
import org.metadatacenter.server.security.model.auth.CedarNodePermissionsWithExtract;
import org.metadatacenter.server.security.model.auth.CedarNodeUserPermission;
import org.metadatacenter.server.security.model.auth.NodeSharePermission;
import org.metadatacenter.server.security.model.permission.resource.ResourceAccessContext;
import org.metadatacenter.server.security.model.permission.resource.ResourceAuthority;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.util.json.JsonMapper;
import org.neo4j.driver.Record;
import org.neo4j.driver.Result;
import org.neo4j.driver.Transaction;
import org.neo4j.driver.types.Node;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

public class Neo4JProxyResourcePermission extends AbstractNeo4JProxy {

  Neo4JProxyResourcePermission(Neo4JProxies proxies, CedarConfig cedarConfig) {
    super(proxies, cedarConfig);
  }

  VersionedResourcePermissions getVersionedPermissions(CedarFilesystemResourceId resourceId) {
    CypherQueryWithParameters query = new CypherQueryWithParameters(
        CypherQueryBuilderFilesystemResourcePermission.getVersionedPermissions(),
        CypherParamBuilderFilesystemResource.matchFilesystemResource(resourceId));
    return executeInReadTransaction(tx -> readVersionedPermissions(run(tx, query)),
        "reading versioned resource permissions");
  }

  VersionedResourcePermissions replacePermissions(CedarFilesystemResourceId resourceId,
                                                   CedarNodePermissionsWithExtract requested,
                                                   RevisionPrecondition precondition,
                                                   GraphWrite alongside) {
    CedarUserId ownerId = requested.getOwner().getResourceId();
    List<String> userIds = new ArrayList<>();
    List<String> viewerUserIds = new ArrayList<>();
    List<String> editorUserIds = new ArrayList<>();
    List<String> managerUserIds = new ArrayList<>();
    for (CedarNodeUserPermission grant : requested.getUserPermissions()) {
      String id = grant.getUser().getId();
      userIds.add(id);
      switch (grant.getRole()) {
        case VIEWER -> viewerUserIds.add(id);
        case EDITOR -> editorUserIds.add(id);
        case MANAGER -> managerUserIds.add(id);
      }
    }

    List<String> groupIds = new ArrayList<>();
    List<String> viewerGroupIds = new ArrayList<>();
    List<String> editorGroupIds = new ArrayList<>();
    List<String> managerGroupIds = new ArrayList<>();
    NodeSharePermission everybodyPermission = NodeSharePermission.NONE;
    FolderServerGroup everybody = proxies.group().getEverybodyGroup();
    for (CedarNodeGroupPermission grant : requested.getGroupPermissions()) {
      String id = grant.getGroup().getId();
      groupIds.add(id);
      switch (grant.getRole()) {
        case VIEWER -> viewerGroupIds.add(id);
        case EDITOR -> editorGroupIds.add(id);
        case MANAGER -> managerGroupIds.add(id);
      }
      if (everybody != null && everybody.getId().equals(id)) {
        everybodyPermission = grant.getRole() == ResourceRole.VIEWER
            ? NodeSharePermission.READ : NodeSharePermission.NONE;
      }
    }

    NodeSharePermission finalEverybodyPermission = everybodyPermission;
    return executeInWriteTransaction(tx -> {
      CypherQueryWithParameters lock = new CypherQueryWithParameters(
          CypherQueryBuilderFilesystemResourcePermission.lockPermissions(),
          CypherParamBuilderFilesystemResource.matchFilesystemResource(resourceId));
      Result lockResult = run(tx, lock);
      if (!lockResult.hasNext()) {
        return null;
      }
      long currentRevision = lockResult.next().get("revision").asLong();
      if (!precondition.matches(currentRevision)) {
        throw new RevisionConflictException(currentRevision);
      }

      CypherQueryWithParameters replace = new CypherQueryWithParameters(
          CypherQueryBuilderFilesystemResourcePermission.replacePermissions(),
          CypherParamBuilderFilesystemResource.replacePermissions(resourceId, ownerId,
              userIds, viewerUserIds, editorUserIds, managerUserIds,
              groupIds, viewerGroupIds, editorGroupIds, managerGroupIds,
              finalEverybodyPermission, currentRevision));
      return readVersionedPermissions(run(tx, replace));
    }, alongside, "replacing versioned resource permissions");
  }

  VersionedResourcePermissions transferOwnership(CedarFilesystemResourceId resourceId,
                                                  CedarUserId currentOwnerId,
                                                  CedarUserId newOwnerId,
                                                  RevisionPrecondition precondition,
                                                  GraphWrite alongside) {
    return executeInWriteTransaction(tx -> {
      CypherQueryWithParameters lock = new CypherQueryWithParameters(
          CypherQueryBuilderFilesystemResourcePermission.lockPermissions(),
          CypherParamBuilderFilesystemResource.matchFilesystemResource(resourceId));
      Result lockResult = run(tx, lock);
      if (!lockResult.hasNext()) {
        return null;
      }
      long currentRevision = lockResult.next().get("revision").asLong();
      if (!precondition.matches(currentRevision)) {
        throw new RevisionConflictException(currentRevision);
      }
      CypherParameters params = CypherParamBuilderFilesystemResource.matchFilesystemResourceAndUser(resourceId, newOwnerId);
      params.put(ParameterPlaceholder.OWNER_ID, currentOwnerId);
      params.put(ParameterPlaceholder.CURRENT_REVISION, currentRevision);
      CypherQueryWithParameters transfer = new CypherQueryWithParameters(
          CypherQueryBuilderFilesystemResourcePermission.transferOwnership(), params);
      return readVersionedPermissions(run(tx, transfer));
    }, alongside, "transferring resource ownership");
  }

  private Result run(Transaction tx, CypherQueryWithParameters query) {
    return tx.run(query.getRunnableQuery(), query.getParameterMap());
  }

  private @Nullable VersionedResourcePermissions readVersionedPermissions(Result result) {
    CedarNodePermissionsWithExtract permissions = new CedarNodePermissionsWithExtract();
    long revision = -1;
    while (result.hasNext()) {
      Record record = result.next();
      revision = record.get("revision").asLong();
      if (permissions.getOwner() == null && !record.get("owner").isNull()) {
        FolderServerUser owner = buildNode(record.get("owner").asNode(), FolderServerUser.class);
        permissions.setOwner(owner.buildExtract());
      }
      if (!record.get("principal").isNull()) {
        String relationName = record.get("permission").asString();
        RelationLabel relation = RelationLabel.forValue(relationName);
        ResourceRole role = relation == null ? null : relation.getResourceRole();
        if (role == null) {
          throw new IllegalStateException("Unexpected resource role relation: " + relationName);
        }
        if ("user".equals(record.get("principalType").asString())) {
          FolderServerUser user = buildNode(record.get("principal").asNode(), FolderServerUser.class);
          permissions.addUserPermissions(new CedarNodeUserPermission(user.buildExtract(), role));
        } else {
          FolderServerGroup group = buildNode(record.get("principal").asNode(), FolderServerGroup.class);
          permissions.addGroupPermissions(new CedarNodeGroupPermission(group.buildExtract(), role));
        }
      }
    }
    return revision < 0 ? null : new VersionedResourcePermissions(permissions, revision);
  }

  private <T extends CedarResource> T buildNode(Node node, Class<T> clazz) {
    JsonNode json = JsonMapper.STRICT_MAPPER.valueToTree(node.asMap());
    return requireClass(json, clazz);
  }

  Map<String, ResourceAccess> getResourceAccess(
      CedarUserId userId, Collection<CedarFilesystemResourceId> resourceIds) {
    if (resourceIds.isEmpty()) return Map.of();
    var params = new CypherParameters();
    params.put(ParameterPlaceholder.USER_ID, userId);
    params.put(ParameterPlaceholder.ID_LIST,
        resourceIds.stream().map(CedarFilesystemResourceId::getId).distinct().toList());
    var query = new CypherQueryWithParameters(
        CypherQueryBuilderFilesystemResourcePermission.getResourceAccess(), params);
    return executeInReadTransaction(tx -> {
      var access = new HashMap<String, ResourceAccess>();
      for (Record row : run(tx, query).list()) {
        boolean owner = row.get("owner").asBoolean();
        ResourceRole role = owner ? null : switch (row.get("role").asInt()) {
          case 1 -> ResourceRole.VIEWER;
          case 2 -> ResourceRole.EDITOR;
          case 3 -> ResourceRole.MANAGER;
          default -> null;
        };
        var authority = new ResourceAuthority(role, owner);
        var context = new ResourceAccessContext(
            CedarResourceType.forValue(row.get("resourceType").asString()),
            row.get("protectedFolder").asBoolean());
        access.put(row.get("id").asString(), new ResourceAccess(authority, context, row.get("shared").asBoolean(),
            row.get("openThroughAFolder").asBoolean()));
      }
      return access;
    }, "reading current search permissions");
  }

  boolean userHasRoleOnFilesystemResource(CedarUserId userId, CedarFilesystemResourceId resourceId,
                                          ResourceRole requiredRole) {
    String cypher = switch (requiredRole) {
      case VIEWER -> CypherQueryBuilderFilesystemResourcePermission.userHasViewerRoleOnFilesystemResource();
      case EDITOR -> CypherQueryBuilderFilesystemResourcePermission.userHasEditorRoleOnFilesystemResource();
      case MANAGER -> CypherQueryBuilderFilesystemResourcePermission.userHasManagerRoleOnFilesystemResource();
    };
    CypherParameters params = CypherParamBuilderFilesystemResource.matchFilesystemResourceAndUser(resourceId, userId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    FolderServerUser cedarFSUser = executeReadGetOne(q, FolderServerUser.class);
    return cedarFSUser != null;
  }

  CedarNodeMaterializedPermissions getMaterializedPermissions(
      CedarFilesystemResourceId resourceId, NodeSharePermission everybodyPermission) {
    var permissions = new CedarNodeMaterializedPermissions(
        resourceId, everybodyPermission);
    var query = new CypherQueryWithParameters(
        CypherQueryBuilderFilesystemResourcePermission.getMaterializedNamedRoles(),
        CypherParamBuilderFilesystemResource.matchFilesystemResource(resourceId));
    for (Record row : executeInReadTransaction(tx -> run(tx, query).list(), "materializing named permissions")) {
      String grantType = row.get("role").asString();
      ResourceRole role = switch (grantType) {
        case "VIEWER_ROLE" -> ResourceRole.VIEWER;
        case "EDITOR_ROLE" -> ResourceRole.EDITOR;
        case "OWNS", "MANAGER_ROLE" -> ResourceRole.MANAGER;
        default -> throw new IllegalStateException("Unknown materialized grant role");
      };
      boolean throughEverybody = row.get("throughEverybody").asBoolean();
      if (throughEverybody && gives(everybodyPermission, role)) continue;
      String id = row.get("id").asString();
      if (row.get("isGroup").asBoolean()) {
        permissions.setGroupRole(id, ResourceRole.strongest(permissions.getGroupRoles().get(id), role));
      } else {
        permissions.setUserRole(id, ResourceRole.strongest(permissions.getUserRoles().get(id), role));
        if (row.get("direct").asBoolean() && !throughEverybody && !"OWNS".equals(grantType)) {
          permissions.setDirectUserRole(id, ResourceRole.strongest(permissions.getDirectUserRoles().get(id), role));
        }
      }
    }
    return permissions;
  }

  /**
   * Whether the public permission already says that everybody holds the role. Such a role is not recorded
   * again for each user, so a recorded role is one given to the user or to a group they were added to.
   * Shared with Me depends on that to tell what was given to someone from what everybody may read.
   */
  private static boolean gives(NodeSharePermission everybody, ResourceRole role) {
    return switch (everybody) {
      case WRITE -> true;
      case READ -> role == ResourceRole.VIEWER;
      case NONE -> false;
    };
  }

  public @Nullable NodeSharePermission getTransitiveEverybodyPermission(CedarFilesystemResourceId resourceId) {
    String cypher = CypherQueryBuilderFilesystemResourcePermission.getTransitiveEverybodyPermission();
    CypherParameters params = CypherParamBuilderFilesystemResource.matchId(resourceId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    List<ResourceIdEverybodyPermissionTuple> nodesWithEverybodyPermission = executeReadGetToupleList(q, ResourceIdEverybodyPermissionTuple.class);
    NodeSharePermission perm = null;
    for (ResourceIdEverybodyPermissionTuple t : nodesWithEverybodyPermission) {
      if (perm == null) {
        perm = t.getEverybodyPermission();
      } else if (t.getEverybodyPermission() == NodeSharePermission.WRITE) {
        perm = NodeSharePermission.WRITE;
      }
    }
    return perm;
  }

  Map<String, CedarNodeMaterializedPermissions> getMaterializedPermissionsBatch(
      Collection<CedarFilesystemResourceId> resourceIds) {
    var ids = GraphReadBatch.identifiers(resourceIds);
    if (ids.isEmpty()) return Map.of();
    var byId = new HashMap<String, CedarFilesystemResourceId>();
    resourceIds.forEach(id -> byId.put(id.getId(), id));
    var params = new CypherParameters();
    params.put(ParameterPlaceholder.ID_LIST, ids);
    var query = new CypherQueryWithParameters(
        CypherQueryBuilderFilesystemResourcePermission.getMaterializedPermissionsBatch(), params);
    return executeInReadTransaction(tx -> {
      var result = new HashMap<String, CedarNodeMaterializedPermissions>();
      for (var row : run(tx, query).list()) {
        var everybody = NodeSharePermission.forValue(row.get("everybody").asString(null));
        if (row.get("everybody").isNull()) {
          for (var inherited : row.get("inheritedEverybody").asList(value -> NodeSharePermission.forValue(value.asString()))) {
            if (everybody == NodeSharePermission.NONE || inherited == NodeSharePermission.WRITE) everybody = inherited;
          }
        }
        var id = row.get("id").asString();
        var resourceId = byId.get(id);
        if (resourceId == null) {
          throw new IllegalStateException("The graph returned permissions for " + id + ", which was not requested");
        }
        var permissions = new CedarNodeMaterializedPermissions(resourceId, everybody);
        for (var grant : row.get("grants").values()) {
          String grantType = grant.get("role").asString();
          var role = switch (grantType) {
            case "VIEWER_ROLE" -> ResourceRole.VIEWER;
            case "EDITOR_ROLE" -> ResourceRole.EDITOR;
            case "OWNS", "MANAGER_ROLE" -> ResourceRole.MANAGER;
            default -> throw new IllegalStateException("Unknown materialized grant role");
          };
          boolean throughEverybody = grant.get("throughEverybody").asBoolean();
          if (throughEverybody && gives(everybody, role)) continue;
          String principal = grant.get("id").asString();
          if (grant.get("isGroup").asBoolean()) {
            permissions.setGroupRole(principal, ResourceRole.strongest(permissions.getGroupRoles().get(principal), role));
          } else {
            permissions.setUserRole(principal, ResourceRole.strongest(permissions.getUserRoles().get(principal), role));
            if (grant.get("direct").asBoolean() && !throughEverybody && !"OWNS".equals(grantType)) {
              permissions.setDirectUserRole(principal,
                  ResourceRole.strongest(permissions.getDirectUserRoles().get(principal), role));
            }
          }
        }
        result.put(id, permissions);
      }
      return result;
    }, "materializing permission batch");
  }
}
