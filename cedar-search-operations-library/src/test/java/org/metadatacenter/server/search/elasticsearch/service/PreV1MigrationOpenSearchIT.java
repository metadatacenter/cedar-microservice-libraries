package org.metadatacenter.server.search.elasticsearch.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.http.HttpHost;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.OpensearchConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.id.CedarValueConstraintId;
import org.metadatacenter.model.BiboStatus;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.model.folderserver.basic.FolderServerValueConstraint;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.model.folderserver.extract.FolderServerSchemaArtifactExtract;
import org.metadatacenter.model.folderserver.extract.FolderServerValueConstraintExtract;
import org.metadatacenter.model.folderserver.info.FolderServerNodeInfo;
import org.metadatacenter.model.response.FolderServerNodeListResponse;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.search.IndexingDocumentDocument;
import org.metadatacenter.search.PossibleValues;
import org.metadatacenter.server.search.elasticsearch.worker.ElasticsearchIndexingWorker;
import org.metadatacenter.server.search.elasticsearch.worker.ElasticsearchPermissionEnabledContentSearchingWorker;
import org.metadatacenter.server.search.elasticsearch.worker.SearchFilters;
import org.metadatacenter.server.search.elasticsearch.worker.SearchQueryField;
import org.metadatacenter.server.search.elasticsearch.worker.SearchResponseResult;
import org.metadatacenter.server.search.elasticsearch.worker.VersionRangeFilter;
import org.metadatacenter.server.search.util.IndexUtils;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedCategories;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedPermissions;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;
import org.metadatacenter.util.json.JsonMapper;
import org.opensearch.action.admin.indices.alias.IndicesAliasesRequest;
import org.opensearch.action.admin.indices.delete.DeleteIndexRequest;
import org.opensearch.action.admin.indices.refresh.RefreshRequest;
import org.opensearch.client.RequestOptions;
import org.opensearch.client.RestClient;
import org.opensearch.client.RestHighLevelClient;
import org.opensearch.client.indices.CreateIndexRequest;
import org.opensearch.client.indices.GetMappingsRequest;
import org.opensearch.common.xcontent.XContentType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies zero-downtime migration safety when upgraded V1 binaries start against a real OpenSearch
 * index that was created with the pre-V1 {@code cedar-search.json} mapping (before any forced rebuild
 * or alias promotion runs).
 *
 * <p>Covers both:
 * <ol>
 *   <li>Startup additive {@code PUT /{index}/_mapping} installing all compatible V1 fields even when
 *       a pre-V1 document already caused {@code info.schema:identifier} to be dynamically mapped as
 *       {@code text}, followed by live V1 writes, permission patches, and V1 queries ({@code [pv]},
 *       {@code term_source}, {@code source_system}, {@code rule_kind}, {@code sort=version},
 *       {@code min_version}/{@code max_version}, {@code folder_id}, {@code is_open},
 *       {@code q_fields=description}, plain search).</li>
 *   <li>An un-upgraded pre-V1 index where a V1 document was dynamically mapped with
 *       {@code possibleValues.termSources} as {@code text} ({@code fielddata=false}), proving
 *       selective {@code _source} projection still avoids fetching large answer arrays and never
 *       triggers a {@code fielddata} exception on plain or {@code [pv]} search.</li>
 * </ol>
 */
@Tag("integration")
class PreV1MigrationOpenSearchIT {

  private static final String OWNER = "https://metadatacenter.org/users/migration-owner";
  private static final String REPO = "https://repo.metadatacenter.orgx/";
  private static final String PARENT_FOLDER = REPO + "folders/80000000-0000-4000-8000-000000000001";
  private static final String LEGACY_TEMPLATE = REPO + "templates/80000000-0000-4000-8000-000000000002";
  private static final String V1_CONSTRAINT = REPO + "value-constraints/80000000-0000-4000-8000-000000000003";
  private static final String V1_TEMPLATE = REPO + "templates/80000000-0000-4000-8000-000000000004";
  private static final String V1_FOLDER = REPO + "folders/80000000-0000-4000-8000-000000000005";

