package org.metadatacenter.server.cache.user;

import org.jspecify.annotations.Nullable;
import com.fasterxml.jackson.databind.JsonNode;
import com.google.common.base.Ticker;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.CacheStats;
import com.google.common.cache.LoadingCache;
import com.google.common.util.concurrent.UncheckedExecutionException;
import org.apache.commons.codec.EncoderException;
import org.apache.commons.codec.net.URLCodec;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.ParseException;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.security.model.user.CedarUserSummary;
import org.metadatacenter.server.service.UserService;
import org.metadatacenter.server.url.MicroserviceUrlUtil;
import org.metadatacenter.util.http.ProxyUtil;
import org.metadatacenter.util.json.JsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

public class UserSummaryCache {

  private static final Logger log = LoggerFactory.getLogger(UserSummaryCache.class);

  private static UserSummaryCache instance = new UserSummaryCache();

  private static @Nullable LoadingCache<String, CedarUserSummary> userSummaryCache;

  /**
   * How long an id that could not be resolved is remembered as unresolvable.
   * <p>
   * Guava caches a value, never a failure, so an id the user server cannot answer for was fetched
   * again on every single lookup, each attempt waiting out the 20-second socket timeout. That cost
   * multiplies: a resource carries three such ids — creator, last updater, owner — and
   * {@link ProvenanceNameUtil} walks the same three for every ancestor on its path and for every
   * entry of a listing. One folder read with a three-deep path spent four minutes resolving names
   * that were never going to resolve.
   * <p>
   * Short enough that a user server coming back, or an account being created, shows names again
   * promptly; long enough that a single request cannot pay the timeout more than once per id.
   */
  private static final int UNRESOLVABLE_RETENTION_SECONDS = 60;

  private static @Nullable Cache<String, Boolean> unresolvableIds;

  private static @Nullable CedarConfig cedarConfig;
  private static @Nullable UserService userService;
  private static @Nullable MicroserviceUrlUtil microserviceUrlUtil;

  public static UserSummaryCache getInstance() {
    return instance;
  }

  /**
   * Where a summary comes from when the cache does not have one. Production calls the user server over
   * HTTP; a test supplies its own, which is the only way to reach this class without one running.
   */
  public interface SummaryLoader {
    /** Answers the summary, or null when there is none to give. */
    @Nullable CedarUserSummary load(String id) throws Exception;
  }

  public static void init(CedarConfig cedarConfig, UserService userService) {
    UserSummaryCache.cedarConfig = cedarConfig;
    UserSummaryCache.userService = userService;
    UserSummaryCache.microserviceUrlUtil = cedarConfig.getMicroserviceUrlUtil();
    if (userSummaryCache == null || unresolvableIds == null) {
      build(id -> {
        log.info("Fetching CedarUserSummary from microservice/ Cache Miss");
        return instance.getUserSummary(id);
      }, Ticker.systemTicker(), UNRESOLVABLE_RETENTION_SECONDS);
    }
  }

  /**
   * Rebuild both caches around a loader and a clock the caller controls.
   *
   * <p>The behaviour worth asserting here is what happens when a lookup fails, and how long that is
   * remembered. Neither is reachable through {@link #init}: it takes a {@code CedarConfig}, its loader
   * calls the user server, and it will not replace caches that already exist. What that cost is on
   * record — a failure Guava does not cache was refetched on every lookup, each waiting out a
   * 20-second socket timeout, until a suite that should take a minute had to be killed by hand. The
   * fix is a few lines and the only thing guarding it is that the suite finishes, so a regression
   * reads as a CI timeout rather than as a failure.
   *
   * <p>Supplying a ticker keeps the expiry assertions honest: retention is asserted by advancing a
   * clock rather than by sleeping through it, so the test states the boundary instead of approaching
   * it.
   */
  public static void buildForTesting(SummaryLoader loader, Ticker ticker, long unresolvableRetentionSeconds) {
    build(loader, ticker, unresolvableRetentionSeconds);
  }

  /**
   * Discards both caches, so the next {@link #init} builds them around the loader that calls the
   * user server. {@link #init} keeps caches that already exist, and a test that replaced them with
   * {@link #buildForTesting} would otherwise leave its loader in place for every later test in the
   * same JVM.
   */
  static void discardForTesting() {
    userSummaryCache = null;
    unresolvableIds = null;
  }

  private static LoadingCache<String, CedarUserSummary> summaries() {
    LoadingCache<String, CedarUserSummary> cache = userSummaryCache;
    if (cache == null) {
      throw new IllegalStateException("The user summary cache is read before UserSummaryCache.init built it");
    }
    return cache;
  }

