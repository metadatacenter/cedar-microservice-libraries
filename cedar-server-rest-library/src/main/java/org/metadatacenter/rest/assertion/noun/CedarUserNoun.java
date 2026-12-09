package org.metadatacenter.rest.assertion.noun;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.rest.CedarAssertionNoun;
import org.metadatacenter.server.security.model.user.CedarUser;

public record CedarUserNoun(@Nullable CedarUser user) implements CedarAssertionUser, CedarAssertionNoun {

}
