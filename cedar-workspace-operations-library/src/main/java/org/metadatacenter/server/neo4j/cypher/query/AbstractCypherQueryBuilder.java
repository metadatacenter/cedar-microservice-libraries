package org.metadatacenter.server.neo4j.cypher.query;

import org.metadatacenter.model.IsSystem;
import org.metadatacenter.model.IsUserHome;
import org.metadatacenter.model.RelationLabel;
import org.metadatacenter.model.folderserver.basic.*;
import org.metadatacenter.server.neo4j.Neo4JFieldValues;
import org.metadatacenter.server.neo4j.NodeLabel;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.neo4j.cypher.sort.QuerySortOptions;
import org.metadatacenter.server.neo4j.parameter.ParameterPlaceholder;
import org.metadatacenter.server.neo4j.util.Neo4JUtil;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.metadatacenter.server.neo4j.cypher.sort.QuerySortOptions.DEFAULT_SORT_FIELD;

public abstract class AbstractCypherQueryBuilder {

  protected static final int ORDER_FOLDER = 1;
  protected static final int ORDER_NON_FOLDER = 2;
  protected static final String ALIAS_FOO = "foo";

  protected static String buildCreateAssignment(NodeProperty property) {
    String escaped = Neo4JUtil.escapePropertyName(property.getValue());
    return escaped + ": $" + escaped;
  }

  protected static String buildCreateAssignment(NodeProperty property, ParameterPlaceholder placeholder) {
    String escaped = Neo4JUtil.escapePropertyName(property.getValue());
    return escaped + ": $" + placeholder;
  }

  protected static String buildUpdateAssignment(NodeProperty property) {
    String escaped = Neo4JUtil.escapePropertyName(property.getValue());
    return escaped + "= $" + escaped;
  }

  protected static String buildSetter(String nodeAlias, NodeProperty property) {
    return " SET " + nodeAlias + "." + buildUpdateAssignment(property);
  }

  /** A map projection holding the given properties of the node, returned as {@code listed}. */
  protected static String buildProjection(String nodeAlias, List<NodeProperty> properties, String... variables) {
    return Stream.concat(
            properties.stream().map(property -> "." + Neo4JUtil.escapePropertyName(property.getValue())),
            Stream.of(variables))
        .collect(Collectors.joining(", ", nodeAlias + " {", "} AS listed"));
  }

  protected static String createFSResource(String nodeAlias, FolderServerArtifact newResource) {
    return createFSNode(nodeAlias, newResource);
  }

  protected static String createFSFolder(String nodeAlias, FolderServerFolder newFolder) {
    return createFSNode(nodeAlias, newFolder);
  }

  private static NodeLabel getFolderLabel(IsSystem isSystem, IsUserHome isUserHome) {
    if (isUserHome == IsUserHome.TRUE) {
      return NodeLabel.USER_HOME_FOLDER;
    } else if (isSystem == IsSystem.TRUE) {
      return NodeLabel.SYSTEM_FOLDER;
    } else {
      return NodeLabel.FOLDER;
    }
  }

  private static String createFSNode(String nodeAlias, FileSystemResource newNode) {

    NodeLabel label = NodeLabel.forCedarResourceType(newNode.getType());
    if (label == null) {
      FolderServerFolder f = (FolderServerFolder) newNode;
      label = getFolderLabel(IsSystem.forValue(f.isSystem()),
          IsUserHome.forValue(f.isUserHome()));
    }

    StringBuilder sb = new StringBuilder();
    sb.append(" CREATE (").append(nodeAlias).append(":").append(label).append(" {");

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
    sb.append(buildCreateAssignment(NodeProperty.OWNED_BY)).append(",");

    sb.append(buildCreateAssignment(NodeProperty.IS_OPEN)).append(",");

    if (newNode instanceof FolderServerFolder newFolder) {
      sb.append(buildCreateAssignment(NodeProperty.PARENT_FOLDER_ID)).append(",");
      if (newFolder.isRoot()) {
        sb.append(buildCreateAssignment(NodeProperty.IS_ROOT)).append(",");
      }
      if (newFolder.isSystem()) {
        sb.append(buildCreateAssignment(NodeProperty.IS_SYSTEM)).append(",");
      }
      if (newFolder.isUserHome()) {
        sb.append(buildCreateAssignment(NodeProperty.IS_USER_HOME)).append(",");
        sb.append(buildCreateAssignment(NodeProperty.HOME_OF)).append(",");
      }
    }
    if (newNode instanceof FolderServerArtifact newResource) {
      if (newResource.getDerivedFrom() != null) {
        sb.append(buildCreateAssignment(NodeProperty.DERIVED_FROM)).append(",");
      }
      if (newResource.getIdentifier() != null) {
        sb.append(buildCreateAssignment(NodeProperty.IDENTIFIER)).append(",");
      }
      if (newResource.getSourceHash() != null) {
        sb.append(buildCreateAssignment(NodeProperty.SOURCE_HASH)).append(",");
      }
    }
    if (newNode instanceof FolderServerSchemaArtifact newResource) {
      if (newResource.getVersion() != null) {
        sb.append(buildCreateAssignment(NodeProperty.VERSION)).append(",");
      }
      if (newResource.getPublicationStatus() != null) {
        sb.append(buildCreateAssignment(NodeProperty.PUBLICATION_STATUS, ParameterPlaceholder.PUBLICATION_STATUS)).append(",");
      }
      if (newResource.getPreviousVersion() != null) {
        sb.append(buildCreateAssignment(NodeProperty.PREVIOUS_VERSION, ParameterPlaceholder.PREVIOUS_VERSION)).append(",");
      }
      if (newResource.isLatestVersion() != null) {
        sb.append(buildCreateAssignment(NodeProperty.IS_LATEST_VERSION)).append(",");
      }
      if (newResource.isLatestDraftVersion() != null) {
        sb.append(buildCreateAssignment(NodeProperty.IS_LATEST_DRAFT_VERSION)).append(",");
      }
      if (newResource.isLatestPublishedVersion() != null) {
        sb.append(buildCreateAssignment(NodeProperty.IS_LATEST_PUBLISHED_VERSION)).append(",");
      }
    }
    if (newNode instanceof FolderServerInstanceArtifact newInstance) {
      if (newInstance.getIsBasedOn() != null) {
        sb.append(buildCreateAssignment(NodeProperty.IS_BASED_ON)).append(",");
      }
    }
    if (newNode.getType().supportsDOI()) {
      sb.append(buildCreateAssignment(NodeProperty.DOI)).append(",");
    }

    sb.append(NodeProperty.NODE_SORT_ORDER).append(":")
        .append(label.isFolder() ? ORDER_FOLDER : ORDER_NON_FOLDER).append(",");

    sb.append(buildCreateAssignment(NodeProperty.RESOURCE_TYPE)).append(",");
    sb.append("_cedarRevision:1");
    sb.append("})");
    return sb.toString();
  }

