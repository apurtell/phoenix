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

import static org.apache.phoenix.traceserver.api.ApiFixtures.document;
import static org.apache.phoenix.traceserver.api.ApiFixtures.spanId;
import static org.apache.phoenix.traceserver.api.ApiFixtures.traceId;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.servlet.ServletOutputStream;
import javax.servlet.WriteListener;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.TableName;
import org.apache.hadoop.hbase.client.Admin;
import org.apache.phoenix.end2end.NeedsOwnMiniClusterTest;
import org.apache.phoenix.end2end.ParallelStatsDisabledIT;
import org.apache.phoenix.traceserver.SchemaInitializer;
import org.apache.phoenix.traceserver.TraceSchema;
import org.apache.phoenix.traceserver.TraceServerConfig;
import org.apache.phoenix.traceserver.TraceServerConfig.ViewerScope;
import org.apache.phoenix.traceserver.api.TraceStore.Sort;
import org.apache.phoenix.traceserver.api.TraceStore.TraceQuery;
import org.apache.phoenix.traceserver.model.LatencyHistogram;
import org.apache.phoenix.traceserver.model.ManualClock;
import org.apache.phoenix.traceserver.model.ServerStats;
import org.apache.phoenix.traceserver.model.SpanRecord;
import org.apache.phoenix.traceserver.model.SpanSink;
import org.apache.phoenix.traceserver.model.TraceIds;
import org.apache.phoenix.util.QueryUtil;
import org.bson.RawBsonDocument;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.experimental.categories.Category;

/** Tests the query API and its SQL against the trace tables on a mini cluster. */
@Category(NeedsOwnMiniClusterTest.class)
public class TraceApiIT extends ParallelStatsDisabledIT {

  /** The clock time of the tests: one hour after a whole day. */
  private static final long NOW_MS = 86_400_000L * 20_000 + 3_600_000L;
  private static final long NOW_NS = NOW_MS * 1_000_000L;
  private static final int WEEK = 7 * 86400;
  private static final long MS = 1_000_000L;

  private static final ApiCaller ADMIN = new ApiCaller("admin", true, ViewerScope.OWN, false);
  private static final ApiCaller ALICE = new ApiCaller("alice", false, ViewerScope.OWN, false);
  private static final ApiCaller VIEWER = new ApiCaller("viewer", false, ViewerScope.ALL, false);

  private Connection conn;
  private ManualClock clock;
  private List<String> marked;
  private ApiServlet servlet;
  private ServerStats stats;
  private ManualScheduler scheduler;

  /** The result of one request. */
  private static final class Result {
    int status = HttpServletResponse.SC_OK;
    final ByteArrayOutputStream body = new ByteArrayOutputStream();

    String text() {
      return new String(body.toByteArray(), StandardCharsets.UTF_8);
    }
  }

  @Before
  public void setUp() throws Exception {
    conn = DriverManager.getConnection(getUrl(), TraceServerConfig.connectionProperties());
    conn.setAutoCommit(true);
    dropTraceTables();
    new SchemaInitializer(conn).initialize(WEEK);
    clock = new ManualClock(NOW_MS);
    marked = new ArrayList<>();
    SpanSink sink = mock(SpanSink.class);
    doAnswer(inv -> marked.add(TraceIds.toHex((byte[]) inv.getArgument(0)))).when(sink)
      .markDeleted(any(byte[].class));
    doAnswer(inv -> {
      for (Object id : (List<?>) inv.getArgument(0)) {
        marked.add(TraceIds.toHex((byte[]) id));
      }
      return null;
    }).when(sink).markDeleted(anyList());
    stats = new ServerStats(clock);
    scheduler = new ManualScheduler();
    TraceStore.Factory stores = PhoenixTraceStore.factory(getUrl());
    servlet = new ApiServlet(new Configuration(false), clock, stats, sink, stores, new AuditLog(),
      new Redeleter(stores, stats, scheduler, Redeleter.MAX_PENDING_TRACES));
  }

  @After
  public void tearDown() throws Exception {
    if (servlet != null) {
      servlet.destroy();
    }
    if (conn != null) {
      dropTraceTables();
      conn.close();
    }
  }

