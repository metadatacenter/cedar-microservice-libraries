package org.metadatacenter.server.search.elasticsearch.service;

import org.metadatacenter.server.search.util.SearchPhaseEvent;

import org.metadatacenter.model.request.ModifiedDateRange;
import org.metadatacenter.model.request.SearchSharingFilter;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.OpensearchConfig;
import org.metadatacenter.config.TrustedFoldersConfig;
import org.metadatacenter.exception.CedarDependencyUnavailableException;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.id.CedarCategoryId;
import org.metadatacenter.id.CedarGroupId;
import org.metadatacenter.id.CedarResourceId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FolderServerCategory;
import org.metadatacenter.model.folderserver.extract.FolderServerCategoryExtract;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.model.folderserver.extract.FolderServerSchemaArtifactExtract;
import org.metadatacenter.model.folderserver.extract.FolderServerValueConstraintExtract;
import org.metadatacenter.model.folderserver.info.FolderServerNodeInfo;
import org.metadatacenter.model.request.NodeListRequest;
import org.metadatacenter.model.response.FolderServerNodeListResponse;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.search.IndexedDocumentDocument;
import org.metadatacenter.search.PossibleValues;
import org.metadatacenter.server.security.model.auth.CurrentUserResourcePermissions;
import org.metadatacenter.server.search.elasticsearch.permission.CurrentUserPermissionUpdaterForSearchResource;
import org.metadatacenter.server.search.elasticsearch.permission.CurrentUserPermissionUpdaterForSearchFolder;
import org.metadatacenter.search.IndexedDocumentType;
import org.metadatacenter.server.CategoryServiceSession;
import org.metadatacenter.server.search.IndexedDocumentId;
import org.metadatacenter.server.search.elasticsearch.worker.BooleanAnswerFilter;
import org.metadatacenter.server.search.elasticsearch.worker.DeepSearchPage;
import org.metadatacenter.server.search.elasticsearch.worker.ElasticsearchPermissionEnabledContentSearchingWorker;
import org.metadatacenter.server.search.elasticsearch.worker.ElasticsearchSearchingWorker;
import org.metadatacenter.server.search.elasticsearch.worker.SearchFilters;
import org.metadatacenter.server.search.elasticsearch.worker.SearchResponseResult;
import org.metadatacenter.server.search.elasticsearch.worker.TermSourceList;
import org.metadatacenter.server.search.elasticsearch.worker.ValueCountFilter;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedPermissions;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;
import org.metadatacenter.util.TrustedByUtil;
import org.metadatacenter.util.http.LinkHeaderUtil;
import org.metadatacenter.util.json.JsonMapper;
import org.opensearch.action.search.SearchRequest;
import org.opensearch.action.search.SearchResponse;
import org.opensearch.client.RequestOptions;
import org.opensearch.client.RestHighLevelClient;
import org.opensearch.common.document.DocumentField;
import org.opensearch.core.common.text.Text;
import org.opensearch.index.query.BoolQueryBuilder;
import org.opensearch.index.query.QueryBuilder;
import org.opensearch.index.query.QueryBuilders;
import org.opensearch.search.SearchHit;
import org.opensearch.search.SearchHits;
import org.opensearch.search.builder.SearchSourceBuilder;
import org.opensearch.search.fetch.subphase.highlight.HighlightField;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Map;
import java.util.regex.Pattern;

import static org.metadatacenter.constant.ElasticsearchConstants.*;
import org.jspecify.annotations.Nullable;

public class NodeSearchingService extends AbstractSearchingService {

  private static final Logger log = LoggerFactory.getLogger(NodeSearchingService.class);

  private final RestHighLevelClient client;
  private final CedarConfig cedarConfig;
  private final OpensearchConfig config;
  private final TrustedFoldersConfig trustedFoldersConfig;
  private final ElasticsearchPermissionEnabledContentSearchingWorker permissionEnabledSearchWorker;
  private final ElasticsearchSearchingWorker searchWorker;

