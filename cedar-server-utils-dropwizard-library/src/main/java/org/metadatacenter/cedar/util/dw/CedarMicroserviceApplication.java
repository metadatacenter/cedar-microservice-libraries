package org.metadatacenter.cedar.util.dw;

import ch.qos.logback.classic.Level;
import com.fasterxml.jackson.databind.DeserializationFeature;
import io.dropwizard.core.Application;
import io.dropwizard.assets.AssetsBundle;
import io.dropwizard.configuration.EnvironmentVariableSubstitutor;
import io.dropwizard.configuration.SubstitutingSourceProvider;
import io.dropwizard.jetty.ConnectorFactory;
import io.dropwizard.jetty.HttpConnectorFactory;
import io.dropwizard.util.DataSize;
import io.dropwizard.core.server.DefaultServerFactory;
import io.dropwizard.core.setup.Bootstrap;
import io.dropwizard.core.setup.Environment;
import org.eclipse.jetty.server.handler.CrossOriginHandler;
import org.eclipse.jetty.http.UriCompliance;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.util.http.HttpTimeouts;
import org.metadatacenter.config.ServerConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.constant.CedarHeaderParameters;
import org.metadatacenter.constant.CustomHttpConstants;
import org.metadatacenter.model.ServerName;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.rest.JaxRsRuntime;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.logging.AppLogger;
import org.metadatacenter.server.logging.AppLoggerQueueService;
import org.metadatacenter.server.logging.filter.ResponseLoggerFilter;
import org.metadatacenter.server.logging.filter.RequestIdGeneratorFilter;
import org.metadatacenter.server.security.Authorization;
import org.metadatacenter.server.security.KeycloakTokenVerifier;
import org.metadatacenter.server.security.AuthorizationKeycloakAndApiKeyResolver;
import org.metadatacenter.server.security.IAuthorizationResolver;
import org.metadatacenter.server.security.KeycloakDeploymentProvider;
import org.metadatacenter.server.security.KeycloakSigningKeys;
import org.metadatacenter.server.service.UserService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.servlet.DispatcherType;
import jakarta.ws.rs.core.HttpHeaders;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.jspecify.annotations.Nullable;

@SuppressWarnings("NullAway.Init")
public abstract class CedarMicroserviceApplication<T extends CedarMicroserviceConfiguration> extends Application<T> {

  private static final Logger log = LoggerFactory.getLogger(CedarMicroserviceApplication.class);
  static final String CORS_ALLOWED_ORIGINS_ENV = "CEDAR_CORS_ALLOWED_ORIGINS";
  static final String DEFAULT_CORS_ALLOWED_ORIGINS = "*";
  private static final List<String> HTTP_HEADERS;
  private static final List<String> HTTP_METHODS;
  static final List<String> HTTP_EXPOSED_HEADERS;

  /**
   * The generated OpenAPI document on the classpath, where a service ships one, and the path it is
   * served at. A service that builds no spec into its jar has nothing to serve and nothing to
   * advertise.
   */
  static final String API_SPEC_ASSET = "/assets/swagger-api/swagger.json";
  static final String API_SPEC_PATH = "/swagger-api/swagger.json";

  @SuppressWarnings("NullAway.Init") // Set by initialize() or run() before any server code reads it.
  protected static CedarConfig cedarConfig;
  @SuppressWarnings("NullAway.Init") // Set by initialize() or run() before any server code reads it.
  protected static UserService userService;
  @SuppressWarnings("NullAway.Init") // Set by initialize() or run() before any server code reads it.
  protected static AppLoggerQueueService appLoggerQueueService;
  @SuppressWarnings("NullAway.Init") // Set by initialize() or run() before any server code reads it.
  private KeycloakTokenVerifier keycloakDeployment;

  static {
    // Before Dropwizard builds anything. Without it, four servers answered with RESTEasy's delegate.
    JaxRsRuntime.useJerseyRuntimeDelegate();

    HTTP_HEADERS = new ArrayList<>();
    HTTP_HEADERS.add("X-Requested-With");
    HTTP_HEADERS.add("Content-Type");
    HTTP_HEADERS.add("Accept");
    HTTP_HEADERS.add("Origin");
    HTTP_HEADERS.add("Referer");
    HTTP_HEADERS.add("User-Agent");
    HTTP_HEADERS.add("Authorization");
    HTTP_HEADERS.add(HttpHeaders.IF_MATCH);

    HTTP_EXPOSED_HEADERS = CustomHttpConstants.EXPOSED_HEADERS;
    HTTP_HEADERS.add(CedarHeaderParameters.DEBUG);
    HTTP_HEADERS.add(CedarHeaderParameters.CLIENT_SESSION_ID);

    HTTP_METHODS = new ArrayList<>();
    HTTP_METHODS.add("OPTIONS");
    HTTP_METHODS.add("GET");
    HTTP_METHODS.add("PUT");
    HTTP_METHODS.add("POST");
    HTTP_METHODS.add("DELETE");
    HTTP_METHODS.add("HEAD");
    HTTP_METHODS.add("PATCH");
  }

