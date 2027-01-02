package org.metadatacenter.server.search.elasticsearch.worker;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.http.HttpHost;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.metadatacenter.config.OpensearchConfig;
import org.metadatacenter.model.request.ModifiedDateRange;
import org.metadatacenter.model.request.SearchSharingFilter;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedPermissions;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;
import org.opensearch.action.admin.indices.delete.DeleteIndexRequest;
import org.opensearch.action.admin.indices.refresh.RefreshRequest;
import org.opensearch.action.index.IndexRequest;
import org.opensearch.client.RequestOptions;
import org.opensearch.client.RestClient;
import org.opensearch.client.RestHighLevelClient;
import org.opensearch.client.indices.CreateIndexRequest;
import org.opensearch.common.xcontent.XContentType;
import org.opensearch.search.SearchHit;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Real matching with the shipped mapping, crossed with grouping, caller permissions and endpoint.
 * The REST corpus additionally proves extraction from stored artifacts and graph authorization. */
@Tag("integration")
class ArtifactContentQueryIT {
  private static final String INDEX = "cedar-content-query-it-" + UUID.randomUUID();
  private static final String URI = "https://example.org/terms/A?x=1&y=two#part";
  private static RestHighLevelClient client;
  private static ElasticsearchPermissionEnabledContentSearchingWorker worker;

  @BeforeAll
  static void seed() throws Exception {
    client = new RestHighLevelClient(RestClient.builder(new HttpHost(
        System.getenv().getOrDefault("CEDAR_OPENSEARCH_HOST", "127.0.0.1"),
        Integer.parseInt(System.getenv().getOrDefault("CEDAR_OPENSEARCH_REST_PORT", "9200")), "http")));
    ObjectMapper mapper = new ObjectMapper();
    try (var input = ArtifactContentQueryIT.class.getResourceAsStream("/cedar-search.json")) {
      var definition = mapper.readTree(input);
      client.indices().create(new CreateIndexRequest(INDEX)
          .settings(definition.get("settings").toString(), XContentType.JSON)
          .mapping(definition.at("/mappings/_doc").toString(), XContentType.JSON), RequestOptions.DEFAULT);
    }
    worker = new ElasticsearchPermissionEnabledContentSearchingWorker(mapper.readValue("""
        {"indexes":{"searchIndex":{"name":"%s"}},"maxResultWindow":100,"searchContextKeepAlive":60000}
        """.formatted(INDEX), OpensearchConfig.class), client);
    var ny = List.of(field("title", "title", "Statistics"),
        field("publisher", "publishing institution", "City of New York"),
        field("Contact Email", "Contact Email", "research@example.org"),
        Map.of("fieldName", "topic", "fieldValue", "Statistics", "fieldValueUri", encode(URI)));
    index("ny", ny, false);
    index("private-twin", ny, true);
    index("math", List.of(field("title", "title", "Mathematics"),
        field("publisher", "publishing institution", "City of New York")), false);
    index("boston", List.of(field("title", "title", "Statistics"),
        field("publisher", "publishing institution", "City of Boston")), false);
    index("gap", List.of(field("publisher", "publishing institution", "City of beautiful New York")), false);
    index("reversed", List.of(field("publisher", "publishing institution", "York New of City")), false);
    index("swapped", List.of(field("title", "title", "City of New York"),
        field("publisher", "publishing institution", "Statistics")), false);
    index("punctuation", List.of(field("Notes", "Notes", "stage: II")), false);
    index("email-distractor", List.of(field("Contact Email", "Contact Email", "nested@example.org"),
        field("publisher", "publishing institution", "Nested Institute")), false);
    index("date", List.of(field("SampleDate", "SampleDate", "2024-02-29")), false);
    index("different-uri", List.of(Map.of("fieldName", "topic", "fieldValue", "Statistics",
        "fieldValueUri", encode("https://example.org/terms/B"))), false);
    index("parenthesized-uri", List.of(Map.of("fieldName", "topic", "fieldValueUri",
        encode("https://example.org/terms/A_(B)"))), false);
    index("empty", List.of(), false);
    index("title-only", List.of(), false, "Astronomy register", "corpus Astronomy register");
    index("description-only", List.of(), false, "Record metadata", "corpus Astronomy register");
    index("value-only", List.of(field("Notes", "Notes", "Astronomy register")), false);
    index("rad-word", List.of(field("Notes", "Notes", "Rad dose")), false, "Rad dose", "corpus Rad dose");
    index("rad-substring", List.of(field("Notes", "Notes", "Radiation grade")), false, "Radiation grade", "corpus Radiation grade");
    index("slash", List.of(field("Units", "Units", "Moles/volume")), false,
        "Moles/volume in Dried blood spot", "corpus Moles/volume in Dried blood spot");
    index("hyphen", List.of(), false, "2-Dimensional Electrophoresis", "corpus 2-Dimensional Electrophoresis");
    index("cde-status", List.of(field("Patient Vital Status (5)", "Vital Status", "Alive")), false);
    index("cde-other-status", List.of(field("Patient Vital Status (2847330)", "Vital Status", "Alive")), false);
    index("cde-same-words", List.of(field("Status of Patient (5)", "Patient", "Vital")), false,
        "Patient Vital Status", "corpus Patient Vital Status 5");
    index("cde-question", List.of(field("Tumor [size]: mm", "Is the tumor (primary) known?", "Yes")), false);
    index("email", List.of(), false, "Contact", "corpus write to help-desk@example.org for access");
    index("url", List.of(), false, "Protocol", "corpus see https://example.org/guide/part-1?x=2 for the protocol");
    index("p-value", List.of(field("5", "5", "p<0.05")), false, "Significance p<0.05", "corpus grown 50% in C++");
    index("japanese", List.of(), false, "臨床試験", "corpus 臨床試験");
    index("x".repeat(400), List.of(field("Notes", "Notes", "w".repeat(40000))), false, "Long description",
        "corpus " + "word ".repeat(9000) + "finalword");
    index("accent", List.of(field("Notes", "Notes", "Entérite aiguë")), false, "Étude Clinique", "corpus Étude Clinique");
    index("accent-marks", List.of(), false, "e\u0301tude marks", "corpus e\u0301tude marks");
    index("devanagari", List.of(), false, "हिन्दी नाम", "corpus हिन्दी नाम");
    // Ranking: only the last of these is named exactly what a person types.
    index("rank-words", List.of(), false, "Protocol for a rankprobe", "corpus");
    index("rank-phrase", List.of(), false, "A rankprobe protocol", "corpus");
    index("rank-prefix", List.of(), false, "Rankprobe protocol for adults", "corpus");
    index("rank-one-word", List.of(), false, "Aardvark rankprobe", "corpus");
    index("rank-description", List.of(), false, "Aardvark", "corpus rankprobe protocol");
    index("rank-z-exact", List.of(), false, "Ránkprobe Protocol", "corpus");
    for (String name : List.of("order zebra", "order Éclair", "order Banana", "order apple", "order eclipse"))
      index("order-" + name.substring(6), List.of(), false, name, "corpus sortprobe");
    index("tie-z", List.of(), false, "Paging tie", "Paging tie");
    index("tie-a", List.of(), false, "Paging tie", "Paging tie");
    indexSharing("owner-private", "owner", List.of(key("owner")), null);
    indexSharing("reader-owned", "reader", List.of(key("reader")), null);
    for (ResourceRole role : List.of(ResourceRole.VIEWER, ResourceRole.EDITOR, ResourceRole.MANAGER))
      indexSharing("shared-" + role.name(), "owner", List.of(key("owner"),
          CedarNodeMaterializedPermissions.getKey("reader", role)), null);
    indexSharing("public-read", "owner", List.of(key("owner")), "read");
    indexSharing("public-write", "owner", List.of(key("owner")), "write");
    indexSharing("public-and-shared", "owner", List.of(key("owner"), key("reader")), "read");
    indexSharing("inaccessible", "third", List.of(key("third")), null);
    seedV1FilterFixtures();
    client.indices().refresh(new RefreshRequest(INDEX), RequestOptions.DEFAULT);
  }

