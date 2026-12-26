package org.metadatacenter.search;

import java.util.Set;

/**
 * The answers a value constraint or a field lists one by one, as its search document records them.
 *
 * @param valueLabels   the text of each answer
 * @param valueConcepts the identifier of each answer that has one, percent-encoded where it is a web address,
 *                      because a search encodes the web addresses it is given
 */
public record PossibleValues(Set<String> valueLabels, Set<String> valueConcepts) {}
