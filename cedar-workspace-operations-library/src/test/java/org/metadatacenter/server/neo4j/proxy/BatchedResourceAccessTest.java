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
}
