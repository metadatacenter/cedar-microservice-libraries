package org.metadatacenter.server.search.elasticsearch.service;

import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.http.HttpHost;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.OpensearchConfig;
import org.metadatacenter.model.BiboStatus;
import org.metadatacenter.model.folderserver.basic.FolderServerField;
import org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerValueConstraint;
import org.metadatacenter.model.request.ModifiedDateRange;
import org.metadatacenter.model.request.SearchSharingFilter;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.search.IndexingDocumentDocument;
import org.metadatacenter.search.InfoField;
import org.metadatacenter.search.PossibleValues;
import org.metadatacenter.server.search.elasticsearch.worker.ElasticsearchIndexingWorker;
import org.metadatacenter.server.search.elasticsearch.worker.ElasticsearchPermissionEnabledContentSearchingWorker;
import org.metadatacenter.server.search.elasticsearch.worker.SearchResponseResult;
import org.metadatacenter.server.search.extraction.TemplateInstanceContentExtractor;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedCategories;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedPermissions;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;
import org.opensearch.action.admin.indices.delete.DeleteIndexRequest;
import org.opensearch.client.Request;
import org.opensearch.client.RequestOptions;
import org.opensearch.client.RestClient;
import org.opensearch.client.RestHighLevelClient;
import org.opensearch.client.indices.CreateIndexRequest;
import org.opensearch.common.xcontent.XContentType;
import org.opensearch.search.SearchHit;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * Opt-in offline caDSR comparison. Exercises the shipped search worker, bulk writer and mapping.
 * Only this probe attaches projected labels and answer IRIs. It never publishes a CEDAR artifact.
 * Use a disposable loopback cluster, see the repository README for the invocation and limits.
 */
@EnabledIfSystemProperty(named = "vc.plan", matches = ".+")
@Tag("integration")
class ValueConstraintSearchProbeIT {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String OWNER = "https://metadatacenter.org/users/vc-owner";
  private static final String REPO = "https://repo.metadatacenter.orgx/";
  private static final List<String> DOMAINS = List.of("value-constraint");
  private static final List<String> FIELDS = List.of("field");
  private static final List<String> ALL = List.of();
  private static final int PAGE = 25;

  private enum Mode { FIELDS_ONLY, METADATA, DEFINITIONS, BOTH }
  private record Document(IndexingDocumentDocument document, PossibleValues values) {}
  private record Corpus(List<Document> fields, List<Document> domains, String tailIri) {}
  private record Query(String name, String query, List<String> types) {}
  private record Index(ElasticsearchIndexingWorker writer, ElasticsearchPermissionEnabledContentSearchingWorker worker) {}
  private record Trial(Mode mode, Query query) {}

  @Test
  void compareSearchProjections() throws Exception {
    int port = Integer.parseInt(System.getenv("CEDAR_OPENSEARCH_REST_PORT"));
    assertNotEquals(9200, port, "Run on an isolated OpenSearch port");
    try (var client = new RestHighLevelClient(RestClient.builder(new HttpHost("127.0.0.1", port, "http")))) {
      String cluster = request(client, "GET", "/").path("cluster_name").asText();
      assertTrue(cluster.startsWith("vc-search-"), "Refusing to use the ordinary CEDAR cluster");
      var corpus = readPlan(client, Path.of(System.getProperty("vc.plan")));
      Map<Mode, Index> indexes = new LinkedHashMap<>();
      List<String> created = new ArrayList<>();
      try {
        for (Mode mode : Mode.values()) {
          indexes.put(mode, build(client, corpus, mode, created));
        }
        checkAndMeasure(indexes, corpus);
      } finally {
        if (!created.isEmpty()) {
          client.indices().delete(new DeleteIndexRequest(created.toArray(String[]::new)), RequestOptions.DEFAULT);
        }
      }
    }
  }

