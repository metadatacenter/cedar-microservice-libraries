package org.metadatacenter.server.search.extraction;

import com.fasterxml.jackson.databind.JsonNode;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.model.ModelNodeNames;
import org.metadatacenter.search.PossibleValues;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the answers that {@code _valueConstraints} lists one by one — and merges bounded terminology-server
 * expansions or branch-root fallbacks — into the {@link PossibleValues} payload indexed for search.
 *
 * <p>Identifiers are stored in raw (un-encoded) form so IRIs with percent-encoded spaces are never double-encoded,
 * and bare codes/notations/CURIEs are extracted into {@code valueCodes} for exact O(1) lookup.
 */
final class ListedAnswers {

  private static final Pattern OBO_UNDERSCORE = Pattern.compile("^([A-Za-z][A-Za-z0-9]{1,15})_([0-9][0-9A-Za-z-]*)$");
  private static final Pattern OBO_COLON = Pattern.compile("^([A-Za-z][A-Za-z0-9]{1,15}):([0-9][0-9A-Za-z-]*)$");
  private static final Pattern SHORT_ACRONYM = Pattern.compile("^[A-Za-z][A-Za-z0-9]{1,15}$");
  private static final Pattern COMPACT_CODE = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");
  private static final Set<String> NON_CURIE_SOURCES = Set.of("LOCAL", "CADSR", "FHIR");
  private static final Set<String> FILE_EXTENSIONS = Set.of(".owl", ".rdf", ".ttl", ".json", ".xml", ".html", ".htm");

  private ListedAnswers() {}

  /** The explicitly listed answers, or null when the rules list none. */
  static @Nullable PossibleValues of(JsonNode rules) {
    if (rules == null || !rules.isObject()) {
      return null;
    }
    Set<String> removed = removedIris(rules);
    Set<String> labels = new LinkedHashSet<>();
    Set<String> concepts = new LinkedHashSet<>();
    Set<String> codes = new LinkedHashSet<>();
    Set<String> distinctAnswers = new HashSet<>();

    for (JsonNode operand : rules.path("values")) {
      if (isClass(operand) && !removed.contains(operand.path("termIri").asText())) {
        boolean hasLabel = addText(labels, operand.path("termLabel"));
        boolean hasDisplay = addText(labels, operand.path("termDisplayLabel"));
        String iri = addConcept(concepts, operand.path("termIri"));
        String sourceAcronym = textOrNull(operand.path("sourceAcronym"));
        if (iri != null) {
          addCodesForConcept(codes, iri, sourceAcronym);
          distinctAnswers.add("iri:" + iri);
        } else if (hasLabel || hasDisplay) {
          String key = firstNonBlank(operand.path("termLabel"), operand.path("termDisplayLabel"));
          if (key != null) {
            distinctAnswers.add("lbl:" + key.toLowerCase(Locale.ROOT));
          }
        }
      }
    }
    for (JsonNode term : rules.path("classes")) {
      if (!removed.contains(term.path("uri").asText())) {
        boolean hasPref = addText(labels, term.path("prefLabel"));
        boolean hasLabel = addText(labels, term.path("label"));
        String iri = addConcept(concepts, term.path("uri"));
        String source = textOrNull(term.path("source"));
        if (iri != null) {
          addCodesForConcept(codes, iri, source);
          distinctAnswers.add("iri:" + iri);
        } else if (hasPref || hasLabel) {
          String key = firstNonBlank(term.path("prefLabel"), term.path("label"));
          if (key != null) {
            distinctAnswers.add("lbl:" + key.toLowerCase(Locale.ROOT));
          }
        }
      }
    }
    for (JsonNode literal : rules.path("literals")) {
      if (addText(labels, literal.path("label"))) {
        distinctAnswers.add("lit:" + literal.path("label").textValue().trim().toLowerCase(Locale.ROOT));
      }
    }
    if (labels.isEmpty() && concepts.isEmpty()) {
      return null;
    }
    Integer valueCount = hasIntensionalOperands(rules) || distinctAnswers.isEmpty() ? null : distinctAnswers.size();
    return new PossibleValues(labels, concepts, codes, Set.of(), valueCount);
  }

