package org.metadatacenter.model.request;

import org.junit.jupiter.api.Test;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.util.json.JsonMapper;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class NodeListRequestJsonTest {
  @Test
  void responseMetadataUsesCamelCaseWhileQueryNamesRemainSeparate() {
    NodeListRequest request = new NodeListRequest();
    request.setResourceTypes(List.of(CedarResourceType.TEMPLATE));
    request.setIsBasedOn("https://repo.metadatacenter.org/templates/test");
    var json = JsonMapper.STRICT_MAPPER.valueToTree(request);
    assertTrue(json.has("resourceTypes"));
    assertTrue(json.has("isBasedOn"));
    assertFalse(json.has("resource_types"));
    assertFalse(json.has("is_based_on"));
    assertEquals("https://repo.metadatacenter.org/templates/test", json.path("isBasedOn").asText());
  }
}
