package org.metadatacenter.model.folderserver.datagroup;

public class UsersDataGroup {

  private String createdBy;
  private String lastUpdatedBy;
  private String ownedBy;

  @SuppressWarnings("NullAway.Init")
  public UsersDataGroup() {
  }

  public String getCreatedBy() {
    return createdBy;
  }

  public void setCreatedBy(String createdBy) {
    this.createdBy = createdBy;
  }

  public String getLastUpdatedBy() {
    return lastUpdatedBy;
  }

  public void setLastUpdatedBy(String lastUpdatedBy) {
    this.lastUpdatedBy = lastUpdatedBy;
  }

  public String getOwnedBy() {
    return ownedBy;
  }

  public void setOwnedBy(String ownedBy) {
    this.ownedBy = ownedBy;
  }
}
