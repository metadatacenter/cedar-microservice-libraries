package org.metadatacenter.rest.context;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.server.jsonld.LinkedDataUtil;
import org.metadatacenter.server.security.model.user.CedarUser;

public class LocalRequestContext extends AbstractRequestContext {

  LocalRequestContext(@Nullable LinkedDataUtil linkedDataUtil, CedarUser cedarUser) {
    super(linkedDataUtil, new LocalRequest(cedarUser));
    currentUser = cedarUser;
  }

  @Override
  public @Nullable String getAuthorizationHeader() {
    CedarUser user = currentUser;
    return user == null ? null : user.getFirstApiKeyAuthHeader();
  }

  @Override
  public String getDebugHeader() {
    return "true";
  }

  @Override
  public @Nullable String getGlobalRequestIdHeader() {
    return null;
  }

  @Override
  public @Nullable String getLocalRequestIdHeader() {
    return null;
  }

  @Override
  public @Nullable String getClientSessionIdHeader() {
    return null;
  }

  @Override
  public @Nullable String getSourceHashHeader() {
    return null;
  }

  @Override
  public @Nullable String getIfMatchHeader() {
    return null;
  }

}
