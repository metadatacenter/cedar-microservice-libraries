package org.metadatacenter.rest.assertion;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.rest.CedarAssertionNoun;
import org.metadatacenter.rest.assertion.noun.CedarParameter;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.error.CedarAssertionResult;

public class NullAssertion implements CedarAssertion {

  NullAssertion() {
  }

  @Override
  public @Nullable CedarAssertionResult check(CedarRequestContext requestContext, CedarAssertionNoun target) {
    if (target == null) {
      return null;
    } else {
      if (target instanceof CedarParameter param) {
        if (param.isNull()) {
          return null;
        } else {
          return new CedarAssertionResult("The parameter named '" + param.getName() + "' from " + param.getSource() +
              " should be null")
              .parameter("name", param.getName())
              .parameter("source", param.getSource());
        }
      } else {
        return new CedarAssertionResult("The object should be null");
      }
    }
  }

  @Override
  public @Nullable CedarAssertionResult check(CedarRequestContext requestContext, Object target) {
    if (target == null) {
      return null;
    } else {
      return new CedarAssertionResult("The object should be null");
    }
  }

}
