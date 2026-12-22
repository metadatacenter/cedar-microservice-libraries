package org.metadatacenter.server;

import java.util.List;

/** One page of a listing, with how many resources the whole listing holds. */
public record ResourcePage<T>(List<T> resources, long totalCount) {
}