  @Override
  public void initialize(Bootstrap<T> bootstrap) {
    // Enable relaxed variable substitution with environment variables so default expressions such as
    // `${CEDAR_LOG_LEVEL:-INFO}` resolve to their default when the variable is unset.
    bootstrap.setConfigurationSourceProvider(
        new SubstitutingSourceProvider(bootstrap.getConfigurationSourceProvider(), new EnvironmentVariableSubstitutor(false))
    );

    // Only where there is a spec to serve; registering unconditionally would answer 404 on any
    // service that ships no document while the index resource advertised the link anyway.
    if (shipsApiSpec()) {
      bootstrap.addBundle(new AssetsBundle(API_SPEC_ASSET, API_SPEC_PATH));
    }

    log.info("********** Initializing CEDAR Config for " + getName());
    // Initialize map with environment vars that this server expects
    SystemComponent systemComponent = systemComponent();
    Map<String, String> environmentSandbox = CedarEnvironmentVariableProvider.getFor(systemComponent);
    // Initialize config
    cedarConfig = CedarConfig.getInstance(environmentSandbox);
    if (getServerName() == ServerName.ARTIFACT || getServerName() == ServerName.RESOURCE
        || getServerName() == ServerName.WORKER) {
      cedarConfig.getArtifactService().requireApiKey();
    }
    // Every class of outbound call takes its bounds from the configuration this server just read.
    // Before this point a call would run on the defaults compiled into OutboundHttpConfig, so it
    // happens here rather than in initializeApp: a bootstrap that reaches a dependency should reach
    // it under the configured timeouts and not the built-in ones.
    HttpTimeouts.install(cedarConfig);

    initializeWithBootstrap(bootstrap, cedarConfig);
  }

  /**
   * Whether this service ships an API spec.
   *
   * <p>Read from the classpath rather than from configuration: the document is built into the jar,
   * so its presence is the fact, and a flag beside it could only ever disagree with it. An earlier
   * {@code apiDoc} setting did exactly that — it was set on three services, missed a fourth that had
   * a spec, and was read by nothing.
   */
  static boolean shipsApiSpec() {
    return shipsApiSpec(API_SPEC_ASSET);
  }

  static boolean shipsApiSpec(String classpathLocation) {
    return CedarMicroserviceApplication.class.getResource(classpathLocation) != null;
  }

  @Override
  protected Level bootstrapLogLevel() {
    return Level.WARN;
  }

