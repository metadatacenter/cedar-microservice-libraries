package org.metadatacenter.model.request.inclusionsubgraph;

import org.jspecify.annotations.Nullable;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.Map;

/**
 * The artifact that changed, and the elements and templates to consider.
 *
 * <p>The two subgraph commands read this body strictly, so the schema generated from this type
 * states that it accepts nothing else.
 */
@Schema(name = "InclusionSubgraphRequest",
    additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
@SuppressWarnings("NullAway.Init")
public class InclusionSubgraphRequest {

  @JsonProperty("@id")
  private String id;

  private @Nullable Map<String, InclusionSubgraphElement> elements;

  private @Nullable Map<String, InclusionSubgraphTemplate> templates;

  public String getId() {
    return id;
  }

  public void setId(String id) {
    this.id = id;
  }

  public @Nullable Map<String, InclusionSubgraphElement> getElements() {
    return elements;
  }

  public void setElements(@Nullable Map<String, InclusionSubgraphElement> elements) {
    this.elements = elements;
  }

  public @Nullable Map<String, InclusionSubgraphTemplate> getTemplates() {
    return templates;
  }

  public void setTemplates(@Nullable Map<String, InclusionSubgraphTemplate> templates) {
    this.templates = templates;
  }
}
