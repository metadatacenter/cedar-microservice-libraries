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
import org.eclipse.jetty.http.UriCompliance;
import org.eclipse.jetty.server.LocalConnector;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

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

  /** Each configured value, an origin it admits, and whether that origin may send credentials. */
  @ParameterizedTest(name = "[{index}] \"{0}\" admits {1}, credentials {2}")
  @CsvSource(delimiter = '|', nullValues = "unset", ignoreLeadingAndTrailingWhitespace = false, value = {
      "unset|https://anywhere.example.net|false",
      "''|https://anywhere.example.net|false",
      "'  , '|https://anywhere.example.net|false",
      "*|https://anywhere.example.net|false",
      "https://workspace.example.org|https://workspace.example.org|true",
      "https://workspace.example.org, https://designer.example.org|https://workspace.example.org|true",
      "https://workspace.example.org, https://designer.example.org|https://designer.example.org|true",
      "https://workspace.example.org,*|https://workspace.example.org|false",
      "*,https://workspace.example.org|https://workspace.example.org|false",
      "https://*.example.org|https://a.example.org|false",
      "https://workspace.example.org:*|https://workspace.example.org:8443|false",
      "https://workspace.example.org,https://*.designer.example.org|https://workspace.example.org|false",
      "https://workspace.example.org,https://*.designer.example.org|https://a.designer.example.org|false",
      "https://*.designer.example.org,https://workspace.example.org|https://workspace.example.org|false",
      "https://a.example.org,https://*.b.example.org,https://c.example.org|https://c.example.org|false"
  })
  void credentialsAreAllowedOnlyWhenEveryOriginIsExact(@Nullable String configured, String origin,
                                                       boolean credentials) throws Exception {
    Map<String, String> environment = configured == null ? Map.of()
        : Map.of(CedarMicroserviceApplication.CORS_ALLOWED_ORIGINS_ENV, configured);
    withCors(environment, connector -> {
      for (String response : new String[] {connector.getResponse(preflight(origin)), connector.getResponse(get(origin))}) {
        assertTrue(response.contains("204"), response);
        assertTrue(response.contains("Access-Control-Allow-Origin: " + origin), response);
        assertEquals(credentials, response.contains("Access-Control-Allow-Credentials: true"), response);
      }
    });
  }

  @Test
  void corsIsScopedToApplicationAndTreatsDotsLiterally() throws Exception {
    withCors(Map.of(CedarMicroserviceApplication.CORS_ALLOWED_ORIGINS_ENV,
        "https://workspace.example.org,https://*.designer.example.org"), connector -> {
      String preflight = connector.getResponse(preflight("https://workspace.example.org"));
      assertTrue(preflight.contains("PATCH") && preflight.contains("If-Match") && preflight.contains("Authorization"), preflight);
      String allowed = connector.getResponse(get("https://a.designer.example.org"));
      assertTrue(allowed.contains("Access-Control-Expose-Headers:") && allowed.contains("ETag"), allowed);
      for (String origin : new String[] {"https://workspaceXexample.org", "https://a.designerXexample.org"}) {
        String denied = connector.getResponse(get(origin));
        assertFalse(denied.contains("Access-Control-Allow-Origin"), denied);
        assertFalse(denied.contains("Access-Control-Allow-Credentials"), denied);
      }
    });
  }

  private interface CorsCheck {
    void against(LocalConnector connector) throws Exception;
  }

  /** Runs the check against a server that answers every request with 204 behind the CORS handler. */
  private static void withCors(Map<String, String> environment, CorsCheck check) throws Exception {
    var server = new org.eclipse.jetty.server.Server();
    var connector = new LocalConnector(server);
    server.addConnector(connector);
    var context = new org.eclipse.jetty.ee10.servlet.ServletContextHandler();
    context.setContextPath("/");
    context.addServlet(new org.eclipse.jetty.ee10.servlet.ServletHolder(new jakarta.servlet.http.HttpServlet() {
      @Override
      protected void service(jakarta.servlet.http.HttpServletRequest request, jakarta.servlet.http.HttpServletResponse response) {
        response.setStatus(204);
      }
    }), "/*");
    context.insertHandler(CedarMicroserviceApplication.corsHandler(environment));
    server.setHandler(context);
    try {
      server.start();
      check.against(connector);
    } finally {
      server.stop();
    }
  }

  private static String preflight(String origin) {
    return "OPTIONS / HTTP/1.1\r\nHost: localhost\r\nOrigin: " + origin
        + "\r\nAccess-Control-Request-Method: PATCH\r\n"
        + "Access-Control-Request-Headers: Authorization,If-Match\r\nConnection: close\r\n\r\n";
  }

  private static String get(String origin) {
    return "GET / HTTP/1.1\r\nHost: localhost\r\nOrigin: " + origin + "\r\nConnection: close\r\n\r\n";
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
