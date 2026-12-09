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
package org.apache.phoenix.traceserver;

import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.keyValue;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.request;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.resource;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.resourceSpans;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.scopeSpans;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.span;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.spanId;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.stringValue;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.traceId;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.HttpsURLConnection;
import javax.servlet.http.HttpServlet;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.TableName;
import org.apache.hadoop.hbase.client.Admin;
import org.apache.phoenix.end2end.NeedsOwnMiniClusterTest;
import org.apache.phoenix.end2end.ParallelStatsDisabledIT;
import org.apache.phoenix.traceserver.api.ApiFixtures;
import org.apache.phoenix.traceserver.http.UiFixtures;
import org.apache.phoenix.traceserver.ingest.OtlpEncoder;
import org.apache.phoenix.traceserver.model.Clock;
import org.apache.phoenix.traceserver.model.LatencyHistogram;
import org.apache.phoenix.traceserver.model.ServerStats;
import org.apache.phoenix.traceserver.model.SpanSink;
import org.apache.phoenix.traceserver.model.TraceIds;
import org.bson.BsonArray;
import org.bson.BsonDocument;
import org.bson.BsonValue;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import org.junit.rules.TemporaryFolder;

/**
 * Runs the trace server daemon on a mini cluster. The test sends OTLP spans over TLS with a client
 * certificate, reads them back through the UI listener, deletes a trace and stops the daemon.
 */
@Category(NeedsOwnMiniClusterTest.class)
public class TraceServerE2EIT extends ParallelStatsDisabledIT {

  private static final int WEEK = 7 * 86400;
  private static final long MS = 1_000_000L;
  private static final long MINUTE_MS = 60_000L;
  private static final long WAIT_MS = 120_000L;
  /** The delay of the second deletion. It is long enough for the test to write a span first. */
  private static final long REDELETE_DELAY_MS = 20_000L;
  private static final String SERVER_ID = "e2e-server";
  private static final String OTHER_SERVER_ID = "other-server";
  private static final String CLIENT = "phoenix-client";
  private static final String REGIONSERVER = "hbase-regionserver";
  private static final String CSRF = TraceServerConfig.DEFAULT_HTTP_CSRF_HEADER;
  private static final int KIND_SERVER = 2;
  private static final int KIND_CLIENT = 3;
  private static final int STATUS_ERROR = 2;

  private static final byte[] TRACE_A = traceId(0xA1);
  private static final byte[] TRACE_B = traceId(0xB2);
  private static final byte[] TRACE_C = traceId(0xC3);
  private static final byte[] TRACE_D = traceId(0xD4);

  @Rule
  public TemporaryFolder folder = new TemporaryFolder();

  private Connection conn;
  private TlsTestCerts certs;
  private TraceServer server;

  @Before
  public void setUp() throws Exception {
    conn = DriverManager.getConnection(getUrl(), TraceServerConfig.connectionProperties());
    conn.setAutoCommit(true);
    dropTraceTables();
    new SchemaInitializer(conn).initialize(WEEK);
    certs = TlsTestCerts.create(folder.newFolder("tls"), "CN=localhost", "CN=e2e-client");
  }

  @After
  public void tearDown() throws Exception {
    if (server != null) {
      server.stop();
    }
    if (conn != null) {
      dropTraceTables();
      conn.close();
    }
  }

  /** Drops the trace tables and their HBase tables, so the test starts with no rows. */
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

  private Configuration serverConf() {
    Configuration conf = new Configuration(false);
    conf.set(TraceServerConfig.JDBC_URL_KEY, getUrl());
    conf.set(TraceServerConfig.SERVER_ID_KEY, SERVER_ID);
    conf.setInt(TraceServerConfig.HTTP_PORT_KEY, 0);
    conf.setInt(TraceServerConfig.INGEST_PORT_KEY, 0);
    conf.setLong(TraceServerConfig.WRITER_FLUSH_INTERVAL_MS_KEY, 200);
    conf.set(TraceServerConfig.INGEST_AUTHENTICATION_KEY, "mtls");
    certs.configureServer(conf, TraceServerConfig.INGEST_SSL_PREFIX);
    return conf;
  }

