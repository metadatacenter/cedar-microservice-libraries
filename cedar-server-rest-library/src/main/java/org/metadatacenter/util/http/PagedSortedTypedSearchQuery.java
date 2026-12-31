package org.metadatacenter.util.http;

import org.metadatacenter.config.PaginationConfig;
import org.metadatacenter.constant.ElasticsearchConstants;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.rest.exception.CedarAssertionException;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;

import java.net.MalformedURLException;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;

public class PagedSortedTypedSearchQuery extends PagedSortedTypedQuery {

  private Optional<String> qInput;
  private Optional<String> isBasedOnInput;
  private Optional<String> idInput;
  private Optional<String> modeInput;
  private Optional<String> sharingInput;
  private @Nullable String q;
  private @Nullable String isBasedOn;
  private @Nullable String mode;
  private @Nullable String id;

  public PagedSortedTypedSearchQuery(PaginationConfig config) {
    super(config);
    this.qInput = Optional.empty();
    this.isBasedOnInput = Optional.empty();
    this.idInput = Optional.empty();
    this.modeInput = Optional.empty();
    this.sharingInput = Optional.empty();
  }

  public PagedSortedTypedSearchQuery isBasedOn(Optional<String> isBasedOnInput) {
    this.isBasedOnInput = isBasedOnInput;
    return this;
  }

  public PagedSortedTypedSearchQuery q(Optional<String> qInput) {
    this.qInput = qInput;
    return this;
  }

  public PagedSortedTypedSearchQuery id(Optional<String> idInput) {
    this.idInput = idInput;
    return this;
  }

  @Override
  public PagedSortedTypedSearchQuery categoryId(Optional<String> categoryIdInput) {
    super.categoryId(categoryIdInput);
    return this;
  }

  public PagedSortedTypedSearchQuery mode(Optional<String> modeInput) {
    this.modeInput = modeInput;
    return this;
  }

  /** The sharing view. The caller parses its value; it is held here to be refused where it cannot apply. */
  public PagedSortedTypedSearchQuery sharing(Optional<String> sharingInput) {
    this.sharingInput = sharingInput;
    return this;
  }

  @Override
  public PagedSortedTypedSearchQuery resourceTypes(Optional<String> resourceTypesInput) {
    super.resourceTypes(resourceTypesInput);
    return this;
  }

  @Override
  public PagedSortedTypedSearchQuery version(Optional<String> v) {
    super.version(v);
    return this;
  }

  @Override
  public PagedSortedTypedSearchQuery publicationStatus(Optional<String> v) {
    super.publicationStatus(v);
    return this;
  }

  @Override
  public PagedSortedTypedSearchQuery sort(Optional<String> sortInput) {
    super.sort(sortInput);
    return this;
  }

  @Override
  public PagedSortedTypedSearchQuery limit(Optional<Integer> limitInput) {
    super.limit(limitInput);
    return this;
  }

  @Override
  public PagedSortedTypedSearchQuery offset(Optional<Integer> offsetInput) {
    super.offset(offsetInput);
    return this;
  }

  @Override
  protected boolean isAllowedSortField(String field) {
    return super.isAllowedSortField(field) || ElasticsearchConstants.SORT_VERSION_FIELD.equals(field);
  }

  @Override
  protected Set<String> allowedSortFieldNames() {
    Set<String> names = new LinkedHashSet<>(super.allowedSortFieldNames());
    names.add(ElasticsearchConstants.SORT_VERSION_FIELD);
    return Set.copyOf(names);
  }

  @Override
  public void validate() throws CedarException {
    super.validate();
    validateQ();
    validateId();
    validateMode();
    validateModeSortCompatibility();
    validateResourceTypesWithTemplateId();
  }

  private void validateModeSortCompatibility() throws CedarException {
    if (mode != null) {
      for (String s : getSortList()) {
        String field = s != null && s.startsWith("-") ? s.substring(1) : s;
        if (ElasticsearchConstants.SORT_VERSION_FIELD.equals(field)) {
          throw new CedarAssertionException("Sorting by 'version' is not supported with 'mode'.")
              .badRequest()
              .parameter("sort", s)
              .parameter("mode", mode);
        }
      }
    }
  }

  /**
   * The shallow search asks OpenSearch for the whole window in one request, and OpenSearch refuses a
   * window wider than index.max_result_window. Without this the refusal arrives as a 500 for what is a
   * client mistake, so it is caught here and the caller is pointed at the endpoint that can serve it.
   * The window belongs to the index rather than to the paging policy, so it is passed in.
   */
  public void validateShallowWindow(int maxResultWindow) throws CedarException {
    if ((long) getOffset() + getLimit() > maxResultWindow) {
      throw new CedarAssertionException("You should request no more than " + maxResultWindow
          + " rows in total, counting the offset. Use /search-deep to page beyond that!")
          .parameter("offset", getOffset())
          .parameter("limit", getLimit())
          .badRequest();
    }
  }

