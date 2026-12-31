package org.metadatacenter.server.search.permission;

import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.id.CedarFilesystemResourceId;
import org.metadatacenter.server.GraphWrite;
import org.metadatacenter.server.queue.util.PermissionQueueService;
import org.metadatacenter.server.search.SearchPermissionQueueEvent;
import org.metadatacenter.server.search.SearchPermissionQueueEventType;
import org.neo4j.driver.Transaction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static org.metadatacenter.server.search.SearchPermissionQueueEventType.*;
import org.jspecify.annotations.Nullable;

public class SearchPermissionEnqueueService implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(SearchPermissionEnqueueService.class);
  private static final int RELAY_BATCH_SIZE = 100;
  private static final int RELAY_INTERVAL_SECONDS = 5;
  static final Duration DEFAULT_RELAY_LEASE = Duration.ofSeconds(30);

  private final PermissionQueueService queueService;
  private final SearchPermissionOutbox outbox;
  private final long relayLeaseMillis;
  private final Clock clock;
  private final Object lifecycleLock = new Object();
  private final Semaphore wakeup = new Semaphore(0);
  private @Nullable ExecutorService relayExecutor;
  private volatile boolean closed;

  enum RelayResult { IDLE, MORE, RETRY }

  public SearchPermissionEnqueueService(CedarConfig cedarConfig) {
    this(new PermissionQueueService(cedarConfig.getCacheConfig().getPersistent()),
        new Neo4jSearchPermissionOutbox(cedarConfig));
  }

  SearchPermissionEnqueueService(PermissionQueueService queueService, SearchPermissionOutbox outbox) {
    this(queueService, outbox, DEFAULT_RELAY_LEASE, Clock.systemUTC());
  }

  SearchPermissionEnqueueService(PermissionQueueService queueService, SearchPermissionOutbox outbox,
                                 Duration relayLease, Clock clock) {
    if (relayLease.isNegative() || relayLease.isZero()) {
      throw new IllegalArgumentException("Relay lease must be positive: " + relayLease);
    }
    this.queueService = queueService;
    this.outbox = outbox;
    this.relayLeaseMillis = relayLease.toMillis();
    this.clock = clock;
  }

  private void enqueue(String id, SearchPermissionQueueEventType eventType) {
    SearchPermissionQueueEvent event = new SearchPermissionQueueEvent(id, eventType);
    outbox.append(event);
    // Only persistence belongs on the request thread.
    wakeRelay();
  }

  /**
   * Sends the relay to look for events now. Call it once an event has committed: a relay that looks sooner finds
   * nothing and then waits out its interval. Notifications coalesce, because the durable outbox, not the wakeup,
   * is the source of truth (including across process restarts).
   */
  private void wakeRelay() {
    if (wakeup.availablePermits() == 0) {
      wakeup.release();
    }
  }

  public void start() {
    synchronized (lifecycleLock) {
      if (closed) {
        throw new IllegalStateException("The search-permission relay is closed");
      }
      if (relayExecutor != null) {
        return;
      }
      relayExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "search-permission-outbox-relay");
        thread.setDaemon(true);
        return thread;
      });
      relayExecutor.execute(this::runRelay);
    }
  }

  private void runRelay() {
    long nextQuarantine = 0;
    while (!closed && !Thread.currentThread().isInterrupted()) {
      wakeup.drainPermits();
      if (System.nanoTime() >= nextQuarantine) {
        try {
          outbox.quarantineMalformed();
        } catch (RuntimeException e) {
          log.error("Could not quarantine malformed search-permission events; maintenance will retry", e);
        }
        nextQuarantine = System.nanoTime() + TimeUnit.MINUTES.toNanos(1);
      }
      RelayResult result;
      try {
        result = relayPending();
      } catch (RuntimeException e) {
        log.error("The durable search-permission outbox could not be relayed; it will be retried", e);
        result = RelayResult.RETRY;
      }
      try {
        if (result == RelayResult.RETRY) {
          // New mutations must not turn a Redis outage into a busy retry loop.
          TimeUnit.SECONDS.sleep(RELAY_INTERVAL_SECONDS);
        } else if (result == RelayResult.IDLE) {
          wakeup.tryAcquire(RELAY_INTERVAL_SECONDS, TimeUnit.SECONDS);
        }
        // A full delivered batch continues immediately, rather than limiting throughput
        // to 100 events per five seconds. Check shutdown and maintenance between batches.
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  RelayResult relayPending() {
    long staleBeforeMillis = clock.millis() - relayLeaseMillis;
    List<SearchPermissionOutbox.Entry> entries = outbox.pending(RELAY_BATCH_SIZE, staleBeforeMillis);
    List<String> relayed = new ArrayList<>(entries.size());
    boolean retry = false;
    try {
      for (SearchPermissionOutbox.Entry entry : entries) {
        if (closed || Thread.currentThread().isInterrupted() || !queueService.enqueueEvent(entry.event())) {
          retry = true;
          break;
        }
        String outboxId = entry.outboxId();
        if (outboxId != null) {
          relayed.add(outboxId);
        }
      }
    } finally {
      // Mark only Redis-confirmed events as relayed while keeping them durable in Neo4j until
      // the worker projects them to search and removes them. If Redis loses in-flight messages
      // (for example on SIGKILL), they become eligible for relay again once the lease expires.
      if (!relayed.isEmpty()) {
        outbox.markRelayed(relayed, clock.millis());
      }
    }
    return retry ? RelayResult.RETRY
        : entries.size() == RELAY_BATCH_SIZE ? RelayResult.MORE : RelayResult.IDLE;
  }

  public long getPendingEventCount() {
    return outbox.count();
  }

  public void resourceMoved(String id) {
    enqueue(id, RESOURCE_MOVED);
  }

  public void resourcePermissionsChanged(CedarFilesystemResourceId id) {
    // TODO: Check if this was a real change. Check this at the calling side
    enqueue(id.getId(), RESOURCE_PERMISSION_CHANGED);
  }

  public void folderMoved(String id) {
    enqueue(id, FOLDER_MOVED);
  }

  public void folderPermissionsChanged(CedarFilesystemResourceId id) {
    // TODO: Check if this was a real change. Check this at the calling side
    enqueue(id.getId(), FOLDER_PERMISSION_CHANGED);
  }

  /**
   * The event a permission change of this resource requires, written in the change's own graph
   * transaction (see {@link GraphWrite}), so the change cannot commit without it. The relay delivers it
   * like an appended event. It is woken when the change commits, and otherwise finds the event on its next pass.
   */
  public GraphWrite permissionsChangedEvent(CedarFilesystemResourceId id, boolean folder) {
    SearchPermissionQueueEventType type = folder ? FOLDER_PERMISSION_CHANGED : RESOURCE_PERMISSION_CHANGED;
    return outboxEvent(id, type);
  }

  /**
   * The event a move of this resource or folder requires, written in the move's own graph transaction
   * (see {@link GraphWrite}), so the move cannot commit without recording the search projection work
   * for ancestry, effective openness, and inherited permissions.
   */
  public GraphWrite movedEvent(CedarFilesystemResourceId id, boolean folder) {
    SearchPermissionQueueEventType type = folder ? FOLDER_MOVED : RESOURCE_MOVED;
    return outboxEvent(id, type);
  }

  private GraphWrite outboxEvent(CedarFilesystemResourceId id, SearchPermissionQueueEventType type) {
    return new GraphWrite() {
      @Override
      public void writeIn(Transaction transaction) {
        Neo4jSearchPermissionOutbox.appendIn(transaction, new SearchPermissionQueueEvent(id.getId(), type));
      }

      @Override
      public void afterCommit() {
        wakeRelay();
      }
    };
  }

  /**
   * The event that brings the search document of one resource up to date with the graph, written in the
   * graph transaction of the change that dated it. A relay delivers it on its next pass, whichever
   * process that relay runs in.
   */
  public static GraphWrite projectionEvent(CedarFilesystemResourceId id) {
    return transaction -> Neo4jSearchPermissionOutbox.appendIn(transaction,
        new SearchPermissionQueueEvent(id.getId(), RESOURCE_PERMISSION_CHANGED));
  }

  public void groupMembersUpdated(String id) {
    enqueue(id, GROUP_MEMBERS_UPDATED);
  }

  public void groupDeleted(String id) {
    enqueue(id, GROUP_DELETED);
  }

  @Override
  public void close() {
    ExecutorService executor;
    synchronized (lifecycleLock) {
      if (closed) {
        return;
      }
      closed = true;
      executor = relayExecutor;
      if (executor != null) {
        executor.shutdownNow();
      }
    }
    // Never acquire a monitor held across relay I/O. Bound graceful shutdown, then close
    // the clients to release outstanding I/O; unacknowledged events remain durable.
    try {
      if (executor != null && !executor.awaitTermination(RELAY_INTERVAL_SECONDS, TimeUnit.SECONDS)) {
        log.warn("Closing search-permission relay clients after the shutdown grace period");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } finally {
      try {
        queueService.close();
      } finally {
        outbox.close();
      }
    }
  }
}
