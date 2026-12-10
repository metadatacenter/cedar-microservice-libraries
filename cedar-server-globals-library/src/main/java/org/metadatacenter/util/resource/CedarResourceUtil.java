package org.metadatacenter.util.resource;

import org.jspecify.annotations.Nullable;

public class CedarResourceUtil {

  private CedarResourceUtil() {
  }

  public static @Nullable String extractUUID(@Nullable String id) {
    if (id != null) {
      int pos = id.lastIndexOf('/');
      if (pos > -1) {
        return id.substring(pos + 1);
      }
    }
    return null;
  }
}
