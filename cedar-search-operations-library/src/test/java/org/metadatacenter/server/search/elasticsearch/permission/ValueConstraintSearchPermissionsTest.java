package org.metadatacenter.server.search.elasticsearch.permission;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.model.BiboStatus;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.info.FolderServerNodeInfo;
import org.metadatacenter.search.IndexedDocumentDocument;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedPermissions;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.security.model.auth.CurrentUserResourcePermissions;
import org.metadatacenter.server.security.model.auth.NodeSharePermission;
import org.metadatacenter.server.security.model.permission.resource.ResourceAction;
import org.metadatacenter.server.security.model.permission.resource.ResourceCapability;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.server.security.model.user.CedarUser;

import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * What a search hit for a value constraint offers its reader. A search result reads access from the
 * indexed document, so it must reach the same answer as a folder listing: field-equivalent grants, copy
 * for any reader, versioning for the owner alone, and OpenView for managers.
 */
class ValueConstraintSearchPermissionsTest {

  private static final String READER = "https://metadatacenter.org/users/reader";
  private static final String OWNER = "https://metadatacenter.org/users/owner";

  static Stream<Arguments> grants() {
    return Stream.of(
        Arguments.of(List.of(key(READER, ResourceRole.VIEWER)), null, ResourceRole.VIEWER,
            Set.of(ResourceCapability.READ_RESOURCE)),
        Arguments.of(List.of(key(READER, ResourceRole.EDITOR)), null, ResourceRole.EDITOR,
            Set.of(ResourceCapability.READ_RESOURCE, ResourceCapability.UPDATE_RESOURCE,
                ResourceCapability.DELETE_RESOURCE)),
        Arguments.of(List.of(key(READER, ResourceRole.MANAGER)), null, ResourceRole.MANAGER,
            Set.of(ResourceCapability.READ_RESOURCE, ResourceCapability.UPDATE_RESOURCE,
                ResourceCapability.DELETE_RESOURCE, ResourceCapability.MANAGE_GRANTS,
                ResourceCapability.MOVE_RESOURCE, ResourceCapability.MANAGE_OPENVIEW)),
        Arguments.of(List.of(), NodeSharePermission.READ, ResourceRole.VIEWER,
            Set.of(ResourceCapability.READ_RESOURCE)));
  }

  @ParameterizedTest
  @MethodSource("grants")
  void aGrantGivesFieldEquivalentAccessWithoutPopulation(List<String> users,
      NodeSharePermission everybody, ResourceRole role, Set<ResourceCapability> capabilities) {
    for (boolean open : new boolean[]{false, true}) {
      IndexedDocumentDocument document = document(OWNER, BiboStatus.PUBLISHED, true, users, everybody, open);

      CurrentUserResourcePermissions output = update(document, user(READER));

      assertEquals(role, output.getRole());
      assertFalse(output.isOwner());
      assertEquals(capabilities, output.getCapabilities());
      boolean manager = role == ResourceRole.MANAGER;
      assertEquals(manager ? Set.of(ResourceAction.COPY_FROM_RESOURCE,
          open ? ResourceAction.DISABLE_OPENVIEW : ResourceAction.ENABLE_OPENVIEW)
          : Set.of(ResourceAction.COPY_FROM_RESOURCE), output.getAvailableActions());
      assertFalse(output.isCanPopulate());
      assertEquals(manager, output.isCanManageOpenView());
      assertEquals(manager && !open, output.isCanMakeOpen());
      assertEquals(manager && open, output.isCanMakeNotOpen());
      assertFalse(output.isCanCreateDraft());
      assertFalse(output.isCanPublish());
      assertEquals(CedarErrorKey.VERSIONING_ONLY_BY_OWNER, output.getCreateDraftErrorKey());
      assertEquals(CedarErrorKey.VERSIONING_ONLY_BY_OWNER, output.getPublishErrorKey());
    }
  }

  @Test
  void aHitTheReaderHoldsNoKeyForOffersNothing() {
    IndexedDocumentDocument document = document(OWNER, BiboStatus.PUBLISHED, true,
        List.of(key(OWNER, ResourceRole.MANAGER), CedarNodeMaterializedPermissions.getKey(READER, ResourceRole.VIEWER)
            + "-legacy"), null, false);

    CurrentUserResourcePermissions output = update(document, user(READER));

    assertNull(output.getRole());
    assertFalse(output.isCanView());
    assertEquals(Set.of(), output.getCapabilities());
    assertEquals(Set.of(), output.getAvailableActions());
  }

