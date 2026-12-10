package org.metadatacenter.util.test;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.error.CedarErrorType;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.server.result.BackendCallResult;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.security.model.user.CedarUserApiKey;
import org.metadatacenter.server.security.model.user.CedarUserRole;
import org.metadatacenter.server.security.model.user.CedarUserUIPreferences;
import org.metadatacenter.server.security.model.user.SortDirection;
import org.metadatacenter.server.security.model.user.ViewMode;
import org.metadatacenter.server.service.UserService;
import org.metadatacenter.util.json.JsonMapper;

import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Named.named;

/**
 * The rules both user services must obey, asserted against each of them.
 *
 * <p>CEDAR has two: the stored one every deployment authenticates through, and the in-memory one
 * nearly every suite installs in its place. A double that is stricter than the thing it stands in
 * for is worse than no double at all, because every suite that uses it passes while production does
 * not. That is not hypothetical here. The in-memory service refused a disabled API key from the day
 * it was written; the stored one authenticated it, and no suite could tell, because the only suites
 * that reach the stored service are the handful that skip the double.
 *
 * <p>The rules below cover credentials and the keys that carry them (where the two had drifted),
 * profile patches (judged by both services with UserServiceUtil, and applied inside a graph
 * transaction by the stored one), user registration, writes, and key regeneration. Each rule runs
 * twice, once against each implementation, from a user registered the way that implementation
 * registers one.
 */
@Tag("integration")
public class UserServiceContractTest {

  private static final int MAX_KEYS = 3;

  /** Registers a user with one implementation and hands back the service holding it. */
  @FunctionalInterface
  private interface Registrar {
    UserService register(CedarUser user);
  }

  @BeforeAll
  public static void oneTimeSetUp() throws Exception {
    EmbeddedCedarNeo4j.startAndRedirectEnvironment(Map.of("CEDAR_REDIS_PERSISTENT_PORT", "1"));
    EmbeddedCedarNeo4j.startRedirectAndSeed(SystemComponent.SERVER_USER);
  }

  private static Stream<Arguments> implementations() {
    Registrar stored = user -> {
      UserService service = CedarDataServices.getInstance().getNeoUserService();
      service.createUser(user);
      return service;
    };
    Registrar inMemory = InMemoryUserService::new;
    return Stream.of(
        Arguments.of(named("the stored user service", stored)),
        Arguments.of(named("the in-memory user service", inMemory)));
  }

  /**
   * A user changes only when the change is written through the service. The stored service builds a
   * new user on every read, so an edit a caller makes to the user it was given, or to the user it
   * registered, is never saved. A double that handed out its own objects would count such an edit as
   * saved, and a handler that forgot to write would pass.
   */
  @ParameterizedTest
  @MethodSource("implementations")
  public void anEditThatIsNeverWrittenIsNotSaved(Registrar registrar) {
    CedarUser user = userWith(key("live", true));
    String email = user.getEmail();
    UserService service = registrar.register(user);

    user.setEmail("edited-after-registration@test.com");
    CedarUser found = service.findUserByApiKey(valueOf(user, "live"));
    Assertions.assertEquals(email, found.getEmail(), "an edit to the registered object reached the store");

    found.setEmail("edited-but-never-written@test.com");
    found.setPermissions(List.of());
    CedarUser reread = service.findUser(user.getResourceId());
    Assertions.assertNotSame(found, reread);
    Assertions.assertEquals(email, reread.getEmail(), "an unwritten edit reached the store");
    Assertions.assertEquals(email, service.findUserByApiKey(valueOf(user, "live")).getEmail());
  }

  @ParameterizedTest
  @MethodSource("implementations")
  public void anEnabledKeyResolvesToItsUser(Registrar registrar) {
    CedarUser user = userWith(key("live", true));
    UserService service = registrar.register(user);

    CedarUser found = service.findUserByApiKey(valueOf(user, "live"));

    Assertions.assertNotNull(found, "an enabled key must resolve to its user");
    Assertions.assertEquals(user.getId(), found.getId());
  }

