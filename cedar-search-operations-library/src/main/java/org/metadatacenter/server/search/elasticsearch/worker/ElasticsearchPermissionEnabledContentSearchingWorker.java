package org.metadatacenter.server.search.elasticsearch.worker;

import org.metadatacenter.server.search.util.SearchPhaseEvent;


import org.metadatacenter.model.request.ModifiedDateRange;
import org.metadatacenter.model.request.SearchSharingFilter;
import org.apache.lucene.queryparser.classic.QueryParser;
import org.apache.lucene.queryparser.flexible.core.QueryNodeException;
import org.apache.lucene.queryparser.flexible.standard.parser.StandardSyntaxParser;
import org.apache.lucene.queryparser.flexible.core.nodes.*;
import org.apache.lucene.queryparser.flexible.core.util.UnescapedCharSequence;
import org.apache.lucene.search.join.ScoreMode;
import org.metadatacenter.config.OpensearchConfig;
import org.metadatacenter.error.CedarErrorReasonKey;
import org.metadatacenter.exception.CedarDependencyUnavailableException;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedPermissions;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.security.model.auth.NodeSharePermission;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;
import org.metadatacenter.util.http.NameLength;
import org.opensearch.OpenSearchException;
import org.opensearch.OpenSearchStatusException;
import org.opensearch.action.search.CreatePitRequest;
import org.opensearch.action.search.DeletePitRequest;
import org.opensearch.action.search.SearchRequest;
import org.opensearch.action.search.SearchResponse;
import org.opensearch.client.RequestOptions;
import org.opensearch.client.RestHighLevelClient;
import org.opensearch.common.lucene.search.function.CombineFunction;
import org.opensearch.common.unit.TimeValue;
import org.opensearch.index.query.BoolQueryBuilder;
import org.opensearch.index.query.DisMaxQueryBuilder;
import org.opensearch.index.query.Operator;
import org.opensearch.index.query.QueryBuilder;
import org.opensearch.index.query.QueryBuilders;
import org.opensearch.index.query.QueryStringQueryBuilder;
import org.opensearch.index.query.functionscore.ScoreFunctionBuilders;
import org.opensearch.search.SearchHit;
import org.opensearch.search.SearchHits;
import org.opensearch.search.aggregations.AggregationBuilders;
import org.opensearch.search.aggregations.BucketOrder;
import org.opensearch.search.aggregations.bucket.terms.IncludeExclude;
import org.opensearch.search.aggregations.bucket.terms.Terms;
import org.opensearch.search.aggregations.metrics.TopHits;
import org.opensearch.search.builder.PointInTimeBuilder;
import org.opensearch.search.builder.SearchSourceBuilder;
import org.opensearch.search.fetch.subphase.highlight.HighlightBuilder;
import org.opensearch.search.sort.FieldSortBuilder;
import org.opensearch.search.sort.SortBuilders;
import org.opensearch.search.sort.ScriptSortBuilder;
import org.opensearch.script.Script;
import org.opensearch.search.sort.SortOrder;
import org.opensearch.core.rest.RestStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.metadatacenter.constant.ElasticsearchConstants.*;
import org.jspecify.annotations.Nullable;

public class ElasticsearchPermissionEnabledContentSearchingWorker {

  private static final Logger log = LoggerFactory.getLogger(ElasticsearchPermissionEnabledContentSearchingWorker.class);
  /** The sort that lists folders before artifacts and leaves the order within each to the sort after it. */
  private static final String FOLDERS_FIRST = "foldersFirst";

  private final RestHighLevelClient client;
  private final String indexName;
  private final int deepPageSize;
  private final TimeValue pointInTimeKeepAlive;
  private final OpenWalkLedger openWalks;

  /**
   * How many walks this process keeps a point in time open for. OpenSearch's own limit,
   * {@code search.max_open_pit_context}, is 300 by default and covers every context in the cluster,
   * including the one each offset deep search holds for the length of its request. Two hundred
   * leaves those room.
   */
  static final int OPEN_WALK_CAPACITY = 200;

  /** One ledger for the process, since every worker opens contexts against the same cluster. */
  private static volatile @Nullable OpenWalkLedger sharedOpenWalks;

  /**
   * The fields a search result is assembled from. A document's users and groups name every principal
   * that may read it. A document shared with a large group lists thousands of keys and can weigh more
   * than a megabyte, while a result reads only the searching user's own keys, which each hit reports by
   * name instead ({@link #roleKeyProbe}). Without users and groups, a page of results weighs about as
   * much as what it shows.
   */
  static final String[] RESULT_FIELDS = {"info", COMPUTED_EVERYBODY_PERMISSION, TERM_SOURCES, RULE_KINDS,
      ANSWERS_EXPANDED};

  /** The indexed datatype of a value constraint. */
  static final String INFO_DATATYPE = "info.datatype";

  /** The prefix of the name under which the role key probe asks about each of the searching user's keys. */
  public static final String ROLE_KEY_QUERY = "role-key:";

  /** Maximum number of matched answer snippets highlighted per hit on {@code [pv]} queries. */
  public static final int MAX_MATCHED_VALUES = 3;

  /**
   * How many distinct vocabularies {@link #findTermSources} reads before it narrows them, the most widely used first.
   * OpenSearch refuses an aggregation of more than 65,535 buckets.
   */
  static final int MAX_TERM_SOURCES_READ = 10_000;

  /** What a page brings back for each hit it matches. */
  enum Fetch {
    /** The fields a result is assembled from, and which of the searching user's role keys the hit holds. */
    RESULTS,
    /**
     * The fields a result is assembled from, without the named role-key probe. Used by callers (such as
     * REST search endpoints) that always perform live graph authorization and replace per-hit permissions.
     */
    RESULTS_WITHOUT_ROLE_PROBE,
    /** Nothing but the hit's sort values, which is all a skipped page is read for. */
    POSITIONS
  }

  public ElasticsearchPermissionEnabledContentSearchingWorker(OpensearchConfig config, RestHighLevelClient client) {
    this(config, client, sharedOpenWalks(config));
  }

  ElasticsearchPermissionEnabledContentSearchingWorker(OpensearchConfig config, RestHighLevelClient client,
                                                       OpenWalkLedger openWalks) {
    this.openWalks = openWalks;
    this.client = client;
    this.indexName = config.getIndexes().getSearchIndex().getName();
    // The deep walk skips a whole result window per round trip. Each skipped page re-runs the query
    // over the entire result set and carries no documents back, so the widest page the index will
    // serve is also the cheapest way to cross a large offset.
    this.deepPageSize = Math.max(1, config.getMaxResultWindow());
    this.pointInTimeKeepAlive = TimeValue.timeValueMillis(config.getSearchContextKeepAlive());
  }

  private static OpenWalkLedger sharedOpenWalks(OpensearchConfig config) {
    OpenWalkLedger ledger = sharedOpenWalks;
    if (ledger == null) {
      synchronized (ElasticsearchPermissionEnabledContentSearchingWorker.class) {
        ledger = sharedOpenWalks;
        if (ledger == null) {
          ledger = new OpenWalkLedger(OPEN_WALK_CAPACITY, Duration.ofMillis(config.getSearchContextKeepAlive()),
              Instant::now);
          sharedOpenWalks = ledger;
        }
      }
    }
    return ledger;
  }

  public SearchResponseResult search(CedarRequestContext rctx, @Nullable String query, List<String> resourceTypes, ResourceVersionFilter version,
                                     ResourcePublicationStatusFilter publicationStatus, @Nullable String categoryId, List<String> sortList, int limit,
                                     int offset, ModifiedDateRange modified, SearchSharingFilter sharing) throws CedarProcessingException {
    return search(rctx, query, resourceTypes, version, publicationStatus, categoryId, sortList,
        limit, offset, modified, sharing, Optional.empty());
  }

  public SearchResponseResult search(CedarRequestContext rctx, @Nullable String query, List<String> resourceTypes, ResourceVersionFilter version,
                                     ResourcePublicationStatusFilter publicationStatus, @Nullable String categoryId, List<String> sortList, int limit,
                                     int offset, ModifiedDateRange modified, SearchSharingFilter sharing,
                                     Optional<BooleanAnswerFilter> answer) throws CedarProcessingException {
    return search(rctx, query, resourceTypes, version, publicationStatus, categoryId, sortList, limit, offset, modified,
        sharing, answer, List.of(), List.of());
  }

  /**
   * As above, keeping only the value constraints whose recorded datatype is one of {@code datatypes}. An empty list
   * keeps every result. {@code ownedElsewhere} identifies what the user owns inside folders they cannot open, which
   * a search of what is shared with them finds although they own it.
   */
  public SearchResponseResult search(CedarRequestContext rctx, @Nullable String query, List<String> resourceTypes, ResourceVersionFilter version,
                                     ResourcePublicationStatusFilter publicationStatus, @Nullable String categoryId, List<String> sortList, int limit,
                                     int offset, ModifiedDateRange modified, SearchSharingFilter sharing,
                                     Optional<BooleanAnswerFilter> answer, List<String> datatypes, List<String> ownedElsewhere) throws CedarProcessingException {
    return search(rctx, query, resourceTypes, version, publicationStatus, categoryId, sortList, limit, offset, modified,
        sharing, answer, datatypes, ownedElsewhere, Optional.empty());
  }

  /** As above, optionally restricting results by their indexed {@code possibleValues.valueCount}. */
  public SearchResponseResult search(CedarRequestContext rctx, @Nullable String query, List<String> resourceTypes, ResourceVersionFilter version,
                                     ResourcePublicationStatusFilter publicationStatus, @Nullable String categoryId, List<String> sortList, int limit,
                                     int offset, ModifiedDateRange modified, SearchSharingFilter sharing,
                                     Optional<BooleanAnswerFilter> answer, List<String> datatypes, List<String> ownedElsewhere,
                                     Optional<ValueCountFilter> valueCount) throws CedarProcessingException {
    return search(rctx, query, resourceTypes, version, publicationStatus, sortList, limit, offset,
        SearchFilters.fromLegacy(categoryId, modified, sharing, answer, datatypes, ownedElsewhere, valueCount));
  }

