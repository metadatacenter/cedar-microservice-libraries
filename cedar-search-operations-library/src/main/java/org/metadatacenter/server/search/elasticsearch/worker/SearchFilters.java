package org.metadatacenter.server.search.elasticsearch.worker;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.model.request.ModifiedDateRange;
import org.metadatacenter.model.request.SearchSharingFilter;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Immutable aggregation of all search filter criteria applied by the OpenSearch query pipeline.
 *
 * <p>{@link #fingerprintFragment()} produces a canonical, order-independent representation of every active
 * caller-supplied filter so {@code SearchContinuation} tokens cannot be replayed across mismatched filters.
 * {@code ownedElsewhere} is derived from the caller's graph state for {@code sharing=shared-with-me} rather than
 * supplied by the caller, so it is intentionally excluded from the fingerprint.
 */
public record SearchFilters(
    SearchSharingFilter sharing,
    boolean directSharingOnly,
    ModifiedDateRange modified,
    ModifiedDateRange created,
    Set<SearchQueryField> qFields,
    VersionRangeFilter versionRange,
    List<String> ownedBy,
    List<String> createdBy,
    List<String> categoryIds,
    CategoryMatch categoryMatch,
    List<String> termSources,
    List<String> sourceSystems,
    List<String> ruleKinds,
    @Nullable String isBasedOn,
    List<BooleanAnswerFilter> booleanAnswers,
    List<String> datatypes,
    @Nullable ValueCountFilter valueCount,
    @Nullable String folderId,
    @Nullable Boolean isOpen,
    List<String> ownedElsewhere
) {

  public static final SearchFilters NONE = builder().build();

  public SearchFilters {
    sharing = sharing == null ? SearchSharingFilter.ALL : sharing;
    directSharingOnly = directSharingOnly
        && (sharing == SearchSharingFilter.SHARED_WITH_ME || sharing == SearchSharingFilter.SHARED_WITH_EVERYBODY);
    modified = modified == null ? ModifiedDateRange.ALL : modified;
    created = created == null ? ModifiedDateRange.ALL : created;
    qFields = qFields == null ? Set.of() : Set.copyOf(qFields);
    versionRange = versionRange == null ? VersionRangeFilter.ALL : versionRange;
    ownedBy = ownedBy == null ? List.of() : List.copyOf(ownedBy);
    createdBy = createdBy == null ? List.of() : List.copyOf(createdBy);
    categoryIds = categoryIds == null ? List.of() : List.copyOf(categoryIds);
    categoryMatch = categoryMatch == null ? CategoryMatch.ANY : categoryMatch;
    termSources = termSources == null ? List.of() : List.copyOf(termSources);
    sourceSystems = sourceSystems == null ? List.of() : List.copyOf(sourceSystems);
    ruleKinds = ruleKinds == null ? List.of() : List.copyOf(ruleKinds);
    booleanAnswers = booleanAnswers == null ? List.of() : List.copyOf(booleanAnswers);
    datatypes = datatypes == null ? List.of() : List.copyOf(datatypes);
    valueCount = valueCount != null && valueCount.isUnbounded() ? null : valueCount;
    ownedElsewhere = ownedElsewhere == null ? List.of() : List.copyOf(ownedElsewhere);

    if (isBasedOn != null) {
      for (BooleanAnswerFilter answer : booleanAnswers) {
        if (!isBasedOn.equals(answer.template())) {
          throw new IllegalArgumentException("BooleanAnswerFilter template must match isBasedOn");
        }
      }
    } else if (booleanAnswers.size() > 1) {
      String firstTemplate = booleanAnswers.get(0).template();
      for (BooleanAnswerFilter answer : booleanAnswers) {
        if (!firstTemplate.equals(answer.template())) {
          throw new IllegalArgumentException("All BooleanAnswerFilter clauses must target the same template");
        }
      }
    }
  }

  /** Returns the single category identifier when exactly one category is filtered, or null otherwise. */
  public @Nullable String singleCategoryId() {
    return categoryIds.size() == 1 ? categoryIds.get(0) : null;
  }

  /**
   * Canonical fragment encoding every active filter in fixed key order, with multi-valued filters sorted and
   * deduplicated so equivalent requests share a fingerprint and any differing filter produces a distinct one.
   * Returns an empty string when no filters beyond default/empty are active.
   */
  public String fingerprintFragment() {
    List<String> parts = new ArrayList<>();
    if (sharing != SearchSharingFilter.ALL) {
      parts.add("sharing=" + sharing.value());
    }
    if (directSharingOnly) {
      parts.add("directSharingOnly=true");
    }
    if (!modified.isUnbounded()) {
      parts.add("modified=" + bound(modified.after()) + ":" + bound(modified.before()));
    }
    if (!created.isUnbounded()) {
      parts.add("created=" + bound(created.after()) + ":" + bound(created.before()));
    }
    if (!qFields.isEmpty()) {
      parts.add("qFields=" + qFields.stream()
          .map(SearchQueryField::value)
          .sorted()
          .collect(Collectors.joining(",")));
    }
    if (!versionRange.isUnbounded()) {
      parts.add("versionRange=" + versionRange.fingerprintValue());
    }
    if (!ownedBy.isEmpty()) {
      parts.add("ownedBy=" + canonicalList(ownedBy, false));
    }
    if (!createdBy.isEmpty()) {
      parts.add("createdBy=" + canonicalList(createdBy, false));
    }
    if (!categoryIds.isEmpty()) {
      parts.add("categoryIds=" + canonicalList(categoryIds, false));
      if (categoryIds.size() > 1 || categoryMatch != CategoryMatch.ANY) {
        parts.add("categoryMatch=" + categoryMatch.value());
      }
    } else if (categoryMatch != CategoryMatch.ANY) {
      parts.add("categoryMatch=" + categoryMatch.value());
    }
    if (!termSources.isEmpty()) {
      parts.add("termSources=" + canonicalList(termSources, true));
    }
    if (!sourceSystems.isEmpty()) {
      parts.add("sourceSystems=" + canonicalList(sourceSystems, true));
    }
    if (!ruleKinds.isEmpty()) {
      parts.add("ruleKinds=" + canonicalList(ruleKinds, false));
    }
    if (isBasedOn != null) {
      parts.add("isBasedOn=" + isBasedOn);
    }
    if (!booleanAnswers.isEmpty()) {
      parts.add("booleanAnswers=" + booleanAnswers.stream()
          .map(b -> b.template() + "\u001f" + b.path() + "\u001f" + b.state())
          .distinct()
          .sorted()
          .collect(Collectors.joining("\u001d")));
    }
    if (!datatypes.isEmpty()) {
      parts.add("datatypes=" + canonicalList(datatypes, false));
    }
    if (valueCount != null && !valueCount.isUnbounded()) {
      parts.add("valueCount=" + bound(valueCount.minValues()) + ":" + bound(valueCount.maxValues()));
    }
    if (folderId != null) {
      parts.add("folderId=" + folderId);
    }
    if (isOpen != null) {
      parts.add("isOpen=" + isOpen);
    }
    return String.join("\u001e", parts);
  }

  private static String bound(@Nullable Object value) {
    return value == null ? "" : value.toString();
  }

  private static String canonicalList(List<String> values, boolean caseInsensitive) {
    return values.stream()
        .map(v -> caseInsensitive ? v.toLowerCase(Locale.ROOT) : v)
        .distinct()
        .sorted(Comparator.naturalOrder())
        .collect(Collectors.joining("\u001f"));
  }

  public static Builder builder() {
    return new Builder();
  }

  public Builder toBuilder() {
    return new Builder()
        .sharing(sharing)
        .directSharingOnly(directSharingOnly)
        .modified(modified)
        .created(created)
        .qFields(qFields)
        .versionRange(versionRange)
        .ownedBy(ownedBy)
        .createdBy(createdBy)
        .categoryIds(categoryIds)
        .categoryMatch(categoryMatch)
        .termSources(termSources)
        .sourceSystems(sourceSystems)
        .ruleKinds(ruleKinds)
        .isBasedOn(isBasedOn)
        .booleanAnswers(booleanAnswers)
        .datatypes(datatypes)
        .valueCount(valueCount)
        .folderId(folderId)
        .isOpen(isOpen)
        .ownedElsewhere(ownedElsewhere);
  }

  /** Convenience helper for legacy positional overloads. */
  public static SearchFilters fromLegacy(@Nullable String categoryId, ModifiedDateRange modified,
                                         SearchSharingFilter sharing, Optional<BooleanAnswerFilter> answer,
                                         List<String> datatypes, List<String> ownedElsewhere,
                                         Optional<ValueCountFilter> valueCount) {
    Builder b = builder()
        .sharing(sharing)
        .modified(modified)
        .datatypes(datatypes)
        .ownedElsewhere(ownedElsewhere)
        .valueCount(valueCount.orElse(null));
    if (categoryId != null && !categoryId.isEmpty()) {
      b.categoryIds(List.of(categoryId));
    }
    answer.ifPresent(a -> b.booleanAnswers(List.of(a)));
    return b.build();
  }

  public static final class Builder {
    private SearchSharingFilter sharing = SearchSharingFilter.ALL;
    private boolean directSharingOnly;
    private ModifiedDateRange modified = ModifiedDateRange.ALL;
    private ModifiedDateRange created = ModifiedDateRange.ALL;
    private Set<SearchQueryField> qFields = Set.of();
    private VersionRangeFilter versionRange = VersionRangeFilter.ALL;
    private List<String> ownedBy = List.of();
    private List<String> createdBy = List.of();
    private List<String> categoryIds = List.of();
    private CategoryMatch categoryMatch = CategoryMatch.ANY;
    private List<String> termSources = List.of();
    private List<String> sourceSystems = List.of();
    private List<String> ruleKinds = List.of();
    private @Nullable String isBasedOn;
    private List<BooleanAnswerFilter> booleanAnswers = List.of();
    private List<String> datatypes = List.of();
    private @Nullable ValueCountFilter valueCount;
    private @Nullable String folderId;
    private @Nullable Boolean isOpen;
    private List<String> ownedElsewhere = List.of();

    public Builder sharing(@Nullable SearchSharingFilter sharing) {
      this.sharing = sharing == null ? SearchSharingFilter.ALL : sharing;
      return this;
    }

    public Builder directSharingOnly(boolean directSharingOnly) {
      this.directSharingOnly = directSharingOnly;
      return this;
    }

    public Builder modified(@Nullable ModifiedDateRange modified) {
      this.modified = modified == null ? ModifiedDateRange.ALL : modified;
      return this;
    }

    public Builder created(@Nullable ModifiedDateRange created) {
      this.created = created == null ? ModifiedDateRange.ALL : created;
      return this;
    }

    public Builder qFields(@Nullable Collection<SearchQueryField> qFields) {
      this.qFields = qFields == null ? Set.of() : Set.copyOf(new LinkedHashSet<>(qFields));
      return this;
    }

    public Builder versionRange(@Nullable VersionRangeFilter versionRange) {
      this.versionRange = versionRange == null ? VersionRangeFilter.ALL : versionRange;
      return this;
    }

    public Builder ownedBy(@Nullable List<String> ownedBy) {
      this.ownedBy = ownedBy == null ? List.of() : List.copyOf(ownedBy);
      return this;
    }

    public Builder createdBy(@Nullable List<String> createdBy) {
      this.createdBy = createdBy == null ? List.of() : List.copyOf(createdBy);
      return this;
    }

    public Builder categoryId(@Nullable String categoryId) {
      this.categoryIds = (categoryId == null || categoryId.isEmpty()) ? List.of() : List.of(categoryId);
      return this;
    }

    public Builder categoryIds(@Nullable List<String> categoryIds) {
      this.categoryIds = categoryIds == null ? List.of() : List.copyOf(categoryIds);
      return this;
    }

    public Builder categoryMatch(@Nullable CategoryMatch categoryMatch) {
      this.categoryMatch = categoryMatch == null ? CategoryMatch.ANY : categoryMatch;
      return this;
    }

    public Builder termSources(@Nullable List<String> termSources) {
      this.termSources = termSources == null ? List.of() : List.copyOf(termSources);
      return this;
    }

    public Builder sourceSystems(@Nullable List<String> sourceSystems) {
      this.sourceSystems = sourceSystems == null ? List.of() : List.copyOf(sourceSystems);
      return this;
    }

    public Builder ruleKinds(@Nullable List<String> ruleKinds) {
      this.ruleKinds = ruleKinds == null ? List.of() : List.copyOf(ruleKinds);
      return this;
    }

    public Builder isBasedOn(@Nullable String isBasedOn) {
      this.isBasedOn = isBasedOn;
      return this;
    }

    public Builder booleanAnswers(@Nullable List<BooleanAnswerFilter> booleanAnswers) {
      this.booleanAnswers = booleanAnswers == null ? List.of() : List.copyOf(booleanAnswers);
      return this;
    }

    public Builder datatypes(@Nullable List<String> datatypes) {
      this.datatypes = datatypes == null ? List.of() : List.copyOf(datatypes);
      return this;
    }

    public Builder valueCount(@Nullable ValueCountFilter valueCount) {
      this.valueCount = valueCount;
      return this;
    }

    public Builder folderId(@Nullable String folderId) {
      this.folderId = folderId;
      return this;
    }

    public Builder isOpen(@Nullable Boolean isOpen) {
      this.isOpen = isOpen;
      return this;
    }

    public Builder ownedElsewhere(@Nullable List<String> ownedElsewhere) {
      this.ownedElsewhere = ownedElsewhere == null ? List.of() : List.copyOf(ownedElsewhere);
      return this;
    }

    public SearchFilters build() {
      return new SearchFilters(sharing, directSharingOnly, modified, created, qFields, versionRange, ownedBy,
          createdBy, categoryIds, categoryMatch, termSources, sourceSystems, ruleKinds, isBasedOn, booleanAnswers,
          datatypes, valueCount, folderId, isOpen, ownedElsewhere);
    }
  }
}