  NodeSearchingService(CedarConfig cedarConfig, RestHighLevelClient client) {
    this.client = client;
    this.cedarConfig = cedarConfig;
    this.config = cedarConfig.getElasticsearchConfig();
    this.trustedFoldersConfig = cedarConfig.getTrustedFolders();
    permissionEnabledSearchWorker = new ElasticsearchPermissionEnabledContentSearchingWorker(cedarConfig.getElasticsearchConfig(), client);
    searchWorker = new ElasticsearchSearchingWorker(cedarConfig.getElasticsearchConfig(), client);
  }

  public @Nullable IndexedDocumentId getByCedarId(String resourceId) throws CedarProcessingException {
    return getByCedarId(client, resourceId, config.getIndexes().getSearchIndex().getName(), IndexedDocumentType.DOC.getValue());
  }

  public @Nullable Map<String, Object> getDocumentByCedarId(CedarResourceId resourceId) throws CedarProcessingException {
    try {
      // Create the search request
      SearchRequest searchRequest = new SearchRequest(config.getIndexes().getSearchIndex().getName());
      SearchSourceBuilder searchSourceBuilder = new SearchSourceBuilder();
      searchSourceBuilder.query(QueryBuilders.matchQuery(DOCUMENT_CEDAR_ID, resourceId.getId()));
      searchRequest.source(searchSourceBuilder);

      // Execute the search request
      SearchResponse searchResponse = client.search(searchRequest, RequestOptions.DEFAULT);

      // Process the search hits
      for (SearchHit hit : searchResponse.getHits().getHits()) {
        if (hit != null) {
          return hit.getSourceAsMap();
        }
      }
    } catch (IOException e) {
      throw new CedarDependencyUnavailableException("OpenSearch is unavailable", e);
    }
    return null;
  }

  public List<String> findAllValuesForField(String fieldName) throws CedarProcessingException {
    return searchWorker.findAllValuesForField(fieldName);
  }

  public List<String> findAllCedarIdsForGroup(CedarGroupId groupId) throws CedarProcessingException {

    BoolQueryBuilder mainQuery = QueryBuilders.boolQuery();
    BoolQueryBuilder permissionQuery = QueryBuilders.boolQuery();

    permissionQuery.should(QueryBuilders.termsQuery(GROUPS, List.of(
        CedarNodeMaterializedPermissions.getKey(groupId.getId(), ResourceRole.VIEWER),
        CedarNodeMaterializedPermissions.getKey(groupId.getId(), ResourceRole.EDITOR),
        CedarNodeMaterializedPermissions.getKey(groupId.getId(), ResourceRole.MANAGER))));
    mainQuery.must(permissionQuery);

    return searchWorker.findAllValuesForField("cid", mainQuery);
  }

  public FolderServerNodeListResponse search(CedarRequestContext rctx, @Nullable String query, @Nullable String id, List<String> resourceTypes,
                                             ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus, @Nullable String categoryId,
                                             List<String> sortList, int limit, int offset, String absoluteUrl, ModifiedDateRange modified,
                                             SearchSharingFilter sharing) throws CedarProcessingException {
    return search(rctx, query, id, resourceTypes, version, publicationStatus, categoryId,
        sortList, limit, offset, absoluteUrl, modified, sharing, Optional.empty());
  }

  public FolderServerNodeListResponse search(CedarRequestContext rctx, @Nullable String query, @Nullable String id, List<String> resourceTypes,
                                             ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus, @Nullable String categoryId,
                                             List<String> sortList, int limit, int offset, String absoluteUrl, ModifiedDateRange modified,
                                             SearchSharingFilter sharing,
                                             Optional<BooleanAnswerFilter> answer) throws CedarProcessingException {
    return search(rctx, query, id, resourceTypes, version, publicationStatus, categoryId, sortList, limit, offset,
        absoluteUrl, modified, sharing, answer, List.of(), List.of());
  }

  /**
   * As above, keeping only the value constraints and fields whose recorded datatype is one of {@code datatypes}. An empty list
   * keeps every result. {@code ownedElsewhere} identifies what the user owns inside folders they cannot open, which
   * a search of what is shared with them finds although they own it.
   */
  public FolderServerNodeListResponse search(CedarRequestContext rctx, @Nullable String query, @Nullable String id, List<String> resourceTypes,
                                             ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus, @Nullable String categoryId,
                                             List<String> sortList, int limit, int offset, String absoluteUrl, ModifiedDateRange modified,
                                             SearchSharingFilter sharing,
                                             Optional<BooleanAnswerFilter> answer, List<String> datatypes, List<String> ownedElsewhere) throws CedarProcessingException {
    return search(rctx, query, id, resourceTypes, version, publicationStatus, categoryId, sortList, limit, offset,
        absoluteUrl, modified, sharing, answer, datatypes, ownedElsewhere, Optional.empty());
  }

