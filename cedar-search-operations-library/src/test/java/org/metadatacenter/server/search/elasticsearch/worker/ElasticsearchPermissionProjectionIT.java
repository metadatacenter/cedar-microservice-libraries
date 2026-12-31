package org.metadatacenter.server.search.elasticsearch.worker;

import org.apache.http.HttpHost;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.id.CedarUntypedFilesystemResourceId;
import org.metadatacenter.util.json.JsonMapper;
import org.opensearch.action.admin.indices.delete.DeleteIndexRequest;
import org.opensearch.action.admin.indices.refresh.RefreshRequest;
import org.opensearch.action.get.GetRequest;
import org.opensearch.client.RequestOptions;
import org.opensearch.client.RestClient;
import org.opensearch.client.RestHighLevelClient;
import org.opensearch.client.indices.CreateIndexRequest;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Explicit opt-in OpenSearch check; the normal backend-free build does not run *IT classes. */
@Tag("integration")
class ElasticsearchPermissionProjectionIT {
  private static ElasticsearchIndexingWorker.PermissionPatch current(ElasticsearchIndexingWorker worker,
      com.fasterxml.jackson.databind.JsonNode patch, String id) throws Exception {
    return new ElasticsearchIndexingWorker.PermissionPatch(patch, worker.versionOf(id));
  }

  /**
   * Every write that names a version is refused once another writer has changed, created or removed the
   * document, singly and in bulk, and leaves what that writer stored.
   */
  @Test
  void aWriteIsRefusedOnceAnotherWriterHasChangedTheDocument() throws Exception {
    String index = "cedar-permission-it-" + UUID.randomUUID();
    String host = System.getenv().getOrDefault("CEDAR_OPENSEARCH_HOST", "127.0.0.1");
    int port = Integer.parseInt(System.getenv().getOrDefault("CEDAR_OPENSEARCH_REST_PORT", "9200"));
    try (var client = new RestHighLevelClient(RestClient.builder(new HttpHost(host, port, "http")))) {
      var worker = new ElasticsearchIndexingWorker(index, client);
      assertFalse(worker.versionOf("resource").exists(), "an index that does not exist holds no document");
      client.indices().create(new CreateIndexRequest(index), RequestOptions.DEFAULT);
      try {
        var absent = worker.versionOf("resource");
        assertFalse(absent.exists());
        var first = JsonMapper.STRICT_MAPPER.readTree("{\"info\":{}, \"summaryText\":\"first\"}");
        var second = JsonMapper.STRICT_MAPPER.readTree("{\"info\":{}, \"summaryText\":\"second\"}");
        assertTrue(worker.replaceIfUnchanged(first, "resource", absent));
        assertFalse(worker.replaceIfUnchanged(second, "resource", absent), "it was created meanwhile");

        var before = worker.versionOf("resource");
        assertTrue(worker.replaceIfUnchanged(second, "resource", before));
        var stale = new ElasticsearchIndexingWorker.PermissionPatch(first, before);
        assertFalse(worker.replaceIfUnchanged(first, "resource", before));
        assertFalse(worker.updatePermissionProjection(stale, "resource"));
        assertEquals(java.util.Set.of("resource"), worker.updatePermissionProjections(Map.of("resource", stale)));
        assertEquals("second", JsonMapper.STRICT_MAPPER.readTree(client.get(new GetRequest(index, "resource"),
            RequestOptions.DEFAULT).getSourceAsString()).get("summaryText").asText());

        before = worker.versionOf("resource");
        worker.removeFromIndex("resource");
        assertFalse(worker.replaceIfUnchanged(first, "resource", before), "it was removed meanwhile");
        assertFalse(worker.versionOf("resource").exists());
        assertTrue(worker.replaceIfUnchanged(first, "resource", worker.versionOf("resource")));
      } finally {
        client.indices().delete(new DeleteIndexRequest(index), RequestOptions.DEFAULT);
      }
    }
  }

