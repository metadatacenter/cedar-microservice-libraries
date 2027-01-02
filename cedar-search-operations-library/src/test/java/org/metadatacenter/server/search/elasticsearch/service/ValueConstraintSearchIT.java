package org.metadatacenter.server.search.elasticsearch.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.http.HttpHost;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.OpensearchConfig;
import org.metadatacenter.model.BiboStatus;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.ResourceVersion;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.model.folderserver.basic.FolderServerElement;
import org.metadatacenter.model.folderserver.basic.FolderServerField;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.model.folderserver.basic.FolderServerValueConstraint;
import org.metadatacenter.model.folderserver.extract.FolderServerFieldExtract;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.model.folderserver.extract.FolderServerSchemaArtifactExtract;
import org.metadatacenter.model.folderserver.extract.FolderServerValueConstraintExtract;
import org.metadatacenter.model.request.ModifiedDateRange;
import org.metadatacenter.model.request.SearchSharingFilter;
import org.metadatacenter.model.response.FolderServerNodeListResponse;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.search.IndexingDocumentDocument;
import org.metadatacenter.search.PossibleValues;
import org.metadatacenter.server.search.elasticsearch.worker.DeepSearchPage;
import org.metadatacenter.server.search.elasticsearch.worker.ElasticsearchIndexingWorker;
import org.metadatacenter.server.search.elasticsearch.worker.ElasticsearchPermissionEnabledContentSearchingWorker;
import org.metadatacenter.server.search.elasticsearch.worker.SearchResponseResult;
import org.metadatacenter.server.search.elasticsearch.worker.ValueCountFilter;
import org.metadatacenter.server.search.extraction.TemplateInstanceContentExtractor;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedCategories;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedPermissions;
import org.metadatacenter.server.security.model.auth.CurrentUserResourcePermissions;
import org.metadatacenter.server.security.model.auth.NodeSharePermission;
import org.metadatacenter.server.security.model.permission.resource.ResourceAction;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;
import org.metadatacenter.util.json.JsonMapper;
import org.opensearch.action.admin.indices.delete.DeleteIndexRequest;
import org.opensearch.action.admin.indices.refresh.RefreshRequest;
import org.opensearch.action.get.GetRequest;
import org.opensearch.client.RequestOptions;
import org.opensearch.client.RestClient;
import org.opensearch.client.RestHighLevelClient;
import org.opensearch.client.indices.CreateIndexRequest;
import org.opensearch.common.xcontent.XContentType;
import org.opensearch.search.SearchHit;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * Standalone value constraints in a real OpenSearch index with the shipped mapping, beside the other
 * kinds a folder holds. Every document is built by {@link NodeIndexingService} exactly as a rebuild
 * builds it and written through the rebuild's bulk path, so what is searched here is what a rebuilt
 * index holds. A value constraint must appear wherever its kind is in scope, including an unfiltered
 * search, and never where a narrower filter leaves it out. Counts, order and pages must agree across
 * the ordinary, deep and continued searches, and a grant change must reach the hit. Of a definition's rules,
 * only its datatype and the answers it lists enter the index.
 */
@Tag("integration")
class ValueConstraintSearchIT {

  private static final String INDEX = "cedar-value-constraint-it-" + UUID.randomUUID();
  private static final String OWNER = "https://metadatacenter.org/users/vc-owner";
  private static final String READER = "https://metadatacenter.org/users/vc-reader";
  private static final String REPO = "https://repo.metadatacenter.orgx/";
  private static final String PARENT = REPO + "folders/7d1f0c3e-0000-4000-8000-0000000000aa";
  private static final String CATEGORY = "https://repo.metadatacenter.orgx/categories/specimens";

  private static final String FOLDER = REPO + "folders/7d1f0c3e-0000-4000-8000-000000000001";
  private static final String FIELD = REPO + "template-fields/7d1f0c3e-0000-4000-8000-000000000002";
  private static final String ELEMENT = REPO + "template-elements/7d1f0c3e-0000-4000-8000-000000000003";
  private static final String TEMPLATE = REPO + "templates/7d1f0c3e-0000-4000-8000-000000000004";
  private static final String SPECIMEN = REPO + "value-constraints/10000000-0000-4000-8000-000000000001";
  private static final String SPECIMEN_DRAFT = REPO + "value-constraints/10000000-0000-4000-8000-000000000011";
  private static final String PERCENT = REPO + "value-constraints/10000000-0000-4000-8000-000000000002";
  private static final String VIABILITY = REPO + "value-constraints/10000000-0000-4000-8000-000000000021";

  private static final List<String> VALUE_CONSTRAINTS = List.of(SPECIMEN, SPECIMEN_DRAFT, PERCENT, VIABILITY);
  /** The datatype each stored definition states, which the index records and nothing else of the rules. */
  private static final Map<String, String> DATATYPES = Map.of(SPECIMEN, "xsd:string", SPECIMEN_DRAFT, "xsd:string",
      PERCENT, "xsd:decimal", VIABILITY, "iri");
  /** The answers the coded definition lists, the last of them far down a long list, and those a field lists itself. */
  private static final Map<String, PossibleValues> ANSWERS = Map.of(
      VIABILITY, new PossibleValues(
          Stream.concat(Stream.of("Former Smoker", "Eye and Orbit", "++"),
              IntStream.rangeClosed(1, 7000).mapToObj(i -> "Listed answer " + i)).collect(Collectors.toSet()),
          Set.of("https://example.org/terms#C67147",
              "https%3A%2F%2Fexample.org%2Flegacy%23X1",
              "https://terminology.metadatacenter.org/local/cadsr/codes/0.2%20to%202%20mm%20by%20H%26E",
              "urn:cadsr:2563278"),
          Set.of("C67147", "NCIT:C67147", "HP:0000006", "HP_0000006", "0.2 to 2 mm by H&E"),
          Set.of("MCDK", "Multicystic renal dysplasia"),
          7003),
      FIELD, new PossibleValues(
          Set.of("Smoker", "Eye and Orbit Anatomic Site", ">9000"),
          Set.of(), Set.of(), Set.of(), 3));
  private static final List<String> OTHERS = List.of(FOLDER, FIELD, ELEMENT, TEMPLATE);
  /** Folders first, then by name without regard to case; equal names fall back to the identifier. */
  private static final List<String> BY_NAME = List.of(FOLDER, PERCENT, ELEMENT, FIELD, SPECIMEN, SPECIMEN_DRAFT,
      TEMPLATE, VIABILITY);

