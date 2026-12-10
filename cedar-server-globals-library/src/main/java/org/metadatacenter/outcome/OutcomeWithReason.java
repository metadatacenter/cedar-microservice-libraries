package org.metadatacenter.outcome;

import org.metadatacenter.error.CedarErrorKey;
import org.jspecify.annotations.Nullable;

public class OutcomeWithReason {

  private final boolean outcome;
  private final @Nullable CedarErrorKey reason;

  private OutcomeWithReason(boolean outcome, @Nullable CedarErrorKey reason) {
    this.outcome = outcome;
    this.reason = reason;
  }

  public static OutcomeWithReason positive() {
    return new OutcomeWithReason(true, null);
  }

  public static OutcomeWithReason negative(CedarErrorKey reason) {
    return new OutcomeWithReason(false, reason);
  }

  /** Why the outcome is negative, and null for a positive one. */
  public @Nullable CedarErrorKey getReason() {
    return reason;
  }

  public boolean isPositive() {
    return outcome;
  }

  public boolean isNegative() {
    return !outcome;
  }
}
