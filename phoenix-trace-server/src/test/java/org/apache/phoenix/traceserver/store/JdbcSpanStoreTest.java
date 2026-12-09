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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.function.BiFunction;
import java.util.logging.Logger;
import org.apache.phoenix.traceserver.model.LatencyHistogram;
import org.apache.phoenix.traceserver.model.SpanRecord;
import org.bson.RawBsonDocument;
import org.junit.Test;

public class JdbcSpanStoreTest {

  private static final String SERVER_ID = "trace1.example.com:4318";

  private final Connection conn = mock(Connection.class);
  private final PreparedStatement stmt = mock(PreparedStatement.class);
  private final ResultSet rs = mock(ResultSet.class);

  private JdbcSpanStore store() throws SQLException {
    when(conn.prepareStatement(anyString())).thenReturn(stmt);
    when(stmt.executeQuery()).thenReturn(rs);
    return new JdbcSpanStore(conn, SERVER_ID);
  }

  @Test
  public void testUpsertRootSpanAndTrace() throws Exception {
    JdbcSpanStore s = store();
    SpanRecord root = TestSpans.root(1, "svc", "op", 100);
    s.upsertSpan(root);
    s.upsertSpan(root);
    verify(conn, times(1)).prepareStatement(JdbcSpanStore.UPSERT_SPAN_SQL);
    verify(stmt, times(2)).setNull(3, Types.BINARY);
    verify(stmt, times(2)).setNull(13, Types.OTHER);
    verify(stmt, times(2)).setObject(11, root.getAttributes());
    verify(stmt, times(2)).setString(14, "token:test");
    s.upsertTrace(root);
    verify(conn).prepareStatement(JdbcSpanStore.UPSERT_TRACE_SQL);
    verify(stmt).setString(4, "op");
    verify(stmt).setBoolean(6, false);
    verify(stmt).setNull(9, Types.BIGINT);
    verify(stmt, times(3)).executeUpdate();
  }

  @Test
  public void testUpsertChildSpanWithEvents() throws Exception {
    JdbcSpanStore s = store();
    RawBsonDocument events = RawBsonDocument.parse("{\"events\": []}");
    RawBsonDocument resource = RawBsonDocument.parse("{\"service.name\": \"svc\"}");
    SpanRecord child = SpanRecord.newBuilder().setTraceId(TestSpans.traceId(1))
      .setSpanId(TestSpans.spanId(2)).setParentSpanId(TestSpans.spanId(1)).setName("n")
      .setResource(resource).setEvents(events).build();
    s.upsertSpan(child);
    verify(stmt).setBytes(3, TestSpans.spanId(1));
    verify(stmt).setObject(12, resource);
    verify(stmt).setObject(13, events);
  }

  @Test
  public void testUpsertTraceWithUserTenantAndSession() throws Exception {
    JdbcSpanStore s = store();
    SpanRecord root = TestSpans.rootWithIdentity(3, "svc", "op", 100, "alice", "t1", 7L);
    s.upsertTrace(root);
    verify(stmt).setLong(1, 100);
    verify(stmt).setBytes(2, TestSpans.traceId(3));
    verify(stmt).setString(3, "svc");
    verify(stmt).setString(4, "op");
    verify(stmt).setLong(5, root.getDurationNs());
    verify(stmt).setBoolean(6, false);
    verify(stmt).setString(7, "alice");
    verify(stmt).setString(8, "t1");
    verify(stmt).setLong(9, 7L);
    verify(stmt).executeUpdate();
  }

  @Test
  public void testReadAndUpsertOps() throws Exception {
    JdbcSpanStore s = store();
    LatencyHistogram h = new LatencyHistogram();
    h.record(10);
    when(rs.next()).thenReturn(true, true, true, false);
    when(rs.getLong(1)).thenReturn(60_000L, 60_000L, 120_000L);
    when(rs.getString(2)).thenReturn("svc", "svc", "svc");
    when(rs.getString(3)).thenReturn("a", "b", "c");
    when(rs.getLong(4)).thenReturn(1L, 2L, 3L);
    when(rs.getLong(5)).thenReturn(0L, 1L, 0L);
    when(rs.getBytes(6)).thenReturn(h.encode(), null, null);
    Map<Long, Map<OpsKey, OpsCell>> byMinute = s.readOps(Arrays.asList(60_000L, 120_000L));
    verify(conn).prepareStatement(JdbcSpanStore.SELECT_OPS_SQL);
    verify(stmt).setString(1, SERVER_ID);
    verify(stmt).setLong(2, 60_000);
    // A smaller set repeats its last minute in the unused parameters.
    verify(stmt, times(JdbcSpanStore.OPS_READ_MINUTES - 1)).setLong(anyInt(), eq(120_000L));
    assertEquals(2, byMinute.size());
    assertEquals(3, byMinute.get(120_000L).get(new OpsKey("svc", "c")).count());
    Map<OpsKey, OpsCell> rows = byMinute.get(60_000L);
    assertEquals(2, rows.size());
    assertEquals(1, rows.get(new OpsKey("svc", "a")).histogram().count());
    assertEquals(1, rows.get(new OpsKey("svc", "b")).errors());
    verify(rs).close();
    OpsCell cell = rows.get(new OpsKey("svc", "a"));
    s.upsertOps(60_000, new OpsKey("svc", "a"), cell);
    s.upsertOps(120_000, new OpsKey("svc", "a"), cell);
    verify(conn).prepareStatement(JdbcSpanStore.UPSERT_OPS_SQL);
    verify(stmt, times(2)).setString(4, SERVER_ID);
    verify(stmt, times(2)).setBytes(7, h.encode());
    verify(stmt, times(2)).setLong(5, 1L);
  }

