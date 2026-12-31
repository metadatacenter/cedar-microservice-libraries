package org.metadatacenter.util.http;

import org.metadatacenter.model.request.ModifiedDateRange;
import org.apache.commons.lang3.StringUtils;
import org.metadatacenter.config.PaginationConfig;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.rest.exception.CedarAssertionException;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;
import org.metadatacenter.util.CedarResourceTypeUtil;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

public class PagedSortedTypedQuery extends PagedSortedQuery {

  private ModifiedDateRange modified = ModifiedDateRange.ALL;

  public ModifiedDateRange getModified() { return modified; }
  public void setModified(ModifiedDateRange modified) { this.modified = modified; }

  protected Optional<String> resourceTypesInput;
  protected List<CedarResourceType> resourceTypeList;
  protected Optional<String> versionInput;
  protected @Nullable ResourceVersionFilter version;
  protected Optional<String> publicationStatusInput;
  protected @Nullable ResourcePublicationStatusFilter publicationStatus;
  private Optional<String> categoryIdInput;
  protected @Nullable String categoryId;

  public PagedSortedTypedQuery(PaginationConfig config) {
    super(config);
    this.resourceTypesInput = Optional.empty();
    this.versionInput = Optional.empty();
    this.publicationStatusInput = Optional.empty();
    this.categoryIdInput = Optional.empty();
    this.resourceTypeList = new ArrayList<>();
  }

  public PagedSortedTypedQuery resourceTypes(Optional<String> resourceTypesInput) {
    this.resourceTypesInput = resourceTypesInput;
    return this;
  }

  public PagedSortedTypedQuery version(Optional<String> versionInput) {
    this.versionInput = versionInput;
    return this;
  }

  public PagedSortedTypedQuery publicationStatus(Optional<String> publicationStatusInput) {
    this.publicationStatusInput = publicationStatusInput;
    return this;
  }

  /** The category whose artifacts are listed, which includes those of every category beneath it. */
  public PagedSortedTypedQuery categoryId(Optional<String> categoryIdInput) {
    this.categoryIdInput = categoryIdInput;
    return this;
  }

  @Override
  public PagedSortedTypedQuery sort(Optional<String> sortInput) {
    super.sort(sortInput);
    return this;
  }

  @Override
  public PagedSortedTypedQuery limit(Optional<Integer> limitInput) {
    super.limit(limitInput);
    return this;
  }

  @Override
  public PagedSortedTypedQuery offset(Optional<Integer> offsetInput) {
    super.offset(offsetInput);
    return this;
  }

  @Override
  public void validate() throws CedarException {
    validatePageNumbers();
    validateLimit();
    validateOffset();
    validateSorting();
    validateResourceTypes();
    validateVersion();
    validatePublicationStatus();
    validateCategoryId();
  }

  public List<CedarResourceType> getResourceTypeList() {
    return resourceTypeList;
  }

  public List<String> getResourceTypeAsStringList() {
    List<String> r = new ArrayList<>();
    for (CedarResourceType nt : resourceTypeList) {
      r.add(nt.getValue());
    }
    return r;
  }

