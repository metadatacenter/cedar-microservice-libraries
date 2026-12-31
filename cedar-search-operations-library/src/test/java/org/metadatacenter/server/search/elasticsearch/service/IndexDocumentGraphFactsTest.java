package org.metadatacenter.server.search.elasticsearch.service;

import org.metadatacenter.model.folderserver.extract.FolderServerFieldExtract;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.*;
import org.metadatacenter.model.folderserver.extract.FolderServerFolderExtract;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.search.InfoField;
import org.metadatacenter.search.PossibleValues;
import org.metadatacenter.search.IndexedDocumentDocument.BooleanAnswer;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.search.extraction.ExtractionUtils;
import org.metadatacenter.server.search.extraction.TemplateInstanceContentExtractor;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedCategories;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedPermissions;
import org.metadatacenter.server.security.model.auth.NodeSharePermission;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.util.json.JsonMapper;
import org.opensearch.client.RestHighLevelClient;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class IndexDocumentGraphFactsTest {
  @ParameterizedTest
  @EnumSource(value = CedarResourceType.class, names = {"FOLDER", "FIELD", "ELEMENT", "TEMPLATE", "INSTANCE"})
  void supplyingTheParentPreservesTheCompleteDocumentAndReadsNoGraph(CedarResourceType type) throws Exception {
    String template = "https://example.org/templates/probe";
    var fields = List.of(new InfoField("Field", "Preferred", "['Field']", "value", "urn:value"));
    var answers = new PossibleValues(Set.of("Former Smoker"), Set.of());
    try (var extractors = mockConstruction(TemplateInstanceContentExtractor.class, (extractor, context) -> {
      when(extractor.generateSchemaContent(any(), any(), anyBoolean())).thenReturn(
          new TemplateInstanceContentExtractor.SchemaContent(fields, type == CedarResourceType.FIELD ? answers : null));
      when(extractor.generateInstanceContent(any(), any(), anyBoolean())).thenReturn(
          new TemplateInstanceContentExtractor.InstanceContent(fields, template,
              List.of(new BooleanAnswer("/answer", List.of(false)))));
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
      if (resource instanceof FolderServerInstance instance) instance.setIsBasedOn(CedarTemplateId.build(template));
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
      // every artifact but a folder.
      assertEquals(List.of("user|viewer", "user|editor", "user|manager"), batched.getUsers());
      assertEquals(List.of("group|viewer", "group|editor"), batched.getGroups());
      assertEquals(NodeSharePermission.READ, batched.getComputedEverybodyPermission());
      assertEquals(List.of("category"), batched.getCategories());
      assertEquals(type == CedarResourceType.FOLDER ? null : fields, batched.getInfoFields());
      assertEquals(type == CedarResourceType.FIELD ? answers : null, batched.getPossibleValues());
      if (resource instanceof FolderServerInstance instance) {
        var json = JsonMapper.STRICT_MAPPER.valueToTree(batched);
        assertEquals(template, json.at("/info/schema:isBasedOn").textValue());
        assertEquals(template, json.path("booleanTemplate").textValue());
        assertEquals(com.fasterxml.jackson.databind.node.BooleanNode.FALSE, json.at("/booleanAnswers/0/values/0"));
        instance.setIsBasedOn(CedarTemplateId.build(template + "-other"));
        var mismatch = service.createIndexDocumentWithParent(resource, permissions, categories, null, "parent");
        assertNull(mismatch.getBooleanTemplate());
        assertNull(mismatch.getBooleanAnswers());
      } else {
        assertNull(batched.getBooleanTemplate());
        assertNull(batched.getBooleanAnswers());
      }
    }
  }

  /**
   * A controlled-term field that lists an EPA branch is found by its own names, its iri datatype, and the source and
   * shape of its rule.
   */
  @Test
  void aFieldThatListsAnEpaBranchRecordsDatatypeSourceAndRuleKind() throws Exception {
    String id = "https://repo.metadatacenter.org/template-fields/substance";
    var stored = JsonMapper.STRICT_MAPPER.readTree("""
        {"@id": "%s", "@type": "https://schema.metadatacenter.org/core/TemplateField",
         "schema:name": "Substance", "skos:prefLabel": "PFAS substance",
         "_ui": {"inputType": "textfield"},
         "_valueConstraints": {"ontologies": [], "classes": [], "literals": [],
           "branches": [{"uri": "https://comptox.epa.gov/dashboard/chemical-lists/PFASSTRUCT",
             "acronym": "EPA-PFAS", "name": "PFAS substances", "maxDepth": 0, "sourceSystem": "epa"}]}}
        """.formatted(id));
    try (var reads = mockConstruction(ExtractionUtils.class, (extraction, context) ->
        when(extraction.getArtifactById(id, CedarResourceType.FIELD, null)).thenReturn(Optional.of(stored)))) {
      var service = new NodeIndexingService(mock(CedarConfig.class, RETURNS_DEEP_STUBS), "index",
          mock(RestHighLevelClient.class));
      var field = new FolderServerField();
      field.setId(id);
      field.setName("Substance");
      var document = service.createIndexDocumentWithParent(field,
          new CedarNodeMaterializedPermissions(field.getResourceId(), NodeSharePermission.READ),
          new CedarNodeMaterializedCategories(id), null, "parent");

      assertEquals("iri", document.getInfo().getDatatype());
      var extract = FolderServerResourceExtract.fromNodeInfo(document.getInfo());
      assertInstanceOf(FolderServerFieldExtract.class, extract);
      assertEquals("iri", ((FolderServerFieldExtract) extract).getDatatype());
      assertEquals("iri", JsonMapper.STRICT_MAPPER.valueToTree(extract).path("datatype").asText());
      assertEquals(List.of(new InfoField("Substance", "PFAS substance", "['field']", null, null)),
          document.getInfoFields());
      assertEquals(new PossibleValues(
          Set.of("PFAS substances"),
          Set.of("https://comptox.epa.gov/dashboard/chemical-lists/PFASSTRUCT"),
          Set.of("PFASSTRUCT"),
          Set.of(), null, Set.of("EPA-PFAS"), Set.of("epa"),
          Set.of("branch"), false), document.getPossibleValues());
    }
  }

  /**
   * A rebuild reads where each resource sits for a whole batch at once. The document it builds from that must be the
   * one a live write builds from the resource's path, at any depth: the folders above from the root down, whether
   * one of them is open, and the version as a sortable key.
   */
  @ParameterizedTest
  @EnumSource(value = CedarResourceType.class, names = {"FOLDER", "TEMPLATE", "INSTANCE"})
  void aRebuildPlacementGivesTheDocumentALiveWriteGives(CedarResourceType type) throws Exception {
    try (var extractors = mockConstruction(TemplateInstanceContentExtractor.class, (extractor, context) -> {
      when(extractor.generateSchemaContent(any(), any(), anyBoolean())).thenReturn(
          new TemplateInstanceContentExtractor.SchemaContent(List.of(), null));
      when(extractor.generateInstanceContent(any(), any(), anyBoolean())).thenReturn(
          new TemplateInstanceContentExtractor.InstanceContent(List.of(), null, List.of()));
    })) {
      var config = mock(CedarConfig.class, RETURNS_DEEP_STUBS);
      when(config.getServers().getArtifact().getBase()).thenReturn("http://127.0.0.1:1");
      var service = new NodeIndexingService(config, "index", mock(RestHighLevelClient.class));
      FileSystemResource resource = switch (type) {
        case FOLDER -> new FolderServerFolder();
        case TEMPLATE -> new FolderServerTemplate();
        case INSTANCE -> new FolderServerInstance();
        default -> throw new AssertionError(type);
      };
      resource.setId("https://repo.metadatacenter.org/" + type.getValue() + "/placed");
      resource.setName("Placed");
      if (resource instanceof FolderServerTemplate template) template.setVersion("1.10.0");
      if (resource instanceof FolderServerInstance instance) instance.setIsBasedOn(CedarTemplateId.build("t"));
      var root = new FolderServerFolderExtract(); root.setId("root");
      var open = new FolderServerFolderExtract(); open.setId("open"); open.setIsOpen(true);
      var parent = new FolderServerFolderExtract(); parent.setId("parent");
      var folders = mock(FolderServiceSession.class);
      when(folders.findNodePathExtract(resource)).thenReturn(
          List.of(root, open, parent, FolderServerResourceExtract.fromNode(resource)));
      var permissions = new CedarNodeMaterializedPermissions(resource.getResourceId(), NodeSharePermission.NONE);

      var live = service.createIndexDocument(resource, permissions, null, null, true, folders);
      resource.setPathInfo(null);
      var rebuilt = service.createIndexDocumentWithPlacement(resource, permissions, null, null,
          new NodeIndexingService.GraphPlacement("parent", List.of("root", "open", "parent"), true));

      assertEquals(JsonMapper.STRICT_MAPPER.valueToTree(live), JsonMapper.STRICT_MAPPER.valueToTree(rebuilt));
      assertEquals(List.of("root", "open", "parent"), rebuilt.getAncestorFolderIds());
      assertEquals(Boolean.TRUE, rebuilt.getIsOpenEffective(), "open through the folder above its parent");
      assertEquals("parent", rebuilt.getInfo().getParentFolderId());
      assertEquals(type == CedarResourceType.TEMPLATE ? "0000000001.0000000010.0000000000" : null,
          rebuilt.getVersionKey());
    }
  }

  /** A resource open itself is open whatever the folders above it are; one under no open folder is not. */
  @Test
  void aResourceIsOpenByItsOwnFlagOrThroughAFolderAboveIt() throws Exception {
    for (boolean own : new boolean[]{false, true}) {
      for (boolean through : new boolean[]{false, true}) {
        var document = new org.metadatacenter.search.IndexingDocumentDocument("resource");
        var info = JsonMapper.STRICT_MAPPER.convertValue(java.util.Map.of(),
            org.metadatacenter.model.folderserver.info.FolderServerNodeInfo.class);
        info.setIsOpen(own);
        NodeIndexingService.setGraphDerivedFields(document, info,
            new NodeIndexingService.GraphPlacement(null, List.of(), through));
        assertEquals(own || through, document.getIsOpenEffective(), own + " " + through);
        assertNull(document.getVersionKey(), "a resource without a version has no version key");
      }
    }
  }
}