  private static void seedV1FilterFixtures() throws Exception {
    // q_fields fixtures: distinct tokens in name, description, and identifier.
    indexDoc("qf-name", Map.of(
        "cid", "qf-name",
        "summaryText", "qfprobe alpha",
        "users", List.of(key("owner")),
        "info", Map.of("resourceType", "template", "schema:name", "qfprobe alpha",
            "schema:description", "ordinary text", "schema:identifier", "ID-001", "ownedBy", "owner")));
    indexDoc("qf-desc", Map.of(
        "cid", "qf-desc",
        "summaryText", "ordinary qfprobe alpha",
        "users", List.of(key("owner")),
        "info", Map.of("resourceType", "template", "schema:name", "ordinary title",
            "schema:description", "contains qfprobe alpha inside", "schema:identifier", "ID-002", "ownedBy", "owner")));
    indexDoc("qf-id", Map.of(
        "cid", "qf-id",
        "summaryText", "ordinary",
        "users", List.of(key("owner")),
        "info", Map.of("resourceType", "template", "schema:name", "ordinary title",
            "schema:description", "ordinary desc", "schema:identifier", "urn:cadsr:2563278", "ownedBy", "owner")));
    indexDoc("qf-id-url", Map.of(
        "cid", "qf-id-url",
        "summaryText", "ordinary",
        "users", List.of(key("owner")),
        "info", Map.of("resourceType", "template", "schema:name", "FHIR Patient",
            "schema:description", "ordinary", "schema:identifier", "https://hl7.org/fhir/StructureDefinition/Patient",
            "ownedBy", "owner")));

    // Version range + sort=version + publication_status fixtures (including folder and instance without versionKey/bibo:status).
    indexVersioned("ver-0-9-9", "template", "0.9.9", "0000000000.0000000009.0000000009", "bibo:draft", true);
    indexVersioned("ver-1-0-0", "template", "1.0.0", "0000000001.0000000000.0000000000", "bibo:published", false);
    indexVersioned("ver-1-2-0", "template", "1.2.0", "0000000001.0000000002.0000000000", "bibo:published", false);
    indexVersioned("ver-1-10-0", "template", "1.10.0", "0000000001.0000000010.0000000000", "bibo:published", true);
    indexVersioned("ver-2-0-0", "template", "2.0.0", "0000000002.0000000000.0000000000", "bibo:draft", true);
    indexDoc("ver-folder", Map.of(
        "cid", "ver-folder", "summaryText", "verprobe folder", "users", List.of(key("owner")),
        "info", Map.of("resourceType", "folder", "schema:name", "verprobe folder", "ownedBy", "owner")));
    indexDoc("ver-instance", Map.of(
        "cid", "ver-instance", "summaryText", "verprobe instance", "users", List.of(key("owner")),
        "info", Map.of("resourceType", "instance", "schema:name", "verprobe instance", "ownedBy", "owner")));

    // People, created date, categories, folder_id, is_open fixtures.
    indexDoc("meta-1", Map.of(
        "cid", "meta-1", "summaryText", "metaprobe one", "users", List.of(key("owner"), key("reader")),
        "categories", List.of("cat-a", "cat-b"),
        "ancestorFolderIds", List.of("folder-root", "folder-sub"),
        "isOpenEffective", true,
        "info", Map.of("resourceType", "template", "schema:name", "metaprobe one",
            "ownedBy", "owner", "pav:createdBy", "creator-a",
            "pav:createdOn", "2026-01-10T00:00:00Z", "pav:lastUpdatedOn", "2026-02-10T00:00:00Z")));
    indexDoc("meta-2", Map.of(
        "cid", "meta-2", "summaryText", "metaprobe two", "users", List.of(key("owner")),
        "categories", List.of("cat-a"),
        "ancestorFolderIds", List.of("folder-root", "folder-private"),
        "isOpenEffective", false,
        "info", Map.of("resourceType", "template", "schema:name", "metaprobe two",
            "ownedBy", "other-owner", "pav:createdBy", "creator-b",
            "pav:createdOn", "2026-03-10T00:00:00Z", "pav:lastUpdatedOn", "2026-04-10T00:00:00Z")));

    // Terminology filters (termSources, sourceSystems, ruleKinds, answersExpanded) fixtures.
    indexDoc("term-ncit-whole", Map.of(
        "cid", "term-ncit-whole", "summaryText", "termprobe whole", "users", List.of(key("owner")),
        "info", Map.of("resourceType", "value-constraint", "schema:name", "termprobe whole", "ownedBy", "owner"),
        "possibleValues", Map.of(
            "valueCount", 50000, "termSources", List.of("NCIT"),
            "sourceSystems", List.of("bioportal"), "ruleKinds", List.of("ontology"),
            "answersExpanded", false)));
    indexDoc("term-hp-enum", Map.of(
        "cid", "term-hp-enum", "summaryText", "termprobe enum", "users", List.of(key("owner")),
        "info", Map.of("resourceType", "value-constraint", "schema:name", "termprobe enum", "ownedBy", "owner"),
        "possibleValues", Map.of(
            "valueLabels", List.of("Fever", "Cough"), "valueCount", 2,
            "termSources", List.of("HP", "LOINC"),
            "sourceSystems", List.of("fhir"), "ruleKinds", List.of("enumerated"),
            "answersExpanded", true)));

    // Vocabulary list fixtures: one name within another, two spellings of one name, and a name no filter accepts.
    for (var entry : Map.of("vocab-a", List.of("VSPROBE", "vsprobe-Two", "not a token"),
        "vocab-b", List.of("VSPROBE-TWO")).entrySet())
      indexDoc(entry.getKey(), Map.of(
          "cid", entry.getKey(), "summaryText", "vocabprobe", "users", List.of(key("owner")),
          "info", Map.of("resourceType", "value-constraint", "schema:name", "vocabprobe", "ownedBy", "owner"),
          "possibleValues", Map.of("termSources", entry.getValue())));

    // is_based_on + q + categories + multi-pair booleanAnswers fixtures.
    String tpl = "https://repo.example/templates/t-combo";
    indexDoc("inst-1", Map.of(
        "cid", "inst-1", "summaryText", "comboprobe colorectal", "users", List.of(key("owner")),
        "categories", List.of("cat-a"),
        "ancestorFolderIds", List.of("folder-sub"),
        "isOpenEffective", true,
        "booleanTemplate", tpl,
        "booleanAnswers", List.of(
            Map.of("path", "/frozen", "values", List.of(true)),
            Map.of("path", "/consented", "values", List.of(false))),
        "infoFields", List.of(field("disease", "disease", "CRC")),
        "info", Map.of("resourceType", "instance", "schema:name", "inst-1", "schema:isBasedOn", tpl, "ownedBy", "owner")));
    indexDoc("inst-2", Map.of(
        "cid", "inst-2", "summaryText", "comboprobe colorectal", "users", List.of(key("owner")),
        "categories", List.of("cat-a"),
        "ancestorFolderIds", List.of("folder-sub"),
        "isOpenEffective", false,
        "booleanTemplate", tpl,
        "booleanAnswers", List.of(
            Map.of("path", "/frozen", "values", List.of(true)),
            Map.of("path", "/consented", "values", List.of(true))),
        "infoFields", List.of(field("disease", "disease", "CRC")),
        "info", Map.of("resourceType", "instance", "schema:name", "inst-2", "schema:isBasedOn", tpl, "ownedBy", "owner")));
    indexDoc("inst-other-tpl", Map.of(
        "cid", "inst-other-tpl", "summaryText", "comboprobe colorectal", "users", List.of(key("owner")),
        "categories", List.of("cat-a"),
        "infoFields", List.of(field("disease", "disease", "CRC")),
        "info", Map.of("resourceType", "instance", "schema:name", "inst-other-tpl",
            "schema:isBasedOn", "https://repo.example/templates/t-other", "ownedBy", "owner")));

    // Direct sharing-root vs descendant search fixtures (folder directly shared, child inherits only).
    indexDoc("direct-pub-folder", Map.of(
        "cid", "direct-pub-folder", "summaryText", "directshareprobe public folder",
        "users", List.of(key("owner")),
        "directUsers", List.of(),
        "computedEverybodyPermission", "read",
        "info", Map.of("resourceType", "folder", "schema:name", "directshareprobe public folder",
            "ownedBy", "owner", "everybodyPermission", "read", "isUserHome", false)));
    indexDoc("direct-pub-child", Map.of(
        "cid", "direct-pub-child", "summaryText", "directshareprobe public descendant",
        "users", List.of(key("owner")),
        "directUsers", List.of(),
        "computedEverybodyPermission", "read",
        "categories", List.of("cat-direct-share"),
        "ancestorFolderIds", List.of("direct-pub-folder"),
        "possibleValues", Map.of("termSources", List.of("DIRECTPUB"), "answersExpanded", true),
        "info", Map.of("resourceType", "value-constraint", "schema:name", "directshareprobe public descendant",
            "ownedBy", "owner", "datatype", "xsd:string", "isUserHome", false)));
    indexDoc("direct-pub-home", Map.of(
        "cid", "direct-pub-home", "summaryText", "directshareprobe user home",
        "users", List.of(key("owner")),
        "directUsers", List.of(key("reader")),
        "computedEverybodyPermission", "read",
        "info", Map.of("resourceType", "folder", "schema:name", "directshareprobe user home",
            "ownedBy", "owner", "everybodyPermission", "read", "isUserHome", true)));
    indexDoc("direct-me-folder", Map.of(
        "cid", "direct-me-folder", "summaryText", "directshareprobe me folder",
        "users", List.of(key("owner"), key("reader")),
        "directUsers", List.of(key("reader")),
        "info", Map.of("resourceType", "folder", "schema:name", "directshareprobe me folder",
            "ownedBy", "owner", "isUserHome", false)));
    indexDoc("direct-me-child", Map.of(
        "cid", "direct-me-child", "summaryText", "directshareprobe me descendant",
        "users", List.of(key("owner"), key("reader")),
        "directUsers", List.of(),
        "categories", List.of("cat-direct-share"),
        "ancestorFolderIds", List.of("direct-me-folder"),
        "possibleValues", Map.of("termSources", List.of("DIRECTME"), "answersExpanded", true),
        "info", Map.of("resourceType", "value-constraint", "schema:name", "directshareprobe me descendant",
            "ownedBy", "owner", "datatype", "xsd:string", "isUserHome", false)));
  }

