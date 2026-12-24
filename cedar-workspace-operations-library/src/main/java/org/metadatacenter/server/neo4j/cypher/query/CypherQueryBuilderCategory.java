package org.metadatacenter.server.neo4j.cypher.query;

import org.metadatacenter.id.CedarCategoryId;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.jspecify.annotations.Nullable;

public class CypherQueryBuilderCategory extends AbstractCypherQueryBuilder {

  public static String getRootCategory() {
    return "" +
        " MATCH (category:<LABEL.CATEGORY>) WHERE category.<PROP.PARENT_CATEGORY_ID> IS NULL" +
        " RETURN category";
  }

  public static String createCategory(@Nullable CedarCategoryId parentCategoryId, CedarUserId userId) {
    StringBuilder sb = new StringBuilder();
    sb.append(" CREATE (category:<COMPOSEDLABEL.CATEGORY> {");
    // BaseDataGroup
    sb.append(buildCreateAssignment(NodeProperty.ID)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.RESOURCE_TYPE)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.CREATED_ON)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.LAST_UPDATED_ON)).append(",");
    // TimestampDataGroup
    sb.append(buildCreateAssignment(NodeProperty.CREATED_ON_TS)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.LAST_UPDATED_ON_TS)).append(",");
    // NameDescriptionIdentifierGroup
    sb.append(buildCreateAssignment(NodeProperty.NAME)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.NAME_LOWER)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.DESCRIPTION)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.IDENTIFIER)).append(",");
    // UsersDataGroup
    sb.append(buildCreateAssignment(NodeProperty.CREATED_BY)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.LAST_UPDATED_BY)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.OWNED_BY)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.PARENT_CATEGORY_ID)).append(",");
    sb.append(buildCreateAssignment(NodeProperty.ATTACHABLE)).append(",");
    sb.append("_cedarRevision:1");
    sb.append("})");

    if (parentCategoryId != null) {
      sb.append(" WITH category");
      sb.append(" MATCH (parent:<LABEL.CATEGORY> {<PROP.ID>:{<PH.PARENT_CATEGORY_ID>}})");
      sb.append(" MERGE (parent)-[:<REL.CONTAINSCATEGORY>]->(category)");
    }

    if (userId != null) {
      sb.append(" WITH category");
      sb.append(" MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.USER_ID>}})");
      sb.append(" MERGE (user)-[:<REL.OWNSCATEGORY>]->(category)");
    }

    sb.append(" RETURN category");
    return sb.toString();
  }

  public static String getCategoryById() {
    return "" +
        " MATCH (category:<LABEL.CATEGORY> {<PROP.ID>:{<PH.ID>}})" +
        " RETURN category";
  }

  public static String getVersionedCategoryById() {
    return " MATCH (category:<LABEL.CATEGORY> {<PROP.ID>:{<PH.ID>}})"
        + " RETURN category AS resource, coalesce(category._cedarRevision, 1) AS revision";
  }

  /**
   * Takes the category's write lock for the rest of the transaction and returns its revision.
   * <p>
   * The lock comes from the first SET, which writes a constant. Such a write takes only the node's
   * exclusive lock, so a writer queued behind it holds nothing else on the node. The REMOVE undoes
   * the write, and nothing is stored.
   * <p>
   * A SET whose value reads the property it writes, like the {@code coalesce} that follows, makes
   * Cypher lock the node before the read. That lock also covers the node's relationship groups, and a
   * writer queued for it already holds them in shared mode. Deleting the node needs them exclusively.
   * Were the coalesce to take the lock, a delete would deadlock with every writer queued behind it.
   * It runs here only once the lock is held.
   */
  public static String lockCategoryRevision() {
    return " MATCH (category:<LABEL.CATEGORY> {<PROP.ID>:{<PH.ID>}})"
        + " SET category._cedarLock = true"
        + " REMOVE category._cedarLock"
        + " SET category._cedarRevision = coalesce(category._cedarRevision, 1)"
        + " RETURN category._cedarRevision AS revision";
  }

  public static String getCategoryByIdentifier() {
    return "" +
        " MATCH (category:<LABEL.CATEGORY> {<PROP.IDENTIFIER>:{<PH.IDENTIFIER>}})" +
        " RETURN category";
  }

  public static String getCategoryByParentAndName() {
    return "" +
        " MATCH (category:<LABEL.CATEGORY> {<PROP.NAME_LOWER>:{<PH.NAME>}, <PROP.PARENT_CATEGORY_ID>:{<PH.PARENT_CATEGORY_ID>}})" +
        " RETURN category";
  }

  public static String getAllCategories() {
    return "" +
        " MATCH (category:<LABEL.CATEGORY>)" +
        " RETURN category" +
        " ORDER BY category.<PROP.NAME_LOWER>, category.<PROP.ID>" +
        " SKIP $offset" +
        " LIMIT $limit";
  }

  public static String getTotalCount() {
    return "" +
        " MATCH (category:<LABEL.CATEGORY>)" +
        " RETURN count(category)";
  }

  public static String deleteCategoryById() {
    return " MATCH (category:<LABEL.CATEGORY> {<PROP.ID>:{<PH.ID>}})"
        + " OPTIONAL MATCH ()-[incoming]->(category)"
        + " WITH category, collect(incoming) AS incomingRelations"
        + " FOREACH (relation IN incomingRelations | DELETE relation)"
        + " DELETE category"
        + " RETURN true AS deleted";
  }

  public static String getCategoryDeletionBlockers() {
    return " MATCH (category:<LABEL.CATEGORY> {<PROP.ID>:{<PH.ID>}})"
        + " OPTIONAL MATCH (category)-[:<REL.CONTAINSCATEGORY>]->(child:<LABEL.CATEGORY>)"
        + " WITH category, count(DISTINCT child) AS childCategoryCount"
        + " OPTIONAL MATCH (category)-[:<REL.CONTAINSARTIFACT>]->(artifact:<LABEL.RESOURCE>)"
        + " RETURN childCategoryCount, count(DISTINCT artifact) AS artifactCount";
  }

  public static String getCategoryOwner() {
    return "" +
        " MATCH (user:<LABEL.USER>)" +
        " MATCH (category:<LABEL.CATEGORY> {<PROP.ID>:{<PH.ID>} })" +
        " MATCH (user)-[:<REL.OWNSCATEGORY>]->(category)" +
        " RETURN user";
  }

  public static String attachCategoryToArtifact() {
    return "" +
        " MATCH (artifact:<LABEL.RESOURCE> {<PROP.ID>:{<PH.ARTIFACT_ID>} })" +
        " MATCH (category:<LABEL.CATEGORY> {<PROP.ID>:{<PH.CATEGORY_ID>} })" +
        " MERGE (category)-[:<REL.CONTAINSARTIFACT>]->(artifact)" +
        " RETURN category";
  }

  public static String attachCategoriesToArtifact() {
    return " MATCH (artifact:<LABEL.RESOURCE> {<PROP.ID>:{<PH.ARTIFACT_ID>}})"
        + " WITH artifact, {<PH.CATEGORY_ID_LIST>} AS requestedCategoryIds"
        + " MATCH (category:<LABEL.CATEGORY>)"
        + " WHERE category.<PROP.ID> IN requestedCategoryIds"
        + " WITH artifact, requestedCategoryIds, collect(category) AS categories"
        + " WHERE size(categories) = size(requestedCategoryIds)"
        + " UNWIND categories AS category"
        + " MERGE (category)-[:<REL.CONTAINSARTIFACT>]->(artifact)"
        + " RETURN count(category) AS attachedCount";
  }

  public static String copyCategoriesToSuccessor() {
    return "" +
        " MATCH (category:<LABEL.CATEGORY>)-[:<REL.CONTAINSARTIFACT>]->(source:<LABEL.RESOURCE> {<PROP.ID>:{<PH.SOURCE_ID>} })" +
        " MATCH (successor:<LABEL.RESOURCE> {<PROP.ID>:{<PH.TARGET_ID>} })" +
        " MERGE (category)-[:<REL.CONTAINSARTIFACT>]->(successor)";
  }

  public static String detachCategoryFromArtifact() {
    return "" +
        " MATCH (artifact:<LABEL.RESOURCE> {<PROP.ID>:{<PH.ARTIFACT_ID>} })" +
        " MATCH (category:<LABEL.CATEGORY> {<PROP.ID>:{<PH.CATEGORY_ID>} })" +
        " MATCH (category)-[relation:<REL.CONTAINSARTIFACT>]->(artifact)" +
        " DELETE (relation)" +
        " RETURN category";
  }

  public static String getCategoryPathsByArtifactId() {
    return "" +
        " MATCH (artifact:<LABEL.RESOURCE> {<PROP.ID>:{<PH.ID>} })" +
        " MATCH path=(category:<LABEL.CATEGORY>)-[:<REL.CONTAINSCATEGORY>*0..]->(directcategory:<LABEL.CATEGORY>)-[:<REL.CONTAINSARTIFACT>]->(artifact)" +
        " RETURN category" +
        " ORDER BY directcategory.<PROP.ID>, length(path)";
  }

  public static String getCategoryPathIdsByArtifactId() {
    return "" +
        " MATCH (artifact:<LABEL.RESOURCE> {<PROP.ID>:{<PH.ID>} })" +
        " MATCH (category:<LABEL.CATEGORY>)-[:<REL.CONTAINSCATEGORY>*0..]->(directcategory:<LABEL.CATEGORY>)-[:<REL.CONTAINSARTIFACT>]->(artifact)" +
        " RETURN category.<PROP.ID>";
  }

  public static String getMaterializedCategoriesBatch() {
    return """
        UNWIND {<PH.ID_LIST>} AS id
        MATCH (artifact:<LABEL.RESOURCE> {<PROP.ID>:id})
        OPTIONAL MATCH (category:<LABEL.CATEGORY>)-[:<REL.CONTAINSCATEGORY>*0..]->
          (directcategory:<LABEL.CATEGORY>)-[:<REL.CONTAINSARTIFACT>]->(artifact)
        RETURN id, collect(DISTINCT category.<PROP.ID>) AS categories
        """;
  }

  public static String getCategoryIdsByArtifactId() {
    return "" +
        " MATCH (artifact:<LABEL.RESOURCE> {<PROP.ID>:{<PH.ID>} })" +
        " MATCH (category:<LABEL.CATEGORY>)-[:<REL.CONTAINSARTIFACT>]->(artifact)" +
        " RETURN category.<PROP.ID>";
  }

  public static String getCategoryPath() {
    return "" +
        " MATCH (directcategory:<LABEL.CATEGORY> {<PROP.ID>:{<PH.ID>} })" +
        " MATCH path=(category:<LABEL.CATEGORY>)-[:<REL.CONTAINSCATEGORY>*0..]->(directcategory:<LABEL.CATEGORY>)" +
        " RETURN category" +
        " ORDER BY length(path)";
  }

  public static String getCategoriesMetadataByIdsForArtifact() {
    return " MATCH (artifact:<LABEL.RESOURCE> {<PROP.ID>:{<PH.ARTIFACT_ID>}})"
        + " UNWIND {<PH.CATEGORY_ID_LIST>} AS reqId"
        + " MATCH (category:<LABEL.CATEGORY> {<PROP.ID>:reqId})"
        + " RETURN category.<PROP.ID> AS id, category.<PROP.NAME> AS name,"
        + " category.<PROP.PARENT_CATEGORY_ID> AS parentCategoryId,"
        + " coalesce(category.<PROP.ATTACHABLE>, true) AS attachable";
  }

  public static String findHierarchyConflictInCategoryList() {
    return " MATCH (ancestor:<LABEL.CATEGORY>)-[:<REL.CONTAINSCATEGORY>*1..]->(descendant:<LABEL.CATEGORY>)"
        + " WHERE ancestor.<PROP.ID> IN {<PH.CATEGORY_ID_LIST>} AND descendant.<PROP.ID> IN {<PH.CATEGORY_ID_LIST>}"
        + " RETURN ancestor.<PROP.ID> AS ancestorId, ancestor.<PROP.NAME> AS ancestorName,"
        + " descendant.<PROP.ID> AS descendantId, descendant.<PROP.NAME> AS descendantName"
        + " LIMIT 1";
  }

  public static String findAlreadyAttachedCategories() {
    return " MATCH (existing:<LABEL.CATEGORY>)-[:<REL.CONTAINSARTIFACT>]->(artifact:<LABEL.RESOURCE> {<PROP.ID>:{<PH.ARTIFACT_ID>}})"
        + " WHERE existing.<PROP.ID> IN {<PH.CATEGORY_ID_LIST>}"
        + " RETURN existing.<PROP.ID> AS id, existing.<PROP.NAME> AS name"
        + " LIMIT 1";
  }

  public static String findAttachedDescendantsOfRequested() {
    return " MATCH (req:<LABEL.CATEGORY>)-[:<REL.CONTAINSCATEGORY>*1..]->(existing:<LABEL.CATEGORY>)-[:<REL.CONTAINSARTIFACT>]->(artifact:<LABEL.RESOURCE> {<PROP.ID>:{<PH.ARTIFACT_ID>}})"
        + " WHERE req.<PROP.ID> IN {<PH.CATEGORY_ID_LIST>}"
        + " RETURN req.<PROP.ID> AS reqId, req.<PROP.NAME> AS reqName,"
        + " existing.<PROP.ID> AS existingId, existing.<PROP.NAME> AS existingName"
        + " LIMIT 1";
  }

  public static String findAttachedAncestorsOfRequested() {
    return " MATCH (existing:<LABEL.CATEGORY>)-[:<REL.CONTAINSCATEGORY>*1..]->(req:<LABEL.CATEGORY>)"
        + " MATCH (existing)-[:<REL.CONTAINSARTIFACT>]->(artifact:<LABEL.RESOURCE> {<PROP.ID>:{<PH.ARTIFACT_ID>}})"
        + " WHERE req.<PROP.ID> IN {<PH.CATEGORY_ID_LIST>}"
        + " RETURN DISTINCT existing.<PROP.ID> AS ancestorId, existing.<PROP.NAME> AS ancestorName";
  }

  public static String detachCategoriesFromArtifactByIds() {
    return " MATCH (category:<LABEL.CATEGORY>)-[relation:<REL.CONTAINSARTIFACT>]->(artifact:<LABEL.RESOURCE> {<PROP.ID>:{<PH.ARTIFACT_ID>}})"
        + " WHERE category.<PROP.ID> IN {<PH.CATEGORY_ID_LIST>}"
        + " DELETE relation"
        + " RETURN count(relation) AS detachedCount";
  }

  public static String reparentCategory() {
    return " MATCH (category:<LABEL.CATEGORY> {<PROP.ID>:{<PH.CATEGORY_ID>}})"
        + " MATCH (newParent:<LABEL.CATEGORY> {<PROP.ID>:{<PH.PARENT_CATEGORY_ID>}})"
        + " OPTIONAL MATCH (:<LABEL.CATEGORY>)-[oldRel:<REL.CONTAINSCATEGORY>]->(category)"
        + " DELETE oldRel"
        + " MERGE (newParent)-[:<REL.CONTAINSCATEGORY>]->(category)"
        + " SET category.<PROP.PARENT_CATEGORY_ID> = {<PH.PARENT_CATEGORY_ID>}"
        + " RETURN category";
  }
}
