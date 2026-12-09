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

import static org.apache.phoenix.traceserver.api.ApiFixtures.span;
import static org.apache.phoenix.traceserver.api.ApiFixtures.traceId;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.servlet.ServletException;
import javax.servlet.ServletOutputStream;
import javax.servlet.WriteListener;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.apache.hadoop.conf.Configuration;
import org.apache.phoenix.traceserver.TraceServerConfig;
import org.apache.phoenix.traceserver.TraceServerConfig.ViewerScope;
import org.apache.phoenix.traceserver.model.LatencyHistogram;
import org.apache.phoenix.traceserver.model.ManualClock;
import org.apache.phoenix.traceserver.model.ServerStats;
import org.apache.phoenix.traceserver.model.SpanSink;
import org.apache.phoenix.traceserver.model.TraceIds;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.Logger;

/** Tests the routes, the roles and the scope of the query API on an in-memory store. */
public class ApiServletTest {

  /** The clock time of the tests: one hour after a whole day. */
  private static final long NOW_MS = 86_400_000L * 20_000 + 3_600_000L;
  private static final long NOW_NS = NOW_MS * 1_000_000L;

  private static final ApiCaller ADMIN = new ApiCaller("admin", true, ViewerScope.OWN, false);
  private static final ApiCaller ALICE = new ApiCaller("alice", false, ViewerScope.OWN, false);
  private static final ApiCaller VIEWER = new ApiCaller("viewer", false, ViewerScope.ALL, false);

  private ManualClock clock;
  private ServerStats stats;
  private FakeTraceStore store;
  private SpanSink sink;
  private Logger auditLogger;
  private ApiServlet servlet;
  private ManualScheduler scheduler;

  /** The result of one request. */
  private static final class Result {
    int status = HttpServletResponse.SC_OK;
    final Map<String, String> headers = new HashMap<>();
    final ByteArrayOutputStream body = new ByteArrayOutputStream();
    final Map<String, Object> attributes = new HashMap<>();
    boolean committed;

    String text() {
      return new String(body.toByteArray(), StandardCharsets.UTF_8);
    }
  }

  @Before
  public void setUp() {
    clock = new ManualClock(NOW_MS);
    stats = new ServerStats(clock);
    store = new FakeTraceStore();
    sink = mock(SpanSink.class);
    doAnswer(inv -> {
      store.calls.add("sink:" + TraceIds.toHex((byte[]) inv.getArgument(0)));
      return null;
    }).when(sink).markDeleted(any(byte[].class));
    doAnswer(inv -> {
      StringBuilder ids = new StringBuilder("sinks:");
      for (Object id : (List<?>) inv.getArgument(0)) {
        ids.append(ids.length() > 6 ? "," : "").append(TraceIds.toHex((byte[]) id));
      }
      store.calls.add(ids.toString());
      return null;
    }).when(sink).markDeleted(anyList());
    auditLogger = mock(Logger.class);
    scheduler = new ManualScheduler();
    servlet = new ApiServlet(new Configuration(false), clock, stats, sink, store.factory(),
      new AuditLog(auditLogger),
      new Redeleter(store.factory(), stats, scheduler, Redeleter.MAX_PENDING_TRACES));
  }

  private Result call(ApiCaller caller, String method, String path, String query)
    throws IOException, ServletException {
    return call(servlet, caller, method, path, query, new Result());
  }

  private static Result call(ApiServlet servlet, ApiCaller caller, String method, String path,
    String query, Result result) throws IOException, ServletException {
    HttpServletRequest req = mock(HttpServletRequest.class);
    when(req.getMethod()).thenReturn(method);
    when(req.getRequestURI()).thenReturn("/api" + path);
    when(req.getPathInfo()).thenReturn(path);
    when(req.getQueryString()).thenReturn(query);
    when(req.getProtocol()).thenReturn("HTTP/1.1");
    if (caller != null) {
      result.attributes.put(ApiCaller.ATTRIBUTE, caller);
    }
    when(req.getAttribute(anyString()))
      .thenAnswer(inv -> result.attributes.get(inv.getArgument(0)));
    doAnswer(inv -> result.attributes.put(inv.getArgument(0), inv.getArgument(1))).when(req)
      .setAttribute(anyString(), any());
    HttpServletResponse resp = mock(HttpServletResponse.class);
    doAnswer(inv -> result.status = inv.getArgument(0)).when(resp).setStatus(anyInt());
    doAnswer(inv -> result.headers.put(inv.getArgument(0), inv.getArgument(1))).when(resp)
      .setHeader(anyString(), anyString());
    doAnswer(inv -> result.headers.put("Content-Type", inv.getArgument(0))).when(resp)
      .setContentType(anyString());
    doAnswer(inv -> {
      result.body.reset();
      return null;
    }).when(resp).resetBuffer();
    when(resp.isCommitted()).thenAnswer(inv -> result.committed);
    ServletOutputStream out = new ServletOutputStream() {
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
    };
    when(resp.getOutputStream()).thenReturn(out);
    servlet.service(req, resp);
    return result;
  }

  private Result get(ApiCaller caller, String path) throws IOException, ServletException {
    return call(caller, "GET", path, null);
  }

