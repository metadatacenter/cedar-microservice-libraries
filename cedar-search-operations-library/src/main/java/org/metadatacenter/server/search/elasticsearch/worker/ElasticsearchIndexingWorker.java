package org.metadatacenter.server.search.elasticsearch.worker;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.id.CedarFilesystemResourceId;
import org.metadatacenter.search.IndexedDocumentType;
import org.metadatacenter.search.IndexingDocumentDocument;
import org.metadatacenter.server.search.IndexedDocumentId;
import org.metadatacenter.util.json.JsonMapper;
import org.opensearch.OpenSearchStatusException;
import org.opensearch.action.bulk.BulkRequest;
import org.opensearch.action.bulk.BulkResponse;
import org.opensearch.action.delete.DeleteRequest;
import org.opensearch.action.delete.DeleteResponse;
import org.opensearch.action.get.GetRequest;
import org.opensearch.action.index.IndexRequest;
import org.opensearch.action.index.IndexResponse;
import org.opensearch.action.update.UpdateRequest;
import org.opensearch.client.RequestOptions;
import org.opensearch.client.RestHighLevelClient;
import org.opensearch.client.core.CountRequest;
import org.opensearch.client.core.CountResponse;
import org.opensearch.common.xcontent.XContentType;
import org.opensearch.core.rest.RestStatus;
import org.opensearch.index.query.QueryBuilders;
import org.opensearch.index.reindex.BulkByScrollResponse;
import org.opensearch.index.reindex.DeleteByQueryRequest;
import org.opensearch.script.Script;
import org.opensearch.script.ScriptType;
import org.opensearch.search.fetch.subphase.FetchSourceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.metadatacenter.constant.ElasticsearchConstants.DOCUMENT_CEDAR_ID;
import org.jspecify.annotations.Nullable;

public class ElasticsearchIndexingWorker {

  private static final Logger log = LoggerFactory.getLogger(ElasticsearchIndexingWorker.class);

  /**
   * About the most one bulk request carries, unless one document is larger. OpenSearch holds a whole request
   * in its heap, and refuses one that would take it past its limit. A thousand large documents came to 45 MB,
   * which a 512 MB heap could not take.
   */
  static final long MAX_BULK_BYTES = 5L * 1024 * 1024;

  /**
   * A document as it stood at one moment, or its absence. The search document is assembled from facts
   * read elsewhere, by more than one process. A write that names the version read before those facts is
   * refused once another writer has replaced the document, so older facts never overwrite newer ones.
   */
  public record DocumentVersion(long seqNo, long primaryTerm) {
    public static final DocumentVersion ABSENT = new DocumentVersion(-1, -1);

    public boolean exists() {
      return seqNo >= 0;
    }
  }

  /** A permission patch and the version of the document it was prepared against, which must exist. */
  public record PermissionPatch(JsonNode fields, DocumentVersion before) {}

  private final RestHighLevelClient client;
  private final String indexName;
  private final String documentType;

  public ElasticsearchIndexingWorker(String indexName, RestHighLevelClient client) {
    this.client = client;
    this.indexName = indexName;
    this.documentType = IndexedDocumentType.DOC.getValue();
  }

  public String indexName() {
    return indexName;
  }

  /** The version a document has now, read in real time rather than from the last refresh. */
  public DocumentVersion versionOf(String documentId) throws CedarProcessingException {
    try {
      var found = client.get(new GetRequest(indexName, documentId)
          .fetchSourceContext(FetchSourceContext.DO_NOT_FETCH_SOURCE), RequestOptions.DEFAULT);
      return found.isExists() ? new DocumentVersion(found.getSeqNo(), found.getPrimaryTerm()) : DocumentVersion.ABSENT;
    } catch (OpenSearchStatusException e) {
      // An index not created yet holds no documents. The first write creates it.
      if (e.status() == RestStatus.NOT_FOUND) return DocumentVersion.ABSENT;
      throw new CedarProcessingException(e);
    } catch (IOException e) {
      throw new CedarProcessingException(e);
    }
  }

