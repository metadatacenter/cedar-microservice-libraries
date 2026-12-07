package org.metadatacenter.server.dao.mongodb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import de.flapdoodle.commons.reverse.TransitionWalker;
import de.flapdoodle.embed.mongo.commands.ServerAddress;
import de.flapdoodle.embed.mongo.distribution.Version;
import de.flapdoodle.embed.mongo.transitions.Mongod;
import de.flapdoodle.embed.mongo.transitions.RunningMongodProcess;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.exception.ArtifactServerResourceNotFoundException;
import org.metadatacenter.server.dao.ArtifactRevisionConflictException;
import org.metadatacenter.server.dao.ArtifactWithRevision;
import org.metadatacenter.server.dao.TemplateReferencedException;
import org.metadatacenter.server.service.FieldNameInEx;
import org.metadatacenter.server.service.mongodb.DiagnosticsServiceMongoDB;
import org.metadatacenter.server.service.mongodb.TemplateElementServiceMongoDB;
import org.metadatacenter.server.service.mongodb.TemplateFieldServiceMongoDB;
import org.metadatacenter.server.service.mongodb.TemplateInstanceServiceMongoDB;
import org.metadatacenter.server.service.mongodb.TemplateServiceMongoDB;
import org.metadatacenter.util.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The artifact store against a real MongoDB: revisions and the ledger that keeps them from repeating,
 * paging and projection, the refusals a missing or malformed identifier gets, and the reference
 * fencing between templates and the instances based on them.
 *
 * <p>Each test works in collections of its own, so no test sees another's documents.
 */
@Tag("integration")
class ArtifactStoreTest {

  private static final String DATABASE = "cedar";

  private static TransitionWalker.ReachedState<RunningMongodProcess> mongod;
  private static MongoClient client;

  private String templates;
  private String instances;
  private String elements;
  private String fields;

  @BeforeAll
  static void startMongo() {
    mongod = Mongod.instance().start(Version.Main.V8_0);
    ServerAddress address = mongod.current().getServerAddress();
    client = MongoClients.create("mongodb://" + address.getHost() + ":" + address.getPort());
  }

  @AfterAll
  static void stopMongo() {
    if (client != null) {
      client.close();
    }
    if (mongod != null) {
      EmbeddedMongodShutdown.close(mongod);
    }
  }

  @BeforeEach
  void freshCollections() {
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    templates = indexed("templates-" + suffix);
    instances = indexed("template-instances-" + suffix);
    elements = indexed("template-elements-" + suffix);
    fields = indexed("template-fields-" + suffix);
  }

  @Test
  void aNewIdentifierIsCreatedAtRevisionOne() throws Exception {
    GenericLDDaoMongoDB dao = dao(templates);
    String id = id("templates");

    ArtifactWithRevision<JsonNode> created = dao.createWithRevision(named(id, "created"));

    assertEquals(1L, created.revision());
    assertEquals("created", created.content().get("schema:name").asText());
    assertFalse(created.content().has(GenericLDDaoMongoDB.INTERNAL_REVISION_FIELD));
    assertEquals(1L, dao.getRevision(id));
    assertEquals(1L, dao.findWithRevision(id).revision());
    assertEquals("created", dao.create(named(id("templates"), "created")).get("schema:name").asText());
  }

  /**
   * A deleted identifier that is created again continues from the revision its last incarnation
   * reached, so a validator held from before the deletion cannot match the new document. That holds
   * for a document stored before the ledger existed, which the ledger learns of only when it is
   * deleted.
   */
  @Test
  void aRecreatedIdentifierContinuesFromTheRevisionAConditionalDeleteRemoved() throws Exception {
    GenericLDDaoMongoDB dao = dao(templates);
    String id = storeAtRevision(templates, 5L);

    dao.delete(id, 5L);

    assertFalse(dao.exists(id));
    assertEquals(6L, dao.createWithRevision(named(id, "recreated")).revision());
  }

  @Test
  void aRecreatedIdentifierContinuesFromTheRevisionAnUnconditionalDeleteRemoved() throws Exception {
    GenericLDDaoMongoDB dao = dao(templates);
    String id = storeAtRevision(templates, 5L);

    dao.delete(id);

    assertFalse(dao.exists(id));
    assertEquals(6L, dao.createWithRevision(named(id, "recreated")).revision());
  }

