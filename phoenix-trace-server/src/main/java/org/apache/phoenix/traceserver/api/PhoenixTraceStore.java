/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.phoenix.traceserver.api;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.apache.phoenix.traceserver.TraceSchema.Deleted;
import org.apache.phoenix.traceserver.TraceSchema.Ops;
import org.apache.phoenix.traceserver.TraceSchema.Spans;
import org.apache.phoenix.traceserver.TraceSchema.Traces;
import org.apache.phoenix.traceserver.TraceServerConfig;
import org.apache.phoenix.traceserver.model.SpanRecord;
import org.apache.phoenix.traceserver.model.TraceIds;
import org.bson.RawBsonDocument;

/**
 * The trace store on one Phoenix connection. Every statement is a prepared statement, and every
 * value goes in through a bind parameter. Only the fixed SQL text of this class and the count of
 * bind markers vary.
 * <p>
 * A statement that must use an index names it in a hint, so the plan does not depend on the
 * statistics. A lookup by trace id uses {@code TRACES_BY_ID}. A session read uses
 * {@code TRACES_BY_SESSION}. A list for one user uses {@code TRACES_BY_USER}. A read of SPANS
 * always binds the leading key column, so it is a range scan or a skip scan.
 */
final class PhoenixTraceStore implements TraceStore {

  /** The query timeout of every statement, in seconds. */
  static final int QUERY_TIMEOUT_SECONDS = 30;

  /** The number of trace ids in one IN list. */
  static final int IN_LIST_SIZE = 100;

  static final String SUMMARY_COLUMNS = Traces.TRACE_ID + ", " + Traces.START_NS + ", "
    + Traces.SERVICE + ", " + Traces.ROOT_NAME + ", " + Traces.DURATION_NS + ", " + Traces.ERROR
    + ", " + Traces.PHOENIX_USER + ", " + Traces.TENANT_ID + ", " + Traces.SESSION_ID;

  static final String FIND_TRACE_SQL = "SELECT /*+ INDEX(" + Traces.FULL_NAME + " "
    + Traces.BY_ID_INDEX + ") */ " + Traces.START_NS + ", " + Traces.PHOENIX_USER + " FROM "
    + Traces.FULL_NAME + " WHERE " + Traces.TRACE_ID + " = ?";

  static final String READ_SPANS_SQL = "SELECT " + Spans.SPAN_ID + ", " + Spans.PARENT_ID + ", "
    + Spans.SERVICE + ", " + Spans.NAME + ", " + Spans.KIND + ", " + Spans.START_NS + ", "
    + Spans.DURATION_NS + ", " + Spans.STATUS + ", " + Spans.STATUS_MSG + ", " + Spans.ATTRS + ", "
    + Spans.RESOURCE + ", " + Spans.EVENTS + ", " + Spans.INGEST_PRINCIPAL + " FROM "
    + Spans.FULL_NAME + " WHERE " + Spans.TRACE_ID + " = ? LIMIT ?";

  static final String SESSION_SQL =
    "SELECT /*+ INDEX(" + Traces.FULL_NAME + " " + Traces.BY_SESSION_INDEX + ") */ "
      + SUMMARY_COLUMNS + " FROM " + Traces.FULL_NAME + " WHERE " + Traces.SESSION_ID + " = ?";

  static final String SERVICES_SQL =
    "SELECT DISTINCT " + Ops.SERVICE + " FROM " + Ops.FULL_NAME + " WHERE " + Ops.MINUTE
      + " >= ? AND " + Ops.MINUTE + " <= ? ORDER BY " + Ops.SERVICE + " LIMIT ?";

  static final String OPS_SQL = "SELECT " + Ops.SERVICE + ", " + Ops.NAME + ", " + Ops.COUNT + ", "
    + Ops.ERRORS + ", " + Ops.HIST + " FROM " + Ops.FULL_NAME + " WHERE " + Ops.MINUTE
    + " >= ? AND " + Ops.MINUTE + " <= ?";

