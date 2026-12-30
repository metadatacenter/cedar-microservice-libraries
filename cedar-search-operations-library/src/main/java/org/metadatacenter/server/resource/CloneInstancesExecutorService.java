package org.metadatacenter.server.resource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.HttpStatus;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.id.*;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.*;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.ArtifactCreationProvenance;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.jsonld.LinkedDataUtil;
import org.metadatacenter.server.neo4j.cypher.sort.QuerySortOptions;
import org.metadatacenter.server.search.elasticsearch.service.NodeIndexingService;
import org.metadatacenter.server.search.permission.SearchPermissionEnqueueService;
import org.metadatacenter.server.service.UserService;
import org.metadatacenter.server.url.MicroserviceUrlUtil;
import org.metadatacenter.util.ModelUtil;
import org.metadatacenter.util.http.CedarUrlUtil;
import org.metadatacenter.util.http.HttpTimeouts;
import org.metadatacenter.util.http.ArtifactRequestNotSentException;
import org.metadatacenter.util.http.ArtifactServiceClient;
import org.metadatacenter.util.json.JsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.metadatacenter.model.ModelNodeNames.SCHEMA_IS_BASED_ON;
import static org.metadatacenter.model.ModelNodeNames.SCHEMA_ORG_IDENTIFIER;

