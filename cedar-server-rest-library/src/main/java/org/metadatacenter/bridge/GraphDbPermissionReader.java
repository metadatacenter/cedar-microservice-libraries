package org.metadatacenter.bridge;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.exception.CedarObjectNotFoundException;
import org.metadatacenter.id.CedarArtifactId;
import org.metadatacenter.id.CedarCategoryId;
import org.metadatacenter.id.CedarFilesystemResourceId;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerCategory;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.currentuserpermissions.FolderServerArtifactCurrentUserReport;
import org.metadatacenter.model.folderserver.currentuserpermissions.FolderServerCategoryCurrentUserReport;
import org.metadatacenter.model.folderserver.currentuserpermissions.FolderServerFolderCurrentUserReport;
import org.metadatacenter.model.folderserver.currentuserpermissions.FolderServerResourceCurrentUserReport;
import org.metadatacenter.model.folderserver.currentuserpermissions.FolderServerTemplateCurrentUserReport;
import org.metadatacenter.permission.currentuserpermission.CurrentUserCategoryPermissionUpdater;
import org.metadatacenter.permission.currentuserpermission.CurrentUserPermissionUpdater;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.*;
import org.metadatacenter.server.permissions.CurrentUserPermissionUpdaterForGraphDbCategory;
import org.metadatacenter.server.permissions.CurrentUserPermissionUpdaterForGraphDbFolder;
import org.metadatacenter.server.permissions.CurrentUserPermissionUpdaterForGraphDbResource;
import org.metadatacenter.server.security.model.auth.FilesystemResourceWithCurrentUserPermissions;

import java.util.ArrayList;

public class GraphDbPermissionReader {

  private GraphDbPermissionReader() {
  }

  public static @Nullable FolderServerArtifactCurrentUserReport getArtifactCurrentUserReport(CedarRequestContext context, FolderServiceSession folderSession,
                                                                                   ResourcePermissionServiceSession permissionSession,
                                                                                   @Nullable CedarArtifactId artifactId) throws CedarException {
    // No identifier asks for no report, and reads nothing.
    if (artifactId == null) {
      return null;
    }
    FolderServerArtifact artifact = folderSession.findArtifactById(artifactId);
    if (artifact == null) {
      throw new CedarObjectNotFoundException("The artifact can not be found by id")
          .errorKey(CedarErrorKey.ARTIFACT_NOT_FOUND)
          .parameter("id", artifactId);
    }

    return getArtifactCurrentUserReportForResource(context, folderSession, permissionSession, artifact);
  }

  /** The body and ETag caller may already hold the same versioned artifact read. */
  public static FolderServerArtifactCurrentUserReport getArtifactCurrentUserReportForResource(
      CedarRequestContext context, FolderServiceSession folderSession,
      ResourcePermissionServiceSession permissionSession, FolderServerArtifact artifact) {
    var access = preparePath(context, folderSession, permissionSession, artifact);
    var report = (FolderServerArtifactCurrentUserReport) FolderServerResourceCurrentUserReport.fromResource(artifact);
    if (report instanceof FolderServerTemplateCurrentUserReport templateReport) {
      try (var phase = GraphReadPhaseEvent.start("report-instance-count", 1)) {
        templateReport.setNumberOfInstances(
            folderSession.getNumberOfInstances((CedarTemplateId) templateReport.getResourceId()));
      }
    }
    decorateResourceWithCurrentUserPermissions(context, report, access);
    return report;
  }

  /** Read the path once and access facts once for both the resource and all its breadcrumbs. */
  public static @Nullable ResourceAccess preparePath(CedarRequestContext context, FolderServiceSession folderSession,
      ResourcePermissionServiceSession permissionSession,
      FileSystemResource resource) {
    var path = PathInfoBuilder.getResourcePath(folderSession, resource);
    folderSession.addPathAndParentId(resource, path);
    try (var phase = GraphReadPhaseEvent.start("report-access", path.size() + 1)) {
      var ids = new ArrayList<CedarFilesystemResourceId>();
      ids.add(resource.getResourceId());
      path.forEach(entry -> ids.add(entry.getResourceId()));
      var access = permissionSession.getResourceAccess(ids);
      PathInfoBuilder.decoratePath(context, path, access);
      resource.setPathInfo(path);
      return access.get(resource.getId());
    }
  }

