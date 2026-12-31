package org.metadatacenter.server.search.extraction;

import org.jspecify.annotations.Nullable;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.ModelNodeNames;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.search.InfoField;
import org.metadatacenter.search.PossibleValues;
import org.metadatacenter.search.IndexedDocumentDocument.BooleanAnswer;
import org.metadatacenter.server.search.extraction.model.FieldValue;
import org.metadatacenter.server.search.extraction.model.TemplateNode;
import org.metadatacenter.util.json.JsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.metadatacenter.model.ModelNodeNames.JSON_LD_ID;
import static org.metadatacenter.model.ModelNodeNames.JSON_LD_VALUE;
import static org.metadatacenter.model.ModelNodeNames.RDFS_LABEL;
import static org.metadatacenter.model.ModelNodeNames.SCHEMA_IS_BASED_ON;

/**
 * Utilities to extract information from CEDAR Template Instances
 */
public class TemplateInstanceContentExtractor {

  private static final Logger log = LoggerFactory.getLogger(TemplateInstanceContentExtractor.class);

  private static final int MAX_REF_DEPTH = 32;
  private static final int MAX_REF_COUNT = 256;
  private static final int MAX_REBUILD_CACHE_ENTRIES = 10_000;

  private ExtractionUtils extractionUtils;
  private TemplateContentExtractor templateContentExtractor;
  private final TerminologyExpansionClient expansionClient;
  /**
   * Cache of template nodes, which is used to avoid retrieving and parsing the same template multiple times.
   * A rebuild reads it from several workers at once. Two workers that miss the same template both fetch
   * it, and the second write replaces an equal value, so a plain concurrent map is enough.
   */
  private record Projection(Map<List<String>, TemplateNode> nodes, @Nullable String template, List<List<String>> paths) {}

  private final Map<String, Projection> templateNodesCache;
  private final Map<String, Optional<JsonNode>> valueConstraintRefCache;
  private final Map<String, TerminologyExpansionClient.ExpansionResult> expansionCache;

  public TemplateInstanceContentExtractor(CedarConfig cedarConfig) {
    this(new ExtractionUtils(cedarConfig), TerminologyExpansionClient.forConfig(cedarConfig));
  }

  /**
   * The artifact server does not hold this artifact, so there is no content to index for it.
   * <p>
   * The rest of the document — name, path, permissions, categories — comes from the graph and is
   * still worth indexing, so the artifact is indexed without its content rather than left out of
   * the index altogether. That matters most while a deletion is in flight, where failing instead
   * would abandon a permission update for every artifact behind this one.
   * <p>
   * A rebuild of the index is the exception. It throws {@link ArtifactContentMissingException}, so the
   * rebuild leaves the artifact out rather than recreating an entry for an artifact nothing can read.
   */
  private List<InfoField> noContentFor(String artifactId, boolean isIndexRegenerationTask)
      throws ArtifactContentMissingException {
    if (isIndexRegenerationTask) {
      throw new ArtifactContentMissingException(artifactId);
    }
    log.warn("The artifact is not in the artifact server, so it is indexed without its content:" + artifactId);
    return List.of();
  }

  TemplateInstanceContentExtractor(ExtractionUtils extractionUtils) {
    this(extractionUtils, TerminologyExpansionClient.disabled());
  }

  TemplateInstanceContentExtractor(ExtractionUtils extractionUtils, TerminologyExpansionClient expansionClient) {
    this.extractionUtils = extractionUtils;
    this.expansionClient = expansionClient;
    this.templateContentExtractor = new TemplateContentExtractor();
    this.templateNodesCache = new ConcurrentHashMap<>();
    this.valueConstraintRefCache = new ConcurrentHashMap<>();
    this.expansionCache = new ConcurrentHashMap<>();
  }

  /**
   * What search records of a stored value constraint. Nothing else of the definition enters the search document.
   *
   * @param datatype what {@code _valueConstraints.datatype} states, for search to return and filter on
   * @param answers  the answers the definition lists one by one, for search to match
   */
  public record StoredConstraint(@Nullable String datatype, @Nullable PossibleValues answers) {
    private static final StoredConstraint UNREAD = new StoredConstraint(null, null);
  }

