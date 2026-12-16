package org.metadatacenter.server.dao.mongodb;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.model.ModelNodeNames;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Finds the typed value-constraint references in one document, held as nested maps and lists. A reference is
 * either a binding under {@code _valueConstraintRef} at any depth, or an operand with {@code type: reference}
 * anywhere inside a {@code _valueConstraints} block, including intersections and exclusions. A string that
 * happens to hold a value-constraint IRI, such as a description, is not a reference.
 *
 * <p>The walk is iterative and bounded in depth, nodes and distinct references. A malformed reference, or a
 * document beyond a bound, can not be judged, so it raises {@link UncertainReferenceException}.
 */
final class ValueConstraintReferences {

  static final String OPERAND_TYPE = "type";
  static final String REFERENCE_OPERAND = "reference";

  record Reference(String id, @Nullable String version) {
  }

  record Bounds(int maxDepth, int maxNodes, int maxReferences) {
  }

  static final class UncertainReferenceException extends Exception {
    UncertainReferenceException(String message) {
      super(message);
    }
  }

  private record Frame(Object node, int depth, boolean inRules) {
  }

  private ValueConstraintReferences() {
  }

  static Set<Reference> collect(Object root, Bounds bounds) throws UncertainReferenceException {
    Set<Reference> references = new LinkedHashSet<>();
    Deque<Frame> pending = new ArrayDeque<>();
    pending.push(new Frame(root, 0, false));
    long nodes = 0;
    while (!pending.isEmpty()) {
      Frame frame = pending.pop();
      if (++nodes > bounds.maxNodes()) {
        throw new UncertainReferenceException("The document exceeds " + bounds.maxNodes() + " nodes");
      }
      if (frame.depth() > bounds.maxDepth()) {
        throw new UncertainReferenceException("The document is nested deeper than " + bounds.maxDepth());
      }
      if (frame.node() instanceof Map<?, ?> map) {
        if (frame.inRules() && REFERENCE_OPERAND.equals(map.get(OPERAND_TYPE))) {
          add(references, map, bounds);
        }
        for (Map.Entry<?, ?> entry : map.entrySet()) {
          String key = String.valueOf(entry.getKey());
          if (ModelNodeNames.VALUE_CONSTRAINT_REF.equals(key)) {
            if (!(entry.getValue() instanceof Map<?, ?> binding)) {
              throw new UncertainReferenceException("A value-constraint binding is not an object");
            }
            add(references, binding, bounds);
          } else if (entry.getValue() != null) {
            pending.push(new Frame(entry.getValue(), frame.depth() + 1,
                frame.inRules() || ModelNodeNames.VALUE_CONSTRAINTS.equals(key)));
          }
        }
      } else if (frame.node() instanceof List<?> list) {
        for (Object item : list) {
          if (item != null) {
            pending.push(new Frame(item, frame.depth() + 1, frame.inRules()));
          }
        }
      }
    }
    return references;
  }

  private static void add(Set<Reference> references, Map<?, ?> reference, Bounds bounds)
      throws UncertainReferenceException {
    Object id = reference.get(ModelNodeNames.VALUE_CONSTRAINT_REF_ID);
    Object version = reference.get(ModelNodeNames.VALUE_CONSTRAINT_REF_VERSION);
    if (!(id instanceof String text) || text.isEmpty()) {
      throw new UncertainReferenceException("A value-constraint reference has no textual identity");
    }
    if (version != null && !(version instanceof String)) {
      throw new UncertainReferenceException("A value-constraint reference has a non-scalar version");
    }
    references.add(new Reference(text, (String) version));
    if (references.size() > bounds.maxReferences()) {
      throw new UncertainReferenceException("The document holds more than " + bounds.maxReferences()
          + " value-constraint references");
    }
  }
}
