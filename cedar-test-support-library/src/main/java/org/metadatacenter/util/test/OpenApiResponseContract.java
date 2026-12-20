package org.metadatacenter.util.test;

import com.fasterxml.jackson.databind.JsonNode;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Assertions;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Validates a real response body against the schema a service's committed OpenAPI 3.0 document gives it.
 *
 * <p>{@link OpenApiSuccessContract} asserts that each success response is described. This class asserts that the
 * description is true of what the service actually answers. It reads the schema the way the whole-stack response
 * checks read it, with Ajv and ajv-formats under {@code strict: false}: keywords outside JSON Schema are ignored,
 * {@code additionalProperties} is honoured, nothing is coerced, and the {@code uri}, {@code date-time},
 * {@code date} and {@code uuid} formats are asserted.</p>
 *
 * <p>A schema is judged before any body is. Ajv refuses to compile a schema in which {@code nullable: true} has no
 * sibling {@code type}, and a schema it can not compile validates nothing, so every such declaration reachable
 * from the response, and every {@code $ref} that does not resolve, is reported as a problem of the document.</p>
 *
 * <p>{@code nullable} admits null only beside a {@code type}. An {@code enum} still has to list null to admit it,
 * as it does under Ajv.</p>
 */
public final class OpenApiResponseContract {

  private static final Set<String> HTTP_METHODS =
      Set.of("get", "put", "post", "delete", "patch", "options", "head", "trace");
  private static final int MAX_PROBLEMS = 20;

  // ajv-formats' full date-time: a date, a time and a mandatory time zone, with or without a colon in the offset.
  private static final Pattern DATE_TIME = Pattern.compile(
      "^\\d{4}-\\d{2}-\\d{2}[tT\\s]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?(?:[zZ]|[+-]\\d{2}(?::?\\d{2})?)$");
  private static final Pattern DATE = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
  private static final Pattern UUID = Pattern.compile(
      "^(?:urn:uuid:)?[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}$");

  private final JsonNode spec;

  private OpenApiResponseContract(JsonNode spec) {
    this.spec = spec;
  }

  /** The contract of a document read from a stream, such as a generated {@code swagger.json}. */
  public static OpenApiResponseContract of(@Nullable InputStream input) throws IOException {
    Assertions.assertNotNull(input, "generated OpenAPI document");
    JsonNode spec = JsonMapper.STRICT_MAPPER.readTree(input);
    Assertions.assertTrue(spec.path("openapi").asText("").startsWith("3.0."),
        "the response contract reads OpenAPI 3.0 documents");
    return new OpenApiResponseContract(spec);
  }

  /** The contract of the service's generated document, read from {@code /assets/swagger-api/swagger.json}. */
  public static OpenApiResponseContract ofService(Class<?> anchor) throws IOException {
    try (InputStream input = anchor.getResourceAsStream("/assets/swagger-api/swagger.json")) {
      return of(input);
    }
  }

  /** The document this contract reads. */
  public JsonNode document() {
    return spec;
  }

  /**
   * Asserts that a JSON body satisfies the schema documented for the operation and status.
   *
   * @param method an HTTP method, in any case
   * @param path   the path template as the document spells it, such as {@code /templates/{id}/details}
   */
  public void assertSatisfied(String method, String path, int status, JsonNode body) {
    String problem = problem(method, path, status, "application/json", body);
    Assertions.assertNull(problem, () -> method.toUpperCase(Locale.ROOT) + " " + path + " " + status + ": "
        + problem + "\nbody: " + abbreviate(body.toString()));
  }

  /** Asserts that a body satisfies a component schema, such as {@code CedarError}. */
  public void assertComponentSatisfied(String component, JsonNode body) {
    String problem = componentProblem(component, body);
    Assertions.assertNull(problem, () -> component + ": " + problem + "\nbody: " + abbreviate(body.toString()));
  }

  /** Null when the body satisfies the documented schema; otherwise a bounded description of each problem. */
  public @Nullable String problem(String method, String path, int status, String mediaType, JsonNode body) {
    JsonNode operation = spec.path("paths").path(path).path(method.toLowerCase(Locale.ROOT));
    if (operation.isMissingNode()) {
      return "the document has no operation " + method.toUpperCase(Locale.ROOT) + " " + path;
    }
    JsonNode response = operation.path("responses").path(Integer.toString(status));
    if (response.has("$ref")) {
      response = resolve(response.path("$ref").asText());
      if (response == null) {
        return "the response reference does not resolve";
      }
    }
    JsonNode schema = response.path("content").path(mediaType).path("schema");
    if (schema.isMissingNode()) {
      return "no " + mediaType + " schema is documented for " + status;
    }
    return judge(schema, "#/paths/" + escape(path) + "/" + method.toLowerCase(Locale.ROOT) + "/responses/" + status,
        body);
  }

