package org.metadatacenter.server.service.mongodb;

import org.jspecify.annotations.Nullable;
import com.fasterxml.jackson.databind.JsonNode;
import com.mongodb.client.MongoClient;
import org.metadatacenter.exception.ArtifactServerResourceNotFoundException;
import org.metadatacenter.server.dao.ArtifactWithRevision;
import org.metadatacenter.server.dao.mongodb.TemplateElementDaoMongoDB;
import org.metadatacenter.server.dao.mongodb.ValueConstraintReferenceGuard;
import org.metadatacenter.server.service.FieldNameInEx;
import org.metadatacenter.server.service.TemplateElementService;

import java.io.IOException;
import java.util.List;

public class TemplateElementServiceMongoDB extends GenericTemplateServiceMongoDB<String, JsonNode> implements TemplateElementService<String, JsonNode> {

  private final TemplateElementDaoMongoDB templateElementDao;

  /** A service that refuses an element holding a value-constraint reference, since it has no guard to write one. */
  public TemplateElementServiceMongoDB(MongoClient mongoClient, String db, String templateElementsCollection) {
    this(mongoClient, db, templateElementsCollection, null);
  }

  /**
   * @param valueConstraintGuard the guard every create and update passes through, whose element collection is
   *                             {@code templateElementsCollection}; null refuses an element with a reference
   */
  public TemplateElementServiceMongoDB(MongoClient mongoClient, String db, String templateElementsCollection,
                                       @Nullable ValueConstraintReferenceGuard valueConstraintGuard) {
    this.templateElementDao = new TemplateElementDaoMongoDB(mongoClient, db, templateElementsCollection,
        valueConstraintGuard);
  }

  @Override
  public JsonNode createTemplateElement(JsonNode templateElement) throws IOException {
    return templateElementDao.create(templateElement);
  }

  @Override
  public ArtifactWithRevision<JsonNode> createTemplateElementWithRevision(JsonNode templateElement) throws IOException {
    return templateElementDao.createWithRevision(templateElement);
  }

  @Override
  public List<JsonNode> findAllTemplateElements() throws IOException {
    return templateElementDao.findAll();
  }

  @Override
  public List<JsonNode> findAllTemplateElements(@Nullable List<String> fieldNames, FieldNameInEx includeExclude) throws
      IOException {
    return templateElementDao.findAll(fieldNames, includeExclude);
  }

  @Override
  public List<JsonNode> findAllTemplateElements(@Nullable Integer limit, @Nullable Integer offset, @Nullable List<String> fieldNames, FieldNameInEx
      includeExclude) throws IOException {
    return templateElementDao.findAll(limit, offset, fieldNames, includeExclude);
  }

  @Override
  public @Nullable JsonNode findTemplateElement(String templateElementId) throws IOException {
    return templateElementDao.find(templateElementId);
  }

  @Override
  public @Nullable ArtifactWithRevision<JsonNode> findTemplateElementWithRevision(String templateElementId) throws IOException {
    return templateElementDao.findWithRevision(templateElementId);
  }

  @Override
  public long getTemplateElementRevision(String templateElementId) throws ArtifactServerResourceNotFoundException {
    return templateElementDao.getRevision(templateElementId);
  }

  @Override
  public JsonNode updateTemplateElement(String templateElementId, JsonNode content, long expectedRevision) throws
      ArtifactServerResourceNotFoundException, IOException {
    return templateElementDao.update(templateElementId, content, expectedRevision);
  }

  @Override
  public void deleteTemplateElement(String templateElementId) throws ArtifactServerResourceNotFoundException,
      IOException {
    templateElementDao.delete(templateElementId);
  }

  @Override
  public void deleteTemplateElement(String templateElementId, long expectedRevision)
      throws ArtifactServerResourceNotFoundException, IOException {
    templateElementDao.delete(templateElementId, expectedRevision);
  }

  @Override
  public boolean existsTemplateElement(String templateElementId) throws IOException {
    return templateElementDao.exists(templateElementId);
  }

  @Override
  public void deleteAllTemplateElements() {
    templateElementDao.deleteAll();
  }

  @Override
  public long count() {
    return templateElementDao.count();
  }

}
