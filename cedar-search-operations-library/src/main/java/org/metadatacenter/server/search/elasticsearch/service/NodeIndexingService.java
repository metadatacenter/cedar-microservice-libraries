package org.metadatacenter.server.search.elasticsearch.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.bridge.PathInfoBuilder;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.id.CedarArtifactId;
import org.metadatacenter.id.CedarFilesystemResourceId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.ResourceVersion;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.model.folderserver.info.FolderServerNodeInfo;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.search.IndexingDocumentDocument;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.search.elasticsearch.worker.ElasticsearchIndexingWorker;
import org.metadatacenter.server.search.elasticsearch.worker.ElasticsearchIndexingWorker.DocumentVersion;
import org.metadatacenter.server.search.elasticsearch.worker.ElasticsearchIndexingWorker.PermissionPatch;
import org.metadatacenter.server.search.extraction.TemplateInstanceContentExtractor;
import org.metadatacenter.server.search.util.IndexRebuildRegistry;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedCategories;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedPermissions;
import org.metadatacenter.util.json.JsonMapper;
import org.opensearch.client.RestHighLevelClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;


public class NodeIndexingService extends AbstractIndexingService {

  private static final Logger log = LoggerFactory.getLogger(NodeIndexingService.class);

  private final ElasticsearchIndexingWorker indexWorker;
  public final TemplateInstanceContentExtractor instanceContentExtractor;

  /**
   * How often a document is assembled again because another writer changed it meanwhile. Each round
   * lost is another writer's success, so running out means the resource is changing without pause.
   */
  public static final int MAX_ROUNDS = 5;

  /**
   * Where a resource's document stood before the facts for a new one were read, in the index that is
   * served and in the one a rebuild is filling. Two processes write these documents, the resource
   * server from an artifact's content and the worker from its permissions, and each writes only over
   * the state it started from. Otherwise the slower of the two would put back what the other replaced.
   */
  public record DocumentState(DocumentVersion served, @Nullable MirrorState mirror) {}

  record MirrorState(String indexName, DocumentVersion version) {}

  /** Kept so that a write can be mirrored into an index this service was not built for. */
  private final String indexName;
  private final RestHighLevelClient client;
  private volatile @Nullable String mirrorIndexName;
  private volatile @Nullable ElasticsearchIndexingWorker mirrorWorker;

  NodeIndexingService(CedarConfig cedarConfig, String indexName, RestHighLevelClient client) {
    indexWorker = new ElasticsearchIndexingWorker(indexName, client);
    instanceContentExtractor = new TemplateInstanceContentExtractor(cedarConfig);
    this.indexName = indexName;
    this.client = client;
  }

  /**
   * A writer for the index a rebuild is filling, when this service is not already that writer.
   *
   * <p>This service writes through the alias, which during a rebuild still names the old index. The
   * new index is filled under its own name, so without this every save made while a rebuild runs is
   * written only to the index that promotion then deletes.
   *
   * <p>Empty when no rebuild is running, and empty for the rebuild's own writer, which would
   * otherwise mirror into itself.
   */
  private Optional<ElasticsearchIndexingWorker> mirror() {
    String target = IndexRebuildRegistry.inProgressIndex().orElse(null);
    if (target == null || target.equals(indexName)) {
      return Optional.empty();
    }
    ElasticsearchIndexingWorker worker = mirrorWorker;
    if (worker == null || !target.equals(mirrorIndexName)) {
      worker = new ElasticsearchIndexingWorker(target, client);
      mirrorWorker = worker;
      mirrorIndexName = target;
    }
    return Optional.of(worker);
  }

  /** Read this before any fact the document is assembled from. */
  public DocumentState documentState(String cedarId) throws CedarProcessingException {
    ElasticsearchIndexingWorker mirror = mirror().orElse(null);
    MirrorState mirrored = mirror == null ? null : new MirrorState(mirror.indexName(), mirror.versionOf(cedarId));
    return new DocumentState(indexWorker.versionOf(cedarId), mirrored);
  }

  /** One conditional write, and whether the index still held the document the writer started from. */
  @FunctionalInterface
  private interface ConditionalWrite {
    boolean to(ElasticsearchIndexingWorker index, DocumentVersion before) throws CedarProcessingException;
  }

