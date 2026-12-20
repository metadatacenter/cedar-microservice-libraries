package org.metadatacenter.server.dao.mongodb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import de.flapdoodle.commons.reverse.TransitionWalker;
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
import org.metadatacenter.server.dao.ValueConstraintReferencedException;
import org.metadatacenter.server.dao.ValueConstraintUsage;
import org.metadatacenter.server.dao.mongodb.ValueConstraintReferenceGuard.Collections;
import org.metadatacenter.server.service.mongodb.TemplateElementServiceMongoDB;
import org.metadatacenter.server.service.mongodb.TemplateFieldServiceMongoDB;
import org.metadatacenter.server.service.mongodb.TemplateServiceMongoDB;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Field, element and template saves through the real services, coordinated with value-constraint deletion by
 * the {@link ValueConstraintReferenceGuard}, against a real MongoDB. Each test works in collections of its own.
 */
@Tag("integration")
class ValueConstraintGuardedWritesTest {

  private static final String DATABASE = "cedar";
  private static final String TEXT_ID =
      "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000001";
  private static final String TEXT_VERSION = "1.2.2";

  private static TransitionWalker.ReachedState<RunningMongodProcess> mongod;
  private static MongoClient client;

  private Collections collections;
  private String instances;
  private ValueConstraintDaoMongoDB valueConstraints;
  private ValueConstraintReferenceGuard guard;
  private TemplateFieldServiceMongoDB fields;
  private TemplateElementServiceMongoDB elements;
  private TemplateServiceMongoDB templates;

