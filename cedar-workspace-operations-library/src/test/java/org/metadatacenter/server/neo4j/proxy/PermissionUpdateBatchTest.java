package org.metadatacenter.server.neo4j.proxy;

import org.junit.jupiter.api.Test;
import org.metadatacenter.server.neo4j.cypher.query.CypherQueryBuilderCategoryPermission;
import org.metadatacenter.server.neo4j.cypher.query.CypherQueryBuilderFilesystemResourcePermission;
import org.metadatacenter.server.security.model.permission.category.CategoryRole;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PermissionUpdateBatchTest {

  @Test
  void resourceAclReplacementIsOneVersionedCypherMutation() {
    String query = CypherQueryBuilderFilesystemResourcePermission.replacePermissions();

    assertTrue(query.contains("collect(DISTINCT oldOwner) + collect(DISTINCT oldGrant)"));
    assertTrue(query.contains("FOREACH (relation IN oldRelations | DELETE relation)"));
    assertTrue(query.contains("CREATE (user)-[:VIEWER_ROLE]->(resource)"));
    assertTrue(query.contains("CREATE (user)-[:EDITOR_ROLE]->(resource)"));
    assertTrue(query.contains("CREATE (user)-[:MANAGER_ROLE]->(resource)"));
    assertTrue(query.contains("CREATE (group)-[:VIEWER_ROLE]->(resource)"));
    assertTrue(query.contains("CREATE (group)-[:EDITOR_ROLE]->(resource)"));
    assertTrue(query.contains("CREATE (group)-[:MANAGER_ROLE]->(resource)"));
    assertFalse(query.contains("CREATE (user)-[:CANREAD]"));
    assertFalse(query.contains("CREATE (user)-[:CANWRITE]"));
    assertFalse(query.contains("CREATE (group)-[:CANREAD]"));
    assertFalse(query.contains("CREATE (group)-[:CANWRITE]"));
    assertTrue(query.contains("resource._cedarAclRevision = {<PH.CURRENT_REVISION>} + 1"));
    assertTrue(query.contains("resource._cedarAclRevision AS revision"));
  }

  @Test
  void categoryAclReplacementIsOneVersionedCypherMutation() {
    String query = CypherQueryBuilderCategoryPermission.replacePermissions();

    assertTrue(query.contains("collect(DISTINCT oldGrant) AS oldGrants"));
    assertTrue(query.contains("FOREACH (grant IN oldGrants | DELETE grant)"));
    assertTrue(query.contains("MATCH (owner:<LABEL.USER>)-[:<REL.OWNSCATEGORY>]->(category)"));
    assertTrue(query.contains("CREATE (user)-[:VIEWER_ROLE]->(category)"));
    assertTrue(query.contains("CREATE (user)-[:CLASSIFIER_ROLE]->(category)"));
    assertTrue(query.contains("CREATE (user)-[:EDITOR_ROLE]->(category)"));
    assertTrue(query.contains("CREATE (user)-[:MANAGER_ROLE]->(category)"));
    assertTrue(query.contains("CREATE (group)-[:VIEWER_ROLE]->(category)"));
    assertTrue(query.contains("CREATE (group)-[:CLASSIFIER_ROLE]->(category)"));
    assertTrue(query.contains("CREATE (group)-[:EDITOR_ROLE]->(category)"));
    assertTrue(query.contains("CREATE (group)-[:MANAGER_ROLE]->(category)"));
    assertFalse(query.contains("CREATE (user)-[:CANATTACHCATEGORY]"));
    assertFalse(query.contains("CREATE (user)-[:CANWRITECATEGORY]"));
    assertFalse(query.contains("CREATE (group)-[:CANATTACHCATEGORY]"));
    assertFalse(query.contains("CREATE (group)-[:CANWRITECATEGORY]"));
    assertTrue(query.contains("category._cedarAclRevision = {<PH.CURRENT_REVISION>} + 1"));
    assertTrue(query.contains("category._cedarAclRevision AS revision"));
  }

  @Test
  void categoryQueriesUseOnlyCanonicalRelations() {
    String expectedAll = "VIEWER_ROLE|CLASSIFIER_ROLE|EDITOR_ROLE|MANAGER_ROLE";
    assertTrue(CypherQueryBuilderCategoryPermission.getVersionedPermissions().contains(expectedAll));
    assertTrue(CypherQueryBuilderCategoryPermission.replacePermissions().contains(expectedAll));
    assertTrue(CypherQueryBuilderCategoryPermission.getAuthority().contains(expectedAll));
    assertTrue(CypherQueryBuilderCategoryPermission.transferOwnership().contains(expectedAll));
    assertFalse(CypherQueryBuilderCategoryPermission.getVersionedPermissions().contains("CANATTACHCATEGORY"));
    assertFalse(CypherQueryBuilderCategoryPermission.getVersionedPermissions().contains("CANWRITECATEGORY"));

    assertTrue(CypherQueryBuilderCategoryPermission.addRoleToCategoryForUser(CategoryRole.VIEWER)
        .contains("MERGE (user)-[:VIEWER_ROLE]->(category)"));
    assertTrue(CypherQueryBuilderCategoryPermission.addRoleToCategoryForUser(CategoryRole.CLASSIFIER)
        .contains("MERGE (user)-[:CLASSIFIER_ROLE]->(category)"));
    assertFalse(CypherQueryBuilderCategoryPermission.addRoleToCategoryForUser(CategoryRole.CLASSIFIER)
        .contains("CANATTACHCATEGORY"));
    assertTrue(CypherQueryBuilderCategoryPermission.addRoleToCategoryForUser(CategoryRole.EDITOR)
        .contains("MERGE (user)-[:EDITOR_ROLE]->(category)"));
    assertTrue(CypherQueryBuilderCategoryPermission.addRoleToCategoryForUser(CategoryRole.MANAGER)
        .contains("MERGE (user)-[:MANAGER_ROLE]->(category)"));
    assertFalse(CypherQueryBuilderCategoryPermission.addRoleToCategoryForUser(CategoryRole.MANAGER)
        .contains("CANWRITECATEGORY"));
  }
}
