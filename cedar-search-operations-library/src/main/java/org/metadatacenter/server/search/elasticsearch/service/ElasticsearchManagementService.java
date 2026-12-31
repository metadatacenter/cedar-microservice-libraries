package org.metadatacenter.server.search.elasticsearch.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.http.HttpHost;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.impl.nio.client.HttpAsyncClientBuilder;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.OpensearchConfig;
import org.metadatacenter.config.OpensearchMappingsConfig;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.util.json.JsonMapper;
import org.opensearch.OpenSearchStatusException;
import org.opensearch.action.admin.indices.alias.IndicesAliasesRequest;
import org.opensearch.action.admin.indices.delete.DeleteIndexRequest;
import org.opensearch.action.admin.indices.refresh.RefreshRequest;
import org.opensearch.action.admin.indices.refresh.RefreshResponse;
import org.opensearch.action.support.master.AcknowledgedResponse;
import org.opensearch.client.*;
import org.opensearch.client.core.CountRequest;
import org.opensearch.client.core.CountResponse;
import org.opensearch.client.indices.CreateIndexRequest;
import org.opensearch.client.indices.CreateIndexResponse;
import org.opensearch.client.indices.GetIndexRequest;
import org.opensearch.client.indices.GetIndexResponse;
import org.opensearch.client.indices.PutMappingRequest;
import org.opensearch.common.settings.Settings;
import org.opensearch.common.xcontent.XContentType;
import org.opensearch.core.rest.RestStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

public class ElasticsearchManagementService {

  private static final Logger log = LoggerFactory.getLogger(ElasticsearchManagementService.class);

  private final Map<String, Object> searchIndexSettings;
  private final OpensearchMappingsConfig searchIndexMappings;
  private final RestHighLevelClient elasticClient;
  private final AtomicBoolean closed = new AtomicBoolean();

  public ElasticsearchManagementService(OpensearchConfig config, CedarConfig cedarConfig) {
    this(config, cedarConfig, createClient(config));
  }

  ElasticsearchManagementService(OpensearchConfig config, CedarConfig cedarConfig,
                                  RestHighLevelClient elasticClient) {
    System.setProperty("es.set.netty.runtime.available.processors", "false");
    this.searchIndexSettings = (cedarConfig.getSearchSettingsMappingsConfig().getSettings());
    this.searchIndexMappings = cedarConfig.getSearchSettingsMappingsConfig().getMappings();
    this.elasticClient = elasticClient;
  }

  private static RestHighLevelClient createClient(OpensearchConfig config) {
    RestClientBuilder builder = RestClient.builder(
        new HttpHost(config.getHost(), config.getRestPort(), "http"));
    builder.setRequestConfigCallback(request -> configureRequest(request, config));
    builder.setHttpClientConfigCallback(http -> configureConnections(http, config));
    return new RestHighLevelClient(builder);
  }

  static RequestConfig.Builder configureRequest(RequestConfig.Builder request, OpensearchConfig config) {
    return request
        .setConnectionRequestTimeout(config.getConnectionRequestTimeoutMillis())
        .setConnectTimeout(config.getConnectTimeoutMillis())
        .setSocketTimeout(config.getSocketTimeoutMillis());
  }

  static HttpAsyncClientBuilder configureConnections(HttpAsyncClientBuilder http, OpensearchConfig config) {
    return http
        .setMaxConnTotal(config.getMaxConnections())
        .setMaxConnPerRoute(config.getMaxConnectionsPerRoute());
  }

  RestHighLevelClient getClient() {
    return elasticClient;
  }

  public void closeClient() {
    if (closed.compareAndSet(false, true)) {
      try {
        elasticClient.close();
      } catch (IOException e) {
        log.error("Error closing the OpenSearch client", e);
      }
    }
  }

  public void verifyConnectivity() throws CedarProcessingException {
    try {
      if (!getClient().ping(RequestOptions.DEFAULT)) {
        throw new CedarProcessingException("OpenSearch ping returned false");
      }
    } catch (IOException | RuntimeException e) {
      throw new CedarProcessingException("OpenSearch is unreachable", e);
    }
  }

