package org.metadatacenter.server.logging;

import com.fasterxml.jackson.core.JsonProcessingException;
import io.dropwizard.hibernate.UnitOfWork;
import org.metadatacenter.server.logging.dao.ApplicationCypherLogDAO;
import org.metadatacenter.server.logging.dao.ApplicationRequestLogDAO;
import org.metadatacenter.server.logging.dbmodel.ApplicationCypherLog;
import org.metadatacenter.server.logging.dbmodel.ApplicationLogReceipt;
import org.metadatacenter.server.logging.dbmodel.ApplicationRequestLog;
import org.metadatacenter.server.logging.model.AppLogIdentity;
import org.metadatacenter.server.logging.model.AppLogMessage;
import org.metadatacenter.server.logging.model.AppLogParam;
import org.metadatacenter.server.logging.model.AppLogSubType;
import org.metadatacenter.server.logging.model.AppLogType;
import org.metadatacenter.util.json.JsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;

public class AppLoggerExecutorService {

  private static final Logger log = LoggerFactory.getLogger(AppLoggerExecutorService.class);

  private ApplicationRequestLogDAO requestLogDAO;
  private ApplicationCypherLogDAO cypherLogDAO;
  private final AtomicLong lateFragments = new AtomicLong();

  public AppLoggerExecutorService(ApplicationRequestLogDAO requestLogDAO,
                                  ApplicationCypherLogDAO cypherLogDAO) {
    this.requestLogDAO = requestLogDAO;
    this.cypherLogDAO = cypherLogDAO;
  }

  @UnitOfWork
  public void handleLog(AppLogMessage appLog) {
    apply(appLog);
  }

  /**
   * Handles a claimed batch in one transaction, in a fixed number of statements rather than several per message.
   *
   * <p>The batch claims and locks every receipt it carries in two statements, then creates and locks every request row
   * its unprocessed fragments need in two more. It merges the fragments into those rows in memory, in the order the
   * batch carries them, as {@link #handleLog} would one after another. It then writes the changed request rows, the new
   * Cypher rows and the changed receipts with one multi-row statement each. A batch of 200 messages therefore costs
   * about seven statements where it cost over a thousand, and each statement is a round trip to the log database.
   *
   * <p>The batch is all or nothing. A failure rolls every message back and the caller handles them one at a time, which
   * is also how a message that cannot be written is told from its neighbours. A message delivered twice costs nothing
   * extra: its receipt says it was processed, whether the first delivery was in an earlier batch or earlier in this one.
   */
  @UnitOfWork
  public void handleLogs(List<AppLogMessage> appLogs) {
    if (appLogs.isEmpty()) {
      return;
    }
    List<String> keys = appLogs.stream().map(AppLogIdentity::key).toList();
    Map<String, ApplicationLogReceipt> receipts = requestLogDAO.claimEvents(new TreeSet<>(keys));

    // A request's row exists once its receipt records a fragment, unless the prune has since removed it.
    SortedSet<String> create = new TreeSet<>();
    SortedSet<String> load = new TreeSet<>();
    for (int i = 0; i < appLogs.size(); i++) {
      AppLogMessage appLog = appLogs.get(i);
      ApplicationLogReceipt receipt = receiptOf(receipts, keys.get(i));
      if (appLog.getType() != AppLogType.CYPHER_QUERY && !receipt.isProcessed(appLog)) {
        load.add(appLog.getLocalRequestId());
        if (!receipt.hasRequestFragments()) {
          create.add(appLog.getLocalRequestId());
        }
      }
    }
    Map<String, ApplicationRequestLog> rows = requestLogDAO.lockRequests(create, load);

    Map<String, ApplicationRequestLog> changedRows = new TreeMap<>();
    Map<String, ApplicationLogReceipt> changedReceipts = new TreeMap<>();
    List<ApplicationCypherLog> cypherRows = new ArrayList<>();
    for (int i = 0; i < appLogs.size(); i++) {
      AppLogMessage appLog = appLogs.get(i);
      ApplicationLogReceipt receipt = receiptOf(receipts, keys.get(i));
      if (receipt.isProcessed(appLog)) {
        continue;
      }
      if (appLog.getType() == AppLogType.CYPHER_QUERY) {
        cypherRows.add(ApplicationCypherLog.fromAppCypherLog(appLog));
      } else {
        ApplicationRequestLog row = rows.get(appLog.getLocalRequestId());
        if (row != null && merge(row, appLog)) {
          changedRows.put(row.getLocalRequestId(), row);
        }
      }
      receipt.markProcessed(appLog);
      changedReceipts.put(receipt.getEventKey(), receipt);
    }
    requestLogDAO.writeRequests(changedRows.values());
    cypherLogDAO.createAll(cypherRows);
    requestLogDAO.writeReceipts(changedReceipts.values());
  }

