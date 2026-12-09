package org.metadatacenter.model.folderserver.datagroup;

import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;

import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

public class ParentPathInfoGroup {

  protected @Nullable String path;
  protected @Nullable String parentPath;
  private List<FolderServerResourceExtract> pathInfo;

  @SuppressWarnings("NullAway.Init")
  public ParentPathInfoGroup() {
    this.pathInfo = new ArrayList<>();
  }

  public @Nullable String getPath() {
    return path;
  }

  public void setPath(@Nullable String path) {
    this.path = path;
  }

  public @Nullable String getParentPath() {
    return parentPath;
  }

  public void setParentPath(@Nullable String parentPath) {
    this.parentPath = parentPath;
  }

  public List<FolderServerResourceExtract> getPathInfo() {
    return pathInfo;
  }

  public void setPathInfo(List<FolderServerResourceExtract> pathInfo) {
    this.pathInfo = pathInfo;
  }
}
