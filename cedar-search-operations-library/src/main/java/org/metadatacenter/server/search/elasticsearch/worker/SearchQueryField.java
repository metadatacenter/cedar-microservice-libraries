package org.metadatacenter.server.search.elasticsearch.worker;

import org.jspecify.annotations.Nullable;

/**
 * The artifact metadata fields that plain (unprefixed) text terms in {@code q} can be scoped to via {@code q_fields}.
 * Does not restrict {@code [pv]} answer queries or {@code field:value} instance-field queries.
 */
public enum SearchQueryField {
  NAME("name"),
  DESCRIPTION("description"),
  IDENTIFIER("identifier");

  private final String value;

  SearchQueryField(String value) {
    this.value = value;
  }

  public String value() {
    return value;
  }

  public static SearchQueryField fromValue(@Nullable String value) {
    if (value != null) {
      for (SearchQueryField field : values()) {
        if (field.value.equals(value)) {
          return field;
        }
      }
    }
    throw new IllegalArgumentException("Unknown q_fields value: '" + value
        + "'. Allowed values are: name, description, identifier.");
  }
}
