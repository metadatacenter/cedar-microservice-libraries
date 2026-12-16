package org.metadatacenter.util.artifact;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.bridge.GraphDbPermissionReader;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.extract.FolderServerArtifactExtract;
import org.metadatacenter.model.folderserver.extract.FolderServerCategoryExtract;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.model.folderserver.extract.FolderServerTemplateExtract;
import org.metadatacenter.model.folderserver.report.FolderServerArtifactReport;
import org.metadatacenter.model.folderserver.report.FolderServerInstanceReport;
import org.metadatacenter.model.folderserver.report.FolderServerSchemaArtifactReport;
import org.metadatacenter.model.folderserver.report.FolderServerTemplateReport;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.CategoryServiceSession;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.ResourcePermissionServiceSession;
import org.metadatacenter.server.ResourceAccess;
import org.metadatacenter.server.GraphReadPhaseEvent;
import org.metadatacenter.server.security.model.permission.resource.ResourceCapability;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class ArtifactReportUtil {

  private ArtifactReportUtil() {
  }

  public static FolderServerArtifactReport getArtifactReport(CedarRequestContext c, FolderServerArtifact artifact,
                                                             FolderServiceSession folderSession,
                                                             ResourcePermissionServiceSession permissionSession,
                                                             CategoryServiceSession categorySession) {
    return getArtifactReport(c, artifact, folderSession, permissionSession, categorySession,
        GraphDbPermissionReader::decorateResourceWithCurrentUserPermissions);
  }

  static FolderServerArtifactReport getArtifactReport(CedarRequestContext c, FolderServerArtifact artifact,
                                                       FolderServiceSession folderSession,
                                                       ResourcePermissionServiceSession permissionSession,
                                                       CategoryServiceSession categorySession,
                                                       PermissionDecorator permissionDecorator) {
    FolderServerArtifactReport resourceReport = null;
    if (artifact.getType() == CedarResourceType.INSTANCE) {
      resourceReport = FolderServerInstanceReport.fromResource(artifact);
      decorateResourceWithIsBasedOn(folderSession, permissionSession, (FolderServerInstanceReport) resourceReport);
    } else if (artifact.getType() == CedarResourceType.FIELD) {
      resourceReport = FolderServerSchemaArtifactReport.fromResource(artifact);
      decorateResourceWithVersionHistory(folderSession, (FolderServerSchemaArtifactReport) resourceReport);
    } else if (artifact.getType() == CedarResourceType.ELEMENT) {
      resourceReport = FolderServerSchemaArtifactReport.fromResource(artifact);
      decorateResourceWithVersionHistory(folderSession, (FolderServerSchemaArtifactReport) resourceReport);
    } else if (artifact.getType() == CedarResourceType.TEMPLATE) {
      resourceReport = FolderServerSchemaArtifactReport.fromResource(artifact);
      decorateResourceWithVersionHistory(folderSession, (FolderServerSchemaArtifactReport) resourceReport);
      decorateResourceWithNumberOfInstances(folderSession, (FolderServerTemplateReport)resourceReport);
    } else if (artifact.getType() == CedarResourceType.VALUE_CONSTRAINT) {
      // A value constraint has a version history like a field. Its uses are bindings, not instances.
      resourceReport = FolderServerSchemaArtifactReport.fromResource(artifact);
      decorateResourceWithVersionHistory(folderSession, (FolderServerSchemaArtifactReport) resourceReport);
    } else {
      throw new IllegalArgumentException("A " + artifact.getType() + " has no artifact report");
    }

    decorateResourceWithDerivedFrom(folderSession, permissionSession, resourceReport);
    permissionDecorator.decorate(c, permissionSession, resourceReport);

    decorateResourceWithCategories(categorySession, resourceReport);

    return resourceReport;
  }

  public static FolderServerArtifactReport getArtifactReport(CedarRequestContext c, FolderServerArtifact artifact,
      FolderServiceSession folderSession, ResourcePermissionServiceSession permissionSession,
      CategoryServiceSession categorySession, @Nullable ResourceAccess access) {
    return getArtifactReport(c, artifact, folderSession, permissionSession, categorySession,
        (context, permissions, report) -> GraphDbPermissionReader.decorateResourceWithCurrentUserPermissions(
            context, report, access));
  }

  @FunctionalInterface
  interface PermissionDecorator {
    void decorate(CedarRequestContext context, ResourcePermissionServiceSession permissionSession,
                  FolderServerArtifactReport resourceReport);
  }

  private static void decorateResourceWithNumberOfInstances(FolderServiceSession folderSession, FolderServerTemplateReport templateReport) {
    try (var phase = GraphReadPhaseEvent.start("report-instance-count", 1)) {
      templateReport.setNumberOfInstances(folderSession.getNumberOfInstances((CedarTemplateId) templateReport.getResourceId()));
    }
  }

  private static void decorateResourceWithIsBasedOn(FolderServiceSession folderSession, ResourcePermissionServiceSession permissionServiceSession,
                                                    FolderServerInstanceReport instanceReport) {
    if (instanceReport.getIsBasedOn() != null) {
      FolderServerTemplateExtract resourceExtract =
          (FolderServerTemplateExtract) folderSession.findResourceExtractById(instanceReport.getIsBasedOn());
      if (resourceExtract != null) {
        boolean hasReadAccess = permissionServiceSession.userHasCapability(
            resourceExtract.getResourceId(), ResourceCapability.READ_RESOURCE);
        if (hasReadAccess) {
          instanceReport.setIsBasedOnExtract(resourceExtract);
        } else {
          instanceReport.setIsBasedOnExtract(FolderServerResourceExtract.anonymous(resourceExtract));
        }
      }
    }
  }

  private static void decorateResourceWithDerivedFrom(FolderServiceSession folderSession, ResourcePermissionServiceSession permissionServiceSession,
                                                      FolderServerArtifactReport artifactReport) {
    if (artifactReport.getDerivedFrom() != null && artifactReport.getDerivedFrom().getId() != null) {
      FolderServerArtifactExtract resourceExtract = folderSession.findResourceExtractById(artifactReport.getDerivedFrom());
      if (resourceExtract != null) {
        boolean hasReadAccess = permissionServiceSession.userHasCapability(
            resourceExtract.getResourceId(), ResourceCapability.READ_RESOURCE);
        if (hasReadAccess) {
          artifactReport.setDerivedFromExtract(resourceExtract);
        } else {
          artifactReport.setDerivedFromExtract(FolderServerResourceExtract.anonymous(resourceExtract));
        }
      }
    }
  }

  private static void decorateResourceWithCategories(CategoryServiceSession serviceSession, FolderServerArtifactReport artifactReport) {
    try (var phase = GraphReadPhaseEvent.start("report-categories", 1)) {
      List<List<FolderServerCategoryExtract>> categories = serviceSession.getAttachedCategoryPaths(artifactReport.getResourceId());
      artifactReport.setCategories(categories);
    }
  }

  private static void decorateResourceWithVersionHistory(FolderServiceSession folderSession, FolderServerSchemaArtifactReport resourceReport) {
    List<FolderServerArtifactExtract> allVersions;
    List<FolderServerArtifactExtract> allVersionsWithPermission;
    try (var phase = GraphReadPhaseEvent.start("report-version-history", 1)) {
      allVersions = folderSession.getVersionHistory(resourceReport.getResourceId());
      allVersionsWithPermission = folderSession.getVersionHistoryWithPermission(resourceReport.getResourceId());
    }
    Map<String, FolderServerArtifactExtract> accessibleMap = new HashMap<>();
    for (FolderServerArtifactExtract e : allVersionsWithPermission) {
      accessibleMap.put(e.getId(), e);
    }

    List<FolderServerArtifactExtract> visibleVersions = new ArrayList<>();
    for (FolderServerArtifactExtract v : allVersions) {
      if (accessibleMap.containsKey(v.getId())) {
        visibleVersions.add(v);
      } else {
        visibleVersions.add(FolderServerResourceExtract.anonymous(v));
      }
    }
    resourceReport.setVersions(visibleVersions);
  }

}