  private static RestHighLevelClient client;
  private static ElasticsearchPermissionEnabledContentSearchingWorker worker;
  private static NodeSearchingService searchingService;
  private static final Map<String, FileSystemResource> NODES = new LinkedHashMap<>();

  @BeforeAll
  static void seed() throws Exception {
    client = new RestHighLevelClient(RestClient.builder(new HttpHost(
        System.getenv().getOrDefault("CEDAR_OPENSEARCH_HOST", "127.0.0.1"),
        Integer.parseInt(System.getenv().getOrDefault("CEDAR_OPENSEARCH_REST_PORT", "9200")), "http")));
    ObjectMapper mapper = new ObjectMapper();
    try (var input = ValueConstraintSearchIT.class.getResourceAsStream("/cedar-search.json")) {
      assertNotNull(input, "the shipped search mapping must be on the test classpath");
      var definition = mapper.readTree(input);
      client.indices().create(new CreateIndexRequest(INDEX)
          .settings(definition.get("settings").toString(), XContentType.JSON)
          .mapping(definition.at("/mappings/_doc").toString(), XContentType.JSON), RequestOptions.DEFAULT);
    }
    OpensearchConfig opensearch = mapper.readValue("""
        {"indexes":{"searchIndex":{"name":"%s"}},"maxResultWindow":100,"searchContextKeepAlive":60000}
        """.formatted(INDEX), OpensearchConfig.class);
    worker = new ElasticsearchPermissionEnabledContentSearchingWorker(opensearch, client);
    CedarConfig config = mock(CedarConfig.class, RETURNS_DEEP_STUBS);
    when(config.getElasticsearchConfig()).thenReturn(opensearch);
    when(config.getTrustedFolders().getFoldersMap()).thenReturn(Map.of(PARENT, "Specimen laboratory"));
    searchingService = new NodeSearchingService(config, client);

    FolderServerFolder folder = new FolderServerFolder();
    folder.setId(FOLDER);
    folder.setName("Lab protocols");
    node(folder);
    node(versioned(new FolderServerField(), FIELD, "Specimen ID at collection", "1.0.0", BiboStatus.PUBLISHED, true));
    node(versioned(new FolderServerElement(), ELEMENT, "Specimen block", "1.0.0", BiboStatus.PUBLISHED, true));
    node(versioned(new FolderServerTemplate(), TEMPLATE, "Specimen protocol", "1.0.0", BiboStatus.PUBLISHED, true));
    // The published revision has a successor draft, so it is the latest published but not the latest.
    node(versioned(new FolderServerValueConstraint(), SPECIMEN, "Specimen identifier", "1.2.2",
        BiboStatus.PUBLISHED, false));
    node(versioned(new FolderServerValueConstraint(), SPECIMEN_DRAFT, "Specimen identifier", "1.3.0",
        BiboStatus.DRAFT, true));
    node(versioned(new FolderServerValueConstraint(), PERCENT, "Percentage to one decimal place", "1.3.3",
        BiboStatus.PUBLISHED, true));
    node(versioned(new FolderServerValueConstraint(), VIABILITY, "Viability threshold", "1.0.0",
        BiboStatus.PUBLISHED, true));

    List<IndexingDocumentDocument> documents = new ArrayList<>();
    for (FileSystemResource node : NODES.values()) {
      documents.add(document(node, initialPermissions(node.getId()), initialCategories(node)));
    }
    new ElasticsearchIndexingWorker(INDEX, client).addRebuildBatch(documents);
    refresh();
  }

  @AfterAll
  static void cleanup() throws Exception {
    if (client == null) return;
    try {
      client.indices().delete(new DeleteIndexRequest(INDEX), RequestOptions.DEFAULT);
    } finally {
      client.close();
    }
  }

  static Stream<Arguments> typeScopes() {
    List<String> vcAndField = new ArrayList<>(List.of(FIELD));
    vcAndField.addAll(VALUE_CONSTRAINTS);
    List<String> everything = new ArrayList<>(OTHERS);
    everything.addAll(VALUE_CONSTRAINTS);
    return Stream.of(
        Arguments.of(List.of(), everything),
        Arguments.of(List.of("value-constraint"), VALUE_CONSTRAINTS),
        Arguments.of(List.of("field", "value-constraint"), vcAndField),
        Arguments.of(List.of("field", "element"), List.of(FIELD, ELEMENT)),
        Arguments.of(List.of("folder", "field", "element", "template", "instance"), OTHERS));
  }

  /** The default scope includes the kind, an explicit selector finds it, and a narrow one leaves it out. */
  @ParameterizedTest(name = "{0}")
  @MethodSource("typeScopes")
  void aValueConstraintIsInScopeByDefaultAndOnlyWhereItsTypeIsSelected(List<String> types, List<String> expected)
      throws Exception {
    CedarRequestContext owner = context(OWNER);
    for (String path : List.of("search", "search-deep", "continuation")) {
      List<String> ids = run(path, owner, types, ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL,
          null, SearchSharingFilter.ALL, List.of("foldersFirst", "name"), 3, expected.size());
      assertEquals(Set.copyOf(expected), Set.copyOf(ids), path);
      assertEquals(expected.size(), ids.size(), path + ": no row repeated or lost across pages");
    }
  }

  /** Folders first, then name, then identifier, on every page of every path and across kinds. */
  @Test
  void mixedKindsSortTheSameWayOnEveryPageOfEveryPath() throws Exception {
    for (String path : List.of("search", "search-deep", "continuation")) {
      assertEquals(BY_NAME, run(path, context(OWNER), List.of(), ResourceVersionFilter.ALL,
          ResourcePublicationStatusFilter.ALL, null, SearchSharingFilter.ALL, List.of("foldersFirst", "name"), 3,
          BY_NAME.size()), path);
    }
  }

  static Stream<Arguments> lifecycleScopes() {
    return Stream.of(
        Arguments.of(List.of("value-constraint"), ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.PUBLISHED,
            null, Set.of(SPECIMEN, PERCENT, VIABILITY)),
        Arguments.of(List.of("value-constraint"), ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.DRAFT,
            null, Set.of(SPECIMEN_DRAFT)),
        Arguments.of(List.of("value-constraint"), ResourceVersionFilter.LATEST, ResourcePublicationStatusFilter.ALL,
            null, Set.of(SPECIMEN_DRAFT, PERCENT, VIABILITY)),
        Arguments.of(List.of("value-constraint"), ResourceVersionFilter.LATEST_BY_STATUS,
            ResourcePublicationStatusFilter.ALL, null, Set.copyOf(VALUE_CONSTRAINTS)),
        Arguments.of(List.of("value-constraint"), ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL,
            CATEGORY, Set.of(SPECIMEN)),
        Arguments.of(List.of(), ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL,
            CATEGORY, Set.of(SPECIMEN, TEMPLATE)),
        Arguments.of(List.of("field", "value-constraint"), ResourceVersionFilter.LATEST,
            ResourcePublicationStatusFilter.PUBLISHED, null, Set.of(FIELD, PERCENT, VIABILITY)));
  }

