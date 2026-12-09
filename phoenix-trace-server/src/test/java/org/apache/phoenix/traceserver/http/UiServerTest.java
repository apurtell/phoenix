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
package org.apache.phoenix.traceserver.http;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.net.ssl.HttpsURLConnection;
import javax.servlet.http.HttpServlet;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.http.HttpServer;
import org.apache.phoenix.traceserver.TlsTestCerts;
import org.apache.phoenix.traceserver.TraceServerConfig;
import org.apache.phoenix.traceserver.TraceServerConfig.UiAuthentication;
import org.apache.phoenix.traceserver.api.ApiFixtures;
import org.apache.phoenix.traceserver.api.FakeTraceStore;
import org.apache.phoenix.traceserver.model.ManualClock;
import org.apache.phoenix.traceserver.model.ServerStats;
import org.apache.phoenix.traceserver.model.TraceIds;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import org.apache.hbase.thirdparty.org.eclipse.jetty.servlet.FilterHolder;
import org.apache.hbase.thirdparty.org.eclipse.jetty.util.ssl.SslContextFactory;

/** Tests the UI listener on a loopback port with a test authentication filter. */
public class UiServerTest {

  private static final String CSRF = TraceServerConfig.DEFAULT_HTTP_CSRF_HEADER;

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  private final List<UiServer> servers = new ArrayList<>();
  private final ManualClock clock = new ManualClock(1_700_000_000_000L);
  private final FakeTraceStore store = new FakeTraceStore();

  /** One HTTP response. */
  private static final class Response {
    int status;
    Map<String, List<String>> headers;
    String body;