  @Override
  public void run(T configuration, Environment environment) throws Exception {
    log.info("********** Initializing CEDAR microservice " + getName());

    // Dropwizard ignores unknown request-body properties by default; CEDAR's API contract
    // rejects them, so restore the strict behavior.
    org.metadatacenter.util.json.JsonMapper.applySourcePolicy(environment.getObjectMapper())
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    CedarRequestContextFactory.init(cedarConfig.getLinkedDataUtil());

    //Initialize user service
    CedarDataServices.initializeNeo4jServices(cedarConfig);
    userService = CedarDataServices.getInstance().getNeoUserService();
    if (userService instanceof org.metadatacenter.server.service.neo4j.UserServiceNeo4j neoUserService
        && cedarConfig.getCacheConfig() != null
        && cedarConfig.getCacheConfig().getPersistent() != null
        && cedarConfig.getCacheConfig().getPersistent().getConnection() != null) {
      var invalidationBus = new RedisApiKeyCacheInvalidationBus(
          cedarConfig.getCacheConfig().getPersistent().getConnection(),
          neoUserService::invalidateApiKeyCache);
      neoUserService.setInvalidationBroadcaster(invalidationBus::publishInvalidation);
      invalidationBus.start();
      environment.lifecycle().manage(new io.dropwizard.lifecycle.Managed() {
        @Override public void stop() {
          neoUserService.setInvalidationBroadcaster(null);
          invalidationBus.close();
        }
      });
    }

    //Initialize Keycloak
    KeycloakDeploymentProvider keycloakDeploymentProvider = new KeycloakDeploymentProvider();
    keycloakDeployment = keycloakDeploymentProvider.buildDeployment(cedarConfig.getKeycloakConfig());
    environment.lifecycle().manage(new io.dropwizard.lifecycle.Managed() {
      @Override public void stop() throws Exception { keycloakDeployment.close(); }
    });
    // Init Authorization Resolver. The deployment carries the realm's signing keys, so the resolver can
    // verify a bearer token's signature instead of trusting its payload.
    IAuthorizationResolver authResolver = new AuthorizationKeycloakAndApiKeyResolver(keycloakDeployment);
    Authorization.setAuthorizationResolver(authResolver);
    Authorization.setUserService(CedarDataServices.getInstance().getNeoUserService());

    appLoggerQueueService = new AppLoggerQueueService(cedarConfig.getCacheConfig().getPersistent());
    AppLogger.initLoggerQueueService(appLoggerQueueService, systemComponent());

    //Continue with the app
    initializeApp();

    DefaultServerFactory serverFactory = (DefaultServerFactory) configuration.getServerFactory();
    HttpConnectorFactory applicationConnector =
        (HttpConnectorFactory) serverFactory.getApplicationConnectors().get(0);
    applicationConnector.setPort(getApplicationHttpPort(configuration));
    configureIdentifierPaths(applicationConnector, environment);
    admitForwardedHeaders(applicationConnector);
    HttpConnectorFactory adminConnector = (HttpConnectorFactory) serverFactory.getAdminConnectors().get(0);
    adminConnector.setPort(getApplicationAdminPort(configuration));
    // The admin connector answers /metrics and /threads to anyone who reaches it — no credentials, a
    // few hundred kilobytes each. Dropwizard binds every interface unless told otherwise, so it was
    // reachable from the network rather than only from the host. Loopback is enough for everything
    // that reads it: cedar-services.sh polls 127.0.0.1, and the container health check curls localhost
    // from inside the container.
    adminConnector.setBindHost("127.0.0.1");

    log.info("**************************************************************");
    log.info("********** Running CEDAR microservice " + getName());
    int httpPort = getHttpPort(configuration);
    log.info("********** HTTP  Port:" + httpPort);
    int adminPort = getAdminPort(configuration);
    log.info("********** Admin Port:" + adminPort);
    setupEnvironment(environment);
    runApp(configuration, environment);

    environment.jersey().register(new CedarServerInsightReportResource(cedarConfig));
    // getClass() is the concrete application, so the build report names this service's own
    // artifact rather than the shared library every service loads.
    environment.jersey().register(new CedarServerReportResource(cedarConfig, getServerName(), getClass()));
    environment.jersey().register(new CedarHealthCheckResource(cedarConfig, environment.healthChecks()));
    if (!cedarConfig.getRateLimits().getMode().equals("off")
        || !cedarConfig.getRateLimits().getAnonymous().getMode().equals("off")) {
      var quotaStore = new org.metadatacenter.cedar.util.dw.ratelimit.RedisUserQuotaStore(
          cedarConfig.getRateLimits(), cedarConfig.getCacheConfig().getPersistent().getConnection());
      environment.lifecycle().manage(new io.dropwizard.lifecycle.Managed() {
        @Override public void stop() { quotaStore.close(); }
      });
      environment.jersey().register(new org.metadatacenter.cedar.util.dw.ratelimit.UserRateLimitFeature(
          new org.metadatacenter.cedar.util.dw.ratelimit.UserRateLimits(
              cedarConfig.getRateLimits(), quotaStore, environment.metrics())));
    }
    registerRequestLogging(environment);
    environment.jersey().register(StrongEtagResponseFilter.class);
    environment.jersey().register(new InstanceContextInjectionFeature(environment.jersey().getResourceConfig()));
  }

  /** One lifecycle for every service, including early authentication and routing failures. */
  public static void registerRequestLogging(Environment environment) {
    environment.servlets().addFilter("CedarLoggingContext", RequestLoggingScopeFilter.class)
        .addMappingForUrlPatterns(EnumSet.allOf(DispatcherType.class), false, "/*");
    environment.jersey().register(RequestIdGeneratorFilter.class);
    environment.jersey().register(ResponseLoggerFilter.class);
  }

  private Integer getApplicationHttpPort(T configuration) {
    ServerConfig serverConfig = cedarConfig.getServers().get(getServerName());
    return configuration.getTestPort().orElse(serverConfig.getHttpPort());
  }

