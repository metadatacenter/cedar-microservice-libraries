package org.metadatacenter.util.http;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.metadatacenter.constant.HttpConstants;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LinkHeaderUtilTest {

  private static final String BASE = "https://repo.example/resources?q=heart";

  static Stream<Arguments> pagePositions() {
    return Stream.of(
        Arguments.of(0L, 1, 0, null, null),
        Arguments.of(0L, 10, 0, null, null),
        Arguments.of(1L, 10, 0, null, null),
        Arguments.of(100L, 10, 0, null, 10L),
        Arguments.of(100L, 10, 10, 0L, 20L),
        Arguments.of(100L, 10, 50, 40L, 60L),
        Arguments.of(100L, 10, 90, 80L, null),
        Arguments.of(95L, 10, 90, 80L, null),
        Arguments.of(95L, 10, 80, 70L, 90L),
        Arguments.of(7L, 3, 3, 0L, 6L),
        // An offset less than a limit in still has a previous page, which starts at the beginning.
        Arguments.of(7L, 3, 2, 0L, 5L),
        Arguments.of(100L, 10, 1, 0L, 11L),
        Arguments.of(100L, 10, 5, 0L, 15L),
        // An offset off the page grid steps back by a whole limit.
        Arguments.of(100L, 10, 95, 85L, null),
        Arguments.of(100L, 10, 17, 7L, 27L)
    );
  }

  @ParameterizedTest
  @MethodSource("pagePositions")
  void exposesPreviousAndNextOnlyWhenThosePagesExist(long total, int limit, int offset,
                                                      Long expectedPrevious, Long expectedNext) throws Exception {
    Map<String, String> links = LinkHeaderUtil.getPagingLinkHeaders(BASE, total, limit, offset);

    assertOptionalOffset(links, HttpConstants.HEADER_LINK_TYPE_PREV, expectedPrevious);
    assertOptionalOffset(links, HttpConstants.HEADER_LINK_TYPE_NEXT, expectedNext);
    assertEquals(0L, offsetOf(links.get(HttpConstants.HEADER_LINK_TYPE_FIRST)));
    long expectedLast = total == 0 ? 0 : ((total - 1) / limit) * limit;
    assertEquals(expectedLast, offsetOf(links.get(HttpConstants.HEADER_LINK_TYPE_LAST)));
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(ints = {Integer.MIN_VALUE, -1, 0})
  void invalidPageSizeProducesNoBrokenOrDivideByZeroLinks(Integer limit) {
    assertTrue(LinkHeaderUtil.getPagingLinkHeaders(BASE, 100L, limit, 0).isEmpty());
  }

  @ParameterizedTest
  @ValueSource(longs = {Long.MIN_VALUE, -100, -1})
  void invalidTotalProducesNoLinks(long total) {
    assertTrue(LinkHeaderUtil.getPagingLinkHeaders(BASE, total, 10, 0).isEmpty());
  }

  @Test
  void nullOffsetDefaultsToFirstPage() throws Exception {
    Map<String, String> links = LinkHeaderUtil.getPagingLinkHeaders(BASE, 100L, 10, null);
    assertFalse(links.containsKey(HttpConstants.HEADER_LINK_TYPE_PREV));
    assertEquals(10L, offsetOf(links.get(HttpConstants.HEADER_LINK_TYPE_NEXT)));
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "https://repo.example/resources?offset=0&limit=10",
      "https://repo.example/resources?limit=10&offset=0&q=heart",
      "https://repo.example/resources?offset=999&offset=0&limit=1&limit=10",
      "https://repo.example/resources?q=heart%20disease&offset=0&limit=10"
  })
  void replacesExistingPaginationParametersInsteadOfDuplicatingThem(String baseUrl) throws Exception {
    Map<String, String> links = LinkHeaderUtil.getPagingLinkHeaders(baseUrl, 100L, 10, 0);

    for (String link : links.values()) {
      assertEquals(1, values(link, "offset").size());
      assertEquals(1, values(link, "limit").size());
      assertEquals("10", values(link, "limit").get(0));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"q", "resource_types", "publication_status"})
  void preservesUnrelatedQueryParameters(String parameter) throws Exception {
    String base = "https://repo.example/resources?" + parameter + "=a%20value&offset=5&limit=5";
    Map<String, String> links = LinkHeaderUtil.getPagingLinkHeaders(base, 30L, 5, 5);

    for (String link : links.values()) {
      assertEquals(List.of("a value"), values(link, parameter));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"https://repo.example/resources", "http://localhost:8080/resources?q=x"})
  void uriOverloadMatchesStringOverload(String base) {
    assertEquals(LinkHeaderUtil.getPagingLinkHeaders(base, 42L, 10, 10),
        LinkHeaderUtil.getPagingLinkHeaders(URI.create(base), 42L, 10, 10));
  }

  @Test
  void combinedHeaderContainsEveryGeneratedRelationInRfcLinkSyntax() {
    Map<String, String> links = LinkHeaderUtil.getPagingLinkHeaders(BASE, 100L, 10, 50);
    String header = LinkHeaderUtil.getPagingLinkHeader(BASE, 100L, 10, 50);

    assertEquals(4, links.size());
    for (Map.Entry<String, String> link : links.entrySet()) {
      assertTrue(header.contains("<" + link.getValue() + ">; rel=\"" + link.getKey() + "\""));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"Sex:Male AND Sex:Female", "\"Dried blood spot\"", "C++ & café", "rad\\*"})
  void followsOffsetAndContinuationLinksWithoutChangingTheSearchExpression(String expression) throws Exception {
    String encoded = java.net.URLEncoder.encode(expression, java.nio.charset.StandardCharsets.UTF_8);
    for (String query : List.of(encoded, encoded.replace("+", "%20"))) {
      String base = "https://resource.example/search-deep?q=" + query + "&limit=3";
      for (String link : LinkHeaderUtil.getPagingLinkHeaders(base, 20L, 3, 3).values()) {
        assertEquals(List.of(expression), values(link, "q"));
        for (String next : LinkHeaderUtil.getPagingLinkHeaders(link, 20L, 3, 6).values())
          assertEquals(List.of(expression), values(next, "q"));
      }
      for (String link : LinkHeaderUtil.getContinuationLinkHeaders(base, 3, "token+/%=").values())
        assertEquals(List.of(expression), values(link, "q"));
      assertEquals(List.of("token+/%="), values(
          LinkHeaderUtil.getContinuationLinkHeaders(base, 3, "token+/%=").get("next"), "continuation"));
    }
  }

  @Test
  void shallowWindowCapSuppressesNextAndLastBeyondMaxResultWindow() throws Exception {
    // At exact 10,000 boundary: offset=9800, limit=100 -> next=9900 (9900+100<=10000) and last=9900 are valid.
    Map<String, String> exact = LinkHeaderUtil.getPagingLinkHeaders(BASE, 10_000L, 100, 9800, 10_000);
    assertEquals(9900L, offsetOf(exact.get(HttpConstants.HEADER_LINK_TYPE_NEXT)));
    assertEquals(9900L, offsetOf(exact.get(HttpConstants.HEADER_LINK_TYPE_LAST)));
    assertEquals(0L, offsetOf(exact.get(HttpConstants.HEADER_LINK_TYPE_FIRST)));
    assertEquals(9700L, offsetOf(exact.get(HttpConstants.HEADER_LINK_TYPE_PREV)));

    // Beyond 10,000 (total=10,001): at offset=9900, limit=100, next would be offset=10000 (10000+100>10000)
    // and last would be offset=10000 -> both suppressed; first and prev stay valid.
    Map<String, String> atEndOfWindow = LinkHeaderUtil.getPagingLinkHeaders(BASE, 10_001L, 100, 9900, 10_000);
    assertFalse(atEndOfWindow.containsKey(HttpConstants.HEADER_LINK_TYPE_NEXT), atEndOfWindow::toString);
    assertFalse(atEndOfWindow.containsKey(HttpConstants.HEADER_LINK_TYPE_LAST), atEndOfWindow::toString);
    assertEquals(0L, offsetOf(atEndOfWindow.get(HttpConstants.HEADER_LINK_TYPE_FIRST)));
    assertEquals(9800L, offsetOf(atEndOfWindow.get(HttpConstants.HEADER_LINK_TYPE_PREV)));

    // Earlier in the same 10,001-hit result set: next=9900 is still valid, but last=10000 is suppressed.
    Map<String, String> beforeEnd = LinkHeaderUtil.getPagingLinkHeaders(BASE, 10_001L, 100, 9800, 10_000);
    assertEquals(9900L, offsetOf(beforeEnd.get(HttpConstants.HEADER_LINK_TYPE_NEXT)));
    assertFalse(beforeEnd.containsKey(HttpConstants.HEADER_LINK_TYPE_LAST), beforeEnd::toString);

    // Non-divisible window (maxResultWindow=10, limit=3, total=11): offset=6 -> next=9 (9+3=12>10) suppressed.
    Map<String, String> nonDivisible = LinkHeaderUtil.getPagingLinkHeaders(BASE, 11L, 3, 6, 10);
    assertFalse(nonDivisible.containsKey(HttpConstants.HEADER_LINK_TYPE_NEXT), nonDivisible::toString);
    assertFalse(nonDivisible.containsKey(HttpConstants.HEADER_LINK_TYPE_LAST), nonDivisible::toString);
    assertEquals(3L, offsetOf(nonDivisible.get(HttpConstants.HEADER_LINK_TYPE_PREV)));
  }

  private static void assertOptionalOffset(Map<String, String> links, String relation, Long expected) throws Exception {
    if (expected == null) {
      assertFalse(links.containsKey(relation));
    } else {
      assertEquals(expected.longValue(), offsetOf(links.get(relation)));
    }
  }

  private static long offsetOf(String uri) throws Exception {
    return Long.parseLong(values(uri, "offset").get(0));
  }

  private static List<String> values(String uri, String name) throws Exception {
    // Decode independently of the builder under test, with HTTP query/form semantics.
    return java.util.Arrays.stream(URI.create(uri).getRawQuery().split("&"))
        .map(pair -> pair.split("=", 2))
        .filter(pair -> name.equals(java.net.URLDecoder.decode(pair[0], java.nio.charset.StandardCharsets.UTF_8)))
        .map(pair -> java.net.URLDecoder.decode(pair[1], java.nio.charset.StandardCharsets.UTF_8))
        .toList();
  }
}
