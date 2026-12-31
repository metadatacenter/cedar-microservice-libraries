package org.metadatacenter.server.search.util;

import java.util.Optional;
import org.metadatacenter.server.search.extraction.ExtractionUtils;
import static org.mockito.Mockito.mockConstruction;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.http.HttpHost;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.id.CedarFilesystemResourceId;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.id.CedarGroupId;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.search.IndexingDocumentDocument;
import org.metadatacenter.server.CategoryServiceSession;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.ResourcePermissionServiceSession;
import org.metadatacenter.server.search.elasticsearch.FakeOpenSearch;
import org.metadatacenter.server.search.elasticsearch.service.ElasticsearchManagementService;
import org.metadatacenter.server.search.elasticsearch.service.ElasticsearchServiceFactory;
import org.metadatacenter.server.search.elasticsearch.service.NodeIndexingService;
import org.metadatacenter.server.search.elasticsearch.service.NodeSearchingService;
import org.metadatacenter.server.search.elasticsearch.worker.ElasticsearchIndexingWorker;
import org.metadatacenter.server.search.elasticsearch.worker.ElasticsearchIndexingWorker.PermissionPatch;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedPermissions;
import org.metadatacenter.server.security.model.auth.NodeSharePermission;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.util.json.JsonMapper;
import org.opensearch.client.RestClient;
import org.opensearch.client.RestHighLevelClient;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The search index lives under an alias. A rebuild fills a new concrete index, verifies it holds what it should, moves
 * the alias to it in one step and deletes the indices the alias left; a server that finds no index creates one with
 * its alias. Documents are written under their CEDAR identifier, updated in place when only their permissions change,
 * and removed together with any copies an older writer left under generated identifiers. Every call goes through the
 * real OpenSearch client to an in-process cluster, and every refusal or outage is reported to the caller.
 */
@Tag("integration")
class SearchIndexLifecycleTest {

  private static final String T1 = "https://repo.metadatacenter.orgx/templates/t-1";
  private static final String T2 = "https://repo.metadatacenter.orgx/templates/t-2";
  private static final String T3 = "https://repo.metadatacenter.orgx/templates/t-3";
  private static final String F1 = "https://repo.metadatacenter.orgx/folders/f-1";
  private static final String F2 = "https://repo.metadatacenter.orgx/folders/f-2";
  private static final String GROUP = "https://metadatacenter.org/groups/g-1";
  private static final String VIEWER_GRANT = CedarNodeMaterializedPermissions.getKey(GROUP, ResourceRole.VIEWER);

  private FakeOpenSearch openSearch;
  private CedarConfig config;
  private ElasticsearchManagementService management;
  /** The test's own client, for writing documents the services then read. */
  private RestHighLevelClient client;
  private String alias;

