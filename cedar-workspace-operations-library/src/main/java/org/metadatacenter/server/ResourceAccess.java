package org.metadatacenter.server;

import org.metadatacenter.server.security.model.permission.resource.ResourceAccessContext;
import org.metadatacenter.server.security.model.permission.resource.ResourceAuthority;

/**
 * Current graph facts used together for a search hit's authorization and action projection.
 *
 * @param shared whether a role was given to anyone on the resource itself. Access through a folder does not count.
 */
public record ResourceAccess(ResourceAuthority authority, ResourceAccessContext context, boolean shared) {
}