  /** Deleting everything keeps the ledger and the unique identifier index. */
  @Test
  void deletingEverythingKeepsTheLedgerAndTheIndex() throws Exception {
    GenericLDDaoMongoDB dao = dao(templates);
    String versioned = storeAtRevision(templates, 5L);
    String legacy = storeAtRevision(templates, null);

    dao.deleteAll();

    assertEquals(0L, dao.count());
    assertEquals(6L, dao.createWithRevision(named(versioned, "recreated")).revision());
    assertEquals(1L, dao.createWithRevision(named(legacy, "recreated")).revision());
    assertTrue(hasUniqueIdIndex(templates), "clearing the documents must keep the unique @id index");
  }

  /** The ledger records a revision before the write that gives it, so it never falls behind the store. */
  @Test
  void anUpdateRecordsTheRevisionItWritesInTheLedger() throws Exception {
    GenericLDDaoMongoDB dao = dao(templates);
    String id = storeAtRevision(templates, 5L);

    dao.update(id, named(id, "edited"), 5L);

    assertEquals(6L, dao.getRevision(id));
    assertEquals(6L, ledgerRevision(templates, id));
  }

  @Test
  void aListingPagesInStorageOrder() throws Exception {
    GenericLDDaoMongoDB dao = dao(templates);
    String first = id("templates");
    String second = id("templates");
    String third = id("templates");
    for (String id : List.of(first, second, third)) {
      dao.create(named(id, "name of " + id));
    }

    assertEquals(List.of(first, second, third), ids(dao.findAll()));
    assertEquals(List.of(first, second), ids(dao.findAll(2, null, null, FieldNameInEx.UNDEFINED)));
    assertEquals(List.of(second, third), ids(dao.findAll(null, 1, null, FieldNameInEx.UNDEFINED)));
    assertEquals(List.of(second), ids(dao.findAll(1, 1, List.of(), FieldNameInEx.INCLUDE)));
    assertEquals(3L, dao.count());
  }

  @Test
  void aListingProjectsTheNamedFields() throws Exception {
    GenericLDDaoMongoDB dao = dao(templates);
    String id = id("templates");
    dao.create(named(id, "projected").put("schema:description", "described"));

    JsonNode included = dao.findAll(List.of("schema:name"), FieldNameInEx.INCLUDE).get(0);
    assertEquals(List.of("schema:name"), fieldNames(included));

    JsonNode excluded = dao.findAll(List.of("schema:name"), FieldNameInEx.EXCLUDE).get(0);
    assertFalse(excluded.has("schema:name"));
    assertEquals(id, excluded.get("@id").asText());
    assertEquals("described", excluded.get("schema:description").asText());

    JsonNode unprojected = dao.findAll(List.of("schema:name"), FieldNameInEx.UNDEFINED).get(0);
    assertEquals("projected", unprojected.get("schema:name").asText());
    assertEquals("described", unprojected.get("schema:description").asText());
  }

  @Test
  void aMissingOrEmptyIdentifierIsRefused() {
    GenericLDDaoMongoDB dao = dao(templates);
    JsonNode body = named(id("templates"), "body");

    for (String id : new String[]{null, ""}) {
      assertThrows(IllegalArgumentException.class, () -> dao.find(id));
      assertThrows(IllegalArgumentException.class, () -> dao.getRevision(id));
      assertThrows(IllegalArgumentException.class, () -> dao.update(id, body, 1L));
      assertThrows(IllegalArgumentException.class, () -> dao.delete(id));
      assertThrows(IllegalArgumentException.class, () -> dao.delete(id, 1L));
    }
  }

  @Test
  void anAbsentArtifactIsNotFound() throws Exception {
    GenericLDDaoMongoDB dao = dao(templates);
    String absent = id("templates");

    assertNull(dao.find(absent));
    assertFalse(dao.exists(absent));
    assertThrows(ArtifactServerResourceNotFoundException.class, () -> dao.getRevision(absent));
    assertThrows(ArtifactServerResourceNotFoundException.class, () -> dao.update(absent, named(absent, "x"), 1L));
    assertThrows(ArtifactServerResourceNotFoundException.class, () -> dao.delete(absent));
    assertThrows(ArtifactServerResourceNotFoundException.class, () -> dao.delete(absent, 1L));
  }

