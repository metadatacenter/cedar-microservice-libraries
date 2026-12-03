package org.metadatacenter.util.openapi;

import io.swagger.v3.core.filter.AbstractSpecFilter;
import io.swagger.v3.oas.models.media.Schema;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * OpenAPI 3.0 nullable does not extend enum. Preserve the declared values and explicitly admit null
 * wherever an annotation or base schema declares a nullable enum. This runs for both generated copies;
 * it changes documentation alone, never the Jackson mapper or the runtime representation.
 */
public final class NullableEnumSchemaFilter extends AbstractSpecFilter {
  @Override
  @SuppressWarnings("rawtypes")
  public Optional<Schema> filterSchema(Schema schema, Map<String, List<String>> params,
      Map<String, String> cookies, Map<String, List<String>> headers) {
    normalize(schema, Collections.newSetFromMap(new IdentityHashMap<>()));
    return Optional.of(schema);
  }

  @SuppressWarnings({"rawtypes", "unchecked"})
  private static void normalize(Schema schema, Set<Schema> visited) {
    if (schema == null || !visited.add(schema)) return;
    if (Boolean.TRUE.equals(schema.getNullable()) && schema.getEnum() != null
        && schema.getEnum().stream().noneMatch(java.util.Objects::isNull)) {
      List values = new ArrayList(schema.getEnum());
      values.add(null);
      schema.setEnum(values);
    }
    if (schema.getProperties() != null) {
      for (Object property : schema.getProperties().values()) normalize((Schema) property, visited);
    }
    normalize(schema.getItems(), visited);
    if (schema.getAdditionalProperties() instanceof Schema additional) normalize(additional, visited);
    for (List<Schema> children : new List[]{schema.getAllOf(), schema.getAnyOf(), schema.getOneOf()}) {
      if (children != null) for (Schema child : children) normalize(child, visited);
    }
    normalize(schema.getNot(), visited);
  }
}