  private Result get(ApiCaller caller, String path, String query)
    throws IOException, ServletException {
    return call(caller, "GET", path, query);
  }

  private Result post(ApiCaller caller, String path) throws IOException, ServletException {
    return call(caller, "POST", path, null);
  }

  private static void assertContains(Result r, String... parts) {
    String text = r.text();
    for (String p : parts) {
      assertTrue("missing " + p + " in " + text, text.contains(p));
    }
  }

  private static void assertError(Result r, int status) {
    assertEquals(r.text(), status, r.status);
    assertContains(r, "\"status\":" + status);
    assertEquals(ApiServlet.JSON_CONTENT_TYPE, r.headers.get("Content-Type"));
    assertEquals("no-store", r.headers.get("Cache-Control"));
  }

  private void addTrace(int seed, long startNs, String user, Long session) {
    store.addTrace(traceId(seed), startNs, "svc", "root", 100L, false, user, "t1", session);
  }

  @Test
  public void testMe() throws Exception {
    Result admin = get(ADMIN, "/me");
    assertEquals(200, admin.status);
    assertContains(admin, "\"user\":\"admin\"", "\"admin\":true",
      "\"roles\":[\"admin\",\"viewer\"]", "\"scope\":\"all\"", "\"csrfHeader\":\"X-XSRF-HEADER\"",
      "\"insecure\":false");
    Result alice = get(ALICE, "/me");
    assertContains(alice, "\"user\":\"alice\"", "\"admin\":false", "\"roles\":[\"viewer\"]",
      "\"scope\":\"own\"", "\"insecure\":false");
    // A viewer with the all scope sees every trace but holds no admin role.
    Result viewer = get(VIEWER, "/me");
    assertEquals(200, viewer.status);
    assertContains(viewer, "\"user\":\"viewer\"", "\"admin\":false", "\"roles\":[\"viewer\"]",
      "\"scope\":\"all\"", "\"insecure\":false");
    Result insecure = get(new ApiCaller("anonymous", true, ViewerScope.OWN, true), "/me");
    assertContains(insecure, "\"user\":\"anonymous\"", "\"admin\":true", "\"scope\":\"all\"",
      "\"insecure\":true");
    assertError(get(ALICE, "/me", "x=1"), 400);
    // The page sends the CSRF header that the server names, so a custom name must reach it.
    Configuration conf = new Configuration(false);
    conf.set(TraceServerConfig.HTTP_CSRF_HEADER_KEY, " X-Trace-Csrf ");
    ApiServlet custom =
      new ApiServlet(conf, clock, stats, sink, store.factory(), new AuditLog(auditLogger),
        new Redeleter(store.factory(), stats, scheduler, Redeleter.MAX_PENDING_TRACES));
    Result named = call(custom, VIEWER, "GET", "/me", null, new Result());
    assertEquals(200, named.status);
    assertContains(named, "\"csrfHeader\":\"X-Trace-Csrf\"");
    assertEquals(0, store.opened);
  }

  @Test
  public void testNoCallerIsForbidden() throws Exception {
    Result r = get(null, "/me");
    assertError(r, 403);
    assertEquals(Boolean.TRUE, r.attributes.get(AuditLog.AUDITED_ATTRIBUTE));
    verify(auditLogger).warn(anyString(), any(), any(), any(), any());
  }

  @Test
  public void testUnknownRoutesAndMethods() throws Exception {
    assertError(get(ADMIN, "/nope"), 404);
    assertError(get(ADMIN, ""), 404);
    assertError(get(ADMIN, null), 404);
    assertError(get(ADMIN, "/traces/a/b/c"), 404);
    assertError(get(ADMIN, "/sessions/1/x"), 404);
    Result postList = post(ADMIN, "/traces");
    assertError(postList, 405);
    assertEquals("GET, HEAD", postList.headers.get("Allow"));
    Result getDelete = get(ADMIN, "/traces/" + TraceIds.toHex(traceId(1)) + "/delete");
    assertError(getDelete, 405);
    assertEquals("POST", getDelete.headers.get("Allow"));
    for (String route : Arrays.asList("/services", "/ops", "/servicemap", "/status", "/me",
      "/sessions/1", "/traces/" + TraceIds.toHex(traceId(1)))) {
      assertError(post(ADMIN, route), 405);
    }
  }

