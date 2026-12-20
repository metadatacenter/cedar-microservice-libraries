package org.metadatacenter.util.test;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.metadatacenter.util.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The response contract reads an OpenAPI 3.0 schema as Ajv does under {@code strict: false}: it refuses a schema
 * Ajv would not compile, admits null only beside a type, honours closed objects, enums and formats, and follows
 * references through allOf, anyOf and oneOf.
 */
class OpenApiResponseContractTest {

  private static final String SPEC = """
      {"openapi": "3.0.1",
       "paths": {
         "/things/{id}": {"get": {"responses": {
           "200": {"content": {"application/json": {"schema": {"$ref": "#/components/schemas/Thing"}}}}}}},
         "/broken": {"get": {"responses": {
           "200": {"content": {"application/json": {"schema": {"$ref": "#/components/schemas/Broken"}}}}}}}},
       "components": {"schemas": {
         "Thing": {"type": "object", "additionalProperties": false, "required": ["@id", "kind"],
           "properties": {
             "@id": {"type": "string", "format": "uri"},
             "kind": {"type": "string", "enum": ["a", "b"]},
             "when": {"type": "string", "format": "date-time", "nullable": true},
             "count": {"type": "integer", "minimum": 0},
             "parent": {"anyOf": [{"$ref": "#/components/schemas/Summary"},
               {"type": "object", "nullable": true, "enum": [null]}]},
             "tags": {"type": "array", "items": {"type": "string"}}}},
         "Summary": {"type": "object", "required": ["@id"], "properties": {"@id": {"type": "string"}}},
         "Broken": {"type": "object", "properties": {
           "parent": {"allOf": [{"$ref": "#/components/schemas/Summary"}], "nullable": true}}}}}}
      """;

  @Test
  void aBodyThatMatchesItsSchemaSatisfiesTheContract() throws IOException {
    OpenApiResponseContract contract = contract();
    assertNull(contract.problem("GET", "/things/{id}", 200, "application/json", json("""
        {"@id": "https://repo.example/things/1", "kind": "a", "when": "2026-12-19T10:00:00-08:00", "count": 3,
         "parent": {"@id": "p"}, "tags": ["x"]}""")));
    assertNull(contract.problem("GET", "/things/{id}", 200, "application/json", json("""
        {"@id": "https://repo.example/things/1", "kind": "b", "when": null, "parent": null}""")));
    contract.assertSatisfied("get", "/things/{id}", 200, json("{\"@id\": \"urn:x\", \"kind\": \"a\"}"));
  }

  @Test
  void eachViolationIsReported() throws IOException {
    OpenApiResponseContract contract = contract();
    for (String body : List.of(
        "{\"kind\": \"a\"}",
        "{\"@id\": \"not a uri\", \"kind\": \"a\"}",
        "{\"@id\": \"urn:x\", \"kind\": \"c\"}",
        "{\"@id\": \"urn:x\", \"kind\": \"a\", \"extra\": true}",
        "{\"@id\": \"urn:x\", \"kind\": \"a\", \"when\": \"yesterday\"}",
        "{\"@id\": \"urn:x\", \"kind\": \"a\", \"count\": -1}",
        "{\"@id\": \"urn:x\", \"kind\": \"a\", \"count\": 1.5}",
        "{\"@id\": \"urn:x\", \"kind\": \"a\", \"parent\": {}}",
        "{\"@id\": \"urn:x\", \"kind\": \"a\", \"tags\": [1]}")) {
      assertNotNull(contract.problem("GET", "/things/{id}", 200, "application/json", json(body)), body);
    }
    assertThrows(AssertionError.class,
        () -> contract.assertSatisfied("GET", "/things/{id}", 200, json("{\"kind\": \"a\"}")));
    assertNotNull(contract.problem("GET", "/missing", 200, "application/json", json("{}")));
    assertNotNull(contract.problem("GET", "/things/{id}", 404, "application/json", json("{}")));
  }

  /** Ajv refuses to compile nullable without a type, so the contract reports the document rather than the body. */
  @Test
  void aNullableWithoutATypeIsAnUncompilableSchema() throws IOException {
    OpenApiResponseContract contract = contract();
    String problem = contract.problem("GET", "/broken", 200, "application/json", json("{}"));
    assertNotNull(problem);
    assertTrue(problem.contains("\"nullable\" cannot be used without \"type\""), problem);
    List<String> uncompilable = contract.uncompilableResponseSchemas();
    assertEquals(1, uncompilable.size(), uncompilable.toString());
    assertTrue(uncompilable.get(0).contains("/components/schemas/Broken/properties/parent"), uncompilable.get(0));
    assertThrows(AssertionError.class, contract::assertEveryResponseSchemaCompiles);
  }