  // Read only the mapped revisions and fields that the empty-inventory plan would create.
  // The artifact server and Neo4j are outside this benchmark. The template extractor stub
  // models a standalone field with one nested name and no legacy OWL value-set URI.
  private static Corpus readPlan(RestHighLevelClient client, Path file) throws Exception {
    List<Document> fields = new ArrayList<>();
    List<Document> domains = new ArrayList<>();
    Map<String, PossibleValues> definitions = new HashMap<>();
    String tailIri = "";
    int maxSize = 0;
    try (var input = JSON.createParser(file.toFile());
         var ignored = mockConstruction(TemplateInstanceContentExtractor.class, withSettings().stubOnly(),
             (extractor, context) -> when(extractor.generateSchemaContent(any(), any(), anyBoolean()))
                 .thenAnswer(invocation -> {
                   FolderServerField field = invocation.getArgument(0);
                   var info = new InfoField(field.getName(), null, "['field']", null, null);
                   return new TemplateInstanceContentExtractor.SchemaContent(List.of(info), List.of());
                 }))) {
      var service = new NodeIndexingService(mock(CedarConfig.class, RETURNS_DEEP_STUBS), "unused", client);
      assertEquals(JsonToken.START_OBJECT, input.nextToken());
      while (input.nextToken() == JsonToken.FIELD_NAME) {
        String key = input.currentName();
        input.nextToken();
        if ("format".equals(key)) {
          assertEquals("cadsr-direct-plan/1", input.getText());
        } else if ("domains".equals(key)) {
          assertEquals(JsonToken.START_ARRAY, input.currentToken());
          while (input.nextToken() == JsonToken.START_OBJECT) {
            JsonNode d = JSON.readTree(input);
            if (!"MAPPED".equals(d.path("state").asText())) continue;
            PossibleValues values = new PossibleValues();
            JsonNode entries = d.at("/rules/values");
            for (JsonNode entry : entries) {
              assertEquals("class", entry.path("type").asText());
              values.getValueLabels().add(entry.required("termLabel").asText());
              // The existing query rewriter URL-encodes HTTP IRIs before matching valueConcepts.
              values.getValueConcepts().add(URLEncoder.encode(entry.required("termIri").asText(), StandardCharsets.UTF_8));
            }
            if (entries.size() > maxSize) {
              maxSize = entries.size();
              tailIri = entries.get(maxSize - 1).required("termIri").asText();
            }
            assertNull(definitions.put(d.required("key").asText(), values));
            domains.add(new Document(document(service, d, true, domains.size()), values));
          }
        } else if ("fields".equals(key)) {
          assertEquals(JsonToken.START_ARRAY, input.currentToken());
          while (input.nextToken() == JsonToken.START_OBJECT) {
            JsonNode f = JSON.readTree(input);
            if (!"CREATE_BOUND".equals(f.path("action").asText())) continue;
            PossibleValues values = definitions.get(f.required("domainKey").asText());
            assertNotNull(values, "Missing mapped domain");
            fields.add(new Document(document(service, f, false, fields.size()), values));
          }
        } else {
          input.skipChildren();
        }
      }
    }
    assertFalse(fields.isEmpty());
    assertTrue(maxSize > 0);
    System.out.printf("VC_CORPUS fields=%d constraints=%d maxList=%d%n", fields.size(), domains.size(), maxSize);
    return new Corpus(fields, domains, tailIri);
  }

  private static IndexingDocumentDocument document(NodeIndexingService service, JsonNode row, boolean definition,
                                                    int ordinal) throws Exception {
    FolderServerSchemaArtifact node = definition ? new FolderServerValueConstraint() : new FolderServerField();
    String id = REPO + (definition ? "value-constraints/" : "template-fields/") + new UUID(1, ordinal);
    node.setId(id);
    node.setOwnedBy(OWNER);
    node.setName(row.required("name").asText());
    node.setDescription(row.path("description").asText(""));
    if (!definition) node.setIdentifier(row.required("cdePublicId").asText());
    node.setVersion(definition ? row.required("newVersion").asText() : row.path("publishVersion").asText("1.0.0"));
    node.setPublicationStatus(BiboStatus.PUBLISHED.getValue());
    node.setLatestVersion(true);
    node.setLatestPublishedVersion(true);
    node.setLatestDraftVersion(false);
    var permissions = new CedarNodeMaterializedPermissions(node.getResourceId(), null);
    permissions.setUserRole(OWNER, ResourceRole.MANAGER);
    var document = service.createIndexDocumentWithParent(node, permissions, new CedarNodeMaterializedCategories(id),
        null, REPO + "folders/" + new UUID(2, 1));
    assertNull(document.getPossibleValues(), "Revisit the metadata baseline if production indexing changes");
    return document;
  }

