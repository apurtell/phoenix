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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.TableName;
import org.apache.hadoop.hbase.client.Admin;
import org.apache.phoenix.end2end.NeedsOwnMiniClusterTest;
import org.apache.phoenix.end2end.ParallelStatsDisabledIT;
import org.apache.phoenix.traceserver.SchemaInitializer;
import org.apache.phoenix.traceserver.TraceSchema;
import org.apache.phoenix.traceserver.TraceServerConfig;
import org.apache.phoenix.traceserver.model.Clock;
import org.apache.phoenix.traceserver.model.LatencyHistogram;
import org.apache.phoenix.traceserver.model.ManualClock;
import org.apache.phoenix.traceserver.model.ServerStats;
import org.apache.phoenix.traceserver.model.SpanRecord;
import org.bson.RawBsonDocument;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.experimental.categories.Category;

@Category(NeedsOwnMiniClusterTest.class)
public class SpanWriterIT extends ParallelStatsDisabledIT {

  private static final int WEEK = 7 * 86400;

  private static final List<String> ALL_OBJECTS = Arrays.asList(TraceSchema.Spans.FULL_NAME,
    TraceSchema.Traces.FULL_NAME, "PHOENIX_TRACE.TRACES_BY_SESSION", "PHOENIX_TRACE.TRACES_BY_USER",
    "PHOENIX_TRACE.TRACES_BY_ID", TraceSchema.Deleted.FULL_NAME, TraceSchema.Ops.FULL_NAME);

  private static final String PRINCIPAL = "token:test";

  private static final String SERVER_ID = "trace-a:4318";

  private Connection conn;
  private ManualClock clock;
  private ServerStats stats;

  @Before
  public void setUpSchema() throws Exception {
    conn = DriverManager.getConnection(getUrl(), TraceServerConfig.connectionProperties());
    dropTraceTables();
    new SchemaInitializer(conn).initialize(WEEK);
    long now = Clock.SYSTEM.currentTimeMillis();
    // Start 30 seconds into a minute, so the test spans fall into one minute.
    clock = new ManualClock(now - now % OpsAggregator.MINUTE_MILLIS + 30_000);
    stats = new ServerStats(clock);
  }

  @After
  public void tearDownSchema() throws Exception {
    if (conn != null) {
      dropTraceTables();
      conn.close();
    }
  }

  private void dropTraceTables() throws Exception {
    try (Statement stmt = conn.createStatement()) {
      for (TraceSchema.Table table : TraceSchema.Table.values()) {
        stmt.execute("DROP TABLE IF EXISTS " + table.fullName() + " CASCADE");
      }
    }
    try (Admin admin = getUtility().getConnection().getAdmin()) {
      for (String name : ALL_OBJECTS) {
        TableName tableName = TableName.valueOf(name);
        if (admin.tableExists(tableName)) {
          if (admin.isTableEnabled(tableName)) {
            admin.disableTable(tableName);
          }
          admin.deleteTable(tableName);
        }
      }
    }
  }

  private SpanWriter newWriter() {
    return newWriter(SERVER_ID);
  }

  private SpanWriter newWriter(String serverId) {
    return new SpanWriter(JdbcSpanStore.factory(getUrl(), serverId), stats, clock, 1000, 100, 1,
      SpanWriter.MAX_BATCH_BYTES, new TombstoneCache(clock), new OpsAggregator());
  }

  private void cycle(SpanWriter w) throws InterruptedException {
    w.step(0);
    clock.advance(1, TimeUnit.MILLISECONDS);
    w.step(0);
  }

  private long nowNs() {
    return clock.currentTimeNanos();
  }

