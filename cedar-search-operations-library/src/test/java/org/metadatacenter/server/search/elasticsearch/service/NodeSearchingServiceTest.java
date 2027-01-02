package org.metadatacenter.server.search.elasticsearch.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.http.HttpHost;
import org.apache.lucene.search.TotalHits;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.OpensearchConfig;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.error.CedarErrorReasonKey;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.http.CedarResponseStatus;
import org.metadatacenter.model.request.ModifiedDateRange;
import org.metadatacenter.model.request.SearchSharingFilter;
import org.metadatacenter.constant.HttpConstants;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FolderServerCategory;
import org.metadatacenter.model.folderserver.extract.FolderServerArtifactExtract;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.model.response.FolderServerNodeListResponse;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.CategoryServiceSession;
import org.metadatacenter.server.search.elasticsearch.FakeOpenSearch;
import org.metadatacenter.server.search.elasticsearch.worker.BooleanAnswerFilter;
import org.metadatacenter.server.search.elasticsearch.worker.ElasticsearchIndexingWorker;
import org.metadatacenter.server.search.elasticsearch.worker.ElasticsearchPermissionEnabledContentSearchingWorker;
import org.metadatacenter.server.security.model.permission.resource.ResourceCapability;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;
import org.mockito.MockedStatic;
import org.opensearch.OpenSearchStatusException;
import org.opensearch.action.search.CreatePitRequest;
import org.opensearch.action.search.CreatePitResponse;
import org.opensearch.action.search.SearchRequest;
import org.opensearch.action.search.SearchResponse;
import org.opensearch.action.search.SearchResponse.Clusters;
import org.opensearch.action.search.SearchResponseSections;
import org.opensearch.action.search.ShardSearchFailure;
import org.opensearch.client.RequestOptions;
import org.opensearch.client.RestClient;
import org.opensearch.client.RestHighLevelClient;
import org.opensearch.core.common.bytes.BytesArray;
import org.opensearch.core.rest.RestStatus;
import org.opensearch.search.DocValueFormat;
import org.opensearch.search.SearchHit;
import org.opensearch.search.SearchHits;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * What the resource server's searches answer with, built from what OpenSearch returns. The query the
 * worker sends is tested with the worker. These pin the service's own decisions: every page of a
 * continued walk reports the total its first page counted, each result carries what the searching
 * user may do with it, and a refused continuation reaches the caller as the refusal it is.
 *
 * <p>The tests that start an in-process cluster send what the service sends over the wire and read
 * back what a cluster answers, so they pin what a user sees: which results a search returns, in what
 * order a walk delivers them, and which continuations it refuses.</p>
 */
@Tag("integration")
class NodeSearchingServiceTest {

  private static final String TEMPLATE_ID = "https://repo.metadatacenter.org/templates/33333333-3333-3333-3333-333333333333";
  private static final String INDEX = "cedar-search";
  private static final String READER = "user-1|viewer";
  private static final String URL = "https://resource.metadatacenter.orgx/search-deep";
  private static final String FOLDER_ID = "https://repo.metadatacenter.org/folders/44444444-4444-4444-4444-444444444444";
  private static final String CATEGORY_ID = "https://repo.metadatacenter.org/categories/55555555-5555-5555-5555-555555555555";

  private CedarConfig config;
  private RestHighLevelClient client;
  private NodeSearchingService service;
  private CedarRequestContext context;
  private MockedStatic<CedarDataServices> dataServices;
  private FakeOpenSearch openSearch;
  private RestHighLevelClient clusterClient;
  private NodeSearchingService clusterService;

  @BeforeEach
  void setUp() throws Exception {
    OpensearchConfig opensearch = new ObjectMapper().readValue(
        "{\"indexes\":{\"searchIndex\":{\"name\":\"cedar-search\"}},\"maxResultWindow\":3,\"searchContextKeepAlive\":60000}",
        OpensearchConfig.class);
    config = mock(CedarConfig.class, RETURNS_DEEP_STUBS);
    when(config.getElasticsearchConfig()).thenReturn(opensearch);
    when(config.getTrustedFolders().getFoldersMap()).thenReturn(Map.of());
    client = mock(RestHighLevelClient.class);
    when(client.createPit(any(CreatePitRequest.class), any(RequestOptions.class)))
        .thenReturn(new CreatePitResponse("pit-opened", 0L, 1, 1, 0, 0, ShardSearchFailure.EMPTY_ARRAY));
    service = new NodeSearchingService(config, client);

    CedarUser user = new CedarUser();
    user.setId("user-1");
    context = mock(CedarRequestContext.class);
    when(context.getCedarUser()).thenReturn(user);
    CedarDataServices services = mock(CedarDataServices.class);
    when(services.getCategoryServiceSession(any())).thenReturn(mock(CategoryServiceSession.class));
    dataServices = mockStatic(CedarDataServices.class);
    dataServices.when(CedarDataServices::getInstance).thenReturn(services);
  }

