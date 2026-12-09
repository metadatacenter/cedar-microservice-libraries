package org.metadatacenter.model.folderserver.datagroup;

import org.jspecify.annotations.Nullable;

public class FolderDataGroup {

  private boolean userHome;
  private boolean system;
  private boolean root;
  private @Nullable String parentFolderId;
  private boolean open;

  @SuppressWarnings("NullAway.Init")
  public FolderDataGroup() {
  }

  public boolean isUserHome() {
    return userHome;
  }

  public void setUserHome(boolean userHome) {
    this.userHome = userHome;
  }

  public boolean isSystem() {
    return system;
  }

  public void setSystem(boolean system) {
    this.system = system;
  }

  public boolean isRoot() {
    return root;
  }

  public void setRoot(boolean root) {
    this.root = root;
  }

  public @Nullable String getParentFolderId() {
    return parentFolderId;
  }

  public void setParentFolderId(@Nullable String parentFolderId) {
    this.parentFolderId = parentFolderId;
  }

  public boolean isOpen() {
    return open;
  }

  public void setOpen(boolean open) {
    this.open = open;
  }
}
