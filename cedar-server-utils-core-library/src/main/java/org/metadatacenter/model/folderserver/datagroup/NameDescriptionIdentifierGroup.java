package org.metadatacenter.model.folderserver.datagroup;

import org.jspecify.annotations.Nullable;

public class NameDescriptionIdentifierGroup {

  private String name;
  private @Nullable String description;
  private @Nullable String identifier;

  @SuppressWarnings("NullAway.Init")
  public NameDescriptionIdentifierGroup() {
  }

  public String getName() {
    return name;
  }

  public void setName(String name) {
    this.name = name;
  }

  public @Nullable String getDescription() {
    return description;
  }

  public void setDescription(@Nullable String description) {
    this.description = description;
  }

  public @Nullable String getIdentifier() {
    return identifier;
  }

  public void setIdentifier(@Nullable String identifier) {
    this.identifier = identifier;
  }
}
