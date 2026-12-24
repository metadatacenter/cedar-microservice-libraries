package org.metadatacenter.server.neo4j.cypher.query;

import org.metadatacenter.model.request.ModifiedDateRange;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;

import org.jspecify.annotations.Nullable;

import java.util.List;

public class CypherQueryBuilderFolderContent extends AbstractCypherQueryBuilder {

  /** Keeps the artifacts in the category or in any category beneath it, as the search index does. */
  private static String categoryCondition(@Nullable String categoryId) {
    return categoryId == null ? "" : " AND EXISTS { MATCH (:<LABEL.CATEGORY> {<PROP.ID>:{<PH.CATEGORY_ID>}})" +
        "-[:<REL.CONTAINSCATEGORY>*0..]->(:<LABEL.CATEGORY>)-[:<REL.CONTAINSARTIFACT>]->(child) }";
  }

  public static String getFolderContentsUnfilteredCountQuery() {
    return "" +
        " MATCH (parent:<LABEL.FOLDER> {<PROP.ID>:{<PH.ID>}})" +
        " MATCH (child)" +
        " MATCH (parent)-[:<REL.CONTAINS>]->(child)" +
        " RETURN count(child)";
  }

  public static String getFolderContentsFilteredCountQuery(ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus) {
    return getFolderContentsFilteredCountQuery(version, publicationStatus, ModifiedDateRange.ALL, null);
  }

  public static String getFolderContentsFilteredCountQuery(ResourceVersionFilter version, ResourcePublicationStatusFilter publicationStatus, ModifiedDateRange modified,
                                                           @Nullable String categoryId) {
    StringBuilder sb = new StringBuilder();
    sb.append(" MATCH (parent:<LABEL.FOLDER> {<PROP.ID>:{<PH.FOLDER_ID>}})");
    sb.append(" MATCH (child)");
    sb.append(" MATCH (parent)-[:<REL.CONTAINS>]->(child)");
    sb.append(" WHERE child.<PROP.RESOURCE_TYPE> in $resourceTypeList" + ModifiedDateConditions.and("child", modified));
    sb.append(categoryCondition(categoryId));
    if (version != null && version != ResourceVersionFilter.ALL) {
      sb.append(getVersionConditions(version, " AND ", "child"));
    }
    if (publicationStatus != null && publicationStatus != ResourcePublicationStatusFilter.ALL) {
      sb.append(getPublicationStatusConditions(" AND ", "child"));
    }
    sb.append(" RETURN count(child)");
    return sb.toString();
  }

  public static String getFolderContentsFilteredLookupQuery(List<String> sortList, ResourceVersionFilter version,
                                                            ResourcePublicationStatusFilter publicationStatus) {
    return getFolderContentsFilteredLookupQuery(sortList, version, publicationStatus, ModifiedDateRange.ALL, null);
  }

  public static String getFolderContentsFilteredLookupQuery(List<String> sortList, ResourceVersionFilter version,
                                                            ResourcePublicationStatusFilter publicationStatus, ModifiedDateRange modified,
                                                            @Nullable String categoryId) {
    // The child node is intentionally not labelled
    // This gives a better performance, 1M hit nodes vs 1.2M if the label is present (200K nodes, 10 users)
    StringBuilder sb = new StringBuilder();
    sb.append(" MATCH (parent:<LABEL.FOLDER> {<PROP.ID>:{<PH.FOLDER_ID>}})");
    sb.append(" MATCH (child)");
    sb.append(" MATCH (parent)-[:<REL.CONTAINS>]->(child)");
    sb.append(" WHERE child.<PROP.RESOURCE_TYPE> in $resourceTypeList" + ModifiedDateConditions.and("child", modified));
    sb.append(categoryCondition(categoryId));
    if (version != null && version != ResourceVersionFilter.ALL) {
      sb.append(getVersionConditions(version, " AND ", "child"));
    }
    if (publicationStatus != null && publicationStatus != ResourcePublicationStatusFilter.ALL) {
      sb.append(getPublicationStatusConditions(" AND ", "child"));
    }
    sb.append(" RETURN child");
    sb.append(" ORDER BY ");
    sb.append(getOrderByExpression("child", sortList));
    sb.append(", child.<PROP.VERSION> DESC");
    sb.append(", child.<PROP.CREATED_ON_TS> DESC");
    sb.append(", child.<PROP.ID>");
    sb.append(" SKIP $offset");
    sb.append(" LIMIT $limit");
    return sb.toString();
  }


}