  @Test
  void instancesAreFoundByTheTemplateTheyAreBasedOn() throws Exception {
    TemplateInstanceDaoMongoDB dao = new TemplateInstanceDaoMongoDB(client, DATABASE, instances);
    String template = id("templates");
    String first = id("template-instances");
    String second = id("template-instances");
    dao.create(basedOn(first, template));
    dao.create(basedOn(second, template));
    dao.create(basedOn(id("template-instances"), id("templates")));

    assertEquals(2L, dao.countReferencingTemplate(template));
    assertEquals(List.of(first, second), dao.findReferencingTemplateIds(template));
    assertEquals(0L, dao.countReferencingTemplate(id("templates")));
  }

  /**
   * With fencing configured, a template that an instance is based on can be neither deleted nor
   * restructured, and an instance cannot be written against a template that is gone. Once the last
   * instance goes, the template can be changed and deleted again.
   */
  @Test
  void aReferencedTemplateIsFencedUntilItsLastInstanceIsDeleted() throws Exception {
    TemplateServiceMongoDB templateService = new TemplateServiceMongoDB(client, DATABASE, templates, instances);
    TemplateInstanceServiceMongoDB instanceService =
        new TemplateInstanceServiceMongoDB(client, DATABASE, instances, templates);
    String template = id("templates");
    String instance = id("template-instances");
    assertEquals(1L, templateService.createTemplateWithRevision(named(template, "template")).revision());

    ArtifactWithRevision<JsonNode> created =
        instanceService.createTemplateInstanceWithRevision(basedOn(instance, template), 1L);
    assertEquals(1L, created.revision());
    assertEquals(1L, instanceService.countReferencingTemplate(template));
    assertEquals(List.of(instance), instanceService.findReferencingTemplateIds(template));

    assertThrows(TemplateReferencedException.class, () -> templateService.deleteTemplate(template));
    assertThrows(TemplateReferencedException.class, () -> templateService.deleteTemplate(template, 1L));
    assertThrows(TemplateReferencedException.class,
        () -> templateService.updateTemplateIfUnreferenced(template, named(template, "restructured"), 1L));
    assertTrue(templateService.existsTemplate(template));

    ObjectNode edited = basedOn(instance, template).put("schema:name", "edited");
    assertEquals(edited, instanceService.updateTemplateInstance(instance, edited, 1L, 1L));
    assertEquals(2L, instanceService.getTemplateInstanceRevision(instance));
    instanceService.deleteTemplateInstance(instance, 2L);

    ObjectNode restructured = named(template, "restructured");
    assertEquals(restructured, templateService.updateTemplateIfUnreferenced(template, restructured, 1L));
    assertEquals(2L, templateService.getTemplateRevision(template));
    templateService.deleteTemplate(template, 2L);
    assertFalse(templateService.existsTemplate(template));

    assertThrows(ArtifactRevisionConflictException.class,
        () -> instanceService.createTemplateInstanceWithRevision(basedOn(id("template-instances"), template)));
    assertEquals(0L, instanceService.count());
  }

  /** A template stored before revisions existed is at revision zero, and a guarded mutation names it so. */
  @Test
  void aTemplateWithoutARevisionIsMutatedThroughTheFenceAtRevisionZero() throws Exception {
    TemplateServiceMongoDB templateService = new TemplateServiceMongoDB(client, DATABASE, templates, instances);
    String restructured = storeAtRevision(templates, null);
    String deleted = storeAtRevision(templates, null);

    templateService.updateTemplateIfUnreferenced(restructured, named(restructured, "restructured"), 0L);
    templateService.deleteTemplate(deleted, 0L);

    assertEquals(1L, templateService.getTemplateRevision(restructured));
    assertEquals("restructured", templateService.findTemplate(restructured).get("schema:name").asText());
    assertFalse(templateService.existsTemplate(deleted));
  }

  @Test
  void withoutFencingAGuardedTemplateUpdateIsRefused() throws Exception {
    TemplateServiceMongoDB templateService = new TemplateServiceMongoDB(client, DATABASE, templates);
    String template = id("templates");
    templateService.createTemplate(named(template, "template"));

    assertThrows(IllegalStateException.class,
        () -> templateService.updateTemplateIfUnreferenced(template, named(template, "restructured"), 1L));
    assertEquals("template", templateService.findTemplate(template).get("schema:name").asText());
  }

