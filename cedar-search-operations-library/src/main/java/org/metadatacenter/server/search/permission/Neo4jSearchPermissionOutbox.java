package org.metadatacenter.server.search.permission;

import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.server.neo4j.GraphTransactionTimeouts;
import org.metadatacenter.server.neo4j.Neo4jDrivers;
import org.metadatacenter.server.search.SearchPermissionQueueEvent;
import org.metadatacenter.server.search.SearchPermissionQueueEventType;
import org.neo4j.driver.Driver;
import org.neo4j.driver.Record;
import org.neo4j.driver.Session;
import org.neo4j.driver.Transaction;
import org.neo4j.driver.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Durable hand-off between a graph mutation and the Redis permission queue.
 *
 * <p>The node is deliberately outside the resource label hierarchy, so normal workspace and search
 * queries never see it. A relay may enqueue an entry and crash before removing it; that creates a
 * duplicate after restart, which is safe because every permission projection operation is
 * idempotent. Removing before enqueueing would create the data-loss window this outbox exists to
 * close.</p>
 */
final class Neo4jSearchPermissionOutbox implements SearchPermissionOutbox {

  private static final Logger log = LoggerFactory.getLogger(Neo4jSearchPermissionOutbox.class);
  private static final String LABEL = "CedarSearchPermissionOutbox";
  private static final String DEAD_LETTER_LABEL = "CedarSearchPermissionOutboxDeadLetter";
  private static final String RELAY_LOCK_LABEL = "CedarSearchPermissionOutboxRelayLock";
  private static final String RELAY_LOCK_NAME = "search-permission-relay";
  private static final String RELAY_LOCK_CONSTRAINT = "cedar_search_permission_outbox_relay_lock_name";
  private static final List<String> VALID_EVENT_TYPES = Arrays.stream(SearchPermissionQueueEventType.values())
      .map(Enum::name)
      .toList();

  private final Driver driver;
  private volatile boolean relayLockReady;

  Neo4jSearchPermissionOutbox(CedarConfig cedarConfig) {
    this.driver = Neo4jDrivers.open(cedarConfig);
  }

  Neo4jSearchPermissionOutbox(Driver driver) {
    this.driver = driver;
  }

  private synchronized void ensureRelayLock() {
    if (relayLockReady) {
      return;
    }
    String constraintQuery = "CREATE CONSTRAINT " + RELAY_LOCK_CONSTRAINT + " IF NOT EXISTS "
        + "FOR (lock:" + RELAY_LOCK_LABEL + ") REQUIRE lock.name IS UNIQUE";
    String lockQuery = "MERGE (:" + RELAY_LOCK_LABEL + " {name: $name})";
    try (Session session = driver.session()) {
      session.run(constraintQuery, GraphTransactionTimeouts.longRunning()).consume();
      session.run("CREATE INDEX cedar_search_permission_outbox_id IF NOT EXISTS "
          + "FOR (e:" + LABEL + ") ON (e.outboxId)", GraphTransactionTimeouts.longRunning()).consume();
      session.run("CREATE INDEX cedar_search_permission_outbox_created_id IF NOT EXISTS "
          + "FOR (e:" + LABEL + ") ON (e.createdAtTS, e.outboxId)", GraphTransactionTimeouts.longRunning()).consume();
      session.run(lockQuery, Map.of("name", RELAY_LOCK_NAME), GraphTransactionTimeouts.longRunning()).consume();
      relayLockReady = true;
    }
  }

  private static void acquireRelayLock(Transaction tx) {
    // The uniqueness constraint installed by ensureRelayLock makes this a single cross-process
    // mutex. Updating the node acquires Neo4j's exclusive write lock until the transaction commits.
    String query = "MATCH (lock:" + RELAY_LOCK_LABEL + " {name: $name}) "
        + "SET lock.version = coalesce(lock.version, 0) + 1";
    tx.run(query, Map.of("name", RELAY_LOCK_NAME)).consume();
  }

