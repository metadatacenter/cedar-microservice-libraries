package org.metadatacenter.rest.context;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.exception.security.CedarAccessException;
import org.metadatacenter.rest.CedarAssertionNoun;
import org.metadatacenter.rest.assertion.assertiontarget.*;
import org.metadatacenter.rest.assertion.noun.CedarAssertionUser;
import org.metadatacenter.rest.assertion.noun.CedarRequest;
import org.metadatacenter.rest.assertion.noun.CedarUserNoun;
import org.metadatacenter.server.jsonld.LinkedDataUtil;
import org.metadatacenter.server.security.model.user.CedarUser;

public abstract class AbstractRequestContext implements CedarRequestContext {

  protected @Nullable CedarUser currentUser;
  protected final CedarRequest wrappedRequest;
  protected @Nullable CedarAccessException userCreationException;
  // A context built before CedarRequestContextFactory.init carries none.
  protected final @Nullable LinkedDataUtil linkedDataUtil;

  protected AbstractRequestContext(@Nullable LinkedDataUtil linkedDataUtil, CedarRequest wrappedRequest) {
    this.linkedDataUtil = linkedDataUtil;
    this.wrappedRequest = wrappedRequest;
  }

  @Override
  public CedarAssertionUser user() {
    return new CedarUserNoun(currentUser);
  }

  @Override
  public AssertionNounTargetFuture should(CedarAssertionNoun... targets) {
    return new AssertionNounTargetFutureImpl(this, targets);
  }

  @Override
  public AssertionPOJOTargetFuture should(Object... targets) {
    return new AssertionPOJOTargetFutureImpl(this, targets);
  }

  @Override
  public AssertionNounTargetPresent must(CedarAssertionNoun... targets) {
    return new AssertionNounTargetPresentImpl(this, targets);
  }

  @Override
  public AssertionPOJOTargetPresent must(Object... targets) {
    return new AssertionPOJOTargetPresentImpl(this, targets);
  }

  @Override
  public @Nullable CedarUser getCedarUser() {
    return currentUser;
  }

  @Override
  public CedarRequest request() {
    return wrappedRequest;
  }

  @Override
  public @Nullable CedarAccessException getUserCreationException() {
    return userCreationException;
  }

  @Override
  public LinkedDataUtil getLinkedDataUtil() {
    if (linkedDataUtil == null) {
      throw new IllegalStateException(
          "The request context has no linked data utility: CedarRequestContextFactory was not initialized");
    }
    return linkedDataUtil;
  }

}
