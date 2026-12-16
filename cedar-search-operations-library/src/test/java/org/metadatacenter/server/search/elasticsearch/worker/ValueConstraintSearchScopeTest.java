package org.metadatacenter.server.search.elasticsearch.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.lucene.search.TotalHits;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.metadatacenter.config.OpensearchConfig;
import org.metadatacenter.model.request.ModifiedDateRange;
import org.metadatacenter.model.request.SearchSharingFilter;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;
import org.opensearch.action.search.CreatePitRequest;
import org.opensearch.action.search.CreatePitResponse;
import org.opensearch.action.search.SearchRequest;
import org.opensearch.action.search.SearchResponse;
import org.opensearch.action.search.SearchResponseSections;
import org.opensearch.action.search.ShardSearchFailure;
import org.opensearch.client.RequestOptions;
import org.opensearch.client.RestHighLevelClient;
import org.opensearch.search.SearchHit;
import org.opensearch.search.SearchHits;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The type scope each search path sends for value constraints. The resource server passes an empty type
 * list when a caller names no type, and that must stay an unfiltered search so accessible value
 * constraints are returned by default. A named selector must reach the index unchanged on the ordinary,
 * deep and continued paths alike, alone or mixed with other kinds.
 */
class ValueConstraintSearchScopeTest {

  private static final String RESOURCE_TYPE = "info.resourceType";
  private static final ObjectMapper MAPPER = new ObjectMapper();

  private ElasticsearchPermissionEnabledContentSearchingWorker worker;
  private CedarRequestContext context;
  private CedarUser user;
  private List<SearchRequest> requests;

  @BeforeEach
  void setUp() throws Exception {
    OpensearchConfig config = MAPPER.readValue(
        "{\"indexes\":{\"searchIndex\":{\"name\":\"cedar-search\"}},\"maxResultWindow\":3,\"searchContextKeepAlive\":60000}",
        OpensearchConfig.class);
    RestHighLevelClient client = mock(RestHighLevelClient.class);
    when(client.createPit(any(CreatePitRequest.class), any(RequestOptions.class)))
        .thenReturn(new CreatePitResponse("pit-1", 0L, 1, 1, 0, 0, ShardSearchFailure.EMPTY_ARRAY));
    requests = new ArrayList<>();
    doAnswer(invocation -> {
      requests.add(invocation.getArgument(0));
      return emptyResponse();
    }).when(client).search(any(SearchRequest.class), any(RequestOptions.class));
    worker = new ElasticsearchPermissionEnabledContentSearchingWorker(config, client, new OpenWalkLedger(10,
        java.time.Duration.ofMinutes(1), java.time.Instant::now));
    user = new CedarUser();
    user.setId("https://metadatacenter.org/users/reader");
    context = mock(CedarRequestContext.class);
    when(context.getCedarUser()).thenReturn(user);
  }

  static Stream<Arguments> scopes() {
    return Stream.of(
        Arguments.of(List.of(), List.of()),
        Arguments.of(List.of("value-constraint"), List.of(List.of("value-constraint"))),
        Arguments.of(List.of("field", "value-constraint"), List.of(List.of("field", "value-constraint"))),
        Arguments.of(List.of("field", "element"), List.of(List.of("field", "element"))));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("scopes")
  void everySearchPathSendsTheCallersTypeScopeUnchanged(List<String> types, List<List<String>> expected)
      throws Exception {
    worker.search(context, null, types, ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null,
        List.of("foldersFirst", "name"), 10, 0, ModifiedDateRange.ALL, SearchSharingFilter.ALL);
    worker.searchDeep(context, null, types, ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null,
        List.of("foldersFirst", "name"), 10, 0, ModifiedDateRange.ALL, SearchSharingFilter.ALL);
    worker.searchDeepPage(context, null, types, ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL,
        null, List.of("foldersFirst", "name"), 10, null, null, ModifiedDateRange.ALL, SearchSharingFilter.ALL);

    assertEquals(3, requests.size());
    for (SearchRequest request : requests) {
      assertEquals(expected, typeClauses(MAPPER.readTree(request.source().toString())), request.source().toString());
    }
  }

  /** A count that names the kind counts it, beside the kinds it is asked with. */
  @Test
  void anAccessibleCountThatNamesValueConstraintsCountsThem() throws Exception {
    worker.searchAccessibleResourceCountByUser(List.of("field", "value-constraint"), ResourceRole.VIEWER, user);

    JsonNode query = MAPPER.readTree(requests.get(0).source().toString());
    assertEquals(List.of(List.of("field", "value-constraint")), typeClauses(query));
    assertFalse(query.toString().contains("\"value-constraints\""), "the selector is singular, as indexed");
  }

  private static List<List<String>> typeClauses(JsonNode node) {
    List<List<String>> clauses = new ArrayList<>();
    collect(node, clauses);
    return clauses;
  }

  private static void collect(JsonNode node, List<List<String>> clauses) {
    if (node.isObject()) {
      for (Iterator<Map.Entry<String, JsonNode>> it = node.fields(); it.hasNext(); ) {
        Map.Entry<String, JsonNode> entry = it.next();
        if (entry.getKey().equals("terms") && entry.getValue().has(RESOURCE_TYPE)) {
          List<String> values = new ArrayList<>();
          entry.getValue().get(RESOURCE_TYPE).forEach(value -> values.add(value.asText()));
          clauses.add(values);
        } else {
          collect(entry.getValue(), clauses);
        }
      }
    } else if (node.isArray()) {
      node.forEach(child -> collect(child, clauses));
    }
  }

  private static SearchResponse emptyResponse() {
    SearchHits hits = new SearchHits(new SearchHit[0], new TotalHits(0, TotalHits.Relation.EQUAL_TO), Float.NaN);
    SearchResponseSections sections = new SearchResponseSections(hits, null, null, false, null, null, 1);
    return new SearchResponse(sections, null, 1, 1, 0, 1L, ShardSearchFailure.EMPTY_ARRAY,
        SearchResponse.Clusters.EMPTY);
  }
}
