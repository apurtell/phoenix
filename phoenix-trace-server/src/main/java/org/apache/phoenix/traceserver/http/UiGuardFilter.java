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

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import javax.servlet.Filter;
import javax.servlet.FilterChain;
import javax.servlet.FilterConfig;
import javax.servlet.ServletException;
import javax.servlet.ServletOutputStream;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpServletResponseWrapper;
import org.apache.phoenix.traceserver.TraceServerConfig;
import org.apache.phoenix.traceserver.api.AuditLog;

/**
 * The first filter of every context of the UI listener. It runs before authentication, so it
 * refuses a bad request without any work for the authentication handler.
 * <p>
 * The filter applies an allow-list. Only the index page, the static assets of the UI and the query
 * API reach a handler. Every other path, for example the default servlets and the log and profiler
 * contexts of the HTTP server, gets a plain 404. The filter checks the raw request URI, so an
 * encoded or a path parameter form cannot get around the list.
 * <p>
 * The filter also does these tasks:
 * <ul>
 * <li>In insecure mode, it refuses a request whose Host header names an unknown host with 403. A
 * hostile page thus cannot use DNS rebinding to reach the listener with administrator rights.</li>
 * <li>It permits only GET and HEAD, and POST below {@code /api/}. Other methods, for example
 * OPTIONS and TRACE, get 405. The default descriptor of the web application refuses TRACE with 403
 * before this filter runs. TRACE thus gets 403 in the web application and 405 in other contexts.
 * </li>
 * <li>It refuses a POST without the CSRF header with 400, for every user agent.</li>
 * <li>It sets the security headers and keeps later filters from changing them.</li>
 * <li>It writes error responses as plain text, so the server never shows its error page.</li>
 * <li>It writes an audit entry for a failed authentication and for a refusal.</li>
 * </ul>
 */
final class UiGuardFilter implements Filter {

  static final String API_PREFIX = "/api/";
  static final String REFERRER_POLICY = "no-referrer";
  static final String NO_STORE = "no-store";
  static final String PLAIN_TEXT = "text/plain;charset=utf-8";

  /** The file name of an asset. The last extension must be on the list. */
  private static final String ASSET =
    "/[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+)*\\.(js|css|svg|png|ico|woff2|map)";

  /**
   * The paths that reach a handler. A segment holds only letters, digits, the hyphen and the
   * underscore, so the list refuses dot segments, encoded characters and path parameters. An asset
   * is a file at the root of the web application or below the static context. An asset path thus
   * never reaches another context of the HTTP server.
   */
  private static final Pattern ALLOWED = Pattern.compile(
    "/|/index\\.html|" + ASSET + "|/static(/[A-Za-z0-9_-]+)*" + ASSET + "|/api(/[A-Za-z0-9_-]+)+");

  private static final Pattern PORT = Pattern.compile(":[0-9]{1,5}");
  private static final Pattern IPV4 = Pattern.compile("[0-9]{1,3}(\\.[0-9]{1,3}){3}");
  private static final Pattern IPV6 = Pattern.compile("\\[[0-9a-f:.]+\\]");

  private final String csrfHeader;
  private final String hsts;
  private final AuditLog audit;
  private final Set<String> allowedHosts;

  /**
   * Makes a filter that checks no Host header.
   * @param csrfHeader the request header that every POST must have
   * @param hsts       the Strict-Transport-Security value, or null if the listener has no TLS
   */
  UiGuardFilter(String csrfHeader, String hsts, AuditLog audit) {
    this(csrfHeader, hsts, audit, null);
  }

