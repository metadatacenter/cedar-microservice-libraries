package org.metadatacenter.server.logging.dao;

import io.dropwizard.hibernate.AbstractDAO;
import org.hibernate.SessionFactory;
import org.hibernate.query.Query;
import org.metadatacenter.server.logging.dbmodel.ApplicationRequestLog;
import org.metadatacenter.server.logging.dbmodel.ApplicationLogReceipt;
import org.metadatacenter.server.logging.model.AppLogIdentity;
import org.metadatacenter.server.logging.model.AppLogMessage;
import jakarta.persistence.LockModeType;

import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Root;
import org.metadatacenter.server.logging.dbmodel.LogColumn;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedSet;
import org.jspecify.annotations.Nullable;

public class ApplicationRequestLogDAO extends AbstractDAO<ApplicationRequestLog> {

  public ApplicationRequestLogDAO(SessionFactory factory) {
    super(factory);
  }

  /** Upsert obtains a database lock even when another consumer is inserting the same identity. */
  public ApplicationLogReceipt claimEvent(AppLogMessage message) {
    String key = AppLogIdentity.key(message);
    currentSession().createNativeMutationQuery("INSERT INTO log_event_receipt (eventKey, processed, requestPhases) VALUES (:key, false, 0) "
        + "ON DUPLICATE KEY UPDATE eventKey = eventKey").setParameter("key", key).executeUpdate();
    return currentSession().find(ApplicationLogReceipt.class, key, LockModeType.PESSIMISTIC_WRITE);
  }

  /** A fragment can arrive first; all writers serialize on the same skeleton row. */
  public ApplicationRequestLog lockOrCreate(@Nullable String localRequestId, boolean alreadyCreated) {
    // claimEvent owns the request receipt lock. Once its raw row was pruned, a newly arriving
    // exception may acknowledge its phase but must not create an incomplete replacement row.
    if (!alreadyCreated) {
      currentSession().createNativeMutationQuery("INSERT INTO log_request "
          + "(localRequestId, handlerDuration, preHandlerDuration, lineNumber) VALUES (:id, 0, 0, 0) "
          + "ON DUPLICATE KEY UPDATE id = id").setParameter("id", localRequestId).executeUpdate();
    }
    return currentSession().createQuery("FROM ApplicationRequestLog WHERE localRequestId = :id", ApplicationRequestLog.class)
        .setParameter("id", localRequestId).setLockMode(LockModeType.PESSIMISTIC_WRITE).uniqueResult();
  }

  /** The columns of a request's skeleton row, which {@link #lockOrCreate} and {@link #lockRequests} insert. */
  private static final List<LogColumn<String>> SKELETON_COLUMNS = List.of(
      new LogColumn<>("localRequestId", String.class, id -> id),
      new LogColumn<>("handlerDuration", Long.class, id -> 0L),
      new LogColumn<>("preHandlerDuration", Long.class, id -> 0L),
      new LogColumn<>("lineNumber", Integer.class, id -> 0));

  /**
   * {@link #claimEvent} for a whole batch: creates the receipts that do not exist and locks them all, in two
   * statements. Keys are claimed in sorted order, so two consumers claiming overlapping batches take their locks in the
   * same order. The receipts come back as values, not entities: the caller updates them in memory and writes the
   * changed ones back with {@link #writeReceipts}.
   */
  public Map<String, ApplicationLogReceipt> claimEvents(SortedSet<String> keys) {
    Map<String, ApplicationLogReceipt> receipts = new HashMap<>();
    if (keys.isEmpty()) {
      return receipts;
    }
    List<ApplicationLogReceipt> unclaimed = keys.stream().map(key -> new ApplicationLogReceipt(key, false, 0)).toList();
    MultiRowInsert.write(currentSession(), "log_event_receipt", ApplicationLogReceipt.WRITTEN_COLUMNS, unclaimed,
        " ON DUPLICATE KEY UPDATE eventKey = eventKey");
    List<Object[]> rows = currentSession().createNativeQuery("SELECT eventKey, processed, requestPhases "
            + "FROM log_event_receipt WHERE eventKey IN (:keys) ORDER BY eventKey FOR UPDATE", Object[].class)
        .setParameterList("keys", keys).getResultList();
    for (Object[] row : rows) {
      String key = (String) row[0];
      receipts.put(key, new ApplicationLogReceipt(key, truth(row[1]), ((Number) row[2]).intValue()));
    }
    return receipts;
  }

  /**
   * {@link #lockOrCreate} for a whole batch: inserts the skeleton rows of the requests in {@code create}, then locks
   * and reads every row in {@code load}, in two statements. A request in {@code load} without a row had its row pruned
   * and is absent from the result. The rows come back detached, so the session writes nothing for them: the caller
   * merges into them and writes them back with {@link #writeRequests}.
   */
  public Map<String, ApplicationRequestLog> lockRequests(SortedSet<String> create, SortedSet<String> load) {
    Map<String, ApplicationRequestLog> rows = new HashMap<>();
    if (load.isEmpty()) {
      return rows;
    }
    MultiRowInsert.write(currentSession(), "log_request", SKELETON_COLUMNS, List.copyOf(create),
        " ON DUPLICATE KEY UPDATE id = id");
    List<ApplicationRequestLog> locked = currentSession().createQuery(
            "FROM ApplicationRequestLog WHERE localRequestId IN (:ids) ORDER BY localRequestId",
            ApplicationRequestLog.class)
        .setParameterList("ids", load).setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList();
    currentSession().clear();
    for (ApplicationRequestLog row : locked) {
      rows.put(row.getLocalRequestId(), row);
    }
    return rows;
  }

  /** Writes the rows back over the ones {@link #lockRequests} read, each matched by its id. */
  public int writeRequests(Collection<ApplicationRequestLog> rows) {
    return MultiRowInsert.write(currentSession(), "log_request", ApplicationRequestLog.WRITTEN_COLUMNS,
        List.copyOf(rows), MultiRowInsert.updateEveryColumnExcept(ApplicationRequestLog.WRITTEN_COLUMNS, "id"));
  }

  /** Writes the receipts back over the ones {@link #claimEvents} locked. */
  public int writeReceipts(Collection<ApplicationLogReceipt> receipts) {
    return MultiRowInsert.write(currentSession(), "log_event_receipt", ApplicationLogReceipt.WRITTEN_COLUMNS,
        List.copyOf(receipts), MultiRowInsert.updateEveryColumnExcept(ApplicationLogReceipt.WRITTEN_COLUMNS, "eventKey"));
  }

  private static boolean truth(Object value) {
    if (value instanceof Boolean flag) {
      return flag;
    }
    if (value instanceof Number number) {
      return number.intValue() != 0;
    }
    if (value instanceof byte[] bits) {
      return bits.length > 0 && bits[0] != 0;
    }
    throw new IllegalStateException("A receipt's processed flag reads as " + value);
  }

  public Long createOrUpdate(ApplicationRequestLog log) {
    return persist(log).getId();
  }

  public ApplicationRequestLog findByLocalRequestId(String localRequestId) {
    CriteriaBuilder builder = currentSession().getCriteriaBuilder();
    CriteriaQuery<ApplicationRequestLog> query = builder.createQuery(ApplicationRequestLog.class);
    Root<ApplicationRequestLog> root = query.from(ApplicationRequestLog.class);
    query.select(root);
    query.where(builder.equal(root.get("localRequestId"), localRequestId));
    Query<ApplicationRequestLog> q = currentSession().createQuery(query);
    return q.uniqueResult();
  }
}
