package org.metadatacenter.server.dao.mongodb;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeletionReferenceScansTest {
  private static long deadline() {
    return System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
  }

  @Test
  void concurrentChecksShareWorkAndLateArrivalsIncludingRetriesStartAFreshScan() throws Exception {
    var calls = new AtomicInteger();
    var started = new CountDownLatch(1);
    var finish = new CountDownLatch(1);
    var scans = new DeletionReferenceScans(2, Duration.ofSeconds(2), (ids, stop) -> {
      if (calls.incrementAndGet() == 1) {
        assertEquals(Set.of("a", "b"), ids);
        started.countDown();
        try {
          assertTrue(finish.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IOException(e);
        }
        return Map.of("a", 2L, "b", 0L);
      }
      assertEquals(Set.of("a", "c"), ids);
      return Map.of("a", 0L, "c", 5L);
    });
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var a = pool.submit(() -> scans.count("a", deadline()));
      var b = pool.submit(() -> scans.count("b", deadline()));
      try {
        assertTrue(started.await(10, TimeUnit.SECONDS));
        var retry = pool.submit(() -> scans.count("a", deadline()));
        var c = pool.submit(() -> scans.count("c", deadline()));
        assertEquals(0L, retry.get(5, TimeUnit.SECONDS));
        assertEquals(5L, c.get(5, TimeUnit.SECONDS));
      } finally {
        finish.countDown();
      }
      assertEquals(2L, a.get(5, TimeUnit.SECONDS));
      assertEquals(0L, b.get(5, TimeUnit.SECONDS));
      assertEquals(2, calls.get());
    }
  }

  @Test
  void aFailedScanRefusesAllParticipantsAndDoesNotPoisonTheNextBatch() throws Exception {
    var calls = new AtomicInteger();
    var scans = new DeletionReferenceScans(2, Duration.ofSeconds(2), (ids, stop) -> {
      assertEquals(Set.of("a", "b"), ids);
      if (calls.incrementAndGet() == 1) {
        throw new IOException("unreadable stored reference");
      }
      return Map.of("a", 1L, "b", 2L);
    });
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var a = pool.submit(() -> scans.count("a", deadline()));
      var b = pool.submit(() -> scans.count("b", deadline()));
      for (var answer : java.util.List.of(a, b)) {
        var failure = assertThrows(ExecutionException.class, () -> answer.get(5, TimeUnit.SECONDS));
        assertInstanceOf(IOException.class, failure.getCause());
      }
      var next = pool.submit(() -> scans.count("a", deadline()));
      assertEquals(2L, scans.count("b", deadline()));
      assertEquals(1L, next.get(5, TimeUnit.SECONDS));
      assertEquals(2, calls.get());
    }
  }

  @Test
  void interruptedCoordinatorLeavesNoOpenBatchAndRestoresInterruption() throws Exception {
    var calls = new AtomicInteger();
    var scans = new DeletionReferenceScans(2, Duration.ofMillis(2), (ids, stop) -> {
      calls.incrementAndGet();
      assertEquals(Set.of("b"), ids);
      return Map.of("b", 1L);
    });
    Thread.currentThread().interrupt();
    try {
      assertThrows(IOException.class, () -> scans.count("a", deadline()));
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
    assertEquals(1L, scans.count("b", deadline()));
    assertEquals(1, calls.get());
  }

  @Test
  void aMissingResultNeverDefaultsToZero() {
    var scans = new DeletionReferenceScans(1, Duration.ZERO, (ids, stop) -> Map.of());
    assertThrows(IOException.class, () -> scans.count("a", deadline()));
  }

  @Test
  void anExpiredDeadlineNeverAllowsDeletion() {
    var scans = new DeletionReferenceScans(1, Duration.ZERO, (ids, stop) -> Map.of("x", 0L));
    assertThrows(IOException.class, () -> scans.count("x", System.nanoTime() - 1));
  }
}