  /**
   * Merges a bounded terminology expansion with any explicit listed labels/literals from {@code rules},
   * recording synonyms and exact {@code valueCount}.
   */
  static @Nullable PossibleValues mergeExpanded(JsonNode rules,
                                                List<TerminologyExpansionClient.ExpandedTerm> expanded,
                                                int expandedTotal) {
    Set<String> labels = new LinkedHashSet<>();
    Set<String> concepts = new LinkedHashSet<>();
    Set<String> codes = new LinkedHashSet<>();
    Set<String> synonyms = new LinkedHashSet<>();

    PossibleValues listed = of(rules);
    if (listed != null) {
      labels.addAll(listed.valueLabels());
      concepts.addAll(listed.valueConcepts());
      codes.addAll(listed.valueCodes());
      synonyms.addAll(listed.valueSynonyms());
    }

    for (TerminologyExpansionClient.ExpandedTerm term : expanded) {
      if (term.display() != null && !term.display().isBlank()) {
        labels.add(term.display());
      }
      if (!term.iri().isBlank()) {
        concepts.add(term.iri());
        addCodesForConcept(codes, term.iri(), term.sourceAcronym());
      }
      if (term.code() != null && !term.code().isBlank()) {
        addExplicitCode(codes, term.code(), term.sourceAcronym());
      }
      for (String synonym : term.synonyms()) {
        if (!synonym.isBlank()) {
          synonyms.add(synonym);
        }
      }
    }
    synonyms.removeAll(labels);

    if (labels.isEmpty() && concepts.isEmpty() && codes.isEmpty() && synonyms.isEmpty()) {
      return null;
    }
    int literalCount = countDistinctLiterals(rules);
    int total = expandedTotal + literalCount;
    return new PossibleValues(labels, concepts, codes, synonyms, total > 0 ? total : null);
  }

  /**
   * Fallback when an intensional rule cannot be expanded (exceeds cap or terminology unavailable):
   * preserves any explicit listed answers plus branch root labels/IRIs, with {@code valueCount = null}.
   */
  static @Nullable PossibleValues withBranchRoots(JsonNode rules, @Nullable PossibleValues base) {
    Set<String> labels = new LinkedHashSet<>();
    Set<String> concepts = new LinkedHashSet<>();
    Set<String> codes = new LinkedHashSet<>();
    Set<String> synonyms = new LinkedHashSet<>();
    if (base != null) {
      labels.addAll(base.valueLabels());
      concepts.addAll(base.valueConcepts());
      codes.addAll(base.valueCodes());
      synonyms.addAll(base.valueSynonyms());
    }
    collectBranchRoots(rules, labels, concepts, codes);
    if (labels.isEmpty() && concepts.isEmpty() && codes.isEmpty() && synonyms.isEmpty()) {
      return null;
    }
    return new PossibleValues(labels, concepts, codes, synonyms, null);
  }

  /** Whether {@code rules} uses any intensional set expression (ontology, branch, reference, intersection or valueSet). */
  static boolean hasIntensionalOperands(JsonNode rules) {
    if (rules == null || !rules.isObject()) {
      return false;
    }
    if (nonEmptyArray(rules.path("ontologies")) || nonEmptyArray(rules.path("branches"))
        || nonEmptyArray(rules.path("valueSets"))) {
      return true;
    }
    return hasIntensionalInOperands(rules.path("values")) || hasIntensionalInOperands(rules.path("exclude"));
  }

  /**
   * Whether {@code rules} references at least one non-LOCAL coded class whose synonyms or notations may be held by
   * the local terminology server. Pure LOCAL (e.g. caDSR) lists return false so indexing makes zero HTTP calls.
   */
  static boolean hasNonLocalClassOperand(JsonNode rules) {
    if (rules == null || !rules.isObject()) {
      return false;
    }
    for (JsonNode operand : rules.path("values")) {
      if (isClass(operand)) {
        String sourceSystem = operand.path("sourceSystem").asText("");
        String acronym = operand.path("sourceAcronym").asText("");
        String iri = operand.path("termIri").asText("");
        if (!isLocalSource(sourceSystem, acronym, iri)) {
          return true;
        }
      }
    }
    for (JsonNode term : rules.path("classes")) {
      String sourceSystem = term.path("sourceSystem").asText("");
      String source = term.path("source").asText("");
      String uri = term.path("uri").asText("");
      if (!isLocalSource(sourceSystem, source, uri)) {
        return true;
      }
    }
    return false;
  }

