package org.metadatacenter.server.dao.mongodb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Collation;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import de.flapdoodle.commons.reverse.TransitionWalker;
import de.flapdoodle.embed.mongo.distribution.Version;
import de.flapdoodle.embed.mongo.transitions.Mongod;
import de.flapdoodle.embed.mongo.transitions.RunningMongodProcess;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.server.dao.ArtifactRevisionConflictException;
import org.metadatacenter.server.service.ValueConstraintService;
import org.metadatacenter.server.service.mongodb.ValueConstraintServiceMongoDB;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;

/**
 * At most one stored successor per value-constraint predecessor, enforced by the unique partial index on
 * {@code pav:previousVersion}, and the indexed successor lookup, against a real MongoDB. Each test works in a
 * collection of its own.
 */
@Tag("integration")
class ValueConstraintSuccessorTest {

  private static final String DATABASE = "cedar";
  private static final String TEXT_ID =
      "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000001";
  private static final String PREVIOUS = ValueConstraintDaoMongoDB.PREVIOUS_VERSION;
  private static final Document STRING_FILTER = new Document(PREVIOUS, new Document("$type", "string"));

  private static TransitionWalker.ReachedState<RunningMongodProcess> mongod;
  private static MongoClient client;

  private String collectionName;
  private ValueConstraintDaoMongoDB dao;

  @BeforeAll
  static void startMongo() {
    mongod = Mongod.instance().start(Version.Main.V8_0);
    var address = mongod.current().getServerAddress();
    client = MongoClients.create("mongodb://" + address.getHost() + ":" + address.getPort());
  }

  @AfterAll
  static void stopMongo() {
    if (client != null) {
      client.close();
    }
    if (mongod != null) {
      EmbeddedMongodShutdown.close(mongod);
    }
  }

  @BeforeEach
  void freshCollection() throws IOException {
    collectionName = "value-constraints-" + UUID.randomUUID().toString().substring(0, 8);
    collection().createIndex(Indexes.ascending("@id"), new IndexOptions().unique(true));
    dao = new ValueConstraintDaoMongoDB(client, DATABASE, collectionName);
    dao.create(fixture());
  }

  // ---- Initial drafts ----

  @Test
  void anInitialDraftNeedsNoSuccessorIndex() throws Exception {
    dao.create(draft(newId()));
    dao.create(draft(newId()).putNull(PREVIOUS));
    assertEquals(3L, dao.count());

    provisionSuccessorIndex();
    // Neither a missing nor a null predecessor is indexed, so any number of initial drafts can coexist.
    dao.create(draft(newId()));
    dao.create(draft(newId()).putNull(PREVIOUS));
    assertEquals(5L, dao.count());
    assertFalse(dao.hasSuccessor(TEXT_ID));
  }

  // ---- Fail closed without the index ----

  @Test
  void aSuccessorAndTheLookupRequireTheIndex() throws Exception {
    IOException refusal = assertThrows(IOException.class, () -> dao.create(successor(newId(), TEXT_ID)));
    assertTrue(refusal.getMessage().contains(collectionName), refusal.getMessage());
    assertThrows(IOException.class, () -> dao.hasSuccessor(TEXT_ID));
    assertEquals(1L, dao.count(), "a refused successor stores nothing");
  }

  @Test
  void anIndexThatDoesNotEnforceOneSuccessorDoesNotQualify() throws Exception {
    List<Consumer<MongoCollection<Document>>> unsuitable = List.of(
        c -> c.createIndex(Indexes.ascending(PREVIOUS), new IndexOptions().partialFilterExpression(STRING_FILTER)),
        c -> c.createIndex(Indexes.ascending(PREVIOUS), new IndexOptions().unique(true)),
        c -> c.createIndex(Indexes.ascending(PREVIOUS), new IndexOptions().unique(true)
            .partialFilterExpression(new Document(PREVIOUS, new Document("$exists", true)))),
        c -> c.createIndex(Indexes.ascending(PREVIOUS, "pav:version"), new IndexOptions().unique(true)
            .partialFilterExpression(STRING_FILTER)),
        c -> c.createIndex(Indexes.ascending(PREVIOUS), new IndexOptions().unique(true)
            .partialFilterExpression(STRING_FILTER).collation(Collation.builder().locale("en").collationStrength(
                com.mongodb.client.model.CollationStrength.PRIMARY).build())),
        c -> c.createIndex(Indexes.ascending(PREVIOUS), new IndexOptions().unique(true)
            .partialFilterExpression(STRING_FILTER).hidden(true)));
    for (Consumer<MongoCollection<Document>> index : unsuitable) {
      dropSecondaryIndexes();
      index.accept(collection());
      assertThrows(IOException.class, () -> dao.create(successor(newId(), TEXT_ID)));
      assertThrows(IOException.class, () -> dao.hasSuccessor(TEXT_ID));
    }
    assertEquals(1L, dao.count());

    dropSecondaryIndexes();
    // The numeric alias of the string type qualifies as well.
    collection().createIndex(Indexes.descending(PREVIOUS), new IndexOptions().unique(true)
        .partialFilterExpression(new Document(PREVIOUS, new Document("$type", 2))));
    dao.create(successor(newId(), TEXT_ID));
    assertTrue(dao.hasSuccessor(TEXT_ID));
  }

  // ---- One successor per predecessor ----