  /**
   * Repeats a write in the index being rebuilt, and records that the rebuild must not overwrite it.
   *
   * <p>A rebuild that began or ended since the state was read moves the place the document belongs,
   * so that also answers false and the writer starts over. A failure reaches the caller, whose
   * durable record of the work brings it back: a document left stale here would be served once the
   * index is promoted.
   */
  private boolean mirrorWrite(String cedarId, DocumentState before, ConditionalWrite write)
      throws CedarProcessingException {
    ElasticsearchIndexingWorker mirror = mirror().orElse(null);
    MirrorState expected = before.mirror();
    if (mirror == null || expected == null) return mirror == null && expected == null;
    if (!mirror.indexName().equals(expected.indexName()) || !write.to(mirror, expected.version())) return false;
    IndexRebuildRegistry.recordLiveWrite(cedarId);
    return true;
  }

  /** The same for a removal, so a resource deleted during a rebuild does not come back on promotion. */
  private void mirrorRemoval(CedarFilesystemResourceId resourceId) {
    mirror().ifPresent(worker -> {
      try {
        // Announce before deleting. A rebuild bulk that lands after the deletion must see the
        // marker in its post-bulk check; a later deletion will itself remove the bulk's document.
        IndexRebuildRegistry.recordLiveDelete(resourceId.getId());
        worker.removeAllFromIndex(resourceId);
      } catch (Exception e) {
        log.error("The resource could not be removed from the index being rebuilt, so it will reappear"
            + " in search once that index is promoted. Remove it afterwards. Resource:" + resourceId, e);
      }
    });
  }

  public IndexingDocumentDocument createIndexDocument(FileSystemResource node, CedarNodeMaterializedPermissions permissions,
                                                      @Nullable CedarNodeMaterializedCategories categories, CedarRequestContext requestContext,
                                                      boolean isIndexRegenerationTask) throws CedarProcessingException {
    return createIndexDocument(node, permissions, categories, requestContext, isIndexRegenerationTask,
        CedarDataServices.getInstance().getFolderServiceSession(requestContext));
  }

  /**
   * The same, with the folder session the path is read through supplied by the caller.
   */
  public IndexingDocumentDocument createIndexDocument(FileSystemResource node, CedarNodeMaterializedPermissions permissions,
                                                      @Nullable CedarNodeMaterializedCategories categories, CedarRequestContext requestContext,
                                                      boolean isIndexRegenerationTask, FolderServiceSession folderSession)
      throws CedarProcessingException {
    // Set node's path info.
    //
    // The undecorated path: the only thing read back off it is the parent folder's identifier, in
    // FolderServerNodeInfo.fromNode. Asking for the decorated path instead ran getResourceAuthority
    // and userHasCapability against every element of every resource's ancestor chain — several graph
    // queries per element, for the whole repository — and then discarded every one of those answers.
    // They were also the wrong answers to store: they describe what the user running the rebuild may
    // do, in a document every user searches.
    node.setPathInfo(PathInfoBuilder.getResourcePath(folderSession, node));
    return createIndexDocument(node, permissions, categories, requestContext, isIndexRegenerationTask,
        FolderServerNodeInfo.fromNode(node), GraphPlacement.fromPath(node.getPathInfo()));
  }

  /**
   * A document for a resource whose parent is the only folder above it and is not open. A rebuild reads the whole
   * placement and uses {@link #createIndexDocumentWithPlacement} instead.
   */
  public IndexingDocumentDocument createIndexDocumentWithParent(FileSystemResource node,
      CedarNodeMaterializedPermissions permissions, @Nullable CedarNodeMaterializedCategories categories,
      CedarRequestContext requestContext, @Nullable String parentId) throws CedarProcessingException {
    return createIndexDocumentWithPlacement(node, permissions, categories, requestContext,
        GraphPlacement.directlyUnder(parentId));
  }

