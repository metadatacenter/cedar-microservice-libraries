package org.metadatacenter.server.dao.mongodb;

import com.fasterxml.jackson.databind.JsonNode;
import com.mongodb.client.MongoClient;
import com.mongodb.client.model.Filters;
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
import java.util.List;
import java.util.UUID;

import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Filters.ne;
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
   * @throws IllegalArgumentException when the document is not a storable value constraint
   * @throws IOException              when the collection lacks its unique {@code @id} index
   */
  @Override
  public ArtifactWithRevision<JsonNode> createWithRevision(JsonNode element) throws IOException {
    ValueConstraintDocuments.requireStorable(element, null);
    requireUniqueIdIndex();
    return super.createWithRevision(element);
  }

  /**
   * Replaces a draft revision. A published revision is refused with {@link PublishedArtifactImmutableException}
   * whatever revision the caller names, since publication is final.
   *
   * @throws IllegalArgumentException when the document is not a storable value constraint or names another id
   */
  @Override
  public JsonNode update(String id, JsonNode content, long expectedRevision)
      throws ArtifactServerResourceNotFoundException, IOException {
    ValueConstraintDocuments.requireStorable(content, id);
    try {
      return updateMatching(id, content, expectedRevision,
          ne(ModelNodeNames.BIBO_STATUS, BiboStatus.PUBLISHED.getValue()));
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
        Filters.exists(TemplateReferenceGuard.DELETION_TOKEN, false));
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
    long fenced = entityCollection.updateOne(
        and(eq(LinkedData.ID, id), revisionFilter, Filters.exists(TemplateReferenceGuard.DELETION_TOKEN, false)),
        set(TemplateReferenceGuard.DELETION_TOKEN, token)).getMatchedCount();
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
          unset(TemplateReferenceGuard.DELETION_TOKEN));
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

  private static boolean isPublished(JsonNode document) {
    return BiboStatus.PUBLISHED.getValue().equals(document.path(ModelNodeNames.BIBO_STATUS).asText(null));
  }
}