  @Test
  public void testListTraces() throws Exception {
    addTrace(1, NOW_NS - 3_000_000L, "alice", 7L);
    addTrace(2, NOW_NS - 2_000_000L, "bob", 7L);
    addTrace(3, NOW_NS - 1_000_000L, "alice", null);
    Result r = get(ADMIN, "/traces");
    assertEquals(200, r.status);
    assertContains(r, "\"from\":\"" + (NOW_MS - ApiServlet.DEFAULT_WINDOW_MS) + "\"",
      "\"to\":\"" + NOW_MS + "\"", "\"nextCursor\":null", "\"tenant\":\"t1\"",
      "\"sessionId\":\"7\"", "\"sessionId\":null", "\"durationNs\":\"100\"");
    String text = r.text();
    assertTrue(text.indexOf(TraceIds.toHex(traceId(3))) < text.indexOf(TraceIds.toHex(traceId(1))));
    assertNull(store.lastQuery.user);
    assertEquals(1, store.opened);
    assertEquals(1, store.closed);
    verify(auditLogger).info(anyString(), any(), any());

    // A viewer with the own scope sees only the own traces.
    Result own = get(ALICE, "/traces");
    assertEquals("alice", store.lastQuery.user);
    assertFalse(own.text().contains(TraceIds.toHex(traceId(2))));
    get(ALICE, "/traces", "user=alice");
    assertEquals("alice", store.lastQuery.user);

    // A viewer with the own scope who asks for another user gets an empty list.
    int opened = store.opened;
    Result other = get(ALICE, "/traces", "user=bob");
    assertContains(other, "\"traces\":[]");
    assertEquals(opened, store.opened);

    // A viewer with the all scope can filter by user.
    get(VIEWER, "/traces", "user=bob");
    assertEquals("bob", store.lastQuery.user);
    get(VIEWER, "/traces");
    assertNull(store.lastQuery.user);
  }

  @Test
  public void testListFiltersAndValidation() throws Exception {
    get(ADMIN, "/traces", "from=1000&to=2000&service=s&op=o&tenant=t&error=true"
      + "&minDurationMs=2&maxDurationMs=3&limit=10&sort=duration");
    TraceStore.TraceQuery q = store.lastQuery;
    assertEquals(1_000_000_000L, q.fromNs);
    assertEquals(2_000_000_000L, q.toNs);
    assertEquals("s", q.service);
    assertEquals("o", q.rootName);
    assertEquals("t", q.tenant);
    assertTrue(q.errorOnly);
    assertEquals(Long.valueOf(2_000_000L), q.minDurationNs);
    assertEquals(Long.valueOf(3_000_000L), q.maxDurationNs);
    assertEquals(10, q.limit);
    assertEquals(TraceStore.Sort.DURATION, q.sort);

    get(ADMIN, "/traces", "minDurationMs=&maxDurationMs=");
    assertNull(store.lastQuery.minDurationNs);
    assertEquals(ApiServlet.DEFAULT_LIMIT, store.lastQuery.limit);

    assertError(get(ADMIN, "/traces", "from=2000&to=1000"), 400);
    assertError(get(ADMIN, "/traces", "from=1000&to=1000"), 400);
    assertError(get(ADMIN, "/traces", "to=0"), 400);
    assertError(get(ADMIN, "/traces", "limit=501"), 400);
    assertError(get(ADMIN, "/traces", "sort=size"), 400);
    assertError(get(ADMIN, "/traces", "bogus=1"), 400);
    assertError(get(ADMIN, "/traces", "cursor=1.00&sort=duration"), 400);
    assertError(get(ADMIN, "/traces", "cursor=nodot"), 400);
    assertError(get(ADMIN, "/traces", "cursor=x." + TraceIds.toHex(traceId(1))), 400);
    assertError(get(ADMIN, "/traces", "cursor=.abc"), 400);
  }

  @Test
  public void testListPagesWithACursor() throws Exception {
    for (int i = 1; i <= 5; i++) {
      addTrace(i, NOW_NS - i * 1_000_000L, "alice", null);
    }
    // Two traces share a start time, so the trace id breaks the tie.
    addTrace(6, NOW_NS - 2_000_000L, "alice", null);
    Result first = get(ADMIN, "/traces", "limit=2");
    String cursor = (NOW_NS - 2_000_000L) + "." + TraceIds.toHex(traceId(2));
    assertContains(first, "\"nextCursor\":\"" + cursor + "\"");
    Result second = get(ADMIN, "/traces", "limit=2&cursor=" + cursor);
    assertContains(second, TraceIds.toHex(traceId(6)), TraceIds.toHex(traceId(3)));
    assertEquals(Long.valueOf(NOW_NS - 2_000_000L), store.lastQuery.cursorStartNs);
    Result sorted = get(ADMIN, "/traces", "limit=2&sort=duration");
    assertContains(sorted, "\"nextCursor\":null");
  }

