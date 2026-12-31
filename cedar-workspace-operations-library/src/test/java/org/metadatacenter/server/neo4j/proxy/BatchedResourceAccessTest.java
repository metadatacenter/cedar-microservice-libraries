package org.metadatacenter.server.neo4j.proxy;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.id.CedarFilesystemResourceId;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.server.neo4j.ScratchNeo4j;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.security.model.permission.resource.ResourceCapability;
import org.metadatacenter.server.security.model.permission.resource.ResourceCapabilityPolicy;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Tag("integration")
class BatchedResourceAccessTest {
  private static final String PREFIX = "https://repo.metadatacenter.orgx/folders/batch-access-";
  private static final String USER = "https://metadatacenter.org/users/batch-access";

  @Test
  void aPageUsesCurrentAuthorityForCapabilitiesAndDoesNotConfuseNoAccessWithNoResource() throws Exception {
    try (var driver = GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none());
         var session = driver.session()) {
      session.run("CREATE (u:User {_id:$user}) WITH u "
          + "UNWIND ['owner','viewer','editor','manager','none'] AS name "
          + "CREATE (r:Folder:FileSystemResource {_id:$prefix + name, resourceType:'folder', isUserHome:name='owner'}) "
          + "FOREACH (x IN CASE name WHEN 'owner' THEN [1] ELSE [] END | CREATE (u)-[:OWNS]->(r)) "
          + "FOREACH (x IN CASE name WHEN 'viewer' THEN [1] ELSE [] END | CREATE (u)-[:VIEWER_ROLE]->(r)) "
          + "FOREACH (x IN CASE name WHEN 'editor' THEN [1] ELSE [] END | CREATE (u)-[:EDITOR_ROLE]->(r)) "
          + "FOREACH (x IN CASE name WHEN 'manager' THEN [1] ELSE [] END | CREATE (u)-[:MANAGER_ROLE]->(r))",
          Map.of("user", USER, "prefix", PREFIX)).consume();
      var proxies = mock(Neo4JProxies.class);
      var driverField = Neo4JProxies.class.getDeclaredField("driver");
      driverField.setAccessible(true);
      driverField.set(proxies, driver);
      var config = mock(CedarConfig.class);
      var proxy = new Neo4JProxyResourcePermission(proxies, config);
      when(proxies.permission()).thenReturn(proxy);
      var user = new CedarUser();
      user.setId(USER);
      var permissions = Neo4JUserSessionResourcePermissionService.get(config, proxies, user, null, null);
      var ids = new ArrayList<CedarFilesystemResourceId>();
      for (String name : List.of("owner", "viewer", "editor", "manager", "none", "missing")) {
        ids.add(CedarFolderId.build(PREFIX + name));
      }
      var access = permissions.getResourceAccess(ids);
      assertEquals(5, access.size());
      assertFalse(access.containsKey(PREFIX + "missing"));
      assertTrue(access.get(PREFIX + "owner").authority().owner());
      assertNull(access.get(PREFIX + "owner").authority().role());
      assertTrue(access.get(PREFIX + "owner").context().protectedFolder());
      assertEquals(ResourceRole.VIEWER, access.get(PREFIX + "viewer").authority().role());
      assertEquals(ResourceRole.EDITOR, access.get(PREFIX + "editor").authority().role());
      assertEquals(ResourceRole.MANAGER, access.get(PREFIX + "manager").authority().role());
      var denied = access.get(PREFIX + "none");
      assertEquals(CedarResourceType.FOLDER, denied.context().resourceType());
      assertFalse(ResourceCapabilityPolicy.provides(denied.authority(), denied.context(), user,
          ResourceCapability.READ_RESOURCE));
      var admin = mock(CedarUser.class);
      when(admin.has(CedarPermission.READ_NOT_READABLE_NODE)).thenReturn(true);
      var absentUserAccess = proxy.getResourceAccess(CedarUserId.build(USER + "-absent"), ids);
      assertEquals(access.keySet(), absentUserAccess.keySet());
      assertTrue(ResourceCapabilityPolicy.provides(absentUserAccess.get(PREFIX + "none").authority(),
          denied.context(), admin, ResourceCapability.READ_RESOURCE));
      assertTrue(permissions.getResourceAccess(List.of()).isEmpty());
      session.run("MATCH (u:User {_id:$user})-[grant:VIEWER_ROLE]->() DELETE grant", Map.of("user", USER)).consume();
      assertNull(permissions.getResourceAccess(ids).get(PREFIX + "viewer").authority().role(),
          "a later page reads a revocation immediately, without a permission cache");
    }
  }

  @Test
  void onlyARoleGivenOnTheResourceItselfMakesItShared() throws Exception {
    try (var driver = GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none());
         var session = driver.session()) {
      String own = USER + "-sharing";
      String prefix = PREFIX + "sharing-";
      session.run("CREATE (u:User {_id:$user}), (other:User {_id:$user + '-other'}), (g:Group {_id:$user + '-group'}) "
          + "WITH u, other, g UNWIND ['private','user','group','open'] AS name "
          + "CREATE (u)-[:OWNS]->(r:Folder:FileSystemResource {_id:$prefix + name, resourceType:'folder'}) "
          + "FOREACH (x IN CASE name WHEN 'user' THEN [1] ELSE [] END | CREATE (other)-[:VIEWER_ROLE]->(r)) "
          + "FOREACH (x IN CASE name WHEN 'group' THEN [1] ELSE [] END | CREATE (g)-[:MANAGER_ROLE]->(r)) "
          + "FOREACH (x IN CASE name WHEN 'open' THEN [1] ELSE [] END | SET r.isOpen = true)",
          Map.of("user", own, "prefix", prefix)).consume();
      session.run("MATCH (u:User {_id:$user}), (folder {_id:$prefix + 'user'}) "
          + "CREATE (u)-[:OWNS]->(r:Folder:FileSystemResource {_id:$prefix + 'inside', resourceType:'folder'}), "
          + "(folder)-[:CONTAINS]->(r)", Map.of("user", own, "prefix", prefix)).consume();
      var proxies = mock(Neo4JProxies.class);
      var driverField = Neo4JProxies.class.getDeclaredField("driver");
      driverField.setAccessible(true);
      driverField.set(proxies, driver);
      var proxy = new Neo4JProxyResourcePermission(proxies, mock(CedarConfig.class));
      var ids = new ArrayList<CedarFilesystemResourceId>();
      for (String name : List.of("private", "user", "group", "open", "inside")) {
        ids.add(CedarFolderId.build(prefix + name));
      }
      var owner = CedarUserId.build(own);
      var access = proxy.getResourceAccess(owner, ids);
      assertFalse(access.get(prefix + "private").shared(), "an owner alone shares with nobody");
      assertTrue(access.get(prefix + "user").shared());
      assertTrue(access.get(prefix + "group").shared());
      assertFalse(access.get(prefix + "open").shared(), "OpenView gives nobody a role");
      assertFalse(access.get(prefix + "inside").shared(), "a role on the folder is not a role on what it holds");
      assertTrue(proxy.getResourceAccess(CedarUserId.build(own + "-other"), ids).get(prefix + "user").shared(),
          "the person it is shared with sees the same answer");
      session.run("MATCH (:User {_id:$user})-[grant:VIEWER_ROLE]->() DELETE grant", Map.of("user", own + "-other")).consume();
      assertFalse(proxy.getResourceAccess(owner, ids).get(prefix + "user").shared(),
          "taking the last role away ends the sharing at once");
    }
  }

  @Test
  void resourceAccessReportsInheritedOpenThroughAFolderWithoutCountingOwnOpenFlag() throws Exception {
    try (var driver = GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none());
         var session = driver.session()) {
      String own = USER + "-open-through";
      String prefix = PREFIX + "open-";
      session.run("""
          CREATE (u:User {_id:$user})
          CREATE (u)-[:OWNS]->(openParent:Folder:FileSystemResource {_id:$prefix + 'parent', resourceType:'folder', isOpen:true})
          CREATE (u)-[:OWNS]->(child:Folder:FileSystemResource {_id:$prefix + 'child', resourceType:'folder', isOpen:false})
          CREATE (u)-[:OWNS]->(grandchild:Template:Artifact:FileSystemResource {_id:$prefix + 'grandchild', resourceType:'template', isOpen:false})
          CREATE (u)-[:OWNS]->(closedParent:Folder:FileSystemResource {_id:$prefix + 'closed', resourceType:'folder', isOpen:false})
          CREATE (u)-[:OWNS]->(privateChild:Template:Artifact:FileSystemResource {_id:$prefix + 'private', resourceType:'template', isOpen:true})
          CREATE (openParent)-[:CONTAINS]->(child)-[:CONTAINS]->(grandchild)
          CREATE (closedParent)-[:CONTAINS]->(privateChild)
          """, Map.of("user", own, "prefix", prefix)).consume();
      var proxies = mock(Neo4JProxies.class);
      var driverField = Neo4JProxies.class.getDeclaredField("driver");
      driverField.setAccessible(true);
      driverField.set(proxies, driver);
      var proxy = new Neo4JProxyResourcePermission(proxies, mock(CedarConfig.class));
      List<CedarFilesystemResourceId> ids = List.of(
          CedarFolderId.build(prefix + "parent"),
          CedarFolderId.build(prefix + "child"),
          org.metadatacenter.id.CedarTemplateId.build(prefix + "grandchild"),
          CedarFolderId.build(prefix + "closed"),
          org.metadatacenter.id.CedarTemplateId.build(prefix + "private"));
      var owner = CedarUserId.build(own);
      var access = proxy.getResourceAccess(owner, ids);
      assertFalse(access.get(prefix + "parent").openThroughAFolder(), "a folder's own isOpen does not count as openThroughAFolder");
      assertTrue(access.get(prefix + "child").openThroughAFolder(), "direct child of an open folder is openThroughAFolder");
      assertTrue(access.get(prefix + "grandchild").openThroughAFolder(), "grandchild of an open folder is openThroughAFolder");
      assertFalse(access.get(prefix + "closed").openThroughAFolder());
      assertFalse(access.get(prefix + "private").openThroughAFolder(), "an artifact's own isOpen does not count as openThroughAFolder");

      session.run("MATCH (p:Folder {_id:$id}) SET p.isOpen = false", Map.of("id", prefix + "parent")).consume();
      var afterClose = proxy.getResourceAccess(owner, ids);
      assertFalse(afterClose.get(prefix + "child").openThroughAFolder());
      assertFalse(afterClose.get(prefix + "grandchild").openThroughAFolder());
    }
  }
}
