package org.metadatacenter.server.search.extraction;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.metadatacenter.exception.CedarProcessingException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ValueSetsExtractorTest {

  private static final String NS = "https://cadsr.nci.nih.gov/metadata/CADSR-VS/";

  @TempDir
  Path tempDir;

  @Test
  void returnsSameInstance() {
    assertSame(ValueSetsExtractor.getInstance(), ValueSetsExtractor.getInstance());
  }

  @Test
  void firstProjectionLoadsOntologyAndSubsequentProjectionsUseTheSnapshot() throws Exception {
    Path file = writeYesNoOntology("Yes");
    ValueSetsExtractor extractor = new ValueSetsExtractor();
    var values = extractor.extractPossibleValues(Set.of(NS + "yes-no"), file.toString());
    assertEquals(Set.of("Yes", "Y"), values.getValueLabels());
    assertEquals(Set.of("C49488"), values.getValueConcepts());
    Files.delete(file);
    assertEquals(values, extractor.extractPossibleValues(Set.of(NS + "yes-no"), file.toString()));
  }

  @Test
  void unrelatedFieldsDoNotNeedTheCadsrOntology() throws Exception {
    ValueSetsExtractor extractor = new ValueSetsExtractor();
    assertTrue(extractor.extractPossibleValues(Set.of(), null).getValueLabels().isEmpty());
    assertTrue(extractor.extractPossibleValues(Set.of("https://example.org/another-valueset"), null)
        .getValueLabels().isEmpty());
  }

  @Test
  void missingOntologyRefusesProjectionAndCanRecoverWhenFileArrives() throws Exception {
    ValueSetsExtractor extractor = new ValueSetsExtractor();
    Path file = tempDir.resolve("yes-no.owl");
    assertThrows(CedarProcessingException.class,
        () -> extractor.extractPossibleValues(Set.of(NS + "yes-no"), null));
    assertThrows(CedarProcessingException.class,
        () -> extractor.extractPossibleValues(Set.of(NS + "yes-no"), file.toString()));
    writeYesNoOntology("Yes");
    assertEquals(Set.of("Yes", "Y"),
        extractor.extractPossibleValues(Set.of(NS + "yes-no"), file.toString()).getValueLabels());
  }

  @Test
  void explicitReloadUpdatesTheSnapshotAndFailedReloadPreservesIt() throws Exception {
    Path file = writeYesNoOntology("Yes");
    ValueSetsExtractor extractor = new ValueSetsExtractor();
    extractor.extractPossibleValues(Set.of(NS + "yes-no"), file.toString());
    writeYesNoOntology("Affirmative");
    extractor.loadValueSetsOntology(file.toString());
    assertEquals(Set.of("Affirmative", "Y"),
        extractor.extractPossibleValues(Set.of(NS + "yes-no"), file.toString()).getValueLabels());
    Files.delete(file);
    assertThrows(CedarProcessingException.class, () -> extractor.loadValueSetsOntology(file.toString()));
    assertThrows(CedarProcessingException.class, () -> extractor.extractPossibleValues(Set.of(NS + "yes-no"),
        tempDir.resolve("different.owl").toString()));
    assertEquals(Set.of("Affirmative", "Y"),
        extractor.extractPossibleValues(Set.of(NS + "yes-no"), file.toString()).getValueLabels());
  }

  private Path writeYesNoOntology(String label) throws Exception {
    return write("""
        <owl:Class rdf:about="yes">
          <rdfs:subClassOf rdf:resource="yes-no"/>
          <rdfs:label>%s</rdfs:label>
          <skos:notation>Y</skos:notation>
          <skos:relatedMatch rdf:resource="http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#C49488"/>
        </owl:Class>
        """.formatted(label));
  }

  private Path write(String body) throws Exception {
    return Files.writeString(tempDir.resolve("yes-no.owl"), """
        <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
          xml:base="%s" xmlns:owl="http://www.w3.org/2002/07/owl#"
          xmlns:rdfs="http://www.w3.org/2000/01/rdf-schema#"
          xmlns:terms="http://purl.org/dc/terms/" xmlns:schema="https://schema.org/"
          xmlns:skos="http://www.w3.org/2004/02/skos/core#">%s</rdf:RDF>
        """.formatted(NS, body));
  }

  @Test
  void loadsDirectHierarchyAndEverySupportedAnnotationFromARealOntology() throws Exception {
    Path path = write("""
        <owl:Class rdf:about="base"/>
        <owl:Class rdf:about="child">
          <rdfs:subClassOf rdf:resource="base"/>
          <terms:identifier>VS-17</terms:identifier>
          <terms:hasVersion>4.2</terms:hasVersion>
          <skos:notation>VS17</skos:notation>
          <skos:relatedMatch rdf:resource="https://terminology.example/value-set/17"/>
          <rdfs:comment>A curated value set</rdfs:comment>
          <rdfs:label>Value set 17</rdfs:label>
          <schema:startTime>2024-01-01</schema:startTime>
          <schema:endTime>2025-01-01</schema:endTime>
        </owl:Class>
        """);
    var extractor = new ValueSetsExtractor();
    extractor.loadValueSetsOntology(path.toString());
    assertEquals(Set.of(NS + "child"), extractor.getSubClassURIs(NS + "base"));
    Map<ValueSetsExtractor.Annotation, String> expected = Map.of(
        ValueSetsExtractor.Annotation.IDENTIFIER, "VS-17",
        ValueSetsExtractor.Annotation.VERSION, "4.2",
        ValueSetsExtractor.Annotation.NOTATION, "VS17",
        ValueSetsExtractor.Annotation.RELATED_MATCH, "https://terminology.example/value-set/17",
        ValueSetsExtractor.Annotation.COMMENT, "A curated value set",
        ValueSetsExtractor.Annotation.LABEL, "Value set 17",
        ValueSetsExtractor.Annotation.START_TIME, "2024-01-01",
        ValueSetsExtractor.Annotation.END_TIME, "2025-01-01");
    expected.forEach((key, value) -> assertEquals(value, extractor.getAnnotation(NS + "child", key).orElseThrow()));
    assertThrows(UnsupportedOperationException.class, () -> extractor.getBaseClassURIs().clear());
    assertThrows(UnsupportedOperationException.class, () -> extractor.getSubClassURIs(NS + "base").add("bad"));
  }

  @Test
  void ignoresSpacesAroundIdentifiers() throws Exception {
    Path path = write("""
        <owl:Class rdf:about=" yes ">
          <rdfs:subClassOf rdf:resource="yes-no "/>
          <rdfs:label>Yes</rdfs:label>
          <skos:relatedMatch rdf:resource="http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#C153820 "/>
        </owl:Class>
        """);
    var values = new ValueSetsExtractor().extractPossibleValues(Set.of(NS + "yes-no"), path.toString());
    assertEquals(Set.of("Yes"), values.getValueLabels());
    assertEquals(Set.of("C153820"), values.getValueConcepts());
  }

  @Test
  void preservesImplicitClassesAndIgnoresAnonymousRelationshipsAndSelfLinks() throws Exception {
    Path path = write("""
        <rdf:Description rdf:about="implicit">
          <rdfs:subClassOf rdf:resource="parent"/>
          <rdfs:subClassOf rdf:resource="implicit"/>
          <rdfs:subClassOf><owl:Class><owl:intersectionOf rdf:parseType="Collection">
            <owl:Class rdf:about="other"/>
          </owl:intersectionOf></owl:Class></rdfs:subClassOf>
          <rdfs:label>A &amp; B</rdfs:label>
        </rdf:Description>
        <owl:Class><rdfs:subClassOf rdf:resource="parent"/></owl:Class>
        """);
    var extractor = new ValueSetsExtractor();
    extractor.loadValueSetsOntology(path.toString());
    assertEquals(Set.of(NS + "parent"), extractor.getBaseClassURIs());
    assertEquals(Set.of(NS + "implicit"), extractor.getSubClassURIs(NS + "parent"));
    assertEquals("A & B", extractor.getAnnotation(NS + "implicit", ValueSetsExtractor.Annotation.LABEL).orElseThrow());
  }

  @ParameterizedTest
  @ValueSource(strings = {"<broken>", "<another/>", "<owl:Class rdf:about='unrelated'/>",
      "<owl:Class rdf:about='x'><rdfs:label>&undefined;</rdfs:label></owl:Class>"})
  void invalidCatalogDoesNotReplaceThePreviousSnapshot(String body) throws Exception {
    var extractor = new ValueSetsExtractor();
    var file = writeYesNoOntology("Yes");
    extractor.loadValueSetsOntology(file.toString());
    if (body.equals("<another/>")) Files.writeString(file, body);
    else write(body);
    assertThrows(CedarProcessingException.class, () -> extractor.loadValueSetsOntology(file.toString()));
    assertEquals(Set.of("Yes", "Y"),
        extractor.extractPossibleValues(Set.of(NS + "yes-no"), file.toString()).getValueLabels());
  }
}