  @Override
  public String append(SearchPermissionQueueEvent event) {
    try (Session session = driver.session()) {
      return session.writeTransaction(tx -> appendIn(tx, event), GraphTransactionTimeouts.request());
    }
  }

  /**
   * Records the event in a transaction the caller owns, so that it commits with the change that
   * requires it. Returns the entry's outbox identifier.
   */
  static String appendIn(Transaction tx, SearchPermissionQueueEvent event) {
    String outboxId = UUID.randomUUID().toString();
    String query = "CREATE (e:" + LABEL + " {outboxId: $outboxId, resourceId: $resourceId, "
        + "eventType: $eventType, createdAt: $createdAt, createdAtTS: $createdAtTS})";
    Map<String, Object> parameters = Map.of(
        "outboxId", outboxId,
        "resourceId", event.getId(),
        "eventType", event.getEventType().name(),
        "createdAt", event.getCreatedAt(),
        "createdAtTS", event.getCreatedAtTS());
    tx.run(query, parameters).consume();
    return outboxId;
  }

  @Override
  public List<Entry> pending(int limit, long relayedBeforeMillis) {
    ensureRelayLock();
    String query = "MATCH (e:" + LABEL + ") "
        + "WHERE e.createdAtTS IS NOT NULL AND e.outboxId IS NOT NULL "
        + "AND e.resourceId IS NOT NULL AND e.eventType IN $validEventTypes "
        + "AND (e.relayedAtTS IS NULL OR e.relayedAtTS < $relayedBeforeMillis) "
        + "WITH e ORDER BY e.createdAtTS, e.outboxId LIMIT $limit "
        + "RETURN toString(e.outboxId) AS outboxId, toString(e.resourceId) AS resourceId, "
        + "toString(e.eventType) AS eventType";
    try (Session session = driver.session()) {
      return session.writeTransaction(tx -> {
        acquireRelayLock(tx);
        List<Entry> entries = new ArrayList<>();
        for (Record record : tx.run(query, Map.of(
            "limit", limit,
            "validEventTypes", VALID_EVENT_TYPES,
            "relayedBeforeMillis", relayedBeforeMillis)).list()) {
          entryFromRecord(record).ifPresent(entries::add);
        }
        return entries;
      }, GraphTransactionTimeouts.request());
    }
  }

  @Override
  public void markRelayed(List<String> outboxIds, long relayedAtMillis) {
    if (outboxIds.isEmpty()) {
      return;
    }
    ensureRelayLock();
    // MATCH (never MERGE) so entries the worker already projected and deleted stay deleted.
    String query = "UNWIND $outboxIds AS outboxId "
        + "MATCH (e:" + LABEL + " {outboxId: outboxId}) "
        + "SET e.relayedAtTS = $relayedAtTS";
    try (Session session = driver.session()) {
      session.writeTransaction(tx -> {
        acquireRelayLock(tx);
        tx.run(query, Map.of("outboxIds", outboxIds, "relayedAtTS", relayedAtMillis)).consume();
        return null;
      }, GraphTransactionTimeouts.request());
    }
  }

