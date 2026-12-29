package org.metadatacenter.server;

import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.model.folderserver.basic.FolderServerUser;

public interface UserServiceSession {

  /** One page of every user, ordered by identifier, with only the fields a user listing shows. */
  ResourcePage<FolderServerUser> findUsers(int limit, int offset);

  /**
   * One page of the users whose name contains the text, or its words in any order, ordered by name. Neither
   * case nor accents matter. The name is the stored display name, or the first and last name separated by a space.
   */
  ResourcePage<FolderServerUser> findUsersByName(String text, int limit, int offset);

  FolderServerUser getUser(CedarUserId userId);

  boolean addUserToEverybodyGroup(CedarUserId userId) throws CedarProcessingException;

  long getUserCount();
}
