package org.metadatacenter.server.search.extraction;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.metadatacenter.search.PossibleValues;
import org.metadatacenter.util.json.JsonMapper;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Which answers search reads from the rules of a value constraint and of a field. */
class ListedAnswersTest {

  @Test
  void aValueConstraintGivesTheLabelsAndIdentifiersOfItsClasses() throws Exception {
    assertEquals(new PossibleValues(Set.of("Former Smoker", "Used to smoke", "Never Smoker"),
            Set.of("http%3A%2F%2Fexample.org%2Fterms%23former", "urn:cadsr:never")),
        read("""
            {"datatype": "iri", "values": [
              {"type": "class", "sourceAcronym": "NCIT", "termIri": "http://example.org/terms#former",
               "termType": "class", "termLabel": "Former Smoker", "termDisplayLabel": "Used to smoke"},
              {"type": "class", "sourceAcronym": "CADSR", "termIri": "urn:cadsr:never", "termType": "value",
               "termLabel": "Never Smoker"}]}"""));
  }

  @Test
  void aFieldGivesItsClassesAndLiterals() throws Exception {
    assertEquals(new PossibleValues(Set.of("Male", "M", "Unknown"), Set.of("https%3A%2F%2Fexample.org%2Fmale")),
        read("""
            {"requiredValue": false, "literals": [{"label": "Unknown", "selectedByDefault": true}],
             "classes": [{"uri": "https://example.org/male", "prefLabel": "Male", "label": "M", "type": "Value",
                          "source": "CADSR-VS"}]}"""));
  }

  /** An answer removed by its own identifier is no answer. One removed through a branch still reads as listed. */
  @Test
  void anAnswerTheRulesRemoveIsLeftOut() throws Exception {
    assertEquals(new PossibleValues(Set.of("Never Smoker"), Set.of("https%3A%2F%2Fexample.org%2Fnever")), read("""
        {"values": [
          {"type": "class", "termIri": "https://example.org/former", "termLabel": "Former Smoker"},
          {"type": "class", "termIri": "https://example.org/never", "termLabel": "Never Smoker"}],
         "exclude": [{"type": "class", "termIri": "https://example.org/former", "termLabel": "Former Smoker"},
                     {"type": "branch", "termBaseIri": "https://example.org/never", "termBaseLabel": "Never"}]}"""));
    assertEquals(new PossibleValues(Set.of("Female"), Set.of("https%3A%2F%2Fexample.org%2Ffemale")), read("""
        {"classes": [{"uri": "https://example.org/male", "prefLabel": "Male", "label": "Male"},
                     {"uri": "https://example.org/female", "prefLabel": "Female", "label": "Female"}],
         "actions": [{"action": "delete", "termUri": "https://example.org/male"},
                     {"action": "move", "to": 0, "termUri": "https://example.org/female"}]}"""));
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
