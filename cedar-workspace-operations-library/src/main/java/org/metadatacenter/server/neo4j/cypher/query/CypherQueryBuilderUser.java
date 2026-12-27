package org.metadatacenter.server.neo4j.cypher.query;

import org.metadatacenter.server.neo4j.cypher.NodeProperty;

import java.util.List;

public class CypherQueryBuilderUser extends AbstractCypherQueryBuilder {

  public static String createUser() {
    return "" +
        " CREATE (user:<COMPOSEDLABEL.USER> {" +
        buildCreateAssignment(NodeProperty.ID) + "," +
        buildCreateAssignment(NodeProperty.NAME) + "," +
        buildCreateAssignment(NodeProperty.NAME_LOWER) + "," +
        buildCreateAssignment(NodeProperty.FIRST_NAME) + "," +
        buildCreateAssignment(NodeProperty.LAST_NAME) + "," +
        buildCreateAssignment(NodeProperty.EMAIL) + "," +
        buildCreateAssignment(NodeProperty.CREATED_ON) + "," +
        buildCreateAssignment(NodeProperty.CREATED_ON_TS) + "," +
        buildCreateAssignment(NodeProperty.LAST_UPDATED_ON) + "," +
        buildCreateAssignment(NodeProperty.LAST_UPDATED_ON_TS) + "," +
        buildCreateAssignment(NodeProperty.API_KEYS) + "," +
        buildCreateAssignment(NodeProperty.API_KEY_MAP) + "," +
        buildCreateAssignment(NodeProperty.ROLES) + "," +
        buildCreateAssignment(NodeProperty.PERMISSIONS) + "," +
        buildCreateAssignment(NodeProperty.UI_PREFERENCES) + "," +
        buildCreateAssignment(NodeProperty.RESOURCE_TYPE) +
        " })" +
        " RETURN user";
  }

  /** Creates a user read back from an export, which, unlike a new user, may already have a home folder. */
  public static String importUser() {
    return createUser().replace(" })", "," + buildCreateAssignment(NodeProperty.HOME_FOLDER_ID) + " })");
  }

  public static String setUserHomeFolderId() {
    StringBuilder sb = new StringBuilder();
    sb.append(" MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.ID>}})");
    sb.append(buildSetter("user", NodeProperty.LAST_UPDATED_ON));
    sb.append(buildSetter("user", NodeProperty.LAST_UPDATED_ON_TS));
    sb.append(buildSetter("user", NodeProperty.HOME_FOLDER_ID));
    sb.append(" RETURN user");
    return sb.toString();
  }

  public static String replaceUserRolesAndPermissions() {
    StringBuilder sb = new StringBuilder();
    sb.append(" MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.ID>}})");
    sb.append(buildSetter("user", NodeProperty.LAST_UPDATED_ON));
    sb.append(buildSetter("user", NodeProperty.LAST_UPDATED_ON_TS));
    sb.append(buildSetter("user", NodeProperty.ROLES));
    sb.append(buildSetter("user", NodeProperty.PERMISSIONS));
    sb.append(" RETURN user");
    return sb.toString();
  }

  public static String findUsers() {
    return """
        MATCH (user:<LABEL.USER>)
        RETURN user
        ORDER BY user.<PROP.NAME_LOWER>
        """;
  }

  /**
   * The properties a user listing shows, which leave out the user's email address, credentials, roles and
   * preferences. A search adds the email address of a user whose name another match has too.
   */
  private static final List<NodeProperty> LISTED_PROPERTIES = List.of(
      NodeProperty.ID, NodeProperty.RESOURCE_TYPE, NodeProperty.NAME, NodeProperty.DESCRIPTION,
      NodeProperty.IDENTIFIER, NodeProperty.SOURCE_HASH, NodeProperty.FIRST_NAME, NodeProperty.LAST_NAME,
      NodeProperty.CREATED_ON, NodeProperty.CREATED_ON_TS, NodeProperty.LAST_UPDATED_ON, NodeProperty.LAST_UPDATED_ON_TS);

  /**
   * Holds for a user whose stored display name, or whose first and last name, contains the text, or has a word
   * beginning with each word of the text. The words can come in any order. The display name follows a
   * configurable template, and some screens show the first and last name instead. Accents are taken off the
   * name, as they are off the text. A name of plain ASCII has none to take off.
   */
  private static final String NAME_MATCHES_TEXT = """
      WHERE any(name IN [written IN [user.<PROP.NAME_LOWER>,
          toLower(coalesce(user.<PROP.FIRST_NAME>, '') + ' ' + coalesce(user.<PROP.LAST_NAME>, ''))] |
          CASE WHEN written =~ '[ -~]*' THEN written
            ELSE reduce(plain = '', c IN split(normalize(written, NFD), '') |
              CASE WHEN c =~ '\\\\pM' THEN plain ELSE plain + c END) END]
        WHERE name CONTAINS {<PH.NAME>}
          OR (size({<PH.NAME_WORDS>}) > 1 AND all(word IN {<PH.NAME_WORDS>}
            WHERE name STARTS WITH word OR any(before IN [' ', '-', "'"] WHERE name CONTAINS before + word))))
      """;