  @AfterEach
  void tearDown() throws Exception {
    dataServices.close();
    if (openSearch != null) {
      clusterClient.close();
      openSearch.close();
    }
  }

  @Test
  void booleanSearchKeepsTheFilterWhenBuildingPages() throws Exception {
    var answer = java.util.Optional.of(new BooleanAnswerFilter("https://example.org/templates/probe", "/frozen", "false"));
    when(client.search(any(SearchRequest.class), any(RequestOptions.class))).thenAnswer(invocation -> {
      SearchRequest request = invocation.getArgument(0);
      assertTrue(request.source().query().toString().contains("booleanAnswers.values"));
      assertTrue(request.source().query().toString().contains("user-1|viewer"));
      return response(7);
    });
    var url = URL + "?boolean_template=https%3A%2F%2Fexample.org%2Ftemplates%2Fprobe&boolean_path=%2Ffrozen&boolean_state=false";
    var listing = service.search(context, null, null, List.of("instance"), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, List.of(), 2, 1, url, ModifiedDateRange.ALL, SearchSharingFilter.ALL, answer);
    assertEquals(7, listing.getTotalCount());
    assertTrue(listing.getPaging().get(HttpConstants.HEADER_LINK_TYPE_NEXT).toString().contains("boolean_state=false"));
    var page = service.searchDeepPage(context, null, null, List.of("instance"), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, List.of(), 2, 0, 0, null, null, url, ModifiedDateRange.ALL,
        SearchSharingFilter.ALL, answer);
    assertEquals(7, page.response().getTotalCount());
  }

  @Test
  void everyPageOfAWalkReportsTheTotalItsFirstPageCounted() throws Exception {
    when(client.search(any(SearchRequest.class), any(RequestOptions.class)))
        .thenReturn(response(40, hit(0, "user-1|viewer"), hit(1, "user-1|viewer")))
        .thenReturn(response(0, hit(2, "user-1|viewer"), hit(3, "user-1|viewer")));

    DeepSearchPageResponse first = page(null, 0, 0, null);
    DeepSearchPageResponse next = page(first.pointInTimeId(), 2, first.response().getTotalCount(),
        first.nextSearchAfter());

    assertEquals(40, first.response().getTotalCount());
    assertEquals(0, first.response().getCurrentOffset());
    assertEquals("pit-opened", first.pointInTimeId());
    assertEquals(40, next.response().getTotalCount(),
        "a continued page counts nothing, so it must report the total the walk began with");
    assertEquals(2, next.response().getCurrentOffset());
    assertEquals("pit-opened", next.pointInTimeId());
  }

  @Test
  void eachResultCarriesWhatTheSearchingUserMayDoWithIt() throws Exception {
    when(client.search(any(SearchRequest.class), any(RequestOptions.class)))
        .thenReturn(response(2, hit(0, "user-1|editor"), hit(1, null)));

    FolderServerNodeListResponse listing = page(null, 0, 0, null).response();

    List<? extends FolderServerResourceExtract> results = listing.getResources();
    assertEquals(2, results.size());
    assertSame(ResourceRole.EDITOR, results.get(0).getCurrentUserPermissions().getRole());
    assertTrue(results.get(0).getCurrentUserPermissions().isCanEdit());
    assertFalse(results.get(0).getCurrentUserPermissions().isCanWrite());
    assertEquals(null, results.get(1).getCurrentUserPermissions().getRole(),
        "a result that holds none of the searching user's keys gives the searching user nothing");
    assertFalse(results.get(1).getCurrentUserPermissions().isCanRead());
    assertEquals("kidney", listing.getRequest().getQ());
  }

