package org.metadatacenter.server.dao.mongodb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.metadatacenter.exception.ArtifactServerResourceNotFoundException;
import org.metadatacenter.server.dao.ArtifactRevisionConflictException;
import org.metadatacenter.server.dao.ArtifactWithRevision;
import org.metadatacenter.server.dao.PublishedArtifactImmutableException;
import org.metadatacenter.server.dao.ValueConstraintReferencedException;
import org.metadatacenter.server.service.FieldNameInEx;
import org.metadatacenter.server.service.mongodb.ValueConstraintServiceMongoDB;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The value-constraint store against a real MongoDB and the frozen round-one definition fixtures: a collection
 * of its own, typed writes, lookup of an exact published revision, the publication lock and fenced deletion.
 *
 * <p>The fixtures under {@code value-constraints/definitions} are byte-identical copies of the contract
 * fixtures, which the first test proves against the contract's recorded digests. Their identities and
 * versions are synthetic. Each test works in collections of its own.
 */
@Tag("integration")
class ValueConstraintStoreTest {

  private static final String DATABASE = "cedar";

  /** The contract's SHA-256 digests of the definition fixtures this test copies. */
  private static final Map<String, String> FIXTURE_DIGESTS = Map.of(
      "text", "b28a11c1f50014429aa6af35834791269d81d08f88337fc2eb2a9dc148ab15f2",
      "numeric", "0dc027c82200795807e751de0b7909b54f042b683d5337102a5ffbe0e9a6425e",
      "branch", "7f038a2428748114477b201ddbcf0e5228c4fd2b58976ebad707173f6a603052");

  private static final String TEXT_ID =
      "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000001";
  private static final String NUMERIC_ID =
      "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000002";
  private static final String BRANCH_ID =
      "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000003";

  private static TransitionWalker.ReachedState<RunningMongodProcess> mongod;
  private static MongoClient client;

