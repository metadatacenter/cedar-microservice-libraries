package org.metadatacenter.server;

import org.metadatacenter.id.CedarGroupId;
import org.metadatacenter.model.folderserver.basic.FolderServerGroup;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.result.BackendCallResult;
import org.metadatacenter.server.security.model.auth.CedarGroupUsers;
import org.metadatacenter.server.security.model.auth.CedarGroupUsersRequest;

import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

public interface GroupServiceSession {

  /** Every group with all of its fields. A listing served to a caller uses the paged read instead. */
  List<FolderServerGroup> findGroups();

  /** One page of every group, ordered by identifier, with only the fields a group listing shows. */
  ResourcePage<FolderServerGroup> findGroups(int limit, int offset);

  FolderServerGroup findGroupById(CedarGroupId groupId);

  VersionedResource<FolderServerGroup> findVersionedGroupById(CedarGroupId groupId);

  FolderServerGroup findGroupByName(String groupName);

  FolderServerGroup createGroup(String groupName, String groupDescription);

  /**
   * Changes the group's fields, answering null when the group does not exist.
   *
   * @throws GroupAdministrationRefusedException when the group exists and the caller may not administer it
   */
  FolderServerGroup updateGroupById(CedarGroupId groupId, Map<NodeProperty, String> updateFields);

  /**
   * Changes the group's fields under the precondition, answering null when the group does not exist.
   *
   * @throws GroupAdministrationRefusedException when the group exists and the caller may not administer it
   */
  VersionedResource<FolderServerGroup> updateGroupById(CedarGroupId groupId,
                                                        Map<NodeProperty, String> updateFields,
                                                        RevisionPrecondition precondition);

  /**
   * Deletes the group, answering false when it does not exist.
   *
   * @throws GroupAdministrationRefusedException when the group exists and the caller may not administer it
   */
  boolean deleteGroupById(CedarGroupId groupId);

  /**
   * Deletes the group under the precondition, answering false when it does not exist.
   *
   * @throws GroupAdministrationRefusedException when the group exists and the caller may not administer it
   */
  boolean deleteGroupById(CedarGroupId groupId, RevisionPrecondition precondition);

  CedarGroupUsers findGroupUsers(CedarGroupId groupId);

  VersionedGroupUsers findVersionedGroupUsers(CedarGroupId groupId);

  BackendCallResult<VersionedGroupUsers> updateGroupUsers(CedarGroupId groupId, CedarGroupUsersRequest request,
                                                          RevisionPrecondition precondition);

  /** Non-HTTP callers with explicit last-arrival intent may opt into wildcard replacement. */
  default BackendCallResult<VersionedGroupUsers> updateGroupUsers(CedarGroupId groupId,
                                                                  CedarGroupUsersRequest request) {
    return updateGroupUsers(groupId, request, RevisionPrecondition.any());
  }

  boolean userAdministersGroup(CedarGroupId groupId);

  /** Returns only this session's caller's relationships, or null if the group does not exist. */
  GroupCallerMembership findCallerMembership(CedarGroupId groupId);

  /** The groups this session's caller belongs to or administers, ordered by identifier. */
  List<CallerGroup> findCallerGroups();

  /**
   * The names of the group's administrators, or null when this session's caller may not see them. A
   * member may, and so may whoever administers the group or every group. Everyone belongs to the
   * built-in group, so belonging to that one is not enough.
   */
  @Nullable List<GroupAdministrator> findGroupAdministrators(CedarGroupId groupId);

  /**
   * Ends this session's caller's membership of the group, and nobody else's. The membership's
   * revision advances, so a replacement prepared from the earlier roster is refused and can not put
   * the caller back.
   */
  GroupDeparture leaveGroup(CedarGroupId groupId);

  long getGroupCount();
}
