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

import static org.apache.phoenix.util.TestUtil.ATABLE_NAME;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.apache.phoenix.exception.SQLExceptionCode;
import org.apache.phoenix.execute.MutationState;
import org.apache.phoenix.jdbc.PhoenixConnection;
import org.apache.phoenix.query.BaseConnectionlessQueryTest;
import org.apache.phoenix.query.QueryServices;
import org.apache.phoenix.query.QueryServicesOptions;
import org.apache.phoenix.util.EnvironmentEdgeManager;
import org.apache.phoenix.util.PhoenixRuntime;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Tests the tracing request and the root span attributes of a connection, without a cluster.
 */
public class ConnectionTracingTest extends BaseConnectionlessQueryTest {

  private static final double DELTA = 0.0;
  // A connectionless query cannot scan. A false filter makes an empty plan that runs no scan.
  private static final String QUERY = "SELECT * FROM " + ATABLE_NAME + " WHERE false";

  private InMemoryTracingSdk sdk;

  @Before
  public void setUp() {
    sdk = InMemoryTracingSdk.install();
  }

  @After
  public void tearDown() {
    try {
      assertNoCurrentSpan();
    } finally {
      sdk.close();
    }
  }

  /** No statement, result set or transaction call leaves its span current on this thread. */
  private static void assertNoCurrentSpan() {
    assertFalse("A span stays current: " + Span.current(),
      Span.current().getSpanContext().isValid());
  }

  private static PhoenixConnection connect(String... keyValues) throws SQLException {
    return connectTo(getUrl(), keyValues);
  }

  private static PhoenixConnection connectTo(String url, String... keyValues) throws SQLException {
    Properties props = new Properties();
    for (int i = 0; i < keyValues.length; i += 2) {
      props.setProperty(keyValues[i], keyValues[i + 1]);
    }
    return DriverManager.getConnection(url, props).unwrap(PhoenixConnection.class);
  }

  private static Attributes rootAttributes(PhoenixConnection conn) {
    return conn.newTraceRootAttributes().build();
  }

