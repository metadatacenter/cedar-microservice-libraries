package org.metadatacenter.server.logging;

import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.server.logging.model.AppLogMessage;
import org.metadatacenter.server.logging.model.AppLogParam;
import org.metadatacenter.server.logging.model.AppLogSubType;
import org.metadatacenter.server.logging.model.AppLogType;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.metadatacenter.server.logging.EmbeddedLogStore.at;
import static org.metadatacenter.server.logging.LogAggregationStoreTest.cypher;
import static org.metadatacenter.server.logging.LogAggregationStoreTest.exception;
import static org.metadatacenter.server.logging.LogAggregationStoreTest.request;

/**
 * The worker writes a claimed batch of application log messages in one transaction and a fixed number of statements,
 * and falls back to one message at a time when the batch fails. Both paths must leave the log database exactly as
 * the other would: the same request rows, the same Cypher rows and the same receipts, whatever the batch carries.
 */
@Tag("integration")
class AppLogBatchStoreTest {

  private static final Instant DAY = Instant.parse("2026-03-10T00:00:00Z");

  private static final String REQUESTS = "SELECT globalRequestId, localRequestId, systemComponentName, type, subType, "
      + "globalRequestIdSource, userId, clientSessionId, jwtTokenHash, apiKeyHash, authSource, status, requestTime, "
      + "startTime, endTime, handlerDuration, preHandlerDuration, methodName, className, lineNumber, httpMethod, path, "
      + "queryParameters, errorPack, aggregatedAt FROM log_request ORDER BY localRequestId";
  private static final String QUERIES = "SELECT globalRequestId, localRequestId, systemComponentName, duration, logTime, "
      + "startTime, endTime, original, runnable, interpolated, parameters, methodName, className, lineNumber, operation, "
      + "runnableHash, parametersHash, aggregatedAt FROM log_cypher ORDER BY logTime, runnableHash, localRequestId";
  private static final String RECEIPTS = "SELECT eventKey, processed, requestPhases FROM log_event_receipt "
      + "ORDER BY eventKey";

  private EmbeddedLogStore store;

  @BeforeEach
  void startTheStore() {
    store = EmbeddedLogStore.start();
  }

  @Test
  void aBatchLeavesTheStoreAsTheMessagesWrittenOneAtATimeLeaveIt() {
    Workload workload = new Workload(new Random(18));

    long lateBefore = store.writer.getLateFragmentCount();
    workload.prepare(store);
    workload.messages.forEach(store.writer::handleLog);
    long lateOneAtATime = store.writer.getLateFragmentCount() - lateBefore;
    List<List<Object>> requests = table(REQUESTS);
    List<List<Object>> queries = table(QUERIES);
    List<List<Object>> receipts = table(RECEIPTS);

    store.clear();
    lateBefore = store.writer.getLateFragmentCount();
    workload.prepare(store);
    for (int first = 0; first < workload.messages.size(); first += 37) {
      store.writer.handleLogs(workload.messages.subList(first, Math.min(first + 37, workload.messages.size())));
    }

    assertTrue(requests.size() > 50 && queries.size() > 50, "the workload writes enough rows to compare");
    assertEquals(requests, table(REQUESTS), "the request rows");
    assertEquals(queries, table(QUERIES), "the Cypher rows");
    assertEquals(receipts, table(RECEIPTS), "the receipts");
    assertEquals(lateOneAtATime, store.writer.getLateFragmentCount() - lateBefore, "the late fragments counted");
    assertTrue(lateOneAtATime > 0, "the workload carries a late fragment");
  }

  @Test
  void aBatchOfTwoHundredMessagesTakesAHandfulOfStatements() {
    List<AppLogMessage> messages = new ArrayList<>();
    for (int r = 0; messages.size() < 200; r++) {
      Instant at = DAY.plusSeconds(r);
      messages.addAll(request("r-" + r, at, 20, 200));
      messages.add(cypher(at.plusMillis(1), "MATCH (n) RETURN n", "h-" + r, 3, "r-" + r));
    }
    List<AppLogMessage> batch = messages.subList(0, 200);

    long statements = statementsFor(() -> store.writer.handleLogs(batch));
    store.clear();
    long oneAtATime = statementsFor(() -> batch.forEach(store.writer::handleLog));

    assertTrue(statements <= 8, "a batch costs a fixed number of statements, not " + statements);
    assertTrue(oneAtATime >= 100 * statements, "one at a time costs " + oneAtATime);
  }

