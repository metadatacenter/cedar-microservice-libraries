package org.metadatacenter.server.neo4j.proxy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.exc.InvalidTypeIdException;
import org.apache.commons.codec.digest.DigestUtils;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.CedarTestRuntime;
import org.metadatacenter.id.CedarResourceId;
import org.metadatacenter.model.CedarResource;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.RelationLabel;
import org.metadatacenter.model.folderserver.FolderServerArc;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.model.folderserver.result.ResultTuple;
import org.metadatacenter.server.logging.AppLogger;
import org.metadatacenter.server.GraphWrite;
import org.metadatacenter.server.ResourcePage;
import org.metadatacenter.server.SiblingNameConflictException;
import org.metadatacenter.server.logging.filter.LoggingContext;
import org.metadatacenter.server.logging.filter.ThreadLocalRequestIdHolder;
import org.metadatacenter.server.logging.model.AppLogMessage;
import org.metadatacenter.server.logging.model.AppLogParam;
import org.metadatacenter.server.logging.model.AppLogSubType;
import org.metadatacenter.server.logging.model.AppLogType;
import org.metadatacenter.server.neo4j.CypherQuery;
import org.metadatacenter.server.neo4j.CypherQueryLiteral;
import org.metadatacenter.server.neo4j.CypherQueryWithParameters;
import org.metadatacenter.server.neo4j.GraphTransactionTimeouts;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.neo4j.cypher.query.CypherQueryBuilderResource;
import org.metadatacenter.server.neo4j.log.CypherQueryLog;
import org.metadatacenter.server.neo4j.parameter.CypherParameters;
import org.metadatacenter.server.neo4j.parameter.ParameterPlaceholder;
import org.metadatacenter.server.neo4j.util.Neo4JUtil;
import org.metadatacenter.util.json.JsonMapper;
import org.neo4j.driver.*;
import org.neo4j.driver.exceptions.ClientException;
import org.neo4j.driver.types.Node;
import org.neo4j.driver.types.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

public abstract class AbstractNeo4JProxy {

  protected final Neo4JProxies proxies;
  protected final CedarConfig cedarConfig;

  /**
   * The driver the proxy set owns, shared by every proxy in it. A Neo4j driver is a connection pool
   * and its Netty event loops, and is designed to be held once per database and used from every
   * thread; one per proxy meant twelve pools per service, each warming its own connections while
   * none benefited from another's.
   */
  protected final Driver driver;

  protected static final Logger log = LoggerFactory.getLogger(AbstractNeo4JProxy.class);

  /** The code Neo4j gives a query that matched a node which another transaction then deleted. */
  private static final String DELETED_DURING_READ = "Neo.ClientError.Statement.EntityNotFound";

  private static final int MAX_READ_ATTEMPTS = 5;

  protected AbstractNeo4JProxy(Neo4JProxies proxies, CedarConfig cedarConfig) {
    this.proxies = proxies;
    this.cedarConfig = cedarConfig;
    this.driver = proxies.driver;
  }

  /**
   * Reads the revision yielded by a write-lock query.
   * <p>
   * A writer can match a node and then wait for its lock while another transaction deletes that
   * node. Neo4j may complete the waiting query with a row whose revision value is {@code NULL}, not
   * with an empty result. Treat both forms as a missing aggregate; coercing the null value with
   * {@code asLong()} turns an ordinary update-versus-delete race into a server error.
   */
  protected static OptionalLong readLockedRevision(Result result) {
    if (!result.hasNext()) {
      return OptionalLong.empty();
    }
    Value revision = result.next().get("revision");
    return revision.isNull() ? OptionalLong.empty() : OptionalLong.of(revision.asLong());
  }

  private void reportQueryError(ClientException ex, CypherQuery q) {
    List<String> parameterNames = List.of();
    if (q instanceof CypherQueryWithParameters) {
      parameterNames = ((CypherQueryWithParameters) q).getParameterMap().keySet().stream().sorted().toList();
    }
    if (GraphTransactionTimeouts.isTimeout(ex.code())) {
      log.error("Cypher query exceeded its transaction time limit; parameter names={}", parameterNames, ex);
    } else {
      log.error("Error executing Cypher query; parameter names={}", parameterNames, ex);
    }
    if (isSiblingNameConstraintViolation(ex)) {
      throw new SiblingNameConflictException(ex);
    }
    throw new RuntimeException("Error executing Cypher query:" + ex.getMessage(), ex);
  }

