package org.metadatacenter.util.http;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.metadatacenter.config.PaginationConfig;
import org.metadatacenter.http.CedarResponseStatus;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.request.ModifiedDateRange;
import org.metadatacenter.rest.exception.CedarAssertionException;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PagedQueryValidationTest {

  private static final int RESULT_WINDOW = 1000;

  private PaginationConfig config;

  @BeforeEach
  void setUp() {
    config = mock(PaginationConfig.class);
    when(config.getDefaultPageSize()).thenReturn(25);
    when(config.getMaxPageSize()).thenReturn(100);
    when(config.getMaxOffset()).thenReturn(5000);
  }

  @Test
  void barePagedQueryUsesConfiguredLimitAndZeroOffset() throws Exception {
    PagedQuery query = new PagedQuery(config);

    query.validate();

    assertEquals(25, query.getLimit());
    assertEquals(0, query.getOffset());
  }

  @ParameterizedTest
  @ValueSource(strings = {"Sex:Male", "*"})
  void templateSelectorComposesWithTextQuery(String text) throws Exception {
    PagedSortedTypedSearchQuery query = new PagedSortedTypedSearchQuery(config)
        .q(Optional.of(text))
        .isBasedOn(Optional.of("https://repo.example/templates/example"));
    query.validate();
    assertEquals(text, query.getQ());
    assertEquals("https://repo.example/templates/example", query.getIsBasedOn());
    assertEquals(List.of(CedarResourceType.INSTANCE), query.getResourceTypeList());
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 25, 99, 100})
  void acceptsPositiveLimitsThroughConfiguredMaximum(int limit) throws Exception {
    PagedQuery query = new PagedQuery(config).limit(Optional.of(limit));
    query.validate();
    assertEquals(limit, query.getLimit());
  }

  @ParameterizedTest
  @ValueSource(ints = {Integer.MIN_VALUE, -1, 0, 101, Integer.MAX_VALUE})
  void rejectsLimitsOutsideConfiguredRangeAsBadRequests(int limit) {
    CedarAssertionException error = assertThrows(CedarAssertionException.class,
        () -> new PagedQuery(config).limit(Optional.of(limit)).validate());
    assertBadRequest(error);
    assertEquals(limit, error.getErrorPack().getParameters().get("limit"));
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 1, 100, Integer.MAX_VALUE})
  void acceptsEveryNonNegativeOffset(int offset) throws Exception {
    PagedQuery query = new PagedQuery(config).offset(Optional.of(offset));
    query.validate();
    assertEquals(offset, query.getOffset());
  }

  @ParameterizedTest
  @ValueSource(ints = {Integer.MIN_VALUE, -100, -1})
  void rejectsNegativeOffsetsAsBadRequests(int offset) {
    CedarAssertionException error = assertThrows(CedarAssertionException.class,
        () -> new PagedQuery(config).offset(Optional.of(offset)).validate());
    assertBadRequest(error);
    assertEquals(offset, error.getErrorPack().getParameters().get("offset"));
  }

  @Test
  void bareSortedQueryDefaultsToName() throws Exception {
    PagedSortedQuery query = new PagedSortedQuery(config);
    query.validate();
    assertEquals(List.of("name"), query.getSortList());
    assertEquals("name", query.getSortListAsString());
  }

  static Stream<Arguments> validSorts() {
    return Stream.of(
        Arguments.of("name", List.of("name")),
        Arguments.of("foldersFirst,-name", List.of("foldersFirst", "-name")),
        Arguments.of("-name", List.of("-name")),
        Arguments.of("createdOnTS", List.of("createdOnTS")),
        Arguments.of("-createdOnTS", List.of("-createdOnTS")),
        Arguments.of("lastUpdatedOnTS", List.of("lastUpdatedOnTS")),
        Arguments.of("-lastUpdatedOnTS", List.of("-lastUpdatedOnTS")),
        Arguments.of("name,-createdOnTS,lastUpdatedOnTS", List.of("name", "-createdOnTS", "lastUpdatedOnTS")),
        Arguments.of("  name,-lastUpdatedOnTS  ", List.of("name", "-lastUpdatedOnTS"))
    );
  }

  @ParameterizedTest
  @MethodSource("validSorts")
  void acceptsKnownAscendingDescendingAndCompoundSorts(String input, List<String> expected) throws Exception {
    PagedSortedQuery query = new PagedSortedQuery(config).sort(Optional.of(input));
    query.validate();
    assertEquals(expected, query.getSortList());
    assertEquals(String.join(",", expected), query.getSortListAsString());
  }

  @ParameterizedTest
  @ValueSource(strings = {"bogus", "-bogus", "Name", "createdOn", "--name", "name,bogus", "name,-bogus"})
  void rejectsUnknownSortFieldsAsBadRequests(String sort) {
    CedarAssertionException error = assertThrows(CedarAssertionException.class,
        () -> new PagedSortedQuery(config).sort(Optional.of(sort)).validate());
    assertBadRequest(error);
    assertEquals(sort.contains(",") ? sort.substring(sort.lastIndexOf(',') + 1) : sort,
        error.getErrorPack().getParameters().get("sort"));
  }

  @Test
  void bareTypedQueryDefaultsEveryFilter() throws Exception {
    PagedSortedTypedQuery query = new PagedSortedTypedQuery(config);
    query.validate();
    // General listings return authorized value constraints by default. Explicit selectors stay narrow.
    assertEquals(List.of(CedarResourceType.FOLDER, CedarResourceType.FIELD, CedarResourceType.ELEMENT,
        CedarResourceType.TEMPLATE, CedarResourceType.INSTANCE, CedarResourceType.VALUE_CONSTRAINT),
        query.getResourceTypeList());
    assertEquals(ResourceVersionFilter.ALL, query.getVersion());
    assertEquals(ResourcePublicationStatusFilter.ALL, query.getPublicationStatus());
  }

  static Stream<Arguments> validResourceTypes() {
    return Stream.of(
        Arguments.of("folder", List.of(CedarResourceType.FOLDER)),
        Arguments.of("field", List.of(CedarResourceType.FIELD)),
        Arguments.of("element", List.of(CedarResourceType.ELEMENT)),
        Arguments.of("template", List.of(CedarResourceType.TEMPLATE)),
        Arguments.of("instance", List.of(CedarResourceType.INSTANCE)),
        Arguments.of("field,element,template", List.of(CedarResourceType.FIELD, CedarResourceType.ELEMENT, CedarResourceType.TEMPLATE)),
        Arguments.of(" folder,instance ", List.of(CedarResourceType.FOLDER, CedarResourceType.INSTANCE)),
        Arguments.of("value-constraint", List.of(CedarResourceType.VALUE_CONSTRAINT)),
        Arguments.of("field,value-constraint", List.of(CedarResourceType.FIELD, CedarResourceType.VALUE_CONSTRAINT)),
        Arguments.of("field,element", List.of(CedarResourceType.FIELD, CedarResourceType.ELEMENT))
    );
  }

  @ParameterizedTest
  @MethodSource("validResourceTypes")
  void parsesEveryRestResourceTypeAndPreservesRequestedOrder(String input, List<CedarResourceType> expected) throws Exception {
    PagedSortedTypedQuery query = typedQuery().resourceTypes(Optional.of(input));
    query.validate();
    assertEquals(expected, query.getResourceTypeList());
    assertEquals(expected.stream().map(CedarResourceType::getValue).toList(), query.getResourceTypeAsStringList());
    assertEquals(expected.stream().map(CedarResourceType::getValue).reduce((a, b) -> a + "," + b).orElse(""),
        query.getResourceTypesAsString());
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "user", "group", "category", "element-instance", "unknown", "TEMPLATE",
      "value-constraints", "valueconstraint", "VALUE_CONSTRAINT"})
  void rejectsEmptyInternalAndUnknownResourceTypes(String resourceTypes) {
    CedarAssertionException error = assertThrows(CedarAssertionException.class,
        () -> typedQuery().resourceTypes(Optional.of(resourceTypes)).validate());
    assertBadRequest(error);
  }

  @ParameterizedTest
  @ValueSource(strings = {"latest", "latest-by-status", "all"})
  void acceptsEveryVersionFilter(String value) throws Exception {
    PagedSortedTypedQuery query = typedQuery().version(Optional.of(value));
    query.validate();
    assertEquals(value, query.getVersionAsString());
    assertEquals(ResourceVersionFilter.forValue(value), query.getVersion());
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "LATEST", "draft", "latest_by_status", " all "})
  void rejectsEmptyAndUnknownVersionFilters(String value) {
    CedarAssertionException error = assertThrows(CedarAssertionException.class,
        () -> typedQuery().version(Optional.of(value)).validate());
    assertBadRequest(error);
    assertEquals(value, error.getErrorPack().getParameters().get("version"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"bibo:draft", "bibo:published", "all"})
  void acceptsEveryPublicationStatusFilter(String value) throws Exception {
    PagedSortedTypedQuery query = typedQuery().publicationStatus(Optional.of(value));
    query.validate();
    assertEquals(value, query.getPublicationStatusAsString());
    assertEquals(ResourcePublicationStatusFilter.forValue(value), query.getPublicationStatus());
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "draft", "published", "BIBO:DRAFT", " all "})
  void rejectsEmptyAndUnknownPublicationStatusFilters(String value) {
    CedarAssertionException error = assertThrows(CedarAssertionException.class,
        () -> typedQuery().publicationStatus(Optional.of(value)).validate());
    assertBadRequest(error);
    assertEquals(value, error.getErrorPack().getParameters().get("publication_status"));
  }

  @Test
  void bareSearchQueryValidatesWithNullSearchSelectors() throws Exception {
    PagedSortedTypedSearchQuery query = new PagedSortedTypedSearchQuery(config);
    query.validate();
    assertNull(query.getQ());
    assertNull(query.getId());
    assertNull(query.getCategoryId());
    assertNull(query.getMode());
    assertNull(query.getIsBasedOn());
  }

  @ParameterizedTest
  @ValueSource(strings = {"heart", "a b", "x:y", "  retained whitespace  "})
  void acceptsNonBlankSearchText(String value) throws Exception {
    PagedSortedTypedSearchQuery query = searchQuery().q(Optional.of(value));
    query.validate();
    assertEquals(value, query.getQ());
  }

  @ParameterizedTest
  @ValueSource(strings = {"", " ", "\t\n"})
  void rejectsBlankSearchText(String value) {
    assertSearchBadRequest(q -> q.q(Optional.of(value)), "q", value);
  }

  @ParameterizedTest
  @ValueSource(strings = {"artifact-1", "https://repo.example/templates/1", "  opaque id  "})
  void acceptsNonBlankIdSelector(String value) throws Exception {
    PagedSortedTypedSearchQuery query = searchQuery().id(Optional.of(value));
    query.validate();
    assertEquals(value, query.getId());
  }

  @ParameterizedTest
  @ValueSource(strings = {"", " ", "\t"})
  void rejectsBlankIdSelector(String value) {
    assertSearchBadRequest(q -> q.id(Optional.of(value)), "id", value);
  }

  @ParameterizedTest
  @ValueSource(strings = {"https://repo.example/categories/1", "http://localhost:9010/categories/1-missing"})
  void acceptsACategoryIdentifier(String value) throws Exception {
    for (PagedSortedTypedQuery query : List.of(searchQuery().categoryId(Optional.of(value)),
        typedQuery().categoryId(Optional.of(value)))) {
      query.validate();
      assertEquals(value, query.getCategoryId());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"", " ", "\n", "category-1", "  category id  ", "null", "urn:category:1", "https://",
      "https:repo.example", "https://repo.example/categories/1 2", " https://repo.example/categories/1"})
  void rejectsACategorySelectorThatIsNoIdentifier(String value) {
    assertSearchBadRequest(q -> q.categoryId(Optional.of(value)), "category_id", value);
    assertBadRequest(assertThrows(CedarAssertionException.class,
        () -> typedQuery().categoryId(Optional.of(value)).validate()));
  }

  @ParameterizedTest
  @ValueSource(strings = {"all", "special", "custom-mode", "  mode  "})
  void acceptsNonBlankMode(String value) throws Exception {
    PagedSortedTypedSearchQuery query = searchQuery().mode(Optional.of(value));
    query.validate();
    assertEquals(value, query.getMode());
  }

  @ParameterizedTest
  @ValueSource(strings = {"", " ", "\r\n"})
  void rejectsBlankMode(String value) {
    assertSearchBadRequest(q -> q.mode(Optional.of(value)), "mode", value);
  }

  @ParameterizedTest
  @ValueSource(strings = {"https://repo.example/templates/1", "http://localhost/template", "ftp://example.org/template"})
  void acceptsUrlShapedIsBasedOnSelectorAndForcesInstanceType(String value) throws Exception {
    PagedSortedTypedSearchQuery query = searchQuery().isBasedOn(Optional.of(value));
    query.validate();
    assertEquals(value, query.getIsBasedOn());
    assertEquals(List.of(CedarResourceType.INSTANCE), query.getResourceTypeList());
  }

  @ParameterizedTest
  @ValueSource(strings = {"", " ", "not-a-url", "/templates/1", "repo.example/templates/1"})
  void rejectsMalformedIsBasedOnSelector(String value) {
    assertSearchBadRequest(q -> q.isBasedOn(Optional.of(value)), "is_based_on", value);
  }

  @Test
  void allowsInstanceResourceTypeAndRejectsNonInstanceTypesWhenIsBasedOnIsPresent() throws Exception {
    PagedSortedTypedSearchQuery ok = searchQuery()
        .isBasedOn(Optional.of("https://repo.example/templates/1"))
        .resourceTypes(Optional.of("instance"));
    ok.validate();
    assertEquals(List.of(CedarResourceType.INSTANCE), ok.getResourceTypeList());

    for (String badTypes : List.of("template", "instance,template", "folder", "value-constraint")) {
      PagedSortedTypedSearchQuery bad = searchQuery()
          .isBasedOn(Optional.of("https://repo.example/templates/1"))
          .resourceTypes(Optional.of(badTypes));
      CedarAssertionException error = assertThrows(CedarAssertionException.class, bad::validate, badTypes);
      assertBadRequest(error);
      assertEquals(badTypes, error.getErrorPack().getParameters().get("resource_types"));
    }
  }

  @Test
  void searchAcceptsVersionSortAndRejectsItWithMode() throws Exception {
    for (String sort : List.of("version", "-version", "foldersFirst,version", "foldersFirst,-version")) {
      PagedSortedTypedSearchQuery query = searchQuery().sort(Optional.of(sort));
      query.validate();
      assertEquals(sort, query.getSortListAsString());
    }
    // Non-search listings (Neo4j folder contents) still reject version sort.
    assertBadRequest(assertThrows(CedarAssertionException.class,
        () -> new PagedSortedQuery(config).sort(Optional.of("version")).validate()));
    assertBadRequest(assertThrows(CedarAssertionException.class,
        () -> typedQuery().sort(Optional.of("-version")).validate()));
    // Graph-backed mode=special-folders also rejects version sort.
    assertBadRequest(assertThrows(CedarAssertionException.class,
        () -> searchQuery().mode(Optional.of("special-folders")).sort(Optional.of("version")).validate()));
  }

  static Stream<Arguments> selectorsASearchByTemplateCannotHonour() {
    return Stream.of(
        Arguments.of("id", "https://repo.example/template-instances/1",
            (Consumer<PagedSortedTypedSearchQuery>) q -> q.id(Optional.of("https://repo.example/template-instances/1"))),
        Arguments.of("mode", "special-folders",
            (Consumer<PagedSortedTypedSearchQuery>) q -> q.mode(Optional.of("special-folders"))),
        Arguments.of("version", "latest",
            (Consumer<PagedSortedTypedSearchQuery>) q -> q.version(Optional.of("latest"))),
        Arguments.of("version", "latest-by-status",
            (Consumer<PagedSortedTypedSearchQuery>) q -> q.version(Optional.of("latest-by-status"))),
        Arguments.of("publication_status", "bibo:draft",
            (Consumer<PagedSortedTypedSearchQuery>) q -> q.publicationStatus(Optional.of("bibo:draft"))),
        Arguments.of("publication_status", "bibo:published",
            (Consumer<PagedSortedTypedSearchQuery>) q -> q.publicationStatus(Optional.of("bibo:published"))));
  }

  /**
   * A search by template returns instances of that template, so selectors/filters incompatible with instances
   * are refused with 400 rather than silently ignored.
   */
  @ParameterizedTest(name = "{0}={1}")
  @MethodSource("selectorsASearchByTemplateCannotHonour")
  void refusesASelectorOrFilterTheSearchByTemplateCannotHonour(String parameter, String value,
                                                                Consumer<PagedSortedTypedSearchQuery> configure) {
    PagedSortedTypedSearchQuery query = searchQuery().isBasedOn(Optional.of("https://repo.example/templates/1"));
    configure.accept(query);
    CedarAssertionException error = assertThrows(CedarAssertionException.class, query::validate);
    assertBadRequest(error);
    assertEquals(value, error.getErrorPack().getParameters().get(parameter));
    assertEquals("https://repo.example/templates/1", error.getErrorPack().getParameters().get("is_based_on"));
  }

  static Stream<Arguments> requestsASearchByTemplateHonours() {
    return Stream.of(
        // The Workspace's instance list
        Arguments.of("limit and offset",
            (Consumer<PagedSortedTypedSearchQuery>) q -> q.limit(Optional.of(50)).offset(Optional.of(0))),
        // The legacy Template Editor's instance count
        Arguments.of("sort, limit and offset",
            (Consumer<PagedSortedTypedSearchQuery>) q -> q.sort(Optional.of("name")).limit(Optional.of(100))
                .offset(Optional.of(0))),
        // A filter that filters nothing, as the template-impact tool asks for
        Arguments.of("every version and publication status",
            (Consumer<PagedSortedTypedSearchQuery>) q -> q.version(Optional.of("all"))
                .publicationStatus(Optional.of("all")).sort(Optional.of("createdOnTS,name"))),
        Arguments.of("a last-modified window",
            (Consumer<PagedSortedTypedSearchQuery>) q -> q.setModified(new ModifiedDateRange(1L, 2L))),
        Arguments.of("a text query",
            (Consumer<PagedSortedTypedSearchQuery>) q -> q.q(Optional.of("disease:CRC"))),
        Arguments.of("a sharing view",
            (Consumer<PagedSortedTypedSearchQuery>) q -> q.sharing(Optional.of("shared-with-me"))),
        Arguments.of("owned-by-me sharing view",
            (Consumer<PagedSortedTypedSearchQuery>) q -> q.sharing(Optional.of("owned-by-me"))),
        Arguments.of("a category filter",
            (Consumer<PagedSortedTypedSearchQuery>) q -> q.categoryId(Optional.of("https://repo.example/categories/1"))),
        Arguments.of("an empty sharing view, which means every artifact",
            (Consumer<PagedSortedTypedSearchQuery>) q -> q.sharing(Optional.of(""))));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("requestsASearchByTemplateHonours")
  void acceptsWhatTheSearchByTemplateHonours(String request, Consumer<PagedSortedTypedSearchQuery> configure)
      throws Exception {
    PagedSortedTypedSearchQuery query = searchQuery().isBasedOn(Optional.of("https://repo.example/templates/1"));
    configure.accept(query);
    query.validate();
    assertEquals("https://repo.example/templates/1", query.getIsBasedOn());
    assertEquals(List.of(CedarResourceType.INSTANCE), query.getResourceTypeList());
  }

  static Stream<Arguments> filterStringProjections() {
    return Stream.of(
        Arguments.of("latest", "bibo:draft"),
        Arguments.of("latest", "bibo:published"),
        Arguments.of("latest-by-status", "all"),
        Arguments.of("all", "bibo:draft"),
        Arguments.of("all", "all"));
  }

  @ParameterizedTest
  @MethodSource("filterStringProjections")
  void exposesValidatedVersionAndPublicationFiltersForDownstreamQueries(String version, String publication) throws Exception {
    PagedSortedTypedQuery query = typedQuery()
        .version(Optional.of(version))
        .publicationStatus(Optional.of(publication));
    query.validate();
    assertEquals(version, query.getVersionAsString());
    assertEquals(publication, query.getPublicationStatusAsString());
  }

  static Stream<Arguments> servableWindows() {
    return Stream.of(Arguments.of(0, 1), Arguments.of(0, 100), Arguments.of(900, 100), Arguments.of(999, 1));
  }

  @ParameterizedTest
  @MethodSource("servableWindows")
  void shallowSearchAcceptsAWindowTheIndexCanServe(int offset, int limit) throws Exception {
    PagedSortedTypedSearchQuery query = searchQuery().limit(Optional.of(limit)).offset(Optional.of(offset));
    query.validate();
    query.validateShallowWindow(RESULT_WINDOW);
    assertEquals(offset, query.getOffset());
  }

  static Stream<Arguments> unservableWindows() {
    return Stream.of(Arguments.of(1000, 1), Arguments.of(901, 100), Arguments.of(Integer.MAX_VALUE, 100));
  }

  @ParameterizedTest
  @MethodSource("unservableWindows")
  void shallowSearchRefusesAWindowWiderThanTheIndexResultWindow(int offset, int limit) throws Exception {
    // OpenSearch rejects from+size past index.max_result_window, which reaches the caller as a 500
    // unless it is refused here. The message has to send them to the call that can serve it.
    PagedSortedTypedSearchQuery query = searchQuery().limit(Optional.of(limit)).offset(Optional.of(offset));
    query.validate();

    CedarAssertionException error = assertThrows(CedarAssertionException.class, () -> query.validateShallowWindow(RESULT_WINDOW));

    assertBadRequest(error);
    assertEquals(offset, error.getErrorPack().getParameters().get("offset"));
    assertTrue(error.getMessage().contains("/search-deep"), error.getMessage());
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 1000, 4999, 5000})
  void deepSearchAcceptsAnyOffsetThroughTheConfiguredMaximum(int offset) throws Exception {
    PagedSortedTypedSearchQuery query = searchQuery().offset(Optional.of(offset));
    query.validate();
    query.validateDeepOffset();
    assertEquals(offset, query.getOffset());
  }

  @ParameterizedTest
  @ValueSource(ints = {5001, 250_000, Integer.MAX_VALUE})
  void deepSearchRefusesAnOffsetPastTheWalkItWillPayFor(int offset) throws Exception {
    PagedSortedTypedSearchQuery query = searchQuery().offset(Optional.of(offset));
    query.validate();

    CedarAssertionException error = assertThrows(CedarAssertionException.class, query::validateDeepOffset);

    assertBadRequest(error);
    assertEquals(offset, error.getErrorPack().getParameters().get("offset"));
    assertTrue(error.getMessage().contains("5000"), error.getMessage());
  }

  @Test
  void theDeepMaximumIsTheOnlyOffsetBoundTheDeepCallApplies() throws Exception {
    // The window that stops the shallow call is exactly what the deep one exists to page past.
    PagedSortedTypedSearchQuery query = searchQuery().limit(Optional.of(100)).offset(Optional.of(4000));
    query.validate();

    query.validateDeepOffset();
    assertThrows(CedarAssertionException.class, () -> query.validateShallowWindow(RESULT_WINDOW));
  }

  private PagedSortedTypedQuery typedQuery() {
    return new PagedSortedTypedQuery(config);
  }

  private PagedSortedTypedSearchQuery searchQuery() {
    return new PagedSortedTypedSearchQuery(config);
  }

  private void assertSearchBadRequest(Consumer<PagedSortedTypedSearchQuery> configure, String parameter, String value) {
    PagedSortedTypedSearchQuery query = searchQuery();
    configure.accept(query);
    CedarAssertionException error = assertThrows(CedarAssertionException.class, query::validate);
    assertBadRequest(error);
    assertEquals(value, error.getErrorPack().getParameters().get(parameter));
  }

  @Test
  void fixedSizeQueryUsesItsOwnDefaultAndCarriesNoConfiguration() throws Exception {
    PagedQuery query = new PagedQuery(40, 200);

    query.validate();

    assertEquals(40, query.getLimit());
    assertEquals(0, query.getOffset());
    assertNull(query.getPaginationConfig());
  }

  @Test
  void fixedSizeQueryRefusesALimitAboveItsMaximum() {
    PagedQuery query = new PagedQuery(40, 200).limit(Optional.of(201));

    CedarAssertionException error = assertThrows(CedarAssertionException.class, query::validate);

    assertBadRequest(error);
    assertEquals(201, error.getErrorPack().getParameters().get("limit"));
  }

  @Test
  void maximumOffsetAdmitsTheBoundItself() throws Exception {
    PagedQuery query = new PagedQuery(40, 200).offset(Optional.of(10_000)).maxOffset(10_000);

    query.validate();

    assertEquals(10_000, query.getOffset());
  }

  @Test
  void maximumOffsetRefusesAnOffsetBeyondIt() {
    PagedQuery query = new PagedQuery(40, 200).offset(Optional.of(10_001)).maxOffset(10_000);

    CedarAssertionException error = assertThrows(CedarAssertionException.class, query::validate);

    assertBadRequest(error);
    assertEquals(10_001, error.getErrorPack().getParameters().get("offset"));
  }

  @Test
  void anOffsetIsUnboundedWhenNoMaximumIsSet() throws Exception {
    PagedQuery query = new PagedQuery(config).offset(Optional.of(1_000_000));

    query.validate();

    assertEquals(1_000_000, query.getOffset());
  }

  @ParameterizedTest
  @ValueSource(strings = {"page", "pageSize", "page_size"})
  void refusesAWithdrawnPageNumberParameterNamingIt(String parameter) {
    PagedQuery query = new PagedQuery(40, 200).queryParameters(Map.of(parameter, List.of("2"), "limit", List.of("10")));

    CedarAssertionException error = assertThrows(CedarAssertionException.class, query::validate);

    assertBadRequest(error);
    assertEquals("2", error.getErrorPack().getParameters().get(parameter));
    assertEquals("Paging by page number is no longer supported. Send limit (1 to 200, default 40) and offset "
        + "(default 0) instead.", error.getMessage());
  }

  @ParameterizedTest
  @ValueSource(strings = {"page", "pageSize", "page_size"})
  void everyPagedQueryKindRefusesAPageNumberParameter(String parameter) {
    Map<String, List<String>> sent = Map.of(parameter, List.of("1"));
    PagedSortedTypedSearchQuery search = searchQuery();
    search.queryParameters(sent);
    PagedSortedTypedQuery typed = typedQuery();
    typed.queryParameters(sent);
    PagedSortedQuery sorted = new PagedSortedQuery(config);
    sorted.queryParameters(sent);

    for (PagedQuery query : List.of(search, typed, sorted)) {
      CedarAssertionException error = assertThrows(CedarAssertionException.class, query::validate);
      assertBadRequest(error);
      assertEquals("1", error.getErrorPack().getParameters().get(parameter));
    }
  }

  @Test
  void acceptsARequestWhoseQueryCarriesNoPageNumber() throws Exception {
    PagedQuery query = new PagedQuery(config).limit(Optional.of(10))
        .queryParameters(Map.of("limit", List.of("10"), "pages", List.of("2")));

    query.validate();

    assertEquals(10, query.getLimit());
  }

  /** Every paged query kind reads the limit, offset and sort it was given, whichever builder set them. */
  @Test
  void everyPagedQueryKindReadsTheLimitOffsetAndSortItWasGiven() throws Exception {
    PagedSortedQuery sorted = new PagedSortedQuery(config).limit(Optional.of(7)).offset(Optional.of(3))
        .sort(Optional.of("-name"));
    PagedSortedTypedQuery typed = typedQuery().limit(Optional.of(7)).offset(Optional.of(3))
        .sort(Optional.of("-name"));
    PagedSortedTypedSearchQuery search = searchQuery().sharing(Optional.empty()).limit(Optional.of(7))
        .offset(Optional.of(3)).sort(Optional.of("-name"));

    for (PagedSortedQuery query : List.of(sorted, typed, search)) {
      query.validate();
      assertEquals(7, query.getLimit());
      assertEquals(3, query.getOffset());
      assertEquals(List.of("-name"), query.getSortList());
    }
  }

  @Test
  void everyPagedQueryKindRefusesABadLimitOffsetOrSort() {
    List<Consumer<PagedSortedQuery>> faults = List.of(
        query -> query.limit(Optional.of(0)),
        query -> query.offset(Optional.of(-1)),
        query -> query.sort(Optional.of("bogus")));
    for (Consumer<PagedSortedQuery> fault : faults) {
      for (PagedSortedQuery query : List.of(new PagedSortedQuery(config), typedQuery(), searchQuery())) {
        fault.accept(query);
        assertBadRequest(assertThrows(CedarAssertionException.class, query::validate));
      }
    }
  }

  /** Without a template selector, a search reads its resource types as a listing does. */
  @Test
  void aSearchWithoutATemplateReadsItsResourceTypes() throws Exception {
    PagedSortedTypedSearchQuery query = searchQuery().resourceTypes(Optional.of("template,element"));

    query.validate();

    assertEquals(List.of(CedarResourceType.TEMPLATE, CedarResourceType.ELEMENT), query.getResourceTypeList());
    assertSearchBadRequest(search -> search.resourceTypes(Optional.of("bogus")), "invalidResourceTypes", "bogus");
  }

  private static void assertBadRequest(CedarAssertionException error) {
    assertEquals(CedarResponseStatus.BAD_REQUEST, error.getErrorPack().getStatus());
  }
}
