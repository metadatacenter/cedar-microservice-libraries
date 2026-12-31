package org.metadatacenter.server.neo4j.cypher.query;

import org.metadatacenter.model.request.ModifiedDateRange;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;

import java.util.List;

public class CypherQueryBuilderFilesystemResource extends AbstractCypherQueryBuilder {

  public static String getOwner() {
    return "" +
        " MATCH (user:<LABEL.USER>)" +
        " MATCH (resource:<LABEL.FILESYSTEM_RESOURCE> {<PROP.ID>:{<PH.ID>} })" +
        " MATCH (user)-[:<REL.OWNS>]->(resource)" +
        " RETURN user";
  }

  public static String getAllDescendantResources() {
    return "" +
        " MATCH (parent:<LABEL.FOLDER> {<PROP.ID>:{<PH.ID>} })" +
        " MATCH (child:<LABEL.FILESYSTEM_RESOURCE>)" +
        " MATCH (parent)-[:<REL.CONTAINS>*0..]->(child)" +
        " RETURN child";
  }

  public static String getResourceByParentIdAndName() {
    return "" +
        " MATCH (parent:<LABEL.FOLDER> {<PROP.ID>:{<PH.ID>}})" +
        " MATCH (child:<LABEL.FILESYSTEM_RESOURCE>)" +
        " MATCH (parent)-[:<REL.CONTAINS>]->(child)" +
        " WHERE child.<PROP.NAME_LOWER> = {<PH.NAME>}" +
        " RETURN child";
  }

  /** The identifier index supplies both the range and the ordering, at every page depth. */
  public static String getAllResourcesAfterQuery() {
    return """
        MATCH (resource:<LABEL.FILESYSTEM_RESOURCE>)
        USING INDEX resource:<LABEL.FILESYSTEM_RESOURCE>(<PROP.ID>)
        WHERE resource.<PROP.ID> > {<PH.ID>}
        RETURN resource ORDER BY resource.<PROP.ID> LIMIT {<PH.LIMIT>}
        """;
  }

  public static String getAllResourcesLookupQuery(List<String> sortList) {
    return "" +
        " MATCH (resource:<LABEL.FILESYSTEM_RESOURCE>)" +
        " RETURN resource" +
        " ORDER BY " + getOrderByExpression("resource", sortList) + ", resource.<PROP.ID>" +
        " SKIP $offset" +
        " LIMIT $limit";
  }

  public static String getAllResourceCountQuery() {
    return "" +
        " MATCH (resource:<LABEL.FILESYSTEM_RESOURCE>)" +
        " RETURN count(resource)";
  }

  public static String getResourceLookupQueryById() {
    return "" +
        " MATCH (root:<LABEL.FOLDER> {<PROP.NAME>:{<PH.NAME>}})," +
        " (current:<LABEL.FILESYSTEM_RESOURCE> {<PROP.ID>:{<PH.ID>} })," +
        " path=shortestPath((root)-[:<REL.CONTAINS>*]->(current))" +
        " RETURN path";
  }

  /**
   * Written from the parent up to the root. The planner starts the walk at the end written first, and a walk
   * from the root down reads the whole tree for every item.
   */
  public static String getParentFolderIds() {
    return """
        UNWIND {<PH.ID_LIST>} AS id
        MATCH (resource:<LABEL.FILESYSTEM_RESOURCE> {<PROP.ID>:id})
        MATCH (parent:<LABEL.FOLDER>)-[:<REL.CONTAINS>]->(resource)
        WHERE EXISTS {
          MATCH (parent)<-[:<REL.CONTAINS>*0..]-(root:<LABEL.FOLDER> {<PROP.NAME>:{<PH.NAME>}})
        }
        RETURN id, parent.<PROP.ID> AS parentId
        """;
  }

  /**
   * The folders above each resource, from the root down to its parent. Walked from the resource up, for the reason
   * {@link #getParentFolderIds} gives, to the one folder with no parent; a resource whose top folder is not the root
   * is left out. The root itself has no folder above it, so it is left out too.
   */
  public static String getAncestorFolderIds() {
    return """
        UNWIND {<PH.ID_LIST>} AS id
        MATCH (resource:<LABEL.FILESYSTEM_RESOURCE> {<PROP.ID>:id})
        MATCH path = (resource)<-[:<REL.CONTAINS>*1..]-(top:<LABEL.FOLDER>)
        WHERE NOT EXISTS { MATCH (:<LABEL.FOLDER>)-[:<REL.CONTAINS>]->(top) }
        WITH id, path, top
        WHERE top.<PROP.NAME> = {<PH.NAME>}
        RETURN id, [folder IN reverse(nodes(path))[0..-1] | folder.<PROP.ID>] AS ancestorIds
        """;
  }

