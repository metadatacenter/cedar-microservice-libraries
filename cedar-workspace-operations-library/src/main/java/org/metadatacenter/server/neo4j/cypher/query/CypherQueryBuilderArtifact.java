package org.metadatacenter.server.neo4j.cypher.query;

import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;

import java.util.Map;
import org.jspecify.annotations.Nullable;

public class CypherQueryBuilderArtifact extends AbstractCypherQueryBuilder {

  public static String createResourceAsChildOfId(FolderServerArtifact newResource) {
    return createFSResourceAsChildOfId(newResource);
  }

  public static String updateResourceById(Map<NodeProperty, String> updateFields) {
    StringBuilder sb = new StringBuilder();
    sb.append(" MATCH (artifact:<LABEL.ARTIFACT> {<PROP.ID>:{<PH.ID>}})");
    sb.append(buildSetter("artifact", NodeProperty.LAST_UPDATED_BY));
    sb.append(buildSetter("artifact", NodeProperty.LAST_UPDATED_ON));
    sb.append(buildSetter("artifact", NodeProperty.LAST_UPDATED_ON_TS));
    for (NodeProperty property : updateFields.keySet()) {
      sb.append(buildSetter("artifact", property));
    }
    sb.append(" RETURN artifact");
    return sb.toString();
  }

  public static String deleteArtifactById() {
    return "" +
        " MATCH (artifact:<LABEL.ARTIFACT> {<PROP.ID>:{<PH.ID>}})" +
        " DETACH DELETE artifact";
  }

  public static String unlinkArtifactFromParentFolder() {
    return "" +
        " MATCH (parent:<LABEL.FOLDER>)" +
        " MATCH (artifact:<LABEL.ARTIFACT> {<PROP.ID>:{<PH.ID>}})" +
        " MATCH (parent)-[relation:<REL.CONTAINS>]->(artifact)" +
        " DELETE relation" +
        " RETURN artifact";
  }

  public static String linkArtifactUnderFolder() {
    return "" +
        " MATCH (parent:<LABEL.FOLDER> {<PROP.ID>:{<PH.PARENT_FOLDER_ID>}})" +
        " MATCH (artifact:<LABEL.ARTIFACT> {<PROP.ID>:{<PH.ARTIFACT_ID>}})" +
        " MERGE (parent)-[:<REL.CONTAINS>]->(artifact)" +
        " RETURN artifact";
  }

  /** Reparents an artifact atomically, returning no row when either endpoint is absent. */
  public static String moveArtifact() {
    return """
        MATCH (artifact:<LABEL.ARTIFACT> {<PROP.ID>:{<PH.ARTIFACT_ID>}})
        MATCH (oldParent:<LABEL.FOLDER>)-[oldRelation:<REL.CONTAINS>]->(artifact)
        MATCH (newParent:<LABEL.FOLDER> {<PROP.ID>:{<PH.PARENT_FOLDER_ID>}})
        DELETE oldRelation
        MERGE (newParent)-[:<REL.CONTAINS>]->(artifact)
        SET artifact._cedarRevision = coalesce(artifact._cedarRevision, 1) + 1
        SET oldParent._cedarRevision = coalesce(oldParent._cedarRevision, 1) + 1
        FOREACH (_ IN CASE WHEN oldParent = newParent THEN [] ELSE [1] END |
          SET newParent._cedarRevision = coalesce(newParent._cedarRevision, 1) + 1)
        RETURN artifact AS resource, artifact._cedarRevision AS revision
        """;
  }

  public static String getResourceLookupQueryById() {
    return "" +
        " MATCH (root:<LABEL.FOLDER> {<PROP.NAME>:{<PH.NAME>}})," +
        " (current:<LABEL.RESOURCE> {<PROP.ID>:{<PH.ID>}})," +
        " path=shortestPath((root)-[:<REL.CONTAINS>*]->(current))" +
        " RETURN path";
  }

  public static String createResourceWithoutParent(FolderServerArtifact newResource) {
    return "" +
        createFSResource(ALIAS_FOO, newResource) +
        " RETURN " + ALIAS_FOO;
  }

