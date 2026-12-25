package org.metadatacenter.server.neo4j.proxy;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarUntypedSchemaArtifactId;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.server.neo4j.ArtifactCreateCleanupOutbox;
import org.metadatacenter.server.neo4j.ScratchNeo4j;
import org.metadatacenter.server.neo4j.VersionChainTransaction;
import org.neo4j.driver.*;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * Registers a successor draft of a published template against embedded Neo4j, with the draft's
 * create-cleanup job in each state the registration can find it in.
 */
@Tag("integration")
class DraftCreateCleanupRegistrationTest {
  static Driver database;
  static final CedarFolderId FOLDER = CedarFolderId.build("folder");
  static final CedarUserId OWNER = CedarUserId.build("owner");

  @BeforeAll static void start() {
    ScratchNeo4j.blank();
    database = GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none());
  }

  @AfterAll static void stop() { database.close(); }

  /** A published template at version 1.0.0, the head of its chain, in a folder its owner owns. */
  @BeforeEach void seed() {
    try (var session = database.session()) {
      session.run("MATCH (n) DETACH DELETE n").consume();
      session.run("CREATE (u:User:Resource {_id:'owner'}), (p:Folder:FileSystemResource:Resource {_id:'folder'}), "
          + "(s:Artifact:Template:FileSystemResource:Resource {_id:'published', pav_version:'1.0.0', "
          + "bibo_status:'bibo:published'}), (u)-[:OWNS]->(p), (u)-[:OWNS]->(s), (p)-[:CONTAINS]->(s)").consume();
    }
  }

  static class Repository extends Neo4JProxyArtifact {
    Repository() { super(mock(Neo4JProxies.class), mock(CedarConfig.class)); }
    @Override protected void initializeVersioning() { VersionChainTransaction.initialize(database); }
    @Override protected <T> T executeInWriteTransaction(Function<Transaction, T> work, String description) {
      try (var session = database.session()) { return session.writeTransaction(work::apply); }
    }
  }

  static FolderServerTemplate draft() {
    var draft = new FolderServerTemplate();
    draft.setId("draft"); draft.setName("Draft template"); draft.setCreatedByTotal(OWNER);
    draft.setVersion("2.0.0");
    draft.setPublicationStatus("bibo:draft");
    draft.setPreviousVersion(CedarUntypedSchemaArtifactId.build("published"));
    return draft;
  }

  static long drafts() {
    try (var session = database.session()) {
      return session.run("MATCH (n:Artifact {_id:'draft'}) RETURN count(n) AS n").single().get("n").asLong();
    }
  }

  static long jobs(String job) {
    try (var session = database.session()) {
      return session.run("MATCH (j:CedarArtifactCreateCleanup {jobId:$job}) RETURN count(j) AS n",
          Map.of("job", job)).single().get("n").asLong();
    }
  }

  static ArtifactCreateCleanupOutbox outbox() {
    return new ArtifactCreateCleanupOutbox(GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none()), 0);
  }

  @Test
  void aDraftWhoseCleanupHasNotBegunRegistersAndRetiresItsJob() {
    try (var outbox = outbox()) {
      String job = outbox.prepare(CedarResourceType.TEMPLATE, "create-draft");
      outbox.created(job, "draft", "\"3\"");

      FolderServerArtifact created = new Repository().createDraftAsChildOfId(draft(), FOLDER, false, job);

      assertNotNull(created);
      assertEquals(1, drafts());
      assertEquals(0, jobs(job));
      outbox.attempt(job, pending -> fail("A registered draft must never be compensated"));
      try (var session = database.session()) {
        assertEquals(1, session.run("MATCH (:Artifact {_id:'draft'})-[:PREVIOUSVERSION]->(:Artifact {_id:'published'}) "
            + "RETURN count(*) AS n").single().get("n").asInt());
      }
    }
  }

  /** What the draft includes is read from its document, which has to survive a failure after the commit. */
  @Test
  void aDraftCommitsItsDocumentWithItsProjection() {
    try (var outbox = outbox()) {
      String job = outbox.prepare(CedarResourceType.TEMPLATE, "create-draft");
      outbox.created(job, "draft", "\"3\"");

      assertNotNull(new Repository().createDraftAsChildOfId(draft(), FOLDER, false, job, null, "{\"a\":1}"));

      try (var session = database.session()) {
        assertEquals(Map.of("draft", "{\"a\":1}", "published", "none"), session.run(
            "MATCH (j:CedarVersionProjection) RETURN j.resourceId AS id, coalesce(j.content, 'none') AS content")
            .stream().collect(java.util.stream.Collectors.toMap(r -> r.get("id").asString(), r -> r.get("content").asString())),
            "only the draft has a new document");
      }
    }
  }

  /**
   * A draft's document whose compensating delete has begun, or whose job was parked for inspection,
   * may no longer register: a registered node would point at a document that is being removed, or at
   * one whose outcome nobody has settled. The refusal leaves the job for the relay.
   */
  @ParameterizedTest @ValueSource(strings = {"cleanupStarted", "parked"})
  void aDraftWhoseCleanupHasBegunOrIsParkedIsNotRegistered(String state) {
    try (var outbox = outbox()) {
      String job = outbox.prepare(CedarResourceType.TEMPLATE, "create-draft");
      outbox.created(job, "draft", "\"3\"");
      try (var session = database.session()) {
        session.run("MATCH (j:CedarArtifactCreateCleanup {jobId:$job}) SET j." + state + "=true",
            Map.of("job", job)).consume();
      }

      RuntimeException refused = assertThrows(RuntimeException.class,
          () -> new Repository().createDraftAsChildOfId(draft(), FOLDER, false, job));

      assertTrue(String.valueOf(refused.getMessage()).contains(job), refused::toString);
      assertEquals(0, drafts());
      assertEquals(1, jobs(job));
      try (var session = database.session()) {
        assertEquals(List.of(true), session.run("MATCH (s:Artifact {_id:'published'}) RETURN s.isLatestVersion IS NULL AS n")
            .list(r -> r.get("n").asBoolean()), "the refused draft must not reconcile the published source");
      }
    }
  }

  /** A job recorded for another identity does not let this draft register under it. */
  @Test
  void aDraftIsNotRegisteredUnderAJobForAnotherIdentity() {
    try (var outbox = outbox()) {
      String job = outbox.prepare(CedarResourceType.TEMPLATE, "create-draft");
      outbox.created(job, "another-draft", "\"3\"");

      assertThrows(RuntimeException.class, () -> new Repository().createDraftAsChildOfId(draft(), FOLDER, false, job));

      assertEquals(0, drafts());
      assertEquals(1, jobs(job));
    }
  }
}
