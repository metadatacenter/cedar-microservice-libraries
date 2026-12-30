package org.metadatacenter.cedar.util.dw;

import io.dropwizard.db.DataSourceFactory;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.HibernateConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.SystemComponent;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocket;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertPathBuilderException;
import java.security.cert.CertificateException;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Proves MySQL Connector/J enforces TLS certificate verification under CEDAR's shipped defaults.
 *
 * <p>Uses a minimal local TCP server that speaks the MySQL Protocol v10 initial handshake with the
 * {@code CLIENT_SSL} capability flag and upgrades to TLS when Connector/J sends {@code SSLRequest}.
 * The JDBC properties come straight from {@code cedar-main.yml} through {@link CedarConfig} and
 * {@link CedarHibernateBundle#buildDataSourceFactory(HibernateConfig)}.
 */
@Tag("integration")
class MySqlTlsVerificationTest {

  private static final String STORE_PASSWORD = "test-store-password";
  private static final int CLIENT_LONG_PASSWORD = 0x0001;
  private static final int CLIENT_LONG_FLAG = 0x0004;
  private static final int CLIENT_PROTOCOL_41 = 0x0200;
  private static final int CLIENT_SSL = 0x0800;
  private static final int CLIENT_SECURE_CONNECTION = 0x8000;
  private static final int CLIENT_PLUGIN_AUTH_UPPER = 0x0008;

  @ParameterizedTest
  @EnumSource(value = SystemComponent.class, names = {"SERVER_MESSAGING", "SERVER_WORKER"})
  void nonDevelopmentDefaultsRefuseUntrustedSelfSignedCertificate(SystemComponent component, @TempDir Path tempDir)
      throws Exception {
    TlsMaterial tls = generateSelfSignedMaterial(tempDir);
    try (MockMySqlTlsServer server = new MockMySqlTlsServer(tls.serverContext())) {
      Map<String, String> environment = baseEnvironment(component, server.port());
      DataSourceFactory factory = buildDataSource(component, environment);

      assertEquals("VERIFY_CA", factory.getProperties().get("sslMode"));
      assertEquals("false", factory.getProperties().get("allowPublicKeyRetrieval"));

      SQLException failure = assertThrows(SQLException.class, () -> openJdbcConnection(factory));
      assertTrue(hasTlsVerificationFailure(failure),
          "Expected an SSL/PKIX certificate verification failure, but got: " + describeChain(failure));
      assertTrue(server.awaitConnection(), "Mock MySQL server never observed the client connection");
      assertTrue(server.tlsRequested.get(), "Connector/J must request TLS upgrade under default config");
      assertFalse(server.tlsHandshakeSucceeded.get(),
          "Untrusted self-signed certificate must not complete the TLS handshake");
    }
  }

  @Test
  void trustedCertificateInConfiguredTruststoreCompletesTlsHandshake(@TempDir Path tempDir) throws Exception {
    TlsMaterial tls = generateSelfSignedMaterial(tempDir);
    try (MockMySqlTlsServer server = new MockMySqlTlsServer(tls.serverContext())) {
      Map<String, String> environment = baseEnvironment(SystemComponent.SERVER_MESSAGING, server.port());
      environment.put("CEDAR_MYSQL_TRUSTSTORE_URL", tls.truststorePath().toUri().toString());
      environment.put("CEDAR_MYSQL_TRUSTSTORE_PASSWORD", STORE_PASSWORD);
      environment.put("CEDAR_MYSQL_TRUSTSTORE_TYPE", "PKCS12");
      DataSourceFactory factory = buildDataSource(SystemComponent.SERVER_MESSAGING, environment);

      // The mock server rejects authentication after TLS succeeds, so the failure must come from
      // our synthetic MySQL ERR packet rather than from an SSL/PKIX handshake error.
      SQLException failure = assertThrows(SQLException.class, () -> openJdbcConnection(factory));
      assertFalse(hasTlsVerificationFailure(failure),
          "Trusted certificate should pass TLS verification, but got: " + describeChain(failure));
      assertTrue(failure.getMessage() != null && failure.getMessage().contains("MOCK_AUTH_REJECTED"),
          "Expected mock auth rejection after TLS handshake, but got: " + describeChain(failure));
      assertTrue(server.awaitConnection(), "Mock MySQL server never observed the client connection");
      assertTrue(server.tlsRequested.get(), "Connector/J must request TLS upgrade under VERIFY_CA");
      assertTrue(server.tlsHandshakeSucceeded.get(),
          "TLS handshake must succeed once the server cert is in the configured truststore");
      assertTrue(server.authPacketReceived.get(),
          "Connector/J must send the encrypted HandshakeResponse41 after TLS verification succeeds");
    }
  }

  @Test
  void developerProfileOptOutConnectsWithoutTlsUpgrade(@TempDir Path tempDir) throws Exception {
    TlsMaterial tls = generateSelfSignedMaterial(tempDir);
    try (MockMySqlTlsServer server = new MockMySqlTlsServer(tls.serverContext())) {
      Map<String, String> environment = baseEnvironment(SystemComponent.SERVER_WORKER, server.port());
      environment.put("CEDAR_MYSQL_SSL_MODE", "DISABLED");
      environment.put("CEDAR_MYSQL_ALLOW_PUBLIC_KEY_RETRIEVAL", "true");
      DataSourceFactory factory = buildDataSource(SystemComponent.SERVER_WORKER, environment);

      SQLException failure = assertThrows(SQLException.class, () -> openJdbcConnection(factory));
      assertFalse(hasTlsVerificationFailure(failure),
          "Disabled TLS opt-out should not fail TLS verification, but got: " + describeChain(failure));
      assertTrue(failure.getMessage() != null && failure.getMessage().contains("MOCK_AUTH_REJECTED"),
          "Expected mock auth rejection over plaintext, but got: " + describeChain(failure));
      assertTrue(server.awaitConnection(), "Mock MySQL server never observed the client connection");
      assertFalse(server.tlsRequested.get(), "Connector/J must not request TLS when CEDAR_MYSQL_SSL_MODE=DISABLED");
      assertTrue(server.authPacketReceived.get(), "Connector/J must proceed directly to plaintext auth packet");
    }
  }

  private static Map<String, String> baseEnvironment(SystemComponent component, int port) {
    Map<String, String> env = CedarEnvironmentVariableProvider.getFor(component);
    String prefix = component == SystemComponent.SERVER_MESSAGING ? "CEDAR_MESSAGING_MYSQL" : "CEDAR_LOG_MYSQL";
    env.put(prefix + "_HOST", "127.0.0.1");
    env.put(prefix + "_PORT", String.valueOf(port));
    env.put(prefix + "_USER", "cedar_tls_test");
    env.put(prefix + "_PASSWORD", "test-password");
    env.remove("CEDAR_MYSQL_SSL_MODE");
    env.remove("CEDAR_MYSQL_ALLOW_PUBLIC_KEY_RETRIEVAL");
    env.remove("CEDAR_MYSQL_SERVER_TIMEZONE");
    env.remove("CEDAR_MYSQL_TRUSTSTORE_URL");
    env.remove("CEDAR_MYSQL_TRUSTSTORE_PASSWORD");
    env.remove("CEDAR_MYSQL_TRUSTSTORE_TYPE");
    return env;
  }

  private static DataSourceFactory buildDataSource(SystemComponent component, Map<String, String> environment) {
    CedarConfig config = CedarConfig.buildForEnvironment(environment);
    HibernateConfig db = component == SystemComponent.SERVER_MESSAGING
        ? config.getMessagingServerConfig() : config.getDBLoggingConfig();
    return CedarHibernateBundle.buildDataSourceFactory(db);
  }

  private static void openJdbcConnection(DataSourceFactory factory) throws SQLException {
    Properties props = new Properties();
    props.setProperty("user", factory.getUser());
    props.setProperty("password", factory.getPassword());
    props.setProperty("connectTimeout", "5000");
    props.setProperty("socketTimeout", "5000");
    factory.getProperties().forEach((k, v) -> {
      if (!k.startsWith("hibernate.")) {
        props.setProperty(k, v);
      }
    });
    try (var ignored = DriverManager.getConnection(factory.getUrl(), props)) {
      // Connection is expected to throw before reaching here.
    }
  }

  private static boolean hasTlsVerificationFailure(Throwable failure) {
    for (Throwable t = failure; t != null; t = t.getCause()) {
      if (t instanceof SSLHandshakeException
          || t instanceof CertPathBuilderException
          || t instanceof CertificateException) {
        return true;
      }
      String msg = t.getMessage();
      if (msg != null && (msg.contains("PKIX") || msg.contains("unable to find valid certification path"))) {
        return true;
      }
    }
    return false;
  }

  private static String describeChain(Throwable failure) {
    StringBuilder sb = new StringBuilder();
    for (Throwable t = failure; t != null; t = t.getCause()) {
      if (!sb.isEmpty()) {
        sb.append(" -> ");
      }
      sb.append(t.getClass().getName()).append(": ").append(t.getMessage());
    }
    return sb.toString();
  }

  private record TlsMaterial(SSLContext serverContext, Path truststorePath) {
  }

  private static TlsMaterial generateSelfSignedMaterial(Path tempDir) throws Exception {
    Path keystorePath = tempDir.resolve("mysql-server.p12");
    Path certPath = tempDir.resolve("mysql-server.cer");
    Path truststorePath = tempDir.resolve("mysql-truststore.p12");
    String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();

    runTool(List.of(
        keytool, "-genkeypair",
        "-alias", "mysql-test",
        "-keyalg", "RSA",
        "-keysize", "2048",
        "-validity", "2",
        "-dname", "CN=untrusted-mysql.test",
        "-ext", "SAN=IP:127.0.0.1,DNS:localhost",
        "-storetype", "PKCS12",
        "-keystore", keystorePath.toString(),
        "-storepass", STORE_PASSWORD,
        "-keypass", STORE_PASSWORD
    ));
    runTool(List.of(
        keytool, "-exportcert",
        "-alias", "mysql-test",
        "-keystore", keystorePath.toString(),
        "-storepass", STORE_PASSWORD,
        "-file", certPath.toString()
    ));
    runTool(List.of(
        keytool, "-importcert",
        "-noprompt",
        "-alias", "mysql-test-ca",
        "-file", certPath.toString(),
        "-storetype", "PKCS12",
        "-keystore", truststorePath.toString(),
        "-storepass", STORE_PASSWORD
    ));

    KeyStore keyStore = KeyStore.getInstance("PKCS12");
    try (InputStream in = Files.newInputStream(keystorePath)) {
      keyStore.load(in, STORE_PASSWORD.toCharArray());
    }
    KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    kmf.init(keyStore, STORE_PASSWORD.toCharArray());
    SSLContext context = SSLContext.getInstance("TLS");
    context.init(kmf.getKeyManagers(), null, null);
    return new TlsMaterial(context, truststorePath);
  }

  private static void runTool(List<String> command) throws Exception {
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    int exit = process.waitFor();
    if (exit != 0) {
      throw new IllegalStateException("Command failed (" + exit + "): " + command + "\n" + output);
    }
  }

  /**
   * Minimal MySQL Protocol v10 server that advertises {@code CLIENT_SSL}, performs a real TLS
   * upgrade on {@code SSLRequest}, and rejects authentication with an explicit ERR packet once
   * the client reaches the auth step.
   */
  private static final class MockMySqlTlsServer implements AutoCloseable {
    private final ServerSocket serverSocket;
    private final SSLContext sslContext;
    private final Thread worker;
    private final CountDownLatch handled = new CountDownLatch(1);
    final AtomicBoolean tlsRequested = new AtomicBoolean();
    final AtomicBoolean tlsHandshakeSucceeded = new AtomicBoolean();
    final AtomicBoolean authPacketReceived = new AtomicBoolean();

    MockMySqlTlsServer(SSLContext sslContext) throws IOException {
      this.sslContext = sslContext;
      this.serverSocket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
      this.worker = new Thread(this::serveOnce, "mock-mysql-tls-server");
      this.worker.setDaemon(true);
      this.worker.start();
    }

    int port() {
      return serverSocket.getLocalPort();
    }

    boolean awaitConnection() throws InterruptedException {
      return handled.await(5, TimeUnit.SECONDS);
    }

    private void serveOnce() {
      try (Socket client = serverSocket.accept()) {
        client.setSoTimeout(5000);
        OutputStream out = client.getOutputStream();
        DataInputStream in = new DataInputStream(client.getInputStream());

        writePacket(out, 0, initialHandshakePayload());
        byte[] response = readPacket(in);
        if (response.length >= 4) {
          int clientFlags = (response[0] & 0xFF) | ((response[1] & 0xFF) << 8);
          if ((clientFlags & CLIENT_SSL) != 0 && response.length == 32) {
            tlsRequested.set(true);
            SSLSocket tlsSocket = (SSLSocket) sslContext.getSocketFactory()
                .createSocket(client, client.getInetAddress().getHostAddress(), client.getPort(), true);
            tlsSocket.setUseClientMode(false);
            tlsSocket.startHandshake();
            tlsHandshakeSucceeded.set(tlsSocket.getSession().isValid());

            DataInputStream tlsIn = new DataInputStream(tlsSocket.getInputStream());
            OutputStream tlsOut = tlsSocket.getOutputStream();
            readPacket(tlsIn);
            authPacketReceived.set(true);
            writePacket(tlsOut, 3, mockAuthErrorPayload());
            return;
          }
          authPacketReceived.set(true);
          writePacket(out, 2, mockAuthErrorPayload());
        }
      } catch (IOException ignored) {
        // Expected when the client aborts the TLS handshake on an untrusted certificate.
      } finally {
        handled.countDown();
      }
    }

    private static byte[] initialHandshakePayload() throws IOException {
      ByteArrayOutputStream payload = new ByteArrayOutputStream();
      payload.write(0x0a); // protocol version 10
      payload.write("8.4.13\0".getBytes(StandardCharsets.US_ASCII));
      payload.write(new byte[]{1, 0, 0, 0}); // connection id
      payload.write("12345678".getBytes(StandardCharsets.US_ASCII)); // auth-plugin-data-part-1
      payload.write(0x00); // filler
      int lowerCaps = CLIENT_LONG_PASSWORD | CLIENT_LONG_FLAG | CLIENT_PROTOCOL_41
          | CLIENT_SSL | CLIENT_SECURE_CONNECTION;
      payload.write(lowerCaps & 0xFF);
      payload.write((lowerCaps >>> 8) & 0xFF);
      payload.write(0x2d); // utf8mb4_general_ci
      payload.write(new byte[]{0x02, 0x00}); // status flags
      payload.write(CLIENT_PLUGIN_AUTH_UPPER & 0xFF);
      payload.write((CLIENT_PLUGIN_AUTH_UPPER >>> 8) & 0xFF);
      payload.write(21); // auth plugin data length
      payload.write(new byte[10]); // reserved
      payload.write("abcdefghijkl\0".getBytes(StandardCharsets.US_ASCII)); // auth-plugin-data-part-2
      payload.write("mysql_native_password\0".getBytes(StandardCharsets.US_ASCII));
      return payload.toByteArray();
    }

    private static byte[] mockAuthErrorPayload() throws IOException {
      ByteArrayOutputStream payload = new ByteArrayOutputStream();
      payload.write(0xFF); // ERR_Packet header
      payload.write(0x15); // error code 1045 (0x0415)
      payload.write(0x04);
      payload.write('#');
      payload.write("28000".getBytes(StandardCharsets.US_ASCII));
      payload.write("MOCK_AUTH_REJECTED".getBytes(StandardCharsets.US_ASCII));
      return payload.toByteArray();
    }

    private static void writePacket(OutputStream out, int sequenceId, byte[] payload) throws IOException {
      int len = payload.length;
      out.write(len & 0xFF);
      out.write((len >>> 8) & 0xFF);
      out.write((len >>> 16) & 0xFF);
      out.write(sequenceId & 0xFF);
      out.write(payload);
      out.flush();
    }

    private static byte[] readPacket(DataInputStream in) throws IOException {
      byte[] header = new byte[4];
      in.readFully(header);
      int len = (header[0] & 0xFF) | ((header[1] & 0xFF) << 8) | ((header[2] & 0xFF) << 16);
      byte[] payload = new byte[len];
      in.readFully(payload);
      return payload;
    }

    @Override
    public void close() throws IOException {
      serverSocket.close();
      try {
        worker.join(2000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }
}