  /**
   * Indexes a whole document if it still has the version given, and answers false if another writer has
   * changed it. One network attempt is made: every caller keeps a durable record of the work.
   */
  public boolean replaceIfUnchanged(JsonNode json, String documentId, DocumentVersion before)
      throws CedarProcessingException {
    try {
      IndexRequest request = new IndexRequest(indexName).id(documentId)
          .source(JsonMapper.STRICT_MAPPER.writeValueAsString(json), XContentType.JSON)
          .setRefreshPolicy(org.opensearch.action.support.WriteRequest.RefreshPolicy.IMMEDIATE);
      if (before.exists()) request.setIfSeqNo(before.seqNo()).setIfPrimaryTerm(before.primaryTerm());
      else request.create(true);
      IndexResponse response = client.index(request, RequestOptions.DEFAULT);
      if (response.status() != RestStatus.CREATED && response.status() != RestStatus.OK) {
        throw new CedarProcessingException("Failed to index " + documentType + " " + documentId);
      }
      return true;
    } catch (OpenSearchStatusException e) {
      if (e.status() == RestStatus.CONFLICT) return false;
      throw new CedarProcessingException(e);
    } catch (IOException e) {
      throw new CedarProcessingException(e);
    }
  }

  /**
   * Indexes a document under a backend-generated id. Every call creates a new document, so this
   * is only correct where a CEDAR id legitimately maps to many documents, as it does for rules.
   * To index one document per resource, use {@link #addToIndex(JsonNode, String)}.
   */
  public IndexedDocumentId addToIndex(JsonNode json) throws CedarProcessingException {
    return addToIndex(json, null);
  }

  /**
   * Indexes a document under a caller-chosen id, replacing any document already held under that
   * id. Passing the CEDAR id makes indexing idempotent: a resource occupies exactly one document
   * however many times it is indexed, and a re-index needs no prior removal to avoid a duplicate.
   * A null documentId falls back to a backend-generated id.
   */
  public IndexedDocumentId addToIndex(JsonNode json, @Nullable String documentId) throws CedarProcessingException {
    final int maxAttempts = 20;
    try {
      int count = 0;
      while (true) {
        try {
          IndexRequest indexRequest = new IndexRequest(indexName)
              .source(JsonMapper.STRICT_MAPPER.writeValueAsString(json), XContentType.JSON);
          if (documentId != null) {
            indexRequest.id(documentId);
          }
          IndexResponse response = client.index(indexRequest, RequestOptions.DEFAULT);
          // CREATED is a first write, OK an overwrite of an existing document; both leave the
          // index holding exactly what was asked for
          if (response.status() == RestStatus.CREATED || response.status() == RestStatus.OK) {
            log.debug("The " + documentType + " has been indexed");
            return new IndexedDocumentId(response.getId());
          }
          throw new CedarProcessingException("Failed to index " + documentType);
        } catch (IOException e) {
          if (++count > maxAttempts) {
            throw new CedarProcessingException("Max attempts reached while indexing " + documentType, e);
          }
          log.warn("NoNodeAvailableException occurred, retrying... Attempt: " + count, e);
        }
      }
    } catch (Exception e) {
      throw new CedarProcessingException(e);
    }
  }

