package org.metadatacenter.util.http;

import org.jspecify.annotations.Nullable;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.commons.codec.CharEncoding;
import org.apache.hc.client5.http.fluent.Request;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.ParseException;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.metadatacenter.constant.CedarHeaderParameters;
import org.metadatacenter.constant.HttpConstants;
import org.metadatacenter.exception.CedarBadRequestException;
import org.metadatacenter.exception.CedarDependencyUnavailableException;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.util.json.JsonMapper;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.ws.rs.core.HttpHeaders;
import java.io.IOException;
import java.util.Map;

/**
 * The proxied calls one CEDAR service makes to another, and the calls that leave the estate.
 *
 * <p>Which of those a call is follows from whether it carries a {@link CedarRequestContext}. A hop
 * to another CEDAR service forwards the caller's identity and correlation headers, so it has a
 * context; a call to a registry CEDAR does not operate has nobody to forward and takes a plain
 * header map instead. The overloads without a context are therefore bounded by the external class
 * of call rather than the interactive one.
 */
public class ProxyUtil {

  public static final String ZERO_LENGTH = "0";

  public static ClassicHttpResponse proxyGet(String url, CedarRequestContext context) throws CedarProcessingException {
    return proxyGet(url, context, HttpTimeouts.INTERACTIVE);
  }

  public static ClassicHttpResponse proxyGet(String url, CedarRequestContext context, HttpTimeouts timeouts)
      throws CedarProcessingException {
    Request proxyRequest = Request.get(url);
    copyHeaders(proxyRequest, context);
    requestIdentityEncoding(proxyRequest);
    try {
      return timeouts.withoutRedirects().execute(proxyRequest);
    } catch (IOException e) {
      throw dependencyUnavailable(e);
    }
  }

  public static ClassicHttpResponse proxyGet(String url, CedarRequestContext context, Map<String, String> additionalHeaders) throws CedarProcessingException {
    Request proxyRequest = Request.get(url);
    copyHeaders(proxyRequest, context);
    copyHeaders(proxyRequest, additionalHeaders);
    requestIdentityEncoding(proxyRequest);
    try {
      return HttpTimeouts.NO_REDIRECT_INTERACTIVE.execute(proxyRequest);
    } catch (IOException e) {
      throw dependencyUnavailable(e);
    }
  }

  public static ClassicHttpResponse proxyGet(String url, Map<String, String> additionalHeaders) throws CedarProcessingException {
    Request proxyRequest = Request.get(url);
    copyHeaders(proxyRequest, additionalHeaders);
    requestIdentityEncoding(proxyRequest);
    try {
      return HttpTimeouts.EXTERNAL.execute(proxyRequest);
    } catch (IOException e) {
      throw dependencyUnavailable(e);
    }
  }

  public static ClassicHttpResponse proxyDelete(String url, CedarRequestContext context) throws CedarProcessingException {
    return proxyDelete(url, context, context.getIfMatchHeader());
  }

  public static ClassicHttpResponse proxyDelete(String url, CedarRequestContext context, @Nullable String ifMatch)
      throws CedarProcessingException {
    // HttpClient 5 sets Content-Length itself from the (empty) body; adding it explicitly, as the
    // HttpClient 4 code did, makes the client reject the request with "Content-Length header
    // already present". Only the content type is set here.
    Request proxyRequest = Request.delete(url)
        .addHeader(HttpHeaders.CONTENT_TYPE, ContentType.TEXT_PLAIN.toString());
    copyHeaders(proxyRequest, context);
    copyHeader(proxyRequest, HttpHeaders.IF_MATCH, ifMatch);
    try {
      return HttpTimeouts.NO_REDIRECT_INTERACTIVE.execute(proxyRequest);
    } catch (IOException e) {
      throw dependencyUnavailable(e);
    }
  }

  public static ClassicHttpResponse proxyPost(String url, CedarRequestContext context) throws CedarProcessingException,
      CedarBadRequestException {
    return proxyPost(url, context, context.request().getRequestBody().asJsonString());
  }

  public static ClassicHttpResponse proxyPost(String url, CedarRequestContext context, String content) throws CedarProcessingException {
    return proxyPost(url, context, content, HttpTimeouts.INTERACTIVE);
  }

  public static ClassicHttpResponse proxyPost(String url, CedarRequestContext context, String content,
                                              HttpTimeouts timeouts) throws CedarProcessingException {
    Request proxyRequest = Request.post(url)
        .bodyString(content, ContentType.APPLICATION_JSON);
    copyHeaders(proxyRequest, context);
    try {
      return timeouts.withoutRedirects().execute(proxyRequest);
    } catch (IOException e) {
      throw dependencyUnavailable(e);
    }
  }

  public static ClassicHttpResponse proxyPatch(String url, CedarRequestContext context, String content) throws CedarProcessingException {
    return proxyPatch(url, context, content, context.getIfMatchHeader(), HttpTimeouts.INTERACTIVE);
  }

  public static ClassicHttpResponse proxyPatch(String url, CedarRequestContext context, String content, @Nullable String ifMatch)
      throws CedarProcessingException {
    return proxyPatch(url, context, content, ifMatch, HttpTimeouts.INTERACTIVE);
  }

