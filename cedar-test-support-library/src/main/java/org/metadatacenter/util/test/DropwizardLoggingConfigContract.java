package org.metadatacenter.util.test;

import ch.qos.logback.access.common.spi.IAccessEvent;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Appender;
import ch.qos.logback.core.spi.DeferredProcessingAware;
import ch.qos.logback.core.status.Status;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import io.dropwizard.configuration.ConfigurationException;
import io.dropwizard.configuration.ConfigurationSourceProvider;
import io.dropwizard.configuration.SubstitutingSourceProvider;
import io.dropwizard.configuration.YamlConfigurationFactory;
import io.dropwizard.core.Configuration;
import io.dropwizard.core.server.DefaultServerFactory;
import io.dropwizard.jackson.Jackson;
import io.dropwizard.logging.common.AppenderFactory;
import io.dropwizard.logging.common.DefaultLoggingFactory;
import io.dropwizard.logging.common.FileAppenderFactory;
import io.dropwizard.logging.common.async.AsyncLoggingEventAppenderFactory;
import io.dropwizard.logging.common.filter.NullLevelFilterFactory;
import io.dropwizard.logging.common.filter.ThresholdLevelFilterFactory;
import io.dropwizard.logging.common.layout.DropwizardLayoutFactory;
import io.dropwizard.request.logging.LogbackAccessRequestLogFactory;
import io.dropwizard.request.logging.async.AsyncAccessEventAppenderFactory;
import io.dropwizard.request.logging.layout.LogbackAccessRequestLayoutFactory;
import io.dropwizard.util.DataSize;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.apache.commons.text.StringSubstitutor;
import org.junit.jupiter.api.Assertions;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Verifies a microservice's shipped Dropwizard {@code config.yml} against CEDAR's logging contract:
 * INFO as the default package log level with {@code CEDAR_LOG_LEVEL} override, no package-wide
 * DEBUG loggers, unified file retention limits ({@code maxFileSize}, {@code totalSizeCap},
 * {@code archivedFileCount}, and {@code %i} in {@code archivedLogFilenamePattern}), and clean
 * Dropwizard validation plus Logback appender initialization.
 */
public final class DropwizardLoggingConfigContract {

  public static final DataSize EXPECTED_MAX_FILE_SIZE = DataSize.mebibytes(100);
  public static final DataSize EXPECTED_TOTAL_SIZE_CAP = DataSize.gibibytes(2);
  public static final int EXPECTED_ARCHIVED_FILE_COUNT = 30;
  private static final Set<String> FORBIDDEN_DEFAULT_LEVELS = Set.of("DEBUG", "TRACE", "ALL");

  private DropwizardLoggingConfigContract() {
  }

  public static void verify(ConfigurationSourceProvider baseProvider, String configPath, Path tempHome)
      throws IOException, ConfigurationException {
    Validator validator = Validation.buildDefaultValidatorFactory().getValidator();
    YamlConfigurationFactory<Configuration> factory = new YamlConfigurationFactory<>(
        Configuration.class,
        validator,
        Jackson.newObjectMapper().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES),
        "dw.test.unused"
    );

    // 1. Default environment (CEDAR_LOG_LEVEL unset)
    Configuration defaultConfig = parse(factory, baseProvider, configPath,
        Map.of("CEDAR_HOME", tempHome.toString()));

    DefaultLoggingFactory logging = Assertions.assertInstanceOf(
        DefaultLoggingFactory.class, defaultConfig.getLoggingFactory());
    Map<String, JsonNode> loggers = logging.getLoggers();
    JsonNode cedarLogger = loggers.get("org.metadatacenter");
    Assertions.assertNotNull(cedarLogger, configPath + " must configure org.metadatacenter logger");
    Assertions.assertEquals("INFO", cedarLogger.asText().toUpperCase(Locale.ROOT),
        configPath + " must default org.metadatacenter to INFO when CEDAR_LOG_LEVEL is unset");

    for (Map.Entry<String, JsonNode> entry : loggers.entrySet()) {
      String level = entry.getValue().isTextual()
          ? entry.getValue().asText()
          : entry.getValue().path("level").asText("");
      Assertions.assertFalse(FORBIDDEN_DEFAULT_LEVELS.contains(level.toUpperCase(Locale.ROOT)),
          configPath + " must not set " + entry.getKey() + " to " + level + " by default");
    }

    int appFileAppenders = verifyFileAppenders(logging.getAppenders(), configPath + " (logging)");
    Assertions.assertTrue(appFileAppenders > 0, configPath + " must configure at least one logging file appender");

