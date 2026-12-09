package org.metadatacenter.rest.assertion;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.error.CedarAssertionResult;
import org.metadatacenter.rest.CedarAssertionNoun;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.jsonld.LinkedDataUtil;

public class ValidIdAssertion implements CedarAssertion {

  ValidIdAssertion() {
  }

  @Override
  public @Nullable CedarAssertionResult check(CedarRequestContext requestContext, CedarAssertionNoun target) {
    // we only check strings
    return null;
  }

  @Override
  public @Nullable CedarAssertionResult check(CedarRequestContext requestContext, Object target) {
    if (!(target instanceof String id)) {
      return new CedarAssertionResult("The id should be a non-null String").badRequest();
    } else {
      LinkedDataUtil linkedDataUtil = requestContext.getLinkedDataUtil();
      boolean isValid = linkedDataUtil.isValidId(id);
      if (!isValid) {
        return new CedarAssertionResult("The id is invalid:" + id).badRequest();
      }
      return null;
    }
  }

}
