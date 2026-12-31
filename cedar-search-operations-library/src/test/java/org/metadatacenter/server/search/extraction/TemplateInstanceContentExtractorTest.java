package org.metadatacenter.server.search.extraction;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.search.InfoField;
import org.metadatacenter.search.PossibleValues;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Tag("integration")
class TemplateInstanceContentExtractorTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final String TEMPLATE_ID = "template-1";
  private static final String INSTANCE_ID = "instance-1";

  private TemplateInstanceContentExtractor extractor;
  private ExtractionUtils extractionUtils;
  private CedarRequestContext requestContext;

  @BeforeEach
  void setUp() {
    extractionUtils = mock(ExtractionUtils.class);
    extractor = new TemplateInstanceContentExtractor(extractionUtils);
    requestContext = mock(CedarRequestContext.class);
  }

  private static ObjectNode booleanField() {
    var schema = field("field-answer", "Answer", null, false);
    schema.putObject("_ui").put("inputType", "boolean");
    schema.withObject("/_valueConstraints").put("booleanType", "xsd:boolean").put("defaultValue", false);
    schema.putObject("properties").putObject("@value").putArray("type").add("boolean").add("null");
    return schema;
  }

  @Test
  void indexesOnlyDeclaredBooleanShapesUnderRealElements() {
    var template = MAPPER.createObjectNode();
    var parent = template.putObject("properties").putObject("group");
    var field = booleanField();
    parent.putObject("properties").set("answer", field);
    var path = List.of("group", "answer");
    assertFalse(BooleanAnswers.supports(template, path));
    parent.put("@type", CedarResourceType.ELEMENT.getAtType());
    var value = field.withObject("/properties/@value");
    value.put("type", "boolean");
    assertTrue(BooleanAnswers.supports(template, path));
    for (var types : List.of(List.of("null", "boolean"), List.of("boolean", "null"),
        List.of("boolean", "string"), List.of("null", "string"), List.of("string", "boolean"),
        List.of("boolean", "null", "string"), List.of("boolean"))) {
      var declared = value.putArray("type");
      types.forEach(declared::add);
      assertEquals(types.size() == 2 && types.containsAll(List.of("boolean", "null")),
          BooleanAnswers.supports(template, path), types.toString());
    }
  }

  @Test
  void oneMalformedOccurrenceCannotHideANativeNoOrCountAsAnUnansweredField() {
    var instance = MAPPER.createObjectNode();
    var values = instance.putArray("answer");
    var paths = List.of(List.of("answer"));
    values.addObject().put("@type", "xsd:boolean").put("@value", "false");
    assertEquals(List.of(), BooleanAnswers.extract(instance, paths));
    values.addObject().put("@type", "xsd:boolean").put("@value", false);
    assertEquals(List.of(false), BooleanAnswers.extract(instance, paths).get(0).values());
  }

  @Test
  void preservesNativeFalseAlongsideLegacyText() throws Exception {
    var template = MAPPER.createObjectNode().put("@id", TEMPLATE_ID);
    template.putObject("properties").set("answer", booleanField());
    var instance = basedOnInstance();
    instance.putObject("answer").put("@type", "xsd:boolean").put("@value", false);
    stubArtifacts(template, instance);
    var fields = generateInstanceFields(false);
    assertEquals("false", fields.get(0).getFieldValue());
    assertEquals(MAPPER.getNodeFactory().booleanNode(false), MAPPER.valueToTree(extractor.generateInstanceContent(
        resource(CedarResourceType.INSTANCE, INSTANCE_ID), requestContext, false).answers()).at("/0/values/0"));
  }

  @Test
  void threeSpecimensAndHistoricalMissingKeyNeverUseTheDefault() throws Exception {
    var template = MAPPER.createObjectNode().put("@id", TEMPLATE_ID);
    template.putObject("properties").set("answer", booleanField());
    var instance = basedOnInstance();
    stubArtifacts(template, instance);
    var resource = resource(CedarResourceType.INSTANCE, INSTANCE_ID);
    var missing = extractor.generateInstanceContent(resource, requestContext, true).answers();
    assertEquals(1, missing.size());
    assertEquals(List.of(), missing.get(0).values());
    var literal = instance.putObject("answer").put("@type", "xsd:boolean");
    for (var value : List.of(true, false)) {
      literal.put("@value", value);
      assertEquals(List.of(value), extractor.generateInstanceContent(resource, requestContext, true).answers().get(0).values());
    }
    literal.putNull("@value");
    assertEquals(missing, extractor.generateInstanceContent(resource, requestContext, true).answers());
    instance.remove("answer");
    assertEquals(missing, extractor.generateInstanceContent(resource, requestContext, true).answers());
  }

  @ParameterizedTest
  @ValueSource(strings = {"null", "{}", "{'@type':'xsd:boolean'}", "{'@value':false}",
      "{'@type':'xsd:boolean','@value':'false'}", "{'@type':'xsd:boolean','@value':0}",
      "{'@type':'xsd:boolean','@value':false,'@language':'en'}",
      "{'@type':'xsd:boolean','@value':false,'@id':'0'}", "{'@id':'0','rdfs:label':'False'}",
      "{'@type':'xsd:string','@value':false}", "{'@type':['xsd:boolean','xsd:string'],'@value':true}"})
  void malformedAnswersAreNeitherBlankNorBoolean(String input) throws Exception {
    var instance = basedOnInstance();
    instance.set("answer", MAPPER.readTree(input.replace("'", "\"")));
    var rows = BooleanAnswers.extract(instance, List.of(List.of("answer")));
    assertEquals(List.of(), rows);
    assertEquals(List.of(), BooleanAnswers.extract(instance, List.of()));
  }

  @Test
  void repeatedElementsCombineOnlyAnswersOnTheSameStructuralPath() throws Exception {
    var template = MAPPER.createObjectNode().put("@id", TEMPLATE_ID);
    var element = element("group", "Group", false);
    template.putObject("properties").putObject("group/~").set("items", element);
    var properties = element.putObject("properties");
    properties.putObject("answer").set("items", booleanField());
    properties.set("other", booleanField());
    properties.set("text", field("text", "Answer", null, false));
    var instance = basedOnInstance();
    var groups = instance.putArray("group/~");
    stubArtifacts(template, instance);
    var resource = resource(CedarResourceType.INSTANCE, INSTANCE_ID);
    var empty = extractor.generateInstanceContent(resource, requestContext, true).answers();
    assertEquals(List.of("/group~1~0/answer", "/group~1~0/other"),
        empty.stream().map(row -> row.path()).sorted().toList());
    assertTrue(empty.stream().allMatch(row -> row.values().isEmpty()));
    instance.remove("group/~");
    assertEquals(empty, extractor.generateInstanceContent(resource, requestContext, true).answers());
    instance.set("group/~", groups);
    var first = groups.addObject();
    first.putObject("text").put("@type", "xsd:boolean").put("@value", false);
    first.putObject("other").put("@type", "xsd:boolean").put("@value", true);
    var repeats = first.putArray("answer");
    repeats.addObject().put("@type", "xsd:boolean").put("@value", false);
    repeats.addObject().put("@type", "xsd:boolean").put("@value", false);
    var last = groups.addObject().putObject("answer").put("@type", "http://www.w3.org/2001/XMLSchema#boolean");
    last.put("@value", true);
    var rows = extractor.generateInstanceContent(resource, requestContext, true).answers();
    assertEquals(2, rows.size());
    assertEquals(List.of(false, true), rows.stream().filter(r -> r.path().equals("/group~1~0/answer")).findFirst().orElseThrow().values());
    assertEquals(List.of(true), rows.stream().filter(r -> r.path().equals("/group~1~0/other")).findFirst().orElseThrow().values());
    last.putNull("@value");
    assertEquals(List.of(false), extractor.generateInstanceContent(resource, requestContext, true).answers().stream()
        .filter(r -> r.path().equals("/group~1~0/answer")).findFirst().orElseThrow().values());
  }

  @Test
  void mismatchedTemplateOrIncompleteSchemaCannotAssertAnAnswer() throws Exception {
    var template = MAPPER.createObjectNode().put("@id", "other");
    var schema = booleanField();
    template.putObject("properties").set("answer", schema);
    var instance = basedOnInstance();
    instance.putObject("answer").put("@type", "xsd:boolean").put("@value", false);
    stubArtifacts(template, instance);
    var resource = resource(CedarResourceType.INSTANCE, INSTANCE_ID);
    var mismatch = extractor.generateInstanceContent(resource, requestContext, false);
    assertNull(mismatch.template());
    assertEquals(List.of(), mismatch.answers());
    template.put("@id", TEMPLATE_ID);
    for (String key : List.of("properties", "_ui", "_valueConstraints")) {
      var saved = schema.remove(key);
      assertEquals(List.of(), extractor.generateInstanceContent(resource, requestContext, false).answers());
      schema.set(key, saved);
    }
    schema.withObject("/properties/@value").put("type", "string");
    assertEquals(List.of(), extractor.generateInstanceContent(resource, requestContext, false).answers());
  }

  static Stream<Arguments> literalValues() {
    return Stream.of(
        Arguments.of(MAPPER.getNodeFactory().textNode("alpha"), "alpha"),
        Arguments.of(MAPPER.getNodeFactory().numberNode(42), "42"),
        Arguments.of(MAPPER.getNodeFactory().booleanNode(true), "true"));
  }

  @ParameterizedTest
  @MethodSource("literalValues")
  void extractsLiteralValuesWithoutUris(JsonNode value, String expected) throws Exception {
    ObjectNode instance = basedOnInstance();
    instance.putObject("answer").set("@value", value);
    stubArtifacts(templateWith("answer", field("field-answer", "Answer", "Preferred answer", false)), instance);

    InfoField output = generateInstanceFields(false).get(0);

    assertEquals("Answer", output.getFieldName());
    assertEquals("Preferred answer", output.getFieldPrefLabel());
    assertEquals("['answer']", output.getFieldPath());
    assertEquals(expected, output.getFieldValue());
    assertNull(output.getFieldValueUri());
  }

  static Stream<Arguments> ontologyValues() {
    return Stream.of(
        Arguments.of("Diagnosis A", "https://example.org/concept A", "Diagnosis A",
            "https%3A%2F%2Fexample.org%2Fconcept+A"),
        Arguments.of(null, "https://example.org/concept/B", null,
            "https%3A%2F%2Fexample.org%2Fconcept%2FB"),
        Arguments.of("Diagnosis C", null, "Diagnosis C", null));
  }

  @ParameterizedTest
  @MethodSource("ontologyValues")
  void extractsOntologyLabelsAndEncodesUris(String label, String uri, String expectedLabel, String expectedUri)
      throws Exception {
    ObjectNode value = MAPPER.createObjectNode();
    if (label != null) {
      value.put("rdfs:label", label);
    }
    if (uri != null) {
      value.put("@id", uri);
    }
    ObjectNode instance = basedOnInstance().set("term", value);
    stubArtifacts(templateWith("term", field("field-term", "Term", null, false)), instance);

    InfoField output = generateInstanceFields(false).get(0);

    assertEquals(expectedLabel, output.getFieldValue());
    assertEquals(expectedUri, output.getFieldValueUri());
  }

  @Test
  void literalValueTakesPrecedenceOverOntologyFallbackProperties() throws Exception {
    ObjectNode instance = basedOnInstance();
    instance.putObject("term")
        .put("@value", "literal")
        .put("rdfs:label", "ontology label")
        .put("@id", "https://example.org/ignored");
    stubArtifacts(templateWith("term", field("field-term", "Term", null, false)), instance);

    InfoField output = generateInstanceFields(false).get(0);

    assertEquals("literal", output.getFieldValue());
    assertNull(output.getFieldValueUri());
  }

  @Test
  void traversesNestedAndRepeatedElementsAndFieldsInInstanceOrder() throws Exception {
    ObjectNode template = MAPPER.createObjectNode();
    template.set("name", field("field-name", "Name", null, false));
    ObjectNode address = element("element-address", "Address", false);
    address.set("city", field("field-city", "City", null, false));
    template.set("address", address);
    template.set("tags", field("field-tag", "Tag", null, true));
    ObjectNode visits = element("element-visit", "Visit", true);
    ((ObjectNode) visits.get("items")).set("date", field("field-date", "Date", null, false));
    template.set("visits", visits);

    ObjectNode instance = basedOnInstance();
    instance.putObject("name").put("@value", "Ada");
    instance.putObject("address").putObject("city").put("@value", "London");
    ArrayNode tags = instance.putArray("tags");
    tags.addObject().put("@value", "one");
    tags.addObject().put("@value", "two");
    ArrayNode visitValues = instance.putArray("visits");
    visitValues.addObject().putObject("date").put("@value", "2024-01-01");
    visitValues.addObject().putObject("date").put("@value", "2025-02-02");
    stubArtifacts(template, instance);

    List<InfoField> output = generateInstanceFields(false);

    assertEquals(List.of("['name']", "['address']['city']", "['tags']", "['tags']",
            "['visits']['date']", "['visits']['date']"),
        output.stream().map(InfoField::getFieldPath).toList());
    assertEquals(List.of("Ada", "London", "one", "two", "2024-01-01", "2025-02-02"),
        output.stream().map(InfoField::getFieldValue).toList());
  }

  @Test
  void actualInstanceShapePreservesValuesWhenTemplateMultiplicityHasChanged() throws Exception {
    ObjectNode template = MAPPER.createObjectNode();
    template.set("declared-repeated-field", field("field-r", "Repeated field", null, true));
    template.set("declared-single-field", field("field-s", "Single field", null, false));
    ObjectNode repeatedElement = element("element-r", "Repeated element", true);
    ((ObjectNode) repeatedElement.get("items")).set("value", field("field-er", "Repeated element value", null,
        false));
    template.set("declared-repeated-element", repeatedElement);
    ObjectNode singleElement = element("element-s", "Single element", false);
    singleElement.set("value", field("field-es", "Single element value", null, false));
    template.set("declared-single-element", singleElement);

    ObjectNode instance = basedOnInstance();
    instance.putObject("declared-repeated-field").put("@value", "stored-single");
    ArrayNode storedRepeated = instance.putArray("declared-single-field");
    storedRepeated.addObject().put("@value", "stored-repeat-1");
    storedRepeated.addObject().put("@value", "stored-repeat-2");
    instance.putObject("declared-repeated-element").putObject("value").put("@value", "element-single");
    ArrayNode storedElements = instance.putArray("declared-single-element");
    storedElements.addObject().putObject("value").put("@value", "element-repeat-1");
    storedElements.addObject().putObject("value").put("@value", "element-repeat-2");
    stubArtifacts(template, instance);

    List<InfoField> output = generateInstanceFields(false);

    assertEquals(List.of("stored-single", "stored-repeat-1", "stored-repeat-2", "element-single",
            "element-repeat-1", "element-repeat-2"),
        output.stream().map(InfoField::getFieldValue).toList());
  }

  static Stream<Arguments> emptyOrMalformedFieldValues() {
    return Stream.of(
        Arguments.of(MAPPER.createObjectNode()),
        Arguments.of(MAPPER.createObjectNode().put("@value", "")),
        Arguments.of(MAPPER.getNodeFactory().nullNode()),
        Arguments.of(MAPPER.getNodeFactory().textNode("not-a-field-object")));
  }

  @ParameterizedTest
  @MethodSource("emptyOrMalformedFieldValues")
  void emptyOrMalformedFieldValuesAreNotAddedToTheSearchIndex(JsonNode storedValue) throws Exception {
    ObjectNode instance = basedOnInstance().set("answer", storedValue);
    stubArtifacts(templateWith("answer", field("field-answer", "Answer", null, false)), instance);

    assertEquals(List.of(), generateInstanceFields(false));
  }

  @Test
  void suppressesExactDuplicateInfoFieldsButRetainsDifferentValuesAtSamePath() throws Exception {
    ObjectNode template = templateWith("tags", field("field-tag", "Tag", null, true));
    ObjectNode instance = basedOnInstance();
    ArrayNode tags = instance.putArray("tags");
    tags.addObject().put("@value", "same");
    tags.addObject().put("@value", "same");
    tags.addObject().put("@value", "different");
    stubArtifacts(template, instance);

    List<InfoField> output = generateInstanceFields(false);

    assertEquals(2, output.size());
    assertEquals(List.of("same", "different"), output.stream().map(InfoField::getFieldValue).toList());
  }

  @Test
  void ignoresInstanceMetadataAndFieldsAbsentFromTemplate() throws Exception {
    ObjectNode instance = basedOnInstance();
    instance.put("@id", INSTANCE_ID);
    instance.putObject("unknown").put("@value", "not indexed");
    instance.putObject("known").put("@value", "indexed");
    stubArtifacts(templateWith("known", field("field-known", "Known", null, false)), instance);

    List<InfoField> output = generateInstanceFields(false);

    assertEquals(1, output.size());
    assertEquals("Known", output.get(0).getFieldName());
  }

  @Test
  void literalDotInFieldKeyDoesNotCollideWithNestedTemplatePath() throws Exception {
    ObjectNode template = MAPPER.createObjectNode();
    template.set("a.b", field("field-flat", "Flat dotted key", null, false));
    ObjectNode nested = element("element-a", "A", false);
    nested.set("b", field("field-nested", "Nested key", null, false));
    template.set("a", nested);
    ObjectNode instance = basedOnInstance();
    instance.putObject("a.b").put("@value", "flat value");
    instance.putObject("a").putObject("b").put("@value", "nested value");
    stubArtifacts(template, instance);

    List<InfoField> output = generateInstanceFields(false);

    assertEquals(List.of("Flat dotted key", "Nested key"),
        output.stream().map(InfoField::getFieldName).toList());
    assertEquals(List.of("['a.b']", "['a']['b']"),
        output.stream().map(InfoField::getFieldPath).toList());
    assertEquals(List.of("flat value", "nested value"),
        output.stream().map(InfoField::getFieldValue).toList());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void rejectsInstanceMissingOrBlankBasedOnTemplateIdentifierWithDomainError(boolean blankRatherThanMissing)
      throws Exception {
    ObjectNode instance = MAPPER.createObjectNode();
    if (blankRatherThanMissing) {
      instance.put("schema:isBasedOn", "  ");
    }
    when(extractionUtils.getArtifactById(INSTANCE_ID, CedarResourceType.INSTANCE, requestContext)).thenReturn(Optional.of(instance));

    CedarProcessingException error = assertThrows(CedarProcessingException.class,
        () -> generateInstanceFields(false));

    assertEquals("schema:isBasedOn not found for template instance: " + INSTANCE_ID, error.getMessage());
  }

  @Test
  void regenerationCacheReusesParsedTemplateUntilExplicitlyCleared() throws Exception {
    ObjectNode template = templateWith("known", field("field-known", "Known", null, false));
    ObjectNode instance = basedOnInstance();
    instance.putObject("known").put("@value", "value");
    stubArtifacts(template, instance);

    generateInstanceFields(true);
    generateInstanceFields(true);
    extractor.clearNodesCache();
    generateInstanceFields(true);

    verify(extractionUtils, times(3)).getArtifactById(INSTANCE_ID, CedarResourceType.INSTANCE, requestContext);
    verify(extractionUtils, times(2)).getArtifactById(TEMPLATE_ID, CedarResourceType.TEMPLATE, requestContext);
  }

  @Test
  void ordinaryIndexingDoesNotRetainTemplateCacheAcrossInstances() throws Exception {
    ObjectNode template = templateWith("known", field("field-known", "Known", null, false));
    ObjectNode instance = basedOnInstance();
    instance.putObject("known").put("@value", "value");
    stubArtifacts(template, instance);

    generateInstanceFields(false);
    generateInstanceFields(false);

    verify(extractionUtils, times(2)).getArtifactById(TEMPLATE_ID, CedarResourceType.TEMPLATE, requestContext);
  }

  @ParameterizedTest
  @EnumSource(value = CedarResourceType.class, mode = EnumSource.Mode.EXCLUDE,
      names = {"TEMPLATE", "ELEMENT", "FIELD"})
  void rejectsResourceTypesThatCannotSupplySearchFields(CedarResourceType type) {
    FileSystemResource resource = resource(type, "resource-1");

    CedarProcessingException error = assertThrows(CedarProcessingException.class,
        () -> extractor.generateSchemaContent(resource, requestContext, false));

    assertEquals("The artifact must be a Template, an Element, or a Field, but it is a " + type.name(),
        error.getMessage());
  }

  /**
   * A field with an unexpanded ontology rule records its source and rule kind, and the schema is read once.
   */
  @Test
  void aStandaloneFieldIsIndexedByItsNamesFromOneRead() throws Exception {
    ObjectNode standalone = field("field-1", "Field", "Preferred field", false, "NCIT");
    when(extractionUtils.getArtifactById("field-1", CedarResourceType.FIELD, requestContext))
        .thenReturn(Optional.of(standalone));

    var content = extractor.generateSchemaContent(resource(CedarResourceType.FIELD, "field-1"), requestContext, false);
    List<InfoField> output = content.infoFields();

    assertEquals(new PossibleValues(Set.of(), Set.of(), Set.of(), Set.of(), null, Set.of("NCIT"), Set.of(),
        Set.of("ontology"), false), content.answers());
    assertEquals("iri", content.datatype());
    assertEquals(1, output.size());
    assertEquals("Field", output.get(0).getFieldName());
    assertEquals("Preferred field", output.get(0).getFieldPrefLabel());
    verify(extractionUtils, times(1)).getArtifactById("field-1", CedarResourceType.FIELD, requestContext);
  }

  @Test
  void extractsFieldDatatypesAcrossAllInputTypes() throws Exception {
    assertEquals("xsd:float", TemplateInstanceContentExtractor.extractFieldDatatype(MAPPER.readTree(
        """
        {"_ui":{"inputType":"numeric"},"_valueConstraints":{"numberType":"xsd:float"}}""")));
    assertEquals("xsd:date", TemplateInstanceContentExtractor.extractFieldDatatype(MAPPER.readTree(
        """
        {"_ui":{"inputType":"temporal"},"_valueConstraints":{"temporalType":"xsd:date"}}""")));
    assertEquals("xsd:duration", TemplateInstanceContentExtractor.extractFieldDatatype(MAPPER.readTree(
        """
        {"_ui":{"inputType":"duration"},"_valueConstraints":{"durationType":"xsd:duration"}}""")));
    assertEquals("xsd:boolean", TemplateInstanceContentExtractor.extractFieldDatatype(MAPPER.readTree(
        """
        {"_ui":{"inputType":"boolean"},"_valueConstraints":{"booleanType":"xsd:boolean"}}""")));
    assertEquals("xsd:string", TemplateInstanceContentExtractor.extractFieldDatatype(MAPPER.readTree(
        """
        {"_ui":{"inputType":"textfield"},"_valueConstraints":{},"properties":{"@value":{"type":"string"}}}""")));
    assertEquals("iri", TemplateInstanceContentExtractor.extractFieldDatatype(MAPPER.readTree(
        """
        {"_ui":{"inputType":"textfield"},"_valueConstraints":{"classes":[{"uri":"http://ex/1"}]}}""")));
    assertEquals("iri", TemplateInstanceContentExtractor.extractFieldDatatype(MAPPER.readTree(
        """
        {"_ui":{"inputType":"textfield"},"_valueConstraints":{},"properties":{"@id":{"type":"string"}}}""")));
    for (String iriType : List.of("link", "ext-ror", "ext-orcid", "ext-pfas", "ext-rrid", "ext-pubmed", "ext-doi", "ext-nih-grant-id")) {
      assertEquals("iri", TemplateInstanceContentExtractor.extractFieldDatatype(MAPPER.readTree(
          "{\"_ui\":{\"inputType\":\"" + iriType + "\"},\"_valueConstraints\":{}}")), iriType);
    }
    for (String strType : List.of("textarea", "email", "phone-number", "radio", "checkbox", "list")) {
      assertEquals("xsd:string", TemplateInstanceContentExtractor.extractFieldDatatype(MAPPER.readTree(
          "{\"_ui\":{\"inputType\":\"" + strType + "\"},\"_valueConstraints\":{}}")), strType);
    }
    for (String untyped : List.of("page-break", "section-break", "richtext", "image", "youtube", "attribute-value")) {
      assertNull(TemplateInstanceContentExtractor.extractFieldDatatype(MAPPER.readTree(
          "{\"_ui\":{\"inputType\":\"" + untyped + "\"}}")), untyped);
    }
  }

  @Test
  void aLiveWriteRecordsNothingOfAMissingOrOtherDefinition() throws Exception {
    String id = "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000002";
    when(extractionUtils.getArtifactById(id, CedarResourceType.VALUE_CONSTRAINT, requestContext))
        .thenReturn(Optional.empty())
        .thenReturn(Optional.of(MAPPER.readTree("""
            {"@id": "https://repo.metadatacenter.org/value-constraints/other",
             "@type": "https://schema.metadatacenter.org/core/ValueConstraint",
             "_valueConstraints": {"datatype": "iri", "values": [{"type": "class", "termLabel": "Hidden"}]}}""")));

    for (int read = 0; read < 2; read++) {
      assertEquals(new TemplateInstanceContentExtractor.StoredConstraint(null, null),
          extractor.storedConstraint(id, requestContext, false));
    }
  }

  /** A field records the answers its own document lists. A template records none, even when it carries constraints. */
  @Test
  void onlyAStandaloneFieldRecordsTheAnswersItLists() throws Exception {
    ObjectNode listing = field("field-1", "Smoking", null, false);
    ((ObjectNode) listing.get("_valueConstraints")).putArray("literals").addObject().put("label", "Former Smoker");
    ObjectNode template = templateWith("smoking", listing);
    template.set("_valueConstraints", listing.get("_valueConstraints").deepCopy());
    when(extractionUtils.getArtifactById("field-1", CedarResourceType.FIELD, requestContext))
        .thenReturn(Optional.of(listing));
    when(extractionUtils.getArtifactById(TEMPLATE_ID, CedarResourceType.TEMPLATE, requestContext))
        .thenReturn(Optional.of(template));

    var field = extractor.generateSchemaContent(resource(CedarResourceType.FIELD, "field-1"), requestContext, false);
    var templateContent = extractor.generateSchemaContent(resource(CedarResourceType.TEMPLATE, TEMPLATE_ID),
        requestContext, false);

    assertEquals(new PossibleValues(Set.of("Former Smoker"), Set.of(), Set.of(), Set.of(), 1, Set.of(), Set.of(),
        Set.of("enumerated"), true), field.answers());
    assertEquals(List.of("Smoking"), field.infoFields().stream().map(InfoField::getFieldName).toList());
    assertNull(templateContent.answers());
    assertEquals(List.of("Smoking"), templateContent.infoFields().stream().map(InfoField::getFieldName).toList());
  }

  /** The datatype and the answers come from one read. A live write that cannot read the definition records neither. */
  @Test
  void aStoredConstraintGivesItsDatatypeAndListedAnswers() throws Exception {
    String id = "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000001";
    var definition = MAPPER.readTree("""
        {"@id": "%s", "@type": "https://schema.metadatacenter.org/core/ValueConstraint",
         "_valueConstraints": {"datatype": "iri", "values": [
           {"type": "class", "sourceAcronym": "NCIT", "termIri": "https://example.org/former", "termType": "class",
            "termLabel": "Former Smoker"}]}}
        """.formatted(id));
    when(extractionUtils.getArtifactById(id, CedarResourceType.VALUE_CONSTRAINT, requestContext))
        .thenReturn(Optional.of(definition))
        .thenThrow(new CedarProcessingException("artifact store offline"));

    assertEquals(new TemplateInstanceContentExtractor.StoredConstraint("iri",
        new PossibleValues(Set.of("Former Smoker"), Set.of("https://example.org/former"),
            Set.of("former", "NCIT:former"), Set.of(), 1, Set.of("NCIT"), Set.of(), Set.of("enumerated"), true)),
        extractor.storedConstraint(id, requestContext, false));
    assertEquals(new TemplateInstanceContentExtractor.StoredConstraint(null, null),
        extractor.storedConstraint(id, requestContext, false));
  }

  @Test
  void expandsIntensionalOntologyAndReferenceRulesWithSynonymsAndCachesOnRebuild() throws Exception {
    String parentId = "https://repo.metadatacenter.org/value-constraints/parent";
    String refId = "https://repo.metadatacenter.org/value-constraints/child";
    var parentDef = MAPPER.readTree("""
        {"@id": "%s", "@type": "https://schema.metadatacenter.org/core/ValueConstraint", "pav:version": "1.0.0",
         "_valueConstraints": {"datatype": "iri", "values": [
           {"type": "reference", "id": "%s", "version": "1.0.0"}]}}
        """.formatted(parentId, refId));
    var childDef = MAPPER.readTree("""
        {"@id": "%s", "@type": "https://schema.metadatacenter.org/core/ValueConstraint", "pav:version": "1.0.0",
         "_valueConstraints": {"datatype": "iri", "values": [
           {"type": "ontology", "sourceAcronym": "ADMIN-GENDER"}]}}
        """.formatted(refId));
    when(extractionUtils.getArtifactById(parentId, CedarResourceType.VALUE_CONSTRAINT, requestContext))
        .thenReturn(Optional.of(parentDef));
    when(extractionUtils.getArtifactById(refId, CedarResourceType.VALUE_CONSTRAINT, requestContext))
        .thenReturn(Optional.of(childDef));

    java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
    TerminologyExpansionClient expander = TerminologyExpansionClient.custom(rules -> {
      calls.incrementAndGet();
      // Reference must carry its resolved rules before reaching the terminology server.
      assertEquals("ADMIN-GENDER", rules.at("/values/0/resolved/values/0/sourceAcronym").asText());
      return new TerminologyExpansionClient.ExpansionResult(
          TerminologyExpansionClient.Status.COMPLETE, 2, List.of(
              new TerminologyExpansionClient.ExpandedTerm("https://example.org/administrative-gender/male", "male", "Male", "ADMIN-GENDER", List.of("M")),
              new TerminologyExpansionClient.ExpandedTerm("https://example.org/administrative-gender/female", "female", "Female", "ADMIN-GENDER", List.of("F"))));
    });
    var expandingExtractor = new TemplateInstanceContentExtractor(extractionUtils, expander);

    var first = expandingExtractor.storedConstraint(parentId, requestContext, true);
    var second = expandingExtractor.storedConstraint(parentId, requestContext, true);
    assertEquals(1, calls.get(), "rebuild caches identical resolved expansions");
    assertEquals(first, second);
    PossibleValues answers = first.answers();
    assertTrue(answers != null && answers.valueCount() != null && answers.valueCount() == 2);
    assertEquals(Set.of("Male", "Female"), answers.valueLabels());
    assertEquals(Set.of("male", "female"), answers.valueCodes());
    assertEquals(Set.of("M", "F"), answers.valueSynonyms());
    assertEquals(Boolean.TRUE, answers.answersExpanded());
    assertEquals(Set.of("ADMIN-GENDER"), answers.termSources());
    assertEquals(Set.of("reference", "ontology"), answers.ruleKinds());

    expandingExtractor.clearNodesCache();
    expandingExtractor.storedConstraint(parentId, requestContext, true);
    assertEquals(2, calls.get());
  }

  @Test
  void overCapBranchFallsBackToRootWithoutCountAndPureLocalNeverCallsTerminology() throws Exception {
    java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
    TerminologyExpansionClient expander = TerminologyExpansionClient.custom(rules -> {
      calls.incrementAndGet();
      return TerminologyExpansionClient.ExpansionResult.OVER_CAP;
    });
    var expandingExtractor = new TemplateInstanceContentExtractor(extractionUtils, expander);

    JsonNode pureLocal = MAPPER.readTree("""
        {"datatype": "iri", "values": [
          {"type": "class", "sourceAcronym": "caDSR", "termType": "value",
           "termIri": "https://terminology.metadatacenter.org/local/cadsr-cde-1/codes/Yes",
           "termLabel": "Yes"}]}""");
    PossibleValues localValues = expandingExtractor.extractPossibleValues(pureLocal, requestContext, false);
    assertEquals(0, calls.get(), "pure Value lists skip terminology HTTP calls");
    assertEquals(1, localValues.valueCount());

    JsonNode largeBranch = MAPPER.readTree("""
        {"datatype": "iri", "values": [
          {"type": "branch", "sourceAcronym": "HP",
           "termBaseIri": "http://purl.obolibrary.org/obo/HP_0000001",
           "termBaseLabel": "All"}]}""");
    PossibleValues fallback = expandingExtractor.extractPossibleValues(largeBranch, requestContext, false);
    assertEquals(1, calls.get());
    assertNull(fallback.valueCount(), "over-cap branch must not report an artificial valueCount");
    assertEquals(Set.of("All"), fallback.valueLabels());
    assertEquals(Set.of("HP_0000001", "HP:0000001"), fallback.valueCodes());
    assertEquals(Boolean.FALSE, fallback.answersExpanded());
    assertEquals(Set.of("HP"), fallback.termSources());
    assertEquals(Set.of("branch"), fallback.ruleKinds());
    assertEquals(Boolean.TRUE, localValues.answersExpanded());
  }

  /**
   * A whole ontology larger than the indexing cap records none of its answers, but keeps the exact size the
   * terminology server counted, with the literals beside it, so a search by the number of answers finds it.
   */
  @Test
  void anOverCapExpansionOfKnownSizeKeepsItsCountAndSources() throws Exception {
    TerminologyExpansionClient expander = TerminologyExpansionClient.custom(
        rules -> TerminologyExpansionClient.ExpansionResult.overCap(175_000));
    var expandingExtractor = new TemplateInstanceContentExtractor(extractionUtils, expander);
    JsonNode wholeOntology = MAPPER.readTree("""
        {"datatype": "iri", "values": [{"type": "ontology", "sourceSystem": "bioportal", "sourceAcronym": "NCIT"}],
         "literals": [{"label": "Not Assessed"}]}""");

    PossibleValues answers = expandingExtractor.extractPossibleValues(wholeOntology, requestContext, false);

    assertEquals(175_001, answers.valueCount());
    assertEquals(Boolean.FALSE, answers.answersExpanded());
    assertEquals(Set.of("NCIT"), answers.termSources());
    assertEquals(Set.of("bioportal"), answers.sourceSystems());
    assertEquals(Set.of("ontology", "enumerated"), answers.ruleKinds());
    assertEquals(Set.of("Not Assessed"), answers.valueLabels());
  }

  /** A whole ontology the terminology server cannot expand at all still records its source, with no count. */
  @Test
  void anUnavailableWholeOntologyStillRecordsItsSource() throws Exception {
    var expandingExtractor = new TemplateInstanceContentExtractor(extractionUtils,
        TerminologyExpansionClient.custom(rules -> TerminologyExpansionClient.ExpansionResult.UNAVAILABLE));
    JsonNode wholeOntology = MAPPER.readTree("""
        {"datatype": "iri", "values": [{"type": "ontology", "sourceSystem": "bioportal", "sourceAcronym": "NCIT"}]}""");

    assertEquals(new PossibleValues(Set.of(), Set.of(), Set.of(), Set.of(), null, Set.of("NCIT"), Set.of("bioportal"),
            Set.of("ontology"), false),
        expandingExtractor.extractPossibleValues(wholeOntology, requestContext, false));
  }

  /** A reference that can not be resolved is recorded by what the referencing rules themselves say. */
  @Test
  void anUnresolvableReferenceStillRecordsItsKind() throws Exception {
    String refId = "https://repo.metadatacenter.org/value-constraints/missing";
    when(extractionUtils.getArtifactById(refId, CedarResourceType.VALUE_CONSTRAINT, requestContext))
        .thenReturn(Optional.empty());
    JsonNode rules = MAPPER.readTree("""
        {"datatype": "iri", "values": [{"type": "reference", "id": "%s", "version": "1.0.0"}]}""".formatted(refId));

    PossibleValues answers = extractor.extractPossibleValues(rules, requestContext, false);

    assertEquals(new PossibleValues(Set.of(), Set.of(), Set.of(), Set.of(), null, Set.of(), Set.of(),
        Set.of("reference"), false), answers);
  }

  @Test
  void terminologyExpansionClientPaginatesAndStopsImmediatelyWhenOverCap() throws Exception {
    java.util.concurrent.atomic.AtomicInteger requests = new java.util.concurrent.atomic.AtomicInteger();
    var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/value-constraints/expand", exchange -> {
      requests.incrementAndGet();
      JsonNode req = MAPPER.readTree(exchange.getRequestBody());
      assertTrue(req.path("includeSynonyms").asBoolean());
      String payload;
      String acronym = req.path("valueConstraints").path("values").get(0).path("sourceAcronym").asText();
      int offset = req.path("offset").asInt();
      if (acronym.equals("HUGE")) {
        payload = "{\"status\":\"complete\",\"total\":5000,\"totalCapped\":false,\"offset\":0,\"limit\":200,\"members\":[]}";
      } else if (acronym.equals("CAPPED")) {
        payload = "{\"status\":\"complete\",\"total\":10000,\"totalCapped\":true,\"offset\":0,\"limit\":200,\"members\":[]}";
      } else if (acronym.equals("SHORT")) {
        // Reports total=201 but only delivers 2 members across the two pages -> must be rejected as incomplete.
        payload = offset == 0
            ? "{\"status\":\"complete\",\"total\":201,\"totalCapped\":false,\"offset\":0,\"limit\":200,"
                + "\"members\":[{\"iri\":\"http://example.org/a\",\"code\":\"A\",\"display\":\"Alpha\",\"sourceAcronym\":\"TEST\"}]}"
            : "{\"status\":\"complete\",\"total\":201,\"totalCapped\":false,\"offset\":200,\"limit\":200,"
                + "\"members\":[{\"iri\":\"http://example.org/b\",\"code\":\"B\",\"display\":\"Beta\",\"sourceAcronym\":\"TEST\"}]}";
      } else if (acronym.equals("CHANGED_TOTAL")) {
        payload = offset == 0
            ? buildExpandPage(201, false, 0, 200, "ct")
            : "{\"status\":\"complete\",\"total\":202,\"totalCapped\":false,\"offset\":200,\"limit\":200,"
                + "\"members\":[{\"iri\":\"http://example.org/ct/200\",\"code\":\"C200\",\"display\":\"Term 200\",\"sourceAcronym\":\"TEST\"}]}";
      } else if (acronym.equals("CAPPED_PAGE2")) {
        payload = offset == 0
            ? buildExpandPage(201, false, 0, 200, "cp")
            : "{\"status\":\"complete\",\"total\":201,\"totalCapped\":true,\"offset\":200,\"limit\":200,"
                + "\"members\":[{\"iri\":\"http://example.org/cp/200\",\"code\":\"C200\",\"display\":\"Term 200\",\"sourceAcronym\":\"TEST\"}]}";
      } else if (acronym.equals("EMPTY_PAGE2")) {
        payload = offset == 0
            ? buildExpandPage(201, false, 0, 200, "ep")
            : "{\"status\":\"complete\",\"total\":201,\"totalCapped\":false,\"offset\":200,\"limit\":200,\"members\":[]}";
      } else if (acronym.equals("WRONG_OFFSET")) {
        payload = offset == 0
            ? buildExpandPage(201, false, 0, 200, "wo")
            : "{\"status\":\"complete\",\"total\":201,\"totalCapped\":false,\"offset\":0,\"limit\":200,"
                + "\"members\":[{\"iri\":\"http://example.org/wo/200\",\"code\":\"C200\",\"display\":\"Term 200\",\"sourceAcronym\":\"TEST\"}]}";
      } else if (offset == 0) {
        payload = buildExpandPage(201, false, 0, 200, "ok");
      } else {
        payload = """
            {"status":"complete","total":201,"totalCapped":false,"offset":200,"limit":200,
             "members":[{"iri":"http://example.org/ok/200","code":"C200","display":"Term 200","sourceAcronym":"TEST"}]}""";
      }
      byte[] bytes = payload.getBytes(java.nio.charset.StandardCharsets.UTF_8);
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.sendResponseHeaders(200, bytes.length);
      exchange.getResponseBody().write(bytes);
      exchange.close();
    });
    server.start();
    try {
      String base = "http://127.0.0.1:" + server.getAddress().getPort();
      TerminologyExpansionClient client = TerminologyExpansionClient.forBaseUrl(base, 1_000);

      ObjectNode small = (ObjectNode) MAPPER.readTree("{\"values\":[{\"type\":\"ontology\",\"sourceAcronym\":\"SMALL\"}]}");
      var expanded = client.expand(small);
      assertEquals(TerminologyExpansionClient.Status.COMPLETE, expanded.status());
      assertEquals(201, expanded.total());
      assertEquals(201, expanded.terms().size());
      assertEquals(List.of("A0"), expanded.terms().get(0).synonyms());
      assertEquals(2, requests.get());

      // Inconsistent or truncated multi-page expansions must degrade to UNAVAILABLE (never answersExpanded=true).
      for (String badAcronym : List.of("SHORT", "CHANGED_TOTAL", "CAPPED_PAGE2", "EMPTY_PAGE2", "WRONG_OFFSET")) {
        ObjectNode badRules = (ObjectNode) MAPPER.readTree(
            "{\"values\":[{\"type\":\"ontology\",\"sourceAcronym\":\"" + badAcronym + "\"}]}");
        var badResult = client.expand(badRules);
        assertEquals(TerminologyExpansionClient.Status.UNAVAILABLE, badResult.status(),
            badAcronym + " must be treated as incomplete/UNAVAILABLE");
        var expandingExtractor = new TemplateInstanceContentExtractor(extractionUtils, client);
        PossibleValues pv = expandingExtractor.extractPossibleValues(badRules, requestContext, false);
        assertEquals(Boolean.FALSE, pv.answersExpanded(), badAcronym + " must record answersExpanded=false");
      }

      requests.set(0);
      ObjectNode huge = (ObjectNode) MAPPER.readTree("{\"values\":[{\"type\":\"ontology\",\"sourceAcronym\":\"HUGE\"}]}");
      var overCap = client.expand(huge);
      assertEquals(TerminologyExpansionClient.Status.OVER_CAP, overCap.status());
      assertEquals(5000, overCap.total(), "an uncapped total is exact, so it is kept");
      assertEquals(List.of(), overCap.terms());
      assertEquals(1, requests.get(), "over-cap expansion stops after page 1");

      requests.set(0);
      ObjectNode capped = (ObjectNode) MAPPER.readTree("{\"values\":[{\"type\":\"ontology\",\"sourceAcronym\":\"CAPPED\"}]}");
      var cappedResult = client.expand(capped);
      assertEquals(TerminologyExpansionClient.Status.OVER_CAP, cappedResult.status());
      assertEquals(-1, cappedResult.total(), "a capped total is a lower bound, so it is unknown");
      assertEquals(1, requests.get());
    } finally {
      server.stop(0);
    }
  }

  private static String buildExpandPage(int total, boolean capped, int start, int count, String prefix) {
    StringBuilder sb = new StringBuilder();
    sb.append("{\"status\":\"complete\",\"total\":").append(total)
        .append(",\"totalCapped\":").append(capped)
        .append(",\"offset\":").append(start).append(",\"limit\":200,\"members\":[");
    for (int i = 0; i < count; i++) {
      if (i > 0) sb.append(',');
      int idx = start + i;
      sb.append("{\"iri\":\"http://example.org/").append(prefix).append('/').append(idx)
          .append("\",\"code\":\"C").append(idx)
          .append("\",\"display\":\"Term ").append(idx)
          .append("\",\"sourceAcronym\":\"TEST\",\"synonyms\":[\"A").append(idx).append("\"]}");
    }
    sb.append("]}");
    return sb.toString();
  }

  /**
   * During index regeneration, the expansion cache stores only the raw terminology expansion keyed by
   * resolved terminology operands. Two constraints sharing identical terminology operands with different
   * literals (or none) must keep their own literals, value counts, and rule kinds in both processing orders.
   */
  @Test
  void rebuildExpansionCacheNeverContaminatesLiteralsOrRuleKindsAcrossConstraintsInEitherOrder() throws Exception {
    JsonNode withOneLiteral = MAPPER.readTree("""
        {"datatype": "iri",
         "values": [{"type": "ontology", "sourceSystem": "fhir", "sourceAcronym": "ADMIN-GENDER"}],
         "literals": [{"label": "Not Specified"}]}""");
    JsonNode withTwoLiterals = MAPPER.readTree("""
        {"datatype": "iri",
         "values": [{"type": "ontology", "sourceSystem": "fhir", "sourceAcronym": "ADMIN-GENDER"}],
         "literals": [{"label": "Declined"}, {"label": "Unknown"}]}""");
    JsonNode withNoLiterals = MAPPER.readTree("""
        {"datatype": "iri",
         "values": [{"type": "ontology", "sourceSystem": "fhir", "sourceAcronym": "ADMIN-GENDER"}]}""");

    var completeTerms = List.of(
        new TerminologyExpansionClient.ExpandedTerm("http://hl7.org/fhir/administrative-gender/male", "male", "Male", "ADMIN-GENDER", List.of()),
        new TerminologyExpansionClient.ExpandedTerm("http://hl7.org/fhir/administrative-gender/female", "female", "Female", "ADMIN-GENDER", List.of()));

    for (boolean reverse : new boolean[]{false, true}) {
      java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
      var expander = TerminologyExpansionClient.custom(rules -> {
        calls.incrementAndGet();
        return new TerminologyExpansionClient.ExpansionResult(
            TerminologyExpansionClient.Status.COMPLETE, 2, completeTerms);
      });
      var rebuildExtractor = new TemplateInstanceContentExtractor(extractionUtils, expander);

      PossibleValues pvOne;
      PossibleValues pvTwo;
      PossibleValues pvNone;
      if (!reverse) {
        pvOne = rebuildExtractor.extractPossibleValues(withOneLiteral, requestContext, true);
        pvTwo = rebuildExtractor.extractPossibleValues(withTwoLiterals, requestContext, true);
        pvNone = rebuildExtractor.extractPossibleValues(withNoLiterals, requestContext, true);
      } else {
        pvNone = rebuildExtractor.extractPossibleValues(withNoLiterals, requestContext, true);
        pvTwo = rebuildExtractor.extractPossibleValues(withTwoLiterals, requestContext, true);
        pvOne = rebuildExtractor.extractPossibleValues(withOneLiteral, requestContext, true);
      }

      assertEquals(1, calls.get(), "terminology expansion itself is still cached across identical operands");
      assertEquals(3, pvOne.valueCount());
      assertEquals(Set.of("Male", "Female", "Not Specified"), pvOne.valueLabels());
      assertEquals(Set.of("ontology", "enumerated"), pvOne.ruleKinds());

      assertEquals(4, pvTwo.valueCount());
      assertEquals(Set.of("Male", "Female", "Declined", "Unknown"), pvTwo.valueLabels());
      assertEquals(Set.of("ontology", "enumerated"), pvTwo.ruleKinds());

      assertEquals(2, pvNone.valueCount());
      assertEquals(Set.of("Male", "Female"), pvNone.valueLabels());
      assertEquals(Set.of("ontology"), pvNone.ruleKinds());
    }

    // Over-cap caching also merges each artifact's own literals independently.
    java.util.concurrent.atomic.AtomicInteger overCapCalls = new java.util.concurrent.atomic.AtomicInteger();
    var overCapExpander = TerminologyExpansionClient.custom(rules -> {
      overCapCalls.incrementAndGet();
      return TerminologyExpansionClient.ExpansionResult.overCap(5000);
    });
    var overCapExtractor = new TemplateInstanceContentExtractor(extractionUtils, overCapExpander);
    PossibleValues overOne = overCapExtractor.extractPossibleValues(withOneLiteral, requestContext, true);
    PossibleValues overNone = overCapExtractor.extractPossibleValues(withNoLiterals, requestContext, true);
    assertEquals(1, overCapCalls.get());
    assertEquals(5001, overOne.valueCount());
    assertEquals(Set.of("Not Specified"), overOne.valueLabels());
    assertEquals(5000, overNone.valueCount());
    assertEquals(Set.of(), overNone.valueLabels());
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "  ", "http://${CEDAR_TERMINOLOGY_SERVER_HOST}:0/", "http://127.0.0.1:0/", "not a uri"})
  void terminologyExpansionClientDisablesGracefullyForUnconfiguredBaseUrls(String base) throws Exception {
    org.metadatacenter.config.CedarConfig config = mock(org.metadatacenter.config.CedarConfig.class,
        org.mockito.Mockito.RETURNS_DEEP_STUBS);
    when(config.getServers().getTerminology().getBase()).thenReturn(base);
    TerminologyExpansionClient client = TerminologyExpansionClient.forConfig(config);
    ObjectNode rules = (ObjectNode) MAPPER.readTree("{\"values\":[{\"type\":\"ontology\",\"sourceAcronym\":\"HP\"}]}");
    assertEquals(TerminologyExpansionClient.Status.UNAVAILABLE, client.expand(rules).status());
  }

  /**
   * The graph and the artifact server can disagree — most often while a deletion is in flight, and
   * the permission consumer reaches an artifact between the two deletes. The artifact's name, path
   * and permissions all come from the graph and are still worth indexing, so a missing body must
   * cost the content and nothing more. Failing here used to abandon the whole index write, and with
   * it the permission update for every artifact behind this one in the same event.
   */
  @Test
  void aTemplateAbsentFromTheArtifactServerIsIndexedWithoutItsContent() throws Exception {
    when(extractionUtils.getArtifactById(TEMPLATE_ID, CedarResourceType.TEMPLATE, requestContext))
        .thenReturn(Optional.empty());

    assertEquals(new TemplateInstanceContentExtractor.SchemaContent(List.of(), null), extractor.generateSchemaContent(
        resource(CedarResourceType.TEMPLATE, TEMPLATE_ID), requestContext, false));
  }

  @Test
  void anInstanceAbsentFromTheArtifactServerIsIndexedWithoutItsContent() throws Exception {
    when(extractionUtils.getArtifactById(INSTANCE_ID, CedarResourceType.INSTANCE, requestContext))
        .thenReturn(Optional.empty());

    assertEquals(List.of(), generateInstanceFields(false));
  }

  /** The instance survives its template. Its values cannot be named, but it stays indexed. */
  @Test
  void anInstanceWhoseTemplateIsAbsentIsIndexedWithoutItsContent() throws Exception {
    ObjectNode instance = MAPPER.createObjectNode();
    instance.put("schema:isBasedOn", TEMPLATE_ID);
    when(extractionUtils.getArtifactById(INSTANCE_ID, CedarResourceType.INSTANCE, requestContext))
        .thenReturn(Optional.of(instance));
    when(extractionUtils.getArtifactById(TEMPLATE_ID, CedarResourceType.TEMPLATE, requestContext))
        .thenReturn(Optional.empty());

    assertEquals(List.of(), generateInstanceFields(false));
  }

  @Test
  void aFieldAbsentFromTheArtifactServerIsIndexedWithoutItsContent() throws Exception {
    when(extractionUtils.getArtifactById("field-1", CedarResourceType.FIELD, requestContext))
        .thenReturn(Optional.empty());

    assertEquals(new TemplateInstanceContentExtractor.SchemaContent(List.of(), null), extractor.generateSchemaContent(
        resource(CedarResourceType.FIELD, "field-1"), requestContext, false));
  }

  @Test
  void rebuildingAConstraintRequiresTheRightDocumentAndDistinguishesOutages() throws Exception {
    String id = "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000001";
    var definition = MAPPER.createObjectNode().put("@id", id)
        .put("@type", "https://schema.metadatacenter.org/core/ValueConstraint");
    var outage = new CedarProcessingException("artifact store offline");
    when(extractionUtils.getArtifactById(id, CedarResourceType.VALUE_CONSTRAINT, requestContext))
        .thenReturn(Optional.empty())
        .thenReturn(Optional.of(definition.deepCopy().put("@id", id + "2")))
        .thenReturn(Optional.of(definition.deepCopy().put("@type", "TemplateField")))
        .thenThrow(outage)
        .thenReturn(Optional.of(definition));

    assertThrows(ArtifactContentMissingException.class, () -> extractor.storedConstraint(id, requestContext, true));
    for (int i = 0; i < 2; i++) {
      var mismatch = assertThrows(CedarProcessingException.class,
          () -> extractor.storedConstraint(id, requestContext, true));
      assertEquals(CedarProcessingException.class, mismatch.getClass());
    }
    assertEquals(outage, assertThrows(CedarProcessingException.class, () -> extractor.storedConstraint(id, requestContext, true)));
    extractor.storedConstraint(id, requestContext, true);
  }

  /**
   * A rebuild of the index is the exception: it leaves an artifact without a document out, rather than
   * recreate a search entry for an artifact nothing can read.
   */
  @ParameterizedTest
  @EnumSource(value = CedarResourceType.class, names = {"INSTANCE", "TEMPLATE", "ELEMENT", "FIELD"})
  void aRebuildIsToldWhenAnArtifactHasNoDocument(CedarResourceType type) throws Exception {
    when(extractionUtils.getArtifactById("artifact-1", type, requestContext)).thenReturn(Optional.empty());

    ArtifactContentMissingException error = assertThrows(ArtifactContentMissingException.class,
        () -> {
          if (type == CedarResourceType.INSTANCE) {
            extractor.generateInstanceContent(resource(type, "artifact-1"), requestContext, true);
          } else {
            extractor.generateSchemaContent(resource(type, "artifact-1"), requestContext, true);
          }
        });

    assertEquals("artifact-1", error.getArtifactId());
  }

  /** An instance whose template is gone still has its own document, so a rebuild keeps it. */
  @Test
  void aRebuildKeepsAnInstanceWhoseTemplateIsAbsent() throws Exception {
    ObjectNode instance = MAPPER.createObjectNode();
    instance.put("schema:isBasedOn", TEMPLATE_ID);
    when(extractionUtils.getArtifactById(INSTANCE_ID, CedarResourceType.INSTANCE, requestContext))
        .thenReturn(Optional.of(instance));
    when(extractionUtils.getArtifactById(TEMPLATE_ID, CedarResourceType.TEMPLATE, requestContext))
        .thenReturn(Optional.empty());

    assertEquals(List.of(), generateInstanceFields(true));
  }

  private List<InfoField> generateInstanceFields(boolean regeneration) throws CedarProcessingException {
    return extractor.generateInstanceContent(resource(CedarResourceType.INSTANCE, INSTANCE_ID), requestContext,
        regeneration).infoFields();
  }

  private void stubArtifacts(ObjectNode template, ObjectNode instance) throws CedarProcessingException {
    when(extractionUtils.getArtifactById(INSTANCE_ID, CedarResourceType.INSTANCE, requestContext)).thenReturn(Optional.of(instance));
    when(extractionUtils.getArtifactById(TEMPLATE_ID, CedarResourceType.TEMPLATE, requestContext)).thenReturn(Optional.of(template));
  }

  private static FileSystemResource resource(CedarResourceType type, String id) {
    FolderServerFolder resource = new FolderServerFolder();
    resource.setType(type);
    resource.setId(id);
    return resource;
  }

  private static ObjectNode basedOnInstance() {
    return MAPPER.createObjectNode().put("schema:isBasedOn", TEMPLATE_ID);
  }

  private static ObjectNode templateWith(String key, ObjectNode node) {
    return MAPPER.createObjectNode().set(key, node);
  }

  private static ObjectNode field(String id, String name, String prefLabel, boolean array, String... ontologyAcronyms) {
    ObjectNode field = MAPPER.createObjectNode();
    field.put("@id", id);
    field.put("@type", CedarResourceType.FIELD.getAtType());
    field.putObject("_ui").put("inputType", "textfield");
    if (name != null) {
      field.put("schema:name", name);
    }
    if (prefLabel != null) {
      field.put("skos:prefLabel", prefLabel);
    }
    ArrayNode ontologies = field.putObject("_valueConstraints").putArray("ontologies");
    for (String acronym : ontologyAcronyms) {
      ontologies.addObject().put("acronym", acronym);
    }
    return array ? MAPPER.createObjectNode().set("items", field) : field;
  }

  private static ObjectNode element(String id, String name, boolean array) {
    ObjectNode element = MAPPER.createObjectNode();
    element.put("@id", id);
    element.put("@type", CedarResourceType.ELEMENT.getAtType());
    element.put("schema:name", name);
    return array ? MAPPER.createObjectNode().set("items", element) : element;
  }
}