  /**
   * A folder result is judged by the folder rules, so a manager may create in it but not copy it. An
   * artifact result is judged by the artifact rules, which offer copying and never creating inside.
   */
  @Test
  void aFolderResultIsJudgedByTheFolderRulesAndAnArtifactByTheArtifactRules() throws Exception {
    when(client.search(any(SearchRequest.class), any(RequestOptions.class)))
        .thenReturn(response(2, typedHit(0, "folder", FOLDER_ID, "user-1|manager", null),
            typedHit(1, "template", TEMPLATE_ID, "user-1|manager", null)));

    List<? extends FolderServerResourceExtract> results = search(List.of("folder", "template")).getResources();

    var folder = results.get(0).getCurrentUserPermissions();
    var template = results.get(1).getCurrentUserPermissions();
    assertTrue(folder.getCapabilities().contains(ResourceCapability.CREATE_IN_FOLDER), folder.getCapabilities()::toString);
    assertFalse(folder.isCanCopy());
    assertFalse(template.getCapabilities().contains(ResourceCapability.CREATE_IN_FOLDER),
        template.getCapabilities()::toString);
    assertTrue(template.isCanCopy());
    assertEquals(null, folder.getCreateDraftErrorKey(), "a folder is not versioned, so no versioning answer applies");
    assertEquals(CedarErrorKey.VERSIONING_ONLY_BY_OWNER, template.getCreateDraftErrorKey());
  }

  /** An artifact in a trusted folder names who trusts it; one elsewhere names nobody. */
  @Test
  void anArtifactInATrustedFolderNamesWhoTrustsIt() throws Exception {
    when(config.getTrustedFolders().getFoldersMap()).thenReturn(Map.of(FOLDER_ID + "-trusted", "CEDAR"));
    service = new NodeSearchingService(config, client);
    when(client.search(any(SearchRequest.class), any(RequestOptions.class)))
        .thenReturn(response(2, typedHit(0, "template", TEMPLATE_ID, "user-1|viewer", FOLDER_ID + "-trusted"),
            typedHit(1, "template", TEMPLATE_ID, "user-1|viewer", FOLDER_ID + "-other")));

    List<? extends FolderServerResourceExtract> results = search(List.of("template")).getResources();

    assertEquals("CEDAR", ((FolderServerArtifactExtract) results.get(0)).getTrustedBy());
    assertEquals(null, ((FolderServerArtifactExtract) results.get(1)).getTrustedBy());
  }

  /** The response repeats the request it answers, names the category searched and links its pages. */
  @Test
  void aSearchResponseRepeatsItsRequestAndLinksItsPages() throws Exception {
    FolderServerCategory category = new FolderServerCategory();
    category.setId(CATEGORY_ID);
    category.setName("Clinical");
    var categoryExtract = org.metadatacenter.model.folderserver.extract.FolderServerCategoryExtract.fromCategory(category);
    CategoryServiceSession categories = mock(CategoryServiceSession.class);
    when(categories.getCategoryPath(any())).thenReturn(List.of(categoryExtract));
    when(CedarDataServices.getInstance().getCategoryServiceSession(any())).thenReturn(categories);
    when(client.search(any(SearchRequest.class), any(RequestOptions.class)))
        .thenReturn(response(7, hit(0, "user-1|viewer"), hit(1, "user-1|viewer")));
    ModifiedDateRange modified = new ModifiedDateRange(100L, 400L);

    FolderServerNodeListResponse listing = service.search(context, "kidney", "search-1", List.of("template", "field"),
        ResourceVersionFilter.LATEST, ResourcePublicationStatusFilter.DRAFT, CATEGORY_ID, List.of("name"), 2, 2, URL,
        modified, SearchSharingFilter.ALL);

    var request = listing.getRequest();
    assertEquals(List.of(CedarResourceType.TEMPLATE, CedarResourceType.FIELD), request.getResourceTypes());
    assertEquals(ResourceVersionFilter.LATEST, request.getVersion());
    assertEquals(ResourcePublicationStatusFilter.DRAFT, request.getPublicationStatus());
    assertEquals(CATEGORY_ID, request.getCategoryId());
    assertEquals(2, request.getLimit());
    assertEquals(2, request.getOffset());
    assertEquals(List.of("name"), request.getSort());
    assertEquals("search-1", request.getId());
    assertEquals(modified, request.getModified());
    assertEquals(7, listing.getTotalCount());
    assertEquals(2, listing.getCurrentOffset());
    assertTrue(listing.getPaging().containsKey(HttpConstants.HEADER_LINK_TYPE_NEXT), listing.getPaging()::toString);
    assertTrue(listing.getPaging().containsKey(HttpConstants.HEADER_LINK_TYPE_PREV), listing.getPaging()::toString);
    assertEquals("Clinical", listing.getCategoryName());
    assertEquals(1, listing.getCategoryPath().size());
    assertEquals("Clinical", listing.getCategoryPath().get(0).getName());
    org.mockito.Mockito.verify(categories, org.mockito.Mockito.never()).getCategoryById(any());
  }