  /** Executes a shallow OpenSearch query with all filter criteria encapsulated in {@link SearchFilters}. */
  public SearchResponseResult search(CedarRequestContext rctx, @Nullable String query, List<String> resourceTypes,
                                     ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus,
                                     List<String> sortList, int limit, int offset, SearchFilters filters)
      throws CedarProcessingException {
    return search(rctx, query, resourceTypes, version, publicationStatus, sortList, limit, offset, filters, true);
  }

  /**
   * Executes a shallow OpenSearch query with all filter criteria encapsulated in {@link SearchFilters}.
   *
   * @param includeRoleProbe when {@code false}, omits the per-hit named role-key probe while retaining the
   *                         mandatory OpenSearch permission eligibility filter
   */
  public SearchResponseResult search(CedarRequestContext rctx, @Nullable String query, List<String> resourceTypes,
                                     ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus,
                                     List<String> sortList, int limit, int offset, SearchFilters filters,
                                     boolean includeRoleProbe)
      throws CedarProcessingException {

    try {
      Fetch fetch = includeRoleProbe ? Fetch.RESULTS : Fetch.RESULTS_WITHOUT_ROLE_PROBE;
      SearchSourceBuilder searchSourceBuilder = getSearchSourceBuilder(rctx, query, resourceTypes, version,
          publicationStatus, sortList, filters, fetch);
      SearchRequest searchRequest = new SearchRequest(indexName).source(searchSourceBuilder);

      // Set pagination parameters
      searchSourceBuilder.from(offset);
      searchSourceBuilder.size(limit);
      searchSourceBuilder.trackTotalHits(true);

      // Execute request
      SearchResponse response;
      try (var phase = SearchPhaseEvent.start("opensearch", limit)) {
        response = client.search(searchRequest, RequestOptions.DEFAULT);
      }

      SearchResponseResult result = new SearchResponseResult();
      result.setTotalCount(response.getHits().getTotalHits().value);

      for (SearchHit hit : response.getHits().getHits()) {
        result.add(hit);
      }

      return result;
    } catch (IOException e) {
      throw new CedarDependencyUnavailableException("OpenSearch is unavailable", e);
    } catch (OpenSearchStatusException e) {
      if (refusesTheQuery(e)) {
        throw invalidQuery("The search query is too complex or malformed", e);
      }
      throw e;
    }
  }

  // Deep paging. The offset is walked with search_after over a point in time rather than asked for in
  // one oversized request: a page then costs the page, not everything in front of it, and the rows
  // skipped on the way are read as sort values with no document body. The scroll API cannot serve this
  // call at all. A scroll batch is capped by index.max_result_window exactly as from+size is, so asking
  // for offset+limit rows failed for every offset past 10,000 that this endpoint exists to reach.
  public SearchResponseResult searchDeep(CedarRequestContext rctx, @Nullable String query, List<String> resourceTypes, ResourceVersionFilter version,
                                         ResourcePublicationStatusFilter publicationStatus, @Nullable String categoryId, List<String> sortList, int limit,
                                         int offset, ModifiedDateRange modified, SearchSharingFilter sharing) throws CedarProcessingException {
    return searchDeep(rctx, query, resourceTypes, version, publicationStatus, categoryId, sortList,
        limit, offset, modified, sharing, Optional.empty());
  }

  public SearchResponseResult searchDeep(CedarRequestContext rctx, @Nullable String query, List<String> resourceTypes, ResourceVersionFilter version,
                                         ResourcePublicationStatusFilter publicationStatus, @Nullable String categoryId, List<String> sortList, int limit,
                                         int offset, ModifiedDateRange modified, SearchSharingFilter sharing,
                                         Optional<BooleanAnswerFilter> answer) throws CedarProcessingException {
    return searchDeep(rctx, query, resourceTypes, version, publicationStatus, categoryId, sortList, limit, offset,
        modified, sharing, answer, List.of(), List.of());
  }

  /**
   * As above, keeping only the value constraints whose recorded datatype is one of {@code datatypes}, and with
   * {@code ownedElsewhere} among what is shared with the user.
   */
  public SearchResponseResult searchDeep(CedarRequestContext rctx, @Nullable String query, List<String> resourceTypes, ResourceVersionFilter version,
                                         ResourcePublicationStatusFilter publicationStatus, @Nullable String categoryId, List<String> sortList, int limit,
                                         int offset, ModifiedDateRange modified, SearchSharingFilter sharing,
                                         Optional<BooleanAnswerFilter> answer, List<String> datatypes, List<String> ownedElsewhere) throws CedarProcessingException {
    return searchDeep(rctx, query, resourceTypes, version, publicationStatus, categoryId, sortList, limit, offset,
        modified, sharing, answer, datatypes, ownedElsewhere, Optional.empty());
  }

  /** As above, optionally restricting results by their indexed {@code possibleValues.valueCount}. */
  public SearchResponseResult searchDeep(CedarRequestContext rctx, @Nullable String query, List<String> resourceTypes, ResourceVersionFilter version,
                                         ResourcePublicationStatusFilter publicationStatus, @Nullable String categoryId, List<String> sortList, int limit,
                                         int offset, ModifiedDateRange modified, SearchSharingFilter sharing,
                                         Optional<BooleanAnswerFilter> answer, List<String> datatypes, List<String> ownedElsewhere,
                                         Optional<ValueCountFilter> valueCount) throws CedarProcessingException {
    return searchDeep(rctx, query, resourceTypes, version, publicationStatus, sortList, limit, offset,
        SearchFilters.fromLegacy(categoryId, modified, sharing, answer, datatypes, ownedElsewhere, valueCount));
  }

  /** Executes an offset deep search with all filter criteria encapsulated in {@link SearchFilters}. */
  public SearchResponseResult searchDeep(CedarRequestContext rctx, @Nullable String query, List<String> resourceTypes,
                                         ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus,
                                         List<String> sortList, int limit, int offset, SearchFilters filters)
      throws CedarProcessingException {
    return searchDeep(rctx, query, resourceTypes, version, publicationStatus, sortList, limit, offset, filters, true);
  }

  /**
   * Executes an offset deep search with all filter criteria encapsulated in {@link SearchFilters}.
   *
   * @param includeRoleProbe when {@code false}, omits the per-hit named role-key probe while retaining the
   *                         mandatory OpenSearch permission eligibility filter
   */
  public SearchResponseResult searchDeep(CedarRequestContext rctx, @Nullable String query, List<String> resourceTypes,
                                         ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus,
                                         List<String> sortList, int limit, int offset, SearchFilters filters,
                                         boolean includeRoleProbe)
      throws CedarProcessingException {
    String pointInTimeId = null;
    try {
      pointInTimeId = openPointInTime();

      SearchSourceBuilder searchSourceBuilder = getDeepSearchSourceBuilder(rctx, query, resourceTypes, version,
          publicationStatus, sortList, pointInTimeId, filters, Fetch.POSITIONS);
      searchSourceBuilder.trackTotalHits(true);

      // A point in time carries the indices it was opened on, and OpenSearch rejects a request naming both.
      SearchRequest searchRequest = new SearchRequest().source(searchSourceBuilder);

      SearchResponseResult result = new SearchResponseResult();
      long totalCount = -1;
      Object[] searchAfter = null;

      long skipped = 0;
      while (skipped < offset) {
        int pageSize = (int) Math.min(deepPageSize, offset - skipped);
        SearchHits hits = executePage(searchRequest, searchSourceBuilder, pageSize, searchAfter);
        if (totalCount < 0) {
          totalCount = hits.getTotalHits().value;
        }
        SearchHit[] page = hits.getHits();
        if (page.length < pageSize) {
          // The result set ended before the offset was reached, so the requested page holds nothing.
          result.setTotalCount(totalCount);
          return result;
        }
        searchAfter = page[page.length - 1].getSortValues();
        skipped += page.length;
        // The first page reported the total; counting it again on every skipped page is work for an
        // answer already held.
        searchSourceBuilder.trackTotalHits(false);
      }

      // The requested page is the one page that brings results back, so it alone is asked for them.
      Fetch resultsFetch = includeRoleProbe ? Fetch.RESULTS : Fetch.RESULTS_WITHOUT_ROLE_PROBE;
      SearchSourceBuilder resultsSource = getDeepSearchSourceBuilder(rctx, query, resourceTypes, version,
          publicationStatus, sortList, pointInTimeId, filters, resultsFetch);
      resultsSource.trackTotalHits(totalCount < 0);
      SearchHits hits = executePage(new SearchRequest().source(resultsSource), resultsSource, limit, searchAfter);
      if (totalCount < 0) {
        totalCount = hits.getTotalHits().value;
      }
      result.setTotalCount(totalCount);
      for (SearchHit hit : hits.getHits()) {
        result.add(hit);
      }
      return result;
    } catch (IOException e) {
      throw new CedarDependencyUnavailableException("OpenSearch is unavailable", e);
    } catch (OpenSearchStatusException e) {
      if (refusesTheQuery(e)) {
        throw invalidQuery("The search query is too complex or malformed", e);
      }
      throw e;
    } finally {
      closePointInTime(pointInTimeId);
    }
  }

  /**
   * One page of a walk the caller is driving. The point in time is opened here when the walk starts,
   * carried by the caller from page to page, and released as soon as a page comes back short, because
   * a short page is the last one. Nothing is skipped: the page resumes where the previous one stopped,
   * so a page costs the same wherever in the result set it falls.
   */
  public DeepSearchPage searchDeepPage(CedarRequestContext rctx, @Nullable String query, List<String> resourceTypes,
                                       ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus,
                                       @Nullable String categoryId, List<String> sortList, int limit, @Nullable String pointInTimeId,
                                       Object @Nullable [] searchAfter, ModifiedDateRange modified, SearchSharingFilter sharing) throws CedarException {
    return searchDeepPage(rctx, query, resourceTypes, version, publicationStatus, categoryId, sortList,
        limit, pointInTimeId, searchAfter, modified, sharing, Optional.empty());
  }

  public DeepSearchPage searchDeepPage(CedarRequestContext rctx, @Nullable String query, List<String> resourceTypes,
                                       ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus,
                                       @Nullable String categoryId, List<String> sortList, int limit, @Nullable String pointInTimeId,
                                       Object @Nullable [] searchAfter, ModifiedDateRange modified, SearchSharingFilter sharing,
                                       Optional<BooleanAnswerFilter> answer) throws CedarException {
    return searchDeepPage(rctx, query, resourceTypes, version, publicationStatus, categoryId, sortList, limit,
        pointInTimeId, searchAfter, modified, sharing, answer, List.of(), List.of());
  }

