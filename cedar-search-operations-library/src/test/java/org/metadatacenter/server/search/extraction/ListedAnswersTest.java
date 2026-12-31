package org.metadatacenter.server.search.extraction;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.metadatacenter.search.PossibleValues;
import org.metadatacenter.util.json.JsonMapper;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which answers search reads from the rules of a value constraint and of a field. */
class ListedAnswersTest {

  @Test
  void aValueConstraintGivesRawIdentifiersExtractedCodesAndDistinctCount() throws Exception {
    assertEquals(new PossibleValues(
            Set.of("Former Smoker", "Used to smoke", "Never Smoker"),
            Set.of("http://example.org/terms#former", "urn:cadsr:never"),
            Set.of("former", "NCIT:former"),
            Set.of(),
            2,
            Set.of("NCIT", "CADSR"),
            Set.of(),
            Set.of("enumerated"),
            true),
        read("""
            {"datatype": "iri", "values": [
              {"type": "class", "sourceAcronym": "NCIT", "termIri": "http://example.org/terms#former",
               "termType": "class", "termLabel": "Former Smoker", "termDisplayLabel": "Used to smoke"},
              {"type": "class", "sourceAcronym": "CADSR", "termIri": "urn:cadsr:never", "termType": "value",
               "termLabel": "Never Smoker"}]}"""));
  }

  @Test
  void aFieldGivesItsClassesAndLiteralsWithDistinctCount() throws Exception {
    assertEquals(new PossibleValues(
            Set.of("Male", "M", "Unknown"),
            Set.of("https://example.org/male"),
            Set.of("male"),
            Set.of(),
            2,
            Set.of("CADSR-VS"),
            Set.of(),
            Set.of("enumerated"),
            true),
        read("""
            {"requiredValue": false, "literals": [{"label": "Unknown", "selectedByDefault": true}],
             "classes": [{"uri": "https://example.org/male", "prefLabel": "Male", "label": "M", "type": "Value",
                          "source": "CADSR-VS"}]}"""));
  }

  /** An answer removed by its own identifier is no answer. One removed through a branch leaves count unknown. */
  @Test
  void anAnswerTheRulesRemoveIsLeftOut() throws Exception {
    assertEquals(new PossibleValues(
            Set.of("Never Smoker"),
            Set.of("https://example.org/never"),
            Set.of("never"),
            Set.of(),
            null,
            Set.of(),
            Set.of(),
            Set.of("enumerated"),
            false), read("""
        {"values": [
          {"type": "class", "termIri": "https://example.org/former", "termLabel": "Former Smoker"},
          {"type": "class", "termIri": "https://example.org/never", "termLabel": "Never Smoker"}],
         "exclude": [{"type": "class", "termIri": "https://example.org/former", "termLabel": "Former Smoker"},
                     {"type": "branch", "termBaseIri": "https://example.org/never", "termBaseLabel": "Never"}]}"""));
    assertEquals(new PossibleValues(
            Set.of("Female"),
            Set.of("https://example.org/female"),
            Set.of("female"),
            Set.of(),
            1,
            Set.of(),
            Set.of(),
            Set.of("enumerated"),
            true), read("""
        {"classes": [{"uri": "https://example.org/male", "prefLabel": "Male", "label": "Male"},
                     {"uri": "https://example.org/female", "prefLabel": "Female", "label": "Female"}],
         "actions": [{"action": "delete", "termUri": "https://example.org/male"},
                     {"action": "move", "to": 0, "termUri": "https://example.org/female"}]}"""));
  }

