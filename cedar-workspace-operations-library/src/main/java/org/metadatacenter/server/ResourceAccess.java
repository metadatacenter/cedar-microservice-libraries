package org.metadatacenter.server;

import org.metadatacenter.server.security.model.permission.resource.ResourceAccessContext;
import org.metadatacenter.server.security.model.permission.resource.ResourceAuthority;

/**
 * Current graph facts used together for a search hit's authorization and action projection.
 *
 * @param shared             whether a role was given to anyone on the resource itself. Access through a folder does
 *                           not count.
 * @param openThroughAFolder whether the resource sits beneath an open folder at any depth (a resource's own
 *                           {@code isOpen} flag does not count).
 */
public record ResourceAccess(ResourceAuthority authority, ResourceAccessContext context, boolean shared,
                             boolean openThroughAFolder) {

  public ResourceAccess(ResourceAuthority authority, ResourceAccessContext context, boolean shared) {
    this(authority, context, shared, false);
  }
}
