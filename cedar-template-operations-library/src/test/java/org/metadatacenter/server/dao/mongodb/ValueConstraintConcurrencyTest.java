package org.metadatacenter.server.dao.mongodb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.exception.ArtifactServerResourceNotFoundException;
import org.metadatacenter.server.dao.ArtifactRevisionConflictException;
import org.metadatacenter.server.dao.PublishedArtifactImmutableException;
import org.metadatacenter.server.dao.ValueConstraintReferencedException;
import org.metadatacenter.server.dao.ValueConstraintUsage;
import org.metadatacenter.server.dao.mongodb.ValueConstraintReferenceGuard.Collections;
import org.metadatacenter.server.dao.mongodb.ValueConstraintReferenceGuard.Referrer;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Deterministic real-MongoDB concurrency tests for value-constraint binding vs deletion, competing
 * conditional updates, guarded successor creation, owner cleanup, and fail-closed behavior.
 *
 * <p>Threads coordinate through latches and barriers with bounded timeouts, never sleeps. Each test
 * owns an unbounded pool, so barrier parties never starve, and the pool is torn down even on failure.
 */
@Tag("integration")
class ValueConstraintConcurrencyTest {

  private static final String DATABASE = "cedar";
  private static final String TEXT_VERSION = "1.2.2";
  private static final String DRAFT_VERSION = "0.0.1";
  private static final String PREVIOUS = ValueConstraintDaoMongoDB.PREVIOUS_VERSION;
  private static final String FENCE = TemplateReferenceGuard.DELETION_TOKEN;
  private static final String FIELD_REF = "_valueConstraintRef.id";
  private static final String ELEMENT_REF = "properties.f." + FIELD_REF;
  private static final String TEMPLATE_REF = "properties.e." + ELEMENT_REF;
  private static final String NOT_FENCED = "The value constraint revision is not fenced for deletion:";
  private static final long TIMEOUT_SECONDS = 15L;
  private static final long SEED = 20261216L;

  private static TransitionWalker.ReachedState<RunningMongodProcess> mongod;
  private static MongoClient client;