  @Test
  public void testGetTrace() throws Exception {
    addTrace(1, 1000, "alice", null);
    store.addSpans(span(1, 1, 0, "svc", "root", 1000, 2000, false),
      span(1, 2, 1, "db", "query", 1200, 1800, true),
      span(1, 3, 2, "db", "scan", 1300, 1400, "table", "T<1>"));
    String hex = TraceIds.toHex(traceId(1));
    Result r = get(ADMIN, "/traces/" + hex);
    assertEquals(r.text(), 200, r.status);
    assertContains(r, "\"traceId\":\"" + hex + "\"", "\"user\":\"alice\"", "\"startNs\":\"1000\"",
      "\"endNs\":\"2000\"", "\"durationNs\":\"1000\"", "\"spanCount\":3", "\"truncated\":false",
      "\"unreadableSpans\":0", "\"incomplete\":false", "\"summaryRow\":true",
      "\"syntheticRoot\":false", "\"roots\":1", "\"orphans\":0",
      "{\"service\":\"db\",\"criticalNs\":\"600\",\"selfNs\":\"600\",\"spans\":2,\"errors\":1}",
      "\"parentId\":null", "\"depth\":2", "\"offsetNs\":\"300\"", "\"left\":0.3", "\"width\":0.1",
      "\"clockSkew\":false", "\"critical\":true", "\"criticalEndNs\":\"400\"",
      "\"attributes\":{\"table\":\"T\\u003c1\\u003e\"}", "\"corrupt\":false",
      "\"statusMessage\":\"failed\"", "\"events\":null");
    assertEquals(1, store.closed);

    // The own scope permits the owner and hides the trace from others.
    assertEquals(200, get(ALICE, "/traces/" + hex).status);
    assertError(get(new ApiCaller("bob", false, ViewerScope.OWN, false), "/traces/" + hex), 404);
    verify(auditLogger).warn(anyString(), any(), any(), any(), any());
    assertEquals(200, get(VIEWER, "/traces/" + hex).status);
  }

  @Test
  public void testGetTraceCriticalEnd() throws Exception {
    // The child "open" ends after its parent "rpc", so only its first 100 ns are critical. The
    // child "side" overlaps "rpc" and is not critical.
    addTrace(3, 1000, "alice", null);
    store.addSpans(span(3, 1, 0, "svc", "root", 1000, 2000, false),
      span(3, 2, 1, "rs", "rpc", 1100, 1300, false), span(3, 3, 2, "rs", "open", 1200, 1900, false),
      span(3, 4, 1, "svc", "side", 1150, 1250, false));
    Result r = get(ADMIN, "/traces/" + TraceIds.toHex(traceId(3)));
    assertEquals(r.text(), 200, r.status);
    assertContains(r, "\"critical\":true,\"criticalEndNs\":\"1000\",\"selfNs\":\"800\"",
      "\"critical\":true,\"criticalEndNs\":\"300\",\"selfNs\":\"100\"",
      "\"critical\":true,\"criticalEndNs\":\"300\",\"selfNs\":\"100\"",
      "\"critical\":false,\"criticalEndNs\":null",
      "{\"service\":\"svc\",\"criticalNs\":\"800\",\"selfNs\":\"900\",\"spans\":2,"
        + "\"errors\":0}",
      "{\"service\":\"rs\",\"criticalNs\":\"200\",\"selfNs\":\"200\",\"spans\":2,"
        + "\"errors\":0}");
    // The service with more critical path time comes first.
    assertTrue(r.text().indexOf("\"service\":\"svc\",\"criticalNs\"")
        < r.text().indexOf("\"service\":\"rs\",\"criticalNs\""));
  }

  @Test
  public void testGetTraceWithoutSummaryRow() throws Exception {
    store.addSpans(span(2, 1, 9, "svc", "late", 10, 20, false));
    store.unreadable = 2;
    String hex = TraceIds.toHex(traceId(2));
    Result r = get(ADMIN, "/traces/" + hex);
    assertEquals(200, r.status);
    assertContains(r, "\"user\":null", "\"incomplete\":true", "\"summaryRow\":false",
      "\"syntheticRoot\":true", "\"orphans\":1", "\"orphan\":true", "\"unreadableSpans\":2");
    // A viewer with the own scope needs the summary row of the owner.
    assertError(get(ALICE, "/traces/" + hex), 404);
    verify(auditLogger, never()).warn(anyString(), any(), any(), any(), any());
    assertError(get(ADMIN, "/traces/" + TraceIds.toHex(traceId(3))), 404);
    assertError(get(ADMIN, "/traces/xyz"), 400);
    assertError(get(ADMIN, "/traces/" + TraceIds.toHex(new byte[16])), 400);
    assertError(get(ADMIN, "/traces/" + hex, "q=1"), 400);
  }

  @Test
  public void testSession() throws Exception {
    addTrace(1, 1000, "alice", 42L);
    addTrace(2, 2000, "bob", 42L);
    Result all = get(ADMIN, "/sessions/42");
    assertEquals(200, all.status);
    assertContains(all, "\"sessionId\":\"42\"", "\"truncated\":false", TraceIds.toHex(traceId(1)),
      TraceIds.toHex(traceId(2)));
    Result own = get(ALICE, "/sessions/42");
    assertContains(own, TraceIds.toHex(traceId(1)));
    assertFalse(own.text().contains(TraceIds.toHex(traceId(2))));
    assertError(get(ADMIN, "/sessions/43"), 404);
    assertError(get(new ApiCaller("carol", false, ViewerScope.OWN, false), "/sessions/42"), 404);
    assertError(get(ADMIN, "/sessions/-5"), 404);
    for (String bad : Arrays.asList("0", "+1", "abc", "123456789012345678901", "")) {
      assertError(get(ADMIN, "/sessions/" + bad), 400);
    }
  }

  @Test
  public void testSessionIsCapped() throws Exception {
    for (int i = 1; i <= ApiServlet.MAX_SESSION_TRACES + 1; i++) {
      addTrace(i, i, "alice", 5L);
    }
    Result r = get(ADMIN, "/sessions/5");
    assertContains(r, "\"truncated\":true");
    assertFalse(r.text().contains(TraceIds.toHex(traceId(1)) + "\""));
  }

