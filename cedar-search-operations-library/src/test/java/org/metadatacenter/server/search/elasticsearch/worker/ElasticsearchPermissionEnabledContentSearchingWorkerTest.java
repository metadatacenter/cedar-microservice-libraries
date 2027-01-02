package org.metadatacenter.server.search.elasticsearch.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.lucene.search.TotalHits;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.metadatacenter.config.OpensearchConfig;
import org.metadatacenter.exception.CedarDependencyUnavailableException;
import org.metadatacenter.model.request.ModifiedDateRange;
import org.metadatacenter.model.request.SearchSharingFilter;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;
import org.metadatacenter.error.CedarErrorReasonKey;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.http.CedarResponseStatus;
import org.opensearch.OpenSearchStatusException;
import org.opensearch.action.search.CreatePitRequest;
import org.opensearch.action.search.CreatePitResponse;
import org.opensearch.action.search.DeletePitRequest;
import org.opensearch.action.search.SearchRequest;
import org.opensearch.action.search.SearchResponse;
import org.opensearch.action.search.SearchResponse.Clusters;
import org.opensearch.action.search.SearchResponseSections;
import org.opensearch.action.search.ShardSearchFailure;
import org.opensearch.client.RequestOptions;
import org.opensearch.client.RestHighLevelClient;
import org.opensearch.core.rest.RestStatus;
import org.opensearch.search.DocValueFormat;
import org.opensearch.search.SearchHit;
import org.opensearch.search.SearchHits;
import org.opensearch.search.aggregations.Aggregations;
import org.opensearch.search.aggregations.bucket.terms.Terms;
import org.opensearch.search.builder.SearchSourceBuilder;

