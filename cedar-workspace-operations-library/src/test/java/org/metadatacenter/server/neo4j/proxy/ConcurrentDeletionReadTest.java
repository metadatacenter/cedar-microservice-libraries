package org.metadatacenter.server.neo4j.proxy;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.server.neo4j.CypherQuery;
import org.metadatacenter.server.neo4j.CypherQueryLiteral;
import org.metadatacenter.server.neo4j.ScratchNeo4j;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Record;
import org.neo4j.driver.Session;
import org.neo4j.driver.TransactionConfig;
import org.neo4j.driver.TransactionWork;
import org.neo4j.driver.Value;
import org.neo4j.driver.exceptions.ClientException;
import org.neo4j.driver.internal.InternalNode;
import org.neo4j.driver.internal.InternalPath;
import org.neo4j.driver.internal.InternalRecord;
import org.neo4j.driver.internal.types.InternalTypeSystem;
import org.neo4j.driver.internal.value.NodeValue;
import org.neo4j.driver.internal.value.PathValue;
import org.neo4j.driver.types.Entity;
import org.neo4j.driver.types.Node;
import org.neo4j.driver.types.Path;

import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A list read during a concurrent deletion. Neo4j reads committed state, so a node deleted after the
 * query matched it can come back with no properties.
 */
@Tag("integration")
class ConcurrentDeletionReadTest {

  private static final CypherQuery FOLDERS = new CypherQueryLiteral("MATCH (n:Folder) RETURN n ORDER BY n._id");
  private static final CypherQuery PATH =
      new CypherQueryLiteral("MATCH path=(:Folder {_id:'f1'})-[:CONTAINS*2]->(:Folder) RETURN path");
  private static final CypherQuery COLUMNS = new CypherQueryLiteral(
      "MATCH (a:Folder {_id:'f1'})-[:CONTAINS]->(b:Folder)-[:CONTAINS]->(c:Folder) RETURN *");

  private static Driver driver;

  /** Exposes the readers every proxy uses. */
  private static final class Probe extends AbstractNeo4JProxy {
    Probe(Neo4JProxies proxies) {
      super(proxies, mock(CedarConfig.class));
    }
  }

