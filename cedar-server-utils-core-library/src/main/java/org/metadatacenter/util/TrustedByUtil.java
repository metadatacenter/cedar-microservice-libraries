package org.metadatacenter.util;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.extract.FolderServerArtifactExtract;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.model.folderserver.report.FolderServerArtifactReport;

import java.util.List;
import java.util.Map;

public class TrustedByUtil {

  public static void decorateWithTrustedBy(FolderServerResourceExtract resourceExtract,
                                           List<FolderServerResourceExtract> pathInfo,
                                           Map<String, String> folderIdsToEntitiesMap) {
    decorateWithTrustedBy(resourceExtract, extractParentFolderIdFromPathInfo(pathInfo), folderIdsToEntitiesMap);
  }

  public static void decorateWithTrustedBy(FolderServerArtifactReport artifactReport,
                                           Map<String, String> folderIdsToEntitiesMap) {
    String parentFolderId = extractParentFolderIdFromPathInfo(artifactReport.getPathInfo());
    artifactReport.setTrustedBy(generateTrustedBy(parentFolderId, artifactReport.getType(), folderIdsToEntitiesMap));
  }

  public static void decorateWithTrustedBy(FolderServerResourceExtract resourceExtract, @Nullable String parentFolderId,
                                           Map<String, String> folderIdsToEntitiesMap) {
    if (!resourceExtract.getType().equals(CedarResourceType.FOLDER)) { // cast exception when using folders
      ((FolderServerArtifactExtract) resourceExtract).
          setTrustedBy(generateTrustedBy(parentFolderId, resourceExtract.getType(), folderIdsToEntitiesMap));
    }
  }

  /**
   * A resource deleted after a search found it has no parent folder by the time its result is decorated.
   * It is left untrusted rather than failing the whole listing.
   */
  public static void decorateWithTrustedBy(FolderServerResourceExtract resourceExtract, @Nullable FolderServerFolder parentFolder,
                                           Map<String, String> folderIdsToEntitiesMap) {
    decorateWithTrustedBy(resourceExtract, parentFolder == null ? null : parentFolder.getId(), folderIdsToEntitiesMap);
  }

  private static @Nullable String generateTrustedBy(@Nullable String parentFolderId, CedarResourceType resourceType,
                                                    @Nullable Map<String, String> folderIdsToEntitiesMap) {
    if (resourceType.equals(CedarResourceType.TEMPLATE) ||
        resourceType.equals(CedarResourceType.ELEMENT) ||
        resourceType.equals(CedarResourceType.FIELD) ||
        resourceType.equals(CedarResourceType.INSTANCE) ||
        resourceType.equals(CedarResourceType.VALUE_CONSTRAINT)) {
      if (parentFolderId != null && folderIdsToEntitiesMap != null
          && folderIdsToEntitiesMap.containsKey(parentFolderId)) {
        return folderIdsToEntitiesMap.get(parentFolderId);
      }
    }
    return null;
  }

  private static @Nullable String extractParentFolderIdFromPathInfo(@Nullable List<FolderServerResourceExtract> pathInfo) {
    if (pathInfo == null || pathInfo.isEmpty()) {
      return null;
    }
    if (pathInfo.get(pathInfo.size() - 1).getType().equals(CedarResourceType.FOLDER)) {
      return pathInfo.get(pathInfo.size() - 1).getId();
    } else if (pathInfo.size() > 1) {
      return pathInfo.get(pathInfo.size() - 2).getId();
    }
    return null;
  }


}