  @Test
  void projectionPreservesContentReplacesPermissionsAndRemovesLegacyCopies() throws Exception {
    String index = "cedar-permission-it-" + UUID.randomUUID();
    String host = System.getenv().getOrDefault("CEDAR_OPENSEARCH_HOST", "127.0.0.1");
    int port = Integer.parseInt(System.getenv().getOrDefault("CEDAR_OPENSEARCH_REST_PORT", "9200"));
    try (var client = new RestHighLevelClient(RestClient.builder(new HttpHost(host, port, "http")))) {
      client.indices().create(new CreateIndexRequest(index)
          .settings(Map.of("index.refresh_interval", "-1"))
          .mapping(Map.of("properties", Map.of("cid", Map.of("type", "keyword")))), RequestOptions.DEFAULT);
      try {
        var worker = new ElasticsearchIndexingWorker(index, client);
        var document = JsonMapper.STRICT_MAPPER.readTree("""
            {"cid":"resource-1", "info":{"name":"name", "obsolete":"remove me"},
             "users":["old-viewer"], "directUsers":["old-direct-viewer"], "groups":["old-group"], "computedEverybodyPermission":"read",
             "infoFields":[{"fieldName":"preserved content"}],
             "possibleValues":{"valueLabels":["Former Smoker"], "termSources":["NCIT"], "answersExpanded":true},
             "booleanTemplate":"template", "booleanAnswers":[{"path":"/answer", "values":[true]}],
             "versionKey":"0000000000.0000000000.0000000001", "ancestorFolderIds":["old-root", "old-folder"],
             "isOpenEffective":false}
            """);
        worker.addToIndex(document, "resource-1");
        worker.addToIndex(document, "legacy-generated-id");
        client.indices().refresh(new RefreshRequest(index), RequestOptions.DEFAULT);
        assertEquals(1, worker.removeLegacyFromIndex(CedarUntypedFilesystemResourceId.build("resource-1")));
        var patch = JsonMapper.STRICT_MAPPER.readTree("""
            {"info":{"name":"name", "parentFolderId":"new-folder"}, "users":["new-viewer"],
             "directUsers":[], "groups":[], "categories":[], "computedEverybodyPermission":null,
             "versionKey":"0000000000.0000000000.0000000002", "ancestorFolderIds":["new-root", "new-folder"],
             "isOpenEffective":true}
            """);
        assertTrue(worker.updatePermissionProjection(current(worker, patch, "resource-1"), "resource-1"));
        assertEquals(patch.get("users"), searchable(client, index, "resource-1").get("users"),
            "visibility must not depend on a periodic refresh");
        var stored = JsonMapper.STRICT_MAPPER.readTree(
            client.get(new GetRequest(index, "resource-1"), RequestOptions.DEFAULT).getSourceAsString());
        assertEquals(document.get("infoFields"), stored.get("infoFields"));
        // Artifact content outside the patch keys survives; the graph facts in it are replaced.
        assertEquals(document.get("possibleValues"), stored.get("possibleValues"));
        assertEquals(document.get("booleanTemplate"), stored.get("booleanTemplate"));
        assertEquals(document.get("booleanAnswers"), stored.get("booleanAnswers"));
        assertEquals(patch.get("versionKey"), stored.get("versionKey"));
        assertEquals(patch.get("ancestorFolderIds"), stored.get("ancestorFolderIds"));
        assertEquals(patch.get("isOpenEffective"), stored.get("isOpenEffective"));
        assertEquals(patch.get("users"), stored.get("users"));
        assertTrue(stored.get("directUsers").isEmpty());
        assertTrue(stored.get("groups").isEmpty());
        assertTrue(stored.get("computedEverybodyPermission").isNull());
        assertFalse(stored.get("info").has("obsolete"));
        assertEquals("new-folder", stored.get("info").get("parentFolderId").asText());
        assertFalse(client.get(new GetRequest(index, "legacy-generated-id"), RequestOptions.DEFAULT).isExists());
        var second = ((com.fasterxml.jackson.databind.node.ObjectNode) document.deepCopy()).put("cid", "resource-2");
        worker.addToIndex(second, "resource-2");
        assertEquals(java.util.Set.of("missing-bulk-resource"), worker.updatePermissionProjections(Map.of(
            "resource-1", current(worker, patch, "resource-1"), "resource-2", current(worker, patch, "resource-2"),
            "missing-bulk-resource", current(worker, patch, "resource-1"))));
        worker.refreshIndex();
        assertEquals(patch.get("users"), searchable(client, index, "resource-2").get("users"));
        var bulkStored = JsonMapper.STRICT_MAPPER.readTree(
            client.get(new GetRequest(index, "resource-2"), RequestOptions.DEFAULT).getSourceAsString());
        assertEquals(second.get("infoFields"), bulkStored.get("infoFields"));
        assertEquals(patch.get("users"), bulkStored.get("users"));
        assertFalse(bulkStored.get("info").has("obsolete"));
        assertFalse(client.get(new GetRequest(index, "missing-bulk-resource"), RequestOptions.DEFAULT).isExists());
        var invalid = JsonMapper.STRICT_MAPPER.readTree("{\"info\":\"not an object\"}");
        assertThrows(org.metadatacenter.exception.CedarProcessingException.class,
            () -> worker.updatePermissionProjections(Map.of("resource-1", current(worker, patch, "resource-1"),
                "resource-2", current(worker, invalid, "resource-2"))),
            "a partial bulk failure must prevent acknowledgement of the durable batch");
        assertFalse(worker.updatePermissionProjection(current(worker, patch, "resource-1"), "missing-resource"));
        assertFalse(client.get(new GetRequest(index, "missing-resource"), RequestOptions.DEFAULT).isExists(),
            "the caller must reconstruct a missing document, not leave a partial document in search");
      } finally {
        client.indices().delete(new DeleteIndexRequest(index), RequestOptions.DEFAULT);
      }
    }
  }

  private static com.fasterxml.jackson.databind.JsonNode searchable(RestHighLevelClient client, String index, String id)
      throws Exception {
    var response = client.search(new org.opensearch.action.search.SearchRequest(index).source(
        new org.opensearch.search.builder.SearchSourceBuilder().query(
            org.opensearch.index.query.QueryBuilders.idsQuery().addIds(id))), RequestOptions.DEFAULT);
    assertEquals(1, response.getHits().getHits().length);
    return JsonMapper.STRICT_MAPPER.readTree(response.getHits().getAt(0).getSourceAsString());
  }
}