  private static void build(SummaryLoader loader, Ticker ticker, long unresolvableRetentionSeconds) {
    userSummaryCache =
        CacheBuilder.newBuilder()
            .concurrencyLevel(10)
            .maximumSize(10000)
            .expireAfterAccess(30, TimeUnit.MINUTES)
            .ticker(ticker)
            .recordStats()
            .build(new CacheLoader<>() {
              @Override
              public CedarUserSummary load(String id) throws Exception {
                CedarUserSummary summary = loader.load(id);
                if (summary == null) {
                  // Guava would throw the same for a returned null. Throwing it here keeps the loader's
                  // declared answer non-null.
                  throw new CacheLoader.InvalidCacheLoadException("No user summary for " + id);
                }
                return summary;
              }
            });
    unresolvableIds =
        CacheBuilder.newBuilder()
            .concurrencyLevel(10)
            .maximumSize(10000)
            .expireAfterWrite(unresolvableRetentionSeconds, TimeUnit.SECONDS)
            .ticker(ticker)
            .build();
  }

  /**
   * Stores a summary directly in the cache. Integration tests use this to seed their test users,
   * so a lookup never falls through to the loader, which would call the user server.
   */
  public void put(CedarUserSummary userSummary) {
    summaries().put(userSummary.getId(), userSummary);
    // A summary supplied directly settles the question, so any standing record of the id being
    // unresolvable goes with it. Left in place it would shadow this summary until it expired, since
    // getUser consults it first.
    Cache<String, Boolean> unresolvable = unresolvableIds;
    if (unresolvable != null) {
      unresolvable.invalidate(userSummary.getId());
    }
  }

  public @Nullable CedarUserSummary getUser(@Nullable String id) {
    if (id == null) {
      return null;
    }
    // Asked for again within the retention window, an id already known to be unresolvable answers
    // straight away instead of waiting out another socket timeout.
    Cache<String, Boolean> unresolvable = unresolvableIds;
    if (unresolvable != null && unresolvable.getIfPresent(id) != null) {
      return null;
    }
    try {
      return summaries().get(id);
    } catch (UncheckedExecutionException e) {
      if (e.getCause() instanceof CacheLoader.InvalidCacheLoadException) {
        noSummary(id);
      } else {
        log.error("Unchecked error retrieving the user summary for " + id, e);
        rememberUnresolvable(id);
      }
    } catch (ExecutionException e) {
      log.error("Error Retrieving Elements from the CedarUserSummary Cache" + e.getMessage());
      rememberUnresolvable(id);
    }
    return null;
  }

  /**
   * Records an id the loader found no summary for.
   *
   * <p>The user service does not know this id, or could not be reached. Every caller already treats a
   * null summary as "no display name available" (see ProvenanceNameUtil), so the lookup degrades to
   * that instead of failing the request. Guava reports this case with an unchecked exception. Left
   * uncaught, it reached the generic mapper and turned every read of a resource whose creator or owner
   * could not be resolved into a 500.
   */
  private static void noSummary(String id) {
    log.warn("No user summary available for {}; serving without a provenance display name", id);
    rememberUnresolvable(id);
  }

  /**
   * Marks an id as one the user server could not answer for, so the next lookup within
   * {@link #UNRESOLVABLE_RETENTION_SECONDS} returns without calling it again. Every failure is
   * recorded, whatever its cause: an unknown account and an unreachable user server are equally
   * unresolvable for as long as they last, and neither is worth a timeout per lookup.
   */
  private static void rememberUnresolvable(String id) {
    Cache<String, Boolean> unresolvable = unresolvableIds;
    if (unresolvable != null) {
      unresolvable.put(id, Boolean.TRUE);
    }
  }

  public CacheStats getStats() {
    return summaries().stats();
  }

  private @Nullable CedarUserSummary getUserSummary(String id) throws CedarProcessingException {
    CedarConfig config = cedarConfig;
    UserService users = userService;
    MicroserviceUrlUtil urls = microserviceUrlUtil;
    if (config == null || users == null || urls == null) {
      throw new IllegalStateException("A user summary is fetched before UserSummaryCache.init ran");
    }
    CedarRequestContext context = CedarRequestContextFactory.fromAdminUser(config, users);
    String uuid = extractUserUUID(id);
    String url = urls.getUser().UuidSummary(uuid);
    ClassicHttpResponse proxyResponse = null;
    try {
      proxyResponse = ProxyUtil.proxyGet(url, context);
      HttpEntity entity = proxyResponse.getEntity();
      if (entity != null) {
        String userSummaryString = EntityUtils.toString(entity, StandardCharsets.UTF_8);
        if (userSummaryString != null && !userSummaryString.isEmpty()) {
          JsonNode jsonNode = JsonMapper.STRICT_MAPPER.readTree(userSummaryString);
          JsonNode at = jsonNode.at("/screenName");
          if (at != null && !at.isMissingNode()) {
            CedarUserSummary summary = new CedarUserSummary();
            summary.setScreenName(at.asText());
            summary.setId(id);
            return summary;
          }
        }
      }
    } catch (IOException | ParseException e) {
      throw new CedarProcessingException(e);
    }
    return null;
  }

  private static String extractUserUUID(String userURL) {
    String id = userURL;
    try {
      int pos = userURL.lastIndexOf('/');
      if (pos > -1) {
        id = userURL.substring(pos + 1);
      }
      id = new URLCodec().encode(id);
    } catch (EncoderException e) {
      log.error("Error while extracting user UUID", e);
    }
    return id;
  }

}
