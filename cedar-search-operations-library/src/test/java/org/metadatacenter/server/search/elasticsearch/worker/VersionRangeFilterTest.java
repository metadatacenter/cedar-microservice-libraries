package org.metadatacenter.server.search.elasticsearch.worker;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.metadatacenter.http.CedarResponseStatus;
import org.metadatacenter.rest.exception.CedarAssertionException;
import org.opensearch.index.query.BoolQueryBuilder;
import org.opensearch.index.query.QueryBuilders;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VersionRangeFilterTest {

  @ParameterizedTest
  @CsvSource({
      "0, 0000000000.0000000000.0000000000, 0000000000.2147483647.2147483647",
      "1, 0000000001.0000000000.0000000000, 0000000001.2147483647.2147483647",
      "1.2, 0000000001.0000000002.0000000000, 0000000001.0000000002.2147483647",
      "1.2.3, 0000000001.0000000002.0000000003, 0000000001.0000000002.0000000003",
      "1.10.0, 0000000001.0000000010.0000000000, 0000000001.0000000010.0000000000",
      "2147483647.2147483647.2147483647, 2147483647.2147483647.2147483647, 2147483647.2147483647.2147483647"
  })
  void normalizesLowerAndUpperBoundsUnderOptionA(String raw, String expectedMin, String expectedMax) throws Exception {
    assertEquals(expectedMin, VersionRangeFilter.normalizeLowerBound(raw));
    assertEquals(expectedMax, VersionRangeFilter.normalizeUpperBound(raw));

    VersionRangeFilter range = VersionRangeFilter.parse(raw, raw);
    assertFalse(range.isUnbounded());
    assertEquals(expectedMin, range.minKey());
    assertEquals(expectedMax, range.maxKey());
  }

  @Test
  void acceptsEmptyOneSidedAndOverlappingPartialBounds() throws Exception {
    assertEquals(VersionRangeFilter.ALL, VersionRangeFilter.parse(Optional.empty(), Optional.empty()));
    assertTrue(VersionRangeFilter.ALL.isUnbounded());
    assertEquals("", VersionRangeFilter.ALL.fingerprintValue());

    VersionRangeFilter minOnly = VersionRangeFilter.parse("1.2", null);
    assertEquals("0000000001.0000000002.0000000000", minOnly.minKey());
    assertNull(minOnly.maxKey());

    VersionRangeFilter maxOnly = VersionRangeFilter.parse(null, "0");
    assertNull(maxOnly.minKey());
    assertEquals("0000000000.2147483647.2147483647", maxOnly.maxKey());

    // min_version=1.2.3 & max_version=1.2 -> [1.2.3 .. 1.2.MAX] is valid.
    VersionRangeFilter partialUpper = VersionRangeFilter.parse("1.2.3", "1.2");
    assertEquals("0000000001.0000000002.0000000003", partialUpper.minKey());
    assertEquals("0000000001.0000000002.2147483647", partialUpper.maxKey());

    // min_version=1.2 & max_version=1.2.3 -> [1.2.0 .. 1.2.3] is valid.
    VersionRangeFilter partialLower = VersionRangeFilter.parse("1.2", "1.2.3");
    assertEquals("0000000001.0000000002.0000000000", partialLower.minKey());
    assertEquals("0000000001.0000000002.0000000003", partialLower.maxKey());
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "", " ", "00", "01", "1.02", "1.2.03", "-1", "1.-2", "1.2.3.4", "1.", ".1", "1..2",
      "v1.0.0", "1.0.0-alpha", " 1.0", "1.0 ", "2147483648", "1.2147483648.0", "99999999999"
  })
  void rejectsMalformedBoundsWithBadRequest(String raw) {
    CedarAssertionException minErr = assertThrows(CedarAssertionException.class,
        () -> VersionRangeFilter.parse(raw, null));
    assertEquals(CedarResponseStatus.BAD_REQUEST, minErr.getErrorPack().getStatus());
    assertEquals(raw, minErr.getErrorPack().getParameters().get("min_version"));

    CedarAssertionException maxErr = assertThrows(CedarAssertionException.class,
        () -> VersionRangeFilter.parse(null, raw));
    assertEquals(CedarResponseStatus.BAD_REQUEST, maxErr.getErrorPack().getStatus());
    assertEquals(raw, maxErr.getErrorPack().getParameters().get("max_version"));
  }

  @ParameterizedTest
  @CsvSource({
      "2, 1",
      "1.3, 1.2.9",
      "1.2.4, 1.2.3",
      "1, 0"
  })
  void rejectsInvertedRangeWithBadRequest(String minVersion, String maxVersion) {
    CedarAssertionException err = assertThrows(CedarAssertionException.class,
        () -> VersionRangeFilter.parse(minVersion, maxVersion));
    assertEquals(CedarResponseStatus.BAD_REQUEST, err.getErrorPack().getStatus());
    assertEquals(minVersion, err.getErrorPack().getParameters().get("min_version"));
    assertEquals(maxVersion, err.getErrorPack().getParameters().get("max_version"));
  }

  @Test
  void compactConstructorRejectsInvertedKeys() {
    assertThrows(IllegalArgumentException.class, () -> new VersionRangeFilter(
        "0000000002.0000000000.0000000000", "0000000001.0000000000.0000000000"));
  }

  @Test
  void applyAddsRangeQueryOnVersionKeyWhenBounded() throws Exception {
    BoolQueryBuilder unbounded = QueryBuilders.boolQuery();
    VersionRangeFilter.ALL.apply(unbounded);
    assertTrue(unbounded.filter().isEmpty());

    BoolQueryBuilder bounded = QueryBuilders.boolQuery();
    VersionRangeFilter.parse("1", "1").apply(bounded);
    var range = new com.fasterxml.jackson.databind.ObjectMapper().readTree(bounded.toString())
        .at("/bool/filter/0/range/versionKey");
    assertEquals("0000000001.0000000000.0000000000", range.get("from").asText());
    assertEquals("0000000001.2147483647.2147483647", range.get("to").asText());
    assertTrue(range.get("include_lower").asBoolean());
    assertTrue(range.get("include_upper").asBoolean());
  }
}
