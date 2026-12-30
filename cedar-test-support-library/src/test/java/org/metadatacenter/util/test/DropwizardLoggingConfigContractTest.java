package org.metadatacenter.util.test;

import io.dropwizard.configuration.ConfigurationSourceProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertThrows;

class DropwizardLoggingConfigContractTest {

  private static final String VALID_CONFIG = """
      server:
        applicationConnectors:
        - type: http
          useForwardedHeaders: true
        adminConnectors:
        - type: http
        requestLog:
          appenders:
            - type: file
              currentLogFilename: ${CEDAR_HOME}/log/test-server/access.log
              archive: true
              archivedLogFilenamePattern: ${CEDAR_HOME}/log/test-server/access-%d.%i.log.gz
              archivedFileCount: 30
              maxFileSize: 100MiB
              totalSizeCap: 2GiB
              timeZone: UTC
              logFormat: '%h %l %u [%t] "%r" %s %b "%i{Referer}" "%i{User-Agent}" %D'
      logging:
        level: INFO
        loggers:
          org.metadatacenter: "${CEDAR_LOG_LEVEL:-INFO}"
          org.metadatacenter.server.neo4j.proxy.AbstractNeo4JProxy: INFO
        appenders:
          - type: console
            threshold: ALL
            timeZone: UTC
            target: stdout
          - type: file
            currentLogFilename: ${CEDAR_HOME}/log/test-server/dropwizard.log
            threshold: ALL
            archive: true
            archivedLogFilenamePattern: ${CEDAR_HOME}/log/test-server/dropwizard-%d.%i.log.gz
            archivedFileCount: 30
            maxFileSize: 100MiB
            totalSizeCap: 2GiB
            timeZone: UTC
      """;

  @Test
  void acceptsValidBoundedInfoConfigAndDebugOverride(@TempDir Path tempHome) throws Exception {
    DropwizardLoggingConfigContract.verify(fromString(VALID_CONFIG), "config.yml", tempHome);
  }

  @Test
  void rejectsPackageWideDebugDefault(@TempDir Path tempHome) {
    String withDebug = VALID_CONFIG.replace("\"${CEDAR_LOG_LEVEL:-INFO}\"", "DEBUG");
    assertThrows(AssertionError.class,
        () -> DropwizardLoggingConfigContract.verify(fromString(withDebug), "config.yml", tempHome));
  }

  @Test
  void rejectsMissingIndexTokenWhenMaxFileSizeIsSet(@TempDir Path tempHome) {
    String missingIndex = VALID_CONFIG.replace("dropwizard-%d.%i.log.gz", "dropwizard-%d.log.gz");
    assertThrows(Exception.class,
        () -> DropwizardLoggingConfigContract.verify(fromString(missingIndex), "config.yml", tempHome));
  }

  private static ConfigurationSourceProvider fromString(String yaml) {
    return path -> new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8));
  }
}