  /**
   * As above, keeping only the value constraints whose recorded datatype is one of {@code datatypes}, and with
   * {@code ownedElsewhere} among what is shared with the user.
   */
  public DeepSearchPage searchDeepPage(CedarRequestContext rctx, @Nullable String query, List<String> resourceTypes,
                                       ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus,
                                       @Nullable String categoryId, List<String> sortList, int limit, @Nullable String pointInTimeId,
                                       Object @Nullable [] searchAfter, ModifiedDateRange modified, SearchSharingFilter sharing,
                                       Optional<BooleanAnswerFilter> answer, List<String> datatypes, List<String> ownedElsewhere) throws CedarException {
    return searchDeepPage(rctx, query, resourceTypes, version, publicationStatus, categoryId, sortList, limit,
        pointInTimeId, searchAfter, modified, sharing, answer, datatypes, ownedElsewhere, Optional.empty());
  }

  /** As above, optionally restricting results by their indexed {@code possibleValues.valueCount}. */
  public DeepSearchPage searchDeepPage(CedarRequestContext rctx, @Nullable String query, List<String> resourceTypes,
                                       ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus,
                                       @Nullable String categoryId, List<String> sortList, int limit, @Nullable String pointInTimeId,
                                       Object @Nullable [] searchAfter, ModifiedDateRange modified, SearchSharingFilter sharing,
                                       Optional<BooleanAnswerFilter> answer, List<String> datatypes, List<String> ownedElsewhere,
                                       Optional<ValueCountFilter> valueCount) throws CedarException {
    return searchDeepPage(rctx, query, resourceTypes, version, publicationStatus, sortList, limit, pointInTimeId,
        searchAfter, SearchFilters.fromLegacy(categoryId, modified, sharing, answer, datatypes, ownedElsewhere, valueCount));
  }

  /** Executes one page of a continuation walk with all filter criteria encapsulated in {@link SearchFilters}. */
  public DeepSearchPage searchDeepPage(CedarRequestContext rctx, @Nullable String query, List<String> resourceTypes,
                                       ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus,
                                       List<String> sortList, int limit, @Nullable String pointInTimeId,
                                       Object @Nullable [] searchAfter, SearchFilters filters) throws CedarException {
    return searchDeepPage(rctx, query, resourceTypes, version, publicationStatus, sortList, limit, pointInTimeId,
        searchAfter, filters, true);
  }

  /**
   * Executes one page of a continuation walk with all filter criteria encapsulated in {@link SearchFilters}.
   *
   * @param includeRoleProbe when {@code false}, omits the per-hit named role-key probe while retaining the
   *                         mandatory OpenSearch permission eligibility filter
   */
  public DeepSearchPage searchDeepPage(CedarRequestContext rctx, @Nullable String query, List<String> resourceTypes,
                                       ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus,
                                       List<String> sortList, int limit, @Nullable String pointInTimeId,
                                       Object @Nullable [] searchAfter, SearchFilters filters,
                                       boolean includeRoleProbe) throws CedarException {
    boolean walkStarts = pointInTimeId == null;
    String walkPointInTimeId = pointInTimeId;
    if (walkPointInTimeId == null) {
      try {
        walkPointInTimeId = openPointInTime();
      } catch (IOException e) {
        throw new CedarDependencyUnavailableException("OpenSearch is unavailable", e);
      }
    }
    // Recorded before the page is read, so a walk in the middle of a page is the newest in the ledger
    // and never the one closed to make room.
    OpenWalkLedger.ToClose toClose = openWalks.use(walkPointInTimeId);
    toClose.expired().forEach(this::closePointInTime);
    for (String abandoned : toClose.abandoned()) {
      log.info("Closing the point in time of the search walk that has gone longest without a page, to stay"
          + " within " + OPEN_WALK_CAPACITY + " open walks. Its next page will ask the client to start again.");
      closePointInTime(abandoned);
    }
    try {
      Fetch resultsFetch = includeRoleProbe ? Fetch.RESULTS : Fetch.RESULTS_WITHOUT_ROLE_PROBE;
      SearchSourceBuilder searchSourceBuilder = getDeepSearchSourceBuilder(rctx, query, resourceTypes, version,
          publicationStatus, sortList, walkPointInTimeId, filters, resultsFetch);
      // Only the first page counts the result set. Every page after it is handed the total the walk
      // began with, which is also what makes the pages agree with each other.
      searchSourceBuilder.trackTotalHits(walkStarts);
      SearchRequest searchRequest = new SearchRequest().source(searchSourceBuilder);

      SearchHits hits = executePage(searchRequest, searchSourceBuilder, limit, searchAfter);
      SearchResponseResult result = new SearchResponseResult();
      if (walkStarts) {
        result.setTotalCount(hits.getTotalHits().value);
      }
      SearchHit[] page = hits.getHits();
      for (SearchHit hit : page) {
        result.add(hit);
      }

      boolean lastPage = page.length < limit;
      if (lastPage) {
        closeWalk(walkPointInTimeId);
        return new DeepSearchPage(result, null, null);
      }
      return new DeepSearchPage(result, walkPointInTimeId, java.util.Arrays.asList(page[page.length - 1].getSortValues()));
    } catch (IOException e) {
      closeWalk(walkPointInTimeId);
      throw new CedarDependencyUnavailableException("OpenSearch is unavailable", e);
    } catch (OpenSearchStatusException e) {
      if (e.status() == RestStatus.NOT_FOUND) {
        openWalks.release(walkPointInTimeId);
        // The snapshot the walk was reading has been released, by its keep alive or by a restart.
        // There is nothing to resume: the caller has to start the walk again.
        throw new CedarProcessingException("The continuation has expired. Start the walk again!")
            .errorReasonKey(CedarErrorReasonKey.CONTINUATION_EXPIRED)
            .badRequest();
      }
      closeWalk(walkPointInTimeId);
      if (!walkStarts && e.status() == RestStatus.BAD_REQUEST) {
        // A continuation is not signed, so it can name a snapshot or a position the cluster cannot read.
        // That refusal is the caller's to act on, as an expired one is.
        throw new CedarProcessingException("The continuation cannot be resumed. Start the walk again!", e)
            .badRequest();
      }
      if (refusesTheQuery(e)) {
        throw invalidQuery("The search query is too complex or malformed", e);
      }
      throw e;
    }
  }

  /**
   * The search both deep calls run: the caller's query, ordered totally, inside a point in time.
   */
  private SearchSourceBuilder getDeepSearchSourceBuilder(CedarRequestContext rctx, @Nullable String query,
                                                         List<String> resourceTypes, ResourceVersionFilter version,
                                                         ResourcePublicationStatusFilter publicationStatus,
                                                         List<String> sortList, @Nullable String pointInTimeId,
                                                         SearchFilters filters, Fetch fetch) throws CedarProcessingException {
    SearchSourceBuilder searchSourceBuilder = getSearchSourceBuilder(rctx, query, resourceTypes, version,
        publicationStatus, sortList, filters, fetch);
    searchSourceBuilder.pointInTimeBuilder(new PointInTimeBuilder(pointInTimeId).setKeepAlive(pointInTimeKeepAlive));
    return searchSourceBuilder;
  }

  private String openPointInTime() throws IOException {
    // A partial point in time would silently exclude an unavailable shard from every page below it.
    CreatePitRequest request = new CreatePitRequest(pointInTimeKeepAlive, false, indexName);
    return client.createPit(request, RequestOptions.DEFAULT).getId();
  }

  private void closeWalk(String pointInTimeId) {
    openWalks.release(pointInTimeId);
    closePointInTime(pointInTimeId);
  }

  private void closePointInTime(@Nullable String pointInTimeId) {
    if (pointInTimeId == null) {
      return;
    }
    try {
      client.deletePit(new DeletePitRequest(pointInTimeId), RequestOptions.DEFAULT);
    } catch (OpenSearchStatusException e) {
      // A context OpenSearch has already released is the outcome a close asks for.
      if (e.status() != RestStatus.NOT_FOUND) {
        log.warn("Unable to delete the OpenSearch point in time context", e);
      }
    } catch (IOException | OpenSearchException e) {
      // The context expires on its own, and a failure here must not replace the outcome of the search.
      log.warn("Unable to delete the OpenSearch point in time context", e);
    }
  }

  private SearchHits executePage(SearchRequest searchRequest, SearchSourceBuilder searchSourceBuilder, int size,
                                 Object @Nullable [] searchAfter) throws IOException {
    searchSourceBuilder.size(size);
    if (searchAfter != null) {
      searchSourceBuilder.searchAfter(searchAfter);
    }
    try (var phase = SearchPhaseEvent.start("opensearch", size)) {
      return client.search(searchRequest, RequestOptions.DEFAULT).getHits();
    }
  }

