package org.metadatacenter.util.http;

import org.apache.hc.client5.http.SystemDefaultDnsResolver;
import org.apache.hc.client5.http.fluent.Request;
import org.apache.hc.core5.concurrent.ComplexCancellable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.metadatacenter.config.OutboundCallClassConfig;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A call cancelled at each point it can be waiting at. The pool holds one connection, so a call that
 * kept it, or lost it, leaves the next call with nothing to lease.
 */
@Tag("integration")
@Timeout(60)
class HttpTimeoutsCancellationTest {

  private static final byte[] ANSWER = "HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n"
      .getBytes(StandardCharsets.US_ASCII);

  private final HttpTimeouts timeouts = new HttpTimeouts(30_000, 30_000, 30_000, 1, 1);
  private final AtomicInteger connections = new AtomicInteger();
  private final AtomicInteger requests = new AtomicInteger();
  private final CountDownLatch finish = new CountDownLatch(1);
  private final ComplexCancellable canceller = new ComplexCancellable();
  private volatile CountDownLatch answering = new CountDownLatch(1);
  private ServerSocket server;

  @BeforeEach
  void start() throws IOException {
    server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
    Thread.ofVirtual().start(() -> {
      while (!server.isClosed()) {
        try {
          Socket socket = server.accept();
          connections.incrementAndGet();
          Thread.ofVirtual().start(() -> serve(socket));
        } catch (IOException closed) {
          return;
        }
      }
    });
  }

  @AfterEach
  void stop() throws IOException {
    finish.countDown();
    server.close();
  }

  private void serve(Socket socket) {
    try (socket) {
      InputStream in = socket.getInputStream();
      OutputStream out = socket.getOutputStream();
      StringBuilder head = new StringBuilder();
      while (head.indexOf("\r\n\r\n") < 0) {
        int read = in.read();
        if (read < 0) return;
        head.append((char) read);
      }
      requests.incrementAndGet();
      if (head.indexOf("/signal") >= 0) {
        answering.countDown();
      } else if (head.indexOf("/silent") >= 0) {
        finish.await();
      } else if (head.indexOf("/endless") >= 0) {
        out.write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        do {
          out.write(' ');
        } while (!finish.await(1, TimeUnit.MILLISECONDS));
      }
      out.write(ANSWER);
    } catch (IOException | InterruptedException hungUp) {
      // The client closed the connection, or the test is over.
    }
  }

  private Request get(String path) {
    return Request.get("http://127.0.0.1:" + server.getLocalPort() + path);
  }

  private static <T> FutureTask<T> start(Callable<T> call) {
    FutureTask<T> task = new FutureTask<>(call);
    Thread.ofVirtual().start(task);
    return task;
  }

  private void awaitRequests(int count) throws InterruptedException {
    while (requests.get() < count) {
      Thread.sleep(5);
    }
  }

  /** The cancelled call has finished, so any repeat it was going to make has been made. */
  private void failedWithoutARepeat(FutureTask<?> call, int sent) {
    ExecutionException failure = assertThrows(ExecutionException.class, () -> call.get(10, TimeUnit.SECONDS));
    assertInstanceOf(InterruptedIOException.class, failure.getCause());
    assertEquals(sent, requests.get(), "a cancelled call must not be sent again");
  }

  private void thePoolStillServes() throws IOException {
    assertEquals(204, timeouts.execute(get("/")).getCode());
  }

  @Test
  void aCallWaitingForItsAnswer() throws Exception {
    FutureTask<?> call = start(() -> timeouts.execute(get("/silent"), canceller));
    awaitRequests(1);
    canceller.cancel();
    failedWithoutARepeat(call, 1);
    thePoolStillServes();
  }

  @Test
  void aCallWhoseAnswerNeverEnds() throws Exception {
    FutureTask<?> call = start(() -> timeouts.execute(get("/endless"), canceller));
    awaitRequests(1);
    Thread.sleep(100);
    canceller.cancel();
    failedWithoutARepeat(call, 1);
    thePoolStillServes();
  }

  @Test
  void aCallWaitingForAConnection() throws Exception {
    FutureTask<?> holder = start(() -> timeouts.execute(get("/silent")));
    awaitRequests(1);
    FutureTask<?> call = start(() -> timeouts.execute(get("/"), canceller));
    Thread.sleep(100);
    canceller.cancel();
    failedWithoutARepeat(call, 1);
    finish.countDown();
    holder.get(10, TimeUnit.SECONDS);
    thePoolStillServes();
  }

  @Test
  void aCallLookingUpItsHostNameNeverConnects() throws Exception {
    CountDownLatch looking = new CountDownLatch(1);
    CountDownLatch found = new CountDownLatch(1);
    HttpTimeouts slowNames = new HttpTimeouts(new OutboundCallClassConfig(30_000, 30_000, 30_000, 1, 1),
        new SystemDefaultDnsResolver() {
          @Override
          public InetAddress[] resolve(String host) throws UnknownHostException {
            looking.countDown();
            try {
              found.await();
            } catch (InterruptedException e) {
              throw new UnknownHostException(host);
            }
            return new InetAddress[] {InetAddress.getByName("127.0.0.1")};
          }
        });
    Request request = Request.get("http://slow.example:" + server.getLocalPort() + "/");
    FutureTask<?> call = start(() -> slowNames.execute(request, canceller));
    looking.await();
    canceller.cancel();
    found.countDown();
    failedWithoutARepeat(call, 0);
    assertEquals(204, slowNames.execute(request).getCode());
    assertEquals(1, connections.get(), "only the later call may have connected");
  }

  @Test
  void aCallCancelledBeforeItStarts() throws Exception {
    canceller.cancel();
    failedWithoutARepeat(start(() -> timeouts.execute(get("/"), canceller)), 0);
    thePoolStillServes();
  }

  /** Cancelling sweeps across the moment the connection is handed over, a little later each round. */
  @Test
  void aCallCancelledAsTheConnectionItWaitsForIsReturned() throws Exception {
    for (int round = 0; round < 1_500; round++) {
      ComplexCancellable late = new ComplexCancellable();
      answering = new CountDownLatch(1);
      FutureTask<?> holder = start(() -> timeouts.execute(get("/signal")));
      answering.await();
      FutureTask<?> waiter = start(() -> timeouts.execute(get("/"), late));
      long cancelAt = System.nanoTime() + round % 300 * 2_000L;
      while (System.nanoTime() < cancelAt) {
        Thread.onSpinWait();
      }
      late.cancel();
      holder.get(10, TimeUnit.SECONDS);
      try {
        waiter.get(10, TimeUnit.SECONDS);
      } catch (ExecutionException cancelled) {
        // Whichever came first, the connection has to be back in the pool.
      }
    }
    thePoolStillServes();
  }

  @Test
  void aCallThatFinishesIsUnaffectedByALaterCancellation() throws Exception {
    assertEquals(204, timeouts.execute(get("/"), canceller).getCode());
    assertTrue(canceller.cancel());
    thePoolStillServes();
  }
}
