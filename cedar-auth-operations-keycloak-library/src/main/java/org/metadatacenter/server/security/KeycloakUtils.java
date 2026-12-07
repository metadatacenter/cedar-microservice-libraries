package org.metadatacenter.server.security;

import com.fasterxml.jackson.databind.DeserializationFeature;
import jakarta.ws.rs.client.Client;
import org.jboss.resteasy.client.jaxrs.internal.ResteasyClientBuilderImpl;
import org.jboss.resteasy.plugins.providers.jackson.ResteasyJackson2Provider;
import org.metadatacenter.server.security.KeycloakTokenVerifier;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.KeycloakBuilder;
import org.keycloak.common.VerificationException;
import org.keycloak.common.util.Base64Url;
import org.keycloak.exceptions.TokenNotActiveException;
import org.keycloak.representations.AccessToken;
import org.keycloak.representations.JsonWebToken;
import org.keycloak.util.JsonSerialization;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.exception.security.AccessTokenExpiredException;
import org.metadatacenter.exception.security.AccessTokenMissingException;
import org.metadatacenter.exception.security.CedarAccessException;
import org.metadatacenter.exception.security.InvalidOfflineAccessTokenException;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.server.jsonld.LinkedDataUtil;
import org.metadatacenter.server.security.model.AuthRequest;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;

public class KeycloakUtils {

  private static final Logger log = LoggerFactory.getLogger(KeycloakUtils.class);

  public static <T> T parseToken(String encoded, Class<T> clazz) throws IOException {
    if (encoded == null) {
      return null;
    }

    String[] parts = encoded.split("\\.");
    if (parts.length < 2 || parts.length > 3) {
      throw new IllegalArgumentException("Parsing error");
    }

    byte[] bytes = Base64Url.decode(parts[1]);
    return JsonSerialization.readValue(bytes, clazz);
  }

  /**
   * Verifies the token and returns its claims, or throws. This is the security boundary: it checks the
   * signature against the realm's published keys, the issuer against the configured realm, and that the
   * token is currently active. The earlier implementation decoded the payload and checked only expiry,
   * so a token with any signature — or none — was accepted as whoever its payload named.
   *
   * An expired (or not-yet-valid) token is reported as {@link AccessTokenExpiredException} so the client
   * is told to refresh rather than to log out; every other failure — a bad or absent signature, a wrong
   * issuer, a malformed token — is an invalid credential and is reported as
   * {@link InvalidOfflineAccessTokenException}. Both map to 401.
   */
  private static AccessToken verifyToken(String token, KeycloakTokenVerifier deployment) throws CedarAccessException {
    if (token == null) {
      throw new AccessTokenMissingException();
    }
    try {
      return deployment.verify(token);
    } catch (TokenNotActiveException e) {
      JsonWebToken jwt = e.getToken();
      int expiration = (jwt != null && jwt.getExp() != null) ? jwt.getExp().intValue() : 0;
      throw new AccessTokenExpiredException(expiration);
    } catch (VerificationException e) {
      // The 401 the client receives says only that the token is invalid, and the exception mapper logs
      // a client error at debug level, so this line is the one place the reason reaches the log. The
      // verifier's message names the check that failed, such as the expected issuer, never the token.
      log.warn("Refused an access token that failed verification: {}", e.getMessage());
      throw new InvalidOfflineAccessTokenException(e);
    }
  }

  public static CedarUser getUserFromAuthRequest(LinkedDataUtil linkedDataUtil, AuthRequest authRequest,
                                                 IUserService userService, KeycloakTokenVerifier deployment)
      throws CedarAccessException {
    String token = authRequest.getAuthString();
    AccessToken accessToken = verifyToken(token, deployment);
    String userUuid = accessToken.getSubject();
    String userId = linkedDataUtil.getUserId(userUuid);
    CedarUserId uid = CedarUserId.build(userId);
    CedarUser user = null;
    try {
      user = userService.findUser(uid);
    } catch (IOException e) {
      log.error("Error while getting user", e);
    }
    return user;
  }

  public static KeycloakUtilInfo initKeycloak(CedarConfig cedarConfig) {
    KeycloakUtilInfo kcInfo = new KeycloakUtilInfo();

    kcInfo.setCedarAdminUserName(cedarConfig.getAdminUserConfig().getUserName());
    kcInfo.setCedarAdminUserPassword(cedarConfig.getAdminUserConfig().getPassword());
    kcInfo.setCedarAdminUserApiKey(cedarConfig.getAdminUserConfig().getApiKey());
    kcInfo.setKeycloakClientId(cedarConfig.getKeycloakConfig().getClientId());
    kcInfo.setAllowInsecureTls(cedarConfig.getKeycloakConfig().isAllowInsecureTls());

    kcInfo.setKeycloakRealmName(cedarConfig.getKeycloakConfig().getRealm());
    kcInfo.setKeycloakBaseURI(cedarConfig.getKeycloakConfig().getAuthServerUrl());

    return kcInfo;
  }

  /**
   * Reads Keycloak's responses without failing on a property the client's representations do not define, so a
   * Keycloak newer than this client still answers it. The provider is RESTEasy's own, registered on the client: a
   * provider declared for every media type loses to the built-in one, which declares {@code application/json}, and
   * the built-in one fails on an unknown property.
   */
  static final class TolerantJacksonProvider extends ResteasyJackson2Provider {
    TolerantJacksonProvider() {
      configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }
  }

  static SSLContext buildInsecureSslContext(boolean allowInsecureTls) {
    if (!allowInsecureTls) {
      return null;
    }
    try {
      TrustManager[] trustAllCerts = new TrustManager[] {
          new X509TrustManager() {
            public X509Certificate[] getAcceptedIssuers() {
              return new X509Certificate[0];
            }

            public void checkClientTrusted(X509Certificate[] certs, String authType) {
            }

            public void checkServerTrusted(X509Certificate[] certs, String authType) {
            }
          }
      };

      SSLContext sslContext = SSLContext.getInstance("TLS");
      sslContext.init(null, trustAllCerts, new java.security.SecureRandom());
      return sslContext;
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("Unable to initialize the development-only Keycloak TLS bypass", e);
    }
  }

  public static Keycloak buildKeycloak(KeycloakUtilInfo kcInfo) {
    SSLContext insecureSslContext = buildInsecureSslContext(kcInfo.isAllowInsecureTls());

    // TODO: add connectionPoolSize(10)
    // Instantiate the RESTEasy builder concretely rather than via ResteasyClientBuilder.newBuilder():
    // under jakarta ws.rs 3.0 the ClientBuilder ServiceLoader also finds Jersey on the classpath and
    // may resolve to it, and the Keycloak admin client requires a genuine RESTEasy client (it casts
    // the WebTarget to ResteasyWebTarget).
    ResteasyClientBuilderImpl resteasyClientBuilder = new ResteasyClientBuilderImpl();
    resteasyClientBuilder.register(new TolerantJacksonProvider());
    if (insecureSslContext != null) {
      log.warn("Keycloak admin-client certificate verification is disabled by explicit development opt-in");
      resteasyClientBuilder.sslContext(insecureSslContext);
    }
    Client resteasyClient = resteasyClientBuilder.build();

    return KeycloakBuilder.builder()
        .serverUrl(kcInfo.getKeycloakBaseURI())
        .realm(kcInfo.getKeycloakRealmName())
        .username(kcInfo.getCedarAdminUserName())
        .password(kcInfo.getCedarAdminUserPassword())
        .clientId(kcInfo.getKeycloakClientId())
        .resteasyClient(resteasyClient)
        .build();
  }
}
