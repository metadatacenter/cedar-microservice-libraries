package org.metadatacenter.search;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.jspecify.annotations.Nullable;

import java.util.Set;

/**
 * The answers a value constraint or a field admits, as its search document records them.
 *
 * @param valueLabels   the preferred and display labels of each answer
 * @param valueConcepts the raw identifier (IRI or URN) of each answer that has one
 * @param valueCodes    bare codes, notations and CURIEs extracted from answers and terminology releases
 * @param valueSynonyms alternate labels and terminology synonyms, searched at lower rank than {@code valueLabels}
 * @param valueCount    exact count of distinct admitted answers when bounded and known, or null for unexpanded
 *                      intensional constraints whose size is unknown or exceeds the indexing cap
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record PossibleValues(
    Set<String> valueLabels,
    Set<String> valueConcepts,
    @JsonInclude(JsonInclude.Include.NON_EMPTY) Set<String> valueCodes,
    @JsonInclude(JsonInclude.Include.NON_EMPTY) Set<String> valueSynonyms,
    @Nullable Integer valueCount) {

  public PossibleValues {
    valueLabels = valueLabels == null ? Set.of() : valueLabels;
    valueConcepts = valueConcepts == null ? Set.of() : valueConcepts;
    valueCodes = valueCodes == null ? Set.of() : valueCodes;
    valueSynonyms = valueSynonyms == null ? Set.of() : valueSynonyms;
  }

  public PossibleValues(Set<String> valueLabels, Set<String> valueConcepts) {
    this(valueLabels, valueConcepts, Set.of(), Set.of(), null);
  }
}
