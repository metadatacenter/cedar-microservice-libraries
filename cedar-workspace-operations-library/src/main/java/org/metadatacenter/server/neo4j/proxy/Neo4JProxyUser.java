package org.metadatacenter.server.neo4j.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.error.CedarErrorType;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.id.CedarGroupId;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.model.folderserver.basic.FolderServerUser;
import org.metadatacenter.server.ResourcePage;
import org.metadatacenter.server.neo4j.CypherQuery;
import org.metadatacenter.server.neo4j.CypherQueryLiteral;
import org.metadatacenter.server.neo4j.CypherQueryWithParameters;
import org.metadatacenter.server.neo4j.cypher.parameter.AbstractCypherParamBuilder;
import org.metadatacenter.server.neo4j.cypher.parameter.CypherParamBuilderUser;
import org.metadatacenter.server.neo4j.cypher.query.CypherQueryBuilderUser;
import org.metadatacenter.server.neo4j.parameter.CypherParameters;
import org.metadatacenter.server.result.BackendCallError;
import org.metadatacenter.server.result.BackendCallResult;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.security.model.user.CedarUserApiKey;
import org.metadatacenter.server.security.model.user.CedarUserApiKeyMap;
import org.metadatacenter.server.security.model.user.CedarUserRole;
import org.metadatacenter.server.security.model.user.CedarUserUIPreferences;
import org.metadatacenter.server.user.UserServiceUtil;
import org.metadatacenter.util.json.JsonMapper;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

public class Neo4JProxyUser extends AbstractNeo4JProxy {

  Neo4JProxyUser(Neo4JProxies proxies, CedarConfig cedarConfig) {
    super(proxies, cedarConfig);
  }

  public @Nullable FolderServerUser createUser(CedarUser user) {
    String cypher = CypherQueryBuilderUser.createUser();
    CypherParameters params = null;
    try {
      params = CypherParamBuilderUser.createUser(user, cedarConfig);
    } catch (CedarProcessingException e) {
      log.error("Error while assembling create user parameters", e);
    }
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeWriteGetOne(q, FolderServerUser.class);
  }

