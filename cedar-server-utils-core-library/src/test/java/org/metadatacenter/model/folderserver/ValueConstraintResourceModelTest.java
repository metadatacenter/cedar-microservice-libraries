package org.metadatacenter.model.folderserver;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.exc.InvalidTypeIdException;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.metadatacenter.id.CedarFilesystemResourceId;
import org.metadatacenter.id.CedarSchemaArtifactId;
import org.metadatacenter.id.CedarTypedSchemaArtifactId;
import org.metadatacenter.id.CedarUntypedSchemaArtifactId;
import org.metadatacenter.id.CedarValueConstraintId;
import org.metadatacenter.model.BiboStatus;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.GraphDbObjectBuilder;
import org.metadatacenter.model.ResourceVersion;
import org.metadatacenter.model.folderserver.basic.*;
import org.metadatacenter.model.folderserver.currentuserpermissions.*;
import org.metadatacenter.model.folderserver.datagroup.ResourceWithPreviousVersionData;
import org.metadatacenter.model.folderserver.extract.*;
import org.metadatacenter.model.folderserver.report.*;
import org.metadatacenter.util.TrustedByUtil;
import org.metadatacenter.util.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A value constraint read and written through every polymorphic view the folder server uses: the graph
 * resource, the report, the extract and the current-user report. Each view must keep the type, identity,
 * version and status, and each must refuse a type it does not model rather than misread it.
 */
class ValueConstraintResourceModelTest {

  private static final String ID =
      "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000001";
  private static final String FOLDER_ID = "https://repo.metadatacenter.org/folders/specimens";

  @Test
  void graphRecordsAndDetailsSerializeThePredecessorAsAnIri() throws Exception {
    for (ResourceWithPreviousVersionData record : List.of(constraint(), new FolderServerValueConstraintCurrentUserReport(),
        new FolderServerTemplateCurrentUserReport())) {
      record.setPreviousVersion(CedarUntypedSchemaArtifactId.build(ID));
      JsonNode json = JsonMapper.MAPPER.valueToTree(record);
      assertEquals(ID, json.path("pav:previousVersion").textValue());
      var restored = JsonMapper.TOLERANT_MAPPER.treeToValue(json, record.getClass());
      assertEquals(ID, restored.getPreviousVersion().getId());
    }
  }

  private static FolderServerValueConstraint constraint() {
    FolderServerValueConstraint vc = new FolderServerValueConstraint();
    vc.setId(ID);
    vc.setName("Specimen identifier");
    vc.setDescription("Study specimen codes begin with SP-.");
    vc.setIdentifier("specimen-identifier");
    vc.setVersion("1.2.2");
    vc.setPublicationStatus(BiboStatus.PUBLISHED.getValue());
    vc.setLatestVersion(true);
    vc.setLatestPublishedVersion(true);
    vc.setLatestDraftVersion(false);
    return vc;
  }

  private static String json(Object value) throws Exception {
    return JsonMapper.STRICT_MAPPER.writeValueAsString(value);
  }

  @Test
  void theResourceWritesItsOwnTypeAndReadsBackAsAValueConstraint() throws Exception {
    String json = json(constraint());
    JsonNode tree = JsonMapper.STRICT_MAPPER.readTree(json);

    assertEquals("value-constraint", tree.get("resourceType").asText());
    for (Class<? extends FileSystemResource> view : List.of(FileSystemResource.class, FolderServerArtifact.class)) {
      FileSystemResource read = JsonMapper.TOLERANT_MAPPER.readValue(json, view);
      FolderServerValueConstraint vc = assertInstanceOf(FolderServerValueConstraint.class, read);
      assertEquals(CedarResourceType.VALUE_CONSTRAINT, vc.getType());
      assertEquals(ID, vc.getId());
      assertEquals("Specimen identifier", vc.getName());
      assertEquals(ResourceVersion.forValue("1.2.2"), vc.getVersion());
      assertEquals(BiboStatus.PUBLISHED, vc.getPublicationStatus());
      assertEquals(json, json(vc), "a second write must reproduce the first");
    }
  }

  @Test
  void theResourceIdIsTypedAsAValueConstraint() {
    CedarFilesystemResourceId id = constraint().getResourceId();

    assertEquals(ID, id.getId());
    assertInstanceOf(CedarValueConstraintId.class, id);
    assertInstanceOf(CedarValueConstraintId.class, CedarSchemaArtifactId.build(ID, CedarResourceType.VALUE_CONSTRAINT));
  }

