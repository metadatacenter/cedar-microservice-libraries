package org.metadatacenter.server.neo4j.proxy;

import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.error.CedarErrorType;
import org.metadatacenter.id.CedarGroupId;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FolderServerGroup;
import org.metadatacenter.server.CallerGroup;
import org.metadatacenter.server.GroupAdministrationRefusedException;
import org.metadatacenter.server.GroupServiceSession;
import org.metadatacenter.server.GroupAdministrator;
import org.metadatacenter.server.GroupCallerMembership;
import org.metadatacenter.server.GroupDeparture;
import org.metadatacenter.server.ResourcePage;
import org.metadatacenter.server.RevisionPrecondition;
import org.metadatacenter.server.VersionedGroupUsers;
import org.metadatacenter.server.VersionedResource;
import org.metadatacenter.server.neo4j.AbstractNeo4JUserSession;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.result.BackendCallResult;
import org.metadatacenter.server.security.model.auth.CedarGroupUser;
import org.metadatacenter.server.security.model.auth.CedarGroupUsers;
import org.metadatacenter.server.security.model.auth.CedarGroupUsersRequest;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.security.model.user.CedarUser;

import java.util.*;
import org.jspecify.annotations.Nullable;

public class Neo4JUserSessionGroupService extends AbstractNeo4JUserSession implements GroupServiceSession {

  private Neo4JUserSessionGroupService(CedarConfig cedarConfig, Neo4JProxies proxies, @Nullable CedarUser cu,
                                       @Nullable String globalRequestId, @Nullable String localRequestId) {
    super(cedarConfig, proxies, cu, globalRequestId, localRequestId);
  }

  public static GroupServiceSession get(CedarConfig cedarConfig, Neo4JProxies proxies, @Nullable CedarUser cedarUser,
                                        @Nullable String globalRequestId,
                                        @Nullable String localRequestId) {
    return new Neo4JUserSessionGroupService(cedarConfig, proxies, cedarUser, globalRequestId, localRequestId);
  }

  @Override
  public List<FolderServerGroup> findGroups() {
    return proxies.group().findGroups();
  }

  @Override
  public ResourcePage<FolderServerGroup> findGroups(int limit, int offset) {
    return proxies.group().findGroupPage(limit, offset);
  }

  @Override
  public @Nullable FolderServerGroup findGroupById(CedarGroupId groupId) {
    return proxies.group().findGroupById(groupId);
  }

  @Override
  public @Nullable FolderServerGroup findGroupByName(String groupName) {
    return proxies.group().findGroupByName(groupName);
  }

  @Override
  public VersionedResource<FolderServerGroup> findVersionedGroupById(CedarGroupId groupId) {
    return proxies.group().findVersionedGroupById(groupId);
  }

  @Override
  public @Nullable FolderServerGroup createGroup(String groupName, String groupDescription) {
    String gid = linkedDataUtil.buildNewLinkedDataId(CedarResourceType.GROUP);
    CedarGroupId groupId = null;
    groupId = CedarGroupId.build(gid);
    return proxies.group().createGroup(groupId, groupName, groupDescription, cu.getResourceId(), null);
  }

  @Override
  public @Nullable FolderServerGroup updateGroupById(CedarGroupId groupId, Map<NodeProperty, String> updateFields) {
    if (!requireAdministration(groupId)) {
      return null;
    }
    return proxies.group().updateGroupById(groupId, updateFields, cu.getResourceId());
  }

  @Override
  public @Nullable VersionedResource<FolderServerGroup> updateGroupById(CedarGroupId groupId,
                                                               Map<NodeProperty, String> updateFields,
                                                               RevisionPrecondition precondition) {
    if (!requireAdministration(groupId)) {
      return null;
    }
    return proxies.group().updateGroupById(groupId, updateFields, cu.getResourceId(), precondition);
  }

  @Override
  public boolean deleteGroupById(CedarGroupId groupId) {
    if (!requireAdministration(groupId)) {
      return false;
    }
    return proxies.group().deleteGroupById(groupId);
  }

  @Override
  public boolean deleteGroupById(CedarGroupId groupId, RevisionPrecondition precondition) {
    if (!requireAdministration(groupId)) {
      return false;
    }
    return proxies.group().deleteGroupById(groupId, precondition);
  }

