package org.metadatacenter.util.test;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.id.CedarArtifactId;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.ResourcePermissionServiceSession;
import org.metadatacenter.server.RevisionConflictException;
import org.metadatacenter.server.RevisionPrecondition;
import org.metadatacenter.server.VersionedResource;
import org.metadatacenter.server.result.BackendCallResult;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionUser;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionUserPermissionPair;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionsRequest;
import org.metadatacenter.server.security.model.user.CedarUser;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Direct tests of folder reparenting through FolderServiceSession.moveFolder, against an
 * in-process Neo4j. The move (Neo4JProxyFolder.moveFolder) deletes the single incoming CONTAINS
 * relation, creates one from the new parent, updates the folder's parentFolderId property, and
 * advances _cedarRevision on the moved folder and both parents. A folder's path is computed on
 * demand from the CONTAINS chain (addPathAndParentId, findFolderByPath), and permissions are
 * resolved by walking the same chain at query time. The session applies no ACL check; the resource
 * server's command layer authorizes before calling.
 */
@Tag("integration")
public class WorkspaceFolderMoveIntegrationTest {

  private static CedarConfig cedarConfig;
  private static CedarUser user1;
  private static CedarUser user2;
  private static CedarRequestContext user1Context;
  private static CedarRequestContext user2Context;
  private static CedarFolderId user1HomeId;
  private static String user1HomePath;