  /**
   * Where a resource sits in the folder tree, as a rebuild reads it for a whole batch at once rather than walking
   * each resource's path.
   *
   * @param parentFolderId     the folder directly above the resource, or null for one with no root-connected parent
   * @param ancestorFolderIds  every folder above the resource from the root down, and never the resource itself
   * @param openThroughAFolder whether a folder above the resource is open
   */
  public record GraphPlacement(@Nullable String parentFolderId, List<String> ancestorFolderIds,
                               boolean openThroughAFolder) {
    public GraphPlacement {
      ancestorFolderIds = List.copyOf(ancestorFolderIds);
    }

    /**
     * A resource whose parent is the only folder above it, none of them open. For a caller that knows only the
     * parent: the folders above that parent, and their openness, are not recorded.
     */
    public static GraphPlacement directlyUnder(@Nullable String parentFolderId) {
      return new GraphPlacement(parentFolderId, parentFolderId == null ? List.of() : List.of(parentFolderId), false);
    }

    /** Read from a resource's path, which runs from the root down to the resource itself. */
    static GraphPlacement fromPath(@Nullable List<FolderServerResourceExtract> path) {
      if (path == null || path.isEmpty()) {
        return new GraphPlacement(null, List.of(), false);
      }
      List<String> ancestors = new ArrayList<>();
      boolean open = false;
      for (FolderServerResourceExtract above : path.subList(0, path.size() - 1)) {
        if (above.getType() == CedarResourceType.FOLDER && above.getId() != null) {
          ancestors.add(above.getId());
          open |= Boolean.TRUE.equals(above.getIsOpen());
        }
      }
      return new GraphPlacement(ancestors.isEmpty() ? null : ancestors.getLast(), ancestors, open);
    }
  }

  /** Rebuild workers use the placement already read with their bounded graph-fact batch. */
  public IndexingDocumentDocument createIndexDocumentWithPlacement(FileSystemResource node,
      CedarNodeMaterializedPermissions permissions, @Nullable CedarNodeMaterializedCategories categories,
      CedarRequestContext requestContext, GraphPlacement placement) throws CedarProcessingException {
    var info = FolderServerNodeInfo.fromNode(node);
    info.setParentFolderId(placement.parentFolderId());
    return createIndexDocument(node, permissions, categories, requestContext, true, info, placement);
  }

  /**
   * Sets what search filters on beside the resource's info: its version as a sortable key, the folders above it,
   * and whether OpenView serves it, by its own flag or through an open folder above it. A permission projection
   * sets the same, since a move or a folder's change of openness changes the last two.
   */
  static void setGraphDerivedFields(IndexingDocumentDocument document, FolderServerNodeInfo info,
                                    GraphPlacement placement) {
    ResourceVersion version = info.getVersion();
    document.setVersionKey(version == null ? null : version.sortableKey());
    document.setAncestorFolderIds(placement.ancestorFolderIds());
    document.setIsOpenEffective(info.getIsOpen() || placement.openThroughAFolder());
  }

  private IndexingDocumentDocument createIndexDocument(FileSystemResource node,
      CedarNodeMaterializedPermissions permissions, @Nullable CedarNodeMaterializedCategories categories,
      CedarRequestContext requestContext, boolean isIndexRegenerationTask, FolderServerNodeInfo info,
      GraphPlacement placement)
      throws CedarProcessingException {
    IndexingDocumentDocument ir = new IndexingDocumentDocument(node.getId());
    ir.setInfo(info);
    ir.setMaterializedPermissions(permissions);
    ir.setMaterializedCategories(categories);
    ir.setSummaryText(getSummaryText(node));
    setGraphDerivedFields(ir, info, placement);
    if (node.getType() == CedarResourceType.INSTANCE) {
      var content = instanceContentExtractor.generateInstanceContent(node, requestContext, isIndexRegenerationTask);
      ir.setInfoFields(content.infoFields());
      String template = content.template();
      if (template != null && template.equals(info.getIsBasedOn())) {
        ir.setBooleanTemplate(template);
        ir.setBooleanAnswers(content.answers());
      }
    } else if (node.getType() == CedarResourceType.TEMPLATE
        || node.getType() == CedarResourceType.ELEMENT
        || node.getType() == CedarResourceType.FIELD) {
      var content = instanceContentExtractor.generateSchemaContent(node, requestContext, isIndexRegenerationTask);
      ir.setInfoFields(content.infoFields());
      ir.setPossibleValues(content.answers());
      if (node.getType() == CedarResourceType.FIELD) {
        info.setDatatype(content.datatype());
      }
    } else if (node.getType() == CedarResourceType.VALUE_CONSTRAINT) {
      // Search returns the datatype and filters on it, and matches the listed answers. The other rules stay out
      // of the document, and infoFields is left unset as for folders.
      var stored = instanceContentExtractor.storedConstraint(node.getId(), requestContext, isIndexRegenerationTask);
      info.setDatatype(stored.datatype());
      ir.setPossibleValues(stored.answers());
    }
    return ir;
  }

