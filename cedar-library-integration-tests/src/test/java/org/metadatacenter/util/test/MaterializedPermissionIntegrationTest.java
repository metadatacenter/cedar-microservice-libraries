package org.metadatacenter.util.test;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.basic.FolderServerGroup;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.ResourcePermissionServiceSession;
import org.metadatacenter.server.RevisionPrecondition;
import org.metadatacenter.server.result.BackendCallResult;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedPermissions;
import org.metadatacenter.server.security.model.auth.NodeSharePermission;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionGroup;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionGroupPermissionPair;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionUser;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionUserPermissionPair;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionsRequest;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.server.security.model.user.CedarUser;

import java.util.Map;

/**
 * What {@code getResourceMaterializedPermission} answers, against a real graph.
 *
 * <p>This is the value that becomes the {@code users} and {@code groups} fields of every search index
 * document, so it decides who can find what. It had no test of its own: the callers are covered, and
 * the resolution itself was reached only through them.
 *
 * <p>It is worth its own test because of how it is computed. The roles are resolved by one upward
 * traversal of the ancestor chain, public read is inherited from any folder above, and viewer rows
 * are skipped entirely when Everybody already grants read. Any change to those queries has to
 * preserve these details, and none of them is visible from the callers. The area has already produced one silent defect of this shape — a grantee who was
 * not also an owner was dropped from the materialized list, so a shared artifact never carried its
 * grantee's key and a name search could not find it.
 *
 * <p>Running against embedded Neo4j is the point: these are Cypher traversals, and an assertion on a
 * mocked session would not notice a clause that matches nothing, matches too much, or fails to parse.
 */
@Tag("integration")
public class MaterializedPermissionIntegrationTest {

  private static CedarConfig cedarConfig;
  private static CedarUser user1;
  private static CedarUser user2;
  private static CedarRequestContext user1Context;
  private static CedarFolderId user1HomeId;

  /** Owned by user 1, no grant to anyone else. */
  private static FolderServerArtifact ownedOnly;
  /** Owned by user 1, with user 2 granted VIEWER directly on it. */
  private static FolderServerArtifact sharedViewer;
  /** Owned by user 1, with user 2 granted EDITOR directly on it. */
  private static FolderServerArtifact sharedEditor;
  /** A folder user 2 may view, and an artifact inside it carrying no grant of its own. */
  private static FolderServerFolder sharedFolder;
  private static FolderServerArtifact inheritsFromFolder;
  /** A folder Everybody may view, and an artifact inside it that also grants user 2 VIEWER directly. */
  private static FolderServerFolder publicFolder;
  private static FolderServerArtifact insidePublicFolder;
  /** Owned by user 1, with VIEWER given both to user 2 and to Everybody. */
  private static FolderServerArtifact sharedBothWays;

