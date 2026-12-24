package org.metadatacenter.server.neo4j.proxy;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarValueConstraintId;
import org.metadatacenter.model.BiboStatus;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.ResourceVersion;
import org.metadatacenter.model.folderserver.basic.*;
import org.metadatacenter.model.folderserver.currentuserpermissions.FolderServerResourceCurrentUserReport;
import org.metadatacenter.model.folderserver.currentuserpermissions.FolderServerValueConstraintCurrentUserReport;
import org.metadatacenter.model.folderserver.extract.*;
import org.metadatacenter.model.request.ModifiedDateRange;
import org.metadatacenter.model.request.NodeListRequest;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.ResourcePermissionServiceSession;
import org.metadatacenter.server.VersionServiceSession;
import org.metadatacenter.server.neo4j.ScratchNeo4j;
import org.metadatacenter.server.permissions.CurrentUserPermissionUpdaterForGraphDbResource;
import org.metadatacenter.server.security.model.auth.CurrentUserResourcePermissions;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;
import org.metadatacenter.util.CedarResourceTypeUtil;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * A value constraint created and read through the real folder service over an embedded graph. Every read
 * the workspace serves must come back typed as a value constraint: the resource, its extract, a mixed
 * folder page, the user-scoped views, its version history and its current-user report.
 */
@Tag("integration")
class ValueConstraintFolderServiceTest {

  private static final String BASE = "https://repo.metadatacenter.orgx/";
  private static final String OWNER = BASE + "users/vc-owner";
  private static final String VIEWER = BASE + "users/vc-viewer";
  private static final String GRANTEE = BASE + "users/vc-grantee";
  private static final String OUTSIDER = BASE + "users/vc-outsider";
  private static final CedarFolderId ROOT = CedarFolderId.build(BASE + "folders/vc-root");
  private static final CedarFolderId PARENT = CedarFolderId.build(BASE + "folders/vc-parent");
  private static final String CONSTRAINT = BASE + "value-constraints/10000000-0000-4000-8000-000000000001";
  private static final String SUCCESSOR = BASE + "value-constraints/10000000-0000-4000-8000-000000000011";
  private static final String FIELD = BASE + "template-fields/vc-field";
  private static final String TEMPLATE = BASE + "templates/vc-template";
  private static final String CHILD_FOLDER = BASE + "folders/vc-child";

  private Driver driver;
  private CedarConfig config;
  private Neo4JProxies proxies;

  @BeforeAll
  static void blank() {
    ScratchNeo4j.blank();
  }

