package org.metadatacenter.util.artifact;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.ws.rs.core.Response;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.error.CedarErrorReasonKey;
import org.metadatacenter.http.CedarResponseStatus;
import org.metadatacenter.model.ModelNodeNames;
import org.metadatacenter.util.http.CedarResponse;

import java.util.Iterator;
import java.util.Map;

/**
 * The deployment's composition switch, applied to a standalone value-constraint definition.
 *
 * <p>A composite coded rule is one that builds on other rules: an intersection operand, a typed reference operand
 * naming another value constraint, or an exclusion. With composition disabled, a definition that states one is
 * refused wherever a definition is written or judged for writing, with 403 and the reason {@value #DISABLED}. A
 * flat definition is unaffected, and so is every read of a stored definition, composite or not.</p>
 */
public final class ValueConstraintComposition {

  /** The machine-readable reason of the refusal. */
  public static final String DISABLED = "compositionDisabled";

  private static final String TYPE = "type";

  private ValueConstraintComposition() {
  }

  /**
   * The JSON pointer of the first composite rule the definition states under {@code _valueConstraints}, or null
   * when it states none. A definition that is not an object states none.
   */
  public static @Nullable String compositeRule(@Nullable JsonNode definition) {
    if (definition == null || !definition.isObject()) {
      return null;
    }
    JsonNode rules = definition.get(ModelNodeNames.VALUE_CONSTRAINTS);
    return rules == null ? null : compositeRule(rules, "/" + ModelNodeNames.VALUE_CONSTRAINTS);
  }

  private static @Nullable String compositeRule(JsonNode node, String path) {
    if (node.isObject()) {
      JsonNode type = node.get(TYPE);
      if (type != null && type.isTextual()
          && (ModelNodeNames.VALUE_CONSTRAINTS_OPERAND_INTERSECTION.equals(type.textValue())
          || ModelNodeNames.VALUE_CONSTRAINTS_OPERAND_REFERENCE.equals(type.textValue()))) {
        return path;
      }
      for (Iterator<Map.Entry<String, JsonNode>> fields = node.fields(); fields.hasNext(); ) {
        Map.Entry<String, JsonNode> field = fields.next();
        String childPath = path + "/" + field.getKey().replace("~", "~0").replace("/", "~1");
        if ((ModelNodeNames.VALUE_CONSTRAINTS_EXCLUDE.equals(field.getKey())
            || ModelNodeNames.VALUE_CONSTRAINTS_EXCLUSIONS.equals(field.getKey()))
            && field.getValue().isArray() && !field.getValue().isEmpty()) {
          return childPath;
        }
        String found = compositeRule(field.getValue(), childPath);
        if (found != null) {
          return found;
        }
      }
    } else if (node.isArray()) {
      for (int i = 0; i < node.size(); i++) {
        String found = compositeRule(node.get(i), path + "/" + i);
        if (found != null) {
          return found;
        }
      }
    }
    return null;
  }

  /**
   * The refusal of a definition that states a composite rule while the deployment disables composition, or null
   * when composition is enabled or the definition is flat. Nothing has been written when it is returned.
   */
  public static @Nullable Response refusal(boolean compositionEnabled, @Nullable JsonNode definition,
                                           CedarErrorKey errorKey) {
    if (compositionEnabled) {
      return null;
    }
    String path = compositeRule(definition);
    if (path == null) {
      return null;
    }
    return CedarResponse.status(CedarResponseStatus.FORBIDDEN)
        .errorKey(errorKey)
        .errorReasonKey(CedarErrorReasonKey.COMPOSITION_DISABLED)
        .parameter("path", path)
        .message("Composite value-constraint rules (intersections, references to other value constraints and "
            + "exclusions) are disabled on this deployment, and the definition states one at " + path
            + "; nothing was written")
        .build();
  }
}
