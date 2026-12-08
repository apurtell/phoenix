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
package org.apache.phoenix.trace;

import static org.apache.phoenix.util.TestUtil.TEST_PROPERTIES;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.Predicate;
import org.apache.phoenix.end2end.NeedsOwnMiniClusterTest;
import org.apache.phoenix.jdbc.PhoenixConnection;
import org.apache.phoenix.query.BaseTest;
import org.apache.phoenix.query.QueryServices;
import org.apache.phoenix.util.EnvironmentEdgeManager;
import org.apache.phoenix.util.PhoenixRuntime;
import org.apache.phoenix.util.PropertiesUtil;
import org.apache.phoenix.util.ReadOnlyProps;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Tests the statement traces of Phoenix with an OpenTelemetry SDK installed in the JVM of the
 * mini-cluster.
 * <p>
 * The client and the region servers share one global SDK in this JVM. Its sampler acts like the
 * planned {@code phoenix} sampler at a baseline ratio of 0.0. It samples a root span only when the
 * span asks for a trace. Every other span follows its parent. Background HBase work thus makes no
 * spans. Only the statements of a TRACE ON session make traces. The test methods share the SDK and
 * the cluster, so each method finds its own traces by their TRACE ON session id.
 */
@Category(NeedsOwnMiniClusterTest.class)
public class PhoenixTracingSdkIT extends BaseTest {

  private static final Logger LOGGER = LoggerFactory.getLogger(PhoenixTracingSdkIT.class);

  private static final long WAIT_MILLIS = 30000;
  private static final long QUIET_MILLIS = 2000;

  private static InMemoryTracingSdk sdk;

  @BeforeClass
  public static synchronized void doSetup() throws Exception {
    // HBase reads the global SDK as the cluster starts, so the SDK goes in first.
    sdk = InMemoryTracingSdk.install();
    setUpTestDriver(ReadOnlyProps.EMPTY_PROPS);
  }

  @AfterClass
  public static synchronized void doTeardown() throws Exception {
    try {
      tearDownMiniCluster(0);
    } finally {
      if (sdk != null) {
        sdk.close();
      }
    }
  }

  private static Connection connect(String... keyValues) throws SQLException {
    return connectTo(getUrl(), keyValues);
  }