  @Override
  public BackendCallResult<VersionedGroupUsers> updateGroupUsers(CedarGroupId groupId, CedarGroupUsersRequest request,
                                                                 RevisionPrecondition precondition) {

    GroupUsersRequestValidator gurv = new GroupUsersRequestValidator(this, groupId, request);
    BackendCallResult<VersionedGroupUsers> bcr = gurv.getCallResult();
    if (bcr.isError()) {
      return bcr;
    } else {
      CedarGroupUsers newGroupUsers = gurv.getUsers();
      VersionedGroupUsers updated = proxies.group().replaceGroupUsers(groupId, newGroupUsers, precondition);
      if (updated == null) {
        BackendCallResult failure = new BackendCallResult();
        failure.addError(CedarErrorType.SERVER_ERROR)
            .errorKey(CedarErrorKey.GROUP_USERS_NOT_UPDATED)
            .message("The group members could not be updated")
            .parameter("groupId", groupId);
        return failure;
      }
      bcr.setPayload(updated);
      return bcr;
    }
  }

  @Override
  public @Nullable CedarGroupUsers findGroupUsers(CedarGroupId groupId) {
    VersionedGroupUsers versioned = findVersionedGroupUsers(groupId);
    return versioned == null ? null : versioned.content();
  }

  @Override
  public VersionedGroupUsers findVersionedGroupUsers(CedarGroupId groupId) {
    return proxies.group().findVersionedGroupUsers(groupId);
  }

  /**
   * Whether a user node exists for this id. GroupUsersRequestValidator needs it to refuse a
   * membership request naming a user the graph does not hold: the relation queries match on id, so an
   * unknown user would otherwise be skipped without a word and the request still reported as applied.
   */
  public boolean userExists(CedarUserId userId) {
    return proxies.user().findUserById(userId) != null;
  }

  /**
   * The session-layer backstop for the HTTP administrator check, so that a caller without authority
   * over a group changes nothing whichever layer it reaches. Answers true when the caller may
   * administer the group, and false when the group does not exist, which the write methods report as
   * nothing found. Raises a {@link GroupAdministrationRefusedException} when the group exists and the
   * caller may not administer it, so that a refusal reads as one rather than as a missing group.
   */
  private boolean requireAdministration(CedarGroupId groupId) {
    if (userCanAdministerGroup(groupId)) {
      return true;
    }
    if (proxies.group().findGroupById(groupId) == null) {
      return false;
    }
    throw new GroupAdministrationRefusedException(groupId);
  }

  /**
   * Whether the current user may administer this group: either they administer it directly, or they
   * hold the privileged override (built-in admin). This is the authority the HTTP layer already checks
   * inline in GroupsResource; enforcing it here too closes the gap for any non-HTTP caller.
   */
  public boolean userCanAdministerGroup(CedarGroupId groupId) {
    return userAdministersGroup(groupId) || cu.has(CedarPermission.UPDATE_NOT_ADMINISTERED_GROUP);
  }

  @Override
  public boolean userAdministersGroup(CedarGroupId groupId) {
    CedarGroupUsers groupUsers = findGroupUsers(groupId);
    if (groupUsers != null) {
      String currentUserId = cu.getId();
      for (CedarGroupUser user : groupUsers.getUsers()) {
        if (currentUserId.equals(user.getUser().getId()) && user.isAdministrator()) {
          return true;
        }
      }
    }
    return false;
  }

  @Override
  public long getGroupCount() {
    return proxies.group().getGroupCount();
  }

  @Override
  public GroupCallerMembership findCallerMembership(CedarGroupId groupId) {
    return proxies.group().findCallerMembership(groupId, cu.getResourceId());
  }

  @Override
  public List<CallerGroup> findCallerGroups() {
    return proxies.group().findCallerGroups(cu.getResourceId());
  }

  @Override
  public @Nullable List<GroupAdministrator> findGroupAdministrators(CedarGroupId groupId) {
    FolderServerGroup group = findGroupById(groupId);
    if (group == null) {
      return null;
    }
    GroupCallerMembership caller = findCallerMembership(groupId);
    boolean belongs = caller != null && caller.member() && group.getSpecialGroup() == null;
    if (!belongs && !userCanAdministerGroup(groupId)) {
      return null;
    }
    return proxies.group().findGroupAdministrators(groupId);
  }

  @Override
  public GroupDeparture leaveGroup(CedarGroupId groupId) {
    FolderServerGroup group = findGroupById(groupId);
    if (group == null) {
      return GroupDeparture.NO_SUCH_GROUP;
    }
    return group.getSpecialGroup() == null
        ? proxies.group().leaveGroup(groupId, cu.getResourceId())
        : GroupDeparture.BUILT_IN;
  }
}
