package org.metadatacenter.model.folderserver.extract;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import org.metadatacenter.model.AbstractCedarResourceExtract;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.model.folderserver.datagroup.*;
import org.metadatacenter.model.folderserver.info.FolderServerNodeInfo;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.security.model.FilesystemResourceWithIdAndType;
import org.metadatacenter.server.security.model.auth.NodeSharePermission;
import org.metadatacenter.server.security.model.auth.CurrentUserResourcePermissions;
import org.metadatacenter.util.json.JsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import org.jspecify.annotations.Nullable;

@JsonTypeInfo(
    use = JsonTypeInfo.Id.NAME,
    include = JsonTypeInfo.As.EXISTING_PROPERTY,
    property = "resourceType")
@JsonSubTypes({
    @JsonSubTypes.Type(value = FolderServerFolderExtract.class, name = CedarResourceType.Types.FOLDER),
    @JsonSubTypes.Type(value = FolderServerFieldExtract.class, name = CedarResourceType.Types.FIELD),
    @JsonSubTypes.Type(value = FolderServerElementExtract.class, name = CedarResourceType.Types.ELEMENT),
    @JsonSubTypes.Type(value = FolderServerTemplateExtract.class, name = CedarResourceType.Types.TEMPLATE),
    @JsonSubTypes.Type(value = FolderServerTemplateInstanceExtract.class, name = CedarResourceType.Types.INSTANCE),
    @JsonSubTypes.Type(value = FolderServerValueConstraintExtract.class, name = CedarResourceType.Types.VALUE_CONSTRAINT)
})
public abstract class FolderServerResourceExtract extends AbstractCedarResourceExtract implements FilesystemResourceWithIdAndType,
    ResourceWithUserNamesData, ResourceWithUsersData, ResourceWithEverybodyPermission {

  private static final Logger log = LoggerFactory.getLogger(FolderServerResourceExtract.class);

  protected UsersDataGroup usersData;
  protected UserNamesDataGroup userNamesData;
  protected boolean activeUserCanRead = true;

  protected @Nullable CurrentUserResourcePermissions currentUserPermissions;

  protected @Nullable NodeSharePermission everybodyPermission;

  protected @Nullable Boolean isOpen;

  protected @Nullable Boolean isOpenImplicitly;

  protected @Nullable Boolean isShared;

  protected DOIGroup doiDataGroup;

  protected FolderServerResourceExtract(CedarResourceType resourceType) {
    super();
    this.usersData = new UsersDataGroup();
    this.userNamesData = new UserNamesDataGroup();
    this.doiDataGroup = new DOIGroup();
    this.setType(resourceType);
  }

  public static FolderServerResourceExtract fromNode(FileSystemResource node) {
    try {
      return JsonMapper.TOLERANT_MAPPER.readValue(
          JsonMapper.STRICT_MAPPER.writeValueAsString(node), FolderServerResourceExtract.class);
    } catch (IOException e) {
      throw new IllegalStateException("The file system resource " + node.getId() + " does not convert to an extract", e);
    }
  }

  public static FolderServerResourceExtract fromNodeInfo(FolderServerNodeInfo info) {
    try {
      return JsonMapper.TOLERANT_MAPPER.readValue(
          JsonMapper.STRICT_MAPPER.writeValueAsString(info), FolderServerResourceExtract.class);
    } catch (IOException e) {
      throw new IllegalStateException("The node info of " + info.getId() + " does not convert to an extract", e);
    }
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

  @JsonProperty(NodeProperty.OnTheFly.ACTIVE_USER_CAN_READ)
  public boolean isActiveUserCanRead() {
    return activeUserCanRead;
  }

  @JsonProperty(NodeProperty.OnTheFly.ACTIVE_USER_CAN_READ)
  public void setActiveUserCanRead(boolean activeUserCanRead) {
    this.activeUserCanRead = activeUserCanRead;
  }

  public @Nullable CurrentUserResourcePermissions getCurrentUserPermissions() {
    return currentUserPermissions;
  }

  public void setCurrentUserPermissions(CurrentUserResourcePermissions currentUserPermissions) {
    this.currentUserPermissions = currentUserPermissions;
  }

  @Override
  public @Nullable NodeSharePermission getEverybodyPermission() {
    return everybodyPermission;
  }

  @Override
  public void setEverybodyPermission(NodeSharePermission everybodyPermission) {
    this.everybodyPermission = everybodyPermission;
  }

  public @Nullable Boolean getIsOpen() {
    return isOpen;
  }

  public void setIsOpen(Boolean isOpen) {
    this.isOpen = isOpen;
  }

  public @Nullable Boolean getIsOpenImplicitly() {
    return isOpenImplicitly;
  }

  public void setIsOpenImplicitly(Boolean openImplicitly) {
    isOpenImplicitly = openImplicitly;
  }

  /** Whether a role was given to anyone on the resource itself, or null where the listing does not say. */
  public @Nullable Boolean getIsShared() {
    return isShared;
  }

  public void setIsShared(Boolean isShared) {
    this.isShared = isShared;
  }

  @JsonProperty(NodeProperty.Label.DOI)
  public String getDOI() {
    return doiDataGroup.getDOI();
  }

  @JsonProperty(NodeProperty.Label.DOI)
  public void setDOI(String doi) {
    doiDataGroup.setDOI(doi);
  }

  public static @Nullable FolderServerResourceExtract forType(CedarResourceType t) {
    return switch (t) {
      case FOLDER -> new FolderServerFolderExtract();
      case FIELD -> new FolderServerFieldExtract();
      case ELEMENT -> new FolderServerElementExtract();
      case TEMPLATE -> new FolderServerTemplateExtract();
      case INSTANCE -> new FolderServerTemplateInstanceExtract();
      case VALUE_CONSTRAINT -> new FolderServerValueConstraintExtract();
      default -> null;
    };
  }

  public static FolderServerTemplateExtract anonymous(FolderServerTemplateExtract resource) {
    FolderServerTemplateExtract anon = new FolderServerTemplateExtract();
    anon.setId(resource.getId());
    anon.setActiveUserCanRead(false);
    return anon;
  }

  public static FolderServerArtifactExtract anonymous(FolderServerArtifactExtract resource) {
    if (!(FolderServerResourceExtract.forType(resource.getType()) instanceof FolderServerArtifactExtract anon)) {
      throw new IllegalStateException("The type " + resource.getType() + " has no artifact extract");
    }
    anon.setId(resource.getId());
    anon.setActiveUserCanRead(false);
    return anon;
  }

  /**
   * The resource reduced to the fact that it exists: its identifier, its type, and the flag reporting
   * that the active user cannot read it. Nothing else survives - no name, no description, no
   * provenance identifiers and no timestamps.
   *
   * <p>Answers null for a resource type this hierarchy does not model, so a caller that cannot redact
   * a resource can drop it rather than serve it whole.
   */
  public static @Nullable FolderServerResourceExtract anonymous(FolderServerResourceExtract resource) {
    FolderServerResourceExtract anon = FolderServerResourceExtract.forType(resource.getType());
    if (anon == null) {
      return null;
    }
    anon.setId(resource.getId());
    anon.setActiveUserCanRead(false);
    return anon;
  }

}
