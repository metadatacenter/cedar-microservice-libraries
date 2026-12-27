package org.metadatacenter.server.neo4j.cypher.query;

import org.metadatacenter.server.neo4j.cypher.NodeProperty;

import java.util.List;
import java.util.Map;

public class CypherQueryBuilderGroup extends AbstractCypherQueryBuilder {

  public static String createGroup() {
    StringBuilder sb = new StringBuilder();
    sb.append(" CREATE (group:<COMPOSEDLABEL.GROUP> {");

    sb.append(buildCreateAssignment(NodeProperty.ID)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.NAME)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.NAME_LOWER)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.DESCRIPTION)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.CREATED_BY)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.CREATED_ON)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.CREATED_ON_TS)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.LAST_UPDATED_BY)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.LAST_UPDATED_ON)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.LAST_UPDATED_ON_TS)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.SPECIAL_GROUP)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.RESOURCE_TYPE)).append(",");
    sb.append("_cedarMembershipRevision:1,");
    sb.append("_cedarRevision:1");
    sb.append("})");

    sb.append(" RETURN group");
    return sb.toString();
  }

  public static String createGroupWithAdministrator() {
    StringBuilder sb = new StringBuilder();
    sb.append(" CREATE (group:<COMPOSEDLABEL.GROUP> {");

    sb.append(buildCreateAssignment(NodeProperty.ID)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.NAME)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.NAME_LOWER)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.DESCRIPTION)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.CREATED_BY)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.CREATED_ON)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.CREATED_ON_TS)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.LAST_UPDATED_BY)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.LAST_UPDATED_ON)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.LAST_UPDATED_ON_TS)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.SPECIAL_GROUP)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.RESOURCE_TYPE)).append(",");
    sb.append("_cedarMembershipRevision:1,");
    sb.append("_cedarRevision:1");
    sb.append("})");

    sb.append(" WITH group");

    sb.append(" MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.USER_ID>}})");

    sb.append(" MERGE (user)-[:<REL.ADMINISTERS>]->(group)");
    sb.append(" MERGE (user)-[:<REL.MEMBEROF>]->(group)");

    sb.append(" RETURN group");
    return sb.toString();
  }

  public static String findGroups() {
    return "" +
        " MATCH (group:<LABEL.GROUP>)" +
        " RETURN group" +
        " ORDER BY group.<PROP.NAME_LOWER>";
  }

  /** The properties a group listing shows. */
  private static final List<NodeProperty> LISTED_PROPERTIES = List.of(
      NodeProperty.ID, NodeProperty.RESOURCE_TYPE, NodeProperty.NAME, NodeProperty.DESCRIPTION,
      NodeProperty.IDENTIFIER, NodeProperty.SOURCE_HASH, NodeProperty.SPECIAL_GROUP, NodeProperty.CREATED_BY,
      NodeProperty.CREATED_ON, NodeProperty.CREATED_ON_TS, NodeProperty.LAST_UPDATED_BY,
      NodeProperty.LAST_UPDATED_ON, NodeProperty.LAST_UPDATED_ON_TS);

  /** One page of every group, ordered by identifier. */
  public static String findGroupPage() {
    return """
        MATCH (group:<LABEL.GROUP>)
        WITH group ORDER BY group.<PROP.ID> SKIP $offset LIMIT $limit
        """ + " RETURN " + buildProjection("group", LISTED_PROPERTIES) + " ORDER BY group.<PROP.ID>";
  }

  public static String updateGroupById(Map<NodeProperty, String> updateFields) {
    StringBuilder sb = new StringBuilder();
    sb.append(" MATCH (group:<LABEL.GROUP> {<PROP.ID>:{<PH.ID>}})");
    sb.append(buildSetter("group", NodeProperty.LAST_UPDATED_BY));
    sb.append(buildSetter("group", NodeProperty.LAST_UPDATED_ON));
    sb.append(buildSetter("group", NodeProperty.LAST_UPDATED_ON_TS));
    for (NodeProperty property : updateFields.keySet()) {
      sb.append(buildSetter("group", property));
    }
    sb.append(" SET group._cedarRevision = coalesce(group._cedarRevision, 1) + 1");
    sb.append(" RETURN group AS resource, group._cedarRevision AS revision");
    return sb.toString();
  }

  public static String deleteGroupById() {
    return "" +
        " MATCH (group:<LABEL.GROUP> {<PROP.ID>:{<PH.ID>}})" +
        " DETACH DELETE group" +
        " RETURN true AS deleted";
  }

  public static String getVersionedGroupById() {
    return " MATCH (group:<LABEL.GROUP> {<PROP.ID>:{<PH.ID>}})"
        + " RETURN group AS resource, coalesce(group._cedarRevision, 1) AS revision";
  }

  /**
   * Takes the group's write lock for the rest of the transaction and returns its revision.
   * <p>
   * The lock comes from a constant write, for the reason
   * {@link CypherQueryBuilderCategory#lockCategoryRevision()} gives: a delete would otherwise
   * deadlock with every writer queued behind it.
   */
  public static String lockGroupRevision() {
    return " MATCH (group:<LABEL.GROUP> {<PROP.ID>:{<PH.ID>}})"
        + " SET group._cedarLock = true"
        + " REMOVE group._cedarLock"
        + " SET group._cedarRevision = coalesce(group._cedarRevision, 1)"
        + " RETURN group._cedarRevision AS revision";
  }

  /**
   * Reads membership and its validator in one statement. Typed existence checks avoid
   * dereferencing a relationship's type after a concurrent group deletion removes it.
   */
  public static String getVersionedGroupUsers() {
    return """
        MATCH (group:<LABEL.GROUP> {<PROP.ID>:{<PH.ID>}})
        OPTIONAL MATCH (user:<LABEL.USER>)-[:<REL.MEMBEROF>|<REL.ADMINISTERS>]->(group)
        WITH DISTINCT group, user
        RETURN coalesce(group._cedarMembershipRevision, 1) AS revision,
               user AS user,
               EXISTS { MATCH (user)-[:<REL.ADMINISTERS>]->(group) } AS administrator,
               EXISTS { MATCH (user)-[:<REL.MEMBEROF>]->(group) } AS member
        ORDER BY user.<PROP.ID>
        """;
  }

  /** Group existence and the caller's two relationships in one read, without reading a roster. */
  public static String getCallerMembership() {
    return """
        MATCH (group:<LABEL.GROUP> {<PROP.ID>:{<PH.ID>}})
        RETURN EXISTS {
          MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.USER_ID>}})-[:<REL.MEMBEROF>]->(group)
        } AS member,
        EXISTS {
          MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.USER_ID>}})-[:<REL.ADMINISTERS>]->(group)
        } AS administrator
        """;
  }

  /** The groups the caller has either relationship to, each once, without reading a roster. */
  public static String getCallerGroups() {
    return """
        MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.USER_ID>}})-[:<REL.MEMBEROF>|<REL.ADMINISTERS>]->(group:<LABEL.GROUP>)
        WITH DISTINCT user, group
        RETURN group.<PROP.ID> AS id,
               EXISTS { MATCH (user)-[:<REL.MEMBEROF>]->(group) } AS member,
               EXISTS { MATCH (user)-[:<REL.ADMINISTERS>]->(group) } AS administrator
        ORDER BY group.<PROP.ID>
        """;
  }

  /** The names of the group's administrators, without their identifiers or email addresses. */
  public static String getGroupAdministrators() {
    return """
        MATCH (user:<LABEL.USER>)-[:<REL.ADMINISTERS>]->(group:<LABEL.GROUP> {<PROP.ID>:{<PH.ID>}})
        WITH DISTINCT user
        RETURN user.<PROP.FIRST_NAME> AS firstName, user.<PROP.LAST_NAME> AS lastName
        ORDER BY firstName, lastName, user.<PROP.ID>
        """;
  }

  /** Ends one user's membership and advances the revision, once the caller has locked the group. */
  public static String endMembership() {
    return """
        MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.USER_ID>}})
              -[membership:<REL.MEMBEROF>]->(group:<LABEL.GROUP> {<PROP.ID>:{<PH.ID>}})
        DELETE membership
        WITH DISTINCT group
        SET group._cedarMembershipRevision = coalesce(group._cedarMembershipRevision, 1) + 1
        RETURN group._cedarMembershipRevision AS revision
        """;
  }

  /** Acquires the aggregate lock and returns the revision that must still match If-Match. */
  public static String lockGroupMembership() {
    return """
        MATCH (group:<LABEL.GROUP> {<PROP.ID>:{<PH.ID>}})
        SET group.<PROP.ID> = group.<PROP.ID>
        RETURN coalesce(group._cedarMembershipRevision, 1) AS revision
        """;
  }

  /**
   * Replaces both membership relation families after the caller has locked the group. All named
   * users are matched before any old relation is deleted, so a disappearing user changes nothing.
   * The result rows are the exact post-image paired with the incremented aggregate revision.
   */
  public static String replaceGroupUsers() {
    return """
        MATCH (group:<LABEL.GROUP> {<PROP.ID>:{<PH.ID>}})
        MATCH (requestedUser:<LABEL.USER>)
        WHERE requestedUser.<PROP.ID> IN {<PH.USER_ID_LIST>}
        WITH group, collect(requestedUser) AS requestedUsers
        WHERE size(requestedUsers) = size({<PH.USER_ID_LIST>})
        OPTIONAL MATCH (oldUser:<LABEL.USER>)-[oldRelation:<REL.MEMBEROF>|<REL.ADMINISTERS>]->(group)
        DELETE oldRelation
        WITH DISTINCT group, requestedUsers
        FOREACH (user IN [candidate IN requestedUsers
                          WHERE candidate.<PROP.ID> IN {<PH.ADMINISTRATOR_ID_LIST>}] |
          MERGE (user)-[:<REL.ADMINISTERS>]->(group))
        FOREACH (user IN [candidate IN requestedUsers
                          WHERE candidate.<PROP.ID> IN {<PH.MEMBER_ID_LIST>}] |
          MERGE (user)-[:<REL.MEMBEROF>]->(group))
        SET group._cedarMembershipRevision = {<PH.CURRENT_REVISION>} + 1
        WITH group
        OPTIONAL MATCH (user:<LABEL.USER>)-[:<REL.MEMBEROF>|<REL.ADMINISTERS>]->(group)
        WITH DISTINCT group, user
        RETURN group._cedarMembershipRevision AS revision,
               user AS user,
               EXISTS { MATCH (user)-[:<REL.ADMINISTERS>]->(group) } AS administrator,
               EXISTS { MATCH (user)-[:<REL.MEMBEROF>]->(group) } AS member
        ORDER BY user.<PROP.ID>
        """;
  }

  public static String getGroupBySpecialValue() {
    return "" +
        " MATCH (group:<LABEL.GROUP> {<PROP.SPECIAL_GROUP>:{<PH.SPECIAL_GROUP>}})" +
        " RETURN group";
  }

  public static String getGroupById() {
    return "" +
        " MATCH (group:<LABEL.GROUP> {<PROP.ID>:{<PH.ID>}})" +
        " RETURN group";
  }

  /**
   * Matches on NAME_LOWER, not NAME: group names are unique without regard to case. Every group node
   * carries NAME_LOWER and group listings order by it, so matching the cased NAME here let "Curators"
   * and "curators" both pass the uniqueness check and coexist.
   */
  public static String getGroupByName() {
    return "" +
        " MATCH (group:<LABEL.GROUP> {<PROP.NAME_LOWER>:{<PH.NAME>}})" +
        " RETURN group";
  }

  public static String updateCategoryById(Map<NodeProperty, String> updateFields) {
    StringBuilder sb = new StringBuilder();
    sb.append(" MATCH (category:<LABEL.CATEGORY> {<PROP.ID>:{<PH.ID>}})");
    sb.append(buildSetter("category", NodeProperty.LAST_UPDATED_BY));
    sb.append(buildSetter("category", NodeProperty.LAST_UPDATED_ON));
    sb.append(buildSetter("category", NodeProperty.LAST_UPDATED_ON_TS));
    for (NodeProperty property : updateFields.keySet()) {
      sb.append(buildSetter("category", property));
    }
    sb.append(" SET category._cedarRevision = coalesce(category._cedarRevision, 1) + 1");
    sb.append(" RETURN category AS resource, category._cedarRevision AS revision");
    return sb.toString();
  }

  public static String getGroupsByMemberUserId() {
    return "" +
        " MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.USER_ID>}})" +
        " MATCH (user)-[:<REL.MEMBEROF>]->(group:<LABEL.GROUP>)" +
        " RETURN group";
  }

  public static String getGroupsByAdministratorUserId() {
    return "" +
        " MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.USER_ID>}})" +
        " MATCH (user)-[:<REL.ADMINISTERS>]->(group:<LABEL.GROUP>)" +
        " RETURN group";
  }

  public static String getTotalCount() {
    return "" +
        " MATCH (group:<LABEL.GROUP>)" +
        " RETURN count(group)";
  }
}
