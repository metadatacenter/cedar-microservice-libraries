package org.metadatacenter.server.search.util;

import org.metadatacenter.server.search.extraction.ArtifactContentMissingException;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.id.CedarArtifactId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.search.IndexingDocumentDocument;
import org.metadatacenter.server.CategoryServiceSession;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.GraphReadPhaseEvent;
import org.metadatacenter.server.GraphReadBatch;
import org.metadatacenter.server.ResourcePermissionServiceSession;
import org.metadatacenter.server.search.elasticsearch.service.ElasticsearchManagementService;
import org.metadatacenter.server.search.elasticsearch.service.NodeIndexingService;
import org.metadatacenter.server.search.elasticsearch.service.NodeSearchingService;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedCategories;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedPermissions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

import static org.metadatacenter.constant.ElasticsearchConstants.DOCUMENT_CEDAR_ID;

public class RegenerateSearchIndexTask {

  private static final Logger log = LoggerFactory.getLogger(RegenerateSearchIndexTask.class);

  private final static int BATCH_SIZE = GraphReadBatch.MAX_SIZE;

  /**
   * How many resources have their documents built at once. The work waits on the graph and the
   * artifact server rather than on this process, so it scales with concurrency until one of those
   * saturates. Eight stays well inside the artifact client's 100 connections per route and the
   * Neo4j driver's pool, and leaves both services room for live traffic during a rebuild.
   */
  private final static int WORKERS = 8;

  private final CedarConfig cedarConfig;


  public RegenerateSearchIndexTask(CedarConfig cedarConfig) {
    this.cedarConfig = cedarConfig;
  }

  public void ensureSearchIndexExists() throws CedarProcessingException {
    IndexUtils indexUtils = new IndexUtils(cedarConfig);
    ElasticsearchManagementService esManagementService = indexUtils.getEsManagementService();

    String aliasName = cedarConfig.getElasticsearchConfig().getIndexes().getSearchIndex().getName();

    indexUtils.ensureIndexAndAliasExist(esManagementService, aliasName);
  }

  public void regenerateSearchIndex(boolean force, CedarRequestContext requestContext) throws CedarProcessingException {
    regenerateSearchIndex(force, requestContext, new IndexingProgress());
  }

