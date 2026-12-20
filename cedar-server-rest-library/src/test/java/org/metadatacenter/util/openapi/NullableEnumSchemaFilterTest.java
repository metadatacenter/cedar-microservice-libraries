package org.metadatacenter.util.openapi;

import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class NullableEnumSchemaFilterTest {
  @Test
  void nullableEnumsKeepTheirValuesAndAdmitNullAcrossComposedSchemas() {
    var nullable = new StringSchema();
    nullable.setNullable(true);
    nullable.setEnum(List.of("read", "write"));
    var required = new StringSchema();
    required.setEnum(List.of("draft", "published"));
    var root = new Schema<>().addProperties("nullable", nullable).addProperties("required", required);
    var composed = new Schema<>().addAllOfItem(root);
    var filter = new NullableEnumSchemaFilter();
    filter.filterSchema(composed, Map.of(), Map.of(), Map.of());
    filter.filterSchema(composed, Map.of(), Map.of(), Map.of());
    assertEquals(Arrays.asList("read", "write", null), nullable.getEnum());
    assertEquals(List.of("draft", "published"), required.getEnum());
    assertSame(root, composed.getAllOf().get(0));
  }

  /**
   * A nullable property of a referenced type is generated as allOf of the reference with nullable beside it and
   * no type, which OpenAPI 3.0 validators refuse to compile. It becomes anyOf of the reference and null.
   */
  @Test
  @SuppressWarnings({"rawtypes", "unchecked"})
  void aNullableReferenceBecomesAnyOfTheReferenceAndNull() {
    var role = new StringSchema();
    role.setEnum(List.of("viewer", "editor", "manager"));
    var wrapper = new Schema<>().addAllOfItem(new Schema<>().$ref("#/components/schemas/ResourceRole"));
    wrapper.setNullable(true);
    wrapper.setDescription("The caller's role, if any.");
    var permissions = new Schema<>().type("object").addProperties("role", wrapper);
    var openApi = new io.swagger.v3.oas.models.OpenAPI().components(new io.swagger.v3.oas.models.Components()
        .addSchemas("ResourceRole", role).addSchemas("CurrentUserResourcePermissions", permissions));

    var filter = new NullableEnumSchemaFilter();
    filter.filterOpenAPI(openApi, Map.of(), Map.of(), Map.of());
    filter.filterSchema(permissions, Map.of(), Map.of(), Map.of());
    filter.filterSchema(permissions, Map.of(), Map.of(), Map.of());

    Schema rewritten = (Schema) permissions.getProperties().get("role");
    assertNull(rewritten.getAllOf());
    assertNull(rewritten.getNullable());
    assertNull(rewritten.getType());
    assertEquals("The caller's role, if any.", rewritten.getDescription());
    List<Schema> anyOf = rewritten.getAnyOf();
    assertEquals(2, anyOf.size());
    assertEquals("#/components/schemas/ResourceRole", anyOf.get(0).get$ref());
    assertEquals("string", anyOf.get(1).getType());
    assertEquals(Boolean.TRUE, anyOf.get(1).getNullable());
    assertEquals(Arrays.asList((Object) null), anyOf.get(1).getEnum());
    assertEquals(List.of("viewer", "editor", "manager"), role.getEnum(), "the referenced enum is not changed");
  }

  @Test
  void aTypedNullableSchemaIsLeftAlone() {
    var typed = new Schema<>().type("object").addAllOfItem(new Schema<>().$ref("#/components/schemas/Summary"));
    typed.setNullable(true);
    new NullableEnumSchemaFilter().filterSchema(typed, Map.of(), Map.of(), Map.of());
    assertEquals(1, typed.getAllOf().size());
    assertEquals(Boolean.TRUE, typed.getNullable());
    assertNull(typed.getAnyOf());
  }
}