  /**
   * Reads what the search document of a value constraint records from its stored definition.
   *
   * <p>A rebuild needs a matching stored definition before it can recreate a search hit: a definition the artifact
   * server does not hold throws {@link ArtifactContentMissingException}, and one with another identity or type is
   * refused. A live write indexes the graph's facts whatever the read answers, so there a definition that can not
   * be read, or that does not match, is indexed without its datatype and answers and the failure is logged.
   */
  public StoredConstraint storedConstraint(String id, CedarRequestContext requestContext,
                                           boolean isIndexRegenerationTask) throws CedarProcessingException {
    Optional<JsonNode> body;
    try {
      body = extractionUtils.getArtifactById(id, CedarResourceType.VALUE_CONSTRAINT, requestContext);
    } catch (CedarProcessingException | RuntimeException unreadable) {
      if (isIndexRegenerationTask) {
        throw unreadable;
      }
      log.warn("The value constraint could not be read, so it is indexed without its datatype and answers:" + id,
          unreadable);
      return StoredConstraint.UNREAD;
    }
    if (body.isEmpty()) {
      if (isIndexRegenerationTask) {
        throw new ArtifactContentMissingException(id);
      }
      log.warn("The value constraint is not in the artifact server, so it is indexed without its datatype and"
          + " answers:" + id);
      return StoredConstraint.UNREAD;
    }
    JsonNode definition = body.get();
    if (!id.equals(definition.path("@id").textValue())
        || !ModelNodeNames.VALUE_CONSTRAINT_SCHEMA_ARTIFACT_TYPE_IRI.equals(definition.path("@type").textValue())) {
      if (isIndexRegenerationTask) {
        throw new CedarProcessingException("Expected a value constraint with identifier " + id);
      }
      log.warn("The artifact server answered another artifact for the value constraint, so it is indexed without its "
          + "datatype and answers:" + id);
      return StoredConstraint.UNREAD;
    }
    JsonNode rules = definition.path(ModelNodeNames.VALUE_CONSTRAINTS);
    JsonNode datatype = rules.path("datatype");
    return new StoredConstraint(datatype.isTextual() && !datatype.textValue().isBlank() ? datatype.textValue() : null,
        extractPossibleValues(rules, requestContext, isIndexRegenerationTask));
  }

  /** Both views come from the same reads. A null template means typed coverage is unknown. */
  public record InstanceContent(List<InfoField> infoFields, @Nullable String template, List<BooleanAnswer> answers) {}

