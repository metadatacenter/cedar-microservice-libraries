package org.metadatacenter.server.neo4j;

import org.jspecify.annotations.Nullable;

public interface PathUtil {
  String getSeparator();

  String getRootPath();

  String getChildPath(String parent, String name);

  String normalizePath(String path);

  /** The first character of a folder name that no folder name may hold, or null when the name is allowed. */
  @Nullable String refusedCharacter(String name);

  String extractName(String path);

  int getPathDepth(String path);
}
