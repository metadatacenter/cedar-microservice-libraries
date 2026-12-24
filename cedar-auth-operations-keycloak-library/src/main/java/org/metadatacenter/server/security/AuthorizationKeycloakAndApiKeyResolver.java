package org.metadatacenter.server.security;

import org.metadatacenter.server.security.KeycloakTokenVerifier;
import org.metadatacenter.exception.security.*;
import org.metadatacenter.server.jsonld.LinkedDataUtil;
import org.metadatacenter.server.security.model.AuthRequest;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.security.model.user.CedarUserAuthSource;

import java.io.IOException;

public class AuthorizationKeycloakAndApiKeyResolver implements IAuthorizationResolver {

  // Holds the realm's signing keys and issuer, so a bearer token can be verified rather than merely
  // decoded. Supplied once at startup by CedarMicroserviceApplication.
  private final KeycloakTokenVerifier keycloakDeployment;

  public AuthorizationKeycloakAndApiKeyResolver(KeycloakTokenVerifier keycloakDeployment) {
    this.keycloakDeployment = keycloakDeployment;
  }

  @Override
  public CedarUser getUserAndEnsurePermission(LinkedDataUtil linkedDataUtil, AuthRequest authRequest, CedarPermission
      permission, IUserService userService) throws CedarAccessException {
    CedarUser user = getUser(linkedDataUtil, authRequest, userService);
    if (user == null) {
      throw new CedarUserNotFoundException(new ApiKeyNotFoundException(authRequest.getAuthString()));
    } else {
      String cn = permission.getPermissionName();
      if (user.getPermissions() == null || !user.getPermissions().contains(cn)) {
        throw new PermissionNotOwnedException(cn);
      }
    }
    return user;
  }

  public CedarUser getUser(LinkedDataUtil linkedDataUtil, AuthRequest authRequest, IUserService userService) throws
      CedarAccessException {
    CedarUser user;
    switch (authRequest) {
      case CedarBearerAuthRequest ignored -> {
        user = KeycloakUtils.getUserFromAuthRequest(linkedDataUtil, authRequest, userService, keycloakDeployment);
        if (user == null) {
          throw new CedarUserNotFoundException(new FailedToLoadUserByTokenException(null));
        } else {
          user.setAuthSource(CedarUserAuthSource.TOKEN);
          return user;
        }
      }
      case CedarApiKeyAuthRequest ignored -> {
        try {
          user = userService.findUserByApiKey(authRequest.getAuthString());
        } catch (IOException e) {
          throw new CedarUserNotFoundException(new FailedToLoadUserByApiKeyException(e));
        }
        if (user == null) {
          throw new CedarUserNotFoundException(new ApiKeyNotFoundException(authRequest.getAuthString()));
        } else {
          user.setAuthSource(CedarUserAuthSource.API_KEY);
          return user;
        }
      }
      case CedarUnknownAuthRequest ignored -> throw new UnknownAuthorizationTypeException(authRequest.getAuthHeader());
      case null, default -> throw new AuthorizationNotFoundException();
    }
  }

}
