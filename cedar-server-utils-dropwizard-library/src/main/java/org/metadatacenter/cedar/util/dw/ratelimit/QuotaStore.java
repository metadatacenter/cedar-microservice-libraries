package org.metadatacenter.cedar.util.dw.ratelimit;

public interface QuotaStore extends AutoCloseable {
  record Decision(boolean allowed, long retryAfterSeconds, String policy) {}
  Decision acquire(String userId, String policy);
  /** Charges the one bucket that every caller of {@code credential} shares. */
  Decision acquireAnonymous(String credential);
  @Override void close();
}