  /**
   * Removes from the index every document held for a given CEDAR resource.
   * <p>
   * Removal proceeds in two steps because the index can hold a resource under two kinds of id.
   * A document indexed through {@link #addToIndex(JsonNode, String)} sits under the CEDAR id, and
   * a delete by that id is a realtime operation: it reaches a document written moments earlier,
   * before any refresh has made it searchable. A document written under a backend-generated id —
   * by an older build — is reachable only by a query over the cid field,
   * which sees just the refreshed segments. Doing both removes the resource whichever way it was
   * indexed, and confines the refresh race to documents that no current write path produces.
   * The generated-id sweep first counts matching legacy documents, avoiding an empty bulk-by-scroll
   * task on the normal stable-id path. Both legacy queries exclude the canonical id.
   */
  public long removeAllFromIndex(CedarFilesystemResourceId resourceId) throws CedarProcessingException {
    String cedarId = resourceId.getId();
    log.debug("Removing " + documentType + " cid:" + cedarId + " from the " + indexName + " index");
    try {
      long removedCount = 0;

      DeleteRequest byIdRequest = new DeleteRequest(indexName, cedarId)
          .setRefreshPolicy(org.opensearch.action.support.WriteRequest.RefreshPolicy.IMMEDIATE);
      DeleteResponse byIdResponse = client.delete(byIdRequest, RequestOptions.DEFAULT);
      if (byIdResponse.status() == RestStatus.OK) {
        removedCount++;
      }

      removedCount += removeLegacyFromIndex(resourceId);

      if (removedCount == 0) {
        // Either the resource was never indexed, or it is held under a backend-generated id
        // that is not yet searchable. The caller decides whether that is a real failure, so this
        // is a warning here, not an error.
        log.warn("The " + documentType + " cid:" + cedarId + " was not removed from the " + indexName + " index");
      } else {
        log.debug("Removed " + removedCount + " documents of type " + documentType + " cid:" + cedarId + " from the " + indexName + " index");
      }
      return removedCount;
    } catch (IOException e) {
      throw new CedarProcessingException(e);
    }
  }

  /** Removes generated-id copies without deleting the canonical document being updated. */
  public long removeLegacyFromIndex(CedarFilesystemResourceId resourceId) throws CedarProcessingException {
    String cedarId = resourceId.getId();
    try {
      // Current writers use stable ids. Avoid starting an empty scroll/bulk task on
      // every event, but never mistake a partial shard response for no legacy copies.
      var legacyQuery = QueryBuilders.boolQuery()
          .filter(QueryBuilders.matchQuery(DOCUMENT_CEDAR_ID, cedarId))
          .mustNot(QueryBuilders.idsQuery().addIds(cedarId));
      CountResponse legacy = client.count(new CountRequest(indexName).query(legacyQuery), RequestOptions.DEFAULT);
      if (legacy.getFailedShards() != 0) {
        throw new CedarProcessingException("Could not inspect every shard for legacy documents of " + cedarId);
      }
      if (legacy.getCount() > 0) {
        DeleteByQueryRequest byQueryRequest = new DeleteByQueryRequest(indexName);
        byQueryRequest.setQuery(legacyQuery);
        byQueryRequest.setRefresh(true);
        BulkByScrollResponse byQueryResponse = client.deleteByQuery(byQueryRequest, RequestOptions.DEFAULT);
        if (byQueryResponse.isTimedOut() || !byQueryResponse.getBulkFailures().isEmpty()
            || !byQueryResponse.getSearchFailures().isEmpty() || byQueryResponse.getVersionConflicts() != 0) {
          throw new CedarProcessingException("Legacy document removal was incomplete for " + cedarId);
        }
        return byQueryResponse.getDeleted();
      }

      return 0;
    } catch (IOException e) {
      throw new CedarProcessingException(e);
    }
  }

  /**
   * Replaces only graph-derived fields. A script replaces the complete info object rather than
   * recursively merging it, so properties removed from the graph cannot survive in search.
   * Answers false if another writer has changed or removed the document since the patch was prepared,
   * in which case its facts have to be read again.
   */
  public boolean updatePermissionProjection(PermissionPatch patch, String cedarId) throws CedarProcessingException {
    try {
      var response = client.update(permissionUpdate(patch, cedarId)
              .setRefreshPolicy(org.opensearch.action.support.WriteRequest.RefreshPolicy.IMMEDIATE),
          RequestOptions.DEFAULT);
      if (response.status() != RestStatus.OK) {
        throw new CedarProcessingException("Permission projection update failed for " + cedarId);
      }
      return true;
    } catch (OpenSearchStatusException e) {
      if (changedMeanwhile(e.status())) return false;
      throw new CedarProcessingException(e);
    } catch (IOException e) {
      throw new CedarProcessingException(e);
    }
  }

