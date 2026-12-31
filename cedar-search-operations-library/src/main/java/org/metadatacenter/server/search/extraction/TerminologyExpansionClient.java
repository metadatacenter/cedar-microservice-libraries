package org.metadatacenter.server.search.extraction;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.util.json.JsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Bounded index-time client for {@code POST /value-constraints/expand} on the local terminology server.
 *
 * <p>Reads only locally held snapshots via the anonymous expand endpoint and stops immediately on page 1 if an
 * expansion is unavailable, capped or exceeds {@link #MAX_INDEX_EXPANSION}. An expansion that exceeds the limit but
 * whose total the server counted exactly is reported {@link Status#OVER_CAP} with that total; one whose total the
 * server capped is reported with a total of -1. Failures degrade to {@link Status#UNAVAILABLE}
 * so indexing never blocks on the terminology server.
 */
final class TerminologyExpansionClient {

  private static final Logger log = LoggerFactory.getLogger(TerminologyExpansionClient.class);

  /** Maximum number of expanded members written to a single search document. */
  static final int MAX_INDEX_EXPANSION = 1_000;

  private static final int PAGE_SIZE = 200;
  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);

  private static final HttpClient HTTP = HttpClient.newBuilder()
      .connectTimeout(CONNECT_TIMEOUT)
      .followRedirects(HttpClient.Redirect.NEVER)
      .build();

  enum Status {
    COMPLETE,
    OVER_CAP,
    UNAVAILABLE
  }

  record ExpandedTerm(
      String iri,
      @Nullable String code,
      @Nullable String display,
      @Nullable String sourceAcronym,
      List<String> synonyms) {}

  record ExpansionResult(Status status, int total, List<ExpandedTerm> terms) {
    static final ExpansionResult UNAVAILABLE = new ExpansionResult(Status.UNAVAILABLE, 0, List.of());
    /** Too large to expand, of a size the terminology server reported only as exceeding its own cap. */
    static final ExpansionResult OVER_CAP = new ExpansionResult(Status.OVER_CAP, -1, List.of());

    /** Too large to expand, of the exact size the terminology server reported. */
    static ExpansionResult overCap(int total) {
      return new ExpansionResult(Status.OVER_CAP, total, List.of());
    }
  }

  @FunctionalInterface
  interface Expander {
    ExpansionResult expand(ObjectNode resolvedRules);
  }

  private final Expander delegate;

  private TerminologyExpansionClient(Expander delegate) {
    this.delegate = delegate;
  }

  static TerminologyExpansionClient disabled() {
    return new TerminologyExpansionClient(rules -> ExpansionResult.UNAVAILABLE);
  }

  static TerminologyExpansionClient custom(Expander delegate) {
    return new TerminologyExpansionClient(delegate);
  }

  static TerminologyExpansionClient forConfig(@Nullable CedarConfig cedarConfig) {
    if (cedarConfig == null || cedarConfig.getServers() == null
        || cedarConfig.getServers().getTerminology() == null) {
      return disabled();
    }
    String base = cedarConfig.getServers().getTerminology().getBase();
    if (base == null || base.isBlank() || base.contains("${")) {
      return disabled();
    }
    try {
      URI parsed = URI.create(base);
      if (parsed.getHost() == null || parsed.getPort() == 0) {
        return disabled();
      }
    } catch (IllegalArgumentException e) {
      log.debug("Ignoring unconfigured terminology server base '{}': {}", base, e.getMessage());
      return disabled();
    }
    return forBaseUrl(base, MAX_INDEX_EXPANSION);
  }

  static TerminologyExpansionClient forBaseUrl(String baseUrl, int maxExpansion) {
    URI endpoint = URI.create((baseUrl.endsWith("/") ? baseUrl : baseUrl + "/") + "value-constraints/expand");
    return new TerminologyExpansionClient(rules -> fetchAll(endpoint, rules, maxExpansion));
  }

  ExpansionResult expand(ObjectNode resolvedRules) {
    return delegate.expand(resolvedRules);
  }

  private static ExpansionResult fetchAll(URI endpoint, ObjectNode resolvedRules, int maxExpansion) {
    JsonNode first = postPage(endpoint, resolvedRules, 0);
    if (first == null) {
      return ExpansionResult.UNAVAILABLE;
    }
    if (!"complete".equals(first.path("status").asText())) {
      return ExpansionResult.UNAVAILABLE;
    }
    int total = first.path("total").asInt(-1);
    boolean capped = first.path("totalCapped").asBoolean(false);
    if (total < 0) {
      return ExpansionResult.UNAVAILABLE;
    }
    if (capped) {
      // The server stopped counting, so the size is unknown.
      return ExpansionResult.OVER_CAP;
    }
    if (total > maxExpansion) {
      // Too many members to index, but the count is exact, so search can still filter on it.
      return ExpansionResult.overCap(total);
    }
    if (total == 0) {
      return new ExpansionResult(Status.COMPLETE, 0, List.of());
    }
    if (first.has("offset") && first.path("offset").asInt(-1) != 0) {
      log.debug("Terminology expansion page 0 returned unexpected offset {}", first.path("offset").asText());
      return ExpansionResult.UNAVAILABLE;
    }
    List<ExpandedTerm> terms = new ArrayList<>(total);
    Set<String> seenIris = new HashSet<>(total);
    int firstAdded = appendMembers(first.path("members"), terms, seenIris);
    if (firstAdded == 0) {
      log.debug("Terminology expansion reported total {} but returned no valid members on page 0", total);
      return ExpansionResult.UNAVAILABLE;
    }
    for (int offset = PAGE_SIZE; offset < total; offset += PAGE_SIZE) {
      JsonNode page = postPage(endpoint, resolvedRules, offset);
      if (page == null || !"complete".equals(page.path("status").asText())) {
        return ExpansionResult.UNAVAILABLE;
      }
      if (page.path("totalCapped").asBoolean(false) || page.path("total").asInt(-1) != total) {
        log.debug("Terminology expansion changed total/capped mid-pagination at offset {} (expected total {})",
            offset, total);
        return ExpansionResult.UNAVAILABLE;
      }
      if (page.has("offset") && page.path("offset").asInt(-1) != offset) {
        log.debug("Terminology expansion returned unexpected offset {} (expected {})",
            page.path("offset").asText(), offset);
        return ExpansionResult.UNAVAILABLE;
      }
      int added = appendMembers(page.path("members"), terms, seenIris);
      if (added == 0) {
        log.debug("Terminology expansion made no progress at offset {} (collected {}/{})",
            offset, seenIris.size(), total);
        return ExpansionResult.UNAVAILABLE;
      }
    }
    if (seenIris.size() != total) {
      log.debug("Terminology expansion collected {} distinct members but reported total {}",
          seenIris.size(), total);
      return ExpansionResult.UNAVAILABLE;
    }
    return new ExpansionResult(Status.COMPLETE, total, terms);
  }

  private static @Nullable JsonNode postPage(URI endpoint, ObjectNode resolvedRules, int offset) {
    ObjectNode body = JsonMapper.STRICT_MAPPER.createObjectNode();
    body.set("valueConstraints", resolvedRules);
    body.put("limit", PAGE_SIZE);
    body.put("offset", offset);
    body.put("includeSynonyms", true);
    try {
      HttpRequest request = HttpRequest.newBuilder(endpoint)
          .timeout(REQUEST_TIMEOUT)
          .header("Content-Type", "application/json")
          .header("Accept", "application/json")
          .POST(HttpRequest.BodyPublishers.ofByteArray(JsonMapper.STRICT_MAPPER.writeValueAsBytes(body)))
          .build();
      HttpResponse<byte[]> response = HTTP.send(request, HttpResponse.BodyHandlers.ofByteArray());
      if (response.statusCode() != 200) {
        log.debug("Terminology expansion answered HTTP {} for indexing request", response.statusCode());
        return null;
      }
      JsonNode parsed = JsonMapper.STRICT_MAPPER.readTree(response.body());
      return parsed.isObject() ? parsed : null;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return null;
    } catch (IOException | RuntimeException e) {
      log.debug("Terminology expansion unavailable during indexing: {}", e.getMessage());
      return null;
    }
  }

  private static int appendMembers(JsonNode members, List<ExpandedTerm> out, Set<String> seenIris) {
    if (!members.isArray()) {
      return 0;
    }
    int added = 0;
    for (JsonNode member : members) {
      String iri = member.path("iri").textValue();
      if (iri == null || iri.isBlank() || !seenIris.add(iri)) {
        continue;
      }
      String code = blankToNull(member.path("code").textValue());
      String display = blankToNull(member.path("display").textValue());
      String acronym = blankToNull(member.path("sourceAcronym").textValue());
      List<String> synonyms = new ArrayList<>();
      JsonNode synNode = member.path("synonyms");
      if (synNode.isArray()) {
        for (JsonNode syn : synNode) {
          if (syn.isTextual() && !syn.textValue().isBlank()) {
            synonyms.add(syn.textValue());
          }
        }
      }
      out.add(new ExpandedTerm(iri, code, display, acronym, synonyms));
      added++;
    }
    return added;
  }

  private static @Nullable String blankToNull(@Nullable String value) {
    return value == null || value.isBlank() ? null : value;
  }
}