  @Test
  void extractsOboCuriesNcitLoincAndDecodedPercentEncodedCodesWithoutDoubleEncoding() throws Exception {
    PossibleValues values = read("""
        {"datatype": "iri", "values": [
          {"type": "class", "sourceAcronym": "HP", "termIri": "http://purl.obolibrary.org/obo/HP_0000006",
           "termLabel": "Autosomal dominant inheritance"},
          {"type": "class", "sourceAcronym": "NCIT", "termIri": "http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#C80134",
           "termLabel": "Current Every Day Smoker"},
          {"type": "class", "sourceAcronym": "LOINC", "termIri": "http://loinc.org/LP29684-5",
           "termLabel": "Positive"},
          {"type": "class", "sourceAcronym": "caDSR",
           "termIri": "https://terminology.metadatacenter.org/local/cadsr-cde-1/codes/0.2%20to%202%20mm%20by%20H%26E",
           "termLabel": "0.2 to 2 mm by H&E"}]}""");
    assertNotNull(values);
    assertEquals(4, values.valueCount());
    assertTrue(values.valueConcepts().contains(
        "https://terminology.metadatacenter.org/local/cadsr-cde-1/codes/0.2%20to%202%20mm%20by%20H%26E"));
    assertTrue(values.valueCodes().containsAll(Set.of(
        "HP_0000006", "HP:0000006", "C80134", "NCIT:C80134", "LP29684-5", "LOINC:LP29684-5", "0.2 to 2 mm by H&E")));
  }

  @Test
  void mergesExpandedTermsWithSynonymsOverridesAndLiterals() throws Exception {
    JsonNode rules = JsonMapper.STRICT_MAPPER.readTree("""
        {"values": [
          {"type": "class", "sourceAcronym": "HP", "termIri": "http://purl.obolibrary.org/obo/HP_0000003",
           "termLabel": "Multicystic kidney dysplasia", "termDisplayLabel": "Custom Kidney Label"}],
         "literals": [{"label": "Not Assessed"}]}""");
    PossibleValues merged = ListedAnswers.mergeExpanded(rules, List.of(
        new TerminologyExpansionClient.ExpandedTerm(
            "http://purl.obolibrary.org/obo/HP_0000003", "HP:0000003", "Multicystic kidney dysplasia", "HP",
            List.of("MCDK", "Multicystic renal dysplasia", "Multicystic kidney dysplasia"))), 1);
    assertNotNull(merged);
    assertEquals(2, merged.valueCount());
    assertTrue(merged.valueLabels().containsAll(Set.of("Multicystic kidney dysplasia", "Custom Kidney Label", "Not Assessed")));
    assertTrue(merged.valueCodes().containsAll(Set.of("HP:0000003", "HP_0000003")));
    assertEquals(Set.of("MCDK", "Multicystic renal dysplasia"), merged.valueSynonyms());
    assertEquals(Boolean.TRUE, merged.answersExpanded());
    assertEquals(Set.of("HP"), merged.termSources());
    assertEquals(Set.of("enumerated"), merged.ruleKinds());
  }

  @Test
  void withBranchRootsIndexesFallbackRootWithUnknownCount() throws Exception {
    JsonNode rules = JsonMapper.STRICT_MAPPER.readTree("""
        {"values": [{"type": "branch", "sourceAcronym": "HP",
                     "termBaseIri": "http://purl.obolibrary.org/obo/HP_0000005",
                     "termBaseLabel": "Mode of inheritance"}]}""");
    PossibleValues fallback = ListedAnswers.unexpanded(rules, rules, -1);
    assertNotNull(fallback);
    assertNull(fallback.valueCount());
    assertEquals(Boolean.FALSE, fallback.answersExpanded());
    assertEquals(Set.of("HP"), fallback.termSources());
    assertEquals(Set.of("branch"), fallback.ruleKinds());
    assertEquals(Set.of("Mode of inheritance"), fallback.valueLabels());
    assertEquals(Set.of("http://purl.obolibrary.org/obo/HP_0000005"), fallback.valueConcepts());
    assertEquals(Set.of("HP_0000005", "HP:0000005"), fallback.valueCodes());
  }

