package org.metadatacenter.cedar.util.dw;

import org.junit.jupiter.api.Test;
import org.eclipse.jetty.http.UriCompliance;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CedarMicroserviceApplicationTest {

  @Test
  void defaultsToWildcardWhenTheVariableIsAbsent() {
    assertEquals("*", CedarMicroserviceApplication.resolveCorsAllowedOrigins(Map.of()));
  }

  @Test
  void defaultsToWildcardWhenTheVariableContainsNoOrigins() {
    assertEquals("*", CedarMicroserviceApplication.resolveCorsAllowedOrigins(
        Map.of(CedarMicroserviceApplication.CORS_ALLOWED_ORIGINS_ENV, " ,  , ")));
  }

  @Test
  void normalizesACommaSeparatedAllowlist() {
    assertEquals(
        "https://workspace.example.org,https://designer.example.org",
        CedarMicroserviceApplication.resolveCorsAllowedOrigins(Map.of(
            CedarMicroserviceApplication.CORS_ALLOWED_ORIGINS_ENV,
            " https://workspace.example.org, ,https://designer.example.org ")));
  }

  @Test
  void wildcardOriginsNeverAllowCredentials() {
    assertFalse(CedarMicroserviceApplication.corsHandler(Map.of()).isAllowCredentials());
    assertFalse(CedarMicroserviceApplication.corsHandler(Map.of(
        CedarMicroserviceApplication.CORS_ALLOWED_ORIGINS_ENV, "https://workspace.example.org,*")).isAllowCredentials());
  }

  @Test
  void corsIsScopedToApplicationAndTreatsDotsLiterally() throws Exception {
    var server = new org.eclipse.jetty.server.Server();
    var connector = new org.eclipse.jetty.server.LocalConnector(server);
    server.addConnector(connector);
    var context = new org.eclipse.jetty.ee10.servlet.ServletContextHandler();
    context.setContextPath("/");
    context.addServlet(new org.eclipse.jetty.ee10.servlet.ServletHolder(new jakarta.servlet.http.HttpServlet() {
      @Override
      protected void service(jakarta.servlet.http.HttpServletRequest request, jakarta.servlet.http.HttpServletResponse response) {
        response.setStatus(204);
      }
    }), "/*");
    context.insertHandler(CedarMicroserviceApplication.corsHandler(Map.of(
        CedarMicroserviceApplication.CORS_ALLOWED_ORIGINS_ENV,
        "https://workspace.example.org,https://*.designer.example.org")));
    server.setHandler(context);
    try {
      server.start();
      String preflight = connector.getResponse("OPTIONS / HTTP/1.1\r\nHost: localhost\r\n"
          + "Origin: https://workspace.example.org\r\nAccess-Control-Request-Method: PATCH\r\n"
          + "Access-Control-Request-Headers: Authorization,If-Match\r\nConnection: close\r\n\r\n");
      assertTrue(preflight.contains("204"), preflight);
      assertTrue(preflight.contains("Access-Control-Allow-Origin: https://workspace.example.org"), preflight);
      assertTrue(preflight.contains("Access-Control-Allow-Credentials: true"), preflight);
      assertTrue(preflight.contains("PATCH") && preflight.contains("If-Match") && preflight.contains("Authorization"), preflight);
      String get = "GET / HTTP/1.1\r\nHost: localhost\r\nOrigin: %s\r\nConnection: close\r\n\r\n";
      String allowed = connector.getResponse(get.formatted("https://a.designer.example.org"));
      assertTrue(allowed.contains("Access-Control-Expose-Headers:") && allowed.contains("ETag"), allowed);
      String denied = connector.getResponse(get.formatted("https://workspaceXexample.org"));
      assertFalse(denied.contains("Access-Control-Allow-Origin"), denied);
    } finally {
      server.stop();
    }
  }

  @Test
  void exposesArtifactRevisionHeadersToBrowserClients() {
    assertTrue(CedarMicroserviceApplication.HTTP_EXPOSED_HEADERS.contains("ETag"));
  }

  @Test
  void allowsOnlySeparatorsAndPercentEncodingUsedInsideArtifactIris() {
    UriCompliance compliance = CedarMicroserviceApplication.cedarUriCompliance();

    assertTrue(compliance.allows(UriCompliance.Violation.AMBIGUOUS_PATH_SEPARATOR));
    assertTrue(compliance.allows(UriCompliance.Violation.AMBIGUOUS_PATH_ENCODING));
    assertEquals(2, compliance.getAllowed().size());
  }

  @Test
  void findsAnApiSpecThatIsOnTheClasspath() {
    // src/test/resources holds a spec at the location a service that ships one would put it, so this
    // exercises the production constant rather than a path invented for the test.
    assertTrue(CedarMicroserviceApplication.shipsApiSpec());
  }

  @Test
  void findsNoApiSpecWhereTheServiceShipsNone() {
    assertFalse(CedarMicroserviceApplication.shipsApiSpec("/assets/swagger-api/absent.json"));
  }
}
