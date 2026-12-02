package org.metadatacenter.util.test;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class CedarTestBaselineTest {

  private static final Map<String, String> PROFILE = Map.of(
      "CEDAR_HOME", "/Users/someone/CEDAR",
      "CEDAR_HOST", "staging.metadatacenter.org",
      "CEDAR_MONGO_HOST", "mongo.example.org",
      "CEDAR_MONGO_PORT", "27017",
      "CEDAR_ARTIFACT_SERVER_HOST", "artifact.example.org",
      "CEDAR_ARTIFACT_HTTP_PORT", "9001",
      "CEDAR_ARTIFACT_ADMIN_PORT", "9101",
      "CEDAR_MONGO_APP_USER_PASSWORD", "secret",
      "CEDAR_ONLY_IN_THE_PROFILE", "value",
      "PATH", "/usr/bin");

  private static final Map<String, String> BARE_SHELL = Map.of("PATH", "/usr/bin");

  @Test
  void aStoreAddressPointsWhereNothingListens() {
    Map<String, String> baseline = CedarTestBaseline.from(PROFILE);

    assertEquals("127.0.0.1", baseline.get("CEDAR_MONGO_HOST"));
    assertEquals("1", baseline.get("CEDAR_MONGO_PORT"));
  }

  @Test
  void aServerPortIsOneTheOperatingSystemAssigns() {
    Map<String, String> baseline = CedarTestBaseline.from(PROFILE);

    assertEquals("127.0.0.1", baseline.get("CEDAR_ARTIFACT_SERVER_HOST"));
    assertEquals("0", baseline.get("CEDAR_ARTIFACT_HTTP_PORT"));
    assertEquals("0", baseline.get("CEDAR_ARTIFACT_ADMIN_PORT"));
  }

  @Test
  void noCedarValueComesFromTheProcessEnvironment() {
    Map<String, String> baseline = CedarTestBaseline.from(PROFILE);
    Map<String, String> fabricated = CedarTestEnvironment.build();

    assertEquals(fabricated.get("CEDAR_HOST"), baseline.get("CEDAR_HOST"));
    assertEquals(fabricated.get("CEDAR_HOME"), baseline.get("CEDAR_HOME"));
    assertEquals(fabricated.get("CEDAR_MONGO_APP_USER_PASSWORD"), baseline.get("CEDAR_MONGO_APP_USER_PASSWORD"));
    assertFalse(baseline.containsKey("CEDAR_ONLY_IN_THE_PROFILE"));
  }

  @Test
  void aVariableOutsideTheCedarNamespaceIsKept() {
    assertEquals("/usr/bin", CedarTestBaseline.from(PROFILE).get("PATH"));
  }

  @Test
  void aBareShellAndAProfileGiveTheSameBaseline() {
    assertEquals(CedarTestBaseline.from(BARE_SHELL), CedarTestBaseline.from(PROFILE));
  }

  @Test
  void everyFabricatedVariableIsInTheBaseline() {
    Map<String, String> baseline = CedarTestBaseline.from(BARE_SHELL);
    Map<String, String> expectedNames = new LinkedHashMap<>(CedarTestEnvironment.build());
    expectedNames.putAll(BARE_SHELL);

    assertEquals(expectedNames.keySet(), baseline.keySet());
  }
}