  private SearchSourceBuilder getSearchSourceBuilder(CedarRequestContext rctx, @Nullable String query,
                                                     List<String> resourceTypes,
                                                     ResourceVersionFilter version,
                                                     ResourcePublicationStatusFilter publicationStatus,
                                                     List<String> sortList, SearchFilters filters,
                                                     Fetch fetch) throws CedarProcessingException {

    SearchSourceBuilder searchSourceBuilder = new SearchSourceBuilder();

    BoolQueryBuilder mainQuery = QueryBuilders.boolQuery();

    Set<SearchQueryField> qFields = filters.qFields();
    // A lone '*' with no q_fields acts as an unconditional wildcard view, matching the omitted-q listing.
    String activeQuery = (query == null || query.isEmpty() || (query.trim().equals("*") && qFields.isEmpty()))
        ? null : query;
    // Folders first only groups the results, so a search that names nothing else still ranks each group.
    boolean ranked = activeQuery != null && !activeQuery.isBlank()
        && (sortList == null || sortList.stream().allMatch(ElasticsearchPermissionEnabledContentSearchingWorker::groupsFolders));
    boolean hasAnswerQuery = false;
    if (activeQuery != null) {
      String rawQuery = activeQuery;
      String processed = preprocessQuery(activeQuery);

      // Compile the syntax tree before Lucene analysis discards quote and escape provenance.
      // The index's analyzers, rather than a whitespace analyzer here, tokenize literal phrases.
      QueryNode parsed;
      try {
        parsed = new StandardSyntaxParser().parse(processed, "");
      } catch (QueryNodeException e) {
        throw invalidQuery("Error processing query: check quotes, parentheses and operators", e);
      }
      hasAnswerQuery = containsAnswerQuery(parsed);
      boolean rankName = qFields.isEmpty() || qFields.contains(SearchQueryField.NAME);
      boolean rankIdentifier = qFields.contains(SearchQueryField.IDENTIFIER);
      if (ranked) {
        if (!hasAnswerQuery) {
          if (rankName) rankByName(mainQuery, rawQuery);
          if (rankIdentifier) rankByIdentifier(mainQuery, rawQuery);
        } else {
          List<String> nonAnswerTerms = new ArrayList<>();
          collectNonAnswerText(parsed, nonAnswerTerms);
          if (!nonAnswerTerms.isEmpty()) {
            String nonAnswer = String.join(" ", nonAnswerTerms);
            if (rankName) rankByName(mainQuery, nonAnswer);
            if (rankIdentifier) rankByIdentifier(mainQuery, nonAnswer);
          }
          // Prefer short lists of permitted terms over catch-all lists, and standalone value constraints over bound field copies.
          mainQuery.should(QueryBuilders.functionScoreQuery(
              QueryBuilders.existsQuery(VALUE_COUNT),
              ScoreFunctionBuilders.exponentialDecayFunction(VALUE_COUNT, 1, 20, 0, 0.5).setWeight(3.0f))
              .boostMode(CombineFunction.REPLACE));
          mainQuery.should(QueryBuilders.constantScoreQuery(
              QueryBuilders.termQuery(RESOURCE_TYPE, "value-constraint")).boost(4.0f));
        }
      }
      mainQuery.must(rewriteQuery(parsed, qFields));
    }

    // Template-instance selector and optional typed Boolean predicates (1..10 ANDed together).
    List<BooleanAnswerFilter> booleanAnswers = filters.booleanAnswers();
    if (!booleanAnswers.isEmpty()) {
      String template = filters.isBasedOn() != null ? filters.isBasedOn() : booleanAnswers.get(0).template();
      mainQuery.filter(QueryBuilders.termQuery(RESOURCE_TYPE, "instance"));
      mainQuery.filter(QueryBuilders.termQuery(INFO_IS_BASED_ON, template));
      mainQuery.filter(QueryBuilders.termQuery("booleanTemplate", template));
      for (BooleanAnswerFilter answerFilter : booleanAnswers) {
        answerFilter.applyNested(mainQuery);
      }
    } else if (filters.isBasedOn() != null) {
      mainQuery.filter(QueryBuilders.termQuery(RESOURCE_TYPE, "instance"));
      mainQuery.filter(QueryBuilders.termQuery(INFO_IS_BASED_ON, filters.isBasedOn()));
    }

    CedarUser user = rctx.getCedarUser();
    if (user == null) {
      throw new IllegalStateException("A search requires a user");
    }
    String userId = user.getId();
    SearchSharingFilter sharing = filters.sharing();
    List<String> ownedElsewhere = filters.ownedElsewhere();
    // Constrain before counting, sorting and paging, never by filtering a returned page. Plain sharing-root
    // browse views (directSharingOnly) match only directly shared roots (and direct owned-elsewhere items,
    // excluding user home folders) so shared folders are not flattened. Searches and filtered queries expand
    // across descendants accessible through a shared folder. What the user owns is left out, except inside a
    // folder they cannot open. The index records no role for what a user may read only because everybody may,
    // so a recorded role is enough to tell the two sharings apart.
    if (sharing == SearchSharingFilter.SHARED_WITH_EVERYBODY) {
      if (filters.directSharingOnly()) {
        mainQuery.filter(QueryBuilders.termsQuery(INFO_EVERYBODY_PERMISSION,
            NodeSharePermission.READ.getValue(), NodeSharePermission.WRITE.getValue()));
        mainQuery.filter(QueryBuilders.boolQuery().mustNot(QueryBuilders.termQuery(INFO_IS_USER_HOME, true)));
      } else {
        mainQuery.filter(QueryBuilders.termsQuery(COMPUTED_EVERYBODY_PERMISSION,
            NodeSharePermission.READ.getValue(), NodeSharePermission.WRITE.getValue()));
      }
    } else if (sharing == SearchSharingFilter.SHARED_WITH_ME) {
      QueryBuilder owned = QueryBuilders.termQuery(INFO_OWNED_BY, userId);
      if (filters.directSharingOnly()) {
        QueryBuilder directShare = QueryBuilders.boolQuery()
            .filter(QueryBuilders.termsQuery(DIRECT_USERS, accessibleRoleKeys(userId, ResourceRole.VIEWER)))
            .mustNot(owned);
        mainQuery.filter(ownedElsewhere.isEmpty()
            ? directShare
            : QueryBuilders.boolQuery().minimumShouldMatch(1)
                .should(directShare)
                .should(QueryBuilders.boolQuery()
                    .filter(owned)
                    .filter(QueryBuilders.termsQuery(DOCUMENT_CEDAR_ID, ownedElsewhere))));
        mainQuery.filter(QueryBuilders.boolQuery().mustNot(QueryBuilders.termQuery(INFO_IS_USER_HOME, true)));
      } else {
        mainQuery.filter(QueryBuilders.termsQuery(USERS, accessibleRoleKeys(userId, ResourceRole.VIEWER)));
        mainQuery.filter(ownedElsewhere.isEmpty()
            ? QueryBuilders.boolQuery().mustNot(owned)
            : QueryBuilders.boolQuery().minimumShouldMatch(1)
                .should(QueryBuilders.boolQuery().mustNot(owned))
                .should(QueryBuilders.termsQuery(DOCUMENT_CEDAR_ID, ownedElsewhere)));
      }
    } else if (sharing == SearchSharingFilter.OWNED_BY_ME) {
      mainQuery.filter(QueryBuilders.termQuery(INFO_OWNED_BY, userId));
    }
    filterToReadable(mainQuery, user);

    // Filter by resource type
    if (resourceTypes != null && !resourceTypes.isEmpty()) {
      QueryBuilder resourceTypesQuery = QueryBuilders.termsQuery(RESOURCE_TYPE, resourceTypes);
      mainQuery.filter(resourceTypesQuery);
    }

    // Filter by people (owner / creator)
    if (!filters.ownedBy().isEmpty()) {
      mainQuery.filter(QueryBuilders.termsQuery(INFO_OWNED_BY, filters.ownedBy()));
    }
    if (!filters.createdBy().isEmpty()) {
      mainQuery.filter(QueryBuilders.termsQuery(INFO_PAV_CREATED_BY, filters.createdBy()));
    }

    // Filter by value-constraint datatype. Only a value constraint records one, so the filter keeps value
    // constraints alone, and a document indexed before the datatype was recorded matches no datatype.
    if (!filters.datatypes().isEmpty()) {
      mainQuery.filter(QueryBuilders.termsQuery(INFO_DATATYPE, filters.datatypes()));
    }

    // Filter by exact or bounded indexed value count.
    if (filters.valueCount() != null) {
      filters.valueCount().apply(mainQuery);
    }

    // Filter by terminology source, source system, and rule kind.
    if (!filters.termSources().isEmpty()) {
      mainQuery.filter(QueryBuilders.termsQuery(TERM_SOURCES, filters.termSources()));
    }
    if (!filters.sourceSystems().isEmpty()) {
      mainQuery.filter(QueryBuilders.termsQuery(SOURCE_SYSTEMS, filters.sourceSystems()));
    }
    if (!filters.ruleKinds().isEmpty()) {
      mainQuery.filter(QueryBuilders.termsQuery(RULE_KINDS, filters.ruleKinds()));
    }

    // Filter version (latest / latest-by-status) and semantic version range.
    if (version != null && version != ResourceVersionFilter.ALL) {
      BoolQueryBuilder versionQuery = QueryBuilders.boolQuery().minimumShouldMatch(1);
      BoolQueryBuilder inner1Query = QueryBuilders.boolQuery();
      BoolQueryBuilder inner2Query = QueryBuilders.boolQuery();
      if (version == ResourceVersionFilter.LATEST) {
        QueryBuilder versionEqualsQuery = QueryBuilders.termsQuery(INFO_IS_LATEST_VERSION, true);
        inner1Query.filter(versionEqualsQuery);
        QueryBuilder versionExistsQuery = QueryBuilders.existsQuery(INFO_IS_LATEST_VERSION);
        inner2Query.mustNot(versionExistsQuery);
      } else if (version == ResourceVersionFilter.LATEST_BY_STATUS) {
        QueryBuilder versionEquals1Query = QueryBuilders.termsQuery(INFO_IS_LATEST_PUBLISHED_VERSION, true);
        QueryBuilder versionEquals2Query = QueryBuilders.termsQuery(INFO_IS_LATEST_DRAFT_VERSION, true);
        inner1Query.minimumShouldMatch(1);
        inner1Query.should(versionEquals1Query);
        inner1Query.should(versionEquals2Query);
        QueryBuilder versionExists1Query = QueryBuilders.existsQuery(INFO_IS_LATEST_PUBLISHED_VERSION);
        QueryBuilder versionExists2Query = QueryBuilders.existsQuery(INFO_IS_LATEST_DRAFT_VERSION);
        inner2Query.mustNot(versionExists1Query);
        inner2Query.mustNot(versionExists2Query);
      }
      versionQuery.should(inner1Query);
      versionQuery.should(inner2Query);
      mainQuery.filter(versionQuery);
    }
    filters.versionRange().apply(mainQuery);

    // Filter publicationStatus strictly: non-versioned resources (folders, instances) carry no bibo:status
    // and are excluded when bibo:published or bibo:draft is requested.
    if (publicationStatus != null && publicationStatus != ResourcePublicationStatusFilter.ALL) {
      mainQuery.filter(QueryBuilders.termQuery(INFO_BIBO_STATUS, publicationStatus.getValue()));
    }

    // Filter by category ids (OR for 'any', AND for 'all').
    if (!filters.categoryIds().isEmpty()) {
      if (filters.categoryMatch() == CategoryMatch.ALL && filters.categoryIds().size() > 1) {
        for (String cid : filters.categoryIds()) {
          mainQuery.filter(QueryBuilders.termQuery(CATEGORIES, cid));
        }
      } else {
        mainQuery.filter(QueryBuilders.termsQuery(CATEGORIES, filters.categoryIds()));
      }
    }

    // Filter by modified date range
    ModifiedDateRange modified = filters.modified();
    if (!modified.isUnbounded()) {
      var range = QueryBuilders.rangeQuery(INFO_PAV_LAST_UPDATED_ON);
      if (modified.after() != null) range.gte(modified.after());
      if (modified.before() != null) range.lt(modified.before());
      mainQuery.filter(range);
    }

    // Filter by created date range
    ModifiedDateRange created = filters.created();
    if (!created.isUnbounded()) {
      var range = QueryBuilders.rangeQuery(INFO_PAV_CREATED_ON);
      if (created.after() != null) range.gte(created.after());
      if (created.before() != null) range.lt(created.before());
      mainQuery.filter(range);
    }

    // Filter by ancestor folder subtree (naturally intersected with caller permissions).
    if (filters.folderId() != null) {
      mainQuery.filter(QueryBuilders.termQuery(ANCESTOR_FOLDER_IDS, filters.folderId()));
    }

    // Filter by effective OpenView openness (direct or inherited through an open ancestor folder).
    if (filters.isOpen() != null) {
      mainQuery.filter(QueryBuilders.termQuery(IS_OPEN_EFFECTIVE, filters.isOpen()));
    }

    if (fetch == Fetch.RESULTS || fetch == Fetch.RESULTS_WITHOUT_ROLE_PROBE) {
      if (fetch == Fetch.RESULTS) {
        mainQuery.filter(roleKeyProbe(userId));
      }
      searchSourceBuilder.fetchSource(RESULT_FIELDS, null);
      searchSourceBuilder.docValueField(VALUE_COUNT);
      if (hasAnswerQuery) {
        searchSourceBuilder.highlighter(answerHighlighter());
      }
    } else {
      searchSourceBuilder.fetchSource(false);
    }
    searchSourceBuilder.query(mainQuery);

    // Sort by field
    if (sortList != null && !sortList.isEmpty()) {
      for (String s : sortList) {
        SortOrder sortOrder = SortOrder.ASC;
        if (s.startsWith(ES_SORT_DESC_PREFIX)) {
          sortOrder = SortOrder.DESC;
          s = s.substring(1);
        }
        switch (s) {
          case FOLDERS_FIRST -> searchSourceBuilder.sort(SortBuilders.scriptSort(
              new Script("doc['" + RESOURCE_TYPE + "'].size() != 0 && doc['" + RESOURCE_TYPE
                  + "'].value == 'folder' ? 0 : 1"), ScriptSortBuilder.ScriptSortType.NUMBER).order(sortOrder));
          case SORT_BY_NAME -> searchSourceBuilder.sort(byName(sortOrder)).sort(INFO_SCHEMA_NAME, sortOrder);
          case SORT_LAST_UPDATED_ON_FIELD -> searchSourceBuilder.sort(INFO_PAV_LAST_UPDATED_ON, sortOrder);
          case SORT_CREATED_ON_FIELD -> searchSourceBuilder.sort(INFO_PAV_CREATED_ON, sortOrder);
          case SORT_VERSION_FIELD -> searchSourceBuilder.sort(
              SortBuilders.fieldSort(VERSION_KEY).order(sortOrder).unmappedType("keyword").missing("_last"));
        }
      }
    }
    // Use the same total ordering for ordinary pages and search_after. Equal names or
    // timestamps must not move between pages or change order when switching endpoints.
    if (ranked || searchSourceBuilder.sorts() == null || searchSourceBuilder.sorts().isEmpty()) {
      searchSourceBuilder.sort(SortBuilders.scoreSort());
      if (ranked) searchSourceBuilder.sort(byName(SortOrder.ASC));
    }
    searchSourceBuilder.sort(SortBuilders.fieldSort(DOCUMENT_CEDAR_ID).order(SortOrder.ASC));
    return searchSourceBuilder;
  }

