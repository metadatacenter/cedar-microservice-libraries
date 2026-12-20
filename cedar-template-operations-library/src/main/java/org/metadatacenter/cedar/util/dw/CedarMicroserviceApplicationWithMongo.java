package org.metadatacenter.cedar.util.dw;

import com.fasterxml.jackson.databind.JsonNode;
import com.mongodb.client.MongoClient;
import io.dropwizard.core.setup.Environment;
import org.metadatacenter.config.MongoConfig;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.server.dao.mongodb.ValueConstraintReferenceGuard;
import org.metadatacenter.server.service.TemplateElementService;
import org.metadatacenter.server.service.TemplateFieldService;
import org.metadatacenter.server.service.TemplateInstanceService;
import org.metadatacenter.server.service.TemplateService;
import org.metadatacenter.server.service.ValueConstraintService;
import org.metadatacenter.server.service.mongodb.DiagnosticsServiceMongoDB;
import org.metadatacenter.server.service.mongodb.TemplateElementServiceMongoDB;
import org.metadatacenter.server.service.mongodb.TemplateFieldServiceMongoDB;
import org.metadatacenter.server.service.mongodb.TemplateInstanceServiceMongoDB;
import org.metadatacenter.server.service.mongodb.TemplateServiceMongoDB;
import org.metadatacenter.server.service.mongodb.ValueConstraintServiceMongoDB;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public abstract class CedarMicroserviceApplicationWithMongo<T extends CedarMicroserviceConfiguration>
    extends CedarMicroserviceApplication<T> {

  @SuppressWarnings("NullAway.Init") // Set by run() before any server code reads it.
  protected static TemplateFieldService<String, JsonNode> templateFieldService;
  @SuppressWarnings("NullAway.Init") // Set by run() before any server code reads it.
  protected static TemplateElementService<String, JsonNode> templateElementService;
  @SuppressWarnings("NullAway.Init") // Set by run() before any server code reads it.
  protected static TemplateService<String, JsonNode> templateService;
  @SuppressWarnings("NullAway.Init") // Set by run() before any server code reads it.
  protected static TemplateInstanceService<String, JsonNode> templateInstanceService;
  @SuppressWarnings("NullAway.Init") // Set by run() before any server code reads it.
  protected static ValueConstraintService<String, JsonNode> valueConstraintService;
  /**
   * The authoritative reference check that field, element and template writes coordinate with. A server passes
   * it to {@link ValueConstraintService#deleteValueConstraint} so a deletion and a referring write can not both
   * succeed.
   */
  @SuppressWarnings("NullAway.Init") // Set by run() before any server code reads it.
  protected static ValueConstraintReferenceGuard valueConstraintReferenceGuard;
  @SuppressWarnings("NullAway.Init") // Set by run() before any server code reads it.
  protected MongoDocumentStoreHealthCheck mongoHealthCheck;
  @SuppressWarnings("NullAway.Init") // Set by run() before any server code reads it.
  protected ArtifactIdIndexHealthCheck artifactIdIndexHealthCheck;
  @SuppressWarnings("NullAway.Init") // Set by run() before any server code reads it.
  private ArtifactIdIndexProbe artifactIdIndexProbe;

  private static final Logger logger = LoggerFactory.getLogger(CedarMicroserviceApplicationWithMongo.class);
  private static final long INDEX_PROBE_TIMEOUT_SECONDS = 5;

  /** The collection the configuration names for a type; the packaged configuration names all five. */
  private static String collectionName(MongoConfig config, CedarResourceType type) {
    String name = config.getMongoCollectionName(type);
    if (name == null) {
      throw new IllegalStateException("No Mongo collection is configured for the type " + type);
    }
    return name;
  }

  /**
   * Defines the index the value-constraint usage listing reads, off the startup path, since the store may not be
   * reachable yet. Defining it again is a no-op, and a listing answers the same without it, only more slowly.
   */
  private static void defineReferenceIndexes(ValueConstraintReferenceGuard guard) {
    ForkJoinPool.commonPool().execute(() -> {
      try {
        guard.ensureReferenceIndexes();
      } catch (Exception e) {
        logger.warn("The value-constraint reference index could not be defined; usage listings scan instead", e);
      }
    });
  }

  protected void initMongoServices(MongoClient mongoClientForDocuments, MongoConfig artifactServerConfig) {
    // One guard spans the collections the referring writers use, so each write and each value-constraint
    // deletion meet on the same reservations and stored documents.
    valueConstraintReferenceGuard = new ValueConstraintReferenceGuard(
        mongoClientForDocuments,
        artifactServerConfig.getDatabaseName(),
        new ValueConstraintReferenceGuard.Collections(
            collectionName(artifactServerConfig, CedarResourceType.FIELD),
            collectionName(artifactServerConfig, CedarResourceType.ELEMENT),
            collectionName(artifactServerConfig, CedarResourceType.TEMPLATE),
            collectionName(artifactServerConfig, CedarResourceType.VALUE_CONSTRAINT)));
    defineReferenceIndexes(valueConstraintReferenceGuard);

    templateFieldService = new TemplateFieldServiceMongoDB(
        mongoClientForDocuments,
        artifactServerConfig.getDatabaseName(),
        collectionName(artifactServerConfig, CedarResourceType.FIELD),
        valueConstraintReferenceGuard);

    templateElementService = new TemplateElementServiceMongoDB(
        mongoClientForDocuments,
        artifactServerConfig.getDatabaseName(),
        collectionName(artifactServerConfig, CedarResourceType.ELEMENT),
        valueConstraintReferenceGuard);

    templateService = new TemplateServiceMongoDB(
        mongoClientForDocuments,
        artifactServerConfig.getDatabaseName(),
        collectionName(artifactServerConfig, CedarResourceType.TEMPLATE),
        collectionName(artifactServerConfig, CedarResourceType.INSTANCE),
        valueConstraintReferenceGuard);

    templateInstanceService = new TemplateInstanceServiceMongoDB(
        mongoClientForDocuments,
        artifactServerConfig.getDatabaseName(),
        collectionName(artifactServerConfig, CedarResourceType.INSTANCE),
        collectionName(artifactServerConfig, CedarResourceType.TEMPLATE));

    // Standalone value constraints live in a collection of their own, never in the field collection.
    valueConstraintService = new ValueConstraintServiceMongoDB(
        mongoClientForDocuments,
        artifactServerConfig.getDatabaseName(),
        collectionName(artifactServerConfig, CedarResourceType.VALUE_CONSTRAINT));

    mongoHealthCheck = new MongoDocumentStoreHealthCheck(
        new DiagnosticsServiceMongoDB(mongoClientForDocuments, artifactServerConfig.getDatabaseName()));

    artifactIdIndexProbe = new ArtifactIdIndexProbe(
        mongoClientForDocuments,
        artifactServerConfig.getDatabaseName(),
        List.of(
            collectionName(artifactServerConfig, CedarResourceType.FIELD),
            collectionName(artifactServerConfig, CedarResourceType.ELEMENT),
            collectionName(artifactServerConfig, CedarResourceType.TEMPLATE),
            collectionName(artifactServerConfig, CedarResourceType.INSTANCE),
            collectionName(artifactServerConfig, CedarResourceType.VALUE_CONSTRAINT)));
    artifactIdIndexHealthCheck = new ArtifactIdIndexHealthCheck(artifactIdIndexProbe);
  }

  /**
   * Says once, at startup, what the store's @id indexes are, so an unprovisioned store is on the
   * record from the first line of the log rather than only in a health response nobody reads.
   *
   * <p>Bounded and off the startup thread: a store that is slow to answer, or does not answer,
   * leaves the server starting normally. The probe reads index metadata and creates nothing, so
   * there is no partial effect to undo when it times out.
   */
  private void reportArtifactIdIndexes() {
    try {
      ArtifactIdIndexProbe.Status status =
          CompletableFuture.supplyAsync(artifactIdIndexProbe::inspect)
              .get(INDEX_PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
      if (status.complete()) {
        logger.info("Artifact document store: {}", status.describe());
      } else {
        logger.error("Artifact document store: {}", status.describe());
      }
    } catch (TimeoutException e) {
      logger.warn("Artifact document store: @id index state not read within {} seconds",
          INDEX_PROBE_TIMEOUT_SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (RuntimeException | java.util.concurrent.ExecutionException e) {
      logger.warn("Artifact document store: @id index state could not be read", e);
    }
  }

  /**
   * Registers the document-store probe alongside the shared setup, so opening the store and
   * reporting on it are one step. A server that calls {@link #initMongoServices} cannot now publish
   * a health endpoint that stays green while the store it reads is unreachable.
   */
  @Override
  protected void setupEnvironment(Environment environment) {
    super.setupEnvironment(environment);
    if (mongoHealthCheck != null) {
      environment.healthChecks().register("mongo", mongoHealthCheck);
    }
    if (artifactIdIndexHealthCheck != null) {
      environment.healthChecks().register("artifactIdIndex", artifactIdIndexHealthCheck);
      reportArtifactIdIndexes();
    }
  }

}
