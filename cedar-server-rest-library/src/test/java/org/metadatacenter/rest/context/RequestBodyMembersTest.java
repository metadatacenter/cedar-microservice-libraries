package org.metadatacenter.rest.context;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.metadatacenter.rest.assertion.noun.CedarParameter;
import org.metadatacenter.util.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How a member of a request body reads: present with a value, present and null, or absent. A request
 * without a body reads as an empty object, so every member of it is absent.
 */
class RequestBodyMembersTest {

  @Test
  void aMemberTheBodyCarriesReadsAsItsValue() throws Exception {
    CedarParameter name = new HttpRequestJsonBody(body("{\"schema:name\": \"Editors\"}")).get("schema:name");

    assertEquals("schema:name", name.getName());
    assertEquals(CedarParameterSource.JsonBody, name.getSource());
    assertFalse(name.isMissing());
    assertEquals("Editors", name.stringValue());
  }

  @Test
  void aMemberSetToNullIsPresentAndNull() throws Exception {
    CedarParameter description = new HttpRequestJsonBody(body("{\"schema:description\": null}"))
        .get("schema:description");

    assertFalse(description.isMissing());
    assertTrue(description.isPresentAndNull());
  }

  @Test
  void aMemberTheBodyDoesNotCarryIsMissing() throws Exception {
    assertTrue(new HttpRequestJsonBody(body("{\"schema:name\": \"Editors\"}")).get("schema:description").isMissing());
    assertTrue(new HttpRequestJsonBody(null).get("schema:name").isMissing());
  }

  @Test
  void aBodyIsWrittenBackAsTheJsonItWas() throws Exception {
    JsonNode body = body("{\"schema:name\": \"Editors\", \"members\": [1, 2]}");

    assertEquals(body, JsonMapper.STRICT_MAPPER.readTree(new HttpRequestJsonBody(body).asJsonString()));
    assertSame(body, new HttpRequestJsonBody(body).asJson());
  }

  @Test
  void aBodyThatPassesItsContractIsReturnedForFurtherReading() throws Exception {
    HttpRequestJsonBody accepted = new HttpRequestJsonBody(body("{\"schema:name\": \"Editors\"}"));
    HttpRequestJsonBody array = new HttpRequestJsonBody(body("[1]"));

    assertSame(accepted, accepted.mustHaveOnly("schema:name"));
    assertSame(array, array.mustHaveOnly("schema:name"));
  }

  @Test
  void aMissingBodyReadsAsAnEmptyObject() throws Exception {
    HttpRequestEmptyBody empty = new HttpRequestEmptyBody();
    CedarParameter name = empty.get("schema:name");

    assertEquals(CedarParameterSource.EmptyBody, name.getSource());
    assertEquals("schema:name", name.getName());
    assertTrue(name.isMissing());
    assertEquals(JsonMapper.STRICT_MAPPER.createObjectNode(), empty.asJson());
    assertEquals("{}", empty.asJsonString());
    assertSame(empty, empty.mustHaveOnly("schema:name"));
  }

  private static JsonNode body(String json) throws Exception {
    return JsonMapper.STRICT_MAPPER.readTree(json);
  }
}