  private String valueConstraints;
  private String fields;
  private ValueConstraintDaoMongoDB dao;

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
    valueConstraints = indexed("value-constraints-" + suffix);
    String previous = ValueConstraintDaoMongoDB.PREVIOUS_VERSION;
    client.getDatabase(DATABASE).getCollection(valueConstraints).createIndex(Indexes.ascending(previous),
        new IndexOptions().unique(true).partialFilterExpression(
            new org.bson.Document(previous, new org.bson.Document("$type", "string"))));
    fields = indexed("template-fields-" + suffix);
    dao = new ValueConstraintDaoMongoDB(client, DATABASE, valueConstraints);
  }

  @Test
  void theFixturesAreTheContractCopies() throws Exception {
    for (Map.Entry<String, String> fixture : FIXTURE_DIGESTS.entrySet()) {
      try (InputStream input = resource(fixture.getKey())) {
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.readAllBytes()));
        assertEquals(fixture.getValue(), digest, fixture.getKey());
      }
    }
  }

  /** Every rule key, the coded pin, depth zero and the quoted dates survive storage unchanged. */
  @ParameterizedTest
  @ValueSource(strings = {"text", "numeric", "branch"})
  void eachDefinitionIsStoredAndReadBackExactly(String key) throws Exception {
    JsonNode fixture = fixture(key);
    assertNull(ValueConstraintDocuments.refusal(fixture, null));

    ArtifactWithRevision<JsonNode> created = dao.createWithRevision(fixture(key));

    assertEquals(1L, created.revision());
    assertEquals(fixture, stored(created.content()));
    ArtifactWithRevision<JsonNode> read = dao.findWithRevision(fixture.get("@id").asText());
    assertNotNull(read);
    assertEquals(fixture, stored(read.content()));
    assertEquals(1L, read.revision());
    assertFalse(read.content().has(GenericLDDaoMongoDB.INTERNAL_REVISION_FIELD));
  }

  @Test
  void theBranchPinAndNumericRulesKeepTheirScalarTypes() throws Exception {
    dao.create(fixture("branch"));
    dao.create(fixture("numeric"));

    JsonNode branch = dao.find(BRANCH_ID).get("_valueConstraints").get("values").get(0);
    assertTrue(branch.get("termMaxDepth").isIntegralNumber());
    assertEquals(0, branch.get("termMaxDepth").intValue());
    assertTrue(branch.get("version").get("effectiveDate").isTextual(), "a date-like pin stays a string");
    assertEquals("2026-07-01", branch.get("version").get("declaredVersion").asText());
    assertEquals(64, branch.get("version").get("id").asText().length());

    JsonNode numeric = dao.find(NUMERIC_ID).get("_valueConstraints");
    assertEquals("%", numeric.get("unit").asText());
    assertEquals(1, numeric.get("decimalPlaces").intValue());
    assertEquals("xsd:decimal", numeric.get("datatype").asText());
  }

  /** A value constraint lives only in its own collection, and the field collection never answers for one. */
  @Test
  void valueConstraintsAndFieldsDoNotShareACollection() throws Exception {
    GenericLDDaoMongoDB fieldDao = new TemplateFieldDaoMongoDB(client, DATABASE, fields);
    String fieldId = "https://repo.metadatacenter.org/template-fields/" + UUID.randomUUID();
    fieldDao.create(JsonMapper.STRICT_MAPPER.createObjectNode().put("@id", fieldId)
        .put("@type", "https://schema.metadatacenter.org/core/TemplateField").put("schema:name", "field"));
    dao.create(fixture("text"));

    assertNull(fieldDao.find(TEXT_ID));
    assertNull(dao.find(fieldId));
    assertEquals(1L, fieldDao.count());
    assertEquals(1L, dao.count());
    assertEquals(1L, client.getDatabase(DATABASE).getCollection(valueConstraints + "_revision_history")
        .countDocuments(new Document("_id", TEXT_ID)), "the revision ledger is the collection's own");
  }

  @Test
  void aFieldDocumentIsNeverStoredAsAValueConstraint() throws Exception {
    ObjectNode field = fixture("text");
    field.put("@type", "https://schema.metadatacenter.org/core/TemplateField");
    assertThrows(IllegalArgumentException.class, () -> dao.create(field));

    ObjectNode fieldIdentity = fixture("text");
    fieldIdentity.put("@id", "https://repo.metadatacenter.org/template-fields/30000000-0000-4000-8000-000000000001");
    assertThrows(IllegalArgumentException.class, () -> dao.create(fieldIdentity));

    assertEquals(0L, dao.count(), "a refused write stores nothing");
  }

  /** The storage invariants refuse what would make a revision untyped or its lock undecidable. */
  @Test
  void documentsWithoutTypedIdentityOrLifecycleAreRefused() throws Exception {
    List<java.util.function.Consumer<ObjectNode>> mutations = List.of(
        document -> document.remove("@type"),
        document -> document.remove("@id"),
        document -> document.putNull("@id"),
        document -> document.put("@id", "value-constraints/10000000-0000-4000-8000-000000000001"),
        document -> document.put("@id", "ftp://repo.metadatacenter.org/value-constraints/x"),
        document -> document.put("@id", TEXT_ID + "?version=1.2.2"),
        document -> document.put("@id", "https://repo.metadatacenter.org/value-constraints/"),
        document -> document.remove("pav:version"),
        document -> document.put("pav:version", "latest"),
        document -> document.put("pav:version", "1.2"),
        document -> document.put("pav:version", "1.2.2-SNAPSHOT"),
        document -> document.putObject("pav:version").put("id", "1.2.2"),
        document -> document.remove("bibo:status"),
        document -> document.put("bibo:status", "bibo:snapshot"));
    for (java.util.function.Consumer<ObjectNode> mutation : mutations) {
      ObjectNode document = fixture("text");
      mutation.accept(document);
      assertNotNull(ValueConstraintDocuments.refusal(document, null), document.toString());
      assertThrows(IllegalArgumentException.class, () -> dao.create(document), document.toString());
    }
    assertNotNull(ValueConstraintDocuments.refusal(JsonMapper.STRICT_MAPPER.createArrayNode(), null));
    assertNotNull(ValueConstraintDocuments.refusal(null, null));
    assertEquals(0L, dao.count());
  }

  /**
   * The resolve-stage refusals of the contract: a different version, an unknown identity and a field identity
   * all answer nothing, as does a malformed version. Only the exact published pair answers.
   */
  @Test
  void onlyTheExactPublishedRevisionResolves() throws Exception {
    dao.create(fixture("text"));

    ArtifactWithRevision<JsonNode> exact = dao.findPublishedRevision(TEXT_ID, "1.2.2");
    assertNotNull(exact);
    assertEquals(fixture("text"), stored(exact.content()));

    assertNull(dao.findPublishedRevision(TEXT_ID, "1.2.3"), "wrong-version");
    assertNull(dao.findPublishedRevision(
        "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000099", "1.2.2"),
        "unknown-id");
    assertNull(dao.findPublishedRevision(
        "https://repo.metadatacenter.org/template-fields/30000000-0000-4000-8000-000000000001", "1.2.2"),
        "wrong-id-kind");
    for (String version : new String[]{"latest", "", "1.2", "01.2.2", "{\"id\":\"1.2.2\"}"}) {
      assertNull(dao.findPublishedRevision(TEXT_ID, version), version);
    }
    assertNull(dao.findPublishedRevision(TEXT_ID, null));
    assertNull(dao.findPublishedRevision(null, "1.2.2"));
  }

  /** A draft never resolves, and a successor never stands in for the revision a binding names. */
  @Test
  void neitherADraftNorASiblingRevisionResolves() throws Exception {
    dao.create(fixture("text"));
    String successor = newId();
    dao.create(draft(successor, "1.2.3").put("pav:previousVersion", TEXT_ID));

    assertNull(dao.findPublishedRevision(successor, "1.2.3"), "a draft is not a binding target");
    assertNull(dao.findPublishedRevision(TEXT_ID, "1.2.3"), "no fallback to a sibling revision");
    assertNull(dao.findPublishedRevision(successor, "1.2.2"), "no new identity for the same version");
    assertNotNull(dao.findPublishedRevision(TEXT_ID, "1.2.2"));
  }

  /** A draft can be edited and published; once published, no replacement is accepted. */
  @Test
  void aPublishedRevisionIsLocked() throws Exception {
    String id = newId();
    assertEquals(1L, dao.createWithRevision(draft(id, "0.0.1")).revision());

    ObjectNode edited = draft(id, "0.0.1").put("schema:description", "edited");
    assertEquals(edited, dao.update(id, edited, 1L));
    ObjectNode published = draft(id, "0.0.1").put("bibo:status", "bibo:published");
    dao.update(id, published, 2L);
    assertEquals(3L, dao.getRevision(id));
    assertNotNull(dao.findPublishedRevision(id, "0.0.1"));

    ObjectNode change = draft(id, "0.0.1").put("bibo:status", "bibo:published").put("schema:name", "changed");
    assertThrows(PublishedArtifactImmutableException.class, () -> dao.update(id, change, 3L));
    ObjectNode reopened = draft(id, "0.0.1");
    assertThrows(PublishedArtifactImmutableException.class, () -> dao.update(id, reopened, 3L),
        "publication is final");
    assertThrows(PublishedArtifactImmutableException.class, () -> dao.update(id, change, 1L),
        "a stale writer learns that the revision is published");

    assertEquals(published, stored(dao.find(id)), "a refused write changes nothing");
    assertEquals(3L, dao.getRevision(id));
  }

  @Test
  void aStaleDraftWriteIsAnOrdinaryConflict() throws Exception {
    String id = newId();
    dao.create(draft(id, "0.0.1"));
    dao.update(id, draft(id, "0.0.1").put("schema:name", "first"), 1L);

    ArtifactRevisionConflictException conflict = assertThrows(ArtifactRevisionConflictException.class,
        () -> dao.update(id, draft(id, "0.0.1").put("schema:name", "stale"), 1L));
    assertFalse(conflict instanceof PublishedArtifactImmutableException);
    assertEquals("first", dao.find(id).get("schema:name").asText());
    assertThrows(IllegalArgumentException.class, () -> dao.update(id, draft(newId(), "0.0.1"), 2L),
        "a document can not be stored under another identity");
    assertThrows(ArtifactServerResourceNotFoundException.class,
        () -> dao.update(TEXT_ID, fixture("text"), 1L));
  }

  /** No deletion path bypasses the reference check. */
  @Test
  void deletionWithoutAReferenceCheckIsRefused() throws Exception {
    dao.create(fixture("text"));

    assertThrows(UnsupportedOperationException.class, () -> dao.delete(TEXT_ID));
    assertThrows(UnsupportedOperationException.class, () -> dao.delete(TEXT_ID, 1L));
    assertThrows(UnsupportedOperationException.class, () -> dao.deleteAll());
    assertThrows(IllegalArgumentException.class, () -> dao.delete(TEXT_ID, 1L, null));

    assertTrue(dao.exists(TEXT_ID));
  }

  /** A referenced revision is retained, and the check runs while the revision is withdrawn from resolution. */
  @Test
  void aReferencedRevisionIsRetained() throws Exception {
    dao.create(fixture("text"));
    AtomicBoolean resolvableDuringCheck = new AtomicBoolean(true);

    assertThrows(ValueConstraintReferencedException.class, () -> dao.delete(TEXT_ID, 1L, id -> {
      resolvableDuringCheck.set(dao.findPublishedRevision(TEXT_ID, "1.2.2") != null);
      return 1L;
    }));

    assertFalse(resolvableDuringCheck.get(), "a revision being deleted is not a binding target");
    assertNotNull(dao.findPublishedRevision(TEXT_ID, "1.2.2"), "the fence is removed after a refusal");
    assertFalse(rawDocument(TEXT_ID).containsKey(TemplateReferenceGuard.DELETION_TOKEN));
    assertEquals(1L, dao.getRevision(TEXT_ID));
  }

  @Test
  void anUnavailableReferenceCheckRefusesTheDeletion() throws Exception {
    dao.create(fixture("text"));

    assertThrows(IOException.class, () -> dao.delete(TEXT_ID, 1L, id -> {
      throw new IOException("the authoritative check is unavailable");
    }));

    assertTrue(dao.exists(TEXT_ID));
    assertFalse(rawDocument(TEXT_ID).containsKey(TemplateReferenceGuard.DELETION_TOKEN));
  }

  @Test
  void anUnreferencedRevisionIsDeletedAndItsLedgerKept() throws Exception {
    dao.create(fixture("text"));

    dao.delete(TEXT_ID, 1L, id -> 0L);

    assertFalse(dao.exists(TEXT_ID));
    assertEquals(2L, dao.createWithRevision(fixture("text")).revision(),
        "a recreated identity continues from the revision its deletion removed");
  }

  @Test
  void aStaleOrAbsentDeletionNeverConsultsTheCheck() throws Exception {
    String id = newId();
    dao.create(draft(id, "0.0.1"));
    dao.update(id, draft(id, "0.0.1").put("schema:name", "edited"), 1L);

    assertThrows(ArtifactRevisionConflictException.class, () -> dao.delete(id, 1L, unused -> {
      throw new AssertionError("a stale deletion must not reach the reference check");
    }));
    assertThrows(ArtifactServerResourceNotFoundException.class, () -> dao.delete(newId(), 1L, unused -> {
      throw new AssertionError("an absent revision must not reach the reference check");
    }));
    assertTrue(dao.exists(id));
  }

  /** A replacement that lands while the deletion is fenced makes the deletion refuse. */
  @Test
  void aDraftEditDuringTheCheckWinsOverTheDeletion() throws Exception {
    String id = newId();
    dao.create(draft(id, "0.0.1"));

    assertThrows(ArtifactRevisionConflictException.class, () -> dao.delete(id, 1L, unused -> {
      try {
        dao.update(id, draft(id, "0.0.1").put("schema:name", "edited during the check"), 1L);
      } catch (ArtifactServerResourceNotFoundException e) {
        throw new AssertionError("the fenced draft is still stored", e);
      }
      return 0L;
    }));

    assertEquals("edited during the check", dao.find(id).get("schema:name").asText());
    assertEquals(2L, dao.getRevision(id));
  }

  @Test
  void losingTheIdentityIndexAfterTheFirstWritePreventsFurtherCreates() throws Exception {
    dao.create(fixture("text"));
    var collection = client.getDatabase(DATABASE).getCollection(valueConstraints);
    collection.dropIndexes();
    collection.createIndex(Indexes.ascending("@id", "schema:name"), new IndexOptions().unique(true));
    assertThrows(IOException.class, () -> dao.create(fixture("numeric")));
    collection.createIndex(Indexes.ascending("@id"), new IndexOptions().unique(true)
        .partialFilterExpression(new Document("schema:name", "Partial")));
    assertThrows(IOException.class, () -> dao.create(fixture("numeric")));
    assertEquals(1L, collection.countDocuments());
    collection.dropIndexes();
    collection.createIndex(Indexes.ascending("@id"), new IndexOptions().unique(true));
    dao.create(fixture("numeric"));
    assertEquals(2L, collection.countDocuments());
  }

  /** Without the unique identity index two writers could store one identity, so nothing is created. */
  @Test
  void anUnprovisionedCollectionRefusesToCreate() {
    String unindexed = "value-constraints-unindexed-" + UUID.randomUUID().toString().substring(0, 8);
    ValueConstraintDaoMongoDB unprovisioned = new ValueConstraintDaoMongoDB(client, DATABASE, unindexed);

    IOException refusal = assertThrows(IOException.class, () -> unprovisioned.create(fixture("text")));

    assertTrue(refusal.getMessage().contains(unindexed), refusal.getMessage());
    assertEquals(0L, unprovisioned.count());
  }

  @Test
  void definitionsRoundTripThroughTheirService() throws Exception {
    ValueConstraintServiceMongoDB service = new ValueConstraintServiceMongoDB(client, DATABASE, valueConstraints);
    String draftId = newId();

    assertEquals(1L, service.createValueConstraintWithRevision(fixture("text")).revision());
    assertEquals(1L, service.createValueConstraintWithRevision(fixture("numeric")).revision());
    assertEquals(1L, service.createValueConstraintWithRevision(draft(draftId, "0.0.1")).revision());

    assertEquals(List.of(TEXT_ID, NUMERIC_ID, draftId), ids(service.findAllValueConstraints(null, null, null,
        FieldNameInEx.UNDEFINED)));
    assertEquals(List.of(NUMERIC_ID), ids(service.findAllValueConstraints(1, 1, null, FieldNameInEx.UNDEFINED)));
    JsonNode summary = service.findAllValueConstraints(1, 0, List.of("@id", "schema:name"), FieldNameInEx.INCLUDE)
        .get(0);
    assertEquals("Specimen identifier", summary.get("schema:name").asText());
    assertFalse(summary.has("_valueConstraints"));

    assertEquals(fixture("text"), stored(service.findValueConstraint(TEXT_ID)));
    assertEquals(1L, service.findValueConstraintWithRevision(TEXT_ID).revision());
    assertEquals(1L, service.getValueConstraintRevision(TEXT_ID));
    assertTrue(service.existsValueConstraint(TEXT_ID));
    assertNotNull(service.findPublishedValueConstraint(NUMERIC_ID, "1.3.3"));
    assertNull(service.findPublishedValueConstraint(draftId, "0.0.1"));
    assertEquals(3L, service.count());

    ObjectNode edited = draft(draftId, "0.0.1").put("schema:name", "edited");
    assertEquals(edited, service.updateValueConstraint(draftId, edited, 1L));
    assertThrows(PublishedArtifactImmutableException.class,
        () -> service.updateValueConstraint(TEXT_ID, fixture("text"), 1L));

    assertThrows(ValueConstraintReferencedException.class,
        () -> service.deleteValueConstraint(TEXT_ID, 1L, id -> 2L));
    service.deleteValueConstraint(draftId, 2L, id -> 0L);
    assertFalse(service.existsValueConstraint(draftId));
    assertEquals(2L, service.count());
  }

  private static String indexed(String collection) {
    client.getDatabase(DATABASE).getCollection(collection)
        .createIndex(Indexes.ascending("@id"), new IndexOptions().unique(true));
    return collection;
  }

  private static InputStream resource(String key) {
    InputStream input = ValueConstraintStoreTest.class.getResourceAsStream(
        "/value-constraints/definitions/" + key + ".json");
    assertNotNull(input, key);
    return input;
  }

  private static ObjectNode fixture(String key) throws IOException {
    try (InputStream input = resource(key)) {
      return (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(input);
    }
  }

  /** A draft revision built from the text fixture, at a fresh identity of its own. */
  private static ObjectNode draft(String id, String version) throws IOException {
    ObjectNode draft = fixture("text");
    draft.put("@id", id);
    draft.put("pav:version", version);
    draft.put("bibo:status", "bibo:draft");
    return draft;
  }

  private static String newId() {
    return "https://repo.metadatacenter.orgx/value-constraints/" + UUID.randomUUID();
  }

  /** The public form without Mongo's own key, which the generic store returns and the REST layer removes. */
  private static JsonNode stored(JsonNode document) {
    ObjectNode copy = (ObjectNode) document.deepCopy();
    copy.remove("_id");
    return copy;
  }

  private Document rawDocument(String id) {
    return client.getDatabase(DATABASE).getCollection(valueConstraints).find(new Document("@id", id)).first();
  }

  private static List<String> ids(List<JsonNode> documents) {
    return documents.stream().map(document -> document.get("@id").asText()).toList();
  }
}