  @Test
  public void testReadOpsInChunks() throws Exception {
    JdbcSpanStore s = store();
    when(rs.next()).thenReturn(false);
    List<Long> minutes = new ArrayList<>();
    for (int i = 0; i <= JdbcSpanStore.OPS_READ_MINUTES; i++) {
      minutes.add(60_000L * i);
    }
    assertTrue(s.readOps(minutes).isEmpty());
    verify(conn, times(1)).prepareStatement(JdbcSpanStore.SELECT_OPS_SQL);
    verify(stmt, times(2)).executeQuery();
    verify(stmt, times(2 * JdbcSpanStore.OPS_READ_MINUTES)).setLong(anyInt(), anyLong());
    assertTrue(s.readOps(new ArrayList<>()).isEmpty());
    verify(stmt, times(2)).executeQuery();
    verify(stmt, times(2)).setString(1, SERVER_ID);
    assertTrue(JdbcSpanStore.selectOpsSql(2).endsWith(" WHERE SERVER = ? AND MINUTE IN (?, ?)"));
  }

  @Test
  public void testLoadTombstones() throws Exception {
    JdbcSpanStore s = store();
    when(rs.next()).thenReturn(true, true, false);
    when(rs.getBytes(1)).thenReturn(TestSpans.traceId(1), TestSpans.traceId(2));
    when(rs.getLong(2)).thenReturn(500L, 0L);
    when(rs.wasNull()).thenReturn(false, true);
    List<long[]> out = new ArrayList<>();
    List<byte[]> ids = new ArrayList<>();
    long now = TombstoneCache.TTL_NANOS + 1000;
    s.loadTombstones(now, 10, (id, at) -> {
      ids.add(id);
      out.add(new long[] { at });
    });
    verify(stmt).setLong(1, 1000);
    verify(stmt).setInt(2, 10);
    assertArrayEquals(TestSpans.traceId(2), ids.get(1));
    assertEquals(500L, out.get(0)[0]);
    assertEquals(now, out.get(1)[0]);
    assertTrue(JdbcSpanStore.SELECT_DELETED_SQL.contains("LIMIT ?"));
  }

  @Test
  public void testDeleteSpansAndTrace() throws Exception {
    JdbcSpanStore s = store();
    SpanRecord root = TestSpans.root(1, "svc", "op", 100);
    s.deleteSpans(root.getTraceId());
    s.deleteSpans(root.getTraceId());
    s.deleteTrace(root);
    verify(conn, times(1)).prepareStatement(JdbcSpanStore.DELETE_SPANS_SQL);
    verify(conn, times(1)).prepareStatement(JdbcSpanStore.DELETE_TRACE_SQL);
    verify(stmt, times(2)).setBytes(1, root.getTraceId());
    verify(stmt).setLong(1, root.getStartNs());
    verify(stmt).setBytes(2, root.getTraceId());
    verify(stmt, times(3)).executeUpdate();
    verify(conn, times(0)).commit();
  }

  @Test
  public void testCommitRollbackClose() throws Exception {
    JdbcSpanStore s = store();
    s.commit();
    s.rollback();
    s.close();
    verify(conn).commit();
    verify(conn).rollback();
    verify(conn).close();
  }

  @Test
  public void testOpenWithDriver() throws Exception {
    Connection good = mock(Connection.class);
    Connection bad = mock(Connection.class);
    doThrow(new SQLException("no")).when(bad).setAutoCommit(false);
    doThrow(new SQLException("close")).when(bad).close();
    List<Connection> next = new ArrayList<>();
    next.add(good);
    next.add(bad);
    Properties[] seen = new Properties[1];
    TestDriver driver = new TestDriver((url, props) -> {
      seen[0] = props;
      return next.remove(0);
    });
    DriverManager.registerDriver(driver);
    try {
      SpanStore s = JdbcSpanStore.factory(TestDriver.URL, SERVER_ID).open();
      assertNotNull(s);
      verify(good).setAutoCommit(false);
      assertEquals("never", seen[0].getProperty("phoenix.trace.frequency"));
      try {
        JdbcSpanStore.open(TestDriver.URL, SERVER_ID);
        fail("A failed setup must fail the open");
      } catch (SQLException e) {
        assertEquals("no", e.getMessage());
        assertEquals(1, e.getSuppressed().length);
      }
      verify(bad).close();
    } finally {
      DriverManager.deregisterDriver(driver);
    }
    try {
      JdbcSpanStore.factory(null, SERVER_ID);
      fail("A null URL must be refused");
    } catch (NullPointerException e) {
      // Expected.
    }
    try {
      JdbcSpanStore.factory(TestDriver.URL, null);
      fail("A null server id must be refused");
    } catch (NullPointerException e) {
      // Expected.
    }
  }

  /** A JDBC driver that gives the connections of a test. */
  static final class TestDriver implements Driver {
    static final String URL = "jdbc:tracestoretest:x";

    private final BiFunction<String, Properties, Connection> connect;

    TestDriver(BiFunction<String, Properties, Connection> connect) {
      this.connect = connect;
    }

    @Override
    public Connection connect(String url, Properties info) {
      return acceptsURL(url) ? connect.apply(url, info) : null;
    }

    @Override
    public boolean acceptsURL(String url) {
      return URL.equals(url);
    }

    @Override
    public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
      return new DriverPropertyInfo[0];
    }

    @Override
    public int getMajorVersion() {
      return 1;
    }

    @Override
    public int getMinorVersion() {
      return 0;
    }

    @Override
    public boolean jdbcCompliant() {
      return false;
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
      throw new SQLFeatureNotSupportedException();
    }
  }
}