  /** A deep search and each page of a walk repeat the modification range they were asked for. */
  @Test
  void deepSearchesRepeatTheirModificationRange() throws Exception {
    when(client.search(any(SearchRequest.class), any(RequestOptions.class)))
        .thenReturn(response(2, hit(0, "user-1|viewer"), hit(1, "user-1|viewer")));
    ModifiedDateRange modified = new ModifiedDateRange(100L, 400L);

    FolderServerNodeListResponse deep = service.searchDeep(context, "kidney", null, List.of("template"),
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, null, 10, 0, URL, modified,
        SearchSharingFilter.ALL);
    DeepSearchPageResponse walk = service.searchDeepPage(context, "kidney", null, List.of("template"),
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, null, 2, 4, 0, null, null, URL, modified,
        SearchSharingFilter.ALL);

    assertEquals(modified, deep.getRequest().getModified());
    assertEquals(modified, walk.response().getRequest().getModified());
    assertEquals(4, walk.response().getCurrentOffset());
  }

  @Test
  void assembleResponseProjectsSourceTermSourcesAndAnswersExpandedAndMultiCategoryContract() throws Exception {
    SearchHit vcHit = new SearchHit(0);
    vcHit.sourceRef(new BytesArray("""
        {"info": {"@id": "https://repo.metadatacenter.org/value-constraints/11111111-1111-1111-1111-111111111111",
                  "resourceType": "value-constraint", "schema:name": "Kidney 0",
                  "ownedBy": "https://metadatacenter.org/users/owner"},
         "possibleValues": {"termSources": ["NCIT", "HP"], "ruleKinds": ["enumerated", "branch", "unknown"],
                            "answersExpanded": false}}
        """));
    reportRoleKey(vcHit, "user-1|viewer");
    vcHit.sortValues(new Object[]{1.0f, "cid-0"}, new DocValueFormat[]{DocValueFormat.RAW, DocValueFormat.RAW});
    vcHit.setDocumentField("possibleValues.valueCount",
        new org.opensearch.common.document.DocumentField("possibleValues.valueCount", List.of(42L)));
    when(client.search(any(SearchRequest.class), any(RequestOptions.class))).thenReturn(response(1, vcHit));

    org.metadatacenter.server.search.elasticsearch.worker.SearchFilters multiCat =
        org.metadatacenter.server.search.elasticsearch.worker.SearchFilters.builder()
            .categoryIds(List.of(CATEGORY_ID, CATEGORY_ID + "-2"))
            .created(new ModifiedDateRange(50L, 90L))
            .isBasedOn(TEMPLATE_ID)
            .build();
    FolderServerNodeListResponse listing = service.search(context, null, null, List.of("value-constraint"),
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, List.of("name"), 10, 0, URL, multiCat);

    var extract = (org.metadatacenter.model.folderserver.extract.FolderServerValueConstraintExtract)
        listing.getResources().get(0);
    assertEquals(42, extract.getValueCount());
    assertEquals(List.of("HP", "NCIT"), extract.getTermSources());
    assertEquals(List.of("branch", "enumerated"), extract.getRuleKinds());
    assertEquals(Boolean.FALSE, extract.getAnswersExpanded());
    assertEquals(null, listing.getRequest().getCategoryId());
    assertEquals(null, listing.getCategoryName());
    assertEquals(TEMPLATE_ID, listing.getRequest().getIsBasedOn());
    assertEquals(new ModifiedDateRange(50L, 90L), listing.getRequest().getCreated());
    // Verify created stays @JsonIgnore on NodeListRequest (zero OpenAPI schema churn).
    String reqJson = org.metadatacenter.util.json.JsonMapper.STRICT_MAPPER.writeValueAsString(listing.getRequest());
    assertFalse(reqJson.contains("created"), reqJson);
    assertFalse(reqJson.contains("modified"), reqJson);
  }

