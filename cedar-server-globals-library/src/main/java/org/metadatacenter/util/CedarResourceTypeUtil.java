package org.metadatacenter.util;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.id.CedarTypedSchemaArtifactId;
import org.metadatacenter.model.CedarResourceType;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public class CedarResourceTypeUtil {

  private static final List<CedarResourceType> validRestTypesList;
  private static final List<String> validRestTypeValuesList;
  private static final Set<CedarResourceType> validRestTypesSet;
  private static final List<String> validVersioningTypeValuesList;

  static {
    validRestTypesSet = new LinkedHashSet<>();
    validRestTypesSet.add(CedarResourceType.FOLDER);
    validRestTypesSet.add(CedarResourceType.FIELD);
    validRestTypesSet.add(CedarResourceType.ELEMENT);
    validRestTypesSet.add(CedarResourceType.TEMPLATE);
    validRestTypesSet.add(CedarResourceType.INSTANCE);
    // A request that names no resource types lists every kind it may see, so a general listing or search
    // returns the value constraints the caller can read. A request that names its types, such as the
    // Designer's 'field,element', still receives only those.
    validRestTypesSet.add(CedarResourceType.VALUE_CONSTRAINT);

    validRestTypesList = new ArrayList<>();
    validRestTypeValuesList = new ArrayList<>();
    for (CedarResourceType nt : validRestTypesSet) {
      validRestTypesList.add(nt);
      validRestTypeValuesList.add(nt.getValue());
    }

    validVersioningTypeValuesList = new ArrayList<>();
    validVersioningTypeValuesList.add(CedarResourceType.FIELD.getValue());
    validVersioningTypeValuesList.add(CedarResourceType.ELEMENT.getValue());
    validVersioningTypeValuesList.add(CedarResourceType.TEMPLATE.getValue());
    validVersioningTypeValuesList.add(CedarResourceType.VALUE_CONSTRAINT.getValue());
  }

  public static List<String> getValidResourceTypeValuesForRestCalls() {
    return validRestTypeValuesList;
  }

  public static List<String> getValidResourceTypeValuesForVersioning() {
    return validVersioningTypeValuesList;
  }

  public static List<CedarResourceType> getValidResourceTypesForRestCalls() {
    return validRestTypesList;
  }

  public static boolean isNotValidForRestCall(@Nullable CedarResourceType resourceType) {
    return !validRestTypesSet.contains(resourceType);
  }

  public static @Nullable CedarTypedSchemaArtifactId buildTypedArtifactId(String id) {
    if (id != null) {
      if (id.contains("/" + CedarResourceType.FIELD.getPrefix() + "/")) {
        return CedarTypedSchemaArtifactId.build(CedarResourceType.FIELD, id);
      } else if (id.contains("/" + CedarResourceType.ELEMENT.getPrefix() + "/")) {
        return CedarTypedSchemaArtifactId.build(CedarResourceType.ELEMENT, id);
      } else if (id.contains("/" + CedarResourceType.ELEMENT_INSTANCE.getPrefix() + "/")) {
        return CedarTypedSchemaArtifactId.build(CedarResourceType.ELEMENT_INSTANCE, id);
      } else if (id.contains("/" + CedarResourceType.TEMPLATE.getPrefix() + "/")) {
        return CedarTypedSchemaArtifactId.build(CedarResourceType.TEMPLATE, id);
      } else if (id.contains("/" + CedarResourceType.INSTANCE.getPrefix() + "/")) {
        return CedarTypedSchemaArtifactId.build(CedarResourceType.INSTANCE, id);
      } else if (id.contains("/" + CedarResourceType.VALUE_CONSTRAINT.getPrefix() + "/")) {
        return CedarTypedSchemaArtifactId.build(CedarResourceType.VALUE_CONSTRAINT, id);
      }
    }
    return null;
  }
}