  /** As above, optionally restricting results by their indexed {@code possibleValues.valueCount}. */
  public FolderServerNodeListResponse search(CedarRequestContext rctx, @Nullable String query, @Nullable String id, List<String> resourceTypes,
                                             ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus, @Nullable String categoryId,
                                             List<String> sortList, int limit, int offset, String absoluteUrl, ModifiedDateRange modified,
                                             SearchSharingFilter sharing,
                                             Optional<BooleanAnswerFilter> answer, List<String> datatypes, List<String> ownedElsewhere,
                                             Optional<ValueCountFilter> valueCount) throws CedarProcessingException {
    return search(rctx, query, id, resourceTypes, version, publicationStatus, sortList, limit, offset, absoluteUrl,
        SearchFilters.fromLegacy(categoryId, modified, sharing, answer, datatypes, ownedElsewhere, valueCount));
  }

  /** Executes a shallow search with all filter criteria encapsulated in {@link SearchFilters}. */
  public FolderServerNodeListResponse search(CedarRequestContext rctx, @Nullable String query, @Nullable String id,
                                             List<String> resourceTypes, ResourceVersionFilter version,
                                             ResourcePublicationStatusFilter publicationStatus, List<String> sortList,
                                             int limit, int offset, String absoluteUrl, SearchFilters filters)
      throws CedarProcessingException {
    return search(rctx, query, id, resourceTypes, version, publicationStatus, sortList, limit, offset, absoluteUrl,
        filters, true);
  }

  /**
   * Executes a shallow search with all filter criteria encapsulated in {@link SearchFilters}.
   *
   * @param computeIndexedPermissions when {@code false}, skips the OpenSearch role-key probe and preliminary
   *                                  indexed permission calculation (for REST callers that always run live
   *                                  graph authorization afterwards)
   */
  public FolderServerNodeListResponse search(CedarRequestContext rctx, @Nullable String query, @Nullable String id,
                                             List<String> resourceTypes, ResourceVersionFilter version,
                                             ResourcePublicationStatusFilter publicationStatus, List<String> sortList,
                                             int limit, int offset, String absoluteUrl, SearchFilters filters,
                                             boolean computeIndexedPermissions)
      throws CedarProcessingException {
    try {
      SearchResponseResult searchResult = permissionEnabledSearchWorker.search(rctx, query, resourceTypes, version,
          publicationStatus, sortList, limit, offset, filters, computeIndexedPermissions);
      return assembleResponse(rctx, searchResult, query, id, resourceTypes, version, publicationStatus, sortList,
          limit, offset, absoluteUrl, filters, computeIndexedPermissions);
    } catch (CedarProcessingException e) {
      throw e;
    } catch (Exception e) {
      throw new CedarProcessingException(e);
    }
  }

  public FolderServerNodeListResponse searchDeep(CedarRequestContext rctx, @Nullable String query, @Nullable String id, List<String> resourceTypes,
                                                 ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus,
                                                 @Nullable String categoryId, List<String> sortList, int limit, int offset, String absoluteUrl, ModifiedDateRange modified,
                                                 SearchSharingFilter sharing) throws CedarProcessingException {
    return searchDeep(rctx, query, id, resourceTypes, version, publicationStatus, categoryId,
        sortList, limit, offset, absoluteUrl, modified, sharing, Optional.empty());
  }

  public FolderServerNodeListResponse searchDeep(CedarRequestContext rctx, @Nullable String query, @Nullable String id, List<String> resourceTypes,
                                                 ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus,
                                                 @Nullable String categoryId, List<String> sortList, int limit, int offset, String absoluteUrl, ModifiedDateRange modified,
                                                 SearchSharingFilter sharing,
                                                 Optional<BooleanAnswerFilter> answer) throws CedarProcessingException {
    return searchDeep(rctx, query, id, resourceTypes, version, publicationStatus, categoryId, sortList, limit, offset,
        absoluteUrl, modified, sharing, answer, List.of(), List.of());
  }

