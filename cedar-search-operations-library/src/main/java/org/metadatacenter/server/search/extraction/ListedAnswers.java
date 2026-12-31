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
 *
 * <p>Beside the answers it records where the rules draw them from and what shape the rules have: the vocabulary
 * acronyms they cite, their source systems and their rule kinds. These come from the rules alone, so a whole
 * ontology, or a branch too large to expand, is still found by its source even though none of its answers is
 * recorded. A rule cites a source from any of its operands, those it excludes among them; its kinds come only from
 * the operands that admit answers, since excluding a branch does not make a list of classes a branch rule.
 */
final class ListedAnswers {

  private static final Pattern OBO_UNDERSCORE = Pattern.compile("^([A-Za-z][A-Za-z0-9]{1,15})_([0-9][0-9A-Za-z-]*)$");
  private static final Pattern OBO_COLON = Pattern.compile("^([A-Za-z][A-Za-z0-9]{1,15}):([0-9][0-9A-Za-z-]*)$");
  private static final Pattern SHORT_ACRONYM = Pattern.compile("^[A-Za-z][A-Za-z0-9]{1,15}$");
  private static final Pattern COMPACT_CODE = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");
  private static final Set<String> NON_CURIE_SOURCES = Set.of("LOCAL", "CADSR");
  private static final Set<String> FILE_EXTENSIONS = Set.of(".owl", ".rdf", ".ttl", ".json", ".xml", ".html", ".htm");
  /** Deeper nesting than the extractor resolves is not read for sources and kinds either. */
  private static final int MAX_OPERAND_DEPTH = 32;

  private ListedAnswers() {}

  /**
   * The sources the rules cite and the shapes they have.
   *
   * @param termSources   vocabulary acronyms, each recorded once whatever its case
   * @param sourceSystems terminology source systems, each recorded once whatever its case
   * @param ruleKinds     the {@link PossibleValues#RULE_KINDS} the rules hold
   */
  record RuleFacts(Set<String> termSources, Set<String> sourceSystems, Set<String> ruleKinds) {
    static RuleFacts empty() {
      return new RuleFacts(new LinkedHashSet<>(), new LinkedHashSet<>(), new LinkedHashSet<>());
    }

    boolean isEmpty() {
      return termSources.isEmpty() && sourceSystems.isEmpty() && ruleKinds.isEmpty();
    }

    void addAll(RuleFacts other) {
      other.termSources.forEach(source -> addIgnoringCase(termSources, source));
      other.sourceSystems.forEach(system -> addIgnoringCase(sourceSystems, system));
      ruleKinds.addAll(other.ruleKinds);
    }
  }

  /** Reads the sources and kinds of {@code rules}, and of any reference a resolved copy of them carries. */
  static RuleFacts ruleFacts(@Nullable JsonNode rules) {
    RuleFacts facts = RuleFacts.empty();
    if (rules == null || !rules.isObject()) {
      return facts;
    }
    readOperands(rules.path("values"), facts, true, 0);
    readOperands(rules.path("exclude"), facts, false, 0);
    for (JsonNode term : rules.path("classes")) {
      addSource(facts, term.path("source"), term.path("sourceSystem"));
      if (hasText(term.path("uri")) || hasText(term.path("prefLabel")) || hasText(term.path("label"))) {
        facts.ruleKinds().add(PossibleValues.RULE_ENUMERATED);
      }
    }
    for (JsonNode literal : rules.path("literals")) {
      if (hasText(literal.path("label"))) {
        facts.ruleKinds().add(PossibleValues.RULE_ENUMERATED);
      }
    }
    readLegacyRules(rules.path("ontologies"), PossibleValues.RULE_ONTOLOGY, "acronym", facts);
    readLegacyRules(rules.path("branches"), PossibleValues.RULE_BRANCH, "acronym", facts);
    readLegacyRules(rules.path("valueSets"), PossibleValues.RULE_VALUE_SET, "vsCollection", facts);
    return facts;
  }

  /** Merges what each set of rules cites, ignoring an absent one. */
  static RuleFacts ruleFacts(JsonNode rules, @Nullable JsonNode resolvedRules) {
    RuleFacts facts = ruleFacts(rules);
    if (resolvedRules != null && resolvedRules != rules) {
      facts.addAll(ruleFacts(resolvedRules));
    }
    return facts;
  }

  private static void readLegacyRules(JsonNode rules, String kind, String acronymKey, RuleFacts facts) {
    if (!nonEmptyArray(rules)) {
      return;
    }
    facts.ruleKinds().add(kind);
    for (JsonNode rule : rules) {
      addSource(facts, rule.path(acronymKey), rule.path("sourceSystem"));
    }
  }