  @BeforeAll
  static void connect() {
    ScratchNeo4j.blank();
    driver = GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none());
  }

  @AfterAll
  static void disconnect() {
    driver.close();
  }

  @BeforeEach
  void threeNestedFolders() {
    ScratchNeo4j.clear();
    run("CREATE (:Folder {_id:'f1', resourceType:'folder'})-[:CONTAINS]->"
        + "(:Folder {_id:'f2', resourceType:'folder'})-[:CONTAINS]->(:Folder {_id:'f3', resourceType:'folder'})");
  }

  @Test
  void aListingLeavesOutTheResourceDeletedWhileItWasRead() throws Exception {
    var rows = rowsWithADeletion(FOLDERS, "f2");
    assertEquals(3, rows.size());
    assertEquals(1, rows.stream().filter(row -> row.get(0).asNode().size() == 0).count());

    assertEquals(List.of("f1", "f3"), firstReading(rows).executeReadGetList(FOLDERS, FileSystemResource.class)
        .stream().map(FileSystemResource::getId).toList());
    assertEquals(List.of("f1", "f3"), firstReading(rows).executeReadGetList(FOLDERS, FolderServerResourceExtract.class)
        .stream().map(FolderServerResourceExtract::getId).toList());
    assertEquals(List.of(Map.of("@id", "f1", "resourceType", "folder"), Map.of("@id", "f3", "resourceType", "folder")),
        firstReading(rows).executeReadGetMapList(FOLDERS, List.of()));
  }

  @Test
  void aListingOfDeletedResourcesAloneIsEmpty() throws Exception {
    var rows = rowsWithADeletion(FOLDERS, "f1", "f2", "f3");
    assertEquals(List.of(), firstReading(rows).executeReadGetList(FOLDERS, FileSystemResource.class));
  }

  /** The node exists, so leaving it out would report a damaged resource as a deleted one. */
  @Test
  void aNodeThatExistsWithoutPropertiesStillFailsTheListing() throws Exception {
    run("CREATE (:Folder)");
    var rows = rowsWithADeletion(FOLDERS, "f2");
    assertThrows(IllegalStateException.class,
        () -> firstReading(rows).executeReadGetList(FOLDERS, FileSystemResource.class));
  }

  @Test
  void aResourceOfAnUnknownTypeStillFailsTheListing() throws Exception {
    run("CREATE (:Folder {_id:'f4', resourceType:'not-a-type'})");
    var rows = rowsWithADeletion(FOLDERS, "f2");
    assertThrows(IllegalStateException.class,
        () -> firstReading(rows).executeReadGetList(FOLDERS, FileSystemResource.class));
  }

  @Test
  void aSingleFolderDeletedAfterItMatchedIsAbsentOnReread() throws Exception {
    var query = new CypherQueryLiteral("MATCH (n:Folder {_id:'f2'}) RETURN n");
    var matched = rowsWithADeletion(query, "f2").getFirst();
    assertNull(answering(List.of(matched)).executeReadGetOne(query, FolderServerFolder.class));
  }

  @Test
  void aSingleFolderThatStillHasNoPropertiesIsNotTreatedAsDeleted() throws Exception {
    var query = new CypherQueryLiteral("MATCH (n:Folder {_id:'f2'}) RETURN n");
    var empty = rowsWithADeletion(query, "f2").getFirst();
    var reader = answering(List.of(empty, empty));
    assertThrows(IllegalStateException.class, () -> reader.executeReadGetOne(query, FolderServerFolder.class));
  }

  @Test
  void anUnknownFolderTypeMustNotBeHiddenByARetry() throws Exception {
    run("MATCH (n:Folder {_id:'f2'}) SET n.resourceType='future-kind'");
    var query = new CypherQueryLiteral("MATCH (n:Folder {_id:'f2'}) RETURN n");
    Record unreadable;
    try (Session session = driver.session()) {
      unreadable = session.run(query.getRunnableQuery()).single();
    }
    run("MATCH (n:Folder {_id:'f2'}) DETACH DELETE n");
    // Use a real populated result for the first read, then a missing row if the proxy retries.
    var reader = answering(List.of(unreadable));
    assertThrows(IllegalStateException.class, () -> reader.executeReadGetOne(query, FolderServerFolder.class));
  }

  /** Without its middle folder the path would claim that the first folder holds the last. */
  @Test
  void aPathThatLostAFolderIsReadAgainInsteadOfShortened() throws Exception {
    for (CypherQuery query : List.of(PATH, COLUMNS)) {
      threeNestedFolders();
      var rows = rowsWithADeletion(query, "f2");
      assertEquals(1, rows.size());
      assertEquals(List.of(), firstReading(rows).executeReadGetList(query, FolderServerFolder.class));
    }
  }

  /** Neo4j fails a query outright when the deleted node is one it still has to test or walk through. */
  @Test
  void aReadThatFailsOnADeletedNodeIsReadAgain() throws Exception {
    var failures = List.of(deletedDuringRead(), deletedDuringRead());
    assertEquals(List.of("f1", "f2", "f3"), firstFailing(failures).executeReadGetList(PATH, FolderServerFolder.class)
        .stream().map(FolderServerFolder::getId).toList());
    assertEquals("f1", firstFailing(failures).executeReadGetOne(FOLDERS, FolderServerFolder.class).getId());
    assertEquals(3, firstFailing(failures).executeReadGetLong(new CypherQueryLiteral("MATCH (n:Folder) RETURN count(n)")));
    assertEquals(3, firstFailing(failures).<Integer>executeInReadTransaction(
        tx -> tx.run(FOLDERS.getRunnableQuery()).list().size(), "counting folders"));
  }

  @Test
  void aReadThatKeepsFailingOnDeletedNodesFails() throws Exception {
    var failures = Stream.generate(ConcurrentDeletionReadTest::deletedDuringRead).limit(5).toList();
    assertThrows(RuntimeException.class, () -> firstFailing(failures).executeReadGetList(PATH, FolderServerFolder.class));
  }

  @Test
  void aReadThatFailsForAnotherReasonIsNotRepeated() throws Exception {
    var failures = List.of(new ClientException("Neo.ClientError.Statement.SyntaxError", "Invalid input"));
    assertThrows(RuntimeException.class, () -> firstFailing(failures).executeReadGetList(PATH, FolderServerFolder.class));
  }

  private static ClientException deletedDuringRead() {
    return new ClientException("Neo.ClientError.Statement.EntityNotFound", "Node 7 was unexpectedly deleted");
  }

  /**
   * The rows the query reads when these folders are deleted between its match and its read. The rows are
   * read first, then the folders are deleted, and their nodes lose their properties in the rows.
   */
  private static List<Record> rowsWithADeletion(CypherQuery query, String... ids) {
    List<Record> rows;
    try (Session session = driver.session()) {
      rows = session.run(query.getRunnableQuery()).list();
      session.run("MATCH (n:Folder) WHERE n._id IN $ids DETACH DELETE n", Map.of("ids", List.of(ids))).consume();
    }
    Set<String> deleted = Set.of(ids);
    return rows.stream().map(row -> (Record) new InternalRecord(row.keys(),
        row.values().stream().map(value -> withoutDeleted(value, deleted)).toList())).toList();
  }

  private static Value withoutDeleted(Value value, Set<String> deleted) {
    if (value.hasType(InternalTypeSystem.TYPE_SYSTEM.NODE())) {
      return new NodeValue(withoutDeleted(value.asNode(), deleted));
    }
    Path path = value.asPath();
    List<Entity> entities = new ArrayList<>();
    entities.add(withoutDeleted(path.start(), deleted));
    for (Path.Segment segment : path) {
      entities.add(segment.relationship());
      entities.add(withoutDeleted(segment.end(), deleted));
    }
    return new PathValue(new InternalPath(entities));
  }

  private static Node withoutDeleted(Node node, Set<String> deleted) {
    return node.containsKey("_id") && deleted.contains(node.get("_id").asString())
        ? new InternalNode(node.id(), node.elementId(), List.of(), Map.of()) : node;
  }

  /** A reader whose first query answers these rows. Every later query reads the graph. */
  private static Probe firstReading(List<Record> rows) throws ReflectiveOperationException {
    return answering(List.of(rows));
  }

  /** A reader whose first queries fail like this. Every later query reads the graph. */
  private static Probe firstFailing(List<ClientException> failures) throws ReflectiveOperationException {
    return answering(failures);
  }

  @SuppressWarnings("unchecked")
  private static Probe answering(List<?> firstAnswers) throws ReflectiveOperationException {
    var answers = new ArrayDeque<Object>(firstAnswers);
    Session session = mock(Session.class);
    when(session.readTransaction(any(TransactionWork.class), any(TransactionConfig.class))).thenAnswer(call -> {
      Object answer = answers.poll();
      if (answer instanceof ClientException failure) {
        throw failure;
      }
      if (answer != null) {
        return answer;
      }
      try (Session graph = driver.session()) {
        return graph.readTransaction(call.<TransactionWork<Object>>getArgument(0), call.getArgument(1));
      }
    });
    Driver interrupted = mock(Driver.class);
    when(interrupted.session()).thenReturn(session);
    when(interrupted.defaultTypeSystem()).thenReturn(InternalTypeSystem.TYPE_SYSTEM);
    Neo4JProxies proxies = mock(Neo4JProxies.class);
    Field field = Neo4JProxies.class.getDeclaredField("driver");
    field.setAccessible(true);
    field.set(proxies, interrupted);
    return new Probe(proxies);
  }

  private static void run(String query) {
    try (Session session = driver.session()) {
      session.run(query).consume();
    }
  }
}