  @Test
  void aBatchTooLargeForOneStatementIsWrittenInSeveral() {
    String trace = "x".repeat(400_000);
    List<AppLogMessage> messages = new ArrayList<>();
    for (int r = 0; r < 12; r++) {
      messages.addAll(request("big-" + r, DAY.plusSeconds(r), 20, 500));
      messages.add(at(DAY.plusSeconds(r).plusMillis(1), new AppLogMessage(SystemComponent.SERVER_RESOURCE,
          AppLogType.RESPONSE_EXCEPTION, AppLogSubType.FULL, "g-big-" + r, "big-" + r)
          .param(AppLogParam.EXCEPTION, Map.of("message", trace + r))));
    }

    long statements = statementsFor(() -> store.writer.handleLogs(messages));

    assertTrue(statements > 8, "the request rows were split across statements, " + statements + " in all");
    assertEquals(12, store.count("SELECT COUNT(*) FROM log_request WHERE LENGTH(errorPack) > 400000"));
  }

  private long statementsFor(Runnable work) {
    Statistics statistics = store.sessionFactory.getStatistics();
    statistics.setStatisticsEnabled(true);
    statistics.clear();
    try {
      work.run();
      return statistics.getPrepareStatementCount();
    } finally {
      statistics.setStatisticsEnabled(false);
    }
  }

  private List<List<Object>> table(String sql) {
    List<List<Object>> rows = new ArrayList<>();
    for (Object[] row : store.rows(sql)) {
      List<Object> values = new ArrayList<>();
      for (Object value : row) {
        values.add(value instanceof byte[] bytes ? Arrays.toString(bytes) : value);
      }
      rows.add(values);
    }
    return rows;
  }

  /**
   * Messages as the queue delivers them after a busy period and a few replays: requests whose fragments arrive out of
   * order and split across batches, fragments delivered twice, requests that end without a handler or with an
   * exception, the queries those requests ran, a request whose row the prune has removed, and a fragment that arrives
   * after its request was aggregated. {@link #prepare} writes what an earlier batch had already written.
   */
  private static final class Workload {

    final List<AppLogMessage> messages = new ArrayList<>();
    private final List<Consumer<EmbeddedLogStore>> preparation = new ArrayList<>();

    Workload(Random random) {
      for (int r = 0; r < 70; r++) {
        String id = "r-" + r;
        Instant at = DAY.plus(r, ChronoUnit.SECONDS);
        List<AppLogMessage> fragments = new ArrayList<>(request(id, at, 10 + random.nextInt(500),
            random.nextInt(6) == 0 ? 500 : 200));
        if (random.nextInt(8) == 0) {
          fragments.remove(1);
        }
        if (random.nextInt(5) == 0) {
          fragments.add(exception(id, at.plusMillis(3)));
        }
        for (int q = random.nextInt(3); q > 0; q--) {
          fragments.add(cypher(at.plusMillis(q), "MATCH (n {id: $id}) RETURN n", "h-" + random.nextInt(9),
              1 + random.nextInt(40), id));
        }
        if (random.nextInt(10) == 0) {
          AppLogMessage written = fragments.remove(0);
          preparation.add(store -> store.writer.handleLog(written));
        }
        Collections.shuffle(fragments, random);
        if (random.nextInt(6) == 0) {
          fragments.add(fragments.get(random.nextInt(fragments.size())));
        }
        messages.addAll(fragments);
      }
      // Interleave neighbouring requests, as concurrent requests interleave on the queue.
      for (int i = 0; i + 1 < messages.size(); i += 2) {
        if (random.nextBoolean()) {
          Collections.swap(messages, i, i + 1);
        }
      }

      List<AppLogMessage> pruned = request("pruned", DAY.minus(40, ChronoUnit.DAYS), 30, 200);
      preparation.add(store -> {
        store.writer.handleLog(pruned.get(0));
        store.execute("DELETE FROM log_request WHERE localRequestId = 'pruned'");
      });
      messages.add(5, pruned.get(1));
      messages.add(60, pruned.get(2));

      List<AppLogMessage> folded = request("folded", DAY.minus(1, ChronoUnit.HOURS), 30, 200);
      preparation.add(store -> {
        store.writer.handleLog(folded.get(0));
        store.writer.handleLog(folded.get(2));
        store.execute("UPDATE log_request SET aggregatedAt = '2026-03-10 01:00:00' WHERE localRequestId = 'folded'");
      });
      messages.add(30, folded.get(1));
      messages.add(31, folded.get(1));
    }

    void prepare(EmbeddedLogStore store) {
      preparation.forEach(step -> step.accept(store));
    }
  }
}
