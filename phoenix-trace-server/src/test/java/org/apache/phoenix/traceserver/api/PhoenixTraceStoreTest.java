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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.apache.phoenix.traceserver.api.TraceStore.SpanBatch;
import org.apache.phoenix.traceserver.api.TraceStore.TraceKey;
import org.apache.phoenix.traceserver.api.TraceStore.TraceQuery;
import org.apache.phoenix.traceserver.api.TraceStore.TraceSummary;
import org.apache.phoenix.traceserver.model.SpanRecord;
import org.bson.RawBsonDocument;
import org.junit.Before;
import org.junit.Test;
import org.mockito.stubbing.OngoingStubbing;

/** Tests the SQL and the row mapping of the Phoenix trace store on a mock connection. */
public class PhoenixTraceStoreTest {

  private Connection connection;
  private PreparedStatement statement;
  private ResultSet rs;
  private PhoenixTraceStore store;

  @Before
  public void setUp() throws SQLException {
    connection = mock(Connection.class);
    statement = mock(PreparedStatement.class);
    rs = mock(ResultSet.class);
    when(connection.prepareStatement(anyString())).thenReturn(statement);
    when(statement.executeQuery()).thenReturn(rs);
    store = new PhoenixTraceStore(connection);
  }

  private void rows(int n) throws SQLException {
    OngoingStubbing<Boolean> s = when(rs.next());
    for (int i = 0; i < n; i++) {
      s = s.thenReturn(true);
    }
    s.thenReturn(false);
  }

  @Test
  public void testListSqlDependsOnlyOnTheFilters() {
    TraceQuery q = new TraceQuery();
    String plain = PhoenixTraceStore.listSql(q);
    assertFalse(plain.contains("INDEX("));
    assertTrue(plain.endsWith("ORDER BY START_NS DESC, TRACE_ID LIMIT ?"));
    q.user = "u";
    q.service = "s";
    q.rootName = "r";
    q.tenant = "t";
    q.errorOnly = true;
    q.minDurationNs = 1L;
    q.maxDurationNs = 2L;
    q.cursorStartNs = 3L;
    q.cursorTraceId = traceId(1);
    q.sort = TraceStore.Sort.DURATION;
    String all = PhoenixTraceStore.listSql(q);
    assertTrue(all, all.contains(" TRACES_BY_USER) */"));
    assertTrue(all, all.contains("ERROR = TRUE"));
    assertTrue(all, all.contains("DURATION_NS DESC NULLS LAST"));
    assertEquals(12, all.length() - all.replace("?", "").length());
    q.user = "other";
    assertEquals(all, PhoenixTraceStore.listSql(q));
  }

  @Test
  public void testOtherSqlTexts() {
    assertTrue(PhoenixTraceStore.sessionSql(true).contains("PHOENIX_USER = ?"));
    assertFalse(PhoenixTraceStore.sessionSql(false).contains("PHOENIX_USER = ?"));
    assertTrue(PhoenixTraceStore.opsSql(true).endsWith("SERVICE = ?"));
    assertTrue(PhoenixTraceStore.linksSql(3).endsWith("IN (?, ?, ?) LIMIT ?"));
    assertTrue(PhoenixTraceStore.FIND_TRACE_SQL.contains("TRACES_BY_ID"));
  }

  @Test
  public void testListTracesBindsAndMaps() throws SQLException {
    rows(3);
    when(rs.getBytes(1)).thenReturn(traceId(1));
    when(rs.getLong(2)).thenReturn(10L);
    when(rs.getString(3)).thenReturn("svc");
    when(rs.getLong(5)).thenReturn(0L, 7L);
    when(rs.wasNull()).thenReturn(true, true, false, false);
    when(rs.getBoolean(6)).thenReturn(true);
    TraceQuery q = new TraceQuery();
    q.fromNs = 1;
    q.toNs = 2;
    q.user = "u";
    q.minDurationNs = 5L;
    q.cursorStartNs = 9L;
    q.cursorTraceId = traceId(2);
    q.limit = 2;
    List<TraceSummary> result = store.listTraces(q);
    assertEquals(2, result.size());
    assertNull(result.get(0).durationNs);
    assertNull(result.get(0).sessionId);
    assertEquals(Long.valueOf(7), result.get(1).durationNs);
    assertTrue(result.get(0).error);
    verify(statement).setQueryTimeout(PhoenixTraceStore.QUERY_TIMEOUT_SECONDS);
    verify(statement).setLong(1, 1L);
    verify(statement).setLong(2, 2L);
    verify(statement).setString(3, "u");
    verify(statement).setLong(4, 5L);
    verify(statement).setLong(5, 9L);
    verify(statement).setLong(6, 9L);
    verify(statement).setBytes(7, traceId(2));
    verify(statement).setInt(8, 2);
    verify(statement).close();
    verify(rs).close();
  }

