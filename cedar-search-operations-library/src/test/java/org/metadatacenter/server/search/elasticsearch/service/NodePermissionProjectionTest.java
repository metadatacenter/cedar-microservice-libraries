package org.metadatacenter.server.search.elasticsearch.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.basic.FolderServerInstance;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.model.folderserver.extract.FolderServerFolderExtract;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.model.folderserver.info.FolderServerNodeInfo;
import org.metadatacenter.search.IndexingDocumentDocument;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.search.elasticsearch.worker.ElasticsearchIndexingWorker.DocumentVersion;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedCategories;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedPermissions;
import org.metadatacenter.server.security.model.auth.NodeSharePermission;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.util.json.JsonMapper;
import org.opensearch.client.RequestOptions;
import org.opensearch.client.RestHighLevelClient;
import org.opensearch.client.core.CountRequest;
import org.opensearch.client.core.CountResponse;

import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class NodePermissionProjectionTest {

  private static final NodeIndexingService.DocumentState NOT_INDEXED =
      new NodeIndexingService.DocumentState(DocumentVersion.ABSENT, null);

  @Test
  void projectionUpdatesOnlyGraphFieldsAndExplicitlyClearsAbsentValues() throws Exception {
    var document = JsonMapper.STRICT_MAPPER.readValue("""
        {"cid":"resource-1", "summaryText":"name", "infoFields":[{"fieldName":"retained content"}],
         "computedEverybodyPermission":null}
        """, IndexingDocumentDocument.class);
    var patch = NodeIndexingService.permissionProjectionFields(document);
    assertFalse(patch.has("infoFields"), "permission work must not overwrite indexed artifact content");
    assertTrue(patch.has("computedEverybodyPermission"));
    assertTrue(patch.get("computedEverybodyPermission").isNull(), "revocation must clear a previous value");
    assertEquals("name", patch.get("summaryText").asText());
    assertEquals(11, patch.size());
    assertTrue(patch.has("directUsers"), "directUsers is a graph permission fact");
    assertTrue(patch.get("directUsers").isNull(), "revocation must clear a previous directUsers value");
    for (String content : List.of("infoFields", "possibleValues", "booleanTemplate", "booleanAnswers")) {
      assertFalse(patch.has(content), content + " is artifact content, which a permission projection keeps");
    }
    for (String graphFact : List.of("versionKey", "ancestorFolderIds", "isOpenEffective")) {
      assertTrue(patch.has(graphFact), graphFact + " comes from the graph, so a projection replaces it");
      assertTrue(patch.get(graphFact).isNull(), "an absent " + graphFact + " clears an earlier value");
    }
  }

  /**
   * A move or a change of a folder's openness reaches the documents beneath it as a permission projection, which
   * therefore carries the folders above the resource, whether one of them is open, and the version key.
   */
  @Test
  void aPermissionProjectionCarriesTheFoldersAboveItsOpenStateAndVersionKey() throws Exception {
    var config = mock(CedarConfig.class, RETURNS_DEEP_STUBS);
    when(config.getServers().getArtifact().getBase()).thenReturn("http://127.0.0.1:1");
    var client = mock(RestHighLevelClient.class);
    when(client.count(any(CountRequest.class), any(RequestOptions.class))).thenReturn(mock(CountResponse.class));
    FolderServerTemplate template = new FolderServerTemplate();
    template.setId("https://repo.metadatacenter.org/templates/11111111-1111-1111-1111-111111111111");
    template.setName("Blood pressure");
    template.setVersion("0.10.2");
    var root = new FolderServerFolderExtract();
    root.setId("https://repo.metadatacenter.org/folders/00000000-0000-0000-0000-000000000000");
    var open = new FolderServerFolderExtract();
    open.setId("https://repo.metadatacenter.org/folders/22222222-2222-2222-2222-222222222222");
    open.setIsOpen(true);
    var parent = new FolderServerFolderExtract();
    parent.setId("https://repo.metadatacenter.org/folders/33333333-3333-3333-3333-333333333333");
    var folders = mock(FolderServiceSession.class);
    when(folders.findNodePathExtract(template))
        .thenReturn(List.of(root, open, parent, FolderServerResourceExtract.fromNode(template)));
    var services = mock(CedarDataServices.class);
    when(services.getFolderServiceSession(any())).thenReturn(folders);
    var service = new NodeIndexingService(config, "live", client);

    try (var dataServices = mockStatic(CedarDataServices.class)) {
      dataServices.when(CedarDataServices::getInstance).thenReturn(services);
      var patch = service.preparePermissionProjection(template,
          new CedarNodeMaterializedPermissions(template.getResourceId(), NodeSharePermission.NONE), null, null,
          NOT_INDEXED).patch();

      assertEquals("0000000000.0000000010.0000000002", patch.get("versionKey").asText());
      assertEquals(JsonMapper.STRICT_MAPPER.valueToTree(List.of(root.getId(), open.getId(), parent.getId())),
          patch.get("ancestorFolderIds"));
      assertTrue(patch.get("isOpenEffective").booleanValue(), "open through a folder above its parent");
      assertFalse(patch.get("info").path("isOpen").asBoolean(), "the resource's own flag is unchanged");
    }
  }

  /**
   * A free-text search matches the summary text. A schema artifact is found by its name, description,
   * version and identifier. An instance is found by the same parts except a version, and a folder by its
   * name and description. Blank parts are left out, so no doubled space appears.
   */
  @ParameterizedTest
  @MethodSource("summaries")
  void theSummaryTextJoinsWhatAResourceIsSearchedBy(FileSystemResource resource, String expected) throws Exception {
    var config = mock(CedarConfig.class, RETURNS_DEEP_STUBS);
    when(config.getServers().getArtifact().getBase()).thenReturn("http://127.0.0.1:1");
    var client = mock(RestHighLevelClient.class);
    when(client.count(any(CountRequest.class), any(RequestOptions.class))).thenReturn(mock(CountResponse.class));
    var services = mock(CedarDataServices.class);
    when(services.getFolderServiceSession(any())).thenReturn(mock(FolderServiceSession.class));
    var service = new NodeIndexingService(config, "live", client);

    try (var dataServices = mockStatic(CedarDataServices.class)) {
      dataServices.when(CedarDataServices::getInstance).thenReturn(services);
      var projection = service.preparePermissionProjection(resource,
          new CedarNodeMaterializedPermissions(resource.getResourceId(), NodeSharePermission.NONE), null, null, NOT_INDEXED);
      assertEquals(expected, projection.patch().get("summaryText").asText());
    }
  }

  /**
   * A permission projection replaces what the search filters by: the users and groups with their
   * roles, the everybody permission, the categories, and the resource's place under its parent.
   */
  @Test
  void aPermissionProjectionCarriesTheAccessCategoriesAndParentOfItsResource() throws Exception {
    var config = mock(CedarConfig.class, RETURNS_DEEP_STUBS);
    when(config.getServers().getArtifact().getBase()).thenReturn("http://127.0.0.1:1");
    var client = mock(RestHighLevelClient.class);
    when(client.count(any(CountRequest.class), any(RequestOptions.class))).thenReturn(mock(CountResponse.class));
    FolderServerTemplate template = new FolderServerTemplate();
    template.setId("https://repo.metadatacenter.org/templates/11111111-1111-1111-1111-111111111111");
    template.setName("Blood pressure");
    var parent = new FolderServerFolderExtract();
    parent.setId("https://repo.metadatacenter.org/folders/22222222-2222-2222-2222-222222222222");
    var folders = mock(FolderServiceSession.class);
    when(folders.findNodePathExtract(template)).thenReturn(List.of(parent, FolderServerResourceExtract.fromNode(template)));
    var services = mock(CedarDataServices.class);
    when(services.getFolderServiceSession(any())).thenReturn(folders);
    var permissions = new CedarNodeMaterializedPermissions(template.getResourceId(), NodeSharePermission.READ);
    permissions.setUserRole("user", ResourceRole.EDITOR);
    permissions.setUserRole("inherited-user", ResourceRole.VIEWER);
    permissions.setDirectUserRole("user", ResourceRole.EDITOR);
    permissions.setGroupRole("group", ResourceRole.VIEWER);
    var categories = new CedarNodeMaterializedCategories(template.getId());
    categories.addCategory("category");
    var service = new NodeIndexingService(config, "live", client);

    try (var dataServices = mockStatic(CedarDataServices.class)) {
      dataServices.when(CedarDataServices::getInstance).thenReturn(services);
      var patch = service.preparePermissionProjection(template, permissions, categories, null, NOT_INDEXED).patch();

      assertEquals(java.util.Set.of("user|viewer", "user|editor", "inherited-user|viewer"),
          java.util.stream.StreamSupport.stream(patch.get("users").spliterator(), false)
              .map(com.fasterxml.jackson.databind.JsonNode::asText)
              .collect(java.util.stream.Collectors.toSet()));
      assertEquals("[\"user|viewer\",\"user|editor\"]", patch.get("directUsers").toString());
      assertEquals("[\"group|viewer\"]", patch.get("groups").toString());
      assertEquals("read", patch.get("computedEverybodyPermission").asText());
      assertEquals("[\"category\"]", patch.get("categories").toString());
      var info = JsonMapper.STRICT_MAPPER.treeToValue(patch.get("info"), FolderServerNodeInfo.class);
      assertEquals(template.getId(), info.getId());
      assertEquals(parent.getId(), info.getParentFolderId());
    }
  }

  static Stream<Arguments> summaries() {
    FolderServerTemplate template = new FolderServerTemplate();
    template.setId("https://repo.metadatacenter.org/templates/11111111-1111-1111-1111-111111111111");
    template.setName("Blood pressure");
    template.setDescription("  Systolic and diastolic  ");
    template.setVersion("1.2.0");
    template.setIdentifier(" doi:10.5555/bp ");

    FolderServerTemplate sparse = new FolderServerTemplate();
    sparse.setId("https://repo.metadatacenter.org/templates/22222222-2222-2222-2222-222222222222");
    sparse.setName("Visit");
    sparse.setDescription("   ");
    sparse.setVersion("0.0.1");
    sparse.setIdentifier("");

    FolderServerInstance instance = new FolderServerInstance();
    instance.setId("https://repo.metadatacenter.org/template-instances/33333333-3333-3333-3333-333333333333");
    instance.setDescription("Measured at rest");
    instance.setIdentifier("ID-7");

    FolderServerFolder folder = new FolderServerFolder();
    folder.setId("https://repo.metadatacenter.org/folders/44444444-4444-4444-4444-444444444444");
    folder.setName("Shared");
    folder.setDescription("Team folder");

    return Stream.of(
        Arguments.of(template, "Blood pressure Systolic and diastolic 1.2.0 doi:10.5555/bp"),
        Arguments.of(sparse, "Visit 0.0.1"),
        Arguments.of(instance, "Measured at rest ID-7"),
        Arguments.of(folder, "Shared Team folder"));
  }
}
