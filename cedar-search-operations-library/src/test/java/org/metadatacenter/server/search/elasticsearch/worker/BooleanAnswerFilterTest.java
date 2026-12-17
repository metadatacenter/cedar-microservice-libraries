package org.metadatacenter.server.search.elasticsearch.worker;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class BooleanAnswerFilterTest {
  private static final String TEMPLATE = "https://example.org/templates/specimens";

  @Test
  void everySelectorMustBePresent() {
    assertThrows(IllegalArgumentException.class, () -> new BooleanAnswerFilter(null, "/Frozen", "false"));
    assertThrows(IllegalArgumentException.class, () -> new BooleanAnswerFilter(TEMPLATE, null, "false"));
    assertThrows(IllegalArgumentException.class, () -> new BooleanAnswerFilter(TEMPLATE, "/Frozen", null));
  }

  @ParameterizedTest
  @ValueSource(strings = {"http", "https"})
  void acceptsResolvedTemplateAndEscapedPointer(String scheme) {
    var template = scheme + "://example.org/templates/specimens";
    assertEquals(template, new BooleanAnswerFilter(template, "/Group~1A/Frozen~0", "answered").template());
  }

  @ParameterizedTest
  @ValueSource(strings = {"https:/templates/specimens", "ftp://example.org/templates/specimens",
      "https://reader@example.org/templates/specimens", TEMPLATE + "#old", TEMPLATE + "?version=1"})
  void rejectsUnresolvedTemplateIdentifiers(String template) {
    assertThrows(IllegalArgumentException.class, () -> new BooleanAnswerFilter(template, "/Frozen", "true"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"Frozen", "/Frozen~", "/Frozen~2", "/Group//Frozen", "/Group/", "/Group/ ", "/Fro\nzen"})
  void rejectsAmbiguousOrInvalidPointers(String path) {
    assertThrows(IllegalArgumentException.class, () -> new BooleanAnswerFilter(TEMPLATE, path, "true"));
  }
}