  private static boolean isLocalSource(String sourceSystem, String acronym, String iri) {
    if ("local".equalsIgnoreCase(sourceSystem)) {
      return true;
    }
    if (acronym.isBlank() || "LOCAL".equalsIgnoreCase(acronym) || "CADSR-VS".equalsIgnoreCase(acronym)
        || "CADSR".equalsIgnoreCase(acronym)) {
      return true;
    }
    return iri.startsWith("https://terminology.metadatacenter.org/local/")
        || iri.startsWith("http://terminology.metadatacenter.org/local/")
        || iri.startsWith("urn:cadsr:");
  }

  private static boolean hasIntensionalInOperands(JsonNode operands) {
    if (!operands.isArray()) {
      return false;
    }
    for (JsonNode operand : operands) {
      String type = operand.path("type").asText("");
      if (ModelNodeNames.VALUE_CONSTRAINTS_OPERAND_ONTOLOGY.equals(type)
          || ModelNodeNames.VALUE_CONSTRAINTS_OPERAND_BRANCH.equals(type)
          || ModelNodeNames.VALUE_CONSTRAINTS_OPERAND_REFERENCE.equals(type)
          || ModelNodeNames.VALUE_CONSTRAINTS_OPERAND_INTERSECTION.equals(type)) {
        return true;
      }
    }
    return false;
  }

  private static boolean nonEmptyArray(JsonNode node) {
    return node.isArray() && !node.isEmpty();
  }

  private static void collectBranchRoots(JsonNode rules, Set<String> labels, Set<String> concepts, Set<String> codes) {
    if (rules == null || !rules.isObject()) {
      return;
    }
    collectBranchRootsFromOperands(rules.path("values"), labels, concepts, codes);
    for (JsonNode branch : rules.path("branches")) {
      addText(labels, branch.path("name"));
      String uri = addConcept(concepts, branch.path("uri"));
      if (uri != null) {
        addCodesForConcept(codes, uri, textOrNull(branch.path("acronym")));
      }
    }
  }

  private static void collectBranchRootsFromOperands(JsonNode operands, Set<String> labels, Set<String> concepts,
                                                     Set<String> codes) {
    if (!operands.isArray()) {
      return;
    }
    for (JsonNode operand : operands) {
      String type = operand.path("type").asText("");
      if (ModelNodeNames.VALUE_CONSTRAINTS_OPERAND_BRANCH.equals(type)) {
        addText(labels, operand.path("termBaseLabel"));
        String iri = addConcept(concepts, operand.path("termBaseIri"));
        if (iri != null) {
          addCodesForConcept(codes, iri, textOrNull(operand.path("sourceAcronym")));
        }
      } else if (ModelNodeNames.VALUE_CONSTRAINTS_OPERAND_INTERSECTION.equals(type)) {
        collectBranchRootsFromOperands(operand.path("of"), labels, concepts, codes);
      } else if (ModelNodeNames.VALUE_CONSTRAINTS_OPERAND_REFERENCE.equals(type)) {
        JsonNode resolved = operand.path("resolved");
        if (resolved.isObject()) {
          collectBranchRootsFromOperands(resolved.path("values"), labels, concepts, codes);
        }
      }
    }
  }

  private static int countDistinctLiterals(JsonNode rules) {
    Set<String> seen = new HashSet<>();
    for (JsonNode literal : rules.path("literals")) {
      JsonNode label = literal.path("label");
      if (label.isTextual() && !label.textValue().isBlank()) {
        seen.add(label.textValue().trim().toLowerCase(Locale.ROOT));
      }
    }
    return seen.size();
  }

  private static Set<String> removedIris(JsonNode rules) {
    Set<String> removed = new HashSet<>();
    for (JsonNode operand : rules.path("exclude")) {
      if (isClass(operand)) {
        removed.add(operand.path("termIri").asText());
      }
    }
    for (JsonNode action : rules.path("actions")) {
      if ("delete".equals(action.path("action").asText())) {
        removed.add(action.path("termUri").asText());
      }
    }
    return removed;
  }