  private static void indexDoc(String id, Map<String, Object> source) throws Exception {
    client.index(new IndexRequest(INDEX).id(id).source(source), RequestOptions.DEFAULT);
  }

  private static void indexVersioned(String id, String type, String version, String versionKey,
                                     String status, boolean latest) throws Exception {
    indexDoc(id, Map.of(
        "cid", id, "summaryText", "verprobe " + version, "versionKey", versionKey,
        "users", List.of(key("owner")),
        "info", Map.of("resourceType", type, "schema:name", "verprobe " + version,
            "pav:version", version, "bibo:status", status, "isLatestVersion", latest, "ownedBy", "owner")));
  }

  private static String encode(String value) { return URLEncoder.encode(value, StandardCharsets.UTF_8); }
  private static Map<String, String> field(String name, String label, String value) {
    return Map.of("fieldName", name, "fieldPrefLabel", label, "fieldValue", value);
  }
  private static void index(String id, List<? extends Map<String, String>> fields, boolean hidden) throws Exception {
    index(id, fields, hidden, id, "corpus " + id);
  }
  private static void index(String id, List<? extends Map<String, String>> fields, boolean hidden,
                            String name, String summary) throws Exception {
    client.index(new IndexRequest(INDEX).id(id).source(Map.of(
        "cid", id, "summaryText", summary, "infoFields", fields,
        "info", Map.of("resourceType", "instance", "schema:name", name, "schema:description", summary),
        "users", hidden ? List.of(key("owner")) : List.of(key("owner"), key("reader")))), RequestOptions.DEFAULT);
  }
  private static String key(String user) { return CedarNodeMaterializedPermissions.getKey(user, ResourceRole.VIEWER); }
  private static void indexSharing(String id, String owner, List<String> users, String everybody) throws Exception {
    var source = new LinkedHashMap<String, Object>(Map.of("cid", id, "summaryText", "sharingprobe",
        "infoFields", List.of(field("Notes", "Notes", "Sharingprobe")), "users", users,
        "info", Map.of("resourceType", "instance", "schema:name", id, "ownedBy", owner)));
    if (everybody != null) source.put("computedEverybodyPermission", everybody);
    client.index(new IndexRequest(INDEX).id(id).source(source), RequestOptions.DEFAULT);
  }
  private static CedarUser user(String id) { CedarUser user = new CedarUser(); user.setId(id); return user; }
  private static CedarRequestContext context(String id) {
    CedarUser user = user(id);
    CedarRequestContext context = mock(CedarRequestContext.class);
    when(context.getCedarUser()).thenReturn(user);
    return context;
  }
  private record Case(String query, Set<String> expected) {}
  private static Case c(String query, String... ids) { return new Case(query, Set.of(ids)); }