  public static String setDerivedFrom() {
    return "" +
        " MATCH (nr:<LABEL.ARTIFACT> {<PROP.ID>:{<PH.SOURCE_ID>}})" +
        " MATCH (or:<LABEL.ARTIFACT> {<PROP.ID>:{<PH.TARGET_ID>}})" +
        " MERGE (nr)-[:<REL.DERIVEDFROM>]->(or)" +
        " SET nr.<PROP.DERIVED_FROM> = {<PH.TARGET_ID>}" +
        " RETURN nr";
  }

  public static String getIsBasedOnCount() {
    return "" +
        " MATCH (instance:<LABEL.INSTANCE> {<PROP.IS_BASED_ON>:{<PH.ID>}}) " +
        " RETURN COUNT(instance)";
  }

  public static String getVersionHistory() {
    return "" +
        " MATCH (artifact:<LABEL.ARTIFACT> {<PROP.ID>:{<PH.ID>}})" +
        " MATCH p=(resnew:<LABEL.ARTIFACT>)-[:<REL.PREVIOUSVERSION>*0..]->" +
        "(artifact)-[:<REL.PREVIOUSVERSION>*0..]->(resold:<LABEL.ARTIFACT>)" +
        " RETURN p ORDER BY length(p) DESC LIMIT 1";
  }

  public static String getVersionHistoryWithPermission() {
    return "" +
        " MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.USER_ID>}})" +
        " MATCH (artifact:<LABEL.ARTIFACT> {<PROP.ID>:{<PH.ARTIFACT_ID>}})" +
        " MATCH p=(resnew:<LABEL.ARTIFACT>)-[:<REL.PREVIOUSVERSION>*0..]->" +
        "(artifact)-[:<REL.PREVIOUSVERSION>*0..]->(resold:<LABEL.ARTIFACT>)" +
        " WITH nodes(p) as ns, user" +
        " ORDER BY length(p) DESC LIMIT 1" +
        " UNWIND ns AS artifact" +
        " MATCH (artifact:Artifact)" +
        getResourcePermissionConditions(" WHERE ", "artifact") +
        " RETURN artifact";
  }

  public static String setOpen() {
    return "" +
        " MATCH (artifact:<LABEL.RESOURCE> {<PROP.ID>:{<PH.ID>}})" +
        " SET artifact.<PROP.IS_OPEN> = true" +
        " SET artifact._cedarRevision = coalesce(artifact._cedarRevision, 1) + 1" +
        " RETURN artifact AS resource, artifact._cedarRevision AS revision";
  }

  public static String setNotOpen() {
    return "" +
        " MATCH (artifact:<LABEL.RESOURCE> {<PROP.ID>:{<PH.ID>}})" +
        " SET artifact.<PROP.IS_OPEN> = false" +
        " SET artifact._cedarRevision = coalesce(artifact._cedarRevision, 1) + 1" +
        " RETURN artifact AS resource, artifact._cedarRevision AS revision";
  }

  public static String getVersionedArtifactById() {
    return " MATCH (artifact:<LABEL.ARTIFACT> {<PROP.ID>:{<PH.ID>}})" +
        " RETURN artifact AS resource, coalesce(artifact._cedarRevision, 1) AS revision";
  }

  /**
   * Takes the artifact's write lock for the rest of the transaction and returns its revision.
   * <p>
   * The lock comes from a constant write, for the reason
   * {@link CypherQueryBuilderCategory#lockCategoryRevision()} gives: a delete would otherwise
   * deadlock with every writer queued behind it.
   */
  public static String lockArtifactRevision() {
    return " MATCH (artifact:<LABEL.ARTIFACT> {<PROP.ID>:{<PH.ID>}})" +
        " SET artifact._cedarLock = true" +
        " REMOVE artifact._cedarLock" +
        " SET artifact._cedarRevision = coalesce(artifact._cedarRevision, 1)" +
        " RETURN artifact._cedarRevision AS revision";
  }

}