  /**
   * The same rebuild, reporting how far it has got.
   *
   * <p>The progress it records is what this task already computed and discarded: it logged a
   * percentage every hundred resources and kept nothing, so the only account of an eight-hour job was
   * in the resource server's log. The caller passes in the record so that whatever started the
   * rebuild — a status route, a monitoring page — can read it while the rebuild is still running.
   */
  public void regenerateSearchIndex(boolean force, CedarRequestContext requestContext, IndexingProgress progress)
      throws CedarProcessingException {
    log.info("Regenerating search index. Force:" + force);

    IndexUtils indexUtils = new IndexUtils(cedarConfig);
    ElasticsearchManagementService esManagementService = indexUtils.getEsManagementService();
    NodeSearchingService nodeSearchingService = indexUtils.getNodeSearchingService();

    String aliasName = cedarConfig.getElasticsearchConfig().getIndexes().getSearchIndex().getName();
    NodeIndexingService nodeIndexingService = null;
    // Declared out here so the finally block can stop the mirroring it started, on every path out.
    String newIndexName = null;

    boolean regenerate = true;
    try {
      ResourcePermissionServiceSession permissionSession = CedarDataServices.getInstance().getResourcePermissionServiceSession(requestContext);
      CategoryServiceSession categorySession = CedarDataServices.getInstance().getCategoryServiceSession(requestContext);
      FolderServiceSession folderSession = CedarDataServices.getInstance().getFolderServiceSession(requestContext);
      // Get all resources
      log.info("Reading resources from the graph.");
      progress.enterPhase(IndexingPhase.ENUMERATING);
      List<FileSystemResource> resources = force ? List.of() : indexUtils.findAllResources(requestContext, progress);
      // Checks if is necessary to regenerate the index or not
      if (!force) {
        progress.enterPhase(IndexingPhase.COMPARING);
        log.info("Force is false. Checking if it is necessary to regenerate the search index from Neo4j.");
        // Check if the index exists (using the alias). If it exists, check if it contains all resources
        if (esManagementService.indexExists(aliasName)) {
          log.warn("The search index/alias '" + aliasName + "' is present!");
          // Use the artifact ids to check if the resources in the DBs and in the index are different
          List<String> dbResourceIds = getResourceIds(resources);
          log.info("No. of nodes in Neo4j that are expected to be indexed: " + dbResourceIds.size());
          List<String> indexResourceIds = nodeSearchingService.findAllValuesForField(DOCUMENT_CEDAR_ID);
          log.info("No. of content document in the index: " + indexResourceIds.size());
          if (dbResourceIds.size() == indexResourceIds.size()) {
            // Compare the two lists
            List<String> tmp1 = new ArrayList(dbResourceIds);
            List<String> tmp2 = new ArrayList(indexResourceIds);
            Collections.sort(tmp1);
            Collections.sort(tmp2);
            if (tmp1.equals(tmp2)) {
              regenerate = false;
              log.info("Neo4j and search index match. It is not necessary to regenerate the index");
            } else {
              log.warn("Neo4j and search index do not match! (different ids)");
            }
          } else {
            log.warn("Neo4j and search index do not match! (different size)");
          }
        } else {
          log.warn("The search index/alias '" + aliasName + "' does not exist!");
        }
      } else {
        log.info("Force is true. It is not needed to compare the search index and Neo4j");
      }
      if (regenerate) {
        log.info("After all the checks were performed, it seems that the index needs to be regenerated!");
        // Create new index and set it up
        newIndexName = indexUtils.getNewIndexName(aliasName);
        esManagementService.createSearchIndex(newIndexName);
        log.info("Search index created:" + newIndexName);
        // From here on, every live save and delete is mirrored into this index as well as into the
        // one the alias still names. Until this existed, a rebuild discarded every write made while
        // it ran, because promotion deletes the index those writes went to.
        IndexRebuildRegistry.begin(newIndexName);
        // Track live writes before scanning. A create behind the cursor must reach the new index,
        // and a delete must not shift later entries out of the work list. An unforced comparison is
        // deliberately scanned again after mirroring starts when it decides a rebuild is needed.
        progress.enterPhase(IndexingPhase.ENUMERATING);
        resources = indexUtils.findAllResources(requestContext, progress);

        nodeIndexingService = indexUtils.getNodeIndexingService(newIndexName);

        progress.enterPhase(IndexingPhase.INDEXING);
        progress.setTotal(resources.size());
        progress.setTotalByType(countByType(resources));

        // Build each batch's documents on a pool of workers, then write the batch from this thread.
        // Graph facts are read in bounded batches; the workers fetch and extract artifact content.
        // These content reads are independent, so they can overlap without holding a graph transaction.
        // Progress and the batch writes stay on this thread, in work-list order.
        int count = 1;
        int skipped = 0;
        // Graph artifacts whose document the artifact server does not hold. They leave the work list.
        Set<String> withoutDocument = new HashSet<>();
        ExecutorService workers = Executors.newFixedThreadPool(WORKERS, workerThreads());
        try {
          for (int from = 0; from < resources.size(); from += BATCH_SIZE) {
            List<FileSystemResource> batch = resources.subList(from, Math.min(from + BATCH_SIZE, resources.size()));
            // Refreshed every batch rather than asked per resource: against a shared store that would be
            // a round trip for every resource in the repository, for an answer that is almost always no.
            Set<String> liveTouched = IndexRebuildRegistry.liveTouched();
            GraphFacts facts = readGraphFacts(batch.stream()
                .filter(node -> !liveTouched.contains(node.getId())).toList(),
                permissionSession, categorySession, folderSession);
            List<Future<IndexingDocumentDocument>> built = new ArrayList<>(batch.size());
            for (FileSystemResource node : batch) {
              // A live write has already put a current version of this resource into the new index, or
              // removed it. This work list was read before that happened, so writing from it now would
              // replace the newer document with the one this rebuild started with.
              if (liveTouched.contains(node.getId()) || !facts.permissions().containsKey(node.getId())) {
                built.add(null);
              } else {
                NodeIndexingService indexingService = nodeIndexingService;
                built.add(workers.submit(() -> buildDocument(node, indexingService, facts, requestContext)));
              }
            }
            List<IndexingDocumentDocument> documents = new ArrayList<>(batch.size());
            for (int i = 0; i < batch.size(); i++) {
              FileSystemResource node = batch.get(i);
              Future<IndexingDocumentDocument> document = built.get(i);
              if (document == null) {
                skipped++;
              } else {
                IndexingDocumentDocument indexed = await(document, node);
                if (indexed == null) {
                  withoutDocument.add(node.getId());
                } else {
                  documents.add(indexed);
                }
              }
              progress.advance(node.getType());
              if (count % 100 == 0) {
                log.info(String.format("Progress: %.0f%%", (float) (100 * count) / resources.size()));
              }
              count++;
            }
            if (!documents.isEmpty()) {
              log.info(String.format("Batch progress: %d", from / BATCH_SIZE + 1));
              try (var phase = SearchPhaseEvent.start("rebuild-bulk", documents.size())) {
                nodeIndexingService.indexBatch(documents);
              }
            }
          }
        } finally {
          workers.shutdownNow();
        }

        // Make all bulk-indexed documents searchable, verify that the rebuild is complete, atomically
        // promote it, and only then remove the old concrete indices.
        if (skipped > 0) {
          log.info(skipped + " resources were left to the version a live write had already put in the"
              + " new index");
        }
        if (!withoutDocument.isEmpty()) {
          log.warn(withoutDocument.size() + " graph artifacts have no document in the artifact server and were"
              + " left out of the new index: " + withoutDocument);
        }
        // What should be in the new index is the work list, less the artifacts without a document, plus
        // what was created while the rebuild ran, minus what was deleted while it ran. An artifact left
        // out that a live write then indexed counts as created, and one a live write then deleted counts
        // as nothing, because neither is in the work list any longer.
        Set<String> snapshotIds = new HashSet<>(getResourceIds(resources));
        snapshotIds.removeAll(withoutDocument);
        long expectedDocumentCount = resources.size() - withoutDocument.size()
            + IndexRebuildRegistry.expectedCountAdjustment(snapshotIds);
        indexUtils.verifyAndPromoteIndex(esManagementService, aliasName, newIndexName, expectedDocumentCount,
            progress);
      } else {
        log.info(
            "After all the checks were performed, it seems that the index does not need to be regenerated this time.");
      }
    } catch (Exception e) {
      log.error("Error while regenerating index", e);
      throw new CedarProcessingException(e);
    } finally {
      // However this ended, live writes must stop being mirrored into an index that is now either
      // promoted or abandoned.
      IndexRebuildRegistry.end(newIndexName);
      progress.enterPhase(IndexingPhase.DONE);
      // Clear template nodes cache
      if (nodeIndexingService != null) {
        nodeIndexingService.instanceContentExtractor.clearNodesCache();
      }
    }
  }

