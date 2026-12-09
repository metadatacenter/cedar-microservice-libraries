package org.metadatacenter.server.permissions;

import org.metadatacenter.id.CedarFilesystemResourceId;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.server.ResourceAccess;
import org.metadatacenter.server.security.model.permission.resource.ResourceCapabilityPolicy;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.model.folderserver.datagroup.ResourceWithOpenFlag;
import org.metadatacenter.outcome.OutcomeWithReason;
import org.metadatacenter.permission.currentuserpermission.CurrentUserPermissionUpdater;
import org.metadatacenter.server.ResourcePermissionServiceSession;
import org.metadatacenter.server.VersionServiceSession;
import org.metadatacenter.server.security.model.auth.CurrentUserResourcePermissions;
import org.metadatacenter.server.security.model.auth.FilesystemResourceWithCurrentUserPermissions;
import org.metadatacenter.server.security.model.permission.resource.ResourceAuthority;
import org.metadatacenter.server.security.model.permission.resource.ResourceAction;
import org.metadatacenter.server.security.model.permission.resource.ResourceActionPolicy;
import org.jspecify.annotations.Nullable;

public class CurrentUserPermissionUpdaterForGraphDbResource extends CurrentUserPermissionUpdater {

  // Absent where only the actions are updated, which read the version session alone.
  private final @Nullable ResourcePermissionServiceSession permissionSession;
  private final VersionServiceSession versionSession;
  private final FilesystemResourceWithCurrentUserPermissions resource;

  private CurrentUserPermissionUpdaterForGraphDbResource(@Nullable ResourcePermissionServiceSession permissionSession, VersionServiceSession versionSession,
                                                         FilesystemResourceWithCurrentUserPermissions resource) {
    this.permissionSession = permissionSession;
    this.versionSession = versionSession;
    this.resource = resource;
  }

  public static CurrentUserPermissionUpdater get(ResourcePermissionServiceSession permissionSession, VersionServiceSession versionSession,
                                                 FilesystemResourceWithCurrentUserPermissions resource) {
    return new CurrentUserPermissionUpdaterForGraphDbResource(permissionSession, versionSession, resource);
  }

  @Override
  public void update(CurrentUserResourcePermissions currentUserResourcePermissions){
    ResourcePermissionServiceSession permissionSession = this.permissionSession;
    if (permissionSession == null) {
      throw new IllegalStateException("An updater built for actions alone cannot update access");
    }
    CedarFilesystemResourceId id = resource.getResourceId();
    ResourceAuthority authority = permissionSession.getResourceAuthority(id);
    currentUserResourcePermissions.applyAccess(authority, permissionSession.getResourceCapabilities(id));
    updateActions(currentUserResourcePermissions, versionSession.userCanPerformVersioning(resource));
  }

  /** Project the access already read with the response's breadcrumbs, without re-reading its node or owner. */
  public static void updateFromAccess(@Nullable ResourceAccess access, @Nullable CedarUser user, VersionServiceSession versionSession,
                                      FilesystemResourceWithCurrentUserPermissions resource) {
    var permissions = resource.getCurrentUserPermissions();
    var authority = access == null ? new ResourceAuthority(null, false) : access.authority();
    permissions.applyAccess(authority, ResourceCapabilityPolicy.evaluate(authority,
        access == null ? null : access.context(), user));
    OutcomeWithReason eligibility = !authority.owner()
        ? OutcomeWithReason.negative(CedarErrorKey.VERSIONING_ONLY_BY_OWNER)
        : !resource.getType().isVersioned()
            ? OutcomeWithReason.negative(CedarErrorKey.NON_VERSIONED_ARTIFACT_TYPE)
            : OutcomeWithReason.positive();
    new CurrentUserPermissionUpdaterForGraphDbResource(null, versionSession, resource)
        .updateActions(permissions, eligibility);
  }

  private void updateActions(CurrentUserResourcePermissions currentUserResourcePermissions,
                             OutcomeWithReason versioningOutcome) {
    Boolean open = resource instanceof ResourceWithOpenFlag resourceWithOpenFlag
        ? resourceWithOpenFlag.isOpen() : null;
    currentUserResourcePermissions.setAvailableActions(ResourceActionPolicy.evaluate(
        resource.getType(), currentUserResourcePermissions.getCapabilities(), open));
    if (versioningOutcome.isNegative()) {
      currentUserResourcePermissions.setCreateDraftErrorKey(versioningOutcome.getReason());
      currentUserResourcePermissions.setPublishErrorKey(versioningOutcome.getReason());
    } else {
      OutcomeWithReason publishOutcome = versionSession.resourceCanBePublished(resource);
      if (publishOutcome.isPositive()) {
        currentUserResourcePermissions.setActionAvailable(ResourceAction.PUBLISH, true);
      } else {
        currentUserResourcePermissions.setPublishErrorKey(publishOutcome.getReason());
      }
      OutcomeWithReason createDraftOutcome = versionSession.resourceCanBeDrafted(resource);
      if (createDraftOutcome.isPositive()) {
        currentUserResourcePermissions.setActionAvailable(ResourceAction.CREATE_DRAFT, true);
      } else {
        currentUserResourcePermissions.setCreateDraftErrorKey(createDraftOutcome.getReason());
      }
    }
  }

}
