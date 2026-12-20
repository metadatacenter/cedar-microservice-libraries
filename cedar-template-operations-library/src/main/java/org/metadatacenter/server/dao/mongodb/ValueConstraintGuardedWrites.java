package org.metadatacenter.server.dao.mongodb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.constant.LinkedData;
import org.metadatacenter.exception.ArtifactServerResourceNotFoundException;
import org.metadatacenter.server.dao.mongodb.ValueConstraintReferenceGuard.Limits;
import org.metadatacenter.server.dao.mongodb.ValueConstraintReferenceGuard.Referrer;
import org.metadatacenter.server.dao.mongodb.ValueConstraintReferenceGuard.ReferrerWrite;
import org.metadatacenter.server.dao.mongodb.ValueConstraintReferences.UncertainReferenceException;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;

/**
 * Routes a create or an update of a field, element or template through the {@link ValueConstraintReferenceGuard}.
 *
 * <p>A store built with a guard lets the guard decide. A store built without one writes a body without
 * value-constraint references exactly as before. It refuses a body with references, since it can not hold off a
 * concurrent deletion of a referenced revision.
 */
final class ValueConstraintGuardedWrites {

  private ValueConstraintGuardedWrites() {
  }

  static <T> T create(@Nullable ValueConstraintReferenceGuard guard, Referrer referrer, JsonNode body,
                      ReferrerWrite<T> write) throws IOException {
    try {
      return write(guard, referrer, body, -1L, write);
    } catch (ArtifactServerResourceNotFoundException e) {
      // An insert never answers "not found". Keep the declared contract of a create.
      throw new IOException(e.getMessage(), e);
    }
  }

  static <T> T update(@Nullable ValueConstraintReferenceGuard guard, Referrer referrer, String id, JsonNode content,
                      long expectedRevision, ReferrerWrite<T> write)
      throws IOException, ArtifactServerResourceNotFoundException {
    if (id == null || id.isEmpty()) {
      // Refuse before a reservation exists, so an invalid request never leaves one behind.
      throw new IllegalArgumentException();
    }
    // The guard identifies the write by the body's @id when it judges whether an unsettled write can still
    // commit. The store replaces the document identified by the path, so the guard sees that identity.
    JsonNode identified = content;
    if (content instanceof ObjectNode object && !id.equals(content.path(LinkedData.ID).asText(null))) {
      identified = object.deepCopy().put(LinkedData.ID, id);
    }
    return write(guard, referrer, identified, expectedRevision, write);
  }

  private static <T> T write(@Nullable ValueConstraintReferenceGuard guard, Referrer referrer, JsonNode body,
                             long expectedRevision, ReferrerWrite<T> write)
      throws IOException, ArtifactServerResourceNotFoundException {
    if (guard != null) {
      return guard.write(referrer, body, expectedRevision, write);
    }
    requireNoReferences(body);
    return write.run();
  }

  /**
   * @throws IllegalArgumentException when the body holds a reference that can not be read
   * @throws IllegalStateException    when the body holds a reference, which only a guarded store may write
   */
  private static void requireNoReferences(@Nullable JsonNode body) {
    if (body == null) {
      return;
    }
    boolean referring;
    try {
      referring = !ValueConstraintReferences.collect(JsonMapper.MAPPER.convertValue(body, Object.class),
          Limits.DEFAULT.bounds()).isEmpty();
    } catch (UncertainReferenceException e) {
      throw new IllegalArgumentException(e.getMessage(), e);
    }
    if (referring) {
      throw new IllegalStateException("Value-constraint reference guarding is not configured");
    }
  }
}