  private boolean isSiblingNameConstraintViolation(ClientException ex) {
    String code = ex.code();
    String message = ex.getMessage();
    boolean constraintViolation = code != null && (code.endsWith("ConstraintValidationFailed")
        || code.endsWith("ConstraintViolation"));
    return constraintViolation && message != null
        && message.contains(Neo4JUtil.escapePropertyName(NodeProperty.NAME_LOWER.getValue()))
        && (message.contains(Neo4JUtil.escapePropertyName(NodeProperty.PARENT_FOLDER_ID.getValue()))
            || message.contains(Neo4JUtil.escapePropertyName(NodeProperty.PARENT_CATEGORY_ID.getValue())));
  }

  protected boolean executeWrite(CypherQuery q, String eventDescription) {
    boolean result = false;
    CypherQueryLog queryLog = null;
    try (Session session = driver.session()) {
      switch (q) {
        case CypherQueryWithParameters qp -> {
          final String runnableQuery = qp.getRunnableQuery();
          final Map<String, Object> parameterMap = qp.getParameterMap();
          queryLog = prepareQueryLog("write", qp);
          result = session.writeTransaction(tx -> {
            tx.run(runnableQuery, parameterMap);
            return true;
          }, GraphTransactionTimeouts.request());
        }
        case CypherQueryLiteral literal -> {
          final String runnableQuery = literal.getRunnableQuery();
          queryLog = prepareQueryLog("write", literal);
          result = session.writeTransaction(tx -> {
            tx.run(runnableQuery);
            return true;
          }, GraphTransactionTimeouts.request());
        }
      }
    } catch (ClientException ex) {
      log.error("Error while " + eventDescription, ex);
      reportQueryError(ex, q);
    } finally {
      if (queryLog != null) {
        commitQueryLog(queryLog);
      }
    }
    return result;
  }

  /**
   * Runs several queries inside one write transaction, so a change that spans more than one statement
   * either lands whole or not at all. {@link #executeWrite} opens a transaction per query and cannot
   * give that guarantee: a failure partway through a sequence leaves the earlier statements committed.
   */
  protected boolean executeWriteBatch(List<CypherQuery> queries, String eventDescription) {
    if (queries.isEmpty()) {
      return true;
    }
    boolean result = false;
    List<CypherQueryLog> queryLogs = new ArrayList<>(queries.size());
    try (Session session = driver.session()) {
      result = session.writeTransaction(tx -> {
        // The driver retries a transaction on a transient failure, re-running every query in it.
        // Clearing here keeps the logs describing the attempt that actually committed.
        queryLogs.clear();
        for (CypherQuery q : queries) {
          if (q instanceof CypherQueryWithParameters qp) {
            queryLogs.add(prepareQueryLog("writeBatch", qp));
            tx.run(qp.getRunnableQuery(), qp.getParameterMap());
          } else {
            queryLogs.add(prepareQueryLog("writeBatch", q));
            tx.run(q.getRunnableQuery());
          }
        }
        return true;
      }, GraphTransactionTimeouts.request());
    } catch (ClientException ex) {
      log.error("Error while " + eventDescription, ex);
      reportQueryError(ex, queries.get(0));
    } finally {
      queryLogs.forEach(this::commitQueryLog);
    }
    return result;
  }

  /**
   * Runs caller-supplied work inside one write transaction. A read and the write that depends on it
   * belong together whenever the change between them has to be computed in Java rather than
   * expressed in Cypher: run as separate transactions, another writer lands in between and the
   * second transaction writes back a value derived from a state that no longer holds.
   * <p>
   * The work may be retried by the driver after a transient failure, so it must be free of side
   * effects outside the transaction.
   */
  protected <T> T executeInWriteTransaction(Function<Transaction, T> work, String eventDescription) {
    try (Session session = driver.session()) {
      return session.writeTransaction(work::apply, GraphTransactionTimeouts.request());
    } catch (ClientException ex) {
      log.error("Error while " + eventDescription, ex);
      if (isSiblingNameConstraintViolation(ex)) {
        throw new SiblingNameConflictException(ex);
      }
      throw new RuntimeException("Error while " + eventDescription + ": " + ex.getMessage(), ex);
    }
  }

  /**
   * Runs a change and the write a caller added to it in one transaction, then tells the caller's write that both
   * have committed. Work that answers null or false changed nothing, so nothing is written with it.
   */
  protected <T> T executeInWriteTransaction(Function<Transaction, T> change, GraphWrite alongside,
                                            String eventDescription) {
    T result = executeInWriteTransaction(tx -> {
      T changed = change.apply(tx);
      if (hasChanged(changed)) alongside.writeIn(tx);
      return changed;
    }, eventDescription);
    if (hasChanged(result)) alongside.afterCommit();
    return result;
  }

  private static boolean hasChanged(@Nullable Object result) {
    return result != null && !Boolean.FALSE.equals(result);
  }