  /** Status, version and category narrow a value constraint as they narrow a field, before counting. */
  @ParameterizedTest(name = "{0} {1} {2} {3}")
  @MethodSource("lifecycleScopes")
  void statusVersionAndCategoryApplyToValueConstraintsBeforeCounting(List<String> types,
      ResourceVersionFilter version, ResourcePublicationStatusFilter status, String category, Set<String> expected)
      throws Exception {
    for (String path : List.of("search", "search-deep", "continuation")) {
      List<String> ids = run(path, context(OWNER), types, version, status, category, SearchSharingFilter.ALL,
          List.of("name"), 2, expected.size());
      assertEquals(expected, Set.copyOf(ids), path);
      assertEquals(expected.size(), ids.size(), path);
    }
  }

  /**
   * A reader finds only the constraints shared with them. A grant made later reaches search through the
   * permission projection, and its revocation removes the hit and its count again.
   */
  @Test
  void aGrantOnAValueConstraintReachesSearchAndItsRevocationRemovesIt() throws Exception {
    CedarRequestContext reader = context(READER);
    assertEquals(Set.of(PERCENT), ids(reader, List.of("value-constraint"), SearchSharingFilter.ALL));
    assertEquals(Set.of(PERCENT), ids(reader, List.of(), SearchSharingFilter.ALL));
    assertEquals(Set.of(PERCENT), ids(reader, List.of(), SearchSharingFilter.SHARED_WITH_ME));
    assertEquals(Set.of(), ids(reader, List.of("value-constraint"), SearchSharingFilter.SHARED_WITH_EVERYBODY));

    try {
      CedarNodeMaterializedPermissions granted = initialPermissions(VIABILITY);
      granted.setUserRole(READER, ResourceRole.VIEWER);
      project(VIABILITY, granted);
      assertEquals(Set.of(PERCENT, VIABILITY), ids(reader, List.of("value-constraint"), SearchSharingFilter.ALL));
      assertEquals(Set.of(PERCENT, VIABILITY), ids(reader, List.of(), SearchSharingFilter.SHARED_WITH_ME));

      CedarNodeMaterializedPermissions everybody =
          new CedarNodeMaterializedPermissions(NODES.get(VIABILITY).getResourceId(), NodeSharePermission.READ);
      everybody.setUserRole(OWNER, ResourceRole.MANAGER);
      project(VIABILITY, everybody);
      assertEquals(Set.of(PERCENT, VIABILITY), ids(reader, List.of("value-constraint"), SearchSharingFilter.ALL));
      assertEquals(Set.of(VIABILITY),
          ids(reader, List.of("value-constraint"), SearchSharingFilter.SHARED_WITH_EVERYBODY));
      assertEquals(Set.of(PERCENT), ids(reader, List.of(), SearchSharingFilter.SHARED_WITH_ME),
          "a constraint shared only with everybody is not listed as shared with the reader");

      everybody.setUserRole(READER, ResourceRole.VIEWER);
      project(VIABILITY, everybody);
      for (SearchSharingFilter sharing : List.of(SearchSharingFilter.SHARED_WITH_ME, SearchSharingFilter.SHARED_WITH_EVERYBODY)) {
        assertTrue(ids(reader, List.of(), sharing).contains(VIABILITY), "shared both ways, under " + sharing);
      }
    } finally {
      project(VIABILITY, initialPermissions(VIABILITY));
    }
    assertEquals(Set.of(PERCENT), ids(reader, List.of("value-constraint"), SearchSharingFilter.ALL));
    assertEquals(VALUE_CONSTRAINTS.size(), ids(context(OWNER), List.of("value-constraint"),
        SearchSharingFilter.ALL).size(), "the owner keeps access through every change");
  }

  /**
   * The search response returns each hit as a typed value-constraint extract with its own version and
   * status, the trusted folder it sits in, and the actions its reader may take: copy for any reader,
   * versioning only for the owner, and no population.
   */
  @Test
  void searchResultsAreTypedValueConstraintExtractsWithTheReadersActions() throws Exception {
    FolderServerNodeListResponse readerPage = searchingService.search(context(READER), null, null,
        List.of("value-constraint"), ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null,
        List.of("name"), 10, 0, "https://resource.metadatacenter.orgx/search", ModifiedDateRange.ALL,
        SearchSharingFilter.ALL);
    assertEquals(1, readerPage.getTotalCount());
    FolderServerValueConstraintExtract percent =
        assertInstanceOf(FolderServerValueConstraintExtract.class, readerPage.getResources().get(0));
    assertEquals(PERCENT, percent.getId());
    assertEquals(CedarResourceType.VALUE_CONSTRAINT, percent.getType());
    assertEquals("Percentage to one decimal place", percent.getName());
    assertEquals(ResourceVersion.forValue("1.3.3"), percent.getVersion());
    assertEquals(BiboStatus.PUBLISHED, percent.getPublicationStatus());
    assertEquals("Specimen laboratory", percent.getTrustedBy());
    CurrentUserResourcePermissions readerPermissions = percent.getCurrentUserPermissions();
    assertNotNull(readerPermissions);
    assertEquals(ResourceRole.VIEWER, readerPermissions.getRole());
    assertEquals(Set.of(ResourceAction.COPY_FROM_RESOURCE), readerPermissions.getAvailableActions());
    assertFalse(readerPermissions.isCanCreateDraft());

    FolderServerNodeListResponse ownerPage = searchingService.search(context(OWNER), null, null, List.of(),
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, List.of("foldersFirst", "name"),
        BY_NAME.size(), 0, "https://resource.metadatacenter.orgx/search", ModifiedDateRange.ALL,
        SearchSharingFilter.ALL);
    assertEquals(BY_NAME.size(), ownerPage.getTotalCount());
    Map<String, FolderServerResourceExtract> byId = ownerPage.getResources().stream()
        .collect(Collectors.toMap(FolderServerResourceExtract::getId, extract -> extract));
    assertEquals(BY_NAME, ownerPage.getResources().stream().map(FolderServerResourceExtract::getId).toList());
    for (String id : VALUE_CONSTRAINTS) {
      assertInstanceOf(FolderServerValueConstraintExtract.class, byId.get(id), id);
    }
    for (String id : OTHERS) {
      assertFalse(byId.get(id) instanceof FolderServerValueConstraintExtract, id);
    }
    CurrentUserResourcePermissions published = byId.get(SPECIMEN).getCurrentUserPermissions();
    CurrentUserResourcePermissions draft = byId.get(SPECIMEN_DRAFT).getCurrentUserPermissions();
    CurrentUserResourcePermissions latest = byId.get(PERCENT).getCurrentUserPermissions();
    assertTrue(published.isOwner());
    assertFalse(published.isCanCreateDraft(), "a revision with a successor is not the latest");
    assertTrue(draft.isCanPublish());
    assertTrue(latest.isCanCreateDraft());
    for (CurrentUserResourcePermissions permissions : List.of(published, draft, latest)) {
      assertFalse(permissions.isCanPopulate());
      assertTrue(permissions.isCanManageOpenView());
    }
  }

  @Test
  void metadataMatchesArePermissionScoped() throws Exception {
    var types = List.of("value-constraint");
    var owner = context(OWNER);
    assertEquals(Set.of(SPECIMEN, SPECIMEN_DRAFT), ids(owner, "identifier", types));
    // Only the descriptions contain this phrase. Only the published percentage has this version.
    assertEquals(Set.copyOf(VALUE_CONSTRAINTS), ids(owner, "\"used by the specimen protocol\"", types));
    assertEquals(Set.of(PERCENT), ids(owner, "\"1.3.3\"", types));
    var reader = context(READER);
    assertEquals(Set.of(PERCENT), ids(reader, "\"used by the specimen protocol\"", types));
    assertEquals(Set.of(), ids(reader, "\"1.2.2\"", types));
  }

  static Stream<Arguments> answerQueries() {
    return Stream.of(
        Arguments.of("[pv]smoker", Set.of(VIABILITY, FIELD)),
        Arguments.of("[pv]=smoker", Set.of(FIELD)),
        Arguments.of("[PV]=\"FORMER smoker\"", Set.of(VIABILITY)),
        Arguments.of("[pv]\"eye and orbit\"", Set.of(VIABILITY, FIELD)),
        Arguments.of("[pv]=\"Eye and Orbit\"", Set.of(VIABILITY)),
        Arguments.of("[pv]\"orbit and eye\"", Set.of()),
        Arguments.of("[pv]smok*", Set.of(VIABILITY, FIELD)),
        Arguments.of("[pv]sm?ker", Set.of(VIABILITY, FIELD)),
        Arguments.of("[pv]smoke", Set.of()),
        Arguments.of("[pv]\"++\"", Set.of(VIABILITY)),
        Arguments.of("[pv]=\"Listed answer 7000\"", Set.of(VIABILITY)),
        Arguments.of("[pv]=\"Listed answer 7001\"", Set.of()),
        Arguments.of("[pv]=https://example.org/terms#C67147", Set.of(VIABILITY)),
        Arguments.of("[pv]=https://example.org/terms#c67147", Set.of(VIABILITY)),
        Arguments.of("[pv]=https://example.org/legacy#X1", Set.of(VIABILITY)),
        Arguments.of("[pv]\"https://example.org/terms#C67147\"", Set.of(VIABILITY)),
        Arguments.of("[pv]*C67147", Set.of(VIABILITY)),
        Arguments.of("[pv]*0.2%20to%202%20mm%20by%20H%26E", Set.of(VIABILITY)),
        Arguments.of("[pv]=C67147", Set.of(VIABILITY)),
        Arguments.of("[pv]=NCIT:C67147", Set.of(VIABILITY)),
        Arguments.of("[pv]=HP:0000006", Set.of(VIABILITY)),
        Arguments.of("[pv]=HP_0000006", Set.of(VIABILITY)),
        Arguments.of("[pv]=urn:cadsr:2563278", Set.of(VIABILITY)),
        Arguments.of("[pv](HP:0000006 OR C67147)", Set.of(VIABILITY)),
        Arguments.of("[pv]=MCDK", Set.of(VIABILITY)),
        Arguments.of("[pv]\"Multicystic renal dysplasia\"", Set.of(VIABILITY)),
        Arguments.of("[pv]*term*", Set.of()),
        Arguments.of("[pv]>9000", Set.of(FIELD)),
        Arguments.of("[pv]=>9000", Set.of(FIELD)),
        Arguments.of("[pv]=\"urn:cadsr:2563278\"", Set.of(VIABILITY)),
        Arguments.of("[pv](former AND orbit)", Set.of(VIABILITY)),
        Arguments.of("[pv]smoker AND [pv]site", Set.of(FIELD)),
        Arguments.of("[pv]smoker NOT [pv]=smoker", Set.of(VIABILITY)),
        Arguments.of("viability AND [pv]smoker", Set.of(VIABILITY)),
        Arguments.of("(viability OR [pv]=smoker)", Set.of(VIABILITY, FIELD)));
  }

  /** Every path finds the constraint and the field that list an answer, and counts only what its reader may open. */
  @ParameterizedTest(name = "{0}")
  @MethodSource("answerQueries")
  void aConstraintAndAFieldAreFoundByTheAnswersTheyList(String query, Set<String> expected) throws Exception {
    for (String actor : List.of(OWNER, READER)) {
      Set<String> visible = actor.equals(OWNER) ? expected : Set.of();
      assertEquals(visible, ids(context(actor), query, List.of()), actor);
      SearchResponseResult deep = worker.searchDeep(context(actor), query, List.of(), ResourceVersionFilter.ALL,
          ResourcePublicationStatusFilter.ALL, null, List.of("name"), 100, 0, ModifiedDateRange.ALL,
          SearchSharingFilter.ALL);
      assertEquals(visible, Set.copyOf(hitIds(deep)), actor + " deep");
      assertEquals(visible.size(), deep.getTotalCount(), actor + " deep");
      DeepSearchPage walk = worker.searchDeepPage(context(actor), query, List.of(), ResourceVersionFilter.ALL,
          ResourcePublicationStatusFilter.ALL, null, List.of("name"), 100, null, null, ModifiedDateRange.ALL,
          SearchSharingFilter.ALL);
      assertEquals(visible, Set.copyOf(hitIds(walk.result())), actor + " continuation");
    }
    assertEquals(expected.contains(VIABILITY) ? Set.of(VIABILITY) : Set.of(),
        ids(context(OWNER), query, List.of("value-constraint")));
  }

