package org.metadatacenter.server.search.permission;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.neo4j.harness.CedarNeo4jBuilders;
import org.metadatacenter.server.queue.util.PermissionQueueService;
import org.metadatacenter.server.search.SearchPermissionQueueEvent;
import org.metadatacenter.server.search.SearchPermissionQueueEventType;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Record;
import org.neo4j.driver.Values;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.harness.Neo4j;

import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Tag("integration")
class Neo4jSearchPermissionOutboxTest {

  // One harness serves every test, since booting one takes several seconds. The restart tests
  // restart the outbox's client, which a new driver does, and never need a new database.
  private static Neo4j neo4j;

  @BeforeAll
  static void startDatabase() {
    // Bolt over TCP only, as Netty 4.2 requires, with a close that takes under a second.
    neo4j = CedarNeo4jBuilders.newInProcessBuilder().build();
  }

  /**
   * Gives each test the graph of a freshly booted harness. Its outbox finds no nodes, and none of
   * the constraints or indexes an earlier test's outbox created, so the test asserting that the
   * outbox creates its indexes still proves it.
   */
  @BeforeEach
  void blankDatabase() {
    GraphDatabaseService database = neo4j.defaultDatabaseService();
    database.executeTransactionally("MATCH (n) DETACH DELETE n");
    for (String constraint : names(database, "SHOW CONSTRAINTS YIELD name RETURN name")) {
      database.executeTransactionally("DROP CONSTRAINT `" + constraint + "`");
    }
    for (String index : names(database, "SHOW INDEXES YIELD name, type WHERE type <> 'LOOKUP' RETURN name")) {
      database.executeTransactionally("DROP INDEX `" + index + "`");
    }
  }

  @AfterAll
  static void stopDatabase() {
    if (neo4j != null) {
      neo4j.close();
    }
  }

  private static List<String> names(GraphDatabaseService database, String query) {
    return database.executeTransactionally(query, Map.of(),
        result -> result.stream().map(row -> (String) row.get("name")).toList());
  }

  /**
   * A permission change records its event in its own transaction, so the event commits with the change
   * and is rolled back with it: an ACL change can neither commit without its event nor leave one
   * behind for a change that never happened.
   */
  @Test
  void anEventWrittenInTheChangesTransactionCommitsAndRollsBackWithIt() {
    try (var driver = GraphDatabase.driver(neo4j.boltURI(), AuthTokens.none());
         var outbox = new Neo4jSearchPermissionOutbox(driver);
         var service = new SearchPermissionEnqueueService(
             org.mockito.Mockito.mock(org.metadatacenter.server.queue.util.PermissionQueueService.class), outbox)) {
      var folder = org.metadatacenter.id.CedarFolderId.build("https://repo.metadatacenter.orgx/folders/changed");
      var template = org.metadatacenter.id.CedarUntypedFilesystemResourceId.build(
          "https://repo.metadatacenter.orgx/templates/rolled-back");
      try (var session = driver.session()) {
        session.writeTransaction(tx -> {
          service.permissionsChangedEvent(folder, true).writeIn(tx);
          return null;
        });
        try (var tx = session.beginTransaction()) {
          service.permissionsChangedEvent(template, false).writeIn(tx);
          tx.rollback();
        }
      }

      var pending = outbox.pending(100);
      assertEquals(1, pending.size(), "only the committed change's event is recorded");
      assertEquals(folder.getId(), pending.get(0).event().getId());
      assertEquals(SearchPermissionQueueEventType.FOLDER_PERMISSION_CHANGED, pending.get(0).event().getEventType());
    }
  }