  public InstanceContent generateInstanceContent(FileSystemResource folderServerNode,
                                            CedarRequestContext requestContext, boolean isIndexRegenerationTask)
      throws CedarProcessingException {

    if (folderServerNode.getType().equals(CedarResourceType.INSTANCE)) {

      List<InfoField> infoFields = new ArrayList<>();
      Optional<JsonNode> instance = extractionUtils.getArtifactById(folderServerNode.getId(),
          folderServerNode.getType(), requestContext);
      if (instance.isEmpty()) {
        return new InstanceContent(noContentFor(folderServerNode.getId(), isIndexRegenerationTask), null, List.of());
      }
      JsonNode templateInstance = instance.get();
      JsonNode templateIdNode = templateInstance.get(SCHEMA_IS_BASED_ON);
      if (templateIdNode == null || templateIdNode.isNull() || templateIdNode.asText().isBlank()) {
        throw new CedarProcessingException(SCHEMA_IS_BASED_ON + " not found for template instance: "
            + folderServerNode.getId());
      }
      String templateId = templateIdNode.asText();

      // If it's an index regeneration task the cache will be needed to avoid retrieving and parsing the same
      // template multiple times (once per template instance). If the cache contains the template nodes, return them
      Projection projection = isIndexRegenerationTask ? templateNodesCache.get(templateId) : null;
      // Otherwise, retrieve the template and parse it
      if (projection == null) {
        Optional<JsonNode> template =
            extractionUtils.getArtifactById(templateId, CedarResourceType.TEMPLATE, requestContext);
        if (template.isEmpty()) {
          // Without the template there is nothing to name the instance's values by, so the instance
          // is indexed without its content rather than not at all
          log.warn("The template an instance is based on is not in the artifact server, so the instance is"
              + " indexed without its content. Instance:" + folderServerNode.getId() + " template:" + templateId);
          return new InstanceContent(List.of(), null, List.of());
        }
        List<TemplateNode> templateNodes =
            templateContentExtractor.getTemplateNodes(template.get(), CedarResourceType.TEMPLATE);
        Map<List<String>, TemplateNode> nodesMap = new HashMap<>();
        for (TemplateNode node : templateNodes) {
          nodesMap.put(List.copyOf(node.getPath()), node);
        }
        JsonNode schema = template.get();
        if (templateId.equals(schema.path("@id").textValue())) {
          var paths = nodesMap.keySet().stream().filter(path -> BooleanAnswers.supports(schema, path)).toList();
          projection = new Projection(nodesMap, templateId, paths);
        } else {
          projection = new Projection(nodesMap, null, List.of());
        }
        if (isIndexRegenerationTask) {
          templateNodesCache.put(templateId, projection);
        }
      }

      var nodesMap = projection.nodes();
      List<FieldValue> fieldValues = getFieldValues(templateInstance, nodesMap, null, null);

      for (FieldValue fieldValue : fieldValues) {
        String fieldName = null;
        String fieldPrefLabel = null;
        if (nodesMap.containsKey(fieldValue.getFieldPath())) {
          TemplateNode templateNode = nodesMap.get(fieldValue.getFieldPath());
          fieldName = templateNode.getName();
          fieldPrefLabel = templateNode.getPrefLabel();
        } else {
          throw new CedarProcessingException("Field path not found in nodesMap: " +
              fieldValue.generatePathDotNotation());
        }
        // Add to the list if it's not already there
        InfoField infoField = null;
        try {
          String fieldValueUri = fieldValue.getFieldValueUri();
          if (fieldValueUri != null) {
            fieldValueUri = URLEncoder.encode(fieldValueUri, StandardCharsets.UTF_8.toString());
          }
          infoField = new InfoField(fieldName, fieldPrefLabel, fieldValue.generatePathBracketNotation(),
              fieldValue.getFieldValue(), fieldValueUri);
        } catch (UnsupportedEncodingException e) {
          throw new CedarProcessingException("Encoding error", e);
        }
        if (!infoFields.contains(infoField)) {
          infoFields.add(infoField);
        }
      }
      return new InstanceContent(infoFields, projection.template(), BooleanAnswers.extract(templateInstance, projection.paths()));
    } else {
      throw new CedarProcessingException("The artifact must be an Instance but it is a "
          + folderServerNode.getType().name());
    }
  }

  /**
   * What search records of a template, an element or a field.
   *
   * @param infoFields the names of its fields
   * @param answers    the answers a field lists one by one, or null for a field that lists none. A template or an
   *                   element records none, since its answers belong to the fields inside it
   */
  public record SchemaContent(List<InfoField> infoFields, @Nullable PossibleValues answers,
                              @Nullable String datatype) {
    public SchemaContent(List<InfoField> infoFields, @Nullable PossibleValues answers) {
      this(infoFields, answers, null);
    }
  }

  /**
   * Reads the searchable content of a template, an element or a field. A rebuild of the index throws
   * {@link ArtifactContentMissingException} for a schema the artifact server does not hold.
   */
  public SchemaContent generateSchemaContent(FileSystemResource resource, CedarRequestContext requestContext,
                                             boolean isIndexRegenerationTask) throws CedarProcessingException {
    CedarResourceType type = resource.getType();
    if (type != CedarResourceType.TEMPLATE && type != CedarResourceType.ELEMENT && type != CedarResourceType.FIELD) {
      throw new CedarProcessingException("The artifact must be a Template, an Element, or a Field, but it is a "
          + type.name());
    }
    Optional<JsonNode> stored = extractionUtils.getArtifactById(resource.getId(), type, requestContext);
    if (stored.isEmpty()) {
      return new SchemaContent(noContentFor(resource.getId(), isIndexRegenerationTask), null);
    }
    JsonNode schema = stored.get();
    List<InfoField> fields = new ArrayList<>();
    for (TemplateNode node : templateContentExtractor.getTemplateNodes(schema, type)) {
      if (node.getType() == CedarResourceType.FIELD) {
        fields.add(new InfoField(node.getName(), node.getPrefLabel(), node.generatePathBracketNotation(), null, null));
      }
    }
    // Some stored templates and elements carry value constraints of their own, which nothing applies.
    if (type == CedarResourceType.FIELD) {
      return new SchemaContent(fields,
          extractPossibleValues(schema.path(ModelNodeNames.VALUE_CONSTRAINTS), requestContext, isIndexRegenerationTask),
          extractFieldDatatype(schema));
    }
    return new SchemaContent(fields, null, null);
  }