  public static String getSharedWithEverybodyLookupQuery(ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus,
                                                         List<String> sortList) {
    return getSharedWithEverybodyLookupQuery(version, publicationStatus, sortList, ModifiedDateRange.ALL);
  }

  public static String getSharedWithEverybodyLookupQuery(ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus,
                                                         List<String> sortList, ModifiedDateRange modified) {
    StringBuilder sb = new StringBuilder();
    sb.append(
        " MATCH (resource:<LABEL.FILESYSTEM_RESOURCE>)" +
            " WHERE resource.<PROP.EVERYBODY_PERMISSION> IS NOT NULL" +
            " AND resource.<PROP.RESOURCE_TYPE> in $resourceTypeList" + ModifiedDateConditions.and("resource", modified) +
            " AND resource.<PROP.IS_USER_HOME> IS NULL "
    );
    if (version != null && version != ResourceVersionFilter.ALL) {
      sb.append(getVersionConditions(version, " AND ", "resource"));
    }
    if (publicationStatus != null && publicationStatus != ResourcePublicationStatusFilter.ALL) {
      sb.append(getPublicationStatusConditions(" AND ", "resource"));
    }
    sb.append(" RETURN DISTINCT(resource)");
    sb.append(" ORDER BY ");
    sb.append(getOrderByExpression("resource", sortList));
    sb.append(", resource.<PROP.VERSION> DESC");
    sb.append(", resource.<PROP.ID>");
    sb.append(" SKIP $offset");
    sb.append(" LIMIT $limit");
    return sb.toString();
  }

  public static String getSharedWithEverybodyCountQuery(ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus) {
    return getSharedWithEverybodyCountQuery(version, publicationStatus, ModifiedDateRange.ALL);
  }

  public static String getSharedWithEverybodyCountQuery(ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus, ModifiedDateRange modified) {
    StringBuilder sb = new StringBuilder();
    sb.append(
        " MATCH (resource:<LABEL.FILESYSTEM_RESOURCE>)" +
            " WHERE resource.<PROP.EVERYBODY_PERMISSION> IS NOT NULL" +
            " AND resource.<PROP.RESOURCE_TYPE> in $resourceTypeList" + ModifiedDateConditions.and("resource", modified) +
            " AND resource.<PROP.IS_USER_HOME> IS NULL "
    );
    if (version != null && version != ResourceVersionFilter.ALL) {
      sb.append(getVersionConditions(version, " AND ", "resource"));
    }
    if (publicationStatus != null && publicationStatus != ResourcePublicationStatusFilter.ALL) {
      sb.append(getPublicationStatusConditions(" AND ", "resource"));
    }
    sb.append(" RETURN count(resource)");
    return sb.toString();
  }

  public static String getAllVisibleByGroupQuery() {
    return "" +
        " MATCH (group:<LABEL.GROUP> {<PROP.ID>:{<PH.ID>}})" +
        " MATCH (resource:<LABEL.FILESYSTEM_RESOURCE>)" +
        " WHERE" +
        " (" +
        " (group)-[:" + getResourceRoleRelationLabels() + "]->()-[:<REL.CONTAINS>*0..]->(resource)" +
        " )" +
        " RETURN resource";
  }

  /**
   * The identifiers, among those given, of resources inside an open folder at any depth. A resource's
   * own flag does not count, which is how a folder listing decides the same thing for its entries.
   */
  public static String findResourcesOpenThroughAFolder() {
    return """
        UNWIND {<PH.ID_LIST>} AS id
        MATCH (resource:<LABEL.FILESYSTEM_RESOURCE> {<PROP.ID>:id})
        WHERE EXISTS {
          MATCH (:<LABEL.FOLDER> {<PROP.IS_OPEN>:true})-[:<REL.CONTAINS>*1..]->(resource)
        }
        RETURN resource.<PROP.ID>
        """;
  }

  public static String isFileSystemResourceOpenImplicitly() {
    return """
        MATCH (root:<LABEL.FOLDER> {<PROP.NAME>:{<PH.NAME>}}),
              (current:<LABEL.FILESYSTEM_RESOURCE> {<PROP.ID>:{<PH.ID>}})
        WHERE EXISTS {
          MATCH (root)-[:<REL.CONTAINS>*0..]->(open {<PROP.IS_OPEN>:true})-[:<REL.CONTAINS>*0..]->(current)
        }
        RETURN current
        """;
  }
}