  /**
   * The deep search walks the offset a page at a time, so a large one is a long walk rather than a
   * refusal. It is bounded because the walk is linear: the deepest offset worth serving is the one
   * that still answers well inside the gateway timeout.
   */
  public void validateDeepOffset() throws CedarException {
    PaginationConfig config = getPaginationConfig();
    if (config == null) {
      throw new IllegalStateException("A query with fixed page sizes has no deep-offset limit to check");
    }
    int maxOffset = config.getMaxOffset();
    if (getOffset() > maxOffset) {
      throw new CedarAssertionException("You should specify an offset smaller than " + maxOffset + "!")
          .parameter("offset", getOffset())
          .badRequest();
    }
  }

  public @Nullable String getIsBasedOn() {
    return isBasedOn;
  }

  public @Nullable String getQ() {
    return q;
  }

  public @Nullable String getMode() {
    return mode;
  }

  public @Nullable String getId() {
    return id;
  }

  private static boolean isValidURL(String urlStr) {
    try {
      URL url = new URL(urlStr);
      return true;
    } catch (MalformedURLException e) {
      return false;
    }
  }

  private void validateTemplateId() throws CedarException {
    if (isBasedOnInput.isPresent()) {
      if (!isBasedOnInput.get().isEmpty()
          && isValidURL(isBasedOnInput.get())) {
        isBasedOn = isBasedOnInput.get();
      } else {
        throw new CedarAssertionException("You must pass in 'is_based_on' as a valid artifact identifier!")
            .badRequest()
            .parameter("is_based_on", isBasedOnInput.get());
      }
    }
  }

  protected void validateResourceTypesWithTemplateId() throws CedarException {
    validateTemplateId();
    if (isBasedOn != null) {
      refuseWithIsBasedOn("id", id);
      refuseWithIsBasedOn("mode", mode);
      refuseWithIsBasedOn("version", version == ResourceVersionFilter.ALL ? null : getVersionAsString());
      refuseWithIsBasedOn("publication_status",
          publicationStatus == ResourcePublicationStatusFilter.ALL ? null : getPublicationStatusAsString());
      if (resourceTypesInput.isPresent()) {
        if (resourceTypeList.stream().anyMatch(rt -> rt != CedarResourceType.INSTANCE)) {
          throw new CedarAssertionException(
              "A search by 'is_based_on' returns template instances, so 'resource_types' may only be 'instance'!")
              .badRequest()
              .parameter("is_based_on", isBasedOn)
              .parameter("resource_types", resourceTypesInput.get());
        }
        resourceTypeList = new ArrayList<>(List.of(CedarResourceType.INSTANCE));
      } else {
        resourceTypeList = new ArrayList<>(List.of(CedarResourceType.INSTANCE));
      }
    } else {
      validateResourceTypes();
    }
  }

  private void refuseWithIsBasedOn(String parameter, @Nullable String value) throws CedarException {
    if (value != null) {
      throw new CedarAssertionException("A search by 'is_based_on' returns the template's instances and cannot honour '"
          + parameter + "=" + value + "'.")
          .badRequest()
          .parameter(parameter, value)
          .parameter("is_based_on", isBasedOn);
    }
  }

  public void validateQ() throws CedarException {
    if (qInput.isPresent()) {
      if (qInput.get().trim().isEmpty()) {
        throw new CedarAssertionException("You must pass in a valid search query as 'q'!")
            .badRequest()
            .parameter("q", qInput.get());
      } else {
        q = qInput.get();
      }
    } else {
      q = null;
    }
  }

  public void validateId() throws CedarException {
    if (idInput.isPresent()) {
      if (idInput.get().trim().isEmpty()) {
        throw new CedarAssertionException("You must pass in a valid 'id'!")
            .badRequest()
            .parameter("id", idInput.get());
      } else {
        id = idInput.get();
      }
    } else {
      id = null;
    }
  }

  public void validateMode() throws CedarException {
    if (modeInput.isPresent()) {
      if (modeInput.get().trim().isEmpty()) {
        throw new CedarAssertionException("You must pass in a valid 'mode'!")
            .badRequest()
            .parameter("mode", modeInput.get());
      } else {
        mode = modeInput.get();
      }
    } else {
      mode = null;
    }
  }

}
