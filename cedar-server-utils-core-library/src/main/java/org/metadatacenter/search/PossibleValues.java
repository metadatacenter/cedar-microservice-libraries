package org.metadatacenter.search;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.jspecify.annotations.Nullable;

import java.util.Set;

/**
 * The answers a value constraint or a field admits, as its search document records them.
 *
 * <p>A document indexed before a property existed lacks it, and reads back with an empty set or a null in its
 * place. A property this class does not know is ignored, so an older reader can read a newer document.
 *
 * @param valueLabels     the preferred and display labels of each answer
 * @param valueConcepts   the raw identifier (IRI or URN) of each answer that has one
 * @param valueCodes      bare codes, notations and CURIEs extracted from answers and terminology releases
 * @param valueSynonyms   alternate labels and terminology synonyms, searched at lower rank than {@code valueLabels}
 * @param valueCount      exact count of distinct admitted answers when known, or null when it is not: an
 *                        intensional constraint the terminology server could not expand, or one whose size it
 *                        reported only as capped
 * @param termSources     the vocabulary acronyms (NCIT, HP, LOINC) the rules cite, whether or not they were expanded
 * @param sourceSystems   the terminology source systems (bioportal, fhir) the rules draw from
 * @param ruleKinds       the shapes of the rules: enumerated, branch, ontology, value-set, reference, intersection
 * @param answersExpanded true when the recorded answers are every answer the rules admit, false when the rules
 *                        admit answers that were not expanded, and null when the rules admit none
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record PossibleValues(
    Set<String> valueLabels,
    Set<String> valueConcepts,
    @JsonInclude(JsonInclude.Include.NON_EMPTY) Set<String> valueCodes,
    @JsonInclude(JsonInclude.Include.NON_EMPTY) Set<String> valueSynonyms,
    @Nullable Integer valueCount,
    @JsonInclude(JsonInclude.Include.NON_EMPTY) Set<String> termSources,
    @JsonInclude(JsonInclude.Include.NON_EMPTY) Set<String> sourceSystems,
    @JsonInclude(JsonInclude.Include.NON_EMPTY) Set<String> ruleKinds,
    @Nullable Boolean answersExpanded) {

  public static final String RULE_ENUMERATED = "enumerated";
  public static final String RULE_BRANCH = "branch";
  public static final String RULE_ONTOLOGY = "ontology";
  public static final String RULE_VALUE_SET = "value-set";
  public static final String RULE_REFERENCE = "reference";
  public static final String RULE_INTERSECTION = "intersection";

  /** Every rule kind a document may record. */
  public static final Set<String> RULE_KINDS = Set.of(RULE_ENUMERATED, RULE_BRANCH, RULE_ONTOLOGY, RULE_VALUE_SET,
      RULE_REFERENCE, RULE_INTERSECTION);

  @JsonCreator
  public PossibleValues {
    valueLabels = valueLabels == null ? Set.of() : valueLabels;
    valueConcepts = valueConcepts == null ? Set.of() : valueConcepts;
    valueCodes = valueCodes == null ? Set.of() : valueCodes;
    valueSynonyms = valueSynonyms == null ? Set.of() : valueSynonyms;
    termSources = termSources == null ? Set.of() : termSources;
    sourceSystems = sourceSystems == null ? Set.of() : sourceSystems;
    ruleKinds = ruleKinds == null ? Set.of() : ruleKinds;
  }

  /** The answers alone, as a document recorded them before it recorded where they came from. */
  public PossibleValues(Set<String> valueLabels, Set<String> valueConcepts, Set<String> valueCodes,
                        Set<String> valueSynonyms, @Nullable Integer valueCount) {
    this(valueLabels, valueConcepts, valueCodes, valueSynonyms, valueCount, Set.of(), Set.of(), Set.of(), null);
  }

  public PossibleValues(Set<String> valueLabels, Set<String> valueConcepts) {
    this(valueLabels, valueConcepts, Set.of(), Set.of(), null);
  }
}