  private static boolean groupsFolders(String sort) {
    return FOLDERS_FIRST.equals(sort.startsWith(ES_SORT_DESC_PREFIX) ? sort.substring(1) : sort);
  }

  /**
   * Orders by the whole name, without case or accents. An index built before the field existed gives every document the
   * same empty value, so the next sort key decides.
   */
  private static FieldSortBuilder byName(SortOrder order) {
    return SortBuilders.fieldSort(INFO_SCHEMA_NAME_SORT).order(order).unmappedType("keyword").missing("");
  }

  /**
   * Ranks an item whose name is what the caller typed first, then the names that begin with it, that contain it as a
   * phrase and that hold all its words. Each word of a query matches with one fixed score, so without these clauses an
   * exact name ties with every other name that shares its words. They add to a match's score and never decide what matches.
   */
  private static void rankByName(BoolQueryBuilder mainQuery, String query) {
    String typed = query.strip();
    if (enclosedByQuotes(typed)) typed = removeEnclosingQuotes(typed).strip();
    // A longer phrase can match the summary. Do not expand it into a Boolean clause per word
    // just to rank a name that cannot be that long.
    if (typed.isEmpty() || typed.length() > NameLength.MAX) return;
    addRank(mainQuery, QueryBuilders.termQuery(INFO_SCHEMA_NAME_SORT, typed), 1000);
    // OpenSearch builds its prefix automaton from at most 1,000 normalized bytes. A non-ASCII
    // code point may take four UTF-8 bytes or fold to as many as four ASCII characters.
    if (typed.codePoints().map(c -> c < 128 ? 1 : 4).sum() <= 1000) {
      addRank(mainQuery, QueryBuilders.prefixQuery(INFO_SCHEMA_NAME_SORT, typed), 200);
    }
    addRank(mainQuery, QueryBuilders.matchPhraseQuery(INFO_SCHEMA_NAME_WORDS, typed), 100);
    addRank(mainQuery, QueryBuilders.matchQuery(INFO_SCHEMA_NAME_WORDS, typed).operator(Operator.AND), 50);
  }

  private static void rankByIdentifier(BoolQueryBuilder mainQuery, String query) {
    String typed = query.strip();
    if (enclosedByQuotes(typed)) typed = removeEnclosingQuotes(typed).strip();
    if (typed.isEmpty() || typed.length() > NameLength.MAX) return;
    addRank(mainQuery, QueryBuilders.termQuery(INFO_SCHEMA_IDENTIFIER, typed), 1000);
  }

  private static void addRank(BoolQueryBuilder mainQuery, QueryBuilder clause, float score) {
    mainQuery.should(QueryBuilders.constantScoreQuery(clause).boost(score));
  }

  /**
   * A filter that every document passes, with each key that can give the searching user a role named
   * inside it. OpenSearch then reports, for every hit, which of the named keys the hit's users hold. The
   * filter changes neither which documents match nor how they score, and a result reads its role from
   * these keys, so the users list itself never has to travel with the result.
   */
  private static QueryBuilder roleKeyProbe(String userId) {
    BoolQueryBuilder probe = QueryBuilders.boolQuery().should(QueryBuilders.matchAllQuery());
    for (String key : accessibleRoleKeys(userId, ResourceRole.VIEWER)) {
      probe.should(QueryBuilders.termQuery(USERS, key).queryName(ROLE_KEY_QUERY + key));
    }
    return probe;
  }

  /** The searching user's role keys that a hit's users hold, as the role key probe reported them. */
  public static List<String> roleKeys(SearchHit hit) {
    String[] matched = hit.getMatchedQueries();
    if (matched == null) {
      return List.of();
    }
    return java.util.Arrays.stream(matched)
        .filter(name -> name.startsWith(ROLE_KEY_QUERY))
        .map(name -> name.substring(ROLE_KEY_QUERY.length()))
        .toList();
  }

  private static boolean enclosedByQuotes(String keyword) {
    return keyword.length() >= 2 && keyword.startsWith("\"") && keyword.endsWith("\"");
  }

  /** OpenSearch reports a query with more clauses than it allows as a failure of its own, not as a bad request. */
  private static boolean refusesTheQuery(OpenSearchStatusException e) {
    return e.status() == RestStatus.BAD_REQUEST || e.getDetailedMessage().contains("too_many_nested_clauses")
        || e.getDetailedMessage().contains("too_many_clauses");
  }

  private CedarProcessingException invalidQuery(String message, @Nullable Exception cause) {
    CedarProcessingException error = new CedarProcessingException(message, cause);
    error.badRequest();
    return error;
  }

  private static final int MAX_QUERY_NESTING_DEPTH = 64;

  /** Preserve the Boolean grammar while compiling each original, unanalysed search atom. */
  private QueryBuilder rewriteQuery(QueryNode node, Set<SearchQueryField> qFields) throws CedarProcessingException {
    return rewriteQuery(node, qFields, 0);
  }

  private QueryBuilder rewriteQuery(QueryNode node, Set<SearchQueryField> qFields, int depth) throws CedarProcessingException {
    if (depth > MAX_QUERY_NESTING_DEPTH) {
      throw invalidQuery("Search query nesting exceeds maximum depth of " + MAX_QUERY_NESTING_DEPTH, null);
    }
    if (node instanceof GroupQueryNode group) return rewriteQuery(group.getChild(), qFields, depth + 1);
    if (node instanceof BooleanQueryNode bool) {
      BoolQueryBuilder result = QueryBuilders.boolQuery();
      for (QueryNode child : bool.getChildren()) {
        if (child instanceof ModifierQueryNode modifier) {
          QueryBuilder clause = rewriteQuery(modifier.getChild(), qFields, depth + 1);
          if (modifier.getModifier() == ModifierQueryNode.Modifier.MOD_NOT) result.mustNot(clause);
          else if (modifier.getModifier() == ModifierQueryNode.Modifier.MOD_REQ || node instanceof AndQueryNode)
            result.must(clause);
          else result.should(clause);
        } else if (node instanceof AndQueryNode) result.must(rewriteQuery(child, qFields, depth + 1));
        else result.should(rewriteQuery(child, qFields, depth + 1));
      }
      return result;
    }
    if (node instanceof ModifierQueryNode modifier) {
      QueryBuilder child = rewriteQuery(modifier.getChild(), qFields, depth + 1);
      return modifier.getModifier() == ModifierQueryNode.Modifier.MOD_NOT
          ? QueryBuilders.boolQuery().mustNot(child) : child;
    }
    if (node.getClass() == FieldQueryNode.class || node instanceof QuotedFieldQueryNode)
      return rewriteTermQuery((FieldQueryNode) node, qFields);
    throw invalidQuery("Unsupported search syntax: " + node.getClass().getSimpleName(), null);
  }