  /** Runs caller-supplied work against one consistent read transaction. */
  protected <T> T executeInReadTransaction(Function<Transaction, T> work, String eventDescription) {
    try (Session session = driver.session()) {
      return readPastDeletions(session, work::apply, GraphTransactionTimeouts.request());
    } catch (ClientException ex) {
      log.error("Error while " + eventDescription, ex);
      throw new RuntimeException("Error while " + eventDescription + ": " + ex.getMessage(), ex);
    }
  }

  /**
   * Runs one query on an already-open transaction and returns the single resource it yields.
   * <p>
   * Neo4j takes a node's write lock when a statement writes it, never when one merely reads it, so a
   * value that must still hold at write time has to be read by a writing statement. A plain MATCH
   * placed first inside the transaction would not serialize anything.
   */
  protected <T extends CedarResource> @Nullable T runInTransactionGetOne(Transaction tx, CypherQuery q, Class<T> type) {
    CypherQueryLog queryLog = null;
    try {
      org.neo4j.driver.Record record;
      if (q instanceof CypherQueryWithParameters qp) {
        queryLog = prepareQueryLog("inTransaction", qp);
        Result result = tx.run(qp.getRunnableQuery(), qp.getParameterMap());
        record = result.hasNext() ? result.next() : null;
      } else {
        queryLog = prepareQueryLog("inTransaction", q);
        Result result = tx.run(q.getRunnableQuery());
        record = result.hasNext() ? result.next() : null;
      }
      return extractClassFromRecord(record, type);
    } finally {
      if (queryLog != null) {
        commitQueryLog(queryLog);
      }
    }
  }

  private CypherQueryLog prepareQueryLog(String operation, CypherQueryWithParameters qp) {
    CypherQueryLog log = new CypherQueryLog(operation,
        qp.getOriginalQuery(),
        qp.getRunnableQuery(),
        qp.getParameterMap(),
        qp.getInterpolatedParamsQuery());
    log.setStart(Instant.now());
    return log;
  }

  private CypherQueryLog prepareQueryLog(String operation, CypherQuery q) {
    CypherQueryLog log = new CypherQueryLog(operation,
        q.getOriginalQuery(),
        q.getRunnableQuery(),
        null,
        q.getRunnableQuery());
    log.setStart(Instant.now());
    return log;
  }

  private void commitQueryLog(CypherQueryLog log) {
    log.setEnd(Instant.now());

    String paramMapString = null;
    try {
      paramMapString = JsonMapper.PRETTY_MAPPER.writeValueAsString(log.getParameterMap());
    } catch (JsonProcessingException e) {
      // Qualified because the CypherQueryLog parameter above shadows the logger field.
      AbstractNeo4JProxy.log.error("Could not serialize the Cypher parameter map for the query log", e);
      // A placeholder rather than null: paramMapString is passed to DigestUtils.md5Hex below, which
      // throws on null, and recording a query must never be able to fail the query itself.
      paramMapString = "<unserializable parameter map>";
    }

    LoggingContext loggingContext = ThreadLocalRequestIdHolder.getLoggingContext();
    String globalRequestId = null;
    String localRequestId = null;
    if (loggingContext != null) {
      globalRequestId = loggingContext.getGlobalRequestId();
      localRequestId = loggingContext.getLocalRequestId();
    }

    AppLogMessage appLog =
        AppLogger.message(AppLogType.CYPHER_QUERY, AppLogSubType.FULL, globalRequestId, localRequestId)
            .param(AppLogParam.ORIGINAL_QUERY, log.getOriginalQuery())
            .param(AppLogParam.RUNNABLE_QUERY, log.getRunnableQuery())
            .param(AppLogParam.INTERPOLATED_QUERY, log.getRunnableQuery())
            .param(AppLogParam.QUERY_PARAMETERS, redactedParameterMap(log.getParameterMap()))
            .param(AppLogParam.RUNNABLE_QUERY_HASH, DigestUtils.md5Hex(log.getRunnableQuery()))
            .param(AppLogParam.QUERY_PARAMETERS_HASH, DigestUtils.md5Hex(paramMapString))
            .param(AppLogParam.OPERATION, log.getOperation());
    appLog.setStartTime(log.getStart());
    appLog.setEndTime(log.getEnd());
    appLog.setDuration(Duration.between(log.getStart(), log.getEnd()));

    StackTraceElement[] stackTrace = Thread.currentThread().getStackTrace();
    int count = 0;
    for (int i = stackTrace.length - 1; i >= 0; i--) {
      StackTraceElement ste = stackTrace[i];
      if (count == 0 && (ste.getClassName().contains("Neo4JUser") || ste.getClassName().contains("Neo4JProxy"))) {
        appLog.param(AppLogParam.CLASS_NAME, ste.getClassName());
        appLog.param(AppLogParam.METHOD_NAME, ste.getMethodName());
        appLog.param(AppLogParam.LINE_NUMBER, ste.getLineNumber());
        count++;
      }
    }
    appLog.enqueue();
  }

