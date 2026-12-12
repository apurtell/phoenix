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

import static org.apache.phoenix.util.TestUtil.TEST_PROPERTIES;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.TracerProvider;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.exporter.internal.otlp.traces.TraceRequestMarshaler;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.DelegatingSpanData;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import io.opentelemetry.sdk.trace.samplers.SamplingDecision;
import io.opentelemetry.sdk.trace.samplers.SamplingResult;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.ClusterMetrics;
import org.apache.hadoop.hbase.ServerName;
import org.apache.hadoop.hbase.TableName;
import org.apache.hadoop.hbase.client.Admin;
import org.apache.hadoop.hbase.client.RegionInfo;
import org.apache.phoenix.end2end.NeedsOwnMiniClusterTest;
import org.apache.phoenix.query.BaseTest;
import org.apache.phoenix.query.QueryServices;
import org.apache.phoenix.trace.ConnectionTraceState;
import org.apache.phoenix.trace.PhoenixTracing;
import org.apache.phoenix.trace.sampler.PhoenixSampler;
import org.apache.phoenix.util.EnvironmentEdgeManager;
import org.apache.phoenix.util.PropertiesUtil;
import org.apache.phoenix.util.ReadOnlyProps;
import org.bson.BsonDocument;
import org.bson.BsonValue;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import org.junit.rules.TemporaryFolder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Sends the real traces of a mini cluster with two region servers to the trace server, and reads
 * them back through the query API.
 * <p>
 * The client, the region servers and the trace server share one OpenTelemetry SDK in this JVM. The
 * SDK uses the {@code phoenix} sampler at a baseline ratio of 0.0 and the W3C propagator, as a
 * production deployment does. The test exporter splits the spans into two processes. A span that
 * descends from a remote parent belongs to a region server, and every other span belongs to the
 * client. The exporter then sends OTLP over HTTPS with a client certificate to the ingest listener.
 * <p>
 * The HBase 2.x blocking client sends data RPCs from pool threads without the trace context. Thus
 * only the metadata RPCs join the trace on the region server. Most checks hold with and without a
 * fix of the HBase client. The checks of the data path and of the index write between region
 * servers run only when the data RPCs join the trace.
 */
@Category(NeedsOwnMiniClusterTest.class)
public class TraceServerClusterTracingIT extends BaseTest {

  private static final Logger LOGGER = LoggerFactory.getLogger(TraceServerClusterTracingIT.class);

  private static final int WEEK = 7 * 86400;
  private static final long WAIT_MS = 120_000L;
  private static final long QUIET_MS = 2_000L;
  private static final String SERVER_ID = "it-server";
  private static final String CLIENT_DN = "CN=it-client";
  private static final String CLIENT = "phoenix-client";
  private static final String REGIONSERVER = "hbase-regionserver";
  private static final String SERVICE_NAME = "service.name";
  private static final String SERVICE_INSTANCE = "service.instance.id";
  /** The thread name of the span writer of the trace server. */
  private static final String WRITER_THREAD = "phoenix-trace-span-writer";
  /** The thread name prefixes of the trace server: the writer and the HTTP listeners. */
  private static final String[] TRACE_SERVER_THREADS =
    { WRITER_THREAD, "qtp", "traceserver-", "trace-server-" };
  /** Set this property to true to require that the data RPCs join the trace. */
  private static final String REQUIRE_DATA_PATH = "phoenix.it.tracing.requireDataPath";
  private static final int KIND_CLIENT = 3;

  private static final String TABLE = "S.T";
  private static final String INDEX = "S.I";
  private static final String RPC_PROCESS = "RpcServer.process";
  private static final String CLIENT_SERVICE_PREFIX = "hbase.pb.ClientService/";
  private static final String MULTI = CLIENT_SERVICE_PREFIX + "Multi";
  private static final String SCAN_RPC = CLIENT_SERVICE_PREFIX + "Scan";
  private static final String MUTATION_COMMIT = "phoenix.mutation.commit";
  private static final String INDEX_SPAN_PREFIX = "phoenix.index.";
  private static final String INDEX_BUILD = "phoenix.index.build.updates";
  private static final String INDEX_WRITE_PRE = "phoenix.index.write.pre";
  private static final String INDEX_WRITE_POST = "phoenix.index.write.post";
  /** HBase handler threads carry the RPC port of their server in the name. */
  private static final Pattern HANDLER_PORT = Pattern.compile("^RpcServer\\..*port=(\\d+)");

  @ClassRule
  public static final TemporaryFolder FOLDER = new TemporaryFolder();

  private static ClusterTracingSdk sdk;
  private static TlsTestCerts certs;
  private static TraceServer server;
  private static ServerName rs0;
  private static ServerName rs1;
  private static final Set<Integer> LIVE_PORTS = new HashSet<>();
  /** The exported spans when the setup ends. */
  private static int setupSpans = -1;
  /** The roots that reach the sampler when the setup ends. */
  private static int setupRoots = -1;

  @BeforeClass
  public static synchronized void doSetup() throws Exception {
    // HBase and Phoenix read the global SDK as the cluster starts, so the SDK goes in first.
    sdk = ClusterTracingSdk.install();
    Map<String, String> props = new HashMap<>();
    props.put(QueryServices.TESTS_MINI_CLUSTER_NUM_REGION_SERVERS, "2");
    setUpTestDriver(new ReadOnlyProps(props.entrySet().iterator()));
    certs = TlsTestCerts.create(FOLDER.newFolder("tls"), "CN=localhost", CLIENT_DN);
    try (Connection conn =
      DriverManager.getConnection(getUrl(), TraceServerConfig.connectionProperties())) {
      conn.setAutoCommit(true);
      new SchemaInitializer(conn).initialize(WEEK);
    }
    server = new TraceServer(serverConf());
    server.start();
    assertTrue(server.ingestPort() > 0);
    assertTrue(server.uiPort() > 0);
    sdk.exporter.setEndpoint(server.ingestPort(), certs.clientContext().getSocketFactory());

    try (Connection conn = connect(); Statement stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE " + TABLE + " (K VARCHAR PRIMARY KEY, V VARCHAR) SPLIT ON ('m')");
      stmt.execute("CREATE INDEX I ON " + TABLE + " (V)");
    }
    placeRegions();
    warmUp();
    sdk.flush();
    Thread.sleep(QUIET_MS);
    sdk.flush();
    setupSpans = sdk.exporter.sent().size();
    setupRoots = sdk.sampler.roots().size();
  }

