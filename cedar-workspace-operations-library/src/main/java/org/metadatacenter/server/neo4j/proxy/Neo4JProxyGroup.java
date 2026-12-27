package org.metadatacenter.server.neo4j.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.id.CedarGroupId;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.model.folderserver.basic.FolderServerGroup;
import org.metadatacenter.model.folderserver.basic.FolderServerUser;
import org.metadatacenter.server.neo4j.*;
import org.metadatacenter.server.ResourcePage;
import org.metadatacenter.server.RevisionConflictException;
import org.metadatacenter.server.RevisionPrecondition;
import org.metadatacenter.server.VersionedGroupUsers;
import org.metadatacenter.server.VersionedResource;
import org.metadatacenter.server.CallerGroup;
import org.metadatacenter.server.GroupAdministrator;
import org.metadatacenter.server.GroupCallerMembership;
import org.metadatacenter.server.GroupDeparture;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.neo4j.cypher.parameter.AbstractCypherParamBuilder;
import org.metadatacenter.server.neo4j.cypher.parameter.CypherParamBuilderGroup;
import org.metadatacenter.server.neo4j.cypher.parameter.CypherParamBuilderUser;
import org.metadatacenter.server.neo4j.cypher.query.CypherQueryBuilderGroup;
import org.metadatacenter.server.neo4j.parameter.CypherParameters;
import org.metadatacenter.server.neo4j.parameter.ParameterPlaceholder;
import org.metadatacenter.server.security.model.auth.CedarGroupUser;
import org.metadatacenter.server.security.model.auth.CedarGroupUsers;
import org.metadatacenter.util.json.JsonMapper;
import org.neo4j.driver.Record;
import org.neo4j.driver.Result;
import org.neo4j.driver.Transaction;
import org.neo4j.driver.types.Node;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.jspecify.annotations.Nullable;

public class Neo4JProxyGroup extends AbstractNeo4JProxy {

  Neo4JProxyGroup(Neo4JProxies proxies, CedarConfig cedarConfig) {
    super(proxies, cedarConfig);
  }

  @Nullable FolderServerGroup createGroup(CedarGroupId groupId, String name, String description, CedarUserId ownerId,
                                @Nullable String specialGroup) {
    String cypher = CypherQueryBuilderGroup.createGroupWithAdministrator();
    CypherParameters params = CypherParamBuilderGroup.createGroup(groupId, name, description, ownerId, specialGroup);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeWriteGetOne(q, FolderServerGroup.class);
  }

  List<FolderServerGroup> findGroups() {
    String cypher = CypherQueryBuilderGroup.findGroups();
    CypherQuery q = new CypherQueryLiteral(cypher);
    return executeReadGetList(q, FolderServerGroup.class);
  }

  /** One page of every group, ordered by identifier and holding only the fields a listing shows. */
  ResourcePage<FolderServerGroup> findGroupPage(int limit, int offset) {
    CypherQueryWithParameters rows = new CypherQueryWithParameters(CypherQueryBuilderGroup.findGroupPage(),
        AbstractCypherParamBuilder.page(limit, offset));
    CypherQueryWithParameters total = new CypherQueryWithParameters(CypherQueryBuilderGroup.getTotalCount(),
        new CypherParameters());
    return executeReadGetPage(rows, total, FolderServerGroup.class, "listing groups");
  }