import java.util.ArrayDeque;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ElasticsearchPermissionEnabledContentSearchingWorkerTest {

  private RestHighLevelClient client;
  private ElasticsearchPermissionEnabledContentSearchingWorker worker;
  private CedarUser user;
  private CedarRequestContext requestContext;
  private AtomicReference<SearchRequest> capturedRequest;

  @BeforeEach
  void setUp() throws Exception {
    OpensearchConfig config = new ObjectMapper().readValue(
        "{\"indexes\":{\"searchIndex\":{\"name\":\"cedar-search\"}},\"maxResultWindow\":3,\"searchContextKeepAlive\":60000}",
        OpensearchConfig.class);
    client = mock(RestHighLevelClient.class);
    when(client.createPit(any(CreatePitRequest.class), any(RequestOptions.class)))
        .thenReturn(new CreatePitResponse("pit-1", 0L, 1, 1, 0, 0, ShardSearchFailure.EMPTY_ARRAY));
    worker = new ElasticsearchPermissionEnabledContentSearchingWorker(config, client);
    user = new CedarUser();
    user.setId("user-1");
    requestContext = mock(CedarRequestContext.class);
    when(requestContext.getCedarUser()).thenReturn(user);
    capturedRequest = new AtomicReference<>();
    doAnswer(invocation -> {
      capturedRequest.set(invocation.getArgument(0));
      return emptyResponse(7);
    }).when(client).search(any(SearchRequest.class), any(RequestOptions.class));
  }

  private static final String TEMPLATE = "https://example.org/templates/probe";

  @Test
  void malformedSelectorsFailClosed() {
    for (String path : List.of("", "x", "/", "//", "/a/", "/a~", "/a~2", "/  ")) {
      assertThrows(IllegalArgumentException.class, () -> new BooleanAnswerFilter(TEMPLATE, path, "true"));
    }
    for (String state : List.of("False", "0", "yes", "", " true", "FALSE")) {
      assertThrows(IllegalArgumentException.class, () -> new BooleanAnswerFilter(TEMPLATE, "/a", state));
    }
    for (String template : List.of("", "other", "https://example.org/fields/a", TEMPLATE + "?q=true", TEMPLATE + "*")) {
      assertThrows(IllegalArgumentException.class, () -> new BooleanAnswerFilter(template, "/a", "false"));
    }
  }

  @Test
  void aSharedSearchAdmitsOnlyTheOwnedResourcesItIsGiven() throws Exception {
    for (List<String> elsewhere : List.of(List.<String>of(), List.of("https://example.org/templates/handed-over"))) {
      worker.search(requestContext, "heart", List.of(), ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL,
          null, List.of(), 2, 0, ModifiedDateRange.ALL, SearchSharingFilter.SHARED_WITH_ME, java.util.Optional.empty(),
          List.of(), elsewhere);
      var owned = new ObjectMapper().readTree(capturedRequest.get().source().toString()).at("/query/bool/filter/1/bool");
      var notOwned = elsewhere.isEmpty() ? owned : owned.at("/should/0/bool");
      assertEquals("user-1", notOwned.at("/must_not/0/term/info.ownedBy/value").textValue());
      if (elsewhere.isEmpty()) continue;
      assertEquals("1", owned.path("minimum_should_match").asText());
      assertEquals(elsewhere.get(0), owned.at("/should/1/terms/cid/0").textValue());
    }
  }

  @Test
  void typedFiltersStayInsideThePermissionQueryOnEveryPage() throws Exception {
    for (String state : List.of("false", "true", "answered", "unanswered")) {
      var answer = java.util.Optional.of(new BooleanAnswerFilter(TEMPLATE, "/group/answer", state));
      var result = worker.search(requestContext, "heart", List.of("instance"), ResourceVersionFilter.ALL,
          ResourcePublicationStatusFilter.ALL, null, List.of(), 2, 1, ModifiedDateRange.ALL,
          SearchSharingFilter.SHARED_WITH_ME, answer);
      var source = capturedRequest.get().source();
      assertEquals(7, result.getTotalCount());
      assertEquals(1, source.from());
      assertEquals(2, source.size());
      assertEquals(Integer.MAX_VALUE, source.trackTotalHitsUpTo());
      var json = new ObjectMapper().readTree(source.toString());
      var filters = json.at("/query/bool/filter");
      assertEquals("instance", filters.at("/0/term/info.resourceType/value").textValue());
      assertEquals(TEMPLATE, filters.at("/1/term/info.schema:isBasedOn/value").textValue());
      assertEquals(TEMPLATE, filters.at("/2/term/booleanTemplate/value").textValue());
      var nested = filters.at("/3/nested");
      assertEquals("booleanAnswers", nested.path("path").textValue());
      var row = nested.at("/query/bool");
      assertEquals("/group/answer", row.at("/filter/0/term/booleanAnswers.path/value").textValue());
      if (state.endsWith("answered")) {
        String clause = state.equals("answered") ? "/filter/1" : "/must_not/0";
        assertEquals("booleanAnswers.values", row.at(clause + "/exists/field").textValue());
      } else {
        assertEquals(com.fasterxml.jackson.databind.node.BooleanNode.valueOf(state.equals("true")),
            row.at("/filter/1/term/booleanAnswers.values/value"));
      }
      assertTrue(json.toString().contains("user-1|viewer"));
      assertTrue(json.toString().contains("info.ownedBy"));
      assertTrue(json.toString().contains("heart"));
      worker.searchDeep(requestContext, null, List.of("instance"), ResourceVersionFilter.ALL,
          ResourcePublicationStatusFilter.ALL, null, List.of(), 2, 0, ModifiedDateRange.ALL, SearchSharingFilter.ALL, answer);
      assertEquals(nested, new ObjectMapper().readTree(capturedRequest.get().source().toString()).at("/query/bool/filter/3/nested"));
      worker.searchDeepPage(requestContext, null, List.of("instance"), ResourceVersionFilter.ALL,
          ResourcePublicationStatusFilter.ALL, null, List.of(), 2, null, null, ModifiedDateRange.ALL, SearchSharingFilter.ALL, answer);
      assertEquals(nested, new ObjectMapper().readTree(capturedRequest.get().source().toString()).at("/query/bool/filter/3/nested"));
    }
    worker.search(requestContext, "false", List.of(), ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL,
        null, List.of(), 2, 0, ModifiedDateRange.ALL, SearchSharingFilter.ALL);
    var ordinary = capturedRequest.get().source().query().toString();
    assertTrue(ordinary.contains("summaryText.raw"));
    assertTrue(ordinary.contains("*false*"));
    assertFalse(ordinary.contains("booleanAnswers"));
  }

  @Test
  void modifiedBoundsAreFiltersOnTheIndexQueryBeforePaging() throws Exception {
    worker.search(requestContext, "heart", List.of("template", "field"), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, List.of("name"), 2, 1,
        new ModifiedDateRange(100L, 400L), SearchSharingFilter.ALL);
    var source = capturedRequest.get().source();
    var json = new ObjectMapper().readTree(source.toString());
    var range = StreamSupport.stream(json.at("/query/bool/filter").spliterator(), false)
        .filter(node -> node.has("range"))
        .findFirst()
        .orElseThrow(() -> new AssertionError("Missing range filter in " + json))
        .get("range").elements().next();
    assertEquals(100, range.get("from").asLong());
    assertEquals(400, range.get("to").asLong());
    assertTrue(range.get("include_lower").asBoolean());
    assertFalse(range.get("include_upper").asBoolean());
    assertEquals(1, source.from());
    assertEquals(2, source.size());
    assertTrue(source.query().toString().contains("heart"));
    assertTrue(source.query().toString().contains("user-1"));
  }

  static Stream<Arguments> accessiblePermissionQueries() {
    return Stream.of(
        Arguments.of(ResourceRole.VIEWER, "user-1|viewer", true, true),
        Arguments.of(ResourceRole.EDITOR, "user-1|editor", false, true),
        Arguments.of(ResourceRole.MANAGER, "user-1|manager", false, true));
  }

  @ParameterizedTest
  @MethodSource("accessiblePermissionQueries")
  void accessibleCountMapsEachRequestedRoleWithoutInflatingItsAuthority(
      ResourceRole role, String userKey, boolean everybodyRead,
      boolean everybodyWrite) throws Exception {
    long count = worker.searchAccessibleResourceCountByUser(List.of("template", "instance"), role, user);

    String query = capturedQuery();
    assertEquals(7, count);
    assertTrue(query.contains(userKey), query);
    assertEquals(everybodyRead, query.contains("\"computedEverybodyPermission\":[\"read\"]"), query);
    assertEquals(everybodyWrite, query.contains("\"computedEverybodyPermission\":[\"write\"]"), query);
    assertTrue(query.contains("template"), query);
    assertTrue(query.contains("instance"), query);
  }

  @Test
  void administrativeReadOverrideRemovesAllAccessClausesButRetainsTypeFilter() throws Exception {
    user.setPermissions(List.of(CedarPermission.READ_NOT_READABLE_NODE.getPermissionName()));

    worker.searchAccessibleResourceCountByUser(List.of("field"), ResourceRole.VIEWER, user);

    String query = capturedQuery();
    assertFalse(query.contains("users"), query);
    assertFalse(query.contains("computedEverybodyPermission"), query);
    assertTrue(query.contains("field"), query);
  }

  static Stream<Arguments> versionFilters() {
    return Stream.of(
        Arguments.of(ResourceVersionFilter.LATEST, "info.isLatestVersion", false),
        Arguments.of(ResourceVersionFilter.LATEST_BY_STATUS, "info.isLatestPublishedVersion", true),
        Arguments.of(ResourceVersionFilter.ALL, null, false),
        Arguments.of(null, null, false));
  }

  @ParameterizedTest
  @MethodSource("versionFilters")
  void versionFilterBuildsLatestOrLatestByStatusFallbackSemantics(ResourceVersionFilter version,
                                                                   String expectedField,
                                                                   boolean expectsDraftField) throws Exception {
    executeSearch("", null, version, ResourcePublicationStatusFilter.ALL, null, null, 20, 4);

    String query = capturedQuery();
    if (expectedField == null) {
      assertFalse(query.contains("isLatest"), query);
    } else {
      assertTrue(query.contains(expectedField), query);
      assertTrue(query.contains("exists"), query);
    }
    assertEquals(expectsDraftField, query.contains("info.isLatestDraftVersion"), query);
  }

  static Stream<Arguments> publicationFilters() {
    return Stream.of(
        Arguments.of(ResourcePublicationStatusFilter.DRAFT, "bibo:draft"),
        Arguments.of(ResourcePublicationStatusFilter.PUBLISHED, "bibo:published"),
        Arguments.of(ResourcePublicationStatusFilter.ALL, null),
        Arguments.of(null, null));
  }

  @ParameterizedTest
  @MethodSource("publicationFilters")
  void publicationFilterStrictlyMatchesBiboStatusWithoutLegacyFallback(ResourcePublicationStatusFilter status,
                                                                      String expectedValue) throws Exception {
    executeSearch("", null, ResourceVersionFilter.ALL, status, null, null, 20, 4);

    String query = capturedQuery();
    if (expectedValue == null) {
      assertFalse(query.contains("info.bibo:status"), query);
    } else {
      assertTrue(query.contains("\"info.bibo:status\":{\"value\":\"" + expectedValue + "\""), query);
      assertFalse(query.contains("\"exists\":{\"field\":\"info.bibo:status\""), query);
      assertFalse(query.contains("must_not"), query);
    }
  }

  @Test
  void searchCombinesPermissionTypeCategoryPaginationAndTotalHitTracking() throws Exception {
    SearchResponseResult result = executeSearch("", List.of("template", "element"), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, "category-1", null, 25, 75);

    SearchRequest request = capturedRequest.get();
    String query = request.source().toString();
    assertEquals(7, result.getTotalCount());
    assertEquals(75, request.source().from());
    assertEquals(25, request.source().size());
    assertTrue(request.source().trackTotalHitsUpTo() > 0);
    assertTrue(query.contains("user-1|viewer"), query);
    assertTrue(query.contains("template"), query);
    assertTrue(query.contains("element"), query);
    assertTrue(query.contains("category-1"), query);
  }

  @Test
  void recognizedSortsMapToIndexFieldsAndUnknownSortIsIgnored() throws Exception {
    executeSearch("", null, ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null,
        List.of("foldersFirst", "-version", "name", "-lastUpdatedOnTS", "createdOnTS", "unknown"), 10, 0);

    String source = capturedRequest.get().source().toString();
    assertTrue(source.contains("versionKey"), source);
    assertTrue(source.contains("\"unmapped_type\":\"keyword\""), source);
    assertTrue(source.contains("\"missing\":\"_last\""), source);
    assertTrue(source.contains("info.schema:name"), source);
    assertTrue(source.contains("info.pav:lastUpdatedOn"), source);
    assertTrue(source.contains("\"order\":\"desc\""), source);
    assertTrue(source.contains("info.pav:createdOn"), source);
    assertFalse(source.contains("unknown"), source);
  }

  @Test
  void v1SearchFiltersBuildExpectedOpenSearchClausesAndDocValueProjections() throws Exception {
    SearchFilters filters = SearchFilters.builder()
        .sharing(SearchSharingFilter.OWNED_BY_ME)
        .modified(new ModifiedDateRange(100L, 200L))
        .created(new ModifiedDateRange(10L, 90L))
        .qFields(java.util.Set.of(SearchQueryField.DESCRIPTION, SearchQueryField.IDENTIFIER))
        .versionRange(VersionRangeFilter.parse("1.2", "2"))
        .ownedBy(List.of("https://metadatacenter.org/users/u1", "https://metadatacenter.org/users/u2"))
        .createdBy(List.of("https://metadatacenter.org/users/c1"))
        .categoryIds(List.of("https://repo.example/categories/cat1", "https://repo.example/categories/cat2"))
        .categoryMatch(CategoryMatch.ALL)
        .termSources(List.of("NCIT", "HP"))
        .sourceSystems(List.of("bioportal"))
        .ruleKinds(List.of("ontology", "branch"))
        .folderId("https://repo.example/folders/f1")
        .isOpen(true)
        .build();

    worker.search(requestContext, "cancer AND [pv]=Yes AND fieldA:valA", List.of("template"),
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.PUBLISHED, List.of(), 10, 0, filters);

    String source = capturedQuery();
    JsonNode json = new ObjectMapper().readTree(source);
    // Plain term scoped to description and identifier, never summaryText or name; [pv] and field:value untouched.
    assertTrue(source.contains("info.schema:description.raw"), source);
    assertTrue(source.contains("info.schema:identifier.raw"), source);
    assertTrue(source.contains("\"info.schema:identifier\":{\"value\":\"cancer\""), source);
    assertFalse(source.contains("summaryText.raw"), source);
    assertFalse(source.contains("info.schema:name.raw"), source);
    assertFalse(json.at("/query/bool/should").toString().contains("info.schema:name"),
        "rankByName skipped when q_fields excludes name: " + json.at("/query/bool/should"));
    assertTrue(source.contains("possibleValues.valueLabels.keyword"), source);
    assertTrue(source.contains("infoFields.fieldName"), source);
    // Filters present.
    assertTrue(source.contains("\"info.ownedBy\":{\"value\":\"user-1\""), source);
    assertTrue(source.contains("\"info.ownedBy\":[\"https://metadatacenter.org/users/u1\",\"https://metadatacenter.org/users/u2\"]"), source);
    assertTrue(source.contains("\"info.pav:createdBy\":[\"https://metadatacenter.org/users/c1\"]"), source);
    assertTrue(source.contains("\"categories\":{\"value\":\"https://repo.example/categories/cat1\""), source);
    assertTrue(source.contains("\"categories\":{\"value\":\"https://repo.example/categories/cat2\""), source);
    assertTrue(source.contains("\"possibleValues.termSources\":[\"NCIT\",\"HP\"]"), source);
    assertTrue(source.contains("\"possibleValues.sourceSystems\":[\"bioportal\"]"), source);
    assertTrue(source.contains("\"possibleValues.ruleKinds\":[\"ontology\",\"branch\"]"), source);
    assertTrue(source.contains("\"versionKey\":{\"from\":\"0000000001.0000000002.0000000000\",\"to\":\"0000000002.2147483647.2147483647\""), source);
    assertTrue(source.contains("\"info.pav:createdOn\":{\"from\":10,\"to\":90"), source);
    assertTrue(source.contains("\"ancestorFolderIds\":{\"value\":\"https://repo.example/folders/f1\""), source);
    assertTrue(source.contains("\"isOpenEffective\":{\"value\":true"), source);
    // valueCount comes from docvalue_fields; the other lightweight rule metadata comes from selective _source
    // includes so large answer arrays (valueLabels/valueConcepts/valueCodes/valueSynonyms) are never fetched
    // and pre-V1 dynamic text mappings never trigger a fielddata failure.
    String docValues = json.path("docvalue_fields").toString();
    assertTrue(docValues.contains("possibleValues.valueCount"), docValues);
    assertFalse(docValues.contains("possibleValues.termSources"), docValues);
    assertFalse(docValues.contains("possibleValues.ruleKinds"), docValues);
    assertFalse(docValues.contains("possibleValues.answersExpanded"), docValues);
    String sourceIncludes = json.path("_source").toString();
    assertTrue(sourceIncludes.contains("possibleValues.termSources"), sourceIncludes);
    assertTrue(sourceIncludes.contains("possibleValues.ruleKinds"), sourceIncludes);
    assertTrue(sourceIncludes.contains("possibleValues.answersExpanded"), sourceIncludes);
    assertFalse(sourceIncludes.contains("valueLabels"), sourceIncludes);
    assertFalse(sourceIncludes.contains("valueConcepts"), sourceIncludes);
    assertFalse(sourceIncludes.contains("valueCodes"), sourceIncludes);
    assertFalse(sourceIncludes.contains("valueSynonyms"), sourceIncludes);
  }

  @Test
  void isBasedOnComposesWithMultipleBooleanAnswersAndTextQuery() throws Exception {
    SearchFilters filters = SearchFilters.builder()
        .isBasedOn(TEMPLATE)
        .booleanAnswers(List.of(
            new BooleanAnswerFilter(TEMPLATE, "/a", "true"),
            new BooleanAnswerFilter(TEMPLATE, "/b", "unanswered")))
        .categoryIds(List.of("https://repo.example/categories/c1", "https://repo.example/categories/c2"))
        .categoryMatch(CategoryMatch.ANY)
        .build();

    worker.search(requestContext, "disease:CRC", List.of("instance"),
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, List.of("name"), 10, 0, filters);

    String source = capturedQuery();
    JsonNode filtersJson = new ObjectMapper().readTree(source).at("/query/bool/filter");
    assertEquals("instance", filtersJson.at("/0/term/info.resourceType/value").asText());
    assertEquals(TEMPLATE, filtersJson.at("/1/term/info.schema:isBasedOn/value").asText());
    assertEquals(TEMPLATE, filtersJson.at("/2/term/booleanTemplate/value").asText());
    assertEquals("/a", filtersJson.at("/3/nested/query/bool/filter/0/term/booleanAnswers.path/value").asText());
    assertEquals("/b", filtersJson.at("/4/nested/query/bool/filter/0/term/booleanAnswers.path/value").asText());
    assertTrue(source.contains("\"categories\":[\"https://repo.example/categories/c1\",\"https://repo.example/categories/c2\"]"), source);
    assertTrue(source.contains("CRC"), source);
  }

  @Test
  void wildcardStarWithoutQFieldsProducesMatchAllWithoutTextClause() throws Exception {
    worker.search(requestContext, "*", List.of("template"), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, List.of("name"), 10, 0, SearchFilters.NONE);

    String source = capturedQuery();
    assertFalse(source.contains("query_string"), source);
    assertFalse(source.contains("summaryText.raw"), source);
  }

  static Stream<Arguments> rewrittenQueries() {
    return Stream.of(
        Arguments.of("kidney", List.of("info.schema:name.raw", "summaryText.raw")),
        Arguments.of("disease:cancer", List.of("nested", "infoFields.fieldName", "infoFields.fieldValue")),
        Arguments.of("*:cancer", List.of("nested", "infoFields.fieldValue")),
        Arguments.of("disease:*", List.of("nested", "infoFields.fieldName")),
        Arguments.of("disease:https://example.org/concept/A", List.of("infoFields.fieldValueUri", "https%3A%2F%2F")),
        Arguments.of("kidney AND liver", List.of("must", "kidney", "liver")),
        Arguments.of("kidney NOT liver", List.of("must_not", "kidney", "liver")),
        Arguments.of("disease:\"colorectal cancer\"", List.of("nested", "colorectal cancer")),
        Arguments.of("disease:\"stage: II\"", List.of("nested", "stage: II")),
        Arguments.of("\"study title\":\"colorectal cancer\"", List.of("study title", "colorectal cancer")),
        Arguments.of("(disease:*)", List.of("nested", "infoFields.fieldName")),
        Arguments.of("*:*", List.of("nested", "bool")),
        Arguments.of("disease:influ*", List.of("infoFields.fieldValue", "influ*")),
        Arguments.of("disease:colo?", List.of("infoFields.fieldValue", "colo?")),
        Arguments.of("disease:https://example.org/A?x=1#part", List.of("infoFields.fieldValueUri", "x%3D1%23part")));
  }

  @ParameterizedTest
  @MethodSource("rewrittenQueries")
  void rewritesUserSyntaxIntoConcreteIndexQueries(String input, List<String> expectedFragments) throws Exception {
    executeSearch(input, null, ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, null, 10, 0);

    String query = capturedQuery();
    for (String expected : expectedFragments) {
      assertTrue(query.contains(expected), () -> "Missing '" + expected + "' in " + query);
    }
  }

  /**
   * Each case names one node of the compiled text query and its exact value. A bare term matches as
   * a substring unless the caller wrote a wildcard; an escaped wildcard is literal; a quoted phrase
   * is matched as a phrase, never as a pattern; a quoted field name keeps its quotes; a field or
   * value written as a lone star is left out; and the closing parenthesis of a group is not part of
   * the URI it follows.
   */
  static Stream<Arguments> compiledQueryNodes() {
    return Stream.of(
        Arguments.of("kidney", "/bool/should/0/query_string/query", "*kidney*"),
        Arguments.of("kid*", "/bool/should/0/query_string/query", "kid*"),
        Arguments.of("kid\\*", "/bool/should/0/query_string/query", "*kid\\**"),
        Arguments.of("colo\\?", "/bool/should/0/query_string/query", "*colo\\?*"),
        Arguments.of("kidney/liver", "/bool/should/0/query_string/query", "*kidney\\/liver*"),
        Arguments.of("kidney\\/liver", "/bool/should/0/query_string/query", "*kidney\\/liver*"),
        Arguments.of("\"kidney stone\"", "/bool/should/0/match_phrase/info.schema:name.raw/query", "kidney stone"),
        Arguments.of("\"kidney stone\"", "/bool/should/1/match_phrase/summaryText.raw/query", "kidney stone"),
        Arguments.of("atlas-1611", "/bool/should/2/match_phrase/info.schema:name.raw/query", "atlas-1611"),
        Arguments.of("disease:cancer", "/nested/query/bool/must/0/query_string/query", "disease"),
        Arguments.of("disease:cancer", "/nested/query/bool/must/1/match_phrase/infoFields.fieldValue/query", "cancer"),
        Arguments.of("disease:\"colo*\"", "/nested/query/bool/must/1/match_phrase/infoFields.fieldValue/query", "colo*"),
        Arguments.of("\"study title\":cancer", "/nested/query/bool/must/0/query_string/query", "\"study title\""),
        Arguments.of("\"study title\":cancer", "/nested/query/bool/must/1/match_phrase/infoFields.fieldValue/query",
            "cancer"),
        Arguments.of("publisher:\"City\"", "/nested/query/bool/must/1/match_phrase/infoFields.fieldValue/query", "City"),
        Arguments.of("*:cancer", "/nested/query/bool/must/0/match_phrase/infoFields.fieldValue/query", "cancer"),
        Arguments.of(":cancer", "/nested/query/bool/must/0/match_phrase/infoFields.fieldValue/query", "cancer"),
        Arguments.of("disease:*", "/nested/query/bool/must/0/query_string/query", "disease"),
        Arguments.of("disease:", "/nested/query/bool/must/0/query_string/query", "disease"),
        Arguments.of("(disease:https://example.org/a)", "/nested/query/bool/must/1/term/infoFields.fieldValueUri/value",
            "https%3A%2F%2Fexample.org%2Fa"),
        Arguments.of("disease:https://example.org/a_(b)", "/nested/query/bool/must/1/term/infoFields.fieldValueUri/value",
            "https%3A%2F%2Fexample.org%2Fa_%28b%29"),
        Arguments.of("(disease:https://example.org/a_(b))", "/nested/query/bool/must/1/term/infoFields.fieldValueUri/value",
            "https%3A%2F%2Fexample.org%2Fa_%28b%29"),
        Arguments.of("disease:\"x :y\"", "/nested/query/bool/must/1/match_phrase/infoFields.fieldValue/query", "x :y"),
        Arguments.of("[pv]liver", "/dis_max/queries/0/constant_score/filter/term/possibleValues.valueLabels.keyword/value", "liver"),
        Arguments.of("[pv]liver", "/dis_max/queries/1/constant_score/filter/term/possibleValues.valueCodes/value", "liver"),
        Arguments.of("[pv]liver", "/dis_max/queries/2/constant_score/filter/term/possibleValues.valueConcepts/value", "liver"),
        Arguments.of("[pv]liver", "/dis_max/queries/3/constant_score/filter/term/possibleValues.valueConcepts.normalized/value", "liver"),
        Arguments.of("[pv]liver", "/dis_max/queries/4/constant_score/filter/term/possibleValues.valueSynonyms.keyword/value", "liver"),
        Arguments.of("[pv]liver", "/dis_max/queries/5/constant_score/filter/match_phrase/possibleValues.valueLabels/query", "liver"),
        Arguments.of("[pv]liver", "/dis_max/queries/6/constant_score/filter/match_phrase/possibleValues.valueSynonyms/query", "liver"),
        Arguments.of("[pv]\"blood pressure\"", "/dis_max/queries/5/constant_score/filter/match_phrase/possibleValues.valueLabels/query",
            "blood pressure"),
        Arguments.of("[PV]=\"Blood Pressure\"", "/dis_max/queries/0/constant_score/filter/term/possibleValues.valueLabels.keyword/value",
            "Blood Pressure"),
        Arguments.of("[pv]=https://example.org/a", "/dis_max/queries/2/constant_score/filter/term/possibleValues.valueConcepts/value",
            "https://example.org/a"),
        Arguments.of("[pv]=https://example.org/a", "/dis_max/queries/3/constant_score/filter/term/possibleValues.valueConcepts.normalized/value",
            "https://example.org/a"),
        Arguments.of("[pv]=https://example.org/a", "/dis_max/queries/5/constant_score/filter/term/possibleValues.valueConcepts/value",
            "https%3A%2F%2Fexample.org%2Fa"),
        Arguments.of("[pv]=HP:0000006", "/dis_max/queries/1/constant_score/filter/term/possibleValues.valueCodes/value", "HP:0000006"),
        Arguments.of("[pv]=urn:cadsr:2563278", "/dis_max/queries/2/constant_score/filter/term/possibleValues.valueConcepts/value", "urn:cadsr:2563278"),
        Arguments.of("[pv](HP:0000006 OR CHEBI:102166)",
            "/bool/should/1/dis_max/queries/1/constant_score/filter/term/possibleValues.valueCodes/value", "CHEBI:102166"),
        Arguments.of("[pv]liv*", "/query_string/query", "liv*"),
        Arguments.of("[pv]*liv", "/query_string/fields/1", "possibleValues.valueConcepts^1.0"),
        Arguments.of("[pv]*liv*", "/query_string/fields/1", "possibleValues.valueLabels^2.0"),
        Arguments.of("[pv]<18", "/dis_max/queries/0/constant_score/filter/term/possibleValues.valueLabels.keyword/value", "<18"),
        Arguments.of("[pv]=>=65", "/dis_max/queries/0/constant_score/filter/term/possibleValues.valueLabels.keyword/value", ">=65"),
        Arguments.of("[pv](<18)", "/dis_max/queries/0/constant_score/filter/term/possibleValues.valueLabels.keyword/value", "<18"),
        Arguments.of("Tumor\\:>5", "/bool/should/2/match_phrase/info.schema:name.raw/query", "Tumor:>5"),
        Arguments.of("<https://example.org/a>", "/bool/should/2/match_phrase/info.schema:name.raw/query",
            "<https://example.org/a>"),
        Arguments.of("see=https://example.org/a", "/bool/should/3/match_phrase/summaryText.raw/query",
            "see=https://example.org/a"),
        Arguments.of("[pv]liv\\*", "/dis_max/queries/5/constant_score/filter/match_phrase/possibleValues.valueLabels/query", "liv*"),
        Arguments.of("-[pv]liver", "/bool/must_not/0/dis_max/queries/0/constant_score/filter/term/possibleValues.valueLabels.keyword/value", "liver"),
        Arguments.of("([pv]a/b)", "/dis_max/queries/0/constant_score/filter/term/possibleValues.valueLabels.keyword/value", "a/b"),
        Arguments.of("[pv](liver kidney)", "/bool/should/1/dis_max/queries/0/constant_score/filter/term/possibleValues.valueLabels.keyword/value",
            "kidney"),
        Arguments.of("\"[pv]liver\"", "/bool/should/0/match_phrase/info.schema:name.raw/query", "[pv]liver"),
        Arguments.of("\"see [pv]liver\"", "/bool/should/0/match_phrase/info.schema:name.raw/query", "see [pv]liver"),
        Arguments.of("\"age: >5\"", "/bool/should/0/match_phrase/info.schema:name.raw/query", "age: >5"),
        Arguments.of("a[pv]liver", "/bool/should/0/query_string/query", "*a\\[pv\\]liver*"),
        Arguments.of("https://example.org/a%20b", "/bool/should/0/match_phrase/info.schema:name.raw/query",
            "https://example.org/a%20b"),
        Arguments.of("\"see https://example.org/a b\"", "/bool/should/0/match_phrase/info.schema:name.raw/query",
            "see https://example.org/a b"),
        Arguments.of("notes:\"https://example.org/a b\"", "/nested/query/bool/must/1/match_phrase/infoFields.fieldValue/query",
            "https://example.org/a b"),
        Arguments.of("https%3A%2F%2Fexample.org%2F%zz", "/bool/should/0/match_phrase/info.schema:name.raw/query",
            "https%3A%2F%2Fexample.org%2F%zz"),
        Arguments.of("[pv]=\"see https://example.org/a\"", "/dis_max/queries/0/constant_score/filter/term/possibleValues.valueLabels.keyword/value",
            "see https://example.org/a"),
        Arguments.of("help@example.org", "/bool/should/2/match_phrase/info.schema:name.raw/query", "help@example.org"),
        Arguments.of("a=b", "/bool/should/0/query_string/query", "*a=b*"),
        Arguments.of("heart~", "/bool/should/0/query_string/query", "*heart\\~*"),
        Arguments.of("heart^2", "/bool/should/2/match_phrase/info.schema:name.raw/query", "heart^2"),
        Arguments.of("{z}", "/bool/should/0/query_string/query", "*\\{z\\}*"),
        Arguments.of("5:cancer", "/nested/query/bool/must/0/query_string/query", "5"),
        Arguments.of("(1.5:cancer)", "/nested/query/bool/must/0/query_string/query", "1.5"),
        Arguments.of("disease:https://example.org/é", "/nested/query/bool/must/1/term/infoFields.fieldValueUri/value",
            "https%3A%2F%2Fexample.org%2F%C3%A9"),
        Arguments.of("\\[pv\\]liver", "/bool/should/0/query_string/query", "*\\[pv\\]liver*"),
        Arguments.of("+liver", "/bool/should/0/query_string/query", "*liver*"));
  }

  @ParameterizedTest(name = "{0} at {1}")
  @MethodSource("compiledQueryNodes")
  void theTextQueryCompilesToTheIndexQueryItMeans(String input, String pointer, String expected) throws Exception {
    executeSearch(input, null, ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, null, 10, 0);

    var compiled = textQuery();
    assertEquals(expected, compiled.at(pointer).asText(), compiled::toString);
  }

  /**
   * Each case counts the clauses of one occurrence of the compiled text query. The counts state the
   * Boolean grammar and which parts of a field search take part: a lone star leaves its side out, a
   * quoted phrase is never also matched as a pattern, and only a term that analysis splits adds phrase clauses.
   */
  static Stream<Arguments> compiledClauseCounts() {
    return Stream.of(
        Arguments.of("kidney", "/bool/should", 2),
        Arguments.of("atlas-1611", "/bool/should", 4),
        Arguments.of("a/b", "/bool/should", 4),
        Arguments.of("50%", "/bool/should", 4),
        Arguments.of("臨床", "/bool/should", 4),
        Arguments.of("étude", "/bool/should", 2),
        Arguments.of("atlas-*", "/bool/should", 2),
        Arguments.of("atlas\\*", "/bool/should", 2),
        Arguments.of("[pv]liver", "/dis_max/queries", 7),
        Arguments.of("[pv]=liver", "/dis_max/queries", 5),
        Arguments.of("[pv]=https://example.org/a", "/dis_max/queries", 6),
        Arguments.of("\"kidney stone\"", "/bool/should", 2),
        Arguments.of("kidney OR liver", "/bool/should", 2),
        Arguments.of("kidney OR liver", "/bool/must", 0),
        Arguments.of("kidney liver", "/bool/should", 2),
        Arguments.of("+kidney liver", "/bool/must", 1),
        Arguments.of("+kidney liver", "/bool/should", 1),
        Arguments.of("kidney AND liver", "/bool/must", 2),
        Arguments.of("kidney AND liver", "/bool/should", 0),
        Arguments.of("kidney -liver", "/bool/should", 1),
        Arguments.of("kidney -liver", "/bool/must_not", 1),
        Arguments.of("NOT liver", "/bool/must_not", 1),
        Arguments.of("-liver", "/bool/must_not", 1),
        Arguments.of("kidney AND +liver", "/bool/must", 2),
        Arguments.of("kidney AND +liver", "/bool/should", 0),
        Arguments.of("disease:cancer", "/nested/query/bool/must", 2),
        Arguments.of("publisher:\"City\"", "/nested/query/bool/must", 2),
        Arguments.of("*:cancer", "/nested/query/bool/must", 1),
        Arguments.of(":cancer", "/nested/query/bool/must", 1),
        Arguments.of("disease:*", "/nested/query/bool/must", 1),
        Arguments.of("disease:", "/nested/query/bool/must", 1),
        Arguments.of("*:*", "/nested/query/bool/must", 0));
  }

  @ParameterizedTest(name = "{0} at {1}")
  @MethodSource("compiledClauseCounts")
  void theTextQueryKeepsItsBooleanGrammarAndFieldParts(String input, String pointer, int clauses) throws Exception {
    executeSearch(input, null, ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, null, 10, 0);

    var compiled = textQuery();
    assertEquals(clauses, compiled.at(pointer).size(), compiled::toString);
  }

  /**
   * Everything between the quotes of a field name is the name. Punctuation that the query grammar
   * reads as syntax elsewhere, such as the parentheses in the name of every caDSR CDE, stays part of
   * it, and so does punctuation the caller already escaped.
   */
  static Stream<Arguments> quotedFieldNames() {
    return Stream.of(
        Arguments.of("Patient Vital Status (5)", "Patient Vital Status \\(5\\)"),
        Arguments.of("Patient Vital Status \\(5\\)", "Patient Vital Status \\(5\\)"),
        Arguments.of("(Vital) Status", "\\(Vital\\) Status"),
        Arguments.of("Unmatched (paren", "Unmatched \\(paren"),
        Arguments.of("Size [mm]", "Size \\[mm\\]"),
        Arguments.of("Size \\[mm\\]", "Size \\[mm\\]"),
        Arguments.of("Range {a TO b}", "Range \\{a TO b\\}"),
        Arguments.of("Tumor: size", "Tumor\\: size"),
        Arguments.of("Is the patient alive?", "Is the patient alive\\?"),
        Arguments.of("Dose * weight", "Dose \\* weight"),
        Arguments.of("Yes/No", "Yes\\/No"),
        Arguments.of("Yes OR No AND NOT Maybe", "Yes OR No AND NOT Maybe"),
        Arguments.of("Blood && plasma || !serum", "Blood \\&\\& plasma \\|\\| \\!serum"),
        Arguments.of("+Rh - type", "\\+Rh \\- type"),
        Arguments.of("Mass ~ m^2", "Mass \\~ m\\^2"),
        Arguments.of("Score < 5 > 2 = x", "Score < 5 > 2 = x"),
        Arguments.of("Étude µg 体重 \uD83E\uDDEC", "Étude µg 体重 \uD83E\uDDEC"),
        Arguments.of("Known as \\\"HER2\\\" status", "Known as \\\"HER2\\\" status"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("quotedFieldNames")
  void aQuotedFieldNameIsOneNameWhateverPunctuationItHolds(String name, String expected) throws Exception {
    for (String value : List.of("", "Alive", "\"Alive (now)\"")) {
      for (String query : List.of("\"" + name + "\":" + value, "(\"" + name + "\":" + value + ")")) {
        executeSearch(query, null, ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, null, 10, 0);

        var fields = textQuery().at("/nested/query/bool/must");
        assertEquals("\"" + expected + "\"", fields.at("/0/query_string/query").asText(), textQuery()::toString);
        assertEquals(value.isEmpty() ? 1 : 2, fields.size(), textQuery()::toString);
        assertEquals(value.replace("\"", ""), fields.at("/1/match_phrase/infoFields.fieldValue/query").asText(),
            textQuery()::toString);
      }
    }
  }

  @Test
  void onlyTheQuotedTextBeforeAColonIsAFieldName() throws Exception {
    executeSearch("\"Vital Status (5)\":\"Dead (all)\" AND \"Vital Status (6)\":Alive AND \": (note)\"", null,
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, null, 10, 0);

    var clauses = textQuery().at("/bool/must");
    assertEquals(3, clauses.size(), clauses::toString);
    String name = "/nested/query/bool/must/0/query_string/query";
    String value = "/nested/query/bool/must/1/match_phrase/infoFields.fieldValue/query";
    assertEquals("\"Vital Status \\(5\\)\"", clauses.get(0).at(name).asText());
    assertEquals("Dead (all)", clauses.get(0).at(value).asText());
    assertEquals("\"Vital Status \\(6\\)\"", clauses.get(1).at(name).asText());
    assertEquals("Alive", clauses.get(1).at(value).asText());
    assertEquals(": (note)", clauses.get(2).at("/bool/should/0/match_phrase/info.schema:name.raw/query").asText());
  }

  @Test
  void aQuotedPhraseIsNeverCompiledAsAPattern() throws Exception {
    for (String input : List.of("\"kidney stone\"", "disease:\"colo*\"")) {
      executeSearch(input, null, ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, null, 10, 0);

      var compiled = textQuery();
      assertFalse(compiled.findValues("query_string").stream()
          .anyMatch(node -> node.get("query").asText().contains("kidney") || node.get("query").asText().contains("colo")),
          compiled::toString);
    }
  }

  /**
   * A user reaches a resource through the role asked for or any stronger canonical role key.
   */
  static Stream<Arguments> acceptedRoleKeys() {
    return Stream.of(
        Arguments.of(ResourceRole.VIEWER,
            List.of("user-1|viewer", "user-1|editor", "user-1|manager")),
        Arguments.of(ResourceRole.EDITOR, List.of("user-1|editor", "user-1|manager")),
        Arguments.of(ResourceRole.MANAGER, List.of("user-1|manager")));
  }

  @ParameterizedTest
  @MethodSource("acceptedRoleKeys")
  void accessibleCountAcceptsExactlyTheKeysThatGrantTheRequestedRole(ResourceRole role, List<String> keys)
      throws Exception {
    worker.searchAccessibleResourceCountByUser(List.of("template"), role, user);

    var json = new ObjectMapper().readTree(capturedQuery());
    List<String> accepted = new ArrayList<>();
    json.at("/query/bool/filter/0/bool/should/0/terms/users").forEach(key -> accepted.add(key.asText()));
    assertEquals(keys, accepted, json::toString);
  }

  @Test
  void aSearchWithoutASortOrdersByRelevanceThenByIdentifier() throws Exception {
    executeSearch("", null, ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, null, 10, 0);
    var unsorted = new ObjectMapper().readTree(capturedQuery()).get("sort");

    executeSearch("", null, ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, List.of("name"), 10, 0);
    var sorted = new ObjectMapper().readTree(capturedQuery()).get("sort");

    assertEquals("[{\"_score\":{\"order\":\"desc\"}},{\"cid\":{\"order\":\"asc\"}}]", unsorted.toString());
    assertEquals(3, sorted.size(), sorted::toString);
    assertTrue(sorted.get(0).has("info.schema:name.sort"), sorted::toString);
    assertTrue(sorted.get(1).has("info.schema:name"), sorted::toString);
    assertTrue(sorted.get(2).has("cid"), sorted::toString);
  }

  @Test
  void aLongPhraseStillFiltersWithoutExpandingTheNameRanking() throws Exception {
    executeSearch("\"" + "ab ".repeat(1300) + "\"", null, ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, null, 10, 0);
    var query = new ObjectMapper().readTree(capturedQuery()).at("/query/bool");
    assertTrue(query.path("should").isMissingNode(), query::toString);
    assertTrue(query.toString().contains("match_phrase"), query::toString);
  }

  /** Ranking is asked for by naming no sort. A sorted search has no use for the clauses that rank. */
  @Test
  void aTextSearchWithoutASortRanksTheNameThatWasTypedFirst() throws Exception {
    executeSearch(" \"Site Metadata\" ", null, ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, null, 10, 0);
    var ranked = new ObjectMapper().readTree(capturedQuery());
    executeSearch("Site Metadata", null, ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, List.of("name"), 10, 0);
    var sorted = new ObjectMapper().readTree(capturedQuery());

    List<String> clauses = new ArrayList<>();
    double previous = Double.MAX_VALUE;
    for (var clause : ranked.at("/query/bool/should")) {
      var score = clause.get("constant_score");
      String kind = score.get("filter").fieldNames().next();
      var named = score.get("filter").get(kind).properties().iterator().next();
      clauses.add(kind + " " + named.getKey() + " " + named.getValue().path(kind.startsWith("match") ? "query" : "value").asText());
      assertTrue(score.get("boost").asDouble() < previous, ranked::toString);
      previous = score.get("boost").asDouble();
    }
    assertEquals(List.of("term info.schema:name.sort Site Metadata", "prefix info.schema:name.sort Site Metadata",
        "match_phrase info.schema:name.raw Site Metadata", "match info.schema:name.raw Site Metadata"), clauses);
    assertEquals(List.of("_score", "info.schema:name.sort", "cid"),
        StreamSupport.stream(ranked.get("sort").spliterator(), false).map(key -> key.fieldNames().next()).toList());
    assertTrue(sorted.at("/query/bool/should").isMissingNode(), sorted::toString);

    executeSearch("Site Metadata", null, ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null,
        List.of("foldersFirst"), 10, 0);
    var grouped = new ObjectMapper().readTree(capturedQuery());
    assertEquals(ranked.at("/query/bool/should"), grouped.at("/query/bool/should"));
    assertEquals(List.of("_script", "_score", "info.schema:name.sort", "cid"),
        StreamSupport.stream(grouped.get("sort").spliterator(), false).map(key -> key.fieldNames().next()).toList());
  }

  @Test
  void pureAnswerSearchSkipsNameRankingAddsSpecificityAndValueConstraintBoostsAndHighlights() throws Exception {
    executeSearch("[pv]=\"Former Smoker\"", null, ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL,
        null, null, 10, 0);
    var ranked = new ObjectMapper().readTree(capturedQuery());
    String shouldJson = ranked.at("/query/bool/should").toString();
    assertFalse(shouldJson.contains("info.schema:name"), "pure [pv] query must not run rankByName: " + shouldJson);
    assertTrue(shouldJson.contains("possibleValues.valueCount"), shouldJson);
    assertTrue(shouldJson.contains("value-constraint"), shouldJson);
    assertTrue(ranked.path("highlight").has("fields"), ranked::toString);
    assertTrue(ranked.path("docvalue_fields").toString().contains("possibleValues.valueCount"), ranked::toString);

    executeSearch("viability AND [pv]smoker", null, ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL,
        null, null, 10, 0);
    String mixedShould = new ObjectMapper().readTree(capturedQuery()).at("/query/bool/should").toString();
    assertTrue(mixedShould.contains("\"value\":\"viability\""), mixedShould);
    assertFalse(mixedShould.contains("[pv]"), mixedShould);

    executeSearch("[pv]=smoker", null, ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL,
        null, List.of("name"), 10, 0);
    var sorted = new ObjectMapper().readTree(capturedQuery());
    assertTrue(sorted.at("/query/bool/should").isMissingNode(), sorted::toString);
    assertTrue(sorted.path("highlight").has("fields"), sorted::toString);

    executeSearch("kidney", null, ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, null, 10, 0);
    var plain = new ObjectMapper().readTree(capturedQuery());
    assertTrue(plain.path("highlight").isMissingNode(), "plain queries should not enable answer highlighting");
  }

  @Test
  void valueCountFilterValidatesBoundsAndAppliesTermOrRangeFilter() throws Exception {
    assertThrows(IllegalArgumentException.class, () -> ValueCountFilter.exact(0));
    assertThrows(IllegalArgumentException.class, () -> new ValueCountFilter(0, null));
    assertThrows(IllegalArgumentException.class, () -> new ValueCountFilter(null, 0));
    assertThrows(IllegalArgumentException.class, () -> new ValueCountFilter(5, 2));

    worker.search(requestContext, "[pv]=Yes", List.of("value-constraint"), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, List.of(), 10, 0, ModifiedDateRange.ALL,
        SearchSharingFilter.ALL, java.util.Optional.empty(), List.of(), List.of(),
        java.util.Optional.of(ValueCountFilter.exact(2)));
    String exactQuery = capturedQuery();
    assertTrue(exactQuery.contains("\"possibleValues.valueCount\":{\"value\":2"), exactQuery);

    worker.search(requestContext, "[pv]=Yes", List.of("value-constraint"), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, List.of(), 10, 0, ModifiedDateRange.ALL,
        SearchSharingFilter.ALL, java.util.Optional.empty(), List.of(), List.of(),
        java.util.Optional.of(new ValueCountFilter(2, 10)));
    String rangeQuery = capturedQuery();
    assertTrue(rangeQuery.contains("\"possibleValues.valueCount\":{\"from\":2,\"to\":10"), rangeQuery);
  }

  @Test
  void malformedLuceneSyntaxReturnsProcessingErrorWithoutCallingSearchBackend() {
    org.metadatacenter.exception.CedarProcessingException error = org.junit.jupiter.api.Assertions.assertThrows(
        org.metadatacenter.exception.CedarProcessingException.class,
        () -> executeSearch("disease:\"unterminated", null, ResourceVersionFilter.ALL,
            ResourcePublicationStatusFilter.ALL, null, null, 10, 0));

    assertTrue(error.getMessage().contains("Error processing query"), error.getMessage());
    assertEquals(CedarResponseStatus.BAD_REQUEST, error.getErrorPack().getStatus());
    assertEquals(null, capturedRequest.get());
  }

  /** An answer prefix with no answer, and a comparison CEDAR does not offer, are refused before any search. */
  @ParameterizedTest
  @ValueSource(strings = {"[pv]", "[pv]=", "[pv] liver", "([pv])", "liver AND [pv]= ", "age:>5", "age:<=5", "age: >5",
      "age:( >5)", "a@b\"", "5::a"})
  void aQueryThatCannotMeanWhatItSaysIsRefused(String query) {
    CedarException error = assertThrows(CedarException.class, () -> executeSearch(query, null,
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, null, 10, 0));
    assertEquals(CedarResponseStatus.BAD_REQUEST, error.getErrorPack().getStatus());
    assertEquals(null, capturedRequest.get());
  }

  /** The address a query names can be as long as a request allows, and must not exhaust the stack. */
  @Test
  void aLongWebAddressIsSearchedLikeAnyOther() throws Exception {
    String address = "https://example.org/" + "a%2Fb".repeat(20_000);
    executeSearch("disease:" + address, null, ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null,
        null, 10, 0);
    assertEquals(java.net.URLEncoder.encode(address, java.nio.charset.StandardCharsets.UTF_8),
        textQuery().at("/nested/query/bool/must/1/term/infoFields.fieldValueUri/value").asText());
  }

  @Test
  void aQueryWithMoreClausesThanOpenSearchAllowsIsTheCallersToCorrect() throws Exception {
    doThrow(new OpenSearchStatusException("OpenSearch exception [type=search_phase_execution_exception]",
        RestStatus.INTERNAL_SERVER_ERROR, new org.opensearch.OpenSearchException(
        "OpenSearch exception [type=too_many_nested_clauses, reason=Query contains too many nested clauses]")))
        .when(client).search(any(SearchRequest.class), any(RequestOptions.class));

    CedarException error = assertThrows(CedarException.class, () -> executeSearch("a:b", null,
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, null, 10, 0));
    assertEquals(CedarResponseStatus.BAD_REQUEST, error.getErrorPack().getStatus());
  }

  @Test
  void transportFailureIsUnavailableAndNeverAnEmptyResult() throws Exception {
    doThrow(new IOException("connection refused"))
        .when(client).search(any(SearchRequest.class), any(RequestOptions.class));

    assertThrows(CedarDependencyUnavailableException.class,
        () -> executeSearch("kidney", null, ResourceVersionFilter.ALL,
            ResourcePublicationStatusFilter.ALL, null, null, 10, 0));
    assertThrows(CedarDependencyUnavailableException.class,
        () -> worker.searchAccessibleResourceCountByUser(
            List.of("template"), ResourceRole.VIEWER, user));
  }

  /** The list names nothing a user cannot read, and a reader of everything is not filtered. */
  @Test
  void vocabulariesAreReadOnlyFromDocumentsTheUserCanRead() throws Exception {
    respondWithNoVocabularies();
    assertEquals(new TermSourceList(0, List.of()), worker.findTermSources(user, "loinc", ANY_NAME, 5));
    var source = new ObjectMapper().readTree(capturedRequest.get().source().toString());
    assertEquals(0, source.path("size").asInt(), "no document is fetched");
    var filters = source.at("/query/bool/filter");
    assertEquals("possibleValues.termSources", filters.at("/0/exists/field").asText());
    assertTrue(filters.at("/1/bool/should/0/terms/users").toString().contains("user-1|viewer"), filters.toString());
    assertEquals("read", filters.at("/1/bool/should/1/terms/computedEverybodyPermission/0").asText());
    assertEquals("write", filters.at("/1/bool/should/2/terms/computedEverybodyPermission/0").asText());
    assertEquals("1", filters.at("/1/bool/minimum_should_match").asText());

    user.setPermissions(List.of(CedarPermission.READ_NOT_READABLE_NODE.getPermissionName()));
    worker.findTermSources(user, "", ANY_NAME, 5);
    assertEquals(1, new ObjectMapper().readTree(capturedRequest.get().source().toString()).at("/query/bool/filter").size());
  }

  @Test
  void anUnreachableIndexIsReportedRatherThanListedAsNoVocabularies() throws Exception {
    doThrow(new IOException("connection refused"))
        .when(client).search(any(SearchRequest.class), any(RequestOptions.class));
    assertThrows(CedarDependencyUnavailableException.class, () -> worker.findTermSources(user, "", ANY_NAME, 5));
  }

  private static final java.util.regex.Pattern ANY_NAME = java.util.regex.Pattern.compile(".*");

  private void respondWithNoVocabularies() throws Exception {
    Terms terms = mock(Terms.class);
    when(terms.getName()).thenReturn("possibleValues.termSources");
    SearchHits hits = new SearchHits(new SearchHit[0], new TotalHits(0, TotalHits.Relation.EQUAL_TO), Float.NaN);
    SearchResponse empty = new SearchResponse(new SearchResponseSections(hits, new Aggregations(List.of(terms)), null,
        false, null, null, 1), null, 1, 1, 0, 1L, ShardSearchFailure.EMPTY_ARRAY, Clusters.EMPTY);
    doAnswer(invocation -> {
      capturedRequest.set(invocation.getArgument(0));
      return empty;
    }).when(client).search(any(SearchRequest.class), any(RequestOptions.class));
  }

  @Test
  void deepSearchWalksTheOffsetWithSearchAfterAndFetchesOnlyTheRequestedPage() throws Exception {
    // The configured window is 3, so an offset of 5 is skipped as 3 rows then 2, before the page of 2 asked for.
    List<Page> pages = deepPages(response(7, hit(0), hit(1), hit(2)), response(7, hit(3), hit(4)),
        response(7, hit(5), hit(6)));

    SearchResponseResult result = worker.searchDeep(requestContext, "kidney", null, ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, null, 2, 5, ModifiedDateRange.ALL, SearchSharingFilter.ALL);

    assertEquals(7, result.getTotalCount());
    assertEquals(List.of(5, 6), result.getHits().stream().map(SearchHit::docId).toList());
    assertEquals(List.of(3, 2, 2), pages.stream().map(Page::size).toList());
    assertEquals(List.of(false, false, true), pages.stream().map(Page::fetchesDocuments).toList());
    assertEquals(null, pages.get(0).searchAfter());
    assertEquals("cid-2", pages.get(1).searchAfter()[1]);
    assertEquals("cid-4", pages.get(2).searchAfter()[1]);
    // The point in time carries its own indices; naming them again is rejected by OpenSearch.
    assertEquals(0, pages.get(0).indices().length);
    assertTrue(pages.get(0).source().contains("pit-1"), pages.get(0).source());
    verifyPointInTimeDeleted();
  }

  @Test
  void deepSearchAsksForOnePageWhenThereIsNoOffsetToWalk() throws Exception {
    List<Page> pages = deepPages(response(7, hit(0), hit(1)));

    SearchResponseResult result = worker.searchDeep(requestContext, "kidney", null, ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, null, 2, 0, ModifiedDateRange.ALL, SearchSharingFilter.ALL);

    assertEquals(List.of(0, 1), result.getHits().stream().map(SearchHit::docId).toList());
    assertEquals(1, pages.size());
    assertTrue(pages.get(0).fetchesDocuments());
    verifyPointInTimeDeleted();
  }

  @Test
  void deepSearchReturnsAnEmptyPageWithTheTotalWhenTheOffsetIsPastTheLastRow() throws Exception {
    List<Page> pages = deepPages(response(2, hit(0), hit(1)));

    SearchResponseResult result = worker.searchDeep(requestContext, "kidney", null, ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, null, 2, 100, ModifiedDateRange.ALL, SearchSharingFilter.ALL);

    assertEquals(2, result.getTotalCount());
    assertTrue(result.getHits().isEmpty());
    assertEquals(1, pages.size());
    verifyPointInTimeDeleted();
  }

  static Stream<Arguments> deepSortOrderings() {
    return Stream.of(
        Arguments.of(null, List.of("_score", "cid")),
        Arguments.of(List.of("name"), List.of("info.schema:name", "cid")),
        Arguments.of(List.of("-lastUpdatedOnTS"), List.of("info.pav:lastUpdatedOn", "cid")));
  }

  @ParameterizedTest
  @MethodSource("deepSortOrderings")
  void deepSearchAppendsTheIdTiebreakerSoSearchAfterOrdersTheHitsTotally(List<String> sortList,
                                                                        List<String> expectedOrder) throws Exception {
    List<Page> pages = deepPages(response(1, hit(0)));

    worker.searchDeep(requestContext, "kidney", null, ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, sortList, 2, 0, ModifiedDateRange.ALL, SearchSharingFilter.ALL);

    String source = pages.get(0).source();
    int previous = -1;
    for (String field : expectedOrder) {
      int at = source.indexOf("\"" + field + "\"", previous + 1);
      assertTrue(at > previous, () -> "Expected " + expectedOrder + " in sort order, got " + source);
      previous = at;
    }
  }

  @Test
  void deepSearchDeletesItsPointInTimeWhenAPageFails() throws Exception {
    doThrow(new IOException("connection refused"))
        .when(client).search(any(SearchRequest.class), any(RequestOptions.class));

    assertThrows(CedarDependencyUnavailableException.class,
        () -> worker.searchDeep(requestContext, "kidney", null, ResourceVersionFilter.ALL,
            ResourcePublicationStatusFilter.ALL, null, null, 2, 5, ModifiedDateRange.ALL, SearchSharingFilter.ALL));

    verifyPointInTimeDeleted();
  }

  @Test
  void aStartedWalkOpensAPointInTimeCountsTheResultSetAndHandsBackWhereToResume() throws Exception {
    List<Page> pages = deepPages(response(40, hit(0), hit(1)));

    DeepSearchPage page = worker.searchDeepPage(requestContext, "kidney", null, ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, null, 2, null, null, ModifiedDateRange.ALL, SearchSharingFilter.ALL);

    assertEquals(40, page.result().getTotalCount());
    assertEquals(List.of(0, 1), page.result().getHits().stream().map(SearchHit::docId).toList());
    assertEquals("pit-1", page.pointInTimeId());
    assertEquals("cid-1", page.nextSearchAfter()[1]);
    assertEquals(1, pages.size());
    assertEquals(2, pages.get(0).size());
    assertTrue(pages.get(0).fetchesDocuments());
    assertEquals(null, pages.get(0).searchAfter());
    verify(client).createPit(any(CreatePitRequest.class), any(RequestOptions.class));
    verifyPointInTimeKept();
  }

  @Test
  void aContinuedWalkResumesInTheSamePointInTimeWithoutOpeningOrCountingAgain() throws Exception {
    List<Page> pages = deepPages(response(0, hit(2), hit(3)));
    Object[] resumeAt = {1.0f, "cid-1"};

    DeepSearchPage page = worker.searchDeepPage(requestContext, "kidney", null, ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, null, 2, "pit-carried", resumeAt, ModifiedDateRange.ALL,
        SearchSharingFilter.ALL);

    assertEquals(List.of(2, 3), page.result().getHits().stream().map(SearchHit::docId).toList());
    assertEquals("pit-carried", page.pointInTimeId());
    assertEquals("cid-1", pages.get(0).searchAfter()[1]);
    assertTrue(pages.get(0).source().contains("pit-carried"), pages.get(0).source());
    // The walk counted its result set on the first page; every page after it is handed that total.
    assertEquals(0, page.result().getTotalCount());
    verify(client, never()).createPit(any(CreatePitRequest.class), any(RequestOptions.class));
    verifyPointInTimeKept();
  }

  @Test
  void aShortPageEndsTheWalkAndReleasesTheSnapshot() throws Exception {
    deepPages(response(0, hit(9)));

    DeepSearchPage page = worker.searchDeepPage(requestContext, "kidney", null, ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, null, 2, "pit-carried", new Object[]{1.0f, "cid-8"},
        ModifiedDateRange.ALL, SearchSharingFilter.ALL);

    assertEquals(List.of(9), page.result().getHits().stream().map(SearchHit::docId).toList());
    assertEquals(null, page.pointInTimeId());
    assertEquals(null, page.nextSearchAfter());
    ArgumentCaptor<DeletePitRequest> deleteRequest = ArgumentCaptor.forClass(DeletePitRequest.class);
    verify(client).deletePit(deleteRequest.capture(), any(RequestOptions.class));
    assertEquals(List.of("pit-carried"), deleteRequest.getValue().getPitIds());
  }

  @Test
  void aSnapshotThatIsGoneIsAnExpiredContinuationRatherThanAServerFault() throws Exception {
    // OpenSearch answers 404 search_context_missing once a point in time has been released.
    when(client.search(any(SearchRequest.class), any(RequestOptions.class)))
        .thenThrow(new OpenSearchStatusException("No search context found for id [42]", RestStatus.NOT_FOUND));

    CedarException error = assertThrows(CedarException.class,
        () -> worker.searchDeepPage(requestContext, "kidney", null, ResourceVersionFilter.ALL,
            ResourcePublicationStatusFilter.ALL, null, null, 2, "pit-gone", new Object[]{1.0f, "cid-1"},
            ModifiedDateRange.ALL, SearchSharingFilter.ALL));

    assertEquals(CedarResponseStatus.BAD_REQUEST, error.getErrorPack().getStatus());
    assertEquals(CedarErrorReasonKey.CONTINUATION_EXPIRED, error.getErrorPack().getErrorReasonKey());
    assertTrue(error.getMessage().contains("expired"), error.getMessage());
  }

  @Test
  void aWalkPastTheOpenWalkCapacityClosesTheWalkThatWentLongestWithoutAPage() throws Exception {
    OpensearchConfig config = new ObjectMapper().readValue(
        "{\"indexes\":{\"searchIndex\":{\"name\":\"cedar-search\"}},\"maxResultWindow\":3,\"searchContextKeepAlive\":60000}",
        OpensearchConfig.class);
    when(client.createPit(any(CreatePitRequest.class), any(RequestOptions.class)))
        .thenReturn(new CreatePitResponse("pit-1", 0L, 1, 1, 0, 0, ShardSearchFailure.EMPTY_ARRAY))
        .thenReturn(new CreatePitResponse("pit-2", 0L, 1, 1, 0, 0, ShardSearchFailure.EMPTY_ARRAY));
    ElasticsearchPermissionEnabledContentSearchingWorker bounded = new ElasticsearchPermissionEnabledContentSearchingWorker(
        config, client, new OpenWalkLedger(1, Duration.ofSeconds(60), Instant::now));
    deepPages(response(40, hit(0), hit(1)), response(40, hit(0), hit(1)));

    // Each walk reads a full page and stops, as a client that reads one page of a long result set does.
    DeepSearchPage first = bounded.searchDeepPage(requestContext, "kidney", null, ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, null, 2, null, null, ModifiedDateRange.ALL, SearchSharingFilter.ALL);
    verifyPointInTimeKept();
    DeepSearchPage second = bounded.searchDeepPage(requestContext, "kidney", null, ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, null, 2, null, null, ModifiedDateRange.ALL, SearchSharingFilter.ALL);

    assertEquals("pit-1", first.pointInTimeId());
    assertEquals("pit-2", second.pointInTimeId());
    ArgumentCaptor<DeletePitRequest> deleteRequest = ArgumentCaptor.forClass(DeletePitRequest.class);
    verify(client).deletePit(deleteRequest.capture(), any(RequestOptions.class));
    assertEquals(List.of("pit-1"), deleteRequest.getValue().getPitIds(), "the first walk's context makes room");
  }

  /** A walk that ended frees its place, so a later walk never closes its snapshot a second time. */
  @Test
  void anEndedWalkLeavesTheOpenWalkLedger() throws Exception {
    when(client.createPit(any(CreatePitRequest.class), any(RequestOptions.class)))
        .thenReturn(new CreatePitResponse("pit-1", 0L, 1, 1, 0, 0, ShardSearchFailure.EMPTY_ARRAY))
        .thenReturn(new CreatePitResponse("pit-2", 0L, 1, 1, 0, 0, ShardSearchFailure.EMPTY_ARRAY));
    ElasticsearchPermissionEnabledContentSearchingWorker bounded = boundedWorker(Instant::now);
    deepPages(response(40, hit(0), hit(1)), response(0, hit(2)), response(40, hit(0), hit(1)));

    DeepSearchPage first = bounded.searchDeepPage(requestContext, "kidney", null, ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, null, 2, null, null, ModifiedDateRange.ALL, SearchSharingFilter.ALL);
    bounded.searchDeepPage(requestContext, "kidney", null, ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, null, 2, first.pointInTimeId(), first.nextSearchAfter(),
        ModifiedDateRange.ALL, SearchSharingFilter.ALL);
    bounded.searchDeepPage(requestContext, "kidney", null, ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, null, 2, null, null, ModifiedDateRange.ALL, SearchSharingFilter.ALL);

    assertEquals(List.of(List.of("pit-1")), deletedPointsInTime());
  }

  /** An expired continuation frees its place without closing a snapshot that no longer exists. */
  @Test
  void anExpiredContinuationLeavesTheOpenWalkLedger() throws Exception {
    ElasticsearchPermissionEnabledContentSearchingWorker bounded = boundedWorker(Instant::now);
    when(client.search(any(SearchRequest.class), any(RequestOptions.class)))
        .thenThrow(new OpenSearchStatusException("No search context found for id [42]", RestStatus.NOT_FOUND))
        .thenReturn(response(40, hit(0), hit(1)));

    assertThrows(CedarException.class, () -> bounded.searchDeepPage(requestContext, "kidney", null,
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, null, 2, "pit-gone",
        new Object[]{1.0f, "cid-1"}, ModifiedDateRange.ALL, SearchSharingFilter.ALL));
    bounded.searchDeepPage(requestContext, "kidney", null, ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, null, 2, null, null, ModifiedDateRange.ALL, SearchSharingFilter.ALL);

    verifyPointInTimeKept();
  }

  /** A walk whose keep alive has passed is closed when the next walk records a page. */
  @Test
  void aWalkPastItsKeepAliveIsClosedByTheNextWalk() throws Exception {
    AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
    when(client.createPit(any(CreatePitRequest.class), any(RequestOptions.class)))
        .thenReturn(new CreatePitResponse("pit-1", 0L, 1, 1, 0, 0, ShardSearchFailure.EMPTY_ARRAY))
        .thenReturn(new CreatePitResponse("pit-2", 0L, 1, 1, 0, 0, ShardSearchFailure.EMPTY_ARRAY));
    ElasticsearchPermissionEnabledContentSearchingWorker keptAlive = new ElasticsearchPermissionEnabledContentSearchingWorker(
        config(), client, new OpenWalkLedger(10, Duration.ofSeconds(60), now::get));
    deepPages(response(40, hit(0), hit(1)), response(40, hit(0), hit(1)));

    keptAlive.searchDeepPage(requestContext, "kidney", null, ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, null, 2, null, null, ModifiedDateRange.ALL, SearchSharingFilter.ALL);
    now.set(now.get().plusSeconds(61));
    keptAlive.searchDeepPage(requestContext, "kidney", null, ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, null, 2, null, null, ModifiedDateRange.ALL, SearchSharingFilter.ALL);

    assertEquals(List.of(List.of("pit-1")), deletedPointsInTime());
  }

  @Test
  void aWalkPageThatCannotReachTheClusterClosesItsSnapshot() throws Exception {
    when(client.search(any(SearchRequest.class), any(RequestOptions.class))).thenThrow(new IOException("connection reset"));

    assertThrows(CedarDependencyUnavailableException.class, () -> worker.searchDeepPage(requestContext, "kidney", null,
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, null, 2, "pit-carried",
        new Object[]{1.0f, "cid-1"}, ModifiedDateRange.ALL, SearchSharingFilter.ALL));

    assertEquals(List.of(List.of("pit-carried")), deletedPointsInTime());
  }

  /** A continuation the cluster refuses is the caller's to restart, and its snapshot is closed. */
  @Test
  void aRefusedContinuationIsABadRequestAndClosesItsSnapshot() throws Exception {
    when(client.search(any(SearchRequest.class), any(RequestOptions.class)))
        .thenThrow(new OpenSearchStatusException("Failed to parse search_after", RestStatus.BAD_REQUEST));

    CedarException error = assertThrows(CedarException.class, () -> worker.searchDeepPage(requestContext, "kidney",
        null, ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, null, 2, "pit-carried",
        new Object[]{"not-a-score"}, ModifiedDateRange.ALL, SearchSharingFilter.ALL));

    assertEquals(CedarResponseStatus.BAD_REQUEST, error.getErrorPack().getStatus());
    assertEquals(List.of(List.of("pit-carried")), deletedPointsInTime());
  }

  /** Every key that can give user-1 a role on a resource, in the order the probe names them. */
  private static final List<String> USER_1_ROLE_KEYS =
      List.of("user-1|viewer", "user-1|editor", "user-1|manager");

  /**
   * A page that returns results asks only for the fields a result is assembled from, so a document
   * whose users list names thousands of principals weighs no more in the answer than any other. Each of
   * the searching user's role keys is named in the request, so each hit reports which of them it holds.
   */
  @Test
  void everyPageThatReturnsResultsAsksForTheResultFieldsAndTheSearchersRoleKeys() throws Exception {
    List<Page> pages = deepPages(response(2, hit(0), hit(1)), response(2, hit(0), hit(1)),
        response(2, hit(0), hit(1)));

    worker.search(requestContext, "kidney", null, ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL,
        null, null, 2, 0, ModifiedDateRange.ALL, SearchSharingFilter.ALL);
    worker.searchDeep(requestContext, "kidney", null, ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, null, 2, 0, ModifiedDateRange.ALL, SearchSharingFilter.ALL);
    worker.searchDeepPage(requestContext, "kidney", null, ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, null, 2, null, null, ModifiedDateRange.ALL, SearchSharingFilter.ALL);

    assertEquals(3, pages.size());
    List<String> expectedIncludes = List.of("info", "computedEverybodyPermission",
        "possibleValues.termSources", "possibleValues.ruleKinds", "possibleValues.answersExpanded");
    for (Page page : pages) {
      assertEquals(expectedIncludes, page.includes(), page.source());
      assertEquals(USER_1_ROLE_KEYS, probedRoleKeys(page.source()), page.source());
    }
  }

  @Test
  void nonScoringClausesStayInFilterContextSoOnlyTextAndRankingScore() throws Exception {
    executeSearch("kidney", List.of("template", "field"), ResourceVersionFilter.LATEST,
        ResourcePublicationStatusFilter.PUBLISHED, null, null, 10, 0);

    JsonNode boolQuery = new ObjectMapper().readTree(capturedQuery()).at("/query/bool");
    assertEquals(1, boolQuery.path("must").size(),
        "only the compiled text query belongs in scoring must: " + boolQuery);
    assertTrue(boolQuery.path("must").get(0).toString().contains("kidney"), boolQuery::toString);

    String filtersJson = boolQuery.path("filter").toString();
    assertTrue(filtersJson.contains("user-1|viewer"), "permission clause must be in filter: " + filtersJson);
    assertTrue(filtersJson.contains("info.resourceType"), "resourceTypes clause must be in filter: " + filtersJson);
    assertTrue(filtersJson.contains("info.isLatestVersion"), "version clause must be in filter: " + filtersJson);
    assertTrue(filtersJson.contains("info.bibo:status"), "publication status clause must be in filter: " + filtersJson);
    assertFalse(boolQuery.path("must").toString().contains("user-1|viewer"), boolQuery::toString);
    assertFalse(boolQuery.path("must").toString().contains("info.resourceType"), boolQuery::toString);
    assertFalse(boolQuery.path("must").toString().contains("info.isLatestVersion"), boolQuery::toString);
  }

  @Test
  void omittingRoleProbeRemovesNamedProbeWhileKeepingPermissionEligibilityFilter() throws Exception {
    List<Page> pages = deepPages(response(2, hit(0), hit(1)), response(2, hit(0), hit(1)),
        response(2, hit(0), hit(1)));

    worker.search(requestContext, "kidney", List.of("template"), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, List.of(), 2, 0, SearchFilters.NONE, false);
    worker.searchDeep(requestContext, "kidney", List.of("template"), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, List.of(), 2, 0, SearchFilters.NONE, false);
    worker.searchDeepPage(requestContext, "kidney", List.of("template"), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, List.of(), 2, null, null, SearchFilters.NONE, false);

    assertEquals(3, pages.size());
    List<String> expectedIncludes = List.of("info", "computedEverybodyPermission",
        "possibleValues.termSources", "possibleValues.ruleKinds", "possibleValues.answersExpanded");
    for (Page page : pages) {
      assertEquals(expectedIncludes, page.includes(), page.source());
      assertEquals(List.of(), probedRoleKeys(page.source()), page.source());
      assertTrue(page.source().contains("user-1|viewer"),
          "mandatory permission eligibility filter must remain even when role probe is omitted: " + page.source());
    }
  }

  /**
   * The probe is a filter every document passes: a clause that matches everything, beside one term
   * query per key. It therefore narrows nothing, and a filter never contributes to a hit's score.
   */
  @Test
  void theRoleKeyProbeIsTheLastFilterAndEveryDocumentPassesIt() throws Exception {
    executeSearch("kidney", List.of("template"), ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL,
        null, null, 10, 0);

    JsonNode filters = new ObjectMapper().readTree(capturedQuery()).at("/query/bool/filter");
    JsonNode probe = filters.get(filters.size() - 1).get("bool");
    assertTrue(probe.has("should") && !probe.has("must") && !probe.has("filter") && !probe.has("must_not"),
        probe::toString);
    JsonNode should = probe.get("should");
    assertTrue(should.get(0).has("match_all"), probe::toString);
    assertEquals(USER_1_ROLE_KEYS.size() + 1, should.size(), probe::toString);
    for (int i = 1; i < should.size(); i++) {
      JsonNode term = should.get(i).at("/term/users");
      assertEquals(ElasticsearchPermissionEnabledContentSearchingWorker.ROLE_KEY_QUERY + term.get("value").asText(),
          term.get("_name").asText(), "each clause is named after the key it asks about");
    }
  }

  /**
   * A skipped page is read only for where it ends, so it asks for no fields and names no keys. The page
   * that returns results asks the same query in the same order, with the probe added.
   */
  @Test
  void deepSearchSkipsRowsWithoutTheirFieldsAndAsksTheRequestedPageTheSameQueryWithTheProbe() throws Exception {
    List<Page> pages = deepPages(response(7, hit(0), hit(1), hit(2)), response(7, hit(3), hit(4)),
        response(7, hit(5), hit(6)));

    worker.searchDeep(requestContext, "kidney", null, ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, List.of("name"), 2, 5, ModifiedDateRange.ALL,
        SearchSharingFilter.ALL);

    assertEquals(List.of(List.of(), List.of(), USER_1_ROLE_KEYS),
        pages.stream().map(page -> probedRoleKeys(page.source())).toList());
    assertEquals(List.of(List.of(), List.of(), List.of("info", "computedEverybodyPermission",
        "possibleValues.termSources", "possibleValues.ruleKinds", "possibleValues.answersExpanded")),
        pages.stream().map(Page::includes).toList());

    JsonNode skipped = new ObjectMapper().readTree(pages.get(1).source());
    JsonNode requested = new ObjectMapper().readTree(pages.get(2).source());
    ObjectNode requestedBool = (ObjectNode) requested.at("/query/bool");
    ArrayNode requestedFilters = (ArrayNode) requestedBool.get("filter");
    requestedFilters.remove(requestedFilters.size() - 1);
    if (requestedFilters.isEmpty()) {
      // A query with no filters leaves the filter clause out rather than writing an empty one.
      requestedBool.remove("filter");
    }
    assertEquals(skipped.get("query"), requested.get("query"),
        "without its probe, the requested page asks exactly what the skipped pages asked");
    assertEquals(skipped.get("sort"), requested.get("sort"));
    assertEquals(skipped.get("pit"), requested.get("pit"));
  }

  @Test
  void aHitsRoleKeysAreTheProbeClausesItMatchedAndNothingElse() {
    SearchHit matched = hit(0);
    matched.matchedQueries(new String[]{ElasticsearchPermissionEnabledContentSearchingWorker.ROLE_KEY_QUERY
        + "user-1|editor", "another-named-query", ElasticsearchPermissionEnabledContentSearchingWorker.ROLE_KEY_QUERY
        + "user-1|viewer"});

    // OpenSearch keeps a hit's matched queries by name, in no particular order.
    assertEquals(java.util.Set.of("user-1|editor", "user-1|viewer"),
        java.util.Set.copyOf(ElasticsearchPermissionEnabledContentSearchingWorker.roleKeys(matched)));
    assertEquals(List.of(), ElasticsearchPermissionEnabledContentSearchingWorker.roleKeys(hit(1)),
        "a hit that matched no probe clause holds none of the searching user's keys");
  }

  /** The keys the role key probe names anywhere in a request, without their prefix, in request order. */
  private static List<String> probedRoleKeys(String source) {
    List<String> keys = new ArrayList<>();
    try {
      new ObjectMapper().readTree(source).findValues("_name").forEach(name -> {
        if (name.asText().startsWith(ElasticsearchPermissionEnabledContentSearchingWorker.ROLE_KEY_QUERY)) {
          keys.add(name.asText().substring(ElasticsearchPermissionEnabledContentSearchingWorker.ROLE_KEY_QUERY.length()));
        }
      });
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
    return keys;
  }

  private ElasticsearchPermissionEnabledContentSearchingWorker boundedWorker(java.util.function.Supplier<Instant> clock)
      throws Exception {
    return new ElasticsearchPermissionEnabledContentSearchingWorker(config(), client,
        new OpenWalkLedger(1, Duration.ofSeconds(60), clock));
  }

  private static OpensearchConfig config() throws Exception {
    return new ObjectMapper().readValue(
        "{\"indexes\":{\"searchIndex\":{\"name\":\"cedar-search\"}},\"maxResultWindow\":3,\"searchContextKeepAlive\":60000}",
        OpensearchConfig.class);
  }

  private List<List<String>> deletedPointsInTime() throws Exception {
    ArgumentCaptor<DeletePitRequest> deleteRequest = ArgumentCaptor.forClass(DeletePitRequest.class);
    verify(client, org.mockito.Mockito.atLeast(0)).deletePit(deleteRequest.capture(), any(RequestOptions.class));
    return deleteRequest.getAllValues().stream().map(DeletePitRequest::getPitIds).toList();
  }

  /** The compiled text query, the first clause the search must satisfy. */
  private com.fasterxml.jackson.databind.JsonNode textQuery() throws Exception {
    return new ObjectMapper().readTree(capturedQuery()).at("/query/bool/must/0");
  }

  private void verifyPointInTimeKept() throws Exception {
    verify(client, never()).deletePit(any(DeletePitRequest.class), any(RequestOptions.class));
  }

  private void verifyPointInTimeDeleted() throws Exception {
    ArgumentCaptor<DeletePitRequest> deleteRequest = ArgumentCaptor.forClass(DeletePitRequest.class);
    verify(client).deletePit(deleteRequest.capture(), any(RequestOptions.class));
    assertEquals(List.of("pit-1"), deleteRequest.getValue().getPitIds());
  }

  /**
   * Answers each search with the next given response, recording what the request asked for at the moment
   * it was made. The worker reuses one source builder across the walk, so only a snapshot is evidence.
   */
  private List<Page> deepPages(SearchResponse... responses) throws IOException {
    List<Page> seen = new ArrayList<>();
    Deque<SearchResponse> remaining = new ArrayDeque<>(List.of(responses));
    doAnswer(invocation -> {
      SearchRequest request = invocation.getArgument(0);
      SearchSourceBuilder source = request.source();
      seen.add(new Page(request.indices(), source.size(),
          source.fetchSource() == null || source.fetchSource().fetchSource(),
          source.fetchSource() == null ? List.of() : List.of(source.fetchSource().includes()),
          source.searchAfter(), source.toString()));
      return remaining.poll();
    }).when(client).search(any(SearchRequest.class), any(RequestOptions.class));
    return seen;
  }

  private record Page(String[] indices, int size, boolean fetchesDocuments, List<String> includes,
                      Object[] searchAfter, String source) {
  }

  @Test
  void openSearchBadRequestMapsToClientBadRequestInsteadOfServerError() throws Exception {
    doThrow(new OpenSearchStatusException("Determinizing automaton would require more than 10000 effort", RestStatus.BAD_REQUEST))
        .when(client).search(any(SearchRequest.class), any(RequestOptions.class));

    CedarException searchErr = assertThrows(CedarException.class, () ->
        executeSearch("a".repeat(5000), List.of("template"), ResourceVersionFilter.ALL,
            ResourcePublicationStatusFilter.ALL, null, List.of(), 10, 0));
    assertEquals(CedarResponseStatus.BAD_REQUEST, searchErr.getErrorPack().getStatus());

    CedarException deepErr = assertThrows(CedarException.class, () ->
        worker.searchDeep(requestContext, "a".repeat(5000), List.of("template"), ResourceVersionFilter.ALL,
            ResourcePublicationStatusFilter.ALL, null, List.of(), 10, 0,
            ModifiedDateRange.ALL, SearchSharingFilter.ALL));
    assertEquals(CedarResponseStatus.BAD_REQUEST, deepErr.getErrorPack().getStatus());

    CedarException pageErr = assertThrows(CedarException.class, () ->
        worker.searchDeepPage(requestContext, "a".repeat(5000), List.of("template"), ResourceVersionFilter.ALL,
            ResourcePublicationStatusFilter.ALL, null, List.of(), 10, null, null,
            ModifiedDateRange.ALL, SearchSharingFilter.ALL));
    assertEquals(CedarResponseStatus.BAD_REQUEST, pageErr.getErrorPack().getStatus());
  }

  @Test
  void deeplyNestedBooleanQueryReturnsBadRequest() {
    String deeplyNested = "(".repeat(80) + "title" + ")".repeat(80);
    CedarException err = assertThrows(CedarException.class, () ->
        executeSearch(deeplyNested, List.of("template"), ResourceVersionFilter.ALL,
            ResourcePublicationStatusFilter.ALL, null, List.of(), 10, 0));
    assertEquals(CedarResponseStatus.BAD_REQUEST, err.getErrorPack().getStatus());
  }

  @Test
  void directSharingOnlyDistinguishesRootBrowseFromDescendantSearch() throws Exception {
    // Plain shared-with-everybody browse uses info.everybodyPermission and excludes user home folders.
    worker.search(requestContext, null, List.of(), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, List.of("name"), 10, 0,
        SearchFilters.builder().sharing(SearchSharingFilter.SHARED_WITH_EVERYBODY).directSharingOnly(true).build());
    JsonNode pubDirect = new ObjectMapper().readTree(capturedQuery()).at("/query/bool/filter");
    assertTrue(pubDirect.toString().contains("\"info.everybodyPermission\":[\"read\",\"write\"]"), pubDirect.toString());
    assertTrue(pubDirect.toString().contains("\"must_not\":[{\"term\":{\"info.isUserHome\":{\"value\":true"), pubDirect.toString());

    // Descendant shared-with-everybody search uses computedEverybodyPermission and does not add direct-only clause.
    worker.search(requestContext, "*", List.of(), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, List.of("name"), 10, 0,
        SearchFilters.builder().sharing(SearchSharingFilter.SHARED_WITH_EVERYBODY).directSharingOnly(false).build());
    JsonNode pubSearch = new ObjectMapper().readTree(capturedQuery()).at("/query/bool/filter");
    assertFalse(pubSearch.toString().contains("info.everybodyPermission"), pubSearch.toString());
    assertTrue(pubSearch.toString().contains("\"computedEverybodyPermission\":[\"read\",\"write\"]"), pubSearch.toString());

    // Plain shared-with-me browse without ownedElsewhere uses directUsers + must_not(ownedBy) + must_not(isUserHome).
    worker.search(requestContext, null, List.of(), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, List.of("name"), 10, 0,
        SearchFilters.builder().sharing(SearchSharingFilter.SHARED_WITH_ME).directSharingOnly(true).build());
    JsonNode meDirect = new ObjectMapper().readTree(capturedQuery()).at("/query/bool/filter");
    assertTrue(meDirect.toString().contains("\"directUsers\":[\"user-1|viewer\",\"user-1|editor\",\"user-1|manager\"]"),
        meDirect.toString());
    assertTrue(meDirect.toString().contains("\"must_not\":[{\"term\":{\"info.ownedBy\":{\"value\":\"user-1\""),
        meDirect.toString());
    assertTrue(meDirect.toString().contains("\"must_not\":[{\"term\":{\"info.isUserHome\":{\"value\":true"),
        meDirect.toString());

    // Plain shared-with-me browse with ownedElsewhere unions directShare with (ownedBy && cid in ownedElsewhere).
    worker.search(requestContext, null, List.of(), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, List.of("name"), 10, 0,
        SearchFilters.builder().sharing(SearchSharingFilter.SHARED_WITH_ME).directSharingOnly(true)
            .ownedElsewhere(List.of("https://example.org/templates/handed-over")).build());
    JsonNode meElsewhere = new ObjectMapper().readTree(capturedQuery()).at("/query/bool/filter");
    assertTrue(meElsewhere.toString().contains("\"directUsers\":[\"user-1|viewer\",\"user-1|editor\",\"user-1|manager\"]"),
        meElsewhere.toString());
    assertTrue(meElsewhere.toString().contains("\"cid\":[\"https://example.org/templates/handed-over\"]"),
        meElsewhere.toString());
    assertTrue(meElsewhere.toString().contains("\"info.ownedBy\":{\"value\":\"user-1\""), meElsewhere.toString());
    assertTrue(meElsewhere.toString().contains("\"must_not\":[{\"term\":{\"info.isUserHome\":{\"value\":true"),
        meElsewhere.toString());

    // Descendant shared-with-me search uses materialized users instead of directUsers.
    worker.search(requestContext, "cancer", List.of(), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, List.of("name"), 10, 0,
        SearchFilters.builder().sharing(SearchSharingFilter.SHARED_WITH_ME).directSharingOnly(false).build());
    JsonNode meSearch = new ObjectMapper().readTree(capturedQuery()).at("/query/bool/filter");
    assertFalse(meSearch.toString().contains("directUsers"), meSearch.toString());
    assertTrue(meSearch.toString().contains("\"users\":[\"user-1|viewer\",\"user-1|editor\",\"user-1|manager\"]"),
        meSearch.toString());
  }

  @Test
  void singleQuoteFieldNameDoesNotThrowStringIndexOutOfBounds() throws Exception {
    executeSearch("\\\":abc", List.of("template"), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, List.of(), 10, 0);
  }

  private SearchResponseResult executeSearch(String query, List<String> resourceTypes, ResourceVersionFilter version,
                                             ResourcePublicationStatusFilter publicationStatus, String categoryId,
                                             List<String> sort, int limit, int offset) throws Exception {
    return worker.search(requestContext, query, resourceTypes, version, publicationStatus, categoryId, sort, limit, offset,
        ModifiedDateRange.ALL, SearchSharingFilter.ALL);
  }

  private String capturedQuery() {
    return capturedRequest.get().source().toString();
  }

  private static SearchResponse emptyResponse(long total) {
    return response(total);
  }

  private static SearchHit hit(int docId) {
    SearchHit hit = new SearchHit(docId);
    hit.sortValues(new Object[]{1.0f, "cid-" + docId},
        new DocValueFormat[]{DocValueFormat.RAW, DocValueFormat.RAW});
    return hit;
  }



  private static SearchResponse response(long total, SearchHit... searchHits) {
    SearchHits hits = new SearchHits(searchHits,
        new TotalHits(total, TotalHits.Relation.EQUAL_TO), Float.NaN);
    SearchResponseSections sections = new SearchResponseSections(hits, null, null, false, null, null, 1);
    return new SearchResponse(sections, null, 1, 1, 0, 1L, ShardSearchFailure.EMPTY_ARRAY, Clusters.EMPTY);
  }
}