  @Test
  public void testListTracesWithAllTextFilters() throws SQLException {
    rows(0);
    TraceQuery q = new TraceQuery();
    q.service = "s";
    q.rootName = "r";
    q.tenant = "t";
    q.maxDurationNs = 4L;
    q.limit = 1;
    assertTrue(store.listTraces(q).isEmpty());
    verify(statement).setString(3, "s");
    verify(statement).setString(4, "r");
    verify(statement).setString(5, "t");
    verify(statement).setLong(6, 4L);
    verify(statement).setInt(7, 1);
  }

  @Test
  public void testFindTrace() throws SQLException {
    rows(2);
    when(rs.getLong(1)).thenReturn(5L, 6L);
    when(rs.getString(2)).thenReturn("u", "v");
    byte[] id = traceId(1);
    List<TraceKey> keys = store.findTrace(id);
    assertEquals(2, keys.size());
    assertEquals(6L, keys.get(1).startNs);
    assertEquals("v", keys.get(1).phoenixUser);
    assertArrayEquals(id, keys.get(0).traceId);
  }

  private void spanRow(byte[] span, RawBsonDocument attrs) throws SQLException {
    when(rs.getBytes(1)).thenReturn(span);
    when(rs.getString(4)).thenReturn("name");
    when(rs.getObject(10)).thenReturn(attrs);
  }

  @Test
  public void testReadSpansCaps() throws SQLException {
    rows(5);
    spanRow(spanId(1), document("k", "v"));
    SpanBatch batch = store.readSpans(traceId(1), 3, Long.MAX_VALUE);
    assertEquals(3, batch.spans.size());
    assertTrue(batch.truncated);
    verify(statement).setInt(2, 4);
    assertEquals("name", batch.spans.get(0).getName());
    assertEquals("v", batch.spans.get(0).getAttributes().getString("k").getValue());
  }

  @Test
  public void testReadSpansByteBudget() throws SQLException {
    rows(5);
    RawBsonDocument doc = document("k", "v");
    spanRow(spanId(1), doc);
    long size = doc.getByteBuffer().remaining();
    SpanBatch batch = store.readSpans(traceId(1), 10, size * 2);
    assertEquals(2, batch.spans.size());
    assertTrue(batch.truncated);
  }

  @Test
  public void testReadSpansCountsUnreadableRows() throws SQLException {
    rows(2);
    when(rs.getBytes(1)).thenReturn(new byte[3], spanId(2));
    when(rs.getString(4)).thenReturn(null);
    when(rs.getInt(5)).thenReturn(0);
    when(rs.wasNull()).thenReturn(true);
    SpanBatch batch = store.readSpans(traceId(1), 10, 100);
    assertEquals(1, batch.spans.size());
    assertEquals(1, batch.unreadable);
    assertFalse(batch.truncated);
    SpanRecord s = batch.spans.get(0);
    assertEquals("", s.getName());
    assertEquals(SpanRecord.KIND_UNSPECIFIED, s.getKind());
    assertEquals(SpanRecord.STATUS_UNSET, s.getStatus());
  }

  @Test
  public void testToSpan() {
    byte[] t = traceId(1);
    assertNull(
      PhoenixTraceStore.toSpan(t, null, null, null, "n", 1, 0, 0, 0, null, null, null, null, null));
    assertNull(PhoenixTraceStore.toSpan(t, spanId(1), new byte[3], null, "n", 1, 0, 0, 0, null,
      null, null, null, null));
    SpanRecord s = PhoenixTraceStore.toSpan(t, spanId(1), spanId(2), "svc", "n", 99,
      Long.MAX_VALUE - 5, 100, 42, "m", null, null, null, "p");
    assertNotNull(s);
    assertEquals(SpanRecord.KIND_UNSPECIFIED, s.getKind());
    assertEquals(SpanRecord.STATUS_UNSET, s.getStatus());
    assertEquals(5, s.getDurationNs());
    assertEquals("p", s.getIngestPrincipal());
    SpanRecord neg =
      PhoenixTraceStore.toSpan(t, spanId(1), null, "svc", "n", -1, 10, -5, SpanRecord.STATUS_ERROR,
        "bad", document("a", "b"), document("c", "d"), document("e", "f"), null);
    assertEquals(0, neg.getDurationNs());
    assertTrue(neg.isError());
    assertTrue(neg.isRoot());
    assertNull(PhoenixTraceStore.document("text"));
    RawBsonDocument doc = document("a", "b");
    assertSame(doc, PhoenixTraceStore.document(doc));
  }

