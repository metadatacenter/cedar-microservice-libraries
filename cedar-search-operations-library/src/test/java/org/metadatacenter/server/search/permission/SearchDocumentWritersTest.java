package org.metadatacenter.server.search.permission;

import com.fasterxml.jackson.databind.JsonNode;
import org.apache.http.HttpHost;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.id.CedarFilesystemResourceId;
import org.metadatacenter.id.CedarUntypedFilesystemResourceId;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.search.IndexingDocumentDocument;
import org.metadatacenter.server.CategoryServiceSession;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.ResourcePermissionServiceSession;
import org.metadatacenter.server.search.SearchPermissionQueueEvent;
import org.metadatacenter.server.search.SearchPermissionQueueEventType;
import org.metadatacenter.server.search.elasticsearch.FakeOpenSearch;
import org.metadatacenter.server.search.elasticsearch.service.ElasticsearchManagementService;
import org.metadatacenter.server.search.elasticsearch.service.ElasticsearchServiceFactory;
import org.metadatacenter.server.search.elasticsearch.service.NodeIndexingService;
import org.metadatacenter.server.search.elasticsearch.service.NodeSearchingService;
import org.metadatacenter.server.search.util.InMemoryIndexRebuildStore;
import org.metadatacenter.server.search.util.IndexRebuildRegistry;
import org.metadatacenter.server.search.util.IndexUtils;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedPermissions;
import org.metadatacenter.server.security.model.auth.NodeSharePermission;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.mockito.MockedStatic;
import org.mockito.invocation.InvocationOnMock;
import org.opensearch.client.RestClient;
import org.opensearch.client.RestHighLevelClient;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * Two processes write a resource's search document. The resource server writes all of it when the artifact changes,
 * and the worker writes the permissions, the name and the place when a permission or a location changes. Each reads
 * the graph and then writes, so the other's write can land in between. Whichever finishes last, the document has to end
 * up describing the graph as it is.
 *
 * <p>The graph here is a map the test changes. A change can be made to land at a chosen moment, when a writer has read
 * the name and is reading the permissions, or has read both and is building its document.</p>
 */
@Tag("integration")
class SearchDocumentWritersTest {

  private static final String T1 = "https://repo.metadatacenter.orgx/templates/t-1";
  private static final String T2 = "https://repo.metadatacenter.orgx/templates/t-2";
  private static final String F1 = "https://repo.metadatacenter.orgx/folders/f-1";
  private static final String GROUP = "https://metadatacenter.org/groups/g-1";
  private static final String VIEWER_GRANT = CedarNodeMaterializedPermissions.getKey(GROUP, ResourceRole.VIEWER);
  private static final Runnable NOTHING = () -> {
  };

  private final Map<String, String> names = new ConcurrentHashMap<>();
  private final Map<String, Boolean> shared = new ConcurrentHashMap<>();
  /** What happens while a writer reads the permissions, having read the name. Runs once. */
  private volatile Runnable duringPermissionRead = NOTHING;
  /** What happens while a writer builds a whole document, having read name and permissions. Runs once. */
  private volatile Runnable duringBuild = NOTHING;

  private final ThreadLocal<Boolean> hasDataServices = ThreadLocal.withInitial(() -> false);

  private FakeOpenSearch openSearch;
  private CedarConfig config;
  private RestHighLevelClient client;
  private ElasticsearchManagementService management;
  private String live;
  private NodeIndexingService indexing;
  private SearchPermissionExecutorService worker;
  private MockedStatic<CedarDataServices> dataServices;

  @BeforeEach
  void start() throws Exception {
    openSearch = new FakeOpenSearch();
    Map<String, String> environment = new HashMap<>(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE));
    environment.put("CEDAR_OPENSEARCH_HOST", "127.0.0.1");
    environment.put("CEDAR_OPENSEARCH_REST_PORT", String.valueOf(openSearch.port()));
    config = CedarConfig.buildForEnvironment(environment);
    client = new RestHighLevelClient(RestClient.builder(new HttpHost("127.0.0.1", openSearch.port(), "http")));
    management = new ElasticsearchManagementService(config.getElasticsearchConfig(), config);
    String alias = config.getElasticsearchConfig().getIndexes().getSearchIndex().getName();
    live = alias + "-2026-01-01t000000";
    management.createSearchIndex(live);
    management.addAlias(live, alias);
    IndexRebuildRegistry.install(new InMemoryIndexRebuildStore());

