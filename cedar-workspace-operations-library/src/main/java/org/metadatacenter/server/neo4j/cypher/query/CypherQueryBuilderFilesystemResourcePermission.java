package org.metadatacenter.server.neo4j.cypher.query;

import org.metadatacenter.server.security.model.permission.resource.ResourceRole;

public class CypherQueryBuilderFilesystemResourcePermission extends AbstractCypherQueryBuilder {

  public static String getVersionedPermissions() {
    return """
        MATCH (resource:<LABEL.FILESYSTEM_RESOURCE> {<PROP.ID>:{<PH.FS_RESOURCE_ID>}})
        OPTIONAL MATCH (owner:<LABEL.USER>)-[:<REL.OWNS>]->(resource)
        OPTIONAL MATCH (principal)-[grant:VIEWER_ROLE|EDITOR_ROLE|MANAGER_ROLE]->(resource)
        WHERE principal IS NULL OR principal:<LABEL.USER> OR principal:<LABEL.GROUP>
        RETURN owner, principal,
          CASE WHEN principal:<LABEL.USER> THEN 'user'
               WHEN principal:<LABEL.GROUP> THEN 'group'
               ELSE null END AS principalType,
          CASE WHEN grant IS NULL THEN null ELSE type(grant) END AS permission,
          coalesce(resource._cedarAclRevision, 1) AS revision
        """;
  }

  public static String lockPermissions() {
    return """
        MATCH (resource:<LABEL.FILESYSTEM_RESOURCE> {<PROP.ID>:{<PH.FS_RESOURCE_ID>}})
        SET resource._cedarAclRevision = coalesce(resource._cedarAclRevision, 1)
        RETURN resource._cedarAclRevision AS revision
        """;
  }

  public static String transferOwnership() {
    return """
        MATCH (resource:<LABEL.FILESYSTEM_RESOURCE> {<PROP.ID>:{<PH.FS_RESOURCE_ID>}})
        MATCH (currentOwner:<LABEL.USER> {<PROP.ID>:{<PH.OWNER_ID>}})-[ownership:<REL.OWNS>]->(resource)
        MATCH (newOwner:<LABEL.USER> {<PROP.ID>:{<PH.USER_ID>}})
        OPTIONAL MATCH (newOwner)-[newOwnerGrant:VIEWER_ROLE|EDITOR_ROLE|MANAGER_ROLE]->(resource)
        WITH resource, ownership, newOwner, collect(newOwnerGrant) AS newOwnerGrants
        DELETE ownership
        FOREACH (grant IN newOwnerGrants | DELETE grant)
        CREATE (newOwner)-[:<REL.OWNS>]->(resource)
        SET resource.<PROP.OWNED_BY> = {<PH.USER_ID>},
            resource._cedarAclRevision = {<PH.CURRENT_REVISION>} + 1
        WITH resource
        OPTIONAL MATCH (owner:<LABEL.USER>)-[:<REL.OWNS>]->(resource)
        OPTIONAL MATCH (principal)-[grant:VIEWER_ROLE|EDITOR_ROLE|MANAGER_ROLE]->(resource)
        WHERE principal IS NULL OR principal:<LABEL.USER> OR principal:<LABEL.GROUP>
        RETURN owner, principal,
          CASE WHEN principal:<LABEL.USER> THEN 'user'
               WHEN principal:<LABEL.GROUP> THEN 'group'
               ELSE null END AS principalType,
          CASE WHEN grant IS NULL THEN null ELSE type(grant) END AS permission,
          resource._cedarAclRevision AS revision
        """;
  }

