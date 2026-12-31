package org.metadatacenter.server.search.elasticsearch.worker;

import org.junit.jupiter.api.Test;
import org.metadatacenter.model.request.ModifiedDateRange;
import org.metadatacenter.model.request.SearchSharingFilter;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SearchFiltersTest {

  private static final String TEMPLATE_A = "https://repo.example/templates/aaaa";
  private static final String TEMPLATE_B = "https://repo.example/templates/bbbb";

  @Test
  void defaultFiltersProduceEmptyFingerprintFragment() {
    assertEquals("", SearchFilters.NONE.fingerprintFragment());
    assertNull(SearchFilters.NONE.singleCategoryId());
  }

  @Test
  void everyActiveFilterProducesADistinctFingerprintAndOwnedElsewhereIsExcluded() throws Exception {
    List<SearchFilters> variants = List.of(
        SearchFilters.NONE,
        SearchFilters.builder().sharing(SearchSharingFilter.OWNED_BY_ME).build(),
        SearchFilters.builder().sharing(SearchSharingFilter.SHARED_WITH_ME).build(),
        SearchFilters.builder().sharing(SearchSharingFilter.SHARED_WITH_ME).directSharingOnly(true).build(),
        SearchFilters.builder().sharing(SearchSharingFilter.SHARED_WITH_EVERYBODY).build(),
        SearchFilters.builder().sharing(SearchSharingFilter.SHARED_WITH_EVERYBODY).directSharingOnly(true).build(),
        SearchFilters.builder().modified(new ModifiedDateRange(100L, null)).build(),
        SearchFilters.builder().created(new ModifiedDateRange(100L, 200L)).build(),
        SearchFilters.builder().qFields(Set.of(SearchQueryField.NAME)).build(),
        SearchFilters.builder().qFields(Set.of(SearchQueryField.DESCRIPTION)).build(),
        SearchFilters.builder().versionRange(VersionRangeFilter.parse("1", "1")).build(),
        SearchFilters.builder().ownedBy(List.of("https://metadatacenter.org/users/u1")).build(),
        SearchFilters.builder().createdBy(List.of("https://metadatacenter.org/users/u1")).build(),
        SearchFilters.builder().categoryId("https://repo.example/categories/c1").build(),
        SearchFilters.builder().categoryIds(List.of("https://repo.example/categories/c1", "https://repo.example/categories/c2"))
            .categoryMatch(CategoryMatch.ANY).build(),
        SearchFilters.builder().categoryIds(List.of("https://repo.example/categories/c1", "https://repo.example/categories/c2"))
            .categoryMatch(CategoryMatch.ALL).build(),
        SearchFilters.builder().termSources(List.of("NCIT")).build(),
        SearchFilters.builder().sourceSystems(List.of("bioportal")).build(),
        SearchFilters.builder().ruleKinds(List.of("ontology")).build(),
        SearchFilters.builder().isBasedOn(TEMPLATE_A).build(),
        SearchFilters.builder().isBasedOn(TEMPLATE_A)
            .booleanAnswers(List.of(new BooleanAnswerFilter(TEMPLATE_A, "/a", "true"))).build(),
        SearchFilters.builder().datatypes(List.of("iri")).build(),
        SearchFilters.builder().valueCount(ValueCountFilter.exact(2)).build(),
        SearchFilters.builder().folderId("https://repo.example/folders/f1").build(),
        SearchFilters.builder().isOpen(true).build(),
        SearchFilters.builder().isOpen(false).build()
    );
    Set<String> seen = new HashSet<>();
    for (SearchFilters variant : variants) {
      assertTrue(seen.add(variant.fingerprintFragment()), "Duplicate fingerprint for: " + variant);
    }

    // ownedElsewhere is caller-derived runtime state, not part of the continuation fingerprint.
    SearchFilters withoutElsewhere = SearchFilters.builder().sharing(SearchSharingFilter.SHARED_WITH_ME).build();
    SearchFilters withElsewhere = withoutElsewhere.toBuilder().ownedElsewhere(List.of("doc-1")).build();
    assertEquals(withoutElsewhere.fingerprintFragment(), withElsewhere.fingerprintFragment());

    // directSharingOnly applies only to shared-with-me and shared-with-everybody.
    assertEquals("", SearchFilters.builder().directSharingOnly(true).build().fingerprintFragment());
    assertEquals(
        SearchFilters.builder().sharing(SearchSharingFilter.OWNED_BY_ME).build().fingerprintFragment(),
        SearchFilters.builder().sharing(SearchSharingFilter.OWNED_BY_ME).directSharingOnly(true).build().fingerprintFragment());
  }

  @Test
  void multiValuedFiltersCanonicalizeOrderAndCaseWhereAppropriate() {
    SearchFilters first = SearchFilters.builder()
        .qFields(Set.of(SearchQueryField.IDENTIFIER, SearchQueryField.NAME))
        .ownedBy(List.of("u2", "u1", "u2"))
        .categoryIds(List.of("c2", "c1"))
        .termSources(List.of("HP", "NCIT"))
        .sourceSystems(List.of("FHIR", "BioPortal"))
        .ruleKinds(List.of("ontology", "branch"))
        .booleanAnswers(List.of(
            new BooleanAnswerFilter(TEMPLATE_A, "/b", "false"),
            new BooleanAnswerFilter(TEMPLATE_A, "/a", "true")))
        .build();
    SearchFilters second = SearchFilters.builder()
        .qFields(Set.of(SearchQueryField.NAME, SearchQueryField.IDENTIFIER))
        .ownedBy(List.of("u1", "u2"))
        .categoryIds(List.of("c1", "c2"))
        .termSources(List.of("ncit", "hp"))
        .sourceSystems(List.of("bioportal", "fhir"))
        .ruleKinds(List.of("branch", "ontology"))
        .booleanAnswers(List.of(
            new BooleanAnswerFilter(TEMPLATE_A, "/a", "true"),
            new BooleanAnswerFilter(TEMPLATE_A, "/b", "false")))
        .build();
    assertEquals(first.fingerprintFragment(), second.fingerprintFragment());
    assertNull(first.singleCategoryId());
    assertEquals("c1", SearchFilters.builder().categoryId("c1").build().singleCategoryId());
  }

  @Test
  void validatesEnumParsingAndMismatchedBooleanTemplates() {
    assertEquals(SearchQueryField.NAME, SearchQueryField.fromValue("name"));
    assertEquals(SearchQueryField.DESCRIPTION, SearchQueryField.fromValue("description"));
    assertEquals(SearchQueryField.IDENTIFIER, SearchQueryField.fromValue("identifier"));
    assertThrows(IllegalArgumentException.class, () -> SearchQueryField.fromValue("title"));
    assertThrows(IllegalArgumentException.class, () -> SearchQueryField.fromValue(null));

    assertEquals(CategoryMatch.ANY, CategoryMatch.fromValue("any"));
    assertEquals(CategoryMatch.ALL, CategoryMatch.fromValue("all"));
    assertThrows(IllegalArgumentException.class, () -> CategoryMatch.fromValue("none"));
    assertThrows(IllegalArgumentException.class, () -> CategoryMatch.fromValue(null));

    assertThrows(IllegalArgumentException.class, () -> SearchFilters.builder()
        .isBasedOn(TEMPLATE_A)
        .booleanAnswers(List.of(new BooleanAnswerFilter(TEMPLATE_B, "/a", "true")))
        .build());
    assertThrows(IllegalArgumentException.class, () -> SearchFilters.builder()
        .booleanAnswers(List.of(
            new BooleanAnswerFilter(TEMPLATE_A, "/a", "true"),
            new BooleanAnswerFilter(TEMPLATE_B, "/b", "false")))
        .build());
    assertNotEquals(
        SearchFilters.builder().categoryMatch(CategoryMatch.ANY).build().fingerprintFragment(),
        SearchFilters.builder().categoryMatch(CategoryMatch.ALL).build().fingerprintFragment());
  }
}