  private static byte[] histogram(long nanos, long times) {
    LatencyHistogram h = new LatencyHistogram();
    h.record(nanos, times);
    return h.encode();
  }

  @Test
  public void testServicesAndOps() throws Exception {
    long minute = ApiServlet.opsMinute(NOW_MS - 60_000L);
    store.ops.add(new FakeTraceStore.OpsRow(minute, "b", "x", 10, 1, histogram(1_000_000L, 10)));
    store.ops.add(new FakeTraceStore.OpsRow(minute, "a", "y", 5, 0, histogram(2_000_000L, 5)));
    store.ops.add(
      new FakeTraceStore.OpsRow(minute - ApiServlet.DEFAULT_WINDOW_MS * 2, "old", "z", 1, 0, null));
    store.ops.add(new FakeTraceStore.OpsRow(minute, "b", "bad", 1, 0, new byte[] { 7 }));
    Result services = get(VIEWER, "/services");
    assertContains(services, "\"services\":[\"a\",\"b\"]", "\"truncated\":false");
    assertError(get(VIEWER, "/services", "service=a"), 400);

    Result ops = get(ALICE, "/ops");
    assertContains(ops, "\"badHistograms\":1",
      "{\"service\":\"b\",\"name\":\"x\",\"count\":\"10\"," + "\"errors\":\"1\",\"p50Ns\":\"");
    String text = ops.text();
    assertTrue(text.indexOf("\"x\"") < text.indexOf("\"y\""));
    Result byService = get(ALICE, "/ops", "service=a&sort=p99&limit=1");
    assertContains(byService, "\"name\":\"y\"");
    assertFalse(byService.text().contains("\"name\":\"x\""));
    Result limited = get(ALICE, "/ops", "limit=1");
    assertContains(limited, "\"truncated\":true");
    assertError(get(ALICE, "/ops", "sort=fast"), 400);
    assertError(get(ALICE, "/ops", "limit=0"), 400);
    assertEquals(200, get(ALICE, "/ops", "sort=name").status);
    assertEquals(200, get(ALICE, "/ops", "sort=errors").status);
  }

  @Test
  public void testOpsWithoutSamplesHaveNullPercentiles() throws Exception {
    long minute = ApiServlet.opsMinute(NOW_MS - 60_000L);
    store.ops.add(new FakeTraceStore.OpsRow(minute, "a", "none", 3, 0, null));
    store.ops.add(new FakeTraceStore.OpsRow(minute, "a", "bad", 2, 0, new byte[] { 7 }));
    store.ops.add(new FakeTraceStore.OpsRow(minute, "a", "zero", 1, 0, histogram(0L, 1)));
    String zero = String.valueOf(LatencyHistogram.decode(histogram(0L, 1)).percentile(0.5));
    Result ops = get(ALICE, "/ops", "sort=p99");
    assertContains(ops, "\"badHistograms\":1",
      "{\"service\":\"a\",\"name\":\"none\",\"count\":\"3\",\"errors\":\"0\","
        + "\"p50Ns\":null,\"p95Ns\":null,\"p99Ns\":null}",
      "{\"service\":\"a\",\"name\":\"bad\",\"count\":\"2\",\"errors\":\"0\","
        + "\"p50Ns\":null,\"p95Ns\":null,\"p99Ns\":null}",
      "{\"service\":\"a\",\"name\":\"zero\",\"count\":\"1\",\"errors\":\"0\"," + "\"p50Ns\":\""
        + zero + "\",\"p95Ns\":\"" + zero + "\",\"p99Ns\":\"" + zero + "\"}");
    String text = ops.text();
    assertTrue(text.indexOf("\"zero\"") < text.indexOf("\"bad\""));
    assertTrue(text.indexOf("\"bad\"") < text.indexOf("\"none\""));
  }

  @Test
  public void testServicesAreCapped() throws Exception {
    for (int i = 0; i <= ApiServlet.MAX_SERVICES; i++) {
      store.ops
        .add(new FakeTraceStore.OpsRow(ApiServlet.opsMinute(NOW_MS - 1), "s" + i, "x", 1, 0, null));
    }
    assertContains(get(ALICE, "/services"), "\"truncated\":true");
  }

  @Test
  public void testServiceMap() throws Exception {
    addTrace(1, NOW_NS - 5, "alice", null);
    store.addSpans(span(1, 1, 0, "client", "call", 0, 10, false),
      span(1, 2, 1, "server", "handle", 1, 9, true));
    Result r = get(ALICE, "/servicemap");
    assertContains(r, "\"approximate\":true", "\"sampleTraces\":1", "\"maxTraces\":500",
      "\"truncated\":false", "{\"service\":\"server\",\"spans\":\"1\",\"errors\":\"1\"}",
      "{\"from\":\"client\",\"to\":\"server\",\"calls\":\"1\",\"errors\":\"1\"}");
    Result empty = get(ALICE, "/servicemap", "from=0&to=1");
    assertContains(empty, "\"sampleTraces\":0", "\"edges\":[]");
  }