  private static boolean isClass(JsonNode operand) {
    return ModelNodeNames.VALUE_CONSTRAINTS_OPERAND_CLASS.equals(operand.path("type").asText());
  }

  private static boolean addText(Set<String> labels, JsonNode label) {
    if (label.isTextual() && !label.textValue().isBlank()) {
      labels.add(label.textValue());
      return true;
    }
    return false;
  }

  private static @Nullable String firstNonBlank(JsonNode a, JsonNode b) {
    if (a.isTextual() && !a.textValue().isBlank()) {
      return a.textValue();
    }
    if (b.isTextual() && !b.textValue().isBlank()) {
      return b.textValue();
    }
    return null;
  }

  private static @Nullable String textOrNull(JsonNode node) {
    return node.isTextual() && !node.textValue().isBlank() ? node.textValue().trim() : null;
  }

  /** Records the raw identifier without double-encoding percent escapes. */
  private static @Nullable String addConcept(Set<String> concepts, JsonNode iri) {
    if (!iri.isTextual() || iri.textValue().isBlank()) {
      return null;
    }
    String identifier = iri.textValue();
    concepts.add(identifier);
    return identifier;
  }

  /** Extracts bare local codes and OBO/CURIE variants from an HTTP(S) concept IRI. */
  static void addCodesForConcept(Set<String> codes, String iri, @Nullable String sourceAcronym) {
    String localCode = extractLocalCode(iri);
    if (localCode == null || localCode.isBlank()) {
      return;
    }
    addExplicitCode(codes, localCode, sourceAcronym);
  }

  static void addExplicitCode(Set<String> codes, String code, @Nullable String sourceAcronym) {
    String trimmed = code.trim();
    if (trimmed.isEmpty()) {
      return;
    }
    codes.add(trimmed);
    Matcher oboUnderscore = OBO_UNDERSCORE.matcher(trimmed);
    if (oboUnderscore.matches()) {
      codes.add(oboUnderscore.group(1) + ":" + oboUnderscore.group(2));
      return;
    }
    Matcher oboColon = OBO_COLON.matcher(trimmed);
    if (oboColon.matches()) {
      codes.add(oboColon.group(1) + "_" + oboColon.group(2));
      return;
    }
    if (sourceAcronym != null && !trimmed.contains(":") && COMPACT_CODE.matcher(trimmed).matches()) {
      String upper = sourceAcronym.trim().toUpperCase(Locale.ROOT);
      if (SHORT_ACRONYM.matcher(upper).matches() && !NON_CURIE_SOURCES.contains(upper)) {
        codes.add(upper + ":" + trimmed);
      }
    }
  }

  private static @Nullable String extractLocalCode(String iri) {
    if (!(iri.startsWith("http://") || iri.startsWith("https://"))) {
      return null;
    }
    int hash = iri.lastIndexOf('#');
    if (hash >= 0 && hash + 1 < iri.length()) {
      return decodePercent(iri.substring(hash + 1));
    }
    int query = iri.indexOf('?');
    String withoutQuery = query >= 0 ? iri.substring(0, query) : iri;
    while (withoutQuery.endsWith("/")) {
      withoutQuery = withoutQuery.substring(0, withoutQuery.length() - 1);
    }
    int schemeEnd = withoutQuery.indexOf("://");
    int firstSlash = withoutQuery.indexOf('/', schemeEnd + 3);
    if (firstSlash < 0) {
      return null;
    }
    int lastSlash = withoutQuery.lastIndexOf('/');
    if (lastSlash < firstSlash || lastSlash + 1 >= withoutQuery.length()) {
      return null;
    }
    String segment = decodePercent(withoutQuery.substring(lastSlash + 1));
    String lower = segment.toLowerCase(Locale.ROOT);
    for (String ext : FILE_EXTENSIONS) {
      if (lower.endsWith(ext)) {
        return null;
      }
    }
    return segment;
  }

  /** Decodes percent-encoded URI segments while preserving literal '+' signs (unlike form decoding). */
  private static String decodePercent(String segment) {
    if (segment.indexOf('%') < 0) {
      return segment;
    }
    try {
      return URLDecoder.decode(segment.replace("+", "%2B"), StandardCharsets.UTF_8);
    } catch (IllegalArgumentException malformed) {
      return segment;
    }
  }
}