  private static final String PRE_V1_MAPPING_JSON = """
      {
        "settings": {
          "index": {
            "analysis": {
              "char_filter": {
                "cedar_accent_marks": {
                  "type": "pattern_replace",
                  "pattern": "[\\\\u0300-\\\\u036F]",
                  "replacement": ""
                }
              },
              "analyzer": {
                "cedar_search_text": {
                  "type": "custom",
                  "char_filter": ["cedar_accent_marks"],
                  "tokenizer": "standard",
                  "filter": ["lowercase", "asciifolding"]
                }
              },
              "normalizer": {
                "cedar_search_normalizer": {
                  "type": "custom",
                  "char_filter": ["cedar_accent_marks"],
                  "filter": ["lowercase", "asciifolding"]
                }
              }
            },
            "mapping": {
              "nested_fields": { "limit": "100" },
              "total_fields": { "limit": "1000" }
            }
          }
        },
        "mappings": {
          "_doc": {
            "properties": {
              "cid": { "type": "keyword" },
              "summaryText": {
                "type": "text",
                "index": false,
                "fields": { "raw": { "type": "text", "analyzer": "cedar_search_text" } }
              },
              "users": { "type": "keyword" },
              "groups": { "type": "keyword" },
              "categories": { "type": "keyword" },
              "info": {
                "properties": {
                  "@id": { "type": "keyword" },
                  "resourceType": { "type": "keyword" },
                  "pav:createdBy": { "type": "keyword" },
                  "oslc:modifiedBy": { "type": "keyword" },
                  "schema:isBasedOn": { "type": "keyword" },
                  "pav:derivedFrom": { "type": "keyword" },
                  "bibo:status": { "type": "keyword" },
                  "pav:version": { "type": "keyword" },
                  "pav:previousVersion": { "type": "keyword" },
                  "pav:createdOn": { "type": "date" },
                  "pav:lastUpdatedOn": { "type": "date" },
                  "ownedBy": { "type": "keyword" },
                  "isLatestVersion": { "type": "boolean" },
                  "isOpen": { "type": "boolean" },
                  "schema:name": {
                    "type": "keyword",
                    "ignore_above": 8191,
                    "fields": {
                      "raw": { "type": "text", "analyzer": "cedar_search_text" },
                      "sort": { "type": "keyword", "normalizer": "cedar_search_normalizer", "ignore_above": 8191 }
                    }
                  },
                  "schema:description": { "type": "keyword", "ignore_above": 8191 },
                  "parentFolderId": { "type": "keyword" },
                  "datatype": { "type": "keyword" }
                }
              },
              "booleanTemplate": { "type": "keyword" },
              "booleanAnswers": {
                "type": "nested",
                "properties": {
                  "path": { "type": "keyword" },
                  "values": { "type": "boolean" }
                }
              },
              "infoFields": {
                "type": "nested",
                "properties": {
                  "fieldName": { "type": "text", "analyzer": "cedar_search_text" },
                  "fieldPrefLabel": { "type": "text", "analyzer": "cedar_search_text" },
                  "fieldPath": { "type": "keyword" },
                  "fieldValueUri": { "type": "keyword", "ignore_above": 8191 },
                  "fieldValue": {
                    "type": "text",
                    "analyzer": "cedar_search_text",
                    "fields": {
                      "numeric": { "type": "double", "ignore_malformed": true },
                      "date": { "type": "date", "ignore_malformed": true }
                    }
                  }
                }
              },
              "possibleValues": {
                "properties": {
                  "valueLabels": {
                    "type": "text",
                    "analyzer": "cedar_search_text",
                    "fields": {
                      "keyword": { "type": "keyword", "normalizer": "cedar_search_normalizer", "ignore_above": 8191 }
                    }
                  },
                  "valueSynonyms": {
                    "type": "text",
                    "analyzer": "cedar_search_text",
                    "fields": {
                      "keyword": { "type": "keyword", "normalizer": "cedar_search_normalizer", "ignore_above": 8191 }
                    }
                  },
                  "valueCodes": { "type": "keyword", "normalizer": "cedar_search_normalizer", "ignore_above": 8191 },
                  "valueConcepts": {
                    "type": "keyword",
                    "ignore_above": 8191,
                    "fields": {
                      "normalized": { "type": "keyword", "normalizer": "cedar_search_normalizer", "ignore_above": 8191 }
                    }
                  },
                  "valueCount": { "type": "integer" }
                }
              }
            }
          }
        }
      }
      """;

  private static final List<String> CREATED_INDICES = new ArrayList<>();
  private static String host;
  private static int port;
  private static RestHighLevelClient client;