  private static JsonNode request(RestHighLevelClient client, String method, String path) throws Exception {
    var response = client.getLowLevelClient().performRequest(new Request(method, path));
    try (var stream = response.getEntity().getContent()) {
      return JSON.readTree(stream);
    }
  }

  private static Index build(RestHighLevelClient client, Corpus corpus, Mode mode, List<String> created)
      throws Exception {
    String name = "cedar-vc-probe-" + UUID.randomUUID();
    try (var input = ValueConstraintSearchProbeIT.class.getResourceAsStream("/cedar-search.json")) {
      assertNotNull(input);
      var mapping = JSON.readTree(input);
      ((ObjectNode) mapping.at("/settings/index")).put("number_of_shards", 1)
          .put("number_of_replicas", 0).put("refresh_interval", "-1");
      client.indices().create(new CreateIndexRequest(name)
          .settings(mapping.get("settings").toString(), XContentType.JSON)
          .mapping(mapping.at("/mappings/_doc").toString(), XContentType.JSON), RequestOptions.DEFAULT);
      created.add(name);
    }
    var writer = new ElasticsearchIndexingWorker(name, client);
    long start = System.nanoTime();
    write(writer, corpus.fields(), mode == Mode.BOTH);
    if (mode != Mode.FIELDS_ONLY) {
      write(writer, corpus.domains(), mode == Mode.DEFINITIONS || mode == Mode.BOTH);
    }
    request(client, "POST", "/" + name + "/_refresh");
    long elapsed = (System.nanoTime() - start) / 1_000_000;
    // Stabilize segment layout before timing. Merge time isn't part of bulk ingestion.
    request(client, "POST", "/" + name + "/_forcemerge?max_num_segments=1");
    // Count resources, excluding the nested Lucene documents for the fields.
    var segments = request(client, "GET", "/" + name + "/_segments")
        .at("/indices/" + name + "/shards/0/0/segments");
    long bytes = 0;
    for (var segment : segments) bytes += segment.required("size_in_bytes").asLong();
    assertTrue(bytes > 0);
    int count = request(client, "GET", "/" + name + "/_count").required("count").asInt();
    assertEquals(corpus.fields().size() + (mode == Mode.FIELDS_ONLY ? 0 : corpus.domains().size()), count);
    System.out.printf("VC_INDEX %s docs=%d segmentBytes=%d bulkMs=%d%n", mode, count,
        bytes, elapsed);
    var config = JSON.readValue("""
        {"indexes":{"searchIndex":{"name":"%s"}},"maxResultWindow":100,"searchContextKeepAlive":60000}
        """.formatted(name), OpensearchConfig.class);
    return new Index(writer, new ElasticsearchPermissionEnabledContentSearchingWorker(config, client));
  }

  private static void write(ElasticsearchIndexingWorker writer, List<Document> documents, boolean project)
      throws Exception {
    List<IndexingDocumentDocument> batch = new ArrayList<>();
    for (var row : documents) {
      var doc = row.document();
      doc.setPossibleValues(project && !row.values().getValueLabels().isEmpty() ? row.values() : null);
      batch.add(doc);
      if (batch.size() == 200) {
        writer.addRebuildBatch(batch);
        batch.clear();
      }
    }
    if (!batch.isEmpty()) writer.addRebuildBatch(batch);
  }

  private static CedarRequestContext context(String id) {
    CedarUser user = new CedarUser();
    user.setId(id);
    var ctx = mock(CedarRequestContext.class, withSettings().stubOnly());
    when(ctx.getCedarUser()).thenReturn(user);
    return ctx;
  }