  @Test
  void theRawKeyIsThePredecessorAndASecondSuccessorIsAConflict() throws Exception {
    provisionSuccessorIndex();
    String first = newId();
    JsonNode created = dao.createWithRevision(successor(first, TEXT_ID)).content();
    assertEquals(TEXT_ID, created.path(PREVIOUS).asText());

    // The JSON key is stored as the raw Mongo key, which the partial index covers.
    Document stored = collection().find(new Document(PREVIOUS, TEXT_ID)).first();
    assertNotNull(stored);
    assertEquals(first, stored.getString("@id"));

    assertTrue(dao.hasSuccessor(TEXT_ID));
    assertFalse(dao.hasSuccessor(first));
    assertFalse(dao.hasSuccessor(newId()));

    String second = newId();
    assertThrows(ArtifactRevisionConflictException.class, () -> dao.create(successor(second, TEXT_ID)));
    assertFalse(dao.exists(second));

    // The first successor can itself be succeeded.
    dao.create(successor(newId(), first));
    assertTrue(dao.hasSuccessor(first));
    assertEquals(3L, dao.count());
  }

  @Test
  void aDraftEditThatTakesAnotherPredecessorIsAConflict() throws Exception {
    provisionSuccessorIndex();
    dao.create(successor(newId(), TEXT_ID));
    String other = newId();
    dao.create(draft(other));

    assertThrows(ArtifactRevisionConflictException.class, () -> dao.update(other, successor(other, TEXT_ID), 1L));
    assertEquals(1L, dao.getRevision(other));
    assertFalse(dao.find(other).has(PREVIOUS));
  }

  @Test
  void aPredecessorThatTheIndexCouldNotCoverIsRefused() throws Exception {
    provisionSuccessorIndex();
    String self = newId();
    List<ObjectNode> refused = List.of(
        draft(newId()).put(PREVIOUS, 7),
        withObjectPredecessor(draft(newId())),
        draft(newId()).put(PREVIOUS, ""),
        draft(newId()).put(PREVIOUS, "https://repo.metadatacenter.org/template-fields/" + UUID.randomUUID()),
        successor(self, self));
    for (ObjectNode document : refused) {
      assertThrows(IllegalArgumentException.class, () -> dao.create(document), document.toString());
    }
    assertEquals(1L, dao.count());
  }

  /** Concurrent successors of one predecessor: exactly one is stored, every other is a revision conflict. */
  @Test
  void racingSuccessorsStoreExactlyOne() throws Exception {
    provisionSuccessorIndex();
    for (int round = 0; round < 10; round++) {
      String predecessor = newId();
      dao.create(draft(predecessor).put("bibo:status", "bibo:published"));
      CountDownLatch start = new CountDownLatch(1);
      List<CompletableFuture<Boolean>> writers = new ArrayList<>();
      for (int w = 0; w < 8; w++) {
        writers.add(CompletableFuture.supplyAsync(() -> {
          try {
            ObjectNode body = successor(newId(), predecessor);
            start.await();
            dao.create(body);
            return true;
          } catch (ArtifactRevisionConflictException lost) {
            return false;
          } catch (Exception e) {
            throw new RuntimeException(e);
          }
        }));
      }
      start.countDown();
      long stored = 0;
      for (CompletableFuture<Boolean> writer : writers) {
        if (writer.get(30, TimeUnit.SECONDS)) {
          stored++;
        }
      }
      assertEquals(1L, stored, "round " + round + ": one writer wins");
      assertEquals(1L, collection().countDocuments(new Document(PREVIOUS, predecessor)), "round " + round);
      assertTrue(dao.hasSuccessor(predecessor), "round " + round);
    }
  }

  // ---- Service ----

  @Test
  void theServiceAnswersFromTheStoreAndOtherStoresRefuse() throws Exception {
    var service = new ValueConstraintServiceMongoDB(client, DATABASE, collectionName);
    assertThrows(IOException.class, () -> service.hasSuccessor(TEXT_ID), "no index, no answer");
    provisionSuccessorIndex();
    assertFalse(service.hasSuccessor(TEXT_ID));
    service.createValueConstraintWithRevision(successor(newId(), TEXT_ID));
    assertTrue(service.hasSuccessor(TEXT_ID));
    assertThrows(ArtifactRevisionConflictException.class,
        () -> service.createValueConstraintWithRevision(successor(newId(), TEXT_ID)));

    @SuppressWarnings("unchecked")
    ValueConstraintService<String, JsonNode> other = mock(ValueConstraintService.class, CALLS_REAL_METHODS);
    assertThrows(IOException.class, () -> other.hasSuccessor(TEXT_ID), "an implementor without a lookup refuses");
  }

  // ---- Helpers ----

  private void provisionSuccessorIndex() {
    collection().createIndex(Indexes.ascending(PREVIOUS),
        new IndexOptions().unique(true).partialFilterExpression(STRING_FILTER));
  }

  private void dropSecondaryIndexes() {
    for (Document index : collection().listIndexes().into(new ArrayList<>())) {
      String name = index.getString("name");
      Document key = index.get("key", Document.class);
      if (!"_id_".equals(name) && !(key.size() == 1 && key.containsKey("@id"))) {
        collection().dropIndex(name);
      }
    }
  }

  private MongoCollection<Document> collection() {
    return client.getDatabase(DATABASE).getCollection(collectionName);
  }

  private static ObjectNode withObjectPredecessor(ObjectNode document) {
    document.putObject(PREVIOUS).put("@id", TEXT_ID);
    return document;
  }

  private static ObjectNode successor(String id, String predecessor) throws IOException {
    return draft(id).put(PREVIOUS, predecessor);
  }

  private static ObjectNode draft(String id) throws IOException {
    return fixture().put("@id", id).put("pav:version", "1.2.3").put("bibo:status", "bibo:draft");
  }

  private static String newId() {
    return "https://repo.metadatacenter.orgx/value-constraints/" + UUID.randomUUID();
  }

  private static ObjectNode fixture() throws IOException {
    try (InputStream input = ValueConstraintSuccessorTest.class.getResourceAsStream(
        "/value-constraints/definitions/text.json")) {
      assertNotNull(input);
      return (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(input);
    }
  }
}
