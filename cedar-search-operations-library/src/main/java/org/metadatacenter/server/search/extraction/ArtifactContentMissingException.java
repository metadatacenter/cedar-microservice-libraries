package org.metadatacenter.server.search.extraction;

import org.metadatacenter.exception.CedarProcessingException;

/**
 * A rebuild of the search index reached a graph artifact whose document the artifact server does not
 * hold. A live write indexes such an artifact without its content, because a deletion in flight
 * passes through that state. A rebuild leaves it out instead, so the graph alone cannot carry an
 * artifact nothing can read into a new index.
 */
public class ArtifactContentMissingException extends CedarProcessingException {

  private final String artifactId;

  public ArtifactContentMissingException(String artifactId) {
    super("The artifact server holds no document for " + artifactId);
    this.artifactId = artifactId;
  }

  public String getArtifactId() {
    return artifactId;
  }
}