  @BeforeAll
  public static void oneTimeSetUp() throws Exception {
    // The Redis redirection must be in place before startRedirectAndSeed builds the CedarConfig
    // singleton from the environment
    EmbeddedCedarNeo4j.startAndRedirectEnvironment(Map.of("CEDAR_REDIS_PERSISTENT_PORT", "1"));
    EmbeddedCedarNeo4j.startRedirectAndSeed(SystemComponent.SERVER_RESOURCE);

    cedarConfig = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE));

    user1 = TestAuthUtil.getTestUser1(cedarConfig);
    user2 = TestAuthUtil.getTestUser2(cedarConfig);
    user1Context = CedarRequestContextFactory.fromUser(user1);
    user2Context = CedarRequestContextFactory.fromUser(user2);

    FolderServiceSession user1Folders = CedarDataServices.getInstance().getFolderServiceSession(user1Context);
    FolderServerFolder home = user1Folders.findHomeFolderOf();
    user1HomeId = home.getResourceId();
    user1Folders.addPathAndParentId(home);
    user1HomePath = home.getPath();
    Assertions.assertNotNull(user1HomePath, "The home folder should have a computable path");
  }

  private static FolderServiceSession foldersOf(CedarRequestContext context) {
    return CedarDataServices.getInstance().getFolderServiceSession(context);
  }

  private static FolderServerFolder createFolderUnder(CedarFolderId parentId, String name) {
    FolderServerFolder newFolder = new FolderServerFolder();
    newFolder.setName(name);
    newFolder.setDescription("Created by WorkspaceFolderMoveIntegrationTest");
    CedarFolderId newFolderId = cedarConfig.getLinkedDataUtil().buildNewLinkedDataIdObject(CedarFolderId.class);
    FolderServerFolder created = foldersOf(user1Context).createFolderAsChildOfId(newFolder, parentId, newFolderId);
    Assertions.assertNotNull(created, "The folder '" + name + "' should be created");
    return created;
  }

  private static FolderServerArtifact createTemplateUnder(CedarFolderId parentId, String name) {
    FolderServerTemplate template = new FolderServerTemplate();
    template.setId(cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE));
    template.setName(name);
    template.setDescription("Created by WorkspaceFolderMoveIntegrationTest");
    template.setVersion("0.0.1");
    template.setPublicationStatus("bibo:draft");
    template.setLatestVersion(true);
    template.setLatestDraftVersion(true);
    template.setLatestPublishedVersion(false);
    FolderServerArtifact created = foldersOf(user1Context).createResourceAsChildOfId(template, parentId);
    Assertions.assertNotNull(created, "The template '" + name + "' should be created");
    return created;
  }

  /**
   * Search asks once per page which of its results sit inside an open folder, the question a folder
   * listing answers from the path above its entries. A resource's own flag does not count, and the
   * answer follows the resource when it moves.
   */
  @Test
  public void aResourceIsOpenThroughAFolderOnlyWhileAFolderAboveItIsOpen() {
    FolderServiceSession user1Folders = foldersOf(user1Context);
    FolderServerFolder open = createFolderUnder(user1HomeId, "Open Through Root");
    FolderServerFolder nested = createFolderUnder(open.getResourceId(), "Open Through Nested");
    FolderServerArtifact deep = createTemplateUnder(nested.getResourceId(), "Open Through Deep");
    FolderServerFolder closed = createFolderUnder(user1HomeId, "Open Through Closed");
    FolderServerArtifact outside = createTemplateUnder(closed.getResourceId(), "Open Through Outside");
    List<String> page = List.of(open.getId(), nested.getId(), deep.getId(), closed.getId(), outside.getId());
    Assertions.assertEquals(Set.of(), user1Folders.findResourcesOpenThroughAFolder(page));

    Assertions.assertTrue(user1Folders.setOpen(open.getResourceId()));
    Assertions.assertEquals(Set.of(nested.getId(), deep.getId()), user1Folders.findResourcesOpenThroughAFolder(page),
        "everything below the open folder, and not the folder itself");

    Assertions.assertTrue(user1Folders.moveResource(CedarArtifactId.build(deep.getId(), CedarResourceType.TEMPLATE),
        closed.getResourceId()));
    Assertions.assertEquals(Set.of(nested.getId()), user1Folders.findResourcesOpenThroughAFolder(page),
        "a resource moved out of the open folder is no longer open through it");

    Assertions.assertTrue(user1Folders.setNotOpen(open.getResourceId()));
    Assertions.assertEquals(Set.of(), user1Folders.findResourcesOpenThroughAFolder(page));
    Assertions.assertEquals(Set.of(), user1Folders.findResourcesOpenThroughAFolder(List.of()));
  }

  @Test
  public void moveFolderReparentsAndPathsFollow() {
    FolderServiceSession user1Folders = foldersOf(user1Context);

    FolderServerFolder oldParent = createFolderUnder(user1HomeId, "Move Old Parent");
    FolderServerFolder subject = createFolderUnder(oldParent.getResourceId(), "Move Subject");
    FolderServerFolder grandchild = createFolderUnder(subject.getResourceId(), "Move Grandchild");
    FolderServerFolder newParent = createFolderUnder(user1HomeId, "Move New Parent");

    Assertions.assertTrue(user1Folders.moveFolder(subject.getResourceId(), newParent.getResourceId()),
        "Moving the subject under the sibling should succeed");

    Assertions.assertNull(
        user1Folders.findFilesystemResourceByParentFolderIdAndName(oldParent.getResourceId(), "Move Subject"),
        "The old parent should no longer list the moved folder");
    FileSystemResource listedInNewParent =
        user1Folders.findFilesystemResourceByParentFolderIdAndName(newParent.getResourceId(), "Move Subject");
    Assertions.assertNotNull(listedInNewParent, "The new parent should list the moved folder");
    Assertions.assertEquals(subject.getId(), listedInNewParent.getId(),
        "The listing under the new parent should be the same node");

    // The path is computed from the CONTAINS chain, so it reflects the move without any update
    FolderServerFolder movedFresh = user1Folders.findFolderById(subject.getResourceId());
    user1Folders.addPathAndParentId(movedFresh);
    Assertions.assertEquals(user1HomePath + "/Move New Parent", movedFresh.getParentPath(),
        "The moved folder's parent path should be the new parent's path");
    Assertions.assertEquals(user1HomePath + "/Move New Parent/Move Subject", movedFresh.getPath(),
        "The moved folder's own path should sit under the new parent");

    // The subtree moved with its root: the grandchild resolves on the new path, not the old one
    FolderServerFolder resolvedGrandchild =
        user1Folders.findFolderByPath(user1HomePath + "/Move New Parent/Move Subject/Move Grandchild");
    Assertions.assertNotNull(resolvedGrandchild, "The grandchild should resolve through the new path");
    Assertions.assertEquals(grandchild.getId(), resolvedGrandchild.getId(),
        "The grandchild resolved through the new path should be the same node");
    Assertions.assertNull(
        user1Folders.findFolderByPath(user1HomePath + "/Move Old Parent/Move Subject/Move Grandchild"),
        "The grandchild should no longer resolve through the old path");
  }

  @Test
  public void moveFolderRefusesSelfAndDescendantTargets() {
    FolderServiceSession user1Folders = foldersOf(user1Context);

    FolderServerFolder a = createFolderUnder(user1HomeId, "Cycle Guard A");
    FolderServerFolder b = createFolderUnder(a.getResourceId(), "Cycle Guard B");
    FolderServerFolder c = createFolderUnder(b.getResourceId(), "Cycle Guard C");

    // The proxy rejects both degenerate targets up front: a folder can be moved neither onto
    // itself nor under its own descendant (which would detach the subtree into a cycle)
    Assertions.assertFalse(user1Folders.moveFolder(a.getResourceId(), a.getResourceId()),
        "Moving a folder onto itself should be refused");
    Assertions.assertFalse(user1Folders.moveFolder(a.getResourceId(), c.getResourceId()),
        "Moving a folder under its own grandchild should be refused");

    // The refused moves should leave the tree untouched
    FileSystemResource aStillUnderHome =
        user1Folders.findFilesystemResourceByParentFolderIdAndName(user1HomeId, "Cycle Guard A");
    Assertions.assertNotNull(aStillUnderHome, "The top folder should still sit under the home folder");
    Assertions.assertEquals(a.getId(), aStillUnderHome.getId(),
        "The top folder under home should be the original node");
    FileSystemResource bStillUnderA =
        user1Folders.findFilesystemResourceByParentFolderIdAndName(a.getResourceId(), "Cycle Guard B");
    Assertions.assertNotNull(bStillUnderA, "The middle folder should still sit under the top folder");
  }

  @Test
  public void failedFolderMoveLeavesTheOriginalParentIntact() {
    FolderServiceSession user1Folders = foldersOf(user1Context);
    FolderServerFolder oldParent = createFolderUnder(user1HomeId, "Failed Folder Move Parent");
    FolderServerFolder subject = createFolderUnder(oldParent.getResourceId(), "Failed Folder Move Subject");
    CedarFolderId missingTarget = cedarConfig.getLinkedDataUtil().buildNewLinkedDataIdObject(CedarFolderId.class);

    Assertions.assertFalse(user1Folders.moveFolder(subject.getResourceId(), missingTarget),
        "A move to a missing target should fail");
    FileSystemResource stillUnderOldParent = user1Folders.findFilesystemResourceByParentFolderIdAndName(
        oldParent.getResourceId(), subject.getName());
    Assertions.assertNotNull(stillUnderOldParent, "A failed move must not orphan the folder");
    Assertions.assertEquals(subject.getId(), stillUnderOldParent.getId());
  }

  @Test
  public void artifactMoveIsAtomicAndReparentsTheSameNode() {
    FolderServiceSession user1Folders = foldersOf(user1Context);
    FolderServerFolder oldParent = createFolderUnder(user1HomeId, "Artifact Move Old Parent");
    FolderServerFolder newParent = createFolderUnder(user1HomeId, "Artifact Move New Parent");
    FolderServerArtifact artifact = createTemplateUnder(oldParent.getResourceId(), "Artifact Move Subject");
    CedarArtifactId artifactId = CedarArtifactId.build(artifact.getId(), artifact.getType());
    CedarFolderId missingTarget = cedarConfig.getLinkedDataUtil().buildNewLinkedDataIdObject(CedarFolderId.class);

    Assertions.assertFalse(user1Folders.moveResource(artifactId, missingTarget),
        "A move to a missing target should fail");
    Assertions.assertNotNull(user1Folders.findFilesystemResourceByParentFolderIdAndName(
        oldParent.getResourceId(), artifact.getName()), "A failed move must not orphan the artifact");

    Assertions.assertTrue(user1Folders.moveResource(artifactId, newParent.getResourceId()),
        "Moving the artifact under an existing folder should succeed");
    Assertions.assertNull(user1Folders.findFilesystemResourceByParentFolderIdAndName(
        oldParent.getResourceId(), artifact.getName()));
    FileSystemResource moved = user1Folders.findFilesystemResourceByParentFolderIdAndName(
        newParent.getResourceId(), artifact.getName());
    Assertions.assertNotNull(moved);
    Assertions.assertEquals(artifact.getId(), moved.getId());
  }

  @Test
  public void conditionalArtifactMoveChecksAndAdvancesAllAffectedRevisions() {
    FolderServiceSession folders = foldersOf(user1Context);
    FolderServerFolder oldParent = createFolderUnder(user1HomeId, "Conditional Artifact Old Parent");
    FolderServerFolder newParent = createFolderUnder(user1HomeId, "Conditional Artifact New Parent");
    FolderServerArtifact artifact = createTemplateUnder(oldParent.getResourceId(), "Conditional Artifact");
    CedarArtifactId artifactId = CedarArtifactId.build(artifact.getId(), artifact.getType());

    VersionedResource<FolderServerArtifact> before = folders.findVersionedArtifactById(artifactId);
    long oldParentBefore = folders.findVersionedFolderById(oldParent.getResourceId()).revision();
    long newParentBefore = folders.findVersionedFolderById(newParent.getResourceId()).revision();
    Assertions.assertThrows(RevisionConflictException.class, () -> folders.moveResource(
        artifactId, newParent.getResourceId(), RevisionPrecondition.exact(before.revision() + 1)));

    VersionedResource<FolderServerArtifact> moved = folders.moveResource(
        artifactId, newParent.getResourceId(), RevisionPrecondition.exact(before.revision()));
    Assertions.assertNotNull(moved);
    Assertions.assertEquals(before.revision() + 1, moved.revision());
    Assertions.assertEquals(oldParentBefore + 1,
        folders.findVersionedFolderById(oldParent.getResourceId()).revision());
    Assertions.assertEquals(newParentBefore + 1,
        folders.findVersionedFolderById(newParent.getResourceId()).revision());
    Assertions.assertThrows(RevisionConflictException.class, () -> folders.moveResource(
        artifactId, oldParent.getResourceId(), RevisionPrecondition.exact(before.revision())));
  }

  @Test
  public void movingOutOfAGrantedSubtreeRevokesInheritedAccess() {
    FolderServiceSession user1Folders = foldersOf(user1Context);

    FolderServerFolder grantedRoot = createFolderUnder(user1HomeId, "Grant Root");
    FolderServerFolder child = createFolderUnder(grantedRoot.getResourceId(), "Grant Child");
    FolderServerFolder neutral = createFolderUnder(user1HomeId, "Grant Neutral");

    ResourcePermissionsRequest request = new ResourcePermissionsRequest();
    request.setOwner(new ResourcePermissionUser(user1.getId()));
    request.getUserPermissions().add(new ResourcePermissionUserPermissionPair(
        new ResourcePermissionUser(user2.getId()), ResourceRole.VIEWER));
    BackendCallResult result = CedarDataServices.getInstance().getResourcePermissionServiceSession(user1Context)
        .updateResourcePermissions(grantedRoot.getResourceId(), request);
    Assertions.assertFalse(result.isError(), "The permission update should succeed");

    ResourcePermissionServiceSession user2Permissions =
        CedarDataServices.getInstance().getResourcePermissionServiceSession(user2Context);
    Assertions.assertTrue(user2Permissions.userHasRole(child.getResourceId(), ResourceRole.VIEWER),
        "Before the move, user2 should read the child through the grant on its parent");

    Assertions.assertTrue(user1Folders.moveFolder(child.getResourceId(), neutral.getResourceId()),
        "Moving the child under the ungranted sibling should succeed");

    // Access is derived from the current ancestor chain at query time; leaving the granted
    // subtree severs it, with no revocation step involved
    Assertions.assertFalse(user2Permissions.userHasRole(child.getResourceId(), ResourceRole.VIEWER),
        "After the move, user2 should no longer read the child");
    Assertions.assertTrue(user2Permissions.userHasRole(grantedRoot.getResourceId(), ResourceRole.VIEWER),
        "The grant on the original folder itself should be unaffected");
  }

}
