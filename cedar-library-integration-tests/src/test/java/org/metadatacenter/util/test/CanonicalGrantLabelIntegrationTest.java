package org.metadatacenter.util.test;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.id.CedarCategoryId;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.id.CedarUntypedSchemaArtifactId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerCategory;
import org.metadatacenter.model.folderserver.basic.FolderServerGroup;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.CategoryPermissionServiceSession;
import org.metadatacenter.server.CategoryServiceSession;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.ResourcePermissionServiceSession;
import org.metadatacenter.server.RevisionPrecondition;
import org.metadatacenter.server.VersionedCategoryPermissions;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.result.BackendCallResult;
import org.metadatacenter.server.security.model.auth.CedarGroupUserRequest;
import org.metadatacenter.server.security.model.auth.CedarGroupUsersRequest;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedPermissions;
import org.metadatacenter.server.security.model.permission.category.CategoryAuthority;
import org.metadatacenter.server.security.model.permission.category.CategoryPermissionGroup;
import org.metadatacenter.server.security.model.permission.category.CategoryPermissionGroupPermissionPair;
import org.metadatacenter.server.security.model.permission.category.CategoryPermissionRequest;
import org.metadatacenter.server.security.model.permission.category.CategoryPermissionUser;
import org.metadatacenter.server.security.model.permission.category.CategoryPermissionUserPermissionPair;
import org.metadatacenter.server.security.model.permission.category.CategoryRole;
import org.metadatacenter.server.security.model.permission.resource.ResourceAuthority;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionGroup;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionGroupPermissionPair;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionUser;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionUserPermissionPair;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionsRequest;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Session;
import org.neo4j.driver.Transaction;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Verifies canonical relationship writes ({@code VIEWER_ROLE}, {@code CLASSIFIER_ROLE},
 * {@code EDITOR_ROLE}, {@code MANAGER_ROLE}), backward-compatible reads of legacy relationships
 * ({@code CANREAD}, {@code CANWRITE}, {@code CANATTACHCATEGORY}, {@code CANWRITECATEGORY}),
 * draft sharing propagation, and the single-transaction Neo4j migration statements.
 */
@Tag("integration")
public class CanonicalGrantLabelIntegrationTest {

  private static CedarConfig cedarConfig;
  private static CedarUser user1;
  private static CedarUser user2;
  private static CedarRequestContext user1Context;
  private static CedarRequestContext user2Context;
  private static CedarFolderId user1HomeId;
  private static CedarCategoryId rootCategoryId;