  @ParameterizedTest
  @MethodSource("implementations")
  public void aDisabledKeyResolvesToNobody(Registrar registrar) {
    CedarUser user = userWith(key("live", true), key("withdrawn", false));
    UserService service = registrar.register(user);

    Assertions.assertNotNull(service.findUserByApiKey(valueOf(user, "live")));
    Assertions.assertNull(service.findUserByApiKey(valueOf(user, "withdrawn")),
        "a disabled key must authenticate nobody");
  }

  @ParameterizedTest
  @MethodSource("implementations")
  public void aKeyNobodyHoldsResolvesToNobody(Registrar registrar) {
    CedarUser user = userWith(key("live", true));
    UserService service = registrar.register(user);

    Assertions.assertNull(service.findUserByApiKey("not-a-key-" + UUID.randomUUID()));
    Assertions.assertNull(service.findUserByApiKey(null));
  }

  @ParameterizedTest
  @MethodSource("implementations")
  public void aKeyIsUsableAsSoonAsItIsAdded(Registrar registrar) {
    CedarUser user = userWith(key("live", true));
    UserService service = registrar.register(user);
    CedarUserApiKey added = key("second", true);

    Assertions.assertFalse(service.addApiKey(user.getResourceId(), added, MAX_KEYS).isError());

    Assertions.assertNotNull(service.findUserByApiKey(added.getKey()));
  }

  @ParameterizedTest
  @MethodSource("implementations")
  public void aDeletedKeyStopsResolving(Registrar registrar) {
    CedarUser user = userWith(key("live", true), key("spare", true));
    UserService service = registrar.register(user);
    String spare = valueOf(user, "spare");

    Assertions.assertFalse(service.deleteApiKey(user.getResourceId(), idOf(user, "spare")).isError());

    Assertions.assertNull(service.findUserByApiKey(spare), "a deleted key must authenticate nobody");
    Assertions.assertNotNull(service.findUserByApiKey(valueOf(user, "live")));
  }

  @ParameterizedTest
  @MethodSource("implementations")
  public void regeneratingAKeyRetiresItsOldValue(Registrar registrar) {
    CedarUser user = userWith(key("live", true), key("rotated", true));
    UserService service = registrar.register(user);
    String before = valueOf(user, "rotated");
    String after = "rotated-" + UUID.randomUUID();

    Assertions.assertFalse(service.regenerateApiKey(user.getResourceId(), idOf(user, "rotated"), after,
        OffsetDateTime.now()).isError());

    Assertions.assertNull(service.findUserByApiKey(before), "the rotated value must stop working");
    Assertions.assertNotNull(service.findUserByApiKey(after));
  }

  /**
   * A disabled key is not the account's working key, so it cannot stand in for the one the account
   * is required to keep.
   */
  @ParameterizedTest
  @MethodSource("implementations")
  public void theLastEnabledKeyCanNotBeDeletedBehindADisabledOne(Registrar registrar) {
    CedarUser user = userWith(key("live", true), key("withdrawn", false));
    UserService service = registrar.register(user);

    Assertions.assertTrue(service.deleteApiKey(user.getResourceId(), idOf(user, "live")).isError(),
        "the account's only enabled key must not be removable");
    Assertions.assertNotNull(service.findUserByApiKey(valueOf(user, "live")));

    Assertions.assertFalse(service.deleteApiKey(user.getResourceId(), idOf(user, "withdrawn")).isError(),
        "a disabled key is removable, since it is not the key the account works with");
  }

  @ParameterizedTest
  @MethodSource("implementations")
  public void aKeyBeyondTheMaximumIsRefused(Registrar registrar) {
    CedarUser user = userWith(key("live", true));
    UserService service = registrar.register(user);
    for (int i = 1; i < MAX_KEYS; i++) {
      Assertions.assertFalse(service.addApiKey(user.getResourceId(), key("extra" + i, true), MAX_KEYS).isError());
    }

    CedarUserApiKey refused = key("one too many", true);
    Assertions.assertTrue(service.addApiKey(user.getResourceId(), refused, MAX_KEYS).isError());

    Assertions.assertNull(service.findUserByApiKey(refused.getKey()), "a refused key must not authenticate");
  }