  @Test
  void theGraphReaderBuildsAValueConstraint() throws Exception {
    FolderServerArtifact read = GraphDbObjectBuilder.artifact(
        new ByteArrayInputStream(json(constraint()).getBytes(StandardCharsets.UTF_8)));

    assertInstanceOf(FolderServerValueConstraint.class, read);
  }

  @Test
  void theFactoryCreatesADraftValueConstraintWithItsVersionAndStatus() {
    FolderServerArtifact created = GraphDbObjectBuilder.forResourceType(CedarResourceType.VALUE_CONSTRAINT,
        CedarTypedSchemaArtifactId.build(CedarResourceType.VALUE_CONSTRAINT, ID), "Specimen identifier",
        "Study specimen codes begin with SP-.", null, ResourceVersion.ZERO_ZERO_ONE, BiboStatus.DRAFT);

    FolderServerValueConstraint vc = assertInstanceOf(FolderServerValueConstraint.class, created);
    assertEquals(CedarResourceType.VALUE_CONSTRAINT, vc.getType());
    assertEquals(ResourceVersion.ZERO_ZERO_ONE, vc.getVersion());
    assertEquals(BiboStatus.DRAFT, vc.getPublicationStatus());
    assertInstanceOf(FolderServerValueConstraint.class, GraphDbObjectBuilder.forResourceType(
        CedarResourceType.VALUE_CONSTRAINT));
  }

  @Test
  void theFactoryRefusesAValueConstraintWithoutAVersion() {
    assertThrows(IllegalArgumentException.class, () -> GraphDbObjectBuilder.forResourceType(
        CedarResourceType.VALUE_CONSTRAINT, CedarTypedSchemaArtifactId.build(CedarResourceType.VALUE_CONSTRAINT, ID),
        "Specimen identifier", null, null, null, BiboStatus.DRAFT));
  }

  @Test
  void theReportKeepsTypeIdentityVersionAndStatus() throws Exception {
    FolderServerArtifactReport report = FolderServerArtifactReport.fromResource(constraint());

    FolderServerValueConstraintReport vc = assertInstanceOf(FolderServerValueConstraintReport.class, report);
    assertEquals(ID, vc.getId());
    assertEquals(ResourceVersion.forValue("1.2.2"), vc.getVersion());
    assertEquals(BiboStatus.PUBLISHED, vc.getPublicationStatus());
    assertInstanceOf(FolderServerValueConstraintReport.class,
        FolderServerSchemaArtifactReport.fromResource(constraint()));
    assertInstanceOf(FolderServerValueConstraintReport.class,
        JsonMapper.TOLERANT_MAPPER.readValue(json(report), FolderServerArtifactReport.class));
  }

  @Test
  void theCurrentUserReportReadsAsAValueConstraint() throws Exception {
    FolderServerResourceCurrentUserReport read = JsonMapper.TOLERANT_MAPPER.readValue(
        json(constraint()), FolderServerResourceCurrentUserReport.class);

    FolderServerValueConstraintCurrentUserReport vc =
        assertInstanceOf(FolderServerValueConstraintCurrentUserReport.class, read);
    assertEquals(ID, vc.getId());
    assertEquals(BiboStatus.PUBLISHED, vc.getPublicationStatus());
  }

  @Test
  void theExtractKeepsTypeIdentityVersionAndStatus() throws Exception {
    FolderServerResourceExtract extract = FolderServerResourceExtract.fromNode(constraint());

    FolderServerValueConstraintExtract vc = assertInstanceOf(FolderServerValueConstraintExtract.class, extract);
    assertEquals(ID, vc.getId());
    assertEquals("Specimen identifier", vc.getName());
    assertEquals(ResourceVersion.forValue("1.2.2"), vc.getVersion());
    assertEquals(BiboStatus.PUBLISHED, vc.getPublicationStatus());
    assertInstanceOf(CedarValueConstraintId.class, vc.getResourceId());
    assertInstanceOf(FolderServerValueConstraintExtract.class,
        JsonMapper.STRICT_MAPPER.readValue(json(extract), FolderServerResourceExtract.class));
    assertInstanceOf(FolderServerValueConstraintExtract.class,
        FolderServerResourceExtract.forType(CedarResourceType.VALUE_CONSTRAINT));
  }

