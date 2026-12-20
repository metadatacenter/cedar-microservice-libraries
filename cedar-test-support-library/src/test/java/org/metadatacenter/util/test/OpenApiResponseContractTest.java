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

  private static OpenApiResponseContract contract() throws IOException {
    return OpenApiResponseContract.of(new ByteArrayInputStream(SPEC.getBytes(StandardCharsets.UTF_8)));
  }

  private static JsonNode json(String body) throws IOException {
    return JsonMapper.STRICT_MAPPER.readTree(body);
  }
}
