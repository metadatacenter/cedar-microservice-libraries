package org.metadatacenter.server;

import org.metadatacenter.id.CedarFilesystemResourceId;

import java.util.Collection;
import java.util.List;

/** Bound transaction/result size for index graph fact readers. Callers split larger work lists. */
public final class GraphReadBatch {
  public static final int MAX_SIZE = 1000;

  private GraphReadBatch() {}

  public static List<String> identifiers(Collection<? extends CedarFilesystemResourceId> ids) {
    if (ids.size() > MAX_SIZE) throw new IllegalArgumentException("Graph read batch exceeds " + MAX_SIZE);
    return ids.stream().map(CedarFilesystemResourceId::getId).distinct().toList();
  }
}
