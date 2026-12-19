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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.hadoop.conf.Configuration;
import org.apache.phoenix.traceserver.ingest.OtlpEncoder;
import org.apache.phoenix.traceserver.model.Clock;
import org.apache.phoenix.traceserver.model.ServerStats;
import org.apache.phoenix.traceserver.model.SpanRecord;
import org.apache.phoenix.traceserver.model.SpanSink;
import org.apache.phoenix.traceserver.store.SpanWriter;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class TraceServerTest {

  private static final long HOUR_MS = 3_600_000L;

  @Rule
  public TemporaryFolder folder = new TemporaryFolder();

  /** A part that records its calls and can fail on request. */
  private static class FakePart implements TraceServer.WriterPart {
    private final String name;
    private final List<String> events;
    private final String failOn;
    private Runnable onStart;

    FakePart(String name, List<String> events, String failOn) {
      this.name = name;
      this.events = events;
      this.failOn = failOn;
    }

    @Override
    public void start() throws IOException {
      events.add(name + ".start");
      if ((name + ".start").equals(failOn)) {
        throw new IOException(name + " cannot start");
      }
      if (onStart != null) {
        onStart.run();
      }
    }

    @Override
    public void stop() throws IOException {
      events.add(name + ".stop");
      if ((name + ".stop").equals(failOn)) {
        throw new IOException(name + " cannot stop");
      }
    }

    @Override
    public int offer(String ingestPrincipal, List<SpanRecord> spans) {
      return 0;
    }

    @Override
    public void markDeleted(byte[] traceId) {
    }
  }

  /** Components that record the order of the calls. */
  private static final class FakeComponents implements TraceServer.Components {
    final List<String> events = Collections.synchronizedList(new ArrayList<>());
    final AtomicInteger audits = new AtomicInteger();
    String failOn;
    List<String> missing = Collections.emptyList();
    List<String> wrongColumns = Collections.emptyList();
    FakePart writer;
    FakePart ingest;
    FakePart ui;
    SpanSink ingestSink;
    SpanSink uiSink;
    Runnable ingestOnStart;

    private void check(String step) throws IOException {
      events.add(step);
      if (step.equals(failOn)) {
        throw new IOException(step + " failed");
      }
    }

    @Override
    public void login(Configuration conf) throws IOException {
      check("login");
    }

    @Override
    public SchemaInitializer.Check checkSchema(Configuration conf) throws SQLException {
      events.add("schema");
      if ("schema".equals(failOn)) {
        throw new SQLException("no cluster");
      }
      return new SchemaInitializer.Check(missing, wrongColumns);
    }

    @Override
    public TraceServer.WriterPart writer(Configuration conf, ServerStats stats, Clock clock) {
      events.add("writer.new");
      writer = new FakePart("writer", events, failOn);
      return writer;
    }

    @Override
    public TraceServer.Part ingest(Configuration conf, SpanSink sink, ServerStats stats,
      Clock clock) throws IOException {
      check("ingest.new");
      ingestSink = sink;
      ingest = new FakePart("ingest", events, failOn);
      ingest.onStart = ingestOnStart;
      return ingest;
    }

    @Override
    public TraceServer.Part ui(Configuration conf, Clock clock, ServerStats stats, SpanSink sink)
      throws IOException {
      check("ui.new");
      uiSink = sink;
      ui = new FakePart("ui", events, failOn);
      return ui;
    }

    @Override
    public Runnable audit(ServerStats stats) {
      return () -> {
        audits.incrementAndGet();
        events.add("audit");
      };
    }
  }

  private static Configuration insecure() {
    return new Configuration(false);
  }

  private static Configuration secure(String principal, String keytab) {
    Configuration conf = new Configuration(false);
    conf.set("hbase.security.authentication", "kerberos");
    if (principal != null) {
      conf.set(TraceServerConfig.KERBEROS_PRINCIPAL_KEY, principal);
    }
    if (keytab != null) {
      conf.set(TraceServerConfig.KERBEROS_KEYTAB_KEY, keytab);
    }
    return conf;
  }

  private static TraceServer server(Configuration conf, TraceServer.Components components) {
    return new TraceServer(conf, components, Clock.SYSTEM, HOUR_MS);
  }

  private static List<String> list(String... events) {
    return Arrays.asList(events);
  }

  /** Starts a server that must fail, and returns the failure. */
  private static Exception startFails(TraceServer server) {
    try {
      server.start();
    } catch (Exception e) {
      assertTrue(server.isStopped());
      return e;
    }
    fail("The start must fail");
    return null;
  }

  @Test
  public void testStartAndStopOrder() throws Exception {
    FakeComponents c = new FakeComponents();
    TraceServer server = server(insecure(), c);
    server.start();
    assertEquals(list("writer.new", "ingest.new", "ui.new", "schema", "writer.start",
      "ingest.start", "ui.start"), c.events);
    assertTrue(c.ingestSink == c.writer);
    assertTrue(c.uiSink == c.writer);
    assertFalse(server.isStopped());
    c.events.clear();
    assertTrue(server.stop());
    assertEquals(list("ui.stop", "ingest.stop", "writer.stop", "audit"), c.events);
    assertTrue(server.isStopped());
    assertFalse(server.isStopInProgress());
    server.awaitStop();
  }

  @Test
  public void testStopIsIdempotent() throws Exception {
    FakeComponents c = new FakeComponents();
    TraceServer server = server(insecure(), c);
    server.start();
    assertTrue(server.stop());
    int size = c.events.size();
    assertTrue(server.stop());
    server.stop();
    assertEquals(size, c.events.size());
    assertEquals(1, c.audits.get());
    try {
      server.start();
      fail("A second start must fail");
    } catch (IllegalStateException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("already"));
    }
  }

  @Test
  public void testStopBeforeStartPreventsStart() throws Exception {
    FakeComponents c = new FakeComponents();
    TraceServer server = server(insecure(), c);
    assertEquals(-1, server.ingestPort());
    assertEquals(-1, server.uiPort());
    server.stop();
    assertTrue(server.isStopped());
    assertFalse(server.isStartEnded());
    try {
      server.start();
      fail("A start after a stop must fail");
    } catch (TraceServer.StopDuringStartException e) {
      assertTrue(c.events.isEmpty());
    }
    assertTrue(server.isStartEnded());
  }

  @Test
  public void testSecureClusterLogsInBeforeSchemaCheck() throws Exception {
    FakeComponents c = new FakeComponents();
    TraceServer server = server(secure("ts/_HOST@EXAMPLE.COM", "/etc/ts.keytab"), c);
    server.start();
    assertEquals(list("writer.new", "ingest.new", "ui.new", "login", "schema", "writer.start",
      "ingest.start", "ui.start"), c.events);
    server.stop();
  }

  @Test
  public void testSecureClusterNeedsPrincipalAndKeytab() {
    String[][] cases = { { null, "/etc/ts.keytab", TraceServerConfig.KERBEROS_PRINCIPAL_KEY },
      { " ", "/etc/ts.keytab", TraceServerConfig.KERBEROS_PRINCIPAL_KEY },
      { "ts/_HOST@EXAMPLE.COM", null, TraceServerConfig.KERBEROS_KEYTAB_KEY },
      { "ts/_HOST@EXAMPLE.COM", "", TraceServerConfig.KERBEROS_KEYTAB_KEY },
      { null, null, TraceServerConfig.KERBEROS_PRINCIPAL_KEY } };
    for (String[] row : cases) {
      FakeComponents c = new FakeComponents();
      Exception e = startFails(server(secure(row[0], row[1]), c));
      assertTrue(e instanceof IllegalArgumentException);
      assertTrue(e.getMessage(), e.getMessage().contains(row[2]));
      // No login, no connection and no start. The parts that exist stop in reverse order.
      assertEquals(
        list("writer.new", "ingest.new", "ui.new", "ui.stop", "ingest.stop", "writer.stop"),
        c.events);
    }
  }

  @Test
  public void testInsecureClusterIgnoresKerberosSettings() throws Exception {
    FakeComponents c = new FakeComponents();
    Configuration conf = insecure();
    conf.set(TraceServerConfig.KERBEROS_PRINCIPAL_KEY, "ts/_HOST@EXAMPLE.COM");
    conf.set(TraceServerConfig.KERBEROS_KEYTAB_KEY, "/etc/ts.keytab");
    TraceServer server = server(conf, c);
    server.start();
    assertFalse(c.events.contains("login"));
    server.stop();
  }

  @Test
  public void testLoginFailureStopsStart() {
    FakeComponents c = new FakeComponents();
    c.failOn = "login";
    Exception e = startFails(server(secure("ts@EXAMPLE.COM", "/etc/ts.keytab"), c));
    assertEquals("login failed", e.getMessage());
    assertFalse(c.events.contains("schema"));
    assertFalse(c.events.contains("writer.start"));
  }

  @Test
  public void testMissingSchemaNamesObjectsAndInit() {
    FakeComponents c = new FakeComponents();
    c.missing = list("PHOENIX_TRACE.SPANS", "PHOENIX_TRACE.TRACES_BY_ID");
    Exception e = startFails(server(insecure(), c));
    assertTrue(e instanceof IllegalStateException);
    assertTrue(e.getMessage(),
      e.getMessage().contains("PHOENIX_TRACE.SPANS, " + "PHOENIX_TRACE.TRACES_BY_ID"));
    assertTrue(e.getMessage(), e.getMessage().contains("traceserver.py init"));
    assertEquals(
      list("writer.new", "ingest.new", "ui.new", "schema", "ui.stop", "ingest.stop", "writer.stop"),
      c.events);
  }

  @Test
  public void testWrongColumnsStopStartAndAskForANewInit() {
    FakeComponents c = new FakeComponents();
    c.wrongColumns = list("PHOENIX_TRACE.SPANS.ATTRS does not exist");
    Exception e = startFails(server(insecure(), c));
    assertTrue(e instanceof IllegalStateException);
    assertTrue(e.getMessage(), e.getMessage().contains("PHOENIX_TRACE.SPANS.ATTRS does not exist"));
    assertTrue(e.getMessage(), e.getMessage().contains("Drop the trace tables"));
    assertTrue(e.getMessage(), e.getMessage().contains("traceserver.py init' again"));
    assertFalse(e.getMessage(), e.getMessage().contains("not complete"));
    assertFalse(c.events.contains("writer.start"));
  }

  @Test
  public void testSchemaCheckFailureStopsStart() {
    FakeComponents c = new FakeComponents();
    c.failOn = "schema";
    Exception e = startFails(server(insecure(), c));
    assertTrue(e instanceof SQLException);
    assertFalse(c.events.contains("writer.start"));
  }

  @Test
  public void testPartialStartStopsInReverseOrder() {
    String[][] cases = {
      { "writer.start",
        "writer.new,ingest.new,ui.new,schema,writer.start," + "ui.stop,ingest.stop,writer.stop" },
      { "ingest.start",
        "writer.new,ingest.new,ui.new,schema,writer.start,ingest.start,"
          + "ui.stop,ingest.stop,writer.stop" },
      { "ui.start",
        "writer.new,ingest.new,ui.new,schema,writer.start,ingest.start,ui.start,"
          + "ui.stop,ingest.stop,writer.stop" },
      { "ingest.new", "writer.new,ingest.new,writer.stop" },
      { "ui.new", "writer.new,ingest.new,ui.new,ingest.stop,writer.stop" } };
    for (String[] row : cases) {
      FakeComponents c = new FakeComponents();
      c.failOn = row[0];
      Exception e = startFails(server(insecure(), c));
      assertTrue(e instanceof IOException);
      assertEquals(row[0], list(row[1].split(",")), c.events);
      assertEquals(0, c.audits.get());
    }
  }

  @Test
  public void testStopFailureDoesNotStopTheOtherParts() throws Exception {
    FakeComponents c = new FakeComponents();
    c.failOn = "ingest.stop";
    TraceServer server = server(insecure(), c);
    server.start();
    c.events.clear();
    assertFalse(server.stop());
    assertEquals(list("ui.stop", "ingest.stop", "writer.stop", "audit"), c.events);
    // A second call gives the result of the first stop.
    assertFalse(server.stop());
  }

  @Test
  public void testStopDuringStartEndsStart() {
    FakeComponents c = new FakeComponents();
    TraceServer[] holder = new TraceServer[1];
    // The ingest start stops the daemon, as a shutdown hook during the start does.
    c.ingestOnStart = () -> holder[0].stop();
    holder[0] = server(insecure(), c);
    Exception e = startFails(holder[0]);
    assertTrue(e instanceof TraceServer.StopDuringStartException);
    assertTrue(holder[0].isStartEnded());
    assertEquals(list("writer.new", "ingest.new", "ui.new", "schema", "writer.start",
      "ingest.start", "ui.stop", "ingest.stop", "writer.stop"), c.events);
    assertEquals(0, c.audits.get());
  }

  @Test
  public void testAuditRunsOnSchedule() throws Exception {
    FakeComponents c = new FakeComponents();
    TraceServer server = new TraceServer(insecure(), c, Clock.SYSTEM, 10);
    server.start();
    long deadline = System.nanoTime() + 30_000_000_000L;
    while (c.audits.get() < 2 && System.nanoTime() < deadline) {
      Thread.sleep(5);
    }
    assertTrue(c.audits.get() >= 2);
    server.stop();
    int after = c.audits.get();
    Thread.sleep(50);
    assertEquals(after, c.audits.get());
  }

  @Test
  public void testAuditPeriodMustBePositive() {
    try {
      new TraceServer(insecure(), new FakeComponents(), Clock.SYSTEM, 0);
      fail("A period of 0 must fail");
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("period"));
    }
  }

  @Test
  public void testDefaultLoginRefusesHadoopSecurityOff() throws IOException {
    Configuration conf = secure("ts@EXAMPLE.COM", "/etc/ts.keytab");
    conf.set("hadoop.security.authentication", "simple");
    try {
      new TraceServer.DefaultComponents().login(conf);
      fail("The login must refuse Hadoop security off");
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("hadoop.security.authentication"));
    }
  }

  @Test
  public void testDefaultSchemaCheckNeedsCluster() {
    Configuration conf = insecure();
    conf.set(TraceServerConfig.JDBC_URL_KEY, "jdbc:no-such-driver:x");
    try {
      new TraceServer.DefaultComponents().checkSchema(conf);
      fail("The check must fail without a driver");
    } catch (SQLException e) {
      // The JDBC driver manager refuses the URL.
    }
  }

  @Test
  public void testDefaultWriterFailsClosedWithoutCluster() throws Exception {
    Configuration conf = insecure();
    conf.set(TraceServerConfig.JDBC_URL_KEY, "jdbc:no-such-driver:x");
    conf.set(TraceServerConfig.SERVER_ID_KEY, "test-server");
    ServerStats stats = new ServerStats(Clock.SYSTEM);
    TraceServer.WriterPart writer =
      new TraceServer.DefaultComponents().writer(conf, stats, Clock.SYSTEM);
    try {
      writer.start();
      fail("The writer must not start without a cluster");
    } catch (SQLException e) {
      // The writer fails closed.
    }
    writer.stop();
    writer.stop();
    assertEquals(0, writer.offer("CN=client", Collections.singletonList(oneSpan())));
  }

  @Test
  public void testDefaultListenersStartAndStop() throws Exception {
    TlsTestCerts certs = TlsTestCerts.create(folder.newFolder("tls"), "CN=localhost", "CN=client");
    Configuration conf = insecure();
    conf.set(TraceServerConfig.SERVER_ID_KEY, "test-server");
    conf.setInt(TraceServerConfig.HTTP_PORT_KEY, 0);
    conf.setInt(TraceServerConfig.INGEST_PORT_KEY, 0);
    conf.set(TraceServerConfig.INGEST_AUTHENTICATION_KEY, "mtls");
    certs.configureServer(conf, TraceServerConfig.INGEST_SSL_PREFIX);
    List<String> events = Collections.synchronizedList(new ArrayList<>());
    FakePart writer = new FakePart("writer", events, null);
    TraceServer.DefaultComponents components = new TraceServer.DefaultComponents() {
      @Override
      public SchemaInitializer.Check checkSchema(Configuration c) {
        return new SchemaInitializer.Check(Collections.emptyList(), Collections.emptyList());
      }

      @Override
      public TraceServer.WriterPart writer(Configuration c, ServerStats stats, Clock clock) {
        return writer;
      }
    };
    TraceServer server = server(conf, components);
    server.start();
    try {
      assertTrue(server.ingestPort() > 0);
      assertTrue(server.uiPort() > 0);
      assertTrue(server.ingestPort() != server.uiPort());
    } finally {
      server.stop();
    }
    assertEquals(list("writer.start", "writer.stop"), events);
  }

  @Test
  public void testDefaultListenerRulesRunBeforeLogin() throws Exception {
    // A secure cluster needs an authenticated UI with TLS, so the UI refuses the start.
    Configuration conf = secure("ts@EXAMPLE.COM", "/etc/ts.keytab");
    conf.set(TraceServerConfig.SERVER_ID_KEY, "test-server");
    conf.set(TraceServerConfig.JDBC_URL_KEY, "jdbc:no-such-driver:x");
    TlsTestCerts certs = TlsTestCerts.create(folder.newFolder("tls"), "CN=localhost", "CN=client");
    conf.set(TraceServerConfig.INGEST_AUTHENTICATION_KEY, "mtls");
    certs.configureServer(conf, TraceServerConfig.INGEST_SSL_PREFIX);
    AtomicInteger logins = new AtomicInteger();
    TraceServer.DefaultComponents components = new TraceServer.DefaultComponents() {
      @Override
      public void login(Configuration c) {
        logins.incrementAndGet();
      }
    };
    Exception e = startFails(server(conf, components));
    assertTrue(e instanceof IllegalArgumentException);
    assertTrue(e.getMessage(), e.getMessage().contains("secure"));
    assertEquals(0, logins.get());
  }

  /** Returns a secure cluster configuration with both listeners insecure on loopback. */
  private static Configuration insecureListeners(String principal, String keytab) {
    Configuration conf = secure(principal, keytab);
    conf.set(TraceServerConfig.SECURITY_REQUIRE_SECURE_LISTENERS_KEY, "false");
    conf.set(TraceServerConfig.SERVER_ID_KEY, "test-server");
    conf.set(TraceServerConfig.JDBC_URL_KEY, "jdbc:no-such-driver:x");
    conf.set(TraceServerConfig.HTTP_AUTHENTICATION_KEY, "none");
    conf.set(TraceServerConfig.INGEST_AUTHENTICATION_KEY, "none");
    conf.setInt(TraceServerConfig.HTTP_PORT_KEY, 0);
    conf.setInt(TraceServerConfig.INGEST_PORT_KEY, 0);
    return conf;
  }

  /** Components with real listeners, a counted login, a valid schema and a fake writer. */
  private static TraceServer.DefaultComponents listenerComponents(AtomicInteger logins,
    TraceServer.WriterPart writer) {
    return new TraceServer.DefaultComponents() {
      @Override
      public void login(Configuration c) {
        logins.incrementAndGet();
      }

      @Override
      public SchemaInitializer.Check checkSchema(Configuration c) {
        return new SchemaInitializer.Check(Collections.emptyList(), Collections.emptyList());
      }

      @Override
      public TraceServer.WriterPart writer(Configuration c, ServerStats stats, Clock clock) {
        return writer;
      }
    };
  }

  @Test
  public void testInsecureListenersWithSecureStore() throws Exception {
    Configuration conf = insecureListeners("ts@EXAMPLE.COM", "/etc/ts.keytab");
    AtomicInteger logins = new AtomicInteger();
    List<String> events = Collections.synchronizedList(new ArrayList<>());
    List<String> principals = Collections.synchronizedList(new ArrayList<>());
    FakePart writer = new FakePart("writer", events, null) {
      @Override
      public int offer(String ingestPrincipal, List<SpanRecord> spans) {
        principals.add(ingestPrincipal);
        return spans.size();
      }
    };
    TraceServer server = server(conf, listenerComponents(logins, writer));
    server.start();
    try {
      // The store login follows the cluster, while both listeners run without security.
      assertEquals(1, logins.get());
      byte[] body = OtlpEncoder
        .request(OtlpEncoder.resourceSpans(null,
          OtlpEncoder
            .scopeSpans(OtlpEncoder.span(OtlpEncoder.traceId(1), OtlpEncoder.spanId(1), "op"))))
        .toByteArray();
      HttpURLConnection c =
        (HttpURLConnection) new URL("http://127.0.0.1:" + server.ingestPort() + "/v1/traces")
          .openConnection();
      c.setRequestMethod("POST");
      c.setDoOutput(true);
      c.setRequestProperty("Content-Type", "application/x-protobuf");
      try (OutputStream out = c.getOutputStream()) {
        out.write(body);
      }
      assertEquals(200, c.getResponseCode());
      c.disconnect();
      assertEquals(Collections.singletonList(ServerStats.ANONYMOUS_IDENTITY), principals);
    } finally {
      server.stop();
    }
  }

  @Test
  public void testInsecureListenersKeepStoreLoginRules() {
    AtomicInteger logins = new AtomicInteger();
    FakePart writer = new FakePart("writer", new ArrayList<>(), null);
    Exception e = startFails(
      server(insecureListeners("ts@EXAMPLE.COM", null), listenerComponents(logins, writer)));
    assertTrue(e instanceof IllegalArgumentException);
    assertTrue(e.getMessage(), e.getMessage().contains(TraceServerConfig.KERBEROS_KEYTAB_KEY));
    assertEquals(0, logins.get());
  }

  @Test
  public void testListenerKeyDoesNotLogInOnAnInsecureCluster() throws Exception {
    TlsTestCerts certs = TlsTestCerts.create(folder.newFolder("tls"), "CN=localhost", "CN=client");
    Configuration conf = insecure();
    conf.set(TraceServerConfig.SECURITY_REQUIRE_SECURE_LISTENERS_KEY, "true");
    conf.set(TraceServerConfig.SERVER_ID_KEY, "test-server");
    conf.set(TraceServerConfig.HTTP_BIND_ADDRESS_KEY, "127.0.0.1");
    conf.set(TraceServerConfig.INGEST_BIND_ADDRESS_KEY, "127.0.0.1");
    conf.setInt(TraceServerConfig.HTTP_PORT_KEY, 0);
    conf.setInt(TraceServerConfig.INGEST_PORT_KEY, 0);
    conf.set(TraceServerConfig.HTTP_AUTHENTICATION_KEY, "ldap");
    conf.setBoolean(TraceServerConfig.HTTP_SSL_ENABLED_KEY, true);
    conf.set(TraceServerConfig.HTTP_LDAP_PROVIDER_URL_KEY, "ldaps://ldap.example.com");
    conf.set(TraceServerConfig.HTTP_LDAP_BASE_DN_KEY, "dc=example,dc=com");
    certs.configureServer(conf, TraceServerConfig.HTTP_SSL_PREFIX);
    conf.set(TraceServerConfig.INGEST_AUTHENTICATION_KEY, "mtls");
    certs.configureServer(conf, TraceServerConfig.INGEST_SSL_PREFIX);
    AtomicInteger logins = new AtomicInteger();
    FakePart writer = new FakePart("writer", new ArrayList<>(), null);
    TraceServer server = server(conf, listenerComponents(logins, writer));
    server.start();
    try {
      assertTrue(server.ingestPort() > 0);
      assertTrue(server.uiPort() > 0);
      assertEquals(0, logins.get());
    } finally {
      server.stop();
    }
  }

  /** Returns a valid span, so a refusal comes from the closed writer and not from the input. */
  private static SpanRecord oneSpan() {
    byte[] traceId = new byte[16];
    traceId[15] = 1;
    byte[] spanId = new byte[8];
    spanId[7] = 1;
    return SpanRecord.newBuilder().setTraceId(traceId).setSpanId(spanId).setName("op").build();
  }

  @Test
  public void testWriterAdapterDelegates() {
    Configuration conf = insecure();
    conf.set(TraceServerConfig.SERVER_ID_KEY, "test-server");
    SpanWriter writer = new SpanWriter(conf, new ServerStats(Clock.SYSTEM), Clock.SYSTEM);
    TraceServer.WriterAdapter adapter = new TraceServer.WriterAdapter(writer);
    adapter.stop();
    // A closed writer accepts nothing and a deletion does not wait.
    assertEquals(0, adapter.offer("CN=client", Collections.singletonList(oneSpan())));
    byte[] traceId = new byte[16];
    traceId[15] = 1;
    adapter.markDeleted(traceId);
    adapter.markDeleted(Arrays.asList(traceId, traceId));
    assertEquals(-1, adapter.port());
  }
}
