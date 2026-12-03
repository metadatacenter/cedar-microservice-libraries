package org.metadatacenter.util.http;

import org.apache.hc.client5.http.ConnectTimeoutException;
import org.apache.hc.core5.http.ConnectionClosedException;
import org.apache.hc.core5.http.HttpRequest;
import org.apache.hc.core5.http.NoHttpResponseException;
import org.apache.hc.core5.http.message.BasicClassicHttpResponse;
import org.apache.hc.core5.http.message.BasicHttpRequest;
import org.apache.hc.core5.http.protocol.HttpCoreContext;
import org.apache.hc.core5.util.TimeValue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which failed attempts the outbound clients send again, decided where the strategy decides it.
 *
 * <p>Only a failure that proves the dependency answered nothing is repeated, and only once. A refused
 * or timed-out connect, a connection closed or reset without an answer, and no response at all all
 * prove it. A response timeout does not: the request arrived, and the dependency may still be working
 * on it.
 */
class HttpTimeoutsRetryDecisionTest {

  static Stream<Arguments> failures() {
    return Stream.of(
        Arguments.of("connect refused", new ConnectException("refused"), true),
        Arguments.of("connect timed out", new ConnectTimeoutException("connect timed out"), true),
        Arguments.of("no response", new NoHttpResponseException("no answer"), true),
        Arguments.of("closed before answering", new ConnectionClosedException("closed"), true),
        Arguments.of("connection reset", new SocketException("Connection reset"), true),
        Arguments.of("response timed out", new SocketTimeoutException("Read timed out"), false),
        Arguments.of("other failure", new IOException("unexpected"), false));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("failures")
  void aGetIsRepeatedOnceOnlyAfterAnAttemptThatAnsweredNothing(String name, IOException failure, boolean repeated) {
    HttpRequest get = new BasicHttpRequest("GET", "/dependency");

    assertEquals(repeated, HttpTimeouts.ANSWERLESS_ATTEMPT.retryRequest(get, failure, 1, HttpCoreContext.create()));
    assertFalse(HttpTimeouts.ANSWERLESS_ATTEMPT.retryRequest(get, failure, 2, HttpCoreContext.create()),
        "a repeat that also failed is not repeated again");
  }

  @Test
  void aWriteIsRepeatedOnlyWhenItIsConditional() {
    IOException reset = new SocketException("Connection reset");
    HttpRequest conditionalPut = new BasicHttpRequest("PUT", "/dependency");
    conditionalPut.addHeader("If-Match", "\"3\"");
    HttpRequest conditionalDelete = new BasicHttpRequest("DELETE", "/dependency");
    conditionalDelete.addHeader("If-Match", "\"3\"");
    HttpRequest conditionalPost = new BasicHttpRequest("POST", "/dependency");
    conditionalPost.addHeader("If-Match", "\"3\"");

    assertTrue(retried(conditionalPut, reset));
    assertTrue(retried(conditionalDelete, reset));
    assertFalse(retried(new BasicHttpRequest("PUT", "/dependency"), reset));
    assertFalse(retried(new BasicHttpRequest("DELETE", "/dependency"), reset));
    assertFalse(retried(conditionalPost, reset), "a POST has nothing to make its repeat safe");
  }

  @Test
  void aResponseIsNeverRepeatedAndARepeatIsNotDelayed() {
    BasicClassicHttpResponse unavailable = new BasicClassicHttpResponse(503);

    assertFalse(HttpTimeouts.ANSWERLESS_ATTEMPT.retryRequest(unavailable, 1, HttpCoreContext.create()));
    assertEquals(TimeValue.ZERO_MILLISECONDS,
        HttpTimeouts.ANSWERLESS_ATTEMPT.getRetryInterval(unavailable, 1, HttpCoreContext.create()));
  }

  private static boolean retried(HttpRequest request, IOException failure) {
    return HttpTimeouts.ANSWERLESS_ATTEMPT.retryRequest(request, failure, 1, HttpCoreContext.create());
  }
}