  /** The production parts, with a short delay of the second deletion. */
  private static final class E2EComponents extends TraceServer.DefaultComponents {
    @Override
    public TraceServer.Part ui(Configuration conf, Clock clock, ServerStats stats, SpanSink sink)
      throws IOException {
      HttpServlet api = ApiFixtures.servlet(conf, clock, stats, sink, REDELETE_DELAY_MS);
      return uiPart(UiFixtures.server(conf, api));
    }
  }

  /** One HTTP response. */
  private static final class Response {
    final int status;
    final String body;

    Response(int status, String body) {
      this.status = status;
      this.body = body;
    }

    BsonDocument json() {
      return BsonDocument.parse(body);
    }
  }

  private static Response read(HttpURLConnection c) throws IOException {
    int status = c.getResponseCode();
    InputStream in = status < 400 ? c.getInputStream() : c.getErrorStream();
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    if (in != null) {
      try (InputStream body = in) {
        byte[] buf = new byte[8192];
        int n;
        while ((n = body.read(buf)) >= 0) {
          out.write(buf, 0, n);
        }
      }
    }
    c.disconnect();
    return new Response(status, new String(out.toByteArray(), StandardCharsets.UTF_8));
  }

  /** Posts an OTLP request to the ingest listener with the client certificate. */
  private Response ingest(OtlpEncoder request) throws Exception {
    URL url = new URL("https://127.0.0.1:" + server.ingestPort() + "/v1/traces");
    HttpsURLConnection c = (HttpsURLConnection) url.openConnection();
    c.setSSLSocketFactory(certs.clientContext().getSocketFactory());
    // The test certificate names localhost, and the test connects to the loopback address.
    c.setHostnameVerifier((host, session) -> "127.0.0.1".equals(host));
    c.setRequestMethod("POST");
    c.setDoOutput(true);
    c.setRequestProperty("Content-Type", "application/x-protobuf");
    byte[] body = request.toByteArray();
    c.setFixedLengthStreamingMode(body.length);
    try (OutputStream out = c.getOutputStream()) {
      out.write(body);
    }
    return read(c);
  }

  private Response ui(String method, String path, boolean csrf) throws IOException {
    URL url = new URL("http://127.0.0.1:" + server.uiPort() + path);
    HttpURLConnection c = (HttpURLConnection) url.openConnection();
    c.setRequestMethod(method);
    if (csrf) {
      c.setRequestProperty(CSRF, "1");
    }
    if ("POST".equals(method)) {
      c.setDoOutput(true);
      c.setFixedLengthStreamingMode(0);
      c.getOutputStream().close();
    }
    return read(c);
  }

  private BsonDocument get(String path) throws IOException {
    Response r = ui("GET", path, false);
    assertEquals(path + ": " + r.body, 200, r.status);
    return r.json();
  }

