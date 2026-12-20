package org.metadatacenter.util.openapi;

import io.swagger.v3.core.filter.AbstractSpecFilter;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.media.Schema;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Makes the generated document's nullable declarations mean what OpenAPI 3.0 lets them mean. It changes
 * documentation alone, never the Jackson mapper or the runtime representation, and it runs for both generated
 * copies.
 *
 * <p>Two corrections apply. A nullable enum keeps its declared values and also lists null, because OpenAPI 3.0
 * {@code nullable} does not extend an enum. A nullable reference has no type of its own: swagger-core writes a
 * nullable property of a referenced type as {@code allOf} of the reference beside {@code nullable: true}, and a
 * {@code nullable} without a {@code type} admits nothing in OpenAPI 3.0, so Ajv refuses to compile it. Such a
 * property becomes {@code anyOf} of the reference and a schema that admits only null.</p>
 */
public final class NullableEnumSchemaFilter extends AbstractSpecFilter {

  private static final String SCHEMA_PREFIX = "#/components/schemas/";

  @SuppressWarnings("rawtypes")
  private Map<String, Schema> components = Map.of();

  @Override
  public Optional<OpenAPI> filterOpenAPI(OpenAPI openAPI, Map<String, List<String>> params,
      Map<String, String> cookies, Map<String, List<String>> headers) {
    if (openAPI.getComponents() != null && openAPI.getComponents().getSchemas() != null) {
      components = openAPI.getComponents().getSchemas();
    }
    return Optional.of(openAPI);
  }

  @Override
  @SuppressWarnings("rawtypes")
  public Optional<Schema> filterSchema(Schema schema, Map<String, List<String>> params,
      Map<String, String> cookies, Map<String, List<String>> headers) {
    normalize(schema, Collections.newSetFromMap(new IdentityHashMap<>()));
    return Optional.of(schema);
  }

  @SuppressWarnings({"rawtypes", "unchecked"})
  private void normalize(Schema schema, Set<Schema> visited) {
    if (schema == null || !visited.add(schema)) return;
    if (Boolean.TRUE.equals(schema.getNullable()) && schema.getEnum() != null
        && schema.getEnum().stream().noneMatch(java.util.Objects::isNull)) {
      List values = new ArrayList(schema.getEnum());
      values.add(null);
      schema.setEnum(values);
    }
    admitNullBesideAReference(schema);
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

  /**
   * Rewrites {@code {allOf: [X], nullable: true}}, which has no type, as {@code {anyOf: [X, null]}}, where the
   * second member has the referenced schema's type and admits only null. Every other keyword, such as the
   * description, stays where it is.
   */
  @SuppressWarnings({"rawtypes", "unchecked"})
  private void admitNullBesideAReference(Schema schema) {
    if (!Boolean.TRUE.equals(schema.getNullable()) || schema.getType() != null || schema.get$ref() != null
        || schema.getAllOf() == null || schema.getAllOf().size() != 1
        || schema.getAnyOf() != null || schema.getOneOf() != null) {
      return;
    }
    Schema member = (Schema) schema.getAllOf().get(0);
    Schema onlyNull = new Schema();
    onlyNull.setType(typeOf(member));
    onlyNull.setNullable(true);
    onlyNull.setEnum(new ArrayList<>(Arrays.asList((Object) null)));
    List anyOf = new ArrayList();
    anyOf.add(member);
    anyOf.add(onlyNull);
    schema.setAllOf(null);
    schema.setNullable(null);
    schema.setAnyOf(anyOf);
  }

  /** The type of a referenced or inline schema, or {@code object} when it states none. */
  @SuppressWarnings("rawtypes")
  private String typeOf(Schema member) {
    Schema described = member;
    if (member.get$ref() != null && member.get$ref().startsWith(SCHEMA_PREFIX)) {
      Schema referenced = components.get(member.get$ref().substring(SCHEMA_PREFIX.length()));
      if (referenced != null) described = referenced;
    }
    return described.getType() != null ? described.getType() : "object";
  }
}
