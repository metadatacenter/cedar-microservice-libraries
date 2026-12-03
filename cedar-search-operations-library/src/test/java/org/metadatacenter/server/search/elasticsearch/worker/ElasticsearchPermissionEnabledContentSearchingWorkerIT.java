package org.metadatacenter.server.search.elasticsearch.worker;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.http.HttpHost;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.config.OpensearchConfig;
import org.metadatacenter.model.request.ModifiedDateRange;
import org.metadatacenter.model.request.SearchSharingFilter;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedPermissions;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.security.model.auth.NodeSharePermission;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;
import org.opensearch.action.admin.indices.refresh.RefreshRequest;
import org.opensearch.action.index.IndexRequest;
import org.opensearch.client.RequestOptions;
import org.opensearch.client.RestClient;
import org.opensearch.client.RestHighLevelClient;
import org.opensearch.client.indices.CreateIndexRequest;
import org.opensearch.common.xcontent.XContentType;
import org.opensearch.search.SearchHit;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Executes the permission query against OpenSearch itself. The unit tests in this package prove the
 * shape of the request; this class proves what that request actually matches, which is the security
 * boundary a mocked {@code RestHighLevelClient} cannot exercise.
 */
@Tag("integration")
class ElasticsearchPermissionEnabledContentSearchingWorkerIT {

  private static final String OWNER_ID = "https://metadatacenter.org/users/search-owner";
  private static final String READER_ID = "https://metadatacenter.org/users/search-reader";
  private static final String PRIVATE_ID = "private-template";
  private static final String SHARED_ID = "shared-template";
  private static final String EVERYBODY_ID = "everybody-template";
  private static final String INDEX_NAME = "cedar-search-permission-it-"
      + UUID.randomUUID().toString().toLowerCase();

  private static RestHighLevelClient client;
  private static ElasticsearchPermissionEnabledContentSearchingWorker worker;

  private static final String WALK_PRIVATE_ID = "walk-template-private";

  @BeforeAll
  static void startIndex() throws Exception {
    String host = System.getenv().getOrDefault("CEDAR_OPENSEARCH_HOST", "127.0.0.1");
    int port = Integer.parseInt(System.getenv().getOrDefault("CEDAR_OPENSEARCH_REST_PORT", "9200"));
    client = new RestHighLevelClient(RestClient.builder(new HttpHost(host, port, "http")));

    CreateIndexRequest create = new CreateIndexRequest(INDEX_NAME)
        .mapping(testMapping(), XContentType.JSON);
    client.indices().create(create, RequestOptions.DEFAULT);

    OpensearchConfig config = new ObjectMapper().readValue("""
        {"indexes":{"searchIndex":{"name":"%s"}},
         "maxResultWindow":100,"searchContextKeepAlive":60000}
        """.formatted(INDEX_NAME), OpensearchConfig.class);
    worker = new ElasticsearchPermissionEnabledContentSearchingWorker(config, client);

    index(PRIVATE_ID, "permissionprobe private", List.of(readKey(OWNER_ID)), null);
    index(SHARED_ID, "permissionprobe shared", List.of(readKey(OWNER_ID), readKey(READER_ID)), null);
    index(EVERYBODY_ID, "permissionprobe everybody", List.of(readKey(OWNER_ID)),
        NodeSharePermission.READ.getValue());
    for (int i = 0; i < 5; i++) {
      index("walk-template-" + i, "walkprobe " + i, List.of(readKey(READER_ID)), null);
    }
    // Readable by its owner alone, and sorted among the reader's rows, so it falls on a continued page.
    index(WALK_PRIVATE_ID, "walkprobe 2 private", List.of(readKey(OWNER_ID)), null);
    refresh();
  }

  @AfterAll
  static void stopIndex() throws Exception {
    if (client != null) {
      try {
        client.indices().delete(new org.opensearch.action.admin.indices.delete.DeleteIndexRequest(INDEX_NAME),
            RequestOptions.DEFAULT);
      } finally {
        client.close();
      }
    }
  }

  @Test
  void termSearchRequiresReadPermissionAndTracksGrantChanges() throws Exception {
    assertEquals(Set.of(PRIVATE_ID, SHARED_ID, EVERYBODY_ID),
        ids(search(context(OWNER_ID, false), "permissionprobe")));
    assertEquals(Set.of(SHARED_ID, EVERYBODY_ID),
        ids(search(context(READER_ID, false), "permissionprobe")));
    assertEquals(Set.of(PRIVATE_ID, SHARED_ID, EVERYBODY_ID),
        ids(search(context("https://metadatacenter.org/users/admin", true), "permissionprobe")));

    index(PRIVATE_ID, "permissionprobe private", List.of(readKey(OWNER_ID), readKey(READER_ID)), null);
    refresh();
    assertEquals(Set.of(PRIVATE_ID, SHARED_ID, EVERYBODY_ID),
        ids(search(context(READER_ID, false), "permissionprobe")));

    index(PRIVATE_ID, "permissionprobe private", List.of(readKey(OWNER_ID)), null);
    refresh();
    assertEquals(Set.of(SHARED_ID, EVERYBODY_ID),
        ids(search(context(READER_ID, false), "permissionprobe")));
  }