  /**
   * As above, keeping only the value constraints whose recorded datatype is one of {@code datatypes}, and with
   * {@code ownedElsewhere} among what is shared with the user.
   */
  public FolderServerNodeListResponse searchDeep(CedarRequestContext rctx, @Nullable String query, @Nullable String id, List<String> resourceTypes,
                                                 ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus,
                                                 @Nullable String categoryId, List<String> sortList, int limit, int offset, String absoluteUrl, ModifiedDateRange modified,
                                                 SearchSharingFilter sharing,
                                                 Optional<BooleanAnswerFilter> answer, List<String> datatypes, List<String> ownedElsewhere) throws CedarProcessingException {
    return searchDeep(rctx, query, id, resourceTypes, version, publicationStatus, categoryId, sortList, limit, offset,
        absoluteUrl, modified, sharing, answer, datatypes, ownedElsewhere, Optional.empty());
  }

  /** As above, optionally restricting results by their indexed {@code possibleValues.valueCount}. */
  public FolderServerNodeListResponse searchDeep(CedarRequestContext rctx, @Nullable String query, @Nullable String id, List<String> resourceTypes,
                                                 ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus,
                                                 @Nullable String categoryId, List<String> sortList, int limit, int offset, String absoluteUrl, ModifiedDateRange modified,
                                                 SearchSharingFilter sharing,
                                                 Optional<BooleanAnswerFilter> answer, List<String> datatypes, List<String> ownedElsewhere,
                                                 Optional<ValueCountFilter> valueCount) throws CedarProcessingException {
    return searchDeep(rctx, query, id, resourceTypes, version, publicationStatus, sortList, limit, offset, absoluteUrl,
        SearchFilters.fromLegacy(categoryId, modified, sharing, answer, datatypes, ownedElsewhere, valueCount));
  }

  /** Executes an offset deep search with all filter criteria encapsulated in {@link SearchFilters}. */
  public FolderServerNodeListResponse searchDeep(CedarRequestContext rctx, @Nullable String query, @Nullable String id,
                                                 List<String> resourceTypes, ResourceVersionFilter version,
                                                 ResourcePublicationStatusFilter publicationStatus, List<String> sortList,
                                                 int limit, int offset, String absoluteUrl, SearchFilters filters)
      throws CedarProcessingException {
    return searchDeep(rctx, query, id, resourceTypes, version, publicationStatus, sortList, limit, offset, absoluteUrl,
        filters, true);
  }

  /**
   * Executes an offset deep search with all filter criteria encapsulated in {@link SearchFilters}.
   *
   * @param computeIndexedPermissions when {@code false}, skips the OpenSearch role-key probe and preliminary
   *                                  indexed permission calculation
   */
  public FolderServerNodeListResponse searchDeep(CedarRequestContext rctx, @Nullable String query, @Nullable String id,
                                                 List<String> resourceTypes, ResourceVersionFilter version,
                                                 ResourcePublicationStatusFilter publicationStatus, List<String> sortList,
                                                 int limit, int offset, String absoluteUrl, SearchFilters filters,
                                                 boolean computeIndexedPermissions)
      throws CedarProcessingException {
    try {
      SearchResponseResult searchResult = permissionEnabledSearchWorker.searchDeep(rctx, query, resourceTypes, version,
          publicationStatus, sortList, limit, offset, filters, computeIndexedPermissions);
      return assembleResponse(rctx, searchResult, query, id, resourceTypes, version, publicationStatus, sortList,
          limit, offset, absoluteUrl, filters, computeIndexedPermissions);
    } catch (CedarProcessingException e) {
      throw e;
    } catch (Exception e) {
      throw new CedarProcessingException(e);
    }
  }