  private static IndexingDocumentDocument buildDocument(FileSystemResource node, NodeIndexingService indexingService,
                                                        GraphFacts facts,
                                                        CedarRequestContext requestContext)
      throws CedarProcessingException {
    try (var phase = SearchPhaseEvent.start("rebuild-document", 1)) {
      phase.resourceType = node.getType().getValue();
      CedarNodeMaterializedPermissions permissions = facts.permissions().get(node.getId());
      if (permissions == null) {
        throw new CedarProcessingException("The graph holds no permissions for " + node.getId());
      }
      return indexingService.createIndexDocumentWithPlacement(node, permissions,
          facts.categories().get(node.getId()), requestContext, facts.placement(node.getId()));
    }
  }

  /**
   * The graph facts of one batch, read once for all of its resources.
   *
   * @param ancestors          every folder above each resource, from the root down (its last element is the parent)
   * @param openThroughAFolder the resources beneath an open folder at any depth
   */
  record GraphFacts(Map<String, CedarNodeMaterializedPermissions> permissions,
                    Map<String, CedarNodeMaterializedCategories> categories,
                    Map<String, List<String>> ancestors, Set<String> openThroughAFolder) {

    NodeIndexingService.GraphPlacement placement(String id) {
      List<String> chain = ancestors.getOrDefault(id, List.of());
      String parent = chain.isEmpty() ? null : chain.getLast();
      return new NodeIndexingService.GraphPlacement(parent, chain, openThroughAFolder.contains(id));
    }
  }