  @BeforeAll
  static void setUpCluster() {
    host = System.getenv().getOrDefault("CEDAR_OPENSEARCH_HOST", "127.0.0.1");
    port = Integer.parseInt(System.getenv().getOrDefault("CEDAR_OPENSEARCH_REST_PORT", "9200"));
    client = new RestHighLevelClient(RestClient.builder(new HttpHost(host, port, "http")));
  }

  @AfterAll
  static void tearDownCluster() throws Exception {
    if (client == null) {
      return;
    }
    try {
      for (String index : CREATED_INDICES) {
        try {
          client.indices().delete(new DeleteIndexRequest(index), RequestOptions.DEFAULT);
        } catch (Exception ignored) {
        }
      }
    } finally {
      client.close();
    }
  }

  @Test
  void startupAdditiveMappingAllowsLiveV1WritesAndQueriesOnPreV1IndexBeforeRebuild() throws Exception {
    String alias = "cedar-search-mig-" + UUID.randomUUID().toString().substring(0, 8);
    String concrete = alias + "-2025-01-01t000000";
    createPreV1Index(concrete, alias);

    // 1. Pre-V1 live document carrying schema:identifier causes OpenSearch to dynamically map
    //    info.schema:identifier as text (matching production pre-V1 clusters).
    ObjectNode preV1Doc = JsonMapper.STRICT_MAPPER.createObjectNode();
    preV1Doc.put("cid", LEGACY_TEMPLATE);
    preV1Doc.put("summaryText", "Legacy oncology protocol");
    preV1Doc.putArray("users").add(OWNER + "|manager");
    ObjectNode legacyInfo = preV1Doc.putObject("info");
    legacyInfo.put("@id", LEGACY_TEMPLATE);
    legacyInfo.put("resourceType", "template");
    legacyInfo.put("schema:name", "Legacy Oncology Protocol");
    legacyInfo.put("schema:description", "Pre-V1 description without raw subfield");
    legacyInfo.put("schema:identifier", "LEGACY-001");
    legacyInfo.put("ownedBy", OWNER);
    legacyInfo.put("pav:version", "0.5.0");
    legacyInfo.put("bibo:status", "bibo:published");
    legacyInfo.put("isLatestVersion", true);
    new ElasticsearchIndexingWorker(alias, client).addToIndex(preV1Doc, LEGACY_TEMPLATE);
    client.indices().refresh(new RefreshRequest(concrete), RequestOptions.DEFAULT);

    // 2. Upgraded server starts up and invokes ensureIndexAndAliasExist against the pre-V1 index.
    CedarConfig config = configForAlias(alias);
    ElasticsearchManagementService management = new ElasticsearchManagementService(
        config.getElasticsearchConfig(), config, client);
    new IndexUtils(config).ensureIndexAndAliasExist(management, alias);

    // Verify all compatible V1 fields were installed even though info.schema:identifier conflicted.
    Map<String, Object> mappingProps = client.indices()
        .getMapping(new GetMappingsRequest().indices(concrete), RequestOptions.DEFAULT)
        .mappings().get(concrete).sourceAsMap();
    var props = JsonMapper.STRICT_MAPPER.valueToTree(mappingProps).path("properties");
    assertEquals("keyword", props.at("/versionKey/type").asText(), props::toString);
    assertEquals("keyword", props.at("/ancestorFolderIds/type").asText(), props::toString);
    assertEquals("boolean", props.at("/isOpenEffective/type").asText(), props::toString);
    assertEquals("keyword", props.at("/possibleValues/properties/termSources/type").asText(), props::toString);
    assertEquals("keyword", props.at("/possibleValues/properties/sourceSystems/type").asText(), props::toString);
    assertEquals("keyword", props.at("/possibleValues/properties/ruleKinds/type").asText(), props::toString);
    assertEquals("boolean", props.at("/possibleValues/properties/answersExpanded/type").asText(), props::toString);
    assertEquals("boolean", props.at("/info/properties/isLatestPublishedVersion/type").asText(), props::toString);
    assertEquals("boolean", props.at("/info/properties/isLatestDraftVersion/type").asText(), props::toString);
    assertEquals("text", props.at("/info/properties/schema:description/fields/raw/type").asText(), props::toString);

    // 3. Perform live V1 writes and a live permission projection update BEFORE alias promotion.
    ElasticsearchIndexingWorker writer = new ElasticsearchIndexingWorker(alias, client);

    FolderServerValueConstraint vc = versioned(new FolderServerValueConstraint(), V1_CONSTRAINT,
        "Smoking Status Constraint", "1.2.0", BiboStatus.PUBLISHED, true);
    vc.setDescription("Captures longitudinal smoking status from NCIT");
    IndexingDocumentDocument vcDoc = v1Doc(vc, List.of(PARENT_FOLDER), true,
        new PossibleValues(
            Set.of("Former Smoker", "Never Smoker"),
            Set.of("http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#C67147"),
            Set.of("NCIT:C67147", "C67147"),
            Set.of("Ex-Smoker"),
            2,
            Set.of("NCIT", "HP"),
            Set.of("bioportal"),
            Set.of("ontology", "branch"),
            Boolean.FALSE));

    FolderServerTemplate t = versioned(new FolderServerTemplate(), V1_TEMPLATE,
        "Thoracic Study Template", "2.1.0", BiboStatus.DRAFT, true);
    t.setDescription("Thoracic oncology study template");
    IndexingDocumentDocument tDoc = v1Doc(t, List.of(PARENT_FOLDER), false, null);

    FolderServerFolder folder = new FolderServerFolder();
    folder.setId(V1_FOLDER);
    folder.setName("Study Folder");
    folder.setDescription("Container without semantic version");
    folder.setOwnedBy(OWNER);
    IndexingDocumentDocument fDoc = v1Doc(folder, List.of(PARENT_FOLDER), false, null);

    writer.addBatch(List.of(vcDoc, tDoc, fDoc));
    client.indices().refresh(new RefreshRequest(concrete), RequestOptions.DEFAULT);

    // Live permission projection patch on the pre-V1 serving index.
    assertTrue(writer.updatePermissionProjection(new ElasticsearchIndexingWorker.PermissionPatch(
        NodeIndexingService.permissionProjectionFields(vcDoc), writer.versionOf(V1_CONSTRAINT)), V1_CONSTRAINT));
    client.indices().refresh(new RefreshRequest(concrete), RequestOptions.DEFAULT);

    // 4. Exercise V1 queries on the live pre-V1 index before any rebuild/promotion.
    NodeSearchingService searchingService = new NodeSearchingService(config, client);
    CedarRequestContext owner = ownerContext();
    String baseUrl = "https://resource.metadatacenter.orgx/search";

    // [pv] + term_source + source_system + rule_kind + lightweight _source projection (no answer arrays!)
    SearchFilters pvFilters = SearchFilters.builder()
        .termSources(List.of("NCIT"))
        .sourceSystems(List.of("bioportal"))
        .ruleKinds(List.of("ontology"))
        .folderId(PARENT_FOLDER)
        .isOpen(true)
        .build();
    FolderServerNodeListResponse pvResp = searchingService.search(owner, "[pv]=\"Former Smoker\"", null, List.of(),
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, List.of(), 10, 0, baseUrl, pvFilters, false);
    assertEquals(1, pvResp.getTotalCount());
    FolderServerValueConstraintExtract vcExtract = assertInstanceOf(
        FolderServerValueConstraintExtract.class, pvResp.getResources().get(0));
    assertEquals(V1_CONSTRAINT, vcExtract.getId());
    assertEquals(2, vcExtract.getValueCount());
    assertEquals(List.of("HP", "NCIT"), vcExtract.getTermSources());
    assertEquals(List.of("branch", "ontology"), vcExtract.getRuleKinds());
    assertEquals(Boolean.FALSE, vcExtract.getAnswersExpanded());

    // Confirm raw search hit _source omits large answer arrays even when rule metadata is projected.
    ElasticsearchPermissionEnabledContentSearchingWorker worker =
        new ElasticsearchPermissionEnabledContentSearchingWorker(config.getElasticsearchConfig(), client);
    SearchResponseResult rawPv = worker.search(owner, "[pv]=\"Former Smoker\"", List.of(),
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, List.of(), 10, 0, pvFilters, false);
    Object pvObj = rawPv.getHits().get(0).getSourceAsMap().get("possibleValues");
    assertInstanceOf(Map.class, pvObj);
    assertEquals(Set.of("termSources", "ruleKinds", "answersExpanded"), ((Map<?, ?>) pvObj).keySet());

    // sort=version & sort=-version with mixed versioned + unversioned (legacy + folder) docs.
    FolderServerNodeListResponse ascVersion = searchingService.search(owner, null, null, List.of(),
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, List.of("version"), 10, 0, baseUrl,
        SearchFilters.NONE, false);
    assertEquals(List.of(V1_CONSTRAINT, V1_TEMPLATE, V1_FOLDER, LEGACY_TEMPLATE),
        ascVersion.getResources().stream().map(FolderServerResourceExtract::getId).toList(),
        "versioned V1 docs sort by versionKey ascending; unversioned/pre-V1 docs sort last by cid");

    FolderServerNodeListResponse descVersion = searchingService.search(owner, null, null, List.of(),
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, List.of("-version"), 10, 0, baseUrl,
        SearchFilters.NONE, false);
    assertEquals(List.of(V1_TEMPLATE, V1_CONSTRAINT, V1_FOLDER, LEGACY_TEMPLATE),
        descVersion.getResources().stream().map(FolderServerResourceExtract::getId).toList());

    // Version range filter (min_version / max_version).
    SearchFilters rangeFilters = SearchFilters.builder()
        .versionRange(VersionRangeFilter.parse("1.0.0", "2.0.0"))
        .build();
    FolderServerNodeListResponse rangeResp = searchingService.search(owner, null, null, List.of(),
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, List.of(), 10, 0, baseUrl, rangeFilters, false);
    assertEquals(List.of(V1_CONSTRAINT),
        rangeResp.getResources().stream().map(FolderServerResourceExtract::getId).toList());

    // q_fields=description works via additively installed info.schema:description.raw.
    SearchFilters descFilters = SearchFilters.builder()
        .qFields(Set.of(SearchQueryField.DESCRIPTION))
        .build();
    FolderServerNodeListResponse descResp = searchingService.search(owner, "longitudinal", null, List.of(),
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, List.of(), 10, 0, baseUrl, descFilters, false);
    assertEquals(List.of(V1_CONSTRAINT),
        descResp.getResources().stream().map(FolderServerResourceExtract::getId).toList());

    // Plain search returns both pre-V1 and V1 documents cleanly.
    FolderServerNodeListResponse plainResp = searchingService.search(owner, "oncology", null, List.of(),
        ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, List.of("name"), 10, 0, baseUrl,
        SearchFilters.NONE, false);
    assertEquals(List.of(LEGACY_TEMPLATE, V1_TEMPLATE),
        plainResp.getResources().stream().map(FolderServerResourceExtract::getId).toList());
  }