  private static final Set<String> IRI_FIELD_INPUT_TYPES = Set.of(
      ModelNodeNames.FIELD_INPUT_TYPE_LINK,
      ModelNodeNames.FIELD_INPUT_TYPE_EXT_ROR,
      ModelNodeNames.FIELD_INPUT_TYPE_EXT_ORCID,
      ModelNodeNames.FIELD_INPUT_TYPE_EXT_PFAS,
      ModelNodeNames.FIELD_INPUT_TYPE_EXT_RRID,
      ModelNodeNames.FIELD_INPUT_TYPE_EXT_PUBMED,
      ModelNodeNames.FIELD_INPUT_TYPE_EXT_DOI,
      ModelNodeNames.FIELD_INPUT_TYPE_EXT_NIH_GRANT_ID);

  private static final Set<String> STRING_FIELD_INPUT_TYPES = Set.of(
      ModelNodeNames.FIELD_INPUT_TYPE_TEXTAREA,
      ModelNodeNames.FIELD_INPUT_TYPE_EMAIL,
      ModelNodeNames.FIELD_INPUT_TYPE_PHONE_NUMBER,
      ModelNodeNames.FIELD_INPUT_TYPE_RADIO,
      ModelNodeNames.FIELD_INPUT_TYPE_CHECKBOX,
      ModelNodeNames.FIELD_INPUT_TYPE_LIST);

  /**
   * Derives the indexed datatype of a standalone template field from its {@code _ui.inputType},
   * {@code _valueConstraints}, and answer shape. Static and attribute-value fields carry no datatype.
   */
  static @Nullable String extractFieldDatatype(JsonNode schema) {
    if (schema == null || !schema.isObject()) {
      return null;
    }
    JsonNode vc = schema.path(ModelNodeNames.VALUE_CONSTRAINTS);
    String explicit = nonBlankText(vc.path("datatype"));
    if (explicit != null) {
      return explicit;
    }
    String rawInputType = nonBlankText(schema.at("/_ui/inputType"));
    if (rawInputType == null) {
      return null;
    }
    String inputType = rawInputType.toLowerCase(java.util.Locale.ROOT);
    if (ModelNodeNames.FIELD_INPUT_TYPE_NUMERIC.equals(inputType)) {
      return nonBlankText(vc.path("numberType"));
    }
    if (ModelNodeNames.FIELD_INPUT_TYPE_TEMPORAL.equals(inputType)) {
      return nonBlankText(vc.path("temporalType"));
    }
    if (ModelNodeNames.FIELD_INPUT_TYPE_DURATION.equals(inputType)) {
      String durationType = nonBlankText(vc.path("durationType"));
      return durationType != null ? durationType : "xsd:duration";
    }
    if (ModelNodeNames.FIELD_INPUT_TYPE_BOOLEAN.equals(inputType)) {
      String booleanType = nonBlankText(vc.path("booleanType"));
      return booleanType != null ? booleanType : "xsd:boolean";
    }
    if (IRI_FIELD_INPUT_TYPES.contains(inputType)) {
      return "iri";
    }
    if (ModelNodeNames.FIELD_INPUT_TYPE_TEXTFIELD.equals(inputType)) {
      if (hasControlledTermOperands(vc) || isIriOnlyPropertyShape(schema)) {
        return "iri";
      }
      return "xsd:string";
    }
    if (STRING_FIELD_INPUT_TYPES.contains(inputType)) {
      return "xsd:string";
    }
    return null;
  }

  private static boolean hasControlledTermOperands(JsonNode vc) {
    if (vc == null || !vc.isObject()) {
      return false;
    }
    for (String key : new String[]{"values", "classes", "branches", "ontologies"}) {
      JsonNode node = vc.path(key);
      if (node.isArray() && !node.isEmpty()) {
        return true;
      }
    }
    return false;
  }

