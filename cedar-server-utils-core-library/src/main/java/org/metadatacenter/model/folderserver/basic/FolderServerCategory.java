package org.metadatacenter.model.folderserver.basic;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.id.CedarCategoryId;
import org.metadatacenter.model.AbstractCedarResourceWithDates;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.datagroup.ResourceWithUsersAndUserNamesData;
import org.metadatacenter.model.folderserver.datagroup.UserNamesDataGroup;
import org.metadatacenter.model.folderserver.datagroup.UsersDataGroup;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.jspecify.annotations.Nullable;

public class FolderServerCategory extends AbstractCedarResourceWithDates<CedarCategoryId> implements ResourceWithUsersAndUserNamesData {

  protected UsersDataGroup usersData;
  protected UserNamesDataGroup userNamesData;
  protected @Nullable String parentCategoryId;
  protected boolean attachable = true;

  private static final Logger log = LoggerFactory.getLogger(FolderServerCategory.class);

  @SuppressWarnings("NullAway.Init")
  public FolderServerCategory() {
    super();
    this.usersData = new UsersDataGroup();
    this.userNamesData = new UserNamesDataGroup();
    this.parentCategoryId = null;
    this.setType(CedarResourceType.CATEGORY);
  }

  @Override
  public String getOwnedBy() {
    return usersData.getOwnedBy();
  }

  @Override
  public void setOwnedBy(String ownedBy) {
    usersData.setOwnedBy(ownedBy);
  }

  @Override
  public String getCreatedBy() {
    return usersData.getCreatedBy();
  }

  @Override
  public void setCreatedBy(String createdBy) {
    usersData.setCreatedBy(createdBy);
  }

  @Override
  public String getLastUpdatedBy() {
    return usersData.getLastUpdatedBy();
  }

  @Override
  public void setLastUpdatedBy(String lastUpdatedBy) {
    usersData.setLastUpdatedBy(lastUpdatedBy);
  }

  @Override
  public void setOwnedByUserName(String ownedByUserName) {
    userNamesData.setOwnedByUserName(ownedByUserName);
  }

  @Override
  public String getOwnedByUserName() {
    return userNamesData.getOwnedByUserName();
  }

  @Override
  public void setCreatedByUserName(String createdByUserName) {
    userNamesData.setCreatedByUserName(createdByUserName);
  }

  @Override
  public String getCreatedByUserName() {
    return userNamesData.getCreatedByUserName();
  }

  @Override
  public void setLastUpdatedByUserName(String lastUpdatedByUserName) {
    userNamesData.setLastUpdatedByUserName(lastUpdatedByUserName);
  }

  @Override
  public String getLastUpdatedByUserName() {
    return userNamesData.getLastUpdatedByUserName();
  }

  public @Nullable String getParentCategoryId() {
    return parentCategoryId;
  }

  public void setParentCategoryId(@Nullable String parentCategoryId) {
    this.parentCategoryId = parentCategoryId;
  }

  @JsonProperty(NodeProperty.Label.ATTACHABLE)
  public boolean isAttachable() {
    return parentCategoryId != null && attachable;
  }

  @JsonProperty(NodeProperty.Label.ATTACHABLE)
  public void setAttachable(boolean attachable) {
    this.attachable = attachable;
  }

  @Override
  @JsonIgnore
  public CedarCategoryId getResourceId() {
    return CedarCategoryId.build(this.getId());
  }
}
