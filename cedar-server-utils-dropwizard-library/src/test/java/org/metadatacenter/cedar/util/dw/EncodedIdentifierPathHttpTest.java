package org.metadatacenter.cedar.util.dw;

import io.dropwizard.core.Application;
import io.dropwizard.core.Configuration;
import io.dropwizard.core.server.DefaultServerFactory;
import io.dropwizard.core.setup.Environment;
import io.dropwizard.jetty.HttpConnectorFactory;
import io.dropwizard.testing.DropwizardTestSupport;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.ws.rs.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

@Tag("integration")
class EncodedIdentifierPathHttpTest {
  private static DropwizardTestSupport<Configuration> server;
  private static java.nio.file.Path config;
  private static final HttpClient CLIENT = HttpClient.newHttpClient();
  private static final AtomicInteger staticRequests = new AtomicInteger();

  public static class TestApplication extends Application<Configuration> {
    @Override public void run(Configuration configuration, Environment environment) {
      var factory = (DefaultServerFactory) configuration.getServerFactory();
      CedarMicroserviceApplication.configureIdentifierPaths(
          (HttpConnectorFactory) factory.getApplicationConnectors().get(0), environment);
      CedarMicroserviceApplication.registerExceptionMappers(environment);
      environment.jersey().register(new Fixture());
      environment.servlets().addServlet("assets", new HttpServlet() {
        @Override protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
          staticRequests.incrementAndGet();
          response.getWriter().write("static fixture");
        }
      }).addMapping("/assets/*");
    }
  }

  @Path("/terms") @Produces("text/plain")
  public static class Fixture {
    @GET @Path("encoded/{id}")
    public String encoded(@PathParam("id") @Encoded String id) {
      return URLDecoder.decode(id, StandardCharsets.UTF_8);
    }
    @GET @Path("automatic/{id}")
    public String automatic(@PathParam("id") String id) { return id; }
    @GET @Path("protected/{id}")
    public String secured(@PathParam("id") @Encoded String id) { throw new NotAuthorizedException("Bearer"); }
  }

  @BeforeAll static void start() throws Exception {
    config = Files.createTempFile("cedar-encoded-path", ".yml");
    Files.writeString(config, "server:\n  applicationConnectors:\n    - type: http\n      bindHost: 127.0.0.1\n      port: 0\n  adminConnectors:\n    - type: http\n      bindHost: 127.0.0.1\n      port: 0\nlogging:\n  level: WARN\n");
    server = new DropwizardTestSupport<>(TestApplication.class, config.toString());
    server.before();
  }
  @AfterAll static void stop() throws Exception {
    if (server != null) server.after();
    if (config != null) Files.deleteIfExists(config);
  }

  @ParameterizedTest @ValueSource(strings={"http://raw/CD3+", "http://raw/CD3%2B", "http://raw/CD3%25", "http://raw/CD3%2F", "https://raw/path#fragment", "urn:raw:percent%252e"})
  void decodesIdentifierExactlyOnce(String id) throws Exception {
    String encoded = URLEncoder.encode(id, StandardCharsets.UTF_8);
    var response = get("/terms/encoded/" + encoded);
    assertEquals(200, response.statusCode(), response.body());
    assertEquals(id, response.body());
    assertEquals(401, get("/terms/protected/" + encoded).statusCode(), "Encoding must not bypass authorization");
  }

  @ParameterizedTest @ValueSource(strings={
      "/assets/%2557EB-INF/config", "/assets/%252e%252e/private", "/assets/%25",
      "/terms/automatic/http%3A%2F%2Fraw%2Fpercent%252B", "/terms/encoded/%00",
      "/terms/encoded/%2e%2e", "/terms/encoded/%C0%AF"})
  void rejectsAmbiguousPathsOutsideExplicitEncodedArguments(String path) throws Exception {
    int before = staticRequests.get();
    assertEquals(400, get(path).statusCode(), path);
    assertEquals(before, staticRequests.get(), "Static servlet must not see ambiguous paths");
  }

  @Test void encodedSeparatorsRemainDataInsideTheArgument() throws Exception {
    var response = get("/terms/encoded/%2e%2e%2Fprivate");
    assertEquals(200, response.statusCode());
    assertEquals("../private", response.body());
  }

  @Test void adminConnectorKeepsItsStrictUriPolicy() throws Exception {
    var response = CLIENT.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getAdminPort()
        + "/metrics/percent%2525")).GET().build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(400, response.statusCode());
  }

  @Test void ordinaryStaticPathsStillWork() throws Exception {
    assertEquals("static fixture", get("/assets/example.json").body());
  }

  private static HttpResponse<String> get(String path) throws Exception {
    return CLIENT.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getLocalPort() + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }
}