  /**
   * Writes a resource's whole document, replacing any the index holds.
   *
   * <p>Every caller keeps a durable record of the work, so each index is tried once and a failure
   * reaches the caller. An artifact is written as given, because each change to one queues a
   * projection of its own. A change to a folder does not, so a folder is read from the graph here.
   */
  public void indexDocument(FileSystemResource resource, CedarRequestContext requestContext) throws CedarProcessingException {
    // A caller that could not find the resource has nothing to index. Say so, rather than
    // dereferencing null several frames deeper and reporting it as a NullPointerException.
    if (resource == null) {
      throw new CedarProcessingException("Unable to index a resource that does not exist");
    }
    log.debug("Indexing resource (id = " + resource.getId() + ")");
    CedarDataServices services = CedarDataServices.getInstance();
    for (int round = 0; round < MAX_ROUNDS; round++) {
      DocumentState before = documentState(resource.getId());
      FileSystemResource current = resource;
      CedarNodeMaterializedCategories categories = new CedarNodeMaterializedCategories(resource.getId());
      if (resource.getType() == CedarResourceType.FOLDER) {
        current = services.getFolderServiceSession(requestContext).findResourceById(resource.getResourceId());
        if (current == null) {
          removeDocumentFromIndex(resource.getResourceId());
          return;
        }
      } else {
        categories = services.getCategoryServiceSession(requestContext).getArtifactMaterializedCategories(
            CedarArtifactId.build(resource.getId(), resource.getType()));
      }
      CedarNodeMaterializedPermissions permissions = services.getResourcePermissionServiceSession(requestContext)
          .getResourceMaterializedPermission(resource.getResourceId());
      if (replaceDocument(current, permissions, categories, requestContext, before)) {
        if (resource.getType() == CedarResourceType.FOLDER) removeIfDeleted(resource, requestContext);
        return;
      }
    }
    throw new CedarProcessingException("The search document kept changing while it was written: " + resource.getId());
  }

  /** Writes a whole document into each index, and says whether both still held what the writer started from. */
  boolean replaceDocument(FileSystemResource resource, CedarNodeMaterializedPermissions permissions,
                          @Nullable CedarNodeMaterializedCategories categories, CedarRequestContext requestContext,
                          DocumentState before) throws CedarProcessingException {
    JsonNode document = JsonMapper.STRICT_MAPPER.valueToTree(
        createIndexDocument(resource, permissions, categories, requestContext, false));
    ConditionalWrite write = (index, version) -> {
      // Indexed under the CEDAR id, so re-indexing replaces the resource's document in place
      if (!index.replaceIfUnchanged(document, resource.getId(), version)) return false;
      index.removeLegacyFromIndex(resource.getResourceId());
      return true;
    };
    return write.to(indexWorker, before.served()) && mirrorWrite(resource.getId(), before, write);
  }

  /**
   * Permission and move events change graph-derived fields, not artifact content. Keep the
   * existing content extraction in place; reconstruct it only if the canonical document is absent.
   *
   * @param before the state of the document read before the graph facts
   * @return true if another writer changed the document meanwhile, so the facts have to be read again
   */
  public boolean updatePermissionProjection(FileSystemResource resource, CedarNodeMaterializedPermissions permissions,
                                            @Nullable CedarNodeMaterializedCategories categories,
                                            CedarRequestContext requestContext, DocumentState before)
      throws CedarProcessingException {
    var projection = preparePermissionProjection(resource, permissions, categories, requestContext, before);
    if (before.served().exists()) {
      if (!indexWorker.updatePermissionProjection(new PermissionPatch(projection.patch(), before.served()),
          resource.getId())) return true;
    } else {
      if (!reconstruct(projection, indexWorker, before.served())) return true;
      indexWorker.refreshIndex();
    }
    return !mirrorWrite(resource.getId(), before, (index, version) -> {
      index.removeLegacyFromIndex(resource.getResourceId());
      // A rebuild's target may not have received this resource yet, and then needs a complete document.
      return version.exists()
          ? index.updatePermissionProjection(new PermissionPatch(projection.patch(), version), resource.getId())
          : reconstruct(projection, index, version);
    });
  }

