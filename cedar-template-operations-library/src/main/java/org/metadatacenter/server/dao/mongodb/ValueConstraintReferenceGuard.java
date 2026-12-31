package org.metadatacenter.server.dao.mongodb;

import com.fasterxml.jackson.databind.JsonNode;
import com.mongodb.MongoException;
import com.mongodb.MongoWriteException;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.model.BulkWriteOptions;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.UpdateOneModel;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.Projections;
import org.bson.BsonType;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.constant.LinkedData;
import org.metadatacenter.exception.ArtifactServerResourceNotFoundException;
import org.metadatacenter.server.dao.ArtifactRevisionConflictException;
import org.metadatacenter.server.dao.ValueConstraintReferenceCheck;
import org.metadatacenter.server.dao.ValueConstraintUsage;
import org.metadatacenter.server.dao.mongodb.ValueConstraintReferences.Bounds;
import org.metadatacenter.server.dao.mongodb.ValueConstraintReferences.Reference;
import org.metadatacenter.server.dao.mongodb.ValueConstraintReferences.UncertainReferenceException;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Filters.exists;
import static com.mongodb.client.model.Filters.ne;
import static com.mongodb.client.model.Updates.set;

/**
 * The authoritative check of references to a value-constraint revision, coordinated with writes that may add one.
 *
 * <p>The check reads the stored documents themselves, so it does not depend on search, the graph or the
 * caller's permissions. It walks every stored document of every referring kind, which covers every stored
 * version, since each version is a document of its own. It matches the exact revision identity in a binding or a
 * reference operand at any depth. A reference it can not read, a store it can not reach and a scan beyond its
 * bounds each raise an {@link IOException}, so the deletion is refused.
 *
 * <p>Writers and the deletion meet in the database, following {@link TemplateReferenceGuard}. A writer records
 * a reservation naming every revision its body refers to, then requires each to be published and unfenced,
 * then writes. {@link ValueConstraintDaoMongoDB#delete} fences the revision first and then calls
 * {@link #countReferences}, which reads reservations before stored documents. A writer that passed the fence
 * check had reserved before the fence, so the deletion sees either its reservation or its stored document.
 * A writer that arrives later fails the fence check. A write whose outcome is unknown keeps its reservation and
 * blocks the deletion until a revision predicate proves that the write can no longer commit.
 *
 * <p>The guard needs a replica set's primary for reads. Reservations are written with majority acknowledgement.
 */
public final class ValueConstraintReferenceGuard implements ValueConstraintReferenceCheck {

  /** The kinds of saved artifact that can refer to a value-constraint revision. */
  public enum Referrer {
    FIELD, ELEMENT, TEMPLATE, VALUE_CONSTRAINT
  }

  /** The collections each referring kind is stored in. */
  public record Collections(String fields, String elements, String templates, String valueConstraints) {
  }

  /**
   * Bounds on one check. A check that would exceed one refuses instead.
   *
   * @param maxDepth             the deepest nesting walked in one document
   * @param maxNodesPerDocument  the most JSON nodes walked in one document
   * @param maxReferences        the most distinct references in one document
   * @param maxDocuments         the most stored documents read by one check
   * @param maxReservations      the most open reservations for one revision
   * @param maxTime              the longest one check may take
   * @param batchSize            the documents fetched per round trip, which bounds memory
   */
  public record Limits(int maxDepth, int maxNodesPerDocument, int maxReferences, long maxDocuments,
                       int maxReservations, Duration maxTime, int batchSize) {
    public static final Limits DEFAULT = new Limits(512, 2_000_000, 10_000, 5_000_000L, 10_000,
        Duration.ofMinutes(5), 100);

    Bounds bounds() {
      return new Bounds(maxDepth, maxNodesPerDocument, maxReferences);
    }
  }

  @FunctionalInterface
  public interface ReferrerWrite<T> {
    T run() throws IOException, ArtifactServerResourceNotFoundException;
  }

  public static final int MAX_DELETION_REFERENCE_TARGETS = 1_000;
  static final int DEFAULT_MAX_DELETION_REFERENCE_ENTRIES = 100_000;
  static final int DEFAULT_MAX_DELETION_REFERENCE_ID_LENGTH = 4_096;

