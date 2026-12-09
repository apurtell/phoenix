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
package org.apache.phoenix.traceserver.ingest;

import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.request;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.resourceSpans;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.scopeSpans;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.span;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.spanId;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.traceId;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import org.apache.hadoop.conf.Configuration;
import org.apache.phoenix.traceserver.IngestTokens;
import org.apache.phoenix.traceserver.TlsTestCerts;
import org.apache.phoenix.traceserver.TraceServerConfig;
import org.apache.phoenix.traceserver.TraceServerConfig.IngestAuthentication;
import org.apache.phoenix.traceserver.model.Clock;
import org.apache.phoenix.traceserver.model.ManualClock;
import org.apache.phoenix.traceserver.model.ServerStats;
import org.apache.phoenix.traceserver.model.ServerStats.Counter;
import org.apache.phoenix.traceserver.model.SpanRecord;
import org.apache.phoenix.traceserver.model.SpanSink;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Runs the ingest listener on a real TLS port with a raw HTTP/1.1 client. */
public class IngestServerTest {

  private static final String CLIENT_DN = "CN=client,O=Test";
  private static final String HOST = "127.0.0.1";
  private static final int SOCKET_TIMEOUT_MS = 10000;
  private static final long WAIT_MS = 10000;

  @Rule
  public TemporaryFolder folder = new TemporaryFolder();

  private TlsTestCerts certs;
  private Path tokenFile;
  private long tokenMtime = 1_000_000_000L;
  private final ManualClock clock = new ManualClock(1000L);
  private ServerStats stats;
  private RecordingSink sink;
  private final List<IngestServer> servers = new ArrayList<>();

  /** A sink that keeps the principals and takes up to a capacity of spans per offer. */
  private static final class RecordingSink implements SpanSink {
    private final List<String> principals = Collections.synchronizedList(new ArrayList<>());
    private volatile int capacity = Integer.MAX_VALUE;
    private volatile int taken;

    @Override
    public synchronized int offer(String ingestPrincipal, List<SpanRecord> spans) {
      principals.add(ingestPrincipal);
      int n = Math.min(capacity, spans.size());
      taken += n;
      return n;
    }

    @Override
    public void markDeleted(byte[] traceId) {
    }
  }

  /** A parsed HTTP response. */
  private static final class Response {
    private final int status;
    private final Map<String, String> headers;
    private final byte[] body;

    private Response(int status, Map<String, String> headers, byte[] body) {
      this.status = status;
      this.headers = headers;
      this.body = body;
    }

    private String header(String name) {
      return headers.get(name.toLowerCase(Locale.ROOT));
    }
  }

  @Before
  public void setUp() throws Exception {
    certs = TlsTestCerts.create(folder.newFolder("tls"), "CN=localhost", CLIENT_DN);
    tokenFile = folder.getRoot().toPath().resolve("tokens");
    stats = new ServerStats(clock);
    sink = new RecordingSink();
  }

  @After
  public void tearDown() throws IOException {
    for (IngestServer server : servers) {
      server.close();
    }
  }

  private Configuration conf(String authentication) {
    Configuration conf = new Configuration(false);
    certs.configureServer(conf, TraceServerConfig.INGEST_SSL_PREFIX);
    conf.set(TraceServerConfig.INGEST_AUTHENTICATION_KEY, authentication);
    conf.set(TraceServerConfig.INGEST_TOKENS_FILE_KEY, tokenFile.toString());
    // The server must start with the smallest thread maximum, so the constant meets the Jetty need.
    conf.setInt(TraceServerConfig.INGEST_THREADS_MAX_KEY, IngestServer.MIN_THREADS_MAX);
    conf.setInt(TraceServerConfig.INGEST_THREADS_MIN_KEY, 1);
    conf.setInt(TraceServerConfig.INGEST_PORT_KEY, 0);
    return conf;
  }

  /** Returns a configuration for none mode, without TLS or token keys. */
  private static Configuration plainConf() {
    Configuration conf = new Configuration(false);
    conf.set(TraceServerConfig.INGEST_AUTHENTICATION_KEY, "none");
    conf.setInt(TraceServerConfig.INGEST_THREADS_MAX_KEY, IngestServer.MIN_THREADS_MAX);
    conf.setInt(TraceServerConfig.INGEST_THREADS_MIN_KEY, 1);
    conf.setInt(TraceServerConfig.INGEST_PORT_KEY, 0);
    return conf;
  }

  private IngestServer start(Configuration conf, Clock serverClock) throws IOException {
    IngestServer server = new IngestServer(conf, sink, stats, serverClock);
    servers.add(server);
    server.start();
    return server;
  }

  private IngestServer start(Configuration conf) throws IOException {
    return start(conf, clock);
  }

