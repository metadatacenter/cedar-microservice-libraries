package org.metadatacenter.rest.assertion;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.rest.CedarAssertionNoun;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.error.CedarAssertionResult;

public interface CedarAssertion {

  @Nullable CedarAssertionResult check(CedarRequestContext requestContext, CedarAssertionNoun target);

  @Nullable CedarAssertionResult check(CedarRequestContext requestContext, Object target);
}