  /** Listed answers answer a search for an answer alone, so an ordinary search finds what it always found. */
  @Test
  void anOrdinarySearchDoesNotMatchListedAnswers() throws Exception {
    for (String query : List.of("smoker", "\"Former Smoker\"", "\"Listed answer 7000\"", "smok*", ":smoker",
        "https://example.org/terms#C67147", "\"[pv]smoker\"")) {
      assertEquals(Set.of(), ids(context(OWNER), query, List.of()), query);
    }
  }

  /** A grant lets its reader find the constraint by an answer, and a revocation takes that away with the count. */
  @Test
  void anAnswerMatchFollowsAGrantAndItsRevocation() throws Exception {
    var types = List.<String>of();
    try {
      CedarNodeMaterializedPermissions granted = initialPermissions(VIABILITY);
      granted.setUserRole(READER, ResourceRole.VIEWER);
      project(VIABILITY, granted);
      assertEquals(Set.of(VIABILITY), ids(context(READER), "[pv]=\"Former Smoker\"", types),
          "a permission projection keeps the listed answers");
      assertEquals(Set.of(VIABILITY), ids(context(READER), "[pv]smoker", types), "the unshared field stays hidden");
    } finally {
      project(VIABILITY, initialPermissions(VIABILITY));
    }
    assertEquals(Set.of(), ids(context(READER), "[pv]=\"Former Smoker\"", types));
    assertEquals(Set.of(VIABILITY), ids(context(OWNER), "[pv]=\"Former Smoker\"", types));
  }

  /** Answers are matched and never returned, so a long list adds nothing to a page of results. */
  @Test
  void aHitNeverBringsBackTheListedAnswers() throws Exception {
    SearchResponseResult result = worker.search(context(OWNER), "[pv]=\"Former Smoker\"", List.of(),
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, List.of("name"), 100, 0,
        ModifiedDateRange.ALL, SearchSharingFilter.ALL);
    Object pv = result.getHits().get(0).getSourceAsMap().get("possibleValues");
    if (pv instanceof Map<?, ?> pvMap) {
      assertTrue(Set.of("termSources", "ruleKinds", "answersExpanded").containsAll(pvMap.keySet()),
          "only lightweight possibleValues metadata may be returned in _source, never answer arrays: " + pvMap.keySet());
    }
  }