  @Test
  void searchRuleKindsAreOptionalAndRoundTripThroughTheListing() throws Exception {
    var vc = (FolderServerValueConstraintExtract) FolderServerResourceExtract.fromNode(constraint());
    assertFalse(JsonMapper.STRICT_MAPPER.readTree(json(vc)).has("ruleKinds"));
    vc.setRuleKinds(List.of());
    assertFalse(JsonMapper.STRICT_MAPPER.readTree(json(vc)).has("ruleKinds"));
    vc.setRuleKinds(List.of("branch", "enumerated"));
    var read = assertInstanceOf(FolderServerValueConstraintExtract.class,
        JsonMapper.STRICT_MAPPER.readValue(json(vc), FolderServerResourceExtract.class));
    assertEquals(vc.getRuleKinds(), read.getRuleKinds());
  }

  @Test
  void anUnreadableValueConstraintIsRedactedToItsIdentityAndType() throws Exception {
    FolderServerValueConstraintExtract full =
        (FolderServerValueConstraintExtract) FolderServerResourceExtract.fromNode(constraint());

    full.setRuleKinds(List.of("branch"));
    for (FolderServerResourceExtract anon : List.of(
        FolderServerResourceExtract.anonymous((FolderServerResourceExtract) full),
        FolderServerResourceExtract.anonymous((FolderServerArtifactExtract) full))) {
      FolderServerValueConstraintExtract vc = assertInstanceOf(FolderServerValueConstraintExtract.class, anon);
      assertEquals(ID, vc.getId());
      assertEquals(CedarResourceType.VALUE_CONSTRAINT, vc.getType());
      assertFalse(vc.isActiveUserCanRead());
      assertNull(vc.getName());
      assertNull(vc.getDescription());
      assertNull(vc.getVersion());
      assertNull(vc.getPublicationStatus());
      assertNull(vc.getRuleKinds());
    }
  }

  @Test
  void aValueConstraintInATrustedFolderIsTrusted() {
    FolderServerValueConstraintExtract extract =
        (FolderServerValueConstraintExtract) FolderServerResourceExtract.fromNode(constraint());

    TrustedByUtil.decorateWithTrustedBy(extract, FOLDER_ID, Map.of(FOLDER_ID, "caDSR"));

    assertEquals("caDSR", extract.getTrustedBy());
  }

  /**
   * A resource type this service does not model is refused by every view. Reading it as some other kind,
   * or as nothing, would let a listing or an indexer treat a real resource as absent.
   */
  @Test
  void everyViewRefusesAnUnknownResourceType() throws Exception {
    ObjectNode unknown = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(json(constraint()));
    unknown.put("resourceType", "future-kind");
    String json = json(unknown);

    for (Class<?> view : List.of(FileSystemResource.class, FolderServerArtifact.class,
        FolderServerArtifactReport.class, FolderServerResourceExtract.class,
        FolderServerResourceCurrentUserReport.class)) {
      assertThrows(InvalidTypeIdException.class, () -> JsonMapper.TOLERANT_MAPPER.readValue(json, view),
          view.getSimpleName());
    }
  }

  /** The new type joins every hierarchy without changing which class an existing type reads as. */
  @ParameterizedTest
  @EnumSource(value = CedarResourceType.class, names = {"FIELD", "ELEMENT", "TEMPLATE", "INSTANCE"})
  void existingArtifactTypesStillReadAsTheirOwnClasses(CedarResourceType type) throws Exception {
    FolderServerArtifact artifact = GraphDbObjectBuilder.forResourceType(type);
    artifact.setId("https://repo.metadatacenter.org/" + type.getPrefix() + "/one");
    String json = json(artifact);

    assertEquals(artifact.getClass(), JsonMapper.TOLERANT_MAPPER.readValue(json, FileSystemResource.class).getClass());
    assertEquals(FolderServerResourceExtract.forType(type).getClass(),
        FolderServerResourceExtract.fromNode(artifact).getClass());
    assertNotEquals(FolderServerValueConstraintReport.class, FolderServerArtifactReport.fromResource(artifact).getClass());
    assertNotEquals(FolderServerValueConstraintCurrentUserReport.class,
        JsonMapper.TOLERANT_MAPPER.readValue(json, FolderServerResourceCurrentUserReport.class).getClass());
  }

  @Test
  void aFolderIsStillNotAnArtifact() {
    assertNull(GraphDbObjectBuilder.forResourceType(CedarResourceType.FOLDER));
  }
}