  @Test
  public void testSessionServicesOpsAndRecent() throws SQLException {
    rows(1);
    when(rs.getBytes(1)).thenReturn(traceId(1));
    assertEquals(1, store.sessionTraces(7L, "u", 5).size());
    verify(statement).setLong(1, 7L);
    verify(statement).setString(2, "u");
    verify(statement).setInt(3, 5);

    rows(1);
    assertEquals(1, store.sessionTraces(7L, null, 5).size());
    verify(statement).setInt(2, 5);

    rows(2);
    when(rs.getString(1)).thenReturn("a", "b");
    assertEquals(Arrays.asList("a", "b"), store.services(1, 2, 3));

    rows(3);
    List<String> seen = new ArrayList<>();
    store.scanOps(1, 2, "svc", (service, name, count, errors, hist) -> {
      seen.add(service);
      return seen.size() < 2;
    });
    assertEquals(2, seen.size());
    verify(statement).setString(3, "svc");

    rows(1);
    store.scanOps(1, 2, null, (service, name, count, errors, hist) -> true);

    rows(2);
    when(rs.getBytes(1)).thenReturn(traceId(1), traceId(2));
    assertEquals(2, store.recentTraceIds(1, 2, 10).size());
  }

  @Test
  public void testRecentTombstonesBindTheTimeAndTheLimit() throws SQLException {
    rows(2);
    when(rs.getBytes(1)).thenReturn(traceId(1), traceId(2));
    List<byte[]> ids = store.recentTombstones(123L, 7);
    assertEquals(2, ids.size());
    assertArrayEquals(traceId(2), ids.get(1));
    verify(connection).prepareStatement(PhoenixTraceStore.RECENT_TOMBSTONES_SQL);
    verify(statement).setLong(1, 123L);
    verify(statement).setInt(2, 7);
    assertTrue(PhoenixTraceStore.RECENT_TOMBSTONES_SQL.contains("DELETED_NS > ?"));
  }

  @Test
  public void testSpanLinksChunksAndCaps() throws SQLException {
    List<byte[]> ids = new ArrayList<>();
    for (int i = 1; i <= PhoenixTraceStore.IN_LIST_SIZE + 1; i++) {
      ids.add(traceId(i));
    }
    // The first chunk gives two rows, the second chunk gives one.
    when(rs.next()).thenReturn(true, true, false, true, false);
    when(rs.getBytes(1)).thenReturn(traceId(1));
    when(rs.getBytes(2)).thenReturn(spanId(1));
    when(rs.getInt(5)).thenReturn(SpanRecord.STATUS_ERROR, 0, 0);
    when(rs.wasNull()).thenReturn(false, true, false);
    List<TraceStore.SpanLink> links = store.spanLinks(ids, 10);
    assertEquals(3, links.size());
    assertTrue(links.get(0).error);
    assertFalse(links.get(1).error);
    verify(connection).prepareStatement(PhoenixTraceStore.linksSql(PhoenixTraceStore.IN_LIST_SIZE));
    verify(connection).prepareStatement(PhoenixTraceStore.linksSql(1));
    verify(statement).setInt(PhoenixTraceStore.IN_LIST_SIZE + 1, 10);
    verify(statement).setInt(2, 8);
  }

  @Test
  public void testSpanLinksStopsAtTheCap() throws SQLException {
    List<byte[]> ids = new ArrayList<>();
    for (int i = 1; i <= PhoenixTraceStore.IN_LIST_SIZE + 1; i++) {
      ids.add(traceId(i));
    }
    rows(2);
    assertEquals(2, store.spanLinks(ids, 2).size());
    verify(connection, times(1)).prepareStatement(anyString());
  }

  @Test
  public void testWrites() throws SQLException {
    when(statement.executeUpdate()).thenReturn(1, 4, 1);
    store.writeTombstone(traceId(1), "admin", 99L);
    verify(statement).setString(2, "admin");
    verify(statement).setLong(3, 99L);
    assertEquals(4, store.deleteSpans(traceId(1)));
    assertEquals(1, store.deleteTraceRow(new TraceKey(5L, traceId(1), "u")));
    verify(statement).setLong(1, 5L);
    verify(connection, times(3)).setAutoCommit(true);
    store.close();
    verify(connection).close();
  }

  @Test
  public void testPrepareClosesOnFailure() throws SQLException {
    doThrow(new SQLException("timeout")).when(statement).setQueryTimeout(anyInt());
    try {
      store.findTrace(traceId(1));
      fail("expected SQLException");
    } catch (SQLException e) {
      assertEquals("timeout", e.getMessage());
    }
    verify(statement).close();
    verify(statement, never()).executeQuery();
  }

  @Test
  public void testFactoryNeedsUrl() {
    try {
      PhoenixTraceStore.factory(null);
      fail("expected NullPointerException");
    } catch (NullPointerException e) {
      // Expected.
    }
    assertNotNull(PhoenixTraceStore.factory("jdbc:phoenix:none"));
  }
}
