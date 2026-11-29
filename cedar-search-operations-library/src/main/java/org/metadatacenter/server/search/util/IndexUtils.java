package org.metadatacenter.server.search.util;

import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.model.request.NodeListQueryType;
import org.metadatacenter.model.request.NodeListRequest;
import org.metadatacenter.model.response.FolderServerNodeListResponse;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.search.elasticsearch.service.ElasticsearchManagementService;
import org.metadatacenter.server.search.elasticsearch.service.ElasticsearchServiceFactory;
import org.metadatacenter.server.search.elasticsearch.service.NodeIndexingService;
import org.metadatacenter.server.search.elasticsearch.service.NodeSearchingService;
import org.metadatacenter.server.url.MicroserviceUrlUtil;
import org.metadatacenter.util.http.LinkHeaderUtil;
import org.metadatacenter.util.http.PagedSortedQuery;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

public class IndexUtils {

  protected static final Logger log = LoggerFactory.getLogger(IndexUtils.class);

  private final int limit;
  private final int maxAttempts;
  private final int delayAttempts;
  private final MicroserviceUrlUtil microserviceUrlUtil;
  private final CedarConfig cedarConfig;

  public IndexUtils(CedarConfig cedarConfig) {
    this.cedarConfig = cedarConfig;
    this.microserviceUrlUtil = cedarConfig.getMicroserviceUrlUtil();
    this.limit = cedarConfig.getResourceRESTAPI().getPagination().getMaxPageSize();
    this.maxAttempts = cedarConfig.getSearchSettings().getSearchRetrieveSettings().getMaxAttempts();
    this.delayAttempts = cedarConfig.getSearchSettings().getSearchRetrieveSettings().getDelayAttempts();
  }

  /**
   * This method retrieves all the resources from the Neo4j Server that are expected to be in the search index.
   * Those resources that don't have to be in the index, such as the "/" folder and the "Lost+Found" folder are ignored.
   */
  public List<FileSystemResource> findAllResources(CedarRequestContext context) throws CedarProcessingException {
    return findAllResources(context, new IndexingProgress());
  }

  /**
   * The same, reporting how far the paging has got. Enumeration writes no document and can run for
   * minutes on a large repository, so a rebuild that reported only its indexing loop would look
   * stalled for the whole of it.
   */
  public List<FileSystemResource> findAllResources(CedarRequestContext context, IndexingProgress progress)
      throws CedarProcessingException {
    FolderServiceSession folders = CedarDataServices.getInstance().getFolderServiceSession(context);
    progress.setTotal(folders.findAllNodesCount());
    return findAllResources(afterId -> folders.findAllNodesAfter(afterId, limit), progress);
  }

  @FunctionalInterface
  interface ResourcePageSource {
    List<FileSystemResource> load(String afterId) throws CedarException;
  }

  List<FileSystemResource> findAllResources(ResourcePageSource pageSource) throws CedarProcessingException {
    return findAllResources(pageSource, new IndexingProgress());
  }

  List<FileSystemResource> findAllResources(ResourcePageSource pageSource, IndexingProgress progress)
      throws CedarProcessingException {
    log.info("Retrieving all resources in identifier order.");
    List<FileSystemResource> resources = new ArrayList<>();
    String afterId = "";
    long countSoFar = 0;
    while (true) {
      List<FileSystemResource> page;
      try (var phase = SearchPhaseEvent.start("enumerate", limit)) {
        page = pageSource.load(afterId);
        if (page != null) phase.resources = page.size();
      } catch (CedarException e) {
        throw new CedarProcessingException("Error while reading resource page after " + afterId, e);
      }
      if (page == null) {
        throw new CedarProcessingException("Resource page was absent after " + afterId);
      }
      // The initial count is only a progress estimate: live creates and deletes change it. An empty
      // page ends the scan; every nonempty page must advance past the last immutable identifier.
      if (page.isEmpty()) break;
      for (FileSystemResource resource : page) {
        if (resource == null || resource.getId() == null || resource.getId().compareTo(afterId) <= 0) {
          throw new CedarProcessingException("Resource pagination did not advance after " + afterId);
        }
        afterId = resource.getId();
        progress.advance();
        if (needsIndexing(resource)) resources.add(resource);
      }
      countSoFar += page.size();
      log.info("Retrieved {} resources", countSoFar);
    }
    return resources;
  }

  public boolean needsIndexing(FileSystemResource folderServerNode) {
    boolean needsIndexing = true;
    if (folderServerNode.getType() == CedarResourceType.FOLDER) {
      FolderServerFolder folderServerFolder = (FolderServerFolder) folderServerNode;
      if (folderServerFolder.isSystem() || folderServerFolder.isUserHome()) {
        needsIndexing = false;
      }
    }
    return needsIndexing;
  }

  public String getNewIndexName(String prefix) {
    Instant now = Instant.now();
    String dateTimeFormatterString = "uuuu-MM-dd't'HHmmss";
    DateTimeFormatter dateTimeFormatter = DateTimeFormatter.ofPattern(dateTimeFormatterString).withZone(ZoneId
        .systemDefault());
    String nowString = dateTimeFormatter.format(now);
    return prefix + "-" + nowString;
  }

  public void deleteOldIndices(ElasticsearchManagementService esManagementService, String aliasName,
                               String newIndexName) throws CedarProcessingException {
    log.info("Listing existing indices.");
    List<String> indexNames = esManagementService.getAllIndices();
    log.info("Found " + indexNames.size());
    for (String iName : indexNames) {
      log.info("Found index:" + iName);
      if (isIndexForAlias(iName, aliasName)) {
        if (!iName.equals(newIndexName)) {
          log.info("Deleting existing index:" + iName);
          esManagementService.deleteIndex(iName);
        } else {
          log.info("Keeping existing index, since it was just generated:" + iName);
        }
      } else {
        log.info("Not touching existing index, it is not in the scope of this task:" + iName);
      }
    }
  }