  @BeforeAll
  static void startMongo() {
    mongod = Mongod.instance().start(Version.Main.V8_0);
    var address = mongod.current().getServerAddress();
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
  void freshCollections() throws IOException {
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    collections = new Collections(indexed("fields-" + suffix), indexed("elements-" + suffix),
        indexed("templates-" + suffix), indexed("value-constraints-" + suffix));
    instances = indexed("instances-" + suffix);
    valueConstraints = new ValueConstraintDaoMongoDB(client, DATABASE, collections.valueConstraints());
    guard = new ValueConstraintReferenceGuard(client, DATABASE, collections);
    fields = new TemplateFieldServiceMongoDB(client, DATABASE, collections.fields(), guard);
    elements = new TemplateElementServiceMongoDB(client, DATABASE, collections.elements(), guard);
    templates = new TemplateServiceMongoDB(client, DATABASE, collections.templates(), instances, guard);
    valueConstraints.create(fixture("text"));
  }

  // ---- Guarded writes ----

  @Test
  void everyKindBindsAPublishedRevisionAndHoldsOffItsDeletion() throws Exception {
    String field = newId("template-fields");
    String element = newId("template-elements");
    String template = newId("templates");
    assertEquals(1L, fields.createTemplateFieldWithRevision(boundField(field, TEXT_ID, TEXT_VERSION)).revision());
    elements.createTemplateElement(boundElement(element, TEXT_ID, TEXT_VERSION));
    templates.createTemplateWithRevision(boundTemplate(template, TEXT_ID, TEXT_VERSION));

    assertEquals(new ValueConstraintUsage(1, 1, 1, 0, 0), guard.usage(TEXT_ID));
    assertEquals(0L, reservations().countDocuments(), "a completed write leaves no reservation");
    assertThrows(ValueConstraintReferencedException.class, () -> valueConstraints.delete(TEXT_ID, 1L, guard));

    // Each update that drops the binding is an ordinary save; the last one frees the revision.
    fields.updateTemplateField(field, ordinaryField(field), 1L);
    elements.updateTemplateElement(element, ordinaryElement(element), 1L);
    assertThrows(ValueConstraintReferencedException.class, () -> valueConstraints.delete(TEXT_ID, 1L, guard));
    templates.updateTemplate(template, ordinaryTemplate(template), 1L);
    valueConstraints.delete(TEXT_ID, 1L, guard);
    assertFalse(valueConstraints.exists(TEXT_ID));

    // A deleted revision can not be bound again.
    assertThrows(ArtifactRevisionConflictException.class,
        () -> fields.updateTemplateField(field, boundField(field, TEXT_ID, TEXT_VERSION), 2L));
    assertEquals(2L, fields.getTemplateFieldRevision(field));
    assertFalse(fields.findTemplateField(field).has("_valueConstraintRef"));
    assertEquals(0L, reservations().countDocuments());
  }

  @Test
  void aFencedTemplateUpdateIsGuardedToo() throws Exception {
    String template = newId("templates");
    templates.createTemplate(ordinaryTemplate(template));

    assertThrows(ArtifactRevisionConflictException.class, () -> templates.updateTemplateIfUnreferenced(template,
        boundTemplate(template, TEXT_ID, "9.9.9"), 1L));
    assertEquals(1L, templates.getTemplateRevision(template));
    assertFalse(raw(collections.templates()).find(new Document("@id", template)).first()
        .containsKey(TemplateReferenceGuard.DELETION_TOKEN), "the template fence is lifted after a refusal");

    templates.updateTemplateIfUnreferenced(template, boundTemplate(template, TEXT_ID, TEXT_VERSION), 1L);
    assertEquals(1L, guard.usage(TEXT_ID).templates());
    assertEquals(0L, reservations().countDocuments());
  }

  // ---- Bad sources ----

  @Test
  void aBadSourceIsRefusedAndNothingIsWritten() throws Exception {
    String draft = "https://repo.metadatacenter.orgx/value-constraints/" + UUID.randomUUID();
    valueConstraints.create(fixture("text").put("@id", draft).put("pav:version", "0.0.1")
        .put("bibo:status", "bibo:draft"));
    String missing = "https://repo.metadatacenter.orgx/value-constraints/" + UUID.randomUUID();
    List<String[]> refused = List.of(new String[]{TEXT_ID, "9.9.9"}, new String[]{draft, "0.0.1"},
        new String[]{missing, TEXT_VERSION});
    for (String[] source : refused) {
      assertThrows(ArtifactRevisionConflictException.class, () -> fields.createTemplateField(
          boundField(newId("template-fields"), source[0], source[1])));
      assertThrows(ArtifactRevisionConflictException.class, () -> elements.createTemplateElementWithRevision(
          boundElement(newId("template-elements"), source[0], source[1])));
      assertThrows(ArtifactRevisionConflictException.class, () -> templates.createTemplate(
          boundTemplate(newId("templates"), source[0], source[1])));
    }
    assertEquals(0L, raw(collections.fields()).countDocuments());
    assertEquals(0L, raw(collections.elements()).countDocuments());
    assertEquals(0L, raw(collections.templates()).countDocuments());

    // An unreadable or unversioned reference is malformed input.
    ObjectNode unversioned = ordinaryField(newId("template-fields"));
    unversioned.putObject("_valueConstraintRef").put("id", TEXT_ID);
    ObjectNode anonymous = ordinaryField(newId("template-fields"));
    anonymous.putObject("_valueConstraintRef").put("version", TEXT_VERSION);
    ObjectNode scalar = ordinaryField(newId("template-fields")).put("_valueConstraintRef", TEXT_ID);
    for (ObjectNode malformed : List.of(unversioned, anonymous, scalar)) {
      assertThrows(IllegalArgumentException.class, () -> fields.createTemplateField(malformed));
    }

    // An update to a bad source leaves the stored version as it was.
    String field = newId("template-fields");
    fields.createTemplateField(ordinaryField(field));
    assertThrows(ArtifactRevisionConflictException.class,
        () -> fields.updateTemplateField(field, boundField(field, TEXT_ID, "9.9.9"), 1L));
    assertEquals(1L, fields.getTemplateFieldRevision(field));
    assertEquals(0L, reservations().countDocuments());
  }

  // ---- Races ----

  /** A save that starts while the deletion is fenced is refused before it writes. */
  @Test
  void aSaveDuringTheDeletionFenceIsRefused() throws Exception {
    String template = newId("templates");
    templates.createTemplate(ordinaryTemplate(template));
    valueConstraints.delete(TEXT_ID, 1L, id -> {
      assertThrows(ArtifactRevisionConflictException.class,
          () -> fields.createTemplateField(boundField(newId("template-fields"), TEXT_ID, TEXT_VERSION)));
      assertThrows(ArtifactRevisionConflictException.class,
          () -> elements.createTemplateElement(boundElement(newId("template-elements"), TEXT_ID, TEXT_VERSION)));
      assertThrows(ArtifactRevisionConflictException.class,
          () -> templates.updateTemplate(template, boundTemplate(template, TEXT_ID, TEXT_VERSION), 1L));
      return guard.countReferences(id);
    });
    assertFalse(valueConstraints.exists(TEXT_ID));
    assertEquals(0L, raw(collections.fields()).countDocuments());
    assertEquals(0L, raw(collections.elements()).countDocuments());
    assertEquals(1L, templates.getTemplateRevision(template));
  }

  /** Concurrent saves of every kind and one deletion never leave a stored reference to a deleted revision. */
  @Test
  void racingSavesNeverOrphanAReference() throws Exception {
    for (int round = 0; round < 12; round++) {
      String vcId = "https://repo.metadatacenter.orgx/value-constraints/" + UUID.randomUUID();
      valueConstraints.create(fixture("text").put("@id", vcId));
      String existing = newId("templates");
      templates.createTemplate(ordinaryTemplate(existing));
      CountDownLatch start = new CountDownLatch(1);
      List<Callable<Object>> saves = List.of(
          () -> fields.createTemplateField(boundField(newId("template-fields"), vcId, TEXT_VERSION)),
          () -> fields.createTemplateField(boundField(newId("template-fields"), vcId, TEXT_VERSION)),
          () -> elements.createTemplateElement(boundElement(newId("template-elements"), vcId, TEXT_VERSION)),
          () -> templates.createTemplate(boundTemplate(newId("templates"), vcId, TEXT_VERSION)),
          () -> templates.updateTemplate(existing, boundTemplate(existing, vcId, TEXT_VERSION), 1L));
      List<CompletableFuture<Void>> writers = new ArrayList<>();
      for (Callable<Object> save : saves) {
        writers.add(CompletableFuture.runAsync(() -> {
          try {
            start.await();
            save.call();
          } catch (ArtifactRevisionConflictException expected) {
            // The deletion's fence won.
          } catch (Exception e) {
            throw new RuntimeException(e);
          }
        }));
      }
      CompletableFuture<Boolean> deletion = CompletableFuture.supplyAsync(() -> {
        try {
          start.await();
          valueConstraints.delete(vcId, 1L, guard);
          return true;
        } catch (ValueConstraintReferencedException refused) {
          return false;
        } catch (Exception e) {
          throw new RuntimeException(e);
        }
      });
      start.countDown();
      CompletableFuture.allOf(writers.toArray(CompletableFuture[]::new)).get(30, TimeUnit.SECONDS);
      boolean deleted = deletion.get(30, TimeUnit.SECONDS);
      ValueConstraintUsage usage = guard.usage(vcId);
      if (deleted) {
        assertEquals(0L, usage.total(), "round " + round + ": a deleted revision has no stored referrer");
        assertNull(valueConstraints.find(vcId));
      } else {
        // A refusal can rest on the reservation of a save that the fence then refused, so no referrer is required.
        assertTrue(valueConstraints.exists(vcId), "round " + round);
      }
      assertEquals(0L, usage.pendingWrites(), "round " + round + ": every save settled");
      assertEquals(0L, reservations().countDocuments(), "round " + round);
    }
  }

  // ---- Clean up ----

  @Test
  void aSaveTheStoreRefusesReleasesItsReservation() throws Exception {
    String field = newId("template-fields");
    fields.createTemplateField(boundField(field, TEXT_ID, TEXT_VERSION));

    // A stale revision, a duplicate identity and a missing document are each definitive.
    assertThrows(ArtifactRevisionConflictException.class,
        () -> fields.updateTemplateField(field, boundField(field, TEXT_ID, TEXT_VERSION), 7L));
    assertThrows(ArtifactRevisionConflictException.class,
        () -> fields.createTemplateField(boundField(field, TEXT_ID, TEXT_VERSION)));
    String absent = newId("templates");
    assertThrows(ArtifactServerResourceNotFoundException.class,
        () -> templates.updateTemplate(absent, boundTemplate(absent, TEXT_ID, TEXT_VERSION), 1L));
    assertThrows(IllegalArgumentException.class,
        () -> elements.updateTemplateElement("", boundElement(newId("template-elements"), TEXT_ID, TEXT_VERSION), 1L));
    assertEquals(0L, reservations().countDocuments());
    assertEquals(new ValueConstraintUsage(1, 0, 0, 0, 0), guard.usage(TEXT_ID));

    fields.updateTemplateField(field, ordinaryField(field), 1L);
    valueConstraints.delete(TEXT_ID, 1L, guard);
    assertFalse(valueConstraints.exists(TEXT_ID));
  }

  @Test
  void anUpdateLeavesTheCallersBodyAsItWas() throws Exception {
    String field = newId("template-fields");
    fields.createTemplateField(ordinaryField(field));
    String elsewhere = newId("template-fields");
    ObjectNode body = boundField(elsewhere, TEXT_ID, TEXT_VERSION);

    fields.updateTemplateField(field, body, 1L);
    assertEquals(elsewhere, body.path("@id").asText(), "the guard identifies the write without editing the body");
    assertEquals(0L, reservations().countDocuments());
  }

  // ---- Unconfigured guard ----

  @Test
  void aServiceWithoutAGuardRefusesReferencesAndSavesOrdinaryBodies() throws Exception {
    var unguardedFields = new TemplateFieldServiceMongoDB(client, DATABASE, collections.fields());
    var unguardedElements = new TemplateElementServiceMongoDB(client, DATABASE, collections.elements());
    var unguardedTemplates = new TemplateServiceMongoDB(client, DATABASE, collections.templates(), instances);
    var plainTemplates = new TemplateServiceMongoDB(client, DATABASE, collections.templates());

    assertThrows(IllegalStateException.class, () -> unguardedFields.createTemplateField(
        boundField(newId("template-fields"), TEXT_ID, TEXT_VERSION)));
    assertThrows(IllegalStateException.class, () -> unguardedElements.createTemplateElementWithRevision(
        boundElement(newId("template-elements"), TEXT_ID, TEXT_VERSION)));
    assertThrows(IllegalStateException.class, () -> unguardedTemplates.createTemplate(
        boundTemplate(newId("templates"), TEXT_ID, TEXT_VERSION)));
    assertThrows(IllegalStateException.class, () -> plainTemplates.createTemplateWithRevision(
        boundTemplate(newId("templates"), TEXT_ID, TEXT_VERSION)));
    ObjectNode scalar = ordinaryField(newId("template-fields")).put("_valueConstraintRef", TEXT_ID);
    assertThrows(IllegalArgumentException.class, () -> unguardedFields.createTemplateField(scalar));
    assertEquals(0L, raw(collections.fields()).countDocuments());
    assertEquals(0L, raw(collections.elements()).countDocuments());
    assertEquals(0L, raw(collections.templates()).countDocuments());

    String template = newId("templates");
    unguardedTemplates.createTemplate(ordinaryTemplate(template));
    assertThrows(IllegalStateException.class,
        () -> unguardedTemplates.updateTemplate(template, boundTemplate(template, TEXT_ID, TEXT_VERSION), 1L));
    assertThrows(IllegalStateException.class, () -> unguardedTemplates.updateTemplateIfUnreferenced(template,
        boundTemplate(template, TEXT_ID, TEXT_VERSION), 1L));
    assertEquals(1L, unguardedTemplates.getTemplateRevision(template), "a refused update writes nothing");
    unguardedTemplates.updateTemplate(template, ordinaryTemplate(template), 1L);
    assertEquals(2L, unguardedTemplates.getTemplateRevision(template));
    assertEquals(0L, guard.usage(TEXT_ID).total());
    assertFalse(reservationsExist(), "an unguarded store takes no reservation");
  }

  // ---- Ordinary inline saves ----

  @Test
  void ordinaryInlineSavesAreUnchanged() throws Exception {
    String guardedCollection = collections.fields();
    String plainCollection = indexed("plain-fields-" + UUID.randomUUID().toString().substring(0, 8));
    var plain = new TemplateFieldServiceMongoDB(client, DATABASE, plainCollection);
    String id = newId("template-fields");

    ArtifactWithRevision<JsonNode> guarded = fields.createTemplateFieldWithRevision(inlineField(id, 6));
    ArtifactWithRevision<JsonNode> unguarded = plain.createTemplateFieldWithRevision(inlineField(id, 6));
    assertEquals(unguarded.revision(), guarded.revision());
    assertEquals(publicBody(unguarded.content()), publicBody(guarded.content()));
    assertEquals(publicBody(plain.updateTemplateField(id, inlineField(id, 8), 1L)),
        publicBody(fields.updateTemplateField(id, inlineField(id, 8), 1L)));
    var first = plain.findTemplateFieldWithRevision(id);
    var second = fields.findTemplateFieldWithRevision(id);
    assertEquals(first.revision(), second.revision());
    assertEquals(publicBody(first.content()), publicBody(second.content()));
    assertEquals(2L, fields.getTemplateFieldRevision(id));
    assertEquals(stored(plainCollection, id), stored(guardedCollection, id));

    String element = newId("template-elements");
    ObjectNode inlineElement = ordinaryElement(element);
    inlineElement.putObject("properties").set("f", inlineField(newId("template-fields"), 4));
    elements.createTemplateElement(inlineElement);
    String template = newId("templates");
    ObjectNode inlineTemplate = ordinaryTemplate(template);
    inlineTemplate.putObject("properties").set("e", inlineElement);
    templates.createTemplate(inlineTemplate);
    templates.updateTemplateIfUnreferenced(template, inlineTemplate, 1L);

    assertEquals(0L, guard.usage(TEXT_ID).total());
    assertFalse(reservationsExist(), "a save without references never touches the reservations");
  }

  // Independent inserts have different Mongo ObjectIds. Compare every CEDAR property,
  // including @id, and the revision. Never mutate either service response.
  private static ObjectNode publicBody(JsonNode source) {
    ObjectNode copy = source.deepCopy();
    copy.remove("_id");
    return copy;
  }

  // ---- Helpers ----

  private static ObjectNode ordinaryField(String id) {
    return JsonMapper.MAPPER.createObjectNode().put("@id", id)
        .put("@type", "https://schema.metadatacenter.org/core/TemplateField")
        .put("schema:name", "Specimen").put("schema:description", "Formerly bound to " + TEXT_ID);
  }

  private static ObjectNode ordinaryElement(String id) {
    return JsonMapper.MAPPER.createObjectNode().put("@id", id)
        .put("@type", "https://schema.metadatacenter.org/core/TemplateElement").put("schema:name", "Sample");
  }

  private static ObjectNode ordinaryTemplate(String id) {
    return JsonMapper.MAPPER.createObjectNode().put("@id", id)
        .put("@type", "https://schema.metadatacenter.org/core/Template").put("schema:name", "Study");
  }

  /** A field with legacy inline rules, including an ontology class whose own type is not a reference. */
  private static ObjectNode inlineField(String id, int minLength) {
    ObjectNode field = ordinaryField(id);
    ObjectNode rules = field.putObject("_valueConstraints").put("requiredValue", true).put("minLength", minLength)
        .put("regex", TEXT_ID);
    rules.putArray("classes").addObject().put("uri", "http://purl.obolibrary.org/obo/UBERON_0002107")
        .put("label", "liver").put("type", "OntologyClass").put("source", "UBERON");
    rules.putArray("ontologies");
    return field;
  }

  private static ObjectNode boundField(String id, String vcId, String version) {
    ObjectNode field = ordinaryField(id);
    field.putObject("_valueConstraintRef").put("id", vcId).put("version", version);
    return field;
  }

  private static ObjectNode boundElement(String id, String vcId, String version) {
    ObjectNode element = ordinaryElement(id);
    element.putObject("properties").set("f", boundField(newId("template-fields"), vcId, version));
    return element;
  }

  private static ObjectNode boundTemplate(String id, String vcId, String version) {
    ObjectNode template = ordinaryTemplate(id);
    template.putObject("properties").set("e", boundElement(newId("template-elements"), vcId, version));
    return template;
  }

  private static Document stored(String collection, String id) {
    Document document = raw(collection).find(new Document("@id", id)).first();
    assertNotNull(document);
    document.remove("_id");
    return document;
  }

  private static MongoCollection<Document> raw(String collection) {
    return client.getDatabase(DATABASE).getCollection(collection);
  }

  private MongoCollection<Document> reservations() {
    return raw(reservationsName());
  }

  private boolean reservationsExist() {
    return client.getDatabase(DATABASE).listCollectionNames().into(new ArrayList<>()).contains(reservationsName());
  }

  private String reservationsName() {
    return collections.valueConstraints() + "_reference_reservations";
  }

  private static String newId(String kind) {
    return "https://repo.metadatacenter.orgx/" + kind + "/" + UUID.randomUUID();
  }

  private static String indexed(String collection) {
    raw(collection).createIndex(Indexes.ascending("@id"), new IndexOptions().unique(true));
    return collection;
  }

  private static ObjectNode fixture(String key) throws IOException {
    try (InputStream input = ValueConstraintGuardedWritesTest.class.getResourceAsStream(
        "/value-constraints/definitions/" + key + ".json")) {
      assertNotNull(input, key);
      return (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(input);
    }
  }
}