  /**
   * Makes the filter.
   * @param csrfHeader   the request header that every POST must have
   * @param hsts         the Strict-Transport-Security value, or null if the listener has no TLS
   * @param allowedHosts the lower case host names that the Host header can name, or null if the
   *                     filter checks no Host header. The filter always accepts an IP address
   *                     literal.
   */
  UiGuardFilter(String csrfHeader, String hsts, AuditLog audit, Set<String> allowedHosts) {
    this.csrfHeader = Objects.requireNonNull(csrfHeader, "csrfHeader");
    this.hsts = hsts;
    this.audit = Objects.requireNonNull(audit, "audit");
    this.allowedHosts =
      allowedHosts == null ? null : Collections.unmodifiableSet(new HashSet<>(allowedHosts));
  }

  @Override
  public void init(FilterConfig config) {
    // The filter has no configuration of its own.
  }

  @Override
  public void destroy() {
    // The filter holds no resources.
  }

  /** Returns true if the raw request URI is on the allow-list. */
  static boolean isAllowedPath(String uri) {
    if (uri == null || !ALLOWED.matcher(uri).matches()) {
      return false;
    }
    String lower = uri.toLowerCase(Locale.ROOT);
    return !lower.contains("/web-inf") && !lower.contains("/meta-inf");
  }

  /**
   * Returns the lower case host name of a Host header, without the port and a final dot. Returns
   * null if the header is missing or malformed.
   */
  static String hostName(String header) {
    if (header == null) {
      return null;
    }
    String h = header.trim().toLowerCase(Locale.ROOT);
    String port = "";
    if (h.startsWith("[")) {
      int end = h.indexOf(']');
      if (end < 0) {
        return null;
      }
      port = h.substring(end + 1);
      h = h.substring(0, end + 1);
    } else {
      int colon = h.indexOf(':');
      if (colon >= 0) {
        port = h.substring(colon);
        h = h.substring(0, colon);
      }
      if (h.endsWith(".")) {
        h = h.substring(0, h.length() - 1);
      }
    }
    if (!port.isEmpty() && !PORT.matcher(port).matches()) {
      return null;
    }
    return h.isEmpty() ? null : h;
  }

  /**
   * Returns true if the Host header names a host that the listener accepts. DNS rebinding cannot
   * put an IP address literal in the Host header, so the filter accepts every literal. A host name
   * must be on the list.
   */
  static boolean isAllowedHost(String header, Set<String> allowedHosts) {
    String name = hostName(header);
    if (name == null) {
      return false;
    }
    return IPV4.matcher(name).matches() || IPV6.matcher(name).matches()
      || allowedHosts.contains(name);
  }

  @Override
  public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
    throws IOException, ServletException {
    HttpServletRequest req = (HttpServletRequest) request;
    String uri = req.getRequestURI();
    boolean api = uri != null && uri.startsWith(API_PREFIX);
    GuardedResponse resp = new GuardedResponse((HttpServletResponse) response, api, hsts);
    if (allowedHosts != null && !isAllowedHost(req.getHeader("Host"), allowedHosts)) {
      req.setAttribute(AuditLog.AUDITED_ATTRIBUTE, Boolean.TRUE);
      audit.denied(null, HttpServletResponse.SC_FORBIDDEN, uri, "host not allowed");
      resp.sendError(HttpServletResponse.SC_FORBIDDEN);
      return;
    }
    String method = req.getMethod();
    boolean post = "POST".equals(method);
    if (!"GET".equals(method) && !"HEAD".equals(method) && !(post && api)) {
      resp.setHeader("Allow", api ? "GET, HEAD, POST" : "GET, HEAD");
      resp.sendError(HttpServletResponse.SC_METHOD_NOT_ALLOWED);
      return;
    }
    if (!isAllowedPath(uri)) {
      resp.sendError(HttpServletResponse.SC_NOT_FOUND);
      return;
    }
    if (post && req.getHeader(csrfHeader) == null) {
      resp.sendError(HttpServletResponse.SC_BAD_REQUEST);
      return;
    }
    try {
      chain.doFilter(req, resp);
    } finally {
      auditRefusal(req, resp.getStatus());
    }
  }