  @Test
  void unupgradedPreV1IndexWithDynamicTextTermSourcesNeverThrowsFielddataError() throws Exception {
    String alias = "cedar-search-unup-" + UUID.randomUUID().toString().substring(0, 8);
    String concrete = alias + "-2025-01-01t000000";
    createPreV1Index(concrete, alias);

    // Intentionally skip ensureIndexAndAliasExist so OpenSearch dynamically maps possibleValues.termSources
    // as `text` (with fielddata=false) when a live V1 write lands on an un-upgraded pre-V1 index.
    FolderServerValueConstraint vc = versioned(new FolderServerValueConstraint(), V1_CONSTRAINT,
        "Unupgraded Smoking Constraint", "1.0.0", BiboStatus.PUBLISHED, true);
    IndexingDocumentDocument vcDoc = v1Doc(vc, List.of(PARENT_FOLDER), false,
        new PossibleValues(
            Set.of("Former Smoker"),
            Set.of("http://example.org/smoke#1"),
            Set.of("C1"),
            Set.of(),
            1,
            Set.of("NCIT"),
            Set.of("bioportal"),
            Set.of("enumerated"),
            Boolean.TRUE));
    new ElasticsearchIndexingWorker(alias, client).addBatch(List.of(vcDoc));
    client.indices().refresh(new RefreshRequest(concrete), RequestOptions.DEFAULT);

    // Confirm OpenSearch dynamically mapped termSources as text (the exact condition that broke docvalue_fields).
    Map<String, Object> mappingProps = client.indices()
        .getMapping(new GetMappingsRequest().indices(concrete), RequestOptions.DEFAULT)
        .mappings().get(concrete).sourceAsMap();
    var props = JsonMapper.STRICT_MAPPER.valueToTree(mappingProps).path("properties");
    assertEquals("text", props.at("/possibleValues/properties/termSources/type").asText(), props::toString);

    CedarConfig config = configForAlias(alias);
    NodeSearchingService searchingService = new NodeSearchingService(config, client);
    CedarRequestContext owner = ownerContext();
    String baseUrl = "https://resource.metadatacenter.orgx/search";

    // Both plain search and [pv] search succeed with zero fielddata errors and still project metadata.
    for (String q : List.of("Unupgraded", "[pv]=\"Former Smoker\"")) {
      FolderServerNodeListResponse resp = searchingService.search(owner, q, null, List.of(),
          ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, List.of(), 10, 0, baseUrl,
          SearchFilters.NONE, false);
      assertEquals(1, resp.getTotalCount(), q);
      FolderServerSchemaArtifactExtract extract = assertInstanceOf(
          FolderServerSchemaArtifactExtract.class, resp.getResources().get(0));
      assertEquals(List.of("NCIT"), extract.getTermSources(), q);
      assertEquals(Boolean.TRUE, extract.getAnswersExpanded(), q);
      assertEquals(1, extract.getValueCount(), q);
    }
  }