  @Test
  public void testStatus() throws Exception {
    stats.add("cn=a", ServerStats.Counter.SPANS_ACCEPTED, 100);
    stats.batchWritten(40, 5000);
    clock.advance(10, TimeUnit.SECONDS);
    Result first = get(ADMIN, "/status");
    assertEquals(first.text(), 200, first.status);
    assertContains(first, "\"timeMillis\":\"" + (NOW_MS + 10_000) + "\"",
      "\"rateWindowMs\":\"10000\"", "\"spansWritten\":\"40\"", "\"spansWrittenPerSecond\":4.0",
      "\"spans_accepted\":\"100\"", "\"spans_accepted\":10.0", "\"identity\":\"cn=a\"",
      "\"retentionSeconds\":" + TraceServerConfig.retentionSeconds(new Configuration(false)),
      "\"serverServiceNames\":[\"hbase-regionserver\",\"hbase-master\"]",
      "\"redeletesDropped\":\"0\"", "\"redeleteFailures\":\"0\"");
    clock.advance(RateWindow.WINDOW_MS, TimeUnit.MILLISECONDS);
    get(ADMIN, "/status");
    stats.add("cn=a", ServerStats.Counter.SPANS_ACCEPTED, 50);
    stats.add("cn=b", ServerStats.Counter.SPANS_ACCEPTED, 1);
    clock.advance(1, TimeUnit.SECONDS);
    Result third = get(ADMIN, "/status");
    assertContains(third, "\"rateWindowMs\":\"" + (RateWindow.WINDOW_MS + 1000) + "\"",
      "\"identity\":\"cn=b\"");
    assertError(get(VIEWER, "/status"), 403);
    assertError(get(ADMIN, "/status", "x=1"), 400);
  }

  @Test
  public void testStartResumesSecondDeletions() throws Exception {
    assertEquals(0, servlet.resumeSecondDeletions());
    assertTrue(scheduler.tasks.isEmpty());

    store.recentTombstones.add(traceId(2));
    store.recentTombstones.add(traceId(1));
    // Another trace server wrote a span before it knew of the deletion.
    store.addSpans(span(1, 3, 1, "svc", "late", 1300, 1400, false));
    store.calls.clear();
    assertEquals(2, servlet.resumeSecondDeletions());
    long windowNs = (Redeleter.DELAY_MS + ApiServlet.RESUME_MARGIN_MS) * 1_000_000L;
    assertEquals(NOW_NS - windowNs, store.lastTombstonesAfterNs);
    assertEquals(Redeleter.MAX_PENDING_TRACES, store.lastTombstonesLimit);
    assertEquals(Arrays.asList(Redeleter.DELAY_MS), scheduler.delays);
    // The resume writes no tombstone and does not wait for the second deletion.
    assertTrue(store.tombstones.isEmpty());
    assertTrue(store.spans.containsKey(TraceIds.toHex(traceId(1))));
    assertEquals(1, scheduler.runAll());
    assertTrue(store.spans.isEmpty());
    String one = TraceIds.toHex(traceId(1));
    String two = TraceIds.toHex(traceId(2));
    assertEquals(Arrays.asList("find:" + two, "spans:" + two, "find:" + one, "spans:" + one),
      store.calls);
  }

  @Test
  public void testResumeKeepsTheLimitOfTheRedeleter() {
    ApiServlet small = new ApiServlet(new Configuration(false), clock, stats, sink, store.factory(),
      new AuditLog(auditLogger), new Redeleter(store.factory(), stats, scheduler, 2));
    for (int i = 1; i <= 3; i++) {
      store.recentTombstones.add(traceId(i));
    }
    assertEquals(2, small.resumeSecondDeletions());
    assertEquals(1, stats.snapshot().getRedeletesDropped());
    assertEquals(1, scheduler.tasks.size());
    small.destroy();
    assertEquals(3, stats.snapshot().getRedeletesDropped());
  }

  @Test
  public void testResumeFailureOnlyLogs() {
    store.recentTombstones.add(traceId(1));
    store.failure = new SQLException("no cluster");
    assertEquals(0, servlet.resumeSecondDeletions());
    store.failure = null;
    store.runtimeFailure = new IllegalStateException("closed");
    assertEquals(0, servlet.resumeSecondDeletions());
    assertTrue(scheduler.tasks.isEmpty());
    assertEquals(0, stats.snapshot().getRedeletesDropped());
    assertEquals(2, store.closed);
  }