  public static String replacePermissions() {
    return """
        MATCH (resource:<LABEL.FILESYSTEM_RESOURCE> {<PROP.ID>:{<PH.FS_RESOURCE_ID>}})
        MATCH (owner:<LABEL.USER> {<PROP.ID>:{<PH.OWNER_ID>}})
        OPTIONAL MATCH (user:<LABEL.USER>)
        WHERE user.<PROP.ID> IN {<PH.USER_ID_LIST>}
        WITH resource, owner, collect(DISTINCT user) AS users
        WHERE size(users) = size({<PH.USER_ID_LIST>})
        OPTIONAL MATCH (group:<LABEL.GROUP>)
        WHERE group.<PROP.ID> IN {<PH.GROUP_ID_LIST>}
        WITH resource, owner, users, collect(DISTINCT group) AS groups
        WHERE size(groups) = size({<PH.GROUP_ID_LIST>})
        OPTIONAL MATCH ()-[oldOwner:<REL.OWNS>]->(resource)
        OPTIONAL MATCH ()-[oldGrant:VIEWER_ROLE|EDITOR_ROLE|MANAGER_ROLE|CANCHANGEOWNER|CANCHANGEPERMISSIONS|CANPUBLISH|CANCREATEDRAFT]->(resource)
        WITH resource, owner, users, groups,
          collect(DISTINCT oldOwner) + collect(DISTINCT oldGrant) AS oldRelations
        FOREACH (relation IN oldRelations | DELETE relation)
        CREATE (owner)-[:<REL.OWNS>]->(resource)
        FOREACH (user IN [candidate IN users WHERE candidate.<PROP.ID> IN {<PH.VIEWER_USER_ID_LIST>}] |
          CREATE (user)-[:VIEWER_ROLE]->(resource))
        FOREACH (user IN [candidate IN users WHERE candidate.<PROP.ID> IN {<PH.EDITOR_USER_ID_LIST>}] |
          CREATE (user)-[:EDITOR_ROLE]->(resource))
        FOREACH (user IN [candidate IN users WHERE candidate.<PROP.ID> IN {<PH.MANAGER_USER_ID_LIST>}] |
          CREATE (user)-[:MANAGER_ROLE]->(resource))
        FOREACH (group IN [candidate IN groups WHERE candidate.<PROP.ID> IN {<PH.VIEWER_GROUP_ID_LIST>}] |
          CREATE (group)-[:VIEWER_ROLE]->(resource))
        FOREACH (group IN [candidate IN groups WHERE candidate.<PROP.ID> IN {<PH.EDITOR_GROUP_ID_LIST>}] |
          CREATE (group)-[:EDITOR_ROLE]->(resource))
        FOREACH (group IN [candidate IN groups WHERE candidate.<PROP.ID> IN {<PH.MANAGER_GROUP_ID_LIST>}] |
          CREATE (group)-[:MANAGER_ROLE]->(resource))
        SET resource.<PROP.EVERYBODY_PERMISSION> = {<PH.EVERYBODY_PERMISSION>},
            resource._cedarAclRevision = {<PH.CURRENT_REVISION>} + 1
        WITH resource
        OPTIONAL MATCH (newOwner:<LABEL.USER>)-[:<REL.OWNS>]->(resource)
        OPTIONAL MATCH (principal)-[grant:VIEWER_ROLE|EDITOR_ROLE|MANAGER_ROLE]->(resource)
        WHERE principal IS NULL OR principal:<LABEL.USER> OR principal:<LABEL.GROUP>
        RETURN newOwner AS owner, principal,
          CASE WHEN principal:<LABEL.USER> THEN 'user'
               WHEN principal:<LABEL.GROUP> THEN 'group'
               ELSE null END AS principalType,
          CASE WHEN grant IS NULL THEN null ELSE type(grant) END AS permission,
          resource._cedarAclRevision AS revision
        """;
  }

  /** Resolve a page from each candidate up to its ancestors, never down a user's whole tree. */
  public static String getResourceAccess() {
    return """
        OPTIONAL MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.USER_ID>}})
        UNWIND {<PH.ID_LIST>} AS id
        MATCH (resource:<LABEL.FILESYSTEM_RESOURCE> {<PROP.ID>:id})
        CALL {
          WITH resource, user
          OPTIONAL MATCH (resource)<-[:CONTAINS*0..]-()<-[grant:OWNS|VIEWER_ROLE|EDITOR_ROLE|MANAGER_ROLE]-(principal)
          WHERE principal = user OR (type(grant) <> 'OWNS' AND EXISTS {
            MATCH (user)-[:MEMBEROF]->(principal)
          })
          RETURN max(CASE type(grant)
            WHEN 'OWNS' THEN 3 WHEN 'MANAGER_ROLE' THEN 3
            WHEN 'EDITOR_ROLE' THEN 2 WHEN 'VIEWER_ROLE' THEN 1
            ELSE 0 END) AS role
        }
        RETURN resource.<PROP.ID> AS id, resource.<PROP.RESOURCE_TYPE> AS resourceType,
          resource:<LABEL.FOLDER> AND (coalesce(resource.<PROP.IS_ROOT>, false)
            OR coalesce(resource.<PROP.IS_SYSTEM>, false)
            OR coalesce(resource.<PROP.IS_USER_HOME>, false)) AS protectedFolder,
          EXISTS { MATCH (user)-[:OWNS]->(resource) } AS owner, role,
          EXISTS {
            MATCH (principal)-[:VIEWER_ROLE|EDITOR_ROLE|MANAGER_ROLE]->(resource)
            WHERE principal:<LABEL.USER> OR principal:<LABEL.GROUP>
          } AS shared,
          EXISTS {
            MATCH (resource)<-[:<REL.CONTAINS>*1..]-(:<LABEL.FOLDER> {<PROP.IS_OPEN>:true})
          } AS openThroughAFolder
        """;
  }

  public static String userHasViewerRoleOnFilesystemResource() {
    return userHasRoleOnFilesystemResource(ResourceRole.VIEWER);
  }

  public static String userHasEditorRoleOnFilesystemResource() {
    return userHasRoleOnFilesystemResource(ResourceRole.EDITOR);
  }

  public static String userHasManagerRoleOnFilesystemResource() {
    return userHasRoleOnFilesystemResource(ResourceRole.MANAGER);
  }

