package org.metadatacenter.server.security.util;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.metadatacenter.config.BlueprintUserProfile;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.security.model.user.CedarSuperRole;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.security.model.user.CedarUserApiKey;
import org.metadatacenter.server.security.model.user.CedarUserExtract;
import org.metadatacenter.server.security.model.user.CedarUserInfoPanelTab;
import org.metadatacenter.server.security.model.user.CedarUserRole;
import org.metadatacenter.server.security.model.user.CedarUserUIPreferences;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;
import org.metadatacenter.server.security.model.user.SortDirection;
import org.metadatacenter.server.security.model.user.ViewMode;

import java.util.List;
import java.util.UUID;

class CedarUserUtilTest {

  @Test
  void generatedApiKeysAreRandom256BitValues() {
    String first = CedarUserUtil.generateApiKey();
    String second = CedarUserUtil.generateApiKey();

    Assertions.assertTrue(first.matches("[0-9a-f]{64}"), first);
    Assertions.assertTrue(second.matches("[0-9a-f]{64}"), second);
    Assertions.assertNotEquals(first, second);
  }

  /**
   * A super role the blueprint grants nothing still yields an account, one holding no role. The
   * admin tool's permission update reads the same roles and adds them to an account.
   */
  @Test
  void aSuperRoleTheBlueprintGrantsNoRoleYieldsAnAccountWithoutRoles() throws Exception {
    ObjectMapper mapper = new ObjectMapper();
    BlueprintUserProfile blueprint = mapper.readValue("""
        {"defaultAPIKey": {"serviceName": "CEDAR", "description": "Auto-generated apiKey for CEDAR"},
         "defaultRoles": {"normal": ["defaultUser"]},
         "uiPreferences": {"folderView": {"sortBy": "name", "sortDirection": "asc", "viewMode": "grid"},
                           "stylesheet": "default"}}
        """, BlueprintUserProfile.class);
    CedarConfig config = mapper.readValue(
        "{\"adminUser\": {\"userName\": \"admin\"}, \"caDSRAdminUser\": {\"userName\": \"cadsr\"}}", CedarConfig.class);

    CedarUser user = CedarUserUtil.createUserFromBlueprint(blueprint,
        new CedarUserExtract("https://metadatacenter.org/users/someone", "First", "Last", "someone@test.com"),
        CedarSuperRole.BUILT_IN_ADMIN, config, "someone");

    Assertions.assertEquals(List.of(), CedarUserUtil.getRolesForType(blueprint, CedarSuperRole.BUILT_IN_ADMIN));
    Assertions.assertEquals(List.of(), user.getRoles());
    Assertions.assertEquals(List.of(), user.getPermissions());
  }

  /** An account receives the roles the blueprint grants its super role, and the permissions they carry. */
  @Test
  void anAccountHoldsTheBlueprintRolesForItsSuperRoleAndTheirPermissions() throws Exception {
    BlueprintUserProfile blueprint = blueprint(
        "{\"normal\": [\"defaultUser\", \"metadataCreator\"], \"builtInAdmin\": [\"userAdministrator\"]}", null);

    CedarUser user = CedarUserUtil.createUserFromBlueprint(blueprint, SOMEONE, CedarSuperRole.NORMAL, config(),
        "someone");

    Assertions.assertEquals(List.of(CedarUserRole.DEFAULT_USER, CedarUserRole.METADATA_CREATOR),
        CedarUserUtil.getRolesForType(blueprint, CedarSuperRole.NORMAL));
    Assertions.assertEquals(List.of(CedarUserRole.DEFAULT_USER, CedarUserRole.METADATA_CREATOR), user.getRoles());
    Assertions.assertTrue(user.has(CedarPermission.LOGGED_IN));
    Assertions.assertTrue(user.has(CedarPermission.TEMPLATE_INSTANCE_CREATE));
    Assertions.assertFalse(user.has(CedarPermission.USER_UPDATE), "a role granted only to admins leaked");
    Assertions.assertEquals("https://metadatacenter.org/users/someone", user.getId());
    Assertions.assertEquals("First", user.getFirstName());
    Assertions.assertEquals("Last", user.getLastName());
    Assertions.assertEquals("someone@test.com", user.getEmail());
  }

  /** A blueprint that declares no roles at all yields an account without roles rather than failing. */
  @Test
  void aBlueprintWithoutDefaultRolesGrantsNoRole() throws Exception {
    BlueprintUserProfile blueprint = blueprint(null, null);

    Assertions.assertEquals(List.of(), CedarUserUtil.getRolesForType(blueprint, CedarSuperRole.NORMAL));
    Assertions.assertEquals(List.of(), CedarUserUtil.createUserFromBlueprint(blueprint, SOMEONE,
        CedarSuperRole.NORMAL, config(), "someone").getRoles());
  }