  public static ClassicHttpResponse proxyPatch(String url, CedarRequestContext context, String content,
                                              HttpTimeouts timeouts) throws CedarProcessingException {
    return proxyPatch(url, context, content, context.getIfMatchHeader(), timeouts);
  }

  public static ClassicHttpResponse proxyPatch(String url, CedarRequestContext context, String content, @Nullable String ifMatch,
                                              HttpTimeouts timeouts) throws CedarProcessingException {
    Request proxyRequest = Request.patch(url)
        .bodyString(content, ContentType.APPLICATION_JSON);
    copyHeaders(proxyRequest, context);
    copyHeader(proxyRequest, HttpHeaders.IF_MATCH, ifMatch);
    try {
      return timeouts.withoutRedirects().execute(proxyRequest);
    } catch (IOException e) {
      throw dependencyUnavailable(e);
    }
  }

  public static ClassicHttpResponse proxyPost(String url, Map<String, String> additionalHeaders, String content) throws CedarProcessingException {
    Request proxyRequest = Request.post(url)
        .bodyString(content, ContentType.APPLICATION_FORM_URLENCODED);
    copyHeaders(proxyRequest, additionalHeaders);
    try {
      return HttpTimeouts.EXTERNAL.execute(proxyRequest);
    } catch (IOException e) {
      throw dependencyUnavailable(e);
    }
  }

  public static ClassicHttpResponse proxyPut(String url, CedarRequestContext context) throws CedarProcessingException,
      CedarBadRequestException {
    return proxyPut(url, context, context.request().getRequestBody().asJsonString());
  }

  public static ClassicHttpResponse proxyPut(String url, CedarRequestContext context, String content) throws CedarProcessingException {
    return proxyPut(url, context, content, context.getIfMatchHeader());
  }

  public static ClassicHttpResponse proxyPut(String url, CedarRequestContext context, String content, @Nullable String ifMatch)
      throws CedarProcessingException {
    Request proxyRequest = Request.put(url)
        .bodyString(content, ContentType.APPLICATION_JSON);
    copyHeaders(proxyRequest, context);
    copyHeader(proxyRequest, HttpHeaders.IF_MATCH, ifMatch);
    try {
      return HttpTimeouts.NO_REDIRECT_INTERACTIVE.execute(proxyRequest);
    } catch (IOException e) {
      throw dependencyUnavailable(e);
    }
  }

  private static CedarDependencyUnavailableException dependencyUnavailable(IOException cause) {
    // Do not put the URL in the client-facing message: several callers carry identifiers or API
    // credentials in their downstream path or query string. The cause remains available in the
    // server log under the request's correlation id.
    return new CedarDependencyUnavailableException("Downstream service is unavailable", cause);
  }

  public static void proxyResponseHeaders(ClassicHttpResponse proxyResponse, HttpServletResponse response) {
    ResponseRelay.copyHeaders(proxyResponse, response);
  }

  private static void copyHeaders(Request proxyRequest, CedarRequestContext context) {
    copyHeader(proxyRequest, HttpHeaders.AUTHORIZATION, context.getAuthorizationHeader());
    copyHeader(proxyRequest, CedarHeaderParameters.DEBUG, context.getDebugHeader());
    copyHeader(proxyRequest, CedarHeaderParameters.CLIENT_SESSION_ID, context.getClientSessionIdHeader());
    copyHeader(proxyRequest, CedarHeaderParameters.GLOBAL_REQUEST_ID_KEY, context.getGlobalRequestIdHeader());
    copyHeader(proxyRequest, CedarHeaderParameters.LOCAL_REQUEST_ID_KEY, context.getLocalRequestIdHeader());
  }

  private static void copyHeaders(Request proxyRequest, Map<String, String> additionalHeader) {
    for (String key : additionalHeader.keySet()) {
      proxyRequest.addHeader(key, additionalHeader.get(key));
    }
  }

  private static void copyHeader(Request proxyRequest, String headerKey, @Nullable String value) {
    if (value != null) {
      proxyRequest.setHeader(headerKey, value);
    }
  }

  private static void requestIdentityEncoding(Request proxyRequest) {
    // These calls are application-to-application proxies. Let the public response layer choose its
    // own content coding once; otherwise an upstream gzip variant's ETag is forwarded and Jetty
    // appends a second -gzip marker when it compresses the public response.
    proxyRequest.setHeader(HttpHeaders.ACCEPT_ENCODING, "identity");
  }

  public static JsonNode proxyGetBodyAsJsonNode(String url, CedarRequestContext context) throws CedarProcessingException {
    ClassicHttpResponse proxyResponse = ProxyUtil.proxyGet(url, context);
    HttpEntity proxyEntity = proxyResponse.getEntity();
    try {
      String proxyString = EntityUtils.toString(proxyEntity, CharEncoding.UTF_8);
      return JsonMapper.STRICT_MAPPER.readTree(proxyString);
    } catch (IOException | ParseException e) {
      throw new CedarProcessingException(e);
    }
  }
}