  @Nullable FolderServerGroup findGroupById(CedarGroupId groupId) {
    String cypher = CypherQueryBuilderGroup.getGroupById();
    CypherParameters params = CypherParamBuilderGroup.matchId(groupId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetOne(q, FolderServerGroup.class);
  }

  VersionedResource<FolderServerGroup> findVersionedGroupById(CedarGroupId groupId) {
    CypherQueryWithParameters query = new CypherQueryWithParameters(
        CypherQueryBuilderGroup.getVersionedGroupById(), CypherParamBuilderGroup.matchId(groupId));
    return executeInReadTransaction(tx -> readVersionedGroup(run(tx, query)), "reading a versioned group");
  }

  @Nullable FolderServerGroup findGroupByName(String groupName) {
    String cypher = CypherQueryBuilderGroup.getGroupByName();
    CypherParameters params = CypherParamBuilderGroup.getGroupByName(groupName);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetOne(q, FolderServerGroup.class);
  }

  @Nullable FolderServerGroup updateGroupById(CedarGroupId groupId, Map<NodeProperty, String> updateFields,
                                    CedarUserId updatedBy) {
    String cypher = CypherQueryBuilderGroup.updateGroupById(updateFields);
    CypherParameters params = CypherParamBuilderGroup.updateGroupById(groupId, updateFields, updatedBy);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeWriteGetOne(q, FolderServerGroup.class);
  }

  VersionedResource<FolderServerGroup> updateGroupById(CedarGroupId groupId,
                                                        Map<NodeProperty, String> updateFields,
                                                        CedarUserId updatedBy,
                                                        RevisionPrecondition precondition) {
    return executeInWriteTransaction(tx -> {
      CypherParameters params = CypherParamBuilderGroup.updateGroupById(groupId, updateFields, updatedBy);
      Result locked = run(tx, new CypherQueryWithParameters(
          CypherQueryBuilderGroup.lockGroupRevision(), CypherParamBuilderGroup.matchId(groupId)));
      OptionalLong lockedRevision = readLockedRevision(locked);
      if (lockedRevision.isEmpty()) {
        return null;
      }
      long currentRevision = lockedRevision.getAsLong();
      if (!precondition.matches(currentRevision)) {
        throw new RevisionConflictException(currentRevision);
      }
      return readVersionedGroup(run(tx, new CypherQueryWithParameters(
          CypherQueryBuilderGroup.updateGroupById(updateFields), params)));
    }, "updating a versioned group");
  }

  boolean deleteGroupById(CedarGroupId groupId) {
    return deleteGroupById(groupId, RevisionPrecondition.any());
  }

  boolean deleteGroupById(CedarGroupId groupId, RevisionPrecondition precondition) {
    return executeInWriteTransaction(tx -> {
      CypherQueryWithParameters lock = new CypherQueryWithParameters(
          CypherQueryBuilderGroup.lockGroupRevision(), CypherParamBuilderGroup.matchId(groupId));
      Result locked = run(tx, lock);
      OptionalLong lockedRevision = readLockedRevision(locked);
      if (lockedRevision.isEmpty()) {
        return false;
      }
      long currentRevision = lockedRevision.getAsLong();
      if (!precondition.matches(currentRevision)) {
        throw new RevisionConflictException(currentRevision);
      }
      CypherQueryWithParameters delete = new CypherQueryWithParameters(
          CypherQueryBuilderGroup.deleteGroupById(), CypherParamBuilderGroup.matchId(groupId));
      return run(tx, delete).hasNext();
    }, "deleting a versioned group");
  }

  VersionedGroupUsers findVersionedGroupUsers(CedarGroupId groupId) {
    CypherQueryWithParameters query = new CypherQueryWithParameters(
        CypherQueryBuilderGroup.getVersionedGroupUsers(), CypherParamBuilderGroup.matchId(groupId));
    return executeInReadTransaction(tx -> readVersionedGroupUsers(run(tx, query)),
        "reading versioned group users");
  }

  GroupCallerMembership findCallerMembership(CedarGroupId groupId, CedarUserId callerId) {
    CypherQueryWithParameters query = new CypherQueryWithParameters(
        CypherQueryBuilderGroup.getCallerMembership(), groupAndUser(groupId, callerId));
    return executeInReadTransaction(tx -> readCallerMembership(run(tx, query)),
        "reading the caller's group membership");
  }

  private static CypherParameters groupAndUser(CedarGroupId groupId, CedarUserId userId) {
    CypherParameters params = CypherParamBuilderGroup.matchId(groupId);
    params.put(ParameterPlaceholder.USER_ID, userId);
    return params;
  }

  private static @Nullable GroupCallerMembership readCallerMembership(Result result) {
    if (!result.hasNext()) {
      return null;
    }
    Record record = result.next();
    return new GroupCallerMembership(record.get("member").asBoolean(), record.get("administrator").asBoolean());
  }

  List<GroupAdministrator> findGroupAdministrators(CedarGroupId groupId) {
    CypherQueryWithParameters query = new CypherQueryWithParameters(
        CypherQueryBuilderGroup.getGroupAdministrators(), CypherParamBuilderGroup.matchId(groupId));
    return executeInReadTransaction(tx -> run(tx, query).list(record -> new GroupAdministrator(
        record.get("firstName").asString(null), record.get("lastName").asString(null))),
        "listing a group's administrators");
  }

  /**
   * Ends the caller's membership. The group is locked before the caller's relationships are read, so
   * one who is made an administrator meanwhile is not left administering a group they left.
   */
  GroupDeparture leaveGroup(CedarGroupId groupId, CedarUserId callerId) {
    return executeInWriteTransaction(tx -> {
      Result locked = run(tx, new CypherQueryWithParameters(
          CypherQueryBuilderGroup.lockGroupMembership(), CypherParamBuilderGroup.matchId(groupId)));
      if (!locked.hasNext()) {
        return GroupDeparture.NO_SUCH_GROUP;
      }
      locked.consume();
      CypherParameters params = groupAndUser(groupId, callerId);
      GroupCallerMembership membership = readCallerMembership(run(tx, new CypherQueryWithParameters(
          CypherQueryBuilderGroup.getCallerMembership(), params)));
      if (membership == null || !membership.member() && !membership.administrator()) {
        return GroupDeparture.NOT_A_MEMBER;
      }
      if (membership.administrator()) {
        return GroupDeparture.ADMINISTRATOR;
      }
      run(tx, new CypherQueryWithParameters(CypherQueryBuilderGroup.endMembership(), params)).consume();
      return GroupDeparture.LEFT;
    }, "leaving a group");
  }

  List<CallerGroup> findCallerGroups(CedarUserId callerId) {
    CypherQueryWithParameters query = new CypherQueryWithParameters(
        CypherQueryBuilderGroup.getCallerGroups(), CypherParamBuilderUser.matchUserId(callerId));
    return executeInReadTransaction(tx -> run(tx, query).list(record -> new CallerGroup(
        record.get("id").asString(), record.get("member").asBoolean(), record.get("administrator").asBoolean())),
        "listing the caller's groups");
  }

  /**
   * Locks the membership aggregate, checks the caller's validator, and replaces both relation
   * families in the same transaction. The returned representation is read from the result rows of
   * that replacement, so its body and revision cannot be taken from different commits.
   */
  VersionedGroupUsers replaceGroupUsers(CedarGroupId groupId, CedarGroupUsers requested,
                                        RevisionPrecondition precondition) {
    List<String> userIds = new ArrayList<>();
    List<String> administratorIds = new ArrayList<>();
    List<String> memberIds = new ArrayList<>();
    for (CedarGroupUser user : requested.getUsers()) {
      String userId = user.getUser().getId();
      userIds.add(userId);
      if (user.isAdministrator()) {
        administratorIds.add(userId);
      }
      if (user.isMember()) {
        memberIds.add(userId);
      }
    }

    return executeInWriteTransaction(tx -> {
      CypherQueryWithParameters lock = new CypherQueryWithParameters(
          CypherQueryBuilderGroup.lockGroupMembership(), CypherParamBuilderGroup.matchId(groupId));
      Result lockResult = run(tx, lock);
      if (!lockResult.hasNext()) {
        return null;
      }
      long currentRevision = lockResult.next().get("revision").asLong();
      if (!precondition.matches(currentRevision)) {
        throw new RevisionConflictException(currentRevision);
      }

      CypherQueryWithParameters replace = new CypherQueryWithParameters(
          CypherQueryBuilderGroup.replaceGroupUsers(),
          CypherParamBuilderGroup.replaceGroupUsers(groupId, userIds, administratorIds, memberIds, currentRevision));
      return readVersionedGroupUsers(run(tx, replace));
    }, "replacing versioned group users");
  }

  private Result run(Transaction tx, CypherQueryWithParameters query) {
    return tx.run(query.getRunnableQuery(), query.getParameterMap());
  }

  private @Nullable VersionedResource<FolderServerGroup> readVersionedGroup(Result result) {
    if (!result.hasNext()) {
      return null;
    }
    Record record = result.next();
    Node node = record.get("resource").asNode();
    JsonNode json = JsonMapper.STRICT_MAPPER.valueToTree(node.asMap());
    return new VersionedResource<>(buildClass(json, FolderServerGroup.class), record.get("revision").asLong());
  }

  private @Nullable VersionedGroupUsers readVersionedGroupUsers(Result result) {
    CedarGroupUsers groupUsers = new CedarGroupUsers();
    long revision = -1;
    while (result.hasNext()) {
      Record record = result.next();
      revision = record.get("revision").asLong();
      if (!record.get("user").isNull()) {
        Node node = record.get("user").asNode();
        JsonNode json = JsonMapper.STRICT_MAPPER.valueToTree(node.asMap());
        FolderServerUser user = requireClass(json, FolderServerUser.class);
        groupUsers.addUser(new CedarGroupUser(user.buildExtract(),
            record.get("administrator").asBoolean(), record.get("member").asBoolean()));
      }
    }
    return revision < 0 ? null : new VersionedGroupUsers(groupUsers, revision);
  }

  @Nullable FolderServerGroup findGroupBySpecialValue(String specialGroupName) {
    String cypher = CypherQueryBuilderGroup.getGroupBySpecialValue();
    CypherParameters params = CypherParamBuilderGroup.getGroupBySpecialValue(specialGroupName);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetOne(q, FolderServerGroup.class);
  }

  public List<FolderServerGroup> findGroupsOfMemberUser(CedarUserId userId) {
    String cypher = CypherQueryBuilderGroup.getGroupsByMemberUserId();
    CypherParameters params = CypherParamBuilderUser.matchUserId(userId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetList(q, FolderServerGroup.class);
  }

  public List<FolderServerGroup> findGroupsOfAdministratorUser(CedarUserId userId) {
    String cypher = CypherQueryBuilderGroup.getGroupsByAdministratorUserId();
    CypherParameters params = CypherParamBuilderUser.matchUserId(userId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetList(q, FolderServerGroup.class);
  }

  public @Nullable FolderServerGroup getEverybodyGroup() {
    return findGroupBySpecialValue(Neo4JFieldValues.SPECIAL_GROUP_EVERYBODY);
  }

  public long getGroupCount() {
    String cypher = CypherQueryBuilderGroup.getTotalCount();
    CypherParameters params = new CypherParameters();
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetLong(q);
  }

}