  private int countSpans(int trace) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
      "SELECT COUNT(*) FROM " + TraceSchema.Spans.FULL_NAME + " WHERE TRACE_ID = ?")) {
      ps.setBytes(1, TestSpans.traceId(trace));
      try (ResultSet rs = ps.executeQuery()) {
        assertTrue(rs.next());
        return rs.getInt(1);
      }
    }
  }

  /** Returns the count, the errors and the histogram count of one OPS row, or null. */
  private long[] opsRow(long minute, String service, String name) throws SQLException {
    return opsRow(minute, service, name, SERVER_ID);
  }

  /** Returns the count, the errors and the histogram count of the OPS row of a server, or null. */
  private long[] opsRow(long minute, String service, String name, String server)
    throws SQLException {
    try (PreparedStatement ps =
      conn.prepareStatement("SELECT COUNT, ERRORS, HIST FROM " + TraceSchema.Ops.FULL_NAME
        + " WHERE MINUTE = ? AND SERVICE = ? AND NAME = ? AND SERVER = ?")) {
      ps.setLong(1, minute);
      ps.setString(2, service);
      ps.setString(3, name);
      ps.setString(4, server);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new long[] { rs.getLong(1), rs.getLong(2),
          LatencyHistogram.decode(rs.getBytes(3)).count() };
      }
    }
  }

  @Test
  public void testWriteSpansTracesAndOps() throws Exception {
    try (PreparedStatement ps = conn.prepareStatement("UPSERT INTO " + TraceSchema.Deleted.FULL_NAME
      + " (TRACE_ID, DELETED_BY, DELETED_NS) VALUES (?, ?, ?)")) {
      ps.setBytes(1, TestSpans.traceId(1));
      ps.setString(2, "admin");
      ps.setLong(3, nowNs());
      ps.executeUpdate();
    }
    conn.commit();

    long minute = OpsAggregator.minuteOf(nowNs());
    SpanWriter w = newWriter();
    w.initialize();
    w.markDeleted(TestSpans.traceId(3));
    RawBsonDocument attrs = RawBsonDocument.parse("{\"db.statement\": \"SELECT 1\", \"n\": 3}");
    SpanRecord root = SpanRecord.newBuilder().setTraceId(TestSpans.traceId(2))
      .setSpanId(TestSpans.spanId(1)).setService("svc").setName("SCAN default:T")
      .setKind(SpanRecord.KIND_CLIENT).setStartNs(nowNs()).setEndNs(nowNs() + 5000)
      .setAttributes(attrs).setIngestPrincipal(PRINCIPAL).build();
    List<SpanRecord> spans = new ArrayList<>();
    spans.add(TestSpans.root(1, "svc", "SCAN default:T", nowNs()));
    spans.add(root);
    spans.add(TestSpans.span(2, 2, 1, "svc", "SCAN default:U", nowNs(), 300, true));
    spans.add(TestSpans.root(3, "svc", "SCAN default:T", nowNs()));
    assertEquals(4, w.offer(PRINCIPAL, spans));
    cycle(w);

    assertEquals(0, countSpans(1));
    assertEquals(2, countSpans(2));
    assertEquals(0, countSpans(3));
    assertEquals(2, stats.snapshot().getSpansTombstoned());
    assertEquals(2, stats.snapshot().getSpansWritten());

    try (PreparedStatement ps = conn.prepareStatement("SELECT PARENT_ID, SERVICE, NAME, KIND,"
      + " DURATION_NS, STATUS, INGEST_PRINCIPAL, EVENTS, JSON_VALUE(ATTRS, '$.n') FROM "
      + TraceSchema.Spans.FULL_NAME + " WHERE TRACE_ID = ? AND SPAN_ID = ?")) {
      ps.setBytes(1, TestSpans.traceId(2));
      ps.setBytes(2, TestSpans.spanId(1));
      try (ResultSet rs = ps.executeQuery()) {
        assertTrue(rs.next());
        assertNull(rs.getBytes(1));
        assertEquals("svc", rs.getString(2));
        assertEquals("SCAN default:T", rs.getString(3));
        assertEquals(SpanRecord.KIND_CLIENT, rs.getInt(4));
        assertEquals(5000, rs.getLong(5));
        assertEquals(SpanRecord.STATUS_UNSET, rs.getInt(6));
        assertEquals(PRINCIPAL, rs.getString(7));
        assertNull(rs.getObject(8));
        assertEquals("3", rs.getString(9));
      }
      ps.setBytes(2, TestSpans.spanId(2));
      try (ResultSet rs = ps.executeQuery()) {
        assertTrue(rs.next());
        assertArrayEquals(TestSpans.spanId(1), rs.getBytes(1));
        assertEquals(SpanRecord.STATUS_ERROR, rs.getInt(6));
      }
    }
    try (ResultSet rs = conn.createStatement().executeQuery(
      "SELECT TRACE_ID, ROOT_NAME, ERROR," + " DURATION_NS FROM " + TraceSchema.Traces.FULL_NAME)) {
      assertTrue(rs.next());
      assertArrayEquals(TestSpans.traceId(2), rs.getBytes(1));
      assertEquals("SCAN default:T", rs.getString(2));
      assertFalse(rs.getBoolean(3));
      assertEquals(5000, rs.getLong(4));
      assertFalse(rs.next());
    }

    // The rollup minute stays open in its grace period, and then the writer stores it.
    assertNull(opsRow(minute, "svc", "SCAN"));
    clock.advance(OpsAggregator.MINUTE_MILLIS + OpsAggregator.GRACE_MILLIS, TimeUnit.MILLISECONDS);
    w.step(0);
    assertArrayEquals(new long[] { 2, 1, 2 }, opsRow(minute, "svc", "SCAN"));

    // A late span for the stored minute merges into the stored row.
    w.offer(PRINCIPAL, Arrays.asList(TestSpans.span(5, 1, 0, "svc", "SCAN default:V",
      TimeUnit.MILLISECONDS.toNanos(minute + 10), 10, true)));
    cycle(w);
    assertEquals(1, countSpans(5));
    clock.advance(SpanWriter.OPS_PASS_INTERVAL_MS, TimeUnit.MILLISECONDS);
    w.step(0);
    assertArrayEquals(new long[] { 3, 2, 3 }, opsRow(minute, "svc", "SCAN"));

    // Close writes the open minutes.
    w.offer(PRINCIPAL, Arrays.asList(TestSpans.root(6, "svc", "op", nowNs())));
    w.close();
    assertEquals(1, countSpans(6));
    assertArrayEquals(new long[] { 1, 0, 1 }, opsRow(OpsAggregator.minuteOf(nowNs()), "svc", "op"));
    assertArrayEquals(new long[] { 3, 2, 3 }, opsRow(minute, "svc", "SCAN"));
    assertEquals(0, stats.snapshot().getWriterErrors());
  }

  @Test
  public void testServersKeepTheirOwnRollupRows() throws Exception {
    long minute = OpsAggregator.minuteOf(nowNs());
    SpanWriter a = newWriter("trace-a:4318");
    SpanWriter b = newWriter("trace-b:4318");
    a.initialize();
    b.initialize();
    a.offer(PRINCIPAL, Arrays.asList(TestSpans.root(11, "svc", "op", nowNs())));
    b.offer(PRINCIPAL, Arrays.asList(TestSpans.root(12, "svc", "op", nowNs()),
      TestSpans.root(13, "svc", "op", nowNs())));
    cycle(a);
    cycle(b);
    a.close();
    b.close();
    assertArrayEquals(new long[] { 1, 0, 1 }, opsRow(minute, "svc", "op", "trace-a:4318"));
    assertArrayEquals(new long[] { 2, 0, 2 }, opsRow(minute, "svc", "op", "trace-b:4318"));

    // A new writer with the same id merges into the row of that id only.
    SpanWriter again = newWriter("trace-a:4318");
    again.initialize();
    again.offer(PRINCIPAL, Arrays.asList(TestSpans.root(14, "svc", "op", nowNs())));
    cycle(again);
    again.close();
    assertEquals(minute, OpsAggregator.minuteOf(nowNs()));
    assertArrayEquals(new long[] { 2, 0, 2 }, opsRow(minute, "svc", "op", "trace-a:4318"));
    assertArrayEquals(new long[] { 2, 0, 2 }, opsRow(minute, "svc", "op", "trace-b:4318"));
    assertEquals(0, stats.snapshot().getWriterErrors());
  }

  @Test
  public void testTracesIdentityColumnsAndIndexes() throws Exception {
    SpanWriter w = newWriter();
    w.initialize();
    long start = nowNs();
    SpanRecord root = TestSpans.rootWithIdentity(8, "svc", "op", start, "alice", "t1", 77L);
    assertEquals(1, w.offer(PRINCIPAL, Arrays.asList(root)));
    cycle(w);
    w.close();

    try (ResultSet rs = conn.createStatement()
      .executeQuery("SELECT SERVICE, START_NS, PHOENIX_USER, TENANT_ID, SESSION_ID FROM "
        + TraceSchema.Traces.FULL_NAME)) {
      assertTrue(rs.next());
      assertEquals("svc", rs.getString(1));
      assertEquals(start, rs.getLong(2));
      assertEquals("alice", rs.getString(3));
      assertEquals("t1", rs.getString(4));
      assertEquals(77L, rs.getLong(5));
      assertFalse(rs.next());
    }

    // The writer upserts maintain the session and user indexes.
    String bySession =
      "SELECT TRACE_ID, ROOT_NAME FROM " + TraceSchema.Traces.FULL_NAME + " WHERE SESSION_ID = ?";
    assertIndexFinds(bySession, TraceSchema.Traces.BY_SESSION_INDEX, 77L);
    String byUser =
      "SELECT TRACE_ID, ROOT_NAME FROM " + TraceSchema.Traces.FULL_NAME + " WHERE PHOENIX_USER = ?";
    assertIndexFinds(byUser, TraceSchema.Traces.BY_USER_INDEX, "alice");
  }

  /** Checks that the query uses the index and finds the identity trace. */
  private void assertIndexFinds(String sql, String index, Object value) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("EXPLAIN " + sql)) {
      ps.setObject(1, value);
      StringBuilder plan = new StringBuilder();
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          plan.append(rs.getString(1)).append('\n');
        }
      }
      assertTrue(plan.toString(), plan.toString().contains(index));
    }
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setObject(1, value);
      try (ResultSet rs = ps.executeQuery()) {
        assertTrue(rs.next());
        assertArrayEquals(TestSpans.traceId(8), rs.getBytes(1));
        assertEquals("op", rs.getString(2));
        assertFalse(rs.next());
      }
    }
  }

  @Test
  public void testStartFromConfiguration() throws Exception {
    Configuration conf = new Configuration(false);
    conf.set(TraceServerConfig.JDBC_URL_KEY, getUrl());
    SpanWriter w = new SpanWriter(conf, stats, Clock.SYSTEM);
    w.start();
    try {
      assertEquals(2,
        w.offer(PRINCIPAL,
          Arrays.asList(TestSpans.root(7, "svc", "op", Clock.SYSTEM.currentTimeNanos()),
            TestSpans.child(7, 2, "svc", "op", Clock.SYSTEM.currentTimeNanos()))));
    } finally {
      w.close();
    }
    assertFalse(w.isAlive());
    assertEquals(2, countSpans(7));
    assertEquals(2, stats.snapshot().getSpansWritten());
    assertEquals(0, stats.snapshot().getWriterErrors());
  }
}