  public static void decorateResourceWithCurrentUserPermissions(CedarRequestContext context,
      FilesystemResourceWithCurrentUserPermissions resource, @Nullable ResourceAccess access) {
    try (var phase = GraphReadPhaseEvent.start("report-actions", 1)) {
      CurrentUserPermissionUpdaterForGraphDbResource.updateFromAccess(access, context.getCedarUser(),
          CedarDataServices.getInstance().getVersionServiceSession(context), resource);
    }
  }

  public static void decorateResourceWithCurrentUserPermissions(CedarRequestContext context, ResourcePermissionServiceSession permissionSession,
                                                                FilesystemResourceWithCurrentUserPermissions resource) {
    VersionServiceSession versionSession = CedarDataServices.getInstance().getVersionServiceSession(context);
    CurrentUserPermissionUpdater cupu = CurrentUserPermissionUpdaterForGraphDbResource.get(permissionSession, versionSession, resource);
    cupu.update(resource.getCurrentUserPermissions());
  }

  public static @Nullable FolderServerFolderCurrentUserReport getFolderCurrentUserReport(CedarRequestContext context, FolderServiceSession folderSession,
                                                                               ResourcePermissionServiceSession permissionSession,
                                                                               @Nullable CedarFolderId folderId) throws CedarException {
    // No identifier asks for no report, and reads nothing.
    if (folderId == null) {
      return null;
    }
    FolderServerFolder folder = folderSession.findFolderById(folderId);
    if (folder == null) {
      throw new CedarObjectNotFoundException("The folder can not be found by id")
          .errorKey(CedarErrorKey.FOLDER_NOT_FOUND)
          .parameter("id", folderId);
    }

    return getFolderCurrentUserReport(context, folderSession, permissionSession, folder);
  }

  public static FolderServerFolderCurrentUserReport getFolderCurrentUserReport(
      CedarRequestContext context, FolderServiceSession folderSession,
      ResourcePermissionServiceSession permissionSession, FolderServerFolder folder) throws CedarException {
    var access = preparePath(context, folderSession, permissionSession, folder);
    FolderServerFolderCurrentUserReport folderReport =
        (FolderServerFolderCurrentUserReport) FolderServerResourceCurrentUserReport.fromResource(folder);
    CurrentUserPermissionUpdaterForGraphDbFolder.updateFromAccess(access, context.getCedarUser(), folderReport);
    return folderReport;
  }

  public static @Nullable FolderServerCategoryCurrentUserReport getCategoryCurrentUserReport(CategoryServiceSession categorySession,
                                                                                   CategoryPermissionServiceSession categoryPermissionSession,
                                                                                   @Nullable CedarCategoryId categoryId) throws CedarException {
    // No identifier asks for no report, and reads nothing.
    if (categoryId == null) {
      return null;
    }
    FolderServerCategory category = categorySession.getCategoryById(categoryId);
    if (category == null) {
      throw new CedarObjectNotFoundException("The category can not be found by id")
          .errorKey(CedarErrorKey.CATEGORY_NOT_FOUND)
          .parameter("id", categoryId);
    }

    FolderServerCategoryCurrentUserReport categoryReport = FolderServerCategoryCurrentUserReport.fromCategory(category);

    decorateCategoryWithCurrentUserPermissions(categoryPermissionSession, categoryReport);

    return categoryReport;
  }

  private static void decorateCategoryWithCurrentUserPermissions(CategoryPermissionServiceSession categoryPermissionSession,
                                                                 FolderServerCategoryCurrentUserReport categoryReport) {
    CurrentUserCategoryPermissionUpdater cupu = CurrentUserPermissionUpdaterForGraphDbCategory.get(categoryPermissionSession, categoryReport);
    cupu.update(categoryReport.getCurrentUserPermissions());
  }

}
