package org.metadatacenter.server;

import com.fasterxml.jackson.annotation.JsonProperty;

/** A group the authenticated caller belongs to or administers, with the caller's own relationships to it. */
public record CallerGroup(@JsonProperty("@id") String id, boolean member, boolean administrator) {
}