  /**
   * The two administrator accounts keep the API keys the configuration states, so services that
   * authenticate with those keys keep working after the account is created. Every other account
   * receives a fresh random key.
   */
  @Test
  void theAdministratorAccountsReceiveTheirConfiguredKeysAndOthersAFreshOne() throws Exception {
    BlueprintUserProfile blueprint = blueprint(null, null);

    CedarUserApiKey admin = onlyKey(CedarUserUtil.createUserFromBlueprint(blueprint, SOMEONE,
        CedarSuperRole.BUILT_IN_ADMIN, config(), "admin"));
    CedarUserApiKey cadsr = onlyKey(CedarUserUtil.createUserFromBlueprint(blueprint, SOMEONE,
        CedarSuperRole.NORMAL, config(), "cadsr"));
    CedarUserApiKey other = onlyKey(CedarUserUtil.createUserFromBlueprint(blueprint, SOMEONE,
        CedarSuperRole.NORMAL, config(), "someone"));

    Assertions.assertEquals("admin-key", admin.getKey());
    Assertions.assertEquals("cadsr-key", cadsr.getKey());
    Assertions.assertTrue(other.getKey().matches("[0-9a-f]{64}"), other.getKey());
    for (CedarUserApiKey key : List.of(admin, cadsr, other)) {
      Assertions.assertTrue(key.isEnabled());
      Assertions.assertEquals("CEDAR", key.getServiceName());
      Assertions.assertEquals("Auto-generated apiKey for CEDAR", key.getDescription());
      Assertions.assertNotNull(key.getCreationDate());
      Assertions.assertNotNull(UUID.fromString(key.getId()));
    }
    Assertions.assertNotEquals(admin.getId(), other.getId());
  }

  /** A new account starts from the blueprint's folder view and shows every artifact type and version. */
  @Test
  void aNewAccountStartsFromTheBlueprintPreferencesAndShowsEverything() throws Exception {
    CedarUserUIPreferences preferences = CedarUserUtil.createUserFromBlueprint(blueprint(null, "YYYY-MM-DD"),
        SOMEONE, CedarSuperRole.NORMAL, config(), "someone").getUiPreferences();

    Assertions.assertEquals("name", preferences.getFolderView().getSortBy());
    Assertions.assertEquals(SortDirection.DESC, preferences.getFolderView().getSortDirection());
    Assertions.assertEquals(ViewMode.LIST, preferences.getFolderView().getViewMode());
    Assertions.assertTrue(preferences.getResourceTypeFilters().isField());
    Assertions.assertTrue(preferences.getResourceTypeFilters().isElement());
    Assertions.assertTrue(preferences.getResourceTypeFilters().isTemplate());
    Assertions.assertTrue(preferences.getResourceTypeFilters().isInstance());
    Assertions.assertEquals(ResourceVersionFilter.ALL, preferences.getResourceVersionFilter().getVersion());
    Assertions.assertEquals(ResourcePublicationStatusFilter.ALL,
        preferences.getResourcePublicationStatusFilter().getPublicationStatus());
    Assertions.assertFalse(preferences.getInfoPanel().isOpened());
    Assertions.assertEquals(CedarUserInfoPanelTab.INFO, preferences.getInfoPanel().getActiveTab());
    Assertions.assertEquals("default", preferences.getStylesheet());
    Assertions.assertEquals("YYYY-MM-DD", preferences.getPreferredDateFormat());
  }

  /** A blueprint without a date format leaves the account on the model's default format. */
  @Test
  void aBlueprintWithoutADateFormatKeepsTheDefaultFormat() throws Exception {
    String expected = new CedarUserUIPreferences().getPreferredDateFormat();

    CedarUserUIPreferences preferences = CedarUserUtil.createUserFromBlueprint(blueprint(null, null), SOMEONE,
        CedarSuperRole.NORMAL, config(), "someone").getUiPreferences();

    Assertions.assertNotNull(expected);
    Assertions.assertEquals(expected, preferences.getPreferredDateFormat());
  }

  private static final CedarUserExtract SOMEONE =
      new CedarUserExtract("https://metadatacenter.org/users/someone", "First", "Last", "someone@test.com");

  private static BlueprintUserProfile blueprint(String defaultRoles, String preferredDateFormat) throws Exception {
    String roles = defaultRoles == null ? "" : "\"defaultRoles\": " + defaultRoles + ",";
    String dateFormat = preferredDateFormat == null ? "" : ", \"preferredDateFormat\": \"" + preferredDateFormat + "\"";
    return new ObjectMapper().readValue("""
        {"defaultAPIKey": {"serviceName": "CEDAR", "description": "Auto-generated apiKey for CEDAR"},
         %s
         "uiPreferences": {"folderView": {"sortBy": "name", "sortDirection": "desc", "viewMode": "list"},
                           "stylesheet": "default"%s}}
        """.formatted(roles, dateFormat), BlueprintUserProfile.class);
  }

  private static CedarConfig config() throws Exception {
    return new ObjectMapper().readValue("""
        {"adminUser": {"userName": "admin", "apiKey": "admin-key"},
         "caDSRAdminUser": {"userName": "cadsr", "apiKey": "cadsr-key"}}
        """, CedarConfig.class);
  }

  private static CedarUserApiKey onlyKey(CedarUser user) {
    Assertions.assertEquals(1, user.getApiKeys().size());
    return user.getApiKeys().get(0);
  }
}