  /** Admit encoded IRIs only where the REST resource explicitly owns decoding. */
  public static void configureIdentifierPaths(HttpConnectorFactory connector, Environment environment) {
    connector.setUriCompliance(cedarUriCompliance());
    environment.getApplicationContext().getServletHandler().setDecodeAmbiguousURIs(true);
    environment.servlets().addFilter("CedarEncodedIdentifierServlet", new EncodedIdentifierPathFilter.ServletGuard())
        .addMappingForUrlPatterns(EnumSet.allOf(DispatcherType.class), false, "/*");
    environment.jersey().register(EncodedIdentifierPathFilter.class);
  }

  /**
   * Reads every request nginx passes on. nginx admits an address of up to 8 KB and headers of up to 32 KB, and adds
   * its forwarding headers. The server's own limit of 8 KB covers the address and the headers together, so a long
   * search with a bearer token passed nginx and was refused here with an HTML page.
   */
  static void admitForwardedHeaders(HttpConnectorFactory connector) {
    connector.setMaxRequestHeaderSize(DataSize.kibibytes(40));
  }

  static UriCompliance cedarUriCompliance() {
    return UriCompliance.DEFAULT.with(
        "CEDAR_ARTIFACT_IRI_PATHS", UriCompliance.Violation.AMBIGUOUS_PATH_SEPARATOR,
        UriCompliance.Violation.AMBIGUOUS_PATH_ENCODING);
  }

  private Integer getApplicationAdminPort(T configuration) {
    return cedarConfig.getServers().get(getServerName()).getAdminPort();
  }

  private int getHttpPort(T configuration) {
    int httpPort = 0;
    DefaultServerFactory serverFactory = (DefaultServerFactory) configuration.getServerFactory();
    for (ConnectorFactory connector : serverFactory.getApplicationConnectors()) {
      if (connector.getClass().isAssignableFrom(HttpConnectorFactory.class)) {
        httpPort = ((HttpConnectorFactory) connector).getPort();
        break;
      }
    }
    return httpPort;
  }

  private int getAdminPort(T configuration) {
    int httpPort = 0;
    DefaultServerFactory serverFactory = (DefaultServerFactory) configuration.getServerFactory();
    for (ConnectorFactory connector : serverFactory.getAdminConnectors()) {
      if (connector.getClass().isAssignableFrom(HttpConnectorFactory.class)) {
        httpPort = ((HttpConnectorFactory) connector).getPort();
        break;
      }
    }
    return httpPort;
  }

  /** The production mapper set, also exercised through HTTP by the response contract suite. */
  static void registerExceptionMappers(Environment environment) {
    // Register Exception Mapper
    environment.jersey().register(new CedarCedarExceptionMapper());
    environment.jersey().register(new CedarExceptionMapper());
    // Dropwizard registers more-specific mappers for these types. Register CEDAR peers at a higher
    // provider priority so malformed JSON, validation failures and its other framework outcomes do
    // not bypass the common error envelope.
    environment.jersey().register(new CedarJsonProcessingExceptionMapper());
    environment.jersey().register(new CedarJerseyViolationExceptionMapper());
    environment.jersey().register(new CedarEmptyOptionalExceptionMapper());
    environment.jersey().register(new CedarIllegalStateExceptionMapper());
    environment.jersey().register(new CedarEarlyEofExceptionMapper());

  }

  /**
   * The conversions every service applies to request parameters before Jersey's own, also exercised
   * through HTTP by the response contract suite. A value they refuse reaches the mappers as a
   * parameter Jersey could not convert.
   */
  static void registerParameterConverters(Environment environment) {
    environment.jersey().register(new CedarBooleanParamConverterProvider());
  }

  protected void setupEnvironment(Environment environment) {
    registerHttpConnectionPolicy(environment);
    registerExceptionMappers(environment);
    registerParameterConverters(environment);

    registerSharedHealthChecks(environment);

    environment.getApplicationContext().insertHandler(corsHandler(CedarConfig.getInstanceEnvironment()));
  }

  /** Includes servlet refusals and routing/authentication failures before Jersey reads an entity. */
  public static void registerHttpConnectionPolicy(Environment environment) {
    environment.servlets().addFilter("CedarUnreadRequestBody", UnreadRequestBodyFilter.class)
        .addMappingForUrlPatterns(EnumSet.allOf(DispatcherType.class), false, "/*");
  }