  static @Nullable Map<String, Object> redactedParameterMap(@Nullable Map<String, Object> parameterMap) {
    if (parameterMap == null) {
      return null;
    }
    Map<String, Object> redacted = new LinkedHashMap<>();
    parameterMap.keySet().stream().sorted().forEach(name -> redacted.put(name, "<redacted>"));
    return redacted;
  }

  protected <T extends CedarResource> @Nullable T executeWriteGetOne(CypherQuery q, Class<T> type) {
    org.neo4j.driver.Record record = null;
    CypherQueryLog queryLog = null;
    try (Session session = driver.session()) {
      switch (q) {
        case CypherQueryWithParameters qp -> {
          final String runnableQuery = qp.getRunnableQuery();
          final Map<String, Object> parameterMap = qp.getParameterMap();
          queryLog = prepareQueryLog("writeGetOne", qp);
          record = session.writeTransaction(tx -> {
            Result result = tx.run(runnableQuery, parameterMap);
            return result.hasNext() ? result.next() : null;
          }, GraphTransactionTimeouts.request());
        }
        case CypherQueryLiteral literal -> {
          final String runnableQuery = literal.getRunnableQuery();
          queryLog = prepareQueryLog("writeGetOne", literal);
          record = session.writeTransaction(tx -> {
            Result result = tx.run(runnableQuery);
            return result.hasNext() ? result.next() : null;
          }, GraphTransactionTimeouts.request());
        }
      }
    } catch (ClientException ex) {
      reportQueryError(ex, q);
    } finally {
      if (queryLog != null) {
        commitQueryLog(queryLog);
      }
    }

    return extractClassFromRecord(record, type);
  }

  private <T extends CedarResource> @Nullable T extractClassFromRecord(org.neo4j.driver.@Nullable Record record, Class<T> type) {
    if (record != null) {
      Node n = record.get(0).asNode();
      if (n != null) {
        JsonNode node = JsonMapper.STRICT_MAPPER.valueToTree(n.asMap());
        return buildClass(node, type);
      }
    }
    return null;
  }

  /**
   * Runs a read, and runs it again when Neo4j reports that a node the query matched was deleted before
   * the query finished with it. A read changes nothing, so the next one answers from the graph after the
   * deletion. The attempts are limited, since each further deletion can fail another read.
   */
  private <R extends @Nullable Object> R readPastDeletions(Session session, TransactionWork<R> work,
                                                           TransactionConfig txConfig) {
    for (int attempt = 1; ; attempt++) {
      try {
        return session.readTransaction(work, txConfig);
      } catch (ClientException ex) {
        if (attempt == MAX_READ_ATTEMPTS || !DELETED_DURING_READ.equals(ex.code())) {
          throw ex;
        }
      }
    }
  }

  private org.neo4j.driver.@Nullable Record executeQueryGetRecord(Session session, CypherQuery q) {
    org.neo4j.driver.Record record = null;
    CypherQueryLog queryLog = null;
    switch (q) {
      case CypherQueryWithParameters qp -> {
        final String runnableQuery = qp.getRunnableQuery();
        final Map<String, Object> parameterMap = qp.getParameterMap();
        queryLog = prepareQueryLog("getRecord", qp);
        record = readPastDeletions(session, tx -> {
          Result result = tx.run(runnableQuery, parameterMap);
          return result.hasNext() ? result.next() : null;
        }, GraphTransactionTimeouts.request());
      }
      case CypherQueryLiteral literal -> {
        final String runnableQuery = literal.getRunnableQuery();
        queryLog = prepareQueryLog("getRecord", literal);
        record = readPastDeletions(session, tx -> {
          Result result = tx.run(runnableQuery);
          return result.hasNext() ? result.next() : null;
        }, GraphTransactionTimeouts.request());
      }
    }
    if (queryLog != null) {
      commitQueryLog(queryLog);
    }
    return record;
  }

  protected long executeReadGetLong(CypherQuery q) {
    try (Session session = driver.session()) {
      org.neo4j.driver.Record record = executeQueryGetRecord(session, q);
      if (record != null) {
        Value value = record.get(0);
        value.type().name();
        if (value.type().equals(driver.defaultTypeSystem().INTEGER())) {
          return value.asLong();
        }
      }
    } catch (ClientException ex) {
      reportQueryError(ex, q);
    }

    return -1;
  }

