package org.metadatacenter.rest.assertion.noun;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.exception.CedarBadRequestException;
import org.metadatacenter.rest.CedarAssertionNoun;

import java.util.Optional;

public interface CedarRequest extends CedarAssertionNoun {

  CedarRequestBody getRequestBody() throws CedarBadRequestException;

  @Nullable String getContentType();

  CedarParameter wrapQueryParam(String paramName, Optional<?> paramValue);

}
