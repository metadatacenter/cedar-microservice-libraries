package org.metadatacenter.util.http;

/** Internal artifact protocol. Legacy selectors must never fall through to an ordinary operation. */
public final class ValueConstraintQuery {
  public static final String TRANSITION = "value_constraint_transition";
  public static final String RESOLVE = "resolve_bindings";
  public static final String DETACH = "detach_bindings";
  public static final String RESTORE = "restore_bindings";
  public static final String EXACT_VERSION = "exact_version";
  public static final String OLD_TRANSITION = "valueConstraintTransition";
  public static final String OLD_RESOLVE = "resolveBindings";

  private ValueConstraintQuery() {}
}
