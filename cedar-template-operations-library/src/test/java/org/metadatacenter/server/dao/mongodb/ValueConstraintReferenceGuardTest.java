package org.metadatacenter.server.dao.mongodb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoSocketException;
import com.mongodb.ServerAddress;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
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
import org.metadatacenter.server.dao.ValueConstraintReferencedException;
import org.metadatacenter.server.dao.ValueConstraintUsage;
import org.metadatacenter.server.dao.mongodb.ValueConstraintReferenceGuard.Collections;
import org.metadatacenter.server.dao.mongodb.ValueConstraintReferenceGuard.Limits;
import org.metadatacenter.server.dao.mongodb.ValueConstraintReferenceGuard.Referrer;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The authoritative value-constraint reference check and its coordination with referring writes, against a real
 * MongoDB. Referring documents are inserted directly, as any stored version of any user would be, so the check
 * can not lean on search, the graph or permissions. Each test works in collections of its own.
 */
@Tag("integration")
class ValueConstraintReferenceGuardTest {

  private static final String DATABASE = "cedar";
  private static final String TEXT_ID =
      "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000001";
  private static final String TEXT_VERSION = "1.2.2";
  private static final String NUMERIC_ID =
      "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000002";

  private static TransitionWalker.ReachedState<RunningMongodProcess> mongod;
  private static MongoClient client;

  private Collections collections;
  private ValueConstraintDaoMongoDB dao;
  private ValueConstraintReferenceGuard guard;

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
  void freshCollections() throws IOException {
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    collections = new Collections(indexed("fields-" + suffix), indexed("elements-" + suffix),
        indexed("templates-" + suffix), indexed("value-constraints-" + suffix));
    dao = new ValueConstraintDaoMongoDB(client, DATABASE, collections.valueConstraints());
    guard = new ValueConstraintReferenceGuard(client, DATABASE, collections);
    dao.create(fixture("text"));
    dao.create(fixture("numeric"));
  }

  @Test
  void instancesPreserveAnAnswerNamedLikeTheInternalReferenceList() throws Exception {
    String name = "instances-" + UUID.randomUUID();
    TemplateInstanceDaoMongoDB instances = new TemplateInstanceDaoMongoDB(client, DATABASE, name);
    String id = newId("template-instances");
    String key = GenericLDDaoMongoDB.INTERNAL_REFERENCES_FIELD;
    ObjectNode body = JsonMapper.MAPPER.createObjectNode().put("@id", id);
    body.putObject(key).put("@value", "first");
    var created = instances.createWithRevision(body);
    assertEquals("first", created.content().path(key).path("@value").asText());
    assertEquals("first", instances.find(id).path(key).path("@value").asText());
    body.putObject(key).put("@value", "second");
    instances.update(id, body, created.revision());
    assertEquals("second", instances.find(id).path(key).path("@value").asText());
  }

  // ---- What counts as a reference ----

  @Test
  void stringsDescriptionsAndUnrelatedArtifactsDoNotCount() throws Exception {
    insert(collections.fields(), Map.of("@id", newId("template-fields"),
        "schema:description", "Uses " + TEXT_ID,
        "_valueConstraints", Map.of("requiredValue", false, "regex", TEXT_ID)));
    // A reference-shaped object outside a rule block is ordinary metadata.
    insert(collections.templates(), Map.of("@id", newId("templates"),
        "annotations", Map.of("type", "reference", "id", TEXT_ID)));
    insert(collections.elements(), Map.of("@id", newId("template-elements"),
        "properties", Map.of("f", binding(NUMERIC_ID, "1.3.3"))));

    assertEquals(new ValueConstraintUsage(0, 0, 0, 0, 0), guard.usage(TEXT_ID));
    dao.delete(TEXT_ID, 1L, guard);
    assertFalse(dao.exists(TEXT_ID));
    assertTrue(dao.exists(NUMERIC_ID));
  }