  @ParameterizedTest
  @MethodSource("implementations")
  public void aMissingKeyIsReportedRatherThanRemovingAnother(Registrar registrar) {
    CedarUser user = userWith(key("live", true));
    UserService service = registrar.register(user);

    Assertions.assertTrue(service.deleteApiKey(user.getResourceId(), UUID.randomUUID().toString()).isError());
    Assertions.assertTrue(service.regenerateApiKey(user.getResourceId(), UUID.randomUUID().toString(),
        "unused", OffsetDateTime.now()).isError());

    Assertions.assertNotNull(service.findUserByApiKey(valueOf(user, "live")));
  }

  @ParameterizedTest
  @MethodSource("implementations")
  public void aProfilePatchChangesTheNamedPreferencesAndNothingElse(Registrar registrar) {
    CedarUser user = withProvisionedPreferences(userWith(key("live", true)));
    UserService service = registrar.register(user);

    BackendCallResult<CedarUser> patched = service.patchUser(user.getResourceId(), patch(Map.of(
        "uiPreferences.stylesheet", "high-contrast",
        "uiPreferences.folderView.sortBy", "createdOnTS")));

    Assertions.assertFalse(patched.isError(), patched::getFirstErrorMessage);
    CedarUserUIPreferences stored = service.findUser(user.getResourceId()).getUiPreferences();
    Assertions.assertEquals("high-contrast", stored.getStylesheet());
    Assertions.assertEquals("createdOnTS", stored.getFolderView().getSortBy());
    Assertions.assertEquals(ViewMode.GRID, stored.getFolderView().getViewMode(),
        "a preference the patch does not name keeps its value");
    Assertions.assertEquals(user.getEmail(), service.findUser(user.getResourceId()).getEmail());
    Assertions.assertNotNull(service.findUserByApiKey(valueOf(user, "live")), "a patch leaves the keys alone");
  }

  /**
   * A patch reaches the preferences and nothing else, so it can neither change the account's address
   * nor grant the account anything. A refused patch writes none of its entries, the permitted ones
   * included.
   */
  @ParameterizedTest
  @MethodSource("implementations")
  public void aProfilePatchOutsideThePreferencesIsRefusedWhole(Registrar registrar) {
    CedarUser user = withProvisionedPreferences(userWith(key("live", true)));
    UserService service = registrar.register(user);

    for (Map<String, Object> refused : List.of(
        Map.<String, Object>of("email", "someone-else@test.com"),
        Map.<String, Object>of("permissions", List.of("anything")),
        Map.<String, Object>of("uiPreferences.stylesheet", "high-contrast", "apiKeys", List.of()))) {
      assertRefused(service.patchUser(user.getResourceId(), patch(refused)), CedarErrorType.INVALID_ARGUMENT,
          refused.keySet().toString());
    }

    CedarUser stored = service.findUser(user.getResourceId());
    Assertions.assertEquals(user.getEmail(), stored.getEmail());
    Assertions.assertEquals(List.of(), stored.getPermissions());
    Assertions.assertEquals("default", stored.getUiPreferences().getStylesheet(),
        "the permitted entry of a refused patch must not be written");
    Assertions.assertNotNull(service.findUserByApiKey(valueOf(user, "live")));
  }