  private static SearchResponseResult run(Index index, CedarRequestContext user, Query q, boolean deep)
      throws Exception {
    if (deep) {
      return index.worker().searchDeep(user, q.query(), q.types(), ResourceVersionFilter.ALL,
          ResourcePublicationStatusFilter.ALL, null, List.of("name"), PAGE, 0, ModifiedDateRange.ALL,
          SearchSharingFilter.ALL);
    }
    return index.worker().search(user, q.query(), q.types(), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, List.of("name"), PAGE, 0, ModifiedDateRange.ALL,
        SearchSharingFilter.ALL);
  }

  private static Set<String> ids(SearchResponseResult result) {
    return result.getHits().stream().map(SearchHit::getId).collect(Collectors.toSet());
  }

  private static void checkAndMeasure(Map<Mode, Index> indexes, Corpus corpus) throws Exception {
    CedarRequestContext owner = context(OWNER);
    CedarRequestContext outsider = context(OWNER + "-other");
    var queries = List.of(
        new Query("field", "smoking", FIELDS),
        new Query("mixed", "smoking", ALL),
        new Query("metadata", "smoking", DOMAINS),
        new Query("version", "\"1.0.0\"", DOMAINS),
        new Query("plainFormer", "\"Former Smoker\"", DOMAINS),
        new Query("exactFormer", "[pv]=\"Former Smoker\"", DOMAINS),
        new Query("fieldFormer", "[pv]=\"Former Smoker\"", FIELDS),
        new Query("lung", "[pv]=lung", DOMAINS),
        new Query("common", "[pv]=unknown", DOMAINS),
        new Query("both", "[pv]=yes AND [pv]=no", DOMAINS),
        new Query("three", "[pv]=yes AND [pv]=no AND [pv]=unknown", DOMAINS),
        new Query("fieldBoth", "[pv]=yes AND [pv]=no", FIELDS),
        new Query("wordFormer", "[pv]former", DOMAINS),
        new Query("prefix", "[pv]smok*", DOMAINS),
        new Query("tail", "[pv]=\"" + corpus.tailIri() + "\"", DOMAINS));
    Map<Trial, Long> counts = new LinkedHashMap<>();
    for (var entry : indexes.entrySet()) {
      Mode mode = entry.getKey();
      Index index = entry.getValue();
      for (Query q : queries) {
        if (mode == Mode.FIELDS_ONLY && q.types().equals(DOMAINS)) continue;
        var result = run(index, owner, q, false);
        long total = result.getTotalCount();
        assertEquals(0, run(index, outsider, q, false).getTotalCount(), q.name());
        var deep = run(index, owner, q, true);
        assertEquals(total, deep.getTotalCount());
        assertEquals(ids(result), ids(deep));
        assertEquals(0, run(index, outsider, q, true).getTotalCount(), q.name());
        for (var hit : result.getHits()) {
          assertFalse(hit.getSourceAsMap().containsKey("possibleValues"));
        }
        counts.put(new Trial(mode, q), total);
        if (q.query().startsWith("[pv]")) {
          boolean active = mode == Mode.BOTH || (mode == Mode.DEFINITIONS && q.types().equals(DOMAINS));
          if (!active) assertEquals(0, total);
          else checkExact(q, corpus, result);
        }
      }
    }
    int rounds = Integer.getInteger("vc.rounds", 100);
    assertTrue(rounds > 0 && rounds <= 1000);
    measure(indexes, counts, rounds, 1);
    measure(indexes, counts, rounds, 4);
    // Exercise a live permission-only update after measurement, preserving the one-segment comparison.
    checkGrantAndRevocation(indexes.get(Mode.DEFINITIONS), corpus, owner, outsider);
  }

