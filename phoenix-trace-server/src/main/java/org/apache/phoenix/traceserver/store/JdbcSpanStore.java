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
package org.apache.phoenix.traceserver.store;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.ObjLongConsumer;
import org.apache.phoenix.traceserver.TraceSchema.Deleted;
import org.apache.phoenix.traceserver.TraceSchema.Ops;
import org.apache.phoenix.traceserver.TraceSchema.Spans;
import org.apache.phoenix.traceserver.TraceSchema.Traces;
import org.apache.phoenix.traceserver.TraceServerConfig;
import org.apache.phoenix.traceserver.model.SpanRecord;

/**
 * The span store on one Phoenix JDBC connection. The connection has auto commit off and never asks
 * for a trace of its own statements. Each statement is prepared once per connection and used again
 * for every row. All values go in through bind parameters.
 * <p>
 * The store writes and reads only the rollup rows of its own server id. Each trace server thus
 * merges into its own rows, and two servers never overwrite the counts of each other.
 */
final class JdbcSpanStore implements SpanStore {

  static final String UPSERT_SPAN_SQL = "UPSERT INTO " + Spans.FULL_NAME + " (" + Spans.TRACE_ID
    + ", " + Spans.SPAN_ID + ", " + Spans.PARENT_ID + ", " + Spans.SERVICE + ", " + Spans.NAME
    + ", " + Spans.KIND + ", " + Spans.START_NS + ", " + Spans.DURATION_NS + ", " + Spans.STATUS
    + ", " + Spans.STATUS_MSG + ", " + Spans.ATTRS + ", " + Spans.RESOURCE + ", " + Spans.EVENTS
    + ", " + Spans.INGEST_PRINCIPAL + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

  static final String UPSERT_TRACE_SQL = "UPSERT INTO " + Traces.FULL_NAME + " (" + Traces.START_NS
    + ", " + Traces.TRACE_ID + ", " + Traces.SERVICE + ", " + Traces.ROOT_NAME + ", "
    + Traces.DURATION_NS + ", " + Traces.ERROR + ", " + Traces.PHOENIX_USER + ", "
    + Traces.TENANT_ID + ", " + Traces.SESSION_ID + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";

  static final String DELETE_SPANS_SQL =
    "DELETE FROM " + Spans.FULL_NAME + " WHERE " + Spans.TRACE_ID + " = ?";

  static final String DELETE_TRACE_SQL = "DELETE FROM " + Traces.FULL_NAME + " WHERE "
    + Traces.START_NS + " = ? AND " + Traces.TRACE_ID + " = ?";

  /** The number of minutes in one rollup read. A smaller set repeats its last minute. */
  static final int OPS_READ_MINUTES = 32;

  static final String SELECT_OPS_SQL = selectOpsSql(OPS_READ_MINUTES);

  static final String UPSERT_OPS_SQL = "UPSERT INTO " + Ops.FULL_NAME + " (" + Ops.MINUTE + ", "
    + Ops.SERVICE + ", " + Ops.NAME + ", " + Ops.SERVER + ", " + Ops.COUNT + ", " + Ops.ERRORS
    + ", " + Ops.HIST + ") VALUES (?, ?, ?, ?, ?, ?, ?)";

  static final String SELECT_DELETED_SQL = "SELECT " + Deleted.TRACE_ID + ", " + Deleted.DELETED_NS
    + " FROM " + Deleted.FULL_NAME + " WHERE " + Deleted.DELETED_NS + " IS NULL OR "
    + Deleted.DELETED_NS + " > ? ORDER BY " + Deleted.DELETED_NS + " DESC LIMIT ?";

  private final Connection connection;
  private final String serverId;
  private PreparedStatement upsertSpan;
  private PreparedStatement upsertTrace;
  private PreparedStatement deleteSpans;
  private PreparedStatement deleteTrace;
  private PreparedStatement selectOps;
  private PreparedStatement upsertOps;
  private PreparedStatement selectDeleted;

  static String selectOpsSql(int minutes) {
    StringBuilder sb = new StringBuilder("SELECT ").append(Ops.MINUTE).append(", ")
      .append(Ops.SERVICE).append(", ").append(Ops.NAME).append(", ").append(Ops.COUNT).append(", ")
      .append(Ops.ERRORS).append(", ").append(Ops.HIST).append(" FROM ").append(Ops.FULL_NAME)
      .append(" WHERE ").append(Ops.SERVER).append(" = ? AND ").append(Ops.MINUTE).append(" IN (?");
    for (int i = 1; i < minutes; i++) {
      sb.append(", ?");
    }
    return sb.append(')').toString();
  }

  /**
   * Makes a store on a connection.
   * @param serverId the server id of the rollup rows that this store writes and reads
   */
  JdbcSpanStore(Connection connection, String serverId) {
    this.connection = Objects.requireNonNull(connection, "connection");
    this.serverId = Objects.requireNonNull(serverId, "serverId");
  }

  /** Returns a factory that opens a store on a new connection to the given URL. */
  static SpanStore.Factory factory(String jdbcUrl, String serverId) {
    Objects.requireNonNull(jdbcUrl, "jdbcUrl");
    Objects.requireNonNull(serverId, "serverId");
    return () -> open(jdbcUrl, serverId);
  }

  /** Opens a connection with auto commit off and no tracing of its own statements. */
  static JdbcSpanStore open(String jdbcUrl, String serverId) throws SQLException {
    Connection c = DriverManager.getConnection(jdbcUrl, TraceServerConfig.connectionProperties());
    try {
      c.setAutoCommit(false);
      return new JdbcSpanStore(c, serverId);
    } catch (SQLException | RuntimeException e) {
      try {
        c.close();
      } catch (SQLException suppressed) {
        e.addSuppressed(suppressed);
      }
      throw e;
    }
  }

