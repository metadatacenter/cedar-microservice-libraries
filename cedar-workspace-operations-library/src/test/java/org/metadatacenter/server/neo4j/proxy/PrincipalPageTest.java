package org.metadatacenter.server.neo4j.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.model.folderserver.basic.FolderServerGroup;
import org.metadatacenter.model.folderserver.basic.FolderServerUser;
import org.metadatacenter.model.folderserver.extract.FolderServerUserExtract;
import org.metadatacenter.server.ResourcePage;
import org.metadatacenter.server.neo4j.ScratchNeo4j;
import org.metadatacenter.util.json.JsonMapper;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** The paged user and group listings, and the search for users by name, against a real graph. */
@Tag("integration")
class PrincipalPageTest {

  private static final String USERS = "https://metadatacenter.org/users/";
  private static final String GROUPS = "https://repo.metadatacenter.orgx/groups/";

  private static Driver driver;
  private static Neo4JProxyUser users;
  private static Neo4JProxyGroup groups;

  @BeforeAll
  static void fillGraph() throws Exception {
    ScratchNeo4j.blank();
    driver = GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none());
    var proxies = mock(Neo4JProxies.class);
    var driverField = Neo4JProxies.class.getDeclaredField("driver");
    driverField.setAccessible(true);
    driverField.set(proxies, driver);
    var config = mock(CedarConfig.class);
    users = new Neo4JProxyUser(proxies, config);
    groups = new Neo4JProxyGroup(proxies, config);
    // Identifiers run against the names, so an order by one cannot pass for an order by the other.
    addUser("09", "Ada", "Lovelace", "Ada Lovelace");
    addUser("08", "ada", "Zimmer", "ada Zimmer");
    addUser("07", "Grace", "Hopper", "Grace Hopper");
    addUser("06", "Émile", "Borel", "Émile Borel");
    addUser("05", "Conan", "O'Brien", "Conan O'Brien");
    addUser("04", "Percy", "100% \"Real\" \\ $name .*", "Percy 100% \"Real\" \\ $name .*");
    // The display name follows a configurable template, so it can hold neither name in this order.
    addUser("03", "Rosalind", "Franklin", "Franklin, R.");
    addUser("02", null, null, "only@example.org");
    addUser("01", "Barbara", "Liskov", "Barbara Liskov");
    for (int i = 0; i < 5; i++) {
      run("CREATE (:Group {_id:$id, resourceType:'group', schema_name:$name, schema_name_lower:toLower($name),"
          + " schema_description:'Described', pav_createdOn:'2026-01-02T03:04:05-08:00', createdOnTS:1767351845,"
          + " pav_createdBy:$by, oslc_modifiedBy:$by, _cedarRevision:3})",
          Map.of("id", GROUPS + i, "name", "Group " + (9 - i), "by", USERS + "09"));
    }
    run("MATCH (g:Group {_id:$id}) SET g.specialGroup = 'EVERYBODY'", Map.of("id", GROUPS + 2));
  }

  @AfterAll
  static void closeDriver() {
    driver.close();
  }

  private static void addUser(String key, String firstName, String lastName, String name) {
    Map<String, Object> parameters = new HashMap<>();
    parameters.put("id", USERS + key);
    parameters.put("first", firstName);
    parameters.put("last", lastName);
    parameters.put("name", name);
    parameters.put("lower", name.toLowerCase(Locale.ROOT));
    run("CREATE (:User {_id:$id, resourceType:'user', firstName:$first, lastName:$last, schema_name:$name,"
        + " schema_name_lower:$lower, email:$id + '@example.org', pav_createdOn:'2026-01-02T03:04:05-08:00',"
        + " createdOnTS:1767351845, pav_lastUpdatedOn:'2026-01-03T03:04:05-08:00', lastUpdatedOnTS:1767438245,"
        + " apiKeys:['secret-' + $id], apiKeyMap:'{}', roles:['templateCreator'], permissions:['permission_x'],"
        + " uiPreferences:'{}', homeFolderId:'home'})", parameters);
  }

  private static void run(String cypher, Map<String, Object> parameters) {
    try (var session = driver.session()) {
      session.run(cypher, parameters).consume();
    }
  }

  private static List<String> keys(ResourcePage<FolderServerUser> page) {
    return page.resources().stream().map(user -> user.getId().substring(USERS.length())).toList();
  }

  private static JsonNode listed(FolderServerUser user) {
    return JsonMapper.STRICT_MAPPER.valueToTree(FolderServerUserExtract.fromFolderServerUser(user));
  }

  @Test
  void userPagesHoldEveryUserOnceInIdentifierOrderAndShowWhatTheCompleteReadShows() {
    List<FolderServerUser> paged = new ArrayList<>();
    for (int offset = 0; offset < 9; offset += 4) {
      ResourcePage<FolderServerUser> page = users.findUserPage(4, offset);
      assertEquals(9, page.totalCount());
      paged.addAll(page.resources());
    }
    // The complete read holds the email address, which the pages leave out.
    List<JsonNode> complete = users.findUsers().stream().sorted(Comparator.comparing(FolderServerUser::getId))
        .peek(user -> user.setEmail(null)).map(PrincipalPageTest::listed).toList();
    assertEquals(complete, paged.stream().map(PrincipalPageTest::listed).toList());
    assertEquals(new ResourcePage<>(List.of(), 9), users.findUserPage(500, Integer.MAX_VALUE));
  }

  @Test
  void aListedUserWhoseNameIsTheirsAloneCarriesNoEmailAddress() {
    assertTrue(users.findUsers().stream().allMatch(user -> user.getEmail().endsWith("@example.org")));
    List<FolderServerUser> pages = new ArrayList<>(users.findUserPage(500, 0).resources());
    pages.addAll(users.findUserPageByName("a", 500, 0).resources());
    for (FolderServerUser user : pages) {
      assertEquals(null, user.getEmail());
      JsonNode listed = listed(user);
      assertFalse(listed.has("email"), listed.toString());
      assertTrue(listed.has("firstName") && listed.has("lastName") && listed.has("schema:name"), listed.toString());
    }
  }

  @Test
  void aSearchTellsUsersOfTheSameNameApartByEmailAddress() {
    Map<String, String> others = Map.of("13", "Kim Lee", "12", "Kim Lee", "11", "kim lee", "10", "Kim Leeson");
    try {
      others.forEach((key, name) -> addUser(key, "Kim", name.substring(4), name));
      Map<String, String> emails = new HashMap<>();
      // One user to a page, so that no namesake is on the page of the other.
      for (int offset = 0; offset < 4; offset++) {
        ResourcePage<FolderServerUser> page = users.findUserPageByName("kim le", 1, offset);
        assertEquals(4, page.totalCount());
        JsonNode listed = listed(page.resources().getFirst());
        emails.put(keys(page).getFirst(), listed.path("email").asText(""));
      }
      assertEquals(Map.of("13", USERS + "13@example.org", "12", USERS + "12@example.org", "11", "", "10", ""), emails);
      // The complete listing answers no search, so it gives nobody's address.
      assertTrue(users.findUserPage(500, 0).resources().stream().allMatch(user -> user.getEmail() == null));
    } finally {
      others.keySet().forEach(key -> run("MATCH (u:User {_id:$id}) DELETE u", Map.of("id", USERS + key)));
    }
  }

  @Test
  void userPagesReadNoCredentialsRolesOrHomeFolder() {
    assertEquals(List.of("secret-" + USERS + "01"),
        users.findUsers().stream().filter(user -> user.getId().endsWith("01")).findFirst().orElseThrow().getApiKeys());
    for (FolderServerUser user : users.findUserPage(500, 0).resources()) {
      assertTrue(user.getApiKeys().isEmpty() && user.getRoles().isEmpty() && user.getPermissions().isEmpty());
      assertEquals(null, user.getHomeFolderId());
    }
  }

  @Test
  void groupPagesHoldEveryGroupOnceInIdentifierOrderAndShowWhatTheCompleteReadShows() {
    List<FolderServerGroup> paged = new ArrayList<>();
    for (int offset = 0; offset < 5; offset += 2) {
      ResourcePage<FolderServerGroup> page = groups.findGroupPage(2, offset);
      assertEquals(5, page.totalCount());
      paged.addAll(page.resources());
    }
    List<JsonNode> complete = groups.findGroups().stream().sorted(Comparator.comparing(FolderServerGroup::getId))
        .map(group -> (JsonNode) JsonMapper.STRICT_MAPPER.valueToTree(group)).toList();
    assertEquals(complete, paged.stream().map(group -> JsonMapper.STRICT_MAPPER.valueToTree(group)).toList());
    assertNotNull(paged.get(2).getSpecialGroup());
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
      "ADA|09,08", "a l|09,01", "émile|06", "ÉMILE|06", "emile|06", "EMILE B|06", "e\u0301mile|06", "ädä|09,08",
      "borél|06", "o'b|05", "100%|04", "\"real\"|04", "\\|04", "$name|04",
      ".*|04", "only@example.org|02", "franklin, r|03", "rosalind fr|03",
      // The words of a name in another order, each from its beginning.
      "lovelace ada|09", "love ad|09", "hopper, grace|07", "borel emile|06", "o'brien con|05", "brien conan|05",
      "fr ros|03", "l a|09"})
  void aSearchFindsTheTextInEitherFormOfTheNameWhateverItsCaseOrAccents(String text, String expected) {
    ResourcePage<FolderServerUser> found = users.findUserPageByName(text, 100, 0);
    assertEquals(List.of(expected.split(",")), keys(found));
    assertEquals(found.resources().size(), found.totalCount());
  }

  @ParameterizedTest
  @CsvSource({"nobody", "_", "\u0301", "a%e", "user-09@example.org", "secret", "ovelace ada", "ada hopper", "ada ada x"})
  void aSearchMatchesNoPatternAndNoOtherProperty(String text) {
    assertEquals(new ResourcePage<>(List.of(), 0), users.findUserPageByName(text, 100, 0));
  }

  @Test
  void aSearchPagesItsMatchesByNameAndCountsThemAll() {
    List<String> paged = new ArrayList<>();
    for (int offset = 0; offset < 9; offset += 3) {
      ResourcePage<FolderServerUser> page = users.findUserPageByName("a", 3, offset);
      assertEquals(8, page.totalCount());
      paged.addAll(keys(page));
    }
    assertEquals(List.of("09", "08", "01", "05", "03", "07", "02", "04"), paged);
  }

  @Test
  void aFailedReadIsReportedRatherThanAnsweredAsAnEmptyPage() {
    assertThrows(RuntimeException.class, () -> users.findUserPage(-1, 0));
    assertThrows(RuntimeException.class, () -> users.findUserPageByName("ada", -1, 0));
    assertThrows(RuntimeException.class, () -> groups.findGroupPage(-1, 0));
  }
}
