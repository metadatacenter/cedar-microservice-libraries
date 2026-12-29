package org.metadatacenter.server;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.jspecify.annotations.Nullable;

/**
 * An administrator of a group, by name alone. A member may see who runs a group, and neither an
 * identifier nor an email address is needed for that. A name the account lacks is left out.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record GroupAdministrator(@Nullable String firstName, @Nullable String lastName) {
}