  private static void checkGrantAndRevocation(Index index, Corpus corpus, CedarRequestContext owner,
                                               CedarRequestContext outsider) throws Exception {
    var query = new Query("tail", "[pv]=\"" + corpus.tailIri() + "\"", DOMAINS);
    var original = run(index, owner, query, false);
    String id = original.getHits().get(0).getId();
    var document = corpus.domains().stream().map(Document::document)
        .filter(d -> id.equals(d.getCid())).findFirst().orElseThrow();
    var patch = NodeIndexingService.permissionProjectionFields(document);
    var shared = patch.deepCopy();
    shared.withArray("users").add(outsider.getCedarUser().getId() + "|viewer");
    assertTrue(index.writer().updatePermissionProjection(
        new ElasticsearchIndexingWorker.PermissionPatch(shared, index.writer().versionOf(id)), id));
    var visible = run(index, outsider, query, false);
    assertEquals(1, visible.getTotalCount());
    assertEquals(Set.of(id), ids(visible));
    assertTrue(index.writer().updatePermissionProjection(
        new ElasticsearchIndexingWorker.PermissionPatch(patch, index.writer().versionOf(id)), id));
    assertEquals(0, run(index, outsider, query, false).getTotalCount());
    assertEquals(0, run(index, outsider, query, true).getTotalCount());
    assertEquals(ids(original), ids(run(index, owner, query, false)));
  }

  private record Sample(Trial trial, long nanos) {}

  private static void measure(Map<Mode, Index> indexes, Map<Trial, Long> counts, int rounds, int clients)
      throws Exception {
    var random = new Random(260701);
    List<Trial> trials = new ArrayList<>(counts.keySet());
    Map<Trial, List<Long>> samples = new HashMap<>();
    var pool = Executors.newFixedThreadPool(clients);
    var users = ThreadLocal.withInitial(() -> context(OWNER));
    try {
      for (int i = -10; i < rounds; i++) {
        Collections.shuffle(trials, random);
        List<Callable<Sample>> tasks = new ArrayList<>();
        for (Trial trial : trials) {
          tasks.add(() -> {
            Index index = indexes.get(trial.mode());
            var user = users.get();
            long start = System.nanoTime();
            var result = run(index, user, trial.query(), false);
            long nanos = System.nanoTime() - start;
            assertEquals(counts.get(trial).longValue(), result.getTotalCount());
            return new Sample(trial, nanos);
          });
        }
        for (var future : pool.invokeAll(tasks)) {
          var sample = future.get();
          if (i >= 0) samples.computeIfAbsent(sample.trial(), key -> new ArrayList<>()).add(sample.nanos());
        }
      }
    } finally {
      pool.shutdownNow();
      assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
    }
    for (var entry : counts.entrySet()) {
      var trial = entry.getKey();
      var times = samples.get(trial);
      Collections.sort(times);
      System.out.printf(Locale.ROOT, "VC_QUERY %d %s %s hits=%d n=%d p50=%.3f p95=%.3f%n", clients, trial.mode(),
          trial.query().name(), entry.getValue(), rounds, times.get((rounds - 1) / 2) / 1e6,
          times.get((int) Math.ceil(rounds * .95) - 1) / 1e6);
    }
  }

  private static void checkExact(Query query, Corpus corpus, SearchResponseResult result) {
    if (!query.query().startsWith("[pv]=")) return;
    var documents = query.types().equals(DOMAINS) ? corpus.domains() : corpus.fields();
    Set<String> expected = new HashSet<>();
    for (var d : documents) {
      var labels = d.values().getValueLabels();
      boolean match = switch (query.name()) {
        case "exactFormer", "fieldFormer" -> labels.stream().anyMatch("Former Smoker"::equalsIgnoreCase);
        case "lung" -> labels.stream().anyMatch("lung"::equalsIgnoreCase);
        case "common" -> labels.stream().anyMatch("unknown"::equalsIgnoreCase);
        case "both", "three", "fieldBoth" -> labels.stream().anyMatch("yes"::equalsIgnoreCase)
            && labels.stream().anyMatch("no"::equalsIgnoreCase)
            && (!"three".equals(query.name()) || labels.stream().anyMatch("unknown"::equalsIgnoreCase));
        case "tail" -> d.values().getValueConcepts().contains(URLEncoder.encode(corpus.tailIri(), StandardCharsets.UTF_8));
        default -> throw new IllegalArgumentException(query.name());
      };
      if (match) expected.add(d.document().getCid());
    }
    assertEquals(expected.size(), result.getTotalCount(), query.name());
    assertTrue(expected.containsAll(ids(result)), query.name());
  }
}
