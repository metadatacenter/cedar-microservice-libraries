package org.metadatacenter.server.search.elasticsearch.worker;

import org.jspecify.annotations.Nullable;

/** How multiple {@code category_id} values are combined: {@code any} (OR, default) or {@code all} (AND). */
public enum CategoryMatch {
  ANY("any"),
  ALL("all");

  private final String value;

  CategoryMatch(String value) {
    this.value = value;
  }

  public String value() {
    return value;
  }

  public static CategoryMatch fromValue(@Nullable String value) {
    if (value != null) {
      for (CategoryMatch match : values()) {
        if (match.value.equals(value)) {
          return match;
        }
      }
    }
    throw new IllegalArgumentException("Unknown category_match value: '" + value
        + "'. Allowed values are: any, all.");
  }
}
