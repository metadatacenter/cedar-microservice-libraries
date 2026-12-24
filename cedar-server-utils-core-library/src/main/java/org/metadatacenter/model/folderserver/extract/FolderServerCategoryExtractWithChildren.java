package org.metadatacenter.model.folderserver.extract;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.metadatacenter.model.folderserver.basic.FolderServerCategory;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.security.model.auth.CurrentUserCategoryPermissions;

import java.util.ArrayList;
import java.util.List;

public class FolderServerCategoryExtractWithChildren extends FolderServerCategoryExtract {

  protected List<FolderServerCategoryExtractWithChildren> children;

  private final CurrentUserCategoryPermissions currentUserPermissions = new CurrentUserCategoryPermissions();

  public FolderServerCategoryExtractWithChildren() {
    super();
    this.children = new ArrayList<>();
  }

  public static FolderServerCategoryExtractWithChildren fromCategory(FolderServerCategory category) {
    FolderServerCategoryExtractWithChildren c = new FolderServerCategoryExtractWithChildren();
    c.setId(category.getId());
    c.setType(category.getType());
    c.setName(category.getName());
    c.setDescription(category.getDescription());
    c.setIdentifier(category.getIdentifier());
    c.setParentCategoryId(category.getParentCategoryId());
    c.setAttachable(category.isAttachable());
    return c;
  }

  public List<FolderServerCategoryExtractWithChildren> getChildren() {
    return this.children;
  }

  @JsonProperty(NodeProperty.OnTheFly.CURRENT_USER_PERMISSIONS)
  public CurrentUserCategoryPermissions getCurrentUserPermissions() {
    return currentUserPermissions;
  }
}
