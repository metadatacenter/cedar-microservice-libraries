package org.metadatacenter.util.test;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentSource;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.server.security.CedarUserRolePermissionUtil;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.security.model.user.CedarSuperRole;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.security.model.user.CedarUserExtract;
import org.metadatacenter.server.security.model.user.CedarUserRole;
import org.metadatacenter.server.security.util.CedarUserUtil;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What a CEDAR account is allowed to do the moment it is created.
 *
 * <p>An account's authority begins with the blueprint user profile in cedar-main.yml: the resource
 * server builds a user Keycloak has not reported before from it, and the roles it names there expand
 * into the permission set every authorization gate in the estate consults. Nothing asserted what
 * those roles are. The consequence was not theoretical — the test fixture listed three roles by hand
 * where the blueprint grants five, so suites reasoned about an ordinary user who could not exist,
 * and two group-server authorization matrices pinned a refusal that no real deployment issues.
 *
 * <p>So this test states the grant literally rather than deriving it, which is the only form that
 * can fail when the grant changes. It belongs to no one service: the blueprint is configuration, the
 * expansion is in the globals library and the accessor is in the auth library, and this module is
 * where all three are on the classpath together.
 *
 * <p>The permissions asserted below are the decisive ones rather than the whole set. A test that
 * recomputed the full expansion from the same table the production code reads would agree with it
 * however wrong both were.
 */
public class BlueprintDefaultRolesTest {

  /**
   * The roles a normal account receives. groupAdministrator is the one to look at twice: its name
   * describes administering groups, and every account holds it, which is what makes the group
   * server's four GROUP_* gates unable to narrow anything.
   */
  private static final List<CedarUserRole> NORMAL_ROLES = List.of(
      CedarUserRole.DEFAULT_USER,
      CedarUserRole.TEMPLATE_CREATOR,
      CedarUserRole.METADATA_CREATOR,
      CedarUserRole.GROUP_ADMINISTRATOR,
      CedarUserRole.CATEGORY_ADMINISTRATOR);

  private Map<String, String> previousOverride;

  @BeforeEach
  public void setEnvironment() {
    previousOverride = CedarEnvironmentSource.hasOverride() ? CedarEnvironmentSource.getAll() : null;
    CedarEnvironmentSource.setOverride(CedarTestEnvironment.build());
  }

  @AfterEach
  public void restoreEnvironment() {
    CedarEnvironmentSource.setOverride(previousOverride);
  }