  static final String RECENT_SQL =
    "SELECT " + Traces.TRACE_ID + " FROM " + Traces.FULL_NAME + " WHERE " + Traces.START_NS
      + " >= ? AND " + Traces.START_NS + " < ? ORDER BY " + Traces.START_NS + " DESC LIMIT ?";

  static final String LINKS_SQL = "SELECT " + Spans.TRACE_ID + ", " + Spans.SPAN_ID + ", "
    + Spans.PARENT_ID + ", " + Spans.SERVICE + ", " + Spans.STATUS + " FROM " + Spans.FULL_NAME
    + " WHERE " + Spans.TRACE_ID + " IN (";

  static final String TOMBSTONE_SQL = "UPSERT INTO " + Deleted.FULL_NAME + " (" + Deleted.TRACE_ID
    + ", " + Deleted.DELETED_BY + ", " + Deleted.DELETED_NS + ") VALUES (?, ?, ?)";

  static final String RECENT_TOMBSTONES_SQL =
    "SELECT " + Deleted.TRACE_ID + " FROM " + Deleted.FULL_NAME + " WHERE " + Deleted.DELETED_NS
      + " > ? ORDER BY " + Deleted.DELETED_NS + " DESC LIMIT ?";

  static final String DELETE_SPANS_SQL =
    "DELETE FROM " + Spans.FULL_NAME + " WHERE " + Spans.TRACE_ID + " = ?";

  static final String DELETE_TRACE_SQL = "DELETE FROM " + Traces.FULL_NAME + " WHERE "
    + Traces.START_NS + " = ? AND " + Traces.TRACE_ID + " = ?";

  private final Connection connection;

  PhoenixTraceStore(Connection connection) {
    this.connection = Objects.requireNonNull(connection, "connection");
  }

  /** Returns a factory that opens a store on a new connection for each request. */
  static TraceStore.Factory factory(String jdbcUrl) {
    Objects.requireNonNull(jdbcUrl, "jdbcUrl");
    return () -> new PhoenixTraceStore(
      DriverManager.getConnection(jdbcUrl, TraceServerConfig.connectionProperties()));
  }

  /**
   * Returns the SQL text of a trace list. The text depends only on which filters are present, not
   * on their values.
   */
  static String listSql(TraceQuery q) {
    StringBuilder sql = new StringBuilder("SELECT ");
    if (q.user != null) {
      sql.append("/*+ INDEX(").append(Traces.FULL_NAME).append(' ').append(Traces.BY_USER_INDEX)
        .append(") */ ");
    }
    sql.append(SUMMARY_COLUMNS).append(" FROM ").append(Traces.FULL_NAME).append(" WHERE ")
      .append(Traces.START_NS).append(" >= ? AND ").append(Traces.START_NS).append(" < ?");
    if (q.user != null) {
      sql.append(" AND ").append(Traces.PHOENIX_USER).append(" = ?");
    }
    if (q.service != null) {
      sql.append(" AND ").append(Traces.SERVICE).append(" = ?");
    }
    if (q.rootName != null) {
      sql.append(" AND ").append(Traces.ROOT_NAME).append(" = ?");
    }
    if (q.tenant != null) {
      sql.append(" AND ").append(Traces.TENANT_ID).append(" = ?");
    }
    if (q.errorOnly) {
      sql.append(" AND ").append(Traces.ERROR).append(" = TRUE");
    }
    if (q.minDurationNs != null) {
      sql.append(" AND ").append(Traces.DURATION_NS).append(" >= ?");
    }
    if (q.maxDurationNs != null) {
      sql.append(" AND ").append(Traces.DURATION_NS).append(" <= ?");
    }
    if (q.cursorStartNs != null) {
      sql.append(" AND ").append(Traces.START_NS).append(" <= ? AND (").append(Traces.START_NS)
        .append(" < ? OR ").append(Traces.TRACE_ID).append(" > ?)");
    }
    if (q.sort == Sort.DURATION) {
      sql.append(" ORDER BY ").append(Traces.DURATION_NS).append(" DESC NULLS LAST, ")
        .append(Traces.START_NS).append(" DESC, ").append(Traces.TRACE_ID);
    } else {
      sql.append(" ORDER BY ").append(Traces.START_NS).append(" DESC, ").append(Traces.TRACE_ID);
    }
    sql.append(" LIMIT ?");
    return sql.toString();
  }