  /** Gives an index that lacks a resource the whole of its document, unless one has arrived meanwhile. */
  private boolean reconstruct(PermissionProjection projection, ElasticsearchIndexingWorker index,
                              DocumentVersion before) throws CedarProcessingException {
    FileSystemResource resource = projection.resource();
    JsonNode document = JsonMapper.STRICT_MAPPER.valueToTree(createIndexDocument(resource,
        projection.permissions(), projection.categories(), projection.context(), false));
    if (!index.replaceIfUnchanged(document, resource.getId(), before)) return false;
    removeIfDeleted(resource, projection.context());
    return true;
  }

  public record PermissionProjection(FileSystemResource resource, CedarNodeMaterializedPermissions permissions,
                                     @Nullable CedarNodeMaterializedCategories categories, CedarRequestContext context,
                                     ObjectNode patch, DocumentState before) {}

  public PermissionProjection preparePermissionProjection(FileSystemResource resource,
      CedarNodeMaterializedPermissions permissions, @Nullable CedarNodeMaterializedCategories categories,
      CedarRequestContext requestContext, DocumentState before) throws CedarProcessingException {
    FolderServiceSession folderSession = CedarDataServices.getInstance().getFolderServiceSession(requestContext);
    resource.setPathInfo(PathInfoBuilder.getResourcePath(folderSession, resource));
    IndexingDocumentDocument projection = new IndexingDocumentDocument(resource.getId());
    FolderServerNodeInfo info = FolderServerNodeInfo.fromNode(resource);
    projection.setInfo(info);
    projection.setSummaryText(getSummaryText(resource));
    projection.setMaterializedPermissions(permissions);
    projection.setMaterializedCategories(categories);
    setGraphDerivedFields(projection, info, GraphPlacement.fromPath(resource.getPathInfo()));
    ObjectNode patch = permissionProjectionFields(projection);

    indexWorker.removeLegacyFromIndex(resource.getResourceId());
    return new PermissionProjection(resource, permissions, categories, requestContext, patch, before);
  }

  /**
   * Writes part of a durable batch; normal index refresh makes the accepted updates searchable.
   *
   * @return the resources whose documents another writer changed meanwhile, to be projected again
   */
  public Set<String> updatePermissionProjections(List<PermissionProjection> projections) throws CedarProcessingException {
    Set<String> changed = new HashSet<>(writeBatch(indexWorker, projections, projection -> projection.before().served()));
    ElasticsearchIndexingWorker mirror = mirror().orElse(null);
    List<PermissionProjection> mirrored = new ArrayList<>();
    for (var projection : projections) {
      String id = projection.resource().getId();
      MirrorState expected = projection.before().mirror();
      if (changed.contains(id) || (mirror == null && expected == null)) continue;
      if (mirror == null || expected == null || !mirror.indexName().equals(expected.indexName())) {
        changed.add(id); // A rebuild began or ended since this document's state was read.
      } else {
        mirror.removeLegacyFromIndex(projection.resource().getResourceId());
        mirrored.add(projection);
      }
    }
    if (mirror != null) {
      Set<String> changedThere = writeBatch(mirror, mirrored, projection -> mirroredVersion(projection.before()));
      changed.addAll(changedThere);
      for (var projection : mirrored) {
        String id = projection.resource().getId();
        if (!changedThere.contains(id)) IndexRebuildRegistry.recordLiveWrite(id);
      }
    }
    return changed;
  }

  private static DocumentVersion mirroredVersion(DocumentState state) {
    return state.mirror() == null ? DocumentVersion.ABSENT : state.mirror().version();
  }

  /** Patches the documents an index holds and gives it the others whole, answering those that had changed. */
  private Set<String> writeBatch(ElasticsearchIndexingWorker index, List<PermissionProjection> projections,
                                 Function<PermissionProjection, DocumentVersion> before) throws CedarProcessingException {
    Map<String, PermissionPatch> patches = new LinkedHashMap<>();
    for (var projection : projections) {
      DocumentVersion version = before.apply(projection);
      if (version.exists()) patches.put(projection.resource().getId(), new PermissionPatch(projection.patch(), version));
    }
    Set<String> changed = new HashSet<>(index.updatePermissionProjections(patches));
    for (var projection : projections) {
      DocumentVersion version = before.apply(projection);
      if (!version.exists() && !reconstruct(projection, index, version)) changed.add(projection.resource().getId());
    }
    return changed;
  }

