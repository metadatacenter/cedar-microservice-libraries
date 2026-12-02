package org.metadatacenter.util.http;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.rest.context.CedarRequestContext;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The headers a proxied call carries to the service behind it.
 *
 * <p>A downstream service authorizes the call with the caller's credentials and correlates its log
 * lines with the caller's through the request identifiers, so every call made on behalf of a request
 * forwards both. A conditional write forwards the If-Match it is conditional on, and a read asks for
 * the identity coding, so that the public response layer chooses the content coding once.
 */
@Tag("integration")
class ProxyUtilRequestHeadersTest {

  private static final Map<String, String> CALLER = Map.of(
      "Authorization", "apiKey caller-key",
      "CEDAR-Debug", "true",
      "CEDAR-Client-Session-Id", "session-1",
      "CEDAR-Global-Request-Id", "global-1",
      "CEDAR-Local-Request-Id", "local-1");

  private final List<Headers> received = new CopyOnWriteArrayList<>();
  private HttpServer server;
  private String url;

  @BeforeEach
  void startTheService() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      received.add(exchange.getRequestHeaders());
      exchange.getRequestBody().readAllBytes();
      exchange.sendResponseHeaders(204, -1);
      exchange.close();
    });
    server.start();
    url = "http://127.0.0.1:" + server.getAddress().getPort() + "/artifact";
  }

  @AfterEach
  void stopTheService() {
    server.stop(0);
  }

  @Test
  void everyCallOnBehalfOfARequestForwardsItsCredentialsAndIdentifiers() throws Exception {
    CedarRequestContext context = caller("\"3\"");

    consume(ProxyUtil.proxyGet(url, context));
    consume(ProxyUtil.proxyGet(url, context, HttpTimeouts.BATCH));
    consume(ProxyUtil.proxyGet(url, context, Map.of("Accept", "application/json")));
    consume(ProxyUtil.proxyPost(url, context, "{}"));
    consume(ProxyUtil.proxyPatch(url, context, "{}"));
    consume(ProxyUtil.proxyPut(url, context, "{}"));
    consume(ProxyUtil.proxyDelete(url, context));

    assertEquals(7, received.size());
    for (Headers headers : received) {
      CALLER.forEach((name, value) -> assertEquals(value, headers.getFirst(name), name));
    }
  }

  @Test
  void aHeaderTheCallerDidNotSendIsNotForwarded() throws Exception {
    CedarRequestContext context = mock(CedarRequestContext.class);

    consume(ProxyUtil.proxyGet(url, context));
    consume(ProxyUtil.proxyPut(url, context, "{}"));
    consume(ProxyUtil.proxyDelete(url, context));

    for (Headers headers : received) {
      for (String name : CALLER.keySet()) {
        assertFalse(headers.containsKey(name), name + " was forwarded although the caller sent none");
      }
      assertFalse(headers.containsKey("If-Match"));
    }
  }

  @Test
  void aConditionalWriteForwardsTheIfMatchItIsConditionalOn() throws Exception {
    CedarRequestContext context = caller("\"3\"");

    consume(ProxyUtil.proxyPut(url, context, "{}"));
    consume(ProxyUtil.proxyDelete(url, context));
    consume(ProxyUtil.proxyPut(url, context, "{}", "\"7\""));
    consume(ProxyUtil.proxyDelete(url, context, "\"8\""));

    assertEquals(List.of("\"3\"", "\"3\"", "\"7\"", "\"8\""),
        received.stream().map(headers -> headers.getFirst("If-Match")).toList());
  }

  @Test
  void aReadAsksForTheIdentityCodingAndCarriesTheHeadersItWasGiven() throws Exception {
    CedarRequestContext context = caller(null);

    consume(ProxyUtil.proxyGet(url, context));
    consume(ProxyUtil.proxyGet(url, context, Map.of("Accept", "application/x-yaml")));
    consume(ProxyUtil.proxyGet(url, Map.of("Accept", "text/plain")));

    assertEquals(List.of("identity", "identity", "identity"),
        received.stream().map(headers -> headers.getFirst("Accept-Encoding")).toList());
    assertEquals("application/x-yaml", received.get(1).getFirst("Accept"));
    assertEquals("text/plain", received.get(2).getFirst("Accept"));
    assertNull(received.get(2).getFirst("Authorization"), "a call without a context carries no credentials");
  }

  @Test
  void aFormPostCarriesTheHeadersItWasGiven() throws Exception {
    consume(ProxyUtil.proxyPost(url, Map.of("Authorization", "Basic external"), "a=b"));

    assertEquals("Basic external", received.get(0).getFirst("Authorization"));
  }

  private static CedarRequestContext caller(String ifMatch) {
    CedarRequestContext context = mock(CedarRequestContext.class);
    when(context.getAuthorizationHeader()).thenReturn(CALLER.get("Authorization"));
    when(context.getDebugHeader()).thenReturn(CALLER.get("CEDAR-Debug"));
    when(context.getClientSessionIdHeader()).thenReturn(CALLER.get("CEDAR-Client-Session-Id"));
    when(context.getGlobalRequestIdHeader()).thenReturn(CALLER.get("CEDAR-Global-Request-Id"));
    when(context.getLocalRequestIdHeader()).thenReturn(CALLER.get("CEDAR-Local-Request-Id"));
    when(context.getIfMatchHeader()).thenReturn(ifMatch);
    return context;
  }

  private static void consume(ClassicHttpResponse response) throws Exception {
    try (response) {
      EntityUtils.consume(response.getEntity());
    }
  }
}