  @Test
  void everyKindAndPositionCountsOncePerDocument() throws Exception {
    // A field binding, used twice in one document: one use.
    Map<String, Object> field = new java.util.LinkedHashMap<>(binding(TEXT_ID, TEXT_VERSION));
    field.put("@id", newId("template-fields"));
    field.put("items", binding(TEXT_ID, TEXT_VERSION));
    insert(collections.fields(), field);
    // A repeated field nested in an element.
    insert(collections.elements(), Map.of("@id", newId("template-elements"),
        "properties", Map.of("repeated", Map.of("type", "array", "items", binding(TEXT_ID, TEXT_VERSION)))));
    // A template with an element with a field.
    insert(collections.templates(), Map.of("@id", newId("templates"),
        "properties", Map.of("e", Map.of("properties", Map.of("f", binding(TEXT_ID, TEXT_VERSION))))));
    // An intersection operand and an exclusion in other value constraints.
    insert(collections.valueConstraints(), Map.of("@id", newId("value-constraints"),
        "_valueConstraints", Map.of("values", List.of(Map.of("type", "intersection",
            "of", List.of(Map.of("type", "class", "termIri", "x"), operand(TEXT_ID)))))));
    insert(collections.valueConstraints(), Map.of("@id", newId("value-constraints"),
        "_valueConstraints", Map.of("values", List.of(), "exclude", List.of(operand(TEXT_ID)))));

    assertEquals(new ValueConstraintUsage(1, 1, 1, 2, 0), guard.usage(TEXT_ID));
    ValueConstraintReferencedException refused =
        assertThrows(ValueConstraintReferencedException.class, () -> dao.delete(TEXT_ID, 1L, guard));
    assertFalse(refused.getMessage().contains("template-fields"), "the referrer is never named");
    assertNotNull(dao.findPublishedRevision(TEXT_ID, TEXT_VERSION), "the fence is lifted after a refusal");
  }

  @Test
  void aSharedScanCountsEveryKindOncePerTargetEvenForReferencesBetweenParticipants() throws Exception {
    // Count field collection queries to distinguish a shared scan from two correct but independent answers.
    var reads = new java.util.concurrent.atomic.AtomicInteger();
    var address = mongod.current().getServerAddress();
    var settings = MongoClientSettings.builder()
        .applyToClusterSettings(b -> b.hosts(List.of(new ServerAddress(address.getHost(), address.getPort()))))
        .addCommandListener(new com.mongodb.event.CommandListener() {
          @Override
          public void commandStarted(com.mongodb.event.CommandStartedEvent event) {
            if ("find".equals(event.getCommandName())
                && collections.fields().equals(event.getCommand().getString("find").getValue())) {
              reads.incrementAndGet();
            }
          }
        }).build();
    insert(collections.fields(), Map.of("items", List.of(binding(TEXT_ID, TEXT_VERSION), binding(TEXT_ID, TEXT_VERSION),
        binding(NUMERIC_ID, TEXT_VERSION))));
    insert(collections.elements(), Map.of("child", binding(TEXT_ID, TEXT_VERSION)));
    insert(collections.templates(), Map.of("field", binding(TEXT_ID, TEXT_VERSION)));
    raw(collections.valueConstraints()).updateOne(new Document("@id", NUMERIC_ID),
        new Document("$set", new Document("pav:previousVersion", TEXT_ID)
            .append("_valueConstraints.exclude", List.of(operand(TEXT_ID), operand(NUMERIC_ID)))));
    try (var observed = MongoClients.create(settings)) {
      guard = new ValueConstraintReferenceGuard(observed, DATABASE, collections, Limits.DEFAULT, 2, Duration.ofSeconds(2));
      assertEquals(List.of(4L, 1L), countTogether());
      assertEquals(1, reads.get());
    }
  }