  @Test
  void templatesRoundTripThroughTheirService() throws Exception {
    TemplateServiceMongoDB service = new TemplateServiceMongoDB(client, DATABASE, templates, instances);
    String first = id("templates");
    String second = id("templates");

    assertEquals("one", service.createTemplate(named(first, "one")).get("schema:name").asText());
    assertEquals(1L, service.createTemplateWithRevision(named(second, "two")).revision());
    assertEquals(List.of(first, second), ids(service.findAllTemplates()));
    assertEquals(List.of("schema:name"),
        fieldNames(service.findAllTemplates(List.of("schema:name"), FieldNameInEx.INCLUDE).get(0)));
    assertEquals(List.of(second), ids(service.findAllTemplates(1, 1, null, FieldNameInEx.UNDEFINED)));
    assertEquals("one", service.findTemplate(first).get("schema:name").asText());
    assertEquals(1L, service.findTemplateWithRevision(first).revision());
    assertEquals(named(first, "edited"), service.updateTemplate(first, named(first, "edited"), 1L));
    assertEquals(2L, service.getTemplateRevision(first));
    assertEquals(2L, service.count());

    service.deleteTemplate(first);
    assertFalse(service.existsTemplate(first));
    service.deleteAllTemplates();
    assertEquals(0L, service.count());
  }

  @Test
  void templatesWithoutFencingAreDeletedDirectly() throws Exception {
    TemplateServiceMongoDB service = new TemplateServiceMongoDB(client, DATABASE, templates);
    String first = id("templates");
    String second = id("templates");
    service.createTemplate(named(first, "one"));
    service.createTemplate(named(second, "two"));

    service.deleteTemplate(first);
    service.deleteTemplate(second, 1L);

    assertFalse(service.existsTemplate(first));
    assertFalse(service.existsTemplate(second));
  }

  @Test
  void instancesRoundTripThroughTheirService() throws Exception {
    TemplateInstanceServiceMongoDB service = new TemplateInstanceServiceMongoDB(client, DATABASE, instances);
    String template = id("templates");
    String first = id("template-instances");
    String second = id("template-instances");
    String third = id("template-instances");

    assertEquals(first, service.createTemplateInstance(basedOn(first, template)).get("@id").asText());
    assertEquals(1L, service.createTemplateInstanceWithRevision(basedOn(second, template)).revision());
    assertEquals(1L, service.createTemplateInstanceWithRevision(basedOn(third, template), 1L).revision());
    assertEquals(List.of(first, second, third), ids(service.findAllTemplateInstances()));
    assertEquals(List.of("schema:isBasedOn"), fieldNames(
        service.findAllTemplateInstances(List.of("schema:isBasedOn"), FieldNameInEx.INCLUDE).get(0)));
    assertEquals(List.of(second), ids(service.findAllTemplateInstances(1, 1, null, FieldNameInEx.UNDEFINED)));
    assertEquals(template, service.findTemplateInstance(first).get("schema:isBasedOn").asText());
    assertEquals(1L, service.findTemplateInstanceWithRevision(first).revision());
    ObjectNode edited = basedOn(first, template).put("schema:name", "edited");
    assertEquals(edited, service.updateTemplateInstance(first, edited, 1L));
    assertEquals(2L, service.getTemplateInstanceRevision(first));
    assertEquals(3L, service.count());

    service.deleteTemplateInstance(first);
    service.deleteTemplateInstance(second, 1L);
    assertNull(service.findTemplateInstance(first));
    assertNull(service.findTemplateInstance(second));
    service.deleteAllTemplateInstances();
    assertEquals(0L, service.count());
  }

  @Test
  void elementsRoundTripThroughTheirService() throws Exception {
    TemplateElementServiceMongoDB service = new TemplateElementServiceMongoDB(client, DATABASE, elements);
    String first = id("template-elements");
    String second = id("template-elements");

    assertEquals("one", service.createTemplateElement(named(first, "one")).get("schema:name").asText());
    assertEquals(1L, service.createTemplateElementWithRevision(named(second, "two")).revision());
    assertEquals(List.of(first, second), ids(service.findAllTemplateElements()));
    assertEquals(List.of("schema:name"),
        fieldNames(service.findAllTemplateElements(List.of("schema:name"), FieldNameInEx.INCLUDE).get(0)));
    assertEquals(List.of(second), ids(service.findAllTemplateElements(1, 1, null, FieldNameInEx.UNDEFINED)));
    assertEquals("one", service.findTemplateElement(first).get("schema:name").asText());
    assertEquals(1L, service.findTemplateElementWithRevision(first).revision());
    assertEquals(named(first, "edited"), service.updateTemplateElement(first, named(first, "edited"), 1L));
    assertEquals(2L, service.getTemplateElementRevision(first));
    assertTrue(service.existsTemplateElement(first));
    assertEquals(2L, service.count());

    service.deleteTemplateElement(first);
    service.deleteTemplateElement(second, 1L);
    assertFalse(service.existsTemplateElement(first));
    assertFalse(service.existsTemplateElement(second));
    service.createTemplateElement(named(id("template-elements"), "three"));
    service.deleteAllTemplateElements();
    assertEquals(0L, service.count());
  }