  static Stream<Arguments> matrix() {
    List<Case> cases = List.of(
        c("publisher:\"City of New York\"", "ny", "private-twin", "math"),
        c("\"publishing institution\":\"City of New York\"", "ny", "private-twin", "math"),
        c("\"Contact Email\":\"research@example.org\"", "ny", "private-twin"),
        c("title:Statistics AND publisher:\"City of New York\"", "ny", "private-twin"),
        c("title:Mathematics OR (title:Statistics AND publisher:\"City of New York\")", "ny", "private-twin", "math"),
        c("title:Mathematics OR title:Statistics AND publisher:\"City of New York\"", "ny", "private-twin", "math"),
        c("title:Statistics NOT publisher:\"City of New York\"", "boston"),
        c("publisher:", "ny", "private-twin", "math", "boston", "gap", "reversed", "swapped", "email-distractor"),
        c("publisher:*", "ny", "private-twin", "math", "boston", "gap", "reversed", "swapped", "email-distractor"),
        c("\"publishing institution\":", "ny", "private-twin", "math", "boston", "gap", "reversed", "swapped", "email-distractor"),
        c("*:\"City of New York\"", "ny", "private-twin", "math", "swapped"),
        c(":\"City of New York\"", "ny", "private-twin", "math", "swapped"),
        c("Publish*:\"City of New York\"", "ny", "private-twin", "math"),
        c("publ?sher:\"City of New York\"", "ny", "private-twin", "math"),
        c("Notes:\"stage: II\"", "punctuation"),
        c("Notes:\"stage: III\""),
        c("SampleDate:\"2024-02-29\"", "date"),
        c("SampleDate:\"2024-02-28\""),
        c("publisher:\"nested@example.org\""),
        c("topic:" + URI, "ny", "private-twin"),
        c("topic:https://example.org/terms/B", "different-uri"),
        c("topic:https://example.org/terms/A_(B)", "parenthesized-uri"),
        c("publisher:" + URI),
        c("(topic:" + URI + ") AND title:Statistics", "ny", "private-twin"),
        c("Astronomy", "title-only", "description-only"),
        c("stronom", "title-only", "description-only"),
        c("Astron*", "title-only", "description-only"),
        c("Astron?my", "title-only", "description-only"),
        c("\"Astronomy register\"", "title-only", "description-only"),
        c("Notes:Astronomy", "value-only"),
        c("Astronomy AND Notes:Astronomy"),
        c("Astronomy OR Notes:Astronomy", "title-only", "description-only", "value-only"),
        c("Rad", "rad-word", "rad-substring"),
        c("\"Rad\"", "rad-word"),
        c("\"RAD\"", "rad-word"),
        c("(\"Rad\" OR Astronomy) AND NOT grade", "rad-word", "title-only", "description-only"),
        c("rad*", "rad-word", "rad-substring"),
        c("rad\\*"),
        c("r\\?d"),
        c("\"rad*\"", "rad-word"),
        c("\"2-Dimensional\"", "hyphen"),
        c("\"2-Dimensional Electrophoresis\"", "hyphen"),
        c("\"Moles/volume\"", "slash"),
        c("\"Moles/volume in Dried\"", "slash"),
        c("\"Moles volume in Dried\"", "slash"),
        c("Units:\"Moles/volume\"", "slash"),
        c("Notes:\"Rad\"", "rad-word"),
        c("Notes:Rad\\*", "rad-word"),
        c("Notes: Rad", "rad-word"),
        c("Notes: AND \"Rad\"", "rad-word"),
        c("[pv]Rad"),
        c("[pv](Rad OR Astronomy)"),
        c("help-desk@example.org", "email"),
        c("desk@example.org", "email"),
        c("https://example.org/guide/part-1?x=2", "url"),
        c("\"https://example.org/guide/part-1?x=2\"", "url"),
        c("(https://example.org/guide/part-1?x=2)", "url"),
        c("<https://example.org/guide/part-1?x=2>", "url"),
        c("see=https://example.org/guide/part-1?x=2", "url"),
        c("<https://example.org/guide/part-3>"),
        c("https://example.org/guide/part-3"),
        c("\"see https://example.org/guide/part-1?x=2 for\"", "url"),
        c("\"see https://example.org/guide/part-3 for\""),
        c("p<0.05", "p-value"),
        c("50%", "p-value"),
        c("Moles/volume", "slash"),
        c("Moles/mass"),
        c("臨床", "japanese"),
        c("試験臨床"),
        c("etude", "accent", "accent-marks"),
        c("ÉTUDE", "accent", "accent-marks"),
        c("étud*", "accent", "accent-marks"),
        c("\"etude clinique\"", "accent"),
        c("Notes:enterite", "accent"),
        c("Notes:\"Enterite aigue\"", "accent"),
        c("हिन्दी", "devanagari"),
        c("5:p<0.05", "p-value"),
        c("Units:Moles/volume", "slash"),
        c("finalword", "x".repeat(400)),
        c("\"Patient Vital Status (5)\":", "cde-status"),
        c("\"Patient Vital Status \\(5\\)\":", "cde-status"),
        c("\"Patient Vital Status (5)\":Alive", "cde-status"),
        c("\"Patient Vital Status (5)\":Dead"),
        c("\"Patient Vital Status (5)\": OR \"Patient Vital Status (2847330)\":", "cde-status", "cde-other-status"),
        c("\"Vital Status\": NOT \"Patient Vital Status (5)\":", "cde-other-status"),
        c("\"Tumor [size]: mm\":Yes", "cde-question"),
        c("\"Is the tumor (primary) known?\":Yes", "cde-question"));
    return cases.stream().flatMap(test -> Stream.of(false, true).flatMap(wrapped ->
        Stream.of("owner", "reader").flatMap(user -> Stream.of(false, true).map(deep -> Arguments.of(
            wrapped ? "corpus AND (" + test.query + ")" : test.query, user, deep,
            test.expected.stream().filter(id -> user.equals("owner") || !id.equals("private-twin")).collect(Collectors.toSet()))))));
  }

