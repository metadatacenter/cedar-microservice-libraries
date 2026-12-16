package org.metadatacenter.cedar.util.dw;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import de.flapdoodle.commons.reverse.TransitionWalker;
import de.flapdoodle.embed.mongo.distribution.Version;
import de.flapdoodle.embed.mongo.transitions.Mongod;
import de.flapdoodle.embed.mongo.transitions.RunningMongodProcess;
import io.dropwizard.core.setup.Bootstrap;
import io.dropwizard.core.setup.Environment;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.MongoConfig;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.ServerName;
import org.metadatacenter.server.dao.ArtifactRevisionConflictException;
import org.metadatacenter.server.dao.ValueConstraintReferencedException;
import org.metadatacenter.server.dao.ValueConstraintUsage;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link CedarMicroserviceApplicationWithMongo#initMongoServices} gives the field, element and template services
 * one value-constraint reference guard over the configured database and collections, and exposes that guard for
 * value-constraint deletion.
 */
@Tag("integration")
class MongoServicesValueConstraintGuardTest {

  private static final String TEXT_ID =
      "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000001";
  private static final String TEXT_VERSION = "1.2.2";

  private static TransitionWalker.ReachedState<RunningMongodProcess> mongod;
  private static MongoClient client;

  @BeforeAll
  static void startMongo() {
    mongod = Mongod.instance().start(Version.Main.V8_0);
    var address = mongod.current().getServerAddress();
    client = MongoClients.create("mongodb://" + address.getHost() + ":" + address.getPort());
  }

  @AfterAll
  static void stopMongo() {
    if (client != null) {
      client.close();
    }
    if (mongod != null) {
      // As EmbeddedMongodShutdown does in the DAO tests: the current shutdown command first, then the close.
      var address = mongod.current().getServerAddress();
      try {
        if (de.flapdoodle.embed.mongo.runtime.Mongod.sendShutdown(
            java.net.InetAddress.getByName(address.getHost()), address.getPort())) {
          mongod.current().shutDownCommandAlreadyExecuted();
        }
      } catch (java.net.UnknownHostException e) {
        // Flapdoodle's own stop runs when the process is closed.
      }
      mongod.close();
    }
  }

  @Test
  void theServicesShareOneGuardOverTheConfiguredCollections() throws Exception {
    String database = "cedar-wiring-" + UUID.randomUUID().toString().substring(0, 8);
    Map<CedarResourceType, String> names = Map.of(
        CedarResourceType.FIELD, "configured-fields",
        CedarResourceType.ELEMENT, "configured-elements",
        CedarResourceType.TEMPLATE, "configured-templates",
        CedarResourceType.INSTANCE, "configured-instances",
        CedarResourceType.VALUE_CONSTRAINT, "configured-value-constraints");
    MongoConfig config = mock(MongoConfig.class);
    when(config.getDatabaseName()).thenReturn(database);
    names.forEach((type, name) -> {
      when(config.getMongoCollectionName(type)).thenReturn(name);
      client.getDatabase(database).getCollection(name)
          .createIndex(Indexes.ascending("@id"), new IndexOptions().unique(true));
    });

    WiredApplication application = new WiredApplication();
    application.initMongoServices(client, config);

    WiredApplication.values().createValueConstraintWithRevision(fixture());
    String field = "https://repo.metadatacenter.orgx/template-fields/" + UUID.randomUUID();
    String element = "https://repo.metadatacenter.orgx/template-elements/" + UUID.randomUUID();
    String template = "https://repo.metadatacenter.orgx/templates/" + UUID.randomUUID();
    WiredApplication.fields().createTemplateField(bound(field, TEXT_VERSION));
    WiredApplication.elements().createTemplateElement(nested(element, bound(field + "-nested", TEXT_VERSION)));
    WiredApplication.templates().createTemplate(nested(template, bound(field + "-in-template", TEXT_VERSION)));
    assertThrows(ArtifactRevisionConflictException.class, () -> WiredApplication.fields().createTemplateField(
        bound("https://repo.metadatacenter.orgx/template-fields/" + UUID.randomUUID(), "0.0.9")));

    // The guard counts the documents the services wrote, so it reads the same database and collections.
    assertEquals(new ValueConstraintUsage(1, 1, 1, 0, 0), WiredApplication.guard().usage(TEXT_ID));
    assertEquals(1L, client.getDatabase(database).getCollection("configured-fields").countDocuments());
    assertThrows(ValueConstraintReferencedException.class,
        () -> WiredApplication.values().deleteValueConstraint(TEXT_ID, 1L, WiredApplication.guard()));
    assertNotNull(WiredApplication.values().findPublishedValueConstraint(TEXT_ID, TEXT_VERSION));
  }

  private static ObjectNode bound(String id, String version) {
    ObjectNode field = JsonMapper.MAPPER.createObjectNode().put("@id", id).put("schema:name", "Specimen");
    field.putObject("_valueConstraintRef").put("id", TEXT_ID).put("version", version);
    return field;
  }

  private static ObjectNode nested(String id, ObjectNode child) {
    ObjectNode parent = JsonMapper.MAPPER.createObjectNode().put("@id", id);
    parent.putObject("properties").set("child", child);
    return parent;
  }

  private static ObjectNode fixture() throws IOException {
    try (InputStream input = MongoServicesValueConstraintGuardTest.class.getResourceAsStream(
        "/value-constraints/definitions/text.json")) {
      assertNotNull(input);
      return (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(input);
    }
  }

  /** Only the Mongo wiring is exercised; the application is never run. */
  private static final class WiredApplication extends CedarMicroserviceApplicationWithMongo<CedarMicroserviceConfiguration> {

    static org.metadatacenter.server.service.TemplateFieldService<String, com.fasterxml.jackson.databind.JsonNode> fields() {
      return templateFieldService;
    }

    static org.metadatacenter.server.service.TemplateElementService<String, com.fasterxml.jackson.databind.JsonNode> elements() {
      return templateElementService;
    }

    static org.metadatacenter.server.service.TemplateService<String, com.fasterxml.jackson.databind.JsonNode> templates() {
      return templateService;
    }

    static org.metadatacenter.server.service.ValueConstraintService<String, com.fasterxml.jackson.databind.JsonNode> values() {
      return valueConstraintService;
    }

    static org.metadatacenter.server.dao.mongodb.ValueConstraintReferenceGuard guard() {
      return valueConstraintReferenceGuard;
    }

    @Override
    protected void initializeApp() {
    }

    @Override
    protected void runApp(CedarMicroserviceConfiguration configuration, Environment environment) {
    }

    @Override
    protected ServerName getServerName() {
      throw new UnsupportedOperationException();
    }

    @Override
    protected void initializeWithBootstrap(Bootstrap<CedarMicroserviceConfiguration> bootstrap,
                                           CedarConfig cedarConfig) {
    }
  }
}