  /**
   * Replaces each top-level field the patch names. The patch is built from graph facts alone, so it carries no
   * value-constraint datatype, which only the stored definition states. The document's recorded
   * {@code info.datatype} is kept whenever the patch's {@code info} does not state one.
   */
  public static final String PERMISSION_PROJECTION_SCRIPT =
      "def keptDatatype = ctx._source.info instanceof Map ? ctx._source.info.get('datatype') : null; "
          + "for (entry in params.patch.entrySet()) { ctx._source[entry.getKey()] = entry.getValue(); } "
          + "if (keptDatatype != null && params.patch.info instanceof Map "
          + "&& !params.patch.info.containsKey('datatype')) { "
          + "Map info = new HashMap(params.patch.info); info.put('datatype', keptDatatype); ctx._source.info = info; }";

  /** Not retried on a conflict: the patch would carry the same facts, and it is the facts that are out of date. */
  static UpdateRequest permissionUpdate(String indexName, PermissionPatch patch, String cedarId) {
    Map<String, Object> fields = JsonMapper.STRICT_MAPPER.convertValue(patch.fields(), Map.class);
    Script script = new Script(ScriptType.INLINE, "painless", PERMISSION_PROJECTION_SCRIPT, Map.of("patch", fields));
    return new UpdateRequest(indexName, cedarId).script(script)
        .setIfSeqNo(patch.before().seqNo()).setIfPrimaryTerm(patch.before().primaryTerm());
  }

  private UpdateRequest permissionUpdate(PermissionPatch patch, String cedarId) {
    return permissionUpdate(indexName, patch, cedarId);
  }

  /** An update of a document that has gone answers 404, and of one that has a newer version 409. */
  private static boolean changedMeanwhile(RestStatus status) {
    return status == RestStatus.NOT_FOUND || status == RestStatus.CONFLICT;
  }

  /**
   * As above for several documents, answering those whose facts have to be read again. An item that
   * failed for any other reason fails the batch.
   */
  public Set<String> updatePermissionProjections(Map<String, PermissionPatch> patches)
      throws CedarProcessingException {
    if (patches.isEmpty()) return Set.of();
    // OpenSearch durably accepts each write before acknowledgement. Its periodic refresh
    // makes batches searchable without stopping the consumer for competing segment flushes.
    BulkRequest request = new BulkRequest();
    patches.forEach((id, patch) -> request.add(permissionUpdate(patch, id)));
    try {
      BulkResponse response = client.bulk(request, RequestOptions.DEFAULT);
      if (response.getItems().length != patches.size()) {
        throw new CedarProcessingException("Incomplete permission bulk response");
      }
      Set<String> changed = new HashSet<>();
      for (var item : response.getItems()) {
        if (item.isFailed()) {
          if (changedMeanwhile(item.status())) changed.add(item.getId());
          else throw new CedarProcessingException("Permission projection failed for " + item.getId()
              + ": " + item.getFailureMessage());
        }
      }
      return changed;
    } catch (IOException e) {
      throw new CedarProcessingException(e);
    }
  }

  /** Completes visibility after reconstructing a missing permission projection in full. */
  public void refreshIndex() throws CedarProcessingException {
    try {
      var response = client.indices().refresh(
          new org.opensearch.action.admin.indices.refresh.RefreshRequest(indexName), RequestOptions.DEFAULT);
      if (response.getFailedShards() != 0) throw new CedarProcessingException("Permission refresh failed for " + indexName);
    } catch (IOException e) {
      throw new CedarProcessingException(e);
    }
  }

  /**
   * Removes from the index all documents with fieldName = fieldValue
   */
  public long removeAllFromIndex(String fieldName, String fieldValue) throws CedarProcessingException {
    log.debug("Removing from the " + indexName + " index the documents with " + fieldName + "=" + fieldValue);
    try {
      // Create the delete by query request
      DeleteByQueryRequest request = new DeleteByQueryRequest(indexName);
      request.setQuery(QueryBuilders.matchQuery(fieldName, fieldValue));

      // Execute the delete by query request
      BulkByScrollResponse response = client.deleteByQuery(request, RequestOptions.DEFAULT);

      long removedCount = response.getDeleted();
      if (removedCount == 0) {
        log.error("No documents have been removed from the " + indexName + " index");
      } else {
        log.debug("Removed " + removedCount + " documents from the " + indexName + " index");
      }
      return removedCount;
    } catch (IOException e) {
      throw new CedarProcessingException(e);
    }
  }

