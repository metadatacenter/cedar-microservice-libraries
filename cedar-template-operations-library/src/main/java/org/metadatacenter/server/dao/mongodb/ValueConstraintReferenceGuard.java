package org.metadatacenter.server.dao.mongodb;

import com.fasterxml.jackson.databind.JsonNode;
import com.mongodb.MongoException;
import com.mongodb.MongoWriteException;
import com.mongodb.WriteConcern;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ValueConstraintReferenceGuard.class);

  private final Map<Referrer, MongoCollection<Document>> referrers = new EnumMap<>(Referrer.class);
  private final MongoCollection<Document> reservations;
  private final ValueConstraintDaoMongoDB valueConstraints;
  private final Limits limits;

  public ValueConstraintReferenceGuard(MongoClient client, String database, Collections collections) {
    this(client, database, collections, Limits.DEFAULT);
  }

  public ValueConstraintReferenceGuard(MongoClient client, String database, Collections collections, Limits limits) {
    var db = client.getDatabase(database);
    referrers.put(Referrer.FIELD, db.getCollection(collections.fields()));
    referrers.put(Referrer.ELEMENT, db.getCollection(collections.elements()));
    referrers.put(Referrer.TEMPLATE, db.getCollection(collections.templates()));
    referrers.put(Referrer.VALUE_CONSTRAINT, db.getCollection(collections.valueConstraints()));
    reservations = db.getCollection(collections.valueConstraints() + "_reference_reservations")
        .withWriteConcern(WriteConcern.MAJORITY);
    valueConstraints = new ValueConstraintDaoMongoDB(client, database, collections.valueConstraints());
    this.limits = limits;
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
    try {
      if (referrers.get(Referrer.VALUE_CONSTRAINT).find(and(eq(LinkedData.ID, valueConstraintId),
          exists(TemplateReferenceGuard.DELETION_TOKEN, true))).first() == null) {
        throw new IOException("The value constraint revision is not fenced for deletion: " + valueConstraintId);
      }
    } catch (MongoException e) {
      throw new IOException("The authoritative reference check is unavailable", e);
    }
    return usage(valueConstraintId).total();
  }

  /**
   * The references to one revision by kind, read as {@link #countReferences} reads them but without requiring
   * the fence. The answer can be stale as soon as it returns and spans artifacts the caller may not see.
   */
  public ValueConstraintUsage usage(String valueConstraintId) throws IOException {
    long deadline = System.nanoTime() + limits.maxTime().toNanos();
    try {
      // Reservations first: a writer removes its reservation only after its document is visible.
      long pending = openReservations(valueConstraintId);
      Map<Referrer, Long> counts = new EnumMap<>(Referrer.class);
      long[] scanned = {0L};
      for (Referrer referrer : Referrer.values()) {
        counts.put(referrer, countStored(referrer, valueConstraintId, deadline, scanned));
      }
      return new ValueConstraintUsage(counts.get(Referrer.FIELD), counts.get(Referrer.ELEMENT),
          counts.get(Referrer.TEMPLATE), counts.get(Referrer.VALUE_CONSTRAINT), pending);
    } catch (MongoException e) {
      throw new IOException("The authoritative reference check is unavailable", e);
    }
  }

  private void reserve(String operation, Referrer referrer, @Nullable String referrerId, long expectedRevision,
                       Set<Reference> references) {
    List<String> ids = references.stream().map(Reference::id).distinct().toList();
    try {
      reservations.insertOne(new Document("_id", operation).append("valueConstraintIds", ids)
          .append("referrer", referrer.name()).append("referrerId", referrerId)
          .append("expectedRevision", expectedRevision).append("createdAt", new Date()));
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

  private long openReservations(String valueConstraintId) throws IOException {
    List<Document> open = new ArrayList<>();
    try (MongoCursor<Document> cursor = reservations.find(eq("valueConstraintIds", valueConstraintId))
        .limit(limits.maxReservations() + 1).iterator()) {
      cursor.forEachRemaining(open::add);
    }
    if (open.size() > limits.maxReservations()) {
      throw new IOException("Too many open reservations for " + valueConstraintId);
    }
    long pending = 0;
    for (Document reservation : open) {
      if (cannotCommit(reservation)) {
        reservations.deleteOne(eq("_id", reservation.getString("_id")));
      } else {
        pending++;
      }
    }
    return pending;
  }

  /**
   * Whether a reservation's write is known to be finished. Updates are conditional on a revision, so a
   * different current revision, or a missing document, proves that the write can no longer commit. A create has
   * no such predicate and stays until its writer settles it.
   */
  private boolean cannotCommit(Document reservation) {
    if (Boolean.TRUE.equals(reservation.getBoolean("settled"))) {
      return true;
    }
    Number expected = reservation.get("expectedRevision", Number.class);
    String referrerId = reservation.getString("referrerId");
    MongoCollection<Document> collection;
    try {
      collection = referrers.get(Referrer.valueOf(reservation.getString("referrer")));
    } catch (RuntimeException e) {
      return false;
    }
    if (expected == null || expected.longValue() < 0 || referrerId == null || collection == null) {
      return false;
    }
    Document current = collection.find(eq(LinkedData.ID, referrerId)).first();
    if (current == null) {
      return true;
    }
    Number revision = current.get(GenericLDDaoMongoDB.INTERNAL_REVISION_FIELD, Number.class);
    return (revision == null ? 0L : revision.longValue()) != expected.longValue();
  }

  private long countStored(Referrer referrer, String valueConstraintId, long deadline, long[] scanned)
      throws IOException {
    // The revision's own references end with it.
    Bson scope = referrer == Referrer.VALUE_CONSTRAINT ? ne(LinkedData.ID, valueConstraintId) : new Document();
    long count = 0;
    long remainingMillis = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
    try (MongoCursor<Document> cursor = referrers.get(referrer).find(scope).batchSize(limits.batchSize())
        .maxTime(remainingMillis, TimeUnit.MILLISECONDS).iterator()) {
      while (cursor.hasNext()) {
        Document document = cursor.next();
        if (++scanned[0] > limits.maxDocuments()) {
          throw new IOException("The reference check would read more than " + limits.maxDocuments() + " documents");
        }
        if (System.nanoTime() > deadline) {
          throw new IOException("The reference check exceeded " + limits.maxTime());
        }
        if (referrer == Referrer.VALUE_CONSTRAINT
            && valueConstraintId.equals(document.get(ValueConstraintDaoMongoDB.PREVIOUS_VERSION))) {
          count++;
          continue;
        }
        try {
          for (Reference reference : ValueConstraintReferences.collect(document, limits.bounds())) {
            if (reference.id().equals(valueConstraintId)) {
              count++;
              break;
            }
          }
        } catch (UncertainReferenceException e) {
          // The referrer stays out of the message, which can reach a caller who may not see it.
          log.error("Unreadable value-constraint reference in {} {}", referrer, document.get(LinkedData.ID), e);
          throw new IOException("A stored artifact holds a value-constraint reference that can not be read", e);
        }
      }
    }
    return count;
  }
}