  protected @Nullable String executeReadGetString(CypherQuery q) {
    try (Session session = driver.session()) {
      org.neo4j.driver.Record record = executeQueryGetRecord(session, q);
      if (record != null) {
        Value value = record.get(0);
        if (value.type().equals(driver.defaultTypeSystem().STRING())) {
          return value.asString();
        }
      }
    } catch (ClientException ex) {
      reportQueryError(ex, q);
    }

    return null;
  }

  protected boolean executeReadGetBoolean(CypherQuery q) {
    try (Session session = driver.session()) {
      org.neo4j.driver.Record record = executeQueryGetRecord(session, q);
      if (record != null) {
        Value value = record.get(0);
        if (value.type().equals(driver.defaultTypeSystem().BOOLEAN())) {
          return value.asBoolean();
        }
      }
    } catch (ClientException ex) {
      reportQueryError(ex, q);
    }

    return false;
  }

  protected <T extends CedarResource> @Nullable T executeReadGetOne(CypherQuery q, Class<T> type) {
    try (Session session = driver.session()) {
      org.neo4j.driver.Record record = executeQueryGetRecord(session, q);
      // A concurrent delete can remove the matched node before Neo4j reads its properties.
      // A typed folder lookup can see the same empty node as an untyped lookup.
      // Recheck in a fresh transaction. Only a missing row means absence.
      // A persistent empty node or an unknown resource type still fails deserialization.
      if (readsEveryResourceType(type) && record != null && record.get(0).asNode().size() == 0) {
        record = executeQueryGetRecord(session, q);
      }
      return extractClassFromRecord(record, type);
    } catch (ClientException ex) {
      reportQueryError(ex, q);
    }
    return null;
  }

  private @Nullable List<org.neo4j.driver.Record> executeQueryGetRecordList(Session session, CypherQuery q,
                                                                TransactionConfig txConfig) {
    List<org.neo4j.driver.Record> records = null;
    CypherQueryLog queryLog = null;
    switch (q) {
      case CypherQueryWithParameters qp -> {
        final String runnableQuery = qp.getRunnableQuery();
        final Map<String, Object> parameterMap = qp.getParameterMap();
        queryLog = prepareQueryLog("getRecordList", qp);
        records = readPastDeletions(session, tx -> {
          Result result = tx.run(runnableQuery, parameterMap);
          List<org.neo4j.driver.Record> nodes = new ArrayList<>();
          while (result.hasNext()) {
            nodes.add(result.next());
          }
          return nodes;
        }, txConfig);
      }
      case CypherQueryLiteral literal -> {
        final String runnableQuery = literal.getRunnableQuery();
        queryLog = prepareQueryLog("getRecordList", literal);
        records = readPastDeletions(session, tx -> {
          Result result = tx.run(runnableQuery);
          List<org.neo4j.driver.Record> nodes = new ArrayList<>();
          while (result.hasNext()) {
            nodes.add(result.next());
          }
          return nodes;
        }, txConfig);
      }
    }
    if (queryLog != null) {
      commitQueryLog(queryLog);
    }
    return records;
  }

  /**
   * The query's rows, without the nodes a concurrent transaction deleted while the query read them.
   * Neo4j returns such a node with no properties, which reads as no resource at all.
   *
   * <p>A row of one node is an item of a listing, and is left out once the node is confirmed gone. A
   * path, or a row of several nodes, also states how its nodes are connected, so leaving one out would
   * misstate it. The query runs once more instead, and answers from the graph after the deletion. A
   * node that exists without properties stays in its row, so it still fails deserialization.</p>
   */
  private @Nullable List<org.neo4j.driver.Record> readRecordsWithoutDeletedNodes(Session session, CypherQuery q,
                                                                                 TransactionConfig txConfig) {
    List<org.neo4j.driver.Record> records = executeQueryGetRecordList(session, q, txConfig);
    if (records != null && records.stream().anyMatch(this::isConnectedRowWithAnEmptyNode)) {
      records = executeQueryGetRecordList(session, q, txConfig);
    }
    if (records == null) {
      return null;
    }
    Set<String> deleted = new HashSet<>();
    for (org.neo4j.driver.Record r : records) {
      if (isOneEmptyNode(r)) {
        deleted.add(r.get(0).asNode().elementId());
      }
    }
    if (deleted.isEmpty()) {
      return records;
    }
    CypherParameters params = new CypherParameters();
    params.put(ParameterPlaceholder.ID_LIST, List.copyOf(deleted));
    List<org.neo4j.driver.Record> present = executeQueryGetRecordList(session,
        new CypherQueryWithParameters(CypherQueryBuilderResource.getEmptyNodesByElementIds(), params),
        GraphTransactionTimeouts.request());
    if (present != null) {
      present.forEach(r -> deleted.remove(r.get(0).asString()));
    }
    return records.stream()
        .filter(r -> !isOneEmptyNode(r) || !deleted.contains(r.get(0).asNode().elementId()))
        .toList();
  }