  /**
   * The relay is woken when the change commits. Woken any earlier it would read the outbox before the event is
   * there, and the change would reach search a full interval late.
   */
  @Test
  void aChangesEventIsDeliveredAsSoonAsTheChangeCommits() throws Exception {
    var queue = mock(PermissionQueueService.class);
    var delivered = new LinkedBlockingQueue<String>();
    when(queue.enqueueEvent(any())).thenAnswer(call -> delivered.add(call.<SearchPermissionQueueEvent>getArgument(0).getId()));
    try (var driver = GraphDatabase.driver(neo4j.boltURI(), AuthTokens.none());
         var service = new SearchPermissionEnqueueService(queue, new Neo4jSearchPermissionOutbox(driver));
         var session = driver.session()) {
      service.start();
      service.resourceMoved("before");
      assertEquals("before", delivered.poll(20, TimeUnit.SECONDS), "the relay has started");

      var folder = org.metadatacenter.id.CedarFolderId.build("https://repo.metadatacenter.orgx/folders/shared");
      var event = service.permissionsChangedEvent(folder, true);
      session.writeTransaction(tx -> {
        event.writeIn(tx);
        // Longer than the relay needs to look, find nothing and begin its five-second wait.
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(700));
        return null;
      });
      event.afterCommit();

      assertEquals(folder.getId(), delivered.poll(2, TimeUnit.SECONDS), "the committed change is delivered at once");
    }
  }

  @Test
  void eventsSurviveAClientRestartAndDisappearOnlyAfterAcknowledgement() {
    String outboxId;
    try (var first = new Neo4jSearchPermissionOutbox(
        GraphDatabase.driver(neo4j.boltURI(), AuthTokens.none()))) {
      outboxId = first.append(new SearchPermissionQueueEvent(
          "resource-1", SearchPermissionQueueEventType.RESOURCE_PERMISSION_CHANGED));
      assertEquals(1, first.count());
    }

    try (var restarted = new Neo4jSearchPermissionOutbox(
        GraphDatabase.driver(neo4j.boltURI(), AuthTokens.none()))) {
      var pending = restarted.pending(100);
      assertEquals(1, pending.size());
      assertEquals(outboxId, pending.get(0).outboxId());
      assertEquals("resource-1", pending.get(0).event().getId());
      assertEquals(SearchPermissionQueueEventType.RESOURCE_PERMISSION_CHANGED,
          pending.get(0).event().getEventType());

      restarted.remove(List.of(outboxId));
      assertEquals(0, restarted.count());
    }
  }

  @Test
  void malformedEntriesAreQuarantinedWithoutBlockingValidEvents() {
    try (var seedDriver = GraphDatabase.driver(neo4j.boltURI(), AuthTokens.none());
         var session = seedDriver.session()) {
      session.writeTransaction(tx -> {
        tx.run("CREATE (:CedarSearchPermissionOutbox {outboxId: 'missing-type', "
            + "resourceId: 'resource-missing-type', createdAtTS: 0})").consume();
        tx.run("CREATE (:CedarSearchPermissionOutbox {outboxId: 'unknown-type', "
            + "resourceId: 'resource-unknown-type', eventType: 'NOT_A_REAL_EVENT', createdAtTS: 1})")
            .consume();
        return null;
      });
    }

    try (var outbox = new Neo4jSearchPermissionOutbox(
        GraphDatabase.driver(neo4j.boltURI(), AuthTokens.none()))) {
      String validId = outbox.append(new SearchPermissionQueueEvent(
          "resource-valid", SearchPermissionQueueEventType.RESOURCE_PERMISSION_CHANGED));

      var pending = outbox.pending(100);
      assertEquals(3, outbox.count(), "relay reads must not run the full quarantine scan");
      outbox.quarantineMalformed();

      assertEquals(1, pending.size());
      assertEquals(validId, pending.get(0).outboxId());
      assertEquals("resource-valid", pending.get(0).event().getId());
      assertEquals(1, outbox.count(), "only the valid active event should remain pending");
    }

    try (var inspectionDriver = GraphDatabase.driver(neo4j.boltURI(), AuthTokens.none());
         var session = inspectionDriver.session()) {
      long deadLetters = session.readTransaction(tx -> tx.run(
              "MATCH (e:CedarSearchPermissionOutboxDeadLetter) RETURN count(e) AS count")
          .single().get("count").asLong());
      long stillActive = session.readTransaction(tx -> tx.run(
              "MATCH (e:CedarSearchPermissionOutboxDeadLetter:CedarSearchPermissionOutbox) "
                  + "RETURN count(e) AS count")
          .single().get("count").asLong());
      long reasons = session.readTransaction(tx -> tx.run(
              "MATCH (e:CedarSearchPermissionOutboxDeadLetter) "
                  + "WHERE e.deadLetterReason IS NOT NULL AND e.deadLetteredAtTS IS NOT NULL "
                  + "RETURN count(e) AS count")
          .single().get("count").asLong());
      long relayLocks = session.readTransaction(tx -> tx.run(
              "MATCH (lock:CedarSearchPermissionOutboxRelayLock "
                  + "{name: 'search-permission-relay'}) RETURN count(lock) AS count")
          .single().get("count").asLong());

      assertEquals(2, deadLetters);
      assertEquals(0, stillActive, "dead letters must not remain in the active relay label");
      assertEquals(2, reasons, "each quarantined entry should explain when and why it was parked");
      assertEquals(1, relayLocks, "relay scans and acknowledgements must share a database mutex");
    }
  }

  @Test
  void batchAcknowledgementPreservesNewEventsAndDoesNotBlockAppendOnTheRelayLock() throws Exception {
    try (var driver = GraphDatabase.driver(neo4j.boltURI(), AuthTokens.none());
         var outbox = new Neo4jSearchPermissionOutbox(driver)) {
      String first = outbox.append(new SearchPermissionQueueEvent(
          "resource-1", SearchPermissionQueueEventType.RESOURCE_MOVED));
      String second = outbox.append(new SearchPermissionQueueEvent(
          "resource-2", SearchPermissionQueueEventType.RESOURCE_MOVED));
      assertEquals(2, outbox.pending(100).size());
      try (var session = driver.session()) {
        session.run("CALL db.awaitIndexes(30)").consume();
        var indexes = session.run("SHOW INDEXES YIELD name, state WHERE name STARTS WITH "
            + "'cedar_search_permission_outbox_' RETURN name, state").list();
        assertTrue(indexes.stream().anyMatch(r -> r.get("name").asString().equals(
            "cedar_search_permission_outbox_id") && r.get("state").asString().equals("ONLINE")));
        assertTrue(indexes.stream().anyMatch(r -> r.get("name").asString().equals(
            "cedar_search_permission_outbox_created_id") && r.get("state").asString().equals("ONLINE")));
        try (var tx = session.beginTransaction()) {
          tx.run("MATCH (lock:CedarSearchPermissionOutboxRelayLock) SET lock.version = 42").consume();
          var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
          try {
            executor.submit(() -> outbox.append(new SearchPermissionQueueEvent(
                "resource-new", SearchPermissionQueueEventType.RESOURCE_MOVED)))
                .get(3, java.util.concurrent.TimeUnit.SECONDS);
          } finally {
            executor.shutdownNow();
          }
          tx.commit();
        }
      }
      outbox.remove(List.of(first, second));
      outbox.remove(List.of(first, second)); // Another process may acknowledge the same batch.
      assertEquals(1, outbox.count());
      assertEquals("resource-new", outbox.pending(100).get(0).event().getId());
    }
  }

  @Test
  void concurrentlyAcknowledgedEntryIsIgnoredWhenNeo4jReturnsANullProjection() {
    Record record = mock(Record.class);
    when(record.get("outboxId")).thenReturn(Values.value("outbox-1"));
    when(record.get("resourceId")).thenReturn(Values.value("resource-1"));
    when(record.get("eventType")).thenReturn(Values.NULL);

    assertTrue(Neo4jSearchPermissionOutbox.entryFromRecord(record).isEmpty());
  }

  @Test
  void relayedEntriesStayDurableInNeo4jAndBecomeEligibleAgainAfterLeaseExpiry() {
    try (var driver = GraphDatabase.driver(neo4j.boltURI(), AuthTokens.none());
         var outbox = new Neo4jSearchPermissionOutbox(driver)) {
      String outboxId = outbox.append(new SearchPermissionQueueEvent(
          "resource-1", SearchPermissionQueueEventType.RESOURCE_PERMISSION_CHANGED));

      var initial = outbox.pending(100, 10_000L);
      assertEquals(1, initial.size());
      assertEquals(outboxId, initial.get(0).outboxId());
      assertEquals(outboxId, initial.get(0).event().getOutboxId(),
          "relayed queue events must carry their outbox identifier");

      outbox.markRelayed(List.of(outboxId), 40_000L);
      assertEquals(1, outbox.count(), "marking an entry relayed must keep it durable until the worker removes it");
      assertTrue(outbox.pending(100, 40_000L).isEmpty(),
          "a relayed entry must stay suppressed while its lease is active");

      var expired = outbox.pending(100, 40_001L);
      assertEquals(1, expired.size(), "an unacknowledged entry must be re-selected once the relay lease expires");
      assertEquals(outboxId, expired.get(0).outboxId());

      outbox.remove(List.of(outboxId));
      assertEquals(0, outbox.count());

      // A racing markRelayed after the worker already removed the entry must not recreate a node.
      outbox.markRelayed(List.of(outboxId), 50_000L);
      assertEquals(0, outbox.count());
    }
  }

  @Test
  void quarantineMovesDeadLetteredOutboxEntriesOutOfTheActiveLabel() {
    try (var driver = GraphDatabase.driver(neo4j.boltURI(), AuthTokens.none());
         var outbox = new Neo4jSearchPermissionOutbox(driver)) {
      String outboxId = outbox.append(new SearchPermissionQueueEvent(
          "resource-poison", SearchPermissionQueueEventType.RESOURCE_PERMISSION_CHANGED));

      outbox.quarantine(List.of(outboxId), "indexing blew up");

      assertEquals(0, outbox.count());
      try (var session = driver.session()) {
        Record row = session.readTransaction(tx -> tx.run(
            "MATCH (e:CedarSearchPermissionOutboxDeadLetter {outboxId: $id}) "
                + "RETURN e.deadLetterReason AS reason, e.deadLetteredAtTS IS NOT NULL AS stamped",
            Map.of("id", outboxId)).single());
        assertEquals("indexing blew up", row.get("reason").asString());
        assertTrue(row.get("stamped").asBoolean());
      }
    }
  }

  /**
   * End-to-end regression for redis-kill: an event relayed to Redis just before Redis is killed
   * (losing its in-memory queue before the worker projects it) stays durable in Neo4j, is
   * re-relayed into a fresh Redis instance once the lease expires, and is removed from Neo4j only
   * after SearchPermissionExecutorService finishes projecting it to search.
   */
  @Test
  void aPermissionEventLostWhenRedisIsKilledIsReRelayedAndRemovedOnlyAfterProjection() throws Exception {
    String resourceId = "https://repo.metadatacenter.orgx/template-fields/0c19fa81-80e3-4251-9175-1d7fe697a9ca";
    var clockMillis = new java.util.concurrent.atomic.AtomicLong(1_000_000L);
    java.time.Clock clock = new java.time.Clock() {
      @Override public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
      @Override public java.time.Clock withZone(java.time.ZoneId zone) { return this; }
      @Override public java.time.Instant instant() { return java.time.Instant.ofEpochMilli(clockMillis.get()); }
    };

    try (var driver = GraphDatabase.driver(neo4j.boltURI(), AuthTokens.none());
         var outbox = new Neo4jSearchPermissionOutbox(driver)) {
      String outboxId = outbox.append(new SearchPermissionQueueEvent(
          resourceId, SearchPermissionQueueEventType.RESOURCE_PERMISSION_CHANGED));

      // Phase 1: Relay delivers the event to Redis #1, then Redis #1 is killed before any worker claims it.
      try (var redisBeforeKill = org.metadatacenter.server.queue.util.EmbeddedRedis.start()) {
        var queueBeforeKill = new PermissionQueueService(
            org.metadatacenter.server.queue.util.QueueTestConfig.onPort(redisBeforeKill.port()));
        try {
          var relay = new SearchPermissionEnqueueService(
              queueBeforeKill, outbox, java.time.Duration.ofSeconds(30), clock);
          assertEquals(SearchPermissionEnqueueService.RelayResult.IDLE, relay.relayPending());
          assertEquals(1, queueBeforeKill.messageCount(), "event reached Redis #1");
          assertEquals(1, outbox.count(), "event must stay durable in Neo4j while unprojected in Redis");
        } finally {
          queueBeforeKill.close();
        }
      }

      // Phase 2: Redis #2 comes back completely empty. Once the relay lease expires, the relay re-enqueues it.
      try (var redisAfterRestart = org.metadatacenter.server.queue.util.EmbeddedRedis.start()) {
        var queueAfterRestart = new PermissionQueueService(
            org.metadatacenter.server.queue.util.QueueTestConfig.onPort(redisAfterRestart.port()));
        try {
          assertEquals(0, queueAfterRestart.messageCount(), "fresh Redis starts empty after SIGKILL");
          var relay = new SearchPermissionEnqueueService(
              queueAfterRestart, outbox, java.time.Duration.ofSeconds(30), clock);

          clockMillis.addAndGet(30_001L);
          assertEquals(SearchPermissionEnqueueService.RelayResult.IDLE, relay.relayPending());
          assertEquals(1, queueAfterRestart.messageCount(), "expired unacknowledged event must be re-relayed");

          queueAfterRestart.initializeBlockingQueue();
          List<String> claimed = queueAfterRestart.waitForMessages();
          assertEquals(2, claimed.size());
          SearchPermissionQueueEvent replayed = org.metadatacenter.util.json.JsonMapper.TOLERANT_MAPPER
              .readValue(claimed.get(1), SearchPermissionQueueEvent.class);
          assertEquals(resourceId, replayed.getId());
          assertEquals(outboxId, replayed.getOutboxId());

          var indexing = mock(org.metadatacenter.server.search.elasticsearch.service.NodeIndexingService.class);
          var folders = mock(org.metadatacenter.server.FolderServiceSession.class);
          var field = new org.metadatacenter.model.folderserver.basic.FolderServerField();
          field.setId(resourceId);
          when(folders.findResourceById(org.metadatacenter.id.CedarUntypedArtifactId.build(resourceId)))
              .thenReturn(field);

          var executor = new SearchPermissionExecutorService(
              mock(org.metadatacenter.server.search.util.IndexUtils.class),
              mock(org.metadatacenter.server.search.elasticsearch.service.NodeSearchingService.class),
              indexing, folders,
              mock(org.metadatacenter.server.ResourcePermissionServiceSession.class),
              mock(org.metadatacenter.server.CategoryServiceSession.class),
              mock(org.metadatacenter.rest.context.CedarRequestContext.class),
              outbox);
          try {
            executor.handleEvent(replayed);
          } finally {
            // Do not close the shared outbox/driver before asserting below; close executor's pool only via close().
          }
          org.mockito.Mockito.verify(indexing).updatePermissionProjection(
              org.mockito.ArgumentMatchers.eq(field), any(), any(), any(), any());
          assertEquals(0, outbox.count(), "projection completion must remove the durable outbox entry");
          executor.close();
        } finally {
          queueAfterRestart.close();
        }
      }
    }
  }
}
