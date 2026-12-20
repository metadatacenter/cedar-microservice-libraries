package org.metadatacenter.server.service.mongodb;

import org.jspecify.annotations.Nullable;
import com.fasterxml.jackson.databind.JsonNode;
import com.mongodb.client.MongoClient;
import org.metadatacenter.exception.ArtifactServerResourceNotFoundException;
import org.metadatacenter.server.dao.ArtifactWithRevision;
import org.metadatacenter.server.dao.mongodb.TemplateFieldDaoMongoDB;
import org.metadatacenter.server.dao.mongodb.ValueConstraintReferenceGuard;
import org.metadatacenter.server.service.FieldNameInEx;
import org.metadatacenter.server.service.TemplateFieldService;

import java.io.IOException;
import java.util.List;

public class TemplateFieldServiceMongoDB extends GenericTemplateServiceMongoDB<String, JsonNode> implements TemplateFieldService<String, JsonNode> {

  private final TemplateFieldDaoMongoDB templateFieldDao;

  /** A service that refuses a field holding a value-constraint reference, since it has no guard to write one. */
  public TemplateFieldServiceMongoDB(MongoClient mongoClient, String db, String templateFieldsCollection) {
    this(mongoClient, db, templateFieldsCollection, null);
  }

  /**
   * @param valueConstraintGuard the guard every create and update passes through, whose field collection is
   *                             {@code templateFieldsCollection}; null refuses a field with a reference
   */
  public TemplateFieldServiceMongoDB(MongoClient mongoClient, String db, String templateFieldsCollection,
                                     @Nullable ValueConstraintReferenceGuard valueConstraintGuard) {
    this.templateFieldDao = new TemplateFieldDaoMongoDB(mongoClient, db, templateFieldsCollection,
        valueConstraintGuard);
  }

  @Override
  public JsonNode createTemplateField(JsonNode templateField) throws IOException {
    return templateFieldDao.create(templateField);
  }

  @Override
  public ArtifactWithRevision<JsonNode> createTemplateFieldWithRevision(JsonNode templateField) throws IOException {
    return templateFieldDao.createWithRevision(templateField);
  }

  @Override
  public List<JsonNode> findAllTemplateFields(@Nullable Integer limit, @Nullable Integer offset, @Nullable List<String> fieldNames, FieldNameInEx
      includeExclude) throws IOException {
    return templateFieldDao.findAll(limit, offset, fieldNames, includeExclude);
  }

  @Override
  public @Nullable JsonNode findTemplateField(String templateFieldId) throws IOException {
    return templateFieldDao.find(templateFieldId);
  }

  @Override
  public @Nullable ArtifactWithRevision<JsonNode> findTemplateFieldWithRevision(String templateFieldId) throws IOException {
    return templateFieldDao.findWithRevision(templateFieldId);
  }

  @Override
  public long getTemplateFieldRevision(String templateFieldId) throws ArtifactServerResourceNotFoundException {
    return templateFieldDao.getRevision(templateFieldId);
  }

  @Override
  public JsonNode updateTemplateField(String templateFieldId, JsonNode content, long expectedRevision) throws
      ArtifactServerResourceNotFoundException, IOException {
    return templateFieldDao.update(templateFieldId, content, expectedRevision);
  }

  @Override
  public void deleteTemplateField(String templateFieldId) throws ArtifactServerResourceNotFoundException, IOException {
    templateFieldDao.delete(templateFieldId);
  }

  @Override
  public void deleteTemplateField(String templateFieldId, long expectedRevision)
      throws ArtifactServerResourceNotFoundException, IOException {
    templateFieldDao.delete(templateFieldId, expectedRevision);
  }

  @Override
  public void deleteAllTemplateFields() {
    templateFieldDao.deleteAll();
  }

  @Override
  public long count() {
    return templateFieldDao.count();
  }

}
