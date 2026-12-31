package org.metadatacenter.server.neo4j.cypher.query;

import org.metadatacenter.model.request.ModifiedDateRange;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.RelationLabel;
import org.metadatacenter.server.neo4j.NodeLabel;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;

import java.util.List;

public class CypherQueryBuilderResource extends AbstractCypherQueryBuilder {

  /**
   * Finds the resources in Shared with Me as `resource`. They are the ones the user or one of their groups
   * has a role on, and the ones the user owns inside a folder they cannot open. A role held through the
   * Everybody group does not count, since Shared with Everyone lists what everybody may read. A resource
   * given to the user in their own right as well is in both listings. Someone who is made the
   * owner of an item in another person's folder would otherwise find it in no listing, since it is
   * neither in their Home nor shared with them any more. What they own in a folder they can open is
   * reached through that folder, and is left out.
   */
  private static String matchSharedWithMe() {
    return " MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.USER_ID>}})" +
        " CALL { WITH user" +
        " MATCH (user)-[:<REL.MEMBEROF>*0..1]->(principal)-[:" + getResourceRoleRelationLabels() + "]->(resource)" +
        " WHERE resource.<PROP.OWNED_BY> <> user.<PROP.ID>" +
        " AND NOT " + isEverybodyGroup("principal") +
        " RETURN resource" +
        " UNION WITH user " + matchOwnedElsewhere() +
        " RETURN resource }" +
        " WITH DISTINCT resource";
  }

  /** Finds what `user` owns inside a folder they cannot open, as `resource`. */
  private static String matchOwnedElsewhere() {
    return " MATCH (user)-[:<REL.OWNS>]->(resource)<-[:<REL.CONTAINS>]-(container)" +
        " WHERE container.<PROP.OWNED_BY> <> user.<PROP.ID>" +
        " AND resource.<PROP.IS_USER_HOME> IS NULL" +
        " AND NOT " + getResourcePermissionConditions("", "container");
  }

  /**
   * The identifiers of what the user owns inside folders they cannot open, with what they own below it.
   * The search index records who owns a resource and not whether its owner can open the folder it is in,
   * so a search of Shared with Me takes these from the graph.
   */
  public static String getOwnedElsewhereIdsQuery() {
    return " MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.USER_ID>}})" + matchOwnedElsewhere() +
        " MATCH (resource)-[:<REL.CONTAINS>*0..]->(owned)" +
        " WHERE owned.<PROP.OWNED_BY> = user.<PROP.ID>" +
        " RETURN DISTINCT owned.<PROP.ID> LIMIT $limit";
  }

  /**
   * The identifiers of what the user owns directly inside folders they cannot open (without flattening
   * descendants of folders they own there), matching the root browsing view of Shared with Me.
   */
  public static String getOwnedElsewhereRootIdsQuery() {
    return " MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.USER_ID>}})" + matchOwnedElsewhere() +
        " RETURN DISTINCT resource.<PROP.ID> LIMIT $limit";
  }

  public static String getSharedWithMeLookupQuery(ResourceVersionFilter version,
                                                  ResourcePublicationStatusFilter publicationStatus,
                                                  List<String> sortList) {
    return getSharedWithMeLookupQuery(version, publicationStatus, sortList, ModifiedDateRange.ALL);
  }

  public static String getSharedWithMeLookupQuery(ResourceVersionFilter version,
                                                  ResourcePublicationStatusFilter publicationStatus,
                                                  List<String> sortList, ModifiedDateRange modified) {
    return matchSharedWithMe() + sharedWithMeConditions(version, publicationStatus, modified) +
        " RETURN DISTINCT(resource)" +
        " ORDER BY " + getOrderByExpression("resource", sortList) +
        ", resource.<PROP.VERSION> DESC" +
        ", resource.<PROP.ID>" +
        " SKIP $offset" +
        " LIMIT $limit";
  }

  public static String getSharedWithMeCountQuery(ResourceVersionFilter version,
                                                 ResourcePublicationStatusFilter publicationStatus) {
    return getSharedWithMeCountQuery(version, publicationStatus, ModifiedDateRange.ALL);
  }

  public static String getSharedWithMeCountQuery(ResourceVersionFilter version,
                                                 ResourcePublicationStatusFilter publicationStatus, ModifiedDateRange modified) {
    return matchSharedWithMe() + sharedWithMeConditions(version, publicationStatus, modified) +
        " RETURN count(DISTINCT resource)";
  }

