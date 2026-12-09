package org.metadatacenter.rest.assertion.noun;

import org.jspecify.annotations.Nullable;
import com.fasterxml.jackson.databind.JsonNode;
import org.metadatacenter.rest.context.CedarParameterSource;

public class CedarParameterImpl extends CedarParameterNoun {

  private final String name;
  private final CedarParameterSource source;
  private @Nullable JsonNode jsonNode;

  public CedarParameterImpl(String name, CedarParameterSource source) {
    this.name = name;
    this.source = source;
  }

  public void setJsonNode(JsonNode jsonNode) {
    this.jsonNode = jsonNode;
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
    if (jsonNode != null && !jsonNode.isMissingNode() && !jsonNode.isNull()) {
      return getStringValue();
    } else {
      return null;
    }
  }

  @Override
  public boolean booleanValue() {
    if (jsonNode != null && !jsonNode.isMissingNode() && !jsonNode.isNull()) {
      return jsonNode.asBoolean();
    } else {
      return false;
    }
  }

  protected String getStringValue() {
    JsonNode node = jsonNode;
    if (node == null) {
      throw new IllegalStateException("The parameter " + name + " has no value");
    }
    if (trimmed) {
      return node.asText().trim();
    } else {
      return node.asText();
    }
  }

  @Override
  public boolean isNull() {
    JsonNode node = jsonNode;
    return isMissing() || node == null || node.isNull();
  }

  @Override
  public boolean isPresentAndNull() {
    return jsonNode != null && jsonNode.isNull();
  }

  @Override
  public boolean isMissing() {
    return jsonNode == null || jsonNode.isMissingNode();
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
