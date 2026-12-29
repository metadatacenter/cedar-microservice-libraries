package org.metadatacenter.server;

/** What came of a caller's request to leave a group. Only {@link #LEFT} changed anything. */
public enum GroupDeparture {
  LEFT,
  NOT_A_MEMBER,
  /** The caller administers the group. Whoever runs a group gives that up first, in its member list. */
  ADMINISTRATOR,
  /** The built-in group of every user, which nobody leaves. */
  BUILT_IN,
  NO_SUCH_GROUP
}