  @Test
  void reusableResponsesEnforceThePredecessorIriThroughAllOf() throws IOException {
    var contract = read("""
        {"openapi":"3.0.3","paths":{"/details":{"parameters":[],"get":{"responses":{
          "200":{"$ref":"#/components/responses/Details"},
          "404":{"$ref":"#/components/responses/Missing"}}}}},
        "components":{"responses":{"Details":{"content":{"application/json":{
          "schema":{"$ref":"#/components/schemas/Details"}}}}},
        "schemas":{"Details":{"allOf":[{"$ref":"#/components/schemas/Version"},
          {"type":"object","properties":{"isOpen":{"type":"boolean"}}}]},
          "Version":{"type":"object","properties":{
            "pav:previousVersion":{"type":"string","format":"uri","nullable":true}}}}}}
        """);
    contract.assertEveryResponseSchemaCompiles();
    contract.assertSatisfied("GET", "/details", 200, json("""
        {"pav:previousVersion":"https://repo.example/value-constraints/previous","isOpen":false}"""));
    contract.assertComponentSatisfied("Details", json("{\"pav:previousVersion\":null}"));
    String boxed = contract.componentProblem("Details", json("""
        {"pav:previousVersion":{"id":"urn:previous"},"isOpen":"false"}"""));
    assertNotNull(boxed);
    assertTrue(boxed.contains("/pav:previousVersion must be string or null"), boxed);
    assertTrue(boxed.contains("/isOpen must be boolean"), boxed);
    assertNotNull(contract.problem("get", "/details", 404, "application/json", json("{}")));
    assertNotNull(contract.componentProblem("Missing", json("{}")));
  }

  @Test
  void exactlyOneRuleAndNoExcludedAlternativesMayMatch() throws IOException {
    var contract = schemas("""
        "Rule":{"type":"object","oneOf":[{"required":["reference"]},{"required":["literal"]}],
          "not":{"required":["disabled"]}}
        """);
    contract.assertComponentSatisfied("Rule", json("{\"literal\":false}"));
    contract.assertComponentSatisfied("Rule", json("{\"reference\":\"urn:test\"}"));
    for (String invalid : List.of("{}", "{\"reference\":\"urn:test\",\"literal\":true}",
        "{\"literal\":true,\"disabled\":true}", "[]", "null", "true")) {
      assertNotNull(contract.componentProblem("Rule", json(invalid)), invalid);
    }
  }

  @Test
  void labelMapsRespectUnicodeLengthsPatternsAndEscapedPropertyPaths() throws IOException {
    var contract = schemas("""
        "Labels":{"type":"object","additionalProperties":{
          "type":"string","minLength":1,"maxLength":2,"pattern":"^[^0-9]+$"}}
        """);
    contract.assertComponentSatisfied("Labels", json("{\"en\":\"ab\",\"fr\":\"😀é\"}"));
    for (String value : List.of("\"\"", "\"abc\"", "\"a2\"", "[]")) {
      String problem = contract.componentProblem("Labels", json("{\"x/y~z\":" + value + "}"));
      assertNotNull(problem);
      assertTrue(problem.contains("/x~1y~0z"), problem);
    }
  }

  @Test
  void numberAndArrayLimitsAreInclusiveAndNumericEnumsCompareByValue() throws IOException {
    var contract = schemas("""
        "Scores":{"type":"array","minItems":1,"maxItems":2,
          "items":{"type":"number","minimum":0,"maximum":1}},
        "Counts":{"type":"integer","enum":[1,2]}
        """);
    contract.assertComponentSatisfied("Scores", json("[0,1]"));
    contract.assertComponentSatisfied("Scores", json("[0.5]"));
    for (String invalid : List.of("[]", "[0,0,0]", "[-1]", "[1.01]", "[false]")) {
      assertNotNull(contract.componentProblem("Scores", json(invalid)), invalid);
    }
    contract.assertComponentSatisfied("Counts", json("1.0"));
    for (String invalid : List.of("1.1", "3", "\"1\"")) {
      assertNotNull(contract.componentProblem("Counts", json(invalid)), invalid);
    }
  }

  @Test
  void invalidFormatsAndReferencesFailAtTheCorrectBoundary() throws IOException {
    var contract = schemas("""
        "Record":{"properties":{"day":{"type":"string","format":"date"},
          "id":{"type":"string","format":"uuid"}}},
        "Missing":{"$ref":"#/components/schemas/Absent"},
        "External":{"$ref":"https://example.org/remote.json#/Record"}
        """);
    contract.assertComponentSatisfied("Record", json("""
        {"day":"2026-12-20","id":"10000000-0000-4000-8000-000000000001"}"""));
    String problem = contract.componentProblem("Record", json("{\"day\":\"today\",\"id\":\"x\"}"));
    assertNotNull(problem);
    assertTrue(problem.contains("/day") && problem.contains("/id"), problem);
    for (String missing : List.of("Missing", "External")) {
      String unresolved = contract.componentProblem(missing, json("{}"));
      assertNotNull(unresolved);
      assertTrue(unresolved.contains("does not resolve"), unresolved);
    }
  }

  private static OpenApiResponseContract schemas(String definitions) throws IOException {
    return read("{\"openapi\":\"3.0.3\",\"components\":{\"schemas\":{" + definitions + "}}}");
  }

  private static OpenApiResponseContract read(String spec) throws IOException {
    return OpenApiResponseContract.of(new ByteArrayInputStream(spec.getBytes(StandardCharsets.UTF_8)));
  }

  private static OpenApiResponseContract contract() throws IOException {
    return read(SPEC);
  }

  private static JsonNode json(String body) throws IOException {
    return JsonMapper.STRICT_MAPPER.readTree(body);
  }
}
