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
}