  private static String userHasRoleOnFilesystemResource(ResourceRole requiredRole) {
    String grantLabels = switch (requiredRole) {
      case VIEWER -> "VIEWER_ROLE|EDITOR_ROLE|MANAGER_ROLE";
      case EDITOR -> "EDITOR_ROLE|MANAGER_ROLE";
      case MANAGER -> "MANAGER_ROLE";
    };
    return """
        MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.USER_ID>}})
        MATCH (resource:<LABEL.FILESYSTEM_RESOURCE> {<PROP.ID>:{<PH.FS_RESOURCE_ID>}})
        WHERE EXISTS {
          MATCH (resource)<-[:CONTAINS*0..]-()<-[:OWNS]-(user)
        } OR EXISTS {
          MATCH (resource)<-[:CONTAINS*0..]-()<-[:%s]-()<-[:MEMBEROF*0..1]-(user)
        }
        RETURN user
        """.formatted(grantLabels);
  }

  /**
   * Traverse ancestors once for every named role; avoid six separate materialization reads. Each role says
   * whether it comes from the Everybody group, so that it can be told from one given to the principal, and
   * whether the grant sits directly on the resource rather than on an ancestor folder.
   */
  public static String getMaterializedNamedRoles() {
    return """
        MATCH (resource:<LABEL.FILESYSTEM_RESOURCE> {<PROP.ID>:{<PH.FS_RESOURCE_ID>}})
          <-[:CONTAINS*0..]-(ancestor)
        WITH DISTINCT resource, ancestor
        MATCH (principal)-[grant:OWNS|VIEWER_ROLE|EDITOR_ROLE|MANAGER_ROLE]->(ancestor)
        WITH principal, grant, (ancestor = resource) AS direct
        CALL {
          WITH principal, grant
          WITH principal, grant WHERE principal:User
          RETURN principal._id AS id, false AS isGroup, type(grant) AS role, false AS throughEverybody
          UNION
          WITH principal, grant
          MATCH (user:User)-[:MEMBEROF]->(principal:Group)
          WHERE type(grant) <> 'OWNS'
          RETURN user._id AS id, false AS isGroup, type(grant) AS role, %1$s AS throughEverybody
          UNION
          WITH principal, grant
          WITH principal, grant WHERE principal:Group AND type(grant) <> 'OWNS'
          RETURN principal._id AS id, true AS isGroup, type(grant) AS role, %1$s AS throughEverybody
        }
        RETURN DISTINCT id, isGroup, role, throughEverybody, direct
        """.formatted(isEverybodyGroup("principal"));
  }

  public static String getTransitiveEverybodyPermission() {
    return """
        MATCH
        (parent:<LABEL.FILESYSTEM_RESOURCE>)-[:<REL.CONTAINS>*0..]->(resource:<LABEL.FILESYSTEM_RESOURCE> {<PROP.ID>:{<PH.ID>}})
        WHERE parent.<PROP.EVERYBODY_PERMISSION> IS NOT NULL
        RETURN parent.<PROP.ID> AS resourceId, parent.<PROP.EVERYBODY_PERMISSION> AS everybodyPermission
        """;
  }

  public static String getMaterializedPermissionsBatch() {
    return """
        UNWIND {<PH.ID_LIST>} AS id
        MATCH (resource:<LABEL.FILESYSTEM_RESOURCE> {<PROP.ID>:id})
        CALL {
          WITH resource
          MATCH (resource)<-[:CONTAINS*0..]-(ancestor)
          RETURN collect(ancestor.<PROP.EVERYBODY_PERMISSION>) AS inheritedEverybody
        }
        CALL {
          WITH resource
          MATCH (resource)<-[:CONTAINS*0..]-(ancestor)
          WITH DISTINCT resource, ancestor
          MATCH (principal)-[grant:OWNS|VIEWER_ROLE|EDITOR_ROLE|MANAGER_ROLE]->(ancestor)
          WITH principal, grant, (ancestor = resource) AS direct
          CALL {
            WITH principal, grant
            WITH principal, grant WHERE principal:User
            RETURN principal._id AS principalId, false AS isGroup, type(grant) AS role, false AS throughEverybody
            UNION
            WITH principal, grant
            MATCH (user:User)-[:MEMBEROF]->(principal:Group)
            WHERE type(grant) <> 'OWNS'
            RETURN user._id AS principalId, false AS isGroup, type(grant) AS role, %1$s AS throughEverybody
            UNION
            WITH principal, grant
            WITH principal, grant WHERE principal:Group AND type(grant) <> 'OWNS'
            RETURN principal._id AS principalId, true AS isGroup, type(grant) AS role, %1$s AS throughEverybody
          }
          RETURN collect(DISTINCT {id:principalId, isGroup:isGroup, role:role,
            throughEverybody:throughEverybody, direct:direct}) AS grants
        }
        RETURN id, resource.<PROP.EVERYBODY_PERMISSION> AS everybody, inheritedEverybody, grants
        """.formatted(isEverybodyGroup("principal"));
  }
}
