package org.metadatacenter.server.dao.mongodb;

import com.fasterxml.jackson.databind.JsonNode;
import com.mongodb.ErrorCategory;
import com.mongodb.MongoException;
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoClient;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Projections;
import org.bson.BsonType;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.cedar.util.dw.ArtifactIdIndexProbe;
import org.metadatacenter.constant.LinkedData;
import org.metadatacenter.exception.ArtifactServerResourceNotFoundException;
import org.metadatacenter.model.BiboStatus;
import org.metadatacenter.model.ModelNodeNames;
import org.metadatacenter.server.dao.ArtifactRevisionConflictException;
import org.metadatacenter.server.dao.ArtifactWithRevision;
import org.metadatacenter.server.dao.PublishedArtifactImmutableException;
import org.metadatacenter.server.dao.ValueConstraintReferenceCheck;
import org.metadatacenter.server.dao.ValueConstraintReferencedException;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Filters.lt;
import static com.mongodb.client.model.Filters.ne;
import static com.mongodb.client.model.Filters.or;
import static com.mongodb.client.model.Filters.type;
import static com.mongodb.client.model.Updates.combine;
import static com.mongodb.client.model.Updates.set;
import static com.mongodb.client.model.Updates.unset;

/**
 * The store of standalone value constraints, in a collection of its own with its own revision ledger.
 *
 * <p>It adds four guarantees to the generic store. Only a document with the value-constraint type and a
 * value-constraint IRI is written, so no field, template or instance can land here and no value constraint
 * can be resolved through another collection. A published revision is locked: a replacement of it is refused
 * in the same store operation that checks the revision. A lookup by exact identity and version answers only
 * a published revision, never a draft, a sibling or the latest. Deletion is fenced: the revision is withdrawn
 * from exact lookup while an authoritative reference check runs, and only an unreferenced revision is removed.
 *
 * <p>An insert also requires the unique {@code @id} index on the collection. Nothing in an application
 * creates that index, and without it two writers could store the same identity, so a store that has not been
 * provisioned refuses to create rather than create unsafely.
 */
public class ValueConstraintDaoMongoDB extends GenericLDDaoMongoDB {

  /**
   * The key a successor names its predecessor under. The store writes it as the raw Mongo key unchanged, as it
   * does {@code pav:version} and {@code bibo:status}, which this store already queries by those names.
   */
  public static final String PREVIOUS_VERSION = "pav:previousVersion";

  /** Lease beyond the 5-minute reference scan so an unclean crash cannot brick a published revision forever. */
  static final Duration DELETION_FENCE_LEASE = Duration.ofMinutes(10);

  private final MongoClient mongoClient;
  private final String dbName;
  private final String collectionName;

  public ValueConstraintDaoMongoDB(MongoClient mongoClient, String dbName, String collectionName) {
    super(mongoClient, dbName, collectionName);
    this.mongoClient = mongoClient;
    this.dbName = dbName;
    this.collectionName = collectionName;
  }

  /**
   * Creates a revision. A successor, which names its predecessor in {@value #PREVIOUS_VERSION}, also requires
   * the unique partial index on that key, so at most one stored revision can succeed a given predecessor. Of two
   * concurrent successors of one predecessor, the index lets one insert and refuses the other, which surfaces
   * as an {@link ArtifactRevisionConflictException}. An initial draft, without a predecessor, needs no such
   * index.
   *
   * @throws IllegalArgumentException          when the document is not a storable value constraint, or names a
   *                                           predecessor that is not another value-constraint IRI
   * @throws IOException                       when the collection lacks its unique {@code @id} index, or a
   *                                           successor's collection lacks the unique predecessor index
   * @throws ArtifactRevisionConflictException when the identity is taken, or the predecessor already has a
   *                                           successor
   */
  @Override
  protected boolean recordsValueConstraintReferences() {
    return true;
  }

  @Override
  public ArtifactWithRevision<JsonNode> createWithRevision(JsonNode element) throws IOException {
    ValueConstraintDocuments.requireStorable(element, null);
    requireUniqueIdIndex();
    if (predecessor(element) != null) {
      requireSuccessorIndex();
    }
    return super.createWithRevision(element);
  }

  /**
   * Whether any stored revision names this predecessor in {@value #PREVIOUS_VERSION}. The lookup reads the
   * unique predecessor index alone and never scans the collection.
   *
   * @throws IllegalArgumentException when the identifier is empty
   * @throws IOException              when the collection lacks the unique predecessor index or can not be read
   */
  public boolean hasSuccessor(String previousId) throws IOException {
    if (previousId == null || previousId.isEmpty()) {
      throw new IllegalArgumentException();
    }
    String index = requireSuccessorIndex();
    try {
      // The type condition repeats the index's partial filter, so the hinted index is eligible for the query.
      return entityCollection.find(and(eq(PREVIOUS_VERSION, previousId), type(PREVIOUS_VERSION, BsonType.STRING)))
          .hintString(index).projection(Projections.include("_id")).limit(1).first() != null;
    } catch (MongoException e) {
      throw new IOException("The successor lookup is unavailable", e);
    }
  }