  @Test
  void disablingIndexedPermissionsOmitsRoleProbeAndSkipsPerHitPermissionAssembly() throws Exception {
    List<String> sources = new ArrayList<>();
    when(client.search(any(SearchRequest.class), any(RequestOptions.class))).thenAnswer(invocation -> {
      SearchRequest req = invocation.getArgument(0);
      sources.add(req.source().toString());
      return response(1, hit(0, null));
    });

    FolderServerNodeListResponse listing = service.search(context, "kidney", null, List.of("template"),
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, List.of(), 10, 0, URL,
        org.metadatacenter.server.search.elasticsearch.worker.SearchFilters.NONE, false);

    assertEquals(1, listing.getResources().size());
    assertEquals(null, listing.getResources().get(0).getCurrentUserPermissions(),
        "callers that authorize live against the graph skip preliminary indexed permission assembly");
    assertFalse(sources.get(0).contains(ElasticsearchPermissionEnabledContentSearchingWorker.ROLE_KEY_QUERY),
        sources.get(0));
    assertTrue(sources.get(0).contains("user-1|viewer"), sources.get(0));
  }

  /**
   * A continuation whose snapshot has been released is answered with a 400 that tells the caller to
   * start again. Wrapping it as a processing failure would turn that into a 500 that says nothing.
   */
  @Test
  void anExpiredContinuationReachesTheCallerAsItsOwnRefusal() throws Exception {
    when(client.search(any(SearchRequest.class), any(RequestOptions.class)))
        .thenThrow(new OpenSearchStatusException("No search context found", RestStatus.NOT_FOUND));

    CedarException refused = assertThrows(CedarException.class,
        () -> page("pit-released", 2, 40, new Object[]{1.0f, "cid-1"}));

    assertSame(CedarErrorReasonKey.CONTINUATION_EXPIRED, refused.getErrorPack().getErrorReasonKey());
    assertSame(CedarResponseStatus.BAD_REQUEST, refused.getErrorPack().getStatus());
  }

  /**
   * A walk reads one snapshot of the index, so it delivers every match once, in the order asked for,
   * under one total, even when a match is written while the walk is under way. The snapshot is released
   * when the last page comes back short.
   */
  @Test
  void aDeepWalkDeliversEveryMatchOnceInOrderUnderOneTotal() throws Exception {
    startCluster();
    for (String name : List.of("Kidney G", "Kidney C", "Kidney E", "Kidney A", "Kidney F", "Kidney B", "Kidney D")) {
      index(name, READER, null);
    }
    index("Kidney Secret", "user-2|manager", null);
    index("Liver A", READER, null);

    List<String> delivered = new ArrayList<>();
    List<Long> totals = new ArrayList<>();
    DeepSearchPageResponse page = clusterPage(null, 0, 0, null);
    index("Kidney D2", READER, null);
    while (true) {
      delivered.addAll(names(page.response()));
      totals.add(page.response().getTotalCount());
      if (!page.hasMore()) {
        break;
      }
      page = clusterPage(page.pointInTimeId(), delivered.size(), page.response().getTotalCount(),
          page.nextSearchAfter());
    }

    assertEquals(List.of("Kidney A", "Kidney B", "Kidney C", "Kidney D", "Kidney E", "Kidney F", "Kidney G"), delivered);
    assertEquals(List.of(7L, 7L, 7L), totals);
    assertEquals(0, openSearch.openPointsInTime(), "a finished walk releases its snapshot");
  }

  /** An offset deep search reaches its page by skipping through one snapshot, which it releases afterwards. */
  @Test
  void anOffsetDeepSearchAnswersThePageAtItsOffsetWithTheWholeTotal() throws Exception {
    startCluster();
    for (String name : List.of("Kidney G", "Kidney C", "Kidney E", "Kidney A", "Kidney F", "Kidney B", "Kidney D")) {
      index(name, READER, null);
    }

    FolderServerNodeListResponse listing = clusterService.searchDeep(context, "kidney", null, List.of("template"),
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, List.of("name"), 2, 4, URL, ModifiedDateRange.ALL,
        SearchSharingFilter.ALL);

    assertEquals(List.of("Kidney E", "Kidney F"), names(listing));
    assertEquals(7, listing.getTotalCount());
    assertEquals(0, openSearch.openPointsInTime());
  }

