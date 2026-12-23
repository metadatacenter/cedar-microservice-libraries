package org.metadatacenter.server.logging.filter;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.server.logging.dbmodel.ApplicationCypherLog;
import org.metadatacenter.server.logging.dbmodel.ApplicationRequestLog;
import org.metadatacenter.server.logging.model.AppLogMessage;
import org.metadatacenter.server.logging.model.AppLogParam;
import org.metadatacenter.server.logging.model.AppLogSubType;
import org.metadatacenter.server.logging.model.AppLogType;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.metadatacenter.constant.CedarHeaderParameters.GLOBAL_REQUEST_ID_KEY;

/**
 * Ensures untrusted client headers (CEDAR-Global-Request-Id, CEDAR-Client-Session-Id) and
 * long request paths cannot exceed fixed MySQL VARCHAR column widths and dead-letter audit logs.
 */
class RequestIdAndLogColumnBoundsTest {

  private static ContainerRequestContext stubContext(String method, MultivaluedMap<String, String> headers, String path) {
    Map<String, Object> props = new HashMap<>();
    UriInfo uriInfo = (UriInfo) Proxy.newProxyInstance(
        UriInfo.class.getClassLoader(),
        new Class<?>[]{UriInfo.class},
        (proxy, m, args) -> switch (m.getName()) {
          case "getPath" -> path;
          case "getQueryParameters" -> new MultivaluedHashMap<String, String>();
          default -> null;
        });
    return (ContainerRequestContext) Proxy.newProxyInstance(
        ContainerRequestContext.class.getClassLoader(),
        new Class<?>[]{ContainerRequestContext.class},
        (proxy, m, args) -> switch (m.getName()) {
          case "getMethod" -> method;
          case "getHeaderString" -> headers.getFirst((String) args[0]);
          case "getHeaders" -> headers;
          case "getUriInfo" -> uriInfo;
          case "setProperty" -> { props.put((String) args[0], args[1]); yield null; }
          case "removeProperty" -> { props.remove((String) args[0]); yield null; }
          case "getProperty" -> props.get((String) args[0]);
          default -> null;
        });
  }

  @Test
  void filterReplacesOversizedOrControlCharacterGlobalRequestIdWithFreshUuid() throws Exception {
    for (String bad : new String[]{null, "", "   ", "x".repeat(37), "abc\ndef", "abc\u0000def"}) {
      assertFalse(RequestIdGeneratorFilter.isUsableGlobalRequestId(bad), "Expected rejected: " + bad);
      MultivaluedMap<String, String> headers = new MultivaluedHashMap<>();
      if (bad != null) {
        headers.add(GLOBAL_REQUEST_ID_KEY, bad);
      }
      ContainerRequestContext ctx = stubContext("GET", headers, "/templates");

      new RequestIdGeneratorFilter().filter(ctx);

      String assigned = headers.getFirst(GLOBAL_REQUEST_ID_KEY);
      assertNotNull(assigned);
      assertNotEquals(bad, assigned);
      assertEquals(36, assigned.length());
      UUID.fromString(assigned);
    }
  }

  @Test
  void filterPreservesValidGlobalRequestIdUpTo36Chars() throws Exception {
    String valid = "01234567-89ab-cdef-0123-456789abcdef";
    assertTrue(RequestIdGeneratorFilter.isUsableGlobalRequestId(valid));
    MultivaluedMap<String, String> headers = new MultivaluedHashMap<>();
    headers.add(GLOBAL_REQUEST_ID_KEY, valid);
    ContainerRequestContext ctx = stubContext("GET", headers, "/templates");

    new RequestIdGeneratorFilter().filter(ctx);

    assertEquals(valid, headers.getFirst(GLOBAL_REQUEST_ID_KEY));
  }

  @Test
  void requestAndCypherLogsTruncateOversizedClientFieldsToColumnWidths() {
    AppLogMessage start = new AppLogMessage(
        SystemComponent.SERVER_RESOURCE, AppLogType.REQUEST_FILTER, AppLogSubType.START,
        "g".repeat(100), "l".repeat(100))
        .param(AppLogParam.GLOBAL_REQUEST_ID_SOURCE, "request-extra")
        .param(AppLogParam.HTTP_METHOD, "PROPFIND")
        .param(AppLogParam.PATH, "/" + "p".repeat(500))
        .param(AppLogParam.CLIENT_SESSION_ID, "s".repeat(100));

    ApplicationRequestLog req = ApplicationRequestLog.fromAppRequestFilter(start);
    req.mergeStartLog(start);

    String storedGlobal = (String) ApplicationRequestLog.WRITTEN_COLUMNS.stream()
        .filter(c -> c.name().equals("globalRequestId")).findFirst().orElseThrow().value().apply(req);
    String storedSession = (String) ApplicationRequestLog.WRITTEN_COLUMNS.stream()
        .filter(c -> c.name().equals("clientSessionId")).findFirst().orElseThrow().value().apply(req);
    String storedMethod = (String) ApplicationRequestLog.WRITTEN_COLUMNS.stream()
        .filter(c -> c.name().equals("httpMethod")).findFirst().orElseThrow().value().apply(req);
    String storedPath = (String) ApplicationRequestLog.WRITTEN_COLUMNS.stream()
        .filter(c -> c.name().equals("path")).findFirst().orElseThrow().value().apply(req);

    assertEquals(36, storedGlobal.length());
    assertEquals(36, storedSession.length());
    assertEquals(6, storedMethod.length());
    assertEquals(350, storedPath.length());

    AppLogMessage cypherMsg = new AppLogMessage(
        SystemComponent.SERVER_RESOURCE, AppLogType.CYPHER_QUERY, AppLogSubType.FULL,
        "c".repeat(80), "r".repeat(80));
    cypherMsg.setDuration(Duration.ofMillis(5));
    ApplicationCypherLog cypher = ApplicationCypherLog.fromAppCypherLog(cypherMsg);
    String cypherGlobal = (String) ApplicationCypherLog.WRITTEN_COLUMNS.stream()
        .filter(c -> c.name().equals("globalRequestId")).findFirst().orElseThrow().value().apply(cypher);
    assertEquals(36, cypherGlobal.length());
  }
}
