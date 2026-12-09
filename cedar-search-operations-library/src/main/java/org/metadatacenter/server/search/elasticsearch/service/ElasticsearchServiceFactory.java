package org.metadatacenter.server.search.elasticsearch.service;

import org.metadatacenter.config.CedarConfig;
import org.jspecify.annotations.Nullable;

public class ElasticsearchServiceFactory {

  private static @Nullable ElasticsearchServiceFactory instance;

  private CedarConfig cedarConfig;
  private ElasticsearchManagementService managementService;

  @SuppressWarnings("NullAway.Init")
  private ElasticsearchServiceFactory() {
  }

  public static synchronized ElasticsearchServiceFactory getInstance(CedarConfig cedarConfig) {
    if (instance == null) {
      instance = new ElasticsearchServiceFactory();
      instance.init(cedarConfig);
    } else if (instance.cedarConfig != cedarConfig) {
      // Production initializes the factory once. A shared test JVM boots multiple applications
      // with distinct CedarConfig instances; keeping the first client silently directs later
      // applications at the first fixture's OpenSearch endpoint and leaks that client's threads.
      instance.managementService.closeClient();
      instance.init(cedarConfig);
    }
    return instance;
  }

  private void init(CedarConfig cedarConfig) {
    this.cedarConfig = cedarConfig;
    this.managementService = new ElasticsearchManagementService(cedarConfig.getElasticsearchConfig(), cedarConfig);
  }

  public ElasticsearchManagementService getManagementService() {
    return managementService;
  }

  public NodeIndexingService nodeIndexingService() {
    return nodeIndexingService(cedarConfig.getElasticsearchConfig().getIndexes().getSearchIndex().getName());
  }

  public NodeIndexingService nodeIndexingService(String indexName) {
    return new NodeIndexingService(cedarConfig, indexName, managementService.getClient());
  }

  public NodeSearchingService nodeSearchingService() {
    return new NodeSearchingService(cedarConfig, managementService.getClient());
  }

}