  @AfterClass
  public static synchronized void doTeardown() throws Exception {
    try {
      try {
        if (sdk != null) {
          sdk.exporter.clearEndpoint();
        }
      } finally {
        // The span writer needs the cluster, so the trace server stops first.
        if (server != null) {
          server.stop();
        }
      }
    } finally {
      try {
        tearDownMiniCluster(0);
      } finally {
        if (sdk != null) {
          sdk.close();
        }
      }
    }
  }

  /** Each test starts when the trace server holds every exported span. */
  @After
  public void drain() throws Exception {
    awaitDrained();
  }

  private static Configuration serverConf() {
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

  /**
   * Puts the data regions on the first region server and the index region on the second. Each index
   * write then crosses the network between the region servers. The balancer stays off, so no region
   * moves during a traced statement.
   */
  private static void placeRegions() throws Exception {
    try (Admin admin = getUtility().getConnection().getAdmin()) {
      admin.balancerSwitch(false, true);
      List<ServerName> servers =
        new ArrayList<>(admin.getClusterMetrics(EnumSet.of(ClusterMetrics.Option.LIVE_SERVERS))
          .getLiveServerMetrics().keySet());
      assertEquals(servers.toString(), 2, servers.size());
      Collections.sort(servers);
      rs0 = servers.get(0);
      rs1 = servers.get(1);
      for (ServerName sn : servers) {
        LIVE_PORTS.add(sn.getPort());
      }
      for (RegionInfo region : admin.getRegions(TableName.valueOf(TABLE))) {
        admin.move(region.getEncodedNameAsBytes(), rs0);
      }
      for (RegionInfo region : admin.getRegions(TableName.valueOf(INDEX))) {
        admin.move(region.getEncodedNameAsBytes(), rs1);
      }
      getUtility().waitUntilNoRegionsInTransition(60000);
      assertEquals(2, regionsOn(admin, rs0, TABLE));
      assertEquals(0, regionsOn(admin, rs1, TABLE));
      assertEquals(1, regionsOn(admin, rs1, INDEX));
      assertEquals(0, regionsOn(admin, rs0, INDEX));
      LOGGER.info("The data regions are on {} and the index region is on {}", rs0, rs1);
    }
  }

  private static int regionsOn(Admin admin, ServerName sn, String table) throws IOException {
    int n = 0;
    for (RegionInfo region : admin.getRegions(sn)) {
      if (region.getTable().equals(TableName.valueOf(table))) {
        n++;
      }
    }
    return n;
  }

  /** Fills the metadata and the region location caches without a trace. */
  private static void warmUp() throws Exception {
    try (Connection conn = connect(); Statement stmt = conn.createStatement()) {
      conn.setAutoCommit(false);
      stmt.executeUpdate("UPSERT INTO " + TABLE + " VALUES ('c', 'w')");
      stmt.executeUpdate("UPSERT INTO " + TABLE + " VALUES ('p', 'w')");
      conn.commit();
      drainResultSet(stmt.executeQuery("SELECT K FROM " + TABLE + " WHERE V = 'w'"));
      drainResultSet(stmt.executeQuery("SELECT * FROM " + TABLE));
    }
  }

  private static Connection connect() throws SQLException {
    Connection conn =
      DriverManager.getConnection(getUrl(), PropertiesUtil.deepCopy(TEST_PROPERTIES));
    conn.setAutoCommit(false);
    return conn;
  }

  private static int drainResultSet(ResultSet rs) throws SQLException {
    int n = 0;
    try (ResultSet r = rs) {
      while (r.next()) {
        n++;
      }
    }
    return n;
  }

  private static long traceOn(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery("TRACE ON")) {
      assertTrue(rs.next());
      long id = rs.getLong(1);
      assertNotEquals(ConnectionTraceState.NO_SESSION, id);
      return id;
    }
  }