  private boolean isEmptyNode(Value value) {
    return value.type().equals(driver.defaultTypeSystem().NODE()) && value.asNode().size() == 0;
  }

  private boolean isOneEmptyNode(org.neo4j.driver.Record r) {
    return r.size() == 1 && isEmptyNode(r.get(0));
  }

  private boolean isConnectedRowWithAnEmptyNode(org.neo4j.driver.Record r) {
    if (r.size() > 1) {
      return r.values().stream().anyMatch(this::isEmptyNode);
    }
    if (r.size() == 1 && r.get(0).type().equals(driver.defaultTypeSystem().PATH())) {
      for (Node n : r.get(0).asPath().nodes()) {
        if (n.size() == 0) {
          return true;
        }
      }
    }
    return false;
  }

  protected <T extends CedarResource> List<T> executeReadGetList(CypherQuery q, Class<T> type) {
    return executeReadGetList(q, type, GraphTransactionTimeouts.request());
  }

  /**
   * Reads a list of resources under the given transaction settings. A background query that may
   * legitimately outlive a request's limit passes {@link GraphTransactionTimeouts#longRunning()}.
   */
  protected <T extends CedarResource> List<T> executeReadGetList(CypherQuery q, Class<T> type,
                                                                 TransactionConfig txConfig) {
    List<T> folderServerNodeList = new ArrayList<>();
    try (Session session = driver.session()) {
      List<org.neo4j.driver.Record> records = readRecordsWithoutDeletedNodes(session, q, txConfig);
      if (records != null) {
        for (org.neo4j.driver.Record r : records) {
          if (r.size() == 1) {
            Value value = r.get(0);
            if (value.type().equals(driver.defaultTypeSystem().NODE())) {
              Node n = value.asNode();
              if (n != null) {
                JsonNode node = JsonMapper.STRICT_MAPPER.valueToTree(n.asMap());
                T folderServerNode = buildClass(node, type);
                folderServerNodeList.add(folderServerNode);
              }
            } else if (value.type().equals(driver.defaultTypeSystem().PATH())) {
              Path segments = value.asPath();
              for (Node n : segments.nodes()) {
                JsonNode node = JsonMapper.STRICT_MAPPER.valueToTree(n.asMap());
                T folderServerNode = buildClass(node, type);
                folderServerNodeList.add(folderServerNode);
              }
            } else if (value.type().equals(driver.defaultTypeSystem().LIST())) {
              List<Object> list = value.asList();
              for (Object o : list) {
                if (o instanceof Node n) {
                  JsonNode node = JsonMapper.STRICT_MAPPER.valueToTree(n.asMap());
                  T folderServerNode = buildClass(node, type);
                  folderServerNodeList.add(folderServerNode);
                }
              }
            }
          } else {
            for (Value value : r.values()) {
              if (value.type().equals(driver.defaultTypeSystem().NODE())) {
                Node n = value.asNode();
                if (n != null) {
                  JsonNode node = JsonMapper.STRICT_MAPPER.valueToTree(n.asMap());
                  T folderServerNode = buildClass(node, type);
                  folderServerNodeList.add(folderServerNode);
                }
              }
            }
          }
        }
        return folderServerNodeList;
      }
    } catch (ClientException ex) {
      reportQueryError(ex, q);
    }

    return folderServerNodeList;
  }

  /**
   * Reads one page of a listing and the listing's size in one transaction, so that both describe the
   * same state. Each row of {@code rows} holds a map projection of a node, and {@code total} yields
   * one count. A failed read throws rather than answering an empty page.
   */
  protected <T extends CedarResource> ResourcePage<T> executeReadGetPage(CypherQueryWithParameters rows,
                                                                         CypherQueryWithParameters total,
                                                                         Class<T> type, String eventDescription) {
    return executeInReadTransaction(tx -> {
      long totalCount = tx.run(total.getRunnableQuery(), total.getParameterMap()).single().get(0).asLong();
      List<T> resources = tx.run(rows.getRunnableQuery(), rows.getParameterMap()).list(row -> {
        // A projection answers null for a property the node lacks. The resource then keeps its default.
        Map<String, Object> properties = new HashMap<>(row.get(0).asMap());
        properties.values().removeIf(Objects::isNull);
        return requireClass(JsonMapper.STRICT_MAPPER.valueToTree(properties), type);
      });
      return new ResourcePage<>(resources, totalCount);
    }, eventDescription);
  }