  /**
   * Replaces a draft revision. A published revision is refused with {@link PublishedArtifactImmutableException}
   * whatever revision the caller names, since publication is final.
   *
   * @throws IllegalArgumentException          when the document is not a storable value constraint or names
   *                                           another id
   * @throws ArtifactRevisionConflictException when the revision moved on, or the replacement names a predecessor
   *                                           that another revision already succeeds
   */
  @Override
  public JsonNode update(String id, JsonNode content, long expectedRevision)
      throws ArtifactServerResourceNotFoundException, IOException {
    ValueConstraintDocuments.requireStorable(content, id);
    try {
      return updateMatching(id, content, expectedRevision,
          ne(ModelNodeNames.BIBO_STATUS, BiboStatus.PUBLISHED.getValue()));
    } catch (MongoWriteException e) {
      if (e.getError().getCategory() == ErrorCategory.DUPLICATE_KEY) {
        throw new ArtifactRevisionConflictException(id);
      }
      throw e;
    } catch (ArtifactRevisionConflictException e) {
      ArtifactWithRevision<JsonNode> stored = findWithRevision(id);
      if (stored != null && isPublished(stored.content())) {
        throw new PublishedArtifactImmutableException(id);
      }
      throw e;
    }
  }

  /**
   * The published revision with exactly this identity and version, or null. A draft, a different version, a
   * revision being deleted, a malformed version and an identifier of another artifact kind all answer null,
   * so a caller can give the same outward answer for each and never substitutes another revision.
   */
  public @Nullable ArtifactWithRevision<JsonNode> findPublishedRevision(@Nullable String id, @Nullable String version)
      throws IOException {
    if (!ValueConstraintDocuments.isValueConstraintIri(id) || !ValueConstraintDocuments.isScalarVersion(version)) {
      return null;
    }
    Bson exactPublishedRevision = and(
        eq(LinkedData.ID, id),
        eq(LinkedData.TYPE, ValueConstraintDocuments.TYPE_IRI),
        eq(ModelNodeNames.PAV_VERSION, version),
        eq(ModelNodeNames.BIBO_STATUS, BiboStatus.PUBLISHED.getValue()),
        or(Filters.exists(TemplateReferenceGuard.DELETION_TOKEN, false),
            lt(TemplateReferenceGuard.DELETION_TOKEN_EXPIRES_AT, new Date())));
    return findFirstWithRevision(exactPublishedRevision);
  }

  /**
   * Deletes exactly the observed revision once the reference check answers zero. The document is fenced first,
   * conditionally on the revision, so it stops resolving as a published source while the check runs. A
   * concurrent replacement removes the fence and advances the revision, which makes the final delete refuse.
   * The fence is removed again whatever the outcome.
   *
   * @throws ValueConstraintReferencedException when saved artifacts refer to the revision
   * @throws IOException                        when the reference check can not answer; nothing is deleted
   */
  public void delete(String id, long expectedRevision, ValueConstraintReferenceCheck referenceCheck)
      throws ArtifactServerResourceNotFoundException, IOException {
    if (id == null || id.isEmpty()) {
      throw new IllegalArgumentException();
    }
    if (referenceCheck == null) {
      throw new IllegalArgumentException("A value constraint is deleted only after an authoritative reference check");
    }
    String token = UUID.randomUUID().toString();
    Bson revisionFilter = expectedRevision == 0L
        ? Filters.exists(INTERNAL_REVISION_FIELD, false)
        : eq(INTERNAL_REVISION_FIELD, expectedRevision);
    // A retry can take over an interrupted scan. The old attempt can neither delete the
    // document nor clear the new fence because both operations require its original token.
    Date fenceExpiry = new Date(System.currentTimeMillis() + DELETION_FENCE_LEASE.toMillis());
    long fenced = entityCollection.updateOne(
        and(eq(LinkedData.ID, id), revisionFilter),
        combine(set(TemplateReferenceGuard.DELETION_TOKEN, token),
            set(TemplateReferenceGuard.DELETION_TOKEN_EXPIRES_AT, fenceExpiry))).getMatchedCount();
    if (fenced != 1) {
      if (!exists(id)) {
        throw new ArtifactServerResourceNotFoundException();
      }
      throw new ArtifactRevisionConflictException(id, expectedRevision);
    }
    try {
      if (referenceCheck.countReferences(id) != 0) {
        throw new ValueConstraintReferencedException(id);
      }
      deleteMatching(id, expectedRevision, eq(TemplateReferenceGuard.DELETION_TOKEN, token));
    } finally {
      entityCollection.updateOne(and(eq(LinkedData.ID, id), eq(TemplateReferenceGuard.DELETION_TOKEN, token)),
          combine(unset(TemplateReferenceGuard.DELETION_TOKEN), unset(TemplateReferenceGuard.DELETION_TOKEN_EXPIRES_AT)));
    }
  }