  @BeforeEach
  void startTheCluster() throws Exception {
    openSearch = new FakeOpenSearch();
    Map<String, String> environment = new HashMap<>(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE));
    environment.put("CEDAR_OPENSEARCH_HOST", "127.0.0.1");
    environment.put("CEDAR_OPENSEARCH_REST_PORT", String.valueOf(openSearch.port()));
    config = CedarConfig.buildForEnvironment(environment);
    management = new ElasticsearchManagementService(config.getElasticsearchConfig(), config);
    client = new RestHighLevelClient(RestClient.builder(new HttpHost("127.0.0.1", openSearch.port(), "http")));
    alias = config.getElasticsearchConfig().getIndexes().getSearchIndex().getName();
    IndexRebuildRegistry.reset();
  }

  @AfterEach
  void stopTheCluster() throws Exception {
    client.close();
    management.closeClient();
    openSearch.close();
    IndexRebuildRegistry.reset();
  }

  @Test
  void aSearchIndexIsCreatedOnceWithTheShippedSettingsAndMappings() throws Exception {
    management.verifyConnectivity();
    management.createSearchIndex("cedar-search-a");

    FakeOpenSearch.Index created = openSearch.index("cedar-search-a");
    assertTrue(created.mappings.path("properties").has("cid"), "the mapping names the CEDAR id: " + created.mappings);
    assertFalse(created.settings.isEmpty(), "the shipped settings are sent");
    assertTrue(management.indexExists("cedar-search-a"));
    assertFalse(management.indexExists("absent"));
    assertThrows(CedarProcessingException.class, () -> management.createSearchIndex("cedar-search-a"));
  }

  @Test
  void aRebuiltIndexIsPromotedOnlyWhenItHoldsWhatItShould() throws Exception {
    IndexUtils utils = new IndexUtils(config);
    String old = alias + "-2026-01-01t000000";
    String fresh = alias + "-2026-02-01t000000";
    management.createSearchIndex(old);
    management.addAlias(old, alias);
    management.createSearchIndex("unrelated");
    management.createSearchIndex(fresh);
    ElasticsearchIndexingWorker worker = new ElasticsearchIndexingWorker(fresh, client);
    worker.addToIndex(document(T1), T1);
    worker.addToIndex(document(T2), T2);

    CedarProcessingException refused = assertThrows(CedarProcessingException.class,
        () -> utils.verifyAndPromoteIndex(management, alias, fresh, 3));
    assertTrue(refused.getMessage().contains("expected 3 documents but found 2"), refused.getMessage());
    assertEquals(Set.of(alias), openSearch.index(old).aliases, "a refused index leaves the alias where it was");

    utils.verifyAndPromoteIndex(management, alias, fresh, 2);
    assertEquals(Set.of(alias), openSearch.index(fresh).aliases);
    assertEquals(Set.of(fresh, "unrelated"), openSearch.indexNames(),
        "the index the alias left is deleted, and an index outside the alias is left alone");
  }

  @Test
  void aServerThatFindsNoSearchIndexCreatesOneWithItsAlias() throws Exception {
    new RegenerateSearchIndexTask(config).ensureSearchIndexExists();

    Set<String> names = openSearch.indexNames();
    assertEquals(1, names.size());
    String created = names.iterator().next();
    assertTrue(created.matches(alias + "-\\d{4}-\\d{2}-\\d{2}t\\d{6}"), created);
    assertEquals(Set.of(alias), openSearch.index(created).aliases);

    new IndexUtils(config).ensureIndexAndAliasExist(ElasticsearchServiceFactory.getInstance(config)
        .getManagementService(), alias);
    assertEquals(names, openSearch.indexNames(), "a present index is left alone");
    assertTrue(openSearch.requests.contains("PUT /" + created + "/_mapping"),
        "startup ensures additive mappings on an existing index: " + openSearch.requests);
  }

  @Test
  void documentsAreWrittenPatchedAndRemovedWithTheirLegacyCopies() throws Exception {
    management.createSearchIndex("cedar-search-a");
    ElasticsearchIndexingWorker worker = new ElasticsearchIndexingWorker("cedar-search-a", client);

    assertEquals(T1, worker.addToIndex(document(T1), T1).getId());
    worker.addBatch(List.of(new IndexingDocumentDocument(T2), new IndexingDocumentDocument(T3)));
    worker.addBatch(List.of());
    // An older writer indexed this copy under a generated identifier.
    worker.addToIndex(document(T2));
    worker.refreshIndex();
    management.refreshIndex("cedar-search-a");
    assertEquals(4, management.countDocuments("cedar-search-a"));

    ObjectNode patch = JsonMapper.STRICT_MAPPER.createObjectNode();
    patch.putArray("groups").add("g-1|viewer");
    assertTrue(worker.updatePermissionProjection(new PermissionPatch(patch, worker.versionOf(T1)), T1));
    assertEquals("g-1|viewer", openSearch.index("cedar-search-a").documents.get(T1).path("groups").get(0).asText());
    PermissionPatch removedMeanwhile = new PermissionPatch(patch, worker.versionOf(T1));
    assertFalse(worker.updatePermissionProjection(removedMeanwhile, T1 + "-missing"), "a missing document must be rebuilt whole");
    assertEquals(Set.of(T1 + "-missing"), worker.updatePermissionProjections(Map.of(
        T2, new PermissionPatch(patch, worker.versionOf(T2)), T1 + "-missing", removedMeanwhile)));
    assertEquals(Set.of(), worker.updatePermissionProjections(Map.of()));

    assertEquals(2, worker.removeAllFromIndex(CedarTemplateId.build(T2)), "the document and its legacy copy");
    assertEquals(0, worker.removeAllFromIndex(CedarTemplateId.build(T2)));
    assertEquals(1, worker.removeAllFromIndex("cid", T3));
    assertEquals(0, worker.removeAllFromIndex("cid", T3));
    worker.removeFromIndex(T1);
    assertThrows(CedarProcessingException.class, () -> worker.removeFromIndex(T1), "removing what is absent fails");
    assertEquals(0, management.countDocuments("cedar-search-a"));
  }

  @Test
  void aDocumentIsFoundByItsIdentifierAndTheIndexIsReadWhole() throws Exception {
    management.createSearchIndex(alias + "-2026-01-01t000000");
    management.addAlias(alias + "-2026-01-01t000000", alias);
    ElasticsearchIndexingWorker worker = new ElasticsearchIndexingWorker(alias, client);
    ObjectNode shared = document(T1);
    shared.putArray("groups").add(CedarNodeMaterializedPermissions.getKey(
        CedarGroupId.build("https://metadatacenter.org/groups/g-1").getId(), ResourceRole.VIEWER));
    worker.addToIndex(shared, T1);
    for (int i = 2; i <= 25; i++) {
      worker.addToIndex(document(T1 + "-" + i), T1 + "-" + i);
    }
    NodeSearchingService searching = ElasticsearchServiceFactory.getInstance(config).nodeSearchingService();

    assertEquals(T1, searching.getDocumentByCedarId(CedarTemplateId.build(T1)).get("cid"));
    assertNull(searching.getDocumentByCedarId(CedarTemplateId.build(T1 + "-absent")));
    assertEquals(T1, searching.getByCedarId(T1).getId());
    assertNull(searching.getByCedarId(T1 + "-absent"));
    assertEquals(25, searching.findAllValuesForField("cid").size(), "the scroll reads every page");
    assertEquals(List.of(T1), searching.findAllCedarIdsForGroup(CedarGroupId.build("https://metadatacenter.org/groups/g-1")));
    assertTrue(openSearch.requests.contains("DELETE /_search/scroll"), "the scroll is released");
  }

  @Test
  void aRemovalDuringARebuildIsMirroredIntoTheIndexBeingFilled() throws Exception {
    String live = alias + "-2026-01-01t000000";
    String rebuilding = alias + "-2026-02-01t000000";
    management.createSearchIndex(live);
    management.addAlias(live, alias);
    management.createSearchIndex(rebuilding);
    new ElasticsearchIndexingWorker(live, client).addToIndex(document(T1), T1);
    new ElasticsearchIndexingWorker(rebuilding, client).addToIndex(document(T1), T1);
    NodeIndexingService indexing = ElasticsearchServiceFactory.getInstance(config).nodeIndexingService();

    IndexRebuildRegistry.begin(rebuilding);
    assertEquals(1, indexing.removeDocumentFromIndex(CedarTemplateId.build(T1)));
    assertTrue(IndexRebuildRegistry.liveTouched().contains(T1), "the rebuild learns not to write it back");
    IndexRebuildRegistry.end(rebuilding);

    assertEquals(Map.of(), openSearch.index(live).documents);
    assertEquals(Map.of(), openSearch.index(rebuilding).documents);
  }

  /**
   * A permission change made while a rebuild runs has to reach the index being filled too, or the
   * promoted index carries the grants from before the change. Each index is patched where it holds the
   * resource and given the whole document where it does not, and the rebuild is told to leave all of
   * them alone.
   */
  @Test
  void aPermissionBatchDuringARebuildReachesTheIndexBeingFilled() throws Exception {
    String live = alias + "-2026-01-01t000000";
    String rebuilding = alias + "-2026-02-01t000000";
    management.createSearchIndex(live);
    management.addAlias(live, alias);
    management.createSearchIndex(rebuilding);
    ElasticsearchIndexingWorker liveWorker = new ElasticsearchIndexingWorker(live, client);
    liveWorker.addToIndex(withContent(T1), T1);
    liveWorker.addToIndex(withContent(T2), T2);
    new ElasticsearchIndexingWorker(rebuilding, client).addToIndex(withContent(T1), T1);
    NodeIndexingService indexing = spy(ElasticsearchServiceFactory.getInstance(config).nodeIndexingService());
    doAnswer(call -> whole(call.getArgument(0), call.getArgument(1)))
        .when(indexing).createIndexDocument(any(), any(), any(), any(), anyBoolean());

    CedarDataServices services = dataServices(List.of());
    try (var data = mockStatic(CedarDataServices.class)) {
      data.when(CedarDataServices::getInstance).thenReturn(services);
      IndexRebuildRegistry.begin(rebuilding);
      assertEquals(Set.of(), indexing.updatePermissionProjections(
          List.of(granted(indexing, T1), granted(indexing, T2), granted(indexing, T3))));
      assertEquals(Set.of(T1, T2, T3), IndexRebuildRegistry.liveTouched(), "the rebuild must write none of them back");
      IndexRebuildRegistry.end(rebuilding);
    }

    for (String index : List.of(live, rebuilding)) {
      Map<String, ObjectNode> documents = openSearch.index(index).documents;
      assertEquals(Set.of(T1, T2, T3), documents.keySet(), index);
      for (String id : List.of(T1, T2, T3)) {
        assertEquals(VIEWER_GRANT, documents.get(id).path("groups").get(0).asText(), index + " " + id);
      }
    }
    assertTrue(openSearch.index(live).documents.get(T2).has("infoFields"), "a patch keeps the indexed content");
    assertTrue(openSearch.index(rebuilding).documents.get(T1).has("infoFields"), "a patch keeps the indexed content");
    assertEquals("whole", openSearch.index(live).documents.get(T3).path("summaryText").asText());
    assertEquals("whole", openSearch.index(rebuilding).documents.get(T2).path("summaryText").asText(),
        "an index without the resource gets all of it, not a bare patch");
    assertEquals("whole", openSearch.index(rebuilding).documents.get(T3).path("summaryText").asText());
  }

  /**
   * A permission change can race a delete: the projection read the resource from the graph, the delete
   * removed the node and then the document, and the projection found no document to patch. Writing the
   * whole document back would leave a deleted resource searchable, counted and paged over, so the
   * projection reads the graph again after the write and removes what it wrote, in both indices.
   */
  @Test
  void aPermissionChangeRacingADeleteLeavesNoDocumentBehind() throws Exception {
    String live = alias + "-2026-01-01t000000";
    String rebuilding = alias + "-2026-02-01t000000";
    management.createSearchIndex(live);
    management.addAlias(live, alias);
    management.createSearchIndex(rebuilding);
    new ElasticsearchIndexingWorker(live, client).addToIndex(withContent(T1), T1);
    NodeIndexingService indexing = spy(ElasticsearchServiceFactory.getInstance(config).nodeIndexingService());
    doAnswer(call -> whole(call.getArgument(0), call.getArgument(1)))
        .when(indexing).createIndexDocument(any(), any(), any(), any(), anyBoolean());

    CedarDataServices services = dataServices(List.of(), Set.of(T2, T3));
    try (var data = mockStatic(CedarDataServices.class)) {
      data.when(CedarDataServices::getInstance).thenReturn(services);
      IndexRebuildRegistry.begin(rebuilding);
      indexing.updatePermissionProjections(List.of(granted(indexing, T1), granted(indexing, T2)));
      FolderServerTemplate single = new FolderServerTemplate();
      single.setId(T3);
      indexing.updatePermissionProjection(single, grants(T3), null, null, indexing.documentState(T3));
      IndexRebuildRegistry.end(rebuilding);
    }

    for (String index : List.of(live, rebuilding)) {
      assertEquals(Set.of(T1), openSearch.index(index).documents.keySet(),
          index + ": only the resource the graph still holds may stay indexed");
    }
  }

  /**
   * The index being rebuilt can lack a resource the live index holds. A permission change then writes
   * the whole document into it, and a delete racing that change must not leave the document there,
   * where it would become searchable when the rebuilt index is promoted.
   */
  @Test
  void aPermissionChangeRacingADeleteLeavesNothingInTheIndexBeingRebuilt() throws Exception {
    String live = alias + "-2026-01-01t000000";
    String rebuilding = alias + "-2026-02-01t000000";
    management.createSearchIndex(live);
    management.addAlias(live, alias);
    management.createSearchIndex(rebuilding);
    ElasticsearchIndexingWorker liveWorker = new ElasticsearchIndexingWorker(live, client);
    for (String id : List.of(T1, T2, T3)) {
      liveWorker.addToIndex(withContent(id), id);
    }
    NodeIndexingService indexing = spy(ElasticsearchServiceFactory.getInstance(config).nodeIndexingService());
    doAnswer(call -> whole(call.getArgument(0), call.getArgument(1)))
        .when(indexing).createIndexDocument(any(), any(), any(), any(), anyBoolean());

    CedarDataServices services = dataServices(List.of(), Set.of(T2, T3));
    try (var data = mockStatic(CedarDataServices.class)) {
      data.when(CedarDataServices::getInstance).thenReturn(services);
      IndexRebuildRegistry.begin(rebuilding);
      indexing.updatePermissionProjections(List.of(granted(indexing, T1), granted(indexing, T2)));
      FolderServerTemplate single = new FolderServerTemplate();
      single.setId(T3);
      indexing.updatePermissionProjection(single, grants(T3), null, null, indexing.documentState(T3));
      IndexRebuildRegistry.end(rebuilding);
    }

    assertEquals(Set.of(T1), openSearch.index(rebuilding).documents.keySet(),
        "only the resource the graph still holds may be written into the index being rebuilt");
    assertEquals("whole", openSearch.index(rebuilding).documents.get(T1).path("summaryText").asText());
  }

  /**
   * One resource's permission change takes the same care as a batch. The search permission executor
   * sends single changes this way, and a resource the index lacks would otherwise stay unsearchable
   * after the change that should have made it visible.
   */
  @Test
  void aSinglePermissionChangeDuringARebuildReachesBothIndices() throws Exception {
    String live = alias + "-2026-01-01t000000";
    String rebuilding = alias + "-2026-02-01t000000";
    management.createSearchIndex(live);
    management.addAlias(live, alias);
    management.createSearchIndex(rebuilding);
    new ElasticsearchIndexingWorker(live, client).addToIndex(withContent(T1), T1);
    NodeIndexingService indexing = spy(ElasticsearchServiceFactory.getInstance(config).nodeIndexingService());
    doAnswer(call -> whole(call.getArgument(0), call.getArgument(1)))
        .when(indexing).createIndexDocument(any(), any(), any(), any(), anyBoolean());

    CedarDataServices services = dataServices(List.of());

    try (var data = mockStatic(CedarDataServices.class)) {
      data.when(CedarDataServices::getInstance).thenReturn(services);
      IndexRebuildRegistry.begin(rebuilding);
      for (String id : List.of(T1, T2)) {
        FolderServerTemplate template = new FolderServerTemplate();
        template.setId(id);
        assertFalse(indexing.updatePermissionProjection(template, grants(id), null, null, indexing.documentState(id)));
      }
      assertEquals(Set.of(T1, T2), IndexRebuildRegistry.liveTouched(), "the rebuild must write neither back");
      IndexRebuildRegistry.end(rebuilding);
    }

    for (String index : List.of(live, rebuilding)) {
      Map<String, ObjectNode> documents = openSearch.index(index).documents;
      assertEquals(Set.of(T1, T2), documents.keySet(), index);
      for (String id : List.of(T1, T2)) {
        assertEquals(VIEWER_GRANT, documents.get(id).path("groups").get(0).asText(), index + " " + id);
      }
    }
    assertTrue(openSearch.index(live).documents.get(T1).has("infoFields"), "a patch keeps the indexed content");
    assertEquals("whole", openSearch.index(live).documents.get(T2).path("summaryText").asText(),
        "a resource the index lacks is indexed whole");
    assertEquals("whole", openSearch.index(rebuilding).documents.get(T1).path("summaryText").asText(),
        "an index being filled without the resource gets all of it, not a bare patch");
  }

  /**
   * Without force, a rebuild compares the identifiers the graph holds with those the index holds, and
   * replaces the index only when they differ.
   */
  @Test
  void anUnforcedRebuildReplacesTheIndexOnlyWhenItDiffersFromTheGraph() throws Exception {
    String current = alias + "-2026-01-01t000000";
    management.createSearchIndex(current);
    management.addAlias(current, alias);
    ElasticsearchIndexingWorker worker = new ElasticsearchIndexingWorker(current, client);
    worker.addToIndex(document(F1), F1);
    worker.addToIndex(document(F2), F2);
    CedarDataServices services = dataServices(List.of(folder(F1, "First"), folder(F2, "Second")));

    try (var data = mockStatic(CedarDataServices.class)) {
      data.when(CedarDataServices::getInstance).thenReturn(services);
      new RegenerateSearchIndexTask(config).regenerateSearchIndex(false, null);
      assertEquals(Set.of(current), openSearch.indexNames(), "an index that matches the graph is kept");

      openSearch.index(current).documents.remove(F2);
      new RegenerateSearchIndexTask(config).regenerateSearchIndex(false, null);
    }

    Set<String> names = openSearch.indexNames();
    assertEquals(1, names.size());
    String promoted = names.iterator().next();
    assertNotEquals(current, promoted, "an index missing a resource is replaced");
    assertEquals(Set.of(alias), openSearch.index(promoted).aliases);
    assertEquals(Set.of(F1, F2), openSearch.index(promoted).documents.keySet());
  }

  /**
   * A rebuild reads its work list before it writes, so a resource saved after that has a newer document
   * than the rebuild's copy. The save is mirrored into the new index, and the rebuild leaves that
   * resource alone rather than overwriting it with the version it started with.
   */
  @Test
  void aRebuildPromotesEveryResourceAndKeepsASaveMadeWhileItRan() throws Exception {
    String old = alias + "-2026-01-01t000000";
    management.createSearchIndex(old);
    management.addAlias(old, alias);
    CedarDataServices services = dataServices(List.of(folder(F1, "First"), folder(F2, "Second")));
    IndexingProgress progress = spy(new IndexingProgress());
    // The save lands after the rebuild has created its index and before it writes anything there.
    doAnswer(call -> {
      save(services, folder(F2, "Second, renamed"));
      return call.callRealMethod();
    }).when(progress).setTotalByType(any());

    try (var data = mockStatic(CedarDataServices.class)) {
      data.when(CedarDataServices::getInstance).thenReturn(services);
      new RegenerateSearchIndexTask(config).regenerateSearchIndex(true, null, progress);
    }

    Set<String> names = openSearch.indexNames();
    assertEquals(1, names.size(), "the old index is deleted once the new one is promoted");
    String promoted = names.iterator().next();
    assertNotEquals(old, promoted);
    assertEquals(Set.of(alias), openSearch.index(promoted).aliases);
    Map<String, ObjectNode> documents = openSearch.index(promoted).documents;
    assertEquals(Set.of(F1, F2), documents.keySet());
    assertEquals("First", documents.get(F1).path("summaryText").asText());
    assertEquals("Second, renamed", documents.get(F2).path("summaryText").asText(),
        "the rebuild's older copy must not replace the save");
    assertEquals(IndexingPhase.DONE, progress.getPhase());
    assertTrue(IndexRebuildRegistry.inProgressIndex().isEmpty(), "mirroring stops when the rebuild ends");
  }

  @Test
  void aCreateBehindTheEnumerationCursorIsMirroredBeforeTheScanEnds() throws Exception {
    String old = alias + "-2026-01-01t000000";
    management.createSearchIndex(old);
    management.addAlias(old, alias);
    CedarDataServices services = dataServices(List.of(folder(F1, "First"), folder(F2, "Second")));
    String created = "https://repo.metadatacenter.orgx/folders/f-0";
    var folders = services.getFolderServiceSession(null);
    doAnswer(call -> {
      String after = call.getArgument(0);
      if (after.isEmpty()) return List.of(folder(F1, "First"));
      if (after.equals(F1)) {
        assertTrue(IndexRebuildRegistry.inProgressIndex().isPresent(), "mirroring starts before enumeration");
        save(services, folder(created, "Created during scan"));
        return List.of(folder(F2, "Second"));
      }
      return List.of();
    }).when(folders).findAllNodesAfter(any(), anyInt());
    try (var data = mockStatic(CedarDataServices.class)) {
      data.when(CedarDataServices::getInstance).thenReturn(services);
      new RegenerateSearchIndexTask(config).regenerateSearchIndex(true, null);
    }
    var documents = openSearch.index(openSearch.indexNames().iterator().next()).documents;
    assertEquals(Set.of(created, F1, F2), documents.keySet());
    assertEquals("Created during scan", documents.get(created).path("summaryText").asText());
  }

  @Test
  void savesAndDeletesAfterABatchStartsSurviveItsBulkWrite() throws Exception {
    String old = alias + "-2026-01-01t000000";
    management.createSearchIndex(old);
    management.addAlias(old, alias);
    CedarDataServices services = dataServices(List.of(folder(F1, "First"), folder(F2, "Second")));
    IndexingProgress progress = spy(new IndexingProgress());
    var changed = new java.util.concurrent.atomic.AtomicBoolean();
    doAnswer(call -> {
      if (changed.compareAndSet(false, true)) {
        var live = ElasticsearchServiceFactory.getInstance(config).nodeIndexingService();
        save(services, folder(F1, "Renamed while batch was building"));
        live.removeDocumentFromIndex(org.metadatacenter.id.CedarFolderId.build(F2));
      }
      return call.callRealMethod();
    }).when(progress).advance(CedarResourceType.FOLDER);
    try (var data = mockStatic(CedarDataServices.class)) {
      data.when(CedarDataServices::getInstance).thenReturn(services);
      new RegenerateSearchIndexTask(config).regenerateSearchIndex(true, null, progress);
    }
    var documents = openSearch.index(openSearch.indexNames().iterator().next()).documents;
    assertEquals(Set.of(F1), documents.keySet(), "the bulk must not resurrect a deleted resource");
    assertEquals("Renamed while batch was building", documents.get(F1).path("summaryText").asText(),
        "a create conflict must preserve the live save and still allow promotion");
  }

  @Test
  void aMoveAndRevocationAfterGraphFactsAreReadSurviveTheBatch() throws Exception {
    String old = alias + "-2026-01-01t000000";
    management.createSearchIndex(old);
    management.addAlias(old, alias);
    CedarDataServices services = dataServices(List.of(folder(F1, "First")));
    var folders = services.getFolderServiceSession(null);
    when(folders.findAncestorFolderIds(any())).thenReturn(Map.of(F1, List.of("root", "old-parent")));
    IndexingProgress progress = spy(new IndexingProgress());
    doAnswer(call -> {
      // advance runs after this document's worker has completed, before its bulk is written.
      var moved = folder(F1, "First");
      when(folders.findNodePathExtract(any())).thenReturn(List.of(
          FolderServerResourceExtract.fromNode(folder(F2, "New parent")),
          FolderServerResourceExtract.fromNode(moved)));
      var revoked = new CedarNodeMaterializedPermissions(moved.getResourceId(), NodeSharePermission.NONE);
      var live = ElasticsearchServiceFactory.getInstance(config).nodeIndexingService();
      live.updatePermissionProjection(moved, revoked, null, null, live.documentState(F1));
      return call.callRealMethod();
    }).when(progress).advance(CedarResourceType.FOLDER);
    try (var data = mockStatic(CedarDataServices.class)) {
      data.when(CedarDataServices::getInstance).thenReturn(services);
      save(services, folder(F1, "First"));
      new RegenerateSearchIndexTask(config).regenerateSearchIndex(true, null, progress);
    }
    var documents = openSearch.index(openSearch.indexNames().iterator().next()).documents;
    assertEquals(Set.of(F1), documents.keySet());
    assertEquals(F2, documents.get(F1).path("info").path("parentFolderId").asText(),
        "the batch must not restore the parent it read before the move");
    assertTrue(documents.get(F1).path("groups").isEmpty(),
        "the batch must not restore the grant it read before revocation");
  }

  /**
   * Documents are built on several workers at once and written a batch at a time, so a work list
   * longer than one batch exercises both: every resource must arrive exactly once, under its own name,
   * and the progress must count each of them.
   */
  @Test
  void aRebuildAcrossSeveralBatchesIndexesEveryResourceOnce() throws Exception {
    String old = alias + "-2026-01-01t000000";
    management.createSearchIndex(old);
    management.addAlias(old, alias);
    List<FileSystemResource> graph = new ArrayList<>();
    for (int i = 0; i < 2_500; i++) {
      graph.add(folder("https://repo.metadatacenter.orgx/folders/many-" + i, "Folder " + i));
    }
    IndexingProgress progress = spy(new IndexingProgress());
    CedarDataServices services = dataServices(graph);

    try (var data = mockStatic(CedarDataServices.class)) {
      data.when(CedarDataServices::getInstance).thenReturn(services);
      new RegenerateSearchIndexTask(config).regenerateSearchIndex(true, null, progress);
    }

    Map<String, ObjectNode> documents = openSearch.index(openSearch.indexNames().iterator().next()).documents;
    assertEquals(2_500, documents.size());
    for (int i = 0; i < 2_500; i++) {
      assertEquals("Folder " + i,
          documents.get("https://repo.metadatacenter.orgx/folders/many-" + i).path("summaryText").asText());
    }
    // Each phase restarts the count, so the indexing phase is counted as it advances.
    verify(progress, times(2_500)).advance(CedarResourceType.FOLDER);
    verify(services.getResourcePermissionServiceSession(null), times(3)).getResourceMaterializedPermissions(any());
    verify(services.getResourcePermissionServiceSession(null), org.mockito.Mockito.never())
        .getResourceMaterializedPermission(any(FileSystemResource.class));
    verify(services.getFolderServiceSession(null), org.mockito.Mockito.never()).findParentFolderIds(any());
    verify(services.getFolderServiceSession(null), times(3)).findAncestorFolderIds(any());
    verify(services.getFolderServiceSession(null), times(3)).findResourcesOpenThroughAFolder(any());
    verify(services.getFolderServiceSession(null), org.mockito.Mockito.never()).findNodePathExtract(any());
  }

  /**
   * A rebuild reads the folders above each resource, and which resources an open folder exposes, once a batch, and
   * writes both into each document beside the parent it read the same way.
   */
  @Test
  void aRebuildRecordsTheFoldersAboveEachResourceAndWhetherOneIsOpen() throws Exception {
    String old = alias + "-2026-01-01t000000";
    management.createSearchIndex(old);
    management.addAlias(old, alias);
    CedarDataServices services = dataServices(List.of(folder(F1, "First"), folder(F2, "Second")));
    var folders = services.getFolderServiceSession(null);
    when(folders.findAncestorFolderIds(any())).thenReturn(Map.of(F1, List.of("root", "parent"), F2, List.of("root")));
    when(folders.findResourcesOpenThroughAFolder(any())).thenReturn(Set.of(F1));

    try (var data = mockStatic(CedarDataServices.class)) {
      data.when(CedarDataServices::getInstance).thenReturn(services);
      new RegenerateSearchIndexTask(config).regenerateSearchIndex(true, null);
    }

    var documents = openSearch.index(openSearch.indexNames().iterator().next()).documents;
    assertEquals("[\"root\",\"parent\"]", documents.get(F1).path("ancestorFolderIds").toString());
    assertTrue(documents.get(F1).path("isOpenEffective").booleanValue());
    assertEquals("parent", documents.get(F1).path("info").path("parentFolderId").asText());
    assertEquals("[\"root\"]", documents.get(F2).path("ancestorFolderIds").toString());
    assertFalse(documents.get(F2).path("isOpenEffective").booleanValue());
    assertFalse(documents.get(F2).has("versionKey"), "a folder has no version");
  }

  /**
   * A graph artifact whose document the artifact server does not hold is left out of the rebuilt index,
   * and the index is still promoted. Otherwise every rebuild recreated a search entry for an artifact
   * nothing can read.
   */
  @Test
  void aRebuildLeavesOutAnArtifactWhoseDocumentIsGone() throws Exception {
    String old = alias + "-2026-01-01t000000";
    management.createSearchIndex(old);
    management.addAlias(old, alias);
    FolderServerTemplate gone = new FolderServerTemplate();
    gone.setId(T1);
    gone.setName("Gone");
    CedarDataServices services = dataServices(List.of(folder(F1, "First"), gone));

    try (var data = mockStatic(CedarDataServices.class);
         var extraction = mockConstruction(ExtractionUtils.class, (utils, context) ->
             when(utils.getArtifactById(any(), any(), any())).thenReturn(Optional.empty()))) {
      data.when(CedarDataServices::getInstance).thenReturn(services);
      new RegenerateSearchIndexTask(config).regenerateSearchIndex(true, null);
    }

    Set<String> names = openSearch.indexNames();
    assertEquals(1, names.size(), "the rebuilt index is promoted");
    assertEquals(Set.of(F1), openSearch.index(names.iterator().next()).documents.keySet());
  }

  /** A failed graph-fact batch stops the rebuild, names its cause, and promotes nothing. */
  @Test
  void aFailedGraphFactBatchFailsTheRebuildAndNamesItsCause() throws Exception {
    String old = alias + "-2026-01-01t000000";
    management.createSearchIndex(old);
    management.addAlias(old, alias);
    List<FileSystemResource> graph = new ArrayList<>();
    for (int i = 0; i < 1_500; i++) {
      graph.add(folder("https://repo.metadatacenter.orgx/folders/many-" + i, "Folder " + i));
    }
    String broken = "https://repo.metadatacenter.orgx/folders/many-1234";
    CedarDataServices services = dataServices(graph);
    ResourcePermissionServiceSession permissions = services.getResourcePermissionServiceSession(null);
    doAnswer(call -> {
      Map<String, CedarNodeMaterializedPermissions> facts = new HashMap<>();
      for (CedarFilesystemResourceId id : call.<List<CedarFilesystemResourceId>>getArgument(0)) {
        if (id.getId().equals(broken)) throw new IllegalStateException("the graph refused " + broken);
        facts.put(id.getId(), grants(id.getId()));
      }
      return facts;
    }).when(permissions).getResourceMaterializedPermissions(any());

    CedarProcessingException failure;
    try (var data = mockStatic(CedarDataServices.class)) {
      data.when(CedarDataServices::getInstance).thenReturn(services);
      failure = assertThrows(CedarProcessingException.class,
          () -> new RegenerateSearchIndexTask(config).regenerateSearchIndex(true, null, new IndexingProgress()));
    }

    StringBuilder chain = new StringBuilder();
    for (Throwable t = failure; t != null; t = t.getCause()) {
      chain.append(t.getMessage()).append('\n');
    }
    assertTrue(chain.toString().contains(broken), chain.toString());
    assertTrue(chain.toString().contains("the graph refused"), chain.toString());
    assertEquals(Set.of(alias), openSearch.index(old).aliases, "the old index keeps the alias");
    assertTrue(IndexRebuildRegistry.inProgressIndex().isEmpty(), "mirroring stops when the rebuild ends");
  }

  @Test
  void refusalsAndAnUnreachableClusterAreReported() throws Exception {
    management.createSearchIndex("cedar-search-a");
    openSearch.acknowledge = false;
    assertThrows(CedarProcessingException.class, () -> management.createSearchIndex("cedar-search-b"));
    assertThrows(CedarProcessingException.class, () -> management.addAlias("cedar-search-a", alias));
    assertThrows(CedarProcessingException.class, () -> management.replaceAlias("cedar-search-a", alias));
    assertThrows(CedarProcessingException.class, () -> management.deleteAlias("cedar-search-a", alias));
    assertThrows(CedarProcessingException.class, () -> management.deleteIndex("cedar-search-a"));
    openSearch.acknowledge = true;
    // An unacknowledged change may still have been applied, as here, where the index was created regardless.
    assertTrue(management.deleteIndex("cedar-search-b"));
    assertThrows(CedarProcessingException.class, () -> management.deleteIndex("cedar-search-b"),
        "deleting an index that is not there is reported");

    openSearch.close();
    assertThrows(CedarProcessingException.class, management::verifyConnectivity);
    assertFalse(management.indexExists("cedar-search-a"), "an unreachable cluster reads as no index");
    assertEquals(List.of(), management.getAllIndices());
    assertThrows(CedarProcessingException.class, () -> management.refreshIndex("cedar-search-a"));
    assertThrows(CedarProcessingException.class, () -> management.countDocuments("cedar-search-a"));
    assertThrows(CedarProcessingException.class, () -> management.createSearchIndex("cedar-search-c"));
    assertThrows(CedarProcessingException.class, () -> management.addAlias("cedar-search-a", alias));
    assertThrows(CedarProcessingException.class, () -> management.deleteAlias("cedar-search-a", alias));
  }

  private static ObjectNode document(String cid) {
    ObjectNode document = JsonMapper.STRICT_MAPPER.createObjectNode().put("cid", cid);
    document.putObject("info").put("name", cid.substring(cid.lastIndexOf('/') + 1));
    return document;
  }

  /** A document as a full indexing left it, with extracted content that no permission change may touch. */
  private static ObjectNode withContent(String cid) {
    ObjectNode document = document(cid);
    document.putArray("infoFields").addObject().put("fieldName", "Study title");
    document.putArray("groups");
    return document;
  }

  /** The whole document a stubbed extraction builds, carrying the permissions it was given. */
  private static IndexingDocumentDocument whole(FileSystemResource resource,
                                                CedarNodeMaterializedPermissions permissions) {
    IndexingDocumentDocument document = new IndexingDocumentDocument(resource.getId());
    document.setSummaryText("whole");
    document.setMaterializedPermissions(permissions);
    return document;
  }

  /** Stores a folder in the graph and then indexes it, as a request that creates or renames one does. */
  private void save(CedarDataServices services, FolderServerFolder folder) throws CedarProcessingException {
    FolderServiceSession folders = services.getFolderServiceSession(null);
    org.mockito.Mockito.doReturn(folder).when(folders).findResourceById(folder.getResourceId());
    ElasticsearchServiceFactory.getInstance(config).nodeIndexingService().indexDocument(folder, null);
  }

  private static NodeIndexingService.PermissionProjection granted(NodeIndexingService indexing, String id)
      throws CedarProcessingException {
    FolderServerTemplate template = new FolderServerTemplate();
    template.setId(id);
    ObjectNode patch = JsonMapper.STRICT_MAPPER.createObjectNode();
    patch.putArray("groups").add(VIEWER_GRANT);
    return new NodeIndexingService.PermissionProjection(template, grants(id), null, null, patch, indexing.documentState(id));
  }

  private static CedarNodeMaterializedPermissions grants(String id) {
    CedarNodeMaterializedPermissions permissions =
        new CedarNodeMaterializedPermissions(CedarTemplateId.build(id), NodeSharePermission.NONE);
    permissions.setGroupRole(GROUP, ResourceRole.VIEWER);
    return permissions;
  }

  private static FolderServerFolder folder(String id, String name) {
    FolderServerFolder folder = new FolderServerFolder();
    folder.setId(id);
    folder.setName(name);
    return folder;
  }

  /** The graph a rebuild reads: these resources on one page, each shared with the test group. */
  private static CedarDataServices dataServices(List<FileSystemResource> graph) {
    return dataServices(graph, Set.of());
  }

  /** Every resource exists in the graph except those named as deleted. */
  private static CedarDataServices dataServices(List<FileSystemResource> graph, Set<String> deleted) {
    FolderServiceSession folders = mock(FolderServiceSession.class);
    when(folders.findResourceById(any())).thenAnswer(call -> {
      CedarFilesystemResourceId id = call.getArgument(0);
      if (deleted.contains(id.getId())) return null;
      FolderServerTemplate stored = new FolderServerTemplate();
      stored.setId(id.getId());
      return stored;
    });
    when(folders.findAllNodesAfter(any(), anyInt())).thenAnswer(call -> graph.stream()
        .filter(resource -> resource.getId().compareTo(call.<String>getArgument(0)) > 0)
        .sorted(java.util.Comparator.comparing(FileSystemResource::getId))
        .limit(call.<Integer>getArgument(1)).toList());
    when(folders.findAllNodesCount()).thenReturn((long) graph.size());
    ResourcePermissionServiceSession permissions = mock(ResourcePermissionServiceSession.class);
    when(permissions.getResourceMaterializedPermission(any(CedarFilesystemResourceId.class)))
        .thenAnswer(call -> grants(call.<CedarFilesystemResourceId>getArgument(0).getId()));
    when(permissions.getResourceMaterializedPermission(any(FileSystemResource.class)))
        .thenAnswer(call -> grants(call.<FileSystemResource>getArgument(0).getId()));
    when(permissions.getResourceMaterializedPermissions(any())).thenAnswer(call -> {
      Map<String, CedarNodeMaterializedPermissions> facts = new HashMap<>();
      for (CedarFilesystemResourceId id : call.<List<CedarFilesystemResourceId>>getArgument(0)) {
        if (!deleted.contains(id.getId())) facts.put(id.getId(), grants(id.getId()));
      }
      return facts;
    });
    CedarDataServices services = mock(CedarDataServices.class);
    when(services.getFolderServiceSession(any())).thenReturn(folders);
    when(services.getResourcePermissionServiceSession(any())).thenReturn(permissions);
    when(services.getCategoryServiceSession(any())).thenReturn(mock(CategoryServiceSession.class));
    return services;
  }
}
