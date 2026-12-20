package org.metadatacenter.util.test;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import de.flapdoodle.commons.reverse.TransitionWalker;
import de.flapdoodle.embed.mongo.commands.ServerAddress;
import de.flapdoodle.embed.mongo.distribution.Version;
import de.flapdoodle.embed.mongo.transitions.Mongod;
import de.flapdoodle.embed.mongo.transitions.RunningMongodProcess;
import org.bson.Document;
import org.metadatacenter.config.environment.CedarEnvironmentSource;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * An in-process MongoDB for integration tests, replacing the live document store. Call
 * startAndRedirectEnvironment from a static initializer, before anything builds the CEDAR
 * configuration: it boots a real mongod on a random port (so it can never collide with, or
 * write into, a real MongoDB), provisions the application user - the CEDAR Mongo client always
 * authenticates, so the account must exist - and redirects the CEDAR Mongo environment
 * variables. It also creates the unique `@id` index each artifact collection carries in a
 * provisioned store, so a suite runs against the constraint the deployed store enforces rather
 * than against a collection that accepts a repeated identifier.
 *
 * The mongod version tracks the deployed MongoDB major line. The binary is downloaded on first
 * use and cached under ~/.embedmongo.
 */
public final class EmbeddedCedarMongo {

  private static final String DATABASE_NAME = "cedar";

  /**
   * The artifact collections, as `artifactServer.collections` in cedar-main.yml names them. Each
   * carries a unique index on `@id` in a provisioned store, created natively by the admin tool's
   * artifactServer-initDB task and in Docker by the Mongo image's create-indices.js.
   */
  public static final List<String> ARTIFACT_COLLECTIONS =
      List.of("template-fields", "template-elements", "templates", "template-instances", "value-constraints");

  private static final int START_ATTEMPTS = 3;

  private static final String DEFAULT_TEST_USER = "cedar-test";
  private static final String DEFAULT_TEST_PASSWORD = "cedar-test-password";

  private static TransitionWalker.@Nullable ReachedState<RunningMongodProcess> running;
  private static @Nullable String userName;
  private static @Nullable String password;
  private static boolean shutdownHookRegistered;

  private EmbeddedCedarMongo() {
  }

  public static void startAndRedirectEnvironment() {
    startAndRedirectEnvironment(Map.of());
  }

  public static synchronized void startAndRedirectEnvironment(Map<String, String> extraEnvironment) {
    if (running == null) {
      TransitionWalker.ReachedState<RunningMongodProcess> started = startOnAFreePort();
      registerShutdownHook();
      ServerAddress address = started.current().getServerAddress();

      String startedUser = valueOrDefault(CedarEnvironmentSource.get("CEDAR_MONGO_APP_USER_NAME"), DEFAULT_TEST_USER);
      String startedPassword = valueOrDefault(CedarEnvironmentSource.get("CEDAR_MONGO_APP_USER_PASSWORD"),
          DEFAULT_TEST_PASSWORD);
      // The server counts as running only once the application user and the identifier indexes exist.
      // Kept after a failed provisioning, it would refuse every later class's login or accept a repeated
      // identifier, and the failure would surface far from its cause.
      try (MongoClient client = MongoClients.create("mongodb://" + address.getHost() + ":" + address.getPort())) {
        client.getDatabase(DATABASE_NAME).runCommand(new Document("createUser", startedUser)
            .append("pwd", startedPassword)
            .append("roles", List.of(new Document("role", "readWrite").append("db", DATABASE_NAME))));
        createArtifactIdIndexes(client);
      } catch (RuntimeException e) {
        try {
          shutDown(started);
        } catch (RuntimeException closing) {
          e.addSuppressed(closing);
        }
        throw e;
      }
      running = started;
      userName = startedUser;
      password = startedPassword;
    }
    // Re-applied even when the server is already up: in a shared JVM a later test class may
    // have replaced the override, and its own extra entries must land as well
    ServerAddress address = running.current().getServerAddress();
    Map<String, String> environment = new HashMap<>(CedarEnvironmentSource.getAll());
    environment.put("CEDAR_MONGO_HOST", address.getHost());
    environment.put("CEDAR_MONGO_PORT", String.valueOf(address.getPort()));
    environment.put("CEDAR_MONGO_APP_USER_NAME", userName);
    environment.put("CEDAR_MONGO_APP_USER_PASSWORD", password);
    environment.putAll(extraEnvironment);
    CedarEnvironmentSource.setOverride(environment);
  }

