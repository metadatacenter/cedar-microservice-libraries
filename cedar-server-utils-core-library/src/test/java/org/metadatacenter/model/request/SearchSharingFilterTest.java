package org.metadatacenter.model.request;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The sharing parameter names one view; no value means every readable resource, and any other value is refused. */
class SearchSharingFilterTest {

  @Test
  void eachViewIsReadFromItsParameterValue() {
    assertEquals(SearchSharingFilter.ALL, SearchSharingFilter.fromQuery(null));
    assertEquals(SearchSharingFilter.ALL, SearchSharingFilter.fromQuery(""));
    assertEquals(SearchSharingFilter.SHARED_WITH_ME, SearchSharingFilter.fromQuery("shared-with-me"));
    assertEquals(SearchSharingFilter.SHARED_WITH_EVERYBODY, SearchSharingFilter.fromQuery("shared-with-everybody"));
    assertEquals(SearchSharingFilter.OWNED_BY_ME, SearchSharingFilter.fromQuery("owned-by-me"));
    assertEquals("owned-by-me", SearchSharingFilter.OWNED_BY_ME.value());
  }

  @Test
  void anUnknownViewIsRefused() {
    for (String value : new String[]{"owned_by_me", "OWNED-BY-ME", "mine", " "}) {
      assertThrows(IllegalArgumentException.class, () -> SearchSharingFilter.fromQuery(value), value);
    }
  }
}