  /** Null when the body satisfies the named component schema; otherwise a bounded description of each problem. */
  public @Nullable String componentProblem(String component, JsonNode body) {
    JsonNode schema = spec.path("components").path("schemas").path(component);
    if (schema.isMissingNode()) {
      return "the document defines no schema " + component;
    }
    return judge(schema, "#/components/schemas/" + escape(component), body);
  }

  /**
   * Every schema reachable from a documented response that Ajv would refuse to compile, as a list of locations
   * and reasons. An empty list means every response schema in the document compiles.
   */
  public List<String> uncompilableResponseSchemas() {
    List<String> problems = new ArrayList<>();
    Set<String> reported = new LinkedHashSet<>();
    Iterator<Map.Entry<String, JsonNode>> paths = spec.path("paths").fields();
    while (paths.hasNext()) {
      Map.Entry<String, JsonNode> path = paths.next();
      Iterator<Map.Entry<String, JsonNode>> methods = path.getValue().fields();
      while (methods.hasNext()) {
        Map.Entry<String, JsonNode> method = methods.next();
        if (!HTTP_METHODS.contains(method.getKey())) {
          continue;
        }
        Iterator<Map.Entry<String, JsonNode>> responses = method.getValue().path("responses").fields();
        while (responses.hasNext()) {
          Map.Entry<String, JsonNode> response = responses.next();
          JsonNode answer = response.getValue();
          if (answer.has("$ref")) {
            answer = resolve(answer.path("$ref").asText());
            if (answer == null) {
              continue;
            }
          }
          answer.path("content").forEach(media -> {
            List<String> found = new ArrayList<>();
            compile(media.path("schema"), "", new HashSet<>(), found);
            for (String problem : found) {
              if (reported.add(problem)) {
                problems.add(problem + " (reached from " + method.getKey().toUpperCase(Locale.ROOT) + " "
                    + path.getKey() + " " + response.getKey() + ")");
              }
            }
          });
        }
      }
    }
    return problems;
  }

  /** Asserts that Ajv would compile every response schema the document declares. */
  public void assertEveryResponseSchemaCompiles() {
    List<String> problems = uncompilableResponseSchemas();
    Assertions.assertTrue(problems.isEmpty(), () -> "response schemas that do not compile:\n  "
        + String.join("\n  ", problems));
  }

  private @Nullable String judge(JsonNode schema, String location, JsonNode body) {
    List<String> uncompilable = new ArrayList<>();
    compile(schema, location, new HashSet<>(), uncompilable);
    if (!uncompilable.isEmpty()) {
      return "the schema does not compile: " + String.join("; ", uncompilable);
    }
    List<String> problems = new ArrayList<>();
    validate(schema, body, "", problems);
    if (problems.isEmpty()) {
      return null;
    }
    return String.join("; ", problems.subList(0, Math.min(problems.size(), MAX_PROBLEMS)))
        + (problems.size() > MAX_PROBLEMS ? "; and " + (problems.size() - MAX_PROBLEMS) + " more" : "");
  }

  // Compilation: what Ajv refuses before it validates anything.

  private void compile(JsonNode schema, String location, Set<String> visited, List<String> problems) {
    if (!schema.isObject()) {
      return;
    }
    if (schema.has("$ref")) {
      String reference = schema.path("$ref").asText();
      JsonNode target = resolve(reference);
      if (target == null) {
        problems.add(location + ": $ref " + reference + " does not resolve");
      } else if (visited.add(reference)) {
        compile(target, reference, visited, problems);
      }
    }
    if (schema.path("nullable").asBoolean(false) && !schema.has("type")) {
      problems.add((location.isEmpty() ? "the response schema" : location)
          + ": \"nullable\" cannot be used without \"type\"");
    }
    for (String keyword : List.of("allOf", "anyOf", "oneOf")) {
      JsonNode branches = schema.path(keyword);
      for (int i = 0; i < branches.size(); i++) {
        compile(branches.get(i), location + "/" + keyword + "/" + i, visited, problems);
      }
    }
    for (String keyword : List.of("not", "items")) {
      if (schema.has(keyword)) {
        compile(schema.get(keyword), location + "/" + keyword, visited, problems);
      }
    }
    if (schema.path("additionalProperties").isObject()) {
      compile(schema.get("additionalProperties"), location + "/additionalProperties", visited, problems);
    }
    Iterator<Map.Entry<String, JsonNode>> properties = schema.path("properties").fields();
    while (properties.hasNext()) {
      Map.Entry<String, JsonNode> property = properties.next();
      compile(property.getValue(), location + "/properties/" + escape(property.getKey()), visited, problems);
    }
  }

