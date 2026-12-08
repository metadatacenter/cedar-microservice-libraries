package org.metadatacenter.server.logging.dao;

import org.hibernate.Session;
import org.hibernate.query.MutationQuery;
import org.metadatacenter.server.logging.dbmodel.LogColumn;

import java.util.List;

/**
 * Writes many rows of one log table in as few statements as their size allows: one {@code INSERT} with a
 * {@code VALUES} list per group of rows, followed by the clause the caller gives, such as an
 * {@code ON DUPLICATE KEY UPDATE}.
 *
 * <p>The log database costs a round trip per statement, a few milliseconds in production, so writing a batch row by row
 * spends most of its time waiting. A statement is cut off once its values pass {@link #MAX_STATEMENT_BYTES}, so a batch
 * that carries long query texts or stack traces stays well inside the server's packet limit; every statement holds at
 * least one row.
 */
final class MultiRowInsert {

  /** About a sixteenth of MySQL's default {@code max_allowed_packet} of 64 MB. */
  static final long MAX_STATEMENT_BYTES = 4L * 1024 * 1024;

  private MultiRowInsert() {
  }

  /** Writes the rows and returns how many statements it took; no rows take none. */
  static <E> int write(Session session, String table, List<LogColumn<E>> columns, List<E> rows, String suffix) {
    int statements = 0;
    int first = 0;
    while (first < rows.size()) {
      int end = first;
      long bytes = 0;
      while (end < rows.size() && (end == first || bytes < MAX_STATEMENT_BYTES)) {
        bytes += estimatedBytes(columns, rows.get(end));
        end++;
      }
      execute(session, table, columns, rows.subList(first, end), suffix);
      statements++;
      first = end;
    }
    return statements;
  }

  /** {@code col = VALUES(col)} for every column but the key, for an upsert that replaces the stored values. */
  static <E> String updateEveryColumnExcept(List<LogColumn<E>> columns, String key) {
    StringBuilder clause = new StringBuilder(" ON DUPLICATE KEY UPDATE ");
    boolean firstColumn = true;
    for (LogColumn<E> column : columns) {
      if (column.name().equals(key)) {
        continue;
      }
      if (!firstColumn) {
        clause.append(", ");
      }
      clause.append(column.name()).append(" = VALUES(").append(column.name()).append(')');
      firstColumn = false;
    }
    return clause.toString();
  }

  @SuppressWarnings("unchecked")
  private static <E> void execute(Session session, String table, List<LogColumn<E>> columns, List<E> rows,
                                  String suffix) {
    StringBuilder sql = new StringBuilder("INSERT INTO ").append(table).append(" (");
    for (int c = 0; c < columns.size(); c++) {
      sql.append(c == 0 ? "" : ", ").append(columns.get(c).name());
    }
    sql.append(") VALUES ");
    for (int r = 0; r < rows.size(); r++) {
      sql.append(r == 0 ? "(" : ", (");
      for (int c = 0; c < columns.size(); c++) {
        sql.append(c == 0 ? "" : ", ").append(":p").append(r).append('_').append(c);
      }
      sql.append(')');
    }
    sql.append(suffix);
    MutationQuery query = session.createNativeMutationQuery(sql.toString());
    for (int r = 0; r < rows.size(); r++) {
      for (int c = 0; c < columns.size(); c++) {
        LogColumn<E> column = columns.get(c);
        query.setParameter("p" + r + "_" + c, column.value().apply(rows.get(r)), (Class<Object>) column.type());
      }
    }
    query.executeUpdate();
  }

  private static <E> long estimatedBytes(List<LogColumn<E>> columns, E row) {
    long bytes = 0;
    for (LogColumn<E> column : columns) {
      Object value = column.value().apply(row);
      // A character can take up to four bytes in utf8mb4; anything that is not text is a few bytes.
      bytes += value instanceof String text ? 4L * text.length() : 16;
    }
    return bytes;
  }
}