  private void apply(AppLogMessage appLog) {
    var receipt = requestLogDAO.claimEvent(appLog);
    if (receipt.isProcessed(appLog)) return;
    if (appLog.getType() == AppLogType.CYPHER_QUERY) {
      cypherLogDAO.create(ApplicationCypherLog.fromAppCypherLog(appLog));
    } else {
      ApplicationRequestLog row = requestLogDAO.lockOrCreate(appLog.getLocalRequestId(), receipt.hasRequestFragments());
      if (row != null) {
        merge(row, appLog);
      }
    }
    // Dirty checking writes both the request fragment and its receipt in this UnitOfWork.
    receipt.markProcessed(appLog);
  }

  /** Merges a request fragment into its row, and returns whether the row changed. */
  private boolean merge(ApplicationRequestLog row, AppLogMessage appLog) {
    boolean wasAggregated = row.wasAggregated();
    boolean changed = false;
    if (appLog.getType() == AppLogType.REQUEST_FILTER && appLog.getSubType() == AppLogSubType.START) {
      changed = row.mergeFilterStartLog(appLog);
    } else if (appLog.getType() == AppLogType.REQUEST_FILTER && appLog.getSubType() == AppLogSubType.END) {
      changed = row.mergeEndLog(appLog);
    } else if (appLog.getType() == AppLogType.REQUEST_HANDLER) {
      changed = row.mergeStartLog(appLog);
    } else if (appLog.getType() == AppLogType.RESPONSE_EXCEPTION) {
      try {
        row.setErrorPack(JsonMapper.STRICT_MAPPER.writeValueAsString(appLog.getParamAsMap(AppLogParam.EXCEPTION)));
        changed = true;
      } catch (JsonProcessingException e) {
        throw new AppLogNotRetryableException("Cannot serialize log exception", e);
      }
    }
    if (changed && wasAggregated) {
      // The live aggregator folds a request once both filters have logged it, so the handler's START fragment
      // or an exception can arrive after its row was folded, typically when a dead-lettered fragment is replayed.
      // The raw row takes the fragment, the rollups keep the request as it was folded: its count, status and
      // hour are right; its handler class, user, handler time and, without a status, its error flag are not.
      // Refusing the fragment (2.9.25) could never succeed and only parked it in the dead-letter queue.
      long total = lateFragments.incrementAndGet();
      log.warn("A late {}/{} fragment of request {} was merged after the request was aggregated; its rollups "
          + "do not include it ({} since start)", appLog.getType().getValue(), appLog.getSubType().getValue(),
          appLog.getLocalRequestId(), total);
    }
    return changed;
  }

  /** Fragments merged into a request after it was aggregated, since this service started. */
  public long getLateFragmentCount() {
    return lateFragments.get();
  }

  /** The receipt the claim answered for a key. The claim answers one for every key it is given. */
  private static ApplicationLogReceipt receiptOf(Map<String, ApplicationLogReceipt> receipts, String key) {
    ApplicationLogReceipt receipt = receipts.get(key);
    if (receipt == null) {
      throw new IllegalStateException("The claim answered no receipt for " + key);
    }
    return receipt;
  }
}
