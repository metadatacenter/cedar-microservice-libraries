package org.metadatacenter.server.neo4j.cypher.query;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.model.request.ModifiedDateRange;
import org.metadatacenter.server.neo4j.CypherQueryWithParameters;
import org.metadatacenter.server.neo4j.ScratchNeo4j;
import org.metadatacenter.server.neo4j.parameter.CypherParameters;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Record;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("integration")
class CypherPermissionQueryEquivalenceTest {

  private static final String RESOURCE_ID = "resource-special-nested";
  private static final String ROOT_NAME = "CEDAR";

  private static Driver driver;

  /**
   * The fixture is seeded once for the whole class and never cleared, and the unrestricted lookups
   * and counts read every matching node. The shared graph is therefore blanked before seeding, so
   * nothing another class left behind can reach them.
   */
  @BeforeAll
  static void startGraph() {
    ScratchNeo4j.blank();
    driver = GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none());
    try (var session = driver.session()) {
      session.run("""
          CREATE (owner:User:Resource {_id: 'user-owner'})
          CREATE (viewer:User:Resource {_id: 'user-viewer'})
          CREATE (editor:User:Resource {_id: 'user-editor'})
          CREATE (manager:User:Resource {_id: 'user-manager'})
          CREATE (overlap:User:Resource {_id: 'user-overlap'})
          CREATE (outsider:User:Resource {_id: 'user-outsider'})
          CREATE (otherOwner:User:Resource {_id: 'user-other-owner'})
          CREATE (group:Group:Resource {_id: 'group-shared'})
          CREATE (canonicalViewer:User:Resource {_id: 'user-canonical-viewer'})
          CREATE (canonicalManager:User:Resource {_id: 'user-canonical-manager'})
          CREATE (canonicalViewerMember:User:Resource {_id: 'user-canonical-viewer-member'})
          CREATE (canonicalManagerMember:User:Resource {_id: 'user-canonical-manager-member'})
          CREATE (canonicalViewerGroup:Group:Resource {_id: 'group-canonical-viewer'})
          CREATE (canonicalManagerGroup:Group:Resource {_id: 'group-canonical-manager'})
          CREATE (root:Folder:FileSystemResource:Resource {
            _id: 'folder-root', schema_name: 'CEDAR', schema_name_lower: 'cedar',
            nodeSortOrder: 1, isRoot: true, isOpen: true})
          CREATE (shared:Folder:FileSystemResource:Resource {
            _id: 'folder-shared', schema_name: 'Shared', schema_name_lower: 'shared',
            nodeSortOrder: 1, isOpen: true})
          CREATE (nested:Folder:FileSystemResource:Resource {
            _id: 'folder-nested', schema_name: 'Nested', schema_name_lower: 'nested',
            nodeSortOrder: 1})
          CREATE (specialDirect:Folder:FileSystemResource:Resource {
            _id: 'resource-special-direct', schema_name: 'Direct special',
            schema_name_lower: 'direct special', nodeSortOrder: 1, specialFolder: 'direct'})
          CREATE (specialNested:Folder:FileSystemResource:Resource {
            _id: 'resource-special-nested', schema_name: 'Nested special',
            schema_name_lower: 'nested special', nodeSortOrder: 1, specialFolder: 'nested'})
          CREATE (privateRoot:Folder:FileSystemResource:Resource {
            _id: 'folder-private', schema_name: 'Private', schema_name_lower: 'private',
            nodeSortOrder: 1})
          CREATE (privateSpecial:Folder:FileSystemResource:Resource {
            _id: 'resource-special-private', schema_name: 'Private special',
            schema_name_lower: 'private special', nodeSortOrder: 1, specialFolder: 'private'})
          CREATE (root)-[:CONTAINS]->(shared)
          CREATE (shared)-[:CONTAINS]->(nested)
          CREATE (shared)-[:CONTAINS]->(specialDirect)
          CREATE (nested)-[:CONTAINS]->(specialNested)
          CREATE (root)-[:CONTAINS]->(privateRoot)
          CREATE (privateRoot)-[:CONTAINS]->(privateSpecial)
          CREATE (owner)-[:OWNS]->(shared)
          CREATE (otherOwner)-[:OWNS]->(privateRoot)
          CREATE (viewer)-[:VIEWER_ROLE]->(shared)
          CREATE (editor)-[:EDITOR_ROLE]->(shared)
          CREATE (manager)-[:MANAGER_ROLE]->(shared)
          CREATE (overlap)-[:OWNS]->(shared)
          CREATE (overlap)-[:VIEWER_ROLE]->(shared)
          CREATE (overlap)-[:MEMBEROF]->(group)
          CREATE (group)-[:VIEWER_ROLE]->(root)
          CREATE (group)-[:VIEWER_ROLE]->(shared)
          CREATE (canonicalViewer)-[:VIEWER_ROLE]->(shared)
          CREATE (canonicalManager)-[:MANAGER_ROLE]->(shared)
          CREATE (canonicalViewerMember)-[:MEMBEROF]->(canonicalViewerGroup)
          CREATE (canonicalManagerMember)-[:MEMBEROF]->(canonicalManagerGroup)
          CREATE (canonicalViewerGroup)-[:VIEWER_ROLE]->(shared)
          CREATE (canonicalManagerGroup)-[:MANAGER_ROLE]->(shared)
          """).consume();
    }
  }

  @AfterAll
  static void stopGraph() {
    if (driver != null) {
      driver.close();
    }
  }

  @Test
  void modifiedDatesFilterBeforePaginationAndCountWithInclusiveStartExclusiveEnd() {
    try (var session = driver.session()) {
      session.run("""
          CREATE (parent:Folder {_id: 'date-parent'})
          WITH parent
          UNWIND range(0, 5) AS i
          CREATE (child:Resource:FileSystemResource:Template {
            _id: 'date-' + toString(i), schema_name_lower: toString(i),
            resourceType: 'template', lastUpdatedOnTS: i * 100, everybodyPermission: 'read'})
          CREATE (parent)-[:CONTAINS]->(child)
          """).consume();
    }
    var range = new ModifiedDateRange(100_000L, 400_000L);
    var dateParams = new CypherParameters();
    ModifiedDateConditions.parameters(dateParams, range);
    Map<String, Object> params = new java.util.HashMap<>(dateParams.asMap());
    params.putAll(Map.of("folderId", "date-parent", "resourceTypeList", List.of("template"), "offset", 1, "limit", 1));
    assertEquals(List.of("date-2"), nodeIds(CypherQueryBuilderFolderContent.getFolderContentsFilteredLookupQuery(
        List.of("name"), null, null, range, null), params, "child"));
    assertEquals(3L, firstLongOrMinusOne(CypherQueryBuilderFolderContent.getFolderContentsFilteredCountQuery(null, null, range, null), params));
    assertEquals(List.of("date-2"), nodeIds(CypherQueryBuilderFilesystemResource.getSharedWithEverybodyLookupQuery(
        null, null, List.of("name"), range), params, "resource"));
    assertEquals(3L, firstLongOrMinusOne(CypherQueryBuilderFilesystemResource.getSharedWithEverybodyCountQuery(null, null, range), params));
    assertEquals(List.of("date-2"), nodeIds(CypherQueryBuilderResource.getAllLookupQuery(null, null, List.of("name"), false, range), params, "resource"));
    assertEquals(3L, firstLongOrMinusOne(CypherQueryBuilderResource.getAllCountQuery(null, null, false, range), params));
  }

  /**
   * A category lists the artifacts in it and in every category beneath it, once each, and no folder. The count the
   * footer shows is of the same artifacts, and a date range narrows both further.
   */
  @Test
  void aCategoryFiltersFolderContentsByItsWholeSubtreeBeforePaginationAndCount() {
    try (var session = driver.session()) {
      session.run("""
          CREATE (parent:Folder {_id: 'category-parent'}), (elsewhere:Folder {_id: 'category-elsewhere'}),
            (top:Category {_id: 'category-top'}), (middle:Category {_id: 'category-middle'}),
            (leaf:Category {_id: 'category-leaf'}), (other:Category {_id: 'category-other'}),
            (empty:Category {_id: 'category-empty'}),
            (top)-[:CONTAINSCATEGORY]->(middle), (middle)-[:CONTAINSCATEGORY]->(leaf),
            (parent)-[:CONTAINS]->(:Folder {_id: 'category-folder', schema_name_lower: 'a', resourceType: 'folder'}),
            (parent)-[:CONTAINS]->(:Template {_id: 'category-none', schema_name_lower: 'b', resourceType: 'template'}),
            (parent)-[:CONTAINS]->(direct:Template {_id: 'category-direct', schema_name_lower: 'c',
              resourceType: 'template', lastUpdatedOnTS: 100}),
            (parent)-[:CONTAINS]->(both:Template {_id: 'category-both', schema_name_lower: 'd',
              resourceType: 'template', lastUpdatedOnTS: 200}),
            (parent)-[:CONTAINS]->(deep:Field {_id: 'category-deep', schema_name_lower: 'e',
              resourceType: 'field', lastUpdatedOnTS: 300}),
            (parent)-[:CONTAINS]->(apart:Field {_id: 'category-apart', schema_name_lower: 'f', resourceType: 'field'}),
            (elsewhere)-[:CONTAINS]->(away:Template {_id: 'category-away', schema_name_lower: 'g',
              resourceType: 'template'}),
            (top)-[:CONTAINSARTIFACT]->(direct), (top)-[:CONTAINSARTIFACT]->(both),
            (leaf)-[:CONTAINSARTIFACT]->(both), (leaf)-[:CONTAINSARTIFACT]->(deep),
            (other)-[:CONTAINSARTIFACT]->(apart), (top)-[:CONTAINSARTIFACT]->(away)
          """).consume();
    }
    assertCategoryContents("category-top", ModifiedDateRange.ALL, List.of("category-direct", "category-both", "category-deep"));
    assertCategoryContents("category-middle", ModifiedDateRange.ALL, List.of("category-both", "category-deep"));
    assertCategoryContents("category-other", ModifiedDateRange.ALL, List.of("category-apart"));
    assertCategoryContents("category-empty", ModifiedDateRange.ALL, List.of());
    assertCategoryContents("category-unknown", ModifiedDateRange.ALL, List.of());
    assertCategoryContents("category-top", new ModifiedDateRange(200_000L, null), List.of("category-both", "category-deep"));
  }

  private static void assertCategoryContents(String category, ModifiedDateRange range, List<String> expected) {
    var dates = new CypherParameters();
    ModifiedDateConditions.parameters(dates, range);
    Map<String, Object> params = new java.util.HashMap<>(dates.asMap());
    params.putAll(Map.of("folderId", "category-parent", "categoryId", category, "limit", 1,
        "resourceTypeList", List.of("folder", "template", "field")));
    String query = CypherQueryBuilderFolderContent.getFolderContentsFilteredLookupQuery(List.of("name"), null, null, range, category);
    for (int offset = 0; offset <= expected.size(); offset++) {
      params.put("offset", offset);
      assertEquals(offset < expected.size() ? List.of(expected.get(offset)) : List.of(), nodeIds(query, params, "child"),
          category + " at " + offset);
    }
    assertEquals((long) expected.size(), firstLongOrMinusOne(
        CypherQueryBuilderFolderContent.getFolderContentsFilteredCountQuery(null, null, range, category), params), category);
  }

  @Test
  void folderContentsSortAcrossResourceTypesBeforePagination() {
    try (var session = driver.session()) {
      session.run("""
          CREATE (parent:Folder {_id: 'sort-parent'})
          CREATE (a:Template {_id: 'sort-a', schema_name_lower: 'alpha', resourceType: 'template', nodeSortOrder: 2})
          CREATE (b:Folder {_id: 'sort-b', schema_name_lower: 'bravo', resourceType: 'folder', nodeSortOrder: 1})
          CREATE (c:Template {_id: 'sort-c', schema_name_lower: 'charlie', resourceType: 'template', nodeSortOrder: 2})
          CREATE (d:Folder {_id: 'sort-d', schema_name_lower: 'delta', resourceType: 'folder', nodeSortOrder: 1})
          CREATE (parent)-[:CONTAINS]->(a)
          CREATE (parent)-[:CONTAINS]->(b)
          CREATE (parent)-[:CONTAINS]->(c)
          CREATE (parent)-[:CONTAINS]->(d)
          """).consume();
    }
    for (String sort : List.of("name", "-name", "foldersFirst,name", "foldersFirst,-name")) {
      String query = CypherQueryBuilderFolderContent.getFolderContentsFilteredLookupQuery(
          List.of(sort.split(",")), null, null);
      List<String> expected = switch (sort) {
        case "name" -> List.of("sort-a", "sort-b", "sort-c", "sort-d");
        case "-name" -> List.of("sort-d", "sort-c", "sort-b", "sort-a");
        case "foldersFirst,name" -> List.of("sort-b", "sort-d", "sort-a", "sort-c");
        default -> List.of("sort-d", "sort-b", "sort-c", "sort-a");
      };
      for (int offset = 0; offset < 4; offset += 2) {
        assertEquals(expected.subList(offset, offset + 2), nodeIds(query,
            Map.of("folderId", "sort-parent", "resourceTypeList", List.of("folder", "template"),
                "offset", offset, "limit", 2), "child"));
      }
    }
  }

  @Test
  void specialFolderLookupAndCountPreserveVisibleResourceSets() {
    for (String userId : List.of("user-owner", "user-viewer", "user-editor", "user-manager",
        "user-overlap", "user-outsider")) {
      Map<String, Object> parameters = Map.of("userId", userId, "offset", 0, "limit", 100);
      List<String> oldIds = nodeIds(oldSpecialFoldersLookup(), parameters, "resource");
      List<String> newIds = nodeIds(
          CypherQueryBuilderResource.getSpecialFoldersLookupQuery(List.of("name"), true),
          parameters, "resource");

      assertEquals(oldIds, newIds, userId);
      long oldCount = firstLongOrMinusOne(oldSpecialFoldersCount(), Map.of("userId", userId));
      long newCount = firstLongOrMinusOne(
          CypherQueryBuilderResource.getSpecialFoldersCountQuery(true), Map.of("userId", userId));
      assertEquals(newIds.size(), newCount, userId + " lookup/count agreement");
      // The fixture reaches user-overlap's special folders by more than one path. On the Neo4j 5.3
      // harness the old count exceeded the new one for that user. On Neo4j 5.26, the release the
      // deployments run, the two counts agree for every user.
      assertEquals(oldCount, newCount, userId);
    }

    Map<String, Object> unrestricted = Map.of("offset", 0, "limit", 100);
    assertEquals(nodeIds(oldSpecialFoldersLookupUnrestricted(), unrestricted, "resource"),
        nodeIds(CypherQueryBuilderResource.getSpecialFoldersLookupQuery(List.of("name"), false),
            unrestricted, "resource"));
    assertEquals(firstLongOrMinusOne(oldSpecialFoldersCountUnrestricted(), Map.of()),
        firstLongOrMinusOne(CypherQueryBuilderResource.getSpecialFoldersCountQuery(false), Map.of()));
  }

  /**
   * The listing behind a search with no term walks down from the caller rather than testing every
   * resource in the store against a path from the caller. Both forms list the same resources in the
   * same order, for every caller, under every version and publication filter, on every page.
   */
  @Test
  void viewAllLookupListsWhatTheStoreWideFormListed() {
    try (var session = driver.session()) {
      session.run("""
          MATCH (shared {_id: 'folder-shared'}), (nested {_id: 'folder-nested'}),
                (privateRoot {_id: 'folder-private'}), (root {_id: 'folder-root'})
          WITH [shared, nested, privateRoot, root] AS parents
          UNWIND range(0, 11) AS i
          WITH parents[i % 4] AS parent, i
          CREATE (t:Resource:FileSystemResource:Artifact:Element {
            _id: 'view-all-' + toString(i), schema_name: 'View all ' + toString(i),
            schema_name_lower: 'view all ' + toString(i), resourceType: 'element',
            lastUpdatedOnTS: (i % 5) * 100, bibo_status: CASE WHEN i % 2 = 0 THEN 'bibo:draft' ELSE 'bibo:published' END,
            isLatestVersion: i % 3 <> 0, isLatestDraftVersion: i % 2 = 0, isLatestPublishedVersion: i % 2 = 1})
          CREATE (parent)-[:CONTAINS]->(t)
          """).consume();
      session.run("""
          MATCH (overlap {_id: 'user-overlap'}), (t {_id: 'view-all-3'})
          CREATE (overlap)-[:OWNS]->(t)
          """).consume();
    }
    List<String> users = List.of("user-owner", "user-viewer", "user-editor", "user-manager", "user-overlap",
        "user-outsider", "user-other-owner", "user-canonical-viewer-member", "user-canonical-manager");
    for (ResourceVersionFilter version : ResourceVersionFilter.values()) {
      for (ResourcePublicationStatusFilter status : ResourcePublicationStatusFilter.values()) {
        for (String sort : List.of("-lastUpdatedOnTS", "name")) {
          String current = CypherQueryBuilderResource.getAllLookupQuery(version, status, List.of(sort), true);
          String storeWide = storeWideViewAllLookup(version, status, List.of(sort));
          for (String userId : users) {
            for (int offset : List.of(0, 2, 5)) {
              Map<String, Object> parameters = Map.of("userId", userId, "resourceTypeList", List.of("element", "folder"),
                  "publicationStatus", status == ResourcePublicationStatusFilter.DRAFT ? "bibo:draft" : "bibo:published",
                  "offset", offset, "limit", 4);
              assertEquals(nodeIds(storeWide, parameters, "resource"), nodeIds(current, parameters, "resource"),
                  userId + " " + version + " " + status + " " + sort + " offset " + offset);
            }
          }
        }
      }
    }
    assertFalse(nodeIds(CypherQueryBuilderResource.getAllLookupQuery(ResourceVersionFilter.ALL,
            ResourcePublicationStatusFilter.ALL, List.of("name"), true),
        Map.of("userId", "user-owner", "resourceTypeList", List.of("element"), "offset", 0, "limit", 100), "resource")
        .isEmpty(), "the fixture lists nothing for the owner");
  }

  /**
   * The permission check walks up from each resource to its owner and to whoever holds a role on it or
   * on a folder above it. It passes the same resources the path from the user passed, for every user,
   * and a search for a template's instances and its count list the same instances.
   */
  @Test
  void upwardPermissionCheckPassesWhatThePathFromTheUserPassed() {
    try (var session = driver.session()) {
      session.run("""
          MATCH (shared {_id: 'folder-shared'}), (nested {_id: 'folder-nested'}),
                (privateRoot {_id: 'folder-private'}), (root {_id: 'folder-root'})
          WITH [shared, nested, privateRoot, root] AS parents
          UNWIND range(0, 7) AS i
          WITH parents[i % 4] AS parent, i
          CREATE (n:Resource:FileSystemResource:Artifact:Instance {
            _id: 'based-on-' + toString(i), schema_name_lower: 'based on ' + toString(i),
            resourceType: 'instance', schema_isBasedOn: 'template-based-on', lastUpdatedOnTS: i})
          CREATE (parent)-[:CONTAINS]->(n)
          """).consume();
    }
    String upward = "MATCH (user:User {_id: $userId}) MATCH (resource:Resource) WHERE resource._id IS NOT NULL"
        + AbstractCypherQueryBuilder.getResourcePermissionConditions(" AND ", "resource")
        + " RETURN resource ORDER BY resource._id";
    String fromUser = "MATCH (user:User {_id: $userId}) MATCH (resource:Resource) WHERE resource._id IS NOT NULL AND "
        + pathFromUserPermission("resource") + " RETURN resource ORDER BY resource._id";
    List<String> users = strings("MATCH (u:User) RETURN u._id ORDER BY u._id", Map.of());
    String oldBasedOn = CypherQueryBuilderResource.getSearchIsBasedOnLookupQuery(List.of("name"), true)
        .replace(AbstractCypherQueryBuilder.getResourcePermissionConditions(" AND ", "resource"),
            " AND " + pathFromUserPermission("resource"));
    boolean someoneReadsAnInstance = false;
    for (String userId : users) {
      List<String> passed = nodeIds(upward, Map.of("userId", userId), "resource");
      assertEquals(nodeIds(fromUser, Map.of("userId", userId), "resource"), passed, userId);
      Map<String, Object> basedOn = Map.of("userId", userId, "resourceTypeList", List.of("instance"),
          "isBasedOn", "template-based-on", "offset", 0, "limit", 100);
      List<String> instances = nodeIds(CypherQueryBuilderResource.getSearchIsBasedOnLookupQuery(List.of("name"), true),
          basedOn, "resource");
      assertEquals(nodeIds(oldBasedOn, basedOn, "resource"), instances, userId + " instances");
      assertEquals(instances.size(), firstLongOrMinusOne(CypherQueryBuilderResource.getSearchIsBasedOnCountQuery(true),
          basedOn), userId + " instance count");
      someoneReadsAnInstance |= !instances.isEmpty();
    }
    assertTrue(users.size() > 10, users.toString());
    assertTrue(someoneReadsAnInstance, "no user reads an instance of the fixture's template");
  }

  /** The permission check as it was written before it walked up from the resource. */
  private static String pathFromUserPermission(String nodeAlias) {
    return "((user)-[:OWNS]->()-[:CONTAINS*0..]->(" + nodeAlias + ")"
        + " OR (user)-[:MEMBEROF*0..1]->()-[:VIEWER_ROLE|EDITOR_ROLE|MANAGER_ROLE]->()"
        + "-[:CONTAINS*0..]->(" + nodeAlias + "))";
  }

  /** The listing as it was built before it walked down from the caller. */
  private static String storeWideViewAllLookup(ResourceVersionFilter version, ResourcePublicationStatusFilter status,
                                               List<String> sortList) {
    StringBuilder sb = new StringBuilder();
    sb.append(" MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.USER_ID>}})");
    sb.append(" MATCH (resource:<LABEL.RESOURCE>)");
    sb.append(" WHERE resource.<PROP.RESOURCE_TYPE> in $resourceTypeList");
    sb.append(" AND resource.<PROP.IS_USER_HOME> IS NULL ");
    sb.append(" AND ").append(pathFromUserPermission("resource"));
    if (version != ResourceVersionFilter.ALL) {
      sb.append(AbstractCypherQueryBuilder.getVersionConditions(version, " AND ", "resource"));
    }
    if (status != ResourcePublicationStatusFilter.ALL) {
      sb.append(AbstractCypherQueryBuilder.getPublicationStatusConditions(" AND ", "resource"));
    }
    sb.append(" RETURN resource ORDER BY ").append(AbstractCypherQueryBuilder.getOrderByExpression("resource", sortList));
    sb.append(", resource.<PROP.ID> SKIP $offset LIMIT $limit");
    return sb.toString();
  }

  @Test
  void batchAccessPreservesStrongestInheritedRolesOwnershipAndMissingUsers() {
    var expectedRoles = Map.ofEntries(
        Map.entry("user-owner", 3), Map.entry("user-viewer", 1), Map.entry("user-editor", 2),
        Map.entry("user-manager", 3), Map.entry("user-overlap", 3), Map.entry("user-outsider", 0),
        Map.entry("user-canonical-viewer", 1), Map.entry("user-canonical-viewer-member", 1),
        Map.entry("user-canonical-manager", 3), Map.entry("user-canonical-manager-member", 3),
        Map.entry("user-absent", 0));
    for (var expected : expectedRoles.entrySet()) {
      var rows = records(CypherQueryBuilderFilesystemResourcePermission.getResourceAccess(),
          Map.of("userId", expected.getKey(), "idList",
              List.of("folder-shared", RESOURCE_ID, "folder-root", "absent")));
      var byId = rows.stream().collect(java.util.stream.Collectors.toMap(r -> r.get("id").asString(), r -> r));
      assertEquals(java.util.Set.of("folder-shared", RESOURCE_ID, "folder-root"), byId.keySet(),
          "a missing user must not make existing resources look deleted");
      assertEquals(expected.getValue().intValue(), byId.get(RESOURCE_ID).get("role").asInt(), expected.getKey());
      assertFalse(byId.get(RESOURCE_ID).get("owner").asBoolean(), "ancestor ownership is a manager role");
      assertEquals(java.util.Set.of("user-owner", "user-overlap").contains(expected.getKey()),
          byId.get("folder-shared").get("owner").asBoolean());
      assertTrue(byId.get("folder-root").get("protectedFolder").asBoolean());
      assertFalse(byId.get("folder-shared").get("protectedFolder").asBoolean());
    }
    assertTrue(records(CypherQueryBuilderFilesystemResourcePermission.getResourceAccess(),
        Map.of("userId", "user-owner", "idList", List.of())).isEmpty());
  }

  @Test
  void identifierCursorDoesNotSkipAnUnseenNodeWhenAnEarlierNodeIsDeleted() {
    try (var session = driver.session()) {
      session.run("CREATE INDEX cursor_resource_id IF NOT EXISTS FOR (r:FileSystemResource) ON (r._id)").consume();
      session.run("CALL db.awaitIndexes()").consume();
      session.run("UNWIND range(0, 9) AS i CREATE (:FileSystemResource {_id:'zz-cursor-' + toString(i)})").consume();
      String query = CypherQueryBuilderFilesystemResource.getAllResourcesAfterQuery();
      assertEquals(List.of("zz-cursor-0", "zz-cursor-1", "zz-cursor-2"),
          nodeIds(query, Map.of("_id", "zz-cursor-", "limit", 3), "resource"));
      session.run("MATCH (r:FileSystemResource {_id:'zz-cursor-0'}) DELETE r").consume();
      session.run("CREATE (:FileSystemResource {_id:'zz-cursor-1-new'}), (:FileSystemResource {_id:'zz-cursor-3-new'})").consume();
      assertEquals(List.of("zz-cursor-3", "zz-cursor-3-new", "zz-cursor-4"),
          nodeIds(query, Map.of("_id", "zz-cursor-2", "limit", 3), "resource"));
      assertEquals(List.of("zz-cursor-8", "zz-cursor-9"),
          nodeIds(query, Map.of("_id", "zz-cursor-7", "limit", 3), "resource"));
      assertTrue(nodeIds(query, Map.of("_id", "zz-cursor-9", "limit", 3), "resource").isEmpty());
    }
  }

  @Test
  void roleChecksPreserveExistenceAcrossOwnershipAndEveryGrantStrength() {
    assertRoleEquivalent("user-owner", "VIEWER");
    assertRoleEquivalent("user-owner", "EDITOR");
    assertRoleEquivalent("user-owner", "MANAGER");
    assertRoleEquivalent("user-viewer", "VIEWER");
    assertRoleEquivalent("user-viewer", "EDITOR");
    assertRoleEquivalent("user-editor", "EDITOR");
    assertRoleEquivalent("user-manager", "MANAGER");
    assertRoleEquivalent("user-overlap", "VIEWER");
    assertRoleEquivalent("user-outsider", "VIEWER");
  }

  /**
   * The role checks accept the canonical VIEWER_ROLE, EDITOR_ROLE and MANAGER_ROLE labels. Each
   * row names one user and the answer each production role query must give for them. The canonical
   * grants are held both directly and through a group.
   */
  @Test
  void roleChecksAnswerEveryGrantLabelHeldDirectlyOrThroughAGroup() {
    assertRoles("user-canonical-viewer", true, false, false);
    assertRoles("user-canonical-viewer-member", true, false, false);
    assertRoles("user-canonical-manager", true, true, true);
    assertRoles("user-canonical-manager-member", true, true, true);
    assertRoles("user-viewer", true, false, false);
    assertRoles("user-editor", true, true, false);
    assertRoles("user-manager", true, true, true);
    assertRoles("user-owner", true, true, true);
    assertRoles("user-outsider", false, false, false);
  }

  @Test
  void combinedMaterializationPreservesStrongestRolesForOwnersUsersAndGroupMembers() {
    try (var session = driver.session()) {
      session.run("""
          CREATE (root:FileSystemResource {_id:'matrix-root'})-[:CONTAINS]->
            (:FileSystemResource {_id:'matrix-child'})
          CREATE (:User {_id:'matrix-owner'})-[:OWNS]->(root)
          """).consume();
      for (String role : List.of("VIEWER_ROLE", "EDITOR_ROLE", "MANAGER_ROLE")) {
        session.run("MATCH (root {_id:'matrix-root'}) "
            + "CREATE (:User {_id:$user})-[:" + role + "]->(root) "
            + "CREATE (:User {_id:$member})-[:MEMBEROF]->(g:Group {_id:$group}) "
            + "CREATE (g)-[:" + role + "]->(root)",
            Map.of("user", "matrix-user-" + role, "member", "matrix-member-" + role,
                "group", "matrix-group-" + role)).consume();
      }
      session.run("MATCH (u:User {_id:'matrix-user-VIEWER_ROLE'}), (r {_id:'matrix-child'}) "
          + "CREATE (u)-[:MANAGER_ROLE]->(r)").consume();
    }
    for (String target : List.of(RESOURCE_ID, "resource-special-private", "matrix-child", "absent")) {
      Map<String, Integer> expected = new java.util.HashMap<>();
      var labels = List.of("VIEWER_ROLE", "EDITOR_ROLE", "MANAGER_ROLE");
      for (int strength = 0; strength < labels.size(); strength++) {
        for (String id : strings(oldTransitiveUsers(labels.get(strength)), Map.of("fsResourceId", target))) {
          expected.merge("user:" + id, strength, Math::max);
        }
        for (String id : strings(oldTransitiveGroups(labels.get(strength)), Map.of("fsResourceId", target))) {
          expected.merge("group:" + id, strength, Math::max);
        }
      }
      Map<String, Integer> actual = new java.util.HashMap<>();
      for (var row : records(CypherQueryBuilderFilesystemResourcePermission.getMaterializedNamedRoles(),
          Map.of("fsResourceId", target))) {
          int strength = switch (row.get("role").asString()) {
            case "VIEWER_ROLE" -> 0;
            case "EDITOR_ROLE" -> 1;
            default -> 2;
          };
          actual.merge((row.get("isGroup").asBoolean() ? "group:" : "user:")
              + row.get("id").asString(), strength, Math::max);
      }
      assertEquals(expected, actual, target);
    }
  }

  @Test
  void implicitOpenCheckPreservesBooleanMeaningWhileCollapsingMatchingPaths() {
    Map<String, Object> openParameters = Map.of("name", ROOT_NAME, "_id", RESOURCE_ID);
    int oldOpenRows = rowCount(oldImplicitOpen(), openParameters);
    int newOpenRows = rowCount(CypherQueryBuilderFilesystemResource.isFileSystemResourceOpenImplicitly(),
        openParameters);

    assertEquals(1, newOpenRows);
    assertTrue(oldOpenRows > newOpenRows,
        "the fixture must exercise multiple matching paths collapsed by EXISTS");
    assertEquals(oldOpenRows > 0, newOpenRows > 0);

    Map<String, Object> closedParameters = Map.of(
        "name", "Private", "_id", "resource-special-private");
    assertFalse(rowCount(oldImplicitOpen(), closedParameters) > 0);
    assertEquals(rowCount(oldImplicitOpen(), closedParameters),
        rowCount(CypherQueryBuilderFilesystemResource.isFileSystemResourceOpenImplicitly(),
            closedParameters));
  }

  private static void assertRoleEquivalent(String userId, String role) {
    String labels = switch (role) {
      case "VIEWER" -> "VIEWER_ROLE|EDITOR_ROLE|MANAGER_ROLE";
      case "EDITOR" -> "EDITOR_ROLE|MANAGER_ROLE";
      case "MANAGER" -> "MANAGER_ROLE";
      default -> throw new IllegalArgumentException(role);
    };
    String replacement = switch (role) {
      case "VIEWER" -> CypherQueryBuilderFilesystemResourcePermission
          .userHasViewerRoleOnFilesystemResource();
      case "EDITOR" -> CypherQueryBuilderFilesystemResourcePermission
          .userHasEditorRoleOnFilesystemResource();
      case "MANAGER" -> CypherQueryBuilderFilesystemResourcePermission
          .userHasManagerRoleOnFilesystemResource();
      default -> throw new IllegalArgumentException(role);
    };
    Map<String, Object> parameters = Map.of("userId", userId, "fsResourceId", RESOURCE_ID);
    assertEquals(rowCount(oldRoleCheck(labels), parameters) > 0,
        rowCount(replacement, parameters) > 0, userId + " " + role);
  }

  private static void assertRoles(String userId, boolean viewer, boolean editor, boolean manager) {
    Map<String, Object> parameters = Map.of("userId", userId, "fsResourceId", RESOURCE_ID);
    assertEquals(viewer, rowCount(CypherQueryBuilderFilesystemResourcePermission
        .userHasViewerRoleOnFilesystemResource(), parameters) > 0, userId + " VIEWER");
    assertEquals(editor, rowCount(CypherQueryBuilderFilesystemResourcePermission
        .userHasEditorRoleOnFilesystemResource(), parameters) > 0, userId + " EDITOR");
    assertEquals(manager, rowCount(CypherQueryBuilderFilesystemResourcePermission
        .userHasManagerRoleOnFilesystemResource(), parameters) > 0, userId + " MANAGER");
  }

  private static List<String> nodeIds(String template, Map<String, Object> parameters, String alias) {
    return records(template, parameters).stream()
        .map(record -> record.get(alias).asNode().get("_id").asString())
        .toList();
  }

  private static List<String> strings(String template, Map<String, Object> parameters) {
    return records(template, parameters).stream().map(record -> record.get(0).asString()).toList();
  }

  private static long firstLongOrMinusOne(String template, Map<String, Object> parameters) {
    List<Record> result = records(template, parameters);
    return result.isEmpty() ? -1 : result.get(0).get(0).asLong();
  }

  private static int rowCount(String template, Map<String, Object> parameters) {
    return records(template, parameters).size();
  }

  private static List<Record> records(String template, Map<String, Object> parameters) {
    String query = new CypherQueryWithParameters(template, new CypherParameters()).getRunnableQuery();
    try (var session = driver.session()) {
      return session.executeRead(tx -> tx.run(query, parameters).list());
    }
  }

  private static String oldSpecialFoldersLookup() {
    return """
        MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.USER_ID>}})
        MATCH (resource:<LABEL.RESOURCE>)
        WHERE resource.<PROP.SPECIAL_FOLDER> IS NOT NULL
        OPTIONAL MATCH p1 = (resource)<-[:CONTAINS*0..]-()<-[:OWNS]-(user:User)
        OPTIONAL MATCH p2 = (resource)<-[:CONTAINS*0..]-()<-[:VIEWER_ROLE|EDITOR_ROLE|MANAGER_ROLE]-()<-[:MEMBEROF*0..1]-(user:User)
        WITH user, resource, p1, p2
        WHERE p1 IS NOT NULL OR p2 IS NOT NULL
        RETURN DISTINCT resource
        ORDER BY resource.<PROP.NODE_SORT_ORDER>, resource.<PROP.NAME_LOWER> ASC, resource.<PROP.ID>
        SKIP $offset LIMIT $limit
        """;
  }

  private static String oldSpecialFoldersCount() {
    return """
        MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.USER_ID>}})
        RETURN COUNT {
          MATCH (resource:<LABEL.RESOURCE>)
          WHERE resource.<PROP.SPECIAL_FOLDER> IS NOT NULL
          OPTIONAL MATCH p1 = (resource)<-[:CONTAINS*0..]-()<-[:OWNS]-(user:User)
          OPTIONAL MATCH p2 = (resource)<-[:CONTAINS*0..]-()<-[:VIEWER_ROLE|EDITOR_ROLE|MANAGER_ROLE]-()<-[:MEMBEROF*0..1]-(user:User)
          WITH user, resource, p1, p2
          WHERE p1 IS NOT NULL OR p2 IS NOT NULL
          RETURN DISTINCT resource
        }
        """;
  }

  private static String oldSpecialFoldersLookupUnrestricted() {
    return """
        MATCH (resource:<LABEL.RESOURCE>)
        WHERE resource.<PROP.SPECIAL_FOLDER> IS NOT NULL
        RETURN DISTINCT resource
        ORDER BY resource.<PROP.NODE_SORT_ORDER>, resource.<PROP.NAME_LOWER> ASC, resource.<PROP.ID>
        SKIP $offset LIMIT $limit
        """;
  }

  private static String oldSpecialFoldersCountUnrestricted() {
    return """
        RETURN COUNT {
          MATCH (resource:<LABEL.RESOURCE>)
          WHERE resource.<PROP.SPECIAL_FOLDER> IS NOT NULL
          RETURN DISTINCT resource
        }
        """;
  }

  private static String oldRoleCheck(String grantLabels) {
    return """
        MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.USER_ID>}})
        MATCH (resource:<LABEL.FILESYSTEM_RESOURCE> {<PROP.ID>:{<PH.FS_RESOURCE_ID>}})
        OPTIONAL MATCH p1 = (resource)<-[:CONTAINS*0..]-()<-[:OWNS]-(user:User)
        OPTIONAL MATCH p2 = (resource)<-[:CONTAINS*0..]-()<-[:%s]-()<-[:MEMBEROF*0..1]-(user:User)
        WITH user, resource, p1, p2
        WHERE p1 IS NOT NULL OR p2 IS NOT NULL
        RETURN DISTINCT user
        """.formatted(grantLabels);
  }

  private static String oldTransitiveUsers(String roleLabels) {
    return """
        MATCH (resource:<LABEL.FILESYSTEM_RESOURCE> {<PROP.ID>:{<PH.FS_RESOURCE_ID>}})
        OPTIONAL MATCH (resource)<-[:CONTAINS*0..]-()<-[:OWNS]-(owner:User)
        OPTIONAL MATCH (resource)<-[:CONTAINS*0..]-()<-[:%s]-()<-[:MEMBEROF*0..1]-(grantee:User)
        WITH collect(DISTINCT owner) + collect(DISTINCT grantee) AS users
        UNWIND users AS user
        RETURN DISTINCT user.<PROP.ID>
        """.formatted(roleLabels);
  }

  private static String oldTransitiveGroups(String roleLabels) {
    return """
        MATCH (group:<LABEL.GROUP>)-[:%s]->()-[:<REL.CONTAINS>*0..]->(resource:<LABEL.FILESYSTEM_RESOURCE> {<PROP.ID>:{<PH.FS_RESOURCE_ID>}})
        RETURN group.<PROP.ID>
        """.formatted(roleLabels);
  }

  private static String oldImplicitOpen() {
    return """
        MATCH (root:<LABEL.FOLDER> {<PROP.NAME>:{<PH.NAME>}}),
              (current:<LABEL.FILESYSTEM_RESOURCE> {<PROP.ID>:{<PH.ID>}}),
              path=((root)-[:<REL.CONTAINS>*0..]->(open {<PROP.IS_OPEN>:true})-[:<REL.CONTAINS>*0..]->(current))
        RETURN path
        """;
  }
}