  /**
   * Reads the operands of a {@code values} or {@code exclude} list. An operand that admits answers adds its kind; an
   * excluded one adds only its sources.
   */
  private static void readOperands(JsonNode operands, RuleFacts facts, boolean admits, int depth) {
    if (!operands.isArray() || depth > MAX_OPERAND_DEPTH) {
      return;
    }
    for (JsonNode operand : operands) {
      String type = operand.path("type").asText("");
      String kind = null;
      if (ModelNodeNames.VALUE_CONSTRAINTS_OPERAND_CLASS.equals(type)) {
        addSource(facts, operand.path("sourceAcronym"), operand.path("sourceSystem"));
        if (hasText(operand.path("termIri")) || hasText(operand.path("termLabel"))
            || hasText(operand.path("termDisplayLabel"))) {
          kind = PossibleValues.RULE_ENUMERATED;
        }
      } else if (ModelNodeNames.VALUE_CONSTRAINTS_OPERAND_ONTOLOGY.equals(type)) {
        addSource(facts, operand.path("sourceAcronym"), operand.path("sourceSystem"));
        kind = PossibleValues.RULE_ONTOLOGY;
      } else if (ModelNodeNames.VALUE_CONSTRAINTS_OPERAND_BRANCH.equals(type)) {
        addSource(facts, operand.path("sourceAcronym"), operand.path("sourceSystem"));
        kind = PossibleValues.RULE_BRANCH;
      } else if (ModelNodeNames.VALUE_CONSTRAINTS_OPERAND_INTERSECTION.equals(type)) {
        kind = PossibleValues.RULE_INTERSECTION;
        readOperands(operand.path("of"), facts, admits, depth + 1);
      } else if (ModelNodeNames.VALUE_CONSTRAINTS_OPERAND_REFERENCE.equals(type)) {
        kind = PossibleValues.RULE_REFERENCE;
        JsonNode resolved = operand.path("resolved");
        if (resolved.isObject()) {
          // What a referenced definition admits, the reference admits; what it excludes, the reference excludes.
          readOperands(resolved.path("values"), facts, admits, depth + 1);
          readOperands(resolved.path("exclude"), facts, false, depth + 1);
        }
      }
      if (admits && kind != null) {
        facts.ruleKinds().add(kind);
      }
    }
  }

  private static void addSource(RuleFacts facts, JsonNode acronym, JsonNode system) {
    String source = textOrNull(acronym);
    if (source != null) {
      addIgnoringCase(facts.termSources(), source);
    }
    String sourceSystem = textOrNull(system);
    if (sourceSystem != null) {
      addIgnoringCase(facts.sourceSystems(), sourceSystem);
    }
  }

  /** Keeps the first spelling of a value, so a source cited as NCIT and as ncit is recorded once. */
  private static void addIgnoringCase(Set<String> values, String value) {
    for (String present : values) {
      if (present.equalsIgnoreCase(value)) {
        return;
      }
    }
    values.add(value);
  }

  private static boolean hasText(JsonNode node) {
    return node.isTextual() && !node.textValue().isBlank();
  }

