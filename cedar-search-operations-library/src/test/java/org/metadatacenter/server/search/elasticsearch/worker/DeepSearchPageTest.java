package org.metadatacenter.server.search.elasticsearch.worker;

import org.junit.jupiter.api.Test;
import org.metadatacenter.model.response.FolderServerNodeListResponse;
import org.metadatacenter.server.search.elasticsearch.service.DeepSearchPageResponse;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class DeepSearchPageTest {
  @Test
  void cursorIsIsolatedOnBothSidesOfEachPage() {
    var cursor = java.util.Arrays.<Object>asList(42L, null, "stable");
    var page = new DeepSearchPage(mock(SearchResponseResult.class), "pit", cursor);
    var response = new DeepSearchPageResponse(mock(FolderServerNodeListResponse.class), "pit", cursor);
    cursor.set(0, 0L);
    assertThrows(UnsupportedOperationException.class, () -> page.sortValues().clear());
    assertThrows(UnsupportedOperationException.class, () -> response.sortValues().clear());
    page.nextSearchAfter()[2] = "other";
    response.nextSearchAfter()[2] = "other";
    assertArrayEquals(new Object[]{42L, null, "stable"}, page.nextSearchAfter());
    assertArrayEquals(page.nextSearchAfter(), response.nextSearchAfter());
    assertTrue(response.hasMore());
    var last = new DeepSearchPageResponse(response.response(), null, null);
    assertFalse(last.hasMore());
    assertNull(last.nextSearchAfter());
  }
}