  /** Writes the token file as a rename over the old file, with a new modification time. */
  private void writeTokens(String perms, String... names) throws IOException {
    StringBuilder sb = new StringBuilder();
    for (String name : names) {
      sb.append(name).append(":").append(IngestTokens.sha256Hex("token-" + name)).append("\n");
    }
    Path tmp = folder.getRoot().toPath().resolve("tokens.tmp");
    Files.write(tmp, sb.toString().getBytes(StandardCharsets.UTF_8));
    Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString(perms));
    tokenMtime += 10_000;
    Files.setLastModifiedTime(tmp, FileTime.fromMillis(tokenMtime));
    Files.move(tmp, tokenFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
  }

  private static byte[] spans(int n) {
    OtlpEncoder scope = scopeSpans();
    for (int i = 1; i <= n; i++) {
      scope.message(2, span(traceId(i), spanId(i), "s" + i));
    }
    return request(resourceSpans(null, scope)).toByteArray();
  }

  private static Map<String, String> headers(String... nameValues) {
    Map<String, String> headers = new HashMap<>();
    headers.put("Content-Type", IngestServlet.PROTOBUF);
    for (int i = 0; i < nameValues.length; i += 2) {
      if (nameValues[i + 1] == null) {
        headers.remove(nameValues[i]);
      } else {
        headers.put(nameValues[i], nameValues[i + 1]);
      }
    }
    return headers;
  }

  private static Map<String, String> bearer(String token) {
    return headers("Authorization", "Bearer " + token);
  }

  private Response post(IngestServer server, SSLContext ctx, Map<String, String> headers,
    byte[] body) throws IOException {
    return send(server, ctx, "POST", IngestServlet.TRACES_PATH, headers, body);
  }

  private static Response send(IngestServer server, SSLContext ctx, String method, String path,
    Map<String, String> headers, byte[] body) throws IOException {
    StringBuilder head = new StringBuilder();
    head.append(method).append(" ").append(path).append(" HTTP/1.1\r\n");
    head.append("Host: localhost\r\n");
    head.append("Connection: close\r\n");
    for (Map.Entry<String, String> e : headers.entrySet()) {
      head.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
    }
    if (!headers.containsKey("Content-Length")) {
      head.append("Content-Length: ").append(body.length).append("\r\n");
    }
    head.append("\r\n");
    ByteArrayOutputStream raw = new ByteArrayOutputStream();
    raw.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
    raw.write(body);
    return exchange(server, ctx, raw.toByteArray(), null);
  }

  /** Sends a raw request. A null TLS context sends it over plain HTTP. */
  private static Response exchange(IngestServer server, SSLContext ctx, byte[] request,
    String[] protocols) throws IOException {
    try (Socket plain = new Socket()) {
      plain.connect(new InetSocketAddress(HOST, server.getPort()), SOCKET_TIMEOUT_MS);
      plain.setSoTimeout(SOCKET_TIMEOUT_MS);
      if (ctx == null) {
        return roundTrip(plain, request);
      }
      try (SSLSocket socket = (SSLSocket) ctx.getSocketFactory().createSocket(plain, "localhost",
        server.getPort(), true)) {
        if (protocols != null) {
          socket.setEnabledProtocols(protocols);
        }
        socket.startHandshake();
        return roundTrip(socket, request);
      }
    }
  }

  private static Response roundTrip(Socket socket, byte[] request) throws IOException {
    OutputStream out = socket.getOutputStream();
    out.write(request);
    out.flush();
    ByteArrayOutputStream response = new ByteArrayOutputStream();
    InputStream in = socket.getInputStream();
    byte[] buf = new byte[4096];
    int n;
    while ((n = in.read(buf)) >= 0) {
      response.write(buf, 0, n);
    }
    return parse(response.toByteArray());
  }