  /** Drops the trace tables and their HBase tables, so each test starts with no rows. */
  private void dropTraceTables() throws Exception {
    try (Statement stmt = conn.createStatement()) {
      for (TraceSchema.Table table : TraceSchema.Table.values()) {
        stmt.execute("DROP TABLE IF EXISTS " + table.fullName() + " CASCADE");
      }
    }
    List<String> names = new ArrayList<>();
    for (TraceSchema.Table table : TraceSchema.Table.values()) {
      names.add(table.fullName());
    }
    for (TraceSchema.Index index : TraceSchema.Index.values()) {
      names.add(index.fullName());
    }
    try (Admin admin = getUtility().getConnection().getAdmin()) {
      for (String name : names) {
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

  private Result call(ApiCaller caller, String method, String path, String query) throws Exception {
    Result result = new Result();
    Map<String, Object> attributes = new HashMap<>();
    attributes.put(ApiCaller.ATTRIBUTE, caller);
    HttpServletRequest req = mock(HttpServletRequest.class);
    when(req.getMethod()).thenReturn(method);
    when(req.getRequestURI()).thenReturn("/api" + path);
    when(req.getPathInfo()).thenReturn(path);
    when(req.getQueryString()).thenReturn(query);
    when(req.getProtocol()).thenReturn("HTTP/1.1");
    when(req.getAttribute(anyString())).thenAnswer(inv -> attributes.get(inv.getArgument(0)));
    HttpServletResponse resp = mock(HttpServletResponse.class);
    doAnswer(inv -> result.status = inv.getArgument(0)).when(resp).setStatus(anyInt());
    doAnswer(inv -> {
      result.body.reset();
      return null;
    }).when(resp).resetBuffer();
    when(resp.getOutputStream()).thenReturn(new ServletOutputStream() {
      @Override
      public void write(int b) {
        result.body.write(b);
      }

      @Override
      public boolean isReady() {
        return true;
      }

      @Override
      public void setWriteListener(WriteListener listener) {
        // Not used.
      }
    });
    servlet.service(req, resp);
    return result;
  }

  private Result get(ApiCaller caller, String path, String query) throws Exception {
    return call(caller, "GET", path, query);
  }

  private static void assertContains(Result r, String... parts) {
    String text = r.text();
    for (String p : parts) {
      assertTrue("missing " + p + " in " + text, text.contains(p));
    }
  }

  private void upsertTrace(int seed, long startNs, long durationNs, String user, Long session)
    throws SQLException {
    try (PreparedStatement s = conn.prepareStatement("UPSERT INTO " + TraceSchema.Traces.FULL_NAME
      + " (START_NS, TRACE_ID, SERVICE, ROOT_NAME, DURATION_NS, ERROR, PHOENIX_USER, TENANT_ID,"
      + " SESSION_ID) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
      s.setLong(1, startNs);
      s.setBytes(2, traceId(seed));
      s.setString(3, "client");
      s.setString(4, "query");
      s.setLong(5, durationNs);
      s.setBoolean(6, false);
      s.setString(7, user);
      s.setString(8, "t1");
      if (session == null) {
        s.setNull(9, Types.BIGINT);
      } else {
        s.setLong(9, session);
      }
      s.executeUpdate();
    }
  }

  private void upsertSpan(int trace, int span, int parent, String service, String name,
    long startNs, long durationNs, int status, RawBsonDocument attrs) throws SQLException {
    try (PreparedStatement s = conn.prepareStatement("UPSERT INTO " + TraceSchema.Spans.FULL_NAME
      + " (TRACE_ID, SPAN_ID, PARENT_ID, SERVICE, NAME, KIND, START_NS, DURATION_NS, STATUS,"
      + " ATTRS) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
      s.setBytes(1, traceId(trace));
      s.setBytes(2, spanId(span));
      if (parent == 0) {
        s.setNull(3, Types.BINARY);
      } else {
        s.setBytes(3, spanId(parent));
      }
      s.setString(4, service);
      s.setString(5, name);
      s.setByte(6, (byte) SpanRecord.KIND_INTERNAL);
      s.setLong(7, startNs);
      s.setLong(8, durationNs);
      s.setByte(9, (byte) status);
      s.setObject(10, attrs);
      s.executeUpdate();
    }
  }

  private void upsertOps(long minute, String service, String name, long count, long errors,
    byte[] hist) throws SQLException {
    upsertOps(minute, service, name, "trace-a:4318", count, errors, hist);
  }

  private void upsertOps(long minute, String service, String name, String server, long count,
    long errors, byte[] hist) throws SQLException {
    try (PreparedStatement s = conn.prepareStatement("UPSERT INTO " + TraceSchema.Ops.FULL_NAME
      + " (MINUTE, SERVICE, NAME, SERVER, COUNT, ERRORS, HIST) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
      s.setLong(1, minute);
      s.setString(2, service);
      s.setString(3, name);
      s.setString(4, server);
      s.setLong(5, count);
      s.setLong(6, errors);
      s.setBytes(7, hist);
      s.executeUpdate();
    }
  }

  private long count(String table, byte[] traceId) throws SQLException {
    try (PreparedStatement s =
      conn.prepareStatement("SELECT COUNT(*) FROM " + table + " WHERE TRACE_ID = ?")) {
      s.setBytes(1, traceId);
      try (ResultSet rs = s.executeQuery()) {
        assertTrue(rs.next());
        return rs.getLong(1);
      }
    }
  }

  /** Writes two traces: a three span trace of alice and a one span trace of bob. */
  private void writeTraces() throws SQLException {
    long start = NOW_NS - 10 * MS;
    upsertTrace(1, start, 8 * MS, "alice", 7L);
    upsertSpan(1, 1, 0, "client", "query", start, 8 * MS, SpanRecord.STATUS_OK, null);
    upsertSpan(1, 2, 1, "hbase-regionserver", "scan", start + MS, 6 * MS, SpanRecord.STATUS_ERROR,
      document("table", "T"));
    upsertSpan(1, 3, 2, "hbase-regionserver", "read", start + 2 * MS, 2 * MS,
      SpanRecord.STATUS_UNSET, null);
    upsertTrace(2, NOW_NS - 5 * MS, MS, "bob", 7L);
    upsertSpan(2, 1, 0, "client", "query", NOW_NS - 5 * MS, MS, SpanRecord.STATUS_OK, null);
  }

  @Test
  public void testListAndLayout() throws Exception {
    writeTraces();
    String hex1 = TraceIds.toHex(traceId(1));
    String hex2 = TraceIds.toHex(traceId(2));

    Result all = get(ADMIN, "/traces", null);
    assertEquals(all.text(), 200, all.status);
    String text = all.text();
    assertTrue(text, text.indexOf(hex2) >= 0 && text.indexOf(hex2) < text.indexOf(hex1));
    assertContains(all, "\"user\":\"alice\"", "\"sessionId\":\"7\"", "\"nextCursor\":null");

    Result paged = get(ADMIN, "/traces", "limit=1");
    assertContains(paged, hex2, "\"nextCursor\":\"" + (NOW_NS - 5 * MS) + "." + hex2 + "\"");
    Result next = get(ADMIN, "/traces", "limit=1&cursor=" + (NOW_NS - 5 * MS) + "." + hex2);
    assertContains(next, hex1);
    assertFalse(next.text().contains(hex2));

    Result byUser = get(ADMIN, "/traces", "user=alice");
    assertContains(byUser, hex1);
    assertFalse(byUser.text().contains(hex2));
    Result slow = get(ADMIN, "/traces", "sort=duration&minDurationMs=2");
    assertContains(slow, hex1);
    assertFalse(slow.text().contains(hex2));

    Result trace = get(ADMIN, "/traces/" + hex1, null);
    assertEquals(trace.text(), 200, trace.status);
    assertContains(trace, "\"traceId\":\"" + hex1 + "\"", "\"user\":\"alice\"", "\"spanCount\":3",
      "\"summaryRow\":true", "\"roots\":1", "\"orphans\":0", "\"durationNs\":\"" + 8 * MS + "\"",
      "\"depth\":2", "\"attributes\":{\"table\":\"T\"}",
      "{\"service\":\"hbase-regionserver\",\"criticalNs\":\"" + 6 * MS + "\",\"selfNs\":\"" + 6 * MS
        + "\",\"spans\":2," + "\"errors\":1}");

    Result session = get(ADMIN, "/sessions/7", null);
    assertContains(session, hex1, hex2);
    Result services = get(ADMIN, "/services", null);
    assertEquals(services.text(), 200, services.status);
    Result map = get(ADMIN, "/servicemap", null);
    assertEquals(map.text(), 200, map.status);
    assertContains(map, "hbase-regionserver");
  }

  @Test
  public void testOpsPercentiles() throws Exception {
    LatencyHistogram fast = new LatencyHistogram();
    fast.record(MS, 90);
    LatencyHistogram fastA = new LatencyHistogram();
    fastA.record(MS, 60);
    LatencyHistogram fastB = new LatencyHistogram();
    fastB.record(MS, 30);
    LatencyHistogram slow = new LatencyHistogram();
    slow.record(100 * MS, 10);
    long minute = ApiServlet.opsMinute(NOW_MS - 60_000L);
    // Two trace servers write rows for the same minute. The query adds them up.
    upsertOps(minute, "client", "query", "trace-a:4318", 60, 1, fastA.encode());
    upsertOps(minute, "client", "query", "trace-b:4318", 30, 0, fastB.encode());
    upsertOps(minute - 60_000L, "client", "query", 10, 2, slow.encode());
    upsertOps(minute, "client", "commit", 5, 0, fast.encode());
    // A row outside of the time range does not count.
    upsertOps(minute - 2 * ApiServlet.DEFAULT_WINDOW_MS, "client", "query", 1000, 1000,
      slow.encode());

    LatencyHistogram merged = new LatencyHistogram();
    merged.record(MS, 90);
    merged.record(100 * MS, 10);
    Result ops = get(ALICE, "/ops", "service=client");
    assertEquals(ops.text(), 200, ops.status);
    assertContains(ops,
      "{\"service\":\"client\",\"name\":\"query\",\"count\":\"100\",\"errors\":\"3\","
        + "\"p50Ns\":\"" + merged.percentile(0.50) + "\",\"p95Ns\":\"" + merged.percentile(0.95)
        + "\",\"p99Ns\":\"" + merged.percentile(0.99) + "\"",
      "\"name\":\"commit\"", "\"badHistograms\":0");
    assertTrue(merged.percentile(0.50) < merged.percentile(0.99));
    assertContains(get(ALICE, "/services", null), "\"services\":[\"client\"]");
  }

  @Test
  public void testDeleteWritesTheTombstoneFirst() throws Exception {
    writeTraces();
    byte[] id = traceId(1);
    String hex = TraceIds.toHex(id);
    clock.advance(1, TimeUnit.SECONDS);
    Result r = call(ADMIN, "POST", "/traces/" + hex + "/delete", null);
    assertEquals(r.text(), 200, r.status);
    assertContains(r, "\"deletedTraces\":\"1\"", "\"deletedSpans\":\"3\"");
    assertEquals(1, marked.size());
    assertEquals(hex, marked.get(0));
    assertEquals(0, count(TraceSchema.Spans.FULL_NAME, id));
    assertEquals(0, count(TraceSchema.Traces.FULL_NAME, id));
    try (PreparedStatement s = conn.prepareStatement(
      "SELECT TRACE_ID, DELETED_BY, DELETED_NS FROM " + TraceSchema.Deleted.FULL_NAME)) {
      try (ResultSet rs = s.executeQuery()) {
        assertTrue(rs.next());
        assertArrayEquals(id, rs.getBytes(1));
        assertEquals("admin", rs.getString(2));
        assertEquals(clock.currentTimeNanos(), rs.getLong(3));
        assertFalse(rs.next());
      }
    }
    assertEquals(404, get(ADMIN, "/traces/" + hex, null).status);
    assertEquals(1, count(TraceSchema.Spans.FULL_NAME, traceId(2)));

    // A retry finds no rows and still succeeds.
    Result again = call(ADMIN, "POST", "/traces/" + hex + "/delete", null);
    assertContains(again, "\"deletedTraces\":\"0\"", "\"deletedSpans\":\"0\"");

    Result session = call(ADMIN, "POST", "/sessions/7/delete", null);
    assertEquals(session.text(), 200, session.status);
    assertContains(session, "\"deletedTraces\":\"1\"", "\"deletedSpans\":\"1\"");
    assertEquals(0, count(TraceSchema.Traces.FULL_NAME, traceId(2)));
    assertEquals(3, marked.size());

    // Another trace server writes the trace before it loads the DELETED table again.
    upsertTrace(1, NOW_NS - 10 * MS, 8 * MS, "alice", 7L);
    upsertSpan(1, 4, 1, "client", "late", NOW_NS - 9 * MS, MS, SpanRecord.STATUS_OK, null);
    assertEquals(1, count(TraceSchema.Spans.FULL_NAME, id));
    assertEquals(3, scheduler.runAll());
    assertEquals(0, count(TraceSchema.Spans.FULL_NAME, id));
    assertEquals(0, count(TraceSchema.Traces.FULL_NAME, id));
    assertEquals(0, stats.snapshot().getRedeleteFailures());
  }

  @Test
  public void testRestartResumesTheSecondDeletion() throws Exception {
    writeTraces();
    byte[] recent = traceId(1);
    byte[] old = traceId(2);
    long windowNs = (Redeleter.DELAY_MS + ApiServlet.RESUME_MARGIN_MS) * MS;
    try (PreparedStatement s = conn.prepareStatement(PhoenixTraceStore.TOMBSTONE_SQL)) {
      s.setBytes(1, recent);
      s.setString(2, "admin");
      s.setLong(3, NOW_NS - windowNs + MS);
      s.executeUpdate();
      s.setBytes(1, old);
      s.setString(2, "admin");
      s.setLong(3, NOW_NS - windowNs);
      s.executeUpdate();
    }
    // The rows of both traces stay, as after a stop that dropped the second deletions.
    assertEquals(1, servlet.resumeSecondDeletions());
    assertEquals(1, scheduler.tasks.size());
    assertEquals(3, count(TraceSchema.Spans.FULL_NAME, recent));
    assertEquals(1, scheduler.runAll());
    assertEquals(0, count(TraceSchema.Spans.FULL_NAME, recent));
    assertEquals(0, count(TraceSchema.Traces.FULL_NAME, recent));
    assertEquals(1, count(TraceSchema.Spans.FULL_NAME, old));
    assertEquals(1, count(TraceSchema.Traces.FULL_NAME, old));
    assertEquals(0, stats.snapshot().getRedeleteFailures());
  }

  @Test
  public void testScopeOwnAndAll() throws Exception {
    writeTraces();
    String hex1 = TraceIds.toHex(traceId(1));
    String hex2 = TraceIds.toHex(traceId(2));

    Result own = get(ALICE, "/traces", null);
    assertContains(own, hex1);
    assertFalse(own.text().contains(hex2));
    assertContains(get(ALICE, "/traces", "user=bob"), "\"traces\":[]");
    assertEquals(200, get(ALICE, "/traces/" + hex1, null).status);
    assertEquals(404, get(ALICE, "/traces/" + hex2, null).status);
    Result ownSession = get(ALICE, "/sessions/7", null);
    assertContains(ownSession, hex1);
    assertFalse(ownSession.text().contains(hex2));
    assertEquals(403, call(ALICE, "POST", "/traces/" + hex1 + "/delete", null).status);
    assertEquals(1, count(TraceSchema.Traces.FULL_NAME, traceId(1)));

    Result all = get(VIEWER, "/traces", null);
    assertContains(all, hex1, hex2);
    assertEquals(200, get(VIEWER, "/traces/" + hex2, null).status);
    assertContains(get(VIEWER, "/sessions/7", null), hex1, hex2);
    assertEquals(403, get(VIEWER, "/status", null).status);
  }

  private String explain(String sql, Object... binds) throws SQLException {
    try (PreparedStatement s = conn.prepareStatement("EXPLAIN " + sql)) {
      for (int i = 0; i < binds.length; i++) {
        s.setObject(i + 1, binds[i]);
      }
      try (ResultSet rs = s.executeQuery()) {
        return QueryUtil.getExplainPlan(rs);
      }
    }
  }

  @Test
  public void testQueryPlans() throws Exception {
    writeTraces();
    byte[] id = traceId(1);
    TraceQuery byUser = new TraceQuery();
    byUser.user = "alice";
    String userPlan = explain(PhoenixTraceStore.listSql(byUser), 0L, NOW_NS, "alice", 10);
    assertTrue(userPlan, userPlan.contains(TraceSchema.Traces.BY_USER_INDEX));
    assertTrue(userPlan, userPlan.contains("RANGE SCAN"));

    String findPlan = explain(PhoenixTraceStore.FIND_TRACE_SQL, id);
    assertTrue(findPlan, findPlan.contains(TraceSchema.Traces.BY_ID_INDEX));
    assertTrue(findPlan, findPlan.contains("RANGE SCAN"));

    String sessionPlan = explain(PhoenixTraceStore.sessionSql(true), 7L, "alice", 10);
    assertTrue(sessionPlan, sessionPlan.contains(TraceSchema.Traces.BY_SESSION_INDEX));
    assertTrue(sessionPlan, sessionPlan.contains("RANGE SCAN"));

    String spansPlan = explain(PhoenixTraceStore.READ_SPANS_SQL, id, 10);
    assertTrue(spansPlan, spansPlan.contains("RANGE SCAN OVER " + TraceSchema.Spans.FULL_NAME));

    String linksPlan = explain(PhoenixTraceStore.linksSql(2), id, traceId(2), 10);
    assertTrue(linksPlan, linksPlan.contains(TraceSchema.Spans.FULL_NAME));
    assertFalse(linksPlan, linksPlan.contains("FULL SCAN"));

    String opsPlan = explain(PhoenixTraceStore.opsSql(true), 0L, NOW_MS, "client");
    // The minute range bounds the scan. With a service filter, the plan can be a skip scan.
    assertTrue(opsPlan, opsPlan.contains("OVER " + TraceSchema.Ops.FULL_NAME));
    assertTrue(opsPlan, opsPlan.contains("RANGE SCAN") || opsPlan.contains("SKIP SCAN"));
    assertFalse(opsPlan, opsPlan.contains("FULL SCAN"));
    String allOps = explain(PhoenixTraceStore.opsSql(false), 0L, NOW_MS);
    assertTrue(allOps, allOps.contains("RANGE SCAN OVER " + TraceSchema.Ops.FULL_NAME));

    String recentPlan = explain(PhoenixTraceStore.RECENT_SQL, 0L, NOW_NS, 10);
    assertTrue(recentPlan, recentPlan.contains("RANGE SCAN OVER " + TraceSchema.Traces.FULL_NAME));

    // The default list scans the TRACES key range of the time window.
    String listPlan = explain(PhoenixTraceStore.listSql(new TraceQuery()), 0L, NOW_NS, 10);
    assertTrue(listPlan, listPlan.contains("RANGE SCAN OVER " + TraceSchema.Traces.FULL_NAME));
    assertFalse(listPlan, listPlan.contains("FULL SCAN"));

    // Every other filter, the duration sort and the cursor keep the same key range.
    TraceQuery filtered = new TraceQuery();
    filtered.service = "client";
    filtered.rootName = "root";
    filtered.tenant = "t1";
    filtered.errorOnly = true;
    filtered.minDurationNs = 1L;
    filtered.maxDurationNs = 10L;
    filtered.sort = Sort.DURATION;
    filtered.cursorStartNs = NOW_NS;
    filtered.cursorTraceId = id;
    String filteredPlan = explain(PhoenixTraceStore.listSql(filtered), 0L, NOW_NS, "client", "root",
      "t1", 1L, 10L, NOW_NS, NOW_NS, id, 10);
    assertTrue(filteredPlan,
      filteredPlan.contains("RANGE SCAN OVER " + TraceSchema.Traces.FULL_NAME));
    assertFalse(filteredPlan, filteredPlan.contains("FULL SCAN"));
    TraceQuery cursor = new TraceQuery();
    cursor.cursorStartNs = NOW_NS;
    cursor.cursorTraceId = id;
    String cursorPlan =
      explain(PhoenixTraceStore.listSql(cursor), 0L, NOW_NS, NOW_NS, NOW_NS, id, 10);
    assertTrue(cursorPlan, cursorPlan.contains("RANGE SCAN OVER " + TraceSchema.Traces.FULL_NAME));
    assertFalse(cursorPlan, cursorPlan.contains("FULL SCAN"));

    String servicesPlan = explain(PhoenixTraceStore.SERVICES_SQL, 0L, NOW_MS, 10);
    assertTrue(servicesPlan, servicesPlan.contains("RANGE SCAN OVER " + TraceSchema.Ops.FULL_NAME));
    assertFalse(servicesPlan, servicesPlan.contains("FULL SCAN"));

    // The deletions touch only the rows of one trace.
    String deleteSpansPlan = explain(PhoenixTraceStore.DELETE_SPANS_SQL, id);
    assertTrue(deleteSpansPlan,
      deleteSpansPlan.contains("RANGE SCAN OVER " + TraceSchema.Spans.FULL_NAME));
    assertFalse(deleteSpansPlan, deleteSpansPlan.contains("FULL SCAN"));
    String deleteTracePlan = explain(PhoenixTraceStore.DELETE_TRACE_SQL, 1_000L, id);
    // The full primary key gives a single row delete with no scan.
    assertTrue(deleteTracePlan, deleteTracePlan.contains("DELETE SINGLE ROW"));
    assertFalse(deleteTracePlan, deleteTracePlan.contains("SCAN"));
  }
}