  private static String sharedWithMeConditions(ResourceVersionFilter version,
                                               ResourcePublicationStatusFilter publicationStatus, ModifiedDateRange modified) {
    StringBuilder sb = new StringBuilder();
    sb.append(" WHERE resource.<PROP.RESOURCE_TYPE> in $resourceTypeList")
        .append(ModifiedDateConditions.and("resource", modified))
        .append(" AND resource.<PROP.IS_USER_HOME> IS NULL ");
    if (version != null && version != ResourceVersionFilter.ALL) {
      sb.append(getVersionConditions(version, " AND ", "resource"));
    }
    if (publicationStatus != null && publicationStatus != ResourcePublicationStatusFilter.ALL) {
      sb.append(getPublicationStatusConditions(" AND ", "resource"));
    }
    return sb.toString();
  }

  public static String getAllLookupQuery(ResourceVersionFilter version,
                                         ResourcePublicationStatusFilter publicationStatus, List<String> sortList,
                                         boolean addPermissionConditions) {
    return getAllLookupQuery(version, publicationStatus, sortList, addPermissionConditions, ModifiedDateRange.ALL);
  }

  public static String getAllLookupQuery(ResourceVersionFilter version,
                                         ResourcePublicationStatusFilter publicationStatus, List<String> sortList,
                                         boolean addPermissionConditions, ModifiedDateRange modified) {
    StringBuilder sb = new StringBuilder();
    if (addPermissionConditions) {
      // Walk down from the caller once, so the cost follows what the caller can reach. Testing every
      // resource in the store against a path from the caller made the cost follow the size of the store:
      // in production this listing ran for up to 81 minutes.
      sb.append(" MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.USER_ID>}})");
      sb.append(" CALL { WITH user");
      sb.append(" MATCH ").append(getUserToResourceRelationWithContains(RelationLabel.OWNS, "resource:<LABEL.RESOURCE>"));
      sb.append(" RETURN resource");
      sb.append(" UNION WITH user");
      sb.append(" MATCH ").append(getUserToResourceRelationThroughGroupWithContains(getResourceRoleRelationLabels(),
          "resource:<LABEL.RESOURCE>"));
      sb.append(" RETURN resource }");
      sb.append(" WITH resource");
    } else {
      sb.append(" MATCH (resource:<LABEL.RESOURCE>)");
    }
    sb.append(" WHERE resource.<PROP.RESOURCE_TYPE> in $resourceTypeList" + ModifiedDateConditions.and("resource", modified));
    sb.append(" AND resource.<PROP.IS_USER_HOME> IS NULL ");
    if (version != null && version != ResourceVersionFilter.ALL) {
      sb.append(getVersionConditions(version, " AND ", "resource"));
    }
    if (publicationStatus != null && publicationStatus != ResourcePublicationStatusFilter.ALL) {
      sb.append(getPublicationStatusConditions(" AND ", "resource"));
    }
    sb.append(" RETURN resource");
    sb.append(" ORDER BY ").append(getOrderByExpression("resource", sortList));
    sb.append(", resource.<PROP.ID>");
    sb.append(" SKIP $offset");
    sb.append(" LIMIT $limit");
    return sb.toString();
  }

  public static String getAllCountQuery(ResourceVersionFilter version,
                                        ResourcePublicationStatusFilter publicationStatus,
                                        boolean addPermissionConditions) {
    return getAllCountQuery(version, publicationStatus, addPermissionConditions, ModifiedDateRange.ALL);
  }