  private @Nullable JsonNode resolve(String reference) {
    if (!reference.startsWith("#/")) {
      return null;
    }
    JsonNode target = spec.at(reference.substring(1));
    return target.isMissingNode() ? null : target;
  }

  // Validation: the reading Ajv gives an OpenAPI 3.0 schema under strict: false.

  private void validate(JsonNode schema, JsonNode value, String at, List<String> problems) {
    if (!schema.isObject() || problems.size() > MAX_PROBLEMS) {
      return;
    }
    if (schema.has("$ref")) {
      JsonNode target = resolve(schema.path("$ref").asText());
      if (target != null) {
        validate(target, value, at, problems);
      }
    }
    for (JsonNode branch : schema.path("allOf")) {
      validate(branch, value, at, problems);
    }
    if (schema.has("anyOf") && countValid(schema.get("anyOf"), value) == 0) {
      problems.add(pointer(at) + " must match a schema in anyOf");
    }
    if (schema.has("oneOf")) {
      int valid = countValid(schema.get("oneOf"), value);
      if (valid != 1) {
        problems.add(pointer(at) + " must match exactly one schema in oneOf, and matches " + valid);
      }
    }
    if (schema.has("not") && countValid(List.of(schema.get("not")), value) == 1) {
      problems.add(pointer(at) + " must not match the schema in not");
    }

    boolean nullable = schema.path("nullable").asBoolean(false) && schema.has("type");
    if (schema.has("type")) {
      String type = schema.path("type").asText();
      if (!(value.isNull() && nullable) && !hasType(value, type)) {
        problems.add(pointer(at) + " must be " + type + (nullable ? " or null" : "") + ", not " + typeOf(value));
        return;
      }
    }
    if (schema.has("enum")) {
      boolean listed = false;
      for (JsonNode allowed : schema.get("enum")) {
        if (sameValue(allowed, value)) {
          listed = true;
          break;
        }
      }
      if (!listed) {
        problems.add(pointer(at) + " must be one of " + schema.get("enum") + ", not " + abbreviate(value.toString()));
      }
    }
    if (value.isTextual()) {
      checkString(schema, value.textValue(), at, problems);
    } else if (value.isNumber()) {
      checkNumber(schema, value.decimalValue(), at, problems);
    } else if (value.isArray()) {
      checkArray(schema, value, at, problems);
    } else if (value.isObject()) {
      checkObject(schema, value, at, problems);
    }
  }

  private int countValid(Iterable<JsonNode> branches, JsonNode value) {
    int valid = 0;
    for (JsonNode branch : branches) {
      List<String> branchProblems = new ArrayList<>();
      validate(branch, value, "", branchProblems);
      if (branchProblems.isEmpty()) {
        valid++;
      }
    }
    return valid;
  }

  private static boolean hasType(JsonNode value, String type) {
    return switch (type) {
      case "string" -> value.isTextual();
      case "integer" -> value.isIntegralNumber()
          || (value.isNumber() && value.decimalValue().stripTrailingZeros().scale() <= 0);
      case "number" -> value.isNumber();
      case "boolean" -> value.isBoolean();
      case "object" -> value.isObject();
      case "array" -> value.isArray();
      case "null" -> value.isNull();
      default -> true;
    };
  }

  private static String typeOf(JsonNode value) {
    return switch (value.getNodeType()) {
      case STRING -> "string";
      case NUMBER -> value.isIntegralNumber() ? "integer" : "number";
      case BOOLEAN -> "boolean";
      case OBJECT, POJO -> "object";
      case ARRAY -> "array";
      case NULL -> "null";
      default -> value.getNodeType().toString().toLowerCase(Locale.ROOT);
    };
  }

