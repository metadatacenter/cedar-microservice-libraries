package org.metadatacenter.cedar.util.dw.ratelimit;

import com.codahale.metrics.MetricRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.util.dw.CedarExceptionMapper;
import org.metadatacenter.config.RateLimitConfig;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.security.model.user.CedarUserAuthSource;
import java.lang.reflect.Proxy;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class UserRateLimitsTest {
  private static HttpServletRequest request() {
    Map<String, Object> attributes = new HashMap<>();
    return (HttpServletRequest) Proxy.newProxyInstance(HttpServletRequest.class.getClassLoader(),
        new Class<?>[]{HttpServletRequest.class}, (p, m, a) -> switch (m.getName()) {
          case "getAttribute" -> attributes.get(a[0]);
          case "setAttribute" -> { attributes.put((String) a[0], a[1]); yield null; }
          default -> null;
        });
  }
  private static CedarUser user(CedarUserAuthSource source) {
    CedarUser user = new CedarUser(); user.setId("user-1"); user.setAuthSource(source); return user;
  }
  private static class Store implements QuotaStore {
    int calls; List<String> users = new ArrayList<>(); boolean failed;
    @Override public Decision acquire(String id, String policy) {
      calls++; users.add(id);
      if (failed) throw new IllegalStateException("Redis unavailable");
      return new Decision(false, 7, policy);
    }
    @Override public Decision acquireAnonymous(String credential) { return acquire(credential, "anonymous"); }
    @Override public void close() {}
  }
  private UserRateLimits limits(String mode, Store store, MetricRegistry metrics) {
    return new UserRateLimits(new ObjectMapper().convertValue(Map.of("mode", mode), RateLimitConfig.class), store, metrics);
  }

  @Test void observationMeasuresWithoutRejectingAndChargesEachRequestOnce() {
    var store = new Store(); var metrics = new MetricRegistry(); var limits = limits("observe", store, metrics);
    var request = request(); limits.prepare(request, "GET", false);
    UserRateLimits.check(request, user(CedarUserAuthSource.TOKEN));
    UserRateLimits.check(request, user(CedarUserAuthSource.TOKEN));
    assertEquals(1, store.calls);
    assertEquals(1, metrics.meter("cedar.rateLimits.reads.wouldReject").getCount());
  }

  @Test void apiKeysAndTokensUseTheSameUserIdentityAndTheMapperPreserves429() {
    var store = new Store(); var limits = limits("enforce", store, new MetricRegistry());
    for (var source : List.of(CedarUserAuthSource.TOKEN, CedarUserAuthSource.API_KEY)) {
      var request = request(); limits.prepare(request, "POST", false);
      var exception = assertThrows(UserRateLimitException.class, () -> UserRateLimits.check(request, user(source)));
      var response = new CedarExceptionMapper().toResponse(exception);
      assertEquals(429, response.getStatus());
      assertEquals("7", response.getHeaderString("Retry-After"));
      assertEquals("no-store", response.getHeaderString("Cache-Control"));
      assertEquals("writes", ((org.metadatacenter.util.http.CedarError) response.getEntity()).parameters.get("policy"));
      assertThrows(UserRateLimitException.class, () -> UserRateLimits.check(request, user(source)));
    }
    assertEquals(List.of("user-1", "user-1"), store.users);
  }

  @Test void offInternalAndUnauthenticatedRequestsDoNotConsumeUserQuota() {
    var store = new Store();
    var disabled = limits("off", store, new MetricRegistry());
    var request = request(); disabled.prepare(request, "GET", false);
    UserRateLimits.check(request, user(CedarUserAuthSource.TOKEN));
    var limits = limits("enforce", store, new MetricRegistry());
    var internal = request(); limits.prepare(internal, "GET", true);
    UserRateLimits.check(internal, user(CedarUserAuthSource.API_KEY));
    var unauthenticated = request(); limits.prepare(unauthenticated, "GET", false);
    UserRateLimits.check(unauthenticated, null);
    assertEquals(0, store.calls);
  }

  @Test void redisFailureUsesPolicyAndObservationAlwaysAllows() {
    for (String mode : List.of("observe", "enforce")) {
      var store = new Store(); store.failed = true;
      var metrics = new MetricRegistry(); var limits = limits(mode, store, metrics);
      var read = request(); limits.prepare(read, "GET", false);
      UserRateLimits.check(read, user(CedarUserAuthSource.TOKEN));
      var write = request(); limits.prepare(write, "PUT", false);
      if (mode.equals("observe")) UserRateLimits.check(write, user(CedarUserAuthSource.TOKEN));
      else {
        var exception = assertThrows(UserRateLimitException.class, () -> UserRateLimits.check(write, user(CedarUserAuthSource.TOKEN)));
        assertEquals(503, new CedarExceptionMapper().toResponse(exception).getStatus());
      }
      assertEquals(1, metrics.meter("cedar.rateLimits.reads.unavailable").getCount());
      assertEquals(1, metrics.meter("cedar.rateLimits.writes.unavailable").getCount());
    }
  }

  private UserRateLimits anonymousLimits(String userMode, Map<String, String> anonymous, Store store, MetricRegistry metrics) {
    return new UserRateLimits(new ObjectMapper().convertValue(Map.of("mode", userMode, "anonymous", anonymous),
        RateLimitConfig.class), store, metrics);
  }

  @Test void anonymousCallersShareOneAllowancePerCredentialWhateverTheUserModeIs() {
    var store = new Store(); var metrics = new MetricRegistry();
    var observing = anonymousLimits("enforce", Map.of("mode", "observe"), store, metrics);
    var observed = request(); observing.prepare(observed, "POST", false);
    UserRateLimits.checkAnonymous(observed, "bioportal");
    assertEquals(1, metrics.meter("cedar.rateLimits.anonymous.bioportal.wouldReject").getCount());

    var enforcing = anonymousLimits("off", Map.of("mode", "enforce"), store, metrics);
    var refused = request(); enforcing.prepare(refused, "POST", false);
    var response = new CedarExceptionMapper().toResponse(
        assertThrows(UserRateLimitException.class, () -> UserRateLimits.checkAnonymous(refused, "orcid")));
    assertEquals(429, response.getStatus());
    assertEquals("7", response.getHeaderString("Retry-After"));
    assertEquals("anonymous", ((org.metadatacenter.util.http.CedarError) response.getEntity()).parameters.get("policy"));
    assertEquals(1, metrics.meter("cedar.rateLimits.anonymous.orcid.rejected").getCount());
    assertEquals(List.of("bioportal", "orcid"), store.users);
    assertEquals(0, metrics.meter("cedar.rateLimits.writes.wouldReject").getCount(), "no user quota is charged");
  }

  @Test void theAnonymousAllowanceIsNotChargedWhenOffOrForAVerifiedInternalCall() {
    var store = new Store();
    var off = request(); anonymousLimits("enforce", Map.of("mode", "off"), store, new MetricRegistry()).prepare(off, "GET", false);
    UserRateLimits.checkAnonymous(off, "bioportal");
    var internal = request(); anonymousLimits("off", Map.of("mode", "enforce"), store, new MetricRegistry()).prepare(internal, "GET", true);
    UserRateLimits.checkAnonymous(internal, "bioportal");
    UserRateLimits.checkAnonymous(request(), "bioportal");
    assertEquals(0, store.calls);
  }

  @Test void aRedisFailureServesAnonymousCallersUnlessTheAllowanceIsClosed() {
    for (var settings : List.of(Map.of("mode", "observe", "failureMode", "closed"), Map.of("mode", "enforce"))) {
      var store = new Store(); store.failed = true; var metrics = new MetricRegistry();
      var request = request(); anonymousLimits("off", settings, store, metrics).prepare(request, "GET", false);
      UserRateLimits.checkAnonymous(request, "bioportal");
      assertEquals(1, metrics.meter("cedar.rateLimits.anonymous.bioportal.failedOpen").getCount());
    }
    var store = new Store(); store.failed = true; var metrics = new MetricRegistry();
    var request = request();
    anonymousLimits("off", Map.of("mode", "enforce", "failureMode", "closed"), store, metrics).prepare(request, "GET", false);
    var refusal = assertThrows(UserRateLimitException.class, () -> UserRateLimits.checkAnonymous(request, "bioportal"));
    assertEquals(503, new CedarExceptionMapper().toResponse(refusal).getStatus());
    assertEquals(1, metrics.meter("cedar.rateLimits.anonymous.bioportal.failedClosed").getCount());
  }

  /**
   * During an outage the stricter of the total and the operation policy decides. With the total closed
   * and reads open, a read is refused, which no default configuration can show: there the total is open.
   */
  @Test void redisFailureRefusesAReadWhenTheTotalPolicyIsClosed() {
    var store = new Store(); store.failed = true;
    var metrics = new MetricRegistry();
    var config = new ObjectMapper().convertValue(Map.of(
        "mode", "enforce",
        "total", Map.of("failureMode", "closed"),
        "reads", Map.of("failureMode", "open")), RateLimitConfig.class);
    var limits = new UserRateLimits(config, store, metrics);
    var read = request(); limits.prepare(read, "GET", false);

    var exception = assertThrows(UserRateLimitException.class, () -> UserRateLimits.check(read, user(CedarUserAuthSource.TOKEN)));

    assertEquals(503, new CedarExceptionMapper().toResponse(exception).getStatus());
    assertEquals(1, metrics.meter("cedar.rateLimits.reads.failedClosed").getCount());
    assertEquals(0, metrics.meter("cedar.rateLimits.reads.failedOpen").getCount());
  }
}
