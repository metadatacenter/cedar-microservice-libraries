package org.metadatacenter.bridge;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.model.BiboStatus;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.model.folderserver.extract.FolderServerFolderExtract;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.model.folderserver.extract.FolderServerSchemaArtifactExtract;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.GraphReadPhaseEvent;
import org.metadatacenter.server.ResourceAccess;
import org.metadatacenter.server.ResourcePermissionServiceSession;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.security.model.auth.CurrentUserResourcePermissions;
import org.metadatacenter.server.security.model.permission.resource.ResourceAction;
import org.metadatacenter.server.security.model.permission.resource.ResourceActionPolicy;
import org.metadatacenter.server.security.model.permission.resource.ResourceAuthority;
import org.metadatacenter.server.security.model.permission.resource.ResourceCapability;
import org.metadatacenter.server.security.model.permission.resource.ResourceCapabilityPolicy;

import java.util.List;
import java.util.Map;

public final class PathInfoBuilder {

  private PathInfoBuilder() {
  }

  /**
   * The path from the root to this resource, and nothing more.
   *
   * <p>{@link #getResourcePathExtract} decorates every element of the path with what the current user
   * may do with it, using one fresh batch of access facts. A caller that needs the shape of
   * the path — its ids, names, types and inherited openness — rather than one user's authority over it should ask for it
   * here and not pay for the decoration.
   *
   * <p>Indexing is such a caller, and was the expensive one: it built the decorated path for every
   * resource in the repository, and {@code FolderServerNodeInfo.fromNode} then read a single
   * {@code getId()} off it to learn the parent folder. The permissions, the capabilities and the
   * implicit-open flag were all computed and dropped, for the one user who happened to be running
   * the rebuild.
   */
  public static List<FolderServerResourceExtract> getResourcePath(FolderServiceSession folderSession,
                                                                  FileSystemResource node) {
    try (var phase = GraphReadPhaseEvent.start("path", 1)) {
      List<FolderServerResourceExtract> path = folderSession.findNodePathExtract(node);
      boolean open = false;
      for (var extract : path) {
        open |= Boolean.TRUE.equals(extract.getIsOpen());
        extract.setIsOpenImplicitly(open);
      }
      return path;
    }
  }

  public static List<FolderServerResourceExtract> getResourcePathExtract(CedarRequestContext context,
                                                                         FolderServiceSession folderSession,
                                                                         ResourcePermissionServiceSession permissionSession,
                                                                         FileSystemResource node) {
    List<FolderServerResourceExtract> pathInfo = getResourcePath(folderSession, node);
    var access = permissionSession.getResourceAccess(pathInfo.stream()
        .map(FolderServerResourceExtract::getResourceId).toList());
    decoratePath(context, pathInfo, access);
    return pathInfo;
  }

  /** Decorate an already read path with the same fresh access facts used by its containing response. */
  public static void decoratePath(CedarRequestContext context, List<FolderServerResourceExtract> pathInfo,
                                  Map<String, ResourceAccess> accessById) {
    for (FolderServerResourceExtract extract : pathInfo) {
      var access = accessById.get(extract.getId());
      addCurrentUserPermissions(access == null ? new ResourceAuthority(null, false) : access.authority(), extract);
      extract.setActiveUserCanRead(activeUserCanRead(context, access, extract));
    }
  }

  /**
   * Adds the canonical role, ownership, capability and action projection to one resource extract.
   *
   * <p>A listing offers the actions the resource's details offer. Without them every action-gated
   * menu entry in a folder listing was disabled: copy, populate, publish, create draft and both
   * OpenView changes.
   */
  public static void addCurrentUserPermissions(ResourcePermissionServiceSession permissionSession,
                                               FolderServerResourceExtract extract) {
    addCurrentUserPermissions(permissionSession.getResourceAuthority(extract.getResourceId()), extract);
  }

  /** Reuse the authority that authorized this hit, from the same graph snapshot. */
  public static void addCurrentUserPermissions(
      ResourceAuthority authority,
      FolderServerResourceExtract extract) {
    CurrentUserResourcePermissions permissions = new CurrentUserResourcePermissions();
    permissions.applyAuthority(authority, extract.getType());
    // A node closed by a make-not-open from before the flag was written as false carries no flag at
    // all. It is closed, and must still offer to be opened.
    permissions.setAvailableActions(ResourceActionPolicy.evaluate(extract.getType(), permissions.getCapabilities(),
        Boolean.TRUE.equals(extract.getIsOpen())));
    addVersioningActions(permissions, extract);
    extract.setCurrentUserPermissions(permissions);
  }

  /**
   * The publish and create-draft rules of the graph's own permission updater, read from the version
   * data the listing already carries rather than from one more graph query per entry.
   */
  private static void addVersioningActions(CurrentUserResourcePermissions permissions,
                                           FolderServerResourceExtract extract) {
    if (extract.getType() == CedarResourceType.FOLDER) {
      return;
    }
    if (!permissions.isOwner()) {
      permissions.setCreateDraftErrorKey(CedarErrorKey.VERSIONING_ONLY_BY_OWNER);
      permissions.setPublishErrorKey(CedarErrorKey.VERSIONING_ONLY_BY_OWNER);
      return;
    }
    if (!(extract instanceof FolderServerSchemaArtifactExtract artifact) || !extract.getType().isVersioned()) {
      permissions.setCreateDraftErrorKey(CedarErrorKey.NON_VERSIONED_ARTIFACT_TYPE);
      permissions.setPublishErrorKey(CedarErrorKey.NON_VERSIONED_ARTIFACT_TYPE);
      return;
    }
    boolean latest = Boolean.TRUE.equals(artifact.isLatestVersion());
    if (artifact.getPublicationStatus() != BiboStatus.DRAFT) {
      permissions.setPublishErrorKey(CedarErrorKey.PUBLISH_ONLY_DRAFT);
    } else if (!latest) {
      permissions.setPublishErrorKey(CedarErrorKey.VERSIONING_ONLY_ON_LATEST);
    } else {
      permissions.setActionAvailable(ResourceAction.PUBLISH, true);
    }
    if (artifact.getPublicationStatus() != BiboStatus.PUBLISHED) {
      permissions.setCreateDraftErrorKey(CedarErrorKey.CREATE_DRAFT_ONLY_FROM_PUBLISHED);
    } else if (!latest) {
      permissions.setCreateDraftErrorKey(CedarErrorKey.VERSIONING_ONLY_ON_LATEST);
    } else {
      permissions.setActionAvailable(ResourceAction.CREATE_DRAFT, true);
    }
  }

  private static boolean activeUserCanRead(CedarRequestContext context, @Nullable ResourceAccess access,
                                           FolderServerResourceExtract nodeExtract) {
    CedarUser user = context.getCedarUser();
    if (user == null) {
      throw new IllegalStateException("Reading a path requires a user");
    }
    if (user.has(CedarPermission.READ_NOT_READABLE_NODE)) {
      return true;
    }
    if (nodeExtract instanceof FolderServerFolderExtract folderExtract) {
      if (folderExtract.isRoot() || folderExtract.isSystem()) {
        return false;
      }
    }
    return access != null && ResourceCapabilityPolicy.provides(access.authority(), access.context(),
        user, ResourceCapability.READ_RESOURCE);
  }
}
