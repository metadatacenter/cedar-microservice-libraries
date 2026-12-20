package org.metadatacenter.server.dao.mongodb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoSocketException;
import com.mongodb.ReadPreference;
import com.mongodb.ServerAddress;
import com.mongodb.WriteConcern;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import de.flapdoodle.commons.reverse.TransitionWalker;
import de.flapdoodle.embed.mongo.distribution.Version;
import de.flapdoodle.embed.mongo.transitions.Mongod;
import de.flapdoodle.embed.mongo.transitions.RunningMongodProcess;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.server.dao.ValueConstraintReferencedException;
import org.metadatacenter.server.dao.ValueConstraintUsage;
import org.metadatacenter.server.dao.mongodb.ValueConstraintReferenceGuard.Collections;
import org.metadatacenter.server.dao.mongodb.ValueConstraintReferenceGuard.Limits;
import org.metadatacenter.server.dao.mongodb.ValueConstraintReferenceGuard.Referrer;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Bounded internal preflight {@link ValueConstraintReferenceGuard#deletionReferences(List)} tests against
 * embedded MongoDB plus mock verification of primary reads and single-pass batch traversal.
 */
@Tag("integration")
class ValueConstraintDeletionReferencesTest {

  private static final String DATABASE = "cedar";
  private static final String TEXT_ID =
      "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000001";
  private static final String TEXT_VERSION = "1.2.2";
  private static final String NUMERIC_ID =
      "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000002";
  private static final String NUMERIC_VERSION = "1.3.3";
  private static final String UNUSED_ID =
      "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000003";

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
    dao.create(fixture("text").put("@id", UNUSED_ID));
  }

  // ---- Embeddings, nested operands, successors, multiple targets ----

  @Test
  void embeddingsNestedOperandsSuccessorsAndMultipleTargetsAreReturnedSortedAndUnique() throws Exception {
    // Field binding TEXT_ID twice in the same document -> appears once.
    String fieldId = "https://repo.metadatacenter.orgx/template-fields/b-field";
    Map<String, Object> field = new LinkedHashMap<>(binding(TEXT_ID, TEXT_VERSION));
    field.put("@id", fieldId);
    field.put("items", binding(TEXT_ID, TEXT_VERSION));
    insert(collections.fields(), field);

    // Unrelated field mentioning TEXT_ID only in description / regex -> must not match.
    insert(collections.fields(), Map.of("@id", newId("template-fields"),
        "schema:description", "Uses " + TEXT_ID,
        "_valueConstraints", Map.of("requiredValue", false, "regex", TEXT_ID)));

    // Element with nested repeated field binding TEXT_ID.
    String elementId = "https://repo.metadatacenter.orgx/template-elements/a-element";
    insert(collections.elements(), Map.of("@id", elementId,
        "properties", Map.of("repeated", Map.of("type", "array", "items", binding(TEXT_ID, TEXT_VERSION)))));

    // Template referencing BOTH TEXT_ID and NUMERIC_ID in nested properties.
    String templateId = "https://repo.metadatacenter.orgx/templates/c-template";
    insert(collections.templates(), Map.of("@id", templateId,
        "properties", Map.of(
            "e", Map.of("properties", Map.of("f1", binding(TEXT_ID, TEXT_VERSION))),
            "f2", binding(NUMERIC_ID, NUMERIC_VERSION))));

    // Reference-shaped object outside _valueConstraints -> must not match.
    insert(collections.templates(), Map.of("@id", newId("templates"),
        "annotations", Map.of("type", "reference", "id", TEXT_ID)));

    // Other VC with nested intersection operand referencing TEXT_ID.
    String intersectionVcId = "https://repo.metadatacenter.orgx/value-constraints/d-intersection";
    insert(collections.valueConstraints(), Map.of("@id", intersectionVcId,
        "_valueConstraints", Map.of("values", List.of(Map.of("type", "intersection",
            "of", List.of(Map.of("type", "class", "termIri", "x"), operand(TEXT_ID, TEXT_VERSION)))))));

    // Other VC with exclude operand referencing both TEXT_ID and NUMERIC_ID.
    String excludeVcId = "https://repo.metadatacenter.orgx/value-constraints/e-exclude";
    insert(collections.valueConstraints(), Map.of("@id", excludeVcId,
        "_valueConstraints", Map.of("values", List.of(),
            "exclude", List.of(operand(TEXT_ID, TEXT_VERSION), operand(NUMERIC_ID, NUMERIC_VERSION)))));

    // Successor VC with pav:previousVersion pointing at TEXT_ID.
    String successorVcId = "https://repo.metadatacenter.orgx/value-constraints/f-successor";
    insert(collections.valueConstraints(), Map.of("@id", successorVcId,
        ValueConstraintDaoMongoDB.PREVIOUS_VERSION, TEXT_ID));

    // Self-operand on TEXT_ID itself must not retain TEXT_ID; cross-reference from NUMERIC_ID to TEXT_ID must match.
    raw(collections.valueConstraints()).updateOne(new Document("@id", TEXT_ID),
        new Document("$set", new Document("_valueConstraints.exclude", List.of(operand(TEXT_ID, TEXT_VERSION)))));
    raw(collections.valueConstraints()).updateOne(new Document("@id", NUMERIC_ID),
        new Document("$set", new Document("_valueConstraints.exclude", List.of(operand(TEXT_ID, TEXT_VERSION)))));

    Map<String, List<String>> refs = guard.deletionReferences(List.of(TEXT_ID, NUMERIC_ID, UNUSED_ID));

    assertEquals(List.of(TEXT_ID, NUMERIC_ID, UNUSED_ID), new ArrayList<>(refs.keySet()));
    assertEquals(List.of(
        NUMERIC_ID,
        elementId,
        fieldId,
        templateId,
        intersectionVcId,
        excludeVcId,
        successorVcId).stream().sorted().toList(), refs.get(TEXT_ID));
    assertEquals(List.of(templateId, excludeVcId).stream().sorted().toList(), refs.get(NUMERIC_ID));
    assertEquals(List.of(), refs.get(UNUSED_ID));

    assertThrows(UnsupportedOperationException.class, () -> refs.put(UNUSED_ID, List.of()));
    assertThrows(UnsupportedOperationException.class, () -> refs.get(TEXT_ID).add("x"));

    // Direct usage counts remain consistent.
    assertEquals(new ValueConstraintUsage(1, 1, 1, 4, 0), guard.usage(TEXT_ID));
  }

  // ---- Reservations ----

  @Test
  void unsettledReservationsPointingAtTargetsRefuseWhileSettledAndUnrelatedDoNot() throws Exception {
    // Unrelated open reservation for UNUSED_ID must not block preflight for TEXT_ID and NUMERIC_ID.
    reservations().insertOne(new Document("_id", "unrelated")
        .append("valueConstraintIds", List.of(UNUSED_ID))
        .append("referrer", Referrer.FIELD.name())
        .append("referrerId", newId("template-fields"))
        .append("expectedRevision", -1L));

    // Settled reservation for TEXT_ID is reaped and does not block.
    reservations().insertOne(new Document("_id", "settled")
        .append("valueConstraintIds", List.of(TEXT_ID))
        .append("referrer", Referrer.FIELD.name())
        .append("referrerId", newId("template-fields"))
        .append("expectedRevision", -1L)
        .append("settled", true));

    // Stale conditional update reservation (referrer revision moved on) is reaped and does not block.
    String movedField = newId("template-fields");
    insert(collections.fields(), withId(Map.of(GenericLDDaoMongoDB.INTERNAL_REVISION_FIELD, 4L), movedField));
    reservations().insertOne(new Document("_id", "stale-update")
        .append("valueConstraintIds", List.of(NUMERIC_ID))
        .append("referrer", Referrer.FIELD.name())
        .append("referrerId", movedField)
        .append("expectedRevision", 3L));

    Map<String, List<String>> clean = guard.deletionReferences(List.of(TEXT_ID, NUMERIC_ID));
    assertEquals(Map.of(TEXT_ID, List.of(), NUMERIC_ID, List.of()), clean);
    assertEquals(1L, reservations().countDocuments(), "settled and stale reservations were reaped");

    // In-flight unsettled create reservation for TEXT_ID refuses the batch.
    assertThrows(IllegalStateException.class, () -> guard.write(Referrer.ELEMENT,
        json(Map.of("@id", newId("template-elements"), "properties", Map.of("f", binding(TEXT_ID, TEXT_VERSION)))),
        -1L, () -> {
          throw new IllegalStateException("unknown outcome");
        }));
    assertThrows(IOException.class, () -> guard.deletionReferences(List.of(TEXT_ID, NUMERIC_ID)));
    reservations().deleteMany(new Document());

    // Ambiguous conditional update reservation (referrer still at expectedRevision) refuses.
    String liveField = newId("template-fields");
    insert(collections.fields(), withId(Map.of(GenericLDDaoMongoDB.INTERNAL_REVISION_FIELD, 3L), liveField));
    assertThrows(MongoSocketException.class, () -> guard.write(Referrer.FIELD,
        json(withId(binding(NUMERIC_ID, NUMERIC_VERSION), liveField)), 3L, () -> {
          throw new MongoSocketException("lost ack", new ServerAddress());
        }));
    assertThrows(IOException.class, () -> guard.deletionReferences(List.of(TEXT_ID, NUMERIC_ID)));
    reservations().deleteMany(new Document());

    // Malformed unsettled reservation (missing valueConstraintIds) may point at targets -> refuses.
    reservations().insertOne(new Document("_id", "malformed-missing")
        .append("referrer", Referrer.FIELD.name())
        .append("expectedRevision", -1L));
    assertThrows(IOException.class, () -> guard.deletionReferences(List.of(TEXT_ID)));
    reservations().deleteMany(new Document());

    // Malformed unsettled reservation (non-string entry in valueConstraintIds) -> refuses.
    reservations().insertOne(new Document("_id", "malformed-element")
        .append("valueConstraintIds", List.of(UNUSED_ID, 42))
        .append("referrer", Referrer.FIELD.name())
        .append("expectedRevision", -1L));
    assertThrows(IOException.class, () -> guard.deletionReferences(List.of(TEXT_ID)));
    reservations().deleteMany(new Document());

    // Exceeding maxReservations fails closed.
    for (int i = 0; i < 3; i++) {
      reservations().insertOne(new Document("_id", "r-" + i)
          .append("valueConstraintIds", List.of(TEXT_ID))
          .append("settled", true));
    }
    var tightReservations = new ValueConstraintReferenceGuard(client, DATABASE, collections,
        new Limits(512, 10_000, 100, 1_000L, 2, Duration.ofMinutes(1), 10));
    assertThrows(IOException.class, () -> tightReservations.deletionReferences(List.of(TEXT_ID)));
  }

  // ---- Missing, ambiguous, unreadable, invalid source id ----

  @Test
  void missingOrAmbiguousTargetRefusesWithIOException() throws Exception {
    String missing = "https://repo.metadatacenter.org/value-constraints/99999999-0000-4000-8000-000000000000";
    assertThrows(IOException.class, () -> guard.deletionReferences(List.of(missing)));
    assertThrows(IOException.class, () -> guard.deletionReferences(List.of(TEXT_ID, missing)));

    // Ambiguous target: two documents with the same @id in an unindexed collection.
    String unindexedVc = "vc-ambiguous-" + UUID.randomUUID().toString().substring(0, 8);
    raw(unindexedVc).insertOne(new Document("@id", TEXT_ID));
    raw(unindexedVc).insertOne(new Document("@id", TEXT_ID));
    var ambiguousGuard = new ValueConstraintReferenceGuard(client, DATABASE,
        new Collections(collections.fields(), collections.elements(), collections.templates(), unindexedVc));
    assertThrows(IOException.class, () -> ambiguousGuard.deletionReferences(List.of(TEXT_ID)));
  }

  @Test
  void unreadableReferencesAndInvalidOrOversizedReferrerIdsFailClosed() throws Exception {
    // An unrelated document without @id does not cause a failure.
    String unindexedFields = "fields-noid-" + UUID.randomUUID().toString().substring(0, 8);
    raw(unindexedFields).insertOne(new Document("schema:description", "no id and no reference"));
    var customGuard = new ValueConstraintReferenceGuard(client, DATABASE,
        new Collections(unindexedFields, collections.elements(), collections.templates(), collections.valueConstraints()));
    assertEquals(Map.of(TEXT_ID, List.of()), customGuard.deletionReferences(List.of(TEXT_ID)));

    // Matching document with missing @id refuses.
    raw(unindexedFields).insertOne(new Document(binding(TEXT_ID, TEXT_VERSION)));
    assertThrows(IOException.class, () -> customGuard.deletionReferences(List.of(TEXT_ID)));
    raw(unindexedFields).deleteMany(new Document());

    // Matching document with blank @id refuses.
    raw(unindexedFields).insertOne(new Document(withId(binding(TEXT_ID, TEXT_VERSION), "   ")));
    assertThrows(IOException.class, () -> customGuard.deletionReferences(List.of(TEXT_ID)));
    raw(unindexedFields).deleteMany(new Document());

    // Matching document with control character in @id refuses.
    raw(unindexedFields).insertOne(new Document(withId(binding(TEXT_ID, TEXT_VERSION),
        "https://repo.metadatacenter.orgx/template-fields/bad\nid")));
    assertThrows(IOException.class, () -> customGuard.deletionReferences(List.of(TEXT_ID)));
    raw(unindexedFields).deleteMany(new Document());

    // Matching document with oversized @id refuses.
    String oversizedId = "https://repo.metadatacenter.orgx/template-fields/" + "a".repeat(5_000);
    raw(unindexedFields).insertOne(new Document(withId(binding(TEXT_ID, TEXT_VERSION), oversizedId)));
    assertThrows(IOException.class, () -> customGuard.deletionReferences(List.of(TEXT_ID)));
    raw(unindexedFields).deleteMany(new Document());

    // Unreadable _valueConstraintRef in a template refuses.
    insert(collections.templates(), Map.of("@id", newId("templates"),
        "properties", Map.of("f", Map.of("_valueConstraintRef", Map.of("version", "1.0.0")))));
    assertThrows(IOException.class, () -> guard.deletionReferences(List.of(TEXT_ID)));
    raw(collections.templates()).deleteMany(new Document());

    // Malformed non-string pav:previousVersion in a VC refuses.
    insert(collections.valueConstraints(), Map.of("@id", newId("value-constraints"),
        ValueConstraintDaoMongoDB.PREVIOUS_VERSION, 123));
    assertThrows(IOException.class, () -> guard.deletionReferences(List.of(TEXT_ID)));
  }

  // ---- Bounded scan, single-pass batch, primary reads, deadline, reply cap ----

  @Test
  void boundedScanDepthDeadlineReplyCapAndUnreachableStoreFailClosed() throws Exception {
    // 3 stored VCs (TEXT_ID, NUMERIC_ID, UNUSED_ID) + 1 field + 1 template = 5 total documents.
    String fieldId = newId("template-fields");
    String templateId = newId("templates");
    insert(collections.fields(), withId(binding(TEXT_ID, TEXT_VERSION), fieldId));
    insert(collections.templates(), Map.of("@id", templateId,
        "properties", Map.of("f", binding(NUMERIC_ID, NUMERIC_VERSION))));

    // Exact bound of 5 succeeds for a 2-target batch, proving each collection is scanned once per batch.
    var exact = new ValueConstraintReferenceGuard(client, DATABASE, collections,
        new Limits(512, 10_000, 100, 5L, 10, Duration.ofMinutes(1), 2));
    Map<String, List<String>> refs = exact.deletionReferences(List.of(TEXT_ID, NUMERIC_ID));
    assertEquals(List.of(fieldId), refs.get(TEXT_ID));
    assertEquals(List.of(templateId), refs.get(NUMERIC_ID));

    // Bound of 4 refuses.
    var tooTight = new ValueConstraintReferenceGuard(client, DATABASE, collections,
        new Limits(512, 10_000, 100, 4L, 10, Duration.ofMinutes(1), 2));
    assertThrows(IOException.class, () -> tooTight.deletionReferences(List.of(TEXT_ID, NUMERIC_ID)));

    // Depth bound refuses.
    var shallow = new ValueConstraintReferenceGuard(client, DATABASE, collections,
        new Limits(2, 10_000, 100, 100L, 10, Duration.ofMinutes(1), 10));
    assertThrows(IOException.class, () -> shallow.deletionReferences(List.of(TEXT_ID)));

    // Expired deadline refuses.
    var expired = new ValueConstraintReferenceGuard(client, DATABASE, collections,
        new Limits(512, 10_000, 100, 100L, 10, Duration.ZERO, 10));
    assertThrows(IOException.class, () -> expired.deletionReferences(List.of(TEXT_ID)));

    // Reply entry cap refuses when matched entries exceed cap.
    assertThrows(IOException.class, () -> guard.deletionReferences(List.of(TEXT_ID, NUMERIC_ID), 1, 4_096));

    // Unreachable store refuses.
    MongoClient unreachable = MongoClients.create(MongoClientSettings.builder()
        .applyToClusterSettings(cluster -> cluster.hosts(List.of(new ServerAddress("127.0.0.1", 1)))
            .serverSelectionTimeout(200, TimeUnit.MILLISECONDS)).build());
    try (unreachable) {
      var offline = new ValueConstraintReferenceGuard(unreachable, DATABASE, collections);
      assertThrows(IOException.class, () -> offline.deletionReferences(List.of(TEXT_ID)));
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  void traversesEachCollectionAtMostOncePerBatchUsingPrimaryReadPreference() throws Exception {
    MongoClient mockClient = mock(MongoClient.class);
    MongoDatabase mockDb = mock(MongoDatabase.class);
    MongoCollection<Document> fieldsCol = mockCollection(List.of(
        new Document(withId(binding(TEXT_ID, TEXT_VERSION), "https://repo.metadatacenter.orgx/template-fields/f1"))));
    MongoCollection<Document> elementsCol = mockCollection(List.of());
    MongoCollection<Document> templatesCol = mockCollection(List.of());
    MongoCollection<Document> vcsCol = mockCollection(List.of(
        new Document("@id", TEXT_ID),
        new Document("@id", NUMERIC_ID),
        new Document("@id", UNUSED_ID)));
    MongoCollection<Document> reservationsCol = mockCollection(List.of());
    MongoCollection<Document> revisionsCol = mock(MongoCollection.class);

    when(mockClient.getDatabase(DATABASE)).thenReturn(mockDb);
    when(mockDb.getCollection("f")).thenReturn(fieldsCol);
    when(mockDb.getCollection("e")).thenReturn(elementsCol);
    when(mockDb.getCollection("t")).thenReturn(templatesCol);
    when(mockDb.getCollection("vc")).thenReturn(vcsCol);
    MongoCollection<Document> deletionReservations = mockCollection(List.of());
    when(mockDb.getCollection("vc_deletion_reservations")).thenReturn(deletionReservations);
    when(mockDb.getCollection("vc_reference_reservations")).thenReturn(reservationsCol);
    when(mockDb.getCollection("vc_revision_history")).thenReturn(revisionsCol);

    var mockGuard = new ValueConstraintReferenceGuard(mockClient, DATABASE, new Collections("f", "e", "t", "vc"));
    Map<String, List<String>> refs = mockGuard.deletionReferences(List.of(TEXT_ID, NUMERIC_ID, UNUSED_ID));

    assertEquals(List.of("https://repo.metadatacenter.orgx/template-fields/f1"), refs.get(TEXT_ID));
    assertEquals(List.of(), refs.get(NUMERIC_ID));
    assertEquals(List.of(), refs.get(UNUSED_ID));

    verify(fieldsCol).withReadPreference(ReadPreference.primary());
    verify(elementsCol).withReadPreference(ReadPreference.primary());
    verify(templatesCol).withReadPreference(ReadPreference.primary());
    verify(vcsCol).withReadPreference(ReadPreference.primary());
    verify(reservationsCol).withReadPreference(ReadPreference.primary());

    verify(reservationsCol, times(1)).find(any(Bson.class));
    verify(vcsCol, times(1)).find(any(Bson.class));
    verify(fieldsCol, times(1)).find(any(Bson.class));
    verify(elementsCol, times(1)).find(any(Bson.class));
    verify(templatesCol, times(1)).find(any(Bson.class));
  }

  // ---- Input validation & preserved fenced delete semantics ----

  @Test
  void invalidInputsThrowIllegalArgumentException() {
    assertThrows(IllegalArgumentException.class, () -> guard.deletionReferences(null));
    assertThrows(IllegalArgumentException.class, () -> guard.deletionReferences(List.of()));
    assertThrows(IllegalArgumentException.class, () -> guard.deletionReferences(List.of(TEXT_ID, TEXT_ID)));
    assertThrows(IllegalArgumentException.class, () -> guard.deletionReferences(
        List.of("https://repo.metadatacenter.org/templates/10000000-0000-4000-8000-000000000001")));
    assertThrows(IllegalArgumentException.class, () -> guard.deletionReferences(
        List.of(TEXT_ID + "?version=1.0.0")));
    assertThrows(IllegalArgumentException.class, () -> guard.deletionReferences(
        List.of(TEXT_ID + "#frag")));
    assertThrows(IllegalArgumentException.class, () -> guard.deletionReferences(
        List.of("https://repo.metadatacenter.org/foo/../value-constraints/abc")));
    assertThrows(IllegalArgumentException.class, () -> guard.deletionReferences(
        List.of("https://repo.metadatacenter.org//value-constraints/abc")));
    assertThrows(IllegalArgumentException.class, () -> guard.deletionReferences(
        List.of("https://repo.metadatacenter.org/value-constraints/..")));
    List<String> withNull = new ArrayList<>();
    withNull.add(null);
    assertThrows(IllegalArgumentException.class, () -> guard.deletionReferences(withNull));

    List<String> tooMany = IntStream.range(0, ValueConstraintReferenceGuard.MAX_DELETION_REFERENCE_TARGETS + 1)
        .mapToObj(i -> "https://repo.metadatacenter.org/value-constraints/00000000-0000-4000-8000-"
            + String.format("%012d", i))
        .toList();
    assertThrows(IllegalArgumentException.class, () -> guard.deletionReferences(tooMany));
  }

  @Test
  void finalFencedDeleteAndDirectUsageSemanticsRemainIntact() throws Exception {
    String fieldId = newId("template-fields");
    insert(collections.fields(), withId(binding(TEXT_ID, TEXT_VERSION), fieldId));

    assertEquals(Map.of(TEXT_ID, List.of(fieldId)), guard.deletionReferences(List.of(TEXT_ID)));
    assertThrows(ValueConstraintReferencedException.class, () -> dao.delete(TEXT_ID, 1L, guard));
    assertTrue(dao.exists(TEXT_ID));

    raw(collections.fields()).deleteOne(new Document("@id", fieldId));
    assertEquals(Map.of(TEXT_ID, List.of()), guard.deletionReferences(List.of(TEXT_ID)));
    dao.delete(TEXT_ID, 1L, guard);
    assertFalse(dao.exists(TEXT_ID));
  }

  @Test
  void aPartialLeaseConflictUnwindsOnlyTheLosingOperationAndBlocksNewReferences() throws Exception {
    UUID winner = UUID.randomUUID();
    UUID other = UUID.randomUUID();
    guard.reserveDeletion(winner, List.of(NUMERIC_ID));
    assertThrows(IOException.class, () -> guard.reserveDeletion(other, List.of(TEXT_ID, NUMERIC_ID)));
    guard.releaseDeletion(other);
    var leases = raw(collections.valueConstraints() + "_deletion_reservations");
    assertEquals(1, leases.countDocuments());
    assertEquals(NUMERIC_ID, leases.find().first().getString("_id"));
    var field = JsonMapper.MAPPER.valueToTree(binding(NUMERIC_ID, NUMERIC_VERSION));
    assertThrows(org.metadatacenter.server.dao.ArtifactRevisionConflictException.class,
        () -> guard.write(ValueConstraintReferenceGuard.Referrer.FIELD, field, -1, () -> true));
    assertEquals(0, guard.usage(NUMERIC_ID).total());
    guard.releaseDeletion(winner);
    assertEquals(Boolean.TRUE, guard.write(ValueConstraintReferenceGuard.Referrer.FIELD, field, -1, () -> true));
  }

  @Test
  void anAbandonedReservationExpiresAndItsLateReleaseCannotClearANewerOne() throws Exception {
    UUID abandoned = UUID.randomUUID();
    UUID next = UUID.randomUUID();
    guard.reserveDeletion(abandoned, List.of(TEXT_ID));
    var leases = raw(collections.valueConstraints() + "_deletion_reservations");
    leases.updateOne(new Document("_id", TEXT_ID), new Document("$set", new Document("expiresAt", new java.util.Date(0))));
    var field = JsonMapper.MAPPER.valueToTree(binding(TEXT_ID, TEXT_VERSION));
    assertEquals(Boolean.TRUE, guard.write(ValueConstraintReferenceGuard.Referrer.FIELD, field, -1, () -> true));
    guard.reserveDeletion(next, List.of(TEXT_ID));
    guard.releaseDeletion(abandoned);
    assertEquals(next.toString(), leases.find().first().getString("operation"));
    assertThrows(org.metadatacenter.server.dao.ArtifactRevisionConflictException.class,
        () -> guard.write(ValueConstraintReferenceGuard.Referrer.FIELD, field, -1, () -> true));
    guard.releaseDeletion(next);
    assertEquals(0, leases.countDocuments());
  }

  // ---- Helpers ----

  @SuppressWarnings("unchecked")
  private static MongoCollection<Document> mockCollection(List<Document> docs) {
    MongoCollection<Document> collection = mock(MongoCollection.class);
    when(collection.withReadPreference(any(ReadPreference.class))).thenReturn(collection);
    when(collection.withWriteConcern(any(WriteConcern.class))).thenReturn(collection);
    when(collection.find(any(Bson.class))).thenAnswer(invocation -> {
      FindIterable<Document> iterable = mock(FindIterable.class);
      when(iterable.batchSize(anyInt())).thenReturn(iterable);
      when(iterable.maxTime(anyLong(), any(TimeUnit.class))).thenReturn(iterable);
      when(iterable.limit(anyInt())).thenReturn(iterable);
      MongoCursor<Document> cursor = mock(MongoCursor.class);
      Iterator<Document> iterator = docs.iterator();
      when(cursor.hasNext()).thenAnswer(i -> iterator.hasNext());
      when(cursor.next()).thenAnswer(i -> iterator.next());
      when(iterable.iterator()).thenReturn(cursor);
      return iterable;
    });
    return collection;
  }

  private static Map<String, Object> binding(String id, String version) {
    return Map.of("_valueConstraintRef", Map.of("id", id, "version", version));
  }

  private static Map<String, Object> operand(String id, String version) {
    return Map.of("type", "reference", "id", id, "version", version);
  }

  private static Map<String, Object> withId(Map<String, Object> body, String id) {
    Map<String, Object> copy = new LinkedHashMap<>(body);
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
    try (InputStream input = ValueConstraintDeletionReferencesTest.class.getResourceAsStream(
        "/value-constraints/definitions/" + key + ".json")) {
      assertNotNull(input, key);
      return (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(input);
    }
  }
}