  private static boolean isIriOnlyPropertyShape(JsonNode schema) {
    JsonNode props = schema.path("properties");
    return props.isObject() && props.has(JSON_LD_ID) && !props.has(JSON_LD_VALUE);
  }

  private static @Nullable String nonBlankText(JsonNode node) {
    if (node == null || !node.isTextual()) {
      return null;
    }
    String text = node.textValue().trim();
    return text.isEmpty() ? null : text;
  }

  /**
   * Extracts searchable answers from {@code _valueConstraints}. Purely local class/literal lists are read inline
   * without calling the terminology server. Intensional rules (ontologies, branches, references, intersections) and
   * non-local coded classes are expanded against the local terminology server up to
   * {@link TerminologyExpansionClient#MAX_INDEX_EXPANSION} members with synonyms; over-cap or unserved constraints
   * gracefully fall back to explicit answers plus branch roots.
   *
   * <p>Every result records the sources and rule kinds of the rules, so a constraint with rules is never left
   * without a document even when none of its answers can be listed. {@code answersExpanded} is true for a list that
   * enumerates its answers and for a complete expansion, and false for intensional rules that could not be
   * expanded. Those keep {@code valueCount} only when the terminology server reported their exact size: an
   * expansion over the indexing cap records that size plus the literals, while an unreachable server or a size the
   * server itself capped leaves it null.
   */
  @Nullable PossibleValues extractPossibleValues(JsonNode rules, CedarRequestContext requestContext,
                                                 boolean isIndexRegenerationTask) {
    if (rules == null || !rules.isObject()) {
      return null;
    }
    boolean intensional = ListedAnswers.hasIntensionalOperands(rules);
    boolean nonLocalClass = ListedAnswers.hasNonLocalClassOperand(rules);
    if (!intensional && !nonLocalClass) {
      return ListedAnswers.of(rules);
    }

    ObjectNode resolvedRules = resolveRulesForExpansion(rules, requestContext, isIndexRegenerationTask);
    if (resolvedRules == null) {
      return intensional ? ListedAnswers.unexpanded(rules, null, -1) : ListedAnswers.of(rules);
    }

    // Cache only the raw terminology expansion keyed by the resolved terminology operands.
    // Artifact-specific literals, value counts, and rule kinds are always merged from this artifact's
    // own rules outside the cache so constraints sharing terminology operands never contaminate one another.
    TerminologyExpansionClient.ExpansionResult expanded;
    String cacheKey = isIndexRegenerationTask ? resolvedRules.toString() : null;
    if (cacheKey != null) {
      expanded = expansionCache.get(cacheKey);
      if (expanded == null) {
        expanded = expansionClient.expand(resolvedRules);
        if (expansionCache.size() < MAX_REBUILD_CACHE_ENTRIES) {
          expansionCache.put(cacheKey, expanded);
        }
      }
    } else {
      expanded = expansionClient.expand(resolvedRules);
    }

    if (expanded.status() == TerminologyExpansionClient.Status.COMPLETE) {
      return ListedAnswers.mergeExpanded(rules, resolvedRules, expanded.terms(), expanded.total());
    } else if (intensional) {
      // An over-cap expansion may still report its exact size; an unavailable one reports nothing.
      int knownTotal = expanded.status() == TerminologyExpansionClient.Status.OVER_CAP ? expanded.total() : -1;
      return ListedAnswers.unexpanded(rules, resolvedRules, knownTotal);
    } else {
      return ListedAnswers.of(rules);
    }
  }

  private static final List<String> TERMINOLOGY_RULE_KEYS = List.of(
      "values", "exclude", "includeInactive", "ontologies", "branches", "classes", "actions");

  private @Nullable ObjectNode resolveRulesForExpansion(JsonNode rules, CedarRequestContext requestContext,
                                                        boolean isIndexRegenerationTask) {
    if (!(rules instanceof ObjectNode object)) {
      return null;
    }
    ObjectNode copy = JsonMapper.STRICT_MAPPER.createObjectNode();
    for (String key : TERMINOLOGY_RULE_KEYS) {
      JsonNode value = object.get(key);
      if (value != null && !value.isNull()) {
        copy.set(key, value.deepCopy());
      }
    }
    int[] refCount = {0};
    Set<String> activePath = new HashSet<>();
    if (!resolveOperands(copy.path("values"), requestContext, isIndexRegenerationTask, activePath, 0, refCount)
        || !resolveOperands(copy.path("exclude"), requestContext, isIndexRegenerationTask, activePath, 0, refCount)) {
      return null;
    }
    return copy;
  }