  /**
   * A patch may change a preference the profile already holds. It may not add one, empty one the
   * profile requires, or give one a value its type does not allow, and a user that does not exist is
   * reported as missing rather than as an invalid patch.
   */
  @ParameterizedTest
  @MethodSource("implementations")
  public void aProfilePatchThatWouldLeaveThePreferencesInvalidIsRefused(Registrar registrar) {
    CedarUser user = withProvisionedPreferences(userWith(key("live", true)));
    UserService service = registrar.register(user);
    Map<String, Object> emptied = new HashMap<>();
    emptied.put("uiPreferences.stylesheet", null);

    for (Map<String, Object> refused : List.of(
        Map.<String, Object>of("uiPreferences.noSuchPreference", "anything"),
        emptied,
        Map.<String, Object>of("uiPreferences.folderView.sortDirection", "sideways"))) {
      assertRefused(service.patchUser(user.getResourceId(), patch(refused)), CedarErrorType.INVALID_ARGUMENT,
          refused.keySet().toString());
    }
    CedarUserUIPreferences stored = service.findUser(user.getResourceId()).getUiPreferences();
    Assertions.assertEquals("default", stored.getStylesheet());
    Assertions.assertEquals(SortDirection.ASC, stored.getFolderView().getSortDirection());

    CedarUserId nobody = CedarUserId.build("https://metadatacenter.org/users/" + UUID.randomUUID());
    assertRefused(service.patchUser(nobody, patch(Map.of("uiPreferences.stylesheet", "high-contrast"))),
        CedarErrorType.NOT_FOUND, "a user that does not exist");
  }

  /** Registering a user answers with the user as it is now held. */
  @ParameterizedTest
  @MethodSource("implementations")
  public void registeringAUserAnswersWithTheUserItHolds(Registrar registrar) {
    UserService service = registrar.register(userWith(key("live", true)));
    CedarUser another = userWith(key("live", true));

    CedarUser registered = service.createUser(another);

    Assertions.assertNotNull(registered, "registering a user must answer with it");
    Assertions.assertEquals(another.getId(), registered.getId());
    Assertions.assertEquals(another.getEmail(), registered.getEmail());
    Assertions.assertEquals(another.getId(), service.findUser(another.getResourceId()).getId());
  }

  /**
   * Each write to a user answers with the user as written, and a later read sees the same. The user
   * server returns that answer to the caller, so an empty answer would hide a write that happened.
   */
  @ParameterizedTest
  @MethodSource("implementations")
  public void eachWriteToAUserAnswersWithTheUserAsWritten(Registrar registrar) {
    CedarUser user = withProvisionedPreferences(userWith(key("live", true)));
    UserService service = registrar.register(user);
    CedarUserId id = user.getResourceId();
    String home = "https://repo.metadatacenter.org/folders/" + UUID.randomUUID();
    CedarUserUIPreferences preferences = withProvisionedPreferences(userWith()).getUiPreferences();
    preferences.setStylesheet("high-contrast");

    BackendCallResult<CedarUser> homed = service.setHomeFolderId(id, home);
    BackendCallResult<CedarUser> roled = service.replaceRolesAndPermissions(id,
        List.of(CedarUserRole.TEMPLATE_CREATOR), List.of(CedarPermission.TEMPLATE_CREATE.getPermissionName()));
    BackendCallResult<CedarUser> styled = service.replaceUiPreferences(id, preferences);

    Assertions.assertFalse(homed.isError());
    Assertions.assertEquals(home, homed.getPayload().getHomeFolderId());
    Assertions.assertFalse(roled.isError());
    Assertions.assertEquals(List.of(CedarUserRole.TEMPLATE_CREATOR), roled.getPayload().getRoles());
    Assertions.assertTrue(roled.getPayload().has(CedarPermission.TEMPLATE_CREATE));
    Assertions.assertFalse(styled.isError());
    Assertions.assertEquals("high-contrast", styled.getPayload().getUiPreferences().getStylesheet());
    CedarUser stored = service.findUser(id);
    Assertions.assertEquals(home, stored.getHomeFolderId());
    Assertions.assertEquals(List.of(CedarUserRole.TEMPLATE_CREATOR), stored.getRoles());
    Assertions.assertEquals("high-contrast", stored.getUiPreferences().getStylesheet());
  }

