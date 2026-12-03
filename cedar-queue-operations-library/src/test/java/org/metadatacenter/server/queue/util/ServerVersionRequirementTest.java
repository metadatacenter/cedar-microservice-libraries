package org.metadatacenter.server.queue.util;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The connectivity check refuses a server that answers but is older than the queues require.
 *
 * <p>No Redis old enough to fail the check can be started here, so a stub speaking the Redis
 * protocol answers PING and reports whatever version a test gives it. Every other command it
 * acknowledges with OK.
 */
@Tag("integration")
@Timeout(30)
class ServerVersionRequirementTest {

  @Test
  void aServerOlderThanTheMinimumIsRefused() throws Exception {
    try (StubRedis stub = new StubRedis("redis_version:2.4.18\r\n")) {
      PermissionQueueService queue = new PermissionQueueService(QueueTestConfig.onPort(stub.port()));
      try {
        IllegalStateException refusal = assertThrows(IllegalStateException.class, queue::verifyConnectivity);
        assertEquals("Redis 2.4.18 is older than the 2.6.0 these queues require", refusal.getMessage());
      } finally {
        queue.close();
      }
    }
  }

  @Test
  void aServerAtTheMinimumIsAccepted() throws Exception {
    try (StubRedis stub = new StubRedis("redis_version:2.6.0\r\n")) {
      PermissionQueueService queue = new PermissionQueueService(QueueTestConfig.onPort(stub.port()));
      try {
        assertDoesNotThrow(queue::verifyConnectivity);
      } finally {
        queue.close();
      }
    }
  }

  /** A server that reports no version is not evidence of an unsupported one, so it is accepted. */
  @Test
  void aServerThatReportsNoVersionIsAccepted() throws Exception {
    try (StubRedis stub = new StubRedis("redis_mode:standalone\r\n")) {
      PermissionQueueService queue = new PermissionQueueService(QueueTestConfig.onPort(stub.port()));
      try {
        assertDoesNotThrow(queue::verifyConnectivity);
      } finally {
        queue.close();
      }
    }
  }

  /** Answers PING with PONG, INFO with the configured server section, and anything else with OK. */
  private static final class StubRedis implements AutoCloseable {
    private final ServerSocket listener;
    private final String serverSection;
    private final Thread acceptor;

    StubRedis(String serverSection) throws IOException {
      this.serverSection = "# Server\r\n" + serverSection;
      listener = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
      acceptor = new Thread(this::accept, "queue-test-stub-redis");
      acceptor.setDaemon(true);
      acceptor.start();
    }

    int port() {
      return listener.getLocalPort();
    }

    private void accept() {
      while (!listener.isClosed()) {
        try {
          Socket socket = listener.accept();
          Thread connection = new Thread(() -> serve(socket), "queue-test-stub-redis-connection");
          connection.setDaemon(true);
          connection.start();
        } catch (IOException e) {
          return;
        }
      }
    }

    private void serve(Socket socket) {
      try (socket;
           BufferedReader in = new BufferedReader(
               new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
        OutputStream out = socket.getOutputStream();
        String header;
        while ((header = in.readLine()) != null) {
          if (!header.startsWith("*")) {
            continue;
          }
          int count = Integer.parseInt(header.substring(1));
          List<String> command = new ArrayList<>();
          for (int i = 0; i < count; i++) {
            in.readLine();
            command.add(in.readLine());
          }
          out.write(reply(command).getBytes(StandardCharsets.UTF_8));
          out.flush();
        }
      } catch (IOException e) {
        // The client went away.
      }
    }

    private String reply(List<String> command) {
      String name = command.isEmpty() ? "" : command.get(0).toUpperCase(Locale.ROOT);
      return switch (name) {
        case "PING" -> "+PONG\r\n";
        case "INFO" -> "$" + serverSection.getBytes(StandardCharsets.UTF_8).length + "\r\n" + serverSection + "\r\n";
        default -> "+OK\r\n";
      };
    }

    @Override
    public void close() throws IOException {
      listener.close();
    }
  }
}
