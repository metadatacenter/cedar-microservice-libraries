package org.metadatacenter.server.search.permission;

import org.junit.jupiter.api.Test;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.server.queue.util.PermissionQueueService;
import org.metadatacenter.server.search.SearchPermissionQueueEvent;
import org.metadatacenter.server.search.SearchPermissionQueueEventType;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SearchPermissionEnqueueServiceTest {

  @Test
  void mutationsPersistWithoutReadingTheBacklogOrCallingRedis() {
    PermissionQueueService queue = mock(PermissionQueueService.class);
    SearchPermissionOutbox outbox = mock(SearchPermissionOutbox.class);
    when(outbox.append(any())).thenReturn("new-event");
    SearchPermissionEnqueueService service = new SearchPermissionEnqueueService(queue, outbox);

    service.resourceMoved("resource-1");

    verify(outbox).append(any());
    verifyNoMoreInteractions(outbox);
    verifyNoInteractions(queue);
  }

  /**
   * Every access change records the event that re-projects the resource it names, so the search
   * index catches up with a move, a permission change or a group change.
   */
  @Test
  void eachAccessChangeRecordsTheEventThatReprojectsItsResource() {
    InMemoryOutbox outbox = new InMemoryOutbox();
    SearchPermissionEnqueueService service = new SearchPermissionEnqueueService(mock(PermissionQueueService.class), outbox);
    String folder = "https://repo.metadatacenter.org/folders/11111111-1111-1111-1111-111111111111";
    String template = "https://repo.metadatacenter.org/templates/22222222-2222-2222-2222-222222222222";

    service.resourceMoved(template);
    service.resourcePermissionsChanged(CedarTemplateId.build(template));
    service.folderMoved(folder);
    service.folderPermissionsChanged(CedarFolderId.build(folder));
    service.groupMembersUpdated("group-1");
    service.groupDeleted("group-2");

    List<String> recorded = outbox.pending(100).stream()
        .map(entry -> entry.event().getEventType() + " " + entry.event().getId()).toList();
    assertEquals(List.of(
        SearchPermissionQueueEventType.RESOURCE_MOVED + " " + template,
        SearchPermissionQueueEventType.RESOURCE_PERMISSION_CHANGED + " " + template,
        SearchPermissionQueueEventType.FOLDER_MOVED + " " + folder,
        SearchPermissionQueueEventType.FOLDER_PERMISSION_CHANGED + " " + folder,
        SearchPermissionQueueEventType.GROUP_MEMBERS_UPDATED + " group-1",
        SearchPermissionQueueEventType.GROUP_DELETED + " group-2"), recorded);
    assertEquals(6, service.getPendingEventCount());
  }

  @Test
  void redisFailureLeavesTheEventDurableUntilALaterRelaySucceeds() {
    PermissionQueueService queue = mock(PermissionQueueService.class);
    InMemoryOutbox outbox = new InMemoryOutbox();
    when(queue.enqueueEvent(any())).thenReturn(false, true);
    MutableClock clock = new MutableClock(100_000L);
    SearchPermissionEnqueueService service =
        new SearchPermissionEnqueueService(queue, outbox, Duration.ofSeconds(30), clock);
    service.resourceMoved("resource-1");

    assertEquals(SearchPermissionEnqueueService.RelayResult.RETRY, service.relayPending());
    assertEquals(1, outbox.count());
    assertEquals(SearchPermissionEnqueueService.RelayResult.IDLE, service.relayPending());

    assertEquals(1, outbox.count(), "event must stay durable in the outbox until the worker acknowledges it");
    assertTrue(outbox.pending(100, clock.millis() - 30_000L).isEmpty(),
        "a freshly relayed event must not be re-enqueued before its lease expires");
    verify(queue, times(2)).enqueueEvent(any());
  }

  /**
   * Regression for the redis-kill fault: Redis can lose accepted in-memory messages when killed
   * before the worker projects them. Keeping the outbox node until worker completion ensures the
   * relay re-enqueues the event once the lease expires, and stops only after worker acknowledgement.
   */
  @Test
  void relayedEventsSurviveRedisLossAndAreReEnqueuedOnceTheLeaseExpires() {
    PermissionQueueService queue = mock(PermissionQueueService.class);
    InMemoryOutbox outbox = new InMemoryOutbox();
    List<SearchPermissionQueueEvent> enqueued = new ArrayList<>();
    when(queue.enqueueEvent(any())).thenAnswer(invocation -> {
      enqueued.add(invocation.getArgument(0));
      return true;
    });
    MutableClock clock = new MutableClock(100_000L);
    SearchPermissionEnqueueService service =
        new SearchPermissionEnqueueService(queue, outbox, Duration.ofSeconds(30), clock);
    service.resourcePermissionsChanged(
        CedarTemplateId.build("https://repo.metadatacenter.org/templates/lost-in-redis"));

    assertEquals(SearchPermissionEnqueueService.RelayResult.IDLE, service.relayPending());
    assertEquals(1, enqueued.size());
    String outboxId = enqueued.get(0).getOutboxId();
    assertNotNull(outboxId, "relayed event must carry its outbox identifier so the worker can acknowledge it");

    // Redis is killed and restarts empty; before the lease expires, nothing re-enqueues.
    clock.advanceMillis(15_000L);
    assertEquals(SearchPermissionEnqueueService.RelayResult.IDLE, service.relayPending());
    assertEquals(1, enqueued.size());

    // Once the lease expires without worker acknowledgement, the relay re-enqueues the event.
    clock.advanceMillis(15_001L);
    assertEquals(SearchPermissionEnqueueService.RelayResult.IDLE, service.relayPending());
    assertEquals(2, enqueued.size());
    assertEquals(outboxId, enqueued.get(1).getOutboxId());

    // The worker projects the event and removes the outbox entry; later passes see nothing.
    outbox.remove(List.of(outboxId));
    assertEquals(0, outbox.count());
    clock.advanceMillis(60_000L);
    assertEquals(SearchPermissionEnqueueService.RelayResult.IDLE, service.relayPending());
    assertEquals(2, enqueued.size());
  }

  @Test
  void partialDeliveryMarksOnlyTheSuccessfulPrefixAsRelayedInOneBatch() {
    PermissionQueueService queue = mock(PermissionQueueService.class);
    InMemoryOutbox outbox = spy(new InMemoryOutbox());
    when(queue.enqueueEvent(any())).thenReturn(true, true, false);
    MutableClock clock = new MutableClock(100_000L);
    SearchPermissionEnqueueService service =
        new SearchPermissionEnqueueService(queue, outbox, Duration.ofSeconds(30), clock);
    for (int i = 0; i < 4; i++) service.resourceMoved("resource-" + i);
    List<String> expected = outbox.pending(2).stream().map(SearchPermissionOutbox.Entry::outboxId).toList();

    assertEquals(SearchPermissionEnqueueService.RelayResult.RETRY, service.relayPending());

    verify(outbox).markRelayed(eq(expected), eq(clock.millis()));
    assertEquals(List.of("resource-2", "resource-3"),
        outbox.pending(100, clock.millis() - 30_000L).stream().map(entry -> entry.event().getId()).toList());
  }

  @Test
  void markRelayedFailureRetainsEventsForSafeRedelivery() {
    PermissionQueueService queue = mock(PermissionQueueService.class);
    InMemoryOutbox outbox = spy(new InMemoryOutbox());
    when(queue.enqueueEvent(any())).thenReturn(true);
    doThrow(new IllegalStateException("Neo4j unavailable")).doCallRealMethod()
        .when(outbox).markRelayed(anyList(), anyLong());
    MutableClock clock = new MutableClock(100_000L);
    SearchPermissionEnqueueService service =
        new SearchPermissionEnqueueService(queue, outbox, Duration.ofSeconds(30), clock);
    service.resourceMoved("resource-1");

    assertThrows(IllegalStateException.class, service::relayPending);
    assertEquals(1, outbox.pending(100, clock.millis() - 30_000L).size());
    service.relayPending();
    assertEquals(0, outbox.pending(100, clock.millis() - 30_000L).size());
    verify(queue, times(2)).enqueueEvent(any());
  }

  @Test
  void managedRelayDrainsMoreThanOneBatchOnRestartWithoutWaitingFiveSeconds() throws Exception {
    InMemoryOutbox outbox = spy(new InMemoryOutbox());
    SearchPermissionEnqueueService previous = new SearchPermissionEnqueueService(mock(PermissionQueueService.class), outbox);
    for (int i = 0; i < 250; i++) previous.groupDeleted("group-" + i);
    PermissionQueueService queue = mock(PermissionQueueService.class);
    when(queue.enqueueEvent(any())).thenReturn(true);
    CountDownLatch drained = new CountDownLatch(1);
    doAnswer(invocation -> {
      invocation.callRealMethod();
      if (outbox.pending(1, System.currentTimeMillis() - 30_000L).isEmpty()) drained.countDown();
      return null;
    }).when(outbox).markRelayed(anyList(), anyLong());

    try (SearchPermissionEnqueueService restarted = new SearchPermissionEnqueueService(queue, outbox)) {
      restarted.start();
      restarted.start();
      assertTrue(drained.await(3, TimeUnit.SECONDS), "a backlog must drain without a five-second pause per batch");
      verify(outbox, times(3)).markRelayed(anyList(), anyLong());
      verify(queue, times(250)).enqueueEvent(any());
    }
  }

  @Test
  void blockedRelayDoesNotBlockNewMutationsAndShutdownInterruptsIt() throws Exception {
    PermissionQueueService queue = mock(PermissionQueueService.class);
    InMemoryOutbox outbox = new InMemoryOutbox();
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch interrupted = new CountDownLatch(1);
    when(queue.enqueueEvent(any())).thenAnswer(invocation -> {
      entered.countDown();
      try {
        new CountDownLatch(1).await();
      } catch (InterruptedException e) {
        interrupted.countDown();
        Thread.currentThread().interrupt();
      }
      return false;
    });
    SearchPermissionEnqueueService service = new SearchPermissionEnqueueService(queue, outbox);
    try {
      service.resourceMoved("resource-1");
      service.start();
      assertTrue(entered.await(3, TimeUnit.SECONDS));
      assertTimeoutPreemptively(Duration.ofSeconds(1), () -> service.resourceMoved("resource-2"));
      assertEquals(2, outbox.count());
      assertTimeoutPreemptively(Duration.ofSeconds(2), service::close);
      assertEquals(0, interrupted.getCount());
      assertEquals(2, outbox.count(), "shutdown must preserve undelivered events");
      service.close();
      verify(queue).close();
      assertThrows(IllegalStateException.class, service::start);
    } finally {
      service.close();
    }
  }

  @Test
  void idleRelayWakesPromptlyForAnAppend() throws Exception {
    PermissionQueueService queue = mock(PermissionQueueService.class);
    InMemoryOutbox outbox = spy(new InMemoryOutbox());
    CountDownLatch readEmpty = new CountDownLatch(1);
    CountDownLatch delivered = new CountDownLatch(1);
    doAnswer(invocation -> {
      Object entries = invocation.callRealMethod();
      readEmpty.countDown();
      return entries;
    }).when(outbox).pending(anyInt(), anyLong());
    when(queue.enqueueEvent(any())).thenAnswer(invocation -> { delivered.countDown(); return true; });
    try (SearchPermissionEnqueueService service = new SearchPermissionEnqueueService(queue, outbox)) {
      service.start();
      assertTrue(readEmpty.await(3, TimeUnit.SECONDS));
      service.resourceMoved("resource-1");
      assertTrue(delivered.await(2, TimeUnit.SECONDS), "append should wake the idle relay");
    }
  }

  private static final class MutableClock extends Clock {
    private final AtomicLong millis;

    MutableClock(long initialMillis) {
      this.millis = new AtomicLong(initialMillis);
    }

    void advanceMillis(long delta) {
      millis.addAndGet(delta);
    }

    @Override
    public ZoneOffset getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochMilli(millis.get());
    }
  }

  private static class InMemoryOutbox implements SearchPermissionOutbox {
    private final Map<String, SearchPermissionQueueEvent> entries = new LinkedHashMap<>();
    private final Map<String, Long> relayedAt = new HashMap<>();

    @Override
    public synchronized String append(SearchPermissionQueueEvent event) {
      String id = UUID.randomUUID().toString();
      entries.put(id, new SearchPermissionQueueEvent(event.getId(), event.getEventType(), id));
      return id;
    }

    @Override
    public synchronized List<Entry> pending(int limit, long relayedBeforeMillis) {
      List<Entry> pending = new ArrayList<>();
      entries.entrySet().stream()
          .filter(entry -> {
            Long relayed = relayedAt.get(entry.getKey());
            return relayed == null || relayed < relayedBeforeMillis;
          })
          .limit(limit)
          .forEach(entry -> pending.add(new Entry(entry.getKey(), entry.getValue())));
      return pending;
    }

    @Override
    public synchronized void markRelayed(List<String> outboxIds, long relayedAtMillis) {
      for (String id : outboxIds) {
        if (entries.containsKey(id)) {
          relayedAt.put(id, relayedAtMillis);
        }
      }
    }

    @Override
    public synchronized void remove(List<String> outboxIds) {
      outboxIds.forEach(id -> {
        entries.remove(id);
        relayedAt.remove(id);
      });
    }

    @Override
    public synchronized void quarantine(List<String> outboxIds, String reason) {
      remove(outboxIds);
    }

    @Override
    public void quarantineMalformed() { }

    @Override
    public synchronized long count() { return entries.size(); }

    @Override
    public void close() { }
  }
}
