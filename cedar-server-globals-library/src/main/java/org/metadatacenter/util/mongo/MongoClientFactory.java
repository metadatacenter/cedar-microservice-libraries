package org.metadatacenter.util.mongo;

import com.mongodb.MongoClientSettings;
import com.mongodb.MongoCredential;
import com.mongodb.ServerAddress;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import org.metadatacenter.config.CedarTestRuntime;
import org.metadatacenter.config.MongoConnection;

import java.util.Collections;
import java.util.OptionalLong;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;

public class MongoClientFactory {

  private final MongoConnection mongoConnection;

  private @Nullable MongoClient mongoClient;

  static final long MIN_TEST_READ_TIMEOUT_MILLIS = 5_000;

  public MongoClientFactory(MongoConnection mongoConnection) {
    this.mongoConnection = mongoConnection;
  }

  public void buildClient() {
    this.mongoClient = MongoClients.create(buildSettings());
  }

  MongoClientSettings buildSettings() {
    ServerAddress address = new ServerAddress(mongoConnection.getHost(), mongoConnection.getPort());
    MongoCredential credential = MongoCredential.createScramSha1Credential(
        mongoConnection.getUser(),
        mongoConnection.getDatabaseName(),
        mongoConnection.getPassword().toCharArray()
    );

    OptionalLong testTimeout = CedarTestRuntime.dependencyTimeoutMillis();
    long serverSelectionTimeout = testTimeout.orElse(mongoConnection.getServerSelectionTimeoutMillis());
    long connectTimeout = testTimeout.orElse(mongoConnection.getConnectTimeoutMillis());
    long readTimeout = testTimeout.isPresent()
        ? testReadTimeoutMillis(testTimeout.getAsLong())
        : mongoConnection.getReadTimeoutMillis();
    long poolWaitTimeout = testTimeout.orElse(mongoConnection.getPoolWaitTimeoutMillis());

    return MongoClientSettings.builder()
        .applyToClusterSettings(builder -> builder.hosts(Collections.singletonList(address)))
        .applyToClusterSettings(
            builder -> builder.serverSelectionTimeout(serverSelectionTimeout, TimeUnit.MILLISECONDS))
        .applyToSocketSettings(builder -> builder
            .connectTimeout(connectTimeout, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeout, TimeUnit.MILLISECONDS))
        .applyToConnectionPoolSettings(builder -> builder
            .maxWaitTime(poolWaitTimeout, TimeUnit.MILLISECONDS)
            .maxSize(mongoConnection.getMaxPoolSize()))
        .credential(credential)
        .build();
  }

  /**
   * A test JVM shortens every wait so an outage reaches its exception path quickly, but a read from a
   * healthy embedded server is not an outage: dropping or building an index can take longer than the
   * one-second test timeout while a parallel build loads the machine.
   */
  static long testReadTimeoutMillis(long dependencyTimeoutMillis) {
    return Math.max(dependencyTimeoutMillis, MIN_TEST_READ_TIMEOUT_MILLIS);
  }

  /** The client {@link #buildClient()} built. Reading it before then is a wiring defect. */
  public MongoClient getClient() {
    MongoClient client = mongoClient;
    if (client == null) {
      throw new IllegalStateException("The Mongo client is read before it was built");
    }
    return client;
  }
}
