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
import org.metadatacenter.search.PossibleValues;
import org.metadatacenter.util.TrustedByUtil;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.search.extraction.TemplateInstanceContentExtractor;
import org.metadatacenter.server.search.extraction.TemplateInstanceContentExtractor.StoredConstraint;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedCategories;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedPermissions;
import org.metadatacenter.server.security.model.auth.NodeSharePermission;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.opensearch.client.RestHighLevelClient;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * The stored body must exist on rebuild. The index holds graph metadata, permission facts, the datatype and the
 * answers the definition lists. A search result never returns the answers.
 */
class ValueConstraintIndexDocumentTest {

  private static final String ID = "https://repo.metadatacenter.orgx/value-constraints/10000000-0000-4000-8000-000000000001";

  @Test
  void bothRebuildPathsIndexGraphFactsAndTheListedAnswers() throws Exception {
    var answers = new PossibleValues(Set.of("Former Smoker"), Set.of("https%3A%2F%2Fexample.org%2Fformer"));
    try (var extractors = extractorsStoring(new StoredConstraint(null, answers))) {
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
        assertNull(document.getInfo().getDatatype(), "a definition stating no datatype records none");
        assertEquals(answers, document.getPossibleValues());
      }
      verify(extractors.constructed().get(0), times(2)).storedConstraint(ID, null, true);
      verifyNoMoreInteractions(extractors.constructed().get(0));
    }
  }

  @Test
  void aPublicGrantOnAValueConstraintIsProjectedLikeAnyArtifacts() throws Exception {
    try (var extractors = extractorsStoring(new StoredConstraint(null, null))) {
      var config = mock(CedarConfig.class, RETURNS_DEEP_STUBS);
      when(config.getServers().getArtifact().getBase()).thenReturn("http://127.0.0.1:1");
      var service = new NodeIndexingService(config, "index", mock(RestHighLevelClient.class));
      FolderServerValueConstraint constraint = constraint();
      var permissions = new CedarNodeMaterializedPermissions(constraint.getResourceId(), NodeSharePermission.READ);

      IndexingDocumentDocument document = service.createIndexDocumentWithParent(constraint, permissions,
          new CedarNodeMaterializedCategories(ID), null, null);

      assertEquals(NodeSharePermission.READ, document.getComputedEverybodyPermission());
      verify(extractors.constructed().get(0), times(1)).storedConstraint(ID, null, true);
      verifyNoMoreInteractions(extractors.constructed().get(0));
    }
  }

  /**
   * Every index write of a value constraint, live or a rebuild, records the datatype its stored definition states,
   * and a search hit returns it. No other kind records one.
   */
  @Test
  void theStoredDatatypeIsRecordedAndReturnedBySearch() throws Exception {
    try (var extractors = mockConstruction(TemplateInstanceContentExtractor.class, (extractor, context) ->
        when(extractor.storedConstraint(org.mockito.ArgumentMatchers.eq(ID), org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(new StoredConstraint("xsd:decimal", null)))) {
      var config = mock(CedarConfig.class, RETURNS_DEEP_STUBS);
      var service = new NodeIndexingService(config, "index", mock(RestHighLevelClient.class));
      FolderServerValueConstraint constraint = constraint();
      var permissions = new CedarNodeMaterializedPermissions(constraint.getResourceId(), null);
      var folders = mock(FolderServiceSession.class);
      when(folders.findNodePathExtract(constraint)).thenReturn(List.of());

      IndexingDocumentDocument live = service.createIndexDocument(constraint, permissions,
          new CedarNodeMaterializedCategories(ID), null, false, folders);
      IndexingDocumentDocument rebuilt = service.createIndexDocumentWithParent(constraint(), permissions,
          new CedarNodeMaterializedCategories(ID), null, null);

      for (IndexingDocumentDocument document : List.of(live, rebuilt)) {
        assertEquals("xsd:decimal", document.getInfo().getDatatype());
        var serialized = JsonMapper.STRICT_MAPPER.valueToTree(document);
        assertEquals("xsd:decimal", serialized.at("/info/datatype").asText());
        assertNull(document.getInfoFields(), "the rules stay out of the search document");
        IndexedDocumentDocument hit = JsonMapper.TOLERANT_MAPPER.readValue(
            JsonMapper.STRICT_MAPPER.writeValueAsString(document), IndexedDocumentDocument.class);
        FolderServerValueConstraintExtract result =
            assertInstanceOf(FolderServerValueConstraintExtract.class, hit.getInfoExtract());
        assertEquals("xsd:decimal", result.getDatatype());
        assertEquals("xsd:decimal", JsonMapper.STRICT_MAPPER.valueToTree(result).path("datatype").asText());
      }
      verify(extractors.constructed().get(0)).storedConstraint(ID, null, false);
      verify(extractors.constructed().get(0)).storedConstraint(ID, null, true);
    }
  }

  /**
   * A permission projection is built from graph facts alone. Its info omits the datatype rather than stating null,
   * so the update does not clear the one the document recorded.
   */
  @Test
  void aPermissionProjectionNeverStatesTheDatatype() throws Exception {
    FolderServerValueConstraint constraint = constraint();
    IndexingDocumentDocument projection = new IndexingDocumentDocument(ID);
    projection.setInfo(org.metadatacenter.model.folderserver.info.FolderServerNodeInfo.fromNode(constraint));
    projection.setMaterializedPermissions(new CedarNodeMaterializedPermissions(constraint.getResourceId(), null));
    var patch = NodeIndexingService.permissionProjectionFields(projection);
    assertEquals(ID, patch.at("/info/@id").asText());
    assertTrue(patch.at("/info/datatype").isMissingNode(), patch.toString());
    String script = org.metadatacenter.server.search.elasticsearch.worker.ElasticsearchIndexingWorker
        .PERMISSION_PROJECTION_SCRIPT;
    assertTrue(script.contains("ctx._source.info.get('datatype')"), script);
    assertTrue(script.contains("info.put('datatype', keptDatatype)"), script);
  }

  /** A document without a datatype, such as one indexed before it was recorded, reads back without one. */
  @Test
  void aHitWithoutADatatypeOmitsIt() throws Exception {
    String hitJson = "{\"cid\":\"" + ID + "\",\"info\":{\"@id\":\"" + ID + "\",\"resourceType\":\"value-constraint\","
        + "\"schema:name\":\"Specimen identifier\"}}";
    IndexedDocumentDocument hit = JsonMapper.TOLERANT_MAPPER.readValue(hitJson, IndexedDocumentDocument.class);
    FolderServerValueConstraintExtract result =
        assertInstanceOf(FolderServerValueConstraintExtract.class, hit.getInfoExtract());
    assertNull(result.getDatatype());
    assertFalse(JsonMapper.STRICT_MAPPER.valueToTree(result).has("datatype"));
  }

  /** Listed answers are matched and never returned. A document without any leaves the property out. */
  @Test
  void aSearchResultDoesNotCarryTheListedAnswers() throws Exception {
    String hitJson = "{\"cid\":\"" + ID + "\",\"info\":{\"@id\":\"" + ID + "\",\"resourceType\":\"value-constraint\","
        + "\"schema:name\":\"Specimen identifier\"},\"possibleValues\":{\"valueLabels\":[\"Yes\"],\"valueConcepts\":[]}}";
    IndexedDocumentDocument hit = JsonMapper.TOLERANT_MAPPER.readValue(hitJson, IndexedDocumentDocument.class);
    assertEquals("Specimen identifier", hit.getInfoExtract().getName());
    assertFalse(JsonMapper.STRICT_MAPPER.writeValueAsString(hit.getInfoExtract()).contains("Yes"));
    assertFalse(JsonMapper.STRICT_MAPPER.valueToTree(new IndexingDocumentDocument(ID)).has("possibleValues"));
  }

  /**
   * A search hit is read back from the stored document and turned into the extract a search response
   * returns. The hit of a value constraint must come back as a value-constraint extract with its version
   * and status, not fail the page or fall back to another kind.
   */
  @Test
  void aStoredValueConstraintDocumentReadsBackAsATypedSearchResult() throws Exception {
    try (var extractors = extractorsStoring(new StoredConstraint(null, null))) {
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

  private static org.mockito.MockedConstruction<TemplateInstanceContentExtractor> extractorsStoring(StoredConstraint stored) {
    return mockConstruction(TemplateInstanceContentExtractor.class, (extractor, context) ->
        when(extractor.storedConstraint(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(stored));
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