  @BeforeAll
  public static void oneTimeSetUp() throws Exception {
    // The Redis redirection must be in place before startRedirectAndSeed builds the CedarConfig
    // singleton from the environment
    EmbeddedCedarNeo4j.startAndRedirectEnvironment(Map.of("CEDAR_REDIS_PERSISTENT_PORT", "1"));
    EmbeddedCedarNeo4j.startRedirectAndSeed(SystemComponent.SERVER_RESOURCE);

    cedarConfig = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE));
    user1 = TestAuthUtil.getTestUser1(cedarConfig);
    user2 = TestAuthUtil.getTestUser2(cedarConfig);
    user1Context = CedarRequestContextFactory.fromUser(user1);
    user2Context = CedarRequestContextFactory.fromUser(user2);
    user1HomeId = CedarDataServices.getInstance().getFolderServiceSession(user1Context).findHomeFolderOf().getResourceId();
    rootCategoryId = CedarDataServices.getInstance().getCategoryServiceSession(user1Context).getRootCategory().getResourceId();
  }

  @Test
  public void aDirectViewerRoleGrantIsAViewer() {
    FolderServerArtifact artifact = createTemplate("Canonical direct viewer");
    grantWithLabel(user2.getId(), "VIEWER_ROLE", artifact);

    assertUser2Holds(ResourceRole.VIEWER, artifact);
  }

  @Test
  public void aDirectManagerRoleGrantIsAManager() {
    FolderServerArtifact artifact = createTemplate("Canonical direct manager");
    grantWithLabel(user2.getId(), "MANAGER_ROLE", artifact);

    assertUser2Holds(ResourceRole.MANAGER, artifact);
  }

  @Test
  public void aGroupViewerRoleGrantMakesItsMemberAViewer() {
    FolderServerArtifact artifact = createTemplate("Canonical group viewer");
    FolderServerGroup group = groupWithUser2("canonical-viewer-group");
    grantWithLabel(group.getId(), "VIEWER_ROLE", artifact);

    assertUser2Holds(ResourceRole.VIEWER, artifact);
    Assertions.assertEquals(ResourceRole.VIEWER, materialized(artifact).getGroupRoles().get(group.getId()));
  }

  @Test
  public void aGroupManagerRoleGrantMakesItsMemberAManager() {
    FolderServerArtifact artifact = createTemplate("Canonical group manager");
    FolderServerGroup group = groupWithUser2("canonical-manager-group");
    grantWithLabel(group.getId(), "MANAGER_ROLE", artifact);

    assertUser2Holds(ResourceRole.MANAGER, artifact);
    Assertions.assertEquals(ResourceRole.MANAGER, materialized(artifact).getGroupRoles().get(group.getId()));
  }

  @Test
  public void replacingResourcePermissionsWritesOnlyCanonicalRelationsAndRemovesLegacyOnes() {
    FolderServerArtifact artifact = createTemplate("Canonical resource writer");
    FolderServerGroup group = groupWithUser2("canonical-resource-writer-group");
    grantWithLabel(user2.getId(), "CANREAD", artifact);
    grantWithLabel(group.getId(), "CANWRITE", artifact);

    ResourcePermissionsRequest request = new ResourcePermissionsRequest();
    request.setOwner(new ResourcePermissionUser(user1.getId()));
    request.getUserPermissions().add(new ResourcePermissionUserPermissionPair(
        new ResourcePermissionUser(user2.getId()), ResourceRole.VIEWER));
    request.getGroupPermissions().add(new ResourcePermissionGroupPermissionPair(
        new ResourcePermissionGroup(group.getId()), ResourceRole.MANAGER));

    BackendCallResult result = permissionsOf(user1Context).updateResourcePermissions(artifact.getResourceId(), request);
    Assertions.assertFalse(result.isError(), () -> result.getFirstErrorMessage());

    Map<String, List<String>> stored = incomingGrantTypes(artifact.getId());
    Assertions.assertEquals(List.of("VIEWER_ROLE"), stored.get(user2.getId()));
    Assertions.assertEquals(List.of("MANAGER_ROLE"), stored.get(group.getId()));
    assertUser2Holds(ResourceRole.MANAGER, artifact);
  }

  @Test
  public void propagatingDraftSharingFromLegacyGrantsWritesCanonicalRelations() {
    FolderServiceSession folders = CedarDataServices.getInstance().getFolderServiceSession(user1Context);
    FolderServerTemplate source = createTemplate("Legacy draft propagation source");
    CedarTemplateId sourceId = CedarTemplateId.build(source.getId());
    Map<NodeProperty, String> publish = new HashMap<>();
    publish.put(NodeProperty.VERSION, "1.0.0");
    publish.put(NodeProperty.PUBLICATION_STATUS, "bibo:published");
    Assertions.assertNotNull(folders.updateArtifactById(sourceId, CedarResourceType.TEMPLATE, publish));

    FolderServerGroup group = groupWithUser2("legacy-draft-propagation-group");
    grantWithLabel(user2.getId(), "CANREAD", source);
    grantWithLabel(group.getId(), "CANWRITE", source);

    FolderServerTemplate draft = new FolderServerTemplate();
    draft.setId(cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE));
    draft.setName("Propagated canonical draft");
    draft.setDescription("Created by CanonicalGrantLabelIntegrationTest");
    draft.setVersion("2.0.0");
    draft.setPublicationStatus("bibo:draft");
    draft.setPreviousVersion(CedarUntypedSchemaArtifactId.build(source.getId()));
    draft.setLatestVersion(true);
    draft.setLatestDraftVersion(true);
    draft.setLatestPublishedVersion(false);

    FolderServerArtifact created = folders.createDraftWithCleanup(draft, user1HomeId, true, null);
    Assertions.assertNotNull(created);

    Map<String, List<String>> draftGrants = incomingGrantTypes(created.getId());
    Assertions.assertEquals(List.of("VIEWER_ROLE"), draftGrants.get(user2.getId()));
    Assertions.assertEquals(List.of("MANAGER_ROLE"), draftGrants.get(group.getId()));
    assertUser2Holds(ResourceRole.MANAGER, created);
  }

  @Test
  public void categoryPermissionsReadBothLegacyAndCanonicalAndWriteOnlyCanonical() {
    FolderServerCategory parent = createCategory("Canonical parent category");
    FolderServerCategory child = createCategoryUnder(parent.getResourceId(), "Canonical child category");
    FolderServerGroup group = groupWithUser2("canonical-category-group");

    // Seed legacy grants directly and verify authority + versioned ACL reads
    grantCategoryWithLabel(user2.getId(), "CANATTACHCATEGORY", parent);
    grantCategoryWithLabel(group.getId(), "CANWRITECATEGORY", parent);

    CategoryAuthority inherited = categoryPermissionsOf(user2Context).getCategoryAuthority(child.getResourceId());
    Assertions.assertEquals(CategoryRole.MANAGER, inherited.role());
    VersionedCategoryPermissions fromLegacy = categoryPermissionsOf(user1Context)
        .getVersionedCategoryPermissions(parent.getResourceId());
    Assertions.assertEquals(CategoryRole.CLASSIFIER,
        fromLegacy.content().getUserPermissions().get(0).getRole());
    Assertions.assertEquals(CategoryRole.MANAGER,
        fromLegacy.content().getGroupPermissions().get(0).getRole());

    // Replace via production service: writes canonical CLASSIFIER_ROLE and MANAGER_ROLE
    CategoryPermissionRequest replace = new CategoryPermissionRequest();
    replace.setOwner(new CategoryPermissionUser(user1.getId()));
    replace.getUserPermissions().add(new CategoryPermissionUserPermissionPair(
        new CategoryPermissionUser(user2.getId()), CategoryRole.CLASSIFIER));
    replace.getGroupPermissions().add(new CategoryPermissionGroupPermissionPair(
        new CategoryPermissionGroup(group.getId()), CategoryRole.MANAGER));

    BackendCallResult<VersionedCategoryPermissions> updated = categoryPermissionsOf(user1Context)
        .updateCategoryPermissions(parent.getResourceId(), replace, RevisionPrecondition.exact(fromLegacy.revision()));
    Assertions.assertFalse(updated.isError(), () -> updated.getFirstErrorMessage());

    Map<String, List<String>> stored = incomingGrantTypes(parent.getId());
    Assertions.assertEquals(List.of("CLASSIFIER_ROLE"), stored.get(user2.getId()));
    Assertions.assertEquals(List.of("MANAGER_ROLE"), stored.get(group.getId()));

    CategoryAuthority afterWrite = categoryPermissionsOf(user2Context).getCategoryAuthority(child.getResourceId());
    Assertions.assertEquals(CategoryRole.MANAGER, afterWrite.role());

    // Ownership transfer clears canonical and legacy direct grants of the new owner
    grantCategoryWithLabel(user2.getId(), "CANWRITECATEGORY", parent);
    BackendCallResult<VersionedCategoryPermissions> transferred = categoryPermissionsOf(user1Context)
        .transferCategoryOwnership(parent.getResourceId(), user2.getResourceId(),
            RevisionPrecondition.exact(updated.getPayload().revision()));
    Assertions.assertFalse(transferred.isError(), () -> transferred.getFirstErrorMessage());
    Assertions.assertNull(incomingGrantTypes(parent.getId()).get(user2.getId()),
        "transferring ownership must remove both canonical and legacy direct grants for the new owner");
  }

  @Test
  public void singleTransactionMigrationRenamesAllLegacyGrantsIdempotentlyWithoutChangingAccess() {
    FolderServerArtifact viewerArtifact = createTemplate("Migration CANREAD target");
    FolderServerArtifact managerArtifact = createTemplate("Migration CANWRITE overlap target");
    FolderServerCategory classifierCategory = createCategory("Migration CANATTACHCATEGORY target");
    FolderServerCategory managerCategory = createCategory("Migration CANWRITECATEGORY target");
    FolderServerGroup group = groupWithUser2("migration-rehearsal-group");

    grantWithLabel(user2.getId(), "CANREAD", viewerArtifact);
    // Deliberate overlap: both legacy CANWRITE and canonical MANAGER_ROLE between the same nodes
    grantWithLabel(group.getId(), "CANWRITE", managerArtifact);
    grantWithLabel(group.getId(), "MANAGER_ROLE", managerArtifact);
    grantCategoryWithLabel(user2.getId(), "CANATTACHCATEGORY", classifierCategory);
    grantCategoryWithLabel(group.getId(), "CANWRITECATEGORY", managerCategory);

    // Run the four single-transaction migration statements twice to prove idempotency
    for (int run = 0; run < 2; run++) {
      runMigrationTransaction();
    }

    Assertions.assertEquals(0L, countLegacyGrants(), "no legacy relationship may remain after migration");
    Assertions.assertEquals(List.of("VIEWER_ROLE"), incomingGrantTypes(viewerArtifact.getId()).get(user2.getId()));
    Assertions.assertEquals(List.of("MANAGER_ROLE"), incomingGrantTypes(managerArtifact.getId()).get(group.getId()),
        "MERGE must not duplicate an existing canonical relationship");
    Assertions.assertEquals(List.of("CLASSIFIER_ROLE"), incomingGrantTypes(classifierCategory.getId()).get(user2.getId()));
    Assertions.assertEquals(List.of("MANAGER_ROLE"), incomingGrantTypes(managerCategory.getId()).get(group.getId()));

    assertUser2Holds(ResourceRole.VIEWER, viewerArtifact);
    assertUser2Holds(ResourceRole.MANAGER, managerArtifact);
    Assertions.assertEquals(CategoryRole.CLASSIFIER,
        categoryPermissionsOf(user2Context).getCategoryAuthority(classifierCategory.getResourceId()).role());
    Assertions.assertEquals(CategoryRole.MANAGER,
        categoryPermissionsOf(user2Context).getCategoryAuthority(managerCategory.getResourceId()).role());
  }

  // ── fixtures and helpers ───────────────────────────────────────────────────

  private static void runMigrationTransaction() {
    String uri = cedarConfig.getNeo4jConfig().getBolt().getUri();
    try (Driver driver = GraphDatabase.driver(uri, AuthTokens.none());
         Session session = driver.session();
         Transaction tx = session.beginTransaction()) {
      tx.run("MATCH (p)-[r:CANREAD]->(t) MERGE (p)-[:VIEWER_ROLE]->(t) DELETE r").consume();
      tx.run("MATCH (p)-[r:CANWRITE]->(t) MERGE (p)-[:MANAGER_ROLE]->(t) DELETE r").consume();
      tx.run("MATCH (p)-[r:CANATTACHCATEGORY]->(t) MERGE (p)-[:CLASSIFIER_ROLE]->(t) DELETE r").consume();
      tx.run("MATCH (p)-[r:CANWRITECATEGORY]->(t) MERGE (p)-[:MANAGER_ROLE]->(t) DELETE r").consume();
      tx.commit();
    }
  }

  private static long countLegacyGrants() {
    String uri = cedarConfig.getNeo4jConfig().getBolt().getUri();
    try (Driver driver = GraphDatabase.driver(uri, AuthTokens.none()); Session session = driver.session()) {
      return session.run("MATCH ()-[r:CANREAD|CANWRITE|CANATTACHCATEGORY|CANWRITECATEGORY]->() RETURN count(r) AS n")
          .single().get("n").asLong();
    }
  }

  private static Map<String, List<String>> incomingGrantTypes(String targetId) {
    Set<String> grantTypes = Set.of("CANREAD", "CANWRITE", "CANATTACHCATEGORY", "CANWRITECATEGORY",
        "VIEWER_ROLE", "CLASSIFIER_ROLE", "EDITOR_ROLE", "MANAGER_ROLE");
    String uri = cedarConfig.getNeo4jConfig().getBolt().getUri();
    try (Driver driver = GraphDatabase.driver(uri, AuthTokens.none()); Session session = driver.session()) {
      return session.run("MATCH (p)-[r]->(t {_id: $target}) RETURN p._id AS principal, type(r) AS rel",
              Map.of("target", targetId))
          .list()
          .stream()
          .filter(row -> grantTypes.contains(row.get("rel").asString()))
          .collect(Collectors.groupingBy(
              row -> row.get("principal").asString(),
              Collectors.mapping(row -> row.get("rel").asString(), Collectors.toList())));
    }
  }

  private static void assertUser2Holds(ResourceRole role, FolderServerArtifact artifact) {
    ResourceAuthority authority = permissionsOf(user2Context).getResourceAuthority(artifact.getResourceId());
    Assertions.assertFalse(authority.owner());
    Assertions.assertEquals(role, authority.role(), "the role check");

    CedarNodeMaterializedPermissions permissions = materialized(artifact);
    Assertions.assertEquals(role, permissions.getUserRoles().get(user2.getId()), "the materialized role");
    Assertions.assertEquals(ResourceRole.MANAGER, permissions.getUserRoles().get(user1.getId()),
        "the owner keeps its manager entry beside the grantee");
  }

  private static CedarNodeMaterializedPermissions materialized(FolderServerArtifact artifact) {
    CedarNodeMaterializedPermissions permissions =
        permissionsOf(user1Context).getResourceMaterializedPermission(artifact.getResourceId());
    Assertions.assertNotNull(permissions, "the resource exists, so it has materialized permissions");
    return permissions;
  }

  private static ResourcePermissionServiceSession permissionsOf(CedarRequestContext context) {
    return CedarDataServices.getInstance().getResourcePermissionServiceSession(context);
  }

  private static CategoryPermissionServiceSession categoryPermissionsOf(CedarRequestContext context) {
    return CedarDataServices.getInstance().getCategoryPermissionServiceSession(context);
  }

  private static CategoryServiceSession categoriesOf(CedarRequestContext context) {
    return CedarDataServices.getInstance().getCategoryServiceSession(context);
  }

  /** Writes a resource grant edge directly for legacy/canonical fixture setup. */
  private static void grantWithLabel(String principalId, String label, FolderServerArtifact artifact) {
    String uri = cedarConfig.getNeo4jConfig().getBolt().getUri();
    try (Driver driver = GraphDatabase.driver(uri, AuthTokens.none()); Session session = driver.session()) {
      int created = session.run("MATCH (principal {_id: $principal}) WHERE principal:User OR principal:Group "
              + "MATCH (resource:FileSystemResource {_id: $resource}) "
              + "CREATE (principal)-[grant:" + label + "]->(resource) RETURN count(grant) AS created",
          Map.of("principal", principalId, "resource", artifact.getId())).single().get("created").asInt();
      Assertions.assertEquals(1, created, "the fixture grant should be written");
    }
  }

  /** Writes a category grant edge directly for legacy/canonical fixture setup. */
  private static void grantCategoryWithLabel(String principalId, String label, FolderServerCategory category) {
    String uri = cedarConfig.getNeo4jConfig().getBolt().getUri();
    try (Driver driver = GraphDatabase.driver(uri, AuthTokens.none()); Session session = driver.session()) {
      int created = session.run("MATCH (principal {_id: $principal}) WHERE principal:User OR principal:Group "
              + "MATCH (category:Category {_id: $category}) "
              + "CREATE (principal)-[grant:" + label + "]->(category) RETURN count(grant) AS created",
          Map.of("principal", principalId, "category", category.getId())).single().get("created").asInt();
      Assertions.assertEquals(1, created, "the category fixture grant should be written");
    }
  }

  private static FolderServerCategory createCategory(String name) {
    return createCategoryUnder(rootCategoryId, name);
  }

  private static FolderServerCategory createCategoryUnder(CedarCategoryId parentId, String name) {
    FolderServerCategory created = categoriesOf(user1Context).createCategory(
        parentId, name, "Created by CanonicalGrantLabelIntegrationTest", null);
    Assertions.assertNotNull(created, "The category '" + name + "' should be created");
    return created;
  }

  private static FolderServerTemplate createTemplate(String name) {
    FolderServerTemplate artifact = new FolderServerTemplate();
    artifact.setId(cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE));
    artifact.setName(name);
    artifact.setDescription("Created by CanonicalGrantLabelIntegrationTest");
    artifact.setVersion("1.0.0");
    artifact.setPublicationStatus("bibo:draft");
    artifact.setLatestVersion(true);
    artifact.setLatestDraftVersion(true);
    artifact.setLatestPublishedVersion(false);
    FolderServerArtifact created = CedarDataServices.getInstance().getFolderServiceSession(user1Context)
        .createResourceAsChildOfId(artifact, user1HomeId);
    Assertions.assertNotNull(created, "The artifact '" + name + "' should be created");
    return (FolderServerTemplate) created;
  }

  /** A group user 1 administers and user 2 belongs to. */
  private static FolderServerGroup groupWithUser2(String name) {
    var groups = CedarDataServices.getInstance().getGroupServiceSession(user1Context);
    FolderServerGroup group = groups.createGroup(name, "Created by CanonicalGrantLabelIntegrationTest");
    Assertions.assertNotNull(group, "the fixture group should be created");
    CedarGroupUsersRequest request = new CedarGroupUsersRequest();
    request.getUsers().add(new CedarGroupUserRequest(new ResourcePermissionUser(user1.getId()), true, true));
    request.getUsers().add(new CedarGroupUserRequest(new ResourcePermissionUser(user2.getId()), false, true));
    BackendCallResult result = groups.updateGroupUsers(group.getResourceId(), request);
    Assertions.assertFalse(result.isError(), "the membership update should succeed");
    return group;
  }
}