  public static String getAllCountQuery(ResourceVersionFilter version,
                                        ResourcePublicationStatusFilter publicationStatus,
                                        boolean addPermissionConditions, ModifiedDateRange modified) {
    StringBuilder sb = new StringBuilder();

    if (addPermissionConditions) {
      sb.append(" MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.USER_ID>}})");
      sb.append(" RETURN COUNT {");
      sb.append(" MATCH ").append(getUserToResourceRelationWithContains(RelationLabel.OWNS, "resource"));
      sb.append(" WHERE resource.<PROP.RESOURCE_TYPE> in $resourceTypeList" + ModifiedDateConditions.and("resource", modified));
      sb.append(" AND resource.<PROP.IS_USER_HOME> IS NULL ");
      if (version != null && version != ResourceVersionFilter.ALL) {
        sb.append(getVersionConditions(version, " AND ", "resource"));
      }
      if (publicationStatus != null && publicationStatus != ResourcePublicationStatusFilter.ALL) {
        sb.append(getPublicationStatusConditions(" AND ", "resource"));
      }
      sb.append(" RETURN resource");

      sb.append(" UNION");

      sb.append(" MATCH ").append(getUserToResourceRelationThroughGroupWithContains(
          getResourceRoleRelationLabels(), "resource"));
      sb.append(" WHERE resource.<PROP.RESOURCE_TYPE> in $resourceTypeList" + ModifiedDateConditions.and("resource", modified));
      sb.append(" AND resource.<PROP.IS_USER_HOME> IS NULL ");
      if (version != null && version != ResourceVersionFilter.ALL) {
        sb.append(getVersionConditions(version, " AND ", "resource"));
      }
      if (publicationStatus != null && publicationStatus != ResourcePublicationStatusFilter.ALL) {
        sb.append(getPublicationStatusConditions(" AND ", "resource"));
      }
      sb.append(" RETURN resource");
      sb.append("}");
    } else {
      sb.append(" RETURN COUNT {");
      sb.append(" MATCH (resource:<LABEL.RESOURCE>)");
      sb.append(" WHERE resource.<PROP.RESOURCE_TYPE> in $resourceTypeList" + ModifiedDateConditions.and("resource", modified));
      sb.append(" AND resource.<PROP.IS_USER_HOME> IS NULL ");
      if (version != null && version != ResourceVersionFilter.ALL) {
        sb.append(getVersionConditions(version, " AND ", "resource"));
      }
      if (publicationStatus != null && publicationStatus != ResourcePublicationStatusFilter.ALL) {
        sb.append(getPublicationStatusConditions(" AND ", "resource"));
      }
      sb.append(" RETURN resource");
      sb.append("}");
    }

    return sb.toString();
  }

  public static String getSearchIsBasedOnLookupQuery(List<String> sortList, boolean addPermissionConditions) {
    return getSearchIsBasedOnLookupQuery(sortList, addPermissionConditions, ModifiedDateRange.ALL);
  }

  public static String getSearchIsBasedOnLookupQuery(List<String> sortList, boolean addPermissionConditions, ModifiedDateRange modified) {
    StringBuilder sb = new StringBuilder();
    if (addPermissionConditions) {
      sb.append(" MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.USER_ID>}})");
    }
    sb.append(" MATCH (resource:<LABEL.RESOURCE>)");
    sb.append(" WHERE resource.<PROP.RESOURCE_TYPE> in $resourceTypeList" + ModifiedDateConditions.and("resource", modified));
    sb.append(" AND (resource.<PROP.IS_BASED_ON> = {<PH.IS_BASED_ON>}) ");
    if (addPermissionConditions) {
      sb.append(getResourcePermissionConditions(" AND ", "resource"));
    }
    sb.append(" RETURN resource");
    sb.append(" ORDER BY ").append(getOrderByExpression("resource", sortList));
    sb.append(", resource.<PROP.ID>");
    sb.append(" SKIP $offset");
    sb.append(" LIMIT $limit");
    return sb.toString();
  }

  public static String getSearchIsBasedOnCountQuery(boolean addPermissionConditions) {
    return getSearchIsBasedOnCountQuery(addPermissionConditions, ModifiedDateRange.ALL);
  }

  public static String getSearchIsBasedOnCountQuery(boolean addPermissionConditions, ModifiedDateRange modified) {
    StringBuilder sb = new StringBuilder();
    if (addPermissionConditions) {
      sb.append(" MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.USER_ID>}})");
    }
    sb.append(" MATCH (resource:<LABEL.RESOURCE>)");
    sb.append(" WHERE resource.<PROP.RESOURCE_TYPE> in $resourceTypeList" + ModifiedDateConditions.and("resource", modified));
    sb.append(" AND (resource.<PROP.IS_BASED_ON> = {<PH.IS_BASED_ON>}) ");
    if (addPermissionConditions) {
      sb.append(getResourcePermissionConditions(" AND ", "resource"));
    }
    sb.append(" RETURN count(resource)");
    return sb.toString();
  }