  /**
   * Verifies specificity ranking, standalone value-constraint preference, preferred-over-synonym ranking,
   * exact-over-case-insensitive IRI ranking, cardinality filtering, and lightweight valueCount + matchedValues
   * projection without returning possibleValues in _source.
   */
  @Test
  void rankingCardinalitySynonymsAndMetadataProjectionWorkEndToEnd() throws Exception {
    String rankIndex = "cedar-vc-rank-it-" + UUID.randomUUID();
    ObjectMapper mapper = new ObjectMapper();
    try (var input = ValueConstraintSearchIT.class.getResourceAsStream("/cedar-search.json")) {
      assertNotNull(input);
      var definition = mapper.readTree(input);
      client.indices().create(new CreateIndexRequest(rankIndex)
          .settings(definition.get("settings").toString(), XContentType.JSON)
          .mapping(definition.at("/mappings/_doc").toString(), XContentType.JSON), RequestOptions.DEFAULT);
    }
    try {
      OpensearchConfig os = mapper.readValue("""
          {"indexes":{"searchIndex":{"name":"%s"}},"maxResultWindow":100,"searchContextKeepAlive":60000}
          """.formatted(rankIndex), OpensearchConfig.class);
      var rankWorker = new ElasticsearchPermissionEnabledContentSearchingWorker(os, client);
      CedarConfig cfg = mock(CedarConfig.class, RETURNS_DEEP_STUBS);
      when(cfg.getElasticsearchConfig()).thenReturn(os);
      when(cfg.getTrustedFolders().getFoldersMap()).thenReturn(Map.of());
      var rankService = new NodeSearchingService(cfg, client);

      String compactVc = REPO + "value-constraints/20000000-0000-4000-8000-000000000001";
      String largeVc = REPO + "value-constraints/20000000-0000-4000-8000-000000000002";
      String overCapVc = REPO + "value-constraints/20000000-0000-4000-8000-000000000003";
      String compactField = REPO + "template-fields/20000000-0000-4000-8000-000000000004";
      String prefVc = REPO + "value-constraints/20000000-0000-4000-8000-000000000005";
      String synVc = REPO + "value-constraints/20000000-0000-4000-8000-000000000006";

      List<IndexingDocumentDocument> docs = List.of(
          rankDoc(versioned(new FolderServerValueConstraint(), compactVc, "Smoking Status", "1.0.0", BiboStatus.PUBLISHED, true),
              new PossibleValues(Set.of("Former Smoker", "Never Smoker", "Current Smoker", "Unknown"),
                  Set.of("http://example.org/smoke#C1"), Set.of("C1"), Set.of(), 4)),
          rankDoc(versioned(new FolderServerValueConstraint(), largeVc, "Aaa Catch All Smoking", "1.0.0", BiboStatus.PUBLISHED, true),
              new PossibleValues(Stream.concat(Stream.of("Former Smoker"),
                  IntStream.rangeClosed(1, 265).mapToObj(i -> "Extra " + i)).collect(Collectors.toSet()),
                  Set.of("http://example.org/smoke#C1"), Set.of("C1"), Set.of(), 266)),
          rankDoc(versioned(new FolderServerValueConstraint(), overCapVc, "Aaa Huge Branch", "1.0.0", BiboStatus.PUBLISHED, true),
              new PossibleValues(Set.of("Former Smoker"), Set.of("http://example.org/smoke#branch"), Set.of(), Set.of(), null)),
          rankDoc(versioned(new FolderServerField(), compactField, "Aaa Smoking Field", "1.0.0", BiboStatus.PUBLISHED, true),
              new PossibleValues(Set.of("Former Smoker", "Never Smoker", "Current Smoker", "Unknown"),
                  Set.of("http://example.org/smoke#C1"), Set.of("C1"), Set.of(), 4)),
          rankDoc(versioned(new FolderServerValueConstraint(), prefVc, "Zzz Direct Label", "1.0.0", BiboStatus.PUBLISHED, true),
              new PossibleValues(Set.of("MCDK", "Other"), Set.of("http://example.org/case#mcdk"), Set.of(), Set.of(), 2)),
          rankDoc(versioned(new FolderServerValueConstraint(), synVc, "Aaa Kidney Synonym", "1.0.0", BiboStatus.PUBLISHED, true),
              new PossibleValues(Set.of("Multicystic kidney dysplasia", "Normal"),
                  Set.of("http://example.org/case#MCDK"), Set.of("HP:0000003", "HP_0000003"),
                  Set.of("MCDK", "Multicystic renal dysplasia"), 2)));
      new ElasticsearchIndexingWorker(rankIndex, client).addRebuildBatch(docs);
      client.indices().refresh(new RefreshRequest(rankIndex), RequestOptions.DEFAULT);

      CedarRequestContext owner = context(OWNER);

      // 1. Specificity + standalone VC preference over field copy (despite alphabetically earlier names on larger/field docs)
      FolderServerNodeListResponse ranked = rankService.search(owner, "[pv]=\"Former Smoker\"", null, List.of(),
          ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, List.of(), 10, 0,
          "https://resource.metadatacenter.orgx/search", ModifiedDateRange.ALL, SearchSharingFilter.ALL);
      assertEquals(List.of(compactVc, largeVc, overCapVc, compactField),
          ranked.getResources().stream().map(FolderServerResourceExtract::getId).toList());

      // 2. valueCount and matchedValues populated without exposing possibleValues in _source
      FolderServerValueConstraintExtract first = assertInstanceOf(FolderServerValueConstraintExtract.class,
          ranked.getResources().get(0));
      assertEquals(4, first.getValueCount());
      assertNotNull(first.getMatchedValues());
      assertEquals(1, first.getMatchedValues().size());
      assertTrue("Former Smoker".equalsIgnoreCase(first.getMatchedValues().get(0)),
          "expected Former Smoker highlight, got " + first.getMatchedValues());
      FolderServerFieldExtract fourth = assertInstanceOf(FolderServerFieldExtract.class, ranked.getResources().get(3));
      assertEquals(4, fourth.getValueCount());
      assertNotNull(fourth.getMatchedValues());
      assertTrue("Former Smoker".equalsIgnoreCase(fourth.getMatchedValues().get(0)));
      FolderServerValueConstraintExtract third = assertInstanceOf(FolderServerValueConstraintExtract.class,
          ranked.getResources().get(2));
      assertNull(third.getValueCount(), "over-cap branch omits valueCount");

      // Phrase [pv] query returns original-cased highlighted label values (capped at 3)
      FolderServerNodeListResponse phraseRes = rankService.search(owner, "[pv]smoker", null, List.of("value-constraint"),
          ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, List.of(), 10, 0,
          "https://resource.metadatacenter.orgx/search", ModifiedDateRange.ALL, SearchSharingFilter.ALL);
      FolderServerValueConstraintExtract phraseFirst = assertInstanceOf(FolderServerValueConstraintExtract.class,
          phraseRes.getResources().stream().filter(r -> r.getId().equals(compactVc)).findFirst().orElseThrow());
      assertNotNull(phraseFirst.getMatchedValues());
      assertEquals(3, phraseFirst.getMatchedValues().size());
      assertTrue(phraseFirst.getMatchedValues().contains("Former Smoker"),
          "text highlight should preserve original case: " + phraseFirst.getMatchedValues());

      // Plain non-[pv] search returns valueCount but omits matchedValues
      FolderServerNodeListResponse plain = rankService.search(owner, "Smoking", null, List.of("value-constraint"),
          ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, List.of(), 10, 0,
          "https://resource.metadatacenter.orgx/search", ModifiedDateRange.ALL, SearchSharingFilter.ALL);
      FolderServerSchemaArtifactExtract plainFirst = assertInstanceOf(FolderServerSchemaArtifactExtract.class,
          plain.getResources().stream().filter(r -> r.getId().equals(compactVc)).findFirst().orElseThrow());
      assertEquals(4, plainFirst.getValueCount());
      assertNull(plainFirst.getMatchedValues());

      // 3. Cardinality filters (exact and range) agree across search, searchDeep, and continuation
      var exactFour = java.util.Optional.of(ValueCountFilter.exact(4));
      assertEquals(Set.of(compactVc), Set.copyOf(hitIds(rankWorker.search(owner, "[pv]=\"Former Smoker\"",
          List.of("value-constraint"), ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null,
          List.of(), 10, 0, ModifiedDateRange.ALL, SearchSharingFilter.ALL, java.util.Optional.empty(),
          List.of(), List.of(), exactFour))));
      assertEquals(Set.of(compactVc), Set.copyOf(hitIds(rankWorker.searchDeep(owner, "[pv]=\"Former Smoker\"",
          List.of("value-constraint"), ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null,
          List.of(), 10, 0, ModifiedDateRange.ALL, SearchSharingFilter.ALL, java.util.Optional.empty(),
          List.of(), List.of(), exactFour))));
      assertEquals(Set.of(compactVc), Set.copyOf(hitIds(rankWorker.searchDeepPage(owner, "[pv]=\"Former Smoker\"",
          List.of("value-constraint"), ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null,
          List.of(), 10, null, null, ModifiedDateRange.ALL, SearchSharingFilter.ALL, java.util.Optional.empty(),
          List.of(), List.of(), exactFour).result())));

      var bounded = java.util.Optional.of(new ValueCountFilter(2, 10));
      assertEquals(Set.of(compactVc, compactField, prefVc, synVc), Set.copyOf(hitIds(rankWorker.search(owner, null,
          List.of(), ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null,
          List.of("name"), 10, 0, ModifiedDateRange.ALL, SearchSharingFilter.ALL, java.util.Optional.empty(),
          List.of(), List.of(), bounded))));

      // 4. Preferred label strictly outranks synonym match
      SearchResponseResult synRanked = rankWorker.search(owner, "[pv]=MCDK", List.of("value-constraint"),
          ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, List.of(), 10, 0,
          ModifiedDateRange.ALL, SearchSharingFilter.ALL);
      assertEquals(List.of(prefVc, synVc), hitIds(synRanked));

      // 5. Exact-case IRI outranks case-insensitive IRI fallback, and both match
      SearchResponseResult iriRanked = rankWorker.search(owner, "[pv]=http://example.org/case#MCDK",
          List.of("value-constraint"), ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null,
          List.of(), 10, 0, ModifiedDateRange.ALL, SearchSharingFilter.ALL);
      assertEquals(List.of(synVc, prefVc), hitIds(iriRanked));
    } finally {
      client.indices().delete(new DeleteIndexRequest(rankIndex), RequestOptions.DEFAULT);
    }
  }

