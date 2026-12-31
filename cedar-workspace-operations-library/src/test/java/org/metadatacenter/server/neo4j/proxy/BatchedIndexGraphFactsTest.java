package org.metadatacenter.server.neo4j.proxy;

import org.junit.jupiter.api.*;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.id.*;
import org.metadatacenter.model.folderserver.basic.*;
import org.metadatacenter.model.folderserver.info.FolderServerNodeInfo;
import org.metadatacenter.server.*;
import org.metadatacenter.server.neo4j.CypherQueryWithParameters;
import org.metadatacenter.server.neo4j.ScratchNeo4j;
import org.metadatacenter.server.neo4j.cypher.query.CypherQueryBuilderFilesystemResource;
import org.metadatacenter.server.neo4j.parameter.CypherParameters;
import org.metadatacenter.server.neo4j.parameter.ParameterPlaceholder;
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

  @Test void whatEverybodyMayReadIsRecordedOnceAndWhatSomeoneWasGivenIsRecordedForThem() throws Exception {
    try (var session = driver.session()) {
      session.run("""
          MATCH (parent {_id:$parent}), (viewer {_id:'viewer'}), (member {_id:'member'})
          SET parent.everybodyPermission='read'
          CREATE (everybody:Group {_id:'everybody', specialGroup:'EVERYBODY'})-[:VIEWER_ROLE]->(parent),
            (viewer)-[:MEMBEROF]->(everybody), (member)-[:MEMBEROF]->(everybody),
            (:User {_id:'outsider'})-[:MEMBEROF]->(everybody)
          """, Map.of("parent", parent.getId())).consume();
    }
    assertScalarEquivalence();
    var given = permissions.getResourceMaterializedPermissions(ids).get(template.getId());
    assertEquals(ResourceRole.VIEWER, given.getUserRoles().get("viewer"));
    assertEquals(ResourceRole.EDITOR, given.getUserRoles().get("member"));
    assertFalse(given.getUserRoles().containsKey("outsider"));
    assertEquals(java.util.Set.of("group"), given.getGroupRoles().keySet());

    // Without the public permission on the folder, the role each member holds is the only record of it.
    try (var session = driver.session()) {
      session.run("MATCH (p {_id:$id}) REMOVE p.everybodyPermission", Map.of("id", parent.getId())).consume();
    }
    assertScalarEquivalence();
    var unmarked = permissions.getResourceMaterializedPermissions(ids).get(template.getId());
    assertEquals(ResourceRole.VIEWER, unmarked.getUserRoles().get("outsider"));
    assertEquals(ResourceRole.VIEWER, unmarked.getGroupRoles().get("everybody"));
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
    assertEquals(List.of(root.getId()), folders.findAncestorFolderIds(ids).get(template.getId()));
    try (var session = driver.session()) {
      session.run("MATCH (t {_id:$id}) DETACH DELETE t", Map.of("id", template.getId())).consume();
    }
    assertFalse(permissions.getResourceMaterializedPermissions(ids).containsKey(template.getId()));
    assertFalse(categories.getArtifactsMaterializedCategories(List.of(template)).containsKey(template.getId()));
    assertFalse(folders.findParentFolderIds(ids).containsKey(template.getId()));
    assertFalse(folders.findAncestorFolderIds(ids).containsKey(template.getId()));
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

  /** A folder of many items elsewhere in the tree must not cost anything for each item whose parent is read. */
  @Test void readingParentsWalksUpFromEachItemRatherThanDownTheWholeTree() {
    int items = 2000;
    try (var session = driver.session()) {
      // The planner looks the root up by its name first only where the deployment's index offers it.
      session.run("CREATE INDEX folder_name IF NOT EXISTS FOR (f:Folder) ON (f.schema_name)").consume();
      session.run("CREATE INDEX resource_id IF NOT EXISTS FOR (r:FileSystemResource) ON (r._id)").consume();
      session.run("CALL db.awaitIndexes()").consume();
      // A large folder on each side of the item's own, so that a walk down reads one of them in either order.
      for (String wide : List.of("before", "after")) {
        session.run("MATCH (root {_id:$root}) "
            + "CREATE (root)-[:CONTAINS]->(wide:Folder:FileSystemResource:Resource {_id:$wide, schema_name:$wide}) "
            + "WITH wide UNWIND range(1, $items) AS i "
            + "CREATE (wide)-[:CONTAINS]->(:Field:Artifact:FileSystemResource:Resource {_id:$wide + i})",
            Map.of("root", root.getId(), "wide", wide, "items", items)).consume();
        if (wide.equals("before")) {
          session.run("MATCH (root {_id:$root})-[r:CONTAINS]->(parent {_id:$parent}) DELETE r "
              + "CREATE (root)-[:CONTAINS]->(parent)",
              Map.of("root", root.getId(), "parent", parent.getId())).consume();
        }
      }
      var parameters = new CypherParameters();
      parameters.put(ParameterPlaceholder.ID_LIST, List.of(template.getId()));
      parameters.put(ParameterPlaceholder.NAME, "/");
      var query = new CypherQueryWithParameters(CypherQueryBuilderFilesystemResource.getParentFolderIds(), parameters);
      var profile = session.run("PROFILE " + query.getRunnableQuery(), query.getParameterMap()).consume().profile();
      long hits = walkHits(profile);
      session.run("DROP INDEX folder_name").consume();
      session.run("DROP INDEX resource_id").consume();
      assertTrue(hits > 0 && hits < 100, "the walk for one item cost " + hits + " database hits");
    }
    assertEquals(parent.getId(), folders.findParentFolderIds(ids).get(template.getId()));
  }

  private static long walkHits(org.neo4j.driver.summary.ProfiledPlan plan) {
    long own = plan.operatorType().startsWith("VarLengthExpand") ? plan.dbHits() : 0;
    return own + plan.children().stream().mapToLong(BatchedIndexGraphFactsTest::walkHits).sum();
  }

  @Test void emptyAndOversizedBatchesHaveExplicitBounds() {
    assertTrue(permissions.getResourceMaterializedPermissions(List.of()).isEmpty());
    assertTrue(categories.getArtifactsMaterializedCategories(List.of()).isEmpty());
    assertTrue(folders.findParentFolderIds(List.of()).isEmpty());
    assertTrue(folders.findAncestorFolderIds(List.of()).isEmpty());
    assertThrows(IllegalArgumentException.class,
        () -> permissions.getResourceMaterializedPermissions(Collections.nCopies(1001, template)));
    assertThrows(IllegalArgumentException.class,
        () -> categories.getArtifactsMaterializedCategories(Collections.nCopies(1001, template)));
    assertThrows(IllegalArgumentException.class,
        () -> folders.findParentFolderIds(Collections.nCopies(1001, template)));
    assertThrows(IllegalArgumentException.class,
        () -> folders.findAncestorFolderIds(Collections.nCopies(1001, template)));
  }

  /**
   * A search inside a folder finds everything beneath it at any depth, so each resource records every folder above
   * it, from the root down, and never itself. The root has none above it and a resource cut off from the root is
   * in no folder search can name, so neither is recorded.
   */
  @Test void theFoldersAboveEachResourceAreReadFromTheRootDown() {
    var nested = CedarFolderId.build("https://repo.metadatacenter.org/folders/batch-nested");
    var deep = CedarTemplateId.build("https://repo.metadatacenter.org/templates/batch-deep");
    var orphan = CedarTemplateId.build("https://repo.metadatacenter.org/templates/batch-orphan");
    var detached = CedarFolderId.build("https://repo.metadatacenter.org/folders/batch-detached");
    try (var session = driver.session()) {
      session.run("""
          MATCH (parent {_id:$parent})
          CREATE (parent)-[:CONTAINS]->(n:Folder:FileSystemResource:Resource {_id:$nested, resourceType:'folder',
                    schema_name:'Nested'})-[:CONTAINS]->(:Template:Artifact:Resource:FileSystemResource
                    {_id:$deep, resourceType:'template', schema_name:'Deep'}),
                 (:Folder:FileSystemResource:Resource {_id:$detached, resourceType:'folder', schema_name:'Detached'})
                    -[:CONTAINS]->(:Template:Artifact:Resource:FileSystemResource
                    {_id:$orphan, resourceType:'template', schema_name:'Orphan'})
          """, Map.of("parent", parent.getId(), "nested", nested.getId(), "deep", deep.getId(),
          "detached", detached.getId(), "orphan", orphan.getId())).consume();
    }
    List<CedarFilesystemResourceId> all = List.of(root, parent, template, nested, deep, orphan, detached);

    var ancestors = folders.findAncestorFolderIds(all);

    assertEquals(Map.of(
        parent.getId(), List.of(root.getId()),
        template.getId(), List.of(root.getId(), parent.getId()),
        nested.getId(), List.of(root.getId(), parent.getId()),
        deep.getId(), List.of(root.getId(), parent.getId(), nested.getId())), ancestors);
    // The same folders the path a live write reads names, less the resource itself.
    for (var id : List.of(parent, template, nested, deep)) {
      var node = folders.findResourceById(id);
      assertNotNull(node);
      var path = folders.findNodePathExtract(node).stream().map(extract -> extract.getId()).toList();
      assertEquals(path.subList(0, path.size() - 1), ancestors.get(id.getId()), "ancestors of " + id);
    }
  }

  /** Like the parent read, the ancestor read walks up from each item, not down the whole tree. */
  @Test void readingAncestorsWalksUpFromEachItemRatherThanDownTheWholeTree() {
    int items = 2000;
    try (var session = driver.session()) {
      session.run("CREATE INDEX folder_name IF NOT EXISTS FOR (f:Folder) ON (f.schema_name)").consume();
      session.run("CREATE INDEX resource_id IF NOT EXISTS FOR (r:FileSystemResource) ON (r._id)").consume();
      session.run("CALL db.awaitIndexes()").consume();
      for (String wide : List.of("before", "after")) {
        session.run("MATCH (root {_id:$root}) "
            + "CREATE (root)-[:CONTAINS]->(wide:Folder:FileSystemResource:Resource {_id:$wide, schema_name:$wide}) "
            + "WITH wide UNWIND range(1, $items) AS i "
            + "CREATE (wide)-[:CONTAINS]->(:Field:Artifact:FileSystemResource:Resource {_id:$wide + i})",
            Map.of("root", root.getId(), "wide", wide, "items", items)).consume();
      }
      var parameters = new CypherParameters();
      parameters.put(ParameterPlaceholder.ID_LIST, List.of(template.getId()));
      parameters.put(ParameterPlaceholder.NAME, "/");
      var query = new CypherQueryWithParameters(CypherQueryBuilderFilesystemResource.getAncestorFolderIds(), parameters);
      var profile = session.run("PROFILE " + query.getRunnableQuery(), query.getParameterMap()).consume().profile();
      long hits = walkHits(profile);
      session.run("DROP INDEX folder_name").consume();
      session.run("DROP INDEX resource_id").consume();
      assertTrue(hits > 0 && hits < 100, "the walk for one item cost " + hits + " database hits");
    }
    assertEquals(List.of(root.getId(), parent.getId()), folders.findAncestorFolderIds(ids).get(template.getId()));
  }

  private void assertScalarEquivalence() throws Exception {
    var access = permissions.getResourceMaterializedPermissions(ids);
    var parents = folders.findParentFolderIds(ids);
    var ancestors = folders.findAncestorFolderIds(ids);
    for (var id : ids) {
      var node = folders.findResourceById(id);
      assertNotNull(node);
      assertEquals(JsonMapper.STRICT_MAPPER.valueToTree(permissions.getResourceMaterializedPermission(node)),
          JsonMapper.STRICT_MAPPER.valueToTree(access.get(id.getId())), "ACL for " + id);
      var path = folders.findNodePathExtract(node);
      node.setPathInfo(path);
      assertEquals(FolderServerNodeInfo.fromNode(node).getParentFolderId(), parents.get(id.getId()));
      var pathIds = path.stream().map(extract -> extract.getId()).toList();
      assertEquals(pathIds.subList(0, pathIds.size() - 1), ancestors.getOrDefault(id.getId(), List.of()),
          "ancestors of " + id);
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