  protected <T extends CedarResourceId> List<T> executeReadGetIdList(CypherQuery q, Class<T> type) {
    List<T> folderServerIdList = new ArrayList<>();
    try (Session session = driver.session()) {
      List<org.neo4j.driver.Record> records = executeQueryGetRecordList(session, q, GraphTransactionTimeouts.request());
      if (records != null) {
        for (org.neo4j.driver.Record r : records) {
          if (r.size() == 1) {
            Value value = r.get(0);
            if (value.type().equals(driver.defaultTypeSystem().STRING())) {
              String sv = value.asString();
              T folderServerId = buildIdClass(sv, type);
              folderServerIdList.add(folderServerId);
            }
          }
        }
        return folderServerIdList;
      }
    } catch (ClientException ex) {
      reportQueryError(ex, q);
    }

    return folderServerIdList;
  }

  /** The single string column of every row, for a query that returns identifiers rather than nodes. */
  protected List<String> executeReadGetStringList(CypherQuery q) {
    List<String> values = new ArrayList<>();
    try (Session session = driver.session()) {
      List<org.neo4j.driver.Record> records = executeQueryGetRecordList(session, q, GraphTransactionTimeouts.request());
      if (records != null) {
        for (org.neo4j.driver.Record r : records) {
          if (r.size() == 1 && r.get(0).type().equals(driver.defaultTypeSystem().STRING())) {
            values.add(r.get(0).asString());
          }
        }
      }
    } catch (ClientException ex) {
      reportQueryError(ex, q);
    }
    return values;
  }

  protected <T extends ResultTuple> List<T> executeReadGetToupleList(CypherQuery q, Class<T> type) {
    List<T> tupleList = new ArrayList<>();
    try (Session session = driver.session()) {
      List<org.neo4j.driver.Record> records = executeQueryGetRecordList(session, q, GraphTransactionTimeouts.request());
      if (records != null) {
        for (org.neo4j.driver.Record r : records) {
          Map m = r.asMap();
          JsonNode node = JsonMapper.STRICT_MAPPER.valueToTree(m);
          T tuple = buildToupleClass(node, type);
          tupleList.add(tuple);
        }
        return tupleList;
      }
    } catch (ClientException ex) {
      reportQueryError(ex, q);
    }

    return tupleList;
  }

  protected List<FolderServerArc> executeReadGetArcList(CypherQuery q) {
    List<FolderServerArc> folderServerArcList = new ArrayList<>();
    try (Session session = driver.session()) {
      List<org.neo4j.driver.Record> records = executeQueryGetRecordList(session, q, GraphTransactionTimeouts.request());
      if (records != null) {
        for (org.neo4j.driver.Record r : records) {
          Map<String, Object> recordMap = r.asMap();
          if (recordMap != null) {
            JsonNode node = JsonMapper.STRICT_MAPPER.valueToTree(recordMap);
            FolderServerArc rel = buildArc(node);
            folderServerArcList.add(rel);
          }
        }
        return folderServerArcList;
      }
    } catch (ClientException ex) {
      reportQueryError(ex, q);
    }

    return folderServerArcList;
  }

  protected List<Map<String, Object>> executeReadGetMapList(CypherQuery q, List<String> fieldNameList) {
    Map<String, String> fieldNameMap = new HashMap<>();
    if (fieldNameList != null) {
      for (String fieldName : fieldNameList) {
        fieldNameMap.put(Neo4JUtil.escapePropertyName(fieldName), fieldName);
      }
    }
    fieldNameMap.put(Neo4JUtil.escapePropertyName("@id"), "@id");
    fieldNameMap.put(Neo4JUtil.escapePropertyName("resourceType"), "resourceType");

    List<Map<String, Object>> folderServerNodeList = new ArrayList<>();
    try (Session session = driver.session()) {
      List<org.neo4j.driver.Record> records = readRecordsWithoutDeletedNodes(session, q, GraphTransactionTimeouts.request());
      if (records != null) {
        for (org.neo4j.driver.Record r : records) {
          if (r.size() == 1) {
            Value value = r.get(0);
            if (value.type().equals(driver.defaultTypeSystem().NODE())) {
              Node n = value.asNode();
              if (n != null) {
                Map<String, Object> m = convertToMap(n, fieldNameMap);
                folderServerNodeList.add(m);
              }
            }
          } else {
            for (Value value : r.values()) {
              if (value.type().equals(driver.defaultTypeSystem().NODE())) {
                Node n = value.asNode();
                if (n != null) {
                  Map<String, Object> m = convertToMap(n, fieldNameMap);
                  folderServerNodeList.add(m);
                }
              }
            }
          }
        }
        return folderServerNodeList;
      }
    } catch (ClientException ex) {
      reportQueryError(ex, q);
    }

    return folderServerNodeList;
  }