  private static IndexingDocumentDocument rankDoc(FolderServerSchemaArtifact node, PossibleValues values) {
    node.setOwnedBy(OWNER);
    IndexingDocumentDocument doc = new IndexingDocumentDocument(node.getId());
    doc.setInfo(org.metadatacenter.model.folderserver.info.FolderServerNodeInfo.fromNode(node));
    doc.setSummaryText(node.getName());
    CedarNodeMaterializedPermissions perms = new CedarNodeMaterializedPermissions(node.getResourceId(), null);
    perms.setUserRole(OWNER, ResourceRole.MANAGER);
    doc.setMaterializedPermissions(perms);
    doc.setMaterializedCategories(new CedarNodeMaterializedCategories(node.getId()));
    doc.setPossibleValues(values);
    return doc;
  }

  /**
   * The index holds graph metadata and permission facts for a constraint and, of its rules, only the datatype it
   * states and the answers it lists.
   */
  @Test
  void theIndexedDocumentHoldsNoOtherRuleContent() throws Exception {
    for (String id : VALUE_CONSTRAINTS) {
      String raw = client.get(new GetRequest(INDEX, id), RequestOptions.DEFAULT).getSourceAsString();
      JsonNode source = JsonMapper.STRICT_MAPPER.readTree(raw);
      assertEquals(id, source.get("cid").asText());
      assertEquals("value-constraint", source.at("/info/resourceType").asText());
      assertEquals(DATATYPES.get(id), source.at("/info/datatype").asText(), id);
      assertFalse(source.hasNonNull("infoFields"), id);
      assertEquals(ANSWERS.containsKey(id), source.has("possibleValues"), id);
      String withoutDatatype = raw.replace("\"datatype\":\"" + DATATYPES.get(id) + "\"", "");
      for (String rule : List.of("_valueConstraints", "datatype", "regex", "minLength", "xsd:")) {
        assertFalse(withoutDatatype.contains(rule), id + " must not carry " + rule);
      }
    }
    for (String id : OTHERS) {
      String raw = client.get(new GetRequest(INDEX, id), RequestOptions.DEFAULT).getSourceAsString();
      assertTrue(JsonMapper.STRICT_MAPPER.readTree(raw).at("/info/datatype").isMissingNode(), id);
    }
    assertEquals(Set.of(), ids(context(OWNER), "xsd", List.of()));
  }

  /**
   * Search returns each value constraint's datatype and can keep only the constraints of given datatypes, on every
   * path, counted before paging. A permission projection, which carries graph facts alone, keeps the datatype.
   */
  @Test
  void searchReturnsAndFiltersByTheValueConstraintDatatype() throws Exception {
    CedarRequestContext owner = context(OWNER);
    FolderServerNodeListResponse page = searchingService.search(owner, null, null, List.of("value-constraint"),
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, List.of("name"), 10, 0,
        "https://resource.metadatacenter.orgx/search", ModifiedDateRange.ALL, SearchSharingFilter.ALL);
    for (FolderServerResourceExtract hit : page.getResources()) {
      FolderServerValueConstraintExtract constraint = assertInstanceOf(FolderServerValueConstraintExtract.class, hit);
      assertEquals(DATATYPES.get(constraint.getId()), constraint.getDatatype(), constraint.getId());
      assertTrue(JsonMapper.STRICT_MAPPER.valueToTree(constraint).has("datatype"));
    }

    for (var filter : List.of(
        Map.entry(List.of("xsd:string"), Set.of(SPECIMEN, SPECIMEN_DRAFT)),
        Map.entry(List.of("xsd:decimal", "iri"), Set.of(PERCENT, VIABILITY)),
        Map.entry(List.of("xsd:boolean"), Set.<String>of()))) {
      for (List<String> types : List.of(List.<String>of(), List.of("value-constraint"), List.of("field", "value-constraint"))) {
        Set<String> expected = filter.getValue();
        assertEquals(expected, Set.copyOf(hitIds(worker.search(owner, null, types, ResourceVersionFilter.ALL,
            ResourcePublicationStatusFilter.ALL, null, List.of("name"), 100, 0, ModifiedDateRange.ALL,
            SearchSharingFilter.ALL, java.util.Optional.empty(), filter.getKey(), List.of()))), filter.getKey() + " " + types);
        SearchResponseResult deep = worker.searchDeep(owner, null, types, ResourceVersionFilter.ALL,
            ResourcePublicationStatusFilter.ALL, null, List.of("name"), 1, 0, ModifiedDateRange.ALL,
            SearchSharingFilter.ALL, java.util.Optional.empty(), filter.getKey(), List.of());
        assertEquals(expected.size(), deep.getTotalCount(), "deep " + filter.getKey());
        DeepSearchPage walk = worker.searchDeepPage(owner, null, types, ResourceVersionFilter.ALL,
            ResourcePublicationStatusFilter.ALL, null, List.of("name"), 100, null, null, ModifiedDateRange.ALL,
            SearchSharingFilter.ALL, java.util.Optional.empty(), filter.getKey(), List.of());
        assertEquals(expected, Set.copyOf(hitIds(walk.result())), "continuation " + filter.getKey());
        assertEquals(expected.size(), walk.result().getTotalCount());
      }
    }

    try {
      CedarNodeMaterializedPermissions granted = initialPermissions(VIABILITY);
      granted.setUserRole(READER, ResourceRole.VIEWER);
      project(VIABILITY, granted);
      String raw = client.get(new GetRequest(INDEX, VIABILITY), RequestOptions.DEFAULT).getSourceAsString();
      assertEquals("iri", JsonMapper.STRICT_MAPPER.readTree(raw).at("/info/datatype").asText(),
          "a permission projection must keep the recorded datatype");
      assertEquals(Set.of(VIABILITY), Set.copyOf(hitIds(worker.search(context(READER), null, List.of(),
          ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, List.of("name"), 100, 0,
          ModifiedDateRange.ALL, SearchSharingFilter.ALL, java.util.Optional.empty(), List.of("iri"), List.of()))));
    } finally {
      project(VIABILITY, initialPermissions(VIABILITY));
    }
  }