  private void auditRefusal(HttpServletRequest req, int status) {
    if (req.getAttribute(AuditLog.AUDITED_ATTRIBUTE) != null) {
      return;
    }
    if (status == HttpServletResponse.SC_UNAUTHORIZED) {
      // A first request without credentials is a normal step of the protocol, so only a request
      // with credentials is a failed authentication.
      if (req.getHeader("Authorization") != null) {
        audit.authenticationFailed(status, req.getRequestURI(), req.getRemoteAddr());
      }
    } else if (status == HttpServletResponse.SC_FORBIDDEN) {
      audit.denied(req.getRemoteUser(), status, req.getRequestURI(), "refused");
    }
  }

  /**
   * A response that owns the security headers. The headers are set once, and later calls of other
   * filters or servlets cannot change or repeat them. An error is a short plain text body.
   */
  static final class GuardedResponse extends HttpServletResponseWrapper {
    private final boolean api;
    private final String hsts;

    GuardedResponse(HttpServletResponse response, boolean api, String hsts) {
      super(response);
      this.api = api;
      this.hsts = hsts;
      applyHeaders();
    }

    private void applyHeaders() {
      HttpServletResponse r = (HttpServletResponse) getResponse();
      r.setHeader("Content-Security-Policy", TraceServerConfig.CONTENT_SECURITY_POLICY);
      r.setHeader("X-Content-Type-Options", "nosniff");
      r.setHeader("X-Frame-Options", "DENY");
      r.setHeader("Referrer-Policy", REFERRER_POLICY);
      if (hsts != null) {
        r.setHeader("Strict-Transport-Security", hsts);
      }
      if (api) {
        r.setHeader("Cache-Control", NO_STORE);
      }
    }

    private boolean owned(String name) {
      if (name == null) {
        return false;
      }
      switch (name.toLowerCase(Locale.ROOT)) {
        case "content-security-policy":
        case "x-content-type-options":
        case "x-frame-options":
        case "referrer-policy":
        case "strict-transport-security":
          return true;
        case "cache-control":
          return api;
        default:
          return false;
      }
    }

    @Override
    public void setHeader(String name, String value) {
      if (!owned(name)) {
        super.setHeader(name, value);
      }
    }

    @Override
    public void addHeader(String name, String value) {
      if (!owned(name)) {
        super.addHeader(name, value);
      }
    }

    @Override
    public void reset() {
      super.reset();
      applyHeaders();
    }

    @Override
    public void sendError(int status) throws IOException {
      writePlainError(status);
    }

    @Override
    public void sendError(int status, String message) throws IOException {
      // The message can hold internal details, so the body has only the fixed text.
      writePlainError(status);
    }

    void writePlainError(int status) throws IOException {
      if (isCommitted()) {
        return;
      }
      resetBuffer();
      setStatus(status);
      setContentType(PLAIN_TEXT);
      byte[] body = (status + " " + reason(status) + "\n").getBytes(StandardCharsets.UTF_8);
      setContentLength(body.length);
      ServletOutputStream out;
      try {
        out = getOutputStream();
      } catch (IllegalStateException e) {
        PrintWriter w = getWriter();
        w.write(status + " " + reason(status) + "\n");
        w.flush();
        return;
      }
      out.write(body);
      out.flush();
    }
  }

  /** Returns the fixed reason text of a status. */
  static String reason(int status) {
    switch (status) {
      case HttpServletResponse.SC_BAD_REQUEST:
        return "Bad request";
      case HttpServletResponse.SC_UNAUTHORIZED:
        return "Unauthorized";
      case HttpServletResponse.SC_FORBIDDEN:
        return "Forbidden";
      case HttpServletResponse.SC_NOT_FOUND:
        return "Not found";
      case HttpServletResponse.SC_METHOD_NOT_ALLOWED:
        return "Method not allowed";
      default:
        return status >= 500 ? "Server error" : "Error";
    }
  }
}