  /** Re-escape literal punctuation, preserving only the wildcards the caller did not escape. */
  private String queryPattern(CharSequence text) {
    StringBuilder pattern = new StringBuilder();
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if ((c == '*' || c == '?') && !UnescapedCharSequence.wasEscaped(text, i)) pattern.append(c);
      else pattern.append(QueryParser.escape(String.valueOf(c)));
    }
    return pattern.toString();
  }

  private static boolean isStar(CharSequence text, int index) {
    return text.charAt(index) == '*' && !UnescapedCharSequence.wasEscaped(text, index);
  }

  private boolean hasWildcard(CharSequence text) {
    for (int i = 0; i < text.length(); i++)
      if ((text.charAt(i) == '*' || text.charAt(i) == '?') && !UnescapedCharSequence.wasEscaped(text, i)) return true;
    return false;
  }

  /** A term with a letter or digit that also holds punctuation, or that is written without spaces between words. */
  private static final Pattern SPLIT_BY_ANALYSIS = Pattern.compile(
      "[\\p{L}\\p{N}][^\\p{L}\\p{N}\\p{M}]|[^\\p{L}\\p{N}\\p{M}][\\p{L}\\p{N}]|[\\p{IsHan}\\p{IsHiragana}]");

  private static final Pattern ENCODED_URL = Pattern.compile("https?%3A%2F%2F\\S*+");

  private static boolean isEncodedUrl(String value) {
    return ENCODED_URL.matcher(value).matches();
  }

  /**
   * Web addresses are encoded to keep their punctuation out of the grammar, while names, descriptions and answers hold
   * them as written. An address the caller typed in an encoded form that cannot be decoded stays as it is.
   */
  private static String decodeUrls(String text) {
    return ENCODED_URL.matcher(text).replaceAll(match -> {
      try {
        return Matcher.quoteReplacement(URLDecoder.decode(match.group(), StandardCharsets.UTF_8));
      } catch (IllegalArgumentException malformed) {
        return Matcher.quoteReplacement(match.group());
      }
    });
  }

  private static QueryBuilder phraseInNameOrSummary(String phrase) {
    return QueryBuilders.boolQuery()
        .should(QueryBuilders.matchPhraseQuery(INFO_SCHEMA_NAME_WORDS, phrase).boost(10))
        .should(QueryBuilders.matchPhraseQuery(SUMMARY_RAW_TEXT, phrase));
  }

  private static QueryBuilder phraseInFields(String phrase, Set<SearchQueryField> qFields) {
    BoolQueryBuilder matches = QueryBuilders.boolQuery();
    if (qFields.contains(SearchQueryField.NAME)) {
      matches.should(QueryBuilders.matchPhraseQuery(INFO_SCHEMA_NAME_WORDS, phrase).boost(10));
    }
    if (qFields.contains(SearchQueryField.DESCRIPTION)) {
      matches.should(QueryBuilders.matchPhraseQuery(INFO_SCHEMA_DESCRIPTION_WORDS, phrase));
    }
    if (qFields.contains(SearchQueryField.IDENTIFIER)) {
      matches.should(QueryBuilders.termQuery(INFO_SCHEMA_IDENTIFIER, phrase).boost(10));
      matches.should(QueryBuilders.matchPhraseQuery(INFO_SCHEMA_IDENTIFIER_WORDS, phrase));
    }
    return matches;
  }

  private QueryBuilder rewriteTermQuery(FieldQueryNode term, Set<SearchQueryField> qFields) throws CedarProcessingException {
    String fieldName = term.getFieldAsString();
    String value = term.getTextAsString();
    boolean quoted = term instanceof QuotedFieldQueryNode;
    if (value.isEmpty()) throw invalidQuery("A search term must not be empty", null);
    if (fieldName == null || fieldName.isEmpty()) {
      String decoded = decodeUrls(value);
      if (quoted || isEncodedUrl(value)) {
        return qFields.isEmpty() ? phraseInNameOrSummary(decoded) : phraseInFields(decoded, qFields);
      }
      String pattern = queryPattern(term.getText());
      boolean wildcard = hasWildcard(term.getText());
      if (!wildcard) pattern = "*" + pattern + "*";
      boolean splitPhrase = !wildcard && SPLIT_BY_ANALYSIS.matcher(value).find()
          && value.indexOf('*') < 0 && value.indexOf('?') < 0;
      if (qFields.isEmpty()) {
        BoolQueryBuilder matches = QueryBuilders.boolQuery()
            .should(QueryBuilders.queryStringQuery(pattern).field(INFO_SCHEMA_NAME_WORDS).boost(10))
            .should(QueryBuilders.queryStringQuery(pattern).field(SUMMARY_RAW_TEXT));
        // Text analysis splits a term such as atlas-1611, a/b or an email address into adjacent words, drops
        // punctuation at either end, and splits Chinese and Japanese text into characters. No pattern that holds
        // the whole term can match those words, so also search for the word sequence. An escaped wildcard is
        // excluded, because the caller asked for that exact character.
        if (splitPhrase) {
          matches.should(QueryBuilders.matchPhraseQuery(INFO_SCHEMA_NAME_WORDS, decoded).boost(10));
          matches.should(QueryBuilders.matchPhraseQuery(SUMMARY_RAW_TEXT, decoded));
        }
        return matches;
      }
      BoolQueryBuilder matches = QueryBuilders.boolQuery();
      if (qFields.contains(SearchQueryField.NAME)) {
        matches.should(QueryBuilders.queryStringQuery(pattern).field(INFO_SCHEMA_NAME_WORDS).boost(10));
        if (splitPhrase) {
          matches.should(QueryBuilders.matchPhraseQuery(INFO_SCHEMA_NAME_WORDS, decoded).boost(10));
        }
      }
      if (qFields.contains(SearchQueryField.DESCRIPTION)) {
        matches.should(QueryBuilders.queryStringQuery(pattern).field(INFO_SCHEMA_DESCRIPTION_WORDS));
        if (splitPhrase) {
          matches.should(QueryBuilders.matchPhraseQuery(INFO_SCHEMA_DESCRIPTION_WORDS, decoded));
        }
      }
      if (qFields.contains(SearchQueryField.IDENTIFIER)) {
        if (!wildcard) {
          matches.should(QueryBuilders.termQuery(INFO_SCHEMA_IDENTIFIER, decoded).boost(10));
        } else {
          matches.should(QueryBuilders.queryStringQuery(pattern).field(INFO_SCHEMA_IDENTIFIER).boost(10));
        }
        matches.should(QueryBuilders.queryStringQuery(pattern).field(INFO_SCHEMA_IDENTIFIER_WORDS));
        if (splitPhrase) {
          matches.should(QueryBuilders.matchPhraseQuery(INFO_SCHEMA_IDENTIFIER_WORDS, decoded));
        }
      }
      return matches;
    }
    if (fieldName.equals(ANSWER_FIELD) || fieldName.equals(WHOLE_ANSWER_FIELD)) {
      return rewriteAnswerQuery(term.getText(), value, quoted, fieldName.equals(WHOLE_ANSWER_FIELD));
    }
    BoolQueryBuilder fields = QueryBuilders.boolQuery();
    if (!fieldName.equals("*") || UnescapedCharSequence.wasEscaped(term.getField(), 0)) {
      String pattern = enclosedByQuotes(fieldName)
          ? "\"" + QueryParser.escape(removeEnclosingQuotes(fieldName)) + "\""
          : queryPattern(term.getField());
      fields.must(QueryBuilders.queryStringQuery(pattern).field(INFO_FIELDS_FIELD_NAME).field(INFO_FIELDS_FIELD_PREFERRED_LABEL));
    }
    if (quoted || !value.equals("*") || UnescapedCharSequence.wasEscaped(term.getText(), 0)) {
      if (isEncodedUrl(value))
        fields.must(QueryBuilders.termQuery(INFO_FIELDS_FIELD_VALUE_URI, value));
      else if (!quoted && hasWildcard(term.getText()))
        fields.must(QueryBuilders.queryStringQuery(queryPattern(term.getText())).field(INFO_FIELDS_FIELD_VALUE));
      else fields.must(QueryBuilders.matchPhraseQuery(INFO_FIELDS_FIELD_VALUE, decodeUrls(value)));
    }
    return QueryBuilders.nestedQuery(INFO_FIELDS, fields, ScoreMode.None);
  }

  private static HighlightBuilder answerHighlighter() {
    HighlightBuilder highlighter = new HighlightBuilder()
        .preTags("")
        .postTags("")
        .numOfFragments(MAX_MATCHED_VALUES)
        .fragmentSize(200)
        .requireFieldMatch(true);
    highlighter.field(VALUE_LABELS);
    highlighter.field(VALUE_LABELS_KEYWORD);
    highlighter.field(VALUE_CODES);
    highlighter.field(VALUE_SYNONYMS);
    highlighter.field(VALUE_SYNONYMS_KEYWORD);
    highlighter.field(VALUE_CONCEPTS);
    highlighter.field(VALUE_CONCEPTS_NORMALIZED);
    return highlighter;
  }

  private static boolean containsAnswerQuery(QueryNode node) {
    if (node instanceof FieldQueryNode field) {
      String name = field.getFieldAsString();
      return ANSWER_FIELD.equals(name) || WHOLE_ANSWER_FIELD.equals(name);
    }
    List<QueryNode> children = node.getChildren();
    if (children != null) {
      for (QueryNode child : children) {
        if (containsAnswerQuery(child)) {
          return true;
        }
      }
    }
    return false;
  }

  private static void collectNonAnswerText(QueryNode node, List<String> terms) {
    if (node instanceof FieldQueryNode field) {
      String name = field.getFieldAsString();
      if (name == null || name.isEmpty()) {
        String text = decodeUrls(field.getTextAsString()).trim();
        if (!text.isEmpty()) {
          terms.add(text);
        }
      }
      return;
    }
    List<QueryNode> children = node.getChildren();
    if (children != null) {
      for (QueryNode child : children) {
        collectNonAnswerText(child, terms);
      }
    }
  }

  /**
   * Match the answers that a value constraint or a field admits: labels, codes/notations/CURIEs, raw IRIs
   * (exact case ranked above case-insensitive fallback, plus backward-compatible encoded IRI lookup), and
   * terminology synonyms at lower rank than preferred labels.
   */
  private QueryBuilder rewriteAnswerQuery(CharSequence text, String value, boolean quoted, boolean whole) {
    if (!whole && !quoted && hasWildcard(text)) {
      QueryStringQueryBuilder pattern = QueryBuilders.queryStringQuery(queryPattern(text))
          .field(VALUE_LABELS, 2.0f)
          .field(VALUE_CODES, 2.0f)
          .field(VALUE_SYNONYMS, 0.5f);
      // The identifiers of one vocabulary share most of their address, so a pattern open at both ends, such as *us*,
      // would match them all. A pattern with one fixed end, such as *C67147, can name an identifier.
      if (!(isStar(text, 0) && isStar(text, text.length() - 1))) {
        pattern.field(VALUE_CONCEPTS, 1.0f);
      }
      return pattern;
    }
    String decoded = decodeUrls(value);
    DisMaxQueryBuilder matches = QueryBuilders.disMaxQuery()
        .add(QueryBuilders.constantScoreQuery(QueryBuilders.termQuery(VALUE_LABELS_KEYWORD, decoded)).boost(5.0f))
        .add(QueryBuilders.constantScoreQuery(QueryBuilders.termQuery(VALUE_CODES, decoded)).boost(5.0f))
        .add(QueryBuilders.constantScoreQuery(QueryBuilders.termQuery(VALUE_CONCEPTS, decoded)).boost(5.0f))
        .add(QueryBuilders.constantScoreQuery(QueryBuilders.termQuery(VALUE_CONCEPTS_NORMALIZED, decoded)).boost(2.5f))
        .add(QueryBuilders.constantScoreQuery(QueryBuilders.termQuery(VALUE_SYNONYMS_KEYWORD, decoded)).boost(1.5f));
    if (!value.equals(decoded)) {
      // Keep matching documents indexed before valueConcepts stopped percent-encoding web addresses.
      matches.add(QueryBuilders.constantScoreQuery(QueryBuilders.termQuery(VALUE_CONCEPTS, value)).boost(5.0f));
    }
    if (!whole) {
      matches.add(QueryBuilders.constantScoreQuery(QueryBuilders.matchPhraseQuery(VALUE_LABELS, decoded)).boost(2.0f));
      matches.add(QueryBuilders.constantScoreQuery(QueryBuilders.matchPhraseQuery(VALUE_SYNONYMS, decoded)).boost(0.5f));
    }
    return matches;
  }

  private String preprocessQuery(String query) throws CedarProcessingException {
    query = encodeUrls(query);
    query = encodeWildcards(query);
    query = escapeQuotedFieldNames(query);
    query = markAnswerSearches(query);
    query = escapeOrdinaryPunctuation(query);
    return query;
  }

  /** What a caller types before an answer, in either case. An equals sign after it asks for the whole answer. */
  private static final String ANSWER_PREFIX = "[pv]";
  /** The fields that carry an answer search through the parser. They are private-use characters, so no field has them. */
  private static final String ANSWER_FIELD = "\uE000";
  private static final String WHOLE_ANSWER_FIELD = "\uE001";

  /**
   * Turn the prefix of an answer search into a field name the parser reads, and escape unquoted colons inside
   * answer tokens and groups so CURIEs and URNs such as {@code [pv]=HP:0000006} or {@code [pv]=urn:cadsr:2563278}
   * parse without error.
   * <p>
   * [pv]female, [pv]"eye and orbit" and [pv](male OR female) match the words of an answer. [pv]=female and
   * [pv]="Eye and Orbit" match a whole answer. Inside quotes or a word the prefix is ordinary text.
   */
  private String markAnswerSearches(String query) throws CedarProcessingException {
    StringBuilder result = new StringBuilder();
    boolean insideQuotes = false;
    boolean termStart = true;
    int answerGroupDepth = 0;
    boolean inSingleAnswerToken = false;
    for (int i = 0; i < query.length(); i++) {
      char c = query.charAt(i);
      if (c == '\\' && i + 1 < query.length()) {
        result.append(c).append(query.charAt(++i));
        termStart = false;
        continue;
      }
      if (termStart && !insideQuotes && answerGroupDepth == 0
          && query.regionMatches(true, i, ANSWER_PREFIX, 0, ANSWER_PREFIX.length())) {
        int answer = i + ANSWER_PREFIX.length();
        boolean whole = query.startsWith("=", answer);
        if (whole) answer++;
        if (answer >= query.length() || Character.isWhitespace(query.charAt(answer)) || query.charAt(answer) == ')') {
          throw invalidQuery("Type an answer directly after " + ANSWER_PREFIX + (whole ? "=" : ""), null);
        }
        result.append(whole ? WHOLE_ANSWER_FIELD : ANSWER_FIELD).append(':');
        i = answer - 1;
        termStart = false;
        char next = query.charAt(answer);
        if (next != '(' && next != '"') {
          inSingleAnswerToken = true;
        }
        continue;
      }
      if (c == '"') {
        insideQuotes = !insideQuotes;
        inSingleAnswerToken = false;
        result.append(c);
        termStart = false;
        continue;
      }
      if (!insideQuotes) {
        if (inSingleAnswerToken && (Character.isWhitespace(c) || c == ')')) {
          inSingleAnswerToken = false;
        }
        if (c == '(' && (answerGroupDepth > 0 || endsWithAnswerFieldColon(result))) {
          answerGroupDepth++;
        } else if (c == ')' && answerGroupDepth > 0) {
          answerGroupDepth--;
        }
        if (c == ':' && (inSingleAnswerToken || answerGroupDepth > 0)) {
          result.append('\\');
        }
      }
      result.append(c);
      termStart = !insideQuotes && (Character.isWhitespace(c) || c == '('
          || termStart && (c == '+' || c == '-' || c == '!'));
    }
    return result.toString();
  }

  private static boolean endsWithAnswerFieldColon(StringBuilder result) {
    int len = result.length();
    if (len < 2 || result.charAt(len - 1) != ':') {
      return false;
    }
    char field = result.charAt(len - 2);
    return field == ANSWER_FIELD.charAt(0) || field == WHOLE_ANSWER_FIELD.charAt(0);
  }

  private String encodeWildcards(String query) {
    StringBuilder processedQuery = new StringBuilder();
    StringBuilder unquotedSegment = new StringBuilder();
    boolean insideQuotes = false;
    for (int i = 0; i < query.length(); i++) {
      char current = query.charAt(i);
      boolean unescapedQuote = current == '"' && (i == 0 || query.charAt(i - 1) != '\\');
      if (unescapedQuote) {
        if (!insideQuotes) {
          // This segment ends at an opening quote, not at the end of a value. In publisher:"City",
          // inserting the existence wildcard here would detach the phrase from its field.
          processedQuery.append(encodeWildcardsInUnquotedSegment(unquotedSegment.toString(), processedQuery.isEmpty(), false));
          unquotedSegment.setLength(0);
        }
        processedQuery.append(current);
        insideQuotes = !insideQuotes;
      } else if (insideQuotes) {
        processedQuery.append(current);
      } else {
        unquotedSegment.append(current);
      }
    }
    processedQuery.append(encodeWildcardsInUnquotedSegment(unquotedSegment.toString(), processedQuery.isEmpty(), true));
    return processedQuery.toString();
  }

  private String encodeWildcardsInUnquotedSegment(String query, boolean startOfQuery, boolean endOfQuery) {
    String processedQuery = query;

    /**
     * Insert a star if missing for the cases t1: and :t1
     */
    if (startOfQuery) processedQuery = processedQuery.replaceAll("^:", "*:");
    processedQuery = processedQuery.replace("(:", "(*:");
    processedQuery = processedQuery.replaceAll("\\s+:", " *:");
    if (endOfQuery) processedQuery = processedQuery.replaceAll(":$", ":*");
    processedQuery = processedQuery.replaceAll(":(?=\\))", ":*");
    processedQuery = processedQuery.replaceAll(":(?=\\s+(?:AND|OR|NOT)\\b)", ":*");


    return processedQuery;
  }

  /**
   * A web address runs to the first character no address may hold. The quantifier is possessive, so matching a long
   * address uses no stack.
   */
  private static final Pattern URL = Pattern.compile("https?://[^\\s\"\\\\<>\\[\\]{}|^`]++");

  /**
   * Encode URLs
   */
  private String encodeUrls(String query) throws CedarProcessingException {

    Matcher matcher = URL.matcher(query);
    StringBuffer processedQuery = new StringBuffer();
    while (matcher.find()) {
      String matchString = query.substring(matcher.start(), matcher.end());
      String originalMatch = matchString;
      // A URI may contain balanced parentheses, but the closing parenthesis of the surrounding
      // query is syntax. Encoding that delimiter both changes the URI and leaves the query open.
      long opening = matchString.chars().filter(c -> c == '(').count();
      long closing = matchString.chars().filter(c -> c == ')').count();
      while (closing > opening && matchString.endsWith(")")) {
        matchString = matchString.substring(0, matchString.length() - 1);
        closing--;
      }
      try {
        // Encode Url
        String replacement = URLEncoder.encode(matchString, StandardCharsets.UTF_8.toString());
        matcher.appendReplacement(processedQuery, Matcher.quoteReplacement(
            replacement + originalMatch.substring(matchString.length())));
      } catch (UnsupportedEncodingException e) {
        throw new CedarProcessingException(e);
      }
    }
    matcher.appendTail(processedQuery);
    return processedQuery.toString();
  }

  /**
   * Turn each quoted field name into one escaped term that keeps its quotes.
   * <p>
   * Example 1: "title":"A nice study" -> \"title\":"A nice study"
   * Example 2: "study title (5)":"A nice study" -> \"study\ title\ \(5\)\":"A nice study"
   */
  private String escapeQuotedFieldNames(String query) {
    StringBuilder result = new StringBuilder();
    for (int i = 0; i < query.length(); i++) {
      int closingQuote = query.charAt(i) == '"' ? closingQuote(query, i) : -1;
      if (closingQuote >= 0) {
        String quoted = query.substring(i, closingQuote + 1);
        result.append(query.startsWith(":", closingQuote + 1)
            ? "\\\"" + escapeFieldName(removeEnclosingQuotes(quoted)) + "\\\"" : quoted);
        i = closingQuote;
      } else {
        result.append(query.charAt(i));
        if (query.charAt(i) == '\\' && i + 1 < query.length()) result.append(query.charAt(++i));
      }
    }
    return result.toString();
  }

  private int closingQuote(String query, int openingQuote) {
    for (int i = openingQuote + 1; i < query.length(); i++) {
      if (query.charAt(i) == '\\') i++;
      else if (query.charAt(i) == '"') return i;
    }
    return -1;
  }

  /** Escape everything but letters and digits, so none of it is read as syntax, and keep the caller's own escapes. */
  private String escapeFieldName(String name) {
    StringBuilder result = new StringBuilder();
    for (int i = 0; i < name.length(); i++) {
      char c = name.charAt(i);
      if (c == '\\' && i + 1 < name.length()) result.append(c).append(name.charAt(++i));
      else if (Character.isLetterOrDigit(c)) result.append(c);
      else result.append('\\').append(c);
    }
    return result.toString();
  }

  /** Punctuation the query parser gives a meaning CEDAR does not offer, such as ranges, boosts and fuzzy matches. */
  private static final String ORDINARY_PUNCTUATION = "/[]{}<>=^~@";

  /**
   * Punctuation that CEDAR search gives no meaning is ordinary text, so escape each character the caller did not. A
   * comparison that starts a field's value, such as age:>5 or age: (>5), is left for the parser to refuse: read as
   * text it would match the number itself. An answer can start with one, as &lt;18 does. The parser takes a number
   * for a value even before a colon, so escape a field name that is one.
   */
  private String escapeOrdinaryPunctuation(String query) {
    StringBuilder result = new StringBuilder();
    boolean insideQuotes = false;
    boolean valueStart = false;
    for (int i = 0; i < query.length(); i++) {
      char c = query.charAt(i);
      if (c == '\\' && i + 1 < query.length()) {
        result.append(c).append(query.charAt(++i));
        valueStart = false;
        continue;
      }
      if (c == '"') insideQuotes = !insideQuotes;
      char previous = i == 0 ? ' ' : query.charAt(i - 1);
      boolean comparison = valueStart && "<>=".indexOf(c) >= 0;
      if (ORDINARY_PUNCTUATION.indexOf(c) >= 0 && !comparison
          || !insideQuotes && startsNumericFieldName(query, i, previous)) {
        result.append('\\');
      }
      result.append(c);
      valueStart = !insideQuotes && (c == ':'
          ? previous != ANSWER_FIELD.charAt(0) && previous != WHOLE_ANSWER_FIELD.charAt(0)
          : valueStart && (Character.isWhitespace(c) || c == '('));
    }
    return result.toString();
  }

  private static boolean startsNumericFieldName(String query, int start, char previous) {
    if (!Character.isWhitespace(previous) && "(+-!".indexOf(previous) < 0) return false;
    int end = start;
    while (end < query.length() && (Character.isDigit(query.charAt(end)) || query.charAt(end) == '.')) end++;
    return end > start && end < query.length() && query.charAt(end) == ':';
  }

  private static String removeEnclosingQuotes(String query) {
    return query.length() >= 2 ? query.substring(1, query.length() - 1) : "";
  }

  public long searchAccessibleResourceCountByUser(List<String> resourceTypes,
                                                  ResourceRole role,
                                                  CedarUser user) throws CedarProcessingException {
    try {
      SearchRequest searchRequest = new SearchRequest(indexName);

      BoolQueryBuilder mainQuery = QueryBuilders.boolQuery();

      if (!user.has(CedarPermission.READ_NOT_READABLE_NODE)) {
        // Filter by user
        QueryBuilder userIdQuery = QueryBuilders.termsQuery(USERS, accessibleRoleKeys(user.getId(), role));
        BoolQueryBuilder permissionQuery = QueryBuilders.boolQuery().minimumShouldMatch(1);

        permissionQuery.should(userIdQuery);
        if (role == ResourceRole.VIEWER) {
          permissionQuery.should(QueryBuilders.termsQuery(COMPUTED_EVERYBODY_PERMISSION,
              NodeSharePermission.READ.getValue()));
        }
        if (role == ResourceRole.VIEWER || role == ResourceRole.EDITOR || role == ResourceRole.MANAGER) {
          permissionQuery.should(QueryBuilders.termsQuery(COMPUTED_EVERYBODY_PERMISSION,
              NodeSharePermission.WRITE.getValue()));
        }
        mainQuery.filter(permissionQuery);
      }

      // Filter by resource type
      QueryBuilder resourceTypesQuery = QueryBuilders.termsQuery(RESOURCE_TYPE, resourceTypes);
      mainQuery.filter(resourceTypesQuery);

      // Set main query
      SearchSourceBuilder searchSourceBuilder = new SearchSourceBuilder();
      searchSourceBuilder.query(mainQuery);
      searchSourceBuilder.trackTotalHits(true);
      searchRequest.source(searchSourceBuilder);

      // Execute request
      SearchResponse response = client.search(searchRequest, RequestOptions.DEFAULT);

      SearchHits hits = response.getHits();
      return hits.getTotalHits().value;
    } catch (IOException e) {
      throw new CedarDependencyUnavailableException("OpenSearch is unavailable", e);
    }
  }

  /**
   * The vocabularies recorded on what the user can read, whose names contain {@code text} whatever its case. The name
   * that equals the text comes first, then those that begin with it, and the most widely used first within each. A
   * blank text lists every vocabulary by use. Each is a value the term source filter of a search matches.
   *
   * @param accepted the form a vocabulary name must have to be listed
   */
  public TermSourceList findTermSources(CedarUser user, String text, Pattern accepted, int limit)
      throws CedarProcessingException {
    String typed = text.strip().toLowerCase(Locale.ROOT);
    BoolQueryBuilder readable = QueryBuilders.boolQuery().filter(QueryBuilders.existsQuery(TERM_SOURCES));
    filterToReadable(readable, user);
    try {
      // The index compares vocabulary names without case, so each bucket is keyed by the lower-case name.
      SearchSourceBuilder names = new SearchSourceBuilder().size(0).trackTotalHits(false).query(readable)
          .aggregation(AggregationBuilders.terms(TERM_SOURCES).field(TERM_SOURCES).size(MAX_TERM_SOURCES_READ)
              .order(List.of(BucketOrder.count(false), BucketOrder.key(true))));
      List<String> matching = termSourceBuckets(names).stream().map(Terms.Bucket::getKeyAsString)
          .filter(name -> name.contains(typed) && accepted.matcher(name).matches())
          .sorted(Comparator.comparingInt(name -> name.equals(typed) ? 0 : name.startsWith(typed) ? 1 : 2))
          .toList();
      List<String> page = matching.subList(0, Math.min(limit, matching.size()));
      if (page.isEmpty()) return new TermSourceList(matching.size(), List.of());

      // One document for each listed name says how the constraints write it.
      SearchSourceBuilder spellings = new SearchSourceBuilder().size(0).trackTotalHits(false).query(readable)
          .aggregation(AggregationBuilders.terms(TERM_SOURCES).field(TERM_SOURCES).size(page.size())
              .includeExclude(new IncludeExclude(page.toArray(String[]::new), null))
              .subAggregation(AggregationBuilders.topHits(DOCUMENT_CEDAR_ID).size(1)
                  .sort(DOCUMENT_CEDAR_ID, SortOrder.ASC).fetchSource(TERM_SOURCES, null)));
      Map<String, String> written = new HashMap<>();
      for (Terms.Bucket bucket : termSourceBuckets(spellings)) {
        written.put(bucket.getKeyAsString(), writtenAs(bucket));
      }
      return new TermSourceList(matching.size(), page.stream().map(name -> written.getOrDefault(name, name)).toList());
    } catch (IOException e) {
      throw new CedarDependencyUnavailableException("OpenSearch is unavailable", e);
    }
  }

  private List<? extends Terms.Bucket> termSourceBuckets(SearchSourceBuilder source) throws IOException {
    SearchResponse response = client.search(new SearchRequest(indexName).source(source), RequestOptions.DEFAULT);
    Terms terms = response.getAggregations().get(TERM_SOURCES);
    return terms.getBuckets();
  }

  private static String writtenAs(Terms.Bucket bucket) {
    TopHits documents = bucket.getAggregations().get(DOCUMENT_CEDAR_ID);
    for (SearchHit hit : documents.getHits()) {
      if (hit.getSourceAsMap().get(POSSIBLE_VALUES) instanceof Map<?, ?> possibleValues
          && possibleValues.get(TERM_SOURCES.substring(POSSIBLE_VALUES.length() + 1)) instanceof Iterable<?> sources) {
        for (Object source : sources) {
          if (source instanceof String name && name.equalsIgnoreCase(bucket.getKeyAsString())) return name;
        }
      }
    }
    return bucket.getKeyAsString();
  }

  /**
   * Keeps what the user can read, unless they may read everything. The filter does not score, so the permission that
   * admits a document never affects its relevance.
   */
  private static void filterToReadable(BoolQueryBuilder query, CedarUser user) {
    if (user.has(CedarPermission.READ_NOT_READABLE_NODE)) return;
    query.filter(QueryBuilders.boolQuery().minimumShouldMatch(1)
        .should(QueryBuilders.termsQuery(USERS, accessibleRoleKeys(user.getId(), ResourceRole.VIEWER)))
        .should(QueryBuilders.termsQuery(COMPUTED_EVERYBODY_PERMISSION, NodeSharePermission.READ.getValue()))
        .should(QueryBuilders.termsQuery(COMPUTED_EVERYBODY_PERMISSION, NodeSharePermission.WRITE.getValue())));
  }

  private static List<String> accessibleRoleKeys(String principalId, ResourceRole requiredRole) {
    java.util.ArrayList<String> keys = new java.util.ArrayList<>();
    for (ResourceRole candidate : ResourceRole.values()) {
      if (candidate.includes(requiredRole)) {
        keys.add(CedarNodeMaterializedPermissions.getKey(principalId, candidate));
      }
    }
    return keys;
  }
}