  private static void createPreV1Index(String concrete, String alias) throws Exception {
    ObjectMapper mapper = new ObjectMapper();
    var definition = mapper.readTree(PRE_V1_MAPPING_JSON);
    client.indices().create(new CreateIndexRequest(concrete)
        .settings(definition.get("settings").toString(), XContentType.JSON)
        .mapping(definition.at("/mappings/_doc").toString(), XContentType.JSON), RequestOptions.DEFAULT);
    CREATED_INDICES.add(concrete);
    IndicesAliasesRequest aliasReq = new IndicesAliasesRequest().addAliasAction(
        IndicesAliasesRequest.AliasActions.add().index(concrete).alias(alias));
    assertTrue(client.indices().updateAliases(aliasReq, RequestOptions.DEFAULT).isAcknowledged());
  }

  private static CedarConfig configForAlias(String alias) {
    Map<String, String> env = new HashMap<>(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE));
    env.put("CEDAR_OPENSEARCH_HOST", host);
    env.put("CEDAR_OPENSEARCH_REST_PORT", String.valueOf(port));
    CedarConfig config = CedarConfig.buildForEnvironment(env);
    OpensearchConfig os = config.getElasticsearchConfig();
    os.getIndexes().getSearchIndex().setName(alias);
    return config;
  }

  private static CedarRequestContext ownerContext() {
    CedarUser user = new CedarUser();
    user.setId(OWNER);
    CedarRequestContext ctx = mock(CedarRequestContext.class);
    when(ctx.getCedarUser()).thenReturn(user);
    return ctx;
  }

  private static <T extends FolderServerSchemaArtifact> T versioned(T artifact, String id, String name,
                                                                    String version, BiboStatus status, boolean latest) {
    artifact.setId(id);
    artifact.setName(name);
    artifact.setOwnedBy(OWNER);
    artifact.setVersion(version);
    artifact.setPublicationStatus(status.getValue());
    artifact.setLatestVersion(latest);
    artifact.setLatestPublishedVersion(status == BiboStatus.PUBLISHED);
    artifact.setLatestDraftVersion(status == BiboStatus.DRAFT);
    return artifact;
  }

  private static IndexingDocumentDocument v1Doc(org.metadatacenter.model.folderserver.basic.FileSystemResource node,
                                                List<String> ancestors, boolean openEffective,
                                                PossibleValues possibleValues) {
    IndexingDocumentDocument doc = new IndexingDocumentDocument(node.getId());
    doc.setInfo(FolderServerNodeInfo.fromNode(node));
    doc.setSummaryText(node.getName() + " " + (node.getDescription() == null ? "" : node.getDescription()));
    CedarNodeMaterializedPermissions perms = new CedarNodeMaterializedPermissions(node.getResourceId(), null);
    perms.setUserRole(OWNER, ResourceRole.MANAGER);
    doc.setMaterializedPermissions(perms);
    doc.setMaterializedCategories(new CedarNodeMaterializedCategories(node.getId()));
    doc.setAncestorFolderIds(ancestors);
    doc.setIsOpenEffective(openEffective);
    if (node instanceof FolderServerSchemaArtifact schema && schema.getVersion() != null) {
      doc.setVersionKey(schema.getVersion().sortableKey());
    }
    if (possibleValues != null) {
      doc.setPossibleValues(possibleValues);
    }
    return doc;
  }
}