  private static Long runTrace(Connection conn, String sql) throws SQLException {
    try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(sql)) {
      // TRACE OFF returns NULL when no session is active.
      assertEquals(ResultSetMetaData.columnNullable, rs.getMetaData().isNullable(1));
      assertTrue(rs.next());
      long id = rs.getLong(1);
      Long result = rs.wasNull() ? null : id;
      assertFalse(rs.next());
      return result;
    }
  }

  private SpanData onlyFinishedSpan(String name) {
    List<SpanData> spans = sdk.getFinishedSpans(name);
    assertEquals("Ended spans named " + name + ": " + sdk.getFinishedSpans(), 1, spans.size());
    return spans.get(0);
  }

  private Attributes onlyRootRequest(String name) {
    List<RecordingPhoenixSampler.RootRequest> roots = sdk.getSampler().getRoots(name);
    assertEquals("Roots named " + name, 1, roots.size());
    assertEquals(SpanKind.CLIENT, roots.get(0).getKind());
    return roots.get(0).getAttributes();
  }

  private static void assertNotRequested(Attributes attributes) {
    assertNull(attributes.get(PhoenixTracing.TRACE_REQUESTED));
    assertNull(attributes.get(PhoenixTracing.TRACE_RATIO));
    assertNull(attributes.get(PhoenixTracing.TRACE_SESSION_ID));
  }

  @Test
  public void testDefaultFrequencyIsNever() throws Exception {
    try (PhoenixConnection conn = connect()) {
      assertSame(ConnectionTraceState.NOT_REQUESTED, conn.getTraceState());
      assertNotRequested(rootAttributes(conn));
    }
  }

  @Test
  public void testFrequencyNever() throws Exception {
    try (PhoenixConnection conn = connect(QueryServices.TRACING_FREQ_ATTRIB, "never")) {
      assertNotRequested(rootAttributes(conn));
      // The root still goes to the sampler, which drops it.
      try (ResultSet rs = conn.createStatement().executeQuery(QUERY)) {
        assertFalse(rs.next());
      }
      assertNotRequested(onlyRootRequest(PhoenixTracing.STATEMENT_QUERY_SPAN));
      assertTrue(sdk.getFinishedSpans().isEmpty());
    }
  }

  @Test
  public void testFrequencyAlways() throws Exception {
    try (PhoenixConnection conn = connect(QueryServices.TRACING_FREQ_ATTRIB, "always")) {
      Attributes attributes = rootAttributes(conn);
      assertEquals(Boolean.TRUE, attributes.get(PhoenixTracing.TRACE_REQUESTED));
      assertEquals(1.0, attributes.get(PhoenixTracing.TRACE_RATIO), DELTA);
      assertNull(attributes.get(PhoenixTracing.TRACE_SESSION_ID));
    }
  }

  @Test
  public void testFrequencyProbability() throws Exception {
    try (PhoenixConnection conn = connect(QueryServices.TRACING_FREQ_ATTRIB, "probability",
      QueryServices.TRACING_PROBABILITY_THRESHOLD_ATTRIB, "0.25")) {
      Attributes attributes = rootAttributes(conn);
      assertEquals(Boolean.TRUE, attributes.get(PhoenixTracing.TRACE_REQUESTED));
      assertEquals(0.25, attributes.get(PhoenixTracing.TRACE_RATIO), DELTA);
    }
    try (PhoenixConnection conn = connect(QueryServices.TRACING_FREQ_ATTRIB, "probability")) {
      assertEquals(QueryServicesOptions.DEFAULT_TRACING_PROBABILITY_THRESHOLD,
        rootAttributes(conn).get(PhoenixTracing.TRACE_RATIO), DELTA);
    }
  }

  @Test
  public void testUnknownFrequencyActsAsNever() throws Exception {
    try (PhoenixConnection conn = connect(QueryServices.TRACING_FREQ_ATTRIB, "sometimes")) {
      assertNotRequested(rootAttributes(conn));
    }
  }

  @Test
  public void testTraceOnWinsOverFrequency() throws Exception {
    try (PhoenixConnection conn = connect(QueryServices.TRACING_FREQ_ATTRIB, "never")) {
      Long id = runTrace(conn, "TRACE ON WITH SAMPLING 0.5");
      Attributes attributes = rootAttributes(conn);
      assertEquals(Boolean.TRUE, attributes.get(PhoenixTracing.TRACE_REQUESTED));
      assertEquals(0.5, attributes.get(PhoenixTracing.TRACE_RATIO), DELTA);
      assertEquals(id, attributes.get(PhoenixTracing.TRACE_SESSION_ID));
      assertEquals(id, runTrace(conn, "TRACE OFF"));
      assertNotRequested(rootAttributes(conn));
    }
    try (PhoenixConnection conn = connect(QueryServices.TRACING_FREQ_ATTRIB, "always")) {
      Long id = runTrace(conn, "TRACE ON WITH SAMPLING 0.2");
      Attributes attributes = rootAttributes(conn);
      assertEquals(0.2, attributes.get(PhoenixTracing.TRACE_RATIO), DELTA);
      assertEquals(id, attributes.get(PhoenixTracing.TRACE_SESSION_ID));
      // TRACE OFF goes back to the frequency of the connection.
      assertEquals(id, runTrace(conn, "TRACE OFF"));
      attributes = rootAttributes(conn);
      assertEquals(Boolean.TRUE, attributes.get(PhoenixTracing.TRACE_REQUESTED));
      assertEquals(1.0, attributes.get(PhoenixTracing.TRACE_RATIO), DELTA);
      assertNull(attributes.get(PhoenixTracing.TRACE_SESSION_ID));
    }
  }

  @Test
  public void testTraceOnAndOffResults() throws Exception {
    try (PhoenixConnection conn = connect()) {
      assertNull(runTrace(conn, "TRACE OFF"));
      Long first = runTrace(conn, "TRACE ON");
      assertTrue(first != null && first != ConnectionTraceState.NO_SESSION);
      assertEquals(1.0, conn.getTraceState().getRatio(), DELTA);
      Long second = runTrace(conn, "TRACE ON");
      assertTrue(second != null && second != ConnectionTraceState.NO_SESSION);
      assertNotEquals(first, second);
      assertEquals(second, runTrace(conn, "TRACE OFF"));
      assertNull(runTrace(conn, "TRACE OFF"));
    }
  }

  @Test
  public void testTraceStateAppliesWithoutReadingTheRow() throws Exception {
    try (PhoenixConnection conn = connect(); Statement stmt = conn.createStatement()) {
      assertTrue(stmt.execute("TRACE ON WITH SAMPLING 0.3"));
      assertTrue(conn.getTraceState().hasSession());
      assertEquals(0.3, conn.getTraceState().getRatio(), DELTA);
      stmt.execute("TRACE OFF");
      assertFalse(conn.getTraceState().hasSession());
    }
  }

  @Test
  public void testInvalidSamplingRatioFailsTheStatement() throws Exception {
    try (PhoenixConnection conn = connect(); Statement stmt = conn.createStatement()) {
      for (String sql : new String[] { "TRACE ON WITH SAMPLING 1.5", "TRACE ON WITH SAMPLING -0.1",
        "TRACE ON WITH SAMPLING 'x'" }) {
        try {
          stmt.execute(sql);
          fail("Expected an invalid sampling ratio: " + sql);
        } catch (SQLException e) {
          assertEquals(sql, SQLExceptionCode.INVALID_TRACE_SAMPLING_RATIO.getErrorCode(),
            e.getErrorCode());
        }
      }
      assertSame(ConnectionTraceState.NOT_REQUESTED, conn.getTraceState());
    }
  }

  @Test
  public void testTraceStatementMakesNoSpan() throws Exception {
    try (PhoenixConnection conn = connect(QueryServices.TRACING_FREQ_ATTRIB, "always")) {
      runTrace(conn, "TRACE ON");
      runTrace(conn, "TRACE OFF");
      assertTrue(sdk.getSampler().getRoots().isEmpty());
      assertTrue(sdk.getFinishedSpans().isEmpty());
    }
  }

  @Test
  public void testChildConnectionCarriesTraceState() throws Exception {
    try (PhoenixConnection conn = connect()) {
      runTrace(conn, "TRACE ON WITH SAMPLING 0.5");
      ConnectionTraceState state = conn.getTraceState();
      try (PhoenixConnection child = new PhoenixConnection(conn)) {
        assertSame(state, child.getTraceState());
      }
      try (
        PhoenixConnection child = new PhoenixConnection(conn, new MutationState(10, 1000, conn))) {
        assertSame(state, child.getTraceState());
      }
      try (PhoenixConnection child =
        new PhoenixConnection(conn, EnvironmentEdgeManager.currentTimeMillis())) {
        assertSame(state, child.getTraceState());
      }
      try (PhoenixConnection child =
        new PhoenixConnection(conn, conn.getQueryServices(), conn.getClientInfo())) {
        assertSame(state, child.getTraceState());
      }
    }
  }

  @Test
  public void testConnectionWarnsAboutRetiredProperties() throws Exception {
    RetiredTraceProperties.resetForTest();
    try {
      // A clean connection does not warn, so the defaults hold no retired key.
      connect().close();
      Properties retired = new Properties();
      retired.setProperty("phoenix.trace.batchSize", "10");
      assertTrue(RetiredTraceProperties.warnIfPresent(retired, null));

      // A connection with a retired key warns, so a later check finds the warning done.
      RetiredTraceProperties.resetForTest();
      connect("phoenix.trace.batchSize", "10").close();
      assertFalse(RetiredTraceProperties.warnIfPresent(retired, null));
    } finally {
      RetiredTraceProperties.resetForTest();
    }
  }

  @Test
  public void testUserAttribute() throws Exception {
    try (PhoenixConnection conn = connect()) {
      String expected = conn.getQueryServices().getUser().getShortName();
      assertEquals(expected, rootAttributes(conn).get(PhoenixTracing.PHOENIX_USER));
    }
  }

  @Test
  public void testAnnotationsAndTenant() throws Exception {
    String annotation = PhoenixRuntime.ANNOTATION_ATTRIB_PREFIX + "app";
    try (PhoenixConnection conn = connectTo(getUrl("tenant1"), annotation, "billing",
      PhoenixRuntime.CURRENT_SCN_ATTRIB, Long.toString(EnvironmentEdgeManager.currentTimeMillis()),
      PhoenixRuntime.ANNOTATION_ATTRIB_PREFIX + "team", "db")) {
      Attributes attributes = rootAttributes(conn);
      assertEquals("tenant1", attributes.get(PhoenixTracing.TENANT_ID));
      assertEquals("billing",
        attributes.get(AttributeKey.stringKey(PhoenixTracing.ANNOTATION_ATTRIBUTE_PREFIX + "app")));
      assertEquals("db", attributes
        .get(AttributeKey.stringKey(PhoenixTracing.ANNOTATION_ATTRIBUTE_PREFIX + "team")));
      int annotations = 0;
      for (Map.Entry<AttributeKey<?>, Object> entry : attributes.asMap().entrySet()) {
        if (entry.getKey().getKey().startsWith(PhoenixTracing.ANNOTATION_ATTRIBUTE_PREFIX)) {
          annotations++;
        }
      }
      // The SCN and the tenant are not custom annotations.
      assertEquals(attributes.toString(), 2, annotations);
    }
  }

  @Test
  public void testNoTenantAttributeWithoutTenant() throws Exception {
    try (PhoenixConnection conn = connect()) {
      assertNull(rootAttributes(conn).get(PhoenixTracing.TENANT_ID));
    }
  }

  @Test
  public void testStatementTextOnlyWhenEnabled() throws Exception {
    try (PhoenixConnection conn = connect(QueryServices.TRACING_FREQ_ATTRIB, "always")) {
      assertFalse(conn.isTraceStatementTextEnabled());
      try (ResultSet rs = conn.createStatement().executeQuery(QUERY)) {
        assertFalse(rs.next());
      }
      assertNull(
        onlyRootRequest(PhoenixTracing.STATEMENT_QUERY_SPAN).get(PhoenixTracing.DB_QUERY_TEXT));
      assertNull(onlyFinishedSpan(PhoenixTracing.STATEMENT_QUERY_SPAN).getAttributes()
        .get(PhoenixTracing.DB_QUERY_TEXT));
    }
    sdk.reset();
    try (PhoenixConnection conn = connect(QueryServices.TRACING_FREQ_ATTRIB, "always",
      QueryServices.TRACING_STATEMENT_TEXT_ENABLED_ATTRIB, "true")) {
      assertTrue(conn.isTraceStatementTextEnabled());
      try (ResultSet rs = conn.createStatement().executeQuery(QUERY)) {
        assertFalse(rs.next());
      }
      // The sampler sees the text before the span starts.
      assertEquals(QUERY,
        onlyRootRequest(PhoenixTracing.STATEMENT_QUERY_SPAN).get(PhoenixTracing.DB_QUERY_TEXT));
      sdk.reset();
      String prepared = QUERY + " AND ORGANIZATION_ID = ?";
      try (PreparedStatement stmt = conn.prepareStatement(prepared)) {
        stmt.setString(1, "000000000000001");
        try (ResultSet rs = stmt.executeQuery()) {
          assertFalse(rs.next());
        }
      }
      assertEquals(prepared, onlyFinishedSpan(PhoenixTracing.STATEMENT_QUERY_SPAN).getAttributes()
        .get(PhoenixTracing.DB_QUERY_TEXT));
    }
  }

  @Test
  public void testQueryRootEndsWhenResultSetCloses() throws Exception {
    try (PhoenixConnection conn = connect(QueryServices.TRACING_FREQ_ATTRIB, "always");
      Statement stmt = conn.createStatement()) {
      ResultSet rs = stmt.executeQuery(QUERY);
      assertFalse(rs.next());
      assertTrue(sdk.getFinishedSpans(PhoenixTracing.STATEMENT_QUERY_SPAN).isEmpty());
      rs.close();
      SpanData root = onlyFinishedSpan(PhoenixTracing.STATEMENT_QUERY_SPAN);
      assertEquals(SpanKind.CLIENT, root.getKind());
      assertFalse(root.getParentSpanContext().isValid());
      assertEquals(Boolean.TRUE, root.getAttributes().get(PhoenixTracing.TRACE_REQUESTED));
      rs.close();
      assertEquals(1, sdk.getFinishedSpans(PhoenixTracing.STATEMENT_QUERY_SPAN).size());

      assertNoCurrentSpan();

      // Closing the statement also ends an open root.
      sdk.reset();
      stmt.executeQuery(QUERY);
      assertNoCurrentSpan();
      assertTrue(sdk.getFinishedSpans(PhoenixTracing.STATEMENT_QUERY_SPAN).isEmpty());
      stmt.close();
      onlyFinishedSpan(PhoenixTracing.STATEMENT_QUERY_SPAN);
      assertNoCurrentSpan();
    }

    // Closing the connection also ends an open root.
    sdk.reset();
    PhoenixConnection conn = connect(QueryServices.TRACING_FREQ_ATTRIB, "always");
    ResultSet rs = conn.createStatement().executeQuery(QUERY);
    assertFalse(rs.next());
    assertTrue(sdk.getFinishedSpans(PhoenixTracing.STATEMENT_QUERY_SPAN).isEmpty());
    conn.close();
    onlyFinishedSpan(PhoenixTracing.STATEMENT_QUERY_SPAN);
    assertNoCurrentSpan();
  }

  @Test
  public void testEachStatementIsItsOwnTrace() throws Exception {
    try (PhoenixConnection conn = connect(QueryServices.TRACING_FREQ_ATTRIB, "always");
      Statement stmt = conn.createStatement()) {
      for (int i = 0; i < 2; i++) {
        try (ResultSet rs = stmt.executeQuery(QUERY)) {
          assertFalse(rs.next());
        }
      }
      List<SpanData> roots = sdk.getFinishedSpans(PhoenixTracing.STATEMENT_QUERY_SPAN);
      assertEquals(2, roots.size());
      assertNotEquals(roots.get(0).getTraceId(), roots.get(1).getTraceId());
    }
  }

  @Test
  public void testFailedStatementsSetErrorStatus() throws Exception {
    try (PhoenixConnection conn = connect(QueryServices.TRACING_FREQ_ATTRIB, "always");
      Statement stmt = conn.createStatement()) {
      try {
        stmt.executeQuery("SELECT * FROM NO_SUCH_TABLE");
        fail("The table does not exist");
      } catch (SQLException e) {
        // expected
      }
      assertNoCurrentSpan();
      try {
        stmt.executeUpdate("UPSERT INTO NO_SUCH_TABLE VALUES (1)");
        fail("The table does not exist");
      } catch (SQLException e) {
        // expected
      }
      assertNoCurrentSpan();
      for (String name : new String[] { PhoenixTracing.STATEMENT_QUERY_SPAN,
        PhoenixTracing.STATEMENT_EXECUTE_SPAN }) {
        SpanData root = onlyFinishedSpan(name);
        assertEquals(name, StatusCode.ERROR, root.getStatus().getStatusCode());
        boolean hasException = false;
        for (EventData event : root.getEvents()) {
          hasException |= "exception".equals(event.getName());
        }
        assertTrue(name, hasException);
      }
    }
  }

  @Test
  public void testMutationAndTransactionRoots() throws Exception {
    try (PhoenixConnection conn = connect(QueryServices.TRACING_FREQ_ATTRIB, "always")) {
      conn.setAutoCommit(false);
      conn.createStatement().executeUpdate("UPSERT INTO " + ATABLE_NAME
        + " (ORGANIZATION_ID, ENTITY_ID) VALUES ('000000000000001', '000000000000002')");
      assertNoCurrentSpan();
      conn.rollback();
      assertNoCurrentSpan();
      conn.commit();
      assertNoCurrentSpan();
      for (String name : new String[] { PhoenixTracing.STATEMENT_EXECUTE_SPAN,
        PhoenixTracing.CONNECTION_ROLLBACK_SPAN, PhoenixTracing.CONNECTION_COMMIT_SPAN }) {
        SpanData root = onlyFinishedSpan(name);
        assertEquals(name, SpanKind.CLIENT, root.getKind());
        assertFalse(name, root.getParentSpanContext().isValid());
        assertEquals(name, Boolean.TRUE, root.getAttributes().get(PhoenixTracing.TRACE_REQUESTED));
        assertTrue(name, root.getAttributes().get(PhoenixTracing.PHOENIX_USER) != null);
      }
    }
  }
}
