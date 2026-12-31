package org.metadatacenter.server.search.util;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.server.search.elasticsearch.service.ElasticsearchManagementService;
import org.mockito.InOrder;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class IndexUtilsTest {

  private IndexUtils indexUtils;
  private ElasticsearchManagementService managementService;

  @BeforeEach
  void setUp() {
    indexUtils = new IndexUtils(mock(CedarConfig.class, RETURNS_DEEP_STUBS));
    managementService = mock(ElasticsearchManagementService.class);
  }

  @ParameterizedTest
  @EnumSource(value = CedarResourceType.class, mode = EnumSource.Mode.EXCLUDE, names = "FOLDER")
  void indexesEveryNonFolderResourceType(CedarResourceType type) {
    FileSystemResource resource = mock(FileSystemResource.class);
    when(resource.getType()).thenReturn(type);

    assertTrue(indexUtils.needsIndexing(resource));
  }

  static Stream<Arguments> folderIndexingStates() {
    return Stream.of(
        Arguments.of(false, false, true),
        Arguments.of(true, false, false),
        Arguments.of(false, true, false),
        Arguments.of(true, true, false));
  }

  @ParameterizedTest
  @MethodSource("folderIndexingStates")
  void excludesSystemAndUserHomeFolders(boolean system, boolean userHome, boolean expected) {
    FolderServerFolder folder = mock(FolderServerFolder.class);
    when(folder.getType()).thenReturn(CedarResourceType.FOLDER);
    when(folder.isSystem()).thenReturn(system);
    when(folder.isUserHome()).thenReturn(userHome);

    assertTrue(indexUtils.needsIndexing(folder) == expected);
  }

  @Test
  void generatedIndexNameUsesAliasAndSortableTimestamp() {
    String generated = indexUtils.getNewIndexName("cedar-search");

    assertTrue(generated.matches("cedar-search-\\d{4}-\\d{2}-\\d{2}t\\d{6}"), generated);
  }

  @Test
  void rolloverDeletesOnlyPriorIndicesBelongingToExactAliasFamily() throws Exception {
    String alias = "cedar-search";
    String newIndex = "cedar-search-2026-07-31t220000";
    when(managementService.getAllIndices()).thenReturn(List.of(
        "cedar-search-2025-01-01t000000",
        newIndex,
        "cedar-search",
        "cedar-search-backup",
        "cedar-search2-2025-01-01t000000",
        "cedar-rules-2025-01-01t000000",
        ".opensearch-system"));

    indexUtils.deleteOldIndices(managementService, alias, newIndex);

    verify(managementService).deleteIndex("cedar-search-2025-01-01t000000");
    verify(managementService).deleteIndex("cedar-search");
    verify(managementService, never()).deleteIndex(newIndex);
    verify(managementService, never()).deleteIndex("cedar-search-backup");
    verify(managementService, never()).deleteIndex("cedar-search2-2025-01-01t000000");
    verify(managementService, never()).deleteIndex("cedar-rules-2025-01-01t000000");
    verify(managementService, never()).deleteIndex(".opensearch-system");
  }

  @Test
  void verifiedIndexIsPromotedBeforeOldIndicesAreDeleted() throws Exception {
    String alias = "cedar-search";
    String oldIndex = "cedar-search-2026-07-30t220000";
    String newIndex = "cedar-search-2026-07-31t220000";
    when(managementService.countDocuments(newIndex)).thenReturn(42L);
    when(managementService.getAllIndices()).thenReturn(List.of(oldIndex, newIndex));

    indexUtils.verifyAndPromoteIndex(managementService, alias, newIndex, 42L);

    InOrder order = inOrder(managementService);
    order.verify(managementService).refreshIndex(newIndex);
    order.verify(managementService).countDocuments(newIndex);
    order.verify(managementService).replaceAlias(newIndex, alias);
    order.verify(managementService).getAllIndices();
    order.verify(managementService).deleteIndex(oldIndex);
  }

  @Test
  void countMismatchLeavesExistingAliasAndIndicesUntouched() throws Exception {
    String alias = "cedar-search";
    String newIndex = "cedar-search-2026-07-31t220000";
    when(managementService.countDocuments(newIndex)).thenReturn(41L);

    CedarProcessingException error = assertThrows(CedarProcessingException.class,
        () -> indexUtils.verifyAndPromoteIndex(managementService, alias, newIndex, 42L));

    assertTrue(error.getMessage().contains("expected 42 documents but found 41"));
    verify(managementService, never()).replaceAlias(anyString(), anyString());
    verify(managementService, never()).getAllIndices();
    verify(managementService, never()).deleteIndex(anyString());
  }

  @Test
  void refreshFailureLeavesExistingAliasAndIndicesUntouched() throws Exception {
    String alias = "cedar-search";
    String newIndex = "cedar-search-2026-07-31t220000";
    doThrow(new CedarProcessingException("refresh failed"))
        .when(managementService).refreshIndex(newIndex);

    assertThrows(CedarProcessingException.class,
        () -> indexUtils.verifyAndPromoteIndex(managementService, alias, newIndex, 42L));

    verify(managementService, never()).countDocuments(anyString());
    verify(managementService, never()).replaceAlias(anyString(), anyString());
    verify(managementService, never()).getAllIndices();
    verify(managementService, never()).deleteIndex(anyString());
  }

  @Test
  void aliasPromotionFailureDoesNotDeleteOldIndices() throws Exception {
    String alias = "cedar-search";
    String newIndex = "cedar-search-2026-07-31t220000";
    when(managementService.countDocuments(newIndex)).thenReturn(42L);
    when(managementService.replaceAlias(newIndex, alias))
        .thenThrow(new CedarProcessingException("promotion failed"));

    assertThrows(CedarProcessingException.class,
        () -> indexUtils.verifyAndPromoteIndex(managementService, alias, newIndex, 42L));

    verify(managementService, never()).getAllIndices();
    verify(managementService, never()).deleteIndex(anyString());
  }

  @ParameterizedTest
  @ValueSource(strings = {"cedar-search", "cedar-search-2026-07-31t220000"})
  void existingExactAliasFamilyPreventsCreationAndEnsuresMappings(String existingIndex) throws Exception {
    when(managementService.getAllIndices()).thenReturn(List.of(existingIndex));

    indexUtils.ensureIndexAndAliasExist(managementService, "cedar-search");

    verify(managementService, never()).createSearchIndex(anyString());
    verify(managementService, never()).addAlias(anyString(), anyString());
    verify(managementService).ensureSearchIndexMappings(existingIndex);
  }

  @ParameterizedTest
  @ValueSource(strings = {"cedar-search-backup", "cedar-search2-2026-07-31t220000", "cedar-rules-2026-07-31t220000"})
  void similarlyPrefixedForeignIndexDoesNotSuppressRequiredCreation(String foreignIndex) throws Exception {
    when(managementService.getAllIndices()).thenReturn(List.of(foreignIndex));

    indexUtils.ensureIndexAndAliasExist(managementService, "cedar-search");

    verify(managementService).createSearchIndex(anyString());
    verify(managementService).addAlias(anyString(), org.mockito.ArgumentMatchers.eq("cedar-search"));
  }

  @Test
  void emptyClusterCreatesIndexAndAttachesAlias() throws Exception {
    when(managementService.getAllIndices()).thenReturn(List.of());

    indexUtils.ensureIndexAndAliasExist(managementService, "cedar-search");

    verify(managementService).createSearchIndex(anyString());
    verify(managementService).addAlias(anyString(), org.mockito.ArgumentMatchers.eq("cedar-search"));
  }

  @Test
  void allResourceLoaderAdvancesPastEveryPageIncludingExcludedFolders() throws Exception {
    List<String> cursors = new ArrayList<>();
    FolderServerFolder system = new FolderServerFolder();
    system.setId("a-system");
    system.setSystem(true);
    List<FileSystemResource> resources = indexUtils.findAllResources(after -> {
      cursors.add(after);
      return switch (after) {
        case "" -> List.of(system);
        case "a-system" -> List.of(template("b-template"), template("c-template"));
        default -> List.of();
      };
    });
    assertEquals(List.of("b-template", "c-template"), resources.stream().map(FileSystemResource::getId).toList());
    assertEquals(List.of("", "a-system", "c-template"), cursors);
  }

  @Test
  void resourcePageReadFailureEscapesInsteadOfPromotingPartialIndex() {
    assertThrows(CedarProcessingException.class, () -> indexUtils.findAllResources(after -> {
      if (after.isEmpty()) return List.of(template("template-1"));
      throw new CedarProcessingException("neo4j offline");
    }));
  }

  @Test
  void aMissingPageAndANonAdvancingCursorFailInsteadOfPromotingAPartialIndex() {
    assertThrows(CedarProcessingException.class, () -> indexUtils.findAllResources(after -> null));
    assertThrows(CedarProcessingException.class,
        () -> indexUtils.findAllResources(after -> List.of(template("same-id"))));
    assertThrows(CedarProcessingException.class,
        () -> indexUtils.findAllResources(after -> List.of(template("b"), template("a"))));
  }

  @Test
  void changingCountIsOnlyAProgressEstimateAndDoesNotTerminateTheScanEarly() throws Exception {
    IndexingProgress progress = new IndexingProgress();
    progress.setTotal(1);
    assertEquals(2, indexUtils.findAllResources(after -> after.isEmpty()
        ? List.of(template("a"), template("b")) : List.of(), progress).size());
    progress.setTotal(100);
    assertTrue(indexUtils.findAllResources(after -> List.of(), progress).isEmpty());
  }

  private static FolderServerTemplate template(String id) {
    var template = new FolderServerTemplate();
    template.setId(id);
    template.setName(id);
    return template;
  }
}