  public void createSearchIndex(String indexName) throws CedarProcessingException {
    createIndex(indexName, searchIndexSettings, searchIndexMappings);
  }

  /**
   * Applies the shipped search-index mappings additively to an existing concrete index (idempotent).
   *
   * <p>When an index predates a new field mapping (for example before a forced rebuild runs), applying
   * additive mappings before live writes prevents OpenSearch dynamic mapping from creating new string
   * fields as {@code text} with {@code fielddata=false}. If the full mapping update is refused due to
   * a pre-existing dynamic mapping conflict on a single field (such as {@code info.schema:identifier}),
   * each top-level and nested {@code info}/{@code possibleValues} property is applied independently so
   * every compatible new field is still installed, while the single conflicting field is logged and
   * awaits a full rebuild.
   */
  public void ensureSearchIndexMappings(String indexName) throws CedarProcessingException {
    Map<String, Object> doc = searchIndexMappings == null ? null : searchIndexMappings.getDoc();
    if (doc == null || doc.isEmpty()) {
      return;
    }
    try {
      String mappingsJson = JsonMapper.STRICT_MAPPER.writeValueAsString(doc);
      PutMappingRequest request = new PutMappingRequest(indexName).source(mappingsJson, XContentType.JSON);
      AcknowledgedResponse response = getClient().indices().putMapping(request, RequestOptions.DEFAULT);
      if (response.isAcknowledged()) {
        log.info("Ensured search mappings on existing index '{}'", indexName);
      } else {
        log.warn("Search mapping update on index '{}' was not acknowledged", indexName);
      }
    } catch (OpenSearchStatusException conflict) {
      log.warn("Full additive mapping update on index '{}' was refused ({}); applying compatible fields individually",
          indexName, conflict.getMessage());
      applyCompatibleMappingProperties(indexName, doc);
    } catch (IOException e) {
      throw new CedarProcessingException("Error updating mappings on index '" + indexName + "'", e);
    }
  }

  private void applyCompatibleMappingProperties(String indexName, Map<String, Object> doc)
      throws CedarProcessingException {
    Object rawProperties = doc.get("properties");
    if (!(rawProperties instanceof Map<?, ?> properties)) {
      return;
    }
    for (Map.Entry<?, ?> entry : properties.entrySet()) {
      String fieldName = String.valueOf(entry.getKey());
      Object fieldSpec = entry.getValue();
      if (fieldSpec instanceof Map<?, ?> fieldMap
          && fieldMap.get("properties") instanceof Map<?, ?> nestedProps
          && !fieldMap.containsKey("type")) {
        for (Map.Entry<?, ?> nested : nestedProps.entrySet()) {
          String childName = String.valueOf(nested.getKey());
          Map<String, Object> singleNested = Map.of("properties",
              Map.of(fieldName, Map.of("properties", Map.of(childName, nested.getValue()))));
          putSingleMappingProperty(indexName, fieldName + "." + childName, singleNested);
        }
      } else if (fieldSpec != null) {
        Map<String, Object> singleTopLevel = Map.of("properties", Map.of(fieldName, fieldSpec));
        putSingleMappingProperty(indexName, fieldName, singleTopLevel);
      }
    }
  }

  private void putSingleMappingProperty(String indexName, String fieldPath, Map<String, Object> body)
      throws CedarProcessingException {
    try {
      String json = JsonMapper.STRICT_MAPPER.writeValueAsString(body);
      PutMappingRequest request = new PutMappingRequest(indexName).source(json, XContentType.JSON);
      AcknowledgedResponse response = getClient().indices().putMapping(request, RequestOptions.DEFAULT);
      if (!response.isAcknowledged()) {
        log.warn("Additive mapping update for field '{}' on index '{}' was not acknowledged", fieldPath, indexName);
      }
    } catch (OpenSearchStatusException conflict) {
      log.warn("Skipping incompatible mapping update for field '{}' on existing index '{}' (a forced search index "
          + "rebuild will install it): {}", fieldPath, indexName, conflict.getMessage());
    } catch (IOException e) {
      throw new CedarProcessingException(
          "Error updating mapping for field '" + fieldPath + "' on index '" + indexName + "'", e);
    }
  }