  @Override
  public void upsertSpan(SpanRecord span) throws SQLException {
    if (upsertSpan == null) {
      upsertSpan = connection.prepareStatement(UPSERT_SPAN_SQL);
    }
    PreparedStatement s = upsertSpan;
    s.setBytes(1, span.getTraceId());
    s.setBytes(2, span.getSpanId());
    byte[] parent = span.getParentSpanId();
    if (parent == null) {
      s.setNull(3, Types.BINARY);
    } else {
      s.setBytes(3, parent);
    }
    s.setString(4, span.getService());
    s.setString(5, span.getName());
    s.setByte(6, (byte) span.getKind());
    s.setLong(7, span.getStartNs());
    s.setLong(8, span.getDurationNs());
    s.setByte(9, (byte) span.getStatus());
    s.setString(10, span.getStatusMessage());
    s.setObject(11, span.getAttributes());
    s.setObject(12, span.getResource());
    if (span.getEvents() == null) {
      s.setNull(13, Types.OTHER);
    } else {
      s.setObject(13, span.getEvents());
    }
    s.setString(14, span.getIngestPrincipal());
    s.executeUpdate();
  }

  @Override
  public void upsertTrace(SpanRecord root) throws SQLException {
    if (upsertTrace == null) {
      upsertTrace = connection.prepareStatement(UPSERT_TRACE_SQL);
    }
    PreparedStatement s = upsertTrace;
    s.setLong(1, root.getStartNs());
    s.setBytes(2, root.getTraceId());
    s.setString(3, root.getService());
    s.setString(4, root.getName());
    s.setLong(5, root.getDurationNs());
    s.setBoolean(6, root.isError());
    s.setString(7, root.getPhoenixUser());
    s.setString(8, root.getTenantId());
    Long session = root.getSessionId();
    if (session == null) {
      s.setNull(9, Types.BIGINT);
    } else {
      s.setLong(9, session);
    }
    s.executeUpdate();
  }

  @Override
  public void deleteSpans(byte[] traceId) throws SQLException {
    if (deleteSpans == null) {
      deleteSpans = connection.prepareStatement(DELETE_SPANS_SQL);
    }
    deleteSpans.setBytes(1, traceId);
    deleteSpans.executeUpdate();
  }

  @Override
  public void deleteTrace(SpanRecord root) throws SQLException {
    if (deleteTrace == null) {
      deleteTrace = connection.prepareStatement(DELETE_TRACE_SQL);
    }
    deleteTrace.setLong(1, root.getStartNs());
    deleteTrace.setBytes(2, root.getTraceId());
    deleteTrace.executeUpdate();
  }

  @Override
  public Map<Long, Map<OpsKey, OpsCell>> readOps(Collection<Long> minutes) throws SQLException {
    Map<Long, Map<OpsKey, OpsCell>> rows = new HashMap<>();
    List<Long> all = new ArrayList<>(minutes);
    for (int from = 0; from < all.size(); from += OPS_READ_MINUTES) {
      readChunk(all.subList(from, Math.min(from + OPS_READ_MINUTES, all.size())), rows);
    }
    return rows;
  }

  private void readChunk(List<Long> chunk, Map<Long, Map<OpsKey, OpsCell>> rows)
    throws SQLException {
    if (selectOps == null) {
      selectOps = connection.prepareStatement(SELECT_OPS_SQL);
    }
    selectOps.setString(1, serverId);
    for (int i = 0; i < OPS_READ_MINUTES; i++) {
      selectOps.setLong(i + 2, chunk.get(Math.min(i, chunk.size() - 1)));
    }
    try (ResultSet rs = selectOps.executeQuery()) {
      while (rs.next()) {
        long minute = rs.getLong(1);
        OpsKey key = new OpsKey(rs.getString(2), rs.getString(3));
        rows.computeIfAbsent(minute, m -> new HashMap<>()).put(key,
          OpsCell.fromStored(key, rs.getLong(4), rs.getLong(5), rs.getBytes(6)));
      }
    }
  }

  @Override
  public void upsertOps(long minute, OpsKey key, OpsCell cell) throws SQLException {
    if (upsertOps == null) {
      upsertOps = connection.prepareStatement(UPSERT_OPS_SQL);
    }
    PreparedStatement s = upsertOps;
    s.setLong(1, minute);
    s.setString(2, key.service());
    s.setString(3, key.name());
    s.setString(4, serverId);
    s.setLong(5, cell.count());
    s.setLong(6, cell.errors());
    s.setBytes(7, cell.histogram().encode());
    s.executeUpdate();
  }

  @Override
  public void loadTombstones(long nowNs, int limit, ObjLongConsumer<byte[]> sink)
    throws SQLException {
    if (selectDeleted == null) {
      selectDeleted = connection.prepareStatement(SELECT_DELETED_SQL);
    }
    selectDeleted.setLong(1, nowNs - TombstoneCache.TTL_NANOS);
    selectDeleted.setInt(2, limit);
    try (ResultSet rs = selectDeleted.executeQuery()) {
      while (rs.next()) {
        byte[] traceId = rs.getBytes(1);
        long deletedNs = rs.getLong(2);
        sink.accept(traceId, rs.wasNull() ? nowNs : deletedNs);
      }
    }
  }

  @Override
  public void commit() throws SQLException {
    connection.commit();
  }

  @Override
  public void rollback() throws SQLException {
    connection.rollback();
  }

  /** Closes the connection. Closing the connection also closes its statements. */
  @Override
  public void close() throws SQLException {
    connection.close();
  }
}