  /** Refused: a value constraint is deleted only through {@link #delete(String, long, ValueConstraintReferenceCheck)}. */
  @Override
  public void delete(String id) {
    throw new UnsupportedOperationException("A value constraint is deleted only after an authoritative reference check");
  }

  /** Refused: a value constraint is deleted only through {@link #delete(String, long, ValueConstraintReferenceCheck)}. */
  @Override
  public void delete(String id, long expectedRevision) {
    throw new UnsupportedOperationException("A value constraint is deleted only after an authoritative reference check");
  }

  /** Refused: every referenced revision is retained, so no bulk deletion bypasses the reference check. */
  @Override
  public void deleteAll() {
    throw new UnsupportedOperationException("Value constraints are retained; bulk deletion is not supported");
  }

  private void requireUniqueIdIndex() throws IOException {
    ArtifactIdIndexProbe.Status status = new ArtifactIdIndexProbe(mongoClient, dbName, List.of(collectionName)).inspect();
    if (!status.complete()) {
      throw new IOException("The value constraint store refuses to create: " + status.describe());
    }
  }

  /**
   * The predecessor the document names, or null for an initial revision. A predecessor is stored as a string,
   * which the partial index covers. Any other non-null value would escape the index, so it is refused.
   */
  private static @Nullable String predecessor(JsonNode document) {
    JsonNode previous = document.get(PREVIOUS_VERSION);
    if (previous == null || previous.isNull()) {
      return null;
    }
    String id = previous.isTextual() ? previous.asText() : null;
    if (id == null || !ValueConstraintDocuments.isValueConstraintIri(id)) {
      throw new IllegalArgumentException("A value constraint's " + PREVIOUS_VERSION
          + " must be the IRI of another value constraint");
    }
    if (id.equals(document.path(LinkedData.ID).asText(null))) {
      throw new IllegalArgumentException("A value constraint can not succeed itself");
    }
    return id;
  }

  /**
   * The name of the unique partial index on {@value #PREVIOUS_VERSION}. Only an index with exactly that single
   * key, unique, visible, with the simple collation and with the partial filter
   * {@code {"pav:previousVersion": {"$type": "string"}}} qualifies.
   *
   * @throws IOException when no index qualifies or the index list can not be read
   */
  private String requireSuccessorIndex() throws IOException {
    List<Document> indexes;
    try {
      // into() reads the cursor and closes it.
      indexes = entityCollection.listIndexes().into(new ArrayList<>());
    } catch (MongoException e) {
      throw new IOException("The value constraint store can not read its indexes", e);
    }
    for (Document index : indexes) {
      if (isSuccessorIndex(index)) {
        return index.getString("name");
      }
    }
    throw new IOException("The value constraint store refuses a successor: no unique partial index on "
        + PREVIOUS_VERSION + " with the filter {\"" + PREVIOUS_VERSION + "\": {\"$type\": \"string\"}} on "
        + collectionName);
  }

  private static boolean isSuccessorIndex(Document index) {
    Document key = index.get("key", Document.class);
    if (key == null || key.size() != 1 || !(key.get(PREVIOUS_VERSION) instanceof Number direction)
        || Math.abs(direction.doubleValue()) != 1) {
      return false;
    }
    if (!index.getBoolean("unique", false) || index.getBoolean("hidden", false) || index.getString("name") == null) {
      return false;
    }
    Document collation = index.get("collation", Document.class);
    if (collation != null && !"simple".equals(collation.getString("locale"))) {
      return false;
    }
    Document filter = index.get("partialFilterExpression", Document.class);
    if (filter == null || filter.size() != 1 || !(filter.get(PREVIOUS_VERSION) instanceof Document condition)
        || condition.size() != 1) {
      return false;
    }
    Object type = condition.get("$type");
    // The numeric alias of the string type is 2.
    return "string".equals(type) || (type instanceof Number alias && alias.doubleValue() == BsonType.STRING.getValue());
  }

  private static boolean isPublished(JsonNode document) {
    return BiboStatus.PUBLISHED.getValue().equals(document.path(ModelNodeNames.BIBO_STATUS).asText(null));
  }
}