  @Test
  void fieldsRoundTripThroughTheirService() throws Exception {
    TemplateFieldServiceMongoDB service = new TemplateFieldServiceMongoDB(client, DATABASE, fields);
    String first = id("template-fields");
    String second = id("template-fields");

    assertEquals("one", service.createTemplateField(named(first, "one")).get("schema:name").asText());
    assertEquals(1L, service.createTemplateFieldWithRevision(named(second, "two")).revision());
    assertEquals(List.of(second), ids(service.findAllTemplateFields(1, 1, null, FieldNameInEx.UNDEFINED)));
    assertEquals("one", service.findTemplateField(first).get("schema:name").asText());
    assertEquals(1L, service.findTemplateFieldWithRevision(first).revision());
    assertEquals(named(first, "edited"), service.updateTemplateField(first, named(first, "edited"), 1L));
    assertEquals(2L, service.getTemplateFieldRevision(first));
    assertEquals(2L, service.count());

    service.deleteTemplateField(first);
    service.deleteTemplateField(second, 1L);
    assertNull(service.findTemplateField(first));
    assertNull(service.findTemplateField(second));
    service.createTemplateField(named(id("template-fields"), "three"));
    service.deleteAllTemplateFields();
    assertEquals(0L, service.count());
  }

  @Test
  void theHeartbeatReportsAReachableStore() {
    JsonNode heartbeat = new DiagnosticsServiceMongoDB(client, DATABASE).heartbeat();

    assertTrue(heartbeat.get("storageServerConnection").asBoolean());
    assertFalse(heartbeat.has("storageServerException"));
  }

  private static String indexed(String collection) {
    client.getDatabase(DATABASE).getCollection(collection)
        .createIndex(Indexes.ascending("@id"), new IndexOptions().unique(true));
    return collection;
  }

  private static GenericLDDaoMongoDB dao(String collection) {
    return new GenericLDDaoMongoDB(client, DATABASE, collection);
  }

  private static String id(String kind) {
    return "https://repo.metadatacenter.orgx/" + kind + "/" + UUID.randomUUID();
  }

  private static ObjectNode named(String id, String name) {
    return JsonMapper.STRICT_MAPPER.createObjectNode().put("@id", id).put("schema:name", name);
  }

  private static ObjectNode basedOn(String id, String templateId) {
    return JsonMapper.STRICT_MAPPER.createObjectNode().put("@id", id).put("schema:isBasedOn", templateId);
  }

  /**
   * Inserts a document the way another writer or an earlier release left it: at the given revision, or
   * with no revision field when it is null, and with no entry in the ledger.
   */
  private static String storeAtRevision(String collection, Long revision) {
    String id = id(collection);
    Document document = new Document("@id", id).append("schema:name", "stored");
    if (revision != null) {
      document.append(GenericLDDaoMongoDB.INTERNAL_REVISION_FIELD, revision);
    }
    client.getDatabase(DATABASE).getCollection(collection).insertOne(document);
    return id;
  }

  private static long ledgerRevision(String collection, String id) {
    Document entry = client.getDatabase(DATABASE).getCollection(collection + "_revision_history")
        .find(new Document("_id", id)).first();
    return entry.get("revision", Number.class).longValue();
  }

  private static boolean hasUniqueIdIndex(String collection) {
    MongoCollection<Document> stored = client.getDatabase(DATABASE).getCollection(collection);
    for (Document index : stored.listIndexes()) {
      Document key = index.get("key", Document.class);
      if (key.containsKey("@id") && index.getBoolean("unique", false)) {
        return true;
      }
    }
    return false;
  }

  private static List<String> ids(List<JsonNode> documents) {
    return documents.stream().map(document -> document.get("@id").asText()).toList();
  }

  private static List<String> fieldNames(JsonNode document) {
    List<String> names = new ArrayList<>();
    document.fieldNames().forEachRemaining(names::add);
    return names;
  }
}
