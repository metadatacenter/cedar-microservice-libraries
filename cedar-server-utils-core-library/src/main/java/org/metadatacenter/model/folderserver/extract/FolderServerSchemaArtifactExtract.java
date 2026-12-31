package org.metadatacenter.model.folderserver.extract;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.jspecify.annotations.Nullable;
import com.fasterxml.jackson.annotation.JsonIgnore;
import org.metadatacenter.id.CedarSchemaArtifactId;
import org.metadatacenter.model.BiboStatus;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.ResourceVersion;
import org.metadatacenter.model.folderserver.datagroup.ResourceWithVersionData;
import org.metadatacenter.model.folderserver.datagroup.VersionDataGroup;
import org.metadatacenter.server.security.model.NodeWithPublicationStatus;

import java.util.List;

public class FolderServerSchemaArtifactExtract extends FolderServerArtifactExtract implements NodeWithPublicationStatus, ResourceWithVersionData {

  protected VersionDataGroup versionData;

  /**
   * Exact count of distinct admitted answers recorded in the search index for a value constraint or field, or null
   * when unindexed, non-coded or exceeding the expansion cap.
   */
  private @Nullable Integer valueCount;

  /**
   * Up to a few answer labels, codes, synonyms or identifiers from this artifact that matched a {@code [pv]} search
   * query. Omitted when empty or when the query does not search answers.
   */
  private @Nullable List<String> matchedValues;

  /**
   * The vocabulary acronyms (NCIT, HP, LOINC) the search index records the rules of a value constraint or field as
   * citing, including whole ontologies and branches too large to expand. Omitted when empty.
   */
  private @Nullable List<String> termSources;

  /**
   * Whether the search index holds every answer the rules admit ({@code true}), or the rules admit answers too
   * many or too remote to expand ({@code false}). Omitted when the index records neither.
   */
  private @Nullable Boolean answersExpanded;

  public FolderServerSchemaArtifactExtract(CedarResourceType resourceType) {
    super(resourceType);
    versionData = new VersionDataGroup();
  }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable Integer getValueCount() {
    return valueCount;
  }

  public void setValueCount(@Nullable Integer valueCount) {
    this.valueCount = valueCount;
  }

  @JsonInclude(JsonInclude.Include.NON_EMPTY)
  public @Nullable List<String> getMatchedValues() {
    return matchedValues;
  }

  public void setMatchedValues(@Nullable List<String> matchedValues) {
    this.matchedValues = matchedValues;
  }

  @JsonInclude(JsonInclude.Include.NON_EMPTY)
  public @Nullable List<String> getTermSources() {
    return termSources;
  }

  public void setTermSources(@Nullable List<String> termSources) {
    this.termSources = termSources;
  }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable Boolean getAnswersExpanded() {
    return answersExpanded;
  }

  public void setAnswersExpanded(@Nullable Boolean answersExpanded) {
    this.answersExpanded = answersExpanded;
  }

  @Override
  public ResourceVersion getVersion() {
    return versionData.getVersion();
  }

  @Override
  public void setVersion(String versionString) {
    versionData.setVersion(ResourceVersion.forValue(versionString));
  }

  @Override
  public Boolean isLatestVersion() {
    return versionData.isLatestVersion();
  }

  @Override
  public void setLatestVersion(Boolean latestVersion) {
    versionData.setLatestVersion(latestVersion);
  }

  @Override
  public Boolean isLatestDraftVersion() {
    return versionData.isLatestDraftVersion();
  }

  @Override
  public void setLatestDraftVersion(Boolean latestDraftVersion) {
    versionData.setLatestDraftVersion(latestDraftVersion);
  }

  @Override
  public Boolean isLatestPublishedVersion() {
    return versionData.isLatestPublishedVersion();
  }

  @Override
  public void setLatestPublishedVersion(Boolean latestPublishedVersion) {
    versionData.setLatestPublishedVersion(latestPublishedVersion);
  }

  @Override
  public @Nullable BiboStatus getPublicationStatus() {
    return versionData.getPublicationStatus();
  }

  @Override
  public void setPublicationStatus(@Nullable String s) {
    versionData.setPublicationStatus(BiboStatus.forValue(s));
  }

  @Override
  @JsonIgnore
  public CedarSchemaArtifactId getResourceId() {
    CedarSchemaArtifactId resourceId = CedarSchemaArtifactId.build(getId(), getType());
    if (resourceId == null) {
      throw new IllegalStateException(
          "The resource " + getId() + " has the type " + getType() + ", which has no CedarSchemaArtifactId");
    }
    return resourceId;
  }
}