  private static Response parse(byte[] bytes) throws IOException {
    String text = new String(bytes, StandardCharsets.ISO_8859_1);
    int end = text.indexOf("\r\n\r\n");
    if (end < 0) {
      throw new IOException("No complete response: " + text);
    }
    String[] lines = text.substring(0, end).split("\r\n");
    int status = Integer.parseInt(lines[0].split(" ")[1]);
    Map<String, String> headers = new HashMap<>();
    for (int i = 1; i < lines.length; i++) {
      int colon = lines[i].indexOf(':');
      headers.put(lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT),
        lines[i].substring(colon + 1).trim());
    }
    byte[] body = Arrays.copyOfRange(bytes, end + 4, bytes.length);
    return new Response(status, headers, body);
  }

  private long unauthenticatedRejected() {
    ServerStats.IdentityCounts counts =
      stats.snapshot().getIdentities().get(ServerStats.UNAUTHENTICATED_IDENTITY);
    return counts == null ? 0 : counts.get(Counter.REQUESTS_REJECTED);
  }

  private static void assertStatusBody(Response response, int status, String message) {
    assertEquals(status, response.status);
    assertEquals(IngestServlet.PROTOBUF, response.header("Content-Type"));
    assertArrayEquals(OtlpResponses.status(status, message), response.body);
  }

  @Test
  public void testMtlsAllowedSubject() throws Exception {
    Configuration conf = conf("mtls");
    conf.set(TraceServerConfig.INGEST_ALLOWED_SUBJECTS_KEY, "CN=client,.*");
    IngestServer server = start(conf);
    assertNull(server.getTokenWatcher());

    Response response = post(server, certs.clientContext(), headers(), spans(2));
    assertEquals(200, response.status);
    assertEquals(0, response.body.length);
    assertEquals(Collections.singletonList(CLIENT_DN), sink.principals);
    assertEquals(2, sink.taken);
    // The listener sends no version and no date.
    assertNull(response.header("Server"));
    assertNull(response.header("Date"));
    assertNull(response.header("X-Powered-By"));
    assertEquals("nosniff", response.header("X-Content-Type-Options"));
  }

  @Test
  public void testMtlsRefusedSubject() throws Exception {
    Configuration conf = conf("mtls");
    conf.set(TraceServerConfig.INGEST_ALLOWED_SUBJECTS_KEY, "CN=other,.*");
    IngestServer server = start(conf);

    Response response = post(server, certs.clientContext(), headers(), spans(1));
    assertStatusBody(response, 403, IngestAuthenticator.MESSAGE_FORBIDDEN);
    assertNull(response.header("WWW-Authenticate"));
    assertTrue(sink.principals.isEmpty());
    assertEquals(1, unauthenticatedRejected());
  }

  @Test
  public void testMtlsNeedsCertificate() throws Exception {
    IngestServer server = start(conf("mtls"));
    try {
      Response response = post(server, certs.clientContextWithoutKey(), headers(), spans(1));
      fail("The handshake must fail, but the status is " + response.status);
    } catch (IOException expected) {
      // TLS 1.3 can show the failure only at the first read.
    }
    // The server counts the failed handshake on its own thread.
    long deadline = System.currentTimeMillis() + WAIT_MS;
    while (unauthenticatedRejected() == 0 && System.currentTimeMillis() < deadline) {
      Thread.sleep(20);
    }
    assertEquals(1, unauthenticatedRejected());
    assertTrue(sink.principals.isEmpty());
  }

  @Test
  public void testTokenMode() throws Exception {
    writeTokens("rw-------", "rs");
    IngestServer server = start(conf("token"));
    SSLContext ctx = certs.clientContextWithoutKey();

    assertEquals(200, post(server, ctx, bearer("token-rs"), spans(1)).status);
    assertEquals(Collections.singletonList("token:rs"), sink.principals);

    Response bad = post(server, ctx, bearer("token-other"), spans(1));
    assertStatusBody(bad, 401, IngestAuthenticator.MESSAGE_UNAUTHENTICATED);
    assertEquals("Bearer", bad.header("WWW-Authenticate"));

    Response none = post(server, ctx, headers(), spans(1));
    assertEquals(401, none.status);
    assertEquals("Bearer", none.header("WWW-Authenticate"));
    assertEquals(2, unauthenticatedRejected());
    assertEquals(1, sink.principals.size());
  }

  @Test
  public void testMixedMode() throws Exception {
    writeTokens("rw-------", "rs");
    IngestServer server = start(conf("mtls,token"));

    assertEquals(200, post(server, certs.clientContext(), headers(), spans(1)).status);
    assertEquals(200,
      post(server, certs.clientContextWithoutKey(), bearer("token-rs"), spans(1)).status);
    assertEquals(Arrays.asList(CLIENT_DN, "token:rs"), sink.principals);

    Response none = post(server, certs.clientContextWithoutKey(), headers(), spans(1));
    assertEquals(401, none.status);
    assertEquals("Bearer", none.header("WWW-Authenticate"));
  }

  @Test
  public void testTokenReload() throws Exception {
    writeTokens("rw-------", "a");
    Configuration conf = conf("token");
    conf.setLong(TraceServerConfig.INGEST_TOKENS_RELOAD_INTERVAL_MS_KEY, 20);
    IngestServer server = start(conf, Clock.SYSTEM);
    SSLContext ctx = certs.clientContextWithoutKey();
    assertEquals(401, post(server, ctx, bearer("token-b"), spans(1)).status);

    writeTokens("rw-------", "b");
    // The poller thread finds the new file after at most one period.
    long deadline = System.currentTimeMillis() + WAIT_MS;
    while (
      !server.getTokenWatcher().get().names().contains("b") && System.currentTimeMillis() < deadline
    ) {
      Thread.sleep(20);
    }
    assertEquals(200, post(server, ctx, bearer("token-b"), spans(1)).status);
    assertEquals(401, post(server, ctx, bearer("token-a"), spans(1)).status);
    assertTrue(stats.snapshot().getTokenReloads() >= 1);
  }

  @Test
  public void testRequestChecks() throws Exception {
    IngestServer server = start(conf("mtls"));
    SSLContext ctx = certs.clientContext();

    assertStatusBody(send(server, ctx, "POST", "/v1/metrics", headers(), spans(1)), 404,
      IngestServlet.MESSAGE_NOT_FOUND);
    Response get = send(server, ctx, "GET", IngestServlet.TRACES_PATH, headers(), new byte[0]);
    assertStatusBody(get, 405, IngestServlet.MESSAGE_METHOD);
    assertEquals("POST", get.header("Allow"));
    assertStatusBody(post(server, ctx, headers("Content-Type", "application/json"), spans(1)), 415,
      IngestServlet.MESSAGE_CONTENT_TYPE);
    assertStatusBody(post(server, ctx, headers("Content-Encoding", "br"), spans(1)), 415,
      IngestServlet.MESSAGE_CONTENT_ENCODING);
    // The declared length is over the limit, so the listener does not read the body. Jetty
    // dispatches the request only when the first body bytes arrive.
    Response large =
      post(server, ctx, headers("Content-Length", Long.toString(1L << 30)), new byte[16]);
    assertStatusBody(large, 413, IngestProcessor.MESSAGE_TOO_LARGE);
    assertEquals("close", large.header("Connection"));
    assertTrue(sink.principals.isEmpty());
  }

  @Test
  public void testGzipBody() throws Exception {
    IngestServer server = start(conf("mtls"));
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
      gz.write(spans(3));
    }
    Response response =
      post(server, certs.clientContext(), headers("Content-Encoding", "gzip"), out.toByteArray());
    assertEquals(200, response.status);
    assertEquals(3, sink.taken);
  }

  @Test
  public void testRateLimit() throws Exception {
    Configuration conf = conf("mtls");
    conf.setLong(TraceServerConfig.INGEST_RATE_SPANS_PER_SECOND_KEY, 1);
    conf.setLong(TraceServerConfig.INGEST_RATE_BURST_SPANS_KEY, 2);
    IngestServer server = start(conf);
    SSLContext ctx = certs.clientContext();

    assertEquals(200, post(server, ctx, headers(), spans(2)).status);
    Response limited = post(server, ctx, headers(), spans(2));
    assertStatusBody(limited, 429, IngestProcessor.MESSAGE_RATE_LIMITED);
    // The bucket is empty, so the listener refuses the request before it reads the body.
    assertEquals("1", limited.header("Retry-After"));
    clock.advance(2, TimeUnit.SECONDS);
    assertEquals(200, post(server, ctx, headers(), spans(2)).status);
  }

  @Test
  public void testQueueFullGivesTheSpansBack() throws Exception {
    Configuration conf = conf("mtls");
    conf.setLong(TraceServerConfig.INGEST_RATE_SPANS_PER_SECOND_KEY, 1);
    conf.setLong(TraceServerConfig.INGEST_RATE_BURST_SPANS_KEY, 2);
    IngestServer server = start(conf);
    SSLContext ctx = certs.clientContext();
    sink.capacity = 0;
    assertEquals(503, post(server, ctx, headers(), spans(2)).status);
    // The queue took no span, so the retry does not wait for the rate limit.
    sink.capacity = Integer.MAX_VALUE;
    assertEquals(200, post(server, ctx, headers(), spans(2)).status);
    assertEquals(2, sink.taken);
  }

  @Test
  public void testQueueFull() throws Exception {
    IngestServer server = start(conf("mtls"));
    sink.capacity = 0;
    Response response = post(server, certs.clientContext(), headers(), spans(1));
    assertEquals(503, response.status);
    assertEquals(Long.toString(IngestProcessor.QUEUE_FULL_RETRY_AFTER_SECONDS),
      response.header("Retry-After"));
  }

  @Test
  public void testBadHttpHasNoBody() throws Exception {
    IngestServer server = start(conf("mtls"));
    byte[] garbage =
      "POST /v1/traces HTTP/1.1\r\nBad Header\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1);
    Response response = exchange(server, certs.clientContext(), garbage, null);
    assertEquals(400, response.status);
    assertEquals(0, response.body.length);
    assertNull(response.header("Server"));
  }

  @Test
  public void testTlsProtocolsAndSuites() throws Exception {
    IngestServer server = start(conf("mtls"));
    String[] protocols = server.getSelectedProtocols();
    assertTrue(protocols.length > 0);
    for (String protocol : protocols) {
      assertTrue(protocol, protocol.equals("TLSv1.2") || protocol.equals("TLSv1.3"));
    }
    String[] suites = server.getSelectedCipherSuites();
    assertTrue(suites.length > 0);
    for (String suite : suites) {
      assertFalse(suite, suite.contains("_CBC_"));
      assertFalse(suite, suite.contains("_RC4_"));
      assertFalse(suite, suite.contains("_NULL_"));
    }

    // The client JDK can disable TLS 1.1 on its side, so the test sends its own hello. Only the
    // server can then refuse the old protocol.
    int answer = sendTls11Hello(server);
    assertTrue("The listener must not accept TLS 1.1, but the answer is " + answer,
      answer == -1 || answer == TLS_ALERT);
    long deadline = System.currentTimeMillis() + WAIT_MS;
    while (unauthenticatedRejected() == 0 && System.currentTimeMillis() < deadline) {
      Thread.sleep(20);
    }
    assertEquals(1, unauthenticatedRejected());
  }

  private static final int TLS_ALERT = 0x15;

  /**
   * Sends a TLS 1.1 ClientHello without extensions and returns the first byte of the answer, or -1
   * when the server closes the connection.
   */
  private static int sendTls11Hello(IngestServer server) throws IOException {
    ByteArrayOutputStream hello = new ByteArrayOutputStream();
    hello.write(new byte[] { 0x03, 0x02 });
    hello.write(new byte[32]);
    hello.write(0);
    int[] suites = { 0xC013, 0xC014, 0x002F, 0x0035 };
    hello.write(0);
    hello.write(suites.length * 2);
    for (int suite : suites) {
      hello.write(suite >>> 8);
      hello.write(suite & 0xFF);
    }
    hello.write(new byte[] { 0x01, 0x00 });
    byte[] body = hello.toByteArray();
    ByteArrayOutputStream record = new ByteArrayOutputStream();
    record.write(new byte[] { 0x16, 0x03, 0x01 });
    int handshakeLength = body.length + 4;
    record.write(handshakeLength >>> 8);
    record.write(handshakeLength & 0xFF);
    record.write(0x01);
    record.write(0);
    record.write(body.length >>> 8);
    record.write(body.length & 0xFF);
    record.write(body);
    try (Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress(HOST, server.getPort()), SOCKET_TIMEOUT_MS);
      socket.setSoTimeout(SOCKET_TIMEOUT_MS);
      OutputStream out = socket.getOutputStream();
      out.write(record.toByteArray());
      out.flush();
      try {
        return socket.getInputStream().read();
      } catch (IOException e) {
        // A reset also shows that the server refuses the hello.
        return -1;
      }
    }
  }

  @Test
  public void testTraceAndOptionsAreRefused() throws Exception {
    writeTokens("rw-------", "rs");
    IngestServer server = start(conf("mtls,token"));
    SSLContext ctx = certs.clientContext();
    for (String method : new String[] { "TRACE", "OPTIONS" }) {
      Response response = send(server, ctx, method, IngestServlet.TRACES_PATH,
        headers("X-Echo", "marker-value"), new byte[0]);
      assertStatusBody(response, 405, IngestServlet.MESSAGE_METHOD);
      assertEquals("POST", response.header("Allow"));
      assertFalse(new String(response.body, StandardCharsets.ISO_8859_1).contains("marker-value"));
    }
    assertStatusBody(send(server, ctx, "OPTIONS", "*", headers(), new byte[0]), 404,
      IngestServlet.MESSAGE_NOT_FOUND);

    // A sender without credentials learns nothing about the methods.
    SSLContext anonymous = certs.clientContextWithoutKey();
    for (String method : new String[] { "TRACE", "OPTIONS" }) {
      Response response =
        send(server, anonymous, method, IngestServlet.TRACES_PATH, headers(), new byte[0]);
      assertStatusBody(response, 401, IngestAuthenticator.MESSAGE_UNAUTHENTICATED);
      assertNull(response.header("Allow"));
    }
    assertStatusBody(send(server, anonymous, "OPTIONS", "*", headers(), new byte[0]), 401,
      IngestAuthenticator.MESSAGE_UNAUTHENTICATED);
    assertTrue(sink.principals.isEmpty());
  }

  @Test
  public void testMixedModeRefusedCertificateWithToken() throws Exception {
    writeTokens("rw-------", "rs");
    Configuration conf = conf("mtls,token");
    conf.set(TraceServerConfig.INGEST_ALLOWED_SUBJECTS_KEY, "CN=other,.*");
    IngestServer server = start(conf);
    // A certificate that the subject list refuses is final. A valid token does not override it.
    Response response = post(server, certs.clientContext(), bearer("token-rs"), spans(1));
    assertStatusBody(response, 403, IngestAuthenticator.MESSAGE_FORBIDDEN);
    assertTrue(sink.principals.isEmpty());
    assertEquals(1, unauthenticatedRejected());
  }

  @Test
  public void testConfigurationChecks() throws Exception {
    Configuration noKeyStore = conf("mtls");
    noKeyStore.unset(TraceServerConfig.INGEST_SSL_PREFIX + "keystore.location");
    assertInvalid(noKeyStore, "keystore.location");

    Configuration noTrustStore = conf("mtls,token");
    noTrustStore.unset(TraceServerConfig.INGEST_SSL_PREFIX + "truststore.location");
    assertInvalid(noTrustStore, "truststore.location");

    Configuration noTokens = conf("token");
    noTokens.unset(TraceServerConfig.INGEST_TOKENS_FILE_KEY);
    assertInvalid(noTokens, TraceServerConfig.INGEST_TOKENS_FILE_KEY);

    Configuration fewThreads = conf("mtls");
    fewThreads.setInt(TraceServerConfig.INGEST_THREADS_MAX_KEY, IngestServer.MIN_THREADS_MAX - 1);
    assertInvalid(fewThreads, TraceServerConfig.INGEST_THREADS_MAX_KEY);

    Configuration minOverMax = conf("mtls");
    minOverMax.setInt(TraceServerConfig.INGEST_THREADS_MIN_KEY, 5);
    assertInvalid(minOverMax, TraceServerConfig.INGEST_THREADS_MIN_KEY);

    Configuration negativePort = conf("mtls");
    negativePort.setInt(TraceServerConfig.INGEST_PORT_KEY, -1);
    assertInvalid(negativePort, TraceServerConfig.INGEST_PORT_KEY);
    Configuration largePort = conf("mtls");
    largePort.setInt(TraceServerConfig.INGEST_PORT_KEY, 65536);
    assertInvalid(largePort, TraceServerConfig.INGEST_PORT_KEY);
    Configuration noConnections = conf("mtls");
    noConnections.setInt(TraceServerConfig.INGEST_MAX_CONNECTIONS_KEY, 0);
    assertInvalid(noConnections, TraceServerConfig.INGEST_MAX_CONNECTIONS_KEY);

    // A token file that other users can read stops the start.
    writeTokens("rw-r--r--", "rs");
    try {
      new IngestServer(conf("token"), sink, stats, clock);
      fail("A token file that other users can read must stop the start");
    } catch (IOException expected) {
      // Expected.
    }

    // A secure cluster and a high connection limit build a listener.
    Configuration configured = conf("mtls");
    configured.setInt(TraceServerConfig.INGEST_PORT_KEY, 14318);
    configured.setInt(TraceServerConfig.INGEST_MAX_CONNECTIONS_KEY, 65536);
    configured.set("hbase.security.authentication", "kerberos");
    try (IngestServer high = new IngestServer(configured, sink, stats, clock)) {
      assertEquals(65536, high.getMaxConnections());
      assertEquals(65536, high.getRequestQueueCapacity());
    }
    // A low connection limit keeps the smallest queue capacity.
    Configuration low = conf("mtls");
    low.setInt(TraceServerConfig.INGEST_MAX_CONNECTIONS_KEY, 10);
    try (IngestServer server = new IngestServer(low, sink, stats, clock)) {
      assertEquals(10, server.getMaxConnections());
      assertEquals(IngestServer.REQUEST_QUEUE_CAPACITY, server.getRequestQueueCapacity());
    }
  }

  private void assertInvalid(Configuration conf, String text) throws IOException {
    try {
      new IngestServer(conf, sink, stats, clock);
      fail("The configuration must be refused: " + text);
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage(), e.getMessage().contains(text));
    }
  }

  private long anonymousCount(Counter counter) {
    ServerStats.IdentityCounts counts =
      stats.snapshot().getIdentities().get(ServerStats.ANONYMOUS_IDENTITY);
    return counts == null ? 0 : counts.get(counter);
  }

  @Test
  public void testNoneModeServesPlainHttp() throws Exception {
    IngestServer server = start(plainConf());
    assertEquals(0, server.getSelectedProtocols().length);
    assertEquals(0, server.getSelectedCipherSuites().length);
    assertNull(server.getTokenWatcher());

    Response response = post(server, null, headers(), spans(2));
    assertEquals(200, response.status);
    assertNull(response.header("Server"));
    assertNull(response.header("Date"));
    // The listener ignores a bearer token and never asks for one.
    Response withToken = post(server, null, bearer("anything"), spans(1));
    assertEquals(200, withToken.status);
    assertNull(withToken.header("WWW-Authenticate"));
    assertEquals(Arrays.asList(ServerStats.ANONYMOUS_IDENTITY, ServerStats.ANONYMOUS_IDENTITY),
      sink.principals);
    // The writer counts the accepted spans, so the test reads the sink.
    assertEquals(3, sink.taken);
    assertEquals(0, unauthenticatedRejected());
  }

  @Test
  public void testNoneModeHasNoTls() throws Exception {
    IngestServer server = start(plainConf());
    try {
      Response response = post(server, certs.clientContextWithoutKey(), headers(), spans(1));
      fail("A TLS client must fail on the plain port, but the status is " + response.status);
    } catch (IOException expected) {
      // The plain listener does not answer with a TLS handshake.
    }
    // A plain request after the failed handshake lets the server finish any pending work.
    assertEquals(200, post(server, null, headers(), spans(1)).status);
    // The listener does not audit or count the TLS handshake.
    assertEquals(0, unauthenticatedRejected());
    assertEquals(0, anonymousCount(Counter.REQUESTS_REJECTED));
    assertEquals(Arrays.asList(ServerStats.ANONYMOUS_IDENTITY), sink.principals);
  }

  @Test
  public void testNoneModeSharesOneRateLimit() throws Exception {
    Configuration conf = plainConf();
    conf.setLong(TraceServerConfig.INGEST_RATE_SPANS_PER_SECOND_KEY, 1);
    conf.setLong(TraceServerConfig.INGEST_RATE_BURST_SPANS_KEY, 2);
    IngestServer server = start(conf);

    // Different credentials do not give different buckets.
    assertEquals(200, post(server, null, headers("Authorization", "Bearer a"), spans(1)).status);
    assertEquals(200, post(server, null, headers("Authorization", "Basic b"), spans(1)).status);
    Response limited = post(server, null, headers(), spans(1));
    assertStatusBody(limited, 429, IngestProcessor.MESSAGE_RATE_LIMITED);
    assertEquals(1, anonymousCount(Counter.REQUESTS_REJECTED));
    assertEquals(0, unauthenticatedRejected());
  }

  @Test
  public void testIngestStartupRuleMatrix() {
    String loop = "127.0.0.1";
    String open = "0.0.0.0";
    // The insecure permission does not change the listener security refusal.
    Map<String, String> secureRefusals = new HashMap<>();
    for (boolean secureListeners : new boolean[] { false, true }) {
      for (IngestAuthentication mode : IngestAuthentication.values()) {
        for (String bind : new String[] { loop, open }) {
          for (boolean allowInsecure : new boolean[] { false, true }) {
            Configuration conf = plainConf();
            conf.setBoolean(TraceServerConfig.SECURITY_ALLOW_INSECURE_KEY, allowInsecure);
            if (secureListeners) {
              conf.setBoolean(TraceServerConfig.SECURITY_REQUIRE_SECURE_LISTENERS_KEY, true);
            }
            String label = secureListeners + " " + mode + " " + bind + " " + allowInsecure;
            boolean none = mode == IngestAuthentication.NONE;
            boolean refused = none && (secureListeners || (bind.equals(open) && !allowInsecure));
            try {
              IngestServer.checkStartupRules(conf, secureListeners, mode, bind);
              assertFalse(label, refused);
            } catch (IllegalArgumentException e) {
              assertTrue(label + ": " + e.getMessage(), refused);
              String expected = secureListeners
                ? TraceServerConfig.SECURITY_REQUIRE_SECURE_LISTENERS_KEY
                : TraceServerConfig.SECURITY_ALLOW_INSECURE_KEY;
              assertTrue(label + ": " + e.getMessage(), e.getMessage().contains(expected));
              if (secureListeners) {
                String previous = secureRefusals.putIfAbsent(mode + " " + bind, e.getMessage());
                if (previous != null) {
                  assertEquals(label, previous, e.getMessage());
                }
              }
            }
          }
        }
      }
    }
    assertEquals(2, secureRefusals.size());
  }

  @Test
  public void testNoneModeRefusesUnusedKeys() {
    String ssl = TraceServerConfig.INGEST_SSL_PREFIX;
    String[] keys = { ssl + "keystore.location", ssl + "truststore.location", ssl + "keystore.type",
      ssl + "keystore.locaton", TraceServerConfig.INGEST_TOKENS_FILE_KEY,
      TraceServerConfig.INGEST_ALLOWED_SUBJECTS_KEY,
      TraceServerConfig.INGEST_TOKENS_RELOAD_INTERVAL_MS_KEY };
    for (String key : keys) {
      Configuration conf = plainConf();
      conf.set(key, "x");
      try {
        IngestServer.checkStartupRules(conf, false, IngestAuthentication.NONE, HOST);
        fail("The key must be refused: " + key);
      } catch (IllegalArgumentException e) {
        assertTrue(e.getMessage(), e.getMessage().contains(key));
        assertTrue(e.getMessage(),
          e.getMessage().contains(TraceServerConfig.INGEST_AUTHENTICATION_KEY));
      }
    }
    // An empty value is not a setting.
    Configuration empty = plainConf();
    empty.set(ssl + "keystore.location", " ");
    IngestServer.checkStartupRules(empty, false, IngestAuthentication.NONE, HOST);

    // The message lists the keys in sorted order, not in the order of the checks.
    Configuration three = plainConf();
    three.set(TraceServerConfig.INGEST_TOKENS_FILE_KEY, "x");
    three.set(TraceServerConfig.INGEST_ALLOWED_SUBJECTS_KEY, "x");
    three.set(ssl + "truststore.location", "x");
    try {
      IngestServer.checkStartupRules(three, false, IngestAuthentication.NONE, HOST);
      fail("The keys must be refused");
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage(),
        e.getMessage().contains(TraceServerConfig.INGEST_ALLOWED_SUBJECTS_KEY + ", " + ssl
          + "truststore.location, " + TraceServerConfig.INGEST_TOKENS_FILE_KEY));
    }

    // The listener security rule comes before the unused key rule.
    Configuration stray = plainConf();
    stray.set(ssl + "keystore.location", "x");
    try {
      IngestServer.checkStartupRules(stray, true, IngestAuthentication.NONE, HOST);
      fail("Listener security must refuse none");
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage(),
        e.getMessage().contains(TraceServerConfig.SECURITY_REQUIRE_SECURE_LISTENERS_KEY));
      assertFalse(e.getMessage(), e.getMessage().contains("does not use"));
    }
    // The unused key rule comes before the bind rule.
    try {
      IngestServer.checkStartupRules(stray, false, IngestAuthentication.NONE, "0.0.0.0");
      fail("The key must be refused");
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("does not use"));
      assertTrue(e.getMessage(), e.getMessage().contains(ssl + "keystore.location"));
      assertFalse(e.getMessage(),
        e.getMessage().contains(TraceServerConfig.SECURITY_ALLOW_INSECURE_KEY));
    }
  }

  @Test
  public void testNoneModeFollowsListenerSecurity() throws Exception {
    String key = TraceServerConfig.SECURITY_REQUIRE_SECURE_LISTENERS_KEY;
    Configuration kerberos = plainConf();
    kerberos.set("hbase.security.authentication", "kerberos");
    try {
      new IngestServer(kerberos, sink, stats, clock);
      fail("A secure cluster must refuse none");
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("cluster is secure"));
      assertTrue(e.getMessage(), e.getMessage().contains(key));
    }

    Configuration forced = plainConf();
    forced.set(key, "true");
    assertInvalid(forced, key + " is true");

    kerberos.set(key, "false");
    try (IngestServer server = new IngestServer(kerberos, sink, stats, clock)) {
      assertEquals(TraceServerConfig.LOOPBACK_ADDRESS, server.getHost());
    }
    kerberos.set(TraceServerConfig.INGEST_BIND_ADDRESS_KEY, "0.0.0.0");
    assertInvalid(kerberos, TraceServerConfig.SECURITY_ALLOW_INSECURE_KEY);
    kerberos.setBoolean(TraceServerConfig.SECURITY_ALLOW_INSECURE_KEY, true);
    try (IngestServer server = new IngestServer(kerberos, sink, stats, clock)) {
      assertEquals("0.0.0.0", server.getHost());
    }
  }

  @Test
  public void testBindDefaultFollowsListenerSecurity() throws Exception {
    String key = TraceServerConfig.SECURITY_REQUIRE_SECURE_LISTENERS_KEY;
    Configuration conf = conf("mtls");
    conf.set("hbase.security.authentication", "kerberos");
    try (IngestServer server = new IngestServer(conf, sink, stats, clock)) {
      assertEquals(TraceServerConfig.WILDCARD_ADDRESS, server.getHost());
    }
    conf.set(key, "false");
    try (IngestServer server = new IngestServer(conf, sink, stats, clock)) {
      assertEquals(TraceServerConfig.LOOPBACK_ADDRESS, server.getHost());
    }
    Configuration simple = conf("mtls");
    simple.set(key, "true");
    try (IngestServer server = new IngestServer(simple, sink, stats, clock)) {
      assertEquals(TraceServerConfig.WILDCARD_ADDRESS, server.getHost());
    }
    // The TLS modes still need a key store with the key off.
    conf.unset(TraceServerConfig.INGEST_SSL_PREFIX + "keystore.location");
    assertInvalid(conf, "keystore.location");
  }

  @Test
  public void testPortInUse() throws Exception {
    IngestServer first = start(conf("mtls"));
    Configuration taken = conf("mtls");
    taken.setInt(TraceServerConfig.INGEST_PORT_KEY, first.getPort());
    IngestServer second = new IngestServer(taken, sink, stats, clock);
    try {
      second.start();
      fail("The second listener must not bind to a port in use");
    } catch (IOException expected) {
      // Expected.
    } finally {
      second.close();
    }
  }
}
