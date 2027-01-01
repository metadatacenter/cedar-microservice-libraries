package org.metadatacenter.server.search.elasticsearch.worker;

import java.util.List;

/**
 * Vocabularies recorded on the value constraints and fields a user can read.
 *
 * @param totalCount  how many vocabularies match, whatever the limit
 * @param termSources the first of them, as the constraints write them
 */
public record TermSourceList(long totalCount, List<String> termSources) {

  public TermSourceList {
    termSources = List.copyOf(termSources);
  }
}
