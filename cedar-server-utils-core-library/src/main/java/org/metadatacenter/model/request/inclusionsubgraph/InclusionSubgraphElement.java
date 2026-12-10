package org.metadatacenter.model.request.inclusionsubgraph;

import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FolderServerElement;
import org.metadatacenter.util.json.JsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Map;
import org.jspecify.annotations.Nullable;

public class InclusionSubgraphElement extends InclusionSubgraphNode {

  private static final Logger log = LoggerFactory.getLogger(InclusionSubgraphElement.class);

  private @Nullable Map<String, InclusionSubgraphElement> elements;

  private @Nullable Map<String, InclusionSubgraphTemplate> templates;

  @SuppressWarnings("NullAway.Init")
  public InclusionSubgraphElement() {
    this.setType(CedarResourceType.ELEMENT);
  }

  protected InclusionSubgraphElement(CedarResourceType resourceType) {
    super(resourceType);
  }

  public static InclusionSubgraphElement fromFolderServerElement(FolderServerElement element) {
    try {
      String s = JsonMapper.STRICT_MAPPER.writeValueAsString(element);
      InclusionSubgraphElement inclusionSubgraphElement = JsonMapper.TOLERANT_MAPPER.readValue(s, InclusionSubgraphElement.class);
      return inclusionSubgraphElement;
    } catch (IOException e) {
      throw new IllegalStateException("Error while converting the element to an inclusion subgraph element", e);
    }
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
