package org.metadatacenter.server.search.extraction;

import com.fasterxml.jackson.databind.JsonNode;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.search.PossibleValues;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Reads the answers that {@code _valueConstraints} lists one by one, for search to match.
 *
 * <p>A value constraint lists an answer as a {@code class} operand of {@code values}. A field lists one as an
 * entry of {@code classes} or {@code literals}, or as such an operand when it copies a composed value constraint.
 * An answer the rules remove by its own identifier, in {@code exclude} or a {@code delete} action, is left out.
 *
 * <p>The members of a branch, an ontology, a referenced value constraint or an intersection are not read. They are
 * not stated in the artifact, so a search for an answer does not find an artifact that only admits it that way.
 */
final class ListedAnswers {

  private ListedAnswers() {}

  /** The listed answers, or null when the rules list none. */
  static @Nullable PossibleValues of(JsonNode rules) {
    Set<String> removed = new HashSet<>();
    for (JsonNode operand : rules.path("exclude")) {
      if (isClass(operand)) removed.add(operand.path("termIri").asText());
    }
    for (JsonNode action : rules.path("actions")) {
      if ("delete".equals(action.path("action").asText())) removed.add(action.path("termUri").asText());
    }

    Set<String> labels = new LinkedHashSet<>();
    Set<String> concepts = new LinkedHashSet<>();
    for (JsonNode operand : rules.path("values")) {
      if (isClass(operand) && !removed.contains(operand.path("termIri").asText())) {
        addText(labels, operand.path("termLabel"));
        addText(labels, operand.path("termDisplayLabel"));
        addConcept(concepts, operand.path("termIri"));
      }
    }
    for (JsonNode term : rules.path("classes")) {
      if (!removed.contains(term.path("uri").asText())) {
        addText(labels, term.path("prefLabel"));
        addText(labels, term.path("label"));
        addConcept(concepts, term.path("uri"));
      }
    }
    for (JsonNode literal : rules.path("literals")) {
      addText(labels, literal.path("label"));
    }
    return labels.isEmpty() && concepts.isEmpty() ? null : new PossibleValues(labels, concepts);
  }

  private static boolean isClass(JsonNode operand) {
    return "class".equals(operand.path("type").asText());
  }

  private static void addText(Set<String> labels, JsonNode label) {
    if (label.isTextual() && !label.textValue().isBlank()) labels.add(label.textValue());
  }

  /** A search percent-encodes the web addresses it is given, so an identifier that is one is recorded the same way. */
  private static void addConcept(Set<String> concepts, JsonNode iri) {
    if (!iri.isTextual() || iri.textValue().isBlank()) return;
    String identifier = iri.textValue();
    boolean webAddress = identifier.startsWith("http://") || identifier.startsWith("https://");
    concepts.add(webAddress ? URLEncoder.encode(identifier, StandardCharsets.UTF_8) : identifier);
  }
}