  @Test
  public void testDeleteTrace() throws Exception {
    addTrace(1, 1000, "alice", null);
    // A retry wrote a second summary row of the same trace.
    addTrace(1, 1001, "alice", null);
    store.addSpans(span(1, 1, 0, "svc", "root", 1000, 2000, false),
      span(1, 2, 1, "svc", "child", 1100, 1200, false));
    String hex = TraceIds.toHex(traceId(1));
    assertError(post(VIEWER, "/traces/" + hex + "/delete"), 403);
    assertTrue(store.calls.isEmpty());
    Result r = post(ADMIN, "/traces/" + hex + "/delete");
    assertEquals(r.text(), 200, r.status);
    assertContains(r, "\"deletedTraces\":\"2\"", "\"deletedSpans\":\"2\"");
    assertEquals(Arrays.asList("tombstone:" + hex, "sink:" + hex, "find:" + hex, "spans:" + hex,
      "trace:" + hex, "trace:" + hex), store.calls);
    assertEquals(Arrays.asList(hex + "/admin/" + NOW_NS), store.tombstones);
    verify(auditLogger).info(anyString(), any(), any(), any(), any(), any());
    // The second deletion waits for the other trace servers. The response does not wait for it.
    assertEquals(Arrays.asList(Redeleter.DELAY_MS), scheduler.delays);
    // A retry still writes the tombstone and finds nothing to delete.
    Result again = post(ADMIN, "/traces/" + hex + "/delete");
    assertContains(again, "\"deletedTraces\":\"0\"", "\"deletedSpans\":\"0\"");
    assertEquals(2, store.tombstones.size());
    assertError(post(ADMIN, "/traces/zz/delete"), 400);
    assertEquals(2, scheduler.tasks.size());

    // Another trace server wrote a span before it knew of the deletion.
    store.addSpans(span(1, 3, 1, "svc", "late", 1300, 1400, false));
    store.calls.clear();
    assertEquals(2, scheduler.runAll());
    assertTrue(store.spans.isEmpty());
    assertEquals(Arrays.asList("find:" + hex, "spans:" + hex, "find:" + hex, "spans:" + hex),
      store.calls);
    assertEquals(2, store.tombstones.size());
  }

  @Test
  public void testDestroyStopsTheSecondDeletions() throws Exception {
    String hex = TraceIds.toHex(traceId(1));
    assertEquals(200, post(ADMIN, "/traces/" + hex + "/delete").status);
    servlet.destroy();
    assertTrue(scheduler.stopped);
    assertEquals(1, stats.snapshot().getRedeletesDropped());
    store.calls.clear();
    scheduler.runAll();
    assertTrue(store.calls.isEmpty());
  }

  @Test
  public void testDeleteWithoutSink() throws Exception {
    ApiServlet noSink = new ApiServlet(new Configuration(false), clock, stats, null,
      store.factory(), new AuditLog(auditLogger));
    String hex = TraceIds.toHex(traceId(4));
    Result r = call(noSink, ADMIN, "POST", "/traces/" + hex + "/delete", null, new Result());
    assertEquals(200, r.status);
    assertEquals(Arrays.asList("tombstone:" + hex, "find:" + hex, "spans:" + hex), store.calls);
    noSink.destroy();
    // The stop drops the second deletion that waits on the thread of the servlet.
    assertEquals(1, stats.snapshot().getRedeletesDropped());
  }

  @Test
  public void testFailedDeleteIsAudited() throws Exception {
    addTrace(1, 1000, "alice", 9L);
    addTrace(2, 2000, "alice", 9L);
    store.addSpans(span(1, 1, 0, "svc", "root", 1000, 2000, false),
      span(2, 1, 0, "svc", "root", 2000, 3000, false));
    String hex = TraceIds.toHex(traceId(1));
    store.failDeleteSpansAt = 1;
    assertError(post(ADMIN, "/traces/" + hex + "/delete"), 503);
    assertEquals(Arrays.asList("tombstone:" + hex, "sink:" + hex, "find:" + hex), store.calls);
    verify(auditLogger).warn(eq("UI delete failed: user={} {}={} traces={} spans={}"), eq("admin"),
      eq("trace"), eq(hex), eq(0L), eq(0L));
    verify(auditLogger, never()).info(anyString(), any(), any(), any(), any(), any());

    // The session deletion removes the newest trace, then fails on the next one.
    store.calls.clear();
    store.failDeleteSpansAt = 3;
    assertError(post(ADMIN, "/sessions/9/delete"), 503);
    verify(auditLogger).warn(eq("UI delete failed: user={} {}={} traces={} spans={}"), eq("admin"),
      eq("session"), eq("9"), eq(1L), eq(1L));
    assertEquals(1, store.traces.size());
    // Each trace with a tombstone gets a second deletion, which also ends a failed deletion.
    assertEquals(2, scheduler.runAll());
    assertTrue(store.traces.isEmpty());
    assertTrue(store.spans.isEmpty());
    assertEquals(0, stats.snapshot().getRedeleteFailures());

    ApiServlet broken = new ApiServlet(new Configuration(false), clock, stats, sink, () -> {
      throw new SQLException("no cluster");
    }, new AuditLog(auditLogger));
    assertError(call(broken, ADMIN, "POST", "/traces/" + hex + "/delete", null, new Result()), 503);
    verify(auditLogger, times(2)).warn(eq("UI delete failed: user={} {}={} traces={} spans={}"),
      eq("admin"), eq("trace"), eq(hex), eq(0L), eq(0L));
  }