  public String getResourceTypesAsString() {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < resourceTypeList.size(); i++) {
      sb.append(resourceTypeList.get(i).getValue());
      if (i != resourceTypeList.size() - 1) {
        sb.append(",");
      }
    }
    return sb.toString();
  }

  protected void validateResourceTypes() throws CedarException {
    String resourceTypesString = null;
    List<String> resourceTypeStringList;
    if (resourceTypesInput.isEmpty()) {
      resourceTypeStringList = CedarResourceTypeUtil.getValidResourceTypeValuesForRestCalls();
    } else {
      resourceTypesString = resourceTypesInput.get();
      resourceTypesString = resourceTypesString.trim();
      if (resourceTypesString.isEmpty()) {
        throw new CedarAssertionException("If present, 'resource_types' must be a comma separated list!")
            .badRequest()
            .parameter("resource_types", resourceTypesString);
      }
      resourceTypeStringList = Arrays.asList(StringUtils.split(resourceTypesString, ","));
    }
    resourceTypeList = new ArrayList<>();
    for (String rt : resourceTypeStringList) {
      CedarResourceType crt = CedarResourceType.forValue(rt);
      if (CedarResourceTypeUtil.isNotValidForRestCall(crt)) {
        throw new CedarAssertionException("You passed an illegal 'resource_types':'" + rt + "'. The allowed values " +
            "are:" +
            CedarResourceTypeUtil.getValidResourceTypeValuesForRestCalls())
            .errorKey(CedarErrorKey.INVALID_RESOURCE_TYPE)
            .badRequest()
            .parameter("resource_types", resourceTypesString)
            .parameter("invalidResourceTypes", rt)
            .parameter("allowedResourceTypes", CedarResourceTypeUtil.getValidResourceTypeValuesForRestCalls());
      } else {
        resourceTypeList.add(crt);
      }
    }
  }

  private void validateVersion() throws CedarException {
    if (versionInput.isEmpty()) {
      version = ResourceVersionFilter.ALL;
    } else {
      String versionString = versionInput.get();
      if (versionString.isEmpty()) {
        throw new CedarAssertionException("If present, 'version' must be one of the following:" +
            ResourceVersionFilter.getValidValues())
            .badRequest()
            .parameter("version", versionString);
      }
      version = ResourceVersionFilter.forValue(versionString);
      if (version == null) {
        throw new CedarAssertionException("Invalid value for 'version'! Must be one of the following:" +
            ResourceVersionFilter.getValidValues())
            .badRequest()
            .parameter("version", versionString);
      }
    }
  }

  private void validatePublicationStatus() throws CedarException {
    if (publicationStatusInput.isEmpty()) {
      publicationStatus = ResourcePublicationStatusFilter.ALL;
    } else {
      String publicationStatusString = publicationStatusInput.get();
      if (publicationStatusString.isEmpty()) {
        throw new CedarAssertionException("If present, 'publication_status' must be one of the following:" +
            ResourcePublicationStatusFilter.getValidValues())
            .badRequest()
            .parameter("publication_status", publicationStatusString);
      }
      publicationStatus = ResourcePublicationStatusFilter.forValue(publicationStatusString);
      if (publicationStatus == null) {
        throw new CedarAssertionException("Invalid value for 'publication_status'! Must be one of the following:" +
            ResourcePublicationStatusFilter.getValidValues())
            .badRequest()
            .parameter("publication_status", publicationStatusString);
      }
    }
  }

  /** Whether the value has the form of an identifier CEDAR mints, which is an http or https address. */
  public static boolean isWebAddress(String value) {
    try {
      URI address = new URI(value);
      return address.getHost() != null
          && ("https".equalsIgnoreCase(address.getScheme()) || "http".equalsIgnoreCase(address.getScheme()));
    } catch (URISyntaxException e) {
      return false;
    }
  }

  private void validateCategoryId() throws CedarException {
    if (categoryIdInput.isPresent()) {
      if (!isWebAddress(categoryIdInput.get())) {
        throw new CedarAssertionException("'category_id' must be the full identifier of a category, which is an "
            + "http or https address!")
            .badRequest()
            .parameter("category_id", categoryIdInput.get());
      } else {
        categoryId = categoryIdInput.get();
      }
    } else {
      categoryId = null;
    }
  }

  public @Nullable String getCategoryId() {
    return categoryId;
  }

  /** The version filter. Validation always sets it, to ALL when the request names none. */
  public ResourceVersionFilter getVersion() {
    if (version == null) {
      throw new IllegalStateException("The version filter is read before the query was validated");
    }
    return version;
  }

  /** The publication-status filter. Validation always sets it, to ALL when the request names none. */
  public ResourcePublicationStatusFilter getPublicationStatus() {
    if (publicationStatus == null) {
      throw new IllegalStateException("The publication-status filter is read before the query was validated");
    }
    return publicationStatus;
  }

  public String getVersionAsString() {
    return version != null ? version.getValue() : "";
  }

  public String getPublicationStatusAsString() {
    return publicationStatus != null ? publicationStatus.getValue() : "";
  }
}
