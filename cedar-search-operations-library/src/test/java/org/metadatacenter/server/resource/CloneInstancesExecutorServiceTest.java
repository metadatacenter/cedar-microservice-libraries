package org.metadatacenter.server.resource;

import org.metadatacenter.util.http.ArtifactServiceClient;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarTemplateInstanceId;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.GraphWrite;
import org.metadatacenter.server.jsonld.LinkedDataUtil;
import org.metadatacenter.server.search.elasticsearch.service.NodeIndexingService;
import org.metadatacenter.server.url.MicroserviceUrlUtil;

import jakarta.ws.rs.core.Response;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CloneInstancesExecutorServiceTest {

  private NodeIndexingService indexing;
  private ArtifactCreateCleanupService cleanup;

  @BeforeEach
  void injectIndexing() {
    indexing = mock(NodeIndexingService.class);
    cleanup = mock(ArtifactCreateCleanupService.class);
    when(cleanup.prepare(any(), any(), any())).thenReturn("cleanup-job");
    CloneInstancesExecutorService.injectServices(indexing);
  }

  @AfterEach
  void clearIndexing() {
    CloneInstancesExecutorService.injectServices(null);
  }

  /** Every other folder is indexed when it is created, and so is the one holding an owner's clones. */
  @Test
  void theFolderHoldingTheClonesIsIndexed() throws Exception {
    SingleOwnerClone clone = singleOwnerClone();

    clone.service().handleEvent(clone.event());

    verify(indexing).indexDocument(clone.targetFolder(), clone.context());
    assertEquals(1, clone.attempts().get());
  }

  @Test
  void aFolderThatCannotBeIndexedDoesNotAbandonTheClones() throws Exception {
    SingleOwnerClone clone = singleOwnerClone();
    doThrow(new CedarProcessingException("index unreachable"))
        .when(indexing).indexDocument(clone.targetFolder(), clone.context());

    clone.service().handleEvent(clone.event());

    assertEquals(1, clone.attempts().get());
  }

  /** A clone's documents and its destination, up to the registration that each test decides the outcome of. */
  private record InstanceClone(CloneInstancesExecutorService service, FolderServiceSession folders,
                               CedarRequestContext context, ArtifactServiceClient client, CedarTemplateInstanceId old,
                               CedarTemplateId template, org.metadatacenter.id.CedarArtifactId createdId,
                               CedarFolderId destination, CedarUserId owner) {
    Response copy() throws Exception {
      return service.copyInstanceToFolderWithNewTemplate(old, template, destination, owner);
    }
  }

  private InstanceClone instanceClone(boolean destinationExists,
                                      org.metadatacenter.model.folderserver.basic.FolderServerInstance registered)
      throws Exception {
    var folders = mock(FolderServiceSession.class);
    var context = mock(CedarRequestContext.class);
    var urls = mock(MicroserviceUrlUtil.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
    var client = mock(ArtifactServiceClient.class);
    var old = CedarTemplateInstanceId.build("https://repo.metadatacenter.org/template-instances/old");
    var template = CedarTemplateId.build("https://repo.metadatacenter.org/templates/target");
    var createdId = CedarTemplateInstanceId.build(
        "https://repo.metadatacenter.org/template-instances/clone");
    var source = new org.apache.hc.core5.http.message.BasicClassicHttpResponse(200);
    source.setEntity(new org.apache.hc.core5.http.io.entity.StringEntity(
        "{\"@id\":\"" + old.getId() + "\",\"schema:name\":\"Example\"}"));
    var schema = new org.apache.hc.core5.http.message.BasicClassicHttpResponse(200);
    schema.setEntity(new org.apache.hc.core5.http.io.entity.StringEntity("{\"properties\":{}}"));
    var created = new org.apache.hc.core5.http.message.BasicClassicHttpResponse(201);
    created.setHeader("ETag", "\"7\"");
    created.setEntity(new org.apache.hc.core5.http.io.entity.StringEntity(
        "{\"@id\":\"" + createdId.getId() + "\",\"schema:name\":\"Example\"}"));
    when(urls.getArtifact().getArtifactTypeWithId(CedarResourceType.INSTANCE, old)).thenReturn("source");
    when(urls.getArtifact().getArtifactTypeWithId(CedarResourceType.TEMPLATE, template)).thenReturn("template");
    when(urls.getArtifact().getArtifactTypeWithId(CedarResourceType.INSTANCE, createdId)).thenReturn("clone");
    when(client.get(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.eq(context),
        org.mockito.ArgumentMatchers.eq(org.metadatacenter.util.http.HttpTimeouts.BATCH))).thenReturn(source, schema);
    when(client.put(org.mockito.ArgumentMatchers.eq("clone"), org.mockito.ArgumentMatchers.eq(context),
        org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.isNull(),
        org.mockito.ArgumentMatchers.eq(org.metadatacenter.util.http.HttpTimeouts.BATCH)))
        .thenReturn(created);
    when(client.delete("clone", context, "\"7\"")).thenReturn(
        new org.apache.hc.core5.http.message.BasicClassicHttpResponse(204));
    var destination = CedarFolderId.build("destination");
    var owner = CedarUserId.build("owner");
    if (destinationExists) {
      var folder = new FolderServerFolder(); folder.setId(destination.getId());
      var original = new org.metadatacenter.model.folderserver.basic.FolderServerInstance();
      original.setId(old.getId()); original.setIsBasedOn(template);
      when(folders.findFolderById(destination)).thenReturn(folder);
      when(folders.findArtifactById(old)).thenReturn(original);
      // The created document states no dates, so the node is left to stamp its own.
      when(folders.createInstanceCloneWithCleanup(any(), org.mockito.ArgumentMatchers.eq(old),
          org.mockito.ArgumentMatchers.eq(destination), org.mockito.ArgumentMatchers.eq(owner),
          org.mockito.ArgumentMatchers.eq("cleanup-job"), org.mockito.ArgumentMatchers.isNull())).thenReturn(registered);
    }
    var linkedDataUtil = mock(LinkedDataUtil.class);
    when(linkedDataUtil.buildNewLinkedDataIdObject(CedarTemplateInstanceId.class)).thenReturn(createdId);
    var service = new CloneInstancesExecutorService(folders, context, urls, linkedDataUtil, client, cleanup);
    return new InstanceClone(service, folders, context, client, old, template, createdId, destination, owner);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void aCloneWhoseDestinationDisappearsOrOwnershipChangesDiscardsOnlyItsCreatedRevision(boolean transferred) throws Exception {
    // After a transfer the reads succeed, but the graph's atomic registration rejects the now-stale owner.
    InstanceClone clone = instanceClone(transferred, null);

    assertThrows(CedarProcessingException.class, clone::copy);

    if (transferred) verify(clone.folders()).createInstanceCloneWithCleanup(any(),
        org.mockito.ArgumentMatchers.eq(clone.old()), org.mockito.ArgumentMatchers.eq(clone.destination()),
        org.mockito.ArgumentMatchers.eq(clone.owner()), org.mockito.ArgumentMatchers.eq("cleanup-job"),
        org.mockito.ArgumentMatchers.isNull());
    var order = org.mockito.Mockito.inOrder(cleanup, clone.client());
    order.verify(cleanup).prepare(CedarResourceType.INSTANCE, "worker-clone", java.util.Optional.of(clone.createdId()));
    order.verify(clone.client()).put(org.mockito.ArgumentMatchers.eq("clone"),
        org.mockito.ArgumentMatchers.eq(clone.context()), org.mockito.ArgumentMatchers.anyString(),
        org.mockito.ArgumentMatchers.isNull(),
        org.mockito.ArgumentMatchers.eq(org.metadatacenter.util.http.HttpTimeouts.BATCH));
    order.verify(cleanup).created("cleanup-job", clone.createdId().getId(), "\"7\"");
    order.verify(cleanup).cleanupNow("cleanup-job", clone.context());
    org.mockito.Mockito.verifyNoInteractions(indexing);
  }

  @Test
  void aCloneWhosePutAnswerIsLostRecordsItsMintedIdentityAndReadsBackEtag() throws Exception {
    InstanceClone clone = instanceClone(true, null);
    var readBack = new org.apache.hc.core5.http.message.BasicClassicHttpResponse(200);
    readBack.setHeader("ETag", "\"9\"");
    readBack.setEntity(new org.apache.hc.core5.http.io.entity.StringEntity(
        "{\"@id\":\"" + clone.createdId().getId() + "\"}"));
    var source = new org.apache.hc.core5.http.message.BasicClassicHttpResponse(200);
    source.setEntity(new org.apache.hc.core5.http.io.entity.StringEntity(
        "{\"@id\":\"" + clone.old().getId() + "\",\"schema:name\":\"Example\"}"));
    var schema = new org.apache.hc.core5.http.message.BasicClassicHttpResponse(200);
    schema.setEntity(new org.apache.hc.core5.http.io.entity.StringEntity("{\"properties\":{}}"));
    when(clone.client().get(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.eq(clone.context()),
        org.mockito.ArgumentMatchers.eq(org.metadatacenter.util.http.HttpTimeouts.BATCH)))
        .thenReturn(source, schema, readBack);
    when(clone.client().put(org.mockito.ArgumentMatchers.eq("clone"), org.mockito.ArgumentMatchers.eq(clone.context()),
        org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.isNull(),
        org.mockito.ArgumentMatchers.eq(org.metadatacenter.util.http.HttpTimeouts.BATCH)))
        .thenThrow(new org.metadatacenter.exception.CedarDependencyUnavailableException(new java.io.IOException("timeout")));

    assertThrows(CedarProcessingException.class, clone::copy);

    var order = org.mockito.Mockito.inOrder(cleanup, clone.client());
    order.verify(cleanup).prepare(CedarResourceType.INSTANCE, "worker-clone", java.util.Optional.of(clone.createdId()));
    order.verify(clone.client()).put(org.mockito.ArgumentMatchers.eq("clone"),
        org.mockito.ArgumentMatchers.eq(clone.context()), org.mockito.ArgumentMatchers.anyString(),
        org.mockito.ArgumentMatchers.isNull(),
        org.mockito.ArgumentMatchers.eq(org.metadatacenter.util.http.HttpTimeouts.BATCH));
    order.verify(clone.client()).get("clone", clone.context(), org.metadatacenter.util.http.HttpTimeouts.BATCH);
    order.verify(cleanup).created("cleanup-job", clone.createdId().getId(), "\"9\"");
    order.verify(cleanup).cleanupNow("cleanup-job", clone.context());
  }

  /**
   * The registration committed the clone's search document as pending work. The worker retires it once it has written
   * the document, and otherwise leaves it, because a clone search does not show yet is no failed clone.
   */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void aRegisteredCloneIsCompleteWhetherOrNotItCanBeIndexed(boolean searchAnswers) throws Exception {
    var registered = new org.metadatacenter.model.folderserver.basic.FolderServerInstance();
    registered.setId("https://repo.metadatacenter.org/template-instances/clone");
    InstanceClone clone = instanceClone(true, registered);
    if (!searchAnswers) {
      doThrow(new CedarProcessingException("index unreachable")).when(indexing).indexDocument(registered, clone.context());
    }

    assertEquals(201, clone.copy().getStatus());

    verify(indexing).indexDocument(registered, clone.context());
    verify(clone.folders(), org.mockito.Mockito.times(searchAnswers ? 1 : 0)).retireRegistrationProjection(any());
    verify(indexing, org.mockito.Mockito.times(searchAnswers ? 1 : 0)).removeIfDeleted(registered, clone.context());
  }

  private record SingleOwnerClone(CloneInstancesExecutorService service, CloneInstancesQueueEvent event,
                                  FolderServerFolder targetFolder, CedarRequestContext context,
                                  AtomicInteger attempts) {
  }

  private SingleOwnerClone singleOwnerClone() {
    CedarTemplateId oldTemplateId = CedarTemplateId.build("template-old");
    CedarTemplateId newTemplateId = CedarTemplateId.build("template-new");
    CedarUserId ownerId = CedarUserId.build("owner-a");
    CedarFolderId targetFolderId = CedarFolderId.build("target-folder");

    FolderServerResourceExtract instance = instance(1);
    instance.setOwnedBy(ownerId.getId());
    FolderServiceSession repository = mock(FolderServiceSession.class);
    when(repository.getNumberOfInstances(oldTemplateId)).thenReturn(1L);
    when(repository.searchIsBasedOn(any(), any(), anyInt(), anyInt(), any())).thenReturn(List.of(instance));
    FolderServerFolder homeFolder = new FolderServerFolder();
    homeFolder.setId(CedarFolderId.build("home-folder").getId());
    when(repository.findHomeFolderOfUser(ownerId)).thenReturn(homeFolder);
    FolderServerTemplate newTemplate = new FolderServerTemplate();
    newTemplate.setName("New template");
    newTemplate.setVersion("2.0.0");
    when(repository.findResourceById(newTemplateId)).thenReturn(newTemplate);
    FolderServerFolder targetFolder = new FolderServerFolder();
    targetFolder.setId(targetFolderId.getId());
    when(repository.createFolderAsChildOfId(any(FolderServerFolder.class), any(CedarFolderId.class),
        any(CedarFolderId.class), any(CedarUserId.class), any(GraphWrite.class))).thenReturn(targetFolder);
    LinkedDataUtil linkedDataUtil = mock(LinkedDataUtil.class);
    when(linkedDataUtil.buildNewLinkedDataIdObject(CedarFolderId.class)).thenReturn(targetFolderId);

    CedarRequestContext context = mock(CedarRequestContext.class);
    AtomicInteger attempts = new AtomicInteger();
    CloneInstancesExecutorService service = new CloneInstancesExecutorService(repository, context,
        mock(MicroserviceUrlUtil.class), linkedDataUtil, mock(ArtifactServiceClient.class), cleanup) {
      @Override
      protected Response copyInstanceToFolderWithNewTemplate(CedarTemplateInstanceId ignoredOldInstanceId,
                                                             CedarTemplateId ignoredNewTemplateId,
                                                             CedarFolderId ignoredDestinationFolderId,
                                                             CedarUserId ignoredUserId) {
        attempts.incrementAndGet();
        return Response.ok().build();
      }
    };
    return new SingleOwnerClone(service, new CloneInstancesQueueEvent(oldTemplateId, newTemplateId, null),
        targetFolder, context, attempts);
  }

  @Test
  void loadsEveryInstanceAcrossRepositoryPageBoundariesInStableOrder() {
    CedarTemplateId templateId = CedarTemplateId.build("template-old");
    List<FolderServerResourceExtract> stored = IntStream.range(0, 2501)
        .mapToObj(CloneInstancesExecutorServiceTest::instance)
        .toList();
    List<Integer> requestedOffsets = new ArrayList<>();
    FolderServiceSession repository = mock(FolderServiceSession.class);
    when(repository.searchIsBasedOn(any(), any(), anyInt(), anyInt(), any())).thenAnswer(invocation -> {
      int limit = invocation.getArgument(2);
      int offset = invocation.getArgument(3);
      requestedOffsets.add(offset);
      return stored.subList(offset, Math.min(offset + limit, stored.size()));
    });

    List<FolderServerResourceExtract> loaded =
        CloneInstancesExecutorService.findAllInstances(repository, templateId);

    assertEquals(2501, loaded.size());
    assertEquals(List.of("instance-0", "instance-1000", "instance-2000", "instance-2500"),
        List.of(loaded.get(0).getId(), loaded.get(1000).getId(), loaded.get(2000).getId(), loaded.get(2500).getId()));
    assertEquals(List.of(0, 1000, 2000), requestedOffsets);
  }

  @Test
  void ownerlessLegacyInstanceDoesNotPreventValidOwnerBatchesFromBeingCloned() {
    FolderServerResourceExtract ownerAFirst = instance(1); ownerAFirst.setOwnedBy("owner-a");
    FolderServerResourceExtract missingOwner = instance(2); missingOwner.setOwnedBy(null);
    FolderServerResourceExtract ownerB = instance(3); ownerB.setOwnedBy("owner-b");
    FolderServerResourceExtract blankOwner = instance(4); blankOwner.setOwnedBy("  ");
    FolderServerResourceExtract ownerASecond = instance(5); ownerASecond.setOwnedBy("owner-a");

    Map<String, List<FolderServerResourceExtract>> grouped =
        CloneInstancesExecutorService.groupInstancesByOwner(
            List.of(ownerAFirst, missingOwner, ownerB, blankOwner, ownerASecond));

    assertEquals(List.of("owner-a", "owner-b"), new ArrayList<>(grouped.keySet()));
    assertEquals(List.of("instance-1", "instance-5"),
        grouped.get("owner-a").stream().map(FolderServerResourceExtract::getId).toList());
    assertEquals(List.of("instance-3"),
        grouped.get("owner-b").stream().map(FolderServerResourceExtract::getId).toList());
  }

  @Test
  void aPerInstanceFailureFailsTheJobAfterTheRemainingInstancesAreAttempted() {
    CedarTemplateId oldTemplateId = CedarTemplateId.build("template-old");
    CedarTemplateId newTemplateId = CedarTemplateId.build("template-new");
    CedarUserId ownerId = CedarUserId.build("owner-a");
    CedarFolderId homeFolderId = CedarFolderId.build("home-folder");
    CedarFolderId targetFolderId = CedarFolderId.build("target-folder");

    FolderServerResourceExtract failing = instance(1); failing.setOwnedBy(ownerId.getId());
    FolderServerResourceExtract succeeding = instance(2); succeeding.setOwnedBy(ownerId.getId());
    FolderServiceSession repository = mock(FolderServiceSession.class);
    when(repository.getNumberOfInstances(oldTemplateId)).thenReturn(2L);
    when(repository.searchIsBasedOn(any(), any(), anyInt(), anyInt(), any()))
        .thenReturn(List.of(failing, succeeding));

    FolderServerFolder homeFolder = new FolderServerFolder();
    homeFolder.setId(homeFolderId.getId());
    when(repository.findHomeFolderOfUser(ownerId)).thenReturn(homeFolder);
    FolderServerTemplate newTemplate = new FolderServerTemplate();
    newTemplate.setName("New template");
    newTemplate.setVersion("2.0.0");
    when(repository.findResourceById(newTemplateId)).thenReturn(newTemplate);
    FolderServerFolder targetFolder = new FolderServerFolder();
    targetFolder.setId(targetFolderId.getId());
    when(repository.createFolderAsChildOfId(any(FolderServerFolder.class), any(CedarFolderId.class),
        any(CedarFolderId.class), any(CedarUserId.class), any(GraphWrite.class))).thenReturn(targetFolder);

    LinkedDataUtil linkedDataUtil = mock(LinkedDataUtil.class);
    when(linkedDataUtil.buildNewLinkedDataIdObject(CedarFolderId.class)).thenReturn(targetFolderId);
    AtomicInteger attempts = new AtomicInteger();
    CloneInstancesExecutorService service = new CloneInstancesExecutorService(repository,
        mock(CedarRequestContext.class), mock(MicroserviceUrlUtil.class), linkedDataUtil, mock(ArtifactServiceClient.class), cleanup) {
      @Override
      protected Response copyInstanceToFolderWithNewTemplate(CedarTemplateInstanceId oldInstanceId,
                                                             CedarTemplateId ignoredNewTemplateId,
                                                             CedarFolderId ignoredDestinationFolderId,
                                                             CedarUserId ignoredUserId) throws CedarProcessingException {
        attempts.incrementAndGet();
        if (oldInstanceId.getId().equals(failing.getId())) {
          throw new CedarProcessingException("validation failed");
        }
        return Response.ok().build();
      }
    };

    // Not retryable: the succeeding instance was cloned, so a re-run would duplicate it, and the
    // failing instance fails the same way every time.
    CloneInstancesNotRetryableException error = assertThrows(CloneInstancesNotRetryableException.class,
        () -> service.handleEvent(new CloneInstancesQueueEvent(oldTemplateId, newTemplateId, null)));

    assertEquals(2, attempts.get());
    assertTrue(error.getMessage().contains(failing.getId()));
  }

  @Test
  void aFailureBeforeAnythingIsClonedStaysRetryable() {
    CedarTemplateId oldTemplateId = CedarTemplateId.build("template-old");
    CedarTemplateId newTemplateId = CedarTemplateId.build("template-new");
    CedarUserId ownerId = CedarUserId.build("owner-a");

    FolderServerResourceExtract instance = instance(1);
    instance.setOwnedBy(ownerId.getId());
    FolderServiceSession repository = mock(FolderServiceSession.class);
    when(repository.getNumberOfInstances(oldTemplateId)).thenReturn(1L);
    when(repository.searchIsBasedOn(any(), any(), anyInt(), anyInt(), any())).thenReturn(List.of(instance));
    FolderServerFolder homeFolder = new FolderServerFolder();
    homeFolder.setId(CedarFolderId.build("home-folder").getId());
    when(repository.findHomeFolderOfUser(ownerId)).thenReturn(homeFolder);
    FolderServerTemplate newTemplate = new FolderServerTemplate();
    newTemplate.setName("New template");
    newTemplate.setVersion("2.0.0");
    when(repository.findResourceById(newTemplateId)).thenReturn(newTemplate);
    // The very first mutation fails, so nothing exists that a re-run would duplicate.
    when(repository.createFolderAsChildOfId(any(FolderServerFolder.class), any(CedarFolderId.class),
        any(CedarFolderId.class), any(CedarUserId.class), any(GraphWrite.class))).thenThrow(new IllegalStateException("graph unreachable"));
    LinkedDataUtil linkedDataUtil = mock(LinkedDataUtil.class);
    when(linkedDataUtil.buildNewLinkedDataIdObject(CedarFolderId.class))
        .thenReturn(CedarFolderId.build("target-folder"));

    CloneInstancesExecutorService service = new CloneInstancesExecutorService(repository,
        mock(CedarRequestContext.class), mock(MicroserviceUrlUtil.class), linkedDataUtil, mock(ArtifactServiceClient.class), cleanup);

    CedarProcessingException error = assertThrows(CedarProcessingException.class,
        () -> service.handleEvent(new CloneInstancesQueueEvent(oldTemplateId, newTemplateId, null)));
    assertFalse(error instanceof CloneInstancesNotRetryableException,
        "nothing was created, so the queue processor may retry");
  }

  @Test
  void aCrashAfterProgressIsNotRetryable() {
    CedarTemplateId oldTemplateId = CedarTemplateId.build("template-old");
    CedarTemplateId newTemplateId = CedarTemplateId.build("template-new");
    CedarUserId ownerA = CedarUserId.build("owner-a");
    CedarUserId ownerB = CedarUserId.build("owner-b");

    FolderServerResourceExtract first = instance(1); first.setOwnedBy(ownerA.getId());
    FolderServerResourceExtract second = instance(2); second.setOwnedBy(ownerB.getId());
    FolderServiceSession repository = mock(FolderServiceSession.class);
    when(repository.getNumberOfInstances(oldTemplateId)).thenReturn(2L);
    when(repository.searchIsBasedOn(any(), any(), anyInt(), anyInt(), any())).thenReturn(List.of(first, second));
    FolderServerFolder homeFolder = new FolderServerFolder();
    homeFolder.setId(CedarFolderId.build("home-folder").getId());
    when(repository.findHomeFolderOfUser(any(CedarUserId.class))).thenReturn(homeFolder);
    FolderServerTemplate newTemplate = new FolderServerTemplate();
    newTemplate.setName("New template");
    newTemplate.setVersion("2.0.0");
    when(repository.findResourceById(newTemplateId)).thenReturn(newTemplate);
    FolderServerFolder targetFolder = new FolderServerFolder();
    targetFolder.setId(CedarFolderId.build("target-folder").getId());
    // Owner A's folder is created and their instance cloned; owner B's folder creation dies.
    when(repository.createFolderAsChildOfId(any(FolderServerFolder.class), any(CedarFolderId.class),
        any(CedarFolderId.class), any(CedarUserId.class), any(GraphWrite.class)))
        .thenReturn(targetFolder)
        .thenThrow(new IllegalStateException("graph unreachable"));
    LinkedDataUtil linkedDataUtil = mock(LinkedDataUtil.class);
    when(linkedDataUtil.buildNewLinkedDataIdObject(CedarFolderId.class))
        .thenReturn(CedarFolderId.build("target-folder"));

    CloneInstancesExecutorService service = new CloneInstancesExecutorService(repository,
        mock(CedarRequestContext.class), mock(MicroserviceUrlUtil.class), linkedDataUtil, mock(ArtifactServiceClient.class), cleanup) {
      @Override
      protected Response copyInstanceToFolderWithNewTemplate(CedarTemplateInstanceId ignoredOldInstanceId,
                                                             CedarTemplateId ignoredNewTemplateId,
                                                             CedarFolderId ignoredDestinationFolderId,
                                                             CedarUserId ignoredUserId) {
        return Response.ok().build();
      }
    };

    assertThrows(CloneInstancesNotRetryableException.class,
        () -> service.handleEvent(new CloneInstancesQueueEvent(oldTemplateId, newTemplateId, null)));
  }

  @Test
  void ownerlessInstancesFailTheJobWithoutInvitingARetry() {
    CedarTemplateId oldTemplateId = CedarTemplateId.build("template-old");
    CedarTemplateId newTemplateId = CedarTemplateId.build("template-new");

    FolderServerResourceExtract ownerless = instance(1);
    ownerless.setOwnedBy(null);
    FolderServiceSession repository = mock(FolderServiceSession.class);
    when(repository.getNumberOfInstances(oldTemplateId)).thenReturn(1L);
    when(repository.searchIsBasedOn(any(), any(), anyInt(), anyInt(), any())).thenReturn(List.of(ownerless));

    CloneInstancesExecutorService service = new CloneInstancesExecutorService(repository,
        mock(CedarRequestContext.class), mock(MicroserviceUrlUtil.class), mock(LinkedDataUtil.class), mock(ArtifactServiceClient.class), cleanup);

    // Deterministic per-instance failures: a retry reproduces them, so the job dead-letters once.
    CloneInstancesNotRetryableException error = assertThrows(CloneInstancesNotRetryableException.class,
        () -> service.handleEvent(new CloneInstancesQueueEvent(oldTemplateId, newTemplateId, null)));
    assertTrue(error.getMessage().contains(ownerless.getId()));
  }

  private static FolderServerResourceExtract instance(int index) {
    FolderServerResourceExtract instance = FolderServerResourceExtract.forType(CedarResourceType.INSTANCE);
    instance.setId("instance-" + index);
    instance.setOwnedBy("owner-" + (index % 3));
    return instance;
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"403,true", "404,true", "500,true", "200,false", "200,true"})
  void refusesFailedOrMismatchedSourceBeforeAnyWrite(int status, boolean withBody) throws Exception {
    var folders = mock(FolderServiceSession.class);
    var context = mock(CedarRequestContext.class);
    var urls = mock(MicroserviceUrlUtil.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
    var client = mock(ArtifactServiceClient.class);
    var old = CedarTemplateInstanceId.build("https://repo.metadatacenter.org/template-instances/old");
    var template = CedarTemplateId.build("https://repo.metadatacenter.org/templates/target");
    var source = new org.apache.hc.core5.http.message.BasicClassicHttpResponse(status);
    if (withBody) {
      source.setEntity(new org.apache.hc.core5.http.io.entity.StringEntity(
          "{\"@id\":\"" + (status == 200 ? "other" : old.getId()) + "\",\"error\":true}"));
    }
    when(urls.getArtifact().getArtifactTypeWithId(CedarResourceType.INSTANCE, old)).thenReturn("source");
    when(client.get("source", context, org.metadatacenter.util.http.HttpTimeouts.BATCH)).thenReturn(source);
    var service = new CloneInstancesExecutorService(folders, context, urls, mock(LinkedDataUtil.class), client, cleanup);
    assertThrows(CedarProcessingException.class, () -> service.copyInstanceToFolderWithNewTemplate(old,
        template, CedarFolderId.build("destination"), CedarUserId.build("owner")));
    verify(client).get("source", context, org.metadatacenter.util.http.HttpTimeouts.BATCH);
    org.mockito.Mockito.verifyNoMoreInteractions(client);
    org.mockito.Mockito.verifyNoInteractions(cleanup, folders);
  }
}
