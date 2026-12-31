package org.metadatacenter.search;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.metadatacenter.id.CedarUntypedFilesystemResourceId;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedPermissions;
import org.metadatacenter.server.security.model.auth.NodeSharePermission;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.util.json.JsonMapper;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every permission-filtered search matches a reader's keys against the keys an index document carries,
 * so each grant expands into the key of its own role and of every weaker one: a Manager also finds a
 * resource as an Editor and as a Viewer would. The expansion was asserted only end to end, by the
 * OpenSearch integration tests that CI alone runs.
 */
class IndexingDocumentDocumentTest {

  private static final String RESOURCE = "https://repo.metadatacenter.orgx/templates/indexed";

  @Test
  void eachGrantCarriesTheKeysOfItsRoleAndEveryWeakerOne() {
    CedarNodeMaterializedPermissions permissions = new CedarNodeMaterializedPermissions(
        CedarUntypedFilesystemResourceId.build(RESOURCE), NodeSharePermission.READ);
    permissions.setUserRole("viewer-user", ResourceRole.VIEWER);
    permissions.setUserRole("editor-user", ResourceRole.EDITOR);
    permissions.setUserRole("manager-user", ResourceRole.MANAGER);
    permissions.setGroupRole("viewer-group", ResourceRole.VIEWER);
    permissions.setGroupRole("editor-group", ResourceRole.EDITOR);
    permissions.setGroupRole("manager-group", ResourceRole.MANAGER);
    IndexingDocumentDocument document = new IndexingDocumentDocument(RESOURCE);

    document.setMaterializedPermissions(permissions);

    assertEquals(Set.of(
            "viewer-user|viewer",
            "editor-user|viewer", "editor-user|editor",
            "manager-user|viewer", "manager-user|editor", "manager-user|manager"),
        Set.copyOf(document.getUsers()));
    assertEquals(6, document.getUsers().size(), "no user key is repeated");
    assertEquals(6, document.getGroups().size(), "no group key is repeated");
    assertEquals(Set.of(
            "viewer-group|viewer",
            "editor-group|viewer", "editor-group|editor",
            "manager-group|viewer", "manager-group|editor", "manager-group|manager"),
        Set.copyOf(document.getGroups()));
    assertEquals(NodeSharePermission.READ, document.getComputedEverybodyPermission());
  }

  @Test
  void settingThePermissionsAgainReplacesTheEarlierKeys() {
    IndexingDocumentDocument document = new IndexingDocumentDocument(RESOURCE);
    CedarNodeMaterializedPermissions before = new CedarNodeMaterializedPermissions(
        CedarUntypedFilesystemResourceId.build(RESOURCE), NodeSharePermission.READ);
    before.setUserRole("former-manager", ResourceRole.MANAGER);
    before.setGroupRole("former-group", ResourceRole.VIEWER);
    document.setMaterializedPermissions(before);
    CedarNodeMaterializedPermissions after = new CedarNodeMaterializedPermissions(
        CedarUntypedFilesystemResourceId.build(RESOURCE), null);
    after.setUserRole("current-viewer", ResourceRole.VIEWER);

    document.setMaterializedPermissions(after);

    assertEquals(java.util.List.of("current-viewer|viewer"), document.getUsers(), "a revoked grant keeps no key");
    assertEquals(java.util.List.of(), document.getGroups());
    assertNull(document.getComputedEverybodyPermission(), "public read that was withdrawn is withdrawn here too");
  }

  /** The version key, the folders above and the open state are written at the top level of the document. */
  @Test
  void theGraphDerivedSearchFieldsAreWrittenAtTheTopLevel() throws Exception {
    IndexingDocumentDocument document = new IndexingDocumentDocument(RESOURCE);
    document.setVersionKey("0000000001.0000000010.0000000000");
    document.setAncestorFolderIds(List.of("root", "parent"));
    document.setIsOpenEffective(true);

    JsonNode written = JsonMapper.STRICT_MAPPER.valueToTree(document);

    assertEquals("0000000001.0000000010.0000000000", written.path("versionKey").textValue());
    assertEquals("[\"root\",\"parent\"]", written.path("ancestorFolderIds").toString());
    assertTrue(written.path("isOpenEffective").booleanValue());
    assertFalse(written.path("info").has("versionKey"));
  }

  /** An unversioned resource at the root, or one whose facts are unknown, writes none of the three. */
  @Test
  void absentGraphDerivedFieldsAreLeftOut() {
    IndexingDocumentDocument document = new IndexingDocumentDocument(RESOURCE);
    document.setAncestorFolderIds(List.of());

    JsonNode written = JsonMapper.STRICT_MAPPER.valueToTree(document);

    assertFalse(written.has("versionKey"));
    assertFalse(written.has("ancestorFolderIds"));
    assertFalse(written.has("isOpenEffective"));
  }

  /** A document indexed before the fields existed reads back without them, through either mapper. */
  @Test
  void aDocumentIndexedBeforeTheFieldsExistedStillReads() throws Exception {
    String legacy = """
        {"cid":"%s", "users":["u|viewer"], "categories":[],
         "possibleValues":{"valueLabels":["Former Smoker"], "valueConcepts":[], "valueCount":1}}
        """.formatted(RESOURCE);
    for (var mapper : List.of(JsonMapper.STRICT_MAPPER, JsonMapper.TOLERANT_MAPPER)) {
      IndexedDocumentDocument read = mapper.readValue(legacy, IndexedDocumentDocument.class);
      assertNull(read.getVersionKey());
      assertNull(read.getAncestorFolderIds());
      assertNull(read.getIsOpenEffective());
      PossibleValues answers = read.getPossibleValues();
      assertEquals(new PossibleValues(Set.of("Former Smoker"), Set.of(), Set.of(), Set.of(), 1), answers);
      assertEquals(Set.of(), answers.termSources());
      assertEquals(Set.of(), answers.ruleKinds());
      assertNull(answers.answersExpanded());
    }
  }

  @Test
  void aDocumentWithTheFieldsReadsThemBack() throws Exception {
    IndexingDocumentDocument document = new IndexingDocumentDocument(RESOURCE);
    document.setVersionKey("0000000000.0000000000.0000000001");
    document.setAncestorFolderIds(List.of("root"));
    document.setIsOpenEffective(false);
    document.setPossibleValues(new PossibleValues(Set.of(), Set.of(), Set.of(), Set.of(), 5000, Set.of("NCIT"),
        Set.of("bioportal"), Set.of("ontology"), false));

    // A search hit is read with the tolerant mapper, since the written document also carries groups.
    IndexedDocumentDocument read = JsonMapper.TOLERANT_MAPPER.readValue(
        JsonMapper.STRICT_MAPPER.writeValueAsString(document), IndexedDocumentDocument.class);

    assertEquals("0000000000.0000000000.0000000001", read.getVersionKey());
    assertEquals(List.of("root"), read.getAncestorFolderIds());
    assertEquals(Boolean.FALSE, read.getIsOpenEffective());
    assertEquals(document.getPossibleValues(), read.getPossibleValues());
  }
}
