package org.metadatacenter.server.neo4j.cypher.query;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.id.CedarCategoryId;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.id.CedarUntypedArtifactId;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.id.CedarValueConstraintId;
import org.metadatacenter.model.BiboStatus;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerField;
import org.metadatacenter.model.folderserver.basic.FolderServerInstance;
import org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.model.folderserver.basic.FolderServerValueConstraint;
import org.metadatacenter.server.neo4j.CypherQueryWithParameters;
import org.metadatacenter.server.neo4j.GraphSchema;
import org.metadatacenter.server.neo4j.NodeLabel;
import org.metadatacenter.server.neo4j.ScratchNeo4j;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.neo4j.cypher.parameter.CypherParamBuilderArtifact;
import org.metadatacenter.server.neo4j.cypher.parameter.CypherParamBuilderCategory;
import org.metadatacenter.server.neo4j.cypher.parameter.CypherParamBuilderFolderContent;
import org.metadatacenter.server.neo4j.parameter.CypherParameters;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;
import org.metadatacenter.util.CedarResourceTypeUtil;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Record;
import org.neo4j.driver.Value;
import org.neo4j.driver.types.Node;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A standalone value constraint in the workspace graph: created with the artifact queries the servers
 * run, it carries a label of its own, sits in a folder beside fields and templates, is listed by
 * general listings and left out of narrow ones, inherits folder grants, takes categories and is
 * deleted like any artifact.
 */
@Tag("integration")
class ValueConstraintGraphTest {

  private static final String BASE = "https://repo.metadatacenter.orgx/";
  private static final String OWNER = BASE + "users/owner";
  private static final String VIEWER = BASE + "users/viewer";
  private static final String OUTSIDER = BASE + "users/outsider";
  private static final String FOLDER = BASE + "folders/f-1";
  private static final String CATEGORY = BASE + "categories/c-1";
  private static final String CHILD_CATEGORY = BASE + "categories/c-2";
  private static final String CONSTRAINT = BASE + "value-constraints/10000000-0000-4000-8000-000000000001";

  private static Driver driver;

