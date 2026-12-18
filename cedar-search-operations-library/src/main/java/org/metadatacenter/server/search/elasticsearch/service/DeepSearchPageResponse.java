package org.metadatacenter.server.search.elasticsearch.service;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.model.response.FolderServerNodeListResponse;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A page of a caller-driven deep search, and the position the next one resumes from.
 *
 * @param response        the page, assembled as any other listing
 * @param pointInTimeId   the snapshot the walk continues in, or null when this page was the last
 * @param sortValues the sort position the next page resumes at, or null when there is no next page
 */
public record DeepSearchPageResponse(FolderServerNodeListResponse response, @Nullable String pointInTimeId,
                                     @Nullable List<Object> sortValues) {

  public DeepSearchPageResponse {
    // Missing sort keys can be null, which List.copyOf rejects.
    if (sortValues != null) {
      sortValues = Collections.unmodifiableList(new ArrayList<>(sortValues));
    }
  }

  public Object @Nullable [] nextSearchAfter() {
    return sortValues == null ? null : sortValues.toArray();
  }

  public boolean hasMore() {
    return pointInTimeId != null && sortValues != null;
  }
}