  @Test
  void anInFlightWriteProtectsOnlyItsOwnTargetInASharedScan() throws Exception {
    guard = new ValueConstraintReferenceGuard(client, DATABASE, collections, Limits.DEFAULT, 2, Duration.ofSeconds(2));
    var field = withId(binding(TEXT_ID, TEXT_VERSION), newId("template-fields"));
    guard.write(Referrer.FIELD, json(field), -1L, () -> {
      try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
        var referenced = pool.submit(() -> assertThrows(ValueConstraintReferencedException.class,
            () -> dao.delete(TEXT_ID, 1L, guard)));
        dao.delete(NUMERIC_ID, 1L, guard);
        referenced.get(10, TimeUnit.SECONDS);
      } catch (Exception e) {
        throw new IOException(e);
      }
      return insert(collections.fields(), field);
    });
    assertNotNull(dao.findPublishedRevision(TEXT_ID, TEXT_VERSION));
    assertFalse(dao.exists(NUMERIC_ID));
    assertEquals(1L, guard.usage(TEXT_ID).fields());
  }

  @Test
  void unreadableDocumentsAndExceededBoundsRefuseTheEntireScanAndReleaseBothFences() throws Exception {
    insert(collections.fields(), Map.of("@id", newId("template-fields")));
    for (var limits : List.of(new Limits(512, 1000, 10, 1L, 10, Duration.ofMinutes(1), 10), Limits.DEFAULT)) {
      if (limits == Limits.DEFAULT) {
        insert(collections.templates(), Map.of("_valueConstraintRef", Map.of("version", "1.0.0")));
      }
      guard = new ValueConstraintReferenceGuard(client, DATABASE, collections, limits, 2, Duration.ofSeconds(2));
      try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
        var first = pool.submit(() -> assertThrows(IOException.class, () -> dao.delete(TEXT_ID, 1L, guard)));
        assertThrows(IOException.class, () -> dao.delete(NUMERIC_ID, 1L, guard));
        first.get(10, TimeUnit.SECONDS);
      }
      assertNotNull(dao.findPublishedRevision(TEXT_ID, TEXT_VERSION));
      assertTrue(dao.exists(NUMERIC_ID));
      assertEquals(0L, raw(collections.valueConstraints()).countDocuments(
          new Document(TemplateReferenceGuard.DELETION_TOKEN, new Document("$exists", true))));
    }
  }

  // Hold each fence through the count but deliberately refuse the final delete, including on a zero.
  private List<Long> countTogether() throws Exception {
    try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
      var first = pool.submit(() -> countWhileFenced(TEXT_ID));
      var second = pool.submit(() -> countWhileFenced(NUMERIC_ID));
      return List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
    }
  }

  private long countWhileFenced(String id) {
    long[] result = {-1};
    assertThrows(ValueConstraintReferencedException.class, () -> dao.delete(id, 1L, target -> {
      result[0] = guard.countReferences(target);
      return 1L;
    }));
    return result[0];
  }

  @Test
  void anOlderStoredVersionStillBlocksAndTheLastRemovalAllowsDeletion() throws Exception {
    String older = newId("template-fields");
    String newer = newId("template-fields");
    insert(collections.fields(), withId(binding(TEXT_ID, TEXT_VERSION), older));
    insert(collections.fields(), Map.of("@id", newer, "pav:previousVersion", older,
        "_valueConstraints", Map.of("requiredValue", true)));

    assertThrows(ValueConstraintReferencedException.class, () -> dao.delete(TEXT_ID, 1L, guard));

    raw(collections.fields()).deleteOne(new Document("@id", older));
    dao.delete(TEXT_ID, 1L, guard);
    assertFalse(dao.exists(TEXT_ID));
    assertThrows(ArtifactRevisionConflictException.class, () -> guard.write(Referrer.FIELD,
        json(withId(binding(TEXT_ID, TEXT_VERSION), newId("template-fields"))), -1L, () -> {
          throw new AssertionError("a write must not bind a deleted revision");
        }));
  }

  @Test
  void aValueConstraintsOwnOperandDoesNotRetainIt() throws Exception {
    raw(collections.valueConstraints()).updateOne(new Document("@id", TEXT_ID),
        new Document("$set", new Document("_valueConstraints.exclude", List.of(operand(TEXT_ID)))));

    dao.delete(TEXT_ID, 1L, guard);
    assertFalse(dao.exists(TEXT_ID));
  }

  @Test
  void backfillIsRepeatableAndOnlyAddsThePrivateIndexToReadableLegacyDocuments() throws Exception {
    String id = newId("template-fields");
    var original = new Document(withId(binding(TEXT_ID, TEXT_VERSION), id))
        .append(GenericLDDaoMongoDB.INTERNAL_REVISION_FIELD, 9L);
    var fields = raw(collections.fields());
    fields.insertOne(original);
    insert(collections.templates(), Map.of("@id", newId("templates")));
    insert(collections.elements(), Map.of("@id", newId("template-elements"),
        "_valueConstraintRef", Map.of("version", "1.0.0")));
    assertEquals(new ValueConstraintReferenceGuard.BackfillResult(2, 0, 1), guard.backfillReferences(false));
    assertEquals(original, fields.find().first());
    assertEquals(new ValueConstraintReferenceGuard.BackfillResult(2, 2, 1), guard.backfillReferences(true));
    String key = GenericLDDaoMongoDB.INTERNAL_REFERENCES_FIELD;
    assertEquals(new Document(original).append(key, List.of(TEXT_ID)), fields.find().first());
    assertEquals(List.of(), raw(collections.templates()).find().first().get(key));
    assertFalse(raw(collections.elements()).find().first().containsKey(key));
    assertEquals(new ValueConstraintReferenceGuard.BackfillResult(0, 0, 1), guard.backfillReferences(true));
    assertThrows(IOException.class, () -> guard.findReferrers(TEXT_ID));
  }

  @Test
  void backfillDoesNotOverwriteConcurrentReplacementsOrRecreatedDocuments() {
    var fields = raw(collections.fields());
    String id = newId("template-fields");
    var original = new Document("@id", id);
    fields.insertOne(original);
    String revision = GenericLDDaoMongoDB.INTERNAL_REVISION_FIELD;
    var legacy = ValueConstraintReferenceGuard.referenceUpdate(original, java.util.Set.of());
    fields.updateOne(new Document("@id", id), new Document("$set", new Document(revision, 1L)));
    assertEquals(0, fields.bulkWrite(List.of(legacy)).getMatchedCount());
    var revisionOne = ValueConstraintReferenceGuard.referenceUpdate(fields.find().first(), java.util.Set.of());
    fields.updateOne(new Document("@id", id), new Document("$set", new Document(revision, 2L)));
    assertEquals(0, fields.bulkWrite(List.of(revisionOne)).getMatchedCount());
    fields.deleteOne(new Document("@id", id));
    fields.insertOne(new Document("@id", id).append(revision, 1L));
    assertEquals(0, fields.bulkWrite(List.of(revisionOne)).getMatchedCount());
  }

  // ---- Failing closed ----

  @Test
  void anUnreadableStoredReferenceRefusesEveryDeletion() throws Exception {
    insert(collections.templates(), Map.of("@id", newId("templates"),
        "properties", Map.of("f", Map.of("_valueConstraintRef", Map.of("version", "1.0.0")))));

    assertThrows(IOException.class, () -> dao.delete(TEXT_ID, 1L, guard));
    assertTrue(dao.exists(TEXT_ID));
    assertNotNull(dao.findPublishedRevision(TEXT_ID, TEXT_VERSION));
  }

  @Test
  void aCheckBeyondItsBoundsRefuses() throws Exception {
    for (int i = 0; i < 3; i++) {
      insert(collections.fields(), Map.of("@id", newId("template-fields")));
    }
    var tight = new ValueConstraintReferenceGuard(client, DATABASE, collections,
        new Limits(512, 1_000, 10, 3L, 10, Duration.ofMinutes(1), 10));
    // Three fields and the other value constraint; the revision being deleted is not read.
    assertThrows(IOException.class, () -> dao.delete(TEXT_ID, 1L, tight), "four documents exceed three");

    var shallow = new ValueConstraintReferenceGuard(client, DATABASE, collections,
        new Limits(2, 1_000, 10, 100L, 10, Duration.ofMinutes(1), 10));
    assertThrows(IOException.class, () -> dao.delete(TEXT_ID, 1L, shallow));
    assertTrue(dao.exists(TEXT_ID));
  }

  @Test
  void anUnreachableStoreRefuses() {
    MongoClient unreachable = MongoClients.create(MongoClientSettings.builder()
        .applyToClusterSettings(cluster -> cluster.hosts(List.of(new ServerAddress("127.0.0.1", 1)))
            .serverSelectionTimeout(200, TimeUnit.MILLISECONDS)).build());
    try (unreachable) {
      var offline = new ValueConstraintReferenceGuard(unreachable, DATABASE, collections);
      assertThrows(IOException.class, () -> offline.countReferences(TEXT_ID));
      assertThrows(IOException.class, () -> offline.usage(TEXT_ID));
    }
  }

  @Test
  void anUnfencedCountRefuses() {
    assertThrows(IOException.class, () -> guard.countReferences(TEXT_ID));
  }

  // ---- Writers ----

  @Test
  void aWriterBindsOnlyAnExactPublishedRevision() throws Exception {
    String field = newId("template-fields");
    guard.write(Referrer.FIELD, json(withId(binding(TEXT_ID, TEXT_VERSION), field)), -1L,
        () -> insert(collections.fields(), withId(binding(TEXT_ID, TEXT_VERSION), field)));
    assertEquals(1L, guard.usage(TEXT_ID).fields());
    assertEquals(0L, reservations().countDocuments(), "a completed write leaves no reservation");

    String draft = "https://repo.metadatacenter.orgx/value-constraints/" + UUID.randomUUID();
    ObjectNode draftBody = fixture("text").put("@id", draft).put("pav:version", "0.0.1")
        .put("bibo:status", "bibo:draft");
    dao.create(draftBody);
    for (Map<String, Object> refused : List.of(binding(TEXT_ID, "1.2.3"), binding(draft, "0.0.1"))) {
      assertThrows(ArtifactRevisionConflictException.class,
          () -> guard.write(Referrer.FIELD, json(refused), -1L, () -> {
            throw new AssertionError("an unpublished or different revision must not be bound");
          }));
    }
    assertThrows(IllegalArgumentException.class, () -> guard.write(Referrer.FIELD,
        json(Map.of("_valueConstraintRef", Map.of("id", TEXT_ID))), -1L, () -> null));
    assertEquals(0L, reservations().countDocuments());
  }

  @Test
  void aWriteWithoutReferencesTakesNoReservation() throws Exception {
    AtomicBoolean ran = new AtomicBoolean();
    guard.write(Referrer.TEMPLATE, json(Map.of("description", TEXT_ID)), -1L, () -> {
      assertEquals(0L, reservations().countDocuments());
      ran.set(true);
      return null;
    });
    assertTrue(ran.get());
  }

  /** A deletion that starts while a referring write is in flight is refused; the write then completes. */
  @Test
  void anInFlightWriteBlocksTheDeletion() throws Exception {
    String field = newId("template-fields");
    guard.write(Referrer.FIELD, json(withId(binding(TEXT_ID, TEXT_VERSION), field)), -1L, () -> {
      assertThrows(ValueConstraintReferencedException.class, () -> dao.delete(TEXT_ID, 1L, guard));
      return insert(collections.fields(), withId(binding(TEXT_ID, TEXT_VERSION), field));
    });
    assertTrue(dao.exists(TEXT_ID));
    assertEquals(1L, guard.usage(TEXT_ID).fields());
  }

  @Test
  void predecessorIsProtectedBothWhileInFlightAndAfterTheSuccessorIsStored() throws Exception {
    var successor = Map.<String, Object>of("@id", newId("value-constraints"), "pav:previousVersion", TEXT_ID);
    guard.write(Referrer.VALUE_CONSTRAINT, json(successor), -1L, () -> {
      assertThrows(ValueConstraintReferencedException.class, () -> dao.delete(TEXT_ID, 1L, guard));
      return insert(collections.valueConstraints(), successor);
    });
    assertEquals(0L, reservations().countDocuments());
    assertThrows(ValueConstraintReferencedException.class, () -> dao.delete(TEXT_ID, 1L, guard));
    assertTrue(dao.exists(TEXT_ID));
  }

  @Test
  void aSuccessorThatLostTheRaceToADeletionNeverWrites() throws Exception {
    var successor = Map.<String, Object>of("@id", newId("value-constraints"), "pav:previousVersion", TEXT_ID);
    dao.delete(TEXT_ID, 1L, id -> {
      assertThrows(ArtifactRevisionConflictException.class, () -> guard.write(Referrer.VALUE_CONSTRAINT,
          json(successor), -1L, () -> insert(collections.valueConstraints(), successor)));
      return guard.countReferences(id);
    });
    assertFalse(dao.exists(TEXT_ID));
    assertFalse(dao.exists((String) successor.get("@id")));
  }

  @Test
  void aRetryCanTakeOverAnInterruptedDeletionButMustStillCheckReferences() throws Exception {
    raw(collections.valueConstraints()).updateOne(new Document("@id", TEXT_ID),
        new Document("$set", new Document(TemplateReferenceGuard.DELETION_TOKEN, "abandoned")));
    insert(collections.fields(), withId(binding(TEXT_ID, TEXT_VERSION), newId("template-fields")));
    assertThrows(ValueConstraintReferencedException.class, () -> dao.delete(TEXT_ID, 1L, guard));
    assertNotNull(dao.findPublishedRevision(TEXT_ID, TEXT_VERSION));
  }

  @Test
  void anExpiredDeletionFenceDoesNotLeaveAPublishedRevisionUnbindable() throws Exception {
    raw(collections.valueConstraints()).updateOne(new Document("@id", TEXT_ID),
        new Document("$set", new Document(TemplateReferenceGuard.DELETION_TOKEN, "crashed")
            .append(TemplateReferenceGuard.DELETION_TOKEN_EXPIRES_AT, new java.util.Date(System.currentTimeMillis() - 60_000L))));
    assertNotNull(dao.findPublishedRevision(TEXT_ID, TEXT_VERSION));
  }

  @Test
  void findReferrersListsBoundSchemasAndExcludesVersionSuccessors() throws Exception {
    String fieldId = newId("template-fields");
    String templateId = newId("templates");
    insert(collections.fields(), withId(binding(TEXT_ID, TEXT_VERSION), fieldId));
    insert(collections.templates(), withId(Map.of("properties", Map.of("code", binding(TEXT_ID, TEXT_VERSION))), templateId));
    insert(collections.valueConstraints(), Map.of("@id", newId("value-constraints"), "pav:previousVersion", TEXT_ID));

    List<String> referrers = guard.findReferrers(TEXT_ID);
    assertEquals(List.of(fieldId, templateId).stream().sorted().toList(), referrers);
    assertThrows(org.metadatacenter.exception.ArtifactServerResourceNotFoundException.class,
        () -> guard.findReferrers(newId("value-constraints")));
  }

  /**
   * A document written through a store records the revisions it references, so the usage listing finds it through
   * the index and reads its identity alone. A document stored before references were recorded is still found, by
   * reading it in full. The listing agrees with the authoritative inventory, and never reads the unrelated documents
   * the authoritative inventory has to walk.
   */
  @Test
  void findReferrersReadsRecordedReferencesThroughTheIndexAndWalksOnlyUnrecordedDocuments() throws Exception {
    guard.ensureReferenceIndexes();
    var fields = new TemplateFieldDaoMongoDB(client, DATABASE, collections.fields(), guard);
    var elements = new TemplateElementDaoMongoDB(client, DATABASE, collections.elements(), guard);
    String recordedField = newId("template-fields");
    fields.create(json(withId(binding(TEXT_ID, TEXT_VERSION), recordedField)));
    String recordedElement = newId("template-elements");
    elements.create(json(Map.of("@id", recordedElement,
        "properties", Map.of("f", Map.of("items", binding(TEXT_ID, TEXT_VERSION))))));
    String recordedConstraint = newId("value-constraints");
    ObjectNode composed = fixture("text").put("@id", recordedConstraint).put("pav:version", "0.0.1")
        .put("bibo:status", "bibo:draft");
    composed.putObject("_valueConstraints").put("datatype", "iri")
        .set("values", JsonMapper.MAPPER.valueToTree(List.of(operand(TEXT_ID))));
    dao.create(composed);
    // Written before references were recorded: no internal key.
    String legacyTemplate = newId("templates");
    insert(collections.templates(), withId(Map.of("properties", Map.of("code", binding(TEXT_ID, TEXT_VERSION))),
        legacyTemplate));
    // Recorded documents that reference nothing, or another revision, are never read by the listing.
    for (int i = 0; i < 12; i++) {
      fields.create(json(Map.of("@id", newId("template-fields"), "schema:name", "Unrelated " + i)));
    }
    fields.create(json(withId(binding(NUMERIC_ID, "1.3.3"), newId("template-fields"))));

    Document stored = raw(collections.fields()).find(new Document("@id", recordedField)).first();
    assertNotNull(stored);
    assertEquals(List.of(TEXT_ID), stored.getList(GenericLDDaoMongoDB.INTERNAL_REFERENCES_FIELD, String.class));
    assertFalse(fields.find(recordedField).has(GenericLDDaoMongoDB.INTERNAL_REFERENCES_FIELD),
        "the recorded references are never served");
    Document unrelated = raw(collections.fields()).find(new Document("schema:name", "Unrelated 0")).first();
    assertNotNull(unrelated);
    assertEquals(List.of(), unrelated.getList(GenericLDDaoMongoDB.INTERNAL_REFERENCES_FIELD, String.class));

    List<String> expected = java.util.stream.Stream.of(recordedField, recordedElement, recordedConstraint,
        legacyTemplate).sorted().toList();
    assertEquals(expected, guard.findReferrers(TEXT_ID));
    assertEquals(expected, guard.deletionReferences(List.of(TEXT_ID)).get(TEXT_ID),
        "the listing agrees with the authoritative inventory");

    // Four matches and one unrecorded document fit in five reads; the twenty stored documents do not.
    var tight = new ValueConstraintReferenceGuard(client, DATABASE, collections,
        new Limits(512, 1_000, 10, 5L, 10, Duration.ofMinutes(1), 10));
    assertEquals(expected, tight.findReferrers(TEXT_ID));
    assertThrows(IOException.class, () -> tight.deletionReferences(List.of(TEXT_ID)),
        "the authoritative inventory still walks every stored document");
  }

  /** A replacement records its references again, so a binding that is removed stops being listed. */
  @Test
  void aReplacementRecordsItsReferencesAgain() throws Exception {
    var fields = new TemplateFieldDaoMongoDB(client, DATABASE, collections.fields(), guard);
    String field = newId("template-fields");
    var created = fields.createWithRevision(json(withId(binding(TEXT_ID, TEXT_VERSION), field)));
    assertEquals(List.of(field), guard.findReferrers(TEXT_ID));
    fields.update(field, json(Map.of("@id", field, "schema:name", "No longer bound")), created.revision());
    assertEquals(List.of(), guard.findReferrers(TEXT_ID));
    Document stored = raw(collections.fields()).find(new Document("@id", field)).first();
    assertNotNull(stored);
    assertEquals(List.of(), stored.getList(GenericLDDaoMongoDB.INTERNAL_REFERENCES_FIELD, String.class));
  }

  /** Defining the reference index again is a no-op, and the listing's lookup reads it. */
  @Test
  void theReferenceIndexIsDefinedIdempotentlyAndServesTheLookup() throws Exception {
    guard.ensureReferenceIndexes();
    guard.ensureReferenceIndexes();
    for (String collection : List.of(collections.fields(), collections.elements(), collections.templates(),
        collections.valueConstraints())) {
      List<Document> indexes = raw(collection).listIndexes().into(new java.util.ArrayList<>());
      assertEquals(1, indexes.stream().filter(index -> ValueConstraintReferenceGuard.REFERENCES_INDEX
          .equals(index.getString("name"))).count(), collection + ": " + indexes);
    }
    String plan = raw(collections.fields())
        .find(new Document(GenericLDDaoMongoDB.INTERNAL_REFERENCES_FIELD, TEXT_ID)).explain().toJson();
    assertTrue(plan.contains("IXSCAN") && plan.contains(ValueConstraintReferenceGuard.REFERENCES_INDEX), plan);
  }

  @Test
  void anExpiredCreateReservationIsReapedSoDeletionCanProceed() throws Exception {
    reservations().insertOne(new Document("_id", "crashed-create")
        .append("valueConstraintIds", List.of(TEXT_ID))
        .append("referrer", Referrer.FIELD.name())
        .append("referrerId", newId("template-fields"))
        .append("expectedRevision", -1L)
        .append("expiresAt", new java.util.Date(System.currentTimeMillis() - 60_000L)));
    dao.delete(TEXT_ID, 1L, guard);
    assertFalse(dao.exists(TEXT_ID));
    assertEquals(0L, reservations().countDocuments());
  }

  /** A write that starts while the deletion is fenced is refused before it writes. */
  @Test
  void aWriteDuringTheFenceIsRefused() throws Exception {
    AtomicBoolean wrote = new AtomicBoolean();
    dao.delete(TEXT_ID, 1L, id -> {
      assertThrows(ArtifactRevisionConflictException.class, () -> guard.write(Referrer.TEMPLATE,
          json(Map.of("properties", Map.of("f", binding(TEXT_ID, TEXT_VERSION)))), -1L, () -> {
            wrote.set(true);
            return null;
          }));
      return guard.countReferences(id);
    });
    assertFalse(wrote.get());
    assertFalse(dao.exists(TEXT_ID));
  }

  /** An ambiguous failure keeps the reservation until a revision predicate proves the write can not commit. */
  @Test
  void anAmbiguousUpdateBlocksUntilItsRevisionMoves() throws Exception {
    String field = newId("template-fields");
    insert(collections.fields(), withId(Map.of(GenericLDDaoMongoDB.INTERNAL_REVISION_FIELD, 3L), field));

    assertThrows(MongoSocketException.class, () -> guard.write(Referrer.FIELD,
        json(withId(binding(TEXT_ID, TEXT_VERSION), field)), 3L, () -> {
          throw new MongoSocketException("lost acknowledgement", new ServerAddress());
        }));
    assertEquals(1L, guard.usage(TEXT_ID).pendingWrites());
    assertThrows(ValueConstraintReferencedException.class, () -> dao.delete(TEXT_ID, 1L, guard));

    raw(collections.fields()).updateOne(new Document("@id", field),
        new Document("$set", new Document(GenericLDDaoMongoDB.INTERNAL_REVISION_FIELD, 4L)));
    dao.delete(TEXT_ID, 1L, guard);
    assertFalse(dao.exists(TEXT_ID));
    assertEquals(0L, reservations().countDocuments(), "the provably finished reservation is reaped");
  }

  @Test
  void anAmbiguousCreateKeepsBlocking() throws Exception {
    assertThrows(IllegalStateException.class, () -> guard.write(Referrer.ELEMENT,
        json(Map.of("@id", newId("template-elements"), "properties", Map.of("f", binding(TEXT_ID, TEXT_VERSION)))),
        -1L, () -> {
          throw new IllegalStateException("unknown outcome");
        }));
    assertThrows(ValueConstraintReferencedException.class, () -> dao.delete(TEXT_ID, 1L, guard));
    assertThrows(ValueConstraintReferencedException.class, () -> dao.delete(TEXT_ID, 1L, guard));
    assertTrue(dao.exists(TEXT_ID));
  }

  @Test
  void aDefinitiveRefusalReleasesTheReservation() throws Exception {
    assertThrows(ArtifactRevisionConflictException.class, () -> guard.write(Referrer.FIELD,
        json(withId(binding(TEXT_ID, TEXT_VERSION), newId("template-fields"))), 2L, () -> {
          throw new ArtifactRevisionConflictException("stale", 2L);
        }));
    assertEquals(0L, reservations().countDocuments());
    dao.delete(TEXT_ID, 1L, guard);
    assertFalse(dao.exists(TEXT_ID));
  }

  /** Concurrent writers and one deletion never leave a stored reference to a deleted revision. */
  @Test
  void racingWritersNeverOrphanAReference() throws Exception {
    for (int round = 0; round < 15; round++) {
      String vcId = "https://repo.metadatacenter.orgx/value-constraints/" + UUID.randomUUID();
      dao.create(fixture("text").put("@id", vcId));
      CountDownLatch start = new CountDownLatch(1);
      List<CompletableFuture<Void>> writers = new java.util.ArrayList<>();
      for (int w = 0; w < 4; w++) {
        writers.add(CompletableFuture.runAsync(() -> {
          try {
            start.await();
            String field = newId("template-fields");
            guard.write(Referrer.FIELD, json(withId(binding(vcId, TEXT_VERSION), field)), -1L,
                () -> insert(collections.fields(), withId(binding(vcId, TEXT_VERSION), field)));
          } catch (ArtifactRevisionConflictException expected) {
            // The deletion's fence won.
          } catch (Exception e) {
            throw new RuntimeException(e);
          }
        }));
      }
      CompletableFuture<Boolean> deletion = CompletableFuture.supplyAsync(() -> {
        try {
          start.await();
          dao.delete(vcId, 1L, guard);
          return true;
        } catch (ArtifactRevisionConflictException refused) {
          return false;
        } catch (Exception e) {
          throw new RuntimeException(e);
        }
      });
      start.countDown();
      CompletableFuture.allOf(writers.toArray(CompletableFuture[]::new)).get(30, TimeUnit.SECONDS);
      boolean deleted = deletion.get(30, TimeUnit.SECONDS);
      long stored = raw(collections.fields()).countDocuments(new Document("_valueConstraintRef.id", vcId));
      if (deleted) {
        assertEquals(0L, stored, "round " + round + ": a deleted revision has no stored referrer");
        assertNull(dao.find(vcId));
      } else {
        assertTrue(dao.exists(vcId), "round " + round);
      }
      assertEquals(0L, reservations().countDocuments(), "round " + round + ": every write settled");
    }
  }

  // ---- Helpers ----

  private static Map<String, Object> binding(String id, String version) {
    return Map.of("_valueConstraintRef", Map.of("id", id, "version", version));
  }

  private static Map<String, Object> operand(String id) {
    return Map.of("type", "reference", "id", id, "version", TEXT_VERSION);
  }

  private static Map<String, Object> withId(Map<String, Object> body, String id) {
    Map<String, Object> copy = new java.util.LinkedHashMap<>(body);
    copy.put("@id", id);
    return copy;
  }

  private static JsonNode json(Map<String, Object> body) {
    return JsonMapper.MAPPER.valueToTree(body);
  }

  private Object insert(String collection, Map<String, Object> body) {
    raw(collection).insertOne(new Document(body));
    return body;
  }

  private static MongoCollection<Document> raw(String collection) {
    return client.getDatabase(DATABASE).getCollection(collection);
  }

  private MongoCollection<Document> reservations() {
    return raw(collections.valueConstraints() + "_reference_reservations");
  }

  private static String newId(String kind) {
    return "https://repo.metadatacenter.orgx/" + kind + "/" + UUID.randomUUID();
  }

  private static String indexed(String collection) {
    raw(collection).createIndex(Indexes.ascending("@id"), new IndexOptions().unique(true));
    return collection;
  }

  private static ObjectNode fixture(String key) throws IOException {
    try (InputStream input = ValueConstraintReferenceGuardTest.class.getResourceAsStream(
        "/value-constraints/definitions/" + key + ".json")) {
      assertNotNull(input, key);
      return (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(input);
    }
  }
}