  @Test
  public void testProxyUserParameter() throws Exception {
    assertError(get(ADMIN, "/me", "doAs=alice"), 400);
    Configuration conf = new Configuration(false);
    conf.set(TraceServerConfig.HTTP_AUTHENTICATION_KEY, "kerberos");
    conf.setBoolean(TraceServerConfig.HTTP_SPNEGO_PROXYUSER_ENABLE_KEY, true);
    ApiServlet proxied =
      new ApiServlet(conf, clock, stats, sink, store.factory(), new AuditLog(auditLogger));
    assertEquals(200, call(proxied, ADMIN, "GET", "/me", "doAs=alice", new Result()).status);
    assertEquals(200,
      call(proxied, ADMIN, "GET", "/traces", "DOAS=alice&limit=5", new Result()).status);
    assertError(call(proxied, ADMIN, "GET", "/me", "x=1", new Result()), 400);
    // Without the proxy user filter, Kerberos alone keeps the parameter unknown.
    conf.setBoolean(TraceServerConfig.HTTP_SPNEGO_PROXYUSER_ENABLE_KEY, false);
    ApiServlet plain =
      new ApiServlet(conf, clock, stats, sink, store.factory(), new AuditLog(auditLogger));
    assertError(call(plain, ADMIN, "GET", "/me", "doAs=alice", new Result()), 400);
  }

  @Test
  public void testDeleteSession() throws Exception {
    addTrace(1, 1000, "alice", 9L);
    addTrace(1, 1001, "alice", 9L);
    addTrace(2, 2000, "bob", 9L);
    store.addSpans(span(1, 1, 0, "svc", "root", 1000, 2000, false));
    Result r = post(ADMIN, "/sessions/9/delete");
    assertEquals(r.text(), 200, r.status);
    assertContains(r, "\"sessionId\":\"9\"", "\"deletedTraces\":\"3\"", "\"deletedSpans\":\"1\"",
      "\"truncated\":false");
    assertEquals(2, store.tombstones.size());
    // All tombstones come before one writer mark, and the row deletions come after it.
    String hex1 = TraceIds.toHex(traceId(1));
    String hex2 = TraceIds.toHex(traceId(2));
    assertTrue(store.calls.toString(), store.calls.get(0).startsWith("tombstone:"));
    assertTrue(store.calls.get(1).startsWith("tombstone:"));
    String mark = store.calls.get(2);
    assertTrue(mark,
      mark.equals("sinks:" + hex1 + "," + hex2) || mark.equals("sinks:" + hex2 + "," + hex1));
    for (String c : store.calls.subList(3, store.calls.size())) {
      assertFalse(c, c.startsWith("sink") || c.startsWith("tombstone:"));
    }
    // One second deletion covers the traces of the session.
    assertEquals(1, scheduler.tasks.size());
    assertTrue(store.traces.isEmpty());
    assertError(post(ALICE, "/sessions/9/delete"), 403);
    assertError(post(ADMIN, "/sessions/0/delete"), 400);
    assertError(call(ADMIN, "POST", "/sessions/9/delete", "x=1"), 400);
  }

  @Test
  public void testStoreFailures() throws Exception {
    store.failure = new SQLException("secret detail");
    Result r = get(ADMIN, "/traces");
    assertError(r, 503);
    assertFalse(r.text().contains("secret"));
    store.failure = null;
    store.runtimeFailure = new IllegalStateException("bug");
    assertError(get(ADMIN, "/services"), 500);
    store.runtimeFailure = null;
    ApiServlet broken = new ApiServlet(new Configuration(false), clock, stats, sink, () -> {
      throw new SQLException("no cluster");
    }, new AuditLog(auditLogger));
    assertError(call(broken, ADMIN, "GET", "/ops", null, new Result()), 503);
  }

  @Test
  public void testErrorAfterCommitWritesNothing() throws Exception {
    Result committed = new Result();
    committed.committed = true;
    store.failure = new SQLException("late");
    call(servlet, ADMIN, "GET", "/traces", null, committed);
    assertEquals("", committed.text());
  }

  @Test
  public void testHelpers() throws ApiException {
    assertEquals(Arrays.asList("a", "", "b"), ApiServlet.segments("/a//b"));
    assertTrue(ApiServlet.segments("/").isEmpty());
    List<String> trailing = ApiServlet.segments("/a/");
    assertEquals(2, trailing.size());
    assertEquals(0, ApiServlet.opsMinute(59_999));
    assertEquals(-60_000, ApiServlet.opsMinute(-1));
    assertEquals("spans_accepted", ApiServlet.counterName(ServerStats.Counter.SPANS_ACCEPTED));
    assertEquals(-5, ApiServlet.parseSessionId("-5"));
    try {
      ApiServlet.parseTraceId("0123");
      fail("expected a bad request");
    } catch (ApiException e) {
      assertEquals(400, e.getStatus());
    }
  }

  @Test
  public void testPublicConstructor() throws Exception {
    Configuration conf = new Configuration(false);
    conf.set(TraceServerConfig.HTTP_CSRF_HEADER_KEY, "X-Test");
    ApiServlet api = new ApiServlet(conf, clock, stats, null);
    Result r = call(api, ADMIN, "GET", "/me", null, new Result());
    assertContains(r, "\"csrfHeader\":\"X-Test\"");
  }
}