  private static Connection connectTo(String url, String... keyValues) throws SQLException {
    Properties props = PropertiesUtil.deepCopy(TEST_PROPERTIES);
    for (int i = 0; i < keyValues.length; i += 2) {
      props.setProperty(keyValues[i], keyValues[i + 1]);
    }
    return DriverManager.getConnection(url, props);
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

  /** Create a table in its own schema, so the spans must carry the full logical name. */
  private static String createTable() throws SQLException {
    String table = "S" + generateUniqueName() + "." + generateUniqueName();
    try (Connection conn = connect(); Statement stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE " + table + " (K VARCHAR PRIMARY KEY, V VARCHAR)");
    }
    return table;
  }

  private static boolean isRoot(SpanData span) {
    return !span.getParentSpanContext().isValid();
  }

  /** Returns the ended root spans of a TRACE ON session with the given name. */
  private static List<SpanData> sessionRoots(long sessionId, String name) {
    List<SpanData> roots = new ArrayList<>();
    for (SpanData span : sdk.getFinishedSpans(name)) {
      Long id = span.getAttributes().get(PhoenixTracing.TRACE_SESSION_ID);
      if (isRoot(span) && id != null && id.longValue() == sessionId) {
        roots.add(span);
      }
    }
    return roots;
  }

  private static SpanData onlySessionRoot(long sessionId, String name) {
    List<SpanData> roots = sessionRoots(sessionId, name);
    assertEquals("Roots named " + name + " in session " + sessionId + ": " + roots, 1,
      roots.size());
    return roots.get(0);
  }

  /** Wait until the spans of a trace meet a condition, and return them. */
  private static List<SpanData> awaitTrace(String traceId, Predicate<List<SpanData>> condition,
    String description) throws InterruptedException {
    long deadline = EnvironmentEdgeManager.currentTimeMillis() + WAIT_MILLIS;
    List<SpanData> spans = sdk.getTrace(traceId);
    while (!condition.test(spans)) {
      if (EnvironmentEdgeManager.currentTimeMillis() > deadline) {
        fail("Timed out waiting for " + description + " in trace " + traceId + ":\n"
          + describe(spans));
      }
      Thread.sleep(50);
      spans = sdk.getTrace(traceId);
    }
    return spans;
  }

  private static Predicate<List<SpanData>> hasSpan(Predicate<SpanData> condition) {
    return spans -> spans.stream().anyMatch(condition);
  }

  /** Returns the schema of a full table name, with the trailing dot. */
  private static String schemaPrefix(String fullName) {
    return fullName.substring(0, fullName.indexOf('.') + 1);
  }

  /** Tells whether a span is an HBase client span on the given physical table. */
  private static boolean isHBaseClientSpanOn(String name, String table) {
    return !name.startsWith("phoenix.")
      && (name.endsWith(" " + table) || name.endsWith(":" + table));
  }

  private static void upsertRows(String table, String... keyValues) throws SQLException {
    try (Connection conn = connect(); Statement stmt = conn.createStatement()) {
      for (int i = 0; i < keyValues.length; i += 2) {
        stmt.executeUpdate(
          "UPSERT INTO " + table + " VALUES ('" + keyValues[i] + "', '" + keyValues[i + 1] + "')");
      }
      conn.commit();
    }
  }

  private static List<SpanData> named(List<SpanData> spans, String name) {
    List<SpanData> result = new ArrayList<>();
    for (SpanData span : spans) {
      if (span.getName().equals(name)) {
        result.add(span);
      }
    }
    return result;
  }

  /** Describe a trace as an indented tree, for failure messages and the test log. */
  private static String describe(List<SpanData> spans) {
    Map<String, List<SpanData>> children = new HashMap<>();
    Set<String> spanIds = new HashSet<>();
    for (SpanData span : spans) {
      spanIds.add(span.getSpanId());
    }
    List<SpanData> tops = new ArrayList<>();
    for (SpanData span : spans) {
      if (spanIds.contains(span.getParentSpanId())) {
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
      .append(span.getParentSpanContext().isRemote() ? ", remote parent" : "").append("] ")
      .append(span.getAttributes()).append('\n');
    List<SpanData> list = children.get(span.getSpanId());
    if (list != null) {
      for (SpanData child : list) {
        describe(child, children, depth + 1, sb);
      }
    }
  }

  @Test
  public void testNoTraceOnGivesNoSpans() throws Exception {
    String table = createTable();
    // Spans of earlier tests can still end late, but they belong to traces seen already.
    Set<String> knownTraces = new HashSet<>();
    for (SpanData span : sdk.getFinishedSpans()) {
      knownTraces.add(span.getTraceId());
    }
    int before = sdk.getFinishedSpans().size();
    try (Connection conn = connect(); Statement stmt = conn.createStatement()) {
      stmt.executeUpdate("UPSERT INTO " + table + " VALUES ('a', 'b')");
      conn.commit();
      try (ResultSet rs = stmt.executeQuery("SELECT * FROM " + table)) {
        assertTrue(rs.next());
      }
    }
    Thread.sleep(QUIET_MILLIS);
    List<SpanData> spans = sdk.getFinishedSpans();
    List<SpanData> unexpected = new ArrayList<>();
    for (SpanData span : spans.subList(before, spans.size())) {
      if (!knownTraces.contains(span.getTraceId())) {
        unexpected.add(span);
      }
    }
    assertTrue("Spans without TRACE ON:\n" + describe(unexpected), unexpected.isEmpty());
  }

  @Test
  public void testUpsertAndCommitRoots() throws Exception {
    String table = createTable();
    try (Connection conn = connect()) {
      conn.setAutoCommit(false);
      PhoenixConnection pconn = conn.unwrap(PhoenixConnection.class);
      long sessionId = traceOn(conn);
      try (Statement stmt = conn.createStatement()) {
        stmt.executeUpdate("UPSERT INTO " + table + " VALUES ('a', 'b')");
      }
      SpanData upsert = onlySessionRoot(sessionId, PhoenixTracing.STATEMENT_EXECUTE_SPAN);
      assertEquals(SpanKind.CLIENT, upsert.getKind());
      assertEquals(Boolean.TRUE, upsert.getAttributes().get(PhoenixTracing.TRACE_REQUESTED));
      assertEquals(1.0, upsert.getAttributes().get(PhoenixTracing.TRACE_RATIO), 0.0);
      assertEquals(pconn.getQueryServices().getUser().getShortName(),
        upsert.getAttributes().get(PhoenixTracing.PHOENIX_USER));
      assertNull(upsert.getAttributes().get(PhoenixTracing.TENANT_ID));
      assertNull(upsert.getAttributes().get(PhoenixTracing.DB_QUERY_TEXT));

      conn.commit();
      SpanData commit = onlySessionRoot(sessionId, PhoenixTracing.CONNECTION_COMMIT_SPAN);
      assertEquals(SpanKind.CLIENT, commit.getKind());
      assertNotEquals(upsert.getTraceId(), commit.getTraceId());
      List<SpanData> trace = awaitTrace(commit.getTraceId(),
        hasSpan(span -> span.getName().equals(PhoenixTracing.MUTATION_BATCH_WRITE_SPAN)),
        PhoenixTracing.MUTATION_BATCH_WRITE_SPAN);
      LOGGER.info("Commit trace:\n{}", describe(trace));
      Set<String> writeIds = new HashSet<>();
      for (SpanData write : named(trace, PhoenixTracing.MUTATION_BATCH_WRITE_SPAN)) {
        assertEquals(table, write.getAttributes().get(PhoenixTracing.DB_COLLECTION_NAME));
        writeIds.add(write.getSpanId());
      }
      // The write span is current during the HBase batch, so the HBase client spans of the
      // batch are its children.
      awaitTrace(commit.getTraceId(), hasSpan(span -> span.getKind() == SpanKind.CLIENT
        && isHBaseClientSpanOn(span.getName(), table) && writeIds.contains(span.getParentSpanId())),
        "an HBase client span under " + PhoenixTracing.MUTATION_BATCH_WRITE_SPAN);
      // The region server joins the trace through the RPC context.
      awaitTrace(commit.getTraceId(),
        hasSpan(
          span -> span.getKind() == SpanKind.SERVER && span.getParentSpanContext().isRemote()),
        "a region server span");
      traceOff(conn);
    }
  }

  @Test
  public void testAutoCommitIsChildOfStatementRoot() throws Exception {
    String table = createTable();
    try (Connection conn = connect()) {
      conn.setAutoCommit(true);
      long sessionId = traceOn(conn);
      try (Statement stmt = conn.createStatement()) {
        stmt.executeUpdate("UPSERT INTO " + table + " VALUES ('a', 'b')");
      }
      SpanData upsert = onlySessionRoot(sessionId, PhoenixTracing.STATEMENT_EXECUTE_SPAN);
      assertTrue(sessionRoots(sessionId, PhoenixTracing.CONNECTION_COMMIT_SPAN).isEmpty());
      List<SpanData> trace = sdk.getTrace(upsert.getTraceId());
      List<SpanData> commits = named(trace, PhoenixTracing.CONNECTION_COMMIT_SPAN);
      assertEquals(describe(trace), 1, commits.size());
      assertEquals(SpanKind.INTERNAL, commits.get(0).getKind());
      assertEquals(upsert.getSpanId(), commits.get(0).getParentSpanId());
      traceOff(conn);
    }
  }

  @Test
  public void testAutoCommitBatchIsOneRoot() throws Exception {
    String table = createTable();
    try (Connection conn = connect()) {
      conn.setAutoCommit(true);
      long sessionId = traceOn(conn);
      try (Statement stmt = conn.createStatement()) {
        stmt.addBatch("UPSERT INTO " + table + " VALUES ('a', 'b')");
        stmt.addBatch("UPSERT INTO " + table + " VALUES ('c', 'd')");
        stmt.executeBatch();
      }
      SpanData batch = onlySessionRoot(sessionId, PhoenixTracing.STATEMENT_EXECUTE_SPAN);
      assertTrue(sessionRoots(sessionId, PhoenixTracing.CONNECTION_COMMIT_SPAN).isEmpty());
      List<SpanData> trace = awaitTrace(batch.getTraceId(),
        hasSpan(span -> span.getName().equals(PhoenixTracing.MUTATION_BATCH_WRITE_SPAN)),
        PhoenixTracing.MUTATION_BATCH_WRITE_SPAN);
      LOGGER.info("Batch trace:\n{}", describe(trace));
      List<SpanData> commits = named(trace, PhoenixTracing.CONNECTION_COMMIT_SPAN);
      assertEquals(describe(trace), 1, commits.size());
      assertEquals(batch.getSpanId(), commits.get(0).getParentSpanId());
      // Each statement of the batch is a child of the batch root.
      List<SpanData> statements = new ArrayList<>();
      for (SpanData span : named(trace, PhoenixTracing.STATEMENT_EXECUTE_SPAN)) {
        if (!isRoot(span)) {
          assertEquals(describe(trace), batch.getSpanId(), span.getParentSpanId());
          statements.add(span);
        }
      }
      assertEquals(describe(trace), 2, statements.size());
      for (SpanData write : named(trace, PhoenixTracing.MUTATION_BATCH_WRITE_SPAN)) {
        assertEquals(table, write.getAttributes().get(PhoenixTracing.DB_COLLECTION_NAME));
      }
      traceOff(conn);
    }
  }

  @Test
  public void testSelectRootLivesUntilResultSetCloses() throws Exception {
    String table = createTable();
    try (Connection conn = connect(); Statement stmt = conn.createStatement()) {
      stmt.executeUpdate("UPSERT INTO " + table + " VALUES ('a', 'b')");
      conn.commit();
    }
    try (Connection conn = connect()) {
      long sessionId = traceOn(conn);
      try (Statement stmt = conn.createStatement()) {
        ResultSet rs = stmt.executeQuery("SELECT * FROM " + table);
        assertTrue(rs.next());
        assertEquals("a", rs.getString(1));
        assertFalse(rs.next());
        assertTrue("The root ends only when the result set closes",
          sessionRoots(sessionId, PhoenixTracing.STATEMENT_QUERY_SPAN).isEmpty());
        rs.close();
      }
      SpanData query = onlySessionRoot(sessionId, PhoenixTracing.STATEMENT_QUERY_SPAN);
      assertEquals(SpanKind.CLIENT, query.getKind());
      List<SpanData> trace = awaitTrace(query.getTraceId(),
        hasSpan(
          span -> span.getKind() == SpanKind.SERVER && span.getParentSpanContext().isRemote()),
        "a region server span");
      LOGGER.info("Query trace:\n{}", describe(trace));
      List<SpanData> executes = named(trace, PhoenixTracing.QUERY_EXECUTE_SPAN);
      assertEquals(describe(trace), 1, executes.size());
      assertEquals(table, executes.get(0).getAttributes().get(PhoenixTracing.DB_COLLECTION_NAME));
      SpanData execute = executes.get(0);
      assertEquals(query.getSpanId(), execute.getParentSpanId());
      // The scans run on pool threads. The execute span is current when the scan tasks start, so
      // the HBase scan spans are its children and not siblings.
      trace = awaitTrace(query.getTraceId(),
        hasSpan(span -> span.getKind() == SpanKind.CLIENT && span.getName().startsWith("SCAN ")
          && isHBaseClientSpanOn(span.getName(), table)
          && execute.getSpanId().equals(span.getParentSpanId())),
        "the HBase scan of " + table + " under " + PhoenixTracing.QUERY_EXECUTE_SPAN);
      for (SpanData span : trace) {
        if (span.getName().startsWith("SCAN ") && isHBaseClientSpanOn(span.getName(), table)) {
          assertEquals(describe(trace), execute.getSpanId(), span.getParentSpanId());
        }
      }
      traceOff(conn);
    }
  }

  @Test
  public void testIndexReadNamesTheIndex() throws Exception {
    String table = createTable();
    String index = generateUniqueName();
    try (Connection conn = connect(); Statement stmt = conn.createStatement()) {
      stmt.execute("CREATE INDEX " + index + " ON " + table + " (V)");
    }
    upsertRows(table, "a", "b");
    try (Connection conn = connect()) {
      long sessionId = traceOn(conn);
      try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("SELECT K, V FROM " + table + " WHERE V = 'b'")) {
        assertTrue(rs.next());
        assertEquals("a", rs.getString(1));
      }
      SpanData query = onlySessionRoot(sessionId, PhoenixTracing.STATEMENT_QUERY_SPAN);
      List<SpanData> trace = sdk.getTrace(query.getTraceId());
      List<SpanData> executes = named(trace, PhoenixTracing.QUERY_EXECUTE_SPAN);
      assertEquals(describe(trace), 1, executes.size());
      assertEquals(schemaPrefix(table) + index,
        executes.get(0).getAttributes().get(PhoenixTracing.DB_COLLECTION_NAME));
      traceOff(conn);
    }
  }

  /** The hash join builds the cache of the right side on a pool thread, inside the trace. */
  @Test
  public void testHashJoinSidesJoinTheStatementTrace() throws Exception {
    String lhs = createTable();
    String rhs = createTable();
    upsertRows(lhs, "a", "x");
    upsertRows(rhs, "x", "y");
    try (Connection conn = connect()) {
      long sessionId = traceOn(conn);
      try (Statement stmt = conn.createStatement(); ResultSet rs =
        stmt.executeQuery("SELECT L.K, R.V FROM " + lhs + " L JOIN " + rhs + " R ON L.V = R.K")) {
        assertTrue(rs.next());
        assertEquals("y", rs.getString(2));
      }
      SpanData query = onlySessionRoot(sessionId, PhoenixTracing.STATEMENT_QUERY_SPAN);
      List<SpanData> trace = sdk.getTrace(query.getTraceId());
      LOGGER.info("Hash join trace:\n{}", describe(trace));
      Set<String> tables = new HashSet<>();
      for (SpanData execute : named(trace, PhoenixTracing.QUERY_EXECUTE_SPAN)) {
        assertEquals(describe(trace), query.getSpanId(), execute.getParentSpanId());
        tables.add(execute.getAttributes().get(PhoenixTracing.DB_COLLECTION_NAME));
      }
      assertTrue(describe(trace), tables.contains(lhs));
      assertTrue(describe(trace), tables.contains(rhs));
      traceOff(conn);
    }
  }

  /** The sort-merge join reads both sides on pool threads, and their scans join the trace. */
  @Test
  public void testSortMergeJoinScansJoinTheStatementTrace() throws Exception {
    String lhs = createTable();
    String rhs = createTable();
    upsertRows(lhs, "a", "x");
    upsertRows(rhs, "x", "y");
    try (Connection conn = connect()) {
      long sessionId = traceOn(conn);
      try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("SELECT /*+ USE_SORT_MERGE_JOIN */ L.K, R.V FROM " + lhs
          + " L JOIN " + rhs + " R ON L.V = R.K")) {
        assertTrue(rs.next());
        assertEquals("y", rs.getString(2));
      }
      SpanData query = onlySessionRoot(sessionId, PhoenixTracing.STATEMENT_QUERY_SPAN);
      for (String table : new String[] { lhs, rhs }) {
        awaitTrace(
          query.getTraceId(), hasSpan(span -> span.getKind() == SpanKind.CLIENT
            && span.getName().startsWith("SCAN ") && isHBaseClientSpanOn(span.getName(), table)),
          "the HBase scan of " + table);
      }
      // No scan of either side starts a trace of its own.
      for (RecordingPhoenixSampler.RootRequest root : sdk.getSampler().getRoots()) {
        assertFalse(root.getName(),
          root.getName().startsWith("SCAN ") && (isHBaseClientSpanOn(root.getName(), lhs)
            || isHBaseClientSpanOn(root.getName(), rhs)));
      }
      traceOff(conn);
    }
  }

  @Test
  public void testEachStatementIsItsOwnTrace() throws Exception {
    String table = createTable();
    try (Connection conn = connect()) {
      conn.setAutoCommit(true);
      long sessionId = traceOn(conn);
      try (Statement stmt = conn.createStatement()) {
        stmt.executeUpdate("UPSERT INTO " + table + " VALUES ('a', 'b')");
        stmt.executeUpdate("UPSERT INTO " + table + " VALUES ('c', 'd')");
        try (ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM " + table)) {
          assertTrue(rs.next());
          assertEquals(2, rs.getInt(1));
        }
      }
      List<SpanData> roots =
        new ArrayList<>(sessionRoots(sessionId, PhoenixTracing.STATEMENT_EXECUTE_SPAN));
      roots.addAll(sessionRoots(sessionId, PhoenixTracing.STATEMENT_QUERY_SPAN));
      assertEquals(3, roots.size());
      Set<String> traceIds = new HashSet<>();
      for (SpanData root : roots) {
        traceIds.add(root.getTraceId());
      }
      assertEquals(3, traceIds.size());

      // A new session gets a new id, and its statements carry it.
      long nextSessionId = traceOn(conn);
      assertNotEquals(sessionId, nextSessionId);
      try (Statement stmt = conn.createStatement()) {
        stmt.executeUpdate("UPSERT INTO " + table + " VALUES ('e', 'f')");
      }
      onlySessionRoot(nextSessionId, PhoenixTracing.STATEMENT_EXECUTE_SPAN);
      traceOff(conn);

      // After TRACE OFF the statements make no traces.
      int before = sdk.getFinishedSpans(PhoenixTracing.STATEMENT_EXECUTE_SPAN).size();
      try (Statement stmt = conn.createStatement()) {
        stmt.executeUpdate("UPSERT INTO " + table + " VALUES ('g', 'h')");
      }
      assertEquals(before, sdk.getFinishedSpans(PhoenixTracing.STATEMENT_EXECUTE_SPAN).size());
    }
  }

  @Test
  public void testStatementTextOnlyWhenEnabled() throws Exception {
    String table = createTable();
    String upsert = "UPSERT INTO " + table + " VALUES ('a', 'b')";
    try (Connection conn = connect()) {
      long sessionId = traceOn(conn);
      try (Statement stmt = conn.createStatement()) {
        stmt.executeUpdate(upsert);
      }
      assertNull(onlySessionRoot(sessionId, PhoenixTracing.STATEMENT_EXECUTE_SPAN).getAttributes()
        .get(PhoenixTracing.DB_QUERY_TEXT));
      traceOff(conn);
    }
    try (Connection conn = connect(QueryServices.TRACING_STATEMENT_TEXT_ENABLED_ATTRIB, "true")) {
      long sessionId = traceOn(conn);
      try (Statement stmt = conn.createStatement()) {
        stmt.executeUpdate(upsert);
      }
      assertEquals(upsert, onlySessionRoot(sessionId, PhoenixTracing.STATEMENT_EXECUTE_SPAN)
        .getAttributes().get(PhoenixTracing.DB_QUERY_TEXT));
      traceOff(conn);
    }
  }

  @Test
  public void testAnnotationAndTenantAttributes() throws Exception {
    String table = generateUniqueName();
    try (Connection conn = connect(); Statement stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE " + table + " (TENANT_ID VARCHAR NOT NULL, K VARCHAR NOT NULL,"
        + " V VARCHAR CONSTRAINT PK PRIMARY KEY (TENANT_ID, K)) MULTI_TENANT=true");
    }
    String tenantUrl = getUrl() + ';' + PhoenixRuntime.TENANT_ID_ATTRIB + "=tenant1";
    try (Connection conn =
      connectTo(tenantUrl, PhoenixRuntime.ANNOTATION_ATTRIB_PREFIX + "app", "billing")) {
      long sessionId = traceOn(conn);
      try (Statement stmt = conn.createStatement()) {
        stmt.executeUpdate("UPSERT INTO " + table + " (K, V) VALUES ('a', 'b')");
        conn.commit();
        try (ResultSet rs = stmt.executeQuery("SELECT K FROM " + table)) {
          assertTrue(rs.next());
        }
      }
      for (String name : new String[] { PhoenixTracing.STATEMENT_EXECUTE_SPAN,
        PhoenixTracing.CONNECTION_COMMIT_SPAN, PhoenixTracing.STATEMENT_QUERY_SPAN }) {
        SpanData root = onlySessionRoot(sessionId, name);
        assertEquals(name, "tenant1", root.getAttributes().get(PhoenixTracing.TENANT_ID));
        assertEquals(name, "billing", root.getAttributes()
          .get(AttributeKey.stringKey(PhoenixTracing.ANNOTATION_ATTRIBUTE_PREFIX + "app")));
        assertNull(name, root.getAttributes()
          .get(AttributeKey.stringKey(PhoenixTracing.ANNOTATION_ATTRIBUTE_PREFIX + "TenantId")));
      }
      traceOff(conn);
    }
  }

  /**
   * The HBase 2.x blocking client sends a batch from a pool thread that does not carry the trace
   * context. The region server then gets no parent for the RPC, and the sampler drops the RPC span
   * and the index spans under it. This test therefore checks only what holds in both cases. When
   * the index spans are recorded, they must join the statement trace and never start a trace.
   */
  @Test
  public void testGlobalIndexSpansJoinTheStatementTrace() throws Exception {
    String table = createTable();
    String index = generateUniqueName();
    try (Connection conn = connect(); Statement stmt = conn.createStatement()) {
      stmt.execute("CREATE INDEX " + index + " ON " + table + " (V)");
    }
    SpanData commit;
    try (Connection conn = connect()) {
      long sessionId = traceOn(conn);
      try (Statement stmt = conn.createStatement()) {
        stmt.executeUpdate("UPSERT INTO " + table + " VALUES ('a', 'b')");
      }
      conn.commit();
      commit = onlySessionRoot(sessionId, PhoenixTracing.CONNECTION_COMMIT_SPAN);
      traceOff(conn);
    }
    awaitTrace(commit.getTraceId(),
      hasSpan(span -> span.getKind() == SpanKind.CLIENT && span.getName().startsWith("BATCH ")),
      "the batch of the data table");
    Thread.sleep(QUIET_MILLIS);
    List<SpanData> trace = sdk.getTrace(commit.getTraceId());
    LOGGER.info("Index commit trace:\n{}", describe(trace));
    assertFalse(describe(trace), named(trace, PhoenixTracing.MUTATION_BATCH_WRITE_SPAN).isEmpty());

    // The region server wrote the index row.
    try (Connection conn = connect(); Statement stmt = conn.createStatement();
      ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM " + schemaPrefix(table) + index)) {
      assertTrue(rs.next());
      assertEquals(1, rs.getLong(1));
    }

    // An RPC span is always current on the region server, so an index span is never a root.
    // The index writer pool runs in that context, so its batch on the index is never a root.
    String physicalIndex = schemaPrefix(table) + index;
    for (RecordingPhoenixSampler.RootRequest root : sdk.getSampler().getRoots()) {
      assertFalse(root.getName(), root.getName().startsWith("phoenix.index."));
      assertFalse(root.getName(),
        root.getName().startsWith("BATCH ") && isHBaseClientSpanOn(root.getName(), physicalIndex));
    }
    List<SpanData> indexSpans = new ArrayList<>();
    for (SpanData span : sdk.getFinishedSpans()) {
      if (span.getName().startsWith("phoenix.index.")) {
        indexSpans.add(span);
      }
    }
    LOGGER.info("Recorded index spans:\n{}", describe(indexSpans));
    SpanData indexWrite = null;
    for (SpanData span : indexSpans) {
      assertFalse(span.getName(), isRoot(span));
      assertEquals(span.getName(), commit.getTraceId(), span.getTraceId());
      if (span.getName().equals("phoenix.index.write.pre")) {
        indexWrite = span;
      }
    }
    if (indexWrite != null) {
      // The index writer pool runs in the trace context of the index write.
      String indexWriteId = indexWrite.getSpanId();
      awaitTrace(commit.getTraceId(), hasSpan(span -> span.getParentSpanId().equals(indexWriteId)),
        "a child span of the index write");
    }
  }
}