    DefaultServerFactory server = Assertions.assertInstanceOf(
        DefaultServerFactory.class, defaultConfig.getServerFactory());
    LogbackAccessRequestLogFactory requestLog = Assertions.assertInstanceOf(
        LogbackAccessRequestLogFactory.class, server.getRequestLogFactory());
    int accessFileAppenders = verifyFileAppenders(requestLog.getAppenders(), configPath + " (requestLog)");
    Assertions.assertTrue(accessFileAppenders > 0, configPath + " must configure at least one requestLog file appender");

    // 2. Real Logback appender initialization (proves SizeAndTimeBasedRollingPolicy starts with zero errors)
    verifyLogbackInitialization(logging.getAppenders(), requestLog.getAppenders(), configPath);

    // 3. Explicit override via CEDAR_LOG_LEVEL=DEBUG
    Configuration debugConfig = parse(factory, baseProvider, configPath,
        Map.of("CEDAR_HOME", tempHome.toString(), "CEDAR_LOG_LEVEL", "DEBUG"));
    DefaultLoggingFactory debugLogging = Assertions.assertInstanceOf(
        DefaultLoggingFactory.class, debugConfig.getLoggingFactory());
    JsonNode overridden = debugLogging.getLoggers().get("org.metadatacenter");
    Assertions.assertNotNull(overridden, configPath + " must configure org.metadatacenter logger");
    Assertions.assertEquals("DEBUG", overridden.asText().toUpperCase(Locale.ROOT),
        configPath + " must honor CEDAR_LOG_LEVEL=DEBUG override");
  }

  private static Configuration parse(YamlConfigurationFactory<Configuration> factory,
                                     ConfigurationSourceProvider baseProvider,
                                     String configPath,
                                     Map<String, String> env) throws IOException, ConfigurationException {
    StringSubstitutor substitutor = new StringSubstitutor(env);
    substitutor.setEnableSubstitutionInVariables(false);
    SubstitutingSourceProvider substituting = new SubstitutingSourceProvider(baseProvider, substitutor);
    return factory.build(substituting, configPath);
  }

  private static <E extends DeferredProcessingAware> int verifyFileAppenders(
      List<AppenderFactory<E>> appenders, String label) {
    int count = 0;
    for (AppenderFactory<E> appender : appenders) {
      if (appender instanceof FileAppenderFactory<E> file) {
        count++;
        Assertions.assertTrue(file.isArchive(), label + " file appender must enable archiving");
        String pattern = file.getArchivedLogFilenamePattern();
        Assertions.assertNotNull(pattern, label + " file appender must set archivedLogFilenamePattern");
        Assertions.assertTrue(pattern.contains("%i"),
            label + " archivedLogFilenamePattern must include %i when maxFileSize is set: " + pattern);
        Assertions.assertTrue(pattern.endsWith(".log.gz"),
            label + " archivedLogFilenamePattern should compress archives (.log.gz): " + pattern);
        Assertions.assertEquals(EXPECTED_ARCHIVED_FILE_COUNT, file.getArchivedFileCount(),
            label + " archivedFileCount must match the unified retention policy");
        Assertions.assertEquals(EXPECTED_MAX_FILE_SIZE, file.getMaxFileSize(),
            label + " maxFileSize must match the unified retention policy");
        Assertions.assertEquals(EXPECTED_TOTAL_SIZE_CAP, file.getTotalSizeCap(),
            label + " totalSizeCap must match the unified retention policy");
      }
    }
    return count;
  }

  private static void verifyLogbackInitialization(List<AppenderFactory<ILoggingEvent>> loggingAppenders,
                                                  List<AppenderFactory<IAccessEvent>> accessAppenders,
                                                  String label) {
    LoggerContext context = new LoggerContext();
    try {
      for (AppenderFactory<ILoggingEvent> factory : loggingAppenders) {
        if (factory instanceof FileAppenderFactory<ILoggingEvent> file) {
          Appender<ILoggingEvent> appender = file.build(
              context, "cedar-test", new DropwizardLayoutFactory(),
              new ThresholdLevelFilterFactory(), new AsyncLoggingEventAppenderFactory());
          Assertions.assertTrue(appender.isStarted(), label + " logging file appender failed to start");
        }
      }
      for (AppenderFactory<IAccessEvent> factory : accessAppenders) {
        if (factory instanceof FileAppenderFactory<IAccessEvent> file) {
          Appender<IAccessEvent> appender = file.build(
              context, "cedar-test-access", new LogbackAccessRequestLayoutFactory(),
              new NullLevelFilterFactory<>(), new AsyncAccessEventAppenderFactory());
          Assertions.assertTrue(appender.isStarted(), label + " requestLog file appender failed to start");
        }
      }
      List<Status> errors = context.getStatusManager().getCopyOfStatusList().stream()
          .filter(status -> status.getLevel() >= Status.ERROR)
          .toList();
      Assertions.assertTrue(errors.isEmpty(),
          label + " Logback initialization reported errors: " + errors);
    } finally {
      context.stop();
    }
  }
}