  private void createIndex(String indexName, Map<String, Object> indexSettings,
                           OpensearchMappingsConfig indexMappings) throws CedarProcessingException {

    RestHighLevelClient client = getClient();
    CreateIndexRequest createIndexRequest = new CreateIndexRequest(indexName);

    // Set settings
    if (indexSettings != null) {
      createIndexRequest.settings(Settings.builder().loadFromMap(indexSettings));
    }

    // Put mappings
    if (indexMappings.getDoc() != null) {
      try {
        String mappingsJson = JsonMapper.STRICT_MAPPER.writeValueAsString(indexMappings.getDoc());
        createIndexRequest.mapping(mappingsJson, XContentType.JSON);
      } catch (IOException e) {
        throw new CedarProcessingException("Error converting mappings to JSON", e);
      }
    }

    try {
      IndicesClient indicesClient = client.indices();
      CreateIndexResponse createIndexResponse = indicesClient.create(createIndexRequest, RequestOptions.DEFAULT);

      if (!createIndexResponse.isAcknowledged()) {
        throw new CedarProcessingException("Failed to create the index " + indexName);
      } else {
        log.info("The index " + indexName + " has been created");
      }
    } catch (IOException | OpenSearchStatusException e) {
      throw new CedarProcessingException("Error creating the index " + indexName, e);
    }
  }

  public boolean indexExists(String indexName) {
    GetIndexRequest request = new GetIndexRequest(indexName);
    try {
      return getClient().indices().exists(request, RequestOptions.DEFAULT);
    } catch (IOException | OpenSearchStatusException e) {
      log.error("Error checking if index exists: " + indexName, e);
      return false;
    }
  }

  public boolean deleteIndex(String indexName) throws CedarProcessingException {
    DeleteIndexRequest request = new DeleteIndexRequest(indexName);
    try {
      AcknowledgedResponse deleteIndexResponse = getClient().indices().delete(request, RequestOptions.DEFAULT);
      if (!deleteIndexResponse.isAcknowledged()) {
        throw new CedarProcessingException("Failed to delete index '" + indexName + "'");
      } else {
        log.info("The index '" + indexName + "' has been deleted");
        return true;
      }
    } catch (IOException | OpenSearchStatusException e) {
      throw new CedarProcessingException("Error deleting index '" + indexName + "'", e);
    }
  }

  public boolean addAlias(String indexName, String aliasName) throws CedarProcessingException {
    IndicesAliasesRequest request = new IndicesAliasesRequest();
    IndicesAliasesRequest.AliasActions aliasAction = new IndicesAliasesRequest.AliasActions(IndicesAliasesRequest.AliasActions.Type.ADD)
        .index(indexName)
        .alias(aliasName);
    request.addAliasAction(aliasAction);

    try {
      AcknowledgedResponse response = getClient().indices().updateAliases(request, RequestOptions.DEFAULT);
      if (!response.isAcknowledged()) {
        throw new CedarProcessingException("Failed to add alias '" + aliasName + "' to index '" + indexName + "'");
      } else {
        log.info("The alias '" + aliasName + "' has been added to index '" + indexName + "'");
        return true;
      }
    } catch (IOException | OpenSearchStatusException e) {
      throw new CedarProcessingException("Error adding alias '" + aliasName + "' to index '" + indexName + "'", e);
    }
  }