  /**
   * Flapdoodle finds a free port by binding one and releasing it, and mongod binds it later, so another
   * process can take it in between. A failed start is therefore retried, each time on a port found
   * afresh.
   */
  private static TransitionWalker.ReachedState<RunningMongodProcess> startOnAFreePort() {
    RuntimeException failure = null;
    for (int attempt = 1; attempt <= START_ATTEMPTS; attempt++) {
      try {
        return Mongod.instance().start(Version.Main.V8_0);
      } catch (RuntimeException e) {
        failure = e;
      }
    }
    throw new IllegalStateException("Could not start the embedded MongoDB after " + START_ATTEMPTS + " attempts",
        failure);
  }

  /**
   * Creates the unique `@id` index on each artifact collection, which also creates the collection.
   * Repeating it with the same options is a no-op, so a restarted server pays nothing.
   */
  private static void createArtifactIdIndexes(MongoClient client) {
    for (String collection : ARTIFACT_COLLECTIONS) {
      client.getDatabase(DATABASE_NAME).getCollection(collection)
          .createIndex(Indexes.ascending("@id"), new IndexOptions().unique(true));
    }
    client.getDatabase(DATABASE_NAME).getCollection("value-constraints")
        .createIndex(Indexes.ascending("pav:previousVersion"), new IndexOptions().unique(true)
            .partialFilterExpression(new org.bson.Document("pav:previousVersion", new org.bson.Document("$type", "string"))));
  }

  /**
   * Stops the child process synchronously. The JUnit launcher-session listener calls this after the
   * suite; the JVM shutdown hook is the fallback outside a launcher session.
   */
  static synchronized void stop() {
    if (running == null) {
      return;
    }
    try {
      shutDown(running);
    } finally {
      running = null;
      userName = null;
      password = null;
    }
  }

  /**
   * Stops mongod with the current form of the shutdown command before closing the process.
   * Flapdoodle's own stop first sends the legacy OP_QUERY form, which MongoDB 6.0 and later answer
   * with an error. Flapdoodle logs that answer at ERROR level and then sends the current form, which
   * succeeds. Sent here, the current form goes alone, and Flapdoodle only waits for the process to
   * exit, destroying it if it does not. If the command fails, Flapdoodle's own stop runs.
   */
  static void shutDown(TransitionWalker.ReachedState<RunningMongodProcess> process) {
    RunningMongodProcess mongod = process.current();
    ServerAddress address = mongod.getServerAddress();
    try {
      InetAddress host = InetAddress.getByName(address.getHost());
      if (de.flapdoodle.embed.mongo.runtime.Mongod.sendShutdown(host, address.getPort())) {
        mongod.shutDownCommandAlreadyExecuted();
      }
    } catch (UnknownHostException e) {
      // Flapdoodle's own stop runs when the process is closed
    }
    closeProcess(process);
  }

  static void closeProcess(AutoCloseable process) {
    try {
      process.close();
    } catch (RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw new IllegalStateException("Could not stop the embedded Mongo process", e);
    }
  }

  private static void registerShutdownHook() {
    if (!shutdownHookRegistered) {
      Runtime.getRuntime().addShutdownHook(
          new Thread(EmbeddedCedarMongo::stop, "embedded-cedar-mongo-shutdown"));
      shutdownHookRegistered = true;
    }
  }

  private static String valueOrDefault(@Nullable String value, String defaultValue) {
    return value == null || value.isBlank() ? defaultValue : value;
  }

}
