package org.metadatacenter.model.folderserver.currentuserpermissions;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.security.model.auth.CurrentUserResourcePermissions;
import org.metadatacenter.server.security.model.auth.FilesystemResourceWithCurrentUserPermissions;
import org.metadatacenter.util.json.JsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import org.jspecify.annotations.Nullable;

@JsonTypeInfo(
    use = JsonTypeInfo.Id.NAME,
    include = JsonTypeInfo.As.EXISTING_PROPERTY,
    property = "resourceType")
@JsonSubTypes({
    @JsonSubTypes.Type(value = FolderServerFolderCurrentUserReport.class, name = CedarResourceType.Types.FOLDER),
    @JsonSubTypes.Type(value = FolderServerFieldCurrentUserReport.class, name = CedarResourceType.Types.FIELD),
    @JsonSubTypes.Type(value = FolderServerElementCurrentUserReport.class, name = CedarResourceType.Types.ELEMENT),
    @JsonSubTypes.Type(value = FolderServerTemplateCurrentUserReport.class, name = CedarResourceType.Types.TEMPLATE),
    @JsonSubTypes.Type(value = FolderServerInstanceCurrentUserReport.class, name = CedarResourceType.Types.INSTANCE),
    @JsonSubTypes.Type(value = FolderServerValueConstraintCurrentUserReport.class,
        name = CedarResourceType.Types.VALUE_CONSTRAINT)
})
public abstract class FolderServerResourceCurrentUserReport extends FileSystemResource implements FilesystemResourceWithCurrentUserPermissions {

  private static final Logger log = LoggerFactory.getLogger(FolderServerResourceCurrentUserReport.class);

  private CurrentUserResourcePermissions currentUserPermissions = new CurrentUserResourcePermissions();

  public FolderServerResourceCurrentUserReport(CedarResourceType resourceType) {
    super(resourceType);
  }

  public static FolderServerResourceCurrentUserReport fromResource(FileSystemResource resource) {
    try {
      String s = JsonMapper.STRICT_MAPPER.writeValueAsString(resource);
      return JsonMapper.TOLERANT_MAPPER.readValue(s, FolderServerResourceCurrentUserReport.class);
    } catch (IOException e) {
      throw new IllegalStateException("Error while converting the file system resource to a current-user report", e);
    }
  }

  @JsonProperty(NodeProperty.OnTheFly.CURRENT_USER_PERMISSIONS)
  public CurrentUserResourcePermissions getCurrentUserPermissions() {
    return currentUserPermissions;
  }

}