  public void removeFromIndex(String documentId) throws CedarProcessingException {
    try {
      DeleteRequest deleteRequest = new DeleteRequest(indexName, documentId);
      DeleteResponse deleteResponse = client.delete(deleteRequest, RequestOptions.DEFAULT);
      if (deleteResponse.status() != RestStatus.OK) {
        throw new CedarProcessingException("Failed to remove " + documentType + " _id:" + documentId + " from the " + indexName + " index");
      } else {
        log.debug("The " + documentType + " " + documentId + " has been removed from the " + indexName + " index");
      }
    } catch (IOException e) {
      throw new CedarProcessingException("Error removing " + documentType + " _id:" + documentId + " from the " + indexName + " index", e);
    }
  }

  public void addBatch(List<IndexingDocumentDocument> currentBatch) throws CedarProcessingException {
    addBatch(currentBatch, false);
  }

  /** A snapshot may fill an absent document, but must never replace a newer mirrored live write. */
  public void addRebuildBatch(List<IndexingDocumentDocument> currentBatch) throws CedarProcessingException {
    addBatch(currentBatch, true);
  }

  private void addBatch(List<IndexingDocumentDocument> currentBatch, boolean createOnly)
      throws CedarProcessingException {
    if (currentBatch == null || currentBatch.isEmpty()) {
      return;
    }
    BulkRequest bulkRequest = new BulkRequest();

    for (IndexingDocumentDocument ir : currentBatch) {
      JsonNode jsonResource = JsonMapper.STRICT_MAPPER.convertValue(ir, JsonNode.class);
      try {
        IndexRequest indexRequest = new IndexRequest(indexName)
            .source(JsonMapper.STRICT_MAPPER.writeValueAsString(jsonResource), XContentType.JSON)
            .create(createOnly);
        // Index under the CEDAR id, so a resource that appears twice in a regeneration run
        // ends up as one document rather than two
        if (ir.getCid() != null) {
          indexRequest.id(ir.getCid());
        }
        if (bulkRequest.numberOfActions() > 0
            && bulkRequest.estimatedSizeInBytes() + indexRequest.source().length() > MAX_BULK_BYTES) {
          sendBatch(bulkRequest, createOnly);
          bulkRequest = new BulkRequest();
        }
        bulkRequest.add(indexRequest);
      } catch (JsonProcessingException e) {
        throw new CedarProcessingException("Error while serializing indexing document", e);
      }
    }
    sendBatch(bulkRequest, createOnly);
  }

  private void sendBatch(BulkRequest bulkRequest, boolean createOnly) throws CedarProcessingException {
    try {
      BulkResponse bulkResponse = client.bulk(bulkRequest, RequestOptions.DEFAULT);
      if (bulkResponse.hasFailures()) {
        // Only a create conflict is expected: a live write won the race. Every other item failure
        // still aborts the rebuild so a partial index cannot be promoted.
        if (!createOnly || Arrays.stream(bulkResponse.getItems())
            .anyMatch(item -> item.isFailed() && item.status() != RestStatus.CONFLICT)) {
          throw new CedarProcessingException("Failure when processing bulk request: " +
              bulkResponse.buildFailureMessage());
        }
      }
    } catch (IOException e) {
      throw new CedarProcessingException("Error executing bulk request", e);
    }
  }

  /** Remove resources deleted while this rebuild batch was being assembled or written. */
  public void removeRebuildBatch(Collection<String> ids) throws CedarProcessingException {
    if (ids.isEmpty()) return;
    BulkRequest request = new BulkRequest();
    ids.forEach(id -> request.add(new DeleteRequest(indexName, id)));
    try {
      BulkResponse response = client.bulk(request, RequestOptions.DEFAULT);
      if (response.hasFailures()) {
        throw new CedarProcessingException("Failure removing deleted rebuild documents: " + response.buildFailureMessage());
      }
    } catch (IOException e) {
      throw new CedarProcessingException("Error removing deleted rebuild documents", e);
    }
  }
}
