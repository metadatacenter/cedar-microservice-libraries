package org.metadatacenter.rest.assertion.noun;

import org.jspecify.annotations.Nullable;
import com.fasterxml.jackson.databind.JsonNode;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.rest.exception.CedarAssertionException;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.rest.CedarAssertionNoun;

public interface CedarRequestBody extends CedarAssertionNoun {

  CedarParameter get(String name);

  @Nullable JsonNode asJson();

  /** The JSON of a body that an assertion has already required to be non-empty. */
  default JsonNode requireJson() {
    JsonNode json = asJson();
    if (json == null) {
      throw new IllegalStateException("The request has no JSON body: it was not required to be non-empty");
    }
    return json;
  }

  String asJsonString() throws CedarProcessingException;

  <T> T convert(Class<T> type) throws CedarException;

  /** Rejects non-string values without changing absence or explicit-null semantics. */
  default CedarRequestBody mustHaveStringValues(String... properties) throws CedarException {
    JsonNode body = asJson();
    for (String property : properties) {
      JsonNode value = body == null ? null : body.get(property);
      if (value != null && !value.isNull() && !value.isTextual()) {
        throw new CedarAssertionException(
            "The property " + property + " must be a string")
            .errorKey(CedarErrorKey.INVALID_INPUT)
            .parameter("property", property).badRequest();
      }
    }
    return this;
  }

  /**
   * Refuses a body carrying a property this endpoint does not accept, and returns the body so a
   * caller can read its properties straight afterwards.
   *
   * <p>A command or options body is a closed contract. Reading only the properties the endpoint
   * knows would discard a misspelled one in silence, and the caller would see a request that
   * succeeded and changed nothing. A body that is not a JSON object carries no properties to
   * check, so the endpoint's own parameter checks answer for it.
   */
  CedarRequestBody mustHaveOnly(String... accepted) throws CedarException;

}
