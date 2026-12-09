package org.metadatacenter.server.search.elasticsearch.service;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.*;
import org.metadatacenter.model.folderserver.extract.FolderServerFolderExtract;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.search.InfoField;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.search.extraction.TemplateInstanceContentExtractor;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedCategories;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedPermissions;
import org.metadatacenter.server.security.model.auth.NodeSharePermission;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.util.json.JsonMapper;
import org.opensearch.client.RestHighLevelClient;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class IndexDocumentGraphFactsTest {
  @ParameterizedTest
  @EnumSource(value = CedarResourceType.class, names = {"FOLDER", "FIELD", "ELEMENT", "TEMPLATE", "INSTANCE"})
  void supplyingTheParentPreservesTheCompleteDocumentAndReadsNoGraph(CedarResourceType type) throws Exception {
    var fields = List.of(new InfoField("Field", "Preferred", "['Field']", "value", "urn:value"));
    try (var extractors = mockConstruction(TemplateInstanceContentExtractor.class, (extractor, context) -> {
      when(extractor.generateInfoFields(any(), any(), anyBoolean())).thenReturn(fields);
      when(extractor.generateSchemaContent(any(), any(), anyBoolean())).thenReturn(
          new TemplateInstanceContentExtractor.SchemaContent(fields, List.of()));
    })) {
      var config = mock(CedarConfig.class, RETURNS_DEEP_STUBS);
      when(config.getServers().getArtifact().getBase()).thenReturn("http://127.0.0.1:1");
      var service = new NodeIndexingService(config, "index", mock(RestHighLevelClient.class));
      FileSystemResource resource = switch (type) {
        case FOLDER -> new FolderServerFolder();
        case FIELD -> new FolderServerField();
        case ELEMENT -> new FolderServerElement();
        case TEMPLATE -> new FolderServerTemplate();
        case INSTANCE -> new FolderServerInstance();
        default -> throw new AssertionError(type);
      };
      resource.setId("https://repo.metadatacenter.org/" + type.getValue() + "/document");
      resource.setName("Name"); resource.setDescription("Description");
      var permissions = new CedarNodeMaterializedPermissions(resource.getResourceId(), NodeSharePermission.READ);
      permissions.setUserRole("user", ResourceRole.MANAGER);
      permissions.setGroupRole("group", ResourceRole.EDITOR);
      var categories = new CedarNodeMaterializedCategories(resource.getId());
      categories.addCategory("category");
      var parent = new FolderServerFolderExtract(); parent.setId("parent");
      var folders = mock(FolderServiceSession.class);
      when(folders.findNodePathExtract(resource)).thenReturn(List.of(parent, FolderServerResourceExtract.fromNode(resource)));
      var scalar = service.createIndexDocument(resource, permissions, categories, null, true, folders);
      resource.setPathInfo(null);
      clearInvocations(folders);
      var batched = service.createIndexDocumentWithParent(resource, permissions, categories, null, "parent");
      assertEquals(JsonMapper.STRICT_MAPPER.valueToTree(scalar), JsonMapper.STRICT_MAPPER.valueToTree(batched));
      verifyNoInteractions(folders);
      assertEquals("parent", batched.getInfo().getParentFolderId());
      // The document carries the access and categories search filters by, and the content of
      // every artifact but a folder. A field with no value set carries no possible values.
      assertEquals(List.of("user|viewer", "user|editor", "user|manager"), batched.getUsers());
      assertEquals(List.of("group|viewer", "group|editor"), batched.getGroups());
      assertEquals(NodeSharePermission.READ, batched.getComputedEverybodyPermission());
      assertEquals(List.of("category"), batched.getCategories());
      assertEquals(type == CedarResourceType.FOLDER ? null : fields, batched.getInfoFields());
      assertEquals(null, batched.getPossibleValues());
    }
  }
}
