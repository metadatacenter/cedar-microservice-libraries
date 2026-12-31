package org.metadatacenter.util.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentSource;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.id.CedarArtifactId;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.GraphWrite;
import org.metadatacenter.server.RevisionConflictException;
import org.metadatacenter.server.RevisionPrecondition;
import org.metadatacenter.server.neo4j.ArtifactCreateCleanupOutbox;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Record;
import org.neo4j.driver.Session;
import org.neo4j.driver.Transaction;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A change that alters what search should show commits the work of showing it in the same transaction. A process that
 * cannot reach the index, or that stops before it does, has then still recorded what is missing.
 */
@Tag("integration")
public class SearchWorkCommittedWithGraphChangeIntegrationTest {

  private static CedarConfig cedarConfig;
  private static FolderServiceSession folders;
  private static CedarFolderId home;
  private static Driver driver;

  @BeforeAll
  public static void oneTimeSetUp() throws Exception {
    EmbeddedCedarNeo4j.startAndRedirectEnvironment(Map.of("CEDAR_REDIS_PERSISTENT_PORT", "1"));
    EmbeddedCedarNeo4j.startRedirectAndSeed(SystemComponent.SERVER_RESOURCE);
    cedarConfig = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE));
    folders = CedarDataServices.getInstance().getFolderServiceSession(
        CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(cedarConfig)));
    home = folders.findHomeFolderOf().getResourceId();
    driver = GraphDatabase.driver("bolt://" + CedarEnvironmentSource.get("CEDAR_NEO4J_HOST") + ":"
        + CedarEnvironmentSource.get("CEDAR_NEO4J_BOLT_PORT"), AuthTokens.none());
  }

  @AfterAll
  public static void oneTimeTearDown() {
    driver.close();
  }

  @Test
  public void aRegistrationCommitsItsProjectionWithTheDocumentItWasGiven() {
    FolderServerTemplate template = template("Registered with content");
    try (var cleanup = new ArtifactCreateCleanupOutbox(cedarConfig)) {
      String cleanupJob = cleanup.prepare(CedarResourceType.TEMPLATE, "create");
      cleanup.created(cleanupJob, template.getId(), "\"1\"");
      Assertions.assertNotNull(folders.createResourceWithCleanup(template, home, cleanupJob, null, "{\"a\":1}"));
    }
    Record job = onlyJob(template.getId());
    Assertions.assertEquals(1, job.get("generation").asLong());
    Assertions.assertEquals("{\"a\":1}", job.get("content").asString());

    FolderServerTemplate plain = template("Registered without content");
    Assertions.assertNotNull(folders.createResourceAsChildOfId(plain, home));
    Assertions.assertTrue(onlyJob(plain.getId()).get("content").isNull());
  }

  /** A worker that indexed its own clone retires the job, unless the job has since come to stand for something else. */
  @Test
  public void onlyAnUntouchedRegistrationProjectionIsRetired() {
    CedarArtifactId indexed = registered("Indexed by its creator");
    folders.retireRegistrationProjection(indexed);
    Assertions.assertEquals(List.of(), jobs(indexed.getId()));

    CedarArtifactId edited = registered("Edited before it was retired");
    run("MATCH (j:CedarVersionProjection {resourceId: $id}) SET j.generation = 2", edited.getId());
    folders.retireRegistrationProjection(edited);
    Assertions.assertEquals(1, jobs(edited.getId()).size(), "a later change still has to be written out");

    CedarArtifactId claimed = registered("Claimed by the relay");
    run("MATCH (j:CedarVersionProjection {resourceId: $id}) SET j.claim = 'relay'", claimed.getId());
    folders.retireRegistrationProjection(claimed);
    Assertions.assertEquals(1, jobs(claimed.getId()).size(), "the relay retires what it has claimed");
  }

  @Test
  public void linkingACopyToItsSourceCommitsAProjectionOfTheCopy() {
    CedarArtifactId source = registered("Copied from");
    CedarArtifactId copy = registered("Copied to");
    folders.retireRegistrationProjection(source);
    folders.retireRegistrationProjection(copy);

    Assertions.assertTrue(folders.setDerivedFrom(copy, source));
    Assertions.assertEquals(1, jobs(copy.getId()).size());
    Assertions.assertEquals(List.of(), jobs(source.getId()), "the source is not changed");

    CedarArtifactId missing = cedarConfig.getLinkedDataUtil().buildNewLinkedDataIdObject(CedarTemplateId.class);
    Assertions.assertFalse(folders.setDerivedFrom(missing, source));
    Assertions.assertEquals(List.of(), jobs(missing.getId()), "a link that was not made leaves nothing to write out");
  }

  @Test
  public void linkingACopyToItsSourceKeepsTheDocumentItWasRegisteredWith() {
    CedarArtifactId source = registered("Copied from, with content");
    FolderServerTemplate copy = template("Copied to, with content");
    try (var cleanup = new ArtifactCreateCleanupOutbox(cedarConfig)) {
      String cleanupJob = cleanup.prepare(CedarResourceType.TEMPLATE, "copy");
      cleanup.created(cleanupJob, copy.getId(), "\"1\"");
      Assertions.assertNotNull(folders.createResourceWithCleanup(copy, home, cleanupJob, null, "{\"a\":1}"));
    }

    Assertions.assertTrue(folders.setDerivedFrom(CedarArtifactId.build(copy.getId(), CedarResourceType.TEMPLATE), source));
    Assertions.assertEquals("{\"a\":1}", onlyJob(copy.getId()).get("content").asString());
  }

  @Test
  public void everyFolderChangeCommitsTheWriteAddedToIt() {
    String marker = UUID.randomUUID().toString();
    CedarFolderId id = newFolderId();
    Assertions.assertNotNull(folders.createFolderAsChildOfId(folder("Every change"), home, id, probe(marker)));
    Assertions.assertEquals(1, probes(marker), "create");
    Assertions.assertNotNull(folders.updateFolderById(id, Map.of(NodeProperty.NAME, "Every change, renamed"),
        RevisionPrecondition.any(), probe(marker)));
    Assertions.assertEquals(2, probes(marker), "rename");
    Assertions.assertNotNull(folders.setOpen(id, RevisionPrecondition.any(), probe(marker)));
    Assertions.assertEquals(3, probes(marker), "make open");
    Assertions.assertNotNull(folders.setNotOpen(id, RevisionPrecondition.any(), probe(marker)));
    Assertions.assertEquals(4, probes(marker), "make not open");

    Assertions.assertThrows(RevisionConflictException.class, () -> folders.updateFolderById(id,
        Map.of(NodeProperty.NAME, "Refused"), RevisionPrecondition.exact(99), probe(marker)));
    Assertions.assertEquals(4, probes(marker), "a refused change commits nothing");

    Assertions.assertTrue(folders.deleteFolderById(id, RevisionPrecondition.any(), probe(marker)));
    Assertions.assertEquals(5, probes(marker), "delete");
    Assertions.assertFalse(folders.deleteFolderById(id, RevisionPrecondition.any(), probe(marker)));
    Assertions.assertEquals(5, probes(marker), "a folder that is gone is not deleted again");
  }

  @Test
  public void aFolderChangeIsRolledBackWithTheWriteAddedToIt() {
    GraphWrite failing = transaction -> {
      throw new IllegalStateException("the event could not be recorded");
    };
    CedarFolderId refused = newFolderId();
    Assertions.assertThrows(RuntimeException.class,
        () -> folders.createFolderAsChildOfId(folder("Never created"), home, refused, failing));
    Assertions.assertNull(folders.findFolderById(refused));

    CedarFolderId id = newFolderId();
    folders.createFolderAsChildOfId(folder("Kept as it was"), home, id, GraphWrite.NONE);
    Assertions.assertThrows(RuntimeException.class, () -> folders.updateFolderById(id,
        Map.of(NodeProperty.NAME, "Not renamed"), RevisionPrecondition.any(), failing));
    Assertions.assertThrows(RuntimeException.class, () -> folders.setOpen(id, RevisionPrecondition.any(), failing));
    Assertions.assertThrows(RuntimeException.class,
        () -> folders.deleteFolderById(id, RevisionPrecondition.any(), failing));
    FolderServerFolder kept = folders.findFolderById(id);
    Assertions.assertEquals("Kept as it was", kept.getName());
    Assertions.assertNotEquals(Boolean.TRUE, kept.isOpen());
  }

  /** A caller that tells another reader of its write may do so only when that reader can see it. */
  @Test
  public void aFolderChangeReportsItsCommitOnceTheWriteCanBeRead() {
    String marker = UUID.randomUUID().toString();
    List<Long> readable = new ArrayList<>();
    GraphWrite reporting = new GraphWrite() {
      @Override
      public void writeIn(Transaction transaction) {
        probe(marker).writeIn(transaction);
      }

      @Override
      public void afterCommit() {
        readable.add(probes(marker));
      }
    };
    CedarFolderId id = newFolderId();
    folders.createFolderAsChildOfId(folder("Reported"), home, id, reporting);
    folders.updateFolderById(id, Map.of(NodeProperty.NAME, "Reported, renamed"), RevisionPrecondition.any(), reporting);
    folders.setOpen(id, RevisionPrecondition.any(), reporting);
    folders.setNotOpen(id, RevisionPrecondition.any(), reporting);
    folders.deleteFolderById(id, RevisionPrecondition.any(), reporting);
    Assertions.assertEquals(List.of(1L, 2L, 3L, 4L, 5L), readable);

    folders.deleteFolderById(id, RevisionPrecondition.any(), reporting);
    Assertions.assertThrows(RevisionConflictException.class, () -> folders.updateFolderById(home,
        Map.of(NodeProperty.NAME, "Refused"), RevisionPrecondition.exact(99), reporting));
    Assertions.assertEquals(5, readable.size(), "a change that was not made reports nothing");
  }

  @Test
  public void folderAndArtifactMovesCommitAndRollBackAtomicallyWithTheirAlongsideWrite() {
    String marker = UUID.randomUUID().toString();
    List<Long> callbacks = new ArrayList<>();
    GraphWrite reporting = new GraphWrite() {
      @Override
      public void writeIn(Transaction transaction) {
        probe(marker).writeIn(transaction);
      }

      @Override
      public void afterCommit() {
        callbacks.add(probes(marker));
      }
    };
    GraphWrite failing = transaction -> {
      throw new IllegalStateException("outbox write failed");
    };

    CedarFolderId sourceParent = newFolderId();
    CedarFolderId targetParent = newFolderId();
    CedarFolderId childFolder = newFolderId();
    Assertions.assertNotNull(folders.createFolderAsChildOfId(folder("Move Atomic Source"), home, sourceParent));
    Assertions.assertNotNull(folders.createFolderAsChildOfId(folder("Move Atomic Target"), home, targetParent));
    Assertions.assertNotNull(folders.createFolderAsChildOfId(folder("Move Atomic Child"), sourceParent, childFolder));

    FolderServerTemplate artifact = template("Move Atomic Template");
    Assertions.assertNotNull(folders.createResourceAsChildOfId(artifact, sourceParent));
    CedarArtifactId artifactId = CedarArtifactId.build(artifact.getId(), CedarResourceType.TEMPLATE);

    // Rollback on alongside failure keeps folder and artifact under sourceParent.
    Assertions.assertThrows(RuntimeException.class,
        () -> folders.moveFolder(childFolder, targetParent, RevisionPrecondition.any(), failing));
    Assertions.assertNotNull(folders.findFilesystemResourceByParentFolderIdAndName(sourceParent, "Move Atomic Child"));
    Assertions.assertNull(folders.findFilesystemResourceByParentFolderIdAndName(targetParent, "Move Atomic Child"));

    Assertions.assertThrows(RuntimeException.class,
        () -> folders.moveResource(artifactId, targetParent, RevisionPrecondition.any(), failing));
    Assertions.assertNotNull(folders.findFilesystemResourceByParentFolderIdAndName(sourceParent, "Move Atomic Template"));
    Assertions.assertNull(folders.findFilesystemResourceByParentFolderIdAndName(targetParent, "Move Atomic Template"));

    // Successful moves commit the alongside write in the same transaction and fire afterCommit once readable.
    Assertions.assertNotNull(folders.moveFolder(childFolder, targetParent, RevisionPrecondition.any(), reporting));
    Assertions.assertNotNull(folders.moveResource(artifactId, targetParent, RevisionPrecondition.any(), reporting));
    Assertions.assertEquals(List.of(1L, 2L), callbacks);
    Assertions.assertEquals(2L, probes(marker));
    Assertions.assertNotNull(folders.findFilesystemResourceByParentFolderIdAndName(targetParent, "Move Atomic Child"));
    Assertions.assertNotNull(folders.findFilesystemResourceByParentFolderIdAndName(targetParent, "Move Atomic Template"));
  }

  private static CedarArtifactId registered(String name) {
    FolderServerTemplate template = template(name);
    Assertions.assertNotNull(folders.createResourceAsChildOfId(template, home));
    return CedarArtifactId.build(template.getId(), CedarResourceType.TEMPLATE);
  }

  private static FolderServerTemplate template(String name) {
    FolderServerTemplate template = new FolderServerTemplate();
    template.setId(cedarConfig.getLinkedDataUtil().buildNewLinkedDataIdObject(CedarTemplateId.class).getId());
    template.setName(name);
    template.setDescription("Created by SearchWorkCommittedWithGraphChangeIntegrationTest");
    template.setVersion("0.0.1");
    template.setPublicationStatus("bibo:draft");
    template.setLatestVersion(true);
    template.setLatestDraftVersion(true);
    template.setLatestPublishedVersion(false);
    return template;
  }

  private static FolderServerFolder folder(String name) {
    FolderServerFolder folder = new FolderServerFolder();
    folder.setName(name);
    folder.setDescription("Created by SearchWorkCommittedWithGraphChangeIntegrationTest");
    return folder;
  }

  private static CedarFolderId newFolderId() {
    return cedarConfig.getLinkedDataUtil().buildNewLinkedDataIdObject(CedarFolderId.class);
  }

  private static GraphWrite probe(String marker) {
    return transaction -> transaction.run("CREATE (:AlongsideProbe {marker: $marker})", Map.of("marker", marker)).consume();
  }

  private static long probes(String marker) {
    try (Session session = driver.session()) {
      return session.run("MATCH (p:AlongsideProbe {marker: $marker}) RETURN count(p) AS c", Map.of("marker", marker))
          .single().get("c").asLong();
    }
  }

  private static Record onlyJob(String id) {
    List<Record> jobs = jobs(id);
    Assertions.assertEquals(1, jobs.size());
    return jobs.get(0);
  }

  private static List<Record> jobs(String id) {
    try (Session session = driver.session()) {
      return session.run("MATCH (j:CedarVersionProjection {resourceId: $id}) "
          + "RETURN j.generation AS generation, j.content AS content", Map.of("id", id)).list();
    }
  }

  private static void run(String cypher, String id) {
    try (Session session = driver.session()) {
      session.run(cypher, Map.of("id", id)).consume();
    }
  }
}