  @BeforeEach
  void setUp() throws Exception {
    ScratchNeo4j.clear();
    driver = GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none());
    config = mock(CedarConfig.class, RETURNS_DEEP_STUBS);
    when(config.getFolderStructureConfig().getRootFolder().getPath()).thenReturn("/");
    proxies = mock(Neo4JProxies.class);
    var driverField = Neo4JProxies.class.getDeclaredField("driver");
    driverField.setAccessible(true);
    driverField.set(proxies, driver);
    var pathField = Neo4JProxies.class.getDeclaredField("pathUtil");
    pathField.setAccessible(true);
    pathField.set(proxies, new Neo4JPathUtil(config));
    when(proxies.permission()).thenReturn(new Neo4JProxyResourcePermission(proxies, config));
    when(proxies.filesystemResource()).thenReturn(new Neo4JProxyFilesystemResource(proxies, config));
    when(proxies.version()).thenReturn(new Neo4JProxyVersion(proxies, config));
    when(proxies.folder()).thenReturn(new Neo4JProxyFolder(proxies, config));
    when(proxies.artifact()).thenReturn(new Neo4JProxyArtifact(proxies, config));
    when(proxies.category()).thenReturn(new Neo4JProxyCategory(proxies, config));
    when(proxies.resource()).thenReturn(new Neo4JProxyResource(proxies, config));
    run("""
        CREATE (owner:User:Resource {_id:$owner}), (viewer:User:Resource {_id:$viewer}),
          (grantee:User:Resource {_id:$grantee}), (outsider:User:Resource {_id:$outsider}),
          (root:Folder:FileSystemResource:Resource {_id:$root, resourceType:'folder', schema_name:'/',
            schema_name_lower:'/', isRoot:true, nodeSortOrder:1}),
          (parent:Folder:FileSystemResource:Resource {_id:$parent, resourceType:'folder', schema_name:'Shared',
            schema_name_lower:'shared', nodeSortOrder:1}),
          (root)-[:CONTAINS]->(parent), (owner)-[:OWNS]->(parent), (viewer)-[:VIEWER_ROLE]->(parent)
        """, Map.of("owner", OWNER, "viewer", VIEWER, "grantee", GRANTEE, "outsider", OUTSIDER,
        "root", ROOT.getId(), "parent", PARENT.getId()));
  }

  @AfterEach
  void close() {
    driver.close();
  }

  @Test
  void aCreatedValueConstraintReadsBackTypedAsAResourceAnArtifactAndASchemaArtifact() {
    FolderServiceSession folders = folders(OWNER);

    FolderServerArtifact created = folders.createResourceAsChildOfId(valueConstraint(CONSTRAINT, "Specimen identifier"),
        PARENT);

    assertInstanceOf(FolderServerValueConstraint.class, created);
    CedarValueConstraintId id = CedarValueConstraintId.build(CONSTRAINT);
    for (FileSystemResource read : List.of(folders.findResourceById(id), folders.findArtifactById(id),
        folders.findSchemaArtifactById(id))) {
      FolderServerValueConstraint vc = assertInstanceOf(FolderServerValueConstraint.class, read);
      assertEquals(CONSTRAINT, vc.getId());
      assertEquals("Specimen identifier", vc.getName());
      assertEquals(ResourceVersion.ZERO_ZERO_ONE, vc.getVersion());
      assertEquals(BiboStatus.DRAFT, vc.getPublicationStatus());
      assertEquals(OWNER, vc.getOwnedBy());
    }
    assertEquals(CedarResourceType.VALUE_CONSTRAINT, folders.getResourceType(id));
    assertEquals(PARENT.getId(), folders.getParentFolder(id).getId());
  }

  /**
   * Several artifacts are read in one graph read, each typed as one read alone would type it. An identifier nothing
   * holds is left out, and an empty request reads nothing.
   */
  @Test
  void severalArtifactsAreReadTogetherAndTypedAsOneReadWouldTypeThem() {
    seedMixedFolder();
    FolderServiceSession folders = folders(OWNER);
    var missing = CedarValueConstraintId.build(BASE + "value-constraints/10000000-0000-4000-8000-000000000099");

    Map<String, FolderServerArtifact> found = folders.findArtifactsByIds(List.of(CedarValueConstraintId.build(CONSTRAINT),
        org.metadatacenter.id.CedarFieldId.build(FIELD), org.metadatacenter.id.CedarTemplateId.build(TEMPLATE), missing));

    assertEquals(java.util.Set.of(CONSTRAINT, FIELD, TEMPLATE), found.keySet());
    assertInstanceOf(FolderServerValueConstraint.class, found.get(CONSTRAINT));
    assertEquals(folders.findArtifactById(CedarValueConstraintId.build(CONSTRAINT)).getName(),
        found.get(CONSTRAINT).getName());
    assertEquals(CedarResourceType.FIELD, found.get(FIELD).getType());
    assertEquals(CedarResourceType.TEMPLATE, found.get(TEMPLATE).getType());
    assertEquals(Map.of(), folders.findArtifactsByIds(List.of()));
  }

  @Test
  void theExtractAndThePathOfAValueConstraintAreTyped() {
    FolderServiceSession folders = folders(OWNER);
    folders.createResourceAsChildOfId(valueConstraint(CONSTRAINT, "Specimen identifier"), PARENT);
    CedarValueConstraintId id = CedarValueConstraintId.build(CONSTRAINT);

    FolderServerValueConstraintExtract extract =
        assertInstanceOf(FolderServerValueConstraintExtract.class, folders.findResourceExtractById(id));
    assertEquals("Specimen identifier", extract.getName());
    assertEquals(ResourceVersion.ZERO_ZERO_ONE, extract.getVersion());
    assertEquals(BiboStatus.DRAFT, extract.getPublicationStatus());

    List<FolderServerResourceExtract> path = folders.findNodePathExtract(folders.findResourceById(id));
    assertEquals(List.of(ROOT.getId(), PARENT.getId(), CONSTRAINT),
        path.stream().map(FolderServerResourceExtract::getId).toList());
    assertInstanceOf(FolderServerValueConstraintExtract.class, path.get(path.size() - 1));
  }

  /**
   * A general listing returns the value constraint typed beside the other kinds, with a total that counts it.
   * The Designer's narrow selector and a value-constraint-only selector each keep their exact scope.
   */
  @Test
  void aMixedFolderListsAValueConstraintByDefaultAndExplicitFiltersStayExact() {
    seedMixedFolder();
    FolderServiceSession folders = folders(OWNER);

    Map<String, Class<?>> general = listing(folders, CedarResourceTypeUtil.getValidResourceTypesForRestCalls());
    assertEquals(Map.of(CHILD_FOLDER, FolderServerFolderExtract.class, FIELD, FolderServerFieldExtract.class,
        TEMPLATE, FolderServerTemplateExtract.class, CONSTRAINT, FolderServerValueConstraintExtract.class), general);
    assertEquals(4L, count(folders, CedarResourceTypeUtil.getValidResourceTypesForRestCalls()));

    List<CedarResourceType> designer = List.of(CedarResourceType.FIELD, CedarResourceType.ELEMENT);
    assertEquals(Map.of(FIELD, FolderServerFieldExtract.class), listing(folders, designer));
    assertEquals(1L, count(folders, designer));

    List<CedarResourceType> onlyConstraints = List.of(CedarResourceType.VALUE_CONSTRAINT);
    assertEquals(Map.of(CONSTRAINT, FolderServerValueConstraintExtract.class), listing(folders, onlyConstraints));
    assertEquals(1L, count(folders, onlyConstraints));
  }

  /**
   * Visibility per user: a folder grant reaches the value constraint, a direct grant lists it as shared with
   * the grantee, and an unrelated user neither sees it nor counts it.
   */
  @Test
  void eachUserSeesAValueConstraintOnlyThroughAGrant() {
    seedMixedFolder();
    run("MATCH (u:User {_id:$grantee}), (n {_id:$id}) CREATE (u)-[:VIEWER_ROLE]->(n)",
        Map.of("grantee", GRANTEE, "id", CONSTRAINT));
    List<CedarResourceType> onlyConstraints = List.of(CedarResourceType.VALUE_CONSTRAINT);

    for (String user : List.of(OWNER, VIEWER, GRANTEE)) {
      List<FolderServerResourceExtract> all = folders(user).viewAll(onlyConstraints, ResourceVersionFilter.ALL,
          ResourcePublicationStatusFilter.ALL, 10, 0, List.of("name"));
      assertEquals(List.of(CONSTRAINT), all.stream().map(FolderServerResourceExtract::getId).toList(), user);
      assertInstanceOf(FolderServerValueConstraintExtract.class, all.get(0), user);
      assertEquals(1L, folders(user).viewAllCount(onlyConstraints, ResourceVersionFilter.ALL,
          ResourcePublicationStatusFilter.ALL), user);
    }

    List<FolderServerResourceExtract> shared = folders(GRANTEE).viewSharedWithMe(
        CedarResourceTypeUtil.getValidResourceTypesForRestCalls(), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, 10, 0, List.of("name"));
    assertEquals(List.of(CONSTRAINT), shared.stream().map(FolderServerResourceExtract::getId).toList());
    assertInstanceOf(FolderServerValueConstraintExtract.class, shared.get(0));

    FolderServiceSession outsider = folders(OUTSIDER);
    assertEquals(List.of(), outsider.viewAll(CedarResourceTypeUtil.getValidResourceTypesForRestCalls(),
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, 10, 0, List.of("name")));
    assertEquals(0L, outsider.viewAllCount(CedarResourceTypeUtil.getValidResourceTypesForRestCalls(),
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL));
    assertEquals(0L, outsider.viewSharedWithMeCount(CedarResourceTypeUtil.getValidResourceTypesForRestCalls(),
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL));
  }

  /**
   * The history of a value constraint lists its revisions as value-constraint extracts. A caller holding a
   * grant on the successor alone reads only that revision; the report layer redacts the rest.
   */
  @Test
  void theVersionHistoryListsTypedRevisionsAndFiltersThemByPermission() {
    FolderServiceSession folders = folders(OWNER);
    FolderServerValueConstraint first = valueConstraint(CONSTRAINT, "Specimen identifier");
    first.setPublicationStatus(BiboStatus.PUBLISHED.getValue());
    first.setVersion("1.2.2");
    folders.createResourceAsChildOfId(first, PARENT);
    FolderServerValueConstraint successor = valueConstraint(SUCCESSOR, "Specimen identifier");
    successor.setVersion("1.2.3");
    folders.createResourceAsChildOfId(successor, PARENT);
    run("""
        MATCH (s {_id:$successor}), (p {_id:$first}), (u:User {_id:$grantee})
        SET s.pav_previousVersion = $first
        CREATE (s)-[:PREVIOUSVERSION]->(p), (u)-[:VIEWER_ROLE]->(s)
        """, Map.of("successor", SUCCESSOR, "first", CONSTRAINT, "grantee", GRANTEE));
    CedarValueConstraintId successorId = CedarValueConstraintId.build(SUCCESSOR);

    List<FolderServerArtifactExtract> history = folders.getVersionHistory(successorId);
    assertEquals(List.of(SUCCESSOR, CONSTRAINT), history.stream().map(FolderServerArtifactExtract::getId).toList());
    history.forEach(revision -> assertInstanceOf(FolderServerValueConstraintExtract.class, revision));

    List<FolderServerArtifactExtract> readable = folders(GRANTEE).getVersionHistoryWithPermission(successorId);
    assertEquals(List.of(SUCCESSOR), readable.stream().map(FolderServerArtifactExtract::getId).toList());
    assertInstanceOf(FolderServerValueConstraintExtract.class, readable.get(0));
  }

  /**
   * The current-user report of a value constraint is typed and carries the caller's authority: the owner
   * reads and writes it, and an unrelated user does neither. No instance population
   * is offered for the type.
   */
  @Test
  void theCurrentUserReportIsTypedAndReflectsTheCallersAuthority() {
    folders(OWNER).createResourceAsChildOfId(valueConstraint(CONSTRAINT, "Specimen identifier"), PARENT);
    FileSystemResource resource = folders(OWNER).findResourceById(CedarValueConstraintId.build(CONSTRAINT));

    CurrentUserResourcePermissions owner = currentUserPermissions(OWNER, resource);
    assertTrue(owner.isCanRead());
    assertTrue(owner.isCanWrite());
    assertTrue(owner.isOwner());
    assertFalse(owner.isCanPopulate(), "a value constraint has no instances");
    assertTrue(owner.isCanManageOpenView());

    CurrentUserResourcePermissions viewer = currentUserPermissions(VIEWER, resource);
    assertTrue(viewer.isCanRead());
    assertFalse(viewer.isCanWrite());
    assertFalse(viewer.isCanManageOpenView());

    CurrentUserResourcePermissions outsider = currentUserPermissions(OUTSIDER, resource);
    assertFalse(outsider.isCanRead());
    assertFalse(outsider.isCanWrite());
  }

  /**
   * The count, the typed page and the page of chosen fields are three queries. Each takes the category and the
   * dates it is asked for, together and apart, and each lists the whole folder when it is asked for neither.
   */
  @Test
  void everyReadOfAFolderTakesTheCategoryAndTheModifiedDates() {
    seedMixedFolder();
    run("""
        MATCH (field {_id:$field}), (template {_id:$template}), (constraint {_id:$constraint})
        SET field.lastUpdatedOnTS = 100, template.lastUpdatedOnTS = 100, constraint.lastUpdatedOnTS = 300
        CREATE (top:Category {_id:$category})-[:CONTAINSCATEGORY]->(leaf:Category {_id:'vc-leaf'}),
          (top)-[:CONTAINSARTIFACT]->(template), (leaf)-[:CONTAINSARTIFACT]->(constraint)
        """, Map.of("field", FIELD, "template", TEMPLATE, "constraint", CONSTRAINT, "category", "vc-top"));
    var early = new ModifiedDateRange(null, 200_000L);

    assertFolder(null, ModifiedDateRange.ALL, List.of(FIELD, TEMPLATE, CONSTRAINT));
    assertFolder("vc-top", ModifiedDateRange.ALL, List.of(TEMPLATE, CONSTRAINT));
    assertFolder("vc-leaf", ModifiedDateRange.ALL, List.of(CONSTRAINT));
    assertFolder(null, early, List.of(FIELD, TEMPLATE));
    assertFolder("vc-top", early, List.of(TEMPLATE));
  }

  private void assertFolder(@Nullable String category, ModifiedDateRange modified, List<String> expected) {
    FolderServiceSession folders = folders(OWNER);
    NodeListRequest request = request(List.of(CedarResourceType.FIELD, CedarResourceType.TEMPLATE,
        CedarResourceType.VALUE_CONSTRAINT));
    request.setCategoryId(category);
    request.setModified(modified);
    String asked = category + " " + modified;
    assertEquals(expected.size(), folders.findFolderContentsCount(PARENT, request), asked);
    assertEquals(expected, folders.findFolderContentsExtract(PARENT, request).stream()
        .map(FolderServerResourceExtract::getId).toList(), asked);
    assertEquals(expected, folders.findFolderContentsExtractMap(PARENT, request, List.of("schema:name")).stream()
        .map(row -> row.get("@id")).toList(), asked);
  }

  /**
   * Typed listings select known type values, so a node of a type this build cannot read never reaches them.
   * Reads that do not filter by type, such as lookup by identifier and the store-wide inventory, refuse the
   * node rather than report it as absent or as a null row.
   */
  @Test
  void anUnreadableResourceTypeIsRefusedByUntypedReadsAndLeftOutOfTypedListings() {
    seedMixedFolder();
    String unknown = BASE + "future-kinds/one";
    run("""
        MATCH (parent {_id:$parent}), (owner:User {_id:$owner})
        CREATE (n:Artifact:FileSystemResource:Resource {_id:$id, resourceType:'future-kind', schema_name:'Zulu',
          schema_name_lower:'zulu', nodeSortOrder:2}), (parent)-[:CONTAINS]->(n), (owner)-[:OWNS]->(n)
        """, Map.of("parent", PARENT.getId(), "owner", OWNER, "id", unknown));
    FolderServiceSession folders = folders(OWNER);

    assertThrows(IllegalStateException.class,
        () -> folders.findResourceById(org.metadatacenter.id.CedarUntypedFilesystemResourceId.build(unknown)));
    assertThrows(IllegalStateException.class, () -> folders.findAllNodes(50, 0, List.of("name")));
    assertEquals(Map.of(CHILD_FOLDER, FolderServerFolderExtract.class, FIELD, FolderServerFieldExtract.class,
            TEMPLATE, FolderServerTemplateExtract.class, CONSTRAINT, FolderServerValueConstraintExtract.class),
        listing(folders, CedarResourceTypeUtil.getValidResourceTypesForRestCalls()));
    assertEquals(4L, count(folders, CedarResourceTypeUtil.getValidResourceTypesForRestCalls()));
  }

  private void seedMixedFolder() {
    FolderServiceSession folders = folders(OWNER);
    FolderServerField field = new FolderServerField();
    initialize(field, FIELD, "Alpha field");
    FolderServerTemplate template = new FolderServerTemplate();
    initialize(template, TEMPLATE, "Bravo template");
    folders.createResourceAsChildOfId(field, PARENT);
    folders.createResourceAsChildOfId(template, PARENT);
    folders.createResourceAsChildOfId(valueConstraint(CONSTRAINT, "Charlie constraint"), PARENT);
    run("""
        MATCH (parent {_id:$parent}), (owner:User {_id:$owner})
        CREATE (child:Folder:FileSystemResource:Resource {_id:$child, resourceType:'folder', schema_name:'Delta',
          schema_name_lower:'delta', nodeSortOrder:1}), (parent)-[:CONTAINS]->(child), (owner)-[:OWNS]->(child)
        """, Map.of("parent", PARENT.getId(), "owner", OWNER, "child", CHILD_FOLDER));
  }

  private Map<String, Class<?>> listing(FolderServiceSession folders, List<CedarResourceType> types) {
    Map<String, Class<?>> classes = new LinkedHashMap<>();
    for (FolderServerResourceExtract extract : folders.findFolderContentsExtract(PARENT, request(types))) {
      assertNotNull(extract, "a listing never carries a null row");
      classes.put(extract.getId(), extract.getClass());
    }
    return classes;
  }

  private long count(FolderServiceSession folders, List<CedarResourceType> types) {
    return folders.findFolderContentsCount(PARENT, request(types));
  }

  private static NodeListRequest request(List<CedarResourceType> types) {
    NodeListRequest request = new NodeListRequest();
    request.setResourceTypes(types);
    request.setVersion(ResourceVersionFilter.ALL);
    request.setPublicationStatus(ResourcePublicationStatusFilter.ALL);
    request.setLimit(10);
    request.setOffset(0);
    request.setSort(List.of("name"));
    return request;
  }

  private CurrentUserResourcePermissions currentUserPermissions(String userId, FileSystemResource resource) {
    CedarUser user = user(userId);
    ResourcePermissionServiceSession permissions =
        Neo4JUserSessionResourcePermissionService.get(config, proxies, user, null, null);
    VersionServiceSession versions = Neo4JUserSessionVersionService.get(config, proxies, user, null, null);
    FolderServerResourceCurrentUserReport report = FolderServerResourceCurrentUserReport.fromResource(resource);
    assertInstanceOf(FolderServerValueConstraintCurrentUserReport.class, report);
    CurrentUserPermissionUpdaterForGraphDbResource.get(permissions, versions, report)
        .update(report.getCurrentUserPermissions());
    return report.getCurrentUserPermissions();
  }

  private FolderServiceSession folders(String userId) {
    return Neo4JUserSessionFolderService.get(config, proxies, user(userId), null, null);
  }

  private static CedarUser user(String id) {
    CedarUser user = new CedarUser();
    user.setId(id);
    return user;
  }

  private static FolderServerValueConstraint valueConstraint(String id, String name) {
    FolderServerValueConstraint constraint = new FolderServerValueConstraint();
    initialize(constraint, id, name);
    return constraint;
  }

  private static void initialize(FolderServerSchemaArtifact artifact, String id, String name) {
    artifact.setId(id);
    artifact.setName(name);
    artifact.setDescription(name + " description");
    artifact.setVersion("0.0.1");
    artifact.setPublicationStatus(BiboStatus.DRAFT.getValue());
    artifact.setLatestVersion(true);
    artifact.setLatestDraftVersion(true);
    artifact.setLatestPublishedVersion(false);
  }

  private void run(String query, Map<String, Object> parameters) {
    try (var session = driver.session()) {
      session.run(query, parameters).consume();
    }
  }
}
