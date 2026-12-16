package org.metadatacenter.model;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.id.CedarArtifactId;
import org.metadatacenter.model.folderserver.basic.*;
import org.metadatacenter.util.json.JsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;

public abstract class GraphDbObjectBuilder {

  private static final Logger log = LoggerFactory.getLogger(GraphDbObjectBuilder.class);

  public static FolderServerArtifact artifact(InputStream stream) throws IOException {
    FileSystemResource folderServerNode = JsonMapper.TOLERANT_MAPPER.readValue(stream, FileSystemResource.class);
    return (FolderServerArtifact) folderServerNode;
  }

  public static @Nullable FolderServerArtifact forResourceType(CedarResourceType resourceType) {
    return switch (resourceType) {
      case TEMPLATE -> new FolderServerTemplate();
      case ELEMENT -> new FolderServerElement();
      case FIELD -> new FolderServerField();
      case INSTANCE -> new FolderServerInstance();
      case VALUE_CONSTRAINT -> new FolderServerValueConstraint();
      default -> null;
    };
  }

  public static FolderServerArtifact forResourceType(CedarResourceType resourceType, CedarArtifactId newId, String name, @Nullable String description,
                                                     @Nullable String identifier, @Nullable ResourceVersion version,
                                                     @Nullable BiboStatus publicationStatus) {
    FolderServerArtifact r = forResourceType(resourceType);
    if (r == null) {
      throw new IllegalArgumentException("The type " + resourceType + " is not an artifact type");
    }
    r.setId(newId.getId());
    r.setType(resourceType);
    r.setName(name);
    r.setDescription(description);
    r.setIdentifier(identifier);
    if (resourceType.isVersioned()) {
      if (version == null || publicationStatus == null) {
        throw new IllegalArgumentException("The versioned artifact " + newId.getId()
            + " needs a version and a publication status");
      }
      FolderServerSchemaArtifact a = (FolderServerSchemaArtifact) r;
      a.setVersion(version.getValue());
      a.setPublicationStatus(publicationStatus.getValue());
    }
    return r;
  }
}