  private static void waitFor(String what, Callable<Boolean> check) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS);
    while (!check.call()) {
      if (System.nanoTime() - deadline > 0) {
        fail("Timed out waiting for " + what);
      }
      Thread.sleep(100);
    }
  }

  private static OtlpEncoder service(String name) {
    return resource(keyValue("service.name", stringValue(name)));
  }

  /** Returns the operation row of the summed ops, or null. */
  private static BsonDocument op(BsonDocument ops, String service, String name) {
    for (BsonValue v : ops.getArray("ops")) {
      BsonDocument op = v.asDocument();
      if (
        service.equals(op.getString("service").getValue())
          && name.equals(op.getString("name").getValue())
      ) {
        return op;
      }
    }
    return null;
  }

  /**
   * Returns a number field. The API writes a 64 bit value as a string, so the UI keeps it exact.
   */
  private static long number(BsonDocument doc, String key) {
    BsonValue v = doc.get(key);
    assertNotNull(key, v);
    return v.isString() ? Long.parseLong(v.asString().getValue()) : v.asNumber().longValue();
  }

  private long count(String sql, byte[] id) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (id != null) {
        ps.setBytes(1, id);
      }
      try (ResultSet rs = ps.executeQuery()) {
        assertTrue(rs.next());
        return rs.getLong(1);
      }
    }
  }

  private long spanRows(byte[] trace) throws Exception {
    return count("SELECT COUNT(*) FROM " + TraceSchema.Spans.FULL_NAME + " WHERE "
      + TraceSchema.Spans.TRACE_ID + " = ?", trace);
  }

  private long opsRows(String name, String serverId) throws Exception {
    try (PreparedStatement ps =
      conn.prepareStatement("SELECT COUNT(*) FROM " + TraceSchema.Ops.FULL_NAME + " WHERE "
        + TraceSchema.Ops.NAME + " = ? AND " + TraceSchema.Ops.SERVER + " = ?")) {
      ps.setString(1, name);
      ps.setString(2, serverId);
      try (ResultSet rs = ps.executeQuery()) {
        assertTrue(rs.next());
        return rs.getLong(1);
      }
    }
  }

  /** Writes the rollup row of another trace server, so the API must add the rows of both. */
  private void upsertOtherServerOps(long minuteMs) throws Exception {
    LatencyHistogram hist = new LatencyHistogram();
    hist.record(70 * MS, 2);
    try (PreparedStatement ps = conn.prepareStatement("UPSERT INTO " + TraceSchema.Ops.FULL_NAME
      + " (" + TraceSchema.Ops.MINUTE + ", " + TraceSchema.Ops.SERVICE + ", " + TraceSchema.Ops.NAME
      + ", " + TraceSchema.Ops.SERVER + ", " + TraceSchema.Ops.COUNT + ", " + TraceSchema.Ops.ERRORS
      + ", " + TraceSchema.Ops.HIST + ") VALUES (?, ?, ?, ?, ?, ?, ?)")) {
      ps.setLong(1, minuteMs);
      ps.setString(2, CLIENT);
      ps.setString(3, "query");
      ps.setString(4, OTHER_SERVER_ID);
      ps.setLong(5, 2);
      ps.setLong(6, 1);
      ps.setBytes(7, hist.encode());
      ps.executeUpdate();
    }
  }

  /** Writes a span row as another trace server does before it sees the deletion. */
  private void upsertOtherServerSpan(byte[] trace, long startNs) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(
      "UPSERT INTO " + TraceSchema.Spans.FULL_NAME + " (" + TraceSchema.Spans.TRACE_ID + ", "
        + TraceSchema.Spans.SPAN_ID + ", " + TraceSchema.Spans.SERVICE + ", "
        + TraceSchema.Spans.NAME + ", " + TraceSchema.Spans.START_NS + ", "
        + TraceSchema.Spans.DURATION_NS + ") VALUES (?, ?, ?, ?, ?, ?)")) {
      ps.setBytes(1, trace);
      ps.setBytes(2, spanId(0x77));
      ps.setString(3, REGIONSERVER);
      ps.setString(4, "late-write");
      ps.setLong(5, startNs);
      ps.setLong(6, MS);
      ps.executeUpdate();
    }
  }

  private static Set<String> traceIds(BsonDocument list) {
    Set<String> ids = new HashSet<>();
    for (BsonValue v : list.getArray("traces")) {
      ids.add(v.asDocument().getString("traceId").getValue());
    }
    return ids;
  }

  private static BsonDocument identity(BsonDocument status) {
    BsonArray identities = status.getArray("identities");
    for (BsonValue v : identities) {
      BsonDocument d = v.asDocument();
      if (d.getString("identity").getValue().contains("e2e-client")) {
        return d;
      }
    }
    fail("No identity of the client certificate in " + status.toJson());
    return null;
  }

  @Test
  public void testServeEndToEnd() throws Exception {
    long nowMs = System.currentTimeMillis();
    // The spans start in one minute that is five minutes old, so its rollup is due at once.
    long minuteMs = Math.floorDiv(nowMs - 5 * MINUTE_MS, MINUTE_MS) * MINUTE_MS;
    long baseNs = (minuteMs + 10_000) * MS;
    upsertOtherServerOps(minuteMs);

    server =
      new TraceServer(serverConf(), new E2EComponents(), Clock.SYSTEM, TraceServer.AUDIT_PERIOD_MS);
    server.start();
    assertTrue(server.isRunning());
    assertTrue(server.ingestPort() > 0);
    assertTrue(server.uiPort() > 0);

    // Trace A crosses two services. Trace B has an error root. Trace C is deleted later.
    OtlpEncoder client = scopeSpans(
      span(TRACE_A, spanId(1), "query").kind(KIND_CLIENT).times(baseNs, baseNs + 50 * MS),
      span(TRACE_A, spanId(2), "rpc").parent(spanId(1)).kind(KIND_CLIENT).times(baseNs + 5 * MS,
        baseNs + 40 * MS),
      span(TRACE_B, spanId(4), "query").kind(KIND_CLIENT).status(STATUS_ERROR, "failed")
        .times(baseNs + 1000 * MS, baseNs + 1100 * MS),
      span(TRACE_C, spanId(6), "upsert").kind(KIND_CLIENT).times(baseNs + 2000 * MS,
        baseNs + 2020 * MS));
    OtlpEncoder regionServer = scopeSpans(
      span(TRACE_A, spanId(3), "scan").parent(spanId(2)).kind(KIND_SERVER).times(baseNs + 10 * MS,
        baseNs + 30 * MS),
      span(TRACE_B, spanId(5), "scan").parent(spanId(4)).kind(KIND_SERVER).times(baseNs + 1010 * MS,
        baseNs + 1090 * MS),
      span(TRACE_C, spanId(7), "scan").parent(spanId(6)).kind(KIND_SERVER).times(baseNs + 2005 * MS,
        baseNs + 2015 * MS));
    Response r = ingest(request(resourceSpans(service(CLIENT), client),
      resourceSpans(service(REGIONSERVER), regionServer)));
    assertEquals(r.body, 200, r.status);

    String hexA = TraceIds.toHex(TRACE_A);
    String hexB = TraceIds.toHex(TRACE_B);
    String hexC = TraceIds.toHex(TRACE_C);
    waitFor("the trace list", () -> traceIds(get("/api/traces")).size() == 3);
    Set<String> listed = traceIds(get("/api/traces"));
    assertTrue(listed.contains(hexA) && listed.contains(hexB) && listed.contains(hexC));
    waitFor("all spans",
      () -> spanRows(TRACE_A) == 3 && spanRows(TRACE_B) == 2 && spanRows(TRACE_C) == 2);

    BsonDocument traceA = get("/api/traces/" + hexA);
    assertEquals(3, number(traceA, "spanCount"));
    assertEquals(1, number(traceA, "roots"));
    assertEquals(0, number(traceA, "orphans"));
    assertEquals(2, traceA.getArray("services").size());
    BsonArray spans = traceA.getArray("spans");
    assertEquals(3, spans.size());
    for (BsonValue v : spans) {
      BsonDocument s = v.asDocument();
      String name = s.getString("name").getValue();
      long depth = number(s, "depth");
      assertEquals(name, "query".equals(name) ? 0 : "rpc".equals(name) ? 1 : 2, depth);
      assertFalse(s.getBoolean("orphan").getValue());
    }
    BsonDocument traceB = get("/api/traces/" + hexB);
    assertEquals(2, number(traceB, "spanCount"));

    // The rollup pass of this server runs after its interval. The API adds the other server.
    waitFor("the operation rollups", () -> {
      BsonDocument query = op(get("/api/ops"), CLIENT, "query");
      return query != null && number(query, "count") == 4;
    });
    BsonDocument ops = get("/api/ops");
    BsonDocument query = op(ops, CLIENT, "query");
    assertEquals(2, number(query, "errors"));
    assertTrue(number(query, "p50Ns") > 0);
    assertTrue(number(query, "p99Ns") >= number(query, "p50Ns"));
    assertEquals(3, number(op(ops, REGIONSERVER, "scan"), "count"));
    assertEquals(1, number(op(ops, CLIENT, "rpc"), "count"));
    assertEquals(1, opsRows("query", SERVER_ID));
    assertEquals(1, opsRows("query", OTHER_SERVER_ID));

    BsonDocument status = get("/api/status");
    BsonDocument counts = identity(status).getDocument("totals");
    assertEquals(7, number(counts, "spans_accepted"));
    assertEquals(0, number(counts, "spans_dropped"));
    assertEquals(0, number(counts, "spans_rejected"));
    assertEquals(0, number(counts, "root_server_kind"));
    assertEquals(0, number(status, "writerErrors"));

    // A deletion without the CSRF header is refused, and the trace stays.
    Response refused = ui("POST", "/api/traces/" + hexC + "/delete", false);
    assertEquals(refused.body, 400, refused.status);
    assertEquals(200, ui("GET", "/api/traces/" + hexC, false).status);

    Response deleted = ui("POST", "/api/traces/" + hexC + "/delete", true);
    assertEquals(deleted.body, 200, deleted.status);
    assertEquals(1, number(deleted.json(), "deletedTraces"));
    assertEquals(2, number(deleted.json(), "deletedSpans"));
    assertEquals(404, ui("GET", "/api/traces/" + hexC, false).status);
    assertFalse(traceIds(get("/api/traces")).contains(hexC));
    // Another server writes a span of the trace before it knows of the deletion. The span makes
    // the trace visible again, so the checks above come first. The long delay of the second
    // deletion leaves time for these steps.
    upsertOtherServerSpan(TRACE_C, baseNs + 2010 * MS);
    assertEquals(1, spanRows(TRACE_C));

    // A late span of the deleted trace and a span of the current minute.
    long nowNs = System.currentTimeMillis() * MS;
    r = ingest(request(resourceSpans(service(CLIENT),
      scopeSpans(
        span(TRACE_C, spanId(8), "late").parent(spanId(6)).kind(KIND_CLIENT)
          .times(baseNs + 2030 * MS, baseNs + 2040 * MS),
        span(TRACE_D, spanId(9), "flush").kind(KIND_CLIENT).times(nowNs - 5 * MS, nowNs)))));
    assertEquals(r.body, 200, r.status);
    waitFor("the late span drop",
      () -> number(get("/api/status"), "spansTombstoned") == 1 && spanRows(TRACE_D) == 1);
    // The second deletion removes the span of the other server.
    waitFor("the second deletion", () -> spanRows(TRACE_C) == 0);
    status = get("/api/status");
    assertEquals(0, number(status, "redeleteFailures"));
    assertEquals(0, number(status, "redeletesDropped"));
    assertEquals(9, number(identity(status).getDocument("totals"), "spans_accepted"));

    // The minute of the current span is still open. The stop drains it.
    assertEquals(0, opsRows("flush", SERVER_ID));
    int uiPort = server.uiPort();
    server.stop();
    assertTrue(server.isStopped());
    assertFalse(server.isRunning());
    server.stop();
    assertEquals(1, opsRows("flush", SERVER_ID));
    ServerStats.Snapshot end = server.stats().snapshot();
    assertEquals(0, end.getWriterErrors());
    assertEquals(0, end.getSpansLost());
    assertEquals(8, end.getSpansWritten());
    assertEquals(1, end.getSpansTombstoned());
    assertEquals(0, spanRows(TRACE_C));
    try {
      HttpURLConnection c =
        (HttpURLConnection) new URL("http://127.0.0.1:" + uiPort + "/api/me").openConnection();
      c.setConnectTimeout(5000);
      c.getResponseCode();
      fail("The UI listener must be closed after the stop");
    } catch (IOException e) {
      assertNotNull(e.getMessage());
    }
  }
}