  /**
   * The explicitly listed answers, with the sources and kinds of every rule; null when the rules list no answer and
   * cite no source or rule kind.
   *
   * <p>{@code answersExpanded} is true for rules that list every answer they admit, false for rules that also admit
   * answers through an ontology, a branch, a value set, a reference or an intersection, and null for rules that
   * admit none.
   */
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
    RuleFacts facts = ruleFacts(rules);
    if (labels.isEmpty() && concepts.isEmpty() && facts.isEmpty()) {
      return null;
    }
    boolean intensional = hasIntensionalOperands(rules);
    Integer valueCount = intensional || distinctAnswers.isEmpty() ? null : distinctAnswers.size();
    Boolean answersExpanded = intensional ? Boolean.FALSE : distinctAnswers.isEmpty() ? null : Boolean.TRUE;
    return new PossibleValues(labels, concepts, codes, Set.of(), valueCount, facts.termSources(),
        facts.sourceSystems(), facts.ruleKinds(), answersExpanded);
  }

  /** The same, for rules expanded without the resolved copy of their references. */
  static @Nullable PossibleValues mergeExpanded(JsonNode rules,
                                                List<TerminologyExpansionClient.ExpandedTerm> expanded,
                                                int expandedTotal) {
    return mergeExpanded(rules, null, expanded, expandedTotal);
  }

  /**
   * Merges a complete terminology expansion with explicit listed label/code overrides for admitted IRIs
   * and independent literals from {@code rules}, recording synonyms, the exact {@code valueCount} and
   * {@code answersExpanded = true}.
   *
   * <p>The complete expansion is authoritative for coded term membership: explicitly listed classes whose
   * IRIs were removed by an excluded branch, ontology, intersection or reference are never reintroduced.
   *
   * @param resolvedRules the rules as sent for expansion, with each reference's definition resolved into it
   */
  static @Nullable PossibleValues mergeExpanded(JsonNode rules, @Nullable JsonNode resolvedRules,
                                                List<TerminologyExpansionClient.ExpandedTerm> expanded,
                                                int expandedTotal) {
    Set<String> labels = new LinkedHashSet<>();
    Set<String> concepts = new LinkedHashSet<>();
    Set<String> codes = new LinkedHashSet<>();
    Set<String> synonyms = new LinkedHashSet<>();

    Set<String> admittedIris = new HashSet<>();
    for (TerminologyExpansionClient.ExpandedTerm term : expanded) {
      if (!term.iri().isBlank()) {
        admittedIris.add(term.iri());
      }
    }

    if (rules != null && rules.isObject()) {
      // Retain custom display/label overrides and explicit source-prefixed codes only for IRIs
      // present in the authoritative admitted expansion set.
      for (JsonNode operand : rules.path("values")) {
        if (isClass(operand)) {
          String iri = textOrNull(operand.path("termIri"));
          if (iri != null && admittedIris.contains(iri)) {
            addText(labels, operand.path("termLabel"));
            addText(labels, operand.path("termDisplayLabel"));
            concepts.add(iri);
            addCodesForConcept(codes, iri, textOrNull(operand.path("sourceAcronym")));
          }
        }
      }
      for (JsonNode term : rules.path("classes")) {
        String iri = textOrNull(term.path("uri"));
        if (iri != null && admittedIris.contains(iri)) {
          addText(labels, term.path("prefLabel"));
          addText(labels, term.path("label"));
          concepts.add(iri);
          addCodesForConcept(codes, iri, textOrNull(term.path("source")));
        }
      }
      for (JsonNode literal : rules.path("literals")) {
        addText(labels, literal.path("label"));
      }
    }

    RuleFacts facts = ruleFacts(rules, resolvedRules);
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
      String acronym = term.sourceAcronym();
      if (acronym != null && !acronym.isBlank()) {
        addIgnoringCase(facts.termSources(), acronym.trim());
      }
      for (String synonym : term.synonyms()) {
        if (!synonym.isBlank()) {
          synonyms.add(synonym);
        }
      }
    }
    synonyms.removeAll(labels);

    if (labels.isEmpty() && concepts.isEmpty() && codes.isEmpty() && synonyms.isEmpty() && facts.isEmpty()) {
      return null;
    }
    int literalCount = countDistinctLiterals(rules);
    int total = expandedTotal + literalCount;
    return new PossibleValues(labels, concepts, codes, synonyms, total > 0 ? total : null, facts.termSources(),
        facts.sourceSystems(), facts.ruleKinds(), Boolean.TRUE);
  }

  /**
   * Fallback when an intensional rule cannot be expanded: preserves any explicit listed answers plus branch root
   * labels/IRIs, with the sources and kinds of both sets of rules and {@code answersExpanded = false}.
   *
   * @param resolvedRules the rules as sent for expansion, or null when their references could not be resolved
   * @param expandedTotal how many answers the terminology server reported the expansion holds when it refused to
   *                      expand it for being too large, or a negative number when that is unknown: the server
   *                      could not be reached, or reported only that the size exceeds its own cap. A known total
   *                      is recorded as {@code valueCount}, with the literals the rules list besides
   */
  static @Nullable PossibleValues unexpanded(JsonNode rules, @Nullable JsonNode resolvedRules, int expandedTotal) {
    Set<String> labels = new LinkedHashSet<>();
    Set<String> concepts = new LinkedHashSet<>();
    Set<String> codes = new LinkedHashSet<>();
    Set<String> synonyms = new LinkedHashSet<>();
    PossibleValues base = of(rules);
    if (base != null) {
      labels.addAll(base.valueLabels());
      concepts.addAll(base.valueConcepts());
      codes.addAll(base.valueCodes());
      synonyms.addAll(base.valueSynonyms());
    }
    collectBranchRoots(resolvedRules != null ? resolvedRules : rules, labels, concepts, codes);
    RuleFacts facts = ruleFacts(rules, resolvedRules);
    if (labels.isEmpty() && concepts.isEmpty() && codes.isEmpty() && synonyms.isEmpty() && facts.isEmpty()) {
      return null;
    }
    Integer valueCount = expandedTotal >= 0 ? expandedTotal + countDistinctLiterals(rules) : null;
    return new PossibleValues(labels, concepts, codes, synonyms, valueCount, facts.termSources(),
        facts.sourceSystems(), facts.ruleKinds(), Boolean.FALSE);
  }

  /** Whether the answers cannot safely be determined from explicit terms alone. */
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
