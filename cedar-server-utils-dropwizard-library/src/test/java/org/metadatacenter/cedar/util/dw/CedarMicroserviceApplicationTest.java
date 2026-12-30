package org.metadatacenter.cedar.util.dw;

import io.dropwizard.configuration.ConfigurationSourceProvider;
import io.dropwizard.configuration.EnvironmentVariableSubstitutor;
import io.dropwizard.configuration.SubstitutingSourceProvider;
import io.dropwizard.configuration.YamlConfigurationFactory;
import io.dropwizard.core.setup.Bootstrap;
import io.dropwizard.jackson.Jackson;
import io.dropwizard.logging.common.DefaultLoggingFactory;
import jakarta.validation.Validation;
import org.apache.commons.text.StringSubstitutor;
import org.junit.jupiter.api.Test;
import org.eclipse.jetty.http.UriCompliance;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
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

  @Test
  void relaxedEnvironmentSubstitutionDefaultsUnsetLogLevelToInfoAndHonorsOverrides() throws Exception {
    String yaml = """
        logging:
          level: INFO
          loggers:
            org.metadatacenter: "${CEDAR_LOG_LEVEL:-INFO}"
        """;
    ConfigurationSourceProvider source = path -> new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8));
    YamlConfigurationFactory<CedarMicroserviceConfiguration> factory = new YamlConfigurationFactory<>(
        CedarMicroserviceConfiguration.class,
        Validation.buildDefaultValidatorFactory().getValidator(),
        Jackson.newObjectMapper(),
        "dw.test.unused"
    );

    // Relaxed EnvironmentVariableSubstitutor(false) must resolve ${VAR:-INFO} when VAR is absent.
    SubstitutingSourceProvider relaxedProvider =
        new SubstitutingSourceProvider(source, new EnvironmentVariableSubstitutor(false));
    String unsetVarYaml = """
        logging:
          level: INFO
          loggers:
            org.metadatacenter: "${CEDAR_UNSET_LOG_LEVEL_TEST_VAR:-INFO}"
        """;
    ConfigurationSourceProvider unsetSource =
        path -> new ByteArrayInputStream(unsetVarYaml.getBytes(StandardCharsets.UTF_8));
    CedarMicroserviceConfiguration withRelaxedEnv = factory.build(
        new SubstitutingSourceProvider(unsetSource, new EnvironmentVariableSubstitutor(false)), "config.yml");
    DefaultLoggingFactory relaxedLogging =
        assertInstanceOf(DefaultLoggingFactory.class, withRelaxedEnv.getLoggingFactory());
    assertEquals("INFO", relaxedLogging.getLoggers().get("org.metadatacenter").asText());

    // Controlled override map proves setting CEDAR_LOG_LEVEL=DEBUG switches the logger level.
    CedarMicroserviceConfiguration withDebug = factory.build(
        new SubstitutingSourceProvider(source, new StringSubstitutor(Map.of("CEDAR_LOG_LEVEL", "DEBUG"))),
        "config.yml");
    DefaultLoggingFactory debugLogging =
        assertInstanceOf(DefaultLoggingFactory.class, withDebug.getLoggingFactory());
    assertEquals("DEBUG", debugLogging.getLoggers().get("org.metadatacenter").asText());
  }
}
