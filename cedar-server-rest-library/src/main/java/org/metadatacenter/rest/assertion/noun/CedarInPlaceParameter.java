package org.metadatacenter.rest.assertion.noun;

import org.metadatacenter.rest.context.CedarParameterSource;

public class CedarInPlaceParameter extends CedarParameterNoun {

  private final String name;
  private final CedarParameterSource source;
  private final Object value;

  public CedarInPlaceParameter(String name, Object value) {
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
  public String stringValue() {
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
    if (trimmed) {
      return value.toString().trim();
    } else {
      return value.toString();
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
    return isNull() || stringValue().trim().isEmpty();
  }

}