  /**
   * One page of a walk the caller drives with a continuation rather than an offset. The total is
   * counted when the walk starts and carried from page to page after that, so every page of one walk
   * reports the same one.
   */
  public DeepSearchPageResponse searchDeepPage(CedarRequestContext rctx, @Nullable String query, @Nullable String id, List<String> resourceTypes,
                                               ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus,
                                               @Nullable String categoryId, List<String> sortList, int limit, long rowsSeen,
                                               long knownTotalCount, @Nullable String pointInTimeId, Object @Nullable [] searchAfter,
                                               String absoluteUrl, ModifiedDateRange modified, SearchSharingFilter sharing) throws CedarException {
    return searchDeepPage(rctx, query, id, resourceTypes, version, publicationStatus, categoryId,
        sortList, limit, rowsSeen, knownTotalCount, pointInTimeId, searchAfter, absoluteUrl, modified, sharing, Optional.empty());
  }

  public DeepSearchPageResponse searchDeepPage(CedarRequestContext rctx, @Nullable String query, @Nullable String id, List<String> resourceTypes,
                                               ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus,
                                               @Nullable String categoryId, List<String> sortList, int limit, long rowsSeen,
                                               long knownTotalCount, @Nullable String pointInTimeId, Object @Nullable [] searchAfter,
                                               String absoluteUrl, ModifiedDateRange modified, SearchSharingFilter sharing,
                                               Optional<BooleanAnswerFilter> answer) throws CedarException {
    return searchDeepPage(rctx, query, id, resourceTypes, version, publicationStatus, categoryId, sortList, limit,
        rowsSeen, knownTotalCount, pointInTimeId, searchAfter, absoluteUrl, modified, sharing, answer, List.of(), List.of());
  }

  /**
   * As above, keeping only the value constraints whose recorded datatype is one of {@code datatypes}, and with
   * {@code ownedElsewhere} among what is shared with the user.
   */
  public DeepSearchPageResponse searchDeepPage(CedarRequestContext rctx, @Nullable String query, @Nullable String id, List<String> resourceTypes,
                                               ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus,
                                               @Nullable String categoryId, List<String> sortList, int limit, long rowsSeen,
                                               long knownTotalCount, @Nullable String pointInTimeId, Object @Nullable [] searchAfter,
                                               String absoluteUrl, ModifiedDateRange modified, SearchSharingFilter sharing,
                                               Optional<BooleanAnswerFilter> answer, List<String> datatypes, List<String> ownedElsewhere) throws CedarException {
    return searchDeepPage(rctx, query, id, resourceTypes, version, publicationStatus, categoryId, sortList, limit,
        rowsSeen, knownTotalCount, pointInTimeId, searchAfter, absoluteUrl, modified, sharing, answer, datatypes,
        ownedElsewhere, Optional.empty());
  }

  /** As above, optionally restricting results by their indexed {@code possibleValues.valueCount}. */
  public DeepSearchPageResponse searchDeepPage(CedarRequestContext rctx, @Nullable String query, @Nullable String id, List<String> resourceTypes,
                                               ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus,
                                               @Nullable String categoryId, List<String> sortList, int limit, long rowsSeen,
                                               long knownTotalCount, @Nullable String pointInTimeId, Object @Nullable [] searchAfter,
                                               String absoluteUrl, ModifiedDateRange modified, SearchSharingFilter sharing,
                                               Optional<BooleanAnswerFilter> answer, List<String> datatypes, List<String> ownedElsewhere,
                                               Optional<ValueCountFilter> valueCount) throws CedarException {
    return searchDeepPage(rctx, query, id, resourceTypes, version, publicationStatus, sortList, limit, rowsSeen,
        knownTotalCount, pointInTimeId, searchAfter, absoluteUrl,
        SearchFilters.fromLegacy(categoryId, modified, sharing, answer, datatypes, ownedElsewhere, valueCount));
  }

  /** Executes one page of a continuation walk with all filter criteria encapsulated in {@link SearchFilters}. */
  public DeepSearchPageResponse searchDeepPage(CedarRequestContext rctx, @Nullable String query, @Nullable String id,
                                               List<String> resourceTypes, ResourceVersionFilter version,
                                               ResourcePublicationStatusFilter publicationStatus, List<String> sortList,
                                               int limit, long rowsSeen, long knownTotalCount,
                                               @Nullable String pointInTimeId, Object @Nullable [] searchAfter,
                                               String absoluteUrl, SearchFilters filters) throws CedarException {
    return searchDeepPage(rctx, query, id, resourceTypes, version, publicationStatus, sortList, limit, rowsSeen,
        knownTotalCount, pointInTimeId, searchAfter, absoluteUrl, filters, true);
  }