public class CloneInstancesExecutorService implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(CloneInstancesExecutorService.class);

  private final FolderServiceSession folderSession;
  private final CedarRequestContext cedarRequestContext;
  protected final MicroserviceUrlUtil microserviceUrlUtil;
  protected final LinkedDataUtil linkedDataUtil;
  private final ArtifactServiceClient artifactClient;
  private final ArtifactCreateCleanupService cleanupService;

  @SuppressWarnings("NullAway.Init") // Injected at startup, before any clone runs.
  protected static NodeIndexingService nodeIndexingService;

  public CloneInstancesExecutorService(CedarConfig cedarConfig) {
    artifactClient = new ArtifactServiceClient(cedarConfig);
    UserService userService = CedarDataServices.getInstance().getNeoUserService();
    cleanupService = new ArtifactCreateCleanupService(cedarConfig, userService);

    cedarRequestContext = CedarRequestContextFactory.fromAdminUser(cedarConfig, userService);
    folderSession = CedarDataServices.getInstance().getFolderServiceSession(cedarRequestContext);
    microserviceUrlUtil = cedarConfig.getMicroserviceUrlUtil();
    linkedDataUtil = cedarRequestContext.getLinkedDataUtil();
  }

  CloneInstancesExecutorService(FolderServiceSession folderSession,
                                CedarRequestContext cedarRequestContext,
                                MicroserviceUrlUtil microserviceUrlUtil,
                                LinkedDataUtil linkedDataUtil, ArtifactServiceClient artifactClient, ArtifactCreateCleanupService cleanupService) {
    this.cleanupService = cleanupService;
    this.artifactClient = artifactClient;
    this.folderSession = folderSession;
    this.cedarRequestContext = cedarRequestContext;
    this.microserviceUrlUtil = microserviceUrlUtil;
    this.linkedDataUtil = linkedDataUtil;
  }

  public static void injectServices(NodeIndexingService nodeIndexingService) {
    CloneInstancesExecutorService.nodeIndexingService = nodeIndexingService;
  }

  public void start() { cleanupService.start(); }
  @Override public void close() { cleanupService.close(); }

  // Main entry point
  public void handleEvent(CloneInstancesQueueEvent event) throws CedarException {
    cloneInstancesOfTemplate(CedarTemplateId.build(event.getOldId()), CedarTemplateId.build(event.getNewId()),
        event.getNewFolderName());
  }

  void cloneInstancesOfTemplate(CedarTemplateId oldTemplateId, CedarTemplateId newTemplateId,
                                String newFolderName) throws CedarException {
    List<String> failedInstanceIds = new ArrayList<>();
    // Cloning mutates as it goes, so once anything has been created a failure must not be retried:
    // the queue processor would re-run the whole event and duplicate every copy that succeeded.
    boolean mutated = false;
    long numberOfInstances = folderSession.getNumberOfInstances(oldTemplateId);
    if (numberOfInstances > 0) {
      List<FolderServerResourceExtract> instanceExtracts = findAllInstances(folderSession, oldTemplateId);

      instanceExtracts.stream()
          .filter(instance -> instance.getOwnedBy() == null || instance.getOwnedBy().isBlank())
          .map(FolderServerResourceExtract::getId)
          .forEach(failedInstanceIds::add);

      Map<String, List<FolderServerResourceExtract>> instancesByOwner = groupInstancesByOwner(instanceExtracts);

      try {
        for (Map.Entry<String, List<FolderServerResourceExtract>> entry : instancesByOwner.entrySet()) {
          CedarUserId ownerUser = CedarUserId.build(entry.getKey());
          FolderServerFolder homeFolder = folderSession.findHomeFolderOfUser(ownerUser);
          if (homeFolder != null) {
            FolderServerTemplate newTemplate = (FolderServerTemplate) folderSession.findResourceById(newTemplateId);
            CedarFolderId newTargetFolderId = linkedDataUtil.buildNewLinkedDataIdObject(CedarFolderId.class);
            FolderServerFolder newFolder = new FolderServerFolder();

            if (newFolderName != null && !newFolderName.trim().isEmpty()) {
              newFolder.setName(newFolderName.trim());
            } else {
              newFolder.setName(newTemplate.getName() + " v " + newTemplate.getVersion().getValue() + " cloned instances");
            }

            newFolder.setDescription("Automatically created folder");

            FolderServerFolder newTargetFolder = folderSession.createFolderAsChildOfId(newFolder,
                homeFolder.getResourceId(), newTargetFolderId, ownerUser,
                SearchPermissionEnqueueService.projectionEvent(newTargetFolderId));
            mutated = true;
            indexClonedInstancesFolder(newTargetFolder);
            for (FolderServerResourceExtract instanceExtract : entry.getValue()) {
              try {
                copyInstanceToFolderWithNewTemplate(CedarTemplateInstanceId.build(instanceExtract.getId()),
                    newTemplateId,
                    newTargetFolder.getResourceId(), ownerUser);
              } catch (CedarException e) {
                log.error("Error when cloning instance:" + instanceExtract.getId(), e);
                failedInstanceIds.add(instanceExtract.getId());
              }
            }
          } else {
            log.error("User:" + ownerUser + " has no home folder");
            entry.getValue().stream()
                .map(FolderServerResourceExtract::getId)
                .forEach(failedInstanceIds::add);
          }
        }
      } catch (Exception e) {
        if (mutated) {
          throw new CloneInstancesNotRetryableException("Cloning the instances of " + oldTemplateId.getId()
              + " failed after part of the clone was created; re-running the event would duplicate what "
              + "succeeded.", e);
        }
        if (e instanceof CedarException cedarException) {
          throw cedarException;
        }
        throw new CedarProcessingException(e);
      }
    }
    if (!failedInstanceIds.isEmpty()) {
      // Not retryable either way: the failures are per-instance and deterministic, and any copies
      // that did succeed would be duplicated by a re-run.
      throw new CloneInstancesNotRetryableException(
          "Failed to clone instances: " + String.join(", ", failedInstanceIds))
          .errorKey(CedarErrorKey.RESOURCE_NOT_CREATED)
          .parameter("failedInstanceCount", failedInstanceIds.size())
          .parameter("failedInstanceIds", failedInstanceIds);
    }
  }

  /**
   * Every other folder is indexed when it is created. Without this one the cloned instances are
   * searchable and the folder holding them is not. A failure does not abandon the clones still to be
   * made: the folder was created with an event that indexes it once the index answers again.
   */
  protected void indexClonedInstancesFolder(FolderServerFolder folder) {
    try {
      nodeIndexingService.indexDocument(folder, cedarRequestContext);
    } catch (Exception e) {
      log.warn("The folder created for cloned instances is not searchable yet: {}: {}", folder.getId(), e.toString());
    }
  }

  /**
   * Indexes a clone at once, and then retires the projection its registration committed. A clone that
   * cannot be indexed now is still a complete clone: its projection stays, and the resource server
   * writes it out.
   */
  private void indexClone(FolderServerArtifact clone) {
    CedarArtifactId id = CedarUntypedArtifactId.build(clone.getId());
    try {
      nodeIndexingService.indexDocument(clone, cedarRequestContext);
      nodeIndexingService.removeIfDeleted(clone, cedarRequestContext);
      folderSession.retireRegistrationProjection(id);
    } catch (Exception e) {
      log.warn("The cloned instance is not searchable yet: {}: {}", id.getId(), e.toString());
    }
  }

  static List<FolderServerResourceExtract> findAllInstances(FolderServiceSession folderSession,
                                                            CedarTemplateId templateId) {
    final int pageSize = 1000;
    int offset = 0;
    List<FolderServerResourceExtract> instances = new ArrayList<>();
    List<FolderServerResourceExtract> page;
    do {
      page = folderSession.searchIsBasedOn(List.of(CedarResourceType.INSTANCE), templateId, pageSize, offset,
          List.of(QuerySortOptions.DEFAULT_SORT_FIELD.getName()));
      instances.addAll(page);
      offset += page.size();
    } while (page.size() == pageSize);
    return instances;
  }

  static Map<String, List<FolderServerResourceExtract>> groupInstancesByOwner(
      List<FolderServerResourceExtract> instances) {
    Map<String, List<FolderServerResourceExtract>> instancesByOwner = new LinkedHashMap<>();
    for (FolderServerResourceExtract instance : instances) {
      String owner = instance.getOwnedBy();
      if (owner == null || owner.isBlank()) {
        log.error("Instance has no owner and cannot be cloned: " + instance.getId());
        continue;
      }
      instancesByOwner.computeIfAbsent(owner, ignored -> new ArrayList<>()).add(instance);
    }
    return instancesByOwner;
  }


  protected Response copyInstanceToFolderWithNewTemplate(CedarTemplateInstanceId oldInstanceId,
                                                         CedarTemplateId newTemplateId,
                                                         CedarFolderId destinationFolderId,
                                                         CedarUserId userId) throws CedarException {
    CedarRequestContext c = this.cedarRequestContext;

    FolderServiceSession folderSession = this.folderSession;
    CedarResourceType resourceType = CedarResourceType.INSTANCE;

    String originalDocument;
    String sourceUrl = microserviceUrlUtil.getArtifact().getArtifactTypeWithId(resourceType, oldInstanceId);
    try (ClassicHttpResponse source = artifactClient.get(sourceUrl, c, HttpTimeouts.BATCH)) {
      if (source.getCode() != HttpStatus.SC_OK || source.getEntity() == null) {
        throw new CedarProcessingException("Cannot read clone source " + oldInstanceId.getId() + ": " + source.getCode());
      }
      JsonNode body = JsonMapper.STRICT_MAPPER.readTree(EntityUtils.toString(source.getEntity(), StandardCharsets.UTF_8));
      if (!(body instanceof ObjectNode instance) || !oldInstanceId.getId().equals(instance.path("@id").textValue())) {
        throw new CedarProcessingException("Unexpected clone source document for " + oldInstanceId.getId());
      }
      String templateUrl = microserviceUrlUtil.getArtifact().getArtifactTypeWithId(CedarResourceType.TEMPLATE, newTemplateId);
      try (ClassicHttpResponse template = artifactClient.get(templateUrl, c, HttpTimeouts.BATCH)) {
        if (template.getCode() != HttpStatus.SC_OK || template.getEntity() == null) {
          throw new CedarProcessingException("Cannot read clone target template: " + template.getCode());
        }
        JsonNode schema = JsonMapper.STRICT_MAPPER.readTree(EntityUtils.toString(template.getEntity(), StandardCharsets.UTF_8));
        InstanceCloneRenames.apply(instance, schema);
      }
      ArtifactCopyOperations.prepareDerivedBody(instance);
      instance.put(SCHEMA_IS_BASED_ON, newTemplateId.getId());
      // The copy is a distinct artifact, so it does not inherit the identifier naming the original.
      instance.remove(SCHEMA_ORG_IDENTIFIER);
      CedarTemplateInstanceId mintedId = linkedDataUtil.buildNewLinkedDataIdObject(CedarTemplateInstanceId.class);
      instance.put("@id", mintedId.getId());
      originalDocument = instance.toString();

      String cleanupJob = cleanupService.prepare(resourceType, "worker-clone", java.util.Optional.of(mintedId));
      try {
        String url = microserviceUrlUtil.getArtifact().getArtifactTypeWithId(resourceType, mintedId);

        ClassicHttpResponse templateProxyResponse;
        try {
          templateProxyResponse = artifactClient.put(url, c, originalDocument, null, HttpTimeouts.BATCH);
        } catch (ArtifactRequestNotSentException notSent) {
          cleanupService.notSent(cleanupJob);
          throw notSent;
        } catch (org.metadatacenter.exception.CedarDependencyUnavailableException lost) {
          try (ClassicHttpResponse stored = artifactClient.get(url, c, HttpTimeouts.BATCH)) {
            Header etagHeader = stored.getFirstHeader(HttpHeaders.ETAG);
            EntityUtils.consume(stored.getEntity());
            if (stored.getCode() == HttpStatus.SC_OK && etagHeader != null && etagHeader.getValue() != null) {
              cleanupService.created(cleanupJob, mintedId.getId(), etagHeader.getValue());
            } else {
              log.warn("The clone create of {} lost its answer and reading it back answered {}; its cleanup job "
                  + "retains the identity for relay removal", mintedId.getId(), stored.getCode());
            }
          } catch (Exception unreadable) {
            log.warn("The clone create of {} lost its answer and could not be read back; its cleanup job "
                + "retains the identity for relay removal", mintedId.getId(), unreadable);
          }
          throw lost;
        }

        int statusCode = templateProxyResponse.getCode();
        if (statusCode != HttpStatus.SC_CREATED) {
          cleanupService.rejected(cleanupJob, statusCode);
          throw new CedarProcessingException("Error when creating artifact from template: " + statusCode);
        } else {
          // artifact was created
          HttpEntity entity = templateProxyResponse.getEntity();
          String entityContent = EntityUtils.toString(entity, StandardCharsets.UTF_8);
          JsonNode jsonNode = JsonMapper.STRICT_MAPPER.readTree(entityContent);
          String createdId = jsonNode.get("@id").asText();
          CedarArtifactId newInstanceId = CedarArtifactId.build(createdId, resourceType);
          if (newInstanceId == null) {
            throw new IllegalStateException("The type " + resourceType + " is not an artifact type");
          }
          String createdName = ModelUtil.extractNameFromResource(resourceType, jsonNode).getValue();
          if (createdName == null) {
            throw new IllegalStateException("The created artifact " + createdId + " carries no schema:name");
          }
          Header validator = templateProxyResponse.getFirstHeader(HttpHeaders.ETAG);
          cleanupService.created(cleanupJob, createdId, validator == null ? null : validator.getValue());

          FolderServerArtifact folderServerCreatedResource =
              ArtifactCopyOperations.registerCopy(folderSession, oldInstanceId, newInstanceId,
                  destinationFolderId, resourceType,
                  createdName,
                  ModelUtil.extractDescriptionFromResource(resourceType, jsonNode).getValue(),
                  ModelUtil.extractIdentifierFromResource(resourceType, jsonNode).getValue(),
                  newTemplateId,
                  userId, cleanupJob, ArtifactCreationProvenance.fromDocument(jsonNode));

          if (folderServerCreatedResource == null) {
            throw new CedarProcessingException("The cloned instance could not be registered in its destination");
          }
          if (templateProxyResponse.getEntity() != null) {
            // index the artifact that has been created
            indexClone(folderServerCreatedResource);
            URI location = CedarUrlUtil.getLocationURI(templateProxyResponse);
            return Response.created(location).entity(templateProxyResponse.getEntity().getContent()).build();
          } else {
            return Response.ok().build();
          }
        }
      } catch (Exception e) {
        throw new CedarProcessingException(e);
      } finally {
        cleanupService.cleanupNow(cleanupJob, c);
      }
    } catch (CedarProcessingException e) {
      throw e;
    } catch (Exception e) {
      throw new CedarProcessingException(e);
    }
  }

}
