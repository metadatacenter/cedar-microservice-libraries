package org.metadatacenter.server.search.elasticsearch.service;

import org.junit.jupiter.api.Test;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.model.BiboStatus;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FolderServerValueConstraint;
import org.metadatacenter.model.folderserver.extract.FolderServerFolderExtract;
import org.metadatacenter.model.ResourceVersion;
import org.metadatacenter.model.folderserver.extract.FolderServerValueConstraintExtract;
import org.metadatacenter.search.IndexedDocumentDocument;
import org.metadatacenter.search.IndexingDocumentDocument;
import org.metadatacenter.util.TrustedByUtil;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.search.extraction.TemplateInstanceContentExtractor;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedCategories;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedPermissions;
import org.metadatacenter.server.security.model.auth.NodeSharePermission;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.opensearch.client.RestHighLevelClient;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * The stored body must exist on rebuild. The index contains graph metadata and permission
 * facts only, without the private definition or the values it allows.
 */
class ValueConstraintIndexDocumentTest {

  private static final String ID = "https://repo.metadatacenter.orgx/value-constraints/10000000-0000-4000-8000-000000000001";

  @Test
  void bothRebuildPathsVerifyExistenceButOnlyIndexMetadata() throws Exception {
    try (var extractors = mockConstruction(TemplateInstanceContentExtractor.class)) {
      var config = mock(CedarConfig.class, RETURNS_DEEP_STUBS);
      when(config.getServers().getArtifact().getBase()).thenReturn("http://127.0.0.1:1");
      var service = new NodeIndexingService(config, "index", mock(RestHighLevelClient.class));
      FolderServerValueConstraint constraint = constraint();
      var permissions = new CedarNodeMaterializedPermissions(constraint.getResourceId(), null);
      permissions.setUserRole("owner", ResourceRole.MANAGER);
      permissions.setGroupRole("lab", ResourceRole.VIEWER);
      var categories = new CedarNodeMaterializedCategories(ID);
      categories.addCategory("category-specimens");
      var parent = new FolderServerFolderExtract();
      parent.setId("https://repo.metadatacenter.orgx/folders/lab");
      var folders = mock(FolderServiceSession.class);
      when(folders.findNodePathExtract(constraint)).thenReturn(List.of(parent, parent));

      IndexingDocumentDocument scalar = service.createIndexDocument(constraint, permissions, categories, null, true, folders);
      IndexingDocumentDocument batched =
          service.createIndexDocumentWithParent(constraint(), permissions, categories, null, parent.getId());

      for (IndexingDocumentDocument document : List.of(scalar, batched)) {
        assertEquals(ID, document.getCid());
        assertEquals(CedarResourceType.VALUE_CONSTRAINT, document.getInfo().getType());
        assertEquals(parent.getId(), document.getInfo().getParentFolderId());
        assertEquals("Specimen identifier Study specimen codes begin with SP-. 1.2.2", document.getSummaryText());
        assertEquals(List.of("owner|viewer", "owner|editor", "owner|manager"), document.getUsers());
        assertEquals(List.of("lab|viewer"), document.getGroups());
        assertNull(document.getComputedEverybodyPermission());
        assertEquals(List.of("category-specimens"), document.getCategories());
        assertNull(document.getInfoFields());
        assertNull(document.getPossibleValues());
      }
      verify(extractors.constructed().get(0), times(2)).verifyStoredConstraint(ID, null);
      verifyNoMoreInteractions(extractors.constructed().get(0));
    }
  }

  @Test
  void aPublicGrantOnAValueConstraintIsProjectedLikeAnyArtifacts() throws Exception {
    try (var extractors = mockConstruction(TemplateInstanceContentExtractor.class)) {
      var config = mock(CedarConfig.class, RETURNS_DEEP_STUBS);
      when(config.getServers().getArtifact().getBase()).thenReturn("http://127.0.0.1:1");
      var service = new NodeIndexingService(config, "index", mock(RestHighLevelClient.class));
      FolderServerValueConstraint constraint = constraint();
      var permissions = new CedarNodeMaterializedPermissions(constraint.getResourceId(), NodeSharePermission.READ);

      IndexingDocumentDocument document = service.createIndexDocumentWithParent(constraint, permissions,
          new CedarNodeMaterializedCategories(ID), null, null);

      assertEquals(NodeSharePermission.READ, document.getComputedEverybodyPermission());
      verify(extractors.constructed().get(0), times(1)).verifyStoredConstraint(ID, null);
      verifyNoMoreInteractions(extractors.constructed().get(0));
    }
  }

  /**
   * A search hit is read back from the stored document and turned into the extract a search response
   * returns. The hit of a value constraint must come back as a value-constraint extract with its version
   * and status, not fail the page or fall back to another kind.
   */
  @Test
  void aStoredValueConstraintDocumentReadsBackAsATypedSearchResult() throws Exception {
    try (var extractors = mockConstruction(TemplateInstanceContentExtractor.class)) {
      var config = mock(CedarConfig.class, RETURNS_DEEP_STUBS);
      when(config.getServers().getArtifact().getBase()).thenReturn("http://127.0.0.1:1");
      var service = new NodeIndexingService(config, "index", mock(RestHighLevelClient.class));
      FolderServerValueConstraint constraint = constraint();
      String folder = "https://repo.metadatacenter.orgx/folders/lab";

      IndexingDocumentDocument document = service.createIndexDocumentWithParent(constraint,
          new CedarNodeMaterializedPermissions(constraint.getResourceId(), null),
          new CedarNodeMaterializedCategories(ID), null, folder);
      IndexedDocumentDocument hit = JsonMapper.TOLERANT_MAPPER.readValue(
          JsonMapper.STRICT_MAPPER.writeValueAsString(document), IndexedDocumentDocument.class);

      FolderServerValueConstraintExtract result =
          assertInstanceOf(FolderServerValueConstraintExtract.class, hit.getInfoExtract());
      assertEquals(ID, result.getId());
      assertEquals("Specimen identifier", result.getName());
      assertEquals(ResourceVersion.forValue("1.2.2"), result.getVersion());
      assertEquals(BiboStatus.PUBLISHED, result.getPublicationStatus());
      TrustedByUtil.decorateWithTrustedBy(result, hit.getInfo().getParentFolderId(), java.util.Map.of(folder, "Lab"));
      assertEquals("Lab", result.getTrustedBy());
    }
  }

  private static FolderServerValueConstraint constraint() {
    FolderServerValueConstraint constraint = new FolderServerValueConstraint();
    constraint.setId(ID);
    constraint.setName("Specimen identifier");
    constraint.setDescription("Study specimen codes begin with SP-.");
    constraint.setVersion("1.2.2");
    constraint.setPublicationStatus(BiboStatus.PUBLISHED.getValue());
    return constraint;
  }
}
