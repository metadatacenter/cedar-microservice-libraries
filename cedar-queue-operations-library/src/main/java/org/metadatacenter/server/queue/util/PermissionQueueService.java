package org.metadatacenter.server.queue.util;

import com.fasterxml.jackson.core.JsonProcessingException;
import org.metadatacenter.config.CacheServerPersistent;
import org.metadatacenter.server.search.SearchPermissionQueueEvent;
import org.metadatacenter.util.json.JsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.exceptions.JedisConnectionException;

public class PermissionQueueService extends QueueServiceWithBlockingQueue {

  private static final Logger log = LoggerFactory.getLogger(PermissionQueueService.class);

  public PermissionQueueService(CacheServerPersistent cacheConfig) {
    super(cacheConfig, SEARCH_PERMISSION_QUEUE_ID);
  }

  public boolean enqueueEvent(SearchPermissionQueueEvent event) {
    // This low-level Redis operation is best-effort and reports whether Redis accepted the event.
    // SearchPermissionEnqueueService retains the durable outbox entry until the worker finishes projecting it.
    String json;
    try {
      json = JsonMapper.STRICT_MAPPER.writeValueAsString(event);
    } catch (JsonProcessingException e) {
      log.error("The permission event could not be serialized. Dropping it.", e);
      return false;
    }
    for (int attempt = 0; attempt < 2; attempt++) {
      try (Jedis jedis = pool.getResource()) {
        jedis.rpush(queueName, json);
        return true;
      } catch (JedisConnectionException e) {
        // After a Redis restart the pool may still hold idle sockets from the previous process.
        // Evicting them and retrying once heals immediately when Redis is already back up.
        if (attempt == 0 && !pool.isClosed() && !Thread.currentThread().isInterrupted()) {
          pool.clear();
          continue;
        }
        reportDroppedEvent(log, "permission event", e);
        return false;
      } catch (Exception e) {
        reportDroppedEvent(log, "permission event", e);
        return false;
      }
    }
    return false;
  }
}
