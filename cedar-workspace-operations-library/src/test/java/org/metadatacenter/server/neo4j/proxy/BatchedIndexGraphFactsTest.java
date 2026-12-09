package org.metadatacenter.server.neo4j.proxy;

import org.junit.jupiter.api.*;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.id.*;
import org.metadatacenter.model.folderserver.basic.*;
import org.metadatacenter.model.folderserver.info.FolderServerNodeInfo;
import org.metadatacenter.server.*;
import org.metadatacenter.server.neo4j.ScratchNeo4j;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.util.json.JsonMapper;
import org.neo4j.driver.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real Cypher equivalence: the batching boundary must not change what an index document means. */
@Tag("integration")
class BatchedIndexGraphFactsTest {
  private Driver driver;
  private FolderServiceSession folders;
  private CategoryServiceSession categories;
  private ResourcePermissionServiceSession permissions;
  private VersionServiceSession versions;
  private CedarUser user;
  private List<CedarFilesystemResourceId> ids;
  private final CedarTemplateId template = CedarTemplateId.build("https://repo.metadatacenter.org/templates/batch-template");
  private final CedarFolderId parent = CedarFolderId.build("https://repo.metadatacenter.org/folders/batch-parent");
  private final CedarFolderId root = CedarFolderId.build("https://repo.metadatacenter.org/folders/batch-root");

  @BeforeAll static void blank() { ScratchNeo4j.blank(); }