  static GraphFacts readGraphFacts(List<FileSystemResource> nodes, ResourcePermissionServiceSession permissionSession,
                                   CategoryServiceSession categorySession, FolderServiceSession folderSession) {
    var ids = nodes.stream().map(FileSystemResource::getResourceId).toList();
    Map<String, CedarNodeMaterializedPermissions> permissions;
    try (var phase = GraphReadPhaseEvent.start("rebuild-permissions", nodes.size())) {
      permissions = permissionSession.getResourceMaterializedPermissions(ids);
    }
    Map<String, CedarNodeMaterializedCategories> categories;
    var artifactIds = nodes.stream().filter(FolderServerArtifact.class::isInstance)
        .map(node -> (CedarArtifactId) node.getResourceId()).toList();
    try (var phase = GraphReadPhaseEvent.start("rebuild-categories", artifactIds.size())) {
      categories = categorySession.getArtifactsMaterializedCategories(artifactIds);
    }
    Map<String, List<String>> ancestors;
    try (var phase = GraphReadPhaseEvent.start("rebuild-ancestors", nodes.size())) {
      ancestors = folderSession.findAncestorFolderIds(ids);
    }
    Set<String> openThroughAFolder;
    try (var phase = GraphReadPhaseEvent.start("rebuild-open-folders", nodes.size())) {
      openThroughAFolder = folderSession.findResourcesOpenThroughAFolder(
          nodes.stream().map(FileSystemResource::getId).toList());
    }
    return new GraphFacts(permissions, categories, ancestors, openThroughAFolder);
  }

  /**
   * A worker's document, or the failure that stops the rebuild, naming the resource it was for. Null when
   * the resource is an artifact whose document the artifact server does not hold.
   */
  private static @Nullable IndexingDocumentDocument await(Future<IndexingDocumentDocument> document, FileSystemResource node)
      throws CedarProcessingException {
    try {
      return document.get();
    } catch (ExecutionException e) {
      if (e.getCause() instanceof Error error) {
        throw error;
      }
      if (e.getCause() instanceof ArtifactContentMissingException) {
        return null;
      }
      String message = "Error while building index document: " + node.getId();
      throw e.getCause() instanceof Exception cause
          ? new CedarProcessingException(message, cause)
          : new CedarProcessingException(message, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new CedarProcessingException("Interrupted while building index document: " + node.getId(), e);
    }
  }

  /** Daemon threads, so a rebuild abandoned by a stopping server never holds the process open. */
  private static ThreadFactory workerThreads() {
    AtomicInteger number = new AtomicInteger();
    return runnable -> {
      Thread thread = new Thread(runnable, "search-rebuild-" + number.incrementAndGet());
      thread.setDaemon(true);
      return thread;
    };
  }

  /**
   * The work list broken down by type. Reported alongside the total because it is the one breakdown
   * a reader can check against what the repository is known to hold, and because the types differ so
   * much in cost that knowing the mix explains the rate.
   */
  private Map<CedarResourceType, Long> countByType(List<FileSystemResource> resources) {
    Map<CedarResourceType, Long> counts = new EnumMap<>(CedarResourceType.class);
    for (FileSystemResource resource : resources) {
      counts.merge(resource.getType(), 1L, Long::sum);
    }
    return counts;
  }

  private List<String> getResourceIds(List<FileSystemResource> resources) {
    List<String> ids = new ArrayList<>();
    for (FileSystemResource resource : resources) {
      ids.add(resource.getId());
    }
    return ids;
  }

}