  @ParameterizedTest(name = "{0} / {1} / deep={2}")
  @MethodSource("matrix")
  void matchesOnlyTheDeclaredArtifacts(String query, String user, boolean deep, Set<String> expected) throws Exception {
    var result = deep
        ? worker.searchDeep(context(user), query, List.of("instance"), ResourceVersionFilter.ALL,
            ResourcePublicationStatusFilter.ALL, null, List.of("name"), 100, 0, ModifiedDateRange.ALL, SearchSharingFilter.ALL)
        : worker.search(context(user), query, List.of("instance"), ResourceVersionFilter.ALL,
            ResourcePublicationStatusFilter.ALL, null, List.of("name"), 100, 0, ModifiedDateRange.ALL, SearchSharingFilter.ALL);
    List<String> ids = result.getHits().stream().map(SearchHit::getId).toList();
    assertEquals(expected.size(), result.getTotalCount());
    assertEquals(expected.size(), ids.size());
    assertEquals(expected, Set.copyOf(ids));
  }

  @Test
  void optionalNameRankingDoesNotRejectLongQuotedPhrases() throws Exception {
    for (String phrase : List.of("ab ".repeat(1300), "界".repeat(400), "ß".repeat(600))) {
      String query = "\"" + phrase + "\"";
      assertEquals(List.of(), names(query, null));
      assertEquals(List.of(), names(query, List.of("foldersFirst")));
    }
  }

  @Test
  void aSearchWithoutASortPutsTheNameThatWasTypedFirst() throws Exception {
    for (String query : List.of("rankprobe protocol", "\"Rankprobe protocol\"", "RANKPROBE PROTOCOL")) {
      List<String> ids = names(query, null);
      assertEquals(List.of("rank-z-exact", "rank-prefix", "rank-phrase"), ids.subList(0, 3), query);
    }
    assertEquals(List.of("rank-z-exact", "rank-prefix", "rank-phrase", "rank-words", "rank-one-word", "rank-description"),
        names("rankprobe protocol", null).stream().filter(id -> id.startsWith("rank-")).toList());
  }

  @Test
  void foldersFirstAloneRanksTheRestByBestMatch() throws Exception {
    assertEquals(names("rankprobe protocol", null), names("rankprobe protocol", List.of("foldersFirst")));
  }

  @Test
  void aSortByNameIgnoresCaseAndAccents() throws Exception {
    List<String> ascending = List.of("order-apple", "order-Banana", "order-Éclair", "order-eclipse", "order-zebra");
    assertEquals(ascending, names("sortprobe", List.of("name")));
    assertEquals(ascending.reversed(), names("sortprobe", List.of("-name")));
    assertEquals(ascending, names("sortprobe", null), "results that rank alike follow their names");
  }

  private static List<String> names(String query, List<String> sort) throws Exception {
    return worker.search(context("owner"), query, List.of("instance"), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, null, sort, 100, 0, ModifiedDateRange.ALL, SearchSharingFilter.ALL)
        .getHits().stream().map(SearchHit::getId).toList();
  }

  static Stream<Arguments> sharingMatrix() {
    return Stream.of(SearchSharingFilter.values())
        .flatMap(sharing -> Stream.of("owner", "reader")
        .flatMap(user -> Stream.of("search", "search-deep", "continuation")
            .map(path -> Arguments.of(sharing, user, path))));
  }