  @BeforeAll
  static void startGraph() {
    ScratchNeo4j.blank();
    driver = GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none());
  }

  @AfterAll
  static void stopGraph() {
    if (driver != null) {
      driver.close();
    }
  }

  @BeforeEach
  void seed() {
    ScratchNeo4j.clear();
    run("""
        CREATE (owner:User:Resource {_id: $owner})
        CREATE (viewer:User:Resource {_id: $viewer})
        CREATE (outsider:User:Resource {_id: $outsider})
        CREATE (folder:Folder:FileSystemResource:Resource {_id: $folder, schema_name: 'Shared',
          schema_name_lower: 'shared', nodeSortOrder: 1, resourceType: 'folder'})
        CREATE (owner)-[:OWNS]->(folder)
        CREATE (viewer)-[:VIEWER_ROLE]->(folder)
        CREATE (root:Category:Resource {_id: $category})
        CREATE (child:Category:Resource {_id: $child})
        CREATE (root)-[:CONTAINSCATEGORY]->(child)
        """, Map.of("owner", OWNER, "viewer", VIEWER, "outsider", OUTSIDER, "folder", FOLDER,
        "category", CATEGORY, "child", CHILD_CATEGORY));
  }

  @Test
  void aValueConstraintHasItsOwnLabelAndIsNeverAField() {
    assertEquals(NodeLabel.VALUE_CONSTRAINT, NodeLabel.forCedarResourceType(CedarResourceType.VALUE_CONSTRAINT));
    assertEquals("ValueConstraint", NodeLabel.VALUE_CONSTRAINT.getSimpleLabel());
    assertEquals("ValueConstraint:Artifact:FileSystemResource:Resource", NodeLabel.VALUE_CONSTRAINT.getComposedLabel());
    assertEquals(NodeLabel.VALUE_CONSTRAINT, NodeLabel.forSimpleLabel("ValueConstraint"));
    for (CedarResourceType type : CedarResourceType.values()) {
      if (type != CedarResourceType.VALUE_CONSTRAINT) {
        assertFalse(NodeLabel.forCedarResourceType(type) == NodeLabel.VALUE_CONSTRAINT, type.name());
      }
    }
    assertFalse(NodeLabel.VALUE_CONSTRAINT.isFolder());
    assertTrue(GraphSchema.INDEXES.contains(new GraphSchema.Index(NodeLabel.VALUE_CONSTRAINT, NodeProperty.ID)));
  }

  @Test
  void theArtifactCreateQueryStoresADraftValueConstraintOwnedAndContainedLikeAField() {
    create(valueConstraint(CONSTRAINT, "Specimen identifier"));

    Node node = single("MATCH (n {_id: $id}) RETURN n", Map.of("id", CONSTRAINT)).get("n").asNode();
    assertEquals(Set.of("ValueConstraint", "Artifact", "FileSystemResource", "Resource"), labelSet(node));
    assertEquals("value-constraint", node.get("resourceType").asString());
    assertEquals("0.0.1", node.get("pav_version").asString());
    assertEquals("bibo:draft", node.get("bibo_status").asString());
    assertEquals(2, node.get("nodeSortOrder").asInt());
    assertFalse(node.containsKey("doi"), "a value constraint never takes a DOI");
    assertEquals(1L, count("MATCH (:User {_id: $owner})-[:OWNS]->(:ValueConstraint {_id: $id}) RETURN count(*)",
        Map.of("owner", OWNER, "id", CONSTRAINT)));
    assertEquals(1L, count("MATCH (:Folder {_id: $folder})-[:CONTAINS]->(:ValueConstraint {_id: $id}) RETURN count(*)",
        Map.of("folder", FOLDER, "id", CONSTRAINT)));
    assertEquals(0L, count("MATCH (n:Field {_id: $id}) RETURN count(n)", Map.of("id", CONSTRAINT)));
  }

  @Test
  void restoringAnInstanceRetainsItsProvenanceEvenWhenTheSourceWasNotExported() {
    String original = BASE + "template-instances/original";
    FolderServerInstance instance = new FolderServerInstance();
    instance.setId(BASE + "template-instances/copy");
    instance.setName("Copy");
    instance.setDescription("A derived instance");
    instance.setCreatedByTotal(CedarUserId.build(OWNER));
    instance.setIsBasedOn(CedarTemplateId.build(BASE + "templates/schema"));
    instance.setDerivedFrom(CedarUntypedArtifactId.build(original));
    var restore = new CypherQueryWithParameters(
        CypherQueryBuilderArtifact.createResourceWithoutParent(instance),
        CypherParamBuilderArtifact.createArtifact(instance, CedarFolderId.build(FOLDER)));
    assertEquals(1, records(restore.getRunnableQuery(), restore.getParameterMap()).size());
    Node result = single("MATCH (n {_id: $id}) RETURN n", Map.of("id", instance.getId())).get("n").asNode();
    assertEquals(original, result.get("pav_derivedFrom").asString());
  }

  @Test
  void aGeneralFolderListingIncludesValueConstraintsAndANarrowSelectorLeavesThemOut() {
    seedMixedFolder();

    List<CedarResourceType> general = CedarResourceTypeUtil.getValidResourceTypesForRestCalls();
    assertEquals(List.of(BASE + "template-fields/a", BASE + "templates/b", CONSTRAINT),
        folderPage(general, 0, 10));
    assertEquals(3L, folderCount(general));

    List<CedarResourceType> designer = List.of(CedarResourceType.FIELD, CedarResourceType.ELEMENT);
    assertEquals(List.of(BASE + "template-fields/a"), folderPage(designer, 0, 10));
    assertEquals(1L, folderCount(designer));

    assertEquals(List.of(CONSTRAINT), folderPage(List.of(CedarResourceType.VALUE_CONSTRAINT), 0, 10));
    assertEquals(1L, folderCount(List.of(CedarResourceType.VALUE_CONSTRAINT)));
  }

  @Test
  void aMixedFolderPagesWithoutLosingOrRepeatingAValueConstraint() {
    seedMixedFolder();
    List<CedarResourceType> general = CedarResourceTypeUtil.getValidResourceTypesForRestCalls();

    List<String> paged = new ArrayList<>();
    for (int offset = 0; offset < 3; offset += 2) {
      paged.addAll(folderPage(general, offset, 2));
    }

    assertEquals(folderPage(general, 0, 10), paged);
    assertEquals(folderCount(general), paged.size());
  }

  @Test
  void aFolderGrantReachesAValueConstraintAndAnUnrelatedUserSeesNothing() {
    seedMixedFolder();
    String lookup = CypherQueryBuilderResource.getAllLookupQuery(
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, List.of("name"), true);
    String countQuery = CypherQueryBuilderResource.getAllCountQuery(
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, true);
    Map<String, Object> onlyConstraints = Map.of("resourceTypeList", List.of("value-constraint"), "offset", 0, "limit", 10);

    for (String user : List.of(OWNER, VIEWER)) {
      Map<String, Object> parameters = with(onlyConstraints, "userId", user);
      assertEquals(List.of(CONSTRAINT), ids(lookup, parameters, "resource"), user);
      assertEquals(1L, count(countQuery, parameters), user);
    }
    Map<String, Object> outsider = with(onlyConstraints, "userId", OUTSIDER);
    assertEquals(List.of(), ids(lookup, outsider, "resource"));
    assertEquals(0L, count(countQuery, outsider));
  }

  @Test
  void aDirectGrantListsAValueConstraintAsSharedWithTheGrantee() {
    create(valueConstraint(CONSTRAINT, "Specimen identifier"));
    run("MATCH (u:User {_id: $outsider}), (n {_id: $id}) CREATE (u)-[:VIEWER_ROLE]->(n)",
        Map.of("outsider", OUTSIDER, "id", CONSTRAINT));
    Map<String, Object> parameters = Map.of("userId", OUTSIDER,
        "resourceTypeList", CedarResourceTypeUtil.getValidResourceTypeValuesForRestCalls(), "offset", 0, "limit", 10);

    assertEquals(List.of(CONSTRAINT), ids(CypherQueryBuilderResource.getSharedWithMeLookupQuery(
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, List.of("name")), parameters, "resource"));
    assertEquals(1L, count(CypherQueryBuilderResource.getSharedWithMeCountQuery(
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL), parameters));
  }

  /** The grantee is a member of Everybody, as every user is, so only a role of their own tells the two apart. */
  @Test
  void aGrantToEverybodyListsNothingAsSharedWithAUserUntilTheyAreGivenARoleToo() {
    create(valueConstraint(CONSTRAINT, "Specimen identifier"));
    run("""
        MATCH (u:User {_id: $outsider}), (n {_id: $id})
        SET n.everybodyPermission = 'read'
        CREATE (u)-[:MEMBEROF]->(:Group {_id: 'everybody', specialGroup: 'EVERYBODY'})-[:VIEWER_ROLE]->(n)
        CREATE (u)-[:MEMBEROF]->(:Group {_id: 'colleagues'})
        """, Map.of("outsider", OUTSIDER, "id", CONSTRAINT));
    Map<String, Object> parameters = Map.of("userId", OUTSIDER,
        "resourceTypeList", CedarResourceTypeUtil.getValidResourceTypeValuesForRestCalls(), "offset", 0, "limit", 10);
    String lookup = CypherQueryBuilderResource.getSharedWithMeLookupQuery(
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, List.of("name"));
    String count = CypherQueryBuilderResource.getSharedWithMeCountQuery(
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL);
    assertEquals(List.of(), ids(lookup, parameters, "resource"));
    assertEquals(0L, count(count, parameters));

    for (String grant : List.of("(p:Group {_id: 'colleagues'})", "(p:User {_id: '" + OUTSIDER + "'})")) {
      run("MATCH " + grant + ", (n {_id: $id}) CREATE (p)-[:EDITOR_ROLE]->(n)", Map.of("id", CONSTRAINT));
      assertEquals(List.of(CONSTRAINT), ids(lookup, parameters, "resource"), grant);
      assertEquals(1L, count(count, parameters), grant);
    }
  }

  @Test
  void categoriesAttachToAValueConstraintAndMaterializeThroughTheHierarchy() {
    create(valueConstraint(CONSTRAINT, "Specimen identifier"));
    CedarValueConstraintId id = CedarValueConstraintId.build(CONSTRAINT);

    CypherQueryWithParameters attach = new CypherQueryWithParameters(CypherQueryBuilderCategory.attachCategoryToArtifact(),
        CypherParamBuilderCategory.categoryIdAndArtifactId(CedarCategoryId.build(CHILD_CATEGORY), id));
    run(attach.getRunnableQuery(), attach.getParameterMap());

    Record row = single(new CypherQueryWithParameters(CypherQueryBuilderCategory.getMaterializedCategoriesBatch(),
        new CypherParameters()).getRunnableQuery(), Map.of("idList", List.of(CONSTRAINT)));
    assertEquals(Set.of(CATEGORY, CHILD_CATEGORY), Set.copyOf(row.get("categories").asList(Value::asString)));

    CypherQueryWithParameters detach = new CypherQueryWithParameters(CypherQueryBuilderCategory.detachCategoryFromArtifact(),
        CypherParamBuilderCategory.categoryIdAndArtifactId(CedarCategoryId.build(CHILD_CATEGORY), id));
    run(detach.getRunnableQuery(), detach.getParameterMap());
    assertEquals(0L, count("MATCH (:Category)-[r:CONTAINSARTIFACT]->({_id: $id}) RETURN count(r)", Map.of("id", CONSTRAINT)));
  }

  @Test
  void theArtifactDeleteQueryRemovesAValueConstraintAndItsArcs() {
    create(valueConstraint(CONSTRAINT, "Specimen identifier"));

    run(new CypherQueryWithParameters(CypherQueryBuilderArtifact.deleteArtifactById(), new CypherParameters())
        .getRunnableQuery(), Map.of("_id", CONSTRAINT));

    assertEquals(0L, count("MATCH (n {_id: $id}) RETURN count(n)", Map.of("id", CONSTRAINT)));
    assertEquals(1L, count("MATCH (n:Folder {_id: $folder}) RETURN count(n)", Map.of("folder", FOLDER)));
  }

  @Test
  void theStoreWideTotalCountsValueConstraintsByTheirLabel() {
    seedMixedFolder();

    assertEquals(1L, count(CypherQueryBuilderResource.getTotalCount(CedarResourceType.VALUE_CONSTRAINT), Map.of()));
    assertEquals(1L, count(CypherQueryBuilderResource.getTotalCount(CedarResourceType.FIELD), Map.of()));
  }

  @Test
  void noArcLinksAFieldToAValueConstraintThroughStructuralContainment() {
    seedMixedFolder();

    assertNull(firstOrNull("MATCH (:Field)-[r]->(:ValueConstraint) RETURN type(r)", Map.of()));
    assertNull(firstOrNull("MATCH (:ValueConstraint)-[r]->(:Artifact) RETURN type(r)", Map.of()));
  }

  private void seedMixedFolder() {
    FolderServerField field = new FolderServerField();
    initialize(field, BASE + "template-fields/a", "Alpha field");
    FolderServerTemplate template = new FolderServerTemplate();
    initialize(template, BASE + "templates/b", "Bravo template");
    create(field);
    create(template);
    create(valueConstraint(CONSTRAINT, "Charlie constraint"));
  }

  private static FolderServerValueConstraint valueConstraint(String id, String name) {
    FolderServerValueConstraint node = new FolderServerValueConstraint();
    initialize(node, id, name);
    return node;
  }

  private static void initialize(FolderServerSchemaArtifact artifact, String id, String name) {
    artifact.setId(id);
    artifact.setName(name);
    artifact.setDescription(name + " description");
    artifact.setCreatedByTotal(CedarUserId.build(OWNER));
    artifact.setVersion("0.0.1");
    artifact.setPublicationStatus(BiboStatus.DRAFT.getValue());
    artifact.setLatestVersion(true);
    artifact.setLatestDraftVersion(true);
    artifact.setLatestPublishedVersion(false);
  }

  private static void create(FolderServerArtifact artifact) {
    CypherQueryWithParameters query = new CypherQueryWithParameters(
        CypherQueryBuilderArtifact.createResourceAsChildOfId(artifact),
        CypherParamBuilderArtifact.createArtifact(artifact, CedarFolderId.build(FOLDER)));
    assertEquals(1, records(query.getRunnableQuery(), query.getParameterMap()).size(), artifact.getId());
  }

  private static List<String> folderPage(List<CedarResourceType> types, int offset, int limit) {
    CypherQueryWithParameters query = new CypherQueryWithParameters(
        CypherQueryBuilderFolderContent.getFolderContentsFilteredLookupQuery(List.of("name"),
            ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL),
        CypherParamBuilderFolderContent.getFolderContentsFilteredLookupParameters(CedarFolderId.build(FOLDER), types,
            ResourcePublicationStatusFilter.ALL, limit, offset));
    return ids(query.getRunnableQuery(), query.getParameterMap(), "child");
  }

  private static long folderCount(List<CedarResourceType> types) {
    CypherQueryWithParameters query = new CypherQueryWithParameters(
        CypherQueryBuilderFolderContent.getFolderContentsFilteredCountQuery(ResourceVersionFilter.ALL,
            ResourcePublicationStatusFilter.ALL),
        CypherParamBuilderFolderContent.getFolderContentsFilteredCountParameters(CedarFolderId.build(FOLDER), types,
            ResourcePublicationStatusFilter.ALL));
    return count(query.getRunnableQuery(), query.getParameterMap());
  }

  private static Map<String, Object> with(Map<String, Object> base, String key, Object value) {
    Map<String, Object> copy = new HashMap<>(base);
    copy.put(key, value);
    return copy;
  }

  private static Set<String> labelSet(Node node) {
    Set<String> labels = new java.util.HashSet<>();
    node.labels().forEach(labels::add);
    return labels;
  }

  private static List<String> ids(String template, Map<String, Object> parameters, String alias) {
    return records(template, parameters).stream()
        .map(record -> record.get(alias).asNode().get("_id").asString())
        .toList();
  }

  private static long count(String template, Map<String, Object> parameters) {
    return records(template, parameters).get(0).get(0).asLong();
  }

  private static Record single(String template, Map<String, Object> parameters) {
    List<Record> records = records(template, parameters);
    assertEquals(1, records.size());
    return records.get(0);
  }

  private static Object firstOrNull(String template, Map<String, Object> parameters) {
    List<Record> records = records(template, parameters);
    return records.isEmpty() ? null : records.get(0).get(0).asObject();
  }

  private static void run(String query, Map<String, Object> parameters) {
    records(query, parameters);
  }

  private static List<Record> records(String template, Map<String, Object> parameters) {
    String query = new CypherQueryWithParameters(template, new CypherParameters()).getRunnableQuery();
    try (var session = driver.session()) {
      return session.executeWrite(tx -> tx.run(query, parameters).list());
    }
  }
}