  /** The permission clause is part of the query, so a result the searcher may not read is neither shown nor counted. */
  @Test
  void everySearchHidesAndLeavesUncountedWhatTheSearcherMayNotRead() throws Exception {
    startCluster();
    index("Kidney Granted", READER, null);
    index("Kidney Public", null, "read");
    index("Kidney Private", "user-2|manager", null);

    List<FolderServerNodeListResponse> listings = List.of(
        clusterService.search(context, "kidney", null, List.of("template"), ResourceVersionFilter.ALL,
            ResourcePublicationStatusFilter.ALL, null, null, 10, 0, URL, ModifiedDateRange.ALL, SearchSharingFilter.ALL),
        clusterService.searchDeep(context, "kidney", null, List.of("template"), ResourceVersionFilter.ALL,
            ResourcePublicationStatusFilter.ALL, null, null, 10, 0, URL, ModifiedDateRange.ALL, SearchSharingFilter.ALL),
        clusterPage(null, 0, 0, null).response());

    for (FolderServerNodeListResponse listing : listings) {
      assertEquals(Set.of("Kidney Granted", "Kidney Public"), Set.copyOf(names(listing)));
      assertEquals(2, listing.getTotalCount());
    }
  }

  /**
   * A result's role comes from the searching user's own keys, which the cluster reports by name, and
   * not from the document's users list, which the answer leaves out. The role is the same on every
   * kind of search and however many other principals the list names.
   */
  @Test
  void aResultsRoleComesFromTheSearchersOwnKeysHoweverLongTheUsersList() throws Exception {
    startCluster();
    List<String> crowd = new java.util.ArrayList<>();
    for (int i = 0; i < 2000; i++) {
      crowd.add("https://metadatacenter.org/users/member-" + i + "|manager");
    }
    List<String> withReader = new java.util.ArrayList<>(crowd);
    withReader.addAll(List.of("user-1|editor", "user-1|viewer"));
    indexGranted("Kidney Crowded", null, withReader);
    indexGranted("Kidney Everybody", "write", crowd);

    List<FolderServerNodeListResponse> listings = List.of(
        clusterService.search(context, "kidney", null, List.of("template"), ResourceVersionFilter.ALL,
            ResourcePublicationStatusFilter.ALL, null, List.of("name"), 10, 0, URL, ModifiedDateRange.ALL,
            SearchSharingFilter.ALL),
        clusterService.searchDeep(context, "kidney", null, List.of("template"), ResourceVersionFilter.ALL,
            ResourcePublicationStatusFilter.ALL, null, List.of("name"), 10, 0, URL, ModifiedDateRange.ALL,
            SearchSharingFilter.ALL),
        clusterPage(null, 0, 0, null).response());

    for (FolderServerNodeListResponse listing : listings) {
      List<? extends FolderServerResourceExtract> results = listing.getResources();
      assertEquals(List.of("Kidney Crowded", "Kidney Everybody"), names(listing));
      assertSame(ResourceRole.EDITOR, results.get(0).getCurrentUserPermissions().getRole());
      assertSame(ResourceRole.MANAGER, results.get(1).getCurrentUserPermissions().getRole(),
          "a resource everybody may write gives the searching user the manager's role, as before");
    }
  }

  /**
   * A search reads the Boolean grammar and the quotes a user writes, and every other character as
   * literal text. A slash would otherwise open a regular expression in the cluster's query_string
   * grammar, and malformed grammar is the caller's error rather than the server's.
   */
  @Test
  void searchTextIsReadAsCedarGrammarAndLiteralTextRatherThanAsClusterSyntax() throws Exception {
    startCluster();
    index("Kidney Study", READER, null);
    index("Liver Panel", READER, null);
    index("Left Kidney", READER, null);

    assertEquals(Set.of("Kidney Study", "Liver Panel", "Left Kidney"), searchNames("kidney OR liver"));
    assertEquals(Set.of("Kidney Study"), searchNames("kidney AND study"));
    assertEquals(Set.of("Kidney Study"), searchNames("kidney NOT left"));
    assertEquals(Set.of("Kidney Study", "Left Kidney"), searchNames("left kidney"));
    assertEquals(Set.of("Left Kidney"), searchNames("\"left kidney\""));
    assertEquals(Set.of("Kidney Study", "Left Kidney"), searchNames("kid*"));
    assertEquals(Set.of(), searchNames("kidney/left"));

    CedarException malformed = assertThrows(CedarException.class, () -> searchNames("kidney AND ("));
    assertSame(CedarResponseStatus.BAD_REQUEST, malformed.getErrorPack().getStatus());
  }