  private boolean resolveOperands(JsonNode operands, CedarRequestContext requestContext,
                                  boolean isIndexRegenerationTask, Set<String> activePath, int depth, int[] refCount) {
    if (!operands.isArray()) {
      return true;
    }
    if (depth > MAX_REF_DEPTH) {
      return false;
    }
    for (JsonNode operand : operands) {
      if (!(operand instanceof ObjectNode object)) {
        continue;
      }
      String type = object.path("type").asText("");
      if (ModelNodeNames.VALUE_CONSTRAINTS_OPERAND_INTERSECTION.equals(type)) {
        if (!resolveOperands(object.path("of"), requestContext, isIndexRegenerationTask, activePath, depth + 1, refCount)) {
          return false;
        }
      } else if (ModelNodeNames.VALUE_CONSTRAINTS_OPERAND_REFERENCE.equals(type)) {
        JsonNode existing = object.path("resolved");
        if (existing.isObject()) {
          if (!resolveOperands(existing.path("values"), requestContext, isIndexRegenerationTask, activePath, depth + 1, refCount)
              || !resolveOperands(existing.path("exclude"), requestContext, isIndexRegenerationTask, activePath, depth + 1, refCount)) {
            return false;
          }
          continue;
        }
        if (++refCount[0] > MAX_REF_COUNT) {
          return false;
        }
        String refId = object.path("id").asText("");
        String expectedVersion = object.path("version").asText("");
        if (refId.isBlank() || !activePath.add(refId)) {
          return false;
        }
        try {
          Optional<JsonNode> refDoc = fetchValueConstraintRef(refId, requestContext, isIndexRegenerationTask);
          if (refDoc.isEmpty()) {
            return false;
          }
          JsonNode def = refDoc.get();
          if (!refId.equals(def.path("@id").textValue())
              || !ModelNodeNames.VALUE_CONSTRAINT_SCHEMA_ARTIFACT_TYPE_IRI.equals(def.path("@type").textValue())) {
            return false;
          }
          if (!expectedVersion.isBlank() && !expectedVersion.equals(def.path("pav:version").textValue())) {
            return false;
          }
          JsonNode refRules = def.path(ModelNodeNames.VALUE_CONSTRAINTS);
          if (!refRules.isObject() || !refRules.path("values").isArray()) {
            return false;
          }
          ObjectNode resolved = JsonMapper.STRICT_MAPPER.createObjectNode();
          resolved.put("includeInactive", refRules.path("includeInactive").asBoolean(false));
          resolved.set("values", refRules.path("values").deepCopy());
          if (refRules.path("exclude").isArray()) {
            resolved.set("exclude", refRules.path("exclude").deepCopy());
          }
          if (!resolveOperands(resolved.path("values"), requestContext, isIndexRegenerationTask, activePath, depth + 1, refCount)
              || !resolveOperands(resolved.path("exclude"), requestContext, isIndexRegenerationTask, activePath, depth + 1, refCount)) {
            return false;
          }
          object.set("resolved", resolved);
        } finally {
          activePath.remove(refId);
        }
      }
    }
    return true;
  }

  private Optional<JsonNode> fetchValueConstraintRef(String refId, CedarRequestContext requestContext,
                                                     boolean isIndexRegenerationTask) {
    if (isIndexRegenerationTask) {
      Optional<JsonNode> cached = valueConstraintRefCache.get(refId);
      if (cached != null) {
        return cached;
      }
    }
    try {
      Optional<JsonNode> loaded = extractionUtils.getArtifactById(refId, CedarResourceType.VALUE_CONSTRAINT, requestContext);
      if (isIndexRegenerationTask && valueConstraintRefCache.size() < MAX_REBUILD_CACHE_ENTRIES) {
        valueConstraintRefCache.put(refId, loaded);
      }
      return loaded;
    } catch (CedarProcessingException | RuntimeException e) {
      log.debug("Could not resolve referenced value constraint {} during indexing: {}", refId, e.getMessage());
      return Optional.empty();
    }
  }

