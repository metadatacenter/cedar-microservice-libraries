package org.metadatacenter.rest.assertion.noun;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.rest.context.CedarParameterSource;

public class CedarInPlaceParameter extends CedarParameterNoun {

  private final String name;
  private final CedarParameterSource source;
  private final @Nullable Object value;

  public CedarInPlaceParameter(String name, @Nullable Object value) {
    this.name = name;
    this.source = CedarParameterSource.InPlace;
    this.value = value;
  }

  @Override
  public String getName() {
    return name;
  }

  @Override
  public CedarParameterSource getSource() {
    return source;
  }

  @Override
  public @Nullable String stringValue() {
    if (value != null) {
      return getStringValue();
    } else {
      return null;
    }
  }

  @Override
  public boolean booleanValue() {
    if (value != null) {
      return "true".equals(getStringValue());
    } else {
      return false;
    }
  }

  protected String getStringValue() {
    Object present = value;
    if (present == null) {
      throw new IllegalStateException("The parameter " + name + " has no value");
    }
    if (trimmed) {
      return present.toString().trim();
    } else {
      return present.toString();
    }
  }

  @Override
  public boolean isNull() {
    return value == null;
  }

  @Override
  public boolean isPresentAndNull() {
    return value == null;
  }

  /**
   * A resource supplies an in-place parameter itself, so the parameter is always present. A null value
   * makes it present and null, as a JSON body member set to null is.
   */
  @Override
  public boolean isMissing() {
    return false;
  }

  @Override
  public boolean isEmpty() {
    if (isNull()) {
      return true;
    }
    String value = stringValue();
    return value == null || value.trim().isEmpty();
  }

}