  @Test
  void detectsLocalOnlyVsExpandableRules() throws Exception {
    JsonNode pureLocal = JsonMapper.STRICT_MAPPER.readTree("""
        {"values": [{"type": "class", "sourceAcronym": "caDSR",
                     "termIri": "https://terminology.metadatacenter.org/local/cadsr-cde-1/codes/Yes",
                     "termType": "value", "termLabel": "Yes"}]}""");
    assertFalse(ListedAnswers.hasIntensionalOperands(pureLocal));
    assertFalse(ListedAnswers.hasNonLocalClassOperand(pureLocal));
    var dual = (com.fasterxml.jackson.databind.node.ObjectNode) pureLocal.at("/values/0");
    dual.put("sourceAcronym", "LOCAL").put("termType", "class");
    assertTrue(ListedAnswers.hasNonLocalClassOperand(pureLocal));
    dual.put("termType", "value");
    assertFalse(ListedAnswers.hasNonLocalClassOperand(pureLocal));

    JsonNode ncitClass = JsonMapper.STRICT_MAPPER.readTree("""
        {"values": [{"type": "class", "sourceAcronym": "NCIT",
                     "termIri": "http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#C80134",
                     "termLabel": "Smoker"}]}""");
    assertFalse(ListedAnswers.hasIntensionalOperands(ncitClass));
    assertTrue(ListedAnswers.hasNonLocalClassOperand(ncitClass));

    JsonNode ontologyRule = JsonMapper.STRICT_MAPPER.readTree("""
        {"values": [{"type": "ontology", "sourceAcronym": "ADMIN-GENDER"}]}""");
    assertTrue(ListedAnswers.hasIntensionalOperands(ontologyRule));
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "{}",
      "null",
      "{\"datatype\": \"xsd:string\", \"minLength\": 6, \"regex\": \"^SP-\"}",
      "{\"values\": [], \"classes\": [], \"literals\": []}",
      "{\"literals\": [{\"label\": \"  \"}, {}, {\"label\": 5}]}",
      "{\"values\": [{\"type\": \"class\", \"termIri\": \" \"}, {\"termIri\": \"urn:x\", \"termLabel\": \"Hidden\"}]}"})
  void rulesThatListNoAnswerGiveNone(String rules) throws Exception {
    assertNull(read(rules));
  }

  /**
   * A rule that admits answers without listing them still records its sources and kinds, so a whole ontology or a
   * legacy branch is found by its vocabulary even though none of its answers is recorded.
   */
  @Test
  void rulesThatListNoAnswerStillRecordTheirSourcesAndKinds() throws Exception {
    PossibleValues legacy = read("""
        {"branches": [{"source": "Human Phenotype Ontology (HP)", "acronym": "HP", "uri": "https://example.org/b",
                       "name": "Branch", "maxDepth": 0}],
         "valueSets": [{"uri": "https://example.org/v", "name": "Set", "vsCollection": "CADSR-VS"}],
         "ontologies": [{"acronym": "DOID", "name": "Disease Ontology", "uri": "https://example.org/doid",
                         "sourceSystem": "bioportal"}]}""");
    assertNotNull(legacy);
    assertEquals(Set.of(), legacy.valueLabels());
    assertEquals(Set.of(), legacy.valueConcepts());
    assertNull(legacy.valueCount());
    assertEquals(Set.of("HP", "CADSR-VS", "DOID"), legacy.termSources());
    assertEquals(Set.of("bioportal"), legacy.sourceSystems());
    assertEquals(Set.of("branch", "value-set", "ontology"), legacy.ruleKinds());
    assertEquals(Boolean.FALSE, legacy.answersExpanded());

    PossibleValues operands = read("""
        {"values": [{"type": "ontology", "sourceSystem": "bioportal", "sourceAcronym": "NCIT"},
          {"type": "reference", "id": "https://example.org/value-constraints/1", "version": "1.0.0",
           "resolved": {"values": [{"type": "branch", "sourceSystem": "fhir", "sourceAcronym": "LOINC",
                                    "termBaseIri": "http://loinc.org/LP1", "termBaseLabel": "Root"}],
                        "exclude": [{"type": "class", "sourceAcronym": "SNOMEDCT", "termIri": "http://snomed.info/id/1"}]}},
          {"type": "intersection", "of": [{"type": "ontology", "sourceAcronym": "HP"},
                                          {"type": "class", "sourceAcronym": "hp", "termLabel": "Hidden"}]}]}""");
    assertNotNull(operands);
    assertNull(operands.valueCount());
    assertEquals(Set.of("NCIT", "LOINC", "SNOMEDCT", "HP"), operands.termSources(),
        "a source cited in another case is recorded once");
    assertEquals(Set.of("bioportal", "fhir"), operands.sourceSystems());
    assertEquals(Set.of("ontology", "reference", "branch", "intersection", "enumerated"), operands.ruleKinds());
    assertEquals(Boolean.FALSE, operands.answersExpanded());
  }

  /** What a rule excludes cites a source but does not give the rule its shape. */
  @Test
  void anExcludedOperandAddsItsSourceButNotItsKind() throws Exception {
    PossibleValues values = read("""
        {"values": [{"type": "ontology", "sourceAcronym": "NCIT"}],
         "exclude": [{"type": "branch", "sourceAcronym": "NCIT", "sourceSystem": "bioportal",
                      "termBaseIri": "http://example.org/root", "termBaseLabel": "Root"},
                     {"type": "class", "sourceAcronym": "HP", "termIri": "http://example.org/hp"}]}""");
    assertNotNull(values);
    assertEquals(Set.of("ontology"), values.ruleKinds());
    assertEquals(Set.of("NCIT", "HP"), values.termSources());
    assertEquals(Set.of("bioportal"), values.sourceSystems());
  }

  /** A list that enumerates every answer is expanded; a list with no answer and no rule records nothing. */
  @Test
  void anEnumeratedListIsExpandedAndCountsItsAnswers() throws Exception {
    PossibleValues list = read("""
        {"values": [{"type": "class", "sourceSystem": "local", "sourceAcronym": "LOCAL",
                     "termIri": "https://terminology.metadatacenter.org/local/x/codes/Yes", "termLabel": "Yes"}],
         "literals": [{"label": "No"}]}""");
    assertNotNull(list);
    assertEquals(2, list.valueCount());
    assertEquals(Boolean.TRUE, list.answersExpanded());
    assertEquals(Set.of("enumerated"), list.ruleKinds());
    assertEquals(Set.of("LOCAL"), list.termSources());
    assertEquals(Set.of("local"), list.sourceSystems());
  }

  /**
   * An expansion too large to index keeps the exact size the terminology server reported, with the literals listed
   * besides, so a filter on the number of answers still finds it. A size the server itself capped stays unknown.
   */
  @Test
  void anUnexpandedRuleKeepsAnExactlyReportedSize() throws Exception {
    JsonNode rules = JsonMapper.STRICT_MAPPER.readTree("""
        {"values": [{"type": "ontology", "sourceSystem": "bioportal", "sourceAcronym": "NCIT"}],
         "literals": [{"label": "Not Assessed"}, {"label": "not assessed"}, {"label": "Unknown"}]}""");

    PossibleValues known = ListedAnswers.unexpanded(rules, rules, 175_000);
    assertNotNull(known);
    assertEquals(175_002, known.valueCount());
    assertEquals(Boolean.FALSE, known.answersExpanded());
    assertEquals(Set.of("NCIT"), known.termSources());
    assertEquals(Set.of("bioportal"), known.sourceSystems());
    assertEquals(Set.of("ontology", "enumerated"), known.ruleKinds());
    assertTrue(known.valueLabels().containsAll(Set.of("Not Assessed", "Unknown")));

    PossibleValues unknown = ListedAnswers.unexpanded(rules, null, -1);
    assertNotNull(unknown);
    assertNull(unknown.valueCount());
    assertEquals(Boolean.FALSE, unknown.answersExpanded());
    assertEquals(Set.of("NCIT"), unknown.termSources());
  }

  /** A whole-ontology rule with nothing listed still yields a document when the server cannot expand it. */
  @Test
  void aWholeOntologyRuleIsNeverLeftWithoutADocument() throws Exception {
    JsonNode rules = JsonMapper.STRICT_MAPPER.readTree("""
        {"values": [{"type": "ontology", "sourceSystem": "bioportal", "sourceAcronym": "NCIT"}]}""");

    PossibleValues fallback = ListedAnswers.unexpanded(rules, rules, -1);

    assertEquals(new PossibleValues(Set.of(), Set.of(), Set.of(), Set.of(), null, Set.of("NCIT"),
        Set.of("bioportal"), Set.of("ontology"), false), fallback);
  }

  /** The sources of a complete expansion include the acronym each expanded term carries. */
  @Test
  void aCompleteExpansionAddsTheSourcesOfItsTerms() throws Exception {
    JsonNode rules = JsonMapper.STRICT_MAPPER.readTree("""
        {"values": [{"type": "reference", "id": "https://example.org/value-constraints/1"}]}""");
    JsonNode resolved = JsonMapper.STRICT_MAPPER.readTree("""
        {"values": [{"type": "reference", "id": "https://example.org/value-constraints/1",
                     "resolved": {"values": [{"type": "ontology", "sourceAcronym": "ADMIN-GENDER"}]}}]}""");

    PossibleValues merged = ListedAnswers.mergeExpanded(rules, resolved, List.of(
        new TerminologyExpansionClient.ExpandedTerm("https://example.org/male", "male", "Male", "admin-gender",
            List.of()),
        new TerminologyExpansionClient.ExpandedTerm("http://snomed.info/id/248153007", "248153007", "Male",
            "SNOMEDCT", List.of())), 2);

    assertNotNull(merged);
    assertEquals(2, merged.valueCount());
    assertEquals(Boolean.TRUE, merged.answersExpanded());
    assertEquals(Set.of("ADMIN-GENDER", "SNOMEDCT"), merged.termSources());
    assertEquals(Set.of("reference", "ontology"), merged.ruleKinds());
  }

  /**
   * When complete expansion removes an explicitly listed class (via an excluded branch, ontology,
   * intersection, or reference), mergeExpanded must treat the expansion as authoritative and never
   * reintroduce the excluded term's IRI, labels, or codes — while keeping overrides for admitted IRIs
   * and independent literals.
   */
  @Test
  void completeExpansionNeverReintroducesExplicitClassesRemovedByExclusionsOrIntersections() throws Exception {
    JsonNode rules = JsonMapper.STRICT_MAPPER.readTree("""
        {"values": [
          {"type": "class", "sourceAcronym": "HP", "termIri": "http://purl.obolibrary.org/obo/HP_0000003",
           "termLabel": "Kept Phenotype", "termDisplayLabel": "Custom Kept Label"},
          {"type": "class", "sourceAcronym": "HP", "termIri": "http://purl.obolibrary.org/obo/HP_0000099",
           "termLabel": "Excluded Phenotype", "termDisplayLabel": "Should Not Appear"}],
         "exclude": [
          {"type": "branch", "sourceAcronym": "HP", "termBaseIri": "http://purl.obolibrary.org/obo/HP_0000090",
           "termBaseLabel": "Excluded Subtree"}],
         "literals": [{"label": "Not Assessed"}]}""");

    PossibleValues merged = ListedAnswers.mergeExpanded(rules, rules, List.of(
        new TerminologyExpansionClient.ExpandedTerm(
            "http://purl.obolibrary.org/obo/HP_0000003", "HP:0000003", "Kept Phenotype", "HP",
            List.of("Kept Alias"))), 1);

    assertNotNull(merged);
    assertEquals(2, merged.valueCount());
    assertEquals(Boolean.TRUE, merged.answersExpanded());
    assertEquals(Set.of("http://purl.obolibrary.org/obo/HP_0000003"), merged.valueConcepts());
    assertEquals(Set.of("Kept Phenotype", "Custom Kept Label", "Not Assessed"), merged.valueLabels());
    assertEquals(Set.of("HP_0000003", "HP:0000003"), merged.valueCodes());
    assertEquals(Set.of("Kept Alias"), merged.valueSynonyms());
    assertFalse(merged.valueConcepts().contains("http://purl.obolibrary.org/obo/HP_0000099"));
    assertFalse(merged.valueLabels().contains("Excluded Phenotype"));
    assertFalse(merged.valueLabels().contains("Should Not Appear"));
    assertFalse(merged.valueCodes().contains("HP:0000099"));
    assertFalse(merged.valueCodes().contains("HP_0000099"));

    // Empty authoritative expansion (all explicit classes excluded) retains only independent literals.
    PossibleValues onlyLiterals = ListedAnswers.mergeExpanded(rules, rules, List.of(), 0);
    assertNotNull(onlyLiterals);
    assertEquals(1, onlyLiterals.valueCount());
    assertEquals(Set.of("Not Assessed"), onlyLiterals.valueLabels());
    assertEquals(Set.of(), onlyLiterals.valueConcepts());
    assertEquals(Set.of(), onlyLiterals.valueCodes());
    assertEquals(Boolean.TRUE, onlyLiterals.answersExpanded());
  }

  @Test
  void stripsCodePrefixFromCadsrPathSegmentBeforeDecodingAndPreservesFullIri() throws Exception {
    PossibleValues values = read("""
        {"datatype": "iri", "values": [
          {"type": "class", "sourceAcronym": "caDSR", "termType": "value",
           "termIri": "https://repo.metadatacenter.org/cadsr/value-domains/2015149/meanings/2567890/code=Optimal",
           "termLabel": "IDEAL IMAGES"},
          {"type": "class", "sourceAcronym": "caDSR", "termType": "value",
           "termIri": "https://repo.metadatacenter.org/cadsr/value-domains/11041898/meanings/11041899/code=SG1",
           "termLabel": "SG1: All Patients"},
          {"type": "class", "sourceAcronym": "caDSR", "termType": "value",
           "termIri": "https://repo.metadatacenter.org/cadsr/value-domains/14905524/meanings/5612322/code=Not%20Reported",
           "termLabel": "Not Reported"},
          {"type": "class", "sourceAcronym": "caDSR", "termType": "value",
           "termIri": "https://repo.metadatacenter.org/cadsr/value-domains/100/meanings/101/code=A%2FB",
           "termLabel": "A over B"},
          {"type": "class", "sourceAcronym": "caDSR", "termType": "value",
           "termIri": "https://repo.metadatacenter.org/cadsr/value-domains/100/meanings/102/code=01",
           "termLabel": "Option One"},
          {"type": "class", "sourceAcronym": "caDSR", "termType": "value",
           "termIri": "https://repo.metadatacenter.org/cadsr/value-domains/100/meanings/103/code=.",
           "termLabel": "Period"},
          {"type": "class", "sourceAcronym": "caDSR", "termType": "value",
           "termIri": "https://repo.metadatacenter.org/cadsr/value-domains/100/meanings/104/code=A+B",
           "termLabel": "A Plus B"},
          {"type": "class", "sourceAcronym": "caDSR", "termType": "value",
           "termIri": "https://repo.metadatacenter.org/cadsr/value-domains/100/meanings/105/code=report.xml",
           "termLabel": "Report XML"},
          {"type": "class", "sourceAcronym": "caDSR", "termType": "value",
           "termIri": "https://repo.metadatacenter.org/cadsr/value-domains/100/meanings/106/code=",
           "termLabel": "Empty Code"},
          {"type": "class", "sourceAcronym": "caDSR", "termType": "value",
           "termIri": "https://repo.metadatacenter.org/cadsr/value-domains/100/meanings/107/code=%20",
           "termLabel": "Blank Code"}]}
        """);
    assertNotNull(values);
    assertEquals(10, values.valueCount());
    assertTrue(values.valueConcepts().contains(
        "https://repo.metadatacenter.org/cadsr/value-domains/2015149/meanings/2567890/code=Optimal"));
    assertEquals(Set.of("Optimal", "SG1", "Not Reported", "A/B", "01", ".", "A+B", "report.xml"),
        values.valueCodes());
  }

  private static PossibleValues read(String rules) throws Exception {
    JsonNode parsed = JsonMapper.STRICT_MAPPER.readTree(rules);
    return ListedAnswers.of(parsed);
  }
}
