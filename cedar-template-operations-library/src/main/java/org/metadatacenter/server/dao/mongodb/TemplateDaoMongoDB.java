package org.metadatacenter.server.dao.mongodb;

import com.fasterxml.jackson.databind.JsonNode;
import com.mongodb.client.MongoClient;
import org.bson.conversions.Bson;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.exception.ArtifactServerResourceNotFoundException;
import org.metadatacenter.server.dao.ArtifactWithRevision;
import org.metadatacenter.server.dao.mongodb.ValueConstraintReferenceGuard.Referrer;

import java.io.IOException;

/**
 * The store of templates. Every create and update, including an update fenced by {@link TemplateReferenceGuard},
 * passes through the value-constraint reference guard, so a template binds only a published revision that is
 * not being deleted. A store built without a guard refuses a template that holds a value-constraint reference.
 */
public class TemplateDaoMongoDB extends GenericLDDaoMongoDB {

  private final @Nullable ValueConstraintReferenceGuard valueConstraintGuard;

  public TemplateDaoMongoDB(MongoClient mongoClient, String dbName, String collectionName) {
    this(mongoClient, dbName, collectionName, null);
  }

  /**
   * @param valueConstraintGuard a guard whose template collection is {@code collectionName} in {@code dbName}
   */
  public TemplateDaoMongoDB(MongoClient mongoClient, String dbName, String collectionName,
                            @Nullable ValueConstraintReferenceGuard valueConstraintGuard) {
    super(mongoClient, dbName, collectionName);
    this.valueConstraintGuard = valueConstraintGuard;
  }

  @Override
  protected boolean recordsValueConstraintReferences() {
    return true;
  }

  @Override
  public ArtifactWithRevision<JsonNode> createWithRevision(JsonNode element) throws IOException {
    return ValueConstraintGuardedWrites.create(valueConstraintGuard, Referrer.TEMPLATE, element,
        () -> super.createWithRevision(element));
  }

  @Override
  JsonNode updateMatching(String id, JsonNode content, long expectedRevision, Bson condition)
      throws ArtifactServerResourceNotFoundException, IOException {
    return ValueConstraintGuardedWrites.update(valueConstraintGuard, Referrer.TEMPLATE, id, content,
        expectedRevision, () -> super.updateMatching(id, content, expectedRevision, condition));
  }
}
