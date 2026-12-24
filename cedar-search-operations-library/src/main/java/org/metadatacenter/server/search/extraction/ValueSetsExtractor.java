package org.metadatacenter.server.search.extraction;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.constant.OntologyAndValueSetConstants;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.search.PossibleValues;
import javax.xml.namespace.QName;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.io.File;
import java.util.Collections;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public class ValueSetsExtractor
{
  public enum Annotation {
    IDENTIFIER, VERSION, NOTATION, RELATED_MATCH, COMMENT, LABEL, START_TIME, END_TIME
  }

  private static final String RDF = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";
  private static final String RDFS = "http://www.w3.org/2000/01/rdf-schema#";
  private static final String SKOS = "http://www.w3.org/2004/02/skos/core#";
  private static final QName ROOT = new QName(RDF, "RDF");
  private static final QName CLASS = new QName("http://www.w3.org/2002/07/owl#", "Class");
  private static final QName DESCRIPTION = new QName(RDF, "Description");
  private static final QName SUBCLASS = new QName(RDFS, "subClassOf");
  private static final Map<QName, Annotation> PROPERTIES = Map.of(
      new QName("http://purl.org/dc/terms/", "identifier"), Annotation.IDENTIFIER,
      new QName("http://purl.org/dc/terms/", "hasVersion"), Annotation.VERSION,
      new QName(SKOS, "notation"), Annotation.NOTATION,
      new QName(SKOS, "relatedMatch"), Annotation.RELATED_MATCH,
      new QName(RDFS, "comment"), Annotation.COMMENT,
      new QName(RDFS, "label"), Annotation.LABEL,
      new QName("https://schema.org/", "startTime"), Annotation.START_TIME,
      new QName("https://schema.org/", "endTime"), Annotation.END_TIME);

  private record Snapshot(@Nullable String sourcePath, Map<String, Set<String>> classHierarchy,
                          Map<Annotation, Map<String, String>> annotations) {
  }

  private static final ValueSetsExtractor SINGLE_INSTANCE = new ValueSetsExtractor();

  private volatile Snapshot snapshot = new Snapshot(null, Map.of(), Map.of());

  public static ValueSetsExtractor getInstance() {
    return SINGLE_INSTANCE;
  }

  ValueSetsExtractor()
  {
  }

  public synchronized void loadValueSetsOntology(@Nullable String ontologyFilePath) throws CedarProcessingException
  {
    if (ontologyFilePath == null || ontologyFilePath.isBlank()) {
      throw new CedarProcessingException("No path configured for value set ontology");
    }
    String sourcePath = new File(ontologyFilePath).getAbsoluteFile().toPath().normalize().toString();
    Path path = Path.of(sourcePath);
    var factory = XMLInputFactory.newDefaultFactory();
    factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
    factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
    Map<String, Set<String>> hierarchy = new HashMap<>();
    Map<Annotation, Map<String, String>> annotations = new EnumMap<>(Annotation.class);
    for (Annotation key : Annotation.values()) annotations.put(key, new HashMap<>());
    try (var stream = new BufferedInputStream(Files.newInputStream(path))) {
      var xml = factory.createXMLStreamReader(stream);
      try {
        readCatalog(xml, path.toUri(), hierarchy, annotations);
      } finally {
        xml.close();
      }
    } catch (IOException | XMLStreamException | IllegalArgumentException e) {
      throw new CedarProcessingException("Cannot read caDSR value set RDF/XML: " + e.getMessage());
    }
    // A partial or failed reload must never invalidate the previously usable projection.
    snapshot = new Snapshot(sourcePath, immutableClassHierarchy(hierarchy), immutableAnnotations(annotations));
  }

  /**
   * Read only the flat RDF/XML produced by the caDSR updater, including historical OWLAPI exports.
   * Restrict the projection to direct named edges and annotations. Never follow imports or
   * treat a class inside an anonymous expression as a separate edge.
   */
  private static void readCatalog(XMLStreamReader xml, URI file, Map<String, Set<String>> hierarchy,
                                  Map<Annotation, Map<String, String>> annotations) throws XMLStreamException {
    if (xml.nextTag() != XMLStreamConstants.START_ELEMENT || !ROOT.equals(xml.getName())) {
      throw new XMLStreamException("Expected an rdf:RDF document");
    }
    URI root = base(xml, file);
    while (xml.nextTag() == XMLStreamConstants.START_ELEMENT) {
      String about = xml.getAttributeValue(RDF, "about");
      if (about == null || !(CLASS.equals(xml.getName()) || DESCRIPTION.equals(xml.getName()))) {
        skipElement(xml);
        continue;
      }
      URI nodeBase = base(xml, root);
      String child = resolve(nodeBase, about).toString();
      while (xml.nextTag() == XMLStreamConstants.START_ELEMENT) {
        String resource = xml.getAttributeValue(RDF, "resource");
        Annotation property = PROPERTIES.get(xml.getName());
        if (resource != null && SUBCLASS.equals(xml.getName())) {
          String parent = resolve(base(xml, nodeBase), resource).toString();
          if (!parent.equals(child)) hierarchy.computeIfAbsent(parent, k -> new HashSet<>()).add(child);
        } else if (property == Annotation.RELATED_MATCH && resource != null) {
          values(annotations, property).put(child, resolve(base(xml, nodeBase), resource).toString());
        } else if (property != null && property != Annotation.RELATED_MATCH && resource == null) {
          values(annotations, property).put(child, xml.getElementText());
          continue;
        }
        skipElement(xml);
      }
    }
    // Consume the end of the document as well, so trailing malformed content fails the reload.
    while (xml.hasNext()) xml.next();
    if (hierarchy.isEmpty()) throw new XMLStreamException("No named caDSR value set relationships");
  }

  private static URI base(XMLStreamReader xml, URI inherited) {
    String base = xml.getAttributeValue(javax.xml.XMLConstants.XML_NS_URI, "base");
    return base == null ? inherited : resolve(inherited, base);
  }

  /** The caDSR catalog holds a few identifiers with a space at the end, which {@link URI} refuses. */
  private static URI resolve(URI base, String reference) {
    return base.resolve(reference.strip());
  }

  private static void skipElement(XMLStreamReader xml) throws XMLStreamException {
    int depth = 1;
    while (depth > 0) {
      int event = xml.next();
      if (event == XMLStreamConstants.START_ELEMENT) depth++;
      if (event == XMLStreamConstants.END_ELEMENT) depth--;
    }
  }

  /**
   * Each indexing process loads its own ontology on first use, including the projection worker.
   * A missing ontology must fail the projection before it replaces a previously populated index
   * document. The explicit administrative load still reloads a file that changed in place.
   */
  public synchronized PossibleValues extractPossibleValues(Collection<String> valueSetURIs, @Nullable String ontologyFilePath)
      throws CedarProcessingException
  {
    if (valueSetURIs.stream().noneMatch(uri -> uri.startsWith(OntologyAndValueSetConstants.CADSR_VALUE_SETS_ONTOLOGY_IRI))) {
      return new PossibleValues();
    }
    String sourcePath = ontologyFilePath == null || ontologyFilePath.isBlank() ? null
        : new File(ontologyFilePath).getAbsoluteFile().toPath().normalize().toString();
    if (sourcePath == null || !sourcePath.equals(snapshot.sourcePath())) {
      loadValueSetsOntology(ontologyFilePath);
    }
    Snapshot current = snapshot;
    Set<String> labels = new HashSet<>();
    Set<String> concepts = new HashSet<>();
    for (String uri : valueSetURIs) {
      for (String value : current.classHierarchy().getOrDefault(uri, Set.of())) {
        String label = values(current.annotations(), Annotation.LABEL).get(value);
        String notation = values(current.annotations(), Annotation.NOTATION).get(value);
        if (label != null) labels.add(label);
        if (notation != null && (label == null || !label.equalsIgnoreCase(notation))) labels.add(notation);
        String concept = values(current.annotations(), Annotation.RELATED_MATCH).get(value);
        if (concept != null) {
          int fragment = concept.indexOf('#');
          if (fragment >= 0 && fragment + 1 < concept.length()) concepts.add(concept.substring(fragment + 1));
        }
      }
    }
    return new PossibleValues(labels, concepts);
  }

  public Set<String> getBaseClassURIs()
  {
    return snapshot.classHierarchy().keySet();
  }

  public Set<String> getSubClassURIs(String superclassURI)
  {
    return snapshot.classHierarchy().getOrDefault(superclassURI, Collections.emptySet());
  }

  public Optional<String> getAnnotation(String classURI, Annotation annotation)
  {
    Map<String, String> values = snapshot.annotations().get(annotation);
    return values == null ? Optional.empty() : Optional.ofNullable(values.get(classURI));
  }

  private static Map<String, Set<String>> immutableClassHierarchy(Map<String, Set<String>> classHierarchy)
  {
    Map<String, Set<String>> immutableHierarchy = new HashMap<>();
    classHierarchy.forEach((classURI, subclasses) -> immutableHierarchy.put(classURI, Set.copyOf(subclasses)));
    return Map.copyOf(immutableHierarchy);
  }

  /** The values of one annotation, which every annotation map holds for each kind. */
  private static Map<String, String> values(Map<Annotation, Map<String, String>> annotations, Annotation kind) {
    Map<String, String> values = annotations.get(kind);
    if (values == null) {
      throw new IllegalStateException("The value-set annotations hold no " + kind + " entry");
    }
    return values;
  }

  private static Map<Annotation, Map<String, String>> immutableAnnotations(
      Map<Annotation, Map<String, String>> annotations)
  {
    Map<Annotation, Map<String, String>> immutableAnnotations = new HashMap<>();
    annotations.forEach((annotation, values) -> immutableAnnotations.put(annotation, Map.copyOf(values)));
    return Map.copyOf(immutableAnnotations);
  }
}