  @Override
  public void quarantineMalformed() {
    // Maintenance is independent of the relay mutex and runs at most once a minute per
    // producer. Pending selection excludes malformed nodes, so they cannot block delivery.
    String quarantineQuery = "MATCH (e:" + LABEL + ") "
        + "WHERE e.outboxId IS NULL OR e.resourceId IS NULL OR e.eventType IS NULL OR e.createdAtTS IS NULL "
        + "OR NOT e.eventType IN $validEventTypes "
        + "WITH e, CASE "
        + "WHEN e.outboxId IS NULL THEN 'missing outboxId' "
        + "WHEN e.resourceId IS NULL THEN 'missing resourceId' "
        + "WHEN e.eventType IS NULL THEN 'missing eventType' "
        + "WHEN e.createdAtTS IS NULL THEN 'missing createdAtTS' "
        + "ELSE 'unknown eventType: ' + toString(e.eventType) END AS reason "
        + "SET e:" + DEAD_LETTER_LABEL + ", e.deadLetterReason = reason, "
        + "e.deadLetteredAtTS = $deadLetteredAtTS "
        + "REMOVE e:" + LABEL + " "
        + "RETURN coalesce(toString(e.outboxId), '<missing>') AS outboxId, reason";
    try (Session session = driver.session()) {
      session.writeTransaction(tx -> {
        List<Record> quarantined = tx.run(quarantineQuery, Map.of(
            "validEventTypes", VALID_EVENT_TYPES,
            "deadLetteredAtTS", TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis()))).list();
        if (!quarantined.isEmpty()) {
          List<String> descriptions = quarantined.stream()
              .map(record -> record.get("outboxId").asString() + " (" + record.get("reason").asString() + ")")
              .toList();
          log.error("Quarantined {} malformed search-permission outbox event(s): {}",
              descriptions.size(), descriptions);
        }
        return null;
      }, GraphTransactionTimeouts.request());
    }
  }

  static Optional<Entry> entryFromRecord(Record record) {
    Value outboxId = record.get("outboxId");
    Value resourceId = record.get("resourceId");
    Value eventType = record.get("eventType");
    if (outboxId.isNull() || resourceId.isNull() || eventType.isNull()) {
      // Resource and group servers relay the same durable outbox. If one removes an acknowledged
      // node while the other is materializing its projection, Neo4j can return null properties to
      // the losing reader. The event was already delivered by the winner, so there is no work to
      // retry and this must not be treated as a malformed persisted record.
      log.debug("Skipping a search-permission outbox event concurrently acknowledged by another relay");
      return Optional.empty();
    }
    String eventTypeName = eventType.asString();
    if (!VALID_EVENT_TYPES.contains(eventTypeName)) {
      // A malformed event committed after the maintenance pass will be parked by the
      // next pass. Do not let that narrow race abort the valid entries already selected here.
      log.warn("Skipping search-permission outbox event {} with unknown event type {}; "
          + "the next maintenance pass will quarantine it", outboxId.asString(), eventTypeName);
      return Optional.empty();
    }
    String id = outboxId.asString();
    return Optional.of(new Entry(id,
        new SearchPermissionQueueEvent(resourceId.asString(),
            SearchPermissionQueueEventType.valueOf(eventTypeName), id)));
  }

  @Override
  public void remove(List<String> outboxIds) {
    if (outboxIds.isEmpty()) {
      return;
    }
    ensureRelayLock();
    String query = "UNWIND $outboxIds AS outboxId MATCH (e:" + LABEL + " {outboxId: outboxId}) DELETE e";
    try (Session session = driver.session()) {
      session.writeTransaction(tx -> {
        acquireRelayLock(tx);
        tx.run(query, Map.of("outboxIds", outboxIds)).consume();
        return null;
      }, GraphTransactionTimeouts.request());
    }
  }

  @Override
  public void quarantine(List<String> outboxIds, String reason) {
    if (outboxIds.isEmpty()) {
      return;
    }
    ensureRelayLock();
    String query = "UNWIND $outboxIds AS outboxId "
        + "MATCH (e:" + LABEL + " {outboxId: outboxId}) "
        + "SET e:" + DEAD_LETTER_LABEL + ", e.deadLetterReason = $reason, e.deadLetteredAtTS = $deadLetteredAtTS "
        + "REMOVE e:" + LABEL;
    try (Session session = driver.session()) {
      session.writeTransaction(tx -> {
        acquireRelayLock(tx);
        tx.run(query, Map.of(
            "outboxIds", outboxIds,
            "reason", reason,
            "deadLetteredAtTS", TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis()))).consume();
        return null;
      }, GraphTransactionTimeouts.request());
    }
  }

  @Override
  public long count() {
    String query = "MATCH (e:" + LABEL + ") RETURN count(e) AS pending";
    try (Session session = driver.session()) {
      return session.readTransaction(tx -> tx.run(query).single().get("pending").asLong(), GraphTransactionTimeouts.request());
    }
  }

  @Override
  public void close() {
    driver.close();
  }
}
