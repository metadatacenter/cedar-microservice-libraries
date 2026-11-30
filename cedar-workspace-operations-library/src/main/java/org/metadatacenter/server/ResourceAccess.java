package org.metadatacenter.server;

import org.metadatacenter.server.security.model.permission.resource.ResourceAccessContext;
import org.metadatacenter.server.security.model.permission.resource.ResourceAuthority;

/** Current graph facts used together for a search hit's authorization and action projection. */
public record ResourceAccess(ResourceAuthority authority, ResourceAccessContext context) {
}
