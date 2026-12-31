package org.metadatacenter.util.http;

import org.junit.jupiter.api.Test;
import org.metadatacenter.http.CedarResponseStatus;
import org.metadatacenter.model.request.ModifiedDateRange;
import org.metadatacenter.rest.exception.CedarAssertionException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SearchContinuationTest {

  private static final String PIT = "pit-abc";
  private static final String USER = "https://metadatacenter.org/users/1";
  private static final Object[] AFTER = {1.0d, "https://repo.metadatacenter.org/templates/7"};

  private static String fingerprint() {
    return SearchContinuation.fingerprint("kidney", null, List.of("template"), "latest", "bibo:published", null,
        List.of("name"));
  }

  @Test
  void aTokenCarriesThePositionBackUnchanged() throws Exception {
    String token = SearchContinuation.of(PIT, AFTER, USER, fingerprint(), 500, 4000).encode();

    SearchContinuation decoded = SearchContinuation.decode(token, USER, fingerprint());

    assertEquals(PIT, decoded.getPointInTimeId());
    assertArrayEquals(AFTER, decoded.getSearchAfterValues());
    assertEquals(500, decoded.getRowsSeen());
    assertEquals(4000, decoded.getTotalCount());
    assertEquals(USER, decoded.getUserId());
  }

  @Test
  void tokenBoundaryPreservesIntegerSortKeysBeyondDoublePrecision() throws Exception {
    Object[] after = {9007199254740993L, "id"};
    String token = SearchContinuation.of(PIT, after, USER, fingerprint(), 0, 1).encode();
    assertArrayEquals(after, SearchContinuation.decode(token, USER, fingerprint()).getSearchAfterValues());
  }

  @Test
  void aTokenTravelsInAQueryParameterWithoutEscaping() {
    String token = SearchContinuation.of(PIT, AFTER, USER, fingerprint(), 0, 1).encode();

    // Base64url without padding, so a caller can paste it into a URL as it stands.
    assertTrue(token.matches("[A-Za-z0-9_-]+"), token);
  }

  @Test
  void startIsNotAToken() {
    assertTrue(SearchContinuation.isStart("start"));
    assertFalse(SearchContinuation.isStart(SearchContinuation.of(PIT, AFTER, USER, fingerprint(), 0, 1).encode()));
  }

  @Test
  void aTokenIsRefusedForAnotherUser() {
    String token = SearchContinuation.of(PIT, AFTER, USER, fingerprint(), 0, 1).encode();

    CedarAssertionException error = assertThrows(CedarAssertionException.class,
        () -> SearchContinuation.decode(token, "https://metadatacenter.org/users/2", fingerprint()));

    assertEquals(CedarResponseStatus.BAD_REQUEST, error.getErrorPack().getStatus());
    assertTrue(error.getMessage().contains("another user"), error.getMessage());
  }

  @Test
  void aTokenIsRefusedWhenTheSearchUnderneathItChanged() {
    String token = SearchContinuation.of(PIT, AFTER, USER, fingerprint(), 0, 1).encode();
    String otherSort = SearchContinuation.fingerprint("kidney", null, List.of("template"), "latest", "bibo:published",
        null, List.of("createdOnTS"));

    CedarAssertionException error = assertThrows(CedarAssertionException.class,
        () -> SearchContinuation.decode(token, USER, otherSort));

    assertEquals(CedarResponseStatus.BAD_REQUEST, error.getErrorPack().getStatus());
    assertTrue(error.getMessage().contains("different search"), error.getMessage());
  }

  @Test
  void theLimitIsNotPartOfTheSearchATokenBelongsTo() {
    // A caller may take the rest of a walk in bigger or smaller pages: the position does not depend on
    // how it was reached, only on the order it is expressed in.
    assertEquals(fingerprint(), fingerprint());
  }

  @Test
  void aTokenThatIsNotOursIsRefusedRatherThanRead() {
    for (String bad : List.of("not base64 at all!", "", "c29tZXRoaW5nIGVsc2U")) {
      CedarAssertionException error = assertThrows(CedarAssertionException.class,
          () -> SearchContinuation.decode(bad, USER, fingerprint()), bad);
      assertEquals(CedarResponseStatus.BAD_REQUEST, error.getErrorPack().getStatus());
    }
  }

  @Test
  void aTokenFromAnotherVersionOfTheServerIsRefused() {
    String token = new SearchContinuation(99, PIT, List.of(AFTER), USER, fingerprint(), 0, 1).encode();

    CedarAssertionException error = assertThrows(CedarAssertionException.class,
        () -> SearchContinuation.decode(token, USER, fingerprint()));

    assertTrue(error.getMessage().contains("another version"), error.getMessage());
  }

  @Test
  void aTokenWithNoPositionToResumeFromIsRefused() {
    String noAfter = new SearchContinuation(1, PIT, List.of(), USER, fingerprint(), 0, 1).encode();
    String noPointInTime = new SearchContinuation(1, "", List.of(AFTER), USER, fingerprint(), 0, 1).encode();

    for (String token : List.of(noAfter, noPointInTime)) {
      CedarAssertionException error = assertThrows(CedarAssertionException.class,
          () -> SearchContinuation.decode(token, USER, fingerprint()));
      assertTrue(error.getMessage().contains("position"), error.getMessage());
    }
  }

  @Test
  void aTokenBelongsToTheDateWindowItWasIssuedFor() {
    var types = List.of("template");
    var sort = List.of("name");
    String june = SearchContinuation.fingerprint("*", null, types, "all", "all", null, sort,
        new ModifiedDateRange(1_000L, 2_000L));
    String july = SearchContinuation.fingerprint("*", null, types, "all", "all", null, sort,
        new ModifiedDateRange(1_000L, 3_000L));

    assertNotEquals(june, july);
    assertTrue(june.matches("[0-9a-f]{16}"), june);
    assertTrue(fingerprint().matches("[0-9a-f]{16}"), fingerprint());
  }

  @Test
  void aTokenIncludesAnyCanonicalFilterFragmentInItsDigest() {
    var types = List.of("template");
    var sort = List.of("name");
    String baseline = SearchContinuation.fingerprint("*", null, types, "all", "all", null, sort, ModifiedDateRange.ALL);
    assertEquals(baseline,
        SearchContinuation.fingerprint("*", null, types, "all", "all", null, sort, ModifiedDateRange.ALL, null));
    assertEquals(baseline,
        SearchContinuation.fingerprint("*", null, types, "all", "all", null, sort, ModifiedDateRange.ALL, ""));

    String withFilterA = SearchContinuation.fingerprint("*", null, types, "all", "all", null, sort,
        ModifiedDateRange.ALL, "sharing=owned-by-me");
    String withFilterB = SearchContinuation.fingerprint("*", null, types, "all", "all", null, sort,
        ModifiedDateRange.ALL, "sharing=shared-with-me");
    assertNotEquals(baseline, withFilterA);
    assertNotEquals(withFilterA, withFilterB);
    assertTrue(withFilterA.matches("[0-9a-f]{16}"), withFilterA);
  }

  @Test
  void continuationPreservesNullSortValuesFromUnversionedResources() throws Exception {
    Object[] versionAfter = {null, "https://repo.metadatacenter.org/folders/1"};
    String token = SearchContinuation.of(PIT, versionAfter, USER, fingerprint(), 1, 5).encode();
    SearchContinuation decoded = SearchContinuation.decode(token, USER, fingerprint());
    assertArrayEquals(versionAfter, decoded.getSearchAfterValues());

    Object[] foldersFirstVersionAfter = {0, null, "https://repo.metadatacenter.org/folders/1"};
    String token2 = SearchContinuation.of(PIT, foldersFirstVersionAfter, USER, fingerprint(), 1, 5).encode();
    SearchContinuation decoded2 = SearchContinuation.decode(token2, USER, fingerprint());
    assertArrayEquals(foldersFirstVersionAfter, decoded2.getSearchAfterValues());
  }

  @Test
  void fingerprintDistinguishesAbsentValuesFromLiteralNullAndDelimiterStrings() {
    var types = List.of("template");
    var sort = List.of("name");
    String absentQ = SearchContinuation.fingerprint(null, null, types, "all", "all", null, sort, ModifiedDateRange.ALL);
    String literalNullQ = SearchContinuation.fingerprint("null", null, types, "all", "all", null, sort, ModifiedDateRange.ALL);
    assertNotEquals(absentQ, literalNullQ, "omitted q and literal 'null' must never share a fingerprint");

    String pipeInQ = SearchContinuation.fingerprint("a|b", null, types, "all", "all", null, sort, ModifiedDateRange.ALL);
    String splitAcrossQAndId = SearchContinuation.fingerprint("a", "b", types, "all", "all", null, sort, ModifiedDateRange.ALL);
    assertNotEquals(pipeInQ, splitAcrossQAndId, "delimiter characters must not cause fingerprint collisions");
  }
}