  static Stream<Arguments> ownerVersionStates() {
    return Stream.of(
        Arguments.of(BiboStatus.PUBLISHED, true, false, true, CedarErrorKey.PUBLISH_ONLY_DRAFT, null),
        Arguments.of(BiboStatus.DRAFT, true, true, false, null, CedarErrorKey.CREATE_DRAFT_ONLY_FROM_PUBLISHED),
        Arguments.of(BiboStatus.PUBLISHED, false, false, false, CedarErrorKey.PUBLISH_ONLY_DRAFT,
            CedarErrorKey.VERSIONING_ONLY_ON_LATEST),
        Arguments.of(BiboStatus.DRAFT, null, false, false, CedarErrorKey.VERSIONING_ONLY_ON_LATEST,
            CedarErrorKey.CREATE_DRAFT_ONLY_FROM_PUBLISHED));
  }

  @ParameterizedTest
  @MethodSource("ownerVersionStates")
  void onlyTheOwnerVersionsAConstraintAndOnlyFromTheLatestRevision(BiboStatus status, Boolean latest,
      boolean canPublish, boolean canDraft, CedarErrorKey publishError, CedarErrorKey draftError) {
    IndexedDocumentDocument document = document(OWNER, status, latest, List.of(key(OWNER, ResourceRole.MANAGER)),
        null, false);

    CurrentUserResourcePermissions output = update(document, user(OWNER));

    assertTrue(output.isOwner());
    assertTrue(output.isCanTransferOwnership());
    assertTrue(output.getCapabilities().contains(ResourceCapability.MANAGE_OPENVIEW));
    assertEquals(canPublish, output.isCanPublish());
    assertEquals(canDraft, output.isCanCreateDraft());
    assertEquals(publishError, output.getPublishErrorKey());
    assertEquals(draftError, output.getCreateDraftErrorKey());
    assertTrue(output.isCanCopy());
    assertFalse(output.isCanPopulate());
  }

  @Test
  void administrativeWriteOverrideAddsOpenViewToAConstraint() {
    CedarUser administrator = user(READER);
    administrator.setPermissions(List.of(CedarPermission.READ_NOT_READABLE_NODE.getPermissionName(),
        CedarPermission.WRITE_NOT_WRITABLE_NODE.getPermissionName()));
    IndexedDocumentDocument document = document(OWNER, BiboStatus.PUBLISHED, true, List.of(), null, false);

    CurrentUserResourcePermissions output = update(document, administrator);

    assertNull(output.getRole());
    assertEquals(Set.of(ResourceCapability.READ_RESOURCE, ResourceCapability.UPDATE_RESOURCE,
        ResourceCapability.DELETE_RESOURCE, ResourceCapability.MOVE_RESOURCE, ResourceCapability.MANAGE_OPENVIEW), output.getCapabilities());
    assertEquals(Set.of(ResourceAction.COPY_FROM_RESOURCE, ResourceAction.ENABLE_OPENVIEW), output.getAvailableActions());
  }

  private static CurrentUserResourcePermissions update(IndexedDocumentDocument document, CedarUser user) {
    CurrentUserResourcePermissions output = new CurrentUserResourcePermissions();
    CurrentUserPermissionUpdaterForSearchResource.get(document, user, mock(CedarConfig.class)).update(output);
    return output;
  }

  private static IndexedDocumentDocument document(String owner, BiboStatus status, Boolean latest,
                                                  List<String> users, NodeSharePermission everybody, boolean open) {
    FolderServerNodeInfo info = org.metadatacenter.util.json.JsonMapper.STRICT_MAPPER
        .convertValue(java.util.Map.of(), FolderServerNodeInfo.class);
    info.setId("https://repo.metadatacenter.orgx/value-constraints/10000000-0000-4000-8000-000000000001");
    info.setType(CedarResourceType.VALUE_CONSTRAINT);
    info.setOwnedBy(owner);
    info.setPublicationStatus(status.getValue());
    info.setLatestVersion(latest);
    info.setIsOpen(open);
    IndexedDocumentDocument document = new IndexedDocumentDocument();
    document.setInfo(info);
    document.setUsers(users);
    document.setComputedEverybodyPermission(everybody);
    return document;
  }

  private static CedarUser user(String id) {
    CedarUser user = new CedarUser();
    user.setId(id);
    return user;
  }

  private static String key(String user, ResourceRole role) {
    return CedarNodeMaterializedPermissions.getKey(user, role);
  }
}
