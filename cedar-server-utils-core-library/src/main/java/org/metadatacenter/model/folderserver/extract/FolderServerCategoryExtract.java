package org.metadatacenter.model.folderserver.extract;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FolderServerCategory;
import org.metadatacenter.model.folderserver.datagroup.NameDescriptionIdentifierGroup;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.jspecify.annotations.Nullable;

public class FolderServerCategoryExtract {

  protected String id;
  protected CedarResourceType resourceType;
  protected NameDescriptionIdentifierGroup nameDescriptionIdentifierGroup;
  protected @Nullable String parentCategoryId;
  protected boolean attachable = true;

  @SuppressWarnings("NullAway.Init")
  public FolderServerCategoryExtract() {
    this.nameDescriptionIdentifierGroup = new NameDescriptionIdentifierGroup();
  }

  public static FolderServerCategoryExtract fromCategory(FolderServerCategory category) {
    FolderServerCategoryExtract c = new FolderServerCategoryExtract();
    c.setId(category.getId());
    c.setType(category.getType());
    c.setName(category.getName());
    c.setDescription(category.getDescription());
    c.setIdentifier(category.getIdentifier());
    c.setParentCategoryId(category.getParentCategoryId());
    c.setAttachable(category.isAttachable());
    return c;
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

  @JsonProperty(NodeProperty.Label.ID)
  public String getId() {
    return id;
  }

  @JsonProperty(NodeProperty.Label.ID)
  public void setId(String id) {
    this.id = id;
  }

  @JsonProperty(NodeProperty.Label.RESOURCE_TYPE)
  public CedarResourceType getType() {
    return resourceType;
  }

  @JsonProperty(NodeProperty.Label.RESOURCE_TYPE)
  public void setType(CedarResourceType resourceType) {
    this.resourceType = resourceType;
  }

  @JsonProperty(NodeProperty.Label.NAME)
  public String getName() {
    return this.nameDescriptionIdentifierGroup.getName();
  }

  @JsonProperty(NodeProperty.Label.NAME)
  public void setName(String name) {
    this.nameDescriptionIdentifierGroup.setName(name);
  }

  @JsonProperty(NodeProperty.Label.DESCRIPTION)
  public @Nullable String getDescription() {
    return this.nameDescriptionIdentifierGroup.getDescription();
  }

  @JsonProperty(NodeProperty.Label.DESCRIPTION)
  public void setDescription(@Nullable String description) {
    this.nameDescriptionIdentifierGroup.setDescription(description);
  }

  @JsonProperty(NodeProperty.Label.IDENTIFIER)
  public @Nullable String getIdentifier() {
    return this.nameDescriptionIdentifierGroup.getIdentifier();
  }

  @JsonProperty(NodeProperty.Label.IDENTIFIER)
  public void setIdentifier(@Nullable String identifier) {
    this.nameDescriptionIdentifierGroup.setIdentifier(identifier);
  }

}