  @BeforeEach void setup() throws Exception {
    ScratchNeo4j.clear();
    driver = GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none());
    var config = mock(CedarConfig.class, RETURNS_DEEP_STUBS);
    when(config.getFolderStructureConfig().getRootFolder().getPath()).thenReturn("/");
    var proxies = mock(Neo4JProxies.class);
    var driverField = Neo4JProxies.class.getDeclaredField("driver");
    driverField.setAccessible(true); driverField.set(proxies, driver);
    var pathField = Neo4JProxies.class.getDeclaredField("pathUtil");
    pathField.setAccessible(true); pathField.set(proxies, new Neo4JPathUtil(config));
    when(proxies.permission()).thenReturn(new Neo4JProxyResourcePermission(proxies, config));
    when(proxies.filesystemResource()).thenReturn(new Neo4JProxyFilesystemResource(proxies, config));
    when(proxies.version()).thenReturn(new Neo4JProxyVersion(proxies, config));
    when(proxies.folder()).thenReturn(new Neo4JProxyFolder(proxies, config));
    when(proxies.artifact()).thenReturn(new Neo4JProxyArtifact(proxies, config));
    when(proxies.category()).thenReturn(new Neo4JProxyCategory(proxies, config));
    user = new CedarUser(); user.setId("https://metadatacenter.org/users/batch-owner");
    versions = Neo4JUserSessionVersionService.get(config, proxies, user, null, null);
    folders = Neo4JUserSessionFolderService.get(config, proxies, user, null, null);
    categories = Neo4JUserSessionCategoryService.get(config, proxies, user, null, null);
    permissions = Neo4JUserSessionResourcePermissionService.get(config, proxies, user, null, null);
    ids = List.of(root, parent, template);
    try (var session = driver.session()) {
      session.run("""
          CREATE (root:Folder:FileSystemResource:Resource {_id:$root, resourceType:'folder', schema_name:'/', isRoot:true}),
            (parent:Folder:FileSystemResource:Resource {_id:$parent, resourceType:'folder', schema_name:'Shared'}),
            (t:Template:Artifact:Resource:FileSystemResource {_id:$template, resourceType:'template', schema_name:'Study'}),
            (root)-[:CONTAINS]->(parent)-[:CONTAINS]->(t),
            (owner:User {_id:'https://metadatacenter.org/users/batch-owner'})-[:OWNS]->(parent),
            (owner)-[:OWNS]->(t),
            (group:Group {_id:'group'})-[:EDITOR_ROLE]->(parent),
            (member:User {_id:'member'})-[:MEMBEROF]->(group),
            (member)-[:VIEWER_ROLE]->(t),
            (manager:User {_id:'manager'})-[:MANAGER_ROLE]->(parent),
            (viewer:User {_id:'viewer'})-[:VIEWER_ROLE]->(t),
            (category:Category {_id:'category'}), (child:Category {_id:'child'}),
            (category)-[:CONTAINSCATEGORY]->(child), (child)-[:CONTAINSARTIFACT]->(t),
            (category)-[:CONTAINSARTIFACT]->(t)
          """, Map.of("root", root.getId(), "parent", parent.getId(), "template", template.getId())).consume();
    }
  }

  @AfterEach void close() { driver.close(); }

  @Test void batchesMatchScalarFactsAndPathTextAcrossSharingStates() throws Exception {
    for (String inherited : List.of("", "read", "write")) {
      for (String direct : List.of("", "read", "write")) {
        try (var session = driver.session()) {
          session.run("MATCH (p {_id:$parent}), (t {_id:$template}) "
              + "SET p.everybodyPermission=$inherited, t.everybodyPermission=$direct",
              Map.of("parent", parent.getId(), "template", template.getId(),
                  "inherited", inherited, "direct", direct)).consume();
          if (inherited.isEmpty()) session.run("MATCH (p {_id:$id}) REMOVE p.everybodyPermission", Map.of("id", parent.getId())).consume();
          if (direct.isEmpty()) session.run("MATCH (p {_id:$id}) REMOVE p.everybodyPermission", Map.of("id", template.getId())).consume();
        }
        assertScalarEquivalence();
      }
    }
    var materialized = permissions.getResourceMaterializedPermissions(ids).get(template.getId());
    assertEquals(ResourceRole.EDITOR, materialized.getUserRoles().get("member"));
    assertEquals(ResourceRole.EDITOR, materialized.getGroupRoles().get("group"));
    assertEquals(ResourceRole.MANAGER, materialized.getUserRoles().get("manager"));
    assertEquals(ResourceRole.MANAGER, materialized.getUserRoles().get("https://metadatacenter.org/users/batch-owner"));
  }

  @Test void nextBatchSeesMovesGrantRevocationGroupChangesAndDeletion() throws Exception {
    assertScalarEquivalence();
    try (var session = driver.session()) {
      session.run("MATCH (p {_id:$parent})-[r:CONTAINS]->(t {_id:$template}), (root {_id:$root}) "
          + "DELETE r CREATE (root)-[:CONTAINS]->(t)",
          Map.of("parent", parent.getId(), "template", template.getId(), "root", root.getId())).consume();
      session.run("MATCH (u {_id:'viewer'})-[r:VIEWER_ROLE]->() DELETE r").consume();
      session.run("MATCH (u {_id:'member'})-[r:MEMBEROF]->() DELETE r").consume();
      session.run("MATCH (c {_id:'child'})-[r:CONTAINSARTIFACT]->() DELETE r").consume();
    }
    assertScalarEquivalence();
    var updated = permissions.getResourceMaterializedPermissions(ids).get(template.getId());
    assertFalse(updated.getUserRoles().containsKey("viewer"));
    assertFalse(updated.getGroupRoles().containsKey("group"));
    assertEquals(root.getId(), folders.findParentFolderIds(ids).get(template.getId()));
    try (var session = driver.session()) {
      session.run("MATCH (t {_id:$id}) DETACH DELETE t", Map.of("id", template.getId())).consume();
    }
    assertFalse(permissions.getResourceMaterializedPermissions(ids).containsKey(template.getId()));
    assertFalse(categories.getArtifactsMaterializedCategories(List.of(template)).containsKey(template.getId()));
    assertFalse(folders.findParentFolderIds(ids).containsKey(template.getId()));
  }

  @Test void suppliedAccessKeepsTheSuccessorEdgeGuardAndVersioningReasons() throws Exception {
    try (var session = driver.session()) {
      session.run("MATCH (t {_id:$id}) SET t.bibo_status='bibo:draft', t.isLatestVersion=true", Map.of("id", template.getId())).consume();
    }
    for (boolean successor : List.of(false, true)) {
      if (successor) try (var session = driver.session()) {
        session.run("MATCH (t {_id:$id}) CREATE (n:Template:Artifact:FileSystemResource:Resource "
            + "{_id:'next', resourceType:'template', pav_previousVersion:$id})-[:PREVIOUSVERSION]->(t)", Map.of("id", template.getId())).consume();
      }
      var resource = folders.findArtifactById(template);
      var scalar = (org.metadatacenter.model.folderserver.currentuserpermissions.FolderServerArtifactCurrentUserReport)
          org.metadatacenter.model.folderserver.currentuserpermissions.FolderServerResourceCurrentUserReport.fromResource(resource);
      var batched = (org.metadatacenter.model.folderserver.currentuserpermissions.FolderServerArtifactCurrentUserReport)
          org.metadatacenter.model.folderserver.currentuserpermissions.FolderServerResourceCurrentUserReport.fromResource(resource);
      org.metadatacenter.server.permissions.CurrentUserPermissionUpdaterForGraphDbResource
          .get(permissions, versions, scalar).update(scalar.getCurrentUserPermissions());
      org.metadatacenter.server.permissions.CurrentUserPermissionUpdaterForGraphDbResource.updateFromAccess(
          permissions.getResourceAccess(List.of(template)).get(template.getId()), user, versions, batched);
      assertEquals(JsonMapper.STRICT_MAPPER.valueToTree(scalar.getCurrentUserPermissions()),
          JsonMapper.STRICT_MAPPER.valueToTree(batched.getCurrentUserPermissions()));
      assertEquals(!successor, batched.getCurrentUserPermissions().isCanPublish());
    }
  }

  @Test void emptyAndOversizedBatchesHaveExplicitBounds() {
    assertTrue(permissions.getResourceMaterializedPermissions(List.of()).isEmpty());
    assertTrue(categories.getArtifactsMaterializedCategories(List.of()).isEmpty());
    assertTrue(folders.findParentFolderIds(List.of()).isEmpty());
    assertThrows(IllegalArgumentException.class,
        () -> permissions.getResourceMaterializedPermissions(Collections.nCopies(1001, template)));
    assertThrows(IllegalArgumentException.class,
        () -> categories.getArtifactsMaterializedCategories(Collections.nCopies(1001, template)));
    assertThrows(IllegalArgumentException.class,
        () -> folders.findParentFolderIds(Collections.nCopies(1001, template)));
  }

  private void assertScalarEquivalence() throws Exception {
    var access = permissions.getResourceMaterializedPermissions(ids);
    var parents = folders.findParentFolderIds(ids);
    for (var id : ids) {
      var node = folders.findResourceById(id);
      assertNotNull(node);
      assertEquals(JsonMapper.STRICT_MAPPER.valueToTree(permissions.getResourceMaterializedPermission(node)),
          JsonMapper.STRICT_MAPPER.valueToTree(access.get(id.getId())), "ACL for " + id);
      var path = folders.findNodePathExtract(node);
      node.setPathInfo(path);
      assertEquals(FolderServerNodeInfo.fromNode(node).getParentFolderId(), parents.get(id.getId()));
      if (node instanceof FolderServerArtifact artifact) folders.addPathAndParentId(artifact);
      else folders.addPathAndParentId((FolderServerFolder) node);
      String oldPath = node.getPath(), oldParent = node.getParentPath();
      folders.addPathAndParentId(node, path);
      assertEquals(oldPath, node.getPath()); assertEquals(oldParent, node.getParentPath());
    }
    assertEquals(JsonMapper.STRICT_MAPPER.valueToTree(categories.getArtifactMaterializedCategories(template)),
        JsonMapper.STRICT_MAPPER.valueToTree(categories.getArtifactsMaterializedCategories(List.of(template)).get(template.getId())));
  }
}