  private static final Referrer[] DELETION_REFERENCE_SCAN_ORDER = {
      Referrer.VALUE_CONSTRAINT, Referrer.FIELD, Referrer.ELEMENT, Referrer.TEMPLATE
  };

  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ValueConstraintReferenceGuard.class);

  private final Map<Referrer, MongoCollection<Document>> referrers = new EnumMap<>(Referrer.class);
  private final MongoCollection<Document> reservations;
  private final MongoCollection<Document> deletionReservations;
  private static final Duration DELETION_LEASE = Duration.ofMinutes(30);
  private final ValueConstraintDaoMongoDB valueConstraints;
  private final Limits limits;
  private final DeletionReferenceScans deletionScans;

  public ValueConstraintReferenceGuard(MongoClient client, String database, Collections collections) {
    this(client, database, collections, Limits.DEFAULT);
  }

  public ValueConstraintReferenceGuard(MongoClient client, String database, Collections collections, Limits limits) {
    // Group a short burst of simultaneous deletes without extending a check's deadline.
    this(client, database, collections, limits, 64, Duration.ofMillis(25));
  }

  ValueConstraintReferenceGuard(MongoClient client, String database, Collections collections, Limits limits,
                                int scanCapacity, Duration gatherTime) {
    var db = client.getDatabase(database);
    referrers.put(Referrer.FIELD, db.getCollection(collections.fields()).withReadPreference(ReadPreference.primary()));
    referrers.put(Referrer.ELEMENT,
        db.getCollection(collections.elements()).withReadPreference(ReadPreference.primary()));
    referrers.put(Referrer.TEMPLATE,
        db.getCollection(collections.templates()).withReadPreference(ReadPreference.primary()));
    referrers.put(Referrer.VALUE_CONSTRAINT,
        db.getCollection(collections.valueConstraints()).withReadPreference(ReadPreference.primary()));
    reservations = db.getCollection(collections.valueConstraints() + "_reference_reservations")
        .withReadPreference(ReadPreference.primary())
        .withWriteConcern(WriteConcern.MAJORITY);
    deletionReservations = db.getCollection(collections.valueConstraints() + "_deletion_reservations")
        .withReadPreference(ReadPreference.primary())
        .withWriteConcern(WriteConcern.MAJORITY);
    valueConstraints = new ValueConstraintDaoMongoDB(client, database, collections.valueConstraints());
    this.limits = limits;
    this.deletionScans = new DeletionReferenceScans(scanCapacity, gatherTime, this::countDeletionReferences);
  }

  /**
   * Runs a write of a field, element, template or value constraint whose body may refer to value constraints.
   * A body without references is written directly. Otherwise each referenced revision must be published and not
   * being deleted, for exactly its identity and version, while a reservation holds off its deletion.
   *
   * @param expectedRevision the revision a conditional update replaces, 0 for a legacy document without one, or a
   *                         negative number for a create
   * @throws IllegalArgumentException          when the body holds a malformed or unversioned reference
   * @throws ArtifactRevisionConflictException when a referenced revision is not published or is being deleted;
   *                                           nothing is written
   */
  public <T> T write(Referrer referrer, JsonNode body, long expectedRevision, ReferrerWrite<T> write)
      throws IOException, ArtifactServerResourceNotFoundException {
    Set<Reference> references;
    try {
      references = ValueConstraintReferences.collect(JsonMapper.MAPPER.convertValue(body, Object.class),
          limits.bounds());
    } catch (UncertainReferenceException e) {
      throw new IllegalArgumentException(e.getMessage(), e);
    }
    // A successor also depends on its predecessor. Reserve the predecessor together with any
    // field references, then recheck its published version under that reservation below.
    if (referrer == Referrer.VALUE_CONSTRAINT && body.hasNonNull(ValueConstraintDaoMongoDB.PREVIOUS_VERSION)) {
      String previous = body.path(ValueConstraintDaoMongoDB.PREVIOUS_VERSION).asText();
      var stored = valueConstraints.findWithRevision(previous);
      if (stored == null) {
        throw new ArtifactRevisionConflictException(previous);
      }
      references = new java.util.LinkedHashSet<>(references);
      references.add(new Reference(previous, stored.content().path("pav:version").asText(null)));
    }
    if (references.isEmpty()) {
      return write.run();
    }
    for (Reference reference : references) {
      if (reference.version() == null) {
        throw new IllegalArgumentException("A value-constraint reference names no version: " + reference.id());
      }
    }
    String operation = UUID.randomUUID().toString();
    reserve(operation, referrer, body.path(LinkedData.ID).asText(null), expectedRevision, references);
    boolean settled = true;
    try {
      // Reserve this write first. A tree deletion that has not yet acquired its leases
      // must still see this write in its subsequent inventory or see the stored result.
      var held = deletionReservations.find(and(Filters.in("_id", references.stream().map(Reference::id).toList()),
          Filters.gt("expiresAt", new Date()))).first();
      if (held != null) throw new ArtifactRevisionConflictException(held.getString("_id"));
      for (Reference reference : references) {
        if (valueConstraints.findPublishedRevision(reference.id(), reference.version()) == null) {
          throw new ArtifactRevisionConflictException(reference.id());
        }
      }
      // From here an exception may leave the write's outcome unknown.
      settled = false;
      T stored = write.run();
      settled = true;
      return stored;
    } catch (ArtifactRevisionConflictException | ArtifactServerResourceNotFoundException | MongoWriteException e) {
      // A refusal by the store is definitive. A network or acknowledgement failure keeps the reservation.
      settled = true;
      throw e;
    } finally {
      if (settled) {
        release(operation);
      }
    }
  }

  /**
   * The authoritative count for {@link ValueConstraintDaoMongoDB#delete}. It answers only while that deletion
   * fences the revision, since an unfenced count can be overtaken by a write.
   *
   * @throws IOException when the revision is not fenced or the answer can not be established
   */
  @Override
  public long countReferences(String valueConstraintId) throws IOException {
    long deadline = System.nanoTime() + limits.maxTime().toNanos();
    try {
      if (collectionFor(Referrer.VALUE_CONSTRAINT).find(and(eq(LinkedData.ID, valueConstraintId),
          exists(TemplateReferenceGuard.DELETION_TOKEN, true))).first() == null) {
        throw new IOException("The value constraint revision is not fenced for deletion: " + valueConstraintId);
      }
      // Every participant first checks its own fence and reservations. A writer that has already
      // released its reservation is visible to the subsequent scan. No later request can join it.
      long pending = openReservations(valueConstraintId, deadline);
      return pending + deletionScans.count(valueConstraintId, deadline);
    } catch (MongoException e) {
      throw new IOException("The authoritative reference check is unavailable", e);
    }
  }

  private Map<String, Long> countDeletionReferences(Set<String> targets, long deadline) throws IOException {
    if (targets.size() == 1) {
      String id = targets.iterator().next();
      return Map.of(id, storedUsage(id, deadline, 0).total());
    }
    long[] scanned = {0L};
    Map<String, Long> counts = new LinkedHashMap<>();
    targets.forEach(id -> counts.put(id, 0L));
    for (Referrer kind : DELETION_REFERENCE_SCAN_ORDER) {
      scanStored(kind, new Document(), deadline, scanned, (document, previous, references) -> {
        for (String target : matchingTargets(targets, kind, document.get(LinkedData.ID), previous, references)) {
          counts.merge(target, 1L, Long::sum);
        }
      });
    }
    return counts;
  }

  /**
   * The references to one revision by kind, read as {@link #countReferences} reads them but without requiring
   * the fence. The answer can be stale as soon as it returns and spans artifacts the caller may not see.
   */
  public ValueConstraintUsage usage(String valueConstraintId) throws IOException {
    long deadline = System.nanoTime() + limits.maxTime().toNanos();
    try {
      // Reservations first: a writer removes its reservation only after its document is visible.
      long pending = openReservations(valueConstraintId, deadline);
      return storedUsage(valueConstraintId, deadline, pending);
    } catch (MongoException e) {
      throw new IOException("The authoritative reference check is unavailable", e);
    }
  }

  /**
   * Bounded internal preflight returning stored referrer {@code @id}s for 1..{@value #MAX_DELETION_REFERENCE_TARGETS}
   * distinct canonical value-constraint IRIs. Each collection is traversed at most once per batch using primary reads,
   * the shared {@link ValueConstraintReferences} walker, and the configured {@link Limits}.
   *
   * <p>The answer is unfenced and can be stale as soon as it returns; final deletion still relies on
   * {@link ValueConstraintDaoMongoDB#delete} and {@link #countReferences}. Any open unsettled reservation that may
   * point at a target, any missing or ambiguous target, any unreadable/malformed document or referrer identity,
   * or any exceeded scan, reply or time bound fails closed with {@link IOException}.
   *
   * @param ids 1..1000 distinct canonical value-constraint IRIs
   * @return an unmodifiable map with an entry per input IRI, each mapped to a sorted unmodifiable list of unique
   *     raw {@code @id} strings of stored field, element, template and other value-constraint revisions binding
   *     or succeeding that target
   * @throws IllegalArgumentException when {@code ids} is null, empty, larger than
   *                                  {@value #MAX_DELETION_REFERENCE_TARGETS}, contains duplicates, or contains a
   *                                  non-canonical value-constraint IRI
   * @throws IOException              when any target is missing/ambiguous, any unsettled reservation may point at
   *                                  a target, any matching referrer lacks a valid {@code @id}, or the check exceeds
   *                                  its bounds or cannot establish a definitive answer
   */
  public Map<String, List<String>> deletionReferences(List<String> ids) throws IOException {
    return deletionReferences(ids, DEFAULT_MAX_DELETION_REFERENCE_ENTRIES, DEFAULT_MAX_DELETION_REFERENCE_ID_LENGTH);
  }

  Map<String, List<String>> deletionReferences(List<String> ids, int maxResultEntries, int maxIdLength)
      throws IOException {
    if (ids == null || ids.isEmpty() || ids.size() > MAX_DELETION_REFERENCE_TARGETS) {
      throw new IllegalArgumentException(
          "Expected between 1 and " + MAX_DELETION_REFERENCE_TARGETS + " value-constraint IRIs");
    }
    Set<String> targets = new LinkedHashSet<>(ids.size());
    for (String id : ids) {
      if (!isCanonicalValueConstraintIri(id)) {
        throw new IllegalArgumentException("Invalid canonical value-constraint IRI: " + id);
      }
      if (!targets.add(id)) {
        throw new IllegalArgumentException("Duplicate value-constraint IRI: " + id);
      }
    }

    long deadline = System.nanoTime() + limits.maxTime().toNanos();
    Map<String, Set<String>> referencesByTarget = new LinkedHashMap<>(targets.size());
    for (String target : targets) {
      referencesByTarget.put(target, new TreeSet<>());
    }
    Set<String> foundTargets = new HashSet<>(targets.size());
    int[] totalResultEntries = {0};

    try {
      // Reservations first: a writer removes its reservation only after its document is visible.
      requireNoOpenReservations(targets, deadline);

      long[] scanned = {0L};
      for (Referrer referrer : DELETION_REFERENCE_SCAN_ORDER) {
        scanStored(referrer, new Document(), deadline, scanned, (document, previousVersion, references) -> {
          Object rawId = document.get(LinkedData.ID);
          String sourceId = rawId instanceof String text && !text.isBlank() ? text : null;

          if (referrer == Referrer.VALUE_CONSTRAINT && sourceId != null && targets.contains(sourceId)) {
            if (!foundTargets.add(sourceId)) {
              throw new IOException("Ambiguous target value constraint: " + sourceId);
            }
          }

          Set<String> matchedTargets = matchingTargets(targets, referrer, sourceId, previousVersion, references);
          if (!matchedTargets.isEmpty()) {
            String validSourceId = requireValidReferrerId(rawId, referrer, maxIdLength);
            for (String targetId : matchedTargets) {
              if (Objects.requireNonNull(referencesByTarget.get(targetId)).add(validSourceId)) {
                if (++totalResultEntries[0] > maxResultEntries) {
                  throw new IOException("The deletion reference check exceeded " + maxResultEntries + " entries");
                }
              }
            }
          }
        });

        if (referrer == Referrer.VALUE_CONSTRAINT && foundTargets.size() != targets.size()) {
          for (String target : targets) {
            if (!foundTargets.contains(target)) {
              throw new IOException("Target value constraint not found: " + target);
            }
          }
        }
      }
    } catch (MongoException e) {
      throw new IOException("The authoritative reference check is unavailable", e);
    }

    Map<String, List<String>> result = new LinkedHashMap<>(targets.size());
    for (Map.Entry<String, Set<String>> entry : referencesByTarget.entrySet()) {
      result.put(entry.getKey(), List.copyOf(entry.getValue()));
    }
    return java.util.Collections.unmodifiableMap(result);
  }

  /**
   * Read-only usage listing returning stored referrer {@code @id}s (fields, elements, templates, and other
   * value constraints with reference operands — excluding {@code pav:previousVersion} successor links) that
   * currently reference {@code id}.
   *
   * <p>Every document stored since references were recorded lists them under
   * {@value GenericLDDaoMongoDB#INTERNAL_REFERENCES_FIELD}, so it is found by one indexed lookup per collection that
   * reads identities alone. A document stored before then lacks the list, and only those documents are read in
   * full and walked as {@link #deletionReferences} walks them. The answer is not authoritative: a deletion still
   * walks every stored document under its fence.
   *
   * @throws IllegalArgumentException               when {@code id} is not a canonical value-constraint IRI
   * @throws ArtifactServerResourceNotFoundException when {@code id} does not exist
   * @throws IOException                            when the scan exceeds bounds or the store is unavailable
   */
  public List<String> findReferrers(String id) throws IOException, ArtifactServerResourceNotFoundException {
    if (!isCanonicalValueConstraintIri(id)) {
      throw new IllegalArgumentException("Invalid canonical value-constraint IRI: " + id);
    }
    long deadline = System.nanoTime() + limits.maxTime().toNanos();
    Set<String> referrersFound = new TreeSet<>();
    try {
      if (collectionFor(Referrer.VALUE_CONSTRAINT).find(eq(LinkedData.ID, id))
          .projection(Projections.include(LinkedData.ID))
          .maxTime(remainingMillis(deadline), TimeUnit.MILLISECONDS).first() == null) {
        throw new ArtifactServerResourceNotFoundException();
      }
      long[] scanned = {0L};
      for (Referrer referrer : DELETION_REFERENCE_SCAN_ORDER) {
        // A revision's own operands never name it, since a definition can not refer to itself.
        Bson recorded = referrer == Referrer.VALUE_CONSTRAINT
            ? and(eq(GenericLDDaoMongoDB.INTERNAL_REFERENCES_FIELD, id), ne(LinkedData.ID, id))
            : eq(GenericLDDaoMongoDB.INTERNAL_REFERENCES_FIELD, id);
        try (MongoCursor<Document> cursor = collectionFor(referrer).find(recorded)
            .projection(Projections.include(LinkedData.ID)).batchSize(limits.batchSize())
            .maxTime(remainingMillis(deadline), TimeUnit.MILLISECONDS).iterator()) {
          while (cursor.hasNext()) {
            Document document = cursor.next();
            if (++scanned[0] > limits.maxDocuments()) {
              throw new IOException("The reference lookup would read more than " + limits.maxDocuments()
                  + " documents");
            }
            addReferrer(referrersFound, document.get(LinkedData.ID), referrer);
          }
        }
        Bson unrecorded = exists(GenericLDDaoMongoDB.INTERNAL_REFERENCES_FIELD, false);
        scanStored(referrer, unrecorded, deadline, scanned, (document, previousVersion, references) -> {
          Object rawId = document.get(LinkedData.ID);
          String sourceId = rawId instanceof String text && !text.isBlank() ? text : null;
          if (referrer == Referrer.VALUE_CONSTRAINT && id.equals(sourceId)) {
            return;
          }
          for (Reference reference : references) {
            if (id.equals(reference.id())) {
              addReferrer(referrersFound, rawId, referrer);
              break;
            }
          }
        });
      }
    } catch (MongoException e) {
      throw new IOException("The reference lookup is unavailable", e);
    }
    return List.copyOf(referrersFound);
  }

  private static void addReferrer(Set<String> referrersFound, @Nullable Object rawId, Referrer referrer)
      throws IOException {
    referrersFound.add(requireValidReferrerId(rawId, referrer, DEFAULT_MAX_DELETION_REFERENCE_ID_LENGTH));
    if (referrersFound.size() > DEFAULT_MAX_DELETION_REFERENCE_ENTRIES) {
      throw new IOException("The reference lookup exceeded " + DEFAULT_MAX_DELETION_REFERENCE_ENTRIES + " entries");
    }
  }

  public record BackfillResult(long eligible, long updated, long unreadable) {}

  /**
   * Materialize only missing lists. Use the same BSON walk as the fallback listing, keeping unreadable
   * documents on that path. Never change a public revision, touch an instance or upsert a deleted record.
   * The caller can repeat a partial run after interruption or concurrent edits.
   */
  public BackfillResult backfillReferences(boolean apply) throws IOException {
    long eligible = 0, updated = 0, unreadable = 0;
    if (apply) {
      ensureReferenceIndexes();
    }
    for (Referrer kind : DELETION_REFERENCE_SCAN_ORDER) {
      var collection = collectionFor(kind).withWriteConcern(WriteConcern.MAJORITY);
      var missing = exists(GenericLDDaoMongoDB.INTERNAL_REFERENCES_FIELD, false);
      List<UpdateOneModel<Document>> batch = new ArrayList<>();
      try (var cursor = collection.find(missing).batchSize(limits.batchSize()).iterator()) {
        while (cursor.hasNext()) {
          Document document = cursor.next();
          Object predecessor = document.get(ValueConstraintDaoMongoDB.PREVIOUS_VERSION);
          if (!(document.get(LinkedData.ID) instanceof String id) || id.isBlank()
              || (kind == Referrer.VALUE_CONSTRAINT && predecessor != null && !(predecessor instanceof String))) {
            unreadable++;
            log.warn("Invalid identity or predecessor in {} record {}", kind, document.get("_id"));
            continue;
          }
          Set<Reference> references;
          try {
            references = ValueConstraintReferences.collect(document, limits.bounds());
          } catch (UncertainReferenceException e) {
            unreadable++;
            log.warn("Cannot backfill references in {} {}", kind, id);
            continue;
          }
          eligible++;
          if (apply) {
            batch.add(referenceUpdate(document, references));
            if (batch.size() >= limits.batchSize()) {
              updated += collection.bulkWrite(batch, new BulkWriteOptions().ordered(false)).getModifiedCount();
              batch.clear();
            }
          }
        }
      }
      if (!batch.isEmpty()) {
        updated += collection.bulkWrite(batch, new BulkWriteOptions().ordered(false)).getModifiedCount();
      }
    }
    return new BackfillResult(eligible, updated, unreadable);
  }

  static UpdateOneModel<Document> referenceUpdate(Document document, Set<Reference> references) {
    String revision = GenericLDDaoMongoDB.INTERNAL_REVISION_FIELD;
    String field = GenericLDDaoMongoDB.INTERNAL_REFERENCES_FIELD;
    // Match the Mongo identity as well as the public identifier in case of deletion and recreation.
    Bson observed = and(eq("_id", document.get("_id")), eq(LinkedData.ID, document.get(LinkedData.ID)),
        document.containsKey(revision) ? eq(revision, document.get(revision)) : exists(revision, false),
        exists(field, false));
    return new UpdateOneModel<>(observed, set(field, references.stream().map(Reference::id).distinct().sorted().toList()));
  }

  /** The name of the multikey index on each referring collection's recorded references. */
  public static final String REFERENCES_INDEX = "cedarValueConstraintReferences";

  /**
   * Defines the multikey index on {@value GenericLDDaoMongoDB#INTERNAL_REFERENCES_FIELD} in each referring
   * collection, which {@link #findReferrers} reads. Defining it again is a no-op. The index is not unique and not
   * partial, so a document stored before references were recorded is still found through the missing key. A lookup
   * without the index answers the same, scanning instead.
   *
   * @throws IOException when an index can not be defined
   */
  public void ensureReferenceIndexes() throws IOException {
    try {
      for (Referrer referrer : DELETION_REFERENCE_SCAN_ORDER) {
        collectionFor(referrer).createIndex(Indexes.ascending(GenericLDDaoMongoDB.INTERNAL_REFERENCES_FIELD),
            new IndexOptions().name(REFERENCES_INDEX));
      }
    } catch (MongoException e) {
      throw new IOException("The value-constraint reference index can not be defined", e);
    }
  }

  /**
   * Prevent new references to these revision identifiers during recursive deletion. The caller
   * acquires every batch before repeating its inventory. A competing deletion cannot claim the
   * same Mongo _id. Release is owner-qualified, including after a partially acknowledged insert.
   * Abandoned leases expire even if a resource service dies without sending the release.
   */
  public void reserveDeletion(UUID operation, List<String> ids) throws IOException {
    if (ids == null || ids.isEmpty() || ids.size() > MAX_DELETION_REFERENCE_TARGETS
        || ids.stream().anyMatch(id -> !isCanonicalValueConstraintIri(id))
        || new HashSet<>(ids).size() != ids.size()) {
      throw new IllegalArgumentException("Invalid deletion reservation");
    }
    Date now = new Date();
    Date expiry = new Date(now.getTime() + DELETION_LEASE.toMillis());
    try {
      deletionReservations.deleteMany(and(Filters.in("_id", ids), Filters.lte("expiresAt", now)));
      deletionReservations.insertMany(ids.stream().map(id -> new Document("_id", id)
          .append("operation", operation.toString()).append("expiresAt", expiry)).toList());
    } catch (MongoException e) {
      try { releaseDeletion(operation); } catch (IOException cleanup) { e.addSuppressed(cleanup); }
      throw new IOException("Cannot reserve all value constraints for deletion", e);
    }
  }

  public void releaseDeletion(UUID operation) throws IOException {
    try {
      deletionReservations.deleteMany(eq("operation", operation.toString()));
    } catch (MongoException e) {
      throw new IOException("Unable to release value constraint deletion reservations", e);
    }
  }

  private static final long WRITE_RESERVATION_LEASE_MILLIS = Duration.ofMinutes(30).toMillis();

  private void reserve(String operation, Referrer referrer, @Nullable String referrerId, long expectedRevision,
                       Set<Reference> references) {
    List<String> ids = references.stream().map(Reference::id).distinct().toList();
    Date now = new Date();
    Date expiresAt = new Date(now.getTime() + WRITE_RESERVATION_LEASE_MILLIS);
    try {
      reservations.insertOne(new Document("_id", operation).append("valueConstraintIds", ids)
          .append("referrer", referrer.name()).append("referrerId", referrerId)
          .append("expectedRevision", expectedRevision).append("createdAt", now)
          .append("expiresAt", expiresAt));
    } catch (RuntimeException e) {
      // The write never runs. Remove a reservation that may have landed despite the failure.
      release(operation);
      throw e;
    }
  }

  private void release(String operation) {
    try {
      reservations.updateOne(eq("_id", operation), set("settled", true));
      reservations.deleteOne(eq("_id", operation));
    } catch (RuntimeException e) {
      // The write's outcome is known. A later check reaps a reservation marked as settled.
      log.error("Unable to remove completed value-constraint reservation {}", operation, e);
    }
  }

  private long openReservations(String valueConstraintId, long deadline) throws IOException {
    List<Document> open = new ArrayList<>();
    long remainingMillis = remainingMillis(deadline);
    try (MongoCursor<Document> cursor = reservations.find(eq("valueConstraintIds", valueConstraintId))
        .batchSize(limits.batchSize())
        .maxTime(remainingMillis, TimeUnit.MILLISECONDS)
        .limit(limits.maxReservations() + 1)
        .iterator()) {
      while (cursor.hasNext()) {
        if (System.nanoTime() > deadline) {
          throw new IOException("The reference check exceeded " + limits.maxTime());
        }
        open.add(cursor.next());
      }
    }
    if (open.size() > limits.maxReservations()) {
      throw new IOException("Too many open reservations for " + valueConstraintId);
    }
    long pending = 0;
    for (Document reservation : open) {
      if (System.nanoTime() > deadline) {
        throw new IOException("The reference check exceeded " + limits.maxTime());
      }
      if (cannotCommit(reservation, deadline)) {
        if (reservation.containsKey("_id")) {
          reservations.deleteOne(eq("_id", reservation.get("_id")));
        }
      } else {
        pending++;
      }
    }
    return pending;
  }

  private void requireNoOpenReservations(Set<String> targets, long deadline) throws IOException {
    long remainingMillis = remainingMillis(deadline);
    Bson filter = Filters.or(
        Filters.in("valueConstraintIds", targets),
        Filters.not(Filters.type("valueConstraintIds", BsonType.ARRAY)),
        new Document("valueConstraintIds",
            new Document("$elemMatch", new Document("$not", new Document("$type", "string")))));
    List<Document> open = new ArrayList<>();
    try (MongoCursor<Document> cursor = reservations.find(filter)
        .batchSize(limits.batchSize())
        .maxTime(remainingMillis, TimeUnit.MILLISECONDS)
        .limit(limits.maxReservations() + 1)
        .iterator()) {
      while (cursor.hasNext()) {
        if (System.nanoTime() > deadline) {
          throw new IOException("The reference check exceeded " + limits.maxTime());
        }
        open.add(cursor.next());
      }
    }
    if (open.size() > limits.maxReservations()) {
      throw new IOException("Too many open reservations");
    }
    for (Document reservation : open) {
      if (System.nanoTime() > deadline) {
        throw new IOException("The reference check exceeded " + limits.maxTime());
      }
      if (cannotCommit(reservation, deadline)) {
        if (reservation.containsKey("_id")) {
          reservations.deleteOne(eq("_id", reservation.get("_id")));
        }
      } else {
        throw new IOException("An unsettled write reservation may reference a target value constraint");
      }
    }
  }

  /**
   * Whether a reservation's write is known to be finished. Updates are conditional on a revision, so a
   * different current revision, or a missing document, proves that the write can no longer commit. A create has
   * no such predicate and stays until its writer settles it.
   */
  private boolean cannotCommit(Document reservation, long deadline) throws IOException {
    if (Boolean.TRUE.equals(reservation.get("settled"))) {
      return true;
    }
    if (reservation.get("expiresAt") instanceof Date expiresAt && expiresAt.before(new Date())) {
      return true;
    }
    Object expectedObj = reservation.get("expectedRevision");
    Object referrerIdObj = reservation.get("referrerId");
    Object referrerObj = reservation.get("referrer");
    if (!(expectedObj instanceof Number expected) || expected.longValue() < 0
        || !(referrerIdObj instanceof String referrerId) || referrerId.isEmpty()
        || !(referrerObj instanceof String referrerName)) {
      return false;
    }
    MongoCollection<Document> collection;
    try {
      collection = referrers.get(Referrer.valueOf(referrerName));
    } catch (IllegalArgumentException e) {
      return false;
    }
    if (collection == null) {
      return false;
    }
    Document current = collection.find(eq(LinkedData.ID, referrerId))
        .maxTime(remainingMillis(deadline), TimeUnit.MILLISECONDS)
        .first();
    if (current == null) {
      return true;
    }
    Object revisionObj = current.get(GenericLDDaoMongoDB.INTERNAL_REVISION_FIELD);
    if (revisionObj != null && !(revisionObj instanceof Number)) {
      return false;
    }
    long revision = revisionObj == null ? 0L : ((Number) revisionObj).longValue();
    return revision != expected.longValue();
  }

  @FunctionalInterface
  private interface StoredDocumentConsumer {
    void accept(Document document, @Nullable String previousVersion, Set<Reference> references) throws IOException;
  }

  private void scanStored(Referrer referrer, Bson scope, long deadline, long[] scanned,
                          StoredDocumentConsumer consumer) throws IOException {
    long remainingMillis = remainingMillis(deadline);
    try (MongoCursor<Document> cursor = collectionFor(referrer).find(scope).batchSize(limits.batchSize())
        .maxTime(remainingMillis, TimeUnit.MILLISECONDS).iterator()) {
      while (cursor.hasNext()) {
        Document document = cursor.next();
        if (++scanned[0] > limits.maxDocuments()) {
          throw new IOException("The reference check would read more than " + limits.maxDocuments() + " documents");
        }
        if (System.nanoTime() > deadline) {
          throw new IOException("The reference check exceeded " + limits.maxTime());
        }
        String previousVersion = null;
        if (referrer == Referrer.VALUE_CONSTRAINT) {
          Object previous = document.get(ValueConstraintDaoMongoDB.PREVIOUS_VERSION);
          if (previous != null) {
            if (!(previous instanceof String text)) {
              log.error("Unreadable {} in {} {}", ValueConstraintDaoMongoDB.PREVIOUS_VERSION, referrer,
                  document.get(LinkedData.ID));
              throw new IOException("A stored artifact holds a value-constraint reference that can not be read");
            }
            previousVersion = text;
          }
        }
        Set<Reference> references;
        try {
          references = ValueConstraintReferences.collect(document, limits.bounds());
        } catch (UncertainReferenceException e) {
          // The referrer stays out of the message, which can reach a caller who may not see it.
          log.error("Unreadable value-constraint reference in {} {}", referrer, document.get(LinkedData.ID), e);
          throw new IOException("A stored artifact holds a value-constraint reference that can not be read", e);
        }
        consumer.accept(document, previousVersion, references);
      }
    }
  }

  // A document may contain several uses, including a predecessor and an operand for the same
  // revision. Count it once for each target. A target can still retain another member of the batch.
  private static Set<String> matchingTargets(Set<String> targets, Referrer kind, @Nullable Object sourceId,
                                              @Nullable String previous, Set<Reference> references) {
    Set<String> matches = null;
    if (previous != null && targets.contains(previous) && !previous.equals(sourceId)) {
      matches = new LinkedHashSet<>();
      matches.add(previous);
    }
    for (Reference reference : references) {
      String id = reference.id();
      if (targets.contains(id) && (kind != Referrer.VALUE_CONSTRAINT || !id.equals(sourceId))) {
        if (matches == null) {
          matches = new LinkedHashSet<>();
        }
        matches.add(id);
      }
    }
    return matches == null ? Set.of() : matches;
  }

  private ValueConstraintUsage storedUsage(String id, long deadline, long pending) throws IOException {
    long[] scanned = {0L};
    return new ValueConstraintUsage(countStored(Referrer.FIELD, id, deadline, scanned),
        countStored(Referrer.ELEMENT, id, deadline, scanned),
        countStored(Referrer.TEMPLATE, id, deadline, scanned),
        countStored(Referrer.VALUE_CONSTRAINT, id, deadline, scanned), pending);
  }

  private long countStored(Referrer referrer, String valueConstraintId, long deadline, long[] scanned)
      throws IOException {
    // The revision's own references end with it.
    Bson scope = referrer == Referrer.VALUE_CONSTRAINT ? ne(LinkedData.ID, valueConstraintId) : new Document();
    long[] count = {0L};
    scanStored(referrer, scope, deadline, scanned, (document, previousVersion, references) -> {
      if (valueConstraintId.equals(previousVersion)) {
        count[0]++;
        return;
      }
      for (Reference reference : references) {
        if (reference.id().equals(valueConstraintId)) {
          count[0]++;
          return;
        }
      }
    });
    return count[0];
  }

  private MongoCollection<Document> collectionFor(Referrer referrer) {
    return Objects.requireNonNull(referrers.get(referrer), "Missing collection for referrer " + referrer);
  }

  private long remainingMillis(long deadline) throws IOException {
    long remainingNanos = deadline - System.nanoTime();
    if (remainingNanos <= 0L) {
      throw new IOException("The reference check exceeded " + limits.maxTime());
    }
    return Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos));
  }

  private static boolean isCanonicalValueConstraintIri(@Nullable String id) {
    if (!ValueConstraintDocuments.isValueConstraintIri(id)) {
      return false;
    }
    URI uri = URI.create(id);
    return !uri.getRawPath().contains("//") && uri.normalize().toString().equals(id);
  }

  private static String requireValidReferrerId(@Nullable Object rawId, Referrer referrer, int maxIdLength)
      throws IOException {
    if (!(rawId instanceof String id) || id.isBlank()) {
      log.error("Stored {} referring to a target value constraint has no valid {}", referrer, LinkedData.ID);
      throw new IOException("A stored artifact referring to a target value constraint has no valid identity");
    }
    if (id.length() > maxIdLength || containsControlCharacters(id)) {
      log.error("Stored {} referring to a target value constraint has a malformed or oversized {}",
          referrer, LinkedData.ID);
      throw new IOException("A stored artifact referring to a target value constraint has a malformed identity");
    }
    return id;
  }

  private static boolean containsControlCharacters(String value) {
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c < 0x20 || c == 0x7F) {
        return true;
      }
    }
    return false;
  }
}