  @Test
  void deepSearchContinuationReturnsEveryPermittedRowExactlyOnce() throws Exception {
    CedarRequestContext context = context(READER_ID, false);
    List<String> walked = new ArrayList<>();
    String pointInTimeId = null;
    Object[] searchAfter = null;

    do {
      DeepSearchPage page = worker.searchDeepPage(context, "walkprobe", List.of("template"),
          ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, List.of(), 2,
          pointInTimeId, searchAfter, ModifiedDateRange.ALL, SearchSharingFilter.ALL);
      walked.addAll(page.result().getHits().stream().map(SearchHit::getId).toList());
      pointInTimeId = page.pointInTimeId();
      searchAfter = page.nextSearchAfter();
    } while (pointInTimeId != null);

    assertEquals(5, walked.size());
    assertEquals(Set.of("walk-template-0", "walk-template-1", "walk-template-2",
        "walk-template-3", "walk-template-4"), new HashSet<>(walked),
        "a continued page must keep the permission filter and leave out the owner's private row");
  }

  @Test
  void folderGroupingPrecedesNameDirectionAndPagination() throws Exception {
    index("sort-a", "sortprobe alpha", List.of(readKey(READER_ID)), null, "template");
    index("sort-b", "sortprobe bravo", List.of(readKey(READER_ID)), null, "folder");
    index("sort-c", "sortprobe charlie", List.of(readKey(READER_ID)), null, "field");
    index("sort-d", "sortprobe delta", List.of(readKey(READER_ID)), null, "folder");
    refresh();
    for (var sort : List.of(List.of("name"), List.of("foldersFirst", "name"), List.of("foldersFirst", "-name"))) {
      List<String> expected = sort.size() == 1 ? List.of("sort-a", "sort-b", "sort-c", "sort-d")
          : sort.get(1).equals("name") ? List.of("sort-b", "sort-d", "sort-a", "sort-c")
          : List.of("sort-d", "sort-b", "sort-c", "sort-a");
      for (int offset = 0; offset < 4; offset += 2) {
        var result = worker.search(context(READER_ID, false), "sortprobe", List.of("folder", "template", "field"),
            ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, sort, 2, offset, ModifiedDateRange.ALL,
            SearchSharingFilter.ALL);
        assertEquals(4, result.getTotalCount());
        assertEquals(expected.subList(offset, offset + 2), result.getHits().stream().map(SearchHit::getId).toList());
      }
    }
  }

  /**
   * A result carries neither the users nor the groups of its document, however many principals they
   * name. Each hit reports instead which of the searching user's own role keys its users hold, and a
   * document shared with everybody keeps the permission that says so. Every kind of search agrees,
   * including a deep search that skips rows without their fields and then asks for the page with them.
   */
  @Test
  void aResultLeavesOutUsersAndGroupsAndReportsTheSearchersOwnKeys() throws Exception {
    List<String> crowd = new ArrayList<>();
    for (int i = 0; i < 3000; i++) {
      crowd.add(readKey("https://metadatacenter.org/users/crowd-member-" + i));
    }
    String editorKey = CedarNodeMaterializedPermissions.getKey(READER_ID, ResourceRole.EDITOR);
    List<String> sharedUsers = new ArrayList<>(crowd);
    sharedUsers.addAll(List.of(editorKey, readKey(READER_ID)));
    List<String> groups = List.of("https://metadatacenter.org/groups/crowd|viewer");
    index("crowd-shared", "crowdprobe shared", sharedUsers, groups, null, "template");
    index("crowd-everybody", "crowdprobe everybody", crowd, groups, NodeSharePermission.READ.getValue(), "template");
    refresh();

    CedarRequestContext context = context(READER_ID, false);
    List<SearchHit> plain = worker.search(context, "crowdprobe", List.of("template"), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, List.of(), 10, 0, ModifiedDateRange.ALL,
        SearchSharingFilter.ALL).getHits();
    List<SearchHit> deep = new ArrayList<>();
    for (int offset = 0; offset < 2; offset++) {
      deep.addAll(worker.searchDeep(context, "crowdprobe", List.of("template"), ResourceVersionFilter.ALL,
          ResourcePublicationStatusFilter.ALL, null, List.of(), 1, offset, ModifiedDateRange.ALL,
          SearchSharingFilter.ALL).getHits());
    }
    List<SearchHit> walked = worker.searchDeepPage(context, "crowdprobe", List.of("template"),
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, List.of(), 10, null, null,
        ModifiedDateRange.ALL, SearchSharingFilter.ALL).result().getHits();

    List<String> order = plain.stream().map(SearchHit::getId).toList();
    assertEquals(Set.of("crowd-shared", "crowd-everybody"), new HashSet<>(order));
    assertEquals(order, deep.stream().map(SearchHit::getId).toList(),
        "a deep search that skips a row without its fields reaches the same row as a page that reads it");
    assertEquals(order, walked.stream().map(SearchHit::getId).toList());
    for (List<SearchHit> hits : List.of(plain, deep, walked)) {
      Map<String, SearchHit> byId = new LinkedHashMap<>();
      hits.forEach(hit -> byId.put(hit.getId(), hit));
      SearchHit shared = byId.get("crowd-shared");
      assertEquals(Set.of("info"), shared.getSourceAsMap().keySet());
      assertEquals(Set.of(editorKey, readKey(READER_ID)),
          new HashSet<>(ElasticsearchPermissionEnabledContentSearchingWorker.roleKeys(shared)));
      SearchHit everybody = byId.get("crowd-everybody");
      assertEquals(Set.of("info", "computedEverybodyPermission"), everybody.getSourceAsMap().keySet());
      assertEquals(List.of(), ElasticsearchPermissionEnabledContentSearchingWorker.roleKeys(everybody));
    }
  }

