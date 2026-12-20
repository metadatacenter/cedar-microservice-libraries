package org.metadatacenter.server.search.extraction;

import com.fasterxml.jackson.databind.JsonNode;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.search.IndexedDocumentDocument.BooleanAnswer;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/** A schema projection cached with the legacy template nodes. Never infer a type from indexed text. */
final class BooleanAnswers {
  private BooleanAnswers() {}

  private static boolean datatype(JsonNode type) {
    return "xsd:boolean".equals(type.textValue())
        || "http://www.w3.org/2001/XMLSchema#boolean".equals(type.textValue());
  }

  static boolean supports(JsonNode schema, List<String> path) {
    for (int i = 0; i < path.size(); i++) {
      schema = schema.path("properties").path(path.get(i));
      if (schema.has("items")) schema = schema.path("items");
      if (i < path.size() - 1 && !schema.path("@type").asText().equals(CedarResourceType.ELEMENT.getAtType())) {
        return false;
      }
    }
    JsonNode types = schema.at("/properties/@value/type");
    return schema.path("@type").asText().equals(CedarResourceType.FIELD.getAtType())
        && "boolean".equals(schema.at("/_ui/inputType").textValue())
        && datatype(schema.at("/_valueConstraints/booleanType"))
        && booleanType(types);
  }

  private static boolean booleanType(JsonNode types) {
    if ("boolean".equals(types.textValue())) return true;
    if (!types.isArray() || types.size() != 2) return false;
    String first = types.get(0).textValue();
    String second = types.get(1).textValue();
    return ("boolean".equals(first) && "null".equals(second))
        || ("null".equals(first) && "boolean".equals(second));
  }

  // A declared path with no occurrences has an empty row, even when the parent never occurs.
  // A path absent from this template, or an older document without typed data, has no row.
  static List<BooleanAnswer> extract(JsonNode instance, List<List<String>> paths) {
    List<BooleanAnswer> answers = new ArrayList<>();
    for (var path : paths) {
      List<JsonNode> parents = List.of(instance);
      StringBuilder pointer = new StringBuilder();
      for (int i = 0; i < path.size(); i++) {
        String key = path.get(i);
        pointer.append('/').append(key.replace("~", "~0").replace("/", "~1"));
        List<JsonNode> children = new ArrayList<>();
        for (var parent : parents) {
          JsonNode child = parent.path(key);
          if (child.isArray()) child.forEach(children::add);
          else children.add(child);
        }
        if (i + 1 < path.size()) {
          parents = children.stream().filter(JsonNode::isObject).toList();
        } else {
          var values = new LinkedHashSet<Boolean>();
          boolean malformed = false;
          for (var literal : children) {
            if (literal.isMissingNode()) continue;
            JsonNode value = literal.path("@value");
            if (literal.size() != 2 || !datatype(literal.path("@type")) || !(value.isBoolean() || value.isNull())) {
              malformed = true;
            } else if (value.isBoolean()) {
              values.add(value.booleanValue());
            }
          }
          // An invalid literal alone is not evidence that the scientist left the field blank.
          if (!malformed || !values.isEmpty()) {
            answers.add(new BooleanAnswer(pointer.toString(), List.copyOf(values)));
          }
        }
      }
    }
    return answers;
  }
}
