package org.metadatacenter.model.folderserver.extract;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.model.AbstractCedarResourceWithDates;
import org.metadatacenter.model.folderserver.basic.FolderServerUser;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.util.json.JsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import org.jspecify.annotations.Nullable;

/**
 * A user as a listing shows it to every signed-in user. It carries an email address only where the listing read
 * one, which a search by name does for users who have the same name.
 */
public class FolderServerUserExtract extends AbstractCedarResourceWithDates {

  private static final Logger log = LoggerFactory.getLogger(FolderServerUserExtract.class);

  private String firstName;
  private String lastName;
  private @Nullable String email;

  @SuppressWarnings("NullAway.Init")
  private FolderServerUserExtract() {
  }

  public static FolderServerUserExtract fromFolderServerUser(FolderServerUser user) {
    try {
      String s = JsonMapper.STRICT_MAPPER.writeValueAsString(user);
      FolderServerUserExtract extract = JsonMapper.TOLERANT_MAPPER.readValue(s, FolderServerUserExtract.class);
      return extract;
    } catch (IOException e) {
      throw new IllegalStateException("Error while converting the user to a user extract", e);
    }
  }

  @Override
  @JsonIgnore
  public CedarUserId getResourceId() {
    return CedarUserId.build(getId());
  }

  @JsonProperty(NodeProperty.Label.FIRST_NAME)
  public String getFirstName() {
    return firstName;
  }

  @JsonProperty(NodeProperty.Label.FIRST_NAME)
  public void setFirstName(String firstName) {
    this.firstName = firstName;
  }

  @JsonProperty(NodeProperty.Label.LAST_NAME)
  public String getLastName() {
    return lastName;
  }

  @JsonProperty(NodeProperty.Label.LAST_NAME)
  public void setLastName(String lastName) {
    this.lastName = lastName;
  }

  @JsonProperty(NodeProperty.Label.EMAIL)
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable String getEmail() {
    return email;
  }

  @JsonProperty(NodeProperty.Label.EMAIL)
  public void setEmail(@Nullable String email) {
    this.email = email;
  }
}