  /**
   * Extracts field and field values from a template instance. Note that some information, such as the field name,
   * cannot be extracted from the instance because it's not available there. The field names will be extracted from
   * the template in the method 'generateInstanceContent'.
   */
  private List<FieldValue> getFieldValues(JsonNode currentNode, Map<List<String>, TemplateNode> templateNodesMap,
                                          @Nullable List<String> currentPath, @Nullable List<FieldValue> results)
      throws CedarProcessingException {

    if (currentPath == null) {
      currentPath = new ArrayList<>();
    }
    if (results == null) {
      results = new ArrayList();
    }

    Iterator<Map.Entry<String, JsonNode>> jsonNodesIterator = currentNode.fields();
    while (jsonNodesIterator.hasNext()) {
      Map.Entry<String, JsonNode> currentNodeMap = jsonNodesIterator.next();
      List<String> tmpPath = new ArrayList<>(currentPath);
      tmpPath.add(currentNodeMap.getKey());
      TemplateNode templateNode = null;
      if (templateNodesMap.containsKey(tmpPath)) {
        templateNode = templateNodesMap.get(tmpPath);
        JsonNode storedValue = currentNodeMap.getValue();
        // Stored instance shape is authoritative here. It may legitimately differ from the current template after
        // a field or element changes between single and repeated cardinality.
        if (templateNode.isTemplateElementNode()) {
          if (storedValue.isArray()) {
            for (JsonNode node : storedValue) {
              if (node.isObject()) {
                getFieldValues(node, templateNodesMap, tmpPath, results);
              }
            }
          } else if (storedValue.isObject()) {
            getFieldValues(storedValue, templateNodesMap, tmpPath, results);
          }
        } else if (templateNode.isTemplateFieldNode()) {
          if (storedValue.isArray()) {
            for (JsonNode node : storedValue) {
              addFieldValueIfPresent(node, tmpPath, results);
            }
          } else {
            addFieldValueIfPresent(storedValue, tmpPath, results);
          }
        } else {
          throw new CedarProcessingException("Unrecognized node type. The template node must be either a " +
              "Template Field or a Template Element. Node type: " + templateNode.getName());
        }
      } else {
        // Node not found in the map of template nodes. It is not a relevant node (e.g. @context) so we ignore it.
      }
    }
    return results;
  }

  private void addFieldValueIfPresent(JsonNode storedValue, List<String> fieldPath, List<FieldValue> results) {
    if (!storedValue.isObject()) {
      return;
    }
    FieldValue fieldValue = generateFieldValue(storedValue, fieldPath);
    if (fieldValue.getFieldValue() != null || fieldValue.getFieldValueUri() != null) {
      results.add(fieldValue);
    }
  }

  private FieldValue generateFieldValue(JsonNode fieldNode, List<String> fieldPath) {
    FieldValue fieldValue = new FieldValue();
    fieldValue.setFieldKey(fieldPath.getLast());
    fieldValue.setFieldPath(fieldPath);

    // Regular value
    if (fieldNode.hasNonNull(JSON_LD_VALUE) && !fieldNode.get(JSON_LD_VALUE).asText().isEmpty()) {
      fieldValue.setFieldValue(fieldNode.get(JSON_LD_VALUE).asText());
    }
    // Ontology term
    else {
      if (fieldNode.hasNonNull(RDFS_LABEL) && !fieldNode.get(RDFS_LABEL).asText().isEmpty()) {
        fieldValue.setFieldValue(fieldNode.get(RDFS_LABEL).asText());
      }
      if (fieldNode.hasNonNull(JSON_LD_ID) && !fieldNode.get(JSON_LD_ID).asText().isEmpty()) {
        fieldValue.setFieldValueUri(fieldNode.get(JSON_LD_ID).asText());
      }
    }
    return fieldValue;
  }

  public void clearNodesCache() {
    this.templateNodesCache.clear();
    this.valueConstraintRefCache.clear();
    this.expansionCache.clear();
    log.info("The template nodes cache has been cleared");
  }

}
