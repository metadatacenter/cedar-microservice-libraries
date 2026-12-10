package org.metadatacenter.util;

import org.jspecify.annotations.Nullable;

public class JsonPointerValuePair {

  private String pointer;
  private @Nullable String value;

  public JsonPointerValuePair(String pointer) {
    this.pointer = pointer;
  }

  public String getPointer() {
    return pointer;
  }

  public void setPointer(String pointer) {
    this.pointer = pointer;
  }

  public @Nullable String getValue() {
    return value;
  }

  public void setValue(@Nullable String value) {
    this.value = value;
  }

  public boolean hasEmptyValue() {
    return getValue() == null || getValue().trim().isEmpty();
  }
}
