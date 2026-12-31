package org.metadatacenter.server.dao.mongodb;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Groups overlapping, already fenced deletion checks on one guard. The first caller does the work.
 * A scan is closed to new participants before its first read. No result is cached and no thread is
 * left behind. A retry that takes over a fence must get a new answer if scanning has already begun.
 */
final class DeletionReferenceScans {
  @FunctionalInterface
  interface Scanner {
    Map<String, Long> scan(Set<String> targets, long deadline) throws IOException;
  }

  private static final class Batch {
    final Set<String> targets = new HashSet<>();
    final CountDownLatch full = new CountDownLatch(1);
    final CompletableFuture<Map<String, Long>> result = new CompletableFuture<>();
  }

  private final int capacity;
  private final long gatherNanos;
  private final Scanner scanner;
  private @Nullable Batch pending;

  DeletionReferenceScans(int capacity, Duration gatherTime, Scanner scanner) {
    if (capacity < 1 || gatherTime.isNegative()) {
      throw new IllegalArgumentException("Invalid deletion scan capacity or gathering time");
    }
    this.capacity = capacity;
    this.gatherNanos = gatherTime.toNanos();
    this.scanner = scanner;
  }

  long count(String id, long deadline) throws IOException {
    if (deadline - System.nanoTime() <= 0) {
      throw new IOException("The deletion reference scan exceeded its deadline");
    }
    Batch batch;
    boolean first;
    synchronized (this) {
      first = pending == null;
      if (pending == null) {
        pending = new Batch();
      }
      batch = pending;
      batch.targets.add(id);
      if (batch.targets.size() == capacity) {
        pending = null;
        batch.full.countDown();
      }
    }
    try {
      if (first) {
        run(batch, deadline);
      }
      Map<String, Long> counts = batch.result.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
      if (deadline - System.nanoTime() <= 0) {
        throw new IOException("The deletion reference scan exceeded its deadline");
      }
      Long count = counts.get(id);
      if (count == null) {
        throw new IOException("Missing deletion reference count");
      }
      return count;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted while checking deletion references", e);
    } catch (TimeoutException e) {
      throw new IOException("The deletion reference scan exceeded its deadline", e);
    } catch (ExecutionException e) {
      throw new IOException("The shared deletion reference scan failed", e.getCause());
    }
  }

  private void run(Batch batch, long deadline) throws IOException, InterruptedException {
    try {
      try {
        // Keep the gathering window small even for callers with a very short timeout.
        batch.full.await(Math.min(gatherNanos, (deadline - System.nanoTime()) / 10), TimeUnit.NANOSECONDS);
      } finally {
        synchronized (this) {
          if (pending == batch) {
            pending = null;
          }
        }
      }
      batch.result.complete(scanner.scan(Set.copyOf(batch.targets), deadline));
    } catch (IOException | InterruptedException | RuntimeException | Error e) {
      batch.result.completeExceptionally(e);
      throw e;
    }
  }
}
