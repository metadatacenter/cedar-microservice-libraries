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
            2),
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
            2),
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
            null), read("""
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
            1), read("""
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
          {"type": "class", "sourceAcronym": "LOCAL",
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
  }

  @Test
  void withBranchRootsIndexesFallbackRootWithUnknownCount() throws Exception {
    JsonNode rules = JsonMapper.STRICT_MAPPER.readTree("""
        {"values": [{"type": "branch", "sourceAcronym": "HP",
                     "termBaseIri": "http://purl.obolibrary.org/obo/HP_0000005",
                     "termBaseLabel": "Mode of inheritance"}]}""");
    PossibleValues fallback = ListedAnswers.withBranchRoots(rules, ListedAnswers.of(rules));
    assertNotNull(fallback);
    assertNull(fallback.valueCount());
    assertEquals(Set.of("Mode of inheritance"), fallback.valueLabels());
    assertEquals(Set.of("http://purl.obolibrary.org/obo/HP_0000005"), fallback.valueConcepts());
    assertEquals(Set.of("HP_0000005", "HP:0000005"), fallback.valueCodes());
  }

  @Test
  void detectsLocalOnlyVsExpandableRules() throws Exception {
    JsonNode pureLocal = JsonMapper.STRICT_MAPPER.readTree("""
        {"values": [{"type": "class", "sourceAcronym": "LOCAL",
                     "termIri": "https://terminology.metadatacenter.org/local/cadsr-cde-1/codes/Yes",
                     "termLabel": "Yes"}]}""");
    assertFalse(ListedAnswers.hasIntensionalOperands(pureLocal));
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
      "{\"values\": [{\"type\": \"class\", \"termIri\": \" \"}, {\"termIri\": \"urn:x\", \"termLabel\": \"Hidden\"}]}",
      "{\"branches\": [{\"uri\": \"https://example.org/b\", \"name\": \"Branch\"}],"
          + " \"valueSets\": [{\"uri\": \"https://example.org/v\", \"name\": \"Set\"}]}",
      "{\"values\": [{\"type\": \"ontology\", \"sourceAcronym\": \"DOID\"},"
          + " {\"type\": \"reference\", \"id\": \"https://example.org/value-constraints/1\", \"version\": \"1.0.0\","
          + "  \"resolved\": {\"values\": [{\"type\": \"class\", \"termLabel\": \"Hidden\"}]}},"
          + " {\"type\": \"intersection\", \"of\": [{\"type\": \"class\", \"termLabel\": \"Hidden\"}]}]}"})
  void rulesThatListNoAnswerGiveNone(String rules) throws Exception {
    assertNull(read(rules));
  }

  private static PossibleValues read(String rules) throws Exception {
    JsonNode parsed = JsonMapper.STRICT_MAPPER.readTree(rules);
    return ListedAnswers.of(parsed);
  }
}