    String header(String name) {
      for (Map.Entry<String, List<String>> e : headers.entrySet()) {
        if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) {
          assertEquals(name + " " + e.getValue(), 1, e.getValue().size());
          return e.getValue().get(0);
        }
      }
      return null;
    }
  }

  @After
  public void tearDown() throws Exception {
    for (UiServer s : servers) {
      s.stop();
    }
  }

  private static Configuration baseConf() {
    Configuration conf = new Configuration();
    conf.set(TraceServerConfig.HTTP_BIND_ADDRESS_KEY, "127.0.0.1");
    conf.setInt(TraceServerConfig.HTTP_PORT_KEY, 0);
    conf.set(TraceServerConfig.ACL_ADMIN_KEY, "admin");
    conf.set(TraceServerConfig.ACL_VIEWER_KEY, "viewer");
    return conf;
  }

  private HttpServlet api(Configuration conf) {
    return ApiFixtures.servlet(conf, clock, new ServerStats(clock), null, () -> store);
  }

  private UiServer start(Configuration conf, boolean testAuth) throws IOException {
    UiServer server =
      new UiServer(conf, api(conf), testAuth ? HeaderAuthFilter.class.getName() : null, null);
    servers.add(server);
    server.start();
    return server;
  }

  private static Response send(HttpURLConnection c, String method, String user, String... headers)
    throws IOException {
    c.setRequestMethod(method);
    c.setInstanceFollowRedirects(false);
    if (user != null) {
      c.setRequestProperty(HeaderAuthFilter.USER_HEADER, user);
    }
    for (int i = 0; i < headers.length; i += 2) {
      c.setRequestProperty(headers[i], headers[i + 1]);
    }
    if ("POST".equals(method)) {
      c.setDoOutput(true);
      c.getOutputStream().close();
    }
    Response r = new Response();
    r.status = c.getResponseCode();
    r.headers = c.getHeaderFields();
    InputStream in = r.status >= 400 ? c.getErrorStream() : c.getInputStream();
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    if (in != null) {
      byte[] buf = new byte[4096];
      for (int n; (n = in.read(buf)) > 0;) {
        out.write(buf, 0, n);
      }
      in.close();
    }
    r.body = new String(out.toByteArray(), StandardCharsets.UTF_8);
    c.disconnect();
    return r;
  }

  private static Response request(UiServer s, String method, String path, String user,
    String... headers) throws IOException {
    URL url = new URL("http://127.0.0.1:" + s.getPort() + path);
    return send((HttpURLConnection) url.openConnection(), method, user, headers);
  }

  /** Sends a raw HTTP/1.1 request and returns the whole response text. */
  private static String raw(UiServer s, String request) throws IOException {
    try (Socket socket = new Socket("127.0.0.1", s.getPort())) {
      socket.setSoTimeout(10_000);
      OutputStream out = socket.getOutputStream();
      out.write(request.getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      ByteArrayOutputStream raw = new ByteArrayOutputStream();
      InputStream in = socket.getInputStream();
      byte[] buf = new byte[4096];
      for (int n; (n = in.read(buf)) > 0;) {
        raw.write(buf, 0, n);
      }
      return new String(raw.toByteArray(), StandardCharsets.ISO_8859_1);
    }
  }

  /** Returns the names of the files of the web application, in name order. */
  private static List<String> assetNames() throws Exception {
    URL url = UiServerTest.class.getClassLoader()
      .getResource(TraceServerConfig.WEBAPPS_DIR + "/" + TraceServerConfig.WEBAPP_NAME);
    assertNotNull(url);
    File[] files = new File(url.toURI()).listFiles(File::isFile);
    assertNotNull(files);
    List<String> names = new ArrayList<>();
    for (File f : files) {
      names.add(f.getName());
    }
    Collections.sort(names);
    assertTrue(names.toString(), names.contains("index.html"));
    assertTrue(names.toString(), names.contains("app.js"));
    return names;
  }

  private static String assetText(String name) throws IOException {
    String path = TraceServerConfig.WEBAPPS_DIR + "/" + TraceServerConfig.WEBAPP_NAME + "/" + name;
    try (InputStream in = UiServerTest.class.getClassLoader().getResourceAsStream(path)) {
      assertNotNull(path, in);
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[4096];
      for (int n; (n = in.read(buf)) > 0;) {
        out.write(buf, 0, n);
      }
      return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
  }

  /**
   * Checks the media type of an asset. A module script needs a script type, or the browser does not
   * run it. Only the part before the parameters is compared.
   */
  private static void assertMediaType(String name, Response r) {
    String type = r.header("Content-Type");
    assertNotNull(name, type);
    String media = type.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
    if (name.endsWith(".js")) {
      assertTrue(name + " " + type,
        media.equals("application/javascript") || media.equals("text/javascript"));
    } else if (name.endsWith(".css")) {
      assertEquals(name, "text/css", media);
    } else if (name.endsWith(".html") || name.isEmpty()) {
      assertEquals(name, "text/html", media);
    } else {
      fail("No media type rule for " + name);
    }
  }

  /** Checks that the browser asks again for an asset, so a new release shows at once. */
  private static void assertNoCache(String name, Response r) {
    List<String> values = new ArrayList<>();
    for (Map.Entry<String, List<String>> e : r.headers.entrySet()) {
      if (e.getKey() != null && e.getKey().equalsIgnoreCase("Cache-Control")) {
        values.addAll(e.getValue());
      }
    }
    String all = String.join(",", values).toLowerCase(Locale.ROOT);
    assertTrue(name + " " + values, all.contains("no-cache"));
  }

  private static void assertSecurityHeaders(Response r, boolean api) {
    assertEquals(TraceServerConfig.CONTENT_SECURITY_POLICY, r.header("Content-Security-Policy"));
    assertEquals("nosniff", r.header("X-Content-Type-Options"));
    assertEquals("DENY", r.header("X-Frame-Options"));
    assertEquals("no-referrer", r.header("Referrer-Policy"));
    if (api) {
      assertEquals("no-store", r.header("Cache-Control"));
    }
  }

  @Test
  public void testAuthenticatedListener() throws Exception {
    UiServer s = start(baseConf(), true);
    assertFalse(s.isInsecure());
    assertTrue(s.getPort() > 0);

    Response noUser = request(s, "GET", "/api/me", null);
    assertEquals(401, noUser.status);
    assertEquals("Test", noUser.header("WWW-Authenticate"));
    assertEquals("401 Unauthorized\n", noUser.body);
    assertSecurityHeaders(noUser, true);
    assertNull(noUser.header("Strict-Transport-Security"));

    Response me = request(s, "GET", "/api/me", "admin");
    assertEquals(me.body, 200, me.status);
    assertTrue(me.body, me.body.contains("\"user\":\"admin\""));
    assertTrue(me.body, me.body.contains("\"admin\":true"));
    assertSecurityHeaders(me, true);

    Response viewer = request(s, "GET", "/api/me", "viewer");
    assertTrue(viewer.body, viewer.body.contains("\"scope\":\"own\""));
    assertEquals(403, request(s, "GET", "/api/status", "viewer").status);
    assertEquals(200, request(s, "GET", "/api/status", "admin").status);

    Response stranger = request(s, "GET", "/api/me", "mallory");
    assertEquals(403, stranger.status);
    assertEquals("403 Forbidden\n", stranger.body);
    assertEquals(403, request(s, "GET", "/index.html", "mallory").status);

    Response index = request(s, "GET", "/index.html", "viewer");
    assertEquals(200, index.status);
    assertSecurityHeaders(index, false);
    Response root = request(s, "GET", "/", "viewer");
    assertEquals(200, root.status);
    assertEquals(index.body, root.body);
    assertEquals(404, request(s, "GET", "/api/nothing", "admin").status);
  }

  @Test
  public void testAssetsAreServed() throws Exception {
    UiServer s = start(baseConf(), true);
    for (String name : assetNames()) {
      String path = "/" + name;
      Response r = request(s, "GET", path, "viewer");
      assertEquals(path, 200, r.status);
      assertEquals(path, assetText(name), r.body);
      assertMediaType(name, r);
      assertSecurityHeaders(r, false);
      assertNoCache(name, r);
      assertNull(path, r.header("Strict-Transport-Security"));

      Response head = request(s, "HEAD", path, "admin");
      assertEquals(path, 200, head.status);
      assertEquals(path, "", head.body);
      assertMediaType(name, head);
      assertSecurityHeaders(head, false);

      // The assets need the same login as the API.
      Response anonymous = request(s, "GET", path, null);
      assertEquals(path, 401, anonymous.status);
      assertEquals(path, "Test", anonymous.header("WWW-Authenticate"));
      assertEquals(path, "401 Unauthorized\n", anonymous.body);
      assertSecurityHeaders(anonymous, false);

      Response stranger = request(s, "GET", path, "mallory");
      assertEquals(path, 403, stranger.status);
      assertEquals(path, "403 Forbidden\n", stranger.body);
      assertSecurityHeaders(stranger, false);
    }
    Response root = request(s, "GET", "/", "viewer");
    assertEquals(200, root.status);
    assertMediaType("", root);
    assertNoCache("/", root);
  }

  @Test
  public void testDeniedPathsAndMethods() throws Exception {
    UiServer s = start(baseConf(), true);
    for (String path : Arrays.asList("/jmx", "/conf", "/stacks", "/logLevel", "/metrics", "/prof",
      "/logs/", "/static/missing.js", "/WEB-INF/web.xml", "/index.html;x=1", "/api/../jmx",
      "/%2e%2e/conf")) {
      Response r = request(s, "GET", path, "admin");
      assertNotEquals(path, 200, r.status);
      assertFalse(path + " " + r.body, r.body.contains("<html"));
    }
    for (String path : Arrays.asList("/jmx", "/conf", "/stacks", "/logs/", "/assets/app.js")) {
      assertEquals(path, 404, request(s, "GET", path, "admin").status);
    }
    // Only index.html and flat files with an asset suffix are assets. The guard refuses others.
    for (String path : Arrays.asList("/app.mjs", "/data.json", "/other.html", "/js/app.js",
      "/traces/abc", "/app.js/", "/app.JS", "/app.js;v=1", "/%61pp.js")) {
      Response r = request(s, "GET", path, "admin");
      assertEquals(path, 404, r.status);
      assertEquals(path, "404 Not found\n", r.body);
    }
    assertNotEquals(200, request(s, "GET", "/static/app.js", "admin").status);
    // An asset takes only GET and HEAD.
    for (String method : Arrays.asList("POST", "OPTIONS", "DELETE", "PUT")) {
      Response r = request(s, method, "/app.js", "admin", CSRF, "1");
      assertEquals(method, 405, r.status);
      assertEquals(method, "405 Method not allowed\n", r.body);
    }
    // The guard runs before authentication, so a denied path gives 404 and no challenge.
    for (String path : Arrays.asList("/jmx", "/conf")) {
      Response anonymous = request(s, "GET", path, null);
      assertEquals(path, 404, anonymous.status);
      assertNull(path, anonymous.header("WWW-Authenticate"));
    }
    // The default descriptor of the web application refuses TRACE before the guard runs.
    Response trace = request(s, "TRACE", "/", "admin");
    assertEquals(403, trace.status);
    assertEquals("403 Forbidden\n", trace.body);
    assertSecurityHeaders(trace, false);
    // In the static context, the guard refuses TRACE.
    Response staticTrace = request(s, "TRACE", "/static/app.js", "admin");
    assertEquals(405, staticTrace.status);
    assertEquals("405 Method not allowed\n", staticTrace.body);
    assertSecurityHeaders(staticTrace, false);
    assertEquals(405, request(s, "OPTIONS", "/api/me", "admin").status);
    assertEquals(405, request(s, "PUT", "/api/me", "admin").status);
    assertEquals(405, request(s, "POST", "/index.html", "admin", CSRF, "1").status);
  }

  @Test
  public void testServerErrorsArePlain() throws Exception {
    UiServer s = start(baseConf(), true);
    Response inf = request(s, "GET", "/WEB-INF/web.xml", "admin");
    assertEquals(404, inf.status);
    assertEquals("404 Not found\n", inf.body);
    assertSecurityHeaders(inf, false);
    Response api = request(s, "GET", "/api/WEB-INF", "admin");
    assertEquals(404, api.status);
    assertSecurityHeaders(api, true);

    String text = raw(s, "GET /\u0001 HTTP/1.1\r\nHost: x\r\n\r\n");
    assertTrue(text, text.startsWith("HTTP/1.1 400"));
    assertTrue(text, text.endsWith("\r\n\r\n400 Bad request\n"));
    assertFalse(text, text.contains("<h1>"));
  }

  @Test
  public void testStartResumesSecondDeletions() throws Exception {
    start(baseConf(), true);
    assertEquals(1, store.tombstoneReads);
    assertTrue(store.calls.isEmpty());
  }

  @Test
  public void testCsrfAndDelete() throws Exception {
    byte[] id = ApiFixtures.traceId(1);
    store.addSpans(ApiFixtures.span(1, 1, 0, "svc", "root", 0, 10, false));
    UiServer s = start(baseConf(), true);
    String path = "/api/traces/" + TraceIds.toHex(id) + "/delete";
    Response noHeader = request(s, "POST", path, "admin");
    assertEquals(400, noHeader.status);
    assertTrue(store.calls.isEmpty());
    assertEquals(403, request(s, "POST", path, "viewer", CSRF, "1").status);
    Response deleted = request(s, "POST", path, "admin", CSRF, "1");
    assertEquals(deleted.body, 200, deleted.status);
    assertTrue(deleted.body, deleted.body.contains("\"deletedSpans\":\"1\""));
    assertEquals(1, store.tombstones.size());
  }

  @Test
  public void testInsecureMode() throws Exception {
    UiServer s = start(baseConf(), false);
    assertTrue(s.isInsecure());
    Response me = request(s, "GET", "/api/me", null);
    assertEquals(me.body, 200, me.status);
    assertTrue(me.body, me.body.contains("\"user\":\"anonymous\""));
    assertTrue(me.body, me.body.contains("\"insecure\":true"));
    assertEquals(404, request(s, "GET", "/jmx", null).status);

    // A page that rebinds its name to the loopback address gets 403.
    String rebound = raw(s, "GET /api/me HTTP/1.1\r\nHost: attacker.example:" + s.getPort()
      + "\r\nConnection: close\r\n\r\n");
    assertTrue(rebound, rebound.startsWith("HTTP/1.1 403"));
    assertTrue(rebound, rebound.endsWith("\r\n\r\n403 Forbidden\n"));
    String local = raw(s,
      "GET /api/me HTTP/1.1\r\nHost: localhost:" + s.getPort() + "\r\nConnection: close\r\n\r\n");
    assertTrue(local, local.startsWith("HTTP/1.1 200"));
    String noHost = raw(s, "GET /api/me HTTP/1.0\r\n\r\n");
    assertTrue(noHost, noHost.matches("(?s)HTTP/1\\.[01] 403 .*"));
  }

  @Test
  public void testInsecureAssets() throws Exception {
    UiServer s = start(baseConf(), false);
    assertTrue(s.isInsecure());
    for (String name : assetNames()) {
      String path = "/" + name;
      // The Host check covers the assets too, so a rebound name cannot read the page.
      String rebound = raw(s, "GET " + path + " HTTP/1.1\r\nHost: attacker.example:" + s.getPort()
        + "\r\nConnection: close\r\n\r\n");
      assertTrue(path + " " + rebound, rebound.startsWith("HTTP/1.1 403"));
      assertTrue(path + " " + rebound, rebound.endsWith("\r\n\r\n403 Forbidden\n"));
      assertTrue(path + " " + rebound,
        rebound.toLowerCase(Locale.ROOT).contains("\r\nx-content-type-options: nosniff\r\n"));
      for (String host : Arrays.asList("localhost", "127.0.0.1")) {
        String local = raw(s, "GET " + path + " HTTP/1.1\r\nHost: " + host + ":" + s.getPort()
          + "\r\nConnection: close\r\n\r\n");
        assertTrue(path + " " + host + " " + local, local.startsWith("HTTP/1.1 200"));
      }
      Response r = request(s, "GET", path, null);
      assertEquals(path, 200, r.status);
      assertEquals(path, assetText(name), r.body);
      assertMediaType(name, r);
      assertSecurityHeaders(r, false);
      assertNoCache(name, r);
    }
  }

  @Test
  public void testInsecureHosts() {
    assertEquals(new HashSet<>(Arrays.asList("localhost", "127.0.0.1")),
      UiServer.insecureHosts("127.0.0.1"));
    assertTrue(UiServer.insecureHosts("0.0.0.0").contains("localhost"));
    assertTrue(UiServer.insecureHosts("0.0.0.0").size() >= 2);
  }

  @Test
  public void testTlsListener() throws Exception {
    TlsTestCerts certs = TlsTestCerts.create(tmp.newFolder(), "CN=localhost", "CN=client");
    Configuration conf = baseConf();
    conf.setBoolean(TraceServerConfig.HTTP_SSL_ENABLED_KEY, true);
    certs.configureServer(conf, TraceServerConfig.HTTP_SSL_PREFIX);
    conf.unset(TraceServerConfig.HTTP_SSL_PREFIX + "keystore.keypassword");
    UiServer s = start(conf, true);
    // The UI listener uses the TLS policy of the ingest listener.
    SslContextFactory factory = s.sslContextFactory();
    assertNotNull(factory);
    assertFalse(factory.isRenegotiationAllowed());
    String[] protocols = factory.getSelectedProtocols();
    assertTrue(protocols.length > 0);
    for (String protocol : protocols) {
      assertTrue(protocol, protocol.equals("TLSv1.2") || protocol.equals("TLSv1.3"));
    }
    String[] suites = factory.getSelectedCipherSuites();
    assertTrue(suites.length > 0);
    for (String suite : suites) {
      assertFalse(suite, suite.contains("_CBC_"));
      assertFalse(suite, suite.contains("_RC4_"));
      assertFalse(suite, suite.startsWith("TLS_RSA_"));
    }
    HttpsURLConnection c =
      (HttpsURLConnection) new URL("https://127.0.0.1:" + s.getPort() + "/api/me").openConnection();
    c.setSSLSocketFactory(certs.clientContextWithoutKey().getSocketFactory());
    // The test certificate names localhost, and the test connects to the loopback address.
    c.setHostnameVerifier((host, session) -> true);
    Response r = send(c, "GET", "admin");
    assertEquals(r.body, 200, r.status);
    assertEquals(TraceServerConfig.DEFAULT_HTTP_HSTS_VALUE, r.header("Strict-Transport-Security"));
    assertSecurityHeaders(r, true);

    // The assets and the refusals carry the same headers over TLS.
    for (String name : assetNames()) {
      Response asset = tlsGet(s, certs, "/" + name, "admin");
      assertEquals(name, 200, asset.status);
      assertEquals(name, TraceServerConfig.DEFAULT_HTTP_HSTS_VALUE,
        asset.header("Strict-Transport-Security"));
      assertMediaType(name, asset);
      assertSecurityHeaders(asset, false);
      assertNoCache(name, asset);
    }
    Response anonymous = tlsGet(s, certs, "/app.js", null);
    assertEquals(401, anonymous.status);
    assertEquals(TraceServerConfig.DEFAULT_HTTP_HSTS_VALUE,
      anonymous.header("Strict-Transport-Security"));
    assertSecurityHeaders(anonymous, false);
  }

  private static Response tlsGet(UiServer s, TlsTestCerts certs, String path, String user)
    throws Exception {
    HttpsURLConnection c =
      (HttpsURLConnection) new URL("https://127.0.0.1:" + s.getPort() + path).openConnection();
    c.setSSLSocketFactory(certs.clientContextWithoutKey().getSocketFactory());
    c.setHostnameVerifier((host, session) -> true);
    return send(c, "GET", user);
  }

  @Test
  public void testTlsNeedsAKeyStore() throws Exception {
    Configuration conf = baseConf();
    conf.setBoolean(TraceServerConfig.HTTP_SSL_ENABLED_KEY, true);
    try {
      new UiServer(conf, api(conf), HeaderAuthFilter.class.getName(), null);
      fail("expected IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("keystore.location"));
    }
  }

  @Test
  public void testLdapListenerIsBuilt() throws Exception {
    TlsTestCerts certs = TlsTestCerts.create(tmp.newFolder(), "CN=localhost", "CN=client");
    Configuration conf = baseConf();
    conf.set(TraceServerConfig.HTTP_AUTHENTICATION_KEY, "ldap");
    conf.setBoolean(TraceServerConfig.HTTP_SSL_ENABLED_KEY, true);
    certs.configureServer(conf, TraceServerConfig.HTTP_SSL_PREFIX);
    conf.set(TraceServerConfig.HTTP_LDAP_PROVIDER_URL_KEY, "ldaps://ldap.example.com");
    conf.set(TraceServerConfig.HTTP_LDAP_BASE_DN_KEY, "dc=example,dc=com");
    UiServer built = new UiServer(conf, api(conf), null, null);
    assertFalse(built.isInsecure());

    // The LDAP handler checks its settings when the filter starts. It does not connect to LDAP.
    UiServer s = start(conf, false);
    HttpsURLConnection c =
      (HttpsURLConnection) new URL("https://127.0.0.1:" + s.getPort() + "/api/me").openConnection();
    c.setSSLSocketFactory(certs.clientContextWithoutKey().getSocketFactory());
    c.setHostnameVerifier((host, session) -> true);
    Response r = send(c, "GET", null);
    assertEquals(r.body, 401, r.status);
    assertEquals("Basic", r.header("WWW-Authenticate"));
    assertEquals("401 Unauthorized\n", r.body);
    assertSecurityHeaders(r, true);
  }

  @Test
  public void testKerberosListenerIsBuilt() throws Exception {
    TlsTestCerts certs = TlsTestCerts.create(tmp.newFolder(), "CN=localhost", "CN=client");
    Configuration conf = baseConf();
    conf.set(TraceServerConfig.HTTP_AUTHENTICATION_KEY, "kerberos");
    conf.setBoolean(TraceServerConfig.HTTP_SSL_ENABLED_KEY, true);
    certs.configureServer(conf, TraceServerConfig.HTTP_SSL_PREFIX);
    conf.set(TraceServerConfig.HTTP_SPNEGO_PRINCIPAL_KEY, "HTTP/localhost@EXAMPLE.COM");
    conf.set(TraceServerConfig.HTTP_SPNEGO_KEYTAB_KEY, "/etc/security/http.keytab");
    conf.set(TraceServerConfig.HTTP_SPNEGO_NAME_RULES_KEY, "DEFAULT");
    conf.set(TraceServerConfig.HTTP_SIGNATURE_SECRET_FILE_KEY, "/etc/security/http.secret");
    UiServer s = new UiServer(conf, api(conf), null, null);
    assertFalse(s.isInsecure());
    FilterHolder spnego =
      s.httpServer().getWebAppContext().getServletHandler().getFilter(HttpServer.SPNEGO_FILTER);
    assertNotNull(spnego);
    Map<String, String> params = spnego.getInitParameters();
    assertEquals("kerberos", params.get("type"));
    assertEquals("HTTP/localhost@EXAMPLE.COM", params.get("kerberos.principal"));
    assertEquals("/etc/security/http.keytab", params.get("kerberos.keytab"));
    assertEquals("DEFAULT", params.get("kerberos.name.rules"));
    assertEquals("/etc/security/http.secret", params.get("signature.secret.file"));

    conf.setBoolean(TraceServerConfig.HTTP_SPNEGO_PROXYUSER_ENABLE_KEY, true);
    UiServer proxied = new UiServer(conf, api(conf), null, null);
    assertNotNull(proxied.httpServer().getWebAppContext().getServletHandler()
      .getFilter(HttpServer.SPNEGO_PROXYUSER_FILTER));
  }

  @Test
  public void testPublicConstructorBuildsTheListener() throws Exception {
    // The build does not bind, so the default port is safe here.
    UiServer s = new UiServer(baseConf(), clock, new ServerStats(clock), null);
    assertTrue(s.isInsecure());
  }

  @Test
  public void testPublicConstructorRefusesAnOpenBind() throws Exception {
    Configuration conf = baseConf();
    conf.set(TraceServerConfig.HTTP_BIND_ADDRESS_KEY, "0.0.0.0");
    try {
      new UiServer(conf, clock, new ServerStats(clock), null);
      fail("expected IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage(),
        e.getMessage().contains(TraceServerConfig.SECURITY_ALLOW_INSECURE_KEY));
    }
  }

  @Test
  public void testListenerSecurityKeyGovernsTheUi() throws Exception {
    String key = TraceServerConfig.SECURITY_REQUIRE_SECURE_LISTENERS_KEY;
    Configuration conf = baseConf();
    conf.set("hbase.security.authentication", "kerberos");
    conf.set(key, "false");
    UiServer s = new UiServer(conf, clock, new ServerStats(clock), null);
    assertTrue(s.isInsecure());
    assertEquals(TraceServerConfig.LOOPBACK_ADDRESS, s.bindAddress());

    // With the key off, the default bind follows the loopback rule.
    conf.unset(TraceServerConfig.HTTP_BIND_ADDRESS_KEY);
    assertEquals(TraceServerConfig.LOOPBACK_ADDRESS,
      new UiServer(conf, clock, new ServerStats(clock), null).bindAddress());

    // The loopback rule and the insecure permission still apply.
    conf.set(TraceServerConfig.HTTP_BIND_ADDRESS_KEY, "0.0.0.0");
    expectConstructorRefusal(conf, TraceServerConfig.SECURITY_ALLOW_INSECURE_KEY);
    conf.setBoolean(TraceServerConfig.SECURITY_ALLOW_INSECURE_KEY, true);
    assertTrue(new UiServer(conf, clock, new ServerStats(clock), null).isInsecure());

    // Without the key, the secure cluster rule applies, and the permission does not waive it.
    conf.unset(key);
    expectConstructorRefusal(conf, "cluster is secure");

    // The key turns the rule on for a cluster that is not secure.
    Configuration simple = baseConf();
    simple.set(key, "true");
    expectConstructorRefusal(simple, key);

    // With the rule on, the default bind is all addresses.
    TlsTestCerts certs = TlsTestCerts.create(tmp.newFolder(), "CN=localhost", "CN=client");
    simple.unset(TraceServerConfig.HTTP_BIND_ADDRESS_KEY);
    simple.setBoolean(TraceServerConfig.HTTP_SSL_ENABLED_KEY, true);
    certs.configureServer(simple, TraceServerConfig.HTTP_SSL_PREFIX);
    UiServer secured = new UiServer(simple, api(simple), HeaderAuthFilter.class.getName(), null);
    assertEquals(TraceServerConfig.WILDCARD_ADDRESS, secured.bindAddress());
  }

  private void expectConstructorRefusal(Configuration conf, String part) throws IOException {
    try {
      new UiServer(conf, clock, new ServerStats(clock), null);
      fail("expected IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage(), e.getMessage().contains(part));
    }
  }

  private interface Check {
    void run();
  }

  private static void expectRefusal(Check check, String part) {
    try {
      check.run();
      fail("expected IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage(), e.getMessage().contains(part));
    }
  }

  @Test
  public void testStartupRules() {
    Configuration conf = new Configuration(false);
    String loop = "127.0.0.1";
    String open = "0.0.0.0";
    UiAuthentication none = UiAuthentication.NONE;
    UiAuthentication krb = UiAuthentication.KERBEROS;
    UiAuthentication ldap = UiAuthentication.LDAP;
    expectRefusal(() -> UiServer.checkStartupRules(conf, true, none, false, true, loop),
      "cluster is secure");
    expectRefusal(() -> UiServer.checkStartupRules(conf, true, krb, true, false, loop),
      "cluster is secure");
    UiServer.checkStartupRules(conf, true, krb, true, true, open);
    UiServer.checkStartupRules(conf, false, none, false, false, loop);
    expectRefusal(() -> UiServer.checkStartupRules(conf, false, none, false, false, open),
      "loopback");
    expectRefusal(() -> UiServer.checkStartupRules(conf, false, krb, true, false, open),
      "loopback");
    Configuration allow = new Configuration(false);
    allow.setBoolean(TraceServerConfig.SECURITY_ALLOW_INSECURE_KEY, true);
    UiServer.checkStartupRules(allow, false, none, false, false, open);

    Configuration l = new Configuration(false);
    expectRefusal(() -> UiServer.checkStartupRules(l, false, ldap, true, false, loop),
      "sends passwords");
    expectRefusal(() -> UiServer.checkStartupRules(l, false, ldap, true, true, loop),
      TraceServerConfig.HTTP_LDAP_PROVIDER_URL_KEY + " must be set");
    l.set(TraceServerConfig.HTTP_LDAP_PROVIDER_URL_KEY, "ldap://ldap.example.com");
    expectRefusal(() -> UiServer.checkStartupRules(l, false, ldap, true, true, loop), "ldaps URL");
    l.setBoolean(TraceServerConfig.HTTP_LDAP_ENABLE_START_TLS_KEY, true);
    expectRefusal(() -> UiServer.checkStartupRules(l, false, ldap, true, true, loop),
      TraceServerConfig.HTTP_LDAP_BASE_DN_KEY);
    l.set(TraceServerConfig.HTTP_LDAP_BIND_DOMAIN_KEY, "EXAMPLE");
    UiServer.checkStartupRules(l, false, ldap, true, true, open);
    l.set(TraceServerConfig.HTTP_LDAP_BASE_DN_KEY, "dc=example,dc=com");
    expectRefusal(() -> UiServer.checkStartupRules(l, false, ldap, true, true, loop),
      "Exactly one of " + TraceServerConfig.HTTP_LDAP_BASE_DN_KEY);
    l.unset(TraceServerConfig.HTTP_LDAP_BIND_DOMAIN_KEY);
    l.set(TraceServerConfig.HTTP_LDAP_PROVIDER_URL_KEY, "LDAPS://ldap.example.com");
    expectRefusal(() -> UiServer.checkStartupRules(l, false, ldap, true, true, loop),
      TraceServerConfig.HTTP_LDAP_ENABLE_START_TLS_KEY + " must be false");
    l.setBoolean(TraceServerConfig.HTTP_LDAP_ENABLE_START_TLS_KEY, false);
    UiServer.checkStartupRules(l, false, ldap, true, true, loop);
  }

  @Test
  public void testHelpers() {
    Configuration conf = new Configuration(false);
    assertEquals(CSRF, UiServer.csrfHeader(conf));
    conf.set(TraceServerConfig.HTTP_CSRF_HEADER_KEY, "X Bad");
    expectRefusal(() -> UiServer.csrfHeader(conf), TraceServerConfig.HTTP_CSRF_HEADER_KEY);

    Configuration h = new Configuration(false);
    assertEquals(TraceServerConfig.DEFAULT_HTTP_HSTS_VALUE, UiServer.hsts(h));
    h.set(TraceServerConfig.HTTP_HSTS_VALUE_KEY, " ");
    assertNull(UiServer.hsts(h));
    h.set(TraceServerConfig.HTTP_HSTS_VALUE_KEY, "max-age=1é");
    expectRefusal(() -> UiServer.hsts(h), TraceServerConfig.HTTP_HSTS_VALUE_KEY);

    Configuration l = new Configuration(false);
    l.set(TraceServerConfig.HTTP_LDAP_PROVIDER_URL_KEY, "ldaps://x");
    l.set(TraceServerConfig.HTTP_LDAP_BIND_DOMAIN_KEY, "EXAMPLE");
    l.set(TraceServerConfig.HTTP_SIGNATURE_SECRET_FILE_KEY, "/etc/secret");
    Map<String, String> params = UiServer.ldapParams(l);
    assertEquals("ldap", params.get("type"));
    assertEquals("ldaps://x", params.get("ldap.providerurl"));
    assertEquals("EXAMPLE", params.get("ldap.binddomain"));
    assertNull(params.get("ldap.basedn"));
    assertEquals("false", params.get("ldap.enablestarttls"));
    assertEquals("/etc/secret", params.get("signature.secret.file"));

    Configuration s = UiServer.serverConf(new Configuration(false), null);
    assertEquals("", s.get(UiServer.HBASE_HSTS_KEY));
    assertEquals("DENY", s.get(UiServer.HBASE_XFRAME_KEY));
    assertEquals("", s.get(UiServer.HBASE_FILTER_INITIALIZERS_KEY));
    assertEquals("false", s.get(UiServer.HBASE_SSL_ENABLED_KEY));
    assertEquals(TraceServerConfig.DEFAULT_HTTP_THREADS_MAX,
      s.getInt(UiServer.HBASE_MAX_THREADS_KEY, 0));
    assertEquals(TraceServerConfig.CONTENT_SECURITY_POLICY, s.get(UiServer.HBASE_CSP_KEY));
    assertEquals("max-age=2",
      UiServer.serverConf(new Configuration(false), "max-age=2").get(UiServer.HBASE_HSTS_KEY));
  }
}
