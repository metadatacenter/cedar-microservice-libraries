package org.metadatacenter.server.search.elasticsearch.permission;

import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.model.folderserver.info.FolderServerNodeInfo;
import org.metadatacenter.permission.currentuserpermission.CurrentUserPermissionUpdater;
import org.metadatacenter.search.IndexedDocumentDocument;
import org.metadatacenter.server.security.model.auth.CurrentUserResourcePermissions;
import org.metadatacenter.server.security.model.permission.resource.ResourceAuthority;
import org.metadatacenter.server.security.model.permission.resource.ResourceActionPolicy;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.jspecify.annotations.Nullable;

public class CurrentUserPermissionUpdaterForSearchFolder extends AbstractCurrentUserPermissionUpdaterForSearch {

  private CurrentUserPermissionUpdaterForSearchFolder(IndexedDocumentDocument indexedDocument, CedarUser cedarUser,
                                                      CedarConfig cedarConfig) {
    super(indexedDocument, cedarUser, cedarConfig);
  }

  public static CurrentUserPermissionUpdater get(IndexedDocumentDocument indexedDocument, CedarUser cedarUser,
                                                 CedarConfig cedarConfig) {
    return new CurrentUserPermissionUpdaterForSearchFolder(indexedDocument, cedarUser, cedarConfig);
  }

  @Override
  public void update(CurrentUserResourcePermissions currentUserResourcePermissions) {
    ResourceAuthority authority = resourceAuthority();
    FolderServerNodeInfo info = indexedDocument.getInfo();
    currentUserResourcePermissions.applyAccess(authority, resourceCapabilities(authority));
    boolean open = Boolean.TRUE.equals(info.getIsOpen());
    currentUserResourcePermissions.setAvailableActions(ResourceActionPolicy.evaluate(
        info.getType(), currentUserResourcePermissions.getCapabilities(), open));
  }

}