  /**
   * Executes one page of a continuation walk with all filter criteria encapsulated in {@link SearchFilters}.
   *
   * @param computeIndexedPermissions when {@code false}, skips the OpenSearch role-key probe and preliminary
   *                                  indexed permission calculation
   */
  public DeepSearchPageResponse searchDeepPage(CedarRequestContext rctx, @Nullable String query, @Nullable String id,
                                               List<String> resourceTypes, ResourceVersionFilter version,
                                               ResourcePublicationStatusFilter publicationStatus, List<String> sortList,
                                               int limit, long rowsSeen, long knownTotalCount,
                                               @Nullable String pointInTimeId, Object @Nullable [] searchAfter,
                                               String absoluteUrl, SearchFilters filters,
                                               boolean computeIndexedPermissions) throws CedarException {
    try {
      DeepSearchPage page = permissionEnabledSearchWorker.searchDeepPage(rctx, query, resourceTypes, version,
          publicationStatus, sortList, limit, pointInTimeId, searchAfter, filters, computeIndexedPermissions);
      SearchResponseResult result = page.result();
      if (pointInTimeId != null) {
        result.setTotalCount(knownTotalCount);
      }
      int offsetOfPage = (int) Math.min(rowsSeen, Integer.MAX_VALUE);
      FolderServerNodeListResponse response = assembleResponse(rctx, result, query, id, resourceTypes, version,
          publicationStatus, sortList, limit, offsetOfPage, absoluteUrl, filters, computeIndexedPermissions);
      response.setCurrentOffset(rowsSeen);
      return new DeepSearchPageResponse(response, page.pointInTimeId(), page.sortValues());
    } catch (CedarException e) {
      // A continuation that has expired, or one that was refused, is the caller's answer. Wrapping it
      // would turn a 400 that says what to do into a 500 that says nothing.
      throw e;
    } catch (Exception e) {
      throw new CedarProcessingException(e);
    }
  }

  /**
   * What the searching user may do with one result, read from its indexed document the way a folder
   * listing reads it from the graph. A result without it offers no action at all, so every
   * action-gated menu entry in a search view was disabled.
   */
  private CurrentUserResourcePermissions currentUserPermissions(IndexedDocumentDocument document, CedarUser user) {
    CurrentUserResourcePermissions permissions = new CurrentUserResourcePermissions();
    (document.getInfo().getType() == CedarResourceType.FOLDER
        ? CurrentUserPermissionUpdaterForSearchFolder.get(document, user, cedarConfig)
        : CurrentUserPermissionUpdaterForSearchResource.get(document, user, cedarConfig)).update(permissions);
    return permissions;
  }