  /**
   * The fields a permission projection replaces: the graph facts. The content read from the artifact server —
   * {@code infoFields}, {@code possibleValues}, {@code booleanTemplate}, {@code booleanAnswers} — sits outside these
   * keys, so {@link ElasticsearchIndexingWorker#PERMISSION_PROJECTION_SCRIPT} leaves it as it is.
   */
  static final List<String> PERMISSION_PROJECTION_FIELDS = List.of("cid", "info", "summaryText", "users",
      "directUsers", "groups", "computedEverybodyPermission", "categories", "versionKey", "ancestorFolderIds",
      "isOpenEffective");

  static ObjectNode permissionProjectionFields(IndexingDocumentDocument projection) {
    ObjectNode serialized = JsonMapper.STRICT_MAPPER.valueToTree(projection);
    ObjectNode patch = JsonMapper.STRICT_MAPPER.createObjectNode();
    for (String field : PERMISSION_PROJECTION_FIELDS) {
      // Explicit nulls clear old values even if the mapper omits a null property.
      patch.set(field, serialized.get(field));
    }
    return patch;
  }

  public void indexBatch(List<IndexingDocumentDocument> currentBatch) throws CedarProcessingException {
    indexWorker.addRebuildBatch(currentBatch);
    var deleted = IndexRebuildRegistry.store().snapshot().deleted();
    indexWorker.removeRebuildBatch(currentBatch.stream().map(IndexingDocumentDocument::getCid)
        .filter(deleted::contains).toList());
  }

  private String getSummaryText(FileSystemResource node) {
    StringBuilder sb = new StringBuilder();
    if (node.getName() != null) {
      sb.append(node.getName());
    }
    if (node.getDescription() != null && !node.getDescription().isBlank()) {
      if (!sb.isEmpty()) {
        sb.append(" ");
      }
      sb.append(node.getDescription().trim());
    }
    if (node instanceof FolderServerArtifact) {
      if (node instanceof FolderServerSchemaArtifact) {
        FolderServerSchemaArtifact resource = (FolderServerSchemaArtifact) node;
        ResourceVersion version = resource.getVersion();
        if (version != null && version.getValue() != null && !version.getValue().isBlank()) {
          if (!sb.isEmpty()) {
            sb.append(" ");
          }
          sb.append(version.getValue().trim());
        }
      }

      FolderServerArtifact resource = (FolderServerArtifact) node;
      String identifier = resource.getIdentifier();
      if (identifier != null && !identifier.isBlank()) {
        if (!sb.isEmpty()) {
          sb.append(" ");
        }
        sb.append(identifier.trim());
      }
    }
    return sb.toString();
  }

  /** Make the index's latest writes and removals visible to search. */
  public void refreshIndex() throws CedarProcessingException {
    indexWorker.refreshIndex();
  }

  /**
   * Remove a document just written for a resource the graph no longer holds.
   *
   * A permission projection rebuilds a document in full only when its update found none, and that is
   * also what a delete leaves when it runs between the projection's graph read and its write. Every
   * delete removes the graph node before the document, so reading the graph again after the write
   * settles every interleaving: a resource that is gone loses the document just rebuilt for it.
   * Writers that re-index outside the permission projection call this after their write as well.
   */
  public void removeIfDeleted(FileSystemResource resource, CedarRequestContext requestContext)
      throws CedarProcessingException {
    FolderServiceSession folderSession = CedarDataServices.getInstance().getFolderServiceSession(requestContext);
    if (folderSession.findResourceById(resource.getResourceId()) == null) {
      log.info("The resource was deleted while its document was being written; removing it from the index:"
          + resource.getId());
      removeDocumentFromIndex(resource.getResourceId());
    }
  }

  public long removeDocumentFromIndex(CedarFilesystemResourceId resourceId) throws CedarProcessingException {
    if (resourceId != null) {
      log.debug("Removing resource from index (id = " + resourceId + ")");
      long removed = indexWorker.removeAllFromIndex(resourceId);
      mirrorRemoval(resourceId);
      return removed;
    } else {
      return -1;
    }
  }

}