  private static boolean sameValue(JsonNode allowed, JsonNode value) {
    if (allowed.isNumber() && value.isNumber()) {
      return allowed.decimalValue().compareTo(value.decimalValue()) == 0;
    }
    return allowed.equals(value);
  }

  private static void checkString(JsonNode schema, String value, String at, List<String> problems) {
    int length = value.codePointCount(0, value.length());
    if (schema.has("minLength") && length < schema.path("minLength").asInt()) {
      problems.add(pointer(at) + " must have at least " + schema.path("minLength").asInt() + " characters");
    }
    if (schema.has("maxLength") && length > schema.path("maxLength").asInt()) {
      problems.add(pointer(at) + " must have at most " + schema.path("maxLength").asInt() + " characters");
    }
    if (schema.has("pattern")) {
      try {
        if (!Pattern.compile(schema.path("pattern").asText()).matcher(value).find()) {
          problems.add(pointer(at) + " must match the pattern " + schema.path("pattern").asText());
        }
      } catch (PatternSyntaxException e) {
        problems.add(pointer(at) + ": the pattern " + schema.path("pattern").asText() + " does not compile");
      }
    }
    String format = schema.path("format").asText("");
    boolean matches = switch (format) {
      case "date-time" -> DATE_TIME.matcher(value).matches();
      case "date" -> DATE.matcher(value).matches();
      case "uuid" -> UUID.matcher(value).matches();
      case "uri" -> isAbsoluteUri(value);
      default -> true;
    };
    if (!matches) {
      problems.add(pointer(at) + " must match the format \"" + format + "\", not " + abbreviate(value));
    }
  }

  private static boolean isAbsoluteUri(String value) {
    try {
      return new URI(value).isAbsolute();
    } catch (URISyntaxException e) {
      return false;
    }
  }

  private static void checkNumber(JsonNode schema, BigDecimal value, String at, List<String> problems) {
    if (schema.path("minimum").isNumber() && value.compareTo(schema.path("minimum").decimalValue()) < 0) {
      problems.add(pointer(at) + " must be at least " + schema.path("minimum"));
    }
    if (schema.path("maximum").isNumber() && value.compareTo(schema.path("maximum").decimalValue()) > 0) {
      problems.add(pointer(at) + " must be at most " + schema.path("maximum"));
    }
  }

  private void checkArray(JsonNode schema, JsonNode value, String at, List<String> problems) {
    if (schema.has("minItems") && value.size() < schema.path("minItems").asInt()) {
      problems.add(pointer(at) + " must have at least " + schema.path("minItems").asInt() + " items");
    }
    if (schema.has("maxItems") && value.size() > schema.path("maxItems").asInt()) {
      problems.add(pointer(at) + " must have at most " + schema.path("maxItems").asInt() + " items");
    }
    if (schema.path("items").isObject()) {
      for (int i = 0; i < value.size(); i++) {
        validate(schema.get("items"), value.get(i), at + "/" + i, problems);
      }
    }
  }

  private void checkObject(JsonNode schema, JsonNode value, String at, List<String> problems) {
    for (JsonNode required : schema.path("required")) {
      if (!value.has(required.asText())) {
        problems.add(pointer(at) + " must have the property " + required.asText());
      }
    }
    JsonNode properties = schema.path("properties");
    JsonNode additional = schema.path("additionalProperties");
    Iterator<Map.Entry<String, JsonNode>> fields = value.fields();
    while (fields.hasNext()) {
      Map.Entry<String, JsonNode> field = fields.next();
      String childAt = at + "/" + escape(field.getKey());
      if (properties.has(field.getKey())) {
        validate(properties.get(field.getKey()), field.getValue(), childAt, problems);
      } else if (additional.isBoolean() && !additional.booleanValue()) {
        problems.add(pointer(at) + " must not have the property " + field.getKey());
      } else if (additional.isObject()) {
        validate(additional, field.getValue(), childAt, problems);
      }
    }
  }

  private static String pointer(String at) {
    return at.isEmpty() ? "the body" : at;
  }

  private static String escape(String key) {
    return key.replace("~", "~0").replace("/", "~1");
  }

  private static String abbreviate(String text) {
    return text.length() <= 300 ? text : text.substring(0, 300) + "…";
  }
}