  public static String getResourceById() {
    return """
        MATCH (resource:<LABEL.RESOURCE> {<PROP.ID>:{<PH.ID>}})
        RETURN resource
        """;
  }

  /** Every resource whose identifier is in the list, in one read; an identifier nothing holds is left out. */
  public static String getResourcesByIds() {
    return """
        UNWIND {<PH.ID_LIST>} AS id
        MATCH (resource:<LABEL.RESOURCE> {<PROP.ID>:id})
        RETURN resource
        """;
  }

  /**
   * Which of the nodes with these internal element identifiers exist without any property. A node a
   * concurrent transaction deleted is not among them, nor is a later node that reuses its identifier.
   */
  public static String getEmptyNodesByElementIds() {
    return """
        MATCH (node)
        WHERE elementId(node) IN {<PH.ID_LIST>} AND size(keys(node)) = 0
        RETURN elementId(node)
        """;
  }

  public static String getResourceTypeById() {
    return """
        MATCH (resource:<LABEL.RESOURCE> {<PROP.ID>:{<PH.ID>}})
        RETURN resource.<PROP.RESOURCE_TYPE>
        """;
  }

  public static String getSpecialFoldersLookupQuery(List<String> sortList, boolean addPermissionConditions) {
    return getSpecialFoldersLookupQuery(sortList, addPermissionConditions, ModifiedDateRange.ALL);
  }

  public static String getSpecialFoldersLookupQuery(List<String> sortList, boolean addPermissionConditions, ModifiedDateRange modified) {
    if (addPermissionConditions) {
      return """
          MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.USER_ID>}})
          MATCH (resource:<LABEL.RESOURCE>)
          WHERE resource.<PROP.SPECIAL_FOLDER> IS NOT NULL
            AND (EXISTS {
              MATCH (resource)<-[:CONTAINS*0..]-()<-[:OWNS]-(user)
            } OR EXISTS {
              MATCH (resource)<-[:CONTAINS*0..]-()<-[:%s]-()<-[:MEMBEROF*0..1]-(user)
            })
          %s
          RETURN resource

          ORDER BY
                   %s,
                   resource.<PROP.ID>
          SKIP $offset
          LIMIT $limit
          """.formatted(getResourceRoleRelationLabels(), ModifiedDateConditions.and("resource", modified), getOrderByExpression("resource", sortList));
    } else {
      return """
          MATCH (resource:<LABEL.RESOURCE>)
          WHERE resource.<PROP.SPECIAL_FOLDER> IS NOT NULL
          %s
          RETURN resource

          ORDER BY
                   %s,
                   resource.<PROP.ID>
          SKIP $offset
          LIMIT $limit
          """.formatted(ModifiedDateConditions.and("resource", modified), getOrderByExpression("resource", sortList));
    }
  }

  public static String getSpecialFoldersCountQuery(boolean addPermissionConditions) {
    return getSpecialFoldersCountQuery(addPermissionConditions, ModifiedDateRange.ALL);
  }

  public static String getSpecialFoldersCountQuery(boolean addPermissionConditions, ModifiedDateRange modified) {
    if (addPermissionConditions) {
      return """
          MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.USER_ID>}})
          MATCH (resource:<LABEL.RESOURCE>)
          WHERE resource.<PROP.SPECIAL_FOLDER> IS NOT NULL
            AND (EXISTS {
              MATCH (resource)<-[:CONTAINS*0..]-()<-[:OWNS]-(user)
            } OR EXISTS {
              MATCH (resource)<-[:CONTAINS*0..]-()<-[:%s]-()<-[:MEMBEROF*0..1]-(user)
            })
          %s
          RETURN count(resource)
          """.formatted(getResourceRoleRelationLabels(), ModifiedDateConditions.and("resource", modified));
    } else {
      return """
          MATCH (resource:<LABEL.RESOURCE>)
          WHERE resource.<PROP.SPECIAL_FOLDER> IS NOT NULL
          %s
          RETURN count(resource)
          """.formatted(ModifiedDateConditions.and("resource", modified));
    }
  }

  public static String getTotalCount(CedarResourceType resourceType) {
    return """
        MATCH (resource:%s)
        RETURN count(resource)
        """.formatted(NodeLabel.forCedarResourceType(resourceType));

  }
}
