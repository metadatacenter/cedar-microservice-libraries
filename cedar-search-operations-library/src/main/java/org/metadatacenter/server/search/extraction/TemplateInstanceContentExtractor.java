package org.metadatacenter.server.search.extraction;

import org.jspecify.annotations.Nullable;
import com.fasterxml.jackson.databind.JsonNode;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.ModelNodeNames;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.search.InfoField;
import org.metadatacenter.search.IndexedDocumentDocument.BooleanAnswer;
import org.metadatacenter.server.search.extraction.model.FieldValue;
import org.metadatacenter.server.search.extraction.model.TemplateNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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

  private ExtractionUtils extractionUtils;
  private TemplateContentExtractor templateContentExtractor;
  /**
   * Cache of template nodes, which is used to avoid retrieving and parsing the same template multiple times.
   * A rebuild reads it from several workers at once. Two workers that miss the same template both fetch
   * it, and the second write replaces an equal value, so a plain concurrent map is enough.
   */
  private record Projection(Map<List<String>, TemplateNode> nodes, @Nullable String template, List<List<String>> paths) {}

  private final Map<String, Projection> templateNodesCache;

  public TemplateInstanceContentExtractor(CedarConfig cedarConfig) {
    this(new ExtractionUtils(cedarConfig));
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
    this.extractionUtils = extractionUtils;
    this.templateContentExtractor = new TemplateContentExtractor();
    this.templateNodesCache = new ConcurrentHashMap<>();
  }

  /**
   * A rebuild needs a matching stored definition before it can recreate a search hit. The
   * definition's rules stay out of the search document. Only a confirmed absence is skippable.
   */
  public void verifyStoredConstraint(String id, CedarRequestContext requestContext) throws CedarProcessingException {
    storedConstraintDatatype(id, requestContext, true);
  }

  /**
   * The datatype a stored value constraint states under {@code _valueConstraints.datatype}, which its search
   * document records so that search can return it and filter on it. Nothing else of the definition enters the
   * search document.
   *
   * <p>A rebuild needs a matching stored definition before it can recreate a search hit: a definition the artifact
   * server does not hold throws {@link ArtifactContentMissingException}, and one with another identity or type is
   * refused. A live write indexes the graph's facts whatever the read answers, so there a definition that can not
   * be read, or that does not match, is indexed without a datatype and the failure is logged.
   *
   * @return the datatype, or null when the definition states none or a live write could not read it
   */
  public @Nullable String storedConstraintDatatype(String id, CedarRequestContext requestContext,
                                                   boolean isIndexRegenerationTask) throws CedarProcessingException {
    Optional<JsonNode> body;
    try {
      body = extractionUtils.getArtifactById(id, CedarResourceType.VALUE_CONSTRAINT, requestContext);
    } catch (CedarProcessingException | RuntimeException unreadable) {
      if (isIndexRegenerationTask) {
        throw unreadable;
      }
      log.warn("The value constraint could not be read, so it is indexed without its datatype:" + id, unreadable);
      return null;
    }
    if (body.isEmpty()) {
      if (isIndexRegenerationTask) {
        throw new ArtifactContentMissingException(id);
      }
      log.warn("The value constraint is not in the artifact server, so it is indexed without its datatype:" + id);
      return null;
    }
    JsonNode definition = body.get();
    if (!id.equals(definition.path("@id").textValue())
        || !ModelNodeNames.VALUE_CONSTRAINT_SCHEMA_ARTIFACT_TYPE_IRI.equals(definition.path("@type").textValue())) {
      if (isIndexRegenerationTask) {
        throw new CedarProcessingException("Expected a value constraint with identifier " + id);
      }
      log.warn("The artifact server answered another artifact for the value constraint, so it is indexed without its "
          + "datatype:" + id);
      return null;
    }
    JsonNode datatype = definition.path(ModelNodeNames.VALUE_CONSTRAINTS).path("datatype");
    return datatype.isTextual() && !datatype.textValue().isBlank() ? datatype.textValue() : null;
  }

  /**
   * Generates a list of InfoField objects with information for fields and (when appropriate) their values.
   */
  public List<InfoField> generateInfoFields(FileSystemResource folderServerNode,
                                            CedarRequestContext requestContext, boolean isIndexRegenerationTask)
      throws CedarProcessingException {

    if (folderServerNode.getType().equals(CedarResourceType.INSTANCE)) {
      return generateInstanceContent(folderServerNode, requestContext, isIndexRegenerationTask).infoFields();
    }
    else if (folderServerNode.getType().equals(CedarResourceType.TEMPLATE) ||
        folderServerNode.getType().equals(CedarResourceType.ELEMENT) ||
        folderServerNode.getType().equals(CedarResourceType.FIELD)) {
      return generateSchemaContent(folderServerNode, requestContext, isIndexRegenerationTask).infoFields();
    }
    else {
      throw new CedarProcessingException("The artifact must be an Instance, a Template, an Element, or a Field, but it is a "
          + folderServerNode.getType().name());
    }
  }

  /**
   * Extracts value set URIs from a template field.
   */
  public List<String> generateValueSetsURIs(FileSystemResource folderServerNode, CedarRequestContext requestContext)
    throws CedarProcessingException {

    if (!folderServerNode.getType().equals(CedarResourceType.FIELD)) {
      throw new CedarProcessingException(
          "The artifact must be a Template Field, but it is a " + folderServerNode.getType().name());
    }
    return generateSchemaContent(folderServerNode, requestContext).valueSetURIs();
  }

  public record SchemaContent(List<InfoField> infoFields, List<String> valueSetURIs) {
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

  /** Fetch and parse a schema once for both its searchable fields and its possible-value sources. */
  public SchemaContent generateSchemaContent(FileSystemResource resource, CedarRequestContext requestContext)
      throws CedarProcessingException {
    return generateSchemaContent(resource, requestContext, false);
  }

  /**
   * As {@link #generateSchemaContent(FileSystemResource, CedarRequestContext)}, except that a rebuild of
   * the index throws {@link ArtifactContentMissingException} for a schema the artifact server does not hold.
   */
  public SchemaContent generateSchemaContent(FileSystemResource resource, CedarRequestContext requestContext,
                                             boolean isIndexRegenerationTask) throws CedarProcessingException {
    if (resource.getType() != CedarResourceType.TEMPLATE && resource.getType() != CedarResourceType.ELEMENT
        && resource.getType() != CedarResourceType.FIELD) {
      throw new CedarProcessingException("The artifact must be a Template, an Element, or a Field, but it is a "
          + resource.getType().name());
    }
    Optional<JsonNode> schema = extractionUtils.getArtifactById(resource.getId(), resource.getType(), requestContext);
    if (schema.isEmpty()) {
      return new SchemaContent(noContentFor(resource.getId(), isIndexRegenerationTask), List.of());
    }
    List<InfoField> fields = new ArrayList<>();
    List<String> valueSets = new ArrayList<>();
    for (TemplateNode node : templateContentExtractor.getTemplateNodes(schema.get(), resource.getType())) {
      if (node.getType() == CedarResourceType.FIELD) {
        fields.add(new InfoField(node.getName(), node.getPrefLabel(), node.generatePathBracketNotation(), null, null));
        valueSets.addAll(node.getValueSetURIs());
      }
    }
    return new SchemaContent(fields, valueSets);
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
    fieldValue.setFieldKey(fieldPath.get(fieldPath.size() - 1));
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
    log.info("The template nodes cache has been cleared");
  }

}