  /** A search of what is shared with a user finds what they own only where it is told they cannot open the folder. */
  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"search", "search-deep", "continuation"})
  void whatAUserOwnsInAFolderTheyCannotOpenIsAmongWhatIsSharedWithThem(String path) throws Exception {
    List<String> elsewhere = List.of("reader-owned", "owner-private", "no-such-document");
    var hits = switch (path) {
      case "search" -> worker.search(context("reader"), "Notes:Sharingprobe", List.of("instance"), ResourceVersionFilter.ALL,
          ResourcePublicationStatusFilter.ALL, null, List.of("name"), 100, 0, ModifiedDateRange.ALL,
          SearchSharingFilter.SHARED_WITH_ME, Optional.empty(), List.of(), elsewhere).getHits();
      case "search-deep" -> worker.searchDeep(context("reader"), "Notes:Sharingprobe", List.of("instance"), ResourceVersionFilter.ALL,
          ResourcePublicationStatusFilter.ALL, null, List.of("name"), 100, 0, ModifiedDateRange.ALL,
          SearchSharingFilter.SHARED_WITH_ME, Optional.empty(), List.of(), elsewhere).getHits();
      default -> worker.searchDeepPage(context("reader"), "Notes:Sharingprobe", List.of("instance"), ResourceVersionFilter.ALL,
          ResourcePublicationStatusFilter.ALL, null, List.of("name"), 100, null, null, ModifiedDateRange.ALL,
          SearchSharingFilter.SHARED_WITH_ME, Optional.empty(), List.of(), elsewhere).result().getHits();
    };
    // Naming someone else's document does not disclose it.
    assertEquals(Set.of("shared-VIEWER", "shared-EDITOR", "shared-MANAGER", "public-and-shared", "reader-owned"),
        hits.stream().map(SearchHit::getId).collect(Collectors.toSet()));
  }

  @ParameterizedTest(name = "{0} / {1} / {2}")
  @MethodSource("sharingMatrix")
  void sharingConstrainsCountsAndEveryPage(SearchSharingFilter sharing, String user, String path) throws Exception {
    Set<String> shared = Set.of("shared-VIEWER", "shared-EDITOR", "shared-MANAGER");
    Set<String> expected = switch (sharing) {
      case SHARED_WITH_EVERYBODY -> Set.of("public-read", "public-write", "public-and-shared");
      case SHARED_WITH_ME -> user.equals("reader")
          ? Stream.concat(shared.stream(), Stream.of("public-and-shared")).collect(Collectors.toSet()) : Set.of();
      case ALL -> Stream.concat(shared.stream(), Stream.of("public-read", "public-write", "public-and-shared",
          user.equals("reader") ? "reader-owned" : "owner-private")).collect(Collectors.toSet());
      case OWNED_BY_ME -> user.equals("reader")
          ? Set.of("reader-owned")
          : Stream.concat(shared.stream(),
              Stream.of("owner-private", "public-read", "public-write", "public-and-shared")).collect(Collectors.toSet());
    };
    List<String> ids = new ArrayList<>();
    if (path.equals("continuation")) {
      String pit = null;
      Object[] after = null;
      try {
        for (int page = 0; page < 10; page++) {
          var result = worker.searchDeepPage(context(user), "Notes:Sharingprobe", List.of("instance"),
              ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, null, List.of("name"),
              2, pit, after, ModifiedDateRange.ALL, sharing);
          if (page == 0) assertEquals(expected.size(), result.result().getTotalCount());
          ids.addAll(result.result().getHits().stream().map(SearchHit::getId).toList());
          pit = result.pointInTimeId(); after = result.nextSearchAfter();
          if (pit == null) break;
        }
        assertNull(pit, "Continuation must exhaust the scoped result set");
      } finally { if (pit != null) client.deletePit(new org.opensearch.action.search.DeletePitRequest(pit), RequestOptions.DEFAULT); }
    } else {
      var result = path.equals("search-deep")
          ? worker.searchDeep(context(user), "Notes:Sharingprobe", List.of("instance"), ResourceVersionFilter.ALL,
              ResourcePublicationStatusFilter.ALL, null, List.of("name"), 100, 0, ModifiedDateRange.ALL, sharing)
          : worker.search(context(user), "Notes:Sharingprobe", List.of("instance"), ResourceVersionFilter.ALL,
              ResourcePublicationStatusFilter.ALL, null, List.of("name"), 100, 0, ModifiedDateRange.ALL, sharing);
      assertEquals(expected.size(), result.getTotalCount());
      ids.addAll(result.getHits().stream().map(SearchHit::getId).toList());
    }
    assertEquals(expected.size(), ids.size(), "No duplicate results across pages");
    assertEquals(expected, Set.copyOf(ids));
  }

  @AfterAll
  static void cleanup() throws Exception {
    if (client == null) return;
    try { client.indices().delete(new DeleteIndexRequest(INDEX), RequestOptions.DEFAULT); }
    finally { client.close(); }
  }

  @org.junit.jupiter.api.Test
  void equalNamesUseTheSameIdentifierOrderAcrossOrdinaryAndDeepPages() throws Exception {
    for (boolean deep : List.of(false, true)) {
      List<String> ids = new ArrayList<>();
      for (int offset = 0; offset < 2; offset++) {
        var result = deep
            ? worker.searchDeep(context("reader"), "\"Paging tie\"", List.of("instance"), ResourceVersionFilter.ALL,
                ResourcePublicationStatusFilter.ALL, null, List.of("name"), 1, offset, ModifiedDateRange.ALL,
                SearchSharingFilter.ALL)
            : worker.search(context("reader"), "\"Paging tie\"", List.of("instance"), ResourceVersionFilter.ALL,
                ResourcePublicationStatusFilter.ALL, null, List.of("name"), 1, offset, ModifiedDateRange.ALL,
                SearchSharingFilter.ALL);
        assertEquals(2, result.getTotalCount());
        ids.addAll(result.getHits().stream().map(SearchHit::getId).toList());
      }
      assertEquals(List.of("tie-a", "tie-z"), ids);
    }
  }

  @Test
  void qFieldsRestrictsPlainTermsWithoutAffectingIdentifierOrPrefixedSyntax() throws Exception {
    assertEquals(Set.of("qf-name"), hitIds("qfprobe", SearchFilters.builder().qFields(Set.of(SearchQueryField.NAME)).build()));
    assertEquals(Set.of("qf-desc"), hitIds("qfprobe", SearchFilters.builder().qFields(Set.of(SearchQueryField.DESCRIPTION)).build()));
    assertEquals(Set.of("qf-name", "qf-desc"),
        hitIds("qfprobe", SearchFilters.builder().qFields(Set.of(SearchQueryField.NAME, SearchQueryField.DESCRIPTION)).build()));
    assertEquals(Set.of("qf-id"),
        hitIds("\"urn:cadsr:2563278\"", SearchFilters.builder().qFields(Set.of(SearchQueryField.IDENTIFIER)).build()));
    assertEquals(Set.of("qf-id"),
        hitIds("2563278", SearchFilters.builder().qFields(Set.of(SearchQueryField.IDENTIFIER)).build()));
    assertEquals(Set.of("qf-id-url"),
        hitIds("https://hl7.org/fhir/StructureDefinition/Patient",
            SearchFilters.builder().qFields(Set.of(SearchQueryField.IDENTIFIER)).build()));
    // [pv] and field:value are not restricted by q_fields.
    assertEquals(Set.of("term-hp-enum"),
        hitIds("[pv]=Fever", SearchFilters.builder().qFields(Set.of(SearchQueryField.IDENTIFIER)).build()));
    assertEquals(Set.of("inst-1", "inst-2", "inst-other-tpl"),
        hitIds("disease:CRC", SearchFilters.builder().qFields(Set.of(SearchQueryField.IDENTIFIER)).build()));
  }

  @Test
  void versionRangeVersionSortAndStrictPublicationStatusExcludeUnversionedArtifacts() throws Exception {
    // min_version=1 & max_version=1 -> 1.0.0, 1.2.0, 1.10.0 (excludes 0.9.9, 2.0.0, folder, instance).
    SearchFilters v1 = SearchFilters.builder().versionRange(VersionRangeFilter.parse("1", "1")).build();
    assertEquals(Set.of("ver-1-0-0", "ver-1-2-0", "ver-1-10-0"), hitIds("verprobe", v1));

    // version=latest & max_version=0 -> only 0.9.9.
    SearchFilters preOne = SearchFilters.builder().versionRange(VersionRangeFilter.parse(null, "0")).build();
    assertEquals(Set.of("ver-0-9-9"), worker.search(context("owner"), "verprobe", List.of(),
        ResourceVersionFilter.LATEST, ResourcePublicationStatusFilter.ALL, List.of("version"), 20, 0, preOne)
        .getHits().stream().map(SearchHit::getId).collect(Collectors.toSet()));

    // sort=version orders semantically (1.2.0 before 1.10.0) with unversioned last; foldersFirst groups folders first.
    List<String> asc = worker.search(context("owner"), "verprobe", List.of(), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, List.of("version"), 20, 0, SearchFilters.NONE)
        .getHits().stream().map(SearchHit::getId).toList();
    assertEquals(List.of("ver-0-9-9", "ver-1-0-0", "ver-1-2-0", "ver-1-10-0", "ver-2-0-0", "ver-folder", "ver-instance"), asc);

    List<String> foldersFirstDesc = worker.search(context("owner"), "verprobe", List.of(), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, List.of("foldersFirst", "-version"), 20, 0, SearchFilters.NONE)
        .getHits().stream().map(SearchHit::getId).toList();
    assertEquals(List.of("ver-folder", "ver-2-0-0", "ver-1-10-0", "ver-1-2-0", "ver-1-0-0", "ver-0-9-9", "ver-instance"),
        foldersFirstDesc);

    // Locked Decision #2: publication_status=bibo:published / bibo:draft strictly excludes folders and instances.
    Set<String> published = worker.search(context("owner"), "verprobe", List.of(), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.PUBLISHED, List.of(), 20, 0, SearchFilters.NONE)
        .getHits().stream().map(SearchHit::getId).collect(Collectors.toSet());
    assertEquals(Set.of("ver-1-0-0", "ver-1-2-0", "ver-1-10-0"), published);

    Set<String> draft = worker.search(context("owner"), "verprobe", List.of(), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.DRAFT, List.of(), 20, 0, SearchFilters.NONE)
        .getHits().stream().map(SearchHit::getId).collect(Collectors.toSet());
    assertEquals(Set.of("ver-0-9-9", "ver-2-0-0"), draft);
  }

  @Test
  void peopleCreatedDateCategoriesFolderAndIsOpenFiltersWorkAndRespectPermissions() throws Exception {
    assertEquals(Set.of("meta-1"), hitIds("metaprobe", SearchFilters.builder().ownedBy(List.of("owner")).build()));
    assertEquals(Set.of("meta-1", "meta-2"),
        hitIds("metaprobe", SearchFilters.builder().ownedBy(List.of("owner", "other-owner")).build()));
    assertEquals(Set.of("meta-2"), hitIds("metaprobe", SearchFilters.builder().createdBy(List.of("creator-b")).build()));

    long feb1 = java.time.Instant.parse("2026-02-01T00:00:00Z").toEpochMilli();
    assertEquals(Set.of("meta-1"), hitIds("metaprobe", SearchFilters.builder().created(new ModifiedDateRange(null, feb1)).build()));
    assertEquals(Set.of("meta-2"), hitIds("metaprobe", SearchFilters.builder().created(new ModifiedDateRange(feb1, null)).build()));

    assertEquals(Set.of("meta-1", "meta-2"), hitIds("metaprobe", SearchFilters.builder()
        .categoryIds(List.of("cat-a", "cat-b")).categoryMatch(CategoryMatch.ANY).build()));
    assertEquals(Set.of("meta-1"), hitIds("metaprobe", SearchFilters.builder()
        .categoryIds(List.of("cat-a", "cat-b")).categoryMatch(CategoryMatch.ALL).build()));

    assertEquals(Set.of("meta-1"), hitIds("metaprobe", SearchFilters.builder().folderId("folder-sub").build()));
    // Reader cannot read meta-2 inside folder-private -> 0 hits without leaking folder existence.
    assertEquals(Set.of(), worker.search(context("reader"), "metaprobe", List.of(), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, List.of(), 20, 0,
        SearchFilters.builder().folderId("folder-private").build())
        .getHits().stream().map(SearchHit::getId).collect(Collectors.toSet()));

    assertEquals(Set.of("meta-1"), hitIds("metaprobe", SearchFilters.builder().isOpen(true).build()));
    assertEquals(Set.of("meta-2"), hitIds("metaprobe", SearchFilters.builder().isOpen(false).build()));
  }

  @Test
  void terminologyFiltersMatchCaseInsensitivelyAndProjectLightweightMetadata() throws Exception {
    SearchResponseResult whole = worker.search(context("owner"), null, List.of("value-constraint"),
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, List.of(), 20, 0,
        SearchFilters.builder().termSources(List.of("ncit")).sourceSystems(List.of("BioPortal"))
            .ruleKinds(List.of("ontology")).build());
    assertEquals(List.of("term-ncit-whole"), whole.getHits().stream().map(SearchHit::getId).toList());
    SearchHit hit = whole.getHits().get(0);
    assertEquals(50000L, ((Number) hit.field("possibleValues.valueCount").getValue()).longValue());
    @SuppressWarnings("unchecked")
    Map<String, Object> pv = (Map<String, Object>) hit.getSourceAsMap().get("possibleValues");
    assertEquals(Set.of("termSources", "ruleKinds", "answersExpanded"), pv.keySet());
    assertEquals(List.of("NCIT"), pv.get("termSources"));
    assertEquals(Boolean.FALSE, pv.get("answersExpanded"));

    assertEquals(Set.of("term-hp-enum"), hitIds(null, SearchFilters.builder()
        .termSources(List.of("LOINC")).sourceSystems(List.of("fhir")).ruleKinds(List.of("enumerated")).build()));
  }

  @Test
  void vocabulariesAreListedFromWhatTheUserCanReadAndEachOneFindsItsConstraints() throws Exception {
    Pattern accepted = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:/-]{0,99}");
    // Sources cited twice come before those cited once. Equal counts are in name order, and "not a token" is never listed.
    assertEquals(new TermSourceList(7, List.of("vsprobe-Two", "DIRECTME", "DIRECTPUB", "HP", "LOINC", "NCIT", "VSPROBE")),
        worker.findTermSources(user("owner"), "", accepted, 50));
    assertEquals(new TermSourceList(7, List.of("vsprobe-Two", "DIRECTME")),
        worker.findTermSources(user("owner"), " ", accepted, 2), "the total is counted before the limit");

    // The whole name precedes a more widely cited name that only begins with the text, and case does not matter.
    assertEquals(new TermSourceList(2, List.of("VSPROBE", "vsprobe-Two")),
        worker.findTermSources(user("owner"), "VsProbe", accepted, 50));
    assertEquals(List.of("vsprobe-Two"), worker.findTermSources(user("owner"), "-two", accepted, 50).termSources());
    for (String unmatched : List.of("nosuchvocabulary", ".*", "not a token", "*"))
      assertEquals(new TermSourceList(0, List.of()), worker.findTermSources(user("owner"), unmatched, accepted, 50), unmatched);

    // A reader sees what is shared with them or with everybody, and nothing that only the owner can read.
    assertEquals(new TermSourceList(2, List.of("DIRECTME", "DIRECTPUB")),
        worker.findTermSources(user("reader"), "", accepted, 50));
    assertEquals(new TermSourceList(1, List.of("DIRECTPUB")),
        worker.findTermSources(user("stranger"), "", accepted, 50));

    for (String source : worker.findTermSources(user("owner"), "", accepted, 50).termSources())
      assertFalse(hitIds(null, SearchFilters.builder().termSources(List.of(source)).build()).isEmpty(), source);
  }

  @Test
  void isBasedOnComposesWithQueryCategoriesFolderIsOpenAndMultipleBooleanAnswers() throws Exception {
    String tpl = "https://repo.example/templates/t-combo";
    assertEquals(Set.of("inst-1", "inst-2"), hitIds("disease:CRC", SearchFilters.builder()
        .isBasedOn(tpl).categoryId("cat-a").folderId("folder-sub").build()));
    assertEquals(Set.of("inst-1"), hitIds("disease:CRC", SearchFilters.builder()
        .isBasedOn(tpl).categoryId("cat-a").isOpen(true).build()));
    assertEquals(Set.of("inst-1"), hitIds("disease:CRC", SearchFilters.builder()
        .isBasedOn(tpl)
        .booleanAnswers(List.of(
            new BooleanAnswerFilter(tpl, "/frozen", "true"),
            new BooleanAnswerFilter(tpl, "/consented", "false")))
        .build()));
    assertEquals(Set.of("inst-2"), hitIds(null, SearchFilters.builder()
        .isBasedOn(tpl)
        .booleanAnswers(List.of(
            new BooleanAnswerFilter(tpl, "/frozen", "true"),
            new BooleanAnswerFilter(tpl, "/consented", "true")))
        .build()));
  }

  @Test
  void directSharingOnlyReturnsOnlyDirectRootsWhileSearchAndFiltersFindDescendants() throws Exception {
    // Plain shared-with-everybody browse returns only direct roots (excludes inherited child and user home).
    Set<String> directPub = worker.search(context("reader"), null, List.of(), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, List.of("name"), 100, 0,
        SearchFilters.builder().sharing(SearchSharingFilter.SHARED_WITH_EVERYBODY).directSharingOnly(true).build())
        .getHits().stream().map(SearchHit::getId).filter(id -> id.startsWith("direct-")).collect(Collectors.toSet());
    assertEquals(Set.of("direct-pub-folder"), directPub);

    // Searching or filtering inside shared-with-everybody finds descendants via computedEverybodyPermission.
    Set<String> searchedPub = worker.search(context("reader"), "directshareprobe", List.of(), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, List.of("name"), 100, 0,
        SearchFilters.builder().sharing(SearchSharingFilter.SHARED_WITH_EVERYBODY).directSharingOnly(false).build())
        .getHits().stream().map(SearchHit::getId).filter(id -> id.startsWith("direct-")).collect(Collectors.toSet());
    assertEquals(Set.of("direct-pub-folder", "direct-pub-child", "direct-pub-home"), searchedPub);

    Set<String> filteredPub = worker.search(context("reader"), null, List.of(), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, List.of("name"), 100, 0,
        SearchFilters.builder().sharing(SearchSharingFilter.SHARED_WITH_EVERYBODY).directSharingOnly(false)
            .categoryId("cat-direct-share").termSources(List.of("DIRECTPUB")).datatypes(List.of("xsd:string")).build())
        .getHits().stream().map(SearchHit::getId).collect(Collectors.toSet());
    assertEquals(Set.of("direct-pub-child"), filteredPub);

    // Plain shared-with-me browse returns only direct roots (excludes inherited child and user home).
    Set<String> directMe = worker.search(context("reader"), null, List.of(), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, List.of("name"), 100, 0,
        SearchFilters.builder().sharing(SearchSharingFilter.SHARED_WITH_ME).directSharingOnly(true).build())
        .getHits().stream().map(SearchHit::getId).filter(id -> id.startsWith("direct-")).collect(Collectors.toSet());
    assertEquals(Set.of("direct-me-folder"), directMe);

    // Searching or filtering inside shared-with-me finds descendants via materialized users.
    Set<String> searchedMe = worker.search(context("reader"), "directshareprobe", List.of(), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, List.of("name"), 100, 0,
        SearchFilters.builder().sharing(SearchSharingFilter.SHARED_WITH_ME).directSharingOnly(false).build())
        .getHits().stream().map(SearchHit::getId).filter(id -> id.startsWith("direct-")).collect(Collectors.toSet());
    assertEquals(Set.of("direct-me-folder", "direct-me-child"), searchedMe);

    Set<String> filteredMe = worker.search(context("reader"), null, List.of(), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, List.of("name"), 100, 0,
        SearchFilters.builder().sharing(SearchSharingFilter.SHARED_WITH_ME).directSharingOnly(false)
            .categoryId("cat-direct-share").termSources(List.of("DIRECTME")).datatypes(List.of("xsd:string")).build())
        .getHits().stream().map(SearchHit::getId).collect(Collectors.toSet());
    assertEquals(Set.of("direct-me-child"), filteredMe);
  }

  private static Set<String> hitIds(String query, SearchFilters filters) throws Exception {
    return worker.search(context("owner"), query, List.of(), ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, List.of(), 50, 0, filters)
        .getHits().stream().map(SearchHit::getId).collect(Collectors.toSet());
  }
}