    FolderServiceSession folders = mock(FolderServiceSession.class);
    when(folders.findResourceById(any())).thenAnswer(call -> stored(call.<CedarFilesystemResourceId>getArgument(0).getId()));
    ResourcePermissionServiceSession permissions = mock(ResourcePermissionServiceSession.class);
    when(permissions.getResourceMaterializedPermission(any(CedarFilesystemResourceId.class)))
        .thenAnswer(call -> grants(call.<CedarFilesystemResourceId>getArgument(0)));
    when(permissions.getResourceMaterializedPermission(any(FileSystemResource.class)))
        .thenAnswer(call -> grants(call.<FileSystemResource>getArgument(0).getResourceId()));
    CategoryServiceSession categories = mock(CategoryServiceSession.class);
    CedarDataServices services = mock(CedarDataServices.class);
    when(services.getFolderServiceSession(any())).thenReturn(folders);
    when(services.getResourcePermissionServiceSession(any())).thenReturn(permissions);
    when(services.getCategoryServiceSession(any())).thenReturn(categories);
    indexing = spy(ElasticsearchServiceFactory.getInstance(config).nodeIndexingService());
    // The content comes from the artifact server, which this test does not run.
    doAnswer(call -> {
      FileSystemResource resource = call.getArgument(0);
      IndexingDocumentDocument document = new IndexingDocumentDocument(resource.getId());
      document.setSummaryText(resource.getName());
      document.setMaterializedPermissions(call.getArgument(1));
      runOnce(duringBuild, () -> duringBuild = NOTHING);
      return document;
    }).when(indexing).createIndexDocument(any(), any(), any(), any(), anyBoolean());
    worker = new SearchPermissionExecutorService(mock(IndexUtils.class), mock(NodeSearchingService.class), indexing,
        folders, permissions, categories, null);
    // The worker projects a batch on threads of its own, and a static mock holds for the thread that made it.
    doAnswer(call -> withDataServices(services, call)).when(indexing)
        .preparePermissionProjection(any(), any(), any(), any(), any());
    doAnswer(call -> withDataServices(services, call)).when(indexing)
        .updatePermissionProjection(any(), any(), any(), any(), any());
    doAnswer(call -> withDataServices(services, call)).when(indexing).updatePermissionProjections(any());
    doAnswer(call -> withDataServices(services, call)).when(indexing).indexDocument(any(), any());
    dataServices = mockStatic(CedarDataServices.class);
    dataServices.when(CedarDataServices::getInstance).thenReturn(services);
    hasDataServices.set(true);
  }

  @AfterEach
  void stop() throws Exception {
    dataServices.close();
    worker.close();
    client.close();
    management.closeClient();
    openSearch.close();
    IndexRebuildRegistry.install(new InMemoryIndexRebuildStore());
  }

  /**
   * The worker has read the old name when the rename is committed and indexed. Its write used to put the old name back,
   * and nothing was left to correct it.
   */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aRenameDuringAPermissionChangeKeepsTheNewName(boolean inABatch) throws Exception {
    create(T1, "Old name");
    create(T2, "Neighbour");
    shared.put(T1, true);
    duringPermissionRead = () -> rename(T1, "New name");

    worker.handleEvents(inABatch ? List.of(changed(T1), changed(T2)) : List.of(changed(T1)));

    assertEquals("New name", document(T1).path("summaryText").asText());
    assertEquals(VIEWER_GRANT, document(T1).path("groups").path(0).asText(), "the permission change is applied too");
    assertEquals("Neighbour", document(T2).path("summaryText").asText());
  }

  /** The other way round: the resource server has read the old permissions when the worker applies the new ones. */
  @Test
  void aPermissionChangeDuringARenameKeepsTheNewPermissions() throws Exception {
    shared.put(T1, true);
    create(T1, "Old name");
    assertEquals(VIEWER_GRANT, document(T1).path("groups").path(0).asText());
    duringBuild = () -> {
      shared.remove(T1);
      apply(changed(T1));
    };

    rename(T1, "New name");

    assertTrue(document(T1).path("groups").isEmpty(), "a revoked grant must not come back");
    assertEquals("New name", document(T1).path("summaryText").asText());
  }

  /** The document does not exist yet, so both writers start from its absence and only one may create it. */
  @Test
  void aPermissionChangeWhileAnArtifactIsFirstIndexedIsKept() throws Exception {
    names.put(T1, "Created");
    duringBuild = () -> {
      shared.put(T1, true);
      apply(changed(T1));
    };

    indexing.indexDocument(stored(T1), null);

    assertEquals(VIEWER_GRANT, document(T1).path("groups").path(0).asText());
    assertEquals("Created", document(T1).path("summaryText").asText());
  }

  /** Nothing queues a further projection of a folder, so indexing one reads its name from the graph each time. */
  @Test
  void aFolderRenamedTwiceAtOnceKeepsTheLaterName() throws Exception {
    create(F1, "First");
    FileSystemResource renamed = folder(F1, "Second");
    names.put(F1, "Second");
    duringPermissionRead = () -> rename(F1, "Third");

    indexing.indexDocument(renamed, null);

    assertEquals("Third", document(F1).path("summaryText").asText());
  }

  @Test
  void aFolderDeletedWhileItIsIndexedLeavesNoDocument() throws Exception {
    create(F1, "First");
    FileSystemResource renamed = folder(F1, "Second");
    duringPermissionRead = () -> {
      names.remove(F1);
      apply(changed(F1));
    };

    indexing.indexDocument(renamed, null);

    assertFalse(openSearch.index(live).documents.containsKey(F1));
  }

  /** The worker creates and removes the document of a folder whose request could not reach the index. */
  @Test
  void theEventOfAFolderChangeCreatesReplacesAndRemovesItsDocument() throws Exception {
    names.put(F1, "First");
    apply(changed(F1));
    assertEquals("First", document(F1).path("summaryText").asText());

    names.put(F1, "Second");
    apply(changed(F1));
    assertEquals("Second", document(F1).path("summaryText").asText());

    names.remove(F1);
    apply(changed(F1));
    assertFalse(openSearch.index(live).documents.containsKey(F1));
  }

  /** The rebuild starts after the writer looked for one, so the new index would be promoted without the change. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aRebuildThatStartsDuringAPermissionChangeReceivesIt(boolean inABatch) throws Exception {
    create(T1, "One");
    create(T2, "Two");
    shared.put(T1, true);
    String rebuilding = live.replace("-01-01t", "-02-01t");
    duringPermissionRead = () -> {
      try {
        management.createSearchIndex(rebuilding);
      } catch (CedarProcessingException e) {
        throw new IllegalStateException(e);
      }
      IndexRebuildRegistry.begin(rebuilding);
    };

    worker.handleEvents(inABatch ? List.of(changed(T1), changed(T2)) : List.of(changed(T1)));

    assertEquals(VIEWER_GRANT, openSearch.index(rebuilding).documents.get(T1).path("groups").path(0).asText());
    assertEquals(VIEWER_GRANT, document(T1).path("groups").path(0).asText());
    assertTrue(IndexRebuildRegistry.liveTouched().contains(T1), "the rebuild must not overwrite it");
  }

  /** A document that changes on every attempt is reported, so that the durable work behind it is kept. */
  @Test
  void aDocumentThatNeverSettlesIsReported() throws Exception {
    create(T1, "Name 0");
    int[] renames = {0};
    Runnable again = new Runnable() {
      @Override
      public void run() {
        rename(T1, "Name " + ++renames[0]);
        duringPermissionRead = this;
      }
    };
    duringPermissionRead = again;

    CedarProcessingException failure = assertThrows(CedarProcessingException.class, () -> worker.handleEvent(changed(T1)));

    assertTrue(failure.getMessage().contains(T1), failure.getMessage());
    assertEquals(NodeIndexingService.MAX_ROUNDS, renames[0]);
    assertEquals("Name " + renames[0], document(T1).path("summaryText").asText());
  }

  @Test
  void anOutageIsToldFromAnIndexWithoutTheResource() throws Exception {
    assertTrue(worker.outage().isEmpty(), "an index that answers is no outage, whatever it holds");
    openSearch.close();
    assertTrue(worker.outage().isPresent());
  }

  private Object withDataServices(CedarDataServices services, InvocationOnMock call) throws Throwable {
    if (hasDataServices.get()) {
      return call.callRealMethod();
    }
    try (MockedStatic<CedarDataServices> data = mockStatic(CedarDataServices.class)) {
      data.when(CedarDataServices::getInstance).thenReturn(services);
      hasDataServices.set(true);
      return call.callRealMethod();
    } finally {
      hasDataServices.set(false);
    }
  }

  private void create(String id, String name) {
    rename(id, name);
  }

  /** What the resource server does for a create or a rename: commit it, then write the whole document. */
  private void rename(String id, String name) {
    names.put(id, name);
    try {
      indexing.indexDocument(stored(id), null);
    } catch (CedarProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  private void apply(SearchPermissionQueueEvent event) {
    try {
      worker.handleEvent(event);
    } catch (CedarProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  private static SearchPermissionQueueEvent changed(String id) {
    return new SearchPermissionQueueEvent(id, SearchPermissionQueueEventType.RESOURCE_PERMISSION_CHANGED);
  }

  private JsonNode document(String id) {
    return openSearch.index(live).documents.get(id);
  }

  private FileSystemResource stored(String id) {
    String name = names.get(id);
    if (name == null) {
      return null;
    }
    if (id.equals(F1)) {
      return folder(id, name);
    }
    FolderServerTemplate template = new FolderServerTemplate();
    template.setId(id);
    template.setName(name);
    return template;
  }

  private static FolderServerFolder folder(String id, String name) {
    FolderServerFolder folder = new FolderServerFolder();
    folder.setId(id);
    folder.setName(name);
    return folder;
  }

  /** The permissions as they are before anything else happens, which is what a writer that is overtaken holds. */
  private CedarNodeMaterializedPermissions grants(CedarFilesystemResourceId id) {
    CedarNodeMaterializedPermissions permissions = new CedarNodeMaterializedPermissions(
        CedarUntypedFilesystemResourceId.build(id.getId()), NodeSharePermission.NONE);
    if (shared.containsKey(id.getId())) {
      permissions.setGroupRole(GROUP, ResourceRole.VIEWER);
    }
    runOnce(duringPermissionRead, () -> duringPermissionRead = NOTHING);
    return permissions;
  }

  /** Clears the hook before running it, because what it does passes through the same moment again. */
  private static void runOnce(Runnable hook, Runnable clear) {
    clear.run();
    hook.run();
  }
}
