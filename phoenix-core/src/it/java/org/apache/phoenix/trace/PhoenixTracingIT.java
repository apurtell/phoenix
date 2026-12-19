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

import io.opentelemetry.api.trace.Span;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import org.apache.phoenix.end2end.ParallelStatsDisabledIT;
import org.apache.phoenix.end2end.ParallelStatsDisabledTest;
import org.apache.phoenix.exception.SQLExceptionCode;
import org.apache.phoenix.jdbc.PhoenixConnection;
import org.apache.phoenix.util.PropertiesUtil;
import org.junit.Test;
import org.junit.experimental.categories.Category;

/**
 * Tests TRACE ON and TRACE OFF on a cluster with no OpenTelemetry SDK installed. The statements
 * work and return their rows, and the tracing calls do nothing.
 */
@Category(ParallelStatsDisabledTest.class)
public class PhoenixTracingIT extends ParallelStatsDisabledIT {

  private static Connection connect() throws SQLException {
    return DriverManager.getConnection(getUrl(), PropertiesUtil.deepCopy(TEST_PROPERTIES));
  }

  /** Run a TRACE statement and return the value of its only row, or null for SQL NULL. */
  private static Long runTrace(Statement stmt, String sql) throws SQLException {
    try (ResultSet rs = stmt.executeQuery(sql)) {
      ResultSetMetaData metaData = rs.getMetaData();
      assertEquals(1, metaData.getColumnCount());
      assertEquals(Types.BIGINT, metaData.getColumnType(1));
      assertEquals("trace_id", metaData.getColumnLabel(1).toLowerCase());
      assertEquals(ResultSetMetaData.columnNullable, metaData.isNullable(1));
      assertTrue(sql + " returns one row", rs.next());
      long value = rs.getLong(1);
      Long result = rs.wasNull() ? null : value;
      assertFalse(sql + " returns one row", rs.next());
      return result;
    }
  }

  @Test
  public void testTracingIsANoOpWithoutAnSdk() throws Exception {
    assertFalse(PhoenixTracing.isRecording());
    Span span = PhoenixTracing.createSpan("test.span");
    assertFalse(span.isRecording());
    assertFalse(span.getSpanContext().isValid());
    span.end();
  }

  @Test
  public void testTraceOnAndOffReturnTheSessionId() throws Exception {
    try (Connection conn = connect(); Statement stmt = conn.createStatement()) {
      PhoenixConnection pconn = conn.unwrap(PhoenixConnection.class);
      assertFalse(pconn.getTraceState().hasSession());

      Long id = runTrace(stmt, "TRACE ON");
      assertTrue(id != null && id.longValue() != ConnectionTraceState.NO_SESSION);
      assertEquals(id.longValue(), pconn.getTraceState().getSessionId());

      assertEquals(id, runTrace(stmt, "TRACE OFF"));
      assertFalse(pconn.getTraceState().hasSession());
    }
  }

  @Test
  public void testTraceOffWithoutSessionReturnsNull() throws Exception {
    try (Connection conn = connect(); Statement stmt = conn.createStatement()) {
      assertNull(runTrace(stmt, "TRACE OFF"));
      runTrace(stmt, "TRACE ON");
      runTrace(stmt, "TRACE OFF");
      assertNull(runTrace(stmt, "TRACE OFF"));
    }
  }

  @Test
  public void testEachTraceOnMakesANewSession() throws Exception {
    try (Connection conn = connect(); Statement stmt = conn.createStatement()) {
      Long first = runTrace(stmt, "TRACE ON");
      Long second = runTrace(stmt, "TRACE ON WITH SAMPLING 0.5");
      assertTrue(second != null && second.longValue() != ConnectionTraceState.NO_SESSION);
      assertNotEquals(first, second);
      assertEquals(0.5, conn.unwrap(PhoenixConnection.class).getTraceState().getRatio(), 0.0);
      assertEquals(second, runTrace(stmt, "TRACE OFF"));
    }
  }

  @Test
  public void testInvalidSamplingRateFails() throws Exception {
    try (Connection conn = connect(); Statement stmt = conn.createStatement()) {
      for (String sql : new String[] { "TRACE ON WITH SAMPLING 1.5", "TRACE ON WITH SAMPLING -0.1",
        "TRACE ON WITH SAMPLING 'half'" }) {
        try {
          stmt.executeQuery(sql);
          fail("Expected an invalid sampling rate: " + sql);
        } catch (SQLException e) {
          assertEquals(sql, SQLExceptionCode.INVALID_TRACE_SAMPLING_RATIO.getErrorCode(),
            e.getErrorCode());
        }
      }
      assertFalse(conn.unwrap(PhoenixConnection.class).getTraceState().hasSession());
    }
  }

  @Test
  public void testStatementsRunNormallyWithoutAnSdk() throws Exception {
    String table = generateUniqueName();
    try (Connection conn = connect(); Statement stmt = conn.createStatement()) {
      runTrace(stmt, "TRACE ON");
      stmt.execute("CREATE TABLE " + table + " (K VARCHAR PRIMARY KEY, V VARCHAR)");
      stmt.execute("UPSERT INTO " + table + " VALUES ('a', 'b')");
      conn.commit();
      conn.setAutoCommit(true);
      stmt.executeUpdate("UPSERT INTO " + table + " VALUES ('c', 'd')");
      try (ResultSet rs = stmt.executeQuery("SELECT K, V FROM " + table + " ORDER BY K")) {
        assertTrue(rs.next());
        assertEquals("a", rs.getString(1));
        assertEquals("b", rs.getString(2));
        assertTrue(rs.next());
        assertEquals("c", rs.getString(1));
        assertFalse(rs.next());
      }
      conn.rollback();
      runTrace(stmt, "TRACE OFF");
    }
  }
}