  private static SearchResponseResult search(CedarRequestContext context, String query) throws Exception {
    return worker.search(context, query, List.of("template"), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, List.of(), 20, 0, ModifiedDateRange.ALL, SearchSharingFilter.ALL);
  }

  private static Set<String> ids(SearchResponseResult result) {
    assertEquals(result.getHits().size(), result.getTotalCount());
    Set<String> ids = result.getHits().stream().map(SearchHit::getId).collect(java.util.stream.Collectors.toSet());
    assertFalse(ids.isEmpty());
    return ids;
  }

  private static CedarRequestContext context(String userId, boolean administrator) {
    CedarUser user = new CedarUser();
    user.setId(userId);
    if (administrator) {
      user.setPermissions(List.of(CedarPermission.READ_NOT_READABLE_NODE.getPermissionName()));
    }
    CedarRequestContext context = mock(CedarRequestContext.class);
    when(context.getCedarUser()).thenReturn(user);
    return context;
  }

  private static String readKey(String userId) {
    return CedarNodeMaterializedPermissions.getKey(userId, ResourceRole.VIEWER);
  }

  private static void index(String id, String name, List<String> users, String everybodyPermission)
      throws Exception {
    index(id, name, users, everybodyPermission, "template");
  }

  private static void index(String id, String name, List<String> users, String everybodyPermission, String type)
      throws Exception {
    index(id, name, users, List.of(), everybodyPermission, type);
  }

  private static void index(String id, String name, List<String> users, List<String> groups,
                            String everybodyPermission, String type) throws Exception {
    Map<String, Object> info = new LinkedHashMap<>();
    info.put("@id", "https://repo.metadatacenter.org/templates/" + id);
    info.put("resourceType", type);
    info.put("schema:name", name);

    Map<String, Object> document = new LinkedHashMap<>();
    document.put("cid", info.get("@id"));
    document.put("summaryText", name);
    document.put("users", users);
    if (!groups.isEmpty()) {
      document.put("groups", groups);
    }
    document.put("info", info);
    if (everybodyPermission != null) {
      document.put("computedEverybodyPermission", everybodyPermission);
    }

    client.index(new IndexRequest(INDEX_NAME).id(id).source(document), RequestOptions.DEFAULT);
  }

  private static void refresh() throws Exception {
    client.indices().refresh(new RefreshRequest(INDEX_NAME), RequestOptions.DEFAULT);
  }

  private static String testMapping() {
    return """
        {"properties":{
          "cid":{"type":"keyword"},
          "summaryText":{"type":"text","fields":{"raw":{"type":"text","analyzer":"standard"}}},
          "users":{"type":"keyword"},
          "groups":{"type":"keyword"},
          "computedEverybodyPermission":{"type":"keyword"},
          "info":{"properties":{
            "@id":{"type":"keyword"},
            "resourceType":{"type":"keyword"},
            "schema:name":{"type":"keyword","fields":{"raw":{"type":"text","analyzer":"standard"}}}
          }}
        }}
        """;
  }
}
