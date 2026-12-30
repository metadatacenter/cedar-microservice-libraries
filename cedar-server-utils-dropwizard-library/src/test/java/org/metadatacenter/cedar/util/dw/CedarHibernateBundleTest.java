package org.metadatacenter.cedar.util.dw;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.dropwizard.db.DataSourceFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.HibernateConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.SystemComponent;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CedarHibernateBundleTest {

  @ParameterizedTest
  @EnumSource(value = SystemComponent.class, names = {"SERVER_MESSAGING", "SERVER_MONITOR", "SERVER_WORKER"})
  void validatesAtStartupUnlessDevelopmentRequestsAnUpdate(SystemComponent component) {
    // The test baseline supplies the same explicit override as the development profiles.
    Map<String, String> environment = CedarEnvironmentVariableProvider.getFor(component);
    assertSchemaAction(component, environment, "update");

    // A server normally leaves the action unset. Dropwizard must still receive an explicit
    // validate, otherwise Hibernate falls back to the service's bundled hibernate.properties.
    environment.remove("CEDAR_MYSQL_SCHEMA_ACTION");
    assertSchemaAction(component, environment, "validate");
    environment.put("CEDAR_MYSQL_SCHEMA_ACTION", "validate");
    assertSchemaAction(component, environment, "validate");
  }

  private static void assertSchemaAction(SystemComponent component, Map<String, String> environment, String expected) {
    CedarConfig config = CedarConfig.buildForEnvironment(environment);
    HibernateConfig database = component == SystemComponent.SERVER_MESSAGING
        ? config.getMessagingServerConfig() : config.getDBLoggingConfig();
    var bundle = new CedarHibernateBundle<CedarConfig>(database, Object.class);
    var factory = assertInstanceOf(DataSourceFactory.class, bundle.getDataSourceFactory(config));
    Map<String, String> properties = factory.getProperties();
    assertEquals(expected, properties.get("hibernate.hbm2ddl.auto"));
    // A JPA database action can take precedence over Hibernate's schema setting.
    assertFalse(properties.containsKey("jakarta.persistence.schema-generation.database.action"));
    assertFalse(properties.containsKey("javax.persistence.schema-generation.database.action"));
  }

  @ParameterizedTest
  @EnumSource(value = SystemComponent.class, names = {"SERVER_MESSAGING", "SERVER_MONITOR", "SERVER_WORKER"})
  void carriesVerifiedTlsAndProfileControlledTimezoneIntoDropwizard(SystemComponent component) {
    Map<String, String> environment = CedarEnvironmentVariableProvider.getFor(component);
    environment.remove("CEDAR_MYSQL_SSL_MODE");
    environment.remove("CEDAR_MYSQL_ALLOW_PUBLIC_KEY_RETRIEVAL");
    environment.remove("CEDAR_MYSQL_SERVER_TIMEZONE");
    environment.remove("CEDAR_MYSQL_TRUSTSTORE_URL");
    environment.remove("CEDAR_MYSQL_TRUSTSTORE_PASSWORD");
    environment.remove("CEDAR_MYSQL_TRUSTSTORE_TYPE");

    CedarConfig config = CedarConfig.buildForEnvironment(environment);
    HibernateConfig database = component == SystemComponent.SERVER_MESSAGING
        ? config.getMessagingServerConfig() : config.getDBLoggingConfig();
    var bundle = new CedarHibernateBundle<CedarConfig>(database, Object.class);
    var factory = assertInstanceOf(DataSourceFactory.class, bundle.getDataSourceFactory(config));
    Map<String, String> properties = factory.getProperties();

    assertEquals("VERIFY_CA", properties.get("sslMode"));
    assertEquals("false", properties.get("allowPublicKeyRetrieval"));
    assertEquals("UTC", properties.get("serverTimezone"));
    assertFalse(properties.containsKey("useSSL"));
    // Unset optional truststore settings must be omitted so Connector/J uses the JVM default truststore.
    assertFalse(properties.containsKey("trustCertificateKeyStoreUrl"));
    assertFalse(properties.containsKey("trustCertificateKeyStorePassword"));
    assertFalse(properties.containsKey("trustCertificateKeyStoreType"));

    environment.put("CEDAR_MYSQL_SSL_MODE", "VERIFY_IDENTITY");
    environment.put("CEDAR_MYSQL_ALLOW_PUBLIC_KEY_RETRIEVAL", "false");
    environment.put("CEDAR_MYSQL_SERVER_TIMEZONE", "America/Los_Angeles");
    environment.put("CEDAR_MYSQL_TRUSTSTORE_URL", "file:///etc/cedar/mysql-truststore.p12");
    environment.put("CEDAR_MYSQL_TRUSTSTORE_PASSWORD", "changeit");
    environment.put("CEDAR_MYSQL_TRUSTSTORE_TYPE", "PKCS12");

    CedarConfig overridden = CedarConfig.buildForEnvironment(environment);
    HibernateConfig overriddenDb = component == SystemComponent.SERVER_MESSAGING
        ? overridden.getMessagingServerConfig() : overridden.getDBLoggingConfig();
    var overriddenFactory = assertInstanceOf(DataSourceFactory.class,
        new CedarHibernateBundle<CedarConfig>(overriddenDb, Object.class).getDataSourceFactory(overridden));
    Map<String, String> overriddenProps = overriddenFactory.getProperties();

    assertEquals("VERIFY_IDENTITY", overriddenProps.get("sslMode"));
    assertEquals("false", overriddenProps.get("allowPublicKeyRetrieval"));
    assertEquals("America/Los_Angeles", overriddenProps.get("serverTimezone"));
    assertEquals("file:///etc/cedar/mysql-truststore.p12", overriddenProps.get("trustCertificateKeyStoreUrl"));
    assertEquals("changeit", overriddenProps.get("trustCertificateKeyStorePassword"));
    assertEquals("PKCS12", overriddenProps.get("trustCertificateKeyStoreType"));
  }

  @Test
  void carriesTheCompletePoolBudgetIntoDropwizard() throws Exception {
    HibernateConfig config = new ObjectMapper().readValue("""
        {
          "url": "jdbc:mysql://localhost/cedar",
          "user": "cedar",
          "password": "secret",
          "driverClass": "com.mysql.cj.jdbc.Driver",
          "properties": {"hibernate.dialect": "org.hibernate.dialect.MySQLDialect"},
          "minSize": 2,
          "initialSize": 3,
          "maxSize": 20,
          "maxWaitForConnectionMillis": 15000,
          "validationQuery": "SELECT 1",
          "checkConnectionWhileIdle": true,
          "checkConnectionOnConnect": true,
          "validationIntervalMillis": 30000
        }
        """, HibernateConfig.class);

    DataSourceFactory database = CedarHibernateBundle.buildDataSourceFactory(config);

    assertEquals("jdbc:mysql://localhost/cedar", database.getUrl());
    assertEquals("cedar", database.getUser());
    assertEquals("secret", database.getPassword());
    assertEquals("com.mysql.cj.jdbc.Driver", database.getDriverClass());
    assertEquals("org.hibernate.dialect.MySQLDialect", database.getProperties().get("hibernate.dialect"));
    assertEquals(2, database.getMinSize());
    assertEquals(3, database.getInitialSize());
    assertEquals(20, database.getMaxSize());
    assertEquals(15000, database.getMaxWaitForConnection().toMilliseconds());
    assertEquals("SELECT 1", database.getValidationQuery().orElseThrow());
    assertTrue(database.getCheckConnectionWhileIdle());
    assertTrue(database.getCheckConnectionOnConnect());
    assertEquals(30000, database.getValidationInterval().toMilliseconds());
  }
}