  @ParameterizedTest
  @MethodSource("implementations")
  public void aWriteToAUserThatDoesNotExistIsNotFound(Registrar registrar) {
    UserService service = registrar.register(userWith(key("live", true)));
    CedarUserId nobody = CedarUserId.build("https://metadatacenter.org/users/" + UUID.randomUUID());

    assertRefused(service.setHomeFolderId(nobody, "https://repo.metadatacenter.org/folders/x"),
        CedarErrorType.NOT_FOUND, "a home folder for a user that does not exist");
    assertRefused(service.replaceRolesAndPermissions(nobody, List.of(), List.of()),
        CedarErrorType.NOT_FOUND, "roles for a user that does not exist");
    assertRefused(service.replaceUiPreferences(nobody, new CedarUserUIPreferences()),
        CedarErrorType.NOT_FOUND, "preferences for a user that does not exist");
  }

  /** A regenerated key carries the moment it was regenerated, which the key list shows its owner. */
  @ParameterizedTest
  @MethodSource("implementations")
  public void aRegeneratedKeyCarriesItsNewCreationDate(Registrar registrar) {
    CedarUser user = userWith(key("live", true), key("rotated", true));
    UserService service = registrar.register(user);
    OffsetDateTime regenerated = OffsetDateTime.parse("2031-05-06T07:08:09Z");

    BackendCallResult<CedarUser> result = service.regenerateApiKey(user.getResourceId(), idOf(user, "rotated"),
        "rotated-" + UUID.randomUUID(), regenerated);

    Assertions.assertFalse(result.isError());
    Assertions.assertEquals(regenerated.toInstant(), keyNamed(result.getPayload(), "rotated").getCreationDate().toInstant());
    Assertions.assertEquals(regenerated.toInstant(),
        keyNamed(service.findUser(user.getResourceId()), "rotated").getCreationDate().toInstant());
  }

  private static void assertRefused(BackendCallResult<CedarUser> result, CedarErrorType expected, String what) {
    Assertions.assertTrue(result.isError(), "the patch should be refused: " + what);
    Assertions.assertEquals(expected, result.getFirstError().getErrorPack().getErrorType(), what);
  }

  private static JsonNode patch(Map<String, Object> modifications) {
    return JsonMapper.STRICT_MAPPER.valueToTree(modifications);
  }

  /**
   * Provisioning fills every preference from the blueprint profile, and a patch is judged against the
   * whole of them, so a test user needs them filled the same way.
   */
  private static CedarUser withProvisionedPreferences(CedarUser user) {
    CedarUserUIPreferences preferences = user.getUiPreferences();
    preferences.setStylesheet("default");
    preferences.getFolderView().setSortBy("name");
    preferences.getFolderView().setSortDirection(SortDirection.ASC);
    preferences.getFolderView().setViewMode(ViewMode.GRID);
    return user;
  }

  /** A user each test owns outright, so nothing it does to its keys reaches another test. */
  private static CedarUser userWith(CedarUserApiKey... keys) {
    CedarUser user = new CedarUser();
    user.setId("https://metadatacenter.org/users/" + UUID.randomUUID());
    user.setFirstName("Contract");
    user.setLastName("Subject");
    user.setEmail("contract-" + UUID.randomUUID() + "@test.com");
    user.setUiPreferences(new CedarUserUIPreferences());
    for (CedarUserApiKey key : keys) {
      user.getApiKeys().add(key);
    }
    return user;
  }

  /** The description is the handle a test refers to a key by; the value and id are opaque. */
  private static CedarUserApiKey key(String description, boolean enabled) {
    CedarUserApiKey key = new CedarUserApiKey();
    key.setId(UUID.randomUUID().toString());
    key.setKey(description.replace(' ', '-') + "-" + UUID.randomUUID());
    key.setServiceName("CEDAR");
    key.setDescription(description);
    key.setCreationDate(OffsetDateTime.now());
    key.setEnabled(enabled);
    return key;
  }

  private static String valueOf(CedarUser user, String description) {
    return keyNamed(user, description).getKey();
  }

  private static String idOf(CedarUser user, String description) {
    return keyNamed(user, description).getId();
  }

  private static CedarUserApiKey keyNamed(CedarUser user, String description) {
    return user.getApiKeys().stream()
        .filter(key -> description.equals(key.getDescription()))
        .findFirst()
        .orElseThrow(() -> new AssertionError("No key described as " + description));
  }
}
