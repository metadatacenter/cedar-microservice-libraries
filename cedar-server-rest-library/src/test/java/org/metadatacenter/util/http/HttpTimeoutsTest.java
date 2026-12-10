package org.metadatacenter.util.http;

import org.apache.hc.client5.http.fluent.Request;
import org.apache.hc.core5.http.ConnectionRequestTimeoutException;
import org.apache.hc.core5.http.HttpRequest;
import org.apache.hc.core5.http.NoHttpResponseException;
import org.apache.hc.core5.http.message.BasicHttpRequest;
import org.apache.hc.core5.http.protocol.HttpCoreContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.exception.CedarDependencyUnavailableException;
import org.metadatacenter.http.CedarResponseStatus;
import org.metadatacenter.rest.context.CedarRequestContext;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/**
 * A caller that finds the connection pool full has to be refused quickly. Apache's own default for
 * that wait is three minutes, taken before either the connect or the response timeout is consulted,
 * which is how a hop nominally bounded at 21 seconds held a worker for 201.
 *
 * <p>The pool-exhaustion tests use a pool of one against a server that accepts a connection and then
 * says nothing, so the second caller can only be waiting on the lease.
 */
@Tag("integration")
class HttpTimeoutsTest {

  private static final int LEASE_MILLIS = 200;
  private static final int RESPONSE_MILLIS = 5_000;
  private static final long LEASE_CEILING_MILLIS = 2_000;

  private final CedarRequestContext context = mock(CedarRequestContext.class);

  private ServerSocket server;
  private final List<Socket> accepted = new CopyOnWriteArrayList<>();
  private ExecutorService threads;
  private CountDownLatch connected;
  private HttpTimeouts timeouts;
  private String url;

  @BeforeEach
  void startSilentServer() throws IOException {
    server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
    threads = Executors.newFixedThreadPool(2);
    connected = new CountDownLatch(1);
    timeouts = new HttpTimeouts(1_000, LEASE_MILLIS, RESPONSE_MILLIS, 1, 1);
    url = "http://127.0.0.1:" + server.getLocalPort() + "/dependency";
    threads.submit(() -> {
      while (!server.isClosed()) {
        accepted.add(server.accept());
        connected.countDown();
      }
      return null;
    });
  }

  @AfterEach
  void stopSilentServer() throws IOException {
    server.close();
    for (Socket socket : accepted) {
      socket.close();
    }
    threads.shutdownNow();
  }

  @Test
  void aFullPoolFailsTheNextCallerOnTheLeaseTimeout() throws InterruptedException {
    occupyTheOnlyConnection();

    long start = System.nanoTime();
    assertThrows(ConnectionRequestTimeoutException.class,
        () -> timeouts.execute(Request.get(url)));
    assertWaitedNoLongerThanTheLease(start);
  }

  @Test
  void aFullPoolReachesTheCallerAsServiceUnavailable() throws InterruptedException {
    occupyTheOnlyConnection();

    long start = System.nanoTime();
    CedarDependencyUnavailableException exception = assertThrows(CedarDependencyUnavailableException.class,
        () -> ProxyUtil.proxyGet(url, context, timeouts));
    assertEquals(CedarResponseStatus.SERVICE_UNAVAILABLE, exception.getErrorPack().getStatus());
    assertWaitedNoLongerThanTheLease(start);
  }

  @Test
  void anOverrideCannotBypassTheClassPoolLimit() throws InterruptedException {
    occupyTheOnlyConnection();
    HttpTimeouts override = timeouts.with(new org.metadatacenter.config.OutboundTimeoutOverride(null, 9000));
    long start = System.nanoTime();
    assertThrows(ConnectionRequestTimeoutException.class, () -> override.execute(Request.get(url)));
    assertWaitedNoLongerThanTheLease(start);
  }

  /**
   * A lease timeout means the pool is full, so a repeat would queue on the same full pool and double
   * the wait. The timing tests above allow ten leases and cannot see one repeat, so the rule is held
   * where it is decided, beside an answerless GET that is repeated.
   */
  @Test
  void aLeaseTimeoutIsNotRepeatedThoughNothingWasAnswered() {
    HttpRequest get = new BasicHttpRequest("GET", "/dependency");

    assertTrue(HttpTimeouts.ANSWERLESS_ATTEMPT.retryRequest(get, new NoHttpResponseException("no answer"), 1,
        HttpCoreContext.create()), "a GET that was answered with nothing is repeated once");
    assertFalse(HttpTimeouts.ANSWERLESS_ATTEMPT.retryRequest(get, new ConnectionRequestTimeoutException("pool full"), 1,
        HttpCoreContext.create()), "a GET that timed out waiting for a pooled connection is not repeated");
  }

  /**
   * Takes the pool's single connection with a request the silent server never answers, and returns
   * only once the server has accepted it, so the next caller is certainly queueing for the lease
   * rather than racing the first request's connect.
   *
   * <p>This wait is a precondition, not a measurement. What the tests assert about timing is
   * {@link #assertWaitedNoLongerThanTheLease}, which runs after it; all this one has to do is not
   * expire while the accept loop waits for a thread. It was five seconds, which a loopback accept
   * clears in milliseconds on an idle machine and missed on a busy one, turning CPU starvation
   * during a full reactor build into a reported product failure. The ceiling is generous for that
   * reason: overshooting it costs nothing when the accept happens, and nothing about the contract
   * under test depends on the number.
   */
  private void occupyTheOnlyConnection() throws InterruptedException {
    threads.submit(() -> timeouts.execute(Request.get(url)));
    assertTrue(connected.await(60, TimeUnit.SECONDS), "the silent server never accepted a connection");
  }

  private void assertWaitedNoLongerThanTheLease(long startNanos) {
    long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000;
    assertTrue(elapsedMillis < LEASE_CEILING_MILLIS,
        "waited " + elapsedMillis + " ms for a connection the pool could not give");
  }
}