  private FolderServerNodeListResponse assembleResponse(CedarRequestContext rctx, SearchResponseResult searchResult, @Nullable String query, @Nullable String id,
                                                        List<String> resourceTypes, ResourceVersionFilter version,
                                                        ResourcePublicationStatusFilter publicationStatus, List<String> sortList,
                                                        int limit, int offset, String absoluteUrl, SearchFilters filters,
                                                        boolean computeIndexedPermissions) {
    try (var phase = SearchPhaseEvent.start("assemble", searchResult.getHits().size())) {
      List<FolderServerResourceExtract> resources = new ArrayList<>();

      // Get the object from the result
      for (SearchHit hit : searchResult.getHits()) {
        String hitJson = hit.getSourceAsString();
        try {
          IndexedDocumentDocument indexedDocument = JsonMapper.TOLERANT_MAPPER.readValue(
              hitJson, IndexedDocumentDocument.class);
          if (computeIndexedPermissions) {
            // The hit carries no users list. It reports which of the searching user's role keys the list
            // holds, and those keys are all that the permission rules read from it.
            indexedDocument.setUsers(ElasticsearchPermissionEnabledContentSearchingWorker.roleKeys(hit));
          }

          FolderServerNodeInfo info = indexedDocument.getInfo();
          FolderServerResourceExtract folderServerNodeExtract = FolderServerResourceExtract.fromNodeInfo(info);
          if (folderServerNodeExtract instanceof FolderServerSchemaArtifactExtract schemaExtract) {
            Integer count = extractValueCount(hit);
            if (count != null) {
              schemaExtract.setValueCount(count);
            }
            List<String> matched = extractMatchedValues(hit);
            if (!matched.isEmpty()) {
              schemaExtract.setMatchedValues(matched);
            }
            PossibleValues possibleValues = indexedDocument.getPossibleValues();
            List<String> termSources = extractTermSources(possibleValues);
            if (!termSources.isEmpty()) {
              schemaExtract.setTermSources(termSources);
            }
            if (schemaExtract instanceof FolderServerValueConstraintExtract constraint && possibleValues != null
                && !possibleValues.ruleKinds().isEmpty()) {
              constraint.setRuleKinds(PossibleValues.RULE_KINDS.stream()
                  .filter(possibleValues.ruleKinds()::contains).sorted().toList());
            }
            Boolean answersExpanded = possibleValues == null ? null : possibleValues.answersExpanded();
            if (answersExpanded != null) {
              schemaExtract.setAnswersExpanded(answersExpanded);
            }
          }
          TrustedByUtil.decorateWithTrustedBy(folderServerNodeExtract, info.getParentFolderId(), trustedFoldersConfig.getFoldersMap());
          if (computeIndexedPermissions && rctx.getCedarUser() != null) {
            folderServerNodeExtract.setCurrentUserPermissions(currentUserPermissions(indexedDocument, rctx.getCedarUser()));
          }
          resources.add(folderServerNodeExtract);
        } catch (IOException e) {
          log.error("Error while deserializing the search result document", e);
        }
      }

      FolderServerNodeListResponse response = new FolderServerNodeListResponse();

      long total = searchResult.getTotalCount();

      response.setTotalCount(total);
      response.setCurrentOffset(offset);
      response.setPaging(LinkHeaderUtil.getPagingLinkHeaders(absoluteUrl, total, limit, offset));
      response.setResources(resources);

      List<CedarResourceType> resourceTypeList = new ArrayList<>();
      if (resourceTypes != null) {
        for (String rt : resourceTypes) {
          resourceTypeList.add(CedarResourceType.forValue(rt));
        }
      }

      String singleCategoryId = filters.singleCategoryId();
      NodeListRequest req = new NodeListRequest();
      req.setResourceTypes(resourceTypeList);
      req.setVersion(version);
      req.setPublicationStatus(publicationStatus);
      req.setCategoryId(singleCategoryId);
      req.setIsBasedOn(filters.isBasedOn());
      req.setModified(filters.modified());
      req.setCreated(filters.created());
      // Populate categoryName and categoryPath only when exactly one category is queried.
      // Derive categoryName from the tail of the path so a single Neo4j read answers both.
      if (singleCategoryId != null) {
        CedarCategoryId cid = CedarCategoryId.build(singleCategoryId);
        CategoryServiceSession categorySession = CedarDataServices.getInstance().getCategoryServiceSession(rctx);
        List<FolderServerCategoryExtract> categoryPath = categorySession.getCategoryPath(cid);
        if (categoryPath != null && !categoryPath.isEmpty()) {
          response.setCategoryName(categoryPath.getLast().getName());
          response.setCategoryPath(categoryPath);
        }
      }
      req.setLimit(limit);
      req.setOffset(offset);
      req.setSort(sortList);
      req.setQ(query);
      req.setId(id);
      response.setRequest(req);

      return response;
    }
  }

  private static final List<String> MATCHED_VALUE_HIGHLIGHT_FIELDS = List.of(
      VALUE_LABELS, VALUE_LABELS_KEYWORD, VALUE_CODES, VALUE_SYNONYMS, VALUE_SYNONYMS_KEYWORD,
      VALUE_CONCEPTS, VALUE_CONCEPTS_NORMALIZED);

  private static @Nullable Integer extractValueCount(SearchHit hit) {
    DocumentField countField = hit.field(VALUE_COUNT);
    if (countField == null || countField.getValues().isEmpty()) {
      return null;
    }
    Object value = countField.getValue();
    return value instanceof Number n ? n.intValue() : null;
  }

