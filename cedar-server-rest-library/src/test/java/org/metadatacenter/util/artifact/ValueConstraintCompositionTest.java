package org.metadatacenter.util.artifact;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.util.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A composite rule is an intersection, a reference to another value constraint or an exclusion, at any depth of a
 * definition's rules. With composition disabled such a definition is refused with 403 and the reason
 * {@code compositionDisabled}; a flat one, and every definition while composition is enabled, is not.
 */
class ValueConstraintCompositionTest {

  private static final String CLASS = "{\"type\":\"class\",\"sourceAcronym\":\"CL\","
      + "\"termIri\":\"http://purl.obolibrary.org/obo/CL_0000066\"}";
  private static final String REFERENCE = "{\"type\":\"reference\","
      + "\"id\":\"https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000001\","
      + "\"version\":\"1.0.0\"}";

  @Test
  void flatDefinitionsStateNoCompositeRule() throws Exception {
    assertNull(ValueConstraintComposition.compositeRule(definition(
        "{\"datatype\":\"xsd:string\",\"minLength\":6,\"regex\":\"^SP-\"}")));
    assertNull(ValueConstraintComposition.compositeRule(definition(
        "{\"datatype\":\"iri\",\"values\":[" + CLASS + "],\"exclude\":[]}")));
    assertNull(ValueConstraintComposition.compositeRule(JsonMapper.STRICT_MAPPER.readTree("{\"schema:name\":\"x\"}")));
    assertNull(ValueConstraintComposition.compositeRule(null));
    // A reference-shaped object outside the rules is metadata, not a rule.
    assertNull(ValueConstraintComposition.compositeRule(JsonMapper.STRICT_MAPPER.readTree(
        "{\"_annotations\":" + REFERENCE + ",\"_valueConstraints\":{\"datatype\":\"xsd:string\"}}")));
  }

  @Test
  void everyCompositeRuleIsFoundWithItsPath() throws Exception {
    assertEquals("/_valueConstraints/values/1", ValueConstraintComposition.compositeRule(definition(
        "{\"datatype\":\"iri\",\"values\":[" + CLASS + "," + REFERENCE + "]}")));
    assertEquals("/_valueConstraints/values/0", ValueConstraintComposition.compositeRule(definition(
        "{\"datatype\":\"iri\",\"values\":[{\"type\":\"intersection\",\"of\":[" + CLASS + "," + CLASS + "]}]}")));
    assertEquals("/_valueConstraints/exclude", ValueConstraintComposition.compositeRule(definition(
        "{\"datatype\":\"iri\",\"values\":[" + CLASS + "],\"exclude\":[" + CLASS + "]}")));
  }

  @Test
  void aCompositeDefinitionIsRefusedOnlyWhileCompositionIsDisabled() throws Exception {
    JsonNode composite = definition("{\"datatype\":\"iri\",\"values\":[" + REFERENCE + "]}");
    assertNull(ValueConstraintComposition.refusal(true, composite, CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED));
    assertNull(ValueConstraintComposition.refusal(false, definition("{\"datatype\":\"iri\",\"values\":[" + CLASS
        + "]}"), CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED));

    Response refused = ValueConstraintComposition.refusal(false, composite,
        CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED);
    assertNotNull(refused);
    assertEquals(403, refused.getStatus());
    CedarError body = assertInstanceOf(CedarError.class, refused.getEntity());
    assertEquals("compositionDisabled", body.errorReasonKey);
    assertEquals("valueConstraintNotUpdated", body.errorKey);
    assertEquals("/_valueConstraints/values/0", body.parameters.get("path"));
    assertTrue(body.message != null && body.message.contains("nothing was written"), body.message);
  }

  private static JsonNode definition(String rules) throws Exception {
    return JsonMapper.STRICT_MAPPER.readTree("{\"@type\":\"https://schema.metadatacenter.org/core/ValueConstraint\","
        + "\"_valueConstraints\":" + rules + "}");
  }
}
