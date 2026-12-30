package org.metadatacenter.server.search.permission;

import org.metadatacenter.server.search.SearchPermissionQueueEvent;

import java.util.List;
import org.jspecify.annotations.Nullable;

interface SearchPermissionOutbox extends AutoCloseable {

  record Entry(@Nullable String outboxId, SearchPermissionQueueEvent event) {
  }

  String append(SearchPermissionQueueEvent event);

  default List<Entry> pending(int limit) {
    return pending(limit, Long.MAX_VALUE);
  }

  /**
   * Pending entries eligible for relay: never relayed, or relayed before {@code relayedBeforeMillis}
   * without yet being removed by the worker after projection.
   */
  List<Entry> pending(int limit, long relayedBeforeMillis);

  /**
   * Records that these entries were handed to Redis at {@code relayedAtMillis} while keeping them
   * durable in the outbox until the worker removes them after projecting to search.
   */
  void markRelayed(List<String> outboxIds, long relayedAtMillis);

  void remove(List<String> outboxIds);

  void quarantine(List<String> outboxIds, String reason);

  void quarantineMalformed();

  long count();

  @Override
  void close();
}