  /**
   * The three dependencies every CEDAR microservice opens, probed here so that no server can publish
   * a health endpoint that stays green while they are gone.
   *
   * <p>They are gated differently because they fail differently. Neo4j resolves the caller of every
   * authenticated request through {@link Authorization}, so a server that cannot reach it can serve
   * nothing and is unhealthy. Keycloak's signing keys verify every bearer token, which is how every
   * browser request authenticates, so a server that cannot fetch them refuses every signed-in user and
   * is unhealthy too, even though API keys still work. Redis carries the application log queue, whose
   * enqueue is best-effort by design and drops events rather than failing the request that produced
   * them, so its loss is reported and the server stays healthy. A service for which Redis carries
   * something it cannot drop registers its own gating check on that queue.
   *
   * <p>Every handle already exists at this point: {@code run} initializes the Neo4j services, the
   * Keycloak deployment and the logger queue before calling this. A subclass that overrides
   * {@code setupEnvironment} must call {@code super}, as {@code CedarMicroserviceApplicationWithMongo}
   * does when it adds the document store.
   */
  private void registerSharedHealthChecks(Environment environment) {
    environment.healthChecks().register("neo4j", CedarDependencyHealthCheck.gating(
        "Neo4j", CedarDataServices.getInstance().getProxies()::verifyConnectivity));
    KeycloakTokenVerifier deployment = keycloakDeployment;
    environment.healthChecks().register("keycloak-signing-keys", CedarDependencyHealthCheck.gating(
        "The realm's key set", () -> KeycloakSigningKeys.verify(deployment)));
    environment.healthChecks().register("app-log-queue", CedarDependencyHealthCheck.reporting(
        "The Redis application log queue", appLoggerQueueService::verifyConnectivity));
  }

  static String resolveCorsAllowedOrigins(Map<String, String> environment) {
    String configuredOrigins = environment.get(CORS_ALLOWED_ORIGINS_ENV);
    if (configuredOrigins == null || configuredOrigins.isBlank()) {
      return DEFAULT_CORS_ALLOWED_ORIGINS;
    }
    String normalizedOrigins = Arrays.stream(configuredOrigins.split(","))
        .map(String::trim)
        .filter(origin -> !origin.isEmpty())
        .collect(Collectors.joining(","));
    return normalizedOrigins.isEmpty() ? DEFAULT_CORS_ALLOWED_ORIGINS : normalizedOrigins;
  }

  static CrossOriginHandler corsHandler(Map<String, String> environment) {
    String origins = resolveCorsAllowedOrigins(environment);
    CrossOriginHandler handler = new CrossOriginHandler();
    // Jetty accepts regular expressions. CEDAR accepts literal origins with optional '*' globs.
    handler.setAllowedOriginPatterns(Arrays.stream(origins.split(","))
        .map(origin -> "*".equals(origin) ? "*" : Arrays.stream(origin.split("\\*", -1))
            .map(Pattern::quote).collect(Collectors.joining(".*")))
        .collect(Collectors.toSet()));
    handler.setAllowCredentials(corsAllowsCredentials(origins));
    handler.setAllowedHeaders(Set.copyOf(HTTP_HEADERS));
    handler.setAllowedMethods(Set.copyOf(HTTP_METHODS));
    handler.setExposedHeaders(Set.copyOf(HTTP_EXPOSED_HEADERS));
    handler.setPreflightMaxAge(java.time.Duration.ofMinutes(30));
    handler.setDeliverPreflightRequests(true);
    handler.setDeliverNonAllowedOriginRequests(true);
    return handler;
  }

  /**
   * Whether browsers may send credentials to these origins. One entry containing a wildcard, bare or
   * inside a pattern, refuses them for the whole list, because the handler has a single setting. A
   * pattern admits sites the list does not name, and none of those may act with a user's credentials.
   */
  static boolean corsAllowsCredentials(String allowedOrigins) {
    return !allowedOrigins.contains("*");
  }

  protected abstract void initializeApp();

  protected abstract void runApp(T configuration, Environment environment);

  protected abstract ServerName getServerName();

  private SystemComponent systemComponent() {
    SystemComponent component = SystemComponent.getFor(getServerName());
    if (component == null) {
      throw new IllegalStateException("No system component is defined for the server " + getServerName());
    }
    return component;
  }

  protected abstract void initializeWithBootstrap(Bootstrap<T> bootstrap, CedarConfig cedarConfig);

  @Override
  public String getName() {
    return getServerName().getName();
  }

}