  /**
   * Atomically moves an alias to a single concrete index. The remove and add actions are submitted
   * together so clients never observe an intermediate cluster state without the alias.
   * <p>
   * The removal covers only the indices named after the alias, which are the only ones that carry it. Naming every
   * index would fail the move whenever an unrelated index is deleted while it runs.
   */
  public boolean replaceAlias(String indexName, String aliasName) throws CedarProcessingException {
    IndicesAliasesRequest request = new IndicesAliasesRequest();
    request.addAliasAction(IndicesAliasesRequest.AliasActions.remove()
        .indices(aliasName + "-*")
        .alias(aliasName)
        .mustExist(false));
    request.addAliasAction(IndicesAliasesRequest.AliasActions.add()
        .index(indexName)
        .alias(aliasName));

    try {
      AcknowledgedResponse response = getClient().indices().updateAliases(request, RequestOptions.DEFAULT);
      if (!response.isAcknowledged()) {
        throw new CedarProcessingException(
            "Failed to replace alias '" + aliasName + "' with index '" + indexName + "'");
      }
      log.info("The alias '" + aliasName + "' now points to index '" + indexName + "'");
      return true;
    } catch (IOException | OpenSearchStatusException e) {
      throw new CedarProcessingException(
          "Error replacing alias '" + aliasName + "' with index '" + indexName + "'", e);
    }
  }

  public void refreshIndex(String indexName) throws CedarProcessingException {
    try {
      RefreshResponse response = getClient().indices()
          .refresh(new RefreshRequest(indexName), RequestOptions.DEFAULT);
      if (response.getFailedShards() > 0) {
        throw new CedarProcessingException(
            "Failed to refresh all shards for index '" + indexName + "': "
                + response.getFailedShards() + " shard(s) failed");
      }
      log.info("The index '" + indexName + "' has been refreshed");
    } catch (IOException | OpenSearchStatusException e) {
      throw new CedarProcessingException("Error refreshing index '" + indexName + "'", e);
    }
  }

  public long countDocuments(String indexName) throws CedarProcessingException {
    try {
      CountResponse response = getClient().count(new CountRequest(indexName), RequestOptions.DEFAULT);
      if (response.getFailedShards() > 0) {
        throw new CedarProcessingException(
            "Failed to count all shards for index '" + indexName + "': "
                + response.getFailedShards() + " shard(s) failed");
      }
      return response.getCount();
    } catch (IOException | OpenSearchStatusException e) {
      throw new CedarProcessingException("Error counting documents in index '" + indexName + "'", e);
    }
  }

  public boolean deleteAlias(String indexName, String aliasName) throws CedarProcessingException {
    IndicesAliasesRequest request = new IndicesAliasesRequest();
    IndicesAliasesRequest.AliasActions aliasAction = new IndicesAliasesRequest.AliasActions(IndicesAliasesRequest.AliasActions.Type.REMOVE)
        .index(indexName)
        .alias(aliasName);
    request.addAliasAction(aliasAction);

    try {
      AcknowledgedResponse response = getClient().indices().updateAliases(request, RequestOptions.DEFAULT);
      if (!response.isAcknowledged()) {
        throw new CedarProcessingException("Failed to remove alias '" + aliasName + "' from index '" + indexName + "'");
      } else {
        log.info("The alias '" + aliasName + "' has been removed from the index '" + indexName + "'");
        return true;
      }
    } catch (IOException | OpenSearchStatusException e) {
      throw new CedarProcessingException("Error removing alias '" + aliasName + "' from index '" + indexName + "'", e);
    }
  }

  public List<String> getAllIndices() {
    List<String> indexNames = new ArrayList<>();
    try {
      GetIndexRequest request = new GetIndexRequest("*");
      GetIndexResponse response = getClient().indices().get(request, RequestOptions.DEFAULT);
      indexNames.addAll(Arrays.asList(response.getIndices()));
    } catch (OpenSearchStatusException e) {
      if (e.status() == RestStatus.NOT_FOUND) {
        log.error("There were no indices found", e);
      }
    } catch (IOException e) {
      log.error("There was an error retrieving existing indices", e);
    }
    return indexNames;
  }

}