  void verifyAndPromoteIndex(ElasticsearchManagementService esManagementService, String aliasName,
                             String newIndexName, long expectedDocumentCount) throws CedarProcessingException {
    verifyAndPromoteIndex(esManagementService, aliasName, newIndexName, expectedDocumentCount,
        new IndexingProgress());
  }

  /**
   * The same, reporting its two steps. Both are silent and neither is instant: refreshing and
   * counting a freshly built index takes as long as the index is large, and promotion then deletes
   * every index the alias used to name.
   */
  void verifyAndPromoteIndex(ElasticsearchManagementService esManagementService, String aliasName,
                             String newIndexName, long expectedDocumentCount, IndexingProgress progress)
      throws CedarProcessingException {
    progress.enterPhase(IndexingPhase.VERIFYING);
    log.info("Refreshing newly generated index before promotion: " + newIndexName);
    esManagementService.refreshIndex(newIndexName);

    long actualDocumentCount = esManagementService.countDocuments(newIndexName);
    if (actualDocumentCount != expectedDocumentCount) {
      throw new CedarProcessingException(
          "Refusing to promote index '" + newIndexName + "': expected " + expectedDocumentCount
              + " documents but found " + actualDocumentCount);
    }
    log.info("Verified " + actualDocumentCount + " documents in newly generated index: " + newIndexName);

    progress.enterPhase(IndexingPhase.PROMOTING);
    esManagementService.replaceAlias(newIndexName, aliasName);
    deleteOldIndices(esManagementService, aliasName, newIndexName);
  }

  public void ensureIndexAndAliasExist(ElasticsearchManagementService esManagementService, String aliasName)
      throws CedarProcessingException {
    int cedarIndexCount = 0;

    log.info("Looking for existing CEDAR indices...");
    List<String> indexNames = esManagementService.getAllIndices();
    log.info("Found total of " + indexNames.size() + " indices");
    for (String iName : indexNames) {
      log.info("Looking at index:" + iName);
      if (isIndexForAlias(iName, aliasName)) {
        log.info("Found CEDAR index:" + iName);
        cedarIndexCount++;
      }
    }
    log.info("Found total of " + cedarIndexCount + " CEDAR indices");
    if (cedarIndexCount > 0) {
      log.info("Nothing to do!");
    } else {
      String newIndexName = getNewIndexName(aliasName);
      log.info("Creating brand new CEDAR index:" + newIndexName);
      esManagementService.createSearchIndex(newIndexName);
      esManagementService.addAlias(newIndexName, aliasName);
    }

  }

  private boolean isIndexForAlias(String indexName, String aliasName) {
    return indexName.equals(aliasName) ||
        indexName.matches(Pattern.quote(aliasName) + "-\\d{4}-\\d{2}-\\d{2}t\\d{6}");
  }

  public ElasticsearchManagementService getEsManagementService() {
    ElasticsearchServiceFactory esServiceFactory = ElasticsearchServiceFactory.getInstance(cedarConfig);
    return esServiceFactory.getManagementService();
  }

  public NodeSearchingService getNodeSearchingService() {
    ElasticsearchServiceFactory esServiceFactory = ElasticsearchServiceFactory.getInstance(cedarConfig);
    return esServiceFactory.nodeSearchingService();
  }

  public NodeIndexingService getNodeIndexingService(String newIndexName) {
    ElasticsearchServiceFactory esServiceFactory = ElasticsearchServiceFactory.getInstance(cedarConfig);
    return esServiceFactory.nodeIndexingService(newIndexName);
  }

  public NodeIndexingService getNodeIndexingService() {
    ElasticsearchServiceFactory esServiceFactory = ElasticsearchServiceFactory.getInstance(cedarConfig);
    return esServiceFactory.nodeIndexingService();
  }

  public FolderServerNodeListResponse findAllNodes(CedarRequestContext c, Optional<String> sortParam, int limit, int offset) throws CedarException {

    PagedSortedQuery pagedSortedQuery = new PagedSortedQuery(
        cedarConfig.getResourceRESTAPI().getPagination())
        .sort(sortParam)
        .limit(Optional.of(limit))
        .offset(Optional.of(offset));
    pagedSortedQuery.validate();

    List<String> sortList = pagedSortedQuery.getSortList();

    FolderServiceSession folderSession = CedarDataServices.getInstance().getFolderServiceSession(c);

    // Retrieve all resources
    List<FolderServerResourceExtract> resources = folderSession.findAllNodes(limit, offset, sortList);

    // Build response
    FolderServerNodeListResponse r = new FolderServerNodeListResponse();
    r.setNodeListQueryType(NodeListQueryType.ALL_NODES);
    NodeListRequest req = new NodeListRequest();
    req.setLimit(limit);
    req.setOffset(offset);
    req.setSort(sortList);
    r.setRequest(req);
    long total = folderSession.findAllNodesCount();
    r.setTotalCount(total);
    r.setCurrentOffset(offset);
    r.setResources(resources);
    r.setPaging(LinkHeaderUtil.getPagingLinkHeaders("", total, limit, offset));

    return r;
  }

  public void loadValueSetsOntology() throws CedarProcessingException
  {
    getNodeIndexingService().readValueSets();
  }

}
