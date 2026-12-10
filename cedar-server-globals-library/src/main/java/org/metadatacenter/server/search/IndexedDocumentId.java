package org.metadatacenter.server.search;

/**
 * Wrap an OpenSearch document id.
 */
public class IndexedDocumentId {

  private String id;

  //for Jackson
  @SuppressWarnings("NullAway.Init")
  public IndexedDocumentId() {
  }

  public IndexedDocumentId(String id) {
    this.id = id;
  }

  public String getId() {
    return id;
  }
}
