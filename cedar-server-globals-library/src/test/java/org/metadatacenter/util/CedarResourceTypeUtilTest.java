package org.metadatacenter.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.metadatacenter.id.CedarTypedSchemaArtifactId;
import org.metadatacenter.model.CedarResourceType;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The resource types a listing or search accepts, and returns when the caller names none. A value
 * constraint is a first-class artifact: a general listing includes it, while a caller that names its
 * types keeps receiving only those.
 */
class CedarResourceTypeUtilTest {

  private static final String BASE = "https://repo.metadatacenter.orgx/";
  private static final String UUID = "10000000-0000-4000-8000-000000000001";

  @Test
  void aListingThatNamesNoTypesIncludesValueConstraintsAfterTheExistingKinds() {
    assertEquals(List.of("folder", "field", "element", "template", "instance", "value-constraint"),
        CedarResourceTypeUtil.getValidResourceTypeValuesForRestCalls());
    assertEquals(List.of(CedarResourceType.FOLDER, CedarResourceType.FIELD, CedarResourceType.ELEMENT,
            CedarResourceType.TEMPLATE, CedarResourceType.INSTANCE, CedarResourceType.VALUE_CONSTRAINT),
        CedarResourceTypeUtil.getValidResourceTypesForRestCalls());
  }

  @ParameterizedTest
  @EnumSource(value = CedarResourceType.class,
      names = {"FOLDER", "FIELD", "ELEMENT", "TEMPLATE", "INSTANCE", "VALUE_CONSTRAINT"})
  void everyWorkspaceKindIsAcceptedAsAnExplicitSelector(CedarResourceType type) {
    assertFalse(CedarResourceTypeUtil.isNotValidForRestCall(type));
  }

  @ParameterizedTest
  @EnumSource(value = CedarResourceType.class,
      names = {"ELEMENT_INSTANCE", "USER", "GROUP", "CATEGORY", "MESSAGE", "USERMESSAGE", "PROCESS"})
  void typesThatAreNotWorkspaceResourcesRemainRefused(CedarResourceType type) {
    assertTrue(CedarResourceTypeUtil.isNotValidForRestCall(type));
  }

  @Test
  void anUnknownSelectorRemainsRefused() {
    assertTrue(CedarResourceTypeUtil.isNotValidForRestCall(null));
  }

  /**
   * Versioning eligibility follows {@link CedarResourceType#isVersioned()}. This list is a separate,
   * older selector vocabulary; adding a kind to it is a lifecycle decision for the resource server.
   */
  @Test
  void theVersioningSelectorVocabularyIsUnchanged() {
    assertEquals(List.of("field", "element", "template", "value-constraint"),
        CedarResourceTypeUtil.getValidResourceTypeValuesForVersioning());
  }

  @Test
  void aValueConstraintIdentifierIsTypedAsAValueConstraintAndNeverAsAField() {
    CedarTypedSchemaArtifactId id =
        CedarResourceTypeUtil.buildTypedArtifactId(BASE + "value-constraints/" + UUID);

    assertNotNull(id);
    assertEquals(CedarResourceType.VALUE_CONSTRAINT, id.getType());
    assertEquals(BASE + "value-constraints/" + UUID, id.getId());
  }

  @Test
  void theExistingKindsAreStillTypedByTheirOwnPrefix() {
    assertEquals(CedarResourceType.FIELD,
        CedarResourceTypeUtil.buildTypedArtifactId(BASE + "template-fields/" + UUID).getType());
    assertEquals(CedarResourceType.ELEMENT,
        CedarResourceTypeUtil.buildTypedArtifactId(BASE + "template-elements/" + UUID).getType());
    assertEquals(CedarResourceType.TEMPLATE,
        CedarResourceTypeUtil.buildTypedArtifactId(BASE + "templates/" + UUID).getType());
    assertEquals(CedarResourceType.INSTANCE,
        CedarResourceTypeUtil.buildTypedArtifactId(BASE + "template-instances/" + UUID).getType());
    assertNull(CedarResourceTypeUtil.buildTypedArtifactId(BASE + "folders/" + UUID));
  }
}
