package org.metadatacenter.server.search.elasticsearch.worker;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * One page of a deep search, with what the next page needs to resume.
 *
 * @param result        the rows of this page, and the total when the walk has just started
 * @param pointInTimeId the snapshot the rest of the walk continues in, or null once this page was the
 *                      last one and the snapshot has been released
 * @param sortValues the sort position the next page resumes at, or null when there is no next page
 */
public record DeepSearchPage(SearchResponseResult result, @Nullable String pointInTimeId,
                             @Nullable List<Object> sortValues) {

  public DeepSearchPage {
    // Missing sort keys can be null, which List.copyOf rejects.
    if (sortValues != null) {
      sortValues = Collections.unmodifiableList(new ArrayList<>(sortValues));
    }
  }

  public Object @Nullable [] nextSearchAfter() {
    return sortValues == null ? null : sortValues.toArray();
  }
}