  private static List<String> run(String path, CedarRequestContext context, List<String> types,
                                  ResourceVersionFilter version, ResourcePublicationStatusFilter status,
                                  String category, SearchSharingFilter sharing, List<String> sort, int pageSize,
                                  int expectedTotal) throws Exception {
    List<String> ids = new ArrayList<>();
    if (path.equals("continuation")) {
      String pointInTime = null;
      Object[] after = null;
      try {
        for (int page = 0; page < 20; page++) {
          DeepSearchPage result = worker.searchDeepPage(context, null, types, version, status, category, sort,
              pageSize, pointInTime, after, ModifiedDateRange.ALL, sharing);
          if (page == 0) assertEquals(expectedTotal, result.result().getTotalCount(), path);
          ids.addAll(hitIds(result.result()));
          pointInTime = result.pointInTimeId();
          after = result.nextSearchAfter();
          if (pointInTime == null) break;
        }
        assertNull(pointInTime, "the walk must end");
      } finally {
        if (pointInTime != null) {
          client.deletePit(new org.opensearch.action.search.DeletePitRequest(pointInTime), RequestOptions.DEFAULT);
        }
      }
      return ids;
    }
    for (int offset = 0; offset < Math.max(expectedTotal, 1); offset += pageSize) {
      SearchResponseResult result = path.equals("search")
          ? worker.search(context, null, types, version, status, category, sort, pageSize, offset,
              ModifiedDateRange.ALL, sharing)
          : worker.searchDeep(context, null, types, version, status, category, sort, pageSize, offset,
              ModifiedDateRange.ALL, sharing);
      assertEquals(expectedTotal, result.getTotalCount(), path + " offset " + offset);
      ids.addAll(hitIds(result));
    }
    return ids;
  }

  private static Set<String> ids(CedarRequestContext context, List<String> types, SearchSharingFilter sharing)
      throws Exception {
    SearchResponseResult result = worker.search(context, null, types, ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, List.of("name"), 100, 0, ModifiedDateRange.ALL, sharing);
    assertEquals(result.getHits().size(), result.getTotalCount());
    return Set.copyOf(hitIds(result));
  }

  private static Set<String> ids(CedarRequestContext context, String query, List<String> types) throws Exception {
    SearchResponseResult result = worker.search(context, query, types, ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, List.of("name"), 100, 0, ModifiedDateRange.ALL,
        SearchSharingFilter.ALL);
    assertEquals(result.getHits().size(), result.getTotalCount());
    return Set.copyOf(hitIds(result));
  }

  private static List<String> hitIds(SearchResponseResult result) {
    return result.getHits().stream().map(SearchHit::getId).toList();
  }

  /** The live permission projection: graph-derived fields replaced in place, content left as it was. */
  private static void project(String id, CedarNodeMaterializedPermissions permissions) throws Exception {
    IndexingDocumentDocument projection = document(NODES.get(id), permissions, initialCategories(NODES.get(id)));
    var writer = new ElasticsearchIndexingWorker(INDEX, client);
    assertTrue(writer.updatePermissionProjection(new ElasticsearchIndexingWorker.PermissionPatch(
        NodeIndexingService.permissionProjectionFields(projection), writer.versionOf(id)), id));
  }

  /**
   * Builds the document a rebuild builds. The artifact-content extractor is replaced, so a value
   * constraint proves that the indexer confirms its stored definition and reads only its datatype and listed answers from it.
   */
  private static IndexingDocumentDocument document(FileSystemResource node, CedarNodeMaterializedPermissions permissions,
                                                   CedarNodeMaterializedCategories categories) throws Exception {
    try (var extractors = mockConstruction(TemplateInstanceContentExtractor.class, (extractor, context) -> {
      when(extractor.generateSchemaContent(any(), any(), anyBoolean())).thenReturn(
          new TemplateInstanceContentExtractor.SchemaContent(List.of(), ANSWERS.get(node.getId())));
      when(extractor.storedConstraint(any(), any(), anyBoolean())).thenReturn(
          new TemplateInstanceContentExtractor.StoredConstraint(DATATYPES.get(node.getId()), ANSWERS.get(node.getId())));
    })) {
      CedarConfig config = mock(CedarConfig.class, RETURNS_DEEP_STUBS);
      NodeIndexingService service = new NodeIndexingService(config, INDEX, client);
      IndexingDocumentDocument document = service.createIndexDocumentWithParent(node, permissions, categories,
          null, PARENT);
      if (node.getType() == CedarResourceType.VALUE_CONSTRAINT) {
        TemplateInstanceContentExtractor extractor = extractors.constructed().get(0);
        verify(extractor).storedConstraint(node.getId(), null, true);
        verifyNoMoreInteractions(extractor);
      }
      return document;
    }
  }

  private static CedarNodeMaterializedPermissions initialPermissions(String id) {
    CedarNodeMaterializedPermissions permissions =
        new CedarNodeMaterializedPermissions(NODES.get(id).getResourceId(), null);
    permissions.setUserRole(OWNER, ResourceRole.MANAGER);
    if (id.equals(PERCENT)) {
      permissions.setUserRole(READER, ResourceRole.VIEWER);
    }
    return permissions;
  }

  private static CedarNodeMaterializedCategories initialCategories(FileSystemResource node) {
    if (node.getType() == CedarResourceType.FOLDER) return null;
    CedarNodeMaterializedCategories categories = new CedarNodeMaterializedCategories(node.getId());
    if (node.getId().equals(SPECIMEN) || node.getId().equals(TEMPLATE)) {
      categories.addCategory(CATEGORY);
    }
    return categories;
  }

  private static <T extends FolderServerSchemaArtifact> T versioned(T artifact, String id, String name, String version,
                                                                   BiboStatus status, boolean latest) {
    artifact.setId(id);
    artifact.setName(name);
    artifact.setDescription(name + " used by the specimen protocol.");
    artifact.setVersion(version);
    artifact.setPublicationStatus(status.getValue());
    artifact.setLatestVersion(latest);
    artifact.setLatestPublishedVersion(status == BiboStatus.PUBLISHED);
    artifact.setLatestDraftVersion(status == BiboStatus.DRAFT);
    return artifact;
  }

  private static void node(FileSystemResource node) {
    node.setOwnedBy(OWNER);
    NODES.put(node.getId(), node);
  }

  private static CedarRequestContext context(String userId) {
    CedarUser user = new CedarUser();
    user.setId(userId);
    CedarRequestContext context = mock(CedarRequestContext.class);
    when(context.getCedarUser()).thenReturn(user);
    return context;
  }

  private static void refresh() throws Exception {
    client.indices().refresh(new RefreshRequest(INDEX), RequestOptions.DEFAULT);
  }
}
