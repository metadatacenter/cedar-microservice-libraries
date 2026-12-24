package org.metadatacenter.server;

/**
 * Summary of an idempotent default-category seeding pass.
 *
 * @param created  number of categories newly created in the graph
 * @param existing number of catalog categories already present and left unchanged
 */
public record DefaultCategorySeedReport(int created, int existing) {

  public int total() {
    return created + existing;
  }
}