  /** Returns the SQL text of a session read, with or without the user scope. */
  static String sessionSql(boolean scoped) {
    return SESSION_SQL + (scoped ? " AND " + Traces.PHOENIX_USER + " = ?" : "") + " ORDER BY "
      + Traces.START_NS + " DESC, " + Traces.TRACE_ID + " LIMIT ?";
  }

  /** Returns the SQL text of an OPS scan, with or without the service filter. */
  static String opsSql(boolean byService) {
    return OPS_SQL + (byService ? " AND " + Ops.SERVICE + " = ?" : "");
  }

  /** Returns the SQL text of a span link read for the given number of trace ids. */
  static String linksSql(int ids) {
    StringBuilder sql = new StringBuilder(LINKS_SQL);
    for (int i = 0; i < ids; i++) {
      sql.append(i == 0 ? "?" : ", ?");
    }
    return sql.append(") LIMIT ?").toString();
  }

  @Override
  public List<TraceSummary> listTraces(TraceQuery q) throws SQLException {
    try (PreparedStatement s = prepare(listSql(q))) {
      int i = 1;
      s.setLong(i++, q.fromNs);
      s.setLong(i++, q.toNs);
      if (q.user != null) {
        s.setString(i++, q.user);
      }
      if (q.service != null) {
        s.setString(i++, q.service);
      }
      if (q.rootName != null) {
        s.setString(i++, q.rootName);
      }
      if (q.tenant != null) {
        s.setString(i++, q.tenant);
      }
      if (q.minDurationNs != null) {
        s.setLong(i++, q.minDurationNs);
      }
      if (q.maxDurationNs != null) {
        s.setLong(i++, q.maxDurationNs);
      }
      if (q.cursorStartNs != null) {
        s.setLong(i++, q.cursorStartNs);
        s.setLong(i++, q.cursorStartNs);
        s.setBytes(i++, q.cursorTraceId);
      }
      s.setInt(i, q.limit);
      return readSummaries(s, q.limit);
    }
  }

  @Override
  public List<TraceKey> findTrace(byte[] traceId) throws SQLException {
    try (PreparedStatement s = prepare(FIND_TRACE_SQL)) {
      s.setBytes(1, traceId);
      List<TraceKey> keys = new ArrayList<>();
      try (ResultSet rs = s.executeQuery()) {
        while (rs.next()) {
          keys.add(new TraceKey(rs.getLong(1), traceId.clone(), rs.getString(2)));
        }
      }
      return keys;
    }
  }

  @Override
  public SpanBatch readSpans(byte[] traceId, int maxSpans, long maxBytes) throws SQLException {
    try (PreparedStatement s = prepare(READ_SPANS_SQL)) {
      s.setBytes(1, traceId);
      s.setInt(2, maxSpans + 1);
      List<SpanRecord> spans = new ArrayList<>();
      boolean truncated = false;
      int unreadable = 0;
      long bytes = 0;
      int rows = 0;
      try (ResultSet rs = s.executeQuery()) {
        while (rs.next()) {
          if (++rows > maxSpans) {
            truncated = true;
            break;
          }
          RawBsonDocument attrs = document(rs.getObject(10));
          RawBsonDocument resource = document(rs.getObject(11));
          RawBsonDocument events = document(rs.getObject(12));
          bytes += size(attrs) + size(resource) + size(events);
          if (bytes > maxBytes) {
            truncated = true;
            break;
          }
          SpanRecord span = toSpan(traceId, rs.getBytes(1), rs.getBytes(2), rs.getString(3),
            rs.getString(4), intOrNull(rs, 5), rs.getLong(6), rs.getLong(7), intOrNull(rs, 8),
            rs.getString(9), attrs, resource, events, rs.getString(13));
          if (span == null) {
            unreadable++;
          } else {
            spans.add(span);
          }
        }
      }
      return new SpanBatch(spans, truncated, unreadable);
    }
  }