  @BeforeAll
  public static void oneTimeSetUp() throws Exception {
    EmbeddedCedarNeo4j.startAndRedirectEnvironment(Map.of("CEDAR_REDIS_PERSISTENT_PORT", "1"));
    EmbeddedCedarNeo4j.startRedirectAndSeed(SystemComponent.SERVER_RESOURCE);

    cedarConfig = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE));

    user1 = TestAuthUtil.getTestUser1(cedarConfig);
    user2 = TestAuthUtil.getTestUser2(cedarConfig);
    user1Context = CedarRequestContextFactory.fromUser(user1);
    user1HomeId = CedarDataServices.getInstance().getFolderServiceSession(user1Context).findHomeFolderOf().getResourceId();

    ownedOnly = createTemplate("MP owned only", user1HomeId);
    sharedViewer = createTemplate("MP shared viewer", user1HomeId);
    sharedEditor = createTemplate("MP shared editor", user1HomeId);

    sharedFolder = createFolder("MP shared folder");
    inheritsFromFolder = createTemplate("MP inherits from folder", sharedFolder.getResourceId());

    grantToUser2(sharedViewer, ResourceRole.VIEWER);
    grantToUser2(sharedEditor, ResourceRole.EDITOR);
    grantToUser2(sharedFolder, ResourceRole.VIEWER);

    publicFolder = createFolder("MP public folder");
    insidePublicFolder = createTemplate("MP inside public folder", publicFolder.getResourceId());
    shareWithEverybody(publicFolder);
    grantToUser2(insidePublicFolder, ResourceRole.VIEWER);
    sharedBothWays = createTemplate("MP shared both ways", user1HomeId);
    share(sharedBothWays, ResourceRole.VIEWER, true);
  }

  /**
   * The owner resolves to MANAGER. Each role query returns owners as well as grantees, and the
   * strongest of the three wins, so an owner carries the manager key rather than the viewer one.
   */
  @Test
  public void theOwnerIsAManager() {
    Assertions.assertEquals(ResourceRole.MANAGER, roleOfUser1(ownedOnly),
        "the owner should carry the strongest role, not merely the first one resolved");
  }

  /** An artifact nobody else holds a grant on names only its owner. */
  @Test
  public void anUnsharedArtifactNamesOnlyItsOwner() {
    CedarNodeMaterializedPermissions permissions = materialized(ownedOnly);
    Assertions.assertEquals(ResourceRole.MANAGER, permissions.getUserRoles().get(user1.getId()));
    Assertions.assertNull(permissions.getUserRoles().get(user2.getId()),
        "user 2 holds no grant on this artifact and must not appear in its materialized permissions");
    Assertions.assertEquals(Map.of(), permissions.getDirectUserRoles(),
        "an unshared artifact has no direct non-owner grants");
  }

  /**
   * A direct viewer grant appears as VIEWER. This is the case the earlier defect lost: the grantee is
   * not an owner, and a resolution that binds both to the same variable drops them.
   */
  @Test
  public void aDirectViewerGrantIsMaterialized() {
    CedarNodeMaterializedPermissions permissions = materialized(sharedViewer);
    Assertions.assertEquals(ResourceRole.VIEWER, permissions.getUserRoles().get(user2.getId()),
        "a grantee who is not also an owner must still reach the materialized list");
    Assertions.assertEquals(Map.of(user2.getId(), ResourceRole.VIEWER), permissions.getDirectUserRoles(),
        "direct user grants exclude the owner and record the grantee");
  }

  /** A direct editor grant appears as EDITOR rather than being flattened to viewer. */
  @Test
  public void aDirectEditorGrantKeepsItsRole() {
    CedarNodeMaterializedPermissions permissions = materialized(sharedEditor);
    Assertions.assertEquals(ResourceRole.EDITOR, permissions.getUserRoles().get(user2.getId()),
        "the role is the strongest granted, and editor is stronger than viewer");
    Assertions.assertEquals(Map.of(user2.getId(), ResourceRole.EDITOR), permissions.getDirectUserRoles());
  }

  /**
   * A grant on a folder reaches what the folder contains. This is the traversal the group cascade
   * exists to re-run, and the reason a grant high in the tree touches so much.
   */
  @Test
  public void aGrantOnAFolderReachesTheArtifactsInside() {
    CedarNodeMaterializedPermissions folderPerms = materialized(sharedFolder);
    CedarNodeMaterializedPermissions childPerms = materialized(inheritsFromFolder);
    Assertions.assertEquals(Map.of(user2.getId(), ResourceRole.VIEWER), folderPerms.getDirectUserRoles(),
        "the folder carries the direct grant");
    Assertions.assertEquals(ResourceRole.VIEWER, childPerms.getUserRoles().get(user2.getId()),
        "the artifact carries no grant of its own; its viewer comes from the folder above it");
    Assertions.assertEquals(Map.of(), childPerms.getDirectUserRoles(),
        "an artifact that only inherits from an ancestor folder has no direct grants");
  }

  /** The owner is still a manager on an inherited artifact, alongside the inherited viewer. */
  @Test
  public void inheritanceDoesNotDisplaceTheOwner() {
    CedarNodeMaterializedPermissions permissions = materialized(inheritsFromFolder);
    Assertions.assertEquals(ResourceRole.MANAGER, permissions.getUserRoles().get(user1.getId()));
    Assertions.assertEquals(ResourceRole.VIEWER, permissions.getUserRoles().get(user2.getId()));
  }

  /**
   * Read granted to Everybody on a folder reaches what the folder contains. The artifact carries no
   * public grant of its own, so its public read comes only from the walk up its ancestors, and without
   * that walk other users would stop finding it by search.
   */
  @Test
  public void publicReadOnAFolderReachesTheArtifactsInside() {
    Assertions.assertEquals(NodeSharePermission.READ, materialized(publicFolder).getEverybodyPermission());
    Assertions.assertEquals(NodeSharePermission.READ, materialized(insidePublicFolder).getEverybodyPermission(),
        "the artifact inherits public read from the folder above it");
  }

  /**
   * A viewer grant to user 2 is recorded also where Everybody reads the resource, since a search of Shared
   * with Me finds the resource by it. What Everybody reads is not recorded again for each of its members.
   */
  @Test
  public void aViewerGrantIsRecordedApartFromWhatEverybodyReads() {
    for (FolderServerArtifact given : java.util.List.of(insidePublicFolder, sharedBothWays)) {
      CedarNodeMaterializedPermissions permissions = materialized(given);
      Assertions.assertEquals(NodeSharePermission.READ, permissions.getEverybodyPermission());
      Assertions.assertEquals(ResourceRole.VIEWER, permissions.getUserRoles().get(user2.getId()));
      Assertions.assertEquals(Map.of(user2.getId(), ResourceRole.VIEWER), permissions.getDirectUserRoles());
      Assertions.assertEquals(ResourceRole.MANAGER, permissions.getUserRoles().get(user1.getId()));
      Assertions.assertEquals(java.util.Map.of(), permissions.getGroupRoles(), "Everybody's own role is not recorded");
    }
    CedarNodeMaterializedPermissions publicPerms = materialized(publicFolder);
    Assertions.assertNull(publicPerms.getUserRoles().get(user2.getId()),
        "user 2 reads the public folder only as a member of Everybody");
    Assertions.assertEquals(Map.of(), publicPerms.getDirectUserRoles(),
        "Everybody grants are never recorded in directUserRoles");

    // Batch materialization must match single-node materialization for directUserRoles as well as userRoles.
    var ids = java.util.List.of(ownedOnly.getResourceId(), sharedViewer.getResourceId(), sharedEditor.getResourceId(),
        sharedFolder.getResourceId(), inheritsFromFolder.getResourceId(), publicFolder.getResourceId(),
        insidePublicFolder.getResourceId(), sharedBothWays.getResourceId());
    Map<String, CedarNodeMaterializedPermissions> batch = CedarDataServices.getInstance()
        .getResourcePermissionServiceSession(user1Context).getResourceMaterializedPermissions(ids);
    for (var id : ids) {
      CedarNodeMaterializedPermissions single = CedarDataServices.getInstance()
          .getResourcePermissionServiceSession(user1Context).getResourceMaterializedPermission(id);
      CedarNodeMaterializedPermissions fromBatch = batch.get(id.getId());
      Assertions.assertNotNull(fromBatch, "batch missing " + id.getId());
      Assertions.assertEquals(single.getUserRoles(), fromBatch.getUserRoles(), id.getId());
      Assertions.assertEquals(single.getDirectUserRoles(), fromBatch.getDirectUserRoles(), id.getId());
      Assertions.assertEquals(single.getGroupRoles(), fromBatch.getGroupRoles(), id.getId());
      Assertions.assertEquals(single.getEverybodyPermission(), fromBatch.getEverybodyPermission(), id.getId());
    }
  }

  /**
   * Shared with Me lists what was given to user 2, also where Everybody may read it through a grant on the
   * resource or on a folder above it. What reaches user 2 only because Everybody may read it is left out.
   */
  @Test
  public void sharedWithMeListsWhatWasGivenToTheUserAndNotWhatOnlyEverybodyMayRead() throws Exception {
    java.util.List<String> listed = sharedWith(user2);

    Assertions.assertTrue(listed.contains(sharedViewer.getId()), "a direct grant is listed: " + listed);
    Assertions.assertTrue(listed.contains(sharedFolder.getId()), "a shared folder is listed: " + listed);
    Assertions.assertFalse(listed.contains(publicFolder.getId()), "a public folder is not listed: " + listed);
    Assertions.assertTrue(listed.contains(insidePublicFolder.getId()),
        "a direct grant is listed inside a public folder: " + listed);
    Assertions.assertTrue(listed.contains(sharedBothWays.getId()),
        "a direct grant is listed beside a grant to Everybody: " + listed);
    Assertions.assertEquals(java.util.Set.copyOf(listed).size(), listed.size(), "nothing is listed twice: " + listed);
  }

  /**
   * Shared with Me lists what a user owns inside a folder they cannot open, which no other listing shows
   * them. What they own in a folder shared with them, or with everybody, is reached through that folder. The
   * contents of a folder they own are reached through that folder too, and only a search is given them.
   */
  @Test
  public void sharedWithMeListsWhatAUserOwnsWhereTheyCannotOpenTheFolder() throws Exception {
    FolderServerFolder closed = createFolder("MP closed folder");
    FolderServerArtifact handedOver = createTemplate("MP handed over", closed.getResourceId());
    FolderServerFolder ownFolder = createFolder("MP handed over folder");
    FolderServerArtifact insideOwnFolder = createTemplate("MP inside handed over folder", ownFolder.getResourceId());
    FolderServerArtifact inSharedFolder = createTemplate("MP handed over in shared folder", sharedFolder.getResourceId());
    FolderServerArtifact inPublicFolder = createTemplate("MP handed over in public folder", publicFolder.getResourceId());
    FolderServerArtifact publicAndHandedOver = createTemplate("MP public and handed over", closed.getResourceId());
    shareWithEverybody(publicAndHandedOver);
    for (org.metadatacenter.model.folderserver.basic.FileSystemResource resource : java.util.List.of(
        handedOver, insideOwnFolder, ownFolder, inSharedFolder, inPublicFolder, publicAndHandedOver)) {
      BackendCallResult<?> result = CedarDataServices.getInstance().getResourcePermissionServiceSession(user1Context)
          .transferResourceOwnership(resource.getResourceId(), user2.getResourceId(), RevisionPrecondition.any());
      Assertions.assertFalse(result.isError(), "the transfer should succeed: " + result);
    }

    java.util.List<String> listed = sharedWith(user2);
    Assertions.assertTrue(listed.contains(handedOver.getId()), "in a folder user 2 cannot open: " + listed);
    Assertions.assertTrue(listed.contains(ownFolder.getId()), "a folder there is listed too: " + listed);
    Assertions.assertFalse(listed.contains(insideOwnFolder.getId()), "reached through the folder user 2 owns: " + listed);
    Assertions.assertFalse(listed.contains(inSharedFolder.getId()), "reached through the shared folder: " + listed);
    Assertions.assertFalse(listed.contains(inPublicFolder.getId()), "reached through the public folder: " + listed);
    Assertions.assertTrue(listed.contains(publicAndHandedOver.getId()),
        "in a folder user 2 cannot open, although everybody may read it: " + listed);
    Assertions.assertEquals(java.util.Set.copyOf(listed).size(), listed.size(), "nothing is listed twice: " + listed);

    java.util.List<String> searched = CedarDataServices.getInstance()
        .getFolderServiceSession(CedarRequestContextFactory.fromUser(user2)).ownedElsewhereIds();
    Assertions.assertTrue(searched.containsAll(
        java.util.List.of(handedOver.getId(), ownFolder.getId(), insideOwnFolder.getId())), "a search is given: " + searched);
    Assertions.assertFalse(searched.contains(inSharedFolder.getId()), "a search is given: " + searched);

    java.util.List<String> roots = CedarDataServices.getInstance()
        .getFolderServiceSession(CedarRequestContextFactory.fromUser(user2)).ownedElsewhereRootIds();
    Assertions.assertTrue(roots.containsAll(
        java.util.List.of(handedOver.getId(), ownFolder.getId(), publicAndHandedOver.getId())), "root browse gets: " + roots);
    Assertions.assertFalse(roots.contains(insideOwnFolder.getId()), "root browse does not flatten owned folder: " + roots);
    Assertions.assertFalse(roots.contains(inSharedFolder.getId()), "root browse excludes shared folder: " + roots);

    java.util.List<String> listedForUser1 = sharedWith(user1);
    Assertions.assertFalse(listedForUser1.contains(ownedOnly.getId()), "in user 1's own Home: " + listedForUser1);
    Assertions.assertFalse(listedForUser1.contains(user1HomeId.getId()), "the Home folder itself: " + listedForUser1);
  }

  /** What Shared with Me lists for a user, whose count must agree with it. */
  private static java.util.List<String> sharedWith(CedarUser user) throws Exception {
    org.metadatacenter.server.FolderServiceSession folders = CedarDataServices.getInstance()
        .getFolderServiceSession(CedarRequestContextFactory.fromUser(user));
    java.util.List<CedarResourceType> types = java.util.List.of(CedarResourceType.FOLDER, CedarResourceType.FIELD,
        CedarResourceType.ELEMENT, CedarResourceType.TEMPLATE, CedarResourceType.INSTANCE);
    java.util.List<String> listed = folders.viewSharedWithMe(types,
            org.metadatacenter.server.security.model.user.ResourceVersionFilter.ALL,
            org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter.ALL,
            1000, 0, java.util.List.of("name"))
        .stream().map(org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract::getId).toList();
    Assertions.assertEquals(listed.size(), folders.viewSharedWithMeCount(types,
            org.metadatacenter.server.security.model.user.ResourceVersionFilter.ALL,
            org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter.ALL),
        "the count agrees with the listing");
    return listed;
  }

  // ── fixtures and helpers ───────────────────────────────────────────────────

  private static CedarNodeMaterializedPermissions materialized(org.metadatacenter.model.folderserver.basic.FileSystemResource resource) {
    ResourcePermissionServiceSession session =
        CedarDataServices.getInstance().getResourcePermissionServiceSession(user1Context);
    CedarNodeMaterializedPermissions permissions = session.getResourceMaterializedPermission(resource.getResourceId());
    Assertions.assertNotNull(permissions, "the resource exists, so it has materialized permissions");
    return permissions;
  }

  private static ResourceRole roleOfUser1(org.metadatacenter.model.folderserver.basic.FileSystemResource r) {
    return materialized(r).getUserRoles().get(user1.getId());
  }

  private static ResourceRole roleOfUser2(org.metadatacenter.model.folderserver.basic.FileSystemResource r) {
    return materialized(r).getUserRoles().get(user2.getId());
  }

  private static FolderServerTemplate createTemplate(String name, CedarFolderId parent) {
    FolderServerTemplate artifact = new FolderServerTemplate();
    artifact.setId(cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE));
    artifact.setName(name);
    artifact.setDescription("Created by MaterializedPermissionIntegrationTest");
    artifact.setVersion("1.0.0");
    artifact.setPublicationStatus("bibo:draft");
    artifact.setLatestVersion(true);
    artifact.setLatestDraftVersion(true);
    artifact.setLatestPublishedVersion(false);
    FolderServerArtifact created = CedarDataServices.getInstance().getFolderServiceSession(user1Context)
        .createResourceAsChildOfId(artifact, parent);
    Assertions.assertNotNull(created, "The artifact '" + name + "' should be created");
    return (FolderServerTemplate) created;
  }

  private static FolderServerFolder createFolder(String name) {
    FolderServerFolder folder = new FolderServerFolder();
    folder.setName(name);
    folder.setDescription("Created by MaterializedPermissionIntegrationTest");
    CedarFolderId newFolderId =
        CedarFolderId.build(cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.FOLDER));
    FolderServerFolder created = CedarDataServices.getInstance().getFolderServiceSession(user1Context)
        .createFolderAsChildOfId(folder, user1HomeId, newFolderId);
    Assertions.assertNotNull(created, "The folder '" + name + "' should be created");
    return created;
  }

  private static void shareWithEverybody(org.metadatacenter.model.folderserver.basic.FileSystemResource resource) {
    share(resource, null, true);
  }

  private static void grantToUser2(org.metadatacenter.model.folderserver.basic.FileSystemResource resource,
                                   ResourceRole role) {
    share(resource, role, false);
  }

  /** Replaces the resource's grants with a role for user 2, unless it is null, and Viewer for Everybody if asked. */
  private static void share(org.metadatacenter.model.folderserver.basic.FileSystemResource resource,
                            ResourceRole roleOfUser2, boolean withEverybody) {
    ResourcePermissionsRequest request = new ResourcePermissionsRequest();
    request.setOwner(new ResourcePermissionUser(user1.getId()));
    if (roleOfUser2 != null) {
      request.getUserPermissions().add(new ResourcePermissionUserPermissionPair(
          new ResourcePermissionUser(user2.getId()), roleOfUser2));
    }
    if (withEverybody) {
      FolderServerGroup everybody = CedarDataServices.getInstance().getGroupServiceSession(user1Context)
          .findGroupByName(cedarConfig.getFolderStructureConfig().getEverybodyGroup().getName());
      request.getGroupPermissions().add(new ResourcePermissionGroupPermissionPair(
          new ResourcePermissionGroup(everybody.getId()), ResourceRole.VIEWER));
    }
    BackendCallResult result = CedarDataServices.getInstance().getResourcePermissionServiceSession(user1Context)
        .updateResourcePermissions(resource.getResourceId(), request);
    Assertions.assertFalse(result.isError(), "the grant should succeed: " + result);
  }
}
