package org.metadatacenter.server.dao.mongodb;

import com.fasterxml.jackson.databind.JsonNode;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.constant.LinkedData;
import org.metadatacenter.model.BiboStatus;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.ModelNodeNames;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.regex.Pattern;

/**
 * The storage invariants of a standalone value constraint. They keep the collection typed and make the
 * publication lock decidable. They do not judge the rule content: the dedicated meta-schema and the model
 * validator own that, and a document that passes here has only the identity and lifecycle a store relies on.
 */
public final class ValueConstraintDocuments {

  /** A scalar CEDAR version. A word such as "latest" or a map is never a version. */
  private static final Pattern SCALAR_VERSION = Pattern.compile("(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)");

  static final String TYPE_IRI = ModelNodeNames.VALUE_CONSTRAINT_SCHEMA_ARTIFACT_TYPE_IRI;
  private static final String PATH_PREFIX = "/" + CedarResourceType.VALUE_CONSTRAINT.getPrefix() + "/";

  private ValueConstraintDocuments() {
  }

  /**
   * Whether the identifier names a value-constraint revision: an absolute HTTP(S) IRI whose last path segment
   * follows the {@code value-constraints} collection segment. A field, template or other artifact IRI does
   * not, so it can never be stored in or resolved from this collection.
   */
  public static boolean isValueConstraintIri(@Nullable String id) {
    if (id == null || id.isEmpty()) {
      return false;
    }
    URI uri;
    try {
      uri = new URI(id);
    } catch (URISyntaxException e) {
      return false;
    }
    String scheme = uri.getScheme();
    String path = uri.getRawPath();
    if (!("https".equals(scheme) || "http".equals(scheme)) || uri.getRawAuthority() == null || path == null
        || uri.getRawQuery() != null || uri.getRawFragment() != null) {
      return false;
    }
    int start = path.lastIndexOf(PATH_PREFIX);
    if (start < 0) {
      return false;
    }
    String segment = path.substring(start + PATH_PREFIX.length());
    return !segment.isEmpty() && segment.indexOf('/') < 0;
  }

  public static boolean isScalarVersion(@Nullable String version) {
    return version != null && SCALAR_VERSION.matcher(version).matches();
  }

  /**
   * Why the document can not be stored as a value constraint, or null when it can. {@code expectedId} is the
   * identifier a replacement is addressed to, or null for an insert.
   */
  public static @Nullable String refusal(@Nullable JsonNode document, @Nullable String expectedId) {
    if (document == null || !document.isObject()) {
      return "A value constraint must be a JSON object";
    }
    JsonNode type = document.get(LinkedData.TYPE);
    if (type == null || !type.isTextual() || !TYPE_IRI.equals(type.asText())) {
      return "A value constraint must declare " + LinkedData.TYPE + " " + TYPE_IRI;
    }
    JsonNode id = document.get(LinkedData.ID);
    if (id == null || !id.isTextual() || !isValueConstraintIri(id.asText())) {
      return "A value constraint must carry a value-constraint IRI in " + LinkedData.ID;
    }
    if (expectedId != null && !expectedId.equals(id.asText())) {
      return "The " + LinkedData.ID + " in the document does not match the identifier it is stored under";
    }
    JsonNode version = document.get(ModelNodeNames.PAV_VERSION);
    if (version == null || !version.isTextual() || !isScalarVersion(version.asText())) {
      return "A value constraint must carry a scalar " + ModelNodeNames.PAV_VERSION;
    }
    JsonNode status = document.get(ModelNodeNames.BIBO_STATUS);
    if (status == null || !status.isTextual() || BiboStatus.forValue(status.asText()) == null) {
      return "A value constraint must carry a " + ModelNodeNames.BIBO_STATUS + " of "
          + BiboStatus.DRAFT.getValue() + " or " + BiboStatus.PUBLISHED.getValue();
    }
    return null;
  }

  static void requireStorable(@Nullable JsonNode document, @Nullable String expectedId) {
    String refusal = refusal(document, expectedId);
    if (refusal != null) {
      throw new IllegalArgumentException(refusal);
    }
  }
}