  @Test
  void aHyphenatedTitleCanBeFoundWithoutKnowingToQuoteIt() throws Exception {
    startCluster();
    index("Biodiversity atlas-1611", READER, null);
    index("Biodiversity atlas-1612", READER, null);
    index("Atlas unrelated 1611", READER, null);
    index("Private atlas-1611", "user-2|manager", null);

    assertEquals(Set.of("Biodiversity atlas-1611"), searchNames("atlas-1611"));
    assertEquals(Set.of("Biodiversity atlas-1611"), searchNames("\"atlas-1611\""));
  }

  /** A continuation whose snapshot the cluster has released, by its keep alive or a restart, says to start again. */
  @Test
  void aContinuationWhoseSnapshotIsGoneIsABadRequestThatSaysToStartAgain() throws Exception {
    startCluster();
    for (String name : List.of("Kidney A", "Kidney B", "Kidney C")) {
      index(name, READER, null);
    }
    DeepSearchPageResponse first = clusterPage(null, 0, 0, null);

    openSearch.expirePointsInTime();
    CedarException expired = assertThrows(CedarException.class, () -> clusterPage(first.pointInTimeId(), 2,
        first.response().getTotalCount(), first.nextSearchAfter()));

    assertSame(CedarErrorReasonKey.CONTINUATION_EXPIRED, expired.getErrorPack().getErrorReasonKey());
    assertSame(CedarResponseStatus.BAD_REQUEST, expired.getErrorPack().getStatus());
  }

  /**
   * A continuation is not signed, so a caller can hand back a snapshot or a position no walk issued. The
   * cluster refuses to read either, and that refusal is the caller's 400, not a server fault.
   */
  @Test
  void aContinuationTheClusterCannotReadIsABadRequest() throws Exception {
    startCluster();
    for (String name : List.of("Kidney A", "Kidney B", "Kidney C")) {
      index(name, READER, null);
    }
    DeepSearchPageResponse first = clusterPage(null, 0, 0, null);

    CedarException forgedSnapshot = assertThrows(CedarException.class, () -> clusterPage("not-a-snapshot", 2,
        first.response().getTotalCount(), first.nextSearchAfter()));
    CedarException forgedPosition = assertThrows(CedarException.class, () -> clusterPage(first.pointInTimeId(), 2,
        first.response().getTotalCount(), new Object[]{"Kidney B"}));

    assertSame(CedarResponseStatus.BAD_REQUEST, forgedSnapshot.getErrorPack().getStatus());
    assertSame(CedarResponseStatus.BAD_REQUEST, forgedPosition.getErrorPack().getStatus());
  }

  private void startCluster() throws Exception {
    openSearch = new FakeOpenSearch();
    clusterClient = new RestHighLevelClient(RestClient.builder(new HttpHost("127.0.0.1", openSearch.port(), "http")));
    clusterService = new NodeSearchingService(config, clusterClient);
  }

  /** Indexes a template under its name, granted to one principal or shared with everybody. */
  private void index(String name, String grant, String everybodyPermission) throws Exception {
    indexGranted(name, everybodyPermission, grant == null ? List.of() : List.of(grant));
  }

  /** Indexes a template under its name, with the given users list, and shared with everybody or not. */
  private void indexGranted(String name, String everybodyPermission, List<String> grants) throws Exception {
    String cid = "cid-" + name.toLowerCase(Locale.ROOT).replace(' ', '-');
    ObjectNode document = new ObjectMapper().createObjectNode().put("cid", cid);
    document.putObject("info").put("@id", TEMPLATE_ID + "-" + cid).put("resourceType", "template")
        .put("schema:name", name).put("ownedBy", "https://metadatacenter.org/users/owner");
    ArrayNode users = document.putArray("users");
    grants.forEach(users::add);
    if (everybodyPermission != null) {
      document.put("computedEverybodyPermission", everybodyPermission);
    }
    new ElasticsearchIndexingWorker(INDEX, clusterClient).addToIndex(document, cid);
  }