  private static void traceOff(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery("TRACE OFF")) {
      assertTrue(rs.next());
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The SDK of the test.
  // ---------------------------------------------------------------------------------------------

  /** A root span that reaches the sampler, with the thread that starts it and the decision. */
  private static final class Root {
    final String name;
    final SpanKind kind;
    final Attributes attributes;
    final String thread;
    final SamplingDecision decision;

    Root(String name, SpanKind kind, Attributes attributes, String thread,
      SamplingDecision decision) {
      this.name = name;
      this.kind = kind;
      this.attributes = attributes;
      this.thread = thread;
      this.decision = decision;
    }

    boolean isRequested() {
      return Boolean.TRUE.equals(attributes.get(PhoenixTracing.TRACE_REQUESTED));
    }

    @Override
    public String toString() {
      return name + " [" + kind + ", " + thread + ", " + decision + "] " + attributes;
    }
  }

  /**
   * The {@code phoenix} sampler at a baseline ratio of 0.0. The sampler keeps every root span that
   * it sees, so a test can show that the instrumentation ran and the sampler refused it.
   */
  private static final class ThreadRecordingSampler implements Sampler {
    private final Sampler delegate = PhoenixSampler.create(0.0);
    private final List<Root> roots = new ArrayList<>();

    @Override
    public SamplingResult shouldSample(Context parentContext, String traceId, String name,
      SpanKind spanKind, Attributes attributes, List<LinkData> parentLinks) {
      SamplingResult result =
        delegate.shouldSample(parentContext, traceId, name, spanKind, attributes, parentLinks);
      if (!Span.fromContext(parentContext).getSpanContext().isValid()) {
        Root root = new Root(name, spanKind, attributes, Thread.currentThread().getName(),
          result.getDecision());
        synchronized (roots) {
          roots.add(root);
        }
      }
      return result;
    }

    @Override
    public String getDescription() {
      return "ThreadRecordingSampler{" + delegate.getDescription() + "}";
    }

    List<Root> roots() {
      synchronized (roots) {
        return new ArrayList<>(roots);
      }
    }

    List<Root> rootsOnThread(String prefix) {
      List<Root> result = new ArrayList<>();
      for (Root root : roots()) {
        if (root.thread.startsWith(prefix)) {
          result.add(root);
        }
      }
      return result;
    }
  }

  /**
   * Marks the spans of the region servers. A span with a remote parent starts the work of a region
   * server for an RPC. Each descendant of such a span also runs on a region server. The marker also
   * keeps the thread that starts each span, so a test can find the region server of a span and the
   * spans that the trace server makes.
   */
  private static final class ServerSideMarker implements SpanProcessor {
    private final Set<String> serverSpans = ConcurrentHashMap.newKeySet();
    private final Set<String> rpcSpans = ConcurrentHashMap.newKeySet();
    private final Map<String, String> threads = new ConcurrentHashMap<>();
    private final Map<String, String> parents = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> children = new ConcurrentHashMap<>();

    @Override
    public void onStart(Context parentContext, ReadWriteSpan span) {
      String id = span.getSpanContext().getSpanId();
      threads.put(id, Thread.currentThread().getName());
      SpanContext parent = span.getParentSpanContext();
      if (parent.isValid()) {
        parents.put(id, parent.getSpanId());
        children.computeIfAbsent(parent.getSpanId(), k -> ConcurrentHashMap.newKeySet()).add(id);
        if (parent.isRemote()) {
          rpcSpans.add(id);
          serverSpans.add(id);
        } else if (serverSpans.contains(parent.getSpanId())) {
          serverSpans.add(id);
        }
      }
    }

    @Override
    public boolean isStartRequired() {
      return true;
    }

    @Override
    public void onEnd(ReadableSpan span) {
    }

    @Override
    public boolean isEndRequired() {
      return false;
    }

    boolean isServer(String spanId) {
      return serverSpans.contains(spanId);
    }

    String thread(String spanId) {
      return threads.get(spanId);
    }

    /**
     * Returns the RPC port of the region server of a span, or -1. A span on a pool thread takes the
     * port of its nearest ancestor on a handler thread of the same region server. The RPC span
     * starts on a network thread, so it takes the port of the handler that runs its children. The
     * search stops at the RPC span, because its parent can be on another region server.
     */
    int rsPort(String spanId) {
      for (String id = spanId; id != null && serverSpans.contains(id); id = parents.get(id)) {
        int port = handlerPort(id);
        if (port < 0 && rpcSpans.contains(id)) {
          for (String child : children.getOrDefault(id, Collections.emptySet())) {
            port = handlerPort(child);
            if (port >= 0) {
              break;
            }
          }
        }
        if (port >= 0 || rpcSpans.contains(id)) {
          return port;
        }
      }
      return -1;
    }

    private int handlerPort(String spanId) {
      String thread = threads.get(spanId);
      if (thread != null) {
        Matcher m = HANDLER_PORT.matcher(thread);
        if (m.find()) {
          return Integer.parseInt(m.group(1));
        }
      }
      return -1;
    }
  }

  /** The ingest endpoint and the TLS socket factory of the client certificate. */
  private static final class Endpoint {
    final URL url;
    final SSLSocketFactory socketFactory;

    Endpoint(URL url, SSLSocketFactory socketFactory) {
      this.url = url;
      this.socketFactory = socketFactory;
    }
  }

  /** A span with the resource of the process that made it. */
  private static final class ResourceSpanData extends DelegatingSpanData {
    private final Resource resource;

    ResourceSpanData(SpanData delegate, Resource resource) {
      super(delegate);
      this.resource = resource;
    }

    @Override
    public Resource getResource() {
      return resource;
    }
  }

  /**
   * Sends spans as OTLP/HTTP protobuf to the ingest listener, as two processes. Client spans get
   * the client service. Region server spans get the region server service and one instance per
   * region server. The exporter keeps each span that the listener accepts.
   */
  private static final class SplitOtlpExporter implements SpanExporter {
    private final ServerSideMarker marker;
    private final Resource clientResource =
      Resource.builder().put(SERVICE_NAME, CLIENT).put(SERVICE_INSTANCE, "client").build();
    private final Map<Integer, Resource> serverResources = new ConcurrentHashMap<>();
    private final AtomicReference<Endpoint> endpoint = new AtomicReference<>();
    private final List<SpanData> sent = new ArrayList<>();
    private final List<SpanData> early = new ArrayList<>();
    private final AtomicInteger failures = new AtomicInteger();

    SplitOtlpExporter(ServerSideMarker marker) {
      this.marker = marker;
    }

    void setEndpoint(int port, SSLSocketFactory socketFactory) throws IOException {
      endpoint
        .set(new Endpoint(new URL("https://127.0.0.1:" + port + "/v1/traces"), socketFactory));
    }

    void clearEndpoint() {
      endpoint.set(null);
    }

    List<SpanData> sent() {
      synchronized (sent) {
        return new ArrayList<>(sent);
      }
    }

    List<SpanData> early() {
      synchronized (early) {
        return new ArrayList<>(early);
      }
    }

    int failures() {
      return failures.get();
    }

    Resource resourceOf(SpanData span) {
      if (!marker.isServer(span.getSpanId())) {
        return clientResource;
      }
      int port = marker.rsPort(span.getSpanId());
      return serverResources.computeIfAbsent(port,
        p -> Resource.builder().put(SERVICE_NAME, REGIONSERVER)
          .put(SERVICE_INSTANCE, p < 0 ? "rs-unknown" : "rs-" + p).build());
    }

    @Override
    public CompletableResultCode export(Collection<SpanData> spans) {
      Endpoint ep = endpoint.get();
      if (ep == null) {
        synchronized (early) {
          early.addAll(spans);
        }
        return CompletableResultCode.ofSuccess();
      }
      List<SpanData> split = new ArrayList<>(spans.size());
      for (SpanData span : spans) {
        split.add(new ResourceSpanData(span, resourceOf(span)));
      }
      try {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        TraceRequestMarshaler.create(split).writeBinaryTo(out);
        Response r = post(ep, out.toByteArray());
        if (r.status / 100 == 2) {
          synchronized (sent) {
            sent.addAll(spans);
          }
          return CompletableResultCode.ofSuccess();
        }
        LOGGER.warn("The ingest listener refused {} spans: {} {}", spans.size(), r.status, r.body);
      } catch (IOException | RuntimeException e) {
        LOGGER.warn("Cannot send {} spans", spans.size(), e);
      }
      failures.incrementAndGet();
      return CompletableResultCode.ofFailure();
    }

    private static Response post(Endpoint ep, byte[] body) throws IOException {
      HttpsURLConnection c = (HttpsURLConnection) ep.url.openConnection();
      c.setSSLSocketFactory(ep.socketFactory);
      // The test certificate names localhost, and the test connects to the loopback address.
      c.setHostnameVerifier((host, session) -> "127.0.0.1".equals(host));
      c.setRequestMethod("POST");
      c.setDoOutput(true);
      c.setRequestProperty("Content-Type", "application/x-protobuf");
      c.setFixedLengthStreamingMode(body.length);
      try (OutputStream out = c.getOutputStream()) {
        out.write(body);
      }
      return read(c);
    }

    @Override
    public CompletableResultCode flush() {
      return CompletableResultCode.ofSuccess();
    }

    @Override
    public CompletableResultCode shutdown() {
      clearEndpoint();
      return CompletableResultCode.ofSuccess();
    }
  }

  /**
   * The global SDK of the test. A batch processor sends the spans from its own thread. A simple
   * processor would send them on the threads that end the spans, and those are often the handler
   * threads of the region servers.
   */
  private static final class ClusterTracingSdk implements AutoCloseable {
    final ThreadRecordingSampler sampler = new ThreadRecordingSampler();
    final ServerSideMarker marker = new ServerSideMarker();
    final SplitOtlpExporter exporter = new SplitOtlpExporter(marker);
    final SdkTracerProvider provider;

    private ClusterTracingSdk() {
      provider = SdkTracerProvider.builder().setSampler(sampler).addSpanProcessor(marker)
        .addSpanProcessor(
          BatchSpanProcessor.builder(exporter).setScheduleDelay(100, TimeUnit.MILLISECONDS).build())
        .build();
    }

    /** Makes the SDK and installs it as the global instance. */
    static ClusterTracingSdk install() {
      GlobalOpenTelemetry.resetForTest();
      ClusterTracingSdk sdk = new ClusterTracingSdk();
      ContextPropagators propagators =
        ContextPropagators.create(W3CTraceContextPropagator.getInstance());
      GlobalOpenTelemetry.set(new OpenTelemetry() {
        @Override
        public TracerProvider getTracerProvider() {
          return sdk.provider;
        }

        @Override
        public ContextPropagators getPropagators() {
          return propagators;
        }
      });
      return sdk;
    }

    /** Sends the spans that ended so far. */
    void flush() {
      provider.forceFlush().join(30, TimeUnit.SECONDS);
    }

    /** Shuts down the SDK and removes it as the global instance. */
    @Override
    public void close() {
      try {
        exporter.clearEndpoint();
        provider.close();
      } finally {
        GlobalOpenTelemetry.resetForTest();
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // HTTP and JSON helpers.
  // ---------------------------------------------------------------------------------------------

  /** One HTTP response. */
  private static final class Response {
    final int status;
    final String body;

    Response(int status, String body) {
      this.status = status;
      this.body = body;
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

  /** Reads a document from the query API. The loopback address is a valid Host header. */
  private static BsonDocument ui(String path) throws IOException {
    URL url = new URL("http://127.0.0.1:" + server.uiPort() + path);
    HttpURLConnection c = (HttpURLConnection) url.openConnection();
    c.setRequestMethod("GET");
    Response r = read(c);
    assertEquals(path + ": " + r.body, 200, r.status);
    return BsonDocument.parse(r.body);
  }

  /**
   * Returns a number field. The API writes a 64 bit value as a string, so the UI keeps it exact.
   */
  private static long number(BsonDocument doc, String key) {
    BsonValue v = doc.get(key);
    assertNotNull(key + " in " + doc.toJson(), v);
    return v.isString() ? Long.parseLong(v.asString().getValue()) : v.asNumber().longValue();
  }

  private static String text(BsonDocument doc, String key) {
    BsonValue v = doc.get(key);
    return v == null || v.isNull() ? null : v.asString().getValue();
  }

  private static void waitFor(String what, Callable<Boolean> check) throws Exception {
    long deadline = EnvironmentEdgeManager.currentTimeMillis() + WAIT_MS;
    while (!check.call()) {
      if (EnvironmentEdgeManager.currentTimeMillis() > deadline) {
        fail("Timed out waiting for " + what);
      }
      Thread.sleep(100);
    }
  }

  private static BsonDocument identity(BsonDocument status) {
    for (BsonValue v : status.getArray("identities")) {
      BsonDocument d = v.asDocument();
      if (d.getString("identity").getValue().contains("it-client")) {
        return d;
      }
    }
    fail("No identity of the client certificate in " + status.toJson());
    return null;
  }

  /**
   * Waits until the trace server holds every exported span, and no new span comes during a quiet
   * window. A feedback loop through the trace server never becomes quiet, so the wait then fails.
   */
  private static void awaitDrained() throws Exception {
    long deadline = EnvironmentEdgeManager.currentTimeMillis() + WAIT_MS;
    while (true) {
      sdk.flush();
      waitFor("the trace server to store the exported spans", () -> {
        int n = sdk.exporter.sent().size();
        BsonDocument status = ui("/api/status");
        return number(status.getDocument("totals"), "spans_accepted") == n
          && number(status, "spansWritten") == n;
      });
      int n = sdk.exporter.sent().size();
      long quietEnd = EnvironmentEdgeManager.currentTimeMillis() + QUIET_MS;
      while (EnvironmentEdgeManager.currentTimeMillis() < quietEnd) {
        Thread.sleep(200);
        sdk.flush();
      }
      if (sdk.exporter.sent().size() == n) {
        return;
      }
      if (EnvironmentEdgeManager.currentTimeMillis() > deadline) {
        fail("The exported spans do not stop: " + n + " then " + sdk.exporter.sent().size());
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Helpers on the exported spans.
  // ---------------------------------------------------------------------------------------------

  private static boolean isRoot(SpanData span) {
    return !span.getParentSpanContext().isValid();
  }

  /** Returns the root span of each trace, by trace id. */
  private static Map<String, SpanData> rootsByTrace(List<SpanData> spans) {
    Map<String, SpanData> roots = new HashMap<>();
    for (SpanData span : spans) {
      if (isRoot(span)) {
        roots.put(span.getTraceId(), span);
      }
    }
    return roots;
  }

  /** Returns the ids of the exported traces whose root carries the session id. */
  private static Set<String> sessionTraces(List<SpanData> spans, long sessionId) {
    Set<String> ids = new HashSet<>();
    for (SpanData root : rootsByTrace(spans).values()) {
      Long id = root.getAttributes().get(PhoenixTracing.TRACE_SESSION_ID);
      if (id != null && id.longValue() == sessionId) {
        ids.add(root.getTraceId());
      }
    }
    return ids;
  }

  private static List<SpanData> trace(List<SpanData> spans, String traceId) {
    List<SpanData> result = new ArrayList<>();
    for (SpanData span : spans) {
      if (span.getTraceId().equals(traceId)) {
        result.add(span);
      }
    }
    return result;
  }

  private static SpanData onlyRoot(List<SpanData> spans, long sessionId, String name) {
    List<SpanData> found = new ArrayList<>();
    for (SpanData root : rootsByTrace(spans).values()) {
      Long id = root.getAttributes().get(PhoenixTracing.TRACE_SESSION_ID);
      if (id != null && id.longValue() == sessionId && root.getName().equals(name)) {
        found.add(root);
      }
    }
    assertEquals("Roots named " + name + " in session " + sessionId, 1, found.size());
    return found.get(0);
  }

  private static Map<String, SpanData> byId(List<SpanData> spans) {
    Map<String, SpanData> map = new HashMap<>();
    for (SpanData span : spans) {
      map.put(span.getSpanId(), span);
    }
    return map;
  }

  /** Tells whether a span descends from the given span, or is that span. */
  private static boolean descendsFrom(SpanData span, String ancestorId,
    Map<String, SpanData> spans) {
    for (SpanData s = span; s != null; s = spans.get(s.getParentSpanId())) {
      if (s.getSpanId().equals(ancestorId)) {
        return true;
      }
    }
    return false;
  }

  private static List<SpanData> find(List<SpanData> spans, Predicate<SpanData> condition) {
    List<SpanData> result = new ArrayList<>();
    for (SpanData span : spans) {
      if (condition.test(span)) {
        result.add(span);
      }
    }
    return result;
  }

  /** Tells whether a span is an HBase client span on the given physical table. */
  private static boolean isHBaseSpanOn(String name, String table) {
    return !name.startsWith("phoenix.")
      && (name.endsWith(" " + table) || name.endsWith(":" + table));
  }

  private static boolean isServer(SpanData span) {
    return sdk.marker.isServer(span.getSpanId());
  }

  private static boolean startedOnTraceServer(SpanData span) {
    String thread = sdk.marker.thread(span.getSpanId());
    if (thread == null) {
      return false;
    }
    for (String prefix : TRACE_SERVER_THREADS) {
      if (thread.startsWith(prefix)) {
        return true;
      }
    }
    return false;
  }

  /** Describes a trace as an indented tree, for failure messages and the test log. */
  private static String describe(List<SpanData> spans) {
    Map<String, List<SpanData>> children = new HashMap<>();
    Set<String> ids = new HashSet<>();
    for (SpanData span : spans) {
      ids.add(span.getSpanId());
    }
    List<SpanData> tops = new ArrayList<>();
    for (SpanData span : spans) {
      if (ids.contains(span.getParentSpanId())) {
        children.computeIfAbsent(span.getParentSpanId(), k -> new ArrayList<>()).add(span);
      } else {
        tops.add(span);
      }
    }
    StringBuilder sb = new StringBuilder();
    for (SpanData top : tops) {
      describe(top, children, 0, sb);
    }
    return sb.toString();
  }

  private static void describe(SpanData span, Map<String, List<SpanData>> children, int depth,
    StringBuilder sb) {
    for (int i = 0; i < depth; i++) {
      sb.append("  ");
    }
    sb.append(span.getName()).append(" [").append(span.getKind())
      .append(span.getParentSpanContext().isRemote() ? ", remote parent" : "")
      .append(isServer(span) ? ", rs " + sdk.marker.rsPort(span.getSpanId()) : ", client")
      .append(", ").append(sdk.marker.thread(span.getSpanId())).append("]\n");
    List<SpanData> list = children.get(span.getSpanId());
    if (list != null) {
      for (SpanData child : list) {
        describe(child, children, depth + 1, sb);
      }
    }
  }

  /** Returns the spans of a trace in the API document, by span id. */
  private static Map<String, BsonDocument> apiSpans(BsonDocument trace) {
    Map<String, BsonDocument> map = new HashMap<>();
    for (BsonValue v : trace.getArray("spans")) {
      BsonDocument span = v.asDocument();
      map.put(span.getString("spanId").getValue(), span);
    }
    return map;
  }

  private static long serviceSpans(BsonDocument trace, String service) {
    for (BsonValue v : trace.getArray("services")) {
      BsonDocument d = v.asDocument();
      if (service.equals(d.getString("service").getValue())) {
        return number(d, "spans");
      }
    }
    return 0;
  }

  private static String instanceOf(BsonDocument apiSpan) {
    BsonValue resource = apiSpan.get("resource");
    assertNotNull(apiSpan.toJson(), resource);
    return text(resource.asDocument(), SERVICE_INSTANCE);
  }

  /**
   * Checks one stored trace against the exported spans. The trace is whole, it has one root and no
   * orphan, and each service has the exported number of spans. Each RPC span of a region server
   * hangs under the client span of the RPC, one level deeper.
   * @return the API document of the trace
   */
  private static BsonDocument checkStoredTrace(String traceId, List<SpanData> exported)
    throws IOException {
    List<SpanData> spans = trace(exported, traceId);
    String tree = describe(spans);
    BsonDocument doc = ui("/api/traces/" + traceId);
    assertEquals(tree, spans.size(), number(doc, "spanCount"));
    assertEquals(tree, 1, number(doc, "roots"));
    assertEquals(tree, 0, number(doc, "orphans"));
    assertFalse(tree, doc.getBoolean("incomplete").getValue());
    assertFalse(tree, doc.getBoolean("truncated").getValue());
    assertFalse(tree, doc.getBoolean("syntheticRoot").getValue());
    assertEquals(tree, 0, number(doc, "unreadableSpans"));
    Map<String, BsonDocument> stored = apiSpans(doc);
    assertEquals(tree, spans.size(), stored.size());
    for (BsonDocument s : stored.values()) {
      assertFalse(s.toJson(), s.getBoolean("orphan").getValue());
    }

    int serverCount = 0;
    for (SpanData span : spans) {
      BsonDocument s = stored.get(span.getSpanId());
      assertNotNull(span.getName() + " in " + tree, s);
      String service = isServer(span) ? REGIONSERVER : CLIENT;
      assertEquals(span.getName(), service, s.getString("service").getValue());
      if (isServer(span)) {
        serverCount++;
      }
    }
    assertEquals(tree, spans.size() - serverCount, serviceSpans(doc, CLIENT));
    assertEquals(tree, serverCount, serviceSpans(doc, REGIONSERVER));

    boolean rpc = false;
    boolean fromClient = false;
    for (SpanData span : spans) {
      if (!span.getName().equals(RPC_PROCESS)) {
        continue;
      }
      rpc = true;
      assertTrue(tree, span.getParentSpanContext().isRemote());
      BsonDocument s = stored.get(span.getSpanId());
      BsonDocument parent = stored.get(text(s, "parentId"));
      assertNotNull("The parent of " + RPC_PROCESS + " in " + tree, parent);
      assertEquals(parent.toJson(), KIND_CLIENT, number(parent, "kind"));
      assertTrue(parent.toJson(),
        parent.getString("name").getValue().startsWith(CLIENT_SERVICE_PREFIX));
      assertTrue(tree, number(s, "depth") > number(parent, "depth"));
      int port = sdk.marker.rsPort(span.getSpanId());
      assertTrue(tree, LIVE_PORTS.contains(port));
      assertEquals(tree, "rs-" + port, instanceOf(s));
      if (CLIENT.equals(parent.getString("service").getValue())) {
        fromClient = true;
        assertEquals("client", instanceOf(parent));
      }
    }
    assertEquals("An RPC from the client in " + tree, rpc, fromClient);
    return doc;
  }

  private static void assertStatusClean(int sentSpans) throws IOException {
    BsonDocument status = ui("/api/status");
    BsonDocument totals = status.getDocument("totals");
    assertEquals(sentSpans, number(totals, "spans_accepted"));
    for (String counter : new String[] { "spans_dropped", "spans_rejected", "spans_truncated",
      "spans_rate_limited", "requests_rejected", "root_server_kind", "root_server_service" }) {
      assertEquals(counter, 0, number(totals, counter));
    }
    assertEquals(0, number(status, "writerErrors"));
    assertEquals(0, number(status, "spansLost"));
    assertEquals(sentSpans, number(identity(status).getDocument("totals"), "spans_accepted"));
    assertEquals(0, sdk.exporter.failures());
  }

  // ---------------------------------------------------------------------------------------------
  // Tests.
  // ---------------------------------------------------------------------------------------------

  /** At a baseline ratio of 0.0, the cluster start and the DDL make no span. */
  @Test
  public void testClusterStartExportsNoSpans() throws Exception {
    assertTrue("Spans before the trace server started:\n" + describe(sdk.exporter.early()),
      sdk.exporter.early().isEmpty());
    assertEquals("Spans of the setup:\n" + describe(sdk.exporter.sent()), 0, setupSpans);
    // The setup sends some roots to the sampler. Thus the check of no setup span is not vacuous.
    assertTrue("No root reached the sampler during the setup", setupRoots > 0);
  }

  /**
   * Every traced statement and commit of a session arrives whole. The client and the region server
   * spans of a trace form one tree in the trace server.
   */
  @Test
  public void testSessionTracesArriveWhole() throws Exception {
    long sessionId;
    try (Connection conn = connect()) {
      sessionId = traceOn(conn);
      try (Statement stmt = conn.createStatement()) {
        stmt.executeUpdate("UPSERT INTO " + TABLE + " VALUES ('a', 'v1')");
        conn.commit();
        // This row goes to the other data region.
        stmt.executeUpdate("UPSERT INTO " + TABLE + " VALUES ('n', 'v2')");
        conn.commit();
        assertEquals(1,
          drainResultSet(stmt.executeQuery("SELECT K FROM " + TABLE + " WHERE V = 'v1'")));
        assertTrue(drainResultSet(stmt.executeQuery("SELECT * FROM " + TABLE)) >= 2);
      }
      traceOff(conn);
    }
    awaitDrained();
    List<SpanData> sent = sdk.exporter.sent();
    Set<String> expected = sessionTraces(sent, sessionId);

    // The session lists each traced statement and commit, and nothing else.
    BsonDocument session = ui("/api/sessions/" + sessionId);
    assertFalse(session.getBoolean("truncated").getValue());
    Set<String> listed = new HashSet<>();
    Map<String, Integer> rootNames = new TreeMap<>();
    for (BsonValue v : session.getArray("traces")) {
      BsonDocument t = v.asDocument();
      listed.add(t.getString("traceId").getValue());
      rootNames.merge(t.getString("rootName").getValue(), 1, Integer::sum);
      assertEquals(t.toJson(), CLIENT, t.getString("service").getValue());
      assertEquals(t.toJson(), sessionId, number(t, "sessionId"));
    }
    assertEquals(expected, listed);
    assertEquals(rootNames.toString(), 2,
      rootNames.getOrDefault(PhoenixTracing.STATEMENT_EXECUTE_SPAN, 0).intValue());
    assertEquals(rootNames.toString(), 2,
      rootNames.getOrDefault(PhoenixTracing.CONNECTION_COMMIT_SPAN, 0).intValue());
    assertEquals(rootNames.toString(), 2,
      rootNames.getOrDefault(PhoenixTracing.STATEMENT_QUERY_SPAN, 0).intValue());
    assertEquals(6, expected.size());

    Map<String, SpanData> roots = rootsByTrace(sent);
    for (String traceId : expected) {
      List<SpanData> spans = trace(sent, traceId);
      LOGGER.info("Trace {}:\n{}", traceId, describe(spans));
      checkStoredTrace(traceId, sent);
      // The metadata RPC of each query and commit joins the trace on a region server. An upsert
      // can find the table in the client cache, so it can have no region server span.
      String rootName = roots.get(traceId).getName();
      if (!rootName.equals(PhoenixTracing.STATEMENT_EXECUTE_SPAN)) {
        assertFalse(describe(spans), find(spans, span -> isServer(span)).isEmpty());
      }
    }
    assertStatusClean(sent.size());
  }

  /** The span writer and the query API of the trace server make no exported span. */
  @Test
  public void testTraceServerWritesExportNoSpans() throws Exception {
    int before = sdk.exporter.sent().size();
    long sessionId;
    try (Connection conn = connect()) {
      sessionId = traceOn(conn);
      try (Statement stmt = conn.createStatement()) {
        stmt.executeUpdate("UPSERT INTO " + TABLE + " VALUES ('d', 'v4')");
        conn.commit();
      }
      traceOff(conn);
    }
    awaitDrained();
    List<SpanData> sent = sdk.exporter.sent();
    assertTrue(sent.size() > before);
    assertEquals(2, sessionTraces(sent, sessionId).size());

    // The writer statements reach the sampler, and the sampler refuses each of them.
    List<Root> writerRoots = sdk.sampler.rootsOnThread(WRITER_THREAD);
    assertFalse("No root on the span writer thread", writerRoots.isEmpty());
    for (Root root : writerRoots) {
      assertEquals(root.toString(), SamplingDecision.DROP, root.decision);
      assertFalse(root.toString(), root.isRequested());
    }

    // No exported span comes from the trace server, and every trace belongs to a session.
    Map<String, SpanData> roots = rootsByTrace(sent);
    for (SpanData span : sent) {
      assertFalse(span.getName() + " on " + sdk.marker.thread(span.getSpanId()),
        startedOnTraceServer(span));
      SpanData root = roots.get(span.getTraceId());
      assertNotNull("No root for " + span.getName(), root);
      assertNotNull(root.getName(), root.getAttributes().get(PhoenixTracing.TRACE_SESSION_ID));
    }

    // The counts stay level after the application stops.
    Thread.sleep(QUIET_MS);
    sdk.flush();
    assertEquals(sent.size(), sdk.exporter.sent().size());
    assertStatusClean(sent.size());
  }

  /** Statements outside a TRACE ON session make no exported span. */
  @Test
  public void testTraceOffExportsNoSpans() throws Exception {
    int before = sdk.exporter.sent().size();
    long acceptedBefore = number(ui("/api/status").getDocument("totals"), "spans_accepted");
    String testThread = Thread.currentThread().getName();
    int rootsBefore = sdk.sampler.roots().size();
    long sessionId;
    try (Connection a = connect(); Connection b = connect()) {
      sessionId = traceOn(b);
      try (Statement stmt = b.createStatement()) {
        stmt.executeUpdate("UPSERT INTO " + TABLE + " VALUES ('e', 'v5')");
      }
      traceOff(b);
      for (Connection conn : new Connection[] { a, b }) {
        try (Statement stmt = conn.createStatement()) {
          stmt.executeUpdate("UPSERT INTO " + TABLE + " VALUES ('f', 'v6')");
          conn.commit();
          drainResultSet(stmt.executeQuery("SELECT K FROM " + TABLE + " WHERE V = 'v6'"));
        }
      }
    }
    awaitDrained();
    List<SpanData> sent = sdk.exporter.sent();
    List<SpanData> added = sent.subList(before, sent.size());
    Set<String> traces = new HashSet<>();
    for (SpanData span : added) {
      traces.add(span.getTraceId());
    }
    // Only the one traced statement of the session adds spans.
    SpanData upsert = onlyRoot(sent, sessionId, PhoenixTracing.STATEMENT_EXECUTE_SPAN);
    assertEquals(describe(added), Collections.singleton(upsert.getTraceId()), traces);
    assertEquals(describe(added), trace(sent, upsert.getTraceId()).size(), added.size());
    long accepted = number(ui("/api/status").getDocument("totals"), "spans_accepted");
    assertEquals(added.size(), accepted - acceptedBefore);

    // The untraced statements and commits reach the sampler, and the sampler refuses them.
    List<Root> roots = sdk.sampler.roots();
    Map<String, Integer> dropped = new HashMap<>();
    int sampled = 0;
    for (Root root : roots.subList(rootsBefore, roots.size())) {
      if (
        !root.thread.equals(testThread) || !(root.name.equals(PhoenixTracing.STATEMENT_EXECUTE_SPAN)
          || root.name.equals(PhoenixTracing.CONNECTION_COMMIT_SPAN)
          || root.name.equals(PhoenixTracing.STATEMENT_QUERY_SPAN))
      ) {
        continue;
      }
      if (root.decision == SamplingDecision.DROP) {
        assertFalse(root.toString(), root.isRequested());
        dropped.merge(root.name, 1, Integer::sum);
      } else {
        assertTrue(root.toString(), root.isRequested());
        assertEquals(root.toString(), PhoenixTracing.STATEMENT_EXECUTE_SPAN, root.name);
        sampled++;
      }
    }
    assertEquals(1, sampled);
    for (String name : new String[] { PhoenixTracing.STATEMENT_EXECUTE_SPAN,
      PhoenixTracing.CONNECTION_COMMIT_SPAN, PhoenixTracing.STATEMENT_QUERY_SPAN }) {
      assertTrue(dropped.toString(), dropped.getOrDefault(name, 0) >= 2);
    }
    assertStatusClean(sent.size());
  }

  /**
   * A commit to a table with a global index. The checks before the data path hold in both cases.
   * The checks of the data path need data RPCs that carry the trace context.
   */
  @Test
  public void testIndexWriteCrossesRegionServers() throws Exception {
    int before = sdk.exporter.sent().size();
    long sessionId;
    try (Connection conn = connect()) {
      sessionId = traceOn(conn);
      try (Statement stmt = conn.createStatement()) {
        stmt.executeUpdate("UPSERT INTO " + TABLE + " VALUES ('b', 'v3')");
        conn.commit();
        assertEquals(1,
          drainResultSet(stmt.executeQuery("SELECT K FROM " + TABLE + " WHERE V = 'v3'")));
      }
      traceOff(conn);
    }
    awaitDrained();
    List<SpanData> sent = sdk.exporter.sent();
    List<SpanData> added = new ArrayList<>(sent.subList(before, sent.size()));
    String commitId = onlyRoot(sent, sessionId, PhoenixTracing.CONNECTION_COMMIT_SPAN).getTraceId();
    String queryId = onlyRoot(sent, sessionId, PhoenixTracing.STATEMENT_QUERY_SPAN).getTraceId();
    List<SpanData> commit = trace(sent, commitId);
    List<SpanData> query = trace(sent, queryId);
    Map<String, SpanData> commitById = byId(commit);
    Map<String, SpanData> queryById = byId(query);
    String commitTree = describe(commit);
    String queryTree = describe(query);
    LOGGER.info("Index commit trace:\n{}", commitTree);
    LOGGER.info("Index query trace:\n{}", queryTree);

    // The client writes the data table under the batch write span of the commit.
    List<SpanData> dataBatches = find(commit, span -> {
      SpanData write = commitById.get(span.getParentSpanId());
      SpanData mutation = write == null ? null : commitById.get(write.getParentSpanId());
      return span.getKind() == SpanKind.CLIENT && span.getName().startsWith("BATCH ")
        && isHBaseSpanOn(span.getName(), TABLE) && write != null
        && write.getName().equals(PhoenixTracing.MUTATION_BATCH_WRITE_SPAN) && mutation != null
        && mutation.getName().equals(MUTATION_COMMIT);
    });
    assertEquals(commitTree, 1, dataBatches.size());
    SpanData dataBatch = dataBatches.get(0);

    // The client reads the index under the execute span of the query.
    List<SpanData> indexScans = find(query, span -> {
      SpanData execute = queryById.get(span.getParentSpanId());
      return span.getKind() == SpanKind.CLIENT && span.getName().startsWith("SCAN ")
        && isHBaseSpanOn(span.getName(), INDEX) && execute != null
        && execute.getName().equals(PhoenixTracing.QUERY_EXECUTE_SPAN)
        && INDEX.equals(execute.getAttributes().get(PhoenixTracing.DB_COLLECTION_NAME));
    });
    assertFalse(queryTree, indexScans.isEmpty());

    BsonDocument storedCommit = checkStoredTrace(commitId, sent);
    checkStoredTrace(queryId, sent);

    // An index span or an index batch never starts a trace, and joins only the commit trace.
    for (Root root : sdk.sampler.roots()) {
      assertFalse(root.toString(), root.name.startsWith(INDEX_SPAN_PREFIX));
      assertFalse(root.toString(),
        root.name.startsWith("BATCH ") && isHBaseSpanOn(root.name, INDEX));
    }
    for (SpanData span : added) {
      boolean indexSpan = span.getName().startsWith(INDEX_SPAN_PREFIX)
        || span.getName().startsWith("BATCH ") && isHBaseSpanOn(span.getName(), INDEX);
      if (indexSpan) {
        assertFalse(span.getName(), isRoot(span));
      }
      if (span.getName().startsWith(INDEX_SPAN_PREFIX)) {
        assertEquals(span.getName(), commitId, span.getTraceId());
      }
    }

    // The region servers write the index row.
    try (Connection conn = connect(); Statement stmt = conn.createStatement();
      ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM " + INDEX + " WHERE \"0:V\" = 'v3'")) {
      assertTrue(rs.next());
      assertEquals(1, rs.getLong(1));
    }

    boolean dataPath = !find(added, span -> isServer(span) && span.getKind() == SpanKind.SERVER
      && (span.getName().equals(MULTI) || span.getName().equals(SCAN_RPC))).isEmpty();
    if (Boolean.getBoolean(REQUIRE_DATA_PATH)) {
      assertTrue("The data RPCs do not join the trace", dataPath);
    }
    if (!dataPath) {
      LOGGER.info("The data RPCs do not join the trace. The blocking HBase client drops the trace "
        + "context on its pool threads, so the checks of the data path do not run.");
      return;
    }

    // The data write runs on the first region server, under the batch span of the client.
    int port0 = rs0.getPort();
    int port1 = rs1.getPort();
    List<SpanData> dataMultis = find(commit, span -> span.getKind() == SpanKind.SERVER
      && span.getName().equals(MULTI) && sdk.marker.rsPort(span.getSpanId()) == port0);
    assertEquals(commitTree, 1, dataMultis.size());
    SpanData dataMulti = dataMultis.get(0);
    SpanData process = commitById.get(dataMulti.getParentSpanId());
    assertNotNull(commitTree, process);
    assertEquals(commitTree, RPC_PROCESS, process.getName());
    assertTrue(commitTree, process.getParentSpanContext().isRemote());
    assertTrue(commitTree,
      descendsFrom(commitById.get(process.getParentSpanId()), dataBatch.getSpanId(), commitById));

    // The index updates run under the data write.
    for (String name : new String[] { INDEX_BUILD, INDEX_WRITE_PRE }) {
      assertFalse(commitTree, find(commit, span -> span.getName().equals(name)
        && descendsFrom(span, dataMulti.getSpanId(), commitById)).isEmpty());
    }
    assertFalse(commitTree,
      find(commit, span -> span.getName().equals(INDEX_WRITE_POST)).isEmpty());

    // The index write crosses to the second region server.
    List<SpanData> indexWrites = find(commit, span -> span.getName().equals(INDEX_WRITE_PRE)
      && descendsFrom(span, dataMulti.getSpanId(), commitById));
    SpanData indexWrite = indexWrites.get(0);
    List<SpanData> hops = find(commit,
      span -> span.getName().equals(RPC_PROCESS) && sdk.marker.rsPort(span.getSpanId()) == port1
        && descendsFrom(span, indexWrite.getSpanId(), commitById));
    assertFalse(commitTree, hops.isEmpty());
    SpanData hop = hops.get(0);
    assertFalse(commitTree, find(commit, span -> span.getKind() == SpanKind.SERVER
      && span.getName().equals(MULTI) && hop.getSpanId().equals(span.getParentSpanId())).isEmpty());
    Map<String, BsonDocument> stored = apiSpans(storedCommit);
    BsonDocument storedHop = stored.get(hop.getSpanId());
    assertEquals("rs-" + port1, instanceOf(storedHop));
    assertTrue(number(storedHop, "depth") > number(stored.get(indexWrite.getSpanId()), "depth"));

    // The index read runs on the second region server, under the index scan of the client.
    assertFalse(queryTree,
      find(query,
        span -> span.getKind() == SpanKind.SERVER && span.getName().equals(SCAN_RPC)
          && sdk.marker.rsPort(span.getSpanId()) == port1
          && indexScans.stream().anyMatch(s -> descendsFrom(span, s.getSpanId(), queryById)))
            .isEmpty());
  }
}