  private static List<String> extractTermSources(@Nullable PossibleValues possibleValues) {
    if (possibleValues == null || possibleValues.termSources().isEmpty()) {
      return List.of();
    }
    List<String> sources = new ArrayList<>();
    for (String source : possibleValues.termSources()) {
      if (source != null && !source.isBlank()) {
        sources.add(source);
      }
    }
    sources.sort(String::compareTo);
    return List.copyOf(sources);
  }

  private static List<String> extractMatchedValues(SearchHit hit) {
    Map<String, HighlightField> highlights = hit.getHighlightFields();
    if (highlights == null || highlights.isEmpty()) {
      return List.of();
    }
    List<String> matched = new ArrayList<>();
    LinkedHashSet<String> seenLower = new LinkedHashSet<>();
    for (String fieldName : MATCHED_VALUE_HIGHLIGHT_FIELDS) {
      HighlightField field = highlights.get(fieldName);
      if (field == null || field.fragments() == null) {
        continue;
      }
      for (Text fragment : field.fragments()) {
        String value = fragment == null ? "" : fragment.string().trim();
        if (!value.isEmpty() && seenLower.add(value.toLowerCase(java.util.Locale.ROOT))) {
          matched.add(value);
          if (matched.size() >= ElasticsearchPermissionEnabledContentSearchingWorker.MAX_MATCHED_VALUES) {
            return List.copyOf(matched);
          }
        }
      }
    }
    return List.copyOf(matched);
  }

  public long searchAccessibleResourceCountByUser(List<String> resourceTypes, ResourceRole role, CedarUser user) throws CedarProcessingException {
    try {
      return permissionEnabledSearchWorker.searchAccessibleResourceCountByUser(resourceTypes, role, user);
    } catch (CedarDependencyUnavailableException e) {
      throw e;
    } catch (Exception e) {
      throw new CedarProcessingException(e);
    }
  }

  /**
   * The vocabularies recorded on what the user can read, narrowed by {@code text}; see
   * {@link ElasticsearchPermissionEnabledContentSearchingWorker#findTermSources}.
   */
  public TermSourceList findTermSources(CedarUser user, String text, Pattern accepted, int limit)
      throws CedarProcessingException {
    return permissionEnabledSearchWorker.findTermSources(user, text, accepted, limit);
  }

  public long getTotalCount(CedarResourceType resourceType) throws CedarProcessingException {
    try {
      // Create the search request
      SearchRequest searchRequest = new SearchRequest(config.getIndexes().getSearchIndex().getName());
      SearchSourceBuilder searchSourceBuilder = new SearchSourceBuilder();
      searchSourceBuilder.query(QueryBuilders.matchQuery(RESOURCE_TYPE, resourceType.getValue()));
      searchSourceBuilder.size(0); // We only need the count, no hits
      searchSourceBuilder.trackTotalHits(true); // Ensure total hits are tracked
      searchRequest.source(searchSourceBuilder);

      // Execute the search request
      SearchResponse searchResponse = client.search(searchRequest, RequestOptions.DEFAULT);

      // Process the search hits
      SearchHits hits = searchResponse.getHits();
      return hits.getTotalHits().value;
    } catch (IOException e) {
      throw new CedarDependencyUnavailableException("OpenSearch is unavailable", e);
    }
  }

  public long getTotalArtifactCount() throws CedarProcessingException {
    try {
      // Create the search request
      SearchRequest searchRequest = new SearchRequest(config.getIndexes().getSearchIndex().getName());
      SearchSourceBuilder searchSourceBuilder = new SearchSourceBuilder();
      searchSourceBuilder.query(QueryBuilders.matchAllQuery());
      searchSourceBuilder.size(0); // We only need the count, no hits
      searchSourceBuilder.trackTotalHits(true); // Ensure total hits are tracked
      searchRequest.source(searchSourceBuilder);

      // Execute the search request
      SearchResponse searchResponse = client.search(searchRequest, RequestOptions.DEFAULT);

      // Process the search hits
      SearchHits hits = searchResponse.getHits();
      return hits.getTotalHits().value;
    } catch (IOException e) {
      throw new CedarDependencyUnavailableException("OpenSearch is unavailable", e);
    }
  }

}