  /** A page of a walk sorted by name, three results at a time, through the in-process cluster. */
  private DeepSearchPageResponse clusterPage(String pointInTimeId, long rowsSeen, long knownTotal, Object[] searchAfter)
      throws CedarException {
    return clusterService.searchDeepPage(context, "kidney", null, List.of("template"), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, List.of("name"), 3, rowsSeen, knownTotal, pointInTimeId,
        searchAfter, URL, ModifiedDateRange.ALL, SearchSharingFilter.ALL);
  }

  private Set<String> searchNames(String query) throws CedarException {
    return Set.copyOf(names(clusterService.search(context, query, null, List.of("template"), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, null, 10, 0, URL, ModifiedDateRange.ALL, SearchSharingFilter.ALL)));
  }

  private static List<String> names(FolderServerNodeListResponse listing) {
    return listing.getResources().stream().map(FolderServerResourceExtract::getName).collect(Collectors.toList());
  }

  private DeepSearchPageResponse page(String pointInTimeId, long rowsSeen, long knownTotal, Object[] searchAfter)
      throws CedarException {
    return service.searchDeepPage(context, "kidney", null, List.of("template"), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, null, 2, rowsSeen, knownTotal, pointInTimeId, searchAfter,
        "https://resource.metadatacenter.orgx/search-deep", ModifiedDateRange.ALL, SearchSharingFilter.ALL);
  }

  /**
   * A hit as OpenSearch answers a results page: the fields a result is built from, and the one role key
   * of the searching user that the hit's users hold, or none.
   */
  private static SearchHit hit(int docId, String roleKey) {
    SearchHit hit = new SearchHit(docId);
    hit.sourceRef(new BytesArray("""
        {"info": {"@id": "%2$s-%1$d", "resourceType": "template", "schema:name": "Kidney %1$d",
                  "ownedBy": "https://metadatacenter.org/users/owner"}}
        """.formatted(docId, TEMPLATE_ID)));
    reportRoleKey(hit, roleKey);
    hit.sortValues(new Object[]{1.0f, "cid-" + docId}, new DocValueFormat[]{DocValueFormat.RAW, DocValueFormat.RAW});
    return hit;
  }

  private static void reportRoleKey(SearchHit hit, String roleKey) {
    hit.matchedQueries(roleKey == null ? new String[0]
        : new String[]{ElasticsearchPermissionEnabledContentSearchingWorker.ROLE_KEY_QUERY + roleKey});
  }

  private FolderServerNodeListResponse search(List<String> resourceTypes) throws CedarException {
    return service.search(context, "kidney", null, resourceTypes, ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, null, 10, 0, URL, ModifiedDateRange.ALL, SearchSharingFilter.ALL);
  }

  private static SearchHit typedHit(int docId, String type, String id, String roleKey, String parentFolderId) {
    SearchHit hit = new SearchHit(docId);
    String parent = parentFolderId == null ? "" : ", \"parentFolderId\": \"" + parentFolderId + "\"";
    hit.sourceRef(new BytesArray("""
        {"info": {"@id": "%2$s-%1$d", "resourceType": "%3$s", "schema:name": "Kidney %1$d",
                  "ownedBy": "https://metadatacenter.org/users/owner"%4$s}}
        """.formatted(docId, id, type, parent)));
    reportRoleKey(hit, roleKey);
    hit.sortValues(new Object[]{1.0f, "cid-" + docId}, new DocValueFormat[]{DocValueFormat.RAW, DocValueFormat.RAW});
    return hit;
  }

  private static SearchResponse response(long total, SearchHit... searchHits) {
    SearchHits hits = new SearchHits(searchHits, new TotalHits(total, TotalHits.Relation.EQUAL_TO), Float.NaN);
    SearchResponseSections sections = new SearchResponseSections(hits, null, null, false, null, null, 1);
    return new SearchResponse(sections, null, 1, 1, 0, 1L, ShardSearchFailure.EMPTY_ARRAY, Clusters.EMPTY);
  }
}
