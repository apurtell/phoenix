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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.ServletOutputStream;
import javax.servlet.WriteListener;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.apache.phoenix.traceserver.TraceServerConfig;
import org.apache.phoenix.traceserver.api.ApiFixtures;
import org.apache.phoenix.traceserver.api.AuditLog;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.Logger;

/** Tests the allow-list, the method and CSRF checks and the headers of the guard filter. */
public class UiGuardFilterTest {

  private static final String CSRF = "X-XSRF-HEADER";
  private static final String HSTS = "max-age=1";

  private Logger audit;
  private UiGuardFilter guard;

  /** The state of one mock exchange. */
  private static final class Exchange {
    final HttpServletRequest req = mock(HttpServletRequest.class);
    final HttpServletResponse resp = mock(HttpServletResponse.class);
    final Map<String, String> headers = new HashMap<>();
    final Map<String, Object> attributes = new HashMap<>();
    final ByteArrayOutputStream body = new ByteArrayOutputStream();
    final StringWriter writer = new StringWriter();
    int status = HttpServletResponse.SC_OK;
    boolean committed;
    boolean noStream;

    Exchange(String method, String uri) throws IOException {
      when(req.getMethod()).thenReturn(method);
      when(req.getRequestURI()).thenReturn(uri);
      when(req.getAttribute(anyString())).thenAnswer(inv -> attributes.get(inv.getArgument(0)));
      doAnswer(inv -> attributes.put(inv.getArgument(0), inv.getArgument(1))).when(req)
        .setAttribute(anyString(), any());
      doAnswer(inv -> headers.put(inv.getArgument(0), inv.getArgument(1))).when(resp)
        .setHeader(anyString(), anyString());
      doAnswer(inv -> headers.put(inv.getArgument(0), inv.getArgument(1))).when(resp)
        .addHeader(anyString(), anyString());
      doAnswer(inv -> status = inv.getArgument(0)).when(resp).setStatus(anyInt());
      when(resp.getStatus()).thenAnswer(inv -> status);
      when(resp.isCommitted()).thenAnswer(inv -> committed);
      doAnswer(inv -> {
        headers.clear();
        return null;
      }).when(resp).reset();
      when(resp.getOutputStream()).thenAnswer(inv -> {
        if (noStream) {
          throw new IllegalStateException("writer in use");
        }
        return new ServletOutputStream() {
          @Override
          public void write(int b) {
            body.write(b);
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
      });
      when(resp.getWriter()).thenReturn(new PrintWriter(writer));
    }

    String text() {
      return new String(body.toByteArray(), StandardCharsets.UTF_8) + writer;
    }
  }

  @Before
  public void setUp() {
    audit = mock(Logger.class);
    guard = new UiGuardFilter(CSRF, HSTS, ApiFixtures.auditLog(audit));
    guard.init(null);
  }

  private Exchange run(String method, String uri, FilterChain chain)
    throws IOException, ServletException {
    Exchange x = new Exchange(method, uri);
    guard.doFilter(x.req, x.resp, chain == null ? mock(FilterChain.class) : chain);
    return x;
  }

  @Test
  public void testAllowList() {
    for (String ok : Arrays.asList("/", "/index.html", "/app.js", "/static/app.js",
      "/static/a/b-c_d.min.css", "/static/font.woff2", "/favicon.ico", "/api/traces",
      "/api/traces/0123abcd/delete", "/api/me")) {
      assertTrue(ok, UiGuardFilter.isAllowedPath(ok));
    }
    for (String bad : Arrays.asList(null, "", "/jmx", "/conf", "/stacks", "/logLevel", "/metrics",
      "/prof", "/logs/", "/logs/x.log", "/api", "/api/", "/api/a/", "/api//a",
      "/index.html;jsessionid=1", "/static/../conf", "/%2e%2e/x.js", "/static/a%2fb.js",
      "/WEB-INF/web.js", "/static/meta-inf/x.css", "/x.html", "/static/", "//app.js", "/api/a.b",
      "/static/.js", "/logs/foo.js", "/prof-output-hbase/x.svg", "/assets/app.css", "/jmx/x.js")) {
      assertFalse(bad, UiGuardFilter.isAllowedPath(bad));
    }
  }

  @Test
  public void testHostNames() {
    assertEquals("localhost", UiGuardFilter.hostName(" LocalHost.:8864 "));
    assertEquals("[::1]", UiGuardFilter.hostName("[::1]:1"));
    assertEquals("[::1]", UiGuardFilter.hostName("[::1]"));
    assertEquals("10.0.0.1", UiGuardFilter.hostName("10.0.0.1"));
    for (String bad : Arrays.asList(null, "", ":80", "[::1", "[::1]x", "a:b", "a:123456")) {
      assertNull(bad, UiGuardFilter.hostName(bad));
    }
    Set<String> hosts = Collections.singleton("localhost");
    for (String ok : Arrays.asList("localhost:8864", "127.0.0.1:8864", "[::1]:8864", "10.1.2.3",
      "[fe80::1]")) {
      assertTrue(ok, UiGuardFilter.isAllowedHost(ok, hosts));
    }
    for (String bad : Arrays.asList(null, "attacker.example:8864", "127.0.0.1.example",
      "localhost.example", "[::1]evil")) {
      assertFalse(bad, UiGuardFilter.isAllowedHost(bad, hosts));
    }
  }

  @Test
  public void testHostCheckInInsecureMode() throws Exception {
    UiGuardFilter insecure = new UiGuardFilter(CSRF, null, ApiFixtures.auditLog(audit),
      Collections.singleton("localhost"));
    FilterChain chain = mock(FilterChain.class);
    Exchange rebound = new Exchange("GET", "/api/traces");
    when(rebound.req.getHeader("Host")).thenReturn("attacker.example:8864");
    insecure.doFilter(rebound.req, rebound.resp, chain);
    assertEquals(403, rebound.status);
    assertEquals("403 Forbidden\n", rebound.text());
    assertEquals(Boolean.TRUE, rebound.attributes.get(AuditLog.AUDITED_ATTRIBUTE));
    verify(audit).warn(anyString(), eq("-"), eq(403), eq("/api/traces"), eq("host not allowed"));
    Exchange missing = new Exchange("GET", "/");
    insecure.doFilter(missing.req, missing.resp, chain);
    assertEquals(403, missing.status);
    verify(chain, never()).doFilter(any(), any());

    Exchange local = new Exchange("GET", "/api/traces");
    when(local.req.getHeader("Host")).thenReturn("localhost:8864");
    insecure.doFilter(local.req, local.resp, chain);
    verify(chain).doFilter(any(), any());
    // A filter without a host list accepts any Host header.
    Exchange any = run("GET", "/", chain);
    assertEquals(200, any.status);
  }

  @Test
  public void testHeadersAndPassThrough() throws Exception {
    FilterChain chain = mock(FilterChain.class);
    Exchange x = run("GET", "/index.html", chain);
    verify(chain).doFilter(any(), any());
    assertEquals(TraceServerConfig.CONTENT_SECURITY_POLICY,
      x.headers.get("Content-Security-Policy"));
    assertEquals("nosniff", x.headers.get("X-Content-Type-Options"));
    assertEquals("DENY", x.headers.get("X-Frame-Options"));
    assertEquals("no-referrer", x.headers.get("Referrer-Policy"));
    assertEquals(HSTS, x.headers.get("Strict-Transport-Security"));
    assertNull(x.headers.get("Cache-Control"));
    verifyNoInteractions(audit);
  }

  @Test
  public void testResponseOwnsTheSecurityHeaders() throws Exception {
    Exchange x = new Exchange("GET", "/api/me");
    UiGuardFilter.GuardedResponse r = new UiGuardFilter.GuardedResponse(x.resp, true, null);
    assertEquals("no-store", x.headers.get("Cache-Control"));
    assertNull(x.headers.get("Strict-Transport-Security"));
    r.setHeader("X-Frame-Options", "SAMEORIGIN");
    r.addHeader("content-security-policy", "default-src *");
    r.setHeader("Cache-Control", "max-age=60");
    r.setHeader("Strict-Transport-Security", "max-age=5");
    r.setHeader("X-Other", "1");
    r.addHeader("X-Added", "2");
    r.setHeader(null, "3");
    assertEquals("DENY", x.headers.get("X-Frame-Options"));
    assertEquals(TraceServerConfig.CONTENT_SECURITY_POLICY,
      x.headers.get("Content-Security-Policy"));
    assertEquals("no-store", x.headers.get("Cache-Control"));
    assertNull(x.headers.get("Strict-Transport-Security"));
    assertEquals("1", x.headers.get("X-Other"));
    assertEquals("2", x.headers.get("X-Added"));
    r.reset();
    assertEquals("DENY", x.headers.get("X-Frame-Options"));
    assertNull(x.headers.get("X-Other"));

    Exchange page = new Exchange("GET", "/");
    UiGuardFilter.GuardedResponse p = new UiGuardFilter.GuardedResponse(page.resp, false, HSTS);
    p.setHeader("Cache-Control", "max-age=60");
    assertEquals("max-age=60", page.headers.get("Cache-Control"));
  }

  @Test
  public void testMethods() throws Exception {
    FilterChain chain = mock(FilterChain.class);
    Exchange trace = run("TRACE", "/", chain);
    assertEquals(405, trace.status);
    assertEquals("GET, HEAD", trace.headers.get("Allow"));
    assertEquals("405 Method not allowed\n", trace.text());
    Exchange options = run("OPTIONS", "/api/me", chain);
    assertEquals(405, options.status);
    assertEquals("GET, HEAD, POST", options.headers.get("Allow"));
    assertEquals(405, run("POST", "/index.html", chain).status);
    assertEquals(405, run("PUT", "/api/me", chain).status);
    assertEquals(405, run("DELETE", "/api/me", chain).status);
    assertEquals(405, run(null, "/", chain).status);
    verify(chain, never()).doFilter(any(), any());
    assertEquals(200, run("HEAD", "/", chain).status);
  }

  @Test
  public void testPathsAndCsrf() throws Exception {
    FilterChain chain = mock(FilterChain.class);
    Exchange jmx = run("GET", "/jmx", chain);
    assertEquals(404, jmx.status);
    assertEquals("404 Not found\n", jmx.text());
    verify(jmx.resp).setContentType("text/plain;charset=utf-8");
    assertEquals(404, run("GET", null, chain).status);
    Exchange noCsrf = run("POST", "/api/traces/x/delete", chain);
    assertEquals(400, noCsrf.status);
    assertEquals("no-store", noCsrf.headers.get("Cache-Control"));
    verify(chain, never()).doFilter(any(), any());
    Exchange withCsrf = new Exchange("POST", "/api/traces/x/delete");
    when(withCsrf.req.getHeader(CSRF)).thenReturn("");
    guard.doFilter(withCsrf.req, withCsrf.resp, chain);
    verify(chain).doFilter(any(), any());
  }

  @Test
  public void testPlainErrors() throws Exception {
    Exchange x = new Exchange("GET", "/");
    UiGuardFilter.GuardedResponse r = new UiGuardFilter.GuardedResponse(x.resp, false, null);
    r.sendError(500, "java.lang.NullPointerException at Secret.java:1");
    assertEquals(500, x.status);
    assertEquals("500 Server error\n", x.text());
    verify(x.resp).setContentType("text/plain;charset=utf-8");
    verify(x.resp).resetBuffer();

    Exchange writer = new Exchange("GET", "/");
    writer.noStream = true;
    new UiGuardFilter.GuardedResponse(writer.resp, false, null).sendError(401);
    assertEquals("401 Unauthorized\n", writer.text());

    Exchange committed = new Exchange("GET", "/");
    committed.committed = true;
    new UiGuardFilter.GuardedResponse(committed.resp, false, null).sendError(403);
    assertEquals("", committed.text());
    assertEquals(200, committed.status);

    assertEquals("Bad request", UiGuardFilter.reason(400));
    assertEquals("Forbidden", UiGuardFilter.reason(403));
    assertEquals("Error", UiGuardFilter.reason(409));
  }

  @Test
  public void testAuditOfRefusals() throws Exception {
    FilterChain unauthorized = (req, resp) -> ((HttpServletResponse) resp).sendError(401);
    run("GET", "/", unauthorized);
    verify(audit, never()).warn(anyString(), any(), any(), any());

    Exchange withCredentials = new Exchange("GET", "/");
    when(withCredentials.req.getHeader("Authorization")).thenReturn("Negotiate abc");
    when(withCredentials.req.getRemoteAddr()).thenReturn("10.0.0.1");
    guard.doFilter(withCredentials.req, withCredentials.resp, unauthorized);
    verify(audit).warn(anyString(), eq(401), eq("/"), eq("10.0.0.1"));

    FilterChain forbidden = (req, resp) -> ((HttpServletResponse) resp).sendError(403);
    Exchange denied = new Exchange("GET", "/api/me");
    when(denied.req.getRemoteUser()).thenReturn("bob");
    guard.doFilter(denied.req, denied.resp, forbidden);
    verify(audit).warn(anyString(), eq("bob"), eq(403), eq("/api/me"), eq("refused"));

    FilterChain logged = (req, resp) -> {
      req.setAttribute(AuditLog.AUDITED_ATTRIBUTE, Boolean.TRUE);
      ((HttpServletResponse) resp).sendError(403);
    };
    Exchange audited = new Exchange("GET", "/api/me");
    when(audited.req.getRemoteUser()).thenReturn("carol");
    guard.doFilter(audited.req, audited.resp, logged);
    verify(audit, never()).warn(anyString(), eq("carol"), any(), any(), any());
    guard.destroy();
  }
}
