package org.metadatacenter.search;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.metadatacenter.model.folderserver.info.FolderServerNodeInfo;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.server.security.model.auth.NodeSharePermission;

import java.util.List;
import org.jspecify.annotations.Nullable;

public class IndexedDocumentDocument {

  protected String cid;

  protected @Nullable String summaryText;

  protected FolderServerNodeInfo info;

  protected @Nullable List<InfoField> infoFields;

  public record BooleanAnswer(String path, List<Boolean> values) {}

  private @Nullable String booleanTemplate;
  private @Nullable List<BooleanAnswer> booleanAnswers;

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable String getBooleanTemplate() { return booleanTemplate; }

  public void setBooleanTemplate(String template) { booleanTemplate = template; }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable List<BooleanAnswer> getBooleanAnswers() { return booleanAnswers; }

  public void setBooleanAnswers(List<BooleanAnswer> answers) { booleanAnswers = answers; }

  private @Nullable PossibleValues possibleValues;

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable PossibleValues getPossibleValues() { return possibleValues; }

  public void setPossibleValues(@Nullable PossibleValues possibleValues) { this.possibleValues = possibleValues; }

  protected @Nullable NodeSharePermission computedEverybodyPermission;

  protected List<String> users;

  protected List<String> categories;

  /**
   * A schema artifact's version, zero-padded so that keyword order and ranges are version order. Null for a
   * resource without a valid version, and absent from a document indexed before the field existed.
   */
  protected @Nullable String versionKey;

  /**
   * Every folder above the resource, from the root down, and never the resource itself. Null in a document
   * indexed before the field existed, which a search inside a folder then does not find.
   */
  protected @Nullable List<String> ancestorFolderIds;

  /**
   * Whether OpenView serves the resource: it is open itself, or a folder above it is. Null in a document indexed
   * before the field existed.
   */
  protected @Nullable Boolean isOpenEffective;

  @SuppressWarnings("NullAway.Init")
  public IndexedDocumentDocument() { }

  // The indexer sets the info, users and categories of every document before it writes one.
  @SuppressWarnings("NullAway.Init")
  public IndexedDocumentDocument(String cid) {
    this.cid = cid;
  }

  public String getCid() {
    return cid;
  }

  public @Nullable String getSummaryText() {
    return summaryText;
  }

  public void setSummaryText(String summaryText) {
    this.summaryText = summaryText;
  }

  public FolderServerNodeInfo getInfo() {
    return info;
  }

  @JsonIgnore
  public FolderServerResourceExtract getInfoExtract() {
    return FolderServerResourceExtract.fromNodeInfo(info);
  }

  public void setInfo(FolderServerNodeInfo info) {
    this.info = info;
  }

  public @Nullable List<InfoField> getInfoFields() { return infoFields; }

  public void setInfoFields(List<InfoField> infoFields) { this.infoFields = infoFields; }

  public @Nullable NodeSharePermission getComputedEverybodyPermission() {
    return computedEverybodyPermission;
  }

  public void setComputedEverybodyPermission(NodeSharePermission computedEverybodyPermission) {
    this.computedEverybodyPermission = computedEverybodyPermission;
  }

  public List<String> getUsers() {
    return users;
  }

  public void setUsers(List<String> users) {
    this.users = users;
  }

  public List<String> getCategories() {
    return categories;
  }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable String getVersionKey() {
    return versionKey;
  }

  public void setVersionKey(@Nullable String versionKey) {
    this.versionKey = versionKey;
  }

  @JsonInclude(JsonInclude.Include.NON_EMPTY)
  public @Nullable List<String> getAncestorFolderIds() {
    return ancestorFolderIds;
  }

  public void setAncestorFolderIds(@Nullable List<String> ancestorFolderIds) {
    this.ancestorFolderIds = ancestorFolderIds == null ? null : List.copyOf(ancestorFolderIds);
  }

  @JsonProperty("isOpenEffective")
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable Boolean getIsOpenEffective() {
    return isOpenEffective;
  }

  @JsonProperty("isOpenEffective")
  public void setIsOpenEffective(@Nullable Boolean isOpenEffective) {
    this.isOpenEffective = isOpenEffective;
  }
}