  private final ExecutorService pool = Executors.newCachedThreadPool();
  private Collections collections;
  private ValueConstraintDaoMongoDB vcDao;
  private ValueConstraintReferenceGuard guard;
  private TemplateFieldDaoMongoDB fieldDao;
  private TemplateElementDaoMongoDB elementDao;
  private TemplateDaoMongoDB templateDao;

  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
  }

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
  void freshCollections() {
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    String vcCollection = indexed("value-constraints-" + suffix);
    raw(vcCollection).createIndex(Indexes.ascending(PREVIOUS), new IndexOptions().unique(true)
        .partialFilterExpression(new Document(PREVIOUS, new Document("$type", "string"))));
    collections = new Collections(
        indexed("fields-" + suffix), indexed("elements-" + suffix), indexed("templates-" + suffix), vcCollection);
    vcDao = new ValueConstraintDaoMongoDB(client, DATABASE, vcCollection);
    guard = new ValueConstraintReferenceGuard(client, DATABASE, collections);
    fieldDao = new TemplateFieldDaoMongoDB(client, DATABASE, collections.fields(), guard);
    elementDao = new TemplateElementDaoMongoDB(client, DATABASE, collections.elements(), guard);
    templateDao = new TemplateDaoMongoDB(client, DATABASE, collections.templates(), guard);
  }

  @AfterEach
  void stopPool() throws InterruptedException {
    pool.shutdownNow();
    assertTrue(pool.awaitTermination(TIMEOUT_SECONDS, SECONDS), "executor pool did not terminate");
  }

  // ---- Deterministic binding vs deletion interleavings ----

  @Test
  void writerReservedBeforeDeletionFenceBlocksDeletionAndPersistsCleanly() throws Exception {
    String vcId = createPublishedVc();
    String fieldId = newId("template-fields");
    ObjectNode body = field(fieldId, vcId);
    CountDownLatch reserved = new CountDownLatch(1);
    CountDownLatch allowCommit = new CountDownLatch(1);

    Future<JsonNode> writer = pool.submit(() -> guard.write(Referrer.FIELD, body, -1L, () -> {
      reserved.countDown();
      awaitLatch(allowCommit, "to commit write");
      raw(collections.fields()).insertOne(Document.parse(body.toString()));
      return body;
    }));
    try {
      awaitLatch(reserved, "for reservation");
      assertThrows(ValueConstraintReferencedException.class, () -> vcDao.delete(vcId, 1L, guard));
      assertUnfenced(vcId); // The refused deletion lifts its fence immediately.
      assertNotNull(vcDao.findPublishedRevision(vcId, TEXT_VERSION));
    } finally {
      allowCommit.countDown();
    }
    assertNotNull(done(writer));

    assertTrue(vcDao.exists(vcId));
    assertUnfenced(vcId);
    assertTrue(fieldDao.exists(fieldId));
    assertEquals(new ValueConstraintUsage(1, 0, 0, 0, 0), guard.usage(vcId));
    assertEquals(Map.of(vcId, List.of(fieldId)), guard.deletionReferences(List.of(vcId)));
    assertEquals(0L, reservations().countDocuments(), "completed writer cleaned up its reservation");
  }

  @Test
  void fencedDeletionBlocksConcurrentBindingAndLeavesNoDanglingReference() throws Exception {
    String vcId = createPublishedVc();
    String fieldId = newId("template-fields");
    CountDownLatch fenced = new CountDownLatch(1);
    CountDownLatch writerRefused = new CountDownLatch(1);

    Future<?> deleter = background(() -> vcDao.delete(vcId, 1L, id -> {
      fenced.countDown();
      awaitLatch(writerRefused, "for writer refusal");
      return guard.countReferences(id);
    }));
    try {
      awaitLatch(fenced, "for deletion fence");
      assertThrows(ArtifactRevisionConflictException.class, () -> fieldDao.create(field(fieldId, vcId)));
    } finally {
      writerRefused.countDown();
    }
    done(deleter);

    assertFalse(vcDao.exists(vcId));
    assertFalse(fieldDao.exists(fieldId), "refused writer must not persist a dangling field");
    assertEquals(Set.of(), referrers(collections.fields(), FIELD_REF, vcId));
    assertEquals(0L, reservations().countDocuments(), "refused writer cleaned up its reservation");
  }

  @Test
  void competingDeletionTakeoverPreservesNewOwnerFenceAndPreventsDanglingBinding() throws Exception {
    String vcId = createPublishedVc();
    String fieldId = newId("template-fields");
    CountDownLatch firstFenced = new CountDownLatch(1);
    CountDownLatch secondFenced = new CountDownLatch(1);
    CountDownLatch allowSecondFinish = new CountDownLatch(1);
    AtomicReference<String> firstToken = new AtomicReference<>();
    AtomicReference<String> secondToken = new AtomicReference<>();

    Future<?> first = background(() -> assertThrows(ArtifactRevisionConflictException.class,
        () -> vcDao.delete(vcId, 1L, id -> {
          firstToken.set(rawVc(id).getString(FENCE));
          firstFenced.countDown();
          awaitLatch(secondFenced, "for takeover");
          return 0L;
        })));
    Future<?> second = background(() -> {
      awaitLatch(firstFenced, "for first fence");
      vcDao.delete(vcId, 1L, id -> {
        secondToken.set(rawVc(id).getString(FENCE));
        secondFenced.countDown();
        awaitLatch(allowSecondFinish, "to finish second deletion");
        return guard.countReferences(id);
      });
    });
    try {
      done(first);
      assertNotNull(firstToken.get());
      assertNotEquals(firstToken.get(), secondToken.get());
      // The first deleter's cleanup must not remove the second deleter's fence, which still refuses bindings.
      assertEquals(secondToken.get(), rawVc(vcId).getString(FENCE));
      assertThrows(ArtifactRevisionConflictException.class, () -> fieldDao.create(field(fieldId, vcId)));
    } finally {
      allowSecondFinish.countDown();
    }
    done(second);

    assertFalse(vcDao.exists(vcId));
    assertFalse(fieldDao.exists(fieldId));
    assertEquals(0L, reservations().countDocuments());
  }

  @Test
  void competingDeletionReservationsUnwindOnlyLosersAndBlockBindingsUntilOwnerReleases() throws Exception {
    String contestedId = createPublishedVc();
    List<UUID> operations = new ArrayList<>();
    List<String> privateIds = new ArrayList<>();
    List<Callable<Boolean>> reservers = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      UUID operation = UUID.randomUUID();
      String privateId = createPublishedVc();
      operations.add(operation);
      privateIds.add(privateId);
      // The private ID precedes the contested ID, so losers insert a partial lease before colliding.
      reservers.add(() -> {
        try {
          guard.reserveDeletion(operation, List.of(privateId, contestedId));
          return true;
        } catch (IOException lost) {
          return false;
        }
      });
    }

    List<Boolean> won = race(reservers);
    assertEquals(1L, won.stream().filter(w -> w).count(), "exactly one competing deletion reservation may win");
    int winner = won.indexOf(true);

    // Every loser unwound its partial lease. Only the winner's two leases remain.
    assertEquals(Set.of(contestedId, privateIds.get(winner)), leaseIds(operations.get(winner)));
    assertEquals(2L, deletionReservations().countDocuments());

    // Late releases from losers must not clear the winner's leases.
    for (int i = 0; i < operations.size(); i++) {
      if (i != winner) {
        guard.releaseDeletion(operations.get(i));
      }
    }
    assertEquals(2L, deletionReservations().countDocuments());

    // Bindings to either leased VC are refused and leave no reference reservations behind.
    for (String leased : List.of(contestedId, privateIds.get(winner))) {
      assertThrows(ArtifactRevisionConflictException.class,
          () -> fieldDao.create(field(newId("template-fields"), leased)));
    }
    assertEquals(0L, reservations().countDocuments());

    // Once the owner releases, the leases are gone and bindings succeed again.
    guard.releaseDeletion(operations.get(winner));
    assertEquals(0L, deletionReservations().countDocuments());
    String fieldId = newId("template-fields");
    fieldDao.create(field(fieldId, contestedId));
    assertTrue(fieldDao.exists(fieldId));
    assertEquals(0L, reservations().countDocuments());
  }

  // ---- Competing conditional updates and successor creation ----

  @Test
  void competingConditionalDraftUpdatesAdvanceOnceAndEnforcePublicationLock() throws Exception {
    String id = newId("value-constraints");
    vcDao.create(draft(id, DRAFT_VERSION));
    int writers = 6;

    // Phase 1: competing draft edits at revision 1. Exactly one wins and the revision advances to 2.
    List<Callable<String>> edits = new ArrayList<>();
    for (int i = 0; i < writers; i++) {
      String label = "edit-" + i;
      edits.add(() -> {
        try {
          vcDao.update(id, draft(id, DRAFT_VERSION).put("schema:name", label), 1L);
          return label;
        } catch (ArtifactRevisionConflictException conflict) {
          assertFalse(conflict instanceof PublishedArtifactImmutableException, "draft conflict reported as lock");
          return null;
        }
      });
    }
    List<String> editWinners = race(edits).stream().filter(Objects::nonNull).toList();
    assertEquals(1, editWinners.size());
    assertEquals(2L, vcDao.getRevision(id));
    assertEquals(editWinners.get(0),
        Objects.requireNonNull(vcDao.find(id), "the winning edit disappeared").path("schema:name").asText());

    // Phase 2: one publish competes against several draft edits at revision 2.
    List<Callable<String>> updates = new ArrayList<>();
    for (int i = 0; i < writers; i++) {
      boolean publisher = i == 0;
      String label = publisher ? "published" : "late-draft-" + i;
      updates.add(() -> {
        ObjectNode body = draft(id, DRAFT_VERSION).put("schema:name", label);
        if (publisher) {
          body.put("bibo:status", "bibo:published");
        }
        try {
          vcDao.update(id, body, 2L);
          return label;
        } catch (PublishedArtifactImmutableException immutable) {
          return "IMMUTABLE";
        } catch (ArtifactRevisionConflictException conflict) {
          return "CONFLICT";
        }
      });
    }
    List<String> outcomes = race(updates);
    assertEquals(1L, outcomes.stream().filter(o -> !o.equals("IMMUTABLE") && !o.equals("CONFLICT")).count());
    assertEquals(3L, vcDao.getRevision(id));

    if (outcomes.contains("published")) {
      assertNotNull(vcDao.findPublishedRevision(id, DRAFT_VERSION));
      assertEquals(writers - 1, outcomes.stream().filter("IMMUTABLE"::equals).count(),
          "losers after publication observe PublishedArtifactImmutableException");
    } else {
      assertNull(vcDao.findPublishedRevision(id, DRAFT_VERSION));
      assertEquals(writers - 1, outcomes.stream().filter("CONFLICT"::equals).count());
      vcDao.update(id, draft(id, DRAFT_VERSION).put("bibo:status", "bibo:published"), 3L);
      assertEquals(4L, vcDao.getRevision(id));
    }

    long finalRevision = vcDao.getRevision(id);
    assertThrows(PublishedArtifactImmutableException.class,
        () -> vcDao.update(id, draft(id, DRAFT_VERSION).put("schema:name", "mutated"), finalRevision));
    assertEquals(finalRevision, vcDao.getRevision(id));
  }

  @Test
  void draftEditDuringFencedDeletionWinsAndClearsFence() throws Exception {
    String id = newId("value-constraints");
    vcDao.create(draft(id, DRAFT_VERSION));
    CountDownLatch fenced = new CountDownLatch(1);
    CountDownLatch editCommitted = new CountDownLatch(1);

    Future<?> deleter = background(() -> assertThrows(ArtifactRevisionConflictException.class,
        () -> vcDao.delete(id, 1L, vc -> {
          fenced.countDown();
          awaitLatch(editCommitted, "for draft edit");
          return 0L;
        })));
    try {
      awaitLatch(fenced, "for deletion fence");
      vcDao.update(id, draft(id, DRAFT_VERSION).put("schema:name", "concurrent-edit"), 1L);
    } finally {
      editCommitted.countDown();
    }
    done(deleter);

    assertTrue(vcDao.exists(id));
    assertEquals(2L, vcDao.getRevision(id));
    assertEquals("concurrent-edit",
        Objects.requireNonNull(vcDao.find(id), "the winning edit disappeared").path("schema:name").asText());
    assertUnfenced(id);
  }

  @Test
  void competingConditionalFieldUpdatesAndDeletionPreserveReferentialIntegrity() throws Exception {
    for (int round = 0; round < 10; round++) {
      String ctx = "round " + round;
      String vcId = createPublishedVc();
      String fieldId = newId("template-fields");
      fieldDao.create(plain(fieldId, "initial"));
      assertEquals(1L, fieldDao.getRevision(fieldId));

      List<Boolean> won = race(List.of(
          wins(() -> fieldDao.update(fieldId, field(fieldId, vcId), 1L)),
          wins(() -> fieldDao.update(fieldId, plain(fieldId, "plain-win"), 1L)),
          wins(() -> vcDao.delete(vcId, 1L, guard))));
      boolean bindingWon = won.get(0);
      boolean plainWon = won.get(1);
      boolean deleted = won.get(2);

      assertTrue(bindingWon ^ plainWon, ctx + ": exactly one conditional update wins at revision 1");
      assertEquals(2L, fieldDao.getRevision(fieldId), ctx);
      assertEquals(0L, reservations().countDocuments(), ctx + ": all reservations cleaned up");
      int storedBindings = referrers(collections.fields(), FIELD_REF, vcId).size();
      if (deleted) {
        assertFalse(bindingWon, ctx + ": binding update cannot succeed when the VC is deleted");
        assertFalse(vcDao.exists(vcId), ctx);
        assertEquals(0, storedBindings, ctx + ": no dangling reference");
      } else {
        assertTrue(vcDao.exists(vcId), ctx);
        assertUnfenced(vcId);
        assertEquals(bindingWon ? 1 : 0, storedBindings, ctx);
        assertEquals(new ValueConstraintUsage(storedBindings, 0, 0, 0, 0), guard.usage(vcId), ctx);
      }
    }
  }

  @Test
  void predecessorDeletionBlockedWhileSuccessorReservedAndAfterCommit() throws Exception {
    String predecessorId = createPublishedVc();
    String successorId = newId("value-constraints");
    ObjectNode body = successor(successorId, predecessorId);
    CountDownLatch reserved = new CountDownLatch(1);
    CountDownLatch allowCommit = new CountDownLatch(1);

    Future<JsonNode> writer = pool.submit(() -> guard.write(Referrer.VALUE_CONSTRAINT, body, -1L, () -> {
      reserved.countDown();
      awaitLatch(allowCommit, "to commit successor");
      return vcDao.create(body);
    }));
    try {
      awaitLatch(reserved, "for successor reservation");
      assertThrows(ValueConstraintReferencedException.class, () -> vcDao.delete(predecessorId, 1L, guard));
      assertUnfenced(predecessorId);
    } finally {
      allowCommit.countDown();
    }
    assertNotNull(done(writer));

    assertTrue(vcDao.exists(successorId));
    assertTrue(vcDao.hasSuccessor(predecessorId));
    assertEquals(0L, reservations().countDocuments());
    assertEquals(new ValueConstraintUsage(0, 0, 0, 1, 0), guard.usage(predecessorId));
    assertThrows(ValueConstraintReferencedException.class, () -> vcDao.delete(predecessorId, 1L, guard));
    assertTrue(vcDao.exists(predecessorId));
  }

  @Test
  void competingGuardedSuccessorsAndPredecessorDeletionNeverOrphanOrDuplicate() throws Exception {
    for (int round = 0; round < 10; round++) {
      String ctx = "round " + round;
      String predecessorId = createPublishedVc();
      List<Callable<Boolean>> tasks = new ArrayList<>();
      for (int w = 0; w < 5; w++) {
        ObjectNode body = successor(newId("value-constraints"), predecessorId);
        tasks.add(wins(() -> guard.write(Referrer.VALUE_CONSTRAINT, body, -1L, () -> vcDao.create(body))));
      }
      tasks.add(wins(() -> vcDao.delete(predecessorId, 1L, guard)));

      List<Boolean> won = race(tasks);
      boolean deleted = won.remove(won.size() - 1);
      long created = won.stream().filter(w -> w).count();

      int stored = referrers(collections.valueConstraints(), PREVIOUS, predecessorId).size();
      assertEquals(created, stored, ctx);
      assertTrue(stored <= 1, ctx + ": unique partial index allows at most one successor");
      assertEquals(0L, reservations().countDocuments(), ctx + ": all reservations cleaned up");
      assertEquals(stored == 1, vcDao.hasSuccessor(predecessorId), ctx);
      if (deleted) {
        assertFalse(vcDao.exists(predecessorId), ctx);
        assertEquals(0, stored, ctx + ": deleted predecessor must have no dangling successor");
      } else {
        assertTrue(vcDao.exists(predecessorId), ctx);
        assertUnfenced(predecessorId);
        assertEquals(new ValueConstraintUsage(0, 0, 0, stored, 0), guard.usage(predecessorId), ctx);
      }
    }
  }

  // ---- Fail-closed behavior and reservation recovery ----

  @Test
  void ambiguousConditionalUpdateFailsClosedUntilRevisionMovesAndReapsReservation() throws Exception {
    String vcId = createPublishedVc();
    String fieldId = newId("template-fields");
    fieldDao.create(plain(fieldId, "v1"));

    // An uncertain network failure on a conditional update at revision 1 keeps the reservation open.
    assertThrows(MongoSocketException.class, () -> guard.write(Referrer.FIELD, field(fieldId, vcId), 1L, () -> {
      throw new MongoSocketException("lost ack", new ServerAddress());
    }));
    assertEquals(1L, reservations().countDocuments());
    assertEquals(new ValueConstraintUsage(0, 0, 0, 0, 1), guard.usage(vcId));
    assertThrows(IOException.class, () -> guard.deletionReferences(List.of(vcId)),
        "preflight fails closed while an unsettled conditional update may still commit");
    assertThrows(ValueConstraintReferencedException.class, () -> vcDao.delete(vcId, 1L, guard));
    assertTrue(vcDao.exists(vcId));
    assertUnfenced(vcId);

    // Once the field advances to revision 2 without binding vcId, the uncertain write can no longer
    // commit, and preflight reaps its reservation.
    fieldDao.update(fieldId, plain(fieldId, "v2"), 1L);
    assertEquals(2L, fieldDao.getRevision(fieldId));
    assertEquals(Map.of(vcId, List.of()), guard.deletionReferences(List.of(vcId)));
    assertEquals(0L, reservations().countDocuments(), "provably dead reservation reaped by preflight");

    vcDao.delete(vcId, 1L, guard);
    assertFalse(vcDao.exists(vcId));
  }

  @Test
  void guardedSuccessorWithoutIndexFailsClosedAndKeepsReservationBlockingDeletion() throws Exception {
    String unindexed = indexed("vc-no-succ-idx-" + UUID.randomUUID().toString().substring(0, 8));
    ValueConstraintDaoMongoDB dao = new ValueConstraintDaoMongoDB(client, DATABASE, unindexed);
    ValueConstraintReferenceGuard customGuard = new ValueConstraintReferenceGuard(client, DATABASE,
        new Collections(collections.fields(), collections.elements(), collections.templates(), unindexed));
    String predecessorId = newId("value-constraints");
    dao.create(published(predecessorId));
    String successorId = newId("value-constraints");
    ObjectNode body = successor(successorId, predecessorId);

    // The missing successor index raises IOException, which counts as an uncertain write outcome.
    assertThrows(IOException.class,
        () -> customGuard.write(Referrer.VALUE_CONSTRAINT, body, -1L, () -> dao.create(body)));

    assertFalse(dao.exists(successorId), "missing index refuses successor creation");
    assertEquals(1L, raw(unindexed + "_reference_reservations").countDocuments(),
        "IOException leaves the reservation open rather than releasing it prematurely");
    assertThrows(ValueConstraintReferencedException.class, () -> dao.delete(predecessorId, 1L, customGuard));
    assertTrue(dao.exists(predecessorId));
    assertFalse(raw(unindexed).find(new Document("@id", predecessorId)).first().containsKey(FENCE));
  }

  // ---- Seeded repeated interleaved mutations ----

  @Test
  void seededRepeatedInterleavedMutationsMaintainInvariantsAndCleanUp() throws Exception {
    Random random = new Random(SEED);
    for (int round = 0; round < 24; round++) {
      String vcId = createPublishedVc();
      String fieldId = newId("template-fields");
      fieldDao.create(plain(fieldId, "seed-init-" + round));
      List<Callable<Boolean>> tasks = new ArrayList<>();

      // At least one deletion. A deleter may also lose to a completed deletion, or find that a
      // competing deleter already removed or unfenced vcId before its reference count ran.
      int deleters = 1 + random.nextInt(2);
      for (int d = 0; d < deleters; d++) {
        tasks.add(wins(() -> {
          try {
            vcDao.delete(vcId, 1L, guard);
          } catch (ArtifactServerResourceNotFoundException alreadyDeleted) {
            // Lost to a completed deletion.
          } catch (IOException e) {
            String message = String.valueOf(e.getMessage());
            if (deleters == 1 || !message.startsWith(NOT_FENCED)) {
              throw e;
            }
          }
        }));
      }

      // Competing conditional updates on the same field, one binding vcId and one plain.
      if (random.nextBoolean()) {
        tasks.add(wins(() -> fieldDao.update(fieldId, field(fieldId, vcId), 1L)));
        String plainName = "plain-update-" + random.nextInt(1000);
        tasks.add(wins(() -> fieldDao.update(fieldId, plain(fieldId, plainName), 1L)));
      }

      // Guarded referrer creates across fields, elements, and templates.
      int referrerCreates = 1 + random.nextInt(3);
      for (int r = 0; r < referrerCreates; r++) {
        int kind = random.nextInt(3);
        tasks.add(wins(() -> {
          switch (kind) {
            case 0 -> fieldDao.create(field(newId("template-fields"), vcId));
            case 1 -> elementDao.create(bound(newId("template-elements"), vcId, "properties", "f"));
            default -> templateDao.create(bound(newId("templates"), vcId, "properties", "e", "properties", "f"));
          }
        }));
      }

      // Competing guarded successor creations.
      int successorAttempts = random.nextInt(3);
      for (int s = 0; s < successorAttempts; s++) {
        ObjectNode body = successor(newId("value-constraints"), vcId);
        tasks.add(wins(() -> guard.write(Referrer.VALUE_CONSTRAINT, body, -1L, () -> vcDao.create(body))));
      }

      // An optional brief deletion lease acquired and released by an independent coordinator.
      if (random.nextBoolean()) {
        UUID lease = UUID.randomUUID();
        tasks.add(() -> {
          try {
            guard.reserveDeletion(lease, List.of(vcId));
            return true;
          } catch (IOException contended) {
            return false;
          } finally {
            guard.releaseDeletion(lease);
          }
        });
      }

      race(tasks);
      assertRoundInvariants("round " + round + " (" + vcId + ")", vcId);
    }
  }

  private void assertRoundInvariants(String ctx, String vcId) throws Exception {
    assertEquals(0L, reservations().countDocuments(), ctx + ": leaked write reservations");
    assertEquals(0L, deletionReservations().countDocuments(), ctx + ": leaked deletion leases");

    Set<String> fields = referrers(collections.fields(), FIELD_REF, vcId);
    Set<String> elements = referrers(collections.elements(), ELEMENT_REF, vcId);
    Set<String> templates = referrers(collections.templates(), TEMPLATE_REF, vcId);
    Set<String> successors = referrers(collections.valueConstraints(), PREVIOUS, vcId);
    assertTrue(successors.size() <= 1, ctx + ": more than one successor stored");
    assertEquals(!successors.isEmpty(), vcDao.hasSuccessor(vcId), ctx + ": hasSuccessor mismatch");

    Set<String> all = new TreeSet<>(fields);
    all.addAll(elements);
    all.addAll(templates);
    all.addAll(successors);
    if (!vcDao.exists(vcId)) {
      assertEquals(Set.of(), all, ctx + ": dangling references to a deleted value constraint");
    } else {
      assertUnfenced(vcId);
      var expected = new ValueConstraintUsage(fields.size(), elements.size(), templates.size(), successors.size(), 0L);
      assertEquals(expected, guard.usage(vcId), ctx + ": usage mismatch");
      assertEquals(List.copyOf(all), guard.deletionReferences(List.of(vcId)).get(vcId),
          ctx + ": deletionReferences mismatch");
    }
  }

  // ---- Concurrency helpers ----

  /** Starts all tasks together behind one barrier and returns their results in submission order. */
  private <T> List<T> race(List<Callable<T>> tasks) throws Exception {
    CyclicBarrier start = new CyclicBarrier(tasks.size());
    List<Future<T>> futures = new ArrayList<>();
    for (Callable<T> task : tasks) {
      futures.add(pool.submit(() -> {
        start.await(TIMEOUT_SECONDS, SECONDS);
        return task.call();
      }));
    }
    List<T> results = new ArrayList<>();
    for (Future<T> future : futures) {
      results.add(done(future));
    }
    return results;
  }

  /** Returns true if the action completes and false if it loses with a revision conflict. */
  private static Callable<Boolean> wins(Action action) {
    return () -> {
      try {
        action.run();
        return true;
      } catch (ArtifactRevisionConflictException lost) {
        return false;
      }
    };
  }

  private Future<?> background(Action action) {
    return pool.submit(() -> {
      action.run();
      return null;
    });
  }

  private static <T> T done(Future<T> future) throws Exception {
    return future.get(TIMEOUT_SECONDS, SECONDS);
  }

  private static void awaitLatch(CountDownLatch latch, String context) throws IOException {
    try {
      assertTrue(latch.await(TIMEOUT_SECONDS, SECONDS), "timed out waiting " + context);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("interrupted waiting " + context, e);
    }
  }

  // ---- Fixtures and stored state ----

  private String createPublishedVc() throws IOException {
    String id = newId("value-constraints");
    vcDao.create(published(id));
    return id;
  }

  private static ObjectNode published(String id) throws IOException {
    return draft(id, TEXT_VERSION).put("bibo:status", "bibo:published");
  }

  private static ObjectNode draft(String id, String version) throws IOException {
    try (InputStream input = ValueConstraintConcurrencyTest.class.getResourceAsStream(
        "/value-constraints/definitions/text.json")) {
      assertNotNull(input, "text fixture");
      return ((ObjectNode) JsonMapper.STRICT_MAPPER.readTree(input))
          .put("@id", id).put("pav:version", version).put("bibo:status", "bibo:draft");
    }
  }

  private static ObjectNode successor(String id, String predecessorId) throws IOException {
    return draft(id, "1.2.3").put(PREVIOUS, predecessorId);
  }

  private static ObjectNode plain(String id, String name) {
    return JsonMapper.STRICT_MAPPER.createObjectNode().put("@id", id).put("schema:name", name);
  }

  private static ObjectNode field(String id, String vcId) {
    return bound(id, vcId);
  }

  /** An artifact that binds vcId at TEXT_VERSION beneath the given nested property path. */
  private static ObjectNode bound(String id, String vcId, String... path) {
    ObjectNode root = JsonMapper.STRICT_MAPPER.createObjectNode().put("@id", id);
    ObjectNode node = root;
    for (String property : path) {
      node = node.putObject(property);
    }
    node.putObject("_valueConstraintRef").put("id", vcId).put("version", TEXT_VERSION);
    return root;
  }

  private static Set<String> referrers(String collection, String refPath, String vcId) {
    Set<String> ids = new TreeSet<>();
    raw(collection).find(new Document(refPath, vcId)).forEach(doc -> ids.add(doc.getString("@id")));
    return ids;
  }

  private Set<String> leaseIds(UUID operation) {
    Set<String> ids = new TreeSet<>();
    deletionReservations().find(new Document("operation", operation.toString()))
        .forEach(doc -> ids.add(doc.getString("_id")));
    return ids;
  }

  private void assertUnfenced(String id) {
    assertFalse(rawVc(id).containsKey(FENCE), "stale deletion fence on " + id);
  }

  private Document rawVc(String id) {
    Document doc = raw(collections.valueConstraints()).find(new Document("@id", id)).first();
    assertNotNull(doc, "expected stored value constraint " + id);
    return doc;
  }

  private MongoCollection<Document> reservations() {
    return raw(collections.valueConstraints() + "_reference_reservations");
  }

  private MongoCollection<Document> deletionReservations() {
    return raw(collections.valueConstraints() + "_deletion_reservations");
  }

  private static MongoCollection<Document> raw(String collection) {
    return client.getDatabase(DATABASE).getCollection(collection);
  }

  private static String indexed(String collection) {
    raw(collection).createIndex(Indexes.ascending("@id"), new IndexOptions().unique(true));
    return collection;
  }

  private static String newId(String kind) {
    return "https://repo.metadatacenter.org/" + kind + "/" + UUID.randomUUID();
  }
}
