package org.metadatacenter.model.request.inclusionsubgraph;

import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.util.json.JsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import org.jspecify.annotations.Nullable;

public class InclusionSubgraphTemplate extends InclusionSubgraphNode {

  private static final Logger log = LoggerFactory.getLogger(InclusionSubgraphTemplate.class);

  public InclusionSubgraphTemplate() {
    this.setType(CedarResourceType.TEMPLATE);
  }

  protected InclusionSubgraphTemplate(CedarResourceType resourceType) {
    super(resourceType);
  }

  public static InclusionSubgraphTemplate fromFolderServerTemplate(FolderServerTemplate template) {
    try {
      String s = JsonMapper.STRICT_MAPPER.writeValueAsString(template);
      InclusionSubgraphTemplate inclusionSubgraphTemplate = JsonMapper.TOLERANT_MAPPER.readValue(s, InclusionSubgraphTemplate.class);
      return inclusionSubgraphTemplate;
    } catch (IOException e) {
      throw new IllegalStateException("Error while converting the template to an inclusion subgraph template", e);
    }
  }

}