  @Override
  public List<TraceSummary> sessionTraces(long sessionId, String user, int limit)
    throws SQLException {
    try (PreparedStatement s = prepare(sessionSql(user != null))) {
      int i = 1;
      s.setLong(i++, sessionId);
      if (user != null) {
        s.setString(i++, user);
      }
      s.setInt(i, limit);
      return readSummaries(s, limit);
    }
  }

  @Override
  public List<String> services(long fromMinute, long toMinute, int limit) throws SQLException {
    try (PreparedStatement s = prepare(SERVICES_SQL)) {
      s.setLong(1, fromMinute);
      s.setLong(2, toMinute);
      s.setInt(3, limit);
      List<String> result = new ArrayList<>();
      try (ResultSet rs = s.executeQuery()) {
        while (rs.next()) {
          result.add(rs.getString(1));
        }
      }
      return result;
    }
  }

  @Override
  public void scanOps(long fromMinute, long toMinute, String service, OpsConsumer consumer)
    throws SQLException {
    try (PreparedStatement s = prepare(opsSql(service != null))) {
      s.setLong(1, fromMinute);
      s.setLong(2, toMinute);
      if (service != null) {
        s.setString(3, service);
      }
      try (ResultSet rs = s.executeQuery()) {
        while (rs.next()) {
          if (
            !consumer.accept(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4),
              rs.getBytes(5))
          ) {
            return;
          }
        }
      }
    }
  }

  @Override
  public List<byte[]> recentTraceIds(long fromNs, long toNs, int limit) throws SQLException {
    try (PreparedStatement s = prepare(RECENT_SQL)) {
      s.setLong(1, fromNs);
      s.setLong(2, toNs);
      s.setInt(3, limit);
      List<byte[]> result = new ArrayList<>();
      try (ResultSet rs = s.executeQuery()) {
        while (rs.next()) {
          result.add(rs.getBytes(1));
        }
      }
      return result;
    }
  }

  @Override
  public List<SpanLink> spanLinks(List<byte[]> traceIds, int maxSpans) throws SQLException {
    List<SpanLink> links = new ArrayList<>();
    for (int from = 0; from < traceIds.size() && links.size() < maxSpans; from += IN_LIST_SIZE) {
      List<byte[]> chunk = traceIds.subList(from, Math.min(traceIds.size(), from + IN_LIST_SIZE));
      try (PreparedStatement s = prepare(linksSql(chunk.size()))) {
        int i = 1;
        for (byte[] id : chunk) {
          s.setBytes(i++, id);
        }
        s.setInt(i, maxSpans - links.size());
        try (ResultSet rs = s.executeQuery()) {
          while (rs.next()) {
            Integer status = intOrNull(rs, 5);
            links.add(new SpanLink(rs.getBytes(1), rs.getBytes(2), rs.getBytes(3), rs.getString(4),
              status != null && status == SpanRecord.STATUS_ERROR));
          }
        }
      }
    }
    return links;
  }

  @Override
  public List<byte[]> recentTombstones(long afterNs, int limit) throws SQLException {
    try (PreparedStatement s = prepare(RECENT_TOMBSTONES_SQL)) {
      s.setLong(1, afterNs);
      s.setInt(2, limit);
      List<byte[]> result = new ArrayList<>();
      try (ResultSet rs = s.executeQuery()) {
        while (rs.next()) {
          result.add(rs.getBytes(1));
        }
      }
      return result;
    }
  }

  @Override
  public void writeTombstone(byte[] traceId, String deletedBy, long deletedNs) throws SQLException {
    connection.setAutoCommit(true);
    try (PreparedStatement s = prepare(TOMBSTONE_SQL)) {
      s.setBytes(1, traceId);
      s.setString(2, deletedBy);
      s.setLong(3, deletedNs);
      s.executeUpdate();
    }
  }

  @Override
  public long deleteSpans(byte[] traceId) throws SQLException {
    connection.setAutoCommit(true);
    try (PreparedStatement s = prepare(DELETE_SPANS_SQL)) {
      s.setBytes(1, traceId);
      return s.executeUpdate();
    }
  }

  @Override
  public long deleteTraceRow(TraceKey key) throws SQLException {
    connection.setAutoCommit(true);
    try (PreparedStatement s = prepare(DELETE_TRACE_SQL)) {
      s.setLong(1, key.startNs);
      s.setBytes(2, key.traceId);
      return s.executeUpdate();
    }
  }

  @Override
  public void close() throws SQLException {
    connection.close();
  }

  private PreparedStatement prepare(String sql) throws SQLException {
    PreparedStatement s = connection.prepareStatement(sql);
    try {
      s.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
      return s;
    } catch (SQLException | RuntimeException e) {
      s.close();
      throw e;
    }
  }

  private static List<TraceSummary> readSummaries(PreparedStatement s, int limit)
    throws SQLException {
    List<TraceSummary> result = new ArrayList<>();
    try (ResultSet rs = s.executeQuery()) {
      while (rs.next() && result.size() < limit) {
        Long duration = longOrNull(rs, 5);
        boolean error = rs.getBoolean(6);
        result.add(new TraceSummary(rs.getBytes(1), rs.getLong(2), rs.getString(3), rs.getString(4),
          duration, error, rs.getString(7), rs.getString(8), longOrNull(rs, 9)));
      }
    }
    return result;
  }

  private static Long longOrNull(ResultSet rs, int column) throws SQLException {
    long v = rs.getLong(column);
    return rs.wasNull() ? null : v;
  }

  private static Integer intOrNull(ResultSet rs, int column) throws SQLException {
    int v = rs.getInt(column);
    return rs.wasNull() ? null : v;
  }

  /** Returns the JSON column value as a raw document, or null if the value is no document. */
  static RawBsonDocument document(Object value) {
    return value instanceof RawBsonDocument ? (RawBsonDocument) value : null;
  }

  private static long size(RawBsonDocument doc) {
    return doc == null ? 0 : doc.getByteBuffer().remaining();
  }

  /**
   * Makes a span record from the columns of one SPANS row. A row that does not make a valid record
   * returns null: a bad span id or parent id, or a corrupt attribute document. A kind or a status
   * outside the known codes becomes unspecified or unset, so the UI still shows the span.
   */
  static SpanRecord toSpan(byte[] traceId, byte[] spanId, byte[] parentId, String service,
    String name, Integer kind, long startNs, long durationNs, Integer status, String statusMessage,
    RawBsonDocument attrs, RawBsonDocument resource, RawBsonDocument events,
    String ingestPrincipal) {
    if (
      !TraceIds.isValidSpanId(spanId)
        || parentId != null && parentId.length != TraceIds.SPAN_ID_BYTES
    ) {
      return null;
    }
    int k = kind == null ? SpanRecord.KIND_UNSPECIFIED : kind;
    if (k < SpanRecord.KIND_UNSPECIFIED || k > SpanRecord.KIND_CONSUMER) {
      k = SpanRecord.KIND_UNSPECIFIED;
    }
    int st = status == null ? SpanRecord.STATUS_UNSET : status;
    if (st < SpanRecord.STATUS_UNSET || st > SpanRecord.STATUS_ERROR) {
      st = SpanRecord.STATUS_UNSET;
    }
    long d = Math.max(0, durationNs);
    long endNs = startNs > 0 && d > Long.MAX_VALUE - startNs ? Long.MAX_VALUE : startNs + d;
    try {
      return SpanRecord.newBuilder().setTraceId(traceId).setSpanId(spanId).setParentSpanId(parentId)
        .setName(name == null ? "" : name).setService(service).setKind(k).setStartNs(startNs)
        .setEndNs(endNs).setStatus(st, statusMessage).setIngestPrincipal(ingestPrincipal)
        .setAttributes(attrs == null ? SpanRecord.EMPTY_DOCUMENT : attrs)
        .setResource(resource == null ? SpanRecord.EMPTY_DOCUMENT : resource).setEvents(events)
        .build();
    } catch (RuntimeException e) {
      return null;
    }
  }
}
