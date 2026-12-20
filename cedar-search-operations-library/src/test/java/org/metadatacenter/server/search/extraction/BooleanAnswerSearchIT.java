package org.metadatacenter.server.search.extraction;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.http.HttpHost;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.config.OpensearchConfig;
import org.metadatacenter.model.request.ModifiedDateRange;
import org.metadatacenter.model.request.SearchSharingFilter;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.search.elasticsearch.worker.BooleanAnswerFilter;
import org.metadatacenter.server.search.elasticsearch.worker.ElasticsearchPermissionEnabledContentSearchingWorker;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;
import org.opensearch.action.admin.indices.delete.DeleteIndexRequest;
import org.opensearch.action.admin.indices.refresh.RefreshRequest;
import org.opensearch.action.delete.DeleteRequest;
import org.opensearch.action.index.IndexRequest;
import org.opensearch.client.RequestOptions;
import org.opensearch.client.RestClient;
import org.opensearch.client.RestHighLevelClient;
import org.opensearch.client.indices.CreateIndexRequest;
import org.opensearch.common.xcontent.XContentType;
import org.opensearch.search.SearchHit;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Tag("integration")
class BooleanAnswerSearchIT {
  private static final String TEMPLATE = "https://example.org/templates/specimens";
  private static final ObjectMapper JSON = new ObjectMapper();
  private final String index = "cedar-boolean-it-" + UUID.randomUUID();
  private final CedarRequestContext reader = mock(CedarRequestContext.class);
  private ElasticsearchPermissionEnabledContentSearchingWorker worker;

  @Test
  void countsVisibleDocumentsAcrossReplacements() throws Exception {
    var user = new CedarUser();
    user.setId("reader");
    when(reader.getCedarUser()).thenReturn(user);
    var mapping = JSON.readTree(getClass().getResource("/cedar-search.json"));
    assertTrue(mapping.at("/mappings/_doc/properties/booleanAnswers").isObject(), "Use the updated config library");
    String host = System.getenv().getOrDefault("CEDAR_OPENSEARCH_HOST", "127.0.0.1");
    int port = Integer.parseInt(System.getenv().getOrDefault("CEDAR_OPENSEARCH_REST_PORT", "9200"));
    try (var client = new RestHighLevelClient(RestClient.builder(new HttpHost(host, port, "http")))) {
      var create = new CreateIndexRequest(index).settings(mapping.path("settings").toString(), XContentType.JSON)
          .mapping(mapping.at("/mappings/_doc").toString(), XContentType.JSON);
      client.indices().create(create, RequestOptions.DEFAULT);
      try {
        var config = JSON.readValue("""
            {"indexes":{"searchIndex":{"name":"%s"}},"maxResultWindow":100,"searchContextKeepAlive":60000}
            """.formatted(index), OpensearchConfig.class);
        worker = new ElasticsearchPermissionEnabledContentSearchingWorker(config, client);
        put(client, "A", "true", "false");
        put(client, "B", "false", "true");
        put(client, "C", "null", "true");
        put(client, "emptyGroup", "", "true");
        put(client, "private", "false", "true");
        put(client, "other", "false", "true");
        put(client, "legacy", "false", "true");
        put(client, "quoted", "\"false\"", "true");
        put(client, "zero", "0", "true");
        refresh(client);
        check("true", 1, 0, "A");
        check("false", 1, 0, "B");
        check("answered", 2, 0, "A", "B");
        check("unanswered", 2, 0, "C", "emptyGroup");
        check("answered", 2, 1, "B");
        put(client, "D", "false,true,false", "true");
        refresh(client);
        check("false", 2, 0, "B", "D");
        check("true", 2, 0, "A", "D");
        check("answered", 3, 0, "A", "B", "D");
        put(client, "B", "true", "false");
        refresh(client);
        check("false", 1, 0, "D");
        check("true", 3, 0, "A", "B", "D");
        put(client, "B", "null", "false");
        refresh(client);
        check("unanswered", 3, 0, "B", "C", "emptyGroup");
        check("true", 2, 0, "A", "D");
        client.delete(new DeleteRequest(index, "D"), RequestOptions.DEFAULT);
        refresh(client);
        check("false", 0, 0);
        check("answered", 1, 0, "A");
      } finally {
        client.indices().delete(new DeleteIndexRequest(index), RequestOptions.DEFAULT);
      }
    }
  }

  private void check(String state, long total, int offset, String... ids) throws Exception {
    var answer = new BooleanAnswerFilter(TEMPLATE, "/group/frozen", state);
    var result = worker.search(reader, null, List.of(), ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL,
        null, List.of(), Math.max(1, ids.length), offset, ModifiedDateRange.ALL, SearchSharingFilter.ALL, Optional.of(answer));
    assertEquals(total, result.getTotalCount());
    assertEquals(List.of(ids), result.getHits().stream().map(SearchHit::getId).toList());
  }

  private void put(RestHighLevelClient client, String id, String values, String neighbor) throws Exception {
    String template = id.equals("other") ? TEMPLATE + "-other" : TEMPLATE;
    var doc = JSON.createObjectNode().put("cid", id);
    doc.putArray("users").add(id.equals("private") ? "owner|viewer" : "reader|viewer");
    doc.putObject("info").put("resourceType", "instance").put("schema:isBasedOn", template);
    var instance = JSON.createObjectNode();
    var groups = instance.putArray("group");
    for (var value : JSON.readTree("[" + values + "]")) {
      var group = groups.addObject();
      group.putObject("frozen").put("@type", "xsd:boolean").set("@value", value);
      group.putObject("other").put("@type", "xsd:boolean").set("@value", JSON.readTree(neighbor));
    }
    if (!id.equals("legacy")) {
      doc.put("booleanTemplate", template);
      doc.set("booleanAnswers", JSON.valueToTree(BooleanAnswers.extract(instance,
          List.of(List.of("group", "frozen"), List.of("group", "other")))));
    }
    client.index(new IndexRequest(index).id(id).source(doc.toString(), XContentType.JSON), RequestOptions.DEFAULT);
  }

  private void refresh(RestHighLevelClient client) throws Exception {
    client.indices().refresh(new RefreshRequest(index), RequestOptions.DEFAULT);
  }
}