  protected static String getOrderByExpression(String nodeAlias, List<String> sortList) {
    StringBuilder sb = new StringBuilder();
    String prefix = "";
    for (String s : sortList) {
      sb.append(prefix);
      sb.append(getOrderByExpression(nodeAlias, s));
      prefix = ", ";
    }
    return sb.toString();
  }

  protected static String getOrderByExpression(String nodeAlias, String s) {
    StringBuilder sb = new StringBuilder();
    if (s != null) {
      if (s.startsWith("-")) {
        sb.append(getCaseInsensitiveSortExpression(nodeAlias, s.substring(1)));
        sb.append(" DESC");
      } else {
        sb.append(getCaseInsensitiveSortExpression(nodeAlias, s));
        sb.append(" ASC");
      }
    }
    return sb.toString();
  }

  /**
   * A text with its accents taken off, so that "étude" sorts among the names beginning with e. A text of plain ASCII
   * has none to take off. Only the marks that Latin, Greek and Cyrillic letters carry are removed, because the marks of
   * other scripts can be vowels.
   */
  private static String withoutAccents(String text) {
    return "CASE WHEN " + text + " =~ '[ -~]*' THEN " + text
        + " ELSE reduce(plain = '', c IN split(normalize(" + text + ", NFD), '') |"
        + " CASE WHEN c =~ '[\\\\u0300-\\\\u036F]' THEN plain ELSE plain + c END) END";
  }

  private static String getCaseInsensitiveSortExpression(String nodeAlias, String fieldName) {
    StringBuilder sb = new StringBuilder();
    if (QuerySortOptions.isTextual(fieldName)) {
      if (DEFAULT_SORT_FIELD.getName().equals(fieldName)) {
        sb.append(withoutAccents(nodeAlias + "." + QuerySortOptions.getFieldName(fieldName)));
      } else {
        sb.append(" toLower(").append(nodeAlias).append(".").append(QuerySortOptions.getFieldName(fieldName)).append(")");
      }
    } else {
      sb.append(nodeAlias).append(".").append(QuerySortOptions.getFieldName(fieldName));
    }
    return sb.toString();
  }

  protected static String createFSResourceAsChildOfId(FolderServerArtifact newResource) {
    StringBuilder sb = new StringBuilder();
    sb.append(" MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.USER_ID>}})");
    sb.append(" MATCH (parent:<LABEL.FOLDER> {<PROP.ID>:$parentId})");
    if (newResource instanceof FolderServerSchemaArtifact schemaArtifact) {
      if (schemaArtifact.getPreviousVersion() != null) {
        sb.append(" MATCH (pvNode:<LABEL.RESOURCE> {<PROP.ID>:{<PH.PREVIOUS_VERSION>}})");
      }
    }
    sb.append(createFSResource("child", newResource));
    sb.append(" MERGE (user)-[:<REL.OWNS>]->(child)");
    sb.append(" MERGE (parent)-[:<REL.CONTAINS>]->(child)");
    if (newResource instanceof FolderServerSchemaArtifact schemaArtifact) {
      if (schemaArtifact.getPreviousVersion() != null) {
        sb.append("MERGE (child)-[:<REL.PREVIOUSVERSION>]->(pvNode)");
      }
    }
    sb.append(" RETURN child");
    return sb.toString();
  }

