package org.metadatacenter.server.service.mongodb;

import com.fasterxml.jackson.databind.JsonNode;
import com.mongodb.client.MongoClient;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.exception.ArtifactServerResourceNotFoundException;
import org.metadatacenter.server.dao.ArtifactWithRevision;
import org.metadatacenter.server.dao.ValueConstraintReferenceCheck;
import org.metadatacenter.server.dao.mongodb.ValueConstraintDaoMongoDB;
import org.metadatacenter.server.service.FieldNameInEx;
import org.metadatacenter.server.service.ValueConstraintService;

import java.io.IOException;
import java.util.List;

public class ValueConstraintServiceMongoDB extends GenericTemplateServiceMongoDB<String, JsonNode>
    implements ValueConstraintService<String, JsonNode> {

  private final ValueConstraintDaoMongoDB valueConstraintDao;

  public ValueConstraintServiceMongoDB(MongoClient mongoClient, String db, String valueConstraintsCollection) {
    this.valueConstraintDao = new ValueConstraintDaoMongoDB(mongoClient, db, valueConstraintsCollection);
  }

  @Override
  public ArtifactWithRevision<JsonNode> createValueConstraintWithRevision(JsonNode valueConstraint) throws IOException {
    return valueConstraintDao.createWithRevision(valueConstraint);
  }

  @Override
  public List<JsonNode> findAllValueConstraints(@Nullable Integer limit, @Nullable Integer offset,
                                                @Nullable List<String> fieldNames, FieldNameInEx includeExclude)
      throws IOException {
    return valueConstraintDao.findAll(limit, offset, fieldNames, includeExclude);
  }

  @Override
  public @Nullable JsonNode findValueConstraint(String valueConstraintId) throws IOException {
    return valueConstraintDao.find(valueConstraintId);
  }

  @Override
  public @Nullable ArtifactWithRevision<JsonNode> findValueConstraintWithRevision(String valueConstraintId)
      throws IOException {
    return valueConstraintDao.findWithRevision(valueConstraintId);
  }

  @Override
  public @Nullable ArtifactWithRevision<JsonNode> findPublishedValueConstraint(String valueConstraintId, String version)
      throws IOException {
    return valueConstraintDao.findPublishedRevision(valueConstraintId, version);
  }

  @Override
  public long getValueConstraintRevision(String valueConstraintId) throws ArtifactServerResourceNotFoundException {
    return valueConstraintDao.getRevision(valueConstraintId);
  }

  @Override
  public boolean existsValueConstraint(String valueConstraintId) throws IOException {
    return valueConstraintDao.exists(valueConstraintId);
  }

  @Override
  public JsonNode updateValueConstraint(String valueConstraintId, JsonNode content, long expectedRevision)
      throws ArtifactServerResourceNotFoundException, IOException {
    return valueConstraintDao.update(valueConstraintId, content, expectedRevision);
  }

  @Override
  public void deleteValueConstraint(String valueConstraintId, long expectedRevision,
                                    ValueConstraintReferenceCheck referenceCheck)
      throws ArtifactServerResourceNotFoundException, IOException {
    valueConstraintDao.delete(valueConstraintId, expectedRevision, referenceCheck);
  }

  @Override
  public boolean hasSuccessor(String previousId) throws IOException {
    return valueConstraintDao.hasSuccessor(previousId);
  }

  @Override
  public long count() {
    return valueConstraintDao.count();
  }
}