  /** One page of every user, ordered by identifier. */
  public static String findUserPage() {
    return """
        MATCH (user:<LABEL.USER>)
        WITH user ORDER BY user.<PROP.ID> SKIP $offset LIMIT $limit
        """ + " RETURN " + buildProjection("user", LISTED_PROPERTIES) + " ORDER BY user.<PROP.ID>";
  }

  /**
   * One page of the users whose name matches the text, ordered by name. A user whose display name another match
   * has too, on this page or any other, carries the email address, which is all that tells the two apart.
   */
  public static String findUserPageByName() {
    return " MATCH (user:<LABEL.USER>) " + NAME_MATCHES_TEXT + """
        WITH user.<PROP.NAME> AS name, collect(user) AS namesakes
        UNWIND namesakes AS user
        WITH user, CASE WHEN name IS NOT NULL AND size(namesakes) > 1 THEN user.<PROP.EMAIL> END AS email
        ORDER BY user.<PROP.NAME_LOWER>, user.<PROP.ID> SKIP $offset LIMIT $limit
        """ + " RETURN " + buildProjection("user", LISTED_PROPERTIES, "email")
        + " ORDER BY user.<PROP.NAME_LOWER>, user.<PROP.ID>";
  }

  public static String getCountByName() {
    return " MATCH (user:<LABEL.USER>) " + NAME_MATCHES_TEXT + " RETURN count(user)";
  }

  /**
   * Stamps the update time and returns the user, opening a change to that user's API keys. The SET
   * is what takes the node's write lock; a bare MATCH would return the same row and serialize
   * nothing, leaving the keys free to move before the change is written.
   */
  public static String touchAndReadUser() {
    StringBuilder sb = new StringBuilder();
    sb.append(" MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.ID>}})");
    sb.append(buildSetter("user", NodeProperty.LAST_UPDATED_ON));
    sb.append(buildSetter("user", NodeProperty.LAST_UPDATED_ON_TS));
    sb.append(" RETURN user");
    return sb.toString();
  }

  /**
   * Takes the user node's write lock without changing its value, then returns the state protected by
   * that lock. Profile patches are computed in Java, so their read must be serialized with the write
   * or two patches can both be derived from the same preferences snapshot.
   */
  public static String lockAndReadUserProfile() {
    return """
        MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.ID>}})
        SET user.<PROP.UI_PREFERENCES> = user.<PROP.UI_PREFERENCES>
        RETURN user
        """;
  }

  /** Writes profile preferences and timestamps, leaving credentials and authorization state alone. */
  public static String updateUserProfile() {
    StringBuilder sb = new StringBuilder();
    sb.append(" MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.ID>}})");
    sb.append(buildSetter("user", NodeProperty.LAST_UPDATED_ON));
    sb.append(buildSetter("user", NodeProperty.LAST_UPDATED_ON_TS));
    sb.append(buildSetter("user", NodeProperty.UI_PREFERENCES));
    sb.append(" RETURN user");
    return sb.toString();
  }

  /**
   * Writes the API key properties and nothing else, so a credential change cannot write an older
   * copy of the profile or authorization fields back over a concurrent change.
   */
  public static String updateUserApiKeys() {
    StringBuilder sb = new StringBuilder();
    sb.append(" MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.ID>}})");
    sb.append(buildSetter("user", NodeProperty.API_KEYS));
    sb.append(buildSetter("user", NodeProperty.API_KEY_MAP));
    sb.append(" RETURN user");
    return sb.toString();
  }

  public static String getUserById() {
    return """
        MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.ID>}})
        RETURN user
        """;
  }

  public static String addUserToGroup() {
    return """
        MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.USER_ID>}})
        MATCH (group:<LABEL.GROUP> {<PROP.ID>:{<PH.GROUP_ID>}})
        MERGE (user)-[membership:<REL.MEMBEROF>]->(group)
        ON CREATE SET group._cedarMembershipRevision =
          coalesce(group._cedarMembershipRevision, 1) + 1
        RETURN user
        """;
  }

  public static String getUserByApiKey() {
    return """
        MATCH (user:<LABEL.USER>)
        WHERE {<PH.API_KEY>} IN user.<PROP.API_KEYS>
        RETURN user
        """;
  }

  public static String userExists() {
    return """
        MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.ID>}})
        RETURN COUNT(user) = 1
        """;
  }

  public static String getTotalCount() {
    return """
        MATCH (user:<LABEL.USER>)
        RETURN count(user)
        """;
  }
}