  boolean addUserToGroup(CedarUserId userId, CedarGroupId groupId) {
    String cypher = CypherQueryBuilderUser.addUserToGroup();
    CypherParameters params = AbstractCypherParamBuilder.matchUserAndGroup(userId, groupId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeWrite(q, "adding user to group");
  }

  public List<FolderServerUser> findUsers() {
    String cypher = CypherQueryBuilderUser.findUsers();
    CypherQuery q = new CypherQueryLiteral(cypher);
    return executeReadGetList(q, FolderServerUser.class);
  }

  /** One page of every user, ordered by identifier and holding only the fields a listing shows. */
  ResourcePage<FolderServerUser> findUserPage(int limit, int offset) {
    CypherQueryWithParameters rows = new CypherQueryWithParameters(CypherQueryBuilderUser.findUserPage(),
        AbstractCypherParamBuilder.page(limit, offset));
    CypherQueryWithParameters total = new CypherQueryWithParameters(CypherQueryBuilderUser.getTotalCount(),
        new CypherParameters());
    return executeReadGetPage(rows, total, FolderServerUser.class, "listing users");
  }

  /**
   * One page of the users whose name contains the text, or its words in any order, ordered by name. Neither case
   * nor accents matter.
   */
  ResourcePage<FolderServerUser> findUserPageByName(String text, int limit, int offset) {
    CypherQueryWithParameters rows = new CypherQueryWithParameters(CypherQueryBuilderUser.findUserPageByName(),
        CypherParamBuilderUser.findUserPageByName(text, limit, offset));
    CypherQueryWithParameters total = new CypherQueryWithParameters(CypherQueryBuilderUser.getCountByName(),
        CypherParamBuilderUser.getCountByName(text));
    return executeReadGetPage(rows, total, FolderServerUser.class, "searching users by name");
  }

  public @Nullable FolderServerUser findUserById(CedarUserId userId) {
    String cypher = CypherQueryBuilderUser.getUserById();
    CypherParameters params = CypherParamBuilderUser.getUserById(userId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetOne(q, FolderServerUser.class);
  }

  public BackendCallResult<CedarUser> setHomeFolderId(CedarUserId userId, String homeFolderId) {
    CypherQuery query = new CypherQueryWithParameters(CypherQueryBuilderUser.setUserHomeFolderId(),
        CypherParamBuilderUser.setUserHomeFolderId(userId, homeFolderId));
    return executeUserPropertyWrite(userId, query);
  }

  public BackendCallResult<CedarUser> replaceRolesAndPermissions(CedarUserId userId, List<CedarUserRole> roles,
                                                                 List<String> permissions) {
    CypherQuery query = new CypherQueryWithParameters(CypherQueryBuilderUser.replaceUserRolesAndPermissions(),
        CypherParamBuilderUser.replaceUserRolesAndPermissions(userId, roles, permissions));
    return executeUserPropertyWrite(userId, query);
  }

  public BackendCallResult<CedarUser> replaceUiPreferences(CedarUserId userId,
                                                            CedarUserUIPreferences uiPreferences) {
    CypherParameters params;
    try {
      params = CypherParamBuilderUser.updateUserProfile(userId, uiPreferences);
    } catch (CedarProcessingException e) {
      BackendCallResult<CedarUser> result = new BackendCallResult<>();
      result.addError(CedarErrorType.SERVER_ERROR)
          .sourceException(e)
          .message("There was an error while updating the user preferences")
          .parameter("id", userId.getId());
      return result;
    }
    CypherQuery query = new CypherQueryWithParameters(CypherQueryBuilderUser.updateUserProfile(), params);
    return executeUserPropertyWrite(userId, query);
  }

  private BackendCallResult<CedarUser> executeUserPropertyWrite(CedarUserId userId, CypherQuery query) {
    BackendCallResult<CedarUser> result = new BackendCallResult<>();
    FolderServerUser updatedUser = executeWriteGetOne(query, FolderServerUser.class);
    if (updatedUser == null) {
      result.addError(CedarErrorType.NOT_FOUND)
          .message("The user can not be found by id")
          .parameter("id", userId.getId());
      return result;
    }
    result.setPayload(updatedUser.buildUser());
    return result;
  }

  public @Nullable FolderServerUser findUserByApiKey(String apiKey) {
    String cypher = CypherQueryBuilderUser.getUserByApiKey();
    CypherParameters params = CypherParamBuilderUser.getUserByApiKey(apiKey);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetOne(q, FolderServerUser.class);
  }

  public @Nullable BackendCallResult<CedarUser> patchUser(CedarUserId userId, JsonNode modifications) {
    BackendCallResult<CedarUser> result = new BackendCallResult<>();
    Map<String, Object> modificationsMap = JsonMapper.STRICT_MAPPER.convertValue(modifications, Map.class);
    ProfilePatchOutcome outcome = executeInWriteTransaction(tx -> {
      CypherQuery lockAndRead = new CypherQueryWithParameters(
          CypherQueryBuilderUser.lockAndReadUserProfile(), CypherParamBuilderUser.getUserById(userId));
      FolderServerUser current = runInTransactionGetOne(tx, lockAndRead, FolderServerUser.class);
      if (current == null) {
        return ProfilePatchOutcome.userNotFound();
      }

      CedarUser modifiedUser = UserServiceUtil.validateModifications(current.buildUser(), modificationsMap);
      if (modifiedUser == null) {
        return ProfilePatchOutcome.invalid();
      }

      CypherQuery write;
      try {
        write = new CypherQueryWithParameters(CypherQueryBuilderUser.updateUserProfile(),
            CypherParamBuilderUser.updateUserProfile(userId, modifiedUser.getUiPreferences()));
      } catch (CedarProcessingException e) {
        return ProfilePatchOutcome.serverError(e);
      }
      return ProfilePatchOutcome.written(runInTransactionGetOne(tx, write, FolderServerUser.class));
    }, "updating a user profile");

    return outcome.into(result, userId, modifications);
  }

  private record ProfilePatchOutcome(@Nullable FolderServerUser written, @Nullable CedarErrorType errorType, @Nullable String message,
                                     @Nullable Exception sourceException) {

    static ProfilePatchOutcome written(@Nullable FolderServerUser user) {
      return new ProfilePatchOutcome(user, null, null, null);
    }

    static ProfilePatchOutcome userNotFound() {
      return new ProfilePatchOutcome(null, CedarErrorType.NOT_FOUND, "The user can not be found by id", null);
    }

    static ProfilePatchOutcome invalid() {
      return new ProfilePatchOutcome(null, CedarErrorType.INVALID_ARGUMENT,
          "The requested modifications are invalid", null);
    }

    static ProfilePatchOutcome serverError(Exception e) {
      return new ProfilePatchOutcome(null, CedarErrorType.SERVER_ERROR,
          "There was an error while updating the user profile", e);
    }

    @Nullable BackendCallResult<CedarUser> into(BackendCallResult<CedarUser> result, CedarUserId userId,
                                      JsonNode modifications) {
      if (errorType != null) {
        BackendCallError error = result.addError(errorType).message(message).parameter("id", userId.getId());
        if (errorType == CedarErrorType.INVALID_ARGUMENT) {
          error.parameter("modifications", modifications);
        }
        if (sourceException != null) {
          error.sourceException(sourceException);
        }
        return result;
      }
      if (written == null) {
        return userNotFound().into(result, userId, modifications);
      }
      result.setPayload(written.buildUser());
      return result;
    }
  }

  /**
   * Adds an API key, refusing once the user holds {@code maxApiKeys}.
   */
  public @Nullable BackendCallResult<CedarUser> addApiKey(CedarUserId userId, CedarUserApiKey newApiKey, int maxApiKeys) {
    return changeApiKeys(userId, "adding an API key", keys -> {
      if (keys.size() >= maxApiKeys) {
        return refusal("You may have at most " + maxApiKeys + " API keys. Delete one before creating another.");
      }
      keys.add(newApiKey);
      return null;
    });
  }

  /**
   * Replaces one key's value, leaving its description, service name and enabled flag as they are. The
   * key count does not change, so this always applies.
   */
  public @Nullable BackendCallResult<CedarUser> regenerateApiKey(CedarUserId userId, String keyId, String newKeyValue,
                                                       OffsetDateTime newCreationDate) {
    return changeApiKeys(userId, "regenerating an API key", keys -> {
      CedarUserApiKey target = findById(keys, keyId);
      if (target == null) {
        return notFound();
      }
      target.setKey(newKeyValue);
      target.setCreationDate(newCreationDate);
      return null;
    });
  }

  /**
   * Removes an API key, refusing only when it is the user's last enabled one. A disabled key is not
   * the account's working key, so removing it cannot leave the account without one.
   */
  public @Nullable BackendCallResult<CedarUser> deleteApiKey(CedarUserId userId, String keyId) {
    return changeApiKeys(userId, "deleting an API key", keys -> {
      CedarUserApiKey target = findById(keys, keyId);
      if (target == null) {
        return notFound();
      }
      if (target.isEnabled()) {
        long remainingEnabled = keys.stream().filter(k -> k != target && k.isEnabled()).count();
        if (remainingEnabled < 1) {
          return refusal("You must keep at least one active API key. Regenerate this key instead of deleting it.");
        }
      }
      keys.remove(target);
      return null;
    });
  }

  /**
   * Applies a change to a user's API keys inside one write transaction, so the keys the change is
   * computed from are the keys it is written over, and writes back only the key properties.
   * <p>
   * Both halves matter. Reading the user at request time and writing it back later let a second
   * request land in between, which is how a revoked key returned and a freshly issued one was lost
   * despite the caller being handed it. Writing through the general user update on top of that
   * reverted every other field of the node to its state at that earlier read.
   */
  private BackendCallResult<CedarUser> changeApiKeys(CedarUserId userId, String eventDescription,
                                                     ApiKeyChange change) {
    BackendCallResult<CedarUser> result = new BackendCallResult<>();

    // Computed inside the transaction and translated afterwards: the driver may retry the work after
    // a transient failure, and errors recorded on the result would then accumulate across attempts.
    ApiKeyOutcome outcome = executeInWriteTransaction(tx -> {
      CypherQuery lockAndRead = new CypherQueryWithParameters(
          CypherQueryBuilderUser.touchAndReadUser(), CypherParamBuilderUser.touchUser(userId));
      FolderServerUser current = runInTransactionGetOne(tx, lockAndRead, FolderServerUser.class);
      if (current == null) {
        return ApiKeyOutcome.userNotFound();
      }

      if (hasUnreadableApiKeyMap(current)) {
        // Writing here would derive the whole key set from a record whose metadata map could not be
        // read, and updateUserApiKeys SETs both stored properties from it, overwriting the corrupted
        // record with metadata-free recovered entries. Fail instead, leaving it for an operator to repair.
        return ApiKeyOutcome.serverError(new CedarProcessingException(
            "The stored API key map for this user could not be read; refusing to rewrite the key set"));
      }

      List<CedarUserApiKey> keys = new ArrayList<>(current.buildUser().getApiKeys());
      ApiKeyOutcome refused = change.apply(keys);
      if (refused != null) {
        return refused;
      }

      CypherQuery write;
      try {
        write = new CypherQueryWithParameters(CypherQueryBuilderUser.updateUserApiKeys(),
            CypherParamBuilderUser.updateUserApiKeys(userId, keys));
      } catch (CedarProcessingException e) {
        return ApiKeyOutcome.serverError(e);
      }
      return ApiKeyOutcome.written(runInTransactionGetOne(tx, write, FolderServerUser.class));
    }, eventDescription);

    return outcome.into(result, userId);
  }

  /**
   * Whether the user's stored key map failed to parse. Such a record loses all key metadata (ids,
   * descriptions and disabled flags) even though its secrets are recovered for reading and still
   * authenticate, so it must not be used as the basis of a write.
   */
  static boolean hasUnreadableApiKeyMap(FolderServerUser user) {
    CedarUserApiKeyMap map = user.getApiKeyMap();
    return map != null && map.isUnreadable();
  }

  private static @Nullable CedarUserApiKey findById(List<CedarUserApiKey> keys, String keyId) {
    for (CedarUserApiKey k : keys) {
      if (k.getId() != null && k.getId().equals(keyId)) {
        return k;
      }
    }
    return null;
  }

  private static ApiKeyOutcome refusal(String message) {
    return ApiKeyOutcome.refused(CedarErrorType.INVALID_ARGUMENT, CedarErrorKey.INVALID_INPUT, message);
  }

  private static ApiKeyOutcome notFound() {
    // Keep the supplied identifier out of the stable client-facing message.
    return ApiKeyOutcome.refused(CedarErrorType.NOT_FOUND, CedarErrorKey.INVALID_INPUT, "API key not found.");
  }

  /** A change applied to the key list read inside the transaction; null means it was applied. */
  @FunctionalInterface
  private interface ApiKeyChange {
    /** The refusal of the change, or null when the change is made. */
    @Nullable ApiKeyOutcome apply(List<CedarUserApiKey> keys);
  }

  /** What the transaction produced: the written user, or the reason nothing was written. */
  private record ApiKeyOutcome(@Nullable FolderServerUser written, @Nullable CedarErrorType errorType, @Nullable CedarErrorKey errorKey,
                               @Nullable String message, @Nullable Exception sourceException) {

    static ApiKeyOutcome written(@Nullable FolderServerUser user) {
      return new ApiKeyOutcome(user, null, null, null, null);
    }

    static ApiKeyOutcome refused(CedarErrorType type, CedarErrorKey key, String message) {
      return new ApiKeyOutcome(null, type, key, message, null);
    }

    static ApiKeyOutcome userNotFound() {
      return refused(CedarErrorType.NOT_FOUND, CedarErrorKey.USER_NOT_FOUND, "The user can not be found by id");
    }

    static ApiKeyOutcome serverError(Exception e) {
      return new ApiKeyOutcome(null, CedarErrorType.SERVER_ERROR, null,
          "There was an error while updating the API keys", e);
    }

    BackendCallResult<CedarUser> into(BackendCallResult<CedarUser> result, CedarUserId userId) {
      if (errorType != null) {
        BackendCallError error = result.addError(errorType).message(message).parameter("id", userId.getId());
        if (errorKey != null) {
          error.errorKey(errorKey);
        }
        if (sourceException != null) {
          error.sourceException(sourceException);
        }
        return result;
      }
      if (written == null) {
        // The user vanished between the read and the write inside this transaction.
        return userNotFound().into(result, userId);
      }
      result.setPayload(written.buildUser());
      return result;
    }
  }

  public boolean userExists(CedarUserId userId) {
    String cypher = CypherQueryBuilderUser.userExists();
    CypherParameters params = CypherParamBuilderUser.getUserById(userId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetBoolean(q);
  }

  public long getUserCount() {
    String cypher = CypherQueryBuilderUser.getTotalCount();
    CypherParameters params = new CypherParameters();
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetLong(q);
  }
}
