package org.metadatacenter.neo4j.harness;

import org.apache.lucene.util.Version;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.harness.Neo4j;
import org.neo4j.harness.Neo4jBuilders;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Starts the harness on the Lucene release cedar-parent manages, then writes to and queries each
 * kind of index Neo4j keeps in Lucene. Without the restored codec class the harness fails to start.
 */
@Tag("integration")
class Neo4jHarnessLuceneTest {

  private static Neo4j neo4j;
  private static GraphDatabaseService database;

  @BeforeAll
  static void start() {
    neo4j = Neo4jBuilders.newInProcessBuilder().withDisabledServer().build();
    database = neo4j.defaultDatabaseService();
  }

  @AfterAll
  static void stop() {
    if (neo4j != null) {
      neo4j.close();
    }
  }

  @Test
  void runsOnTheLuceneLineOpenSearchRequires() {
    assertTrue(Version.LATEST.onOrAfter(Version.LUCENE_9_12_0),
        "The harness must run on the Lucene that OpenSearch requires, found " + Version.LATEST);
  }

  @Test
  void writesAndQueriesTextIndexes() {
    database.executeTransactionally("CREATE TEXT INDEX text_name FOR (n:Text) ON (n.name)");
    database.executeTransactionally("CREATE FULLTEXT INDEX fulltext_name FOR (n:Text) ON EACH [n.name]");
    database.executeTransactionally("CALL db.awaitIndexes(60)");
    database.executeTransactionally("CREATE (:Text {name: 'embedded graph'})");

    assertEquals(1L, count("MATCH (n:Text) WHERE n.name CONTAINS 'graph' RETURN count(n) AS c"));
    assertEquals(1L, count("CALL db.index.fulltext.queryNodes('fulltext_name', 'embedded') YIELD node "
        + "RETURN count(node) AS c"));
  }

  @Test
  void writesAndQueriesAVectorIndex() {
    database.executeTransactionally("CREATE VECTOR INDEX vector_embedding FOR (n:Vector) ON (n.embedding) "
        + "OPTIONS {indexConfig: {`vector.dimensions`: 2, `vector.similarity_function`: 'cosine'}}");
    database.executeTransactionally("CALL db.awaitIndexes(60)");
    database.executeTransactionally("CREATE (:Vector {embedding: [1.0, 2.0]})");

    assertEquals(1L, count("CALL db.index.vector.queryNodes('vector_embedding', 1, [1.0, 2.0]) YIELD node "
        + "RETURN count(node) AS c"));
  }

  private static long count(String query) {
    return database.executeTransactionally(query, Map.of(), result -> (Long) result.next().get("c"));
  }
}