  private Map<String, Object> convertToMap(Node n, Map<String, String> fieldNameMap) {
    Map<String, Object> m = n.asMap();
    Map<String, Object> filtered = new HashMap<>();
    for (String escapedName : fieldNameMap.keySet()) {
      String regularName = fieldNameMap.get(escapedName);
      if (m.containsKey(escapedName)) {
        filtered.put(regularName, m.get(escapedName));
      }
    }
    return filtered;
  }

  protected <T extends CedarResource> @Nullable T buildClass(JsonNode node, Class<T> type) {
    return readResource(node, type);
  }

  /**
   * The node as the type, or null when it does not read as one.
   *
   * <p>A node whose resource type this build has no class for is the exception, and throws. Such a node
   * exists, so reading it as null would let a caller take it for a deleted resource: the permission
   * projection and the post-write check would then remove its search document, and a listing would
   * carry a null row. A service that predates a resource type must refuse that resource loudly. A node
   * of a known type that is simply not the requested one still reads as null, as before.</p>
   */
  static <T extends CedarResource> @Nullable T readResource(@Nullable JsonNode node, Class<T> type) {
    T cn = null;
    if (node != null && !node.isMissingNode()) {
      JsonNode unescaped = Neo4JUtil.unescapeTopLevelPropertyNames(node);
      try {
        cn = JsonMapper.TOLERANT_MAPPER.treeToValue(unescaped, type);
      } catch (InvalidTypeIdException e) {
        if (readsEveryResourceType(type) && !isReadableFileSystemResource(unescaped)) {
          throw new IllegalStateException("The graph holds a resource of the type '" + e.getTypeId()
              + "', which this service cannot read, so it refuses to treat the resource as absent", e);
        }
        log.error("Error deserializing resource into " + type.getSimpleName(), e);
      } catch (JsonProcessingException e) {
        log.error("Error deserializing resource into " + type.getSimpleName(), e);
      }
    }
    return cn;
  }

  /**
   * Whether the type belongs to a hierarchy that models every file-system resource type: the graph
   * resources and the extracts that listings read. A node such a type cannot read at all has a resource
   * type this build does not know.
   */
  private static boolean readsEveryResourceType(Class<?> type) {
    return FileSystemResource.class.isAssignableFrom(type) || FolderServerResourceExtract.class.isAssignableFrom(type);
  }

  /** Whether the node reads as some file-system resource, whatever its type. */
  private static boolean isReadableFileSystemResource(JsonNode unescaped) {
    try {
      JsonMapper.TOLERANT_MAPPER.treeToValue(unescaped, FileSystemResource.class);
      return true;
    } catch (InvalidTypeIdException e) {
      return false;
    } catch (JsonProcessingException e) {
      // The type is known; the failure lies elsewhere in the node and keeps its earlier handling.
      return true;
    }
  }

  /** The node as the type, where it is known to be there: a node that does not read as one is a defect. */
  protected <T extends CedarResource> T requireClass(JsonNode node, Class<T> type) {
    T built = buildClass(node, type);
    if (built == null) {
      throw new IllegalStateException("A graph node does not read as " + type.getSimpleName());
    }
    return built;
  }

  private <T extends CedarResourceId> T buildIdClass(String idValue, Class<T> type) {
    CedarResourceType resourceType = CedarResourceType.forResourceIdClass(type);
    CedarResourceId id = resourceType == null ? null : CedarResourceId.build(idValue, resourceType);
    if (id == null) {
      throw new IllegalArgumentException("No resource type has the identifier class " + type.getSimpleName());
    }
    T cn = (T) id;
    return cn;
  }

  private <T extends ResultTuple> @Nullable T buildToupleClass(JsonNode node, Class<T> type) {
    T cn = null;
    if (node != null && !node.isMissingNode()) {
      try {
        JsonNode unescaped = Neo4JUtil.unescapeTopLevelPropertyNames(node);
        cn = JsonMapper.TOLERANT_MAPPER.treeToValue(unescaped, type);
      } catch (JsonProcessingException e) {
        log.error("Error deserializing touple into " + type.getSimpleName(), e);
      }
    }
    return cn;
  }

  protected @Nullable FolderServerFolder buildFolder(JsonNode f) {
    return buildClass(f, FolderServerFolder.class);
  }

  public @Nullable FolderServerArtifact buildResource(JsonNode r) {
    return buildClass(r, FolderServerArtifact.class);
  }

  protected @Nullable FileSystemResource buildNode(JsonNode n) {
    return buildClass(n, FileSystemResource.class);
  }

  protected @Nullable FolderServerArc buildArc(JsonNode a) {
    FolderServerArc arc = null;
    if (a != null && !a.isMissingNode()) {
      arc = new FolderServerArc(a.at("/sid").textValue(), RelationLabel.forValue(a.at("/type").textValue()), a.at("/tid").textValue());
    }
    return arc;
  }

}