  protected static String createFSFolderAsChildOfId(FolderServerFolder newFolder) {
    return "" +
        " MATCH (user:<LABEL.USER> {<PROP.ID>:{<PH.USER_ID>}})" +
        " MATCH (parent:<LABEL.FOLDER> {<PROP.ID>:{<PH.PARENT_ID>}})" +
        createFSFolder("child", newFolder) +
        " MERGE (user)-[:<REL.OWNS>]->(child)" +
        " MERGE (parent)-[:<REL.CONTAINS>]->(child)" +
        " RETURN child";
  }

  protected static String getUserToResourceRelationDirectly(RelationLabel relationLabel, String nodeAlias) {
    return "(user)-[:" + relationLabel + "]->(" + nodeAlias + ")";
  }

  protected static String getUserToResourceRelationWithContains(RelationLabel relationLabel, String nodeAlias) {
    return "(user)-[:" + relationLabel + "]->()-[:<REL.CONTAINS>*0..]->(" + nodeAlias + ")";
  }

  protected static String getUserToResourceRelationThroughGroup(RelationLabel relationLabel, String nodeAlias) {
    return "(user)-[:<REL.MEMBEROF>*0..1]->()-[:" + relationLabel + "]->(" + nodeAlias + ")";
  }

  protected static String getUserToResourceRelationThroughGroupWithContains(RelationLabel relationLabel, String nodeAlias) {
    return "(user)-[:<REL.MEMBEROF>*0..1]->()-[:" + relationLabel + "]->()-[:<REL.CONTAINS>*0..]->(" + nodeAlias + ")";
  }

  protected static String getUserToResourceRelationThroughGroupWithContains(String relationLabels, String nodeAlias) {
    return "(user)-[:<REL.MEMBEROF>*0..1]->()-[:" + relationLabels + "]->()-[:<REL.CONTAINS>*0..]->(" + nodeAlias + ")";
  }

  /** Whether the given user or group is the built-in group that every user belongs to. */
  protected static String isEverybodyGroup(String nodeAlias) {
    return "coalesce(" + nodeAlias + ".<PROP.SPECIAL_GROUP> = '" + Neo4JFieldValues.SPECIAL_GROUP_EVERYBODY + "', false)";
  }

  protected static String getResourceRoleRelationLabels() {
    return String.join("|",
        RelationLabel.VIEWER_ROLE.toString(),
        RelationLabel.EDITOR_ROLE.toString(),
        RelationLabel.MANAGER_ROLE.toString());
  }

  /**
   * Whether the user may read the given node: they own it or a folder above it, or they or one of their
   * groups holds a role on it or on a folder above it.
   *
   * <p>Both checks walk up from the node. Written as a path from the user, the group check let Neo4j
   * walk down through everything the user's groups can see, once for every node tested. In production a
   * user's groups reach about 112,000 resources, so a search for a template's instances that tested 592
   * of them took 137 seconds; walking up, it takes 63 milliseconds.</p>
   */
  protected static String getResourcePermissionConditions(String relationPrefix, String nodeAlias) {
    return "" +
        " " + relationPrefix + " " +
        "(" +
        getUserToResourceRelationWithContains(RelationLabel.OWNS, nodeAlias) +
        " OR EXISTS { MATCH (" + nodeAlias + ")<-[:<REL.CONTAINS>*0..]-()<-[:" + getResourceRoleRelationLabels() +
        "]-(permissionGrantee) WHERE permissionGrantee = user OR (user)-[:<REL.MEMBEROF>]->(permissionGrantee) }" +
        ")";
  }

  protected static String getVersionConditions(ResourceVersionFilter version, String relationPrefix, String nodeAlias) {
    if (version == ResourceVersionFilter.LATEST) {
      return "" +
          " " + relationPrefix + " " +
          "(" +
          nodeAlias + ".<PROP.IS_LATEST_VERSION> = true" +
          " OR " +
          nodeAlias + ".<PROP.IS_LATEST_VERSION> IS NULL" +
          ")";
    } else if (version == ResourceVersionFilter.LATEST_BY_STATUS) {
      return "" +
          " " + relationPrefix + " " +
          "(" +
          nodeAlias + ".<PROP.IS_LATEST_DRAFT_VERSION> = true" +
          " OR " +
          nodeAlias + ".<PROP.IS_LATEST_PUBLISHED_VERSION> = true" +
          " OR " +
          "(" +
          nodeAlias + ".<PROP.IS_LATEST_DRAFT_VERSION> IS NULL" +
          " AND " +
          nodeAlias + ".<PROP.IS_LATEST_PUBLISHED_VERSION> IS NULL" +
          ")" +
          ")";
    } else {
      return "";
    }
  }

  protected static String getPublicationStatusConditions(String relationPrefix, String nodeAlias) {
    return "" +
        " " + relationPrefix + " " +
        "(" +
        nodeAlias + ".<PROP.PUBLICATION_STATUS> = {<PH.PUBLICATION_STATUS>}" +
        " OR " +
        nodeAlias + ".<PROP.PUBLICATION_STATUS> IS NULL" +
        ")";
  }

}
