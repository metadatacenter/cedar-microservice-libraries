package org.metadatacenter.server.logging.dao;

import io.dropwizard.hibernate.AbstractDAO;
import org.hibernate.SessionFactory;
import org.metadatacenter.server.logging.dbmodel.ApplicationCypherLog;

import java.util.List;

public class ApplicationCypherLogDAO extends AbstractDAO<ApplicationCypherLog> {

  public ApplicationCypherLogDAO(SessionFactory factory) {
    super(factory);
  }

  public Long create(ApplicationCypherLog log) {
    return persist(log).getId();
  }

  /**
   * Inserts the rows in as few statements as their size allows, and returns how many it took. Persisting them one by
   * one cannot be batched, because each insert has to return its generated id; nothing reads these ids.
   */
  public int createAll(List<ApplicationCypherLog> logs) {
    return MultiRowInsert.write(currentSession(), "log_cypher", ApplicationCypherLog.WRITTEN_COLUMNS, logs, "");
  }

}