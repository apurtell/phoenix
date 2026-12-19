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

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.apache.hadoop.conf.Configuration;
import org.apache.phoenix.traceserver.TraceServerConfig;
import org.apache.phoenix.traceserver.TraceServerConfig.UiAuthentication;
import org.apache.phoenix.traceserver.TraceServerConfig.ViewerScope;
import org.apache.phoenix.traceserver.api.TraceStore.SpanBatch;
import org.apache.phoenix.traceserver.api.TraceStore.TraceKey;
import org.apache.phoenix.traceserver.api.TraceStore.TraceQuery;
import org.apache.phoenix.traceserver.api.TraceStore.TraceSummary;
import org.apache.phoenix.traceserver.model.Clock;
import org.apache.phoenix.traceserver.model.ServerStats;
import org.apache.phoenix.traceserver.model.SpanRecord;
import org.apache.phoenix.traceserver.model.SpanSink;
import org.apache.phoenix.traceserver.model.TraceIds;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The JSON query API below {@code /api}. Reads use GET, and deletions use POST. The servlet
 * validates every path segment and query parameter, and gives each request its own trace store.
 * <p>
 * The authorization filter puts an {@link ApiCaller} on each request. The servlet applies its roles
 * and scope:
 * <ul>
 * <li>An administrator sees all traces, reads the status, and deletes traces and sessions.</li>
 * <li>A viewer with the {@code all} scope sees all traces.</li>
 * <li>A viewer with the {@code own} scope sees only the traces whose root span has the viewer as
 * the Phoenix user. The list query applies the scope in SQL. A direct read checks the owner of the
 * TRACES row first. It answers 404 for a trace of another user, so an id guess shows nothing.</li>
 * <li>The operation and service map views hold only aggregates, so every viewer sees them.</li>
 * </ul>
 * Each response is written as it is produced, with no second copy in memory. Caps bound the size of
 * each result, and the response says when a cap cut it.
 */
public final class ApiServlet extends HttpServlet {
  private static final long serialVersionUID = 1L;
  private static final Logger LOGGER = LoggerFactory.getLogger(ApiServlet.class);

  /** The default number of traces in a list. */
  static final int DEFAULT_LIMIT = 50;
  /** The maximum number of traces in a list. */
  static final int MAX_LIMIT = 500;
  /** The time window of a request without a start, in milliseconds. */
  static final long DEFAULT_WINDOW_MS = 24L * 60 * 60 * 1000;
  /** The largest accepted time in milliseconds since the epoch: a date in the year 2255. */
  static final long MAX_TIME_MS = 9_000_000_000_000L;
  /** The largest accepted duration filter in milliseconds. */
  static final long MAX_DURATION_MS = Long.MAX_VALUE / 1_000_000L;
  /** The maximum number of spans in a trace response. */
  static final int MAX_SPANS = 10_000;
  /** The maximum sum of the document sizes in a trace response. */
  static final long MAX_SPAN_BYTES = 32L * 1024 * 1024;
  /** The maximum number of traces in a session response or a session deletion. */
  static final int MAX_SESSION_TRACES = 1000;
  /** The maximum number of service names. */
  static final int MAX_SERVICES = 1000;
  /** The maximum number of OPS rows that one request reads. */
  static final int MAX_OPS_ROWS = 500_000;
  /** The maximum number of operations in an operations response. */
  static final int MAX_OPS = 5000;
  /** The default number of operations in an operations response. */
  static final int DEFAULT_OPS_LIMIT = 1000;
  /** The maximum number of spans that the service map reads. */
  static final int MAX_SERVICEMAP_SPANS = 200_000;
  /** The maximum number of edges in the service map. */
  static final int MAX_SERVICEMAP_EDGES = 10_000;
  /** The length of one OPS minute in milliseconds. */
  static final long MINUTE_MS = 60_000L;
  private static final long NANOS_PER_MILLI = 1_000_000L;

  static final String JSON_CONTENT_TYPE = "application/json;charset=utf-8";

  private static final String TRACES = "traces";
  private static final String SESSIONS = "sessions";
  private static final String DELETE = "delete";
  private static final String FROM = "from";
  private static final String TO = "to";
  private static final String SERVICE = "service";
  private static final String LIMIT = "limit";
  private static final String SORT = "sort";
  private static final String ERROR = "error";
  private static final String ERRORS = "errors";
  private static final String TRUNCATED = "truncated";
  private static final String SPANS = "spans";
  private static final String TRACE_ID = "traceId";
  private static final String NOT_FOUND = "Not found";

  private final transient TraceStore.Factory stores;
  private final transient Clock clock;
  private final transient ServerStats stats;
  private final transient SpanSink sink;
  private final transient AuditLog audit;
  private final transient Redeleter redeleter;
  private final String csrfHeader;
  private final int retentionSeconds;
  private final transient Set<String> serverServiceNames;
  private final int servicemapMaxTraces;
  private final boolean proxyUsers;
  private final transient RateWindow rates = new RateWindow();

  /**
   * Makes the API on Phoenix connections to the configured JDBC URL.
   * @param sink the span sink that drops late spans of deleted traces, or null if no writer runs
   */
  public ApiServlet(Configuration conf, Clock clock, ServerStats stats, SpanSink sink) {
    this(conf, clock, stats, sink, PhoenixTraceStore.factory(TraceServerConfig.jdbcUrl(conf)),
      new AuditLog());
  }

  ApiServlet(Configuration conf, Clock clock, ServerStats stats, SpanSink sink,
    TraceStore.Factory stores, AuditLog audit) {
    this(conf, clock, stats, sink, stores, audit, new Redeleter(stores, stats));
  }

  ApiServlet(Configuration conf, Clock clock, ServerStats stats, SpanSink sink,
    TraceStore.Factory stores, AuditLog audit, Redeleter redeleter) {
    this.clock = Objects.requireNonNull(clock, "clock");
    this.stats = Objects.requireNonNull(stats, "stats");
    this.sink = sink;
    this.stores = Objects.requireNonNull(stores, "stores");
    this.audit = Objects.requireNonNull(audit, "audit");
    this.redeleter = Objects.requireNonNull(redeleter, "redeleter");
    this.csrfHeader = conf.getTrimmed(TraceServerConfig.HTTP_CSRF_HEADER_KEY,
      TraceServerConfig.DEFAULT_HTTP_CSRF_HEADER);
    this.retentionSeconds = TraceServerConfig.retentionSeconds(conf);
    this.serverServiceNames = TraceServerConfig.serverServiceNames(conf);
    this.servicemapMaxTraces = TraceServerConfig.positiveInt(conf,
      TraceServerConfig.SERVICEMAP_MAX_TRACES_KEY, TraceServerConfig.DEFAULT_SERVICEMAP_MAX_TRACES);
    // The HTTP server adds the proxy user filter only with Kerberos authentication.
    this.proxyUsers = TraceServerConfig.uiAuthentication(conf) == UiAuthentication.KERBEROS
      && TraceServerConfig.strictBoolean(conf, TraceServerConfig.HTTP_SPNEGO_PROXYUSER_ENABLE_KEY,
        TraceServerConfig.DEFAULT_HTTP_SPNEGO_PROXYUSER_ENABLE);
  }

  /**
   * Parses the query string of a request. The parser ignores the impersonation parameter only when
   * the proxy user filter runs. Otherwise the parameter is unknown, so a gateway request does not
   * silently act as the gateway user.
   */
  private QueryParams params(String query, String... allowed) throws ApiException {
    return QueryParams.parse(query, proxyUsers, allowed);
  }

  /**
   * The extra time that the resume window covers before the delay of a second deletion. A restart
   * that takes less time than this margin resumes all second deletions that the stop dropped.
   */
  static final long RESUME_MARGIN_MS = 10 * MINUTE_MS;

  /**
   * Schedules the second deletion again for the recent tombstones of all trace servers. A stop
   * drops the second deletions that wait, so the start of the server calls this method. The window
   * is the delay of a second deletion plus a margin for the restart. A second deletion of a trace
   * that is already gone has no effect. The limit of the redeleter applies. A failure only logs,
   * because the rows of a deleted trace still expire.
   * @return the number of traces that got a second deletion
   */
  public int resumeSecondDeletions() {
    long afterNs =
      clock.currentTimeNanos() - (Redeleter.DELAY_MS + RESUME_MARGIN_MS) * NANOS_PER_MILLI;
    List<byte[]> traceIds;
    try (TraceStore store = stores.open()) {
      traceIds = store.recentTombstones(afterNs, Redeleter.MAX_PENDING_TRACES);
    } catch (SQLException | RuntimeException e) {
      LOGGER.warn("The recent tombstones could not be read, so they get no new second deletion: {}",
        e.toString());
      LOGGER.debug("The trace store error", e);
      return 0;
    }
    if (traceIds.size() >= Redeleter.MAX_PENDING_TRACES) {
      LOGGER.warn(
        "More than {} recent tombstones exist. The older ones get no new second deletion.",
        Redeleter.MAX_PENDING_TRACES);
    }
    int scheduled = redeleter.schedule(traceIds);
    LOGGER.info("{} recent deleted traces get a second deletion after the start", scheduled);
    return scheduled;
  }

  /** Stops the second deletions when the HTTP server stops. */
  @Override
  public void destroy() {
    redeleter.close();
    super.destroy();
  }

  @Override
  protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
    handle(req, resp, false);
  }

  @Override
  protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
    handle(req, resp, true);
  }

  private void handle(HttpServletRequest req, HttpServletResponse resp, boolean post)
    throws IOException {
    String path = req.getRequestURI();
    Object attribute = req.getAttribute(ApiCaller.ATTRIBUTE);
    if (!(attribute instanceof ApiCaller)) {
      req.setAttribute(AuditLog.AUDITED_ATTRIBUTE, Boolean.TRUE);
      audit.denied(req.getRemoteUser(), HttpServletResponse.SC_FORBIDDEN, path, "no caller");
      writeError(resp, HttpServletResponse.SC_FORBIDDEN, "Forbidden");
      return;
    }
    ApiCaller caller = (ApiCaller) attribute;
    resp.setHeader("Cache-Control", "no-store");
    try {
      route(caller, segments(req.getPathInfo()), req.getQueryString(), path, post, resp);
    } catch (ApiException e) {
      if (e.getStatus() == HttpServletResponse.SC_FORBIDDEN) {
        // Every refusal of the API is in the audit log already.
        req.setAttribute(AuditLog.AUDITED_ATTRIBUTE, Boolean.TRUE);
      }
      writeError(resp, e.getStatus(), e.getMessage());
    } catch (SQLException e) {
      LOGGER.warn("A query API request failed in the trace store: {}", e.toString());
      LOGGER.debug("The trace store error", e);
      writeError(resp, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
        "The trace store is not available");
    } catch (RuntimeException e) {
      LOGGER.error("A query API request failed", e);
      writeError(resp, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "Internal error");
    }
  }

  /** Splits the path below {@code /api} into its segments. */
  static List<String> segments(String pathInfo) {
    if (pathInfo == null || pathInfo.length() < 2) {
      return Collections.emptyList();
    }
    List<String> result = new ArrayList<>();
    for (String s : pathInfo.substring(1).split("/", -1)) {
      result.add(s);
    }
    return result;
  }

  private void route(ApiCaller caller, List<String> seg, String query, String path, boolean post,
    HttpServletResponse resp) throws ApiException, SQLException, IOException {
    int n = seg.size();
    String first = n == 0 ? "" : seg.get(0);
    if (n == 3 && DELETE.equals(seg.get(2)) && (TRACES.equals(first) || SESSIONS.equals(first))) {
      requireMethod(post, true, resp);
      requireAdmin(caller, path);
      params(query);
      if (TRACES.equals(first)) {
        deleteTrace(caller, parseTraceId(seg.get(1)), resp);
      } else {
        deleteSession(caller, parseSessionId(seg.get(1)), resp);
      }
      return;
    }
    if (n == 2 && TRACES.equals(first)) {
      requireMethod(post, false, resp);
      params(query);
      getTrace(caller, parseTraceId(seg.get(1)), path, resp);
      return;
    }
    if (n == 2 && SESSIONS.equals(first)) {
      requireMethod(post, false, resp);
      params(query);
      getSession(caller, parseSessionId(seg.get(1)), path, resp);
      return;
    }
    if (n != 1) {
      throw new ApiException(HttpServletResponse.SC_NOT_FOUND, NOT_FOUND);
    }
    switch (first) {
      case TRACES:
        requireMethod(post, false, resp);
        listTraces(caller, params(query, FROM, TO, SERVICE, "op", "user", "tenant", ERROR,
          "minDurationMs", "maxDurationMs", LIMIT, SORT, "cursor"), path, resp);
        break;
      case "services":
        requireMethod(post, false, resp);
        services(caller, params(query, FROM, TO), path, resp);
        break;
      case "ops":
        requireMethod(post, false, resp);
        ops(caller, params(query, FROM, TO, SERVICE, SORT, LIMIT), path, resp);
        break;
      case "servicemap":
        requireMethod(post, false, resp);
        serviceMap(caller, params(query, FROM, TO), path, resp);
        break;
      case "status":
        requireMethod(post, false, resp);
        requireAdmin(caller, path);
        params(query);
        status(caller, path, resp);
        break;
      case "me":
        requireMethod(post, false, resp);
        params(query);
        me(caller, resp);
        break;
      default:
        throw new ApiException(HttpServletResponse.SC_NOT_FOUND, NOT_FOUND);
    }
  }

  private static void requireMethod(boolean post, boolean wantPost, HttpServletResponse resp)
    throws ApiException {
    if (post != wantPost) {
      resp.setHeader("Allow", wantPost ? "POST" : "GET, HEAD");
      throw new ApiException(HttpServletResponse.SC_METHOD_NOT_ALLOWED, "Method not allowed");
    }
  }

  private void requireAdmin(ApiCaller caller, String path) throws ApiException {
    if (!caller.isAdmin()) {
      audit.denied(caller.getUser(), HttpServletResponse.SC_FORBIDDEN, path, "not an admin");
      throw new ApiException(HttpServletResponse.SC_FORBIDDEN, "Forbidden");
    }
  }

  static byte[] parseTraceId(String hex) throws ApiException {
    try {
      byte[] id = TraceIds.parseTraceId(hex);
      if (TraceIds.isValidTraceId(id)) {
        return id;
      }
    } catch (IllegalArgumentException e) {
      // Fall through to the error below.
    }
    throw QueryParams.badRequest("The trace id must be 32 hexadecimal digits and not all zero");
  }

  static long parseSessionId(String text) throws ApiException {
    long id;
    try {
      id = text.length() <= 20 && !text.startsWith("+") ? Long.parseLong(text) : 0;
    } catch (NumberFormatException e) {
      id = 0;
    }
    if (id == 0) {
      throw QueryParams.badRequest("The session id must be a nonzero 64-bit integer");
    }
    return id;
  }

  /** The validated time range of a request, in milliseconds since the epoch. */
  private static final class Window {
    final long fromMs;
    final long toMs;

    Window(long fromMs, long toMs) {
      this.fromMs = fromMs;
      this.toMs = toMs;
    }

    long fromNs() {
      return fromMs * NANOS_PER_MILLI;
    }

    long toNs() {
      return toMs * NANOS_PER_MILLI;
    }
  }

  private Window window(QueryParams p) throws ApiException {
    long now = Math.min(Math.max(0, clock.currentTimeMillis()), MAX_TIME_MS);
    long to = p.longValue(TO, 1, MAX_TIME_MS, now);
    long from = p.longValue(FROM, 0, MAX_TIME_MS, Math.max(0, to - DEFAULT_WINDOW_MS));
    if (from >= to) {
      throw QueryParams.badRequest("The start of the time range must be before its end");
    }
    return new Window(from, to);
  }

  /**
   * Returns the OPS key of the minute that holds a time. The OPS table keys each row by the start
   * of its minute in milliseconds since the epoch. Only this method knows the key unit.
   */
  static long opsMinute(long timeMs) {
    return Math.floorDiv(timeMs, MINUTE_MS) * MINUTE_MS;
  }

  private void listTraces(ApiCaller caller, QueryParams p, String path, HttpServletResponse resp)
    throws ApiException, SQLException, IOException {
    Window w = window(p);
    TraceQuery q = new TraceQuery();
    q.fromNs = w.fromNs();
    q.toNs = w.toNs();
    q.service = p.text(SERVICE);
    q.rootName = p.text("op");
    q.tenant = p.text("tenant");
    q.errorOnly = p.booleanValue(ERROR, false);
    q.minDurationNs = durationNs(p, "minDurationMs");
    q.maxDurationNs = durationNs(p, "maxDurationMs");
    q.limit = p.intValue(LIMIT, 1, MAX_LIMIT, DEFAULT_LIMIT);
    q.sort = "duration".equals(p.choice(SORT, "start", "start", "duration"))
      ? TraceStore.Sort.DURATION
      : TraceStore.Sort.START;
    String cursor = p.text("cursor");
    if (cursor != null) {
      if (q.sort != TraceStore.Sort.START) {
        throw QueryParams.badRequest("A cursor needs the start sort order");
      }
      parseCursor(cursor, q);
    }
    String scopeUser = caller.scopeUser();
    String user = p.text("user");
    List<TraceSummary> traces;
    if (scopeUser != null && user != null && !user.equals(scopeUser)) {
      // A viewer with the own scope asks for another user: the answer is empty.
      traces = Collections.emptyList();
    } else {
      q.user = scopeUser != null ? scopeUser : user;
      try (TraceStore store = stores.open()) {
        traces = store.listTraces(q);
      }
    }
    audit.read(caller.getUser(), path);
    JsonWriter json = startJson(resp, HttpServletResponse.SC_OK);
    json.beginObject();
    json.name(FROM).value(w.fromMs).name(TO).value(w.toMs);
    json.name(TRACES).beginArray();
    for (TraceSummary t : traces) {
      writeSummary(json, t);
    }
    json.endArray();
    json.name("nextCursor");
    if (q.sort == TraceStore.Sort.START && traces.size() == q.limit) {
      TraceSummary last = traces.get(traces.size() - 1);
      json.value(last.startNs + "." + TraceIds.toHex(last.traceId));
    } else {
      json.nullValue();
    }
    json.endObject();
    json.flush();
  }

  /** Returns a duration filter in nanoseconds, or null if the parameter is missing or empty. */
  private static Long durationNs(QueryParams p, String name) throws ApiException {
    if (p.text(name) == null) {
      return null;
    }
    return p.longValue(name, 0, MAX_DURATION_MS, 0) * NANOS_PER_MILLI;
  }

  /** Parses a list cursor of the form {@code <startNs>.<trace id hex>}. */
  static void parseCursor(String cursor, TraceQuery q) throws ApiException {
    int dot = cursor.indexOf('.');
    if (dot > 0) {
      try {
        long start = Long.parseLong(cursor.substring(0, dot));
        byte[] id = TraceIds.parseTraceId(cursor.substring(dot + 1));
        q.cursorStartNs = start;
        q.cursorTraceId = id;
        return;
      } catch (IllegalArgumentException e) {
        // Fall through to the error below.
      }
    }
    throw QueryParams.badRequest("The cursor is malformed");
  }

  private static void writeSummary(JsonWriter json, TraceSummary t) throws IOException {
    json.beginObject();
    json.name(TRACE_ID).value(TraceIds.toHex(t.traceId));
    json.name("startNs").value(t.startNs);
    json.name(SERVICE).value(t.service);
    json.name("rootName").value(t.rootName);
    json.name("durationNs").value(t.durationNs);
    json.name(ERROR).value(t.error);
    json.name("user").value(t.phoenixUser);
    json.name("tenant").value(t.tenantId);
    json.name("sessionId").value(t.sessionId);
    json.endObject();
  }

  private void getTrace(ApiCaller caller, byte[] traceId, String path, HttpServletResponse resp)
    throws ApiException, SQLException, IOException {
    List<TraceKey> keys;
    SpanBatch batch;
    try (TraceStore store = stores.open()) {
      keys = store.findTrace(traceId);
      String scopeUser = caller.scopeUser();
      if (scopeUser != null && !ownsAll(keys, scopeUser)) {
        if (!keys.isEmpty()) {
          audit.denied(caller.getUser(), HttpServletResponse.SC_NOT_FOUND, path,
            "trace outside the viewer scope");
        }
        throw new ApiException(HttpServletResponse.SC_NOT_FOUND, NOT_FOUND);
      }
      batch = store.readSpans(traceId, MAX_SPANS, MAX_SPAN_BYTES);
    }
    if (keys.isEmpty() && batch.spans.isEmpty()) {
      throw new ApiException(HttpServletResponse.SC_NOT_FOUND, NOT_FOUND);
    }
    audit.read(caller.getUser(), path);
    TraceLayout layout = TraceLayout.compute(batch.spans);
    boolean incomplete = keys.isEmpty() || layout.orphans() > 0 || layout.roots() == 0;

    JsonWriter json = startJson(resp, HttpServletResponse.SC_OK);
    json.beginObject();
    json.name(TRACE_ID).value(TraceIds.toHex(traceId));
    json.name("user").value(keys.isEmpty() ? null : keys.get(0).phoenixUser);
    json.name("startNs").value(layout.startNs());
    json.name("endNs").value(layout.endNs());
    json.name("durationNs").value(TraceLayout.subtract(layout.endNs(), layout.startNs()));
    json.name("spanCount").number(batch.spans.size());
    json.name(TRUNCATED).value(batch.truncated);
    json.name("unreadableSpans").number(batch.unreadable);
    json.name("incomplete").value(incomplete);
    json.name("summaryRow").value(!keys.isEmpty());
    json.name("syntheticRoot").value(layout.hasSyntheticRoot());
    json.name("roots").number(layout.roots());
    json.name("orphans").number(layout.orphans());
    json.name("services").beginArray();
    for (Map.Entry<String, TraceLayout.ServiceTime> e : layout.services().entrySet()) {
      json.beginObject().name(SERVICE).value(e.getKey()).name("criticalNs")
        .value(e.getValue().criticalNs).name("selfNs").value(e.getValue().selfNs).name(SPANS)
        .number(e.getValue().spans).name(ERRORS).number(e.getValue().errors).endObject();
    }
    json.endArray();
    json.name(SPANS).beginArray();
    for (TraceLayout.Node node : layout.displayOrder()) {
      writeSpan(json, layout, node);
    }
    json.endArray();
    json.endObject();
    json.flush();
  }

  private static boolean ownsAll(List<TraceKey> keys, String user) {
    if (keys.isEmpty()) {
      return false;
    }
    for (TraceKey k : keys) {
      if (!user.equals(k.phoenixUser)) {
        return false;
      }
    }
    return true;
  }

  private static void writeSpan(JsonWriter json, TraceLayout layout, TraceLayout.Node node)
    throws IOException {
    SpanRecord s = node.span;
    json.beginObject();
    json.name("spanId").value(TraceIds.toHex(s.getSpanId()));
    json.name("parentId")
      .value(s.getParentSpanId() == null ? null : TraceIds.toHex(s.getParentSpanId()));
    json.name(SERVICE).value(s.getService());
    json.name("name").value(s.getName());
    json.name("kind").number(s.getKind());
    json.name("startNs").value(s.getStartNs());
    json.name("durationNs").value(s.getDurationNs());
    json.name("status").number(s.getStatus());
    json.name("statusMessage").value(s.getStatusMessage());
    json.name(ERROR).value(s.isError());
    json.name("ingestPrincipal").value(s.getIngestPrincipal());
    json.name("depth").number(node.depth);
    json.name("offsetNs").value(TraceLayout.subtract(node.visualStartNs, layout.startNs()));
    json.name("left").number(layout.left(node));
    json.name("width").number(layout.width(node));
    json.name("clockSkew").value(node.isSkewed());
    json.name("skewNs").value(node.skewNs);
    json.name("orphan").value(node.orphan);
    json.name("critical").value(node.critical);
    // The end of the critical part is an offset from the trace start, like the bar start.
    Long criticalEnd =
      node.critical ? TraceLayout.subtract(node.criticalEndNs, layout.startNs()) : null;
    json.name("criticalEndNs").value(criticalEnd);
    json.name("selfNs").value(node.selfNs);
    json.name("attributes");
    boolean ok = BsonJson.write(json, s.getAttributes());
    json.name("resource");
    ok &= BsonJson.write(json, s.getResource());
    json.name("events");
    ok &= BsonJson.write(json, s.getEvents());
    json.name("corrupt").value(!ok);
    json.endObject();
  }

  private void getSession(ApiCaller caller, long sessionId, String path, HttpServletResponse resp)
    throws ApiException, SQLException, IOException {
    List<TraceSummary> traces;
    try (TraceStore store = stores.open()) {
      traces = store.sessionTraces(sessionId, caller.scopeUser(), MAX_SESSION_TRACES + 1);
    }
    if (traces.isEmpty()) {
      throw new ApiException(HttpServletResponse.SC_NOT_FOUND, NOT_FOUND);
    }
    boolean truncated = traces.size() > MAX_SESSION_TRACES;
    audit.read(caller.getUser(), path);
    JsonWriter json = startJson(resp, HttpServletResponse.SC_OK);
    json.beginObject();
    json.name("sessionId").value(sessionId);
    json.name(TRUNCATED).value(truncated);
    json.name(TRACES).beginArray();
    for (TraceSummary t : truncated ? traces.subList(0, MAX_SESSION_TRACES) : traces) {
      writeSummary(json, t);
    }
    json.endArray();
    json.endObject();
    json.flush();
  }

  private void services(ApiCaller caller, QueryParams p, String path, HttpServletResponse resp)
    throws ApiException, SQLException, IOException {
    Window w = window(p);
    List<String> names;
    try (TraceStore store = stores.open()) {
      names = store.services(opsMinute(w.fromMs), opsMinute(w.toMs - 1), MAX_SERVICES + 1);
    }
    boolean truncated = names.size() > MAX_SERVICES;
    audit.read(caller.getUser(), path);
    JsonWriter json = startJson(resp, HttpServletResponse.SC_OK);
    json.beginObject();
    json.name(FROM).value(w.fromMs).name(TO).value(w.toMs);
    json.name(TRUNCATED).value(truncated);
    json.name("services").beginArray();
    for (String name : truncated ? names.subList(0, MAX_SERVICES) : names) {
      json.value(name);
    }
    json.endArray();
    json.endObject();
    json.flush();
  }

  private void ops(ApiCaller caller, QueryParams p, String path, HttpServletResponse resp)
    throws ApiException, SQLException, IOException {
    Window w = window(p);
    String service = p.text(SERVICE);
    OpsSummary.Sort sort = OpsSummary.Sort
      .valueOf(p.choice(SORT, "count", "count", ERRORS, "p99", "name").toUpperCase(Locale.ROOT));
    int limit = p.intValue(LIMIT, 1, MAX_OPS, DEFAULT_OPS_LIMIT);
    OpsSummary summary = new OpsSummary(MAX_OPS_ROWS, MAX_OPS);
    try (TraceStore store = stores.open()) {
      store.scanOps(opsMinute(w.fromMs), opsMinute(w.toMs - 1), service, summary);
    }
    List<OpsSummary.Op> result = summary.sorted(sort, limit);
    audit.read(caller.getUser(), path);
    JsonWriter json = startJson(resp, HttpServletResponse.SC_OK);
    json.beginObject();
    json.name(FROM).value(w.fromMs).name(TO).value(w.toMs);
    json.name(TRUNCATED).value(summary.isTruncated());
    json.name("badHistograms").number(summary.badHistograms());
    json.name("ops").beginArray();
    for (OpsSummary.Op op : result) {
      json.beginObject();
      json.name(SERVICE).value(op.service);
      json.name("name").value(op.name);
      json.name("count").value(op.count);
      json.name(ERRORS).value(op.errors);
      // The percentiles are null when the merged histogram has no samples.
      json.name("p50Ns").value(op.p50());
      json.name("p95Ns").value(op.p95());
      json.name("p99Ns").value(op.p99());
      json.endObject();
    }
    json.endArray();
    json.endObject();
    json.flush();
  }

  private void serviceMap(ApiCaller caller, QueryParams p, String path, HttpServletResponse resp)
    throws ApiException, SQLException, IOException {
    Window w = window(p);
    List<byte[]> ids;
    List<TraceStore.SpanLink> links;
    try (TraceStore store = stores.open()) {
      ids = store.recentTraceIds(w.fromNs(), w.toNs(), servicemapMaxTraces);
      links =
        ids.isEmpty() ? Collections.emptyList() : store.spanLinks(ids, MAX_SERVICEMAP_SPANS + 1);
    }
    boolean truncated = links.size() > MAX_SERVICEMAP_SPANS;
    ServiceMap map = ServiceMap.build(truncated ? links.subList(0, MAX_SERVICEMAP_SPANS) : links,
      MAX_SERVICEMAP_EDGES);
    audit.read(caller.getUser(), path);
    JsonWriter json = startJson(resp, HttpServletResponse.SC_OK);
    json.beginObject();
    json.name(FROM).value(w.fromMs).name(TO).value(w.toMs);
    json.name("approximate").value(true);
    json.name("sampleTraces").number(ids.size());
    json.name("maxTraces").number(servicemapMaxTraces);
    json.name(TRUNCATED).value(truncated || map.isTruncated());
    json.name("services").beginArray();
    for (ServiceMap.Service s : map.services()) {
      json.beginObject().name(SERVICE).value(s.name).name(SPANS).value(s.spans).name(ERRORS)
        .value(s.errors).endObject();
    }
    json.endArray();
    json.name("edges").beginArray();
    for (ServiceMap.Edge e : map.edges()) {
      json.beginObject().name(FROM).value(e.from).name(TO).value(e.to).name("calls").value(e.calls)
        .name(ERRORS).value(e.errors).endObject();
    }
    json.endArray();
    json.endObject();
    json.flush();
  }

  private void status(ApiCaller caller, String path, HttpServletResponse resp) throws IOException {
    ServerStats.Snapshot now = stats.snapshot();
    ServerStats.Snapshot base = rates.update(now);
    long baseTime = base == null ? now.getStartMillis() : base.getTimeMillis();
    long elapsed = now.getTimeMillis() - baseTime;
    audit.read(caller.getUser(), path);
    JsonWriter json = startJson(resp, HttpServletResponse.SC_OK);
    json.beginObject();
    json.name("timeMillis").value(now.getTimeMillis());
    json.name("startMillis").value(now.getStartMillis());
    json.name("rateWindowMs").value(elapsed);
    json.name("retentionSeconds").number(retentionSeconds);
    json.name("serverServiceNames").beginArray();
    for (String name : serverServiceNames) {
      json.value(name);
    }
    json.endArray();
    json.name("queueDepth").value(now.getQueueDepth());
    json.name("batches").value(now.getBatches());
    json.name("spansWritten").value(now.getSpansWritten());
    json.name("spansWrittenPerSecond").number(RateWindow.perSecond(now.getSpansWritten(),
      base == null ? 0 : base.getSpansWritten(), elapsed));
    json.name("lastBatchNanos").value(now.getLastBatchNanos());
    json.name("maxBatchNanos").value(now.getMaxBatchNanos());
    json.name("writerErrors").value(now.getWriterErrors());
    json.name("spansLost").value(now.getSpansLost());
    json.name("spansTombstoned").value(now.getSpansTombstoned());
    json.name("tokenReloads").value(now.getTokenReloads());
    json.name("tokenReloadFailures").value(now.getTokenReloadFailures());
    json.name("redeletesDropped").value(now.getRedeletesDropped());
    json.name("redeleteFailures").value(now.getRedeleteFailures());
    json.name("totals").beginObject();
    for (ServerStats.Counter c : ServerStats.Counter.values()) {
      json.name(counterName(c)).value(now.total(c));
    }
    json.endObject();
    json.name("perSecond").beginObject();
    for (ServerStats.Counter c : ServerStats.Counter.values()) {
      json.name(counterName(c))
        .number(RateWindow.perSecond(now.total(c), base == null ? 0 : base.total(c), elapsed));
    }
    json.endObject();
    json.name("identities").beginArray();
    for (Map.Entry<String, ServerStats.IdentityCounts> e : now.getIdentities().entrySet()) {
      ServerStats.IdentityCounts before =
        base == null ? null : base.getIdentities().get(e.getKey());
      json.beginObject();
      json.name("identity").value(e.getKey());
      json.name("totals").beginObject();
      for (ServerStats.Counter c : ServerStats.Counter.values()) {
        json.name(counterName(c)).value(e.getValue().get(c));
      }
      json.endObject();
      json.name("perSecond").beginObject();
      for (ServerStats.Counter c : ServerStats.Counter.values()) {
        json.name(counterName(c)).number(
          RateWindow.perSecond(e.getValue().get(c), before == null ? 0 : before.get(c), elapsed));
      }
      json.endObject();
      json.endObject();
    }
    json.endArray();
    json.endObject();
    json.flush();
  }

  /** Returns the JSON name of a counter: the lower case name of the constant. */
  static String counterName(ServerStats.Counter c) {
    return c.name().toLowerCase(Locale.ROOT);
  }

  private void me(ApiCaller caller, HttpServletResponse resp) throws IOException {
    JsonWriter json = startJson(resp, HttpServletResponse.SC_OK);
    json.beginObject();
    json.name("user").value(caller.getUser());
    json.name("admin").value(caller.isAdmin());
    json.name("roles").beginArray();
    if (caller.isAdmin()) {
      json.value("admin");
    }
    json.value("viewer");
    json.endArray();
    json.name("scope").value(caller.effectiveScope() == ViewerScope.ALL ? "all" : "own");
    json.name("csrfHeader").value(csrfHeader);
    json.name("insecure").value(caller.isInsecure());
    json.endObject();
    json.flush();
  }

  /** The counts of one deletion. */
  private static final class Deletion {
    long traces;
    long spans;
  }

  /**
   * Deletes one trace. The tombstone comes first and the writer learns of it next, so late spans
   * stop before the rows go. The lookup of the TRACES rows comes after that, so it also finds a row
   * that the writer added before the tombstone. A deletion that finds no rows still leaves the
   * tombstone, so a retry is safe. Each trace with a tombstone also gets a second deletion later,
   * for the spans of other trace servers.
   */
  private void deleteOne(TraceStore store, byte[] traceId, String user, Deletion counts,
    List<byte[]> tombstoned) throws SQLException {
    store.writeTombstone(traceId, user, clock.currentTimeNanos());
    tombstoned.add(traceId);
    if (sink != null) {
      sink.markDeleted(traceId);
    }
    deleteRows(store, traceId, counts);
  }

  /** Deletes the stored rows of a trace that has a tombstone and a writer mark. */
  private static void deleteRows(TraceStore store, byte[] traceId, Deletion counts)
    throws SQLException {
    List<TraceKey> keys = store.findTrace(traceId);
    counts.spans += store.deleteSpans(traceId);
    for (TraceKey k : keys) {
      counts.traces += store.deleteTraceRow(k);
    }
  }

  /**
   * Writes the audit record of a deletion. A failed deletion can change rows before the failure, so
   * it also gets a record with the counts that it reached.
   */
  private void auditDeletion(ApiCaller caller, String kind, String target, Deletion counts,
    boolean done) {
    if (done) {
      audit.deleted(caller.getUser(), kind, target, counts.traces, counts.spans);
    } else {
      audit.deleteFailed(caller.getUser(), kind, target, counts.traces, counts.spans);
    }
  }

  private void deleteTrace(ApiCaller caller, byte[] traceId, HttpServletResponse resp)
    throws SQLException, IOException {
    Deletion counts = new Deletion();
    String hex = TraceIds.toHex(traceId);
    List<byte[]> tombstoned = new ArrayList<>(1);
    boolean done = false;
    try (TraceStore store = stores.open()) {
      deleteOne(store, traceId, caller.getUser(), counts, tombstoned);
      done = true;
    } finally {
      auditDeletion(caller, "trace", hex, counts, done);
      redeleter.schedule(tombstoned);
    }
    JsonWriter json = startJson(resp, HttpServletResponse.SC_OK);
    json.beginObject();
    json.name(TRACE_ID).value(hex);
    json.name("deletedTraces").value(counts.traces);
    json.name("deletedSpans").value(counts.spans);
    json.endObject();
    json.flush();
  }

  private void deleteSession(ApiCaller caller, long sessionId, HttpServletResponse resp)
    throws SQLException, IOException {
    Deletion counts = new Deletion();
    List<byte[]> tombstoned = new ArrayList<>();
    boolean truncated;
    boolean done = false;
    try (TraceStore store = stores.open()) {
      List<TraceSummary> traces = store.sessionTraces(sessionId, null, MAX_SESSION_TRACES + 1);
      truncated = traces.size() > MAX_SESSION_TRACES;
      Set<ByteBuffer> seen = new LinkedHashSet<>();
      // All tombstones come first, so one writer mark covers the session and the deletion waits
      // at most once for the batch in flight. The order of a single deletion holds for each trace.
      for (TraceSummary t : truncated ? traces.subList(0, MAX_SESSION_TRACES) : traces) {
        if (seen.add(ByteBuffer.wrap(t.traceId))) {
          store.writeTombstone(t.traceId, caller.getUser(), clock.currentTimeNanos());
          tombstoned.add(t.traceId);
        }
      }
      if (sink != null && !tombstoned.isEmpty()) {
        sink.markDeleted(tombstoned);
      }
      for (byte[] traceId : tombstoned) {
        deleteRows(store, traceId, counts);
      }
      done = true;
    } finally {
      auditDeletion(caller, "session", Long.toString(sessionId), counts, done);
      redeleter.schedule(tombstoned);
    }
    JsonWriter json = startJson(resp, HttpServletResponse.SC_OK);
    json.beginObject();
    json.name("sessionId").value(sessionId);
    json.name("deletedTraces").value(counts.traces);
    json.name("deletedSpans").value(counts.spans);
    json.name(TRUNCATED).value(truncated);
    json.endObject();
    json.flush();
  }

  private static JsonWriter startJson(HttpServletResponse resp, int status) throws IOException {
    resp.setStatus(status);
    resp.setContentType(JSON_CONTENT_TYPE);
    return new JsonWriter(
      new BufferedWriter(new OutputStreamWriter(resp.getOutputStream(), StandardCharsets.UTF_8)));
  }

  /** Writes an error response. The message is a fixed text of the API. */
  static void writeError(HttpServletResponse resp, int status, String message) throws IOException {
    if (resp.isCommitted()) {
      return;
    }
    resp.resetBuffer();
    resp.setHeader("Cache-Control", "no-store");
    JsonWriter json = startJson(resp, status);
    json.beginObject().name(ERROR).value(message).name("status").number(status).endObject();
    json.flush();
  }
}
