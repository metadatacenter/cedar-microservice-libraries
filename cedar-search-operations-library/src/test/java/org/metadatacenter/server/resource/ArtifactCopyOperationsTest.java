package org.metadatacenter.server.resource;

import org.junit.jupiter.api.Test;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.id.CedarTemplateInstanceId;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.basic.FolderServerInstance;
import org.metadatacenter.server.FolderServiceSession;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ArtifactCopyOperationsTest {

  @Test
  void anOrdinaryInstanceCopyKeepsTheOriginalTemplate() throws Exception {
    FolderServiceSession folderSession = mock(FolderServiceSession.class);
    CedarTemplateInstanceId oldId = CedarTemplateInstanceId.build("instance-old");
    CedarTemplateInstanceId newId = CedarTemplateInstanceId.build("instance-new");
    CedarFolderId folderId = CedarFolderId.build("target-folder");
    CedarTemplateId originalTemplateId = CedarTemplateId.build("template-original");
    FolderServerInstance oldInstance = new FolderServerInstance();
    oldInstance.setId(oldId.getId());
    oldInstance.setIsBasedOn(originalTemplateId);
    when(folderSession.findFolderById(folderId)).thenReturn(folder(folderId));
    when(folderSession.findArtifactById(oldId)).thenReturn(oldInstance);
    when(folderSession.createResourceAsChildOfId(any(FolderServerInstance.class), any(CedarFolderId.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    FolderServerInstance copy = (FolderServerInstance) ArtifactCopyOperations.registerCopy(folderSession,
        oldId, newId, folderId, CedarResourceType.INSTANCE, "copy", "description", null, null, null);

    assertEquals(originalTemplateId, copy.getIsBasedOn());
    verify(folderSession).setDerivedFrom(newId, oldId);
  }

  @Test
  void aCloneUsesTheNewTemplateAndExplicitOwner() throws Exception {
    FolderServiceSession folderSession = mock(FolderServiceSession.class);
    CedarTemplateInstanceId oldId = CedarTemplateInstanceId.build("instance-old");
    CedarTemplateInstanceId newId = CedarTemplateInstanceId.build("instance-new");
    CedarFolderId folderId = CedarFolderId.build("target-folder");
    CedarTemplateId newTemplateId = CedarTemplateId.build("template-new");
    CedarUserId ownerId = CedarUserId.build("owner-a");
    FolderServerInstance oldInstance = new FolderServerInstance();
    oldInstance.setId(oldId.getId());
    oldInstance.setIsBasedOn(CedarTemplateId.build("template-original"));
    when(folderSession.findFolderById(folderId)).thenReturn(folder(folderId));
    when(folderSession.findArtifactById(oldId)).thenReturn(oldInstance);
    when(folderSession.createInstanceCloneAsChildOfId(any(FolderServerInstance.class), any(CedarTemplateInstanceId.class),
        any(CedarFolderId.class), any(CedarUserId.class))).thenAnswer(invocation -> invocation.getArgument(0));

    FolderServerInstance clone = (FolderServerInstance) ArtifactCopyOperations.registerCopy(folderSession,
        oldId, newId, folderId, CedarResourceType.INSTANCE, "clone", "description", null,
        newTemplateId, ownerId);

    assertEquals(newTemplateId, clone.getIsBasedOn());
    verify(folderSession).createInstanceCloneAsChildOfId(clone, oldId, folderId, ownerId);
  }

  /**
   * Callers index the copy this returns. It was the node as read before the derived-from link was
   * written, so every copy entered the index without its provenance.
   */
  @Test
  void theRegisteredCopyCarriesItsProvenance() throws Exception {
    FolderServiceSession folderSession = mock(FolderServiceSession.class);
    CedarTemplateInstanceId oldId = CedarTemplateInstanceId.build("instance-old");
    CedarTemplateInstanceId newId = CedarTemplateInstanceId.build("instance-new");
    CedarFolderId folderId = CedarFolderId.build("target-folder");
    FolderServerInstance oldInstance = new FolderServerInstance();
    oldInstance.setId(oldId.getId());
    oldInstance.setIsBasedOn(CedarTemplateId.build("template-original"));
    when(folderSession.findFolderById(folderId)).thenReturn(folder(folderId));
    when(folderSession.findArtifactById(oldId)).thenReturn(oldInstance);
    when(folderSession.createResourceAsChildOfId(any(FolderServerInstance.class), any(CedarFolderId.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));
    when(folderSession.setDerivedFrom(newId, oldId)).thenReturn(true);

    FolderServerArtifact copy = ArtifactCopyOperations.registerCopy(folderSession,
        oldId, newId, folderId, CedarResourceType.INSTANCE, "copy", "description", null, null, null);

    assertEquals(oldId.getId(), copy.getDerivedFrom().getId());
  }

  /**
   * A copy of a published value constraint starts an independent series: a new draft 0.0.1 that is the
   * latest draft of its own chain and derives from the source.
   */
  @Test
  void aValueConstraintCopyIsANewDraftSeriesDerivedFromTheSource() throws Exception {
    FolderServiceSession folderSession = mock(FolderServiceSession.class);
    var oldId = org.metadatacenter.id.CedarValueConstraintId.build(
        "https://repo.metadatacenter.orgx/value-constraints/10000000-0000-4000-8000-000000000001");
    var newId = org.metadatacenter.id.CedarValueConstraintId.build(
        "https://repo.metadatacenter.orgx/value-constraints/10000000-0000-4000-8000-000000000099");
    CedarFolderId folderId = CedarFolderId.build("target-folder");
    var source = new org.metadatacenter.model.folderserver.basic.FolderServerValueConstraint();
    source.setId(oldId.getId());
    source.setVersion("1.2.2");
    source.setPublicationStatus(org.metadatacenter.model.BiboStatus.PUBLISHED.getValue());
    when(folderSession.findFolderById(folderId)).thenReturn(folder(folderId));
    when(folderSession.findArtifactById(oldId)).thenReturn(source);
    when(folderSession.createResourceAsChildOfId(any(FolderServerArtifact.class), any(CedarFolderId.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));
    when(folderSession.setDerivedFrom(newId, oldId)).thenReturn(true);

    FolderServerArtifact copy = ArtifactCopyOperations.registerCopy(folderSession, oldId, newId, folderId,
        CedarResourceType.VALUE_CONSTRAINT, "Specimen identifier copy", "description", null, null, null);

    var constraint = org.junit.jupiter.api.Assertions.assertInstanceOf(
        org.metadatacenter.model.folderserver.basic.FolderServerValueConstraint.class, copy);
    assertEquals(newId.getId(), constraint.getId());
    assertEquals(org.metadatacenter.model.ResourceVersion.ZERO_ZERO_ONE, constraint.getVersion());
    assertEquals(org.metadatacenter.model.BiboStatus.DRAFT, constraint.getPublicationStatus());
    assertEquals(Boolean.TRUE, constraint.isLatestDraftVersion());
    assertEquals(Boolean.FALSE, constraint.isLatestPublishedVersion());
    assertEquals(oldId.getId(), constraint.getDerivedFrom().getId());
  }

  /** The elements a copied template includes are read from the document its registration commits. */
  @Test
  void aCopyIsRegisteredWithTheDocumentItWasGiven() throws Exception {
    FolderServiceSession folderSession = mock(FolderServiceSession.class);
    CedarTemplateId oldId = CedarTemplateId.build("template-old");
    CedarTemplateId newId = CedarTemplateId.build("template-new");
    CedarFolderId folderId = CedarFolderId.build("target-folder");
    var source = new org.metadatacenter.model.folderserver.basic.FolderServerTemplate();
    source.setId(oldId.getId());
    when(folderSession.findFolderById(folderId)).thenReturn(folder(folderId));
    when(folderSession.findArtifactById(oldId)).thenReturn(source);
    when(folderSession.createResourceWithCleanup(any(FolderServerArtifact.class), eq(folderId), eq("job"), isNull(),
        eq("{\"a\":1}"))).thenAnswer(invocation -> invocation.getArgument(0));

    FolderServerArtifact copy = ArtifactCopyOperations.registerCopy(folderSession, oldId, newId, folderId,
        CedarResourceType.TEMPLATE, "copy", "description", null, null, null, "job", null, "{\"a\":1}");

    assertEquals(newId.getId(), copy.getId());
    verify(folderSession).setDerivedFrom(newId, oldId);
  }

  private static FolderServerFolder folder(CedarFolderId folderId) {
    FolderServerFolder folder = new FolderServerFolder();
    folder.setId(folderId.getId());
    return folder;
  }
}
