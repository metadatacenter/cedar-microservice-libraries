package org.metadatacenter.model.folderserver.datagroup;

public class NameDescriptionIdentifierGroup {

  private String name;
  private String description;
  private String identifier;

  @SuppressWarnings("NullAway.Init")
  public NameDescriptionIdentifierGroup() {
  }

  public String getName() {
    return name;
  }

  public void setName(String name) {
    this.name = name;
  }

  public String getDescription() {
    return description;
  }

  public void setDescription(String description) {
    this.description = description;
  }

  public String getIdentifier() {
    return identifier;
  }

  public void setIdentifier(String identifier) {
    this.identifier = identifier;
  }
}