  private static CedarConfig config() throws Exception {
    return CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_GROUP));
  }

  @Test
  public void aNewTemplateCreatorMayUseConstraintsWithoutPrivilegedOverrides() throws Exception {
    CedarUser user = provision(config(), "constraint-author", CedarSuperRole.NORMAL);
    Assertions.assertTrue(user.has(CedarPermission.VALUE_CONSTRAINT_CREATE));
    Assertions.assertTrue(user.has(CedarPermission.VALUE_CONSTRAINT_READ));
    Assertions.assertTrue(user.has(CedarPermission.VALUE_CONSTRAINT_UPDATE));
    Assertions.assertTrue(user.has(CedarPermission.VALUE_CONSTRAINT_DELETE));
    Assertions.assertFalse(user.has(CedarPermission.READ_NOT_READABLE_NODE));
    Assertions.assertFalse(user.has(CedarPermission.WRITE_NOT_WRITABLE_NODE));
    Assertions.assertFalse(user.has(CedarPermission.WRITE_ARTIFACT_VERBATIM));
  }

  @Test
  public void aNormalAccountReceivesExactlyTheseRoles() throws Exception {
    List<CedarUserRole> roles =
        CedarUserUtil.getRolesForType(config().getBlueprintUserProfile(), CedarSuperRole.NORMAL);

    Assertions.assertEquals(NORMAL_ROLES, roles,
        "the roles a normal account receives changed; every authorization matrix in the estate "
            + "describes an actor holding them");
  }

  @Test
  public void aBuiltInAdministratorReceivesEveryRole() throws Exception {
    List<CedarUserRole> roles =
        CedarUserUtil.getRolesForType(config().getBlueprintUserProfile(), CedarSuperRole.BUILT_IN_ADMIN);

    Assertions.assertEquals(List.of(CedarUserRole.values()), roles,
        "the built-in administrator is the actor suites use to prove an endpoint works at all, so a "
            + "role it does not hold is a capability nothing exercises");
  }

  /**
   * The permissions that decide the group server's answers. Every account holds the four GROUP_*
   * permissions, so those gates admit everyone; the override that skips the per-group administrator
   * check is the one an account must not hold, and holding it once made every group writable by
   * anyone.
   */
  @Test
  public void aNormalAccountHoldsTheGroupReadPermissionAndNotThePrivilegedOverride() throws Exception {
    CedarUser normal = normalAccount();

    Assertions.assertTrue(normal.has(CedarPermission.GROUP_READ),
        "an ordinary account holds GROUP_READ, so no group endpoint gated on it alone is restricted");
    Assertions.assertTrue(normal.has(CedarPermission.GROUP_CREATE));
    Assertions.assertTrue(normal.has(CedarPermission.GROUP_UPDATE));
    Assertions.assertTrue(normal.has(CedarPermission.GROUP_DELETE));

    Assertions.assertFalse(normal.has(CedarPermission.UPDATE_NOT_ADMINISTERED_GROUP),
        "the override that bypasses the per-group administrator check must stay with the privileged "
            + "role the built-in admin alone holds");
  }

  @Test
  public void aNormalAccountAdministersCategoriesButCannotOverrideTheirPermissions() throws Exception {
    CedarUser normal = normalAccount();

    Assertions.assertTrue(normal.has(CedarPermission.CATEGORY_CREATE));
    Assertions.assertTrue(normal.has(CedarPermission.CATEGORY_READ));
    Assertions.assertTrue(normal.has(CedarPermission.CATEGORY_UPDATE));
    Assertions.assertTrue(normal.has(CedarPermission.CATEGORY_DELETE));

    Assertions.assertFalse(normal.has(CedarPermission.WRITE_NOT_WRITABLE_CATEGORY));
    Assertions.assertFalse(normal.has(CedarPermission.UPDATE_PERMISSION_NOT_WRITABLE_CATEGORY));
  }

  /**
   * A normal account holds no administrative permission over users, the filesystem, artifacts,
   * search or the monitor. These are the refusals the authorization matrices rely on, so they are
   * asserted about the account itself rather than only about the endpoints that check them.
   */
  @Test
  public void aNormalAccountHoldsNoEstateAdministrationPermission() throws Exception {
    CedarUser normal = normalAccount();

    Assertions.assertFalse(normal.has(CedarPermission.USER_READ));
    Assertions.assertFalse(normal.has(CedarPermission.USER_UPDATE));
    Assertions.assertFalse(normal.has(CedarPermission.READ_NOT_READABLE_NODE));
    Assertions.assertFalse(normal.has(CedarPermission.WRITE_NOT_WRITABLE_NODE));
    Assertions.assertFalse(normal.has(CedarPermission.UPDATE_PERMISSION_NOT_WRITABLE_NODE));
    Assertions.assertFalse(normal.has(CedarPermission.WRITE_ARTIFACT_VERBATIM));
    Assertions.assertFalse(normal.has(CedarPermission.SEARCH_INDEX_REINDEX));
    Assertions.assertFalse(normal.has(CedarPermission.MONITOR_READ));
    Assertions.assertFalse(normal.has(CedarPermission.SEND_PROCESS_MESSAGE));
  }

  /**
   * monitorViewer is the read-only way into the Monitor: a person holds it next to normal, and it adds
   * MONITOR_READ and nothing else. Before it, the only super role that reached the Monitor was the
   * built-in administrator's, so reading a health check meant holding every administrative role.
   */
  @Test
  public void aMonitorViewerReceivesOnlyTheMonitorRole() throws Exception {
    Assertions.assertEquals(List.of(CedarUserRole.MONITOR_MANAGER),
        CedarUserUtil.getRolesForType(config().getBlueprintUserProfile(), CedarSuperRole.MONITOR_VIEWER));
  }

  @Test
  public void aNormalAccountThatIsAlsoAMonitorViewerGainsOnlyMonitorRead() throws Exception {
    CedarConfig config = config();
    CedarUser normal = provision(config, "normal-only", CedarSuperRole.NORMAL);
    CedarUser viewer = provision(config, "monitor-viewer", CedarSuperRole.NORMAL);
    viewer.getRoles().addAll(
        CedarUserUtil.getRolesForType(config.getBlueprintUserProfile(), CedarSuperRole.MONITOR_VIEWER));
    CedarUserRolePermissionUtil.expandRolesIntoPermissions(viewer);

    Set<String> gained = new HashSet<>(viewer.getPermissions());
    gained.removeAll(normal.getPermissions());
    Assertions.assertEquals(Set.of(CedarPermission.MONITOR_READ.getPermissionName()), gained,
        "a monitor viewer must gain read access to the Monitor and nothing else; in particular not "
            + "SEARCH_INDEX_REINDEX, which the Monitor's rebuild button forwards to the resource server");
  }

  /**
   * The fixture and the blueprint have to stay the same thing. TestAuthUtil derives the roles now,
   * so this asserts a property of that derivation rather than a second copy of the list: whatever a
   * deployment grants a normal account is what a test actor holds.
   */
  @Test
  public void aCategoryAdminReceivesOnlyCategoryPrivilegedAdministrator() throws Exception {
    Assertions.assertEquals(List.of(CedarUserRole.CATEGORY_PRIVILEGED_ADMINISTRATOR),
        CedarUserUtil.getRolesForType(config().getBlueprintUserProfile(), CedarSuperRole.CATEGORY_ADMIN));

    CedarConfig config = config();
    CedarUser normal = provision(config, "normal-for-cat-admin", CedarSuperRole.NORMAL);
    CedarUser catAdmin = provision(config, "category-admin", CedarSuperRole.NORMAL);
    catAdmin.getRoles().addAll(
        CedarUserUtil.getRolesForType(config.getBlueprintUserProfile(), CedarSuperRole.CATEGORY_ADMIN));
    CedarUserRolePermissionUtil.expandRolesIntoPermissions(catAdmin);

    Set<String> gained = new HashSet<>(catAdmin.getPermissions());
    gained.removeAll(normal.getPermissions());
    Assertions.assertEquals(Set.of(
            CedarPermission.WRITE_NOT_WRITABLE_CATEGORY.getPermissionName(),
            CedarPermission.UPDATE_PERMISSION_NOT_WRITABLE_CATEGORY.getPermissionName()),
        gained,
        "categoryAdmin must grant category administration rights and nothing else");
  }

  @Test
  public void theFixtureUsersHoldTheRolesTheBlueprintGrants() throws Exception {
    CedarConfig config = config();

    Assertions.assertEquals(NORMAL_ROLES, TestAuthUtil.getTestUser1(config).getRoles(),
        "test user 1 no longer holds what a normal account holds");
    Assertions.assertEquals(NORMAL_ROLES, TestAuthUtil.getTestUser2(config).getRoles(),
        "test user 2 no longer holds what a normal account holds");
    Assertions.assertEquals(List.of(CedarUserRole.values()), TestAuthUtil.getAdminUser(config).getRoles(),
        "the fixture administrator no longer holds what the built-in administrator holds");
  }

  /**
   * The account the resource server provisions on a user's first login is built by CedarUserUtil,
   * not by the fixture. It has to hold what the fixture's test user holds, or every authorization
   * matrix describes an actor production never creates.
   */
  @Test
  public void aProvisionedAccountHoldsWhatTheFixtureUserHolds() throws Exception {
    CedarConfig config = config();

    CedarUser provisioned = provision(config, "new-user", CedarSuperRole.NORMAL);

    Assertions.assertEquals(NORMAL_ROLES, provisioned.getRoles());
    Assertions.assertEquals(Set.copyOf(TestAuthUtil.getTestUser1(config).getPermissions()),
        Set.copyOf(provisioned.getPermissions()),
        "the permissions of a provisioned account and of the fixture's normal user diverged");
  }

  /**
   * An API key is the whole of a credential, so who receives which key is an authority decision. The
   * two configured administrator accounts receive the keys the deployment configures for them. Every
   * other account receives a fresh random key, never one of theirs.
   */
  @Test
  public void onlyTheConfiguredAdministratorsReceiveTheConfiguredApiKeys() throws Exception {
    CedarConfig config = config();
    String adminKey = config.getAdminUserConfig().getApiKey();
    String caDSRAdminKey = config.getCaDSRAdminUserConfig().getApiKey();

    CedarUser admin = provision(config, config.getAdminUserConfig().getUserName(), CedarSuperRole.BUILT_IN_ADMIN);
    CedarUser caDSRAdmin = provision(config, config.getCaDSRAdminUserConfig().getUserName(), CedarSuperRole.NORMAL);
    CedarUser first = provision(config, "first-user", CedarSuperRole.NORMAL);
    CedarUser second = provision(config, "second-user", CedarSuperRole.BUILT_IN_ADMIN);

    Assertions.assertEquals(adminKey, admin.getFirstActiveApiKey());
    Assertions.assertEquals(caDSRAdminKey, caDSRAdmin.getFirstActiveApiKey());
    for (CedarUser ordinary : List.of(first, second)) {
      String key = ordinary.getFirstActiveApiKey();
      Assertions.assertTrue(key.matches("[0-9a-f]{64}"), key);
      Assertions.assertNotEquals(adminKey, key);
      Assertions.assertNotEquals(caDSRAdminKey, key);
    }
    Assertions.assertNotEquals(first.getFirstActiveApiKey(), second.getFirstActiveApiKey());
  }

  private static CedarUser provision(CedarConfig config, String username, CedarSuperRole superRole) {
    CedarUserExtract representation = new CedarUserExtract(
        "https://metadatacenter.org/users/" + username, "First", "Last", username + "@test.com");
    return CedarUserUtil.createUserFromBlueprint(config.getBlueprintUserProfile(), representation, superRole,
        config, username);
  }

  private CedarUser normalAccount() throws Exception {
    return TestAuthUtil.getTestUser1(config());
  }

}
