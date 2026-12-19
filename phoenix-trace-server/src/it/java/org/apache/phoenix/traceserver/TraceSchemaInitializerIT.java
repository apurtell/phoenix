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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.TableName;
import org.apache.hadoop.hbase.client.Admin;
import org.apache.hadoop.hbase.client.ColumnFamilyDescriptor;
import org.apache.hadoop.hbase.client.ColumnFamilyDescriptorBuilder;
import org.apache.phoenix.end2end.NeedsOwnMiniClusterTest;
import org.apache.phoenix.end2end.ParallelStatsDisabledIT;
import org.apache.phoenix.util.EnvironmentEdgeManager;
import org.apache.phoenix.util.PhoenixRuntime;
import org.apache.phoenix.util.QueryUtil;
import org.bson.Document;
import org.bson.RawBsonDocument;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.experimental.categories.Category;

@Category(NeedsOwnMiniClusterTest.class)
public class TraceSchemaInitializerIT extends ParallelStatsDisabledIT {

  private static final int DAY = 86400;
  private static final int WEEK = 7 * DAY;

  private static final List<String> ALL_OBJECTS = Arrays.asList(TraceSchema.Spans.FULL_NAME,
    TraceSchema.Traces.FULL_NAME, "PHOENIX_TRACE.TRACES_BY_SESSION", "PHOENIX_TRACE.TRACES_BY_USER",
    "PHOENIX_TRACE.TRACES_BY_ID", TraceSchema.Deleted.FULL_NAME, TraceSchema.Ops.FULL_NAME);

  private Connection conn;

  @Before
  public void setUpConnection() throws Exception {
    conn = DriverManager.getConnection(getUrl(), TraceServerConfig.connectionProperties());
    dropTraceTables();
  }

  @After
  public void tearDownConnection() throws Exception {
    if (conn != null) {
      dropTraceTables();
      conn.close();
    }
  }

  /**
   * Drops the trace tables and their HBase tables. The test driver keeps the HBase tables on DROP,
   * so the test deletes them, as a production DROP does.
   */
  private void dropTraceTables() throws Exception {
    try (Statement stmt = conn.createStatement()) {
      for (TraceSchema.Table table : TraceSchema.Table.values()) {
        stmt.execute("DROP TABLE IF EXISTS " + table.fullName() + " CASCADE");
      }
    }
    try (Admin admin = getUtility().getConnection().getAdmin()) {
      for (String name : ALL_OBJECTS) {
        TableName tableName = TableName.valueOf(name);
        if (admin.tableExists(tableName)) {
          if (admin.isTableEnabled(tableName)) {
            admin.disableTable(tableName);
          }
          admin.deleteTable(tableName);
        }
      }
    }
  }

  /** Sets the TTL of every column family of one HBase table, outside of Phoenix. */
  private void setHBaseTtl(String fullName, int ttlSeconds) throws Exception {
    TableName tableName =
      TableName.valueOf(PhoenixRuntime.getTable(conn, fullName).getPhysicalName().getString());
    try (Admin admin = getUtility().getConnection().getAdmin()) {
      for (ColumnFamilyDescriptor family : admin.getDescriptor(tableName).getColumnFamilies()) {
        admin.modifyColumnFamily(tableName,
          ColumnFamilyDescriptorBuilder.newBuilder(family).setTimeToLive(ttlSeconds).build());
      }
    }
  }

  private SchemaInitializer.Result initialize(int retentionSeconds) throws SQLException {
    return new SchemaInitializer(conn).initialize(retentionSeconds);
  }

  /** Returns the TTL of every column family of the HBase table of a Phoenix table or index. */
  private List<Integer> hbaseTtls(String fullName) throws Exception {
    String physical = PhoenixRuntime.getTable(conn, fullName).getPhysicalName().getString();
    List<Integer> ttls = new ArrayList<>();
    try (Admin admin = getUtility().getConnection().getAdmin()) {
      for (ColumnFamilyDescriptor family : admin.getDescriptor(TableName.valueOf(physical))
        .getColumnFamilies()) {
        ttls.add(family.getTimeToLive());
      }
    }
    assertFalse(fullName, ttls.isEmpty());
    return ttls;
  }

  private void assertHBaseTtl(String fullName, int expected) throws Exception {
    for (int ttl : hbaseTtls(fullName)) {
      assertEquals(fullName, expected, ttl);
    }
  }

  /** Checks that every table and index has the TTL that the retention gives it. */
  private void assertAllTtls(int retentionSeconds) throws Exception {
    assertHBaseTtl(TraceSchema.Spans.FULL_NAME, retentionSeconds);
    assertHBaseTtl(TraceSchema.Traces.FULL_NAME, retentionSeconds);
    for (TraceSchema.Index index : TraceSchema.Index.values()) {
      assertHBaseTtl(index.fullName(), retentionSeconds);
    }
    assertHBaseTtl(TraceSchema.Ops.FULL_NAME, retentionSeconds);
    assertHBaseTtl(TraceSchema.Deleted.FULL_NAME, TraceSchema.DELETED_TTL_SECONDS);
  }

  private String explain(String sql, byte[]... binds) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement("EXPLAIN " + sql)) {
      for (int i = 0; i < binds.length; i++) {
        stmt.setBytes(i + 1, binds[i]);
      }
      try (ResultSet rs = stmt.executeQuery()) {
        return QueryUtil.getExplainPlan(rs);
      }
    }
  }

  private static byte[] id(int length, int seed) {
    byte[] bytes = new byte[length];
    for (int i = 0; i < length; i++) {
      bytes[i] = (byte) (seed + i);
    }
    return bytes;
  }

  @Test
  public void testFirstRunCreatesAllAndSecondRunIsNoOp() throws Exception {
    SchemaInitializer.Result first = initialize(WEEK);
    assertEquals(ALL_OBJECTS, first.created());
    assertTrue(first.ttlChanges().isEmpty());
    assertFalse(first.isNoOp());
    assertAllTtls(WEEK);

    SchemaInitializer.Result second = initialize(WEEK);
    assertTrue(second.created().isEmpty());
    assertTrue(second.ttlChanges().isEmpty());
    assertTrue(second.isNoOp());
    assertAllTtls(WEEK);
  }

  @Test
  public void testRetentionChangeConvergesTtl() throws Exception {
    initialize(WEEK);

    SchemaInitializer.Result shorter = initialize(2 * DAY);
    assertTrue(shorter.created().isEmpty());
    List<String> changed = new ArrayList<>();
    for (SchemaInitializer.TtlChange change : shorter.ttlChanges()) {
      changed.add(change.table());
      assertEquals(WEEK, change.oldTtlSeconds());
      assertEquals(2 * DAY, change.newTtlSeconds());
    }
    assertEquals(Arrays.asList(TraceSchema.Spans.FULL_NAME, TraceSchema.Traces.FULL_NAME,
      TraceSchema.Ops.FULL_NAME), changed);
    assertAllTtls(2 * DAY);
    assertTrue(initialize(2 * DAY).isNoOp());

    SchemaInitializer.Result longer = initialize(30 * DAY);
    assertEquals(3, longer.ttlChanges().size());
    assertAllTtls(30 * DAY);
    assertTrue(initialize(30 * DAY).isNoOp());
  }

  @Test
  public void testDeletedTtlConvergesToFixedValue() throws Exception {
    initialize(WEEK);
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(TraceSchema.alterTtl(TraceSchema.Table.DELETED, 3600));
    }
    assertHBaseTtl(TraceSchema.Deleted.FULL_NAME, 3600);
    SchemaInitializer.Result result = initialize(WEEK);
    assertEquals(1, result.ttlChanges().size());
    SchemaInitializer.TtlChange change = result.ttlChanges().get(0);
    assertEquals(TraceSchema.Deleted.FULL_NAME, change.table());
    assertEquals(3600, change.oldTtlSeconds());
    assertEquals(TraceSchema.DELETED_TTL_SECONDS, change.newTtlSeconds());
    assertAllTtls(WEEK);
  }

  @Test
  public void testIndexTtlConverges() throws Exception {
    initialize(WEEK);
    setHBaseTtl("PHOENIX_TRACE.TRACES_BY_USER", DAY);
    assertHBaseTtl("PHOENIX_TRACE.TRACES_BY_USER", DAY);
    SchemaInitializer.Result result = initialize(WEEK);
    assertTrue(result.created().isEmpty());
    assertEquals(1, result.ttlChanges().size());
    SchemaInitializer.TtlChange change = result.ttlChanges().get(0);
    assertEquals(TraceSchema.Traces.FULL_NAME, change.table());
    assertEquals(DAY, change.oldTtlSeconds());
    assertEquals(WEEK, change.newTtlSeconds());
    assertAllTtls(WEEK);
    assertTrue(initialize(WEEK).isNoOp());
  }

  @Test
  public void testCheckMatchesTheColumnsOfInit() throws Exception {
    assertEquals(ALL_OBJECTS, new SchemaInitializer(conn).check().missing());
    initialize(WEEK);
    SchemaInitializer.Check check = new SchemaInitializer(conn).check();
    assertTrue(check.message(), check.isValid());
  }

  @Test
  public void testCheckNamesAMissingColumn() throws Exception {
    String ddl = TraceSchema.createSpansTable(WEEK);
    String attrs = TraceSchema.Spans.ATTRS + " JSON, ";
    assertTrue(ddl, ddl.contains(attrs));
    initialize(WEEK);
    try (Statement stmt = conn.createStatement()) {
      stmt.execute("DROP TABLE " + TraceSchema.Spans.FULL_NAME);
      stmt.execute(ddl.replace(attrs, ""));
    }
    // Init does not change a table that exists.
    assertTrue(initialize(WEEK).created().isEmpty());
    SchemaInitializer.Check check = new SchemaInitializer(conn).check();
    assertFalse(check.isValid());
    assertTrue(check.missing().isEmpty());
    assertEquals(Arrays.asList("PHOENIX_TRACE.SPANS.ATTRS does not exist"), check.wrongColumns());
    assertTrue(check.message(), check.message().contains("Drop the trace tables"));
  }

  @Test
  public void testMissingIndexIsCreated() throws Exception {
    initialize(WEEK);
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(
        "DROP INDEX " + TraceSchema.Traces.BY_USER_INDEX + " ON " + TraceSchema.Traces.FULL_NAME);
    }
    SchemaInitializer.Result result = initialize(WEEK);
    assertEquals(Arrays.asList("PHOENIX_TRACE.TRACES_BY_USER"), result.created());
    assertTrue(result.ttlChanges().isEmpty());
    assertAllTtls(WEEK);
  }

  @Test
  public void testQueriesUseTheIndexes() throws Exception {
    initialize(WEEK);
    String bySession = explain("SELECT TRACE_ID, START_NS, SERVICE, ROOT_NAME, DURATION_NS, ERROR,"
      + " PHOENIX_USER, TENANT_ID FROM PHOENIX_TRACE.TRACES WHERE SESSION_ID = 42");
    assertTrue(bySession, bySession.contains("PHOENIX_TRACE.TRACES_BY_SESSION"));
    assertTrue(bySession, bySession.contains("RANGE SCAN"));

    String byUser = explain("SELECT TRACE_ID, START_NS, SERVICE, ROOT_NAME, DURATION_NS, ERROR,"
      + " TENANT_ID, SESSION_ID FROM PHOENIX_TRACE.TRACES WHERE PHOENIX_USER = 'alice'"
      + " ORDER BY START_NS DESC LIMIT 50");
    assertTrue(byUser, byUser.contains("PHOENIX_TRACE.TRACES_BY_USER"));
    assertTrue(byUser, byUser.contains("RANGE SCAN"));
    assertFalse(byUser, byUser.contains("SORTED BY"));

    String byId = explain(
      "SELECT START_NS, PHOENIX_USER FROM PHOENIX_TRACE.TRACES WHERE TRACE_ID = ?", id(16, 1));
    assertTrue(byId, byId.contains("PHOENIX_TRACE.TRACES_BY_ID"));
    assertTrue(byId, byId.contains("RANGE SCAN"));
  }

  @Test
  public void testSpanWithJsonColumnsRoundTrips() throws Exception {
    initialize(WEEK);
    byte[] traceId = id(16, 10);
    byte[] spanId = id(8, 40);
    byte[] parentId = id(8, 60);
    long start = EnvironmentEdgeManager.currentTimeMillis() * 1000000L;
    RawBsonDocument attrs = RawBsonDocument.parse(new Document().append("db.system", "phoenix")
      .append("db.statement", "SELECT 1").append("rows", 3L).toJson());
    RawBsonDocument resource =
      RawBsonDocument.parse(new Document().append("service.name", "client").toJson());
    RawBsonDocument events = RawBsonDocument.parse(new Document()
      .append("events",
        Arrays.asList(new Document().append("name", "retry").append("time_ns", start + 5)))
      .toJson());
    try (PreparedStatement stmt = conn.prepareStatement("UPSERT INTO PHOENIX_TRACE.SPANS "
      + "(TRACE_ID, SPAN_ID, PARENT_ID, SERVICE, NAME, KIND, START_NS, DURATION_NS, STATUS, "
      + "STATUS_MSG, ATTRS, RESOURCE, EVENTS, INGEST_PRINCIPAL) "
      + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
      stmt.setBytes(1, traceId);
      stmt.setBytes(2, spanId);
      stmt.setBytes(3, parentId);
      stmt.setString(4, "client");
      stmt.setString(5, "executeQuery");
      stmt.setByte(6, (byte) 3);
      stmt.setLong(7, start);
      stmt.setLong(8, 1234L);
      stmt.setByte(9, (byte) 0);
      stmt.setString(10, null);
      stmt.setObject(11, attrs);
      stmt.setObject(12, resource);
      stmt.setObject(13, events);
      stmt.setString(14, "rs");
      assertEquals(1, stmt.executeUpdate());
    }
    conn.commit();

    try (PreparedStatement stmt = conn.prepareStatement("SELECT TRACE_ID, SPAN_ID, PARENT_ID, "
      + "SERVICE, NAME, KIND, START_NS, DURATION_NS, STATUS, STATUS_MSG, ATTRS, RESOURCE, EVENTS,"
      + " INGEST_PRINCIPAL FROM PHOENIX_TRACE.SPANS WHERE TRACE_ID = ? AND SPAN_ID = ?")) {
      stmt.setBytes(1, traceId);
      stmt.setBytes(2, spanId);
      try (ResultSet rs = stmt.executeQuery()) {
        assertTrue(rs.next());
        assertArrayEquals(traceId, rs.getBytes(1));
        assertArrayEquals(spanId, rs.getBytes(2));
        assertArrayEquals(parentId, rs.getBytes(3));
        assertEquals("client", rs.getString(4));
        assertEquals("executeQuery", rs.getString(5));
        assertEquals(3, rs.getByte(6));
        assertEquals(start, rs.getLong(7));
        assertEquals(1234L, rs.getLong(8));
        assertEquals(0, rs.getByte(9));
        assertNull(rs.getString(10));
        assertEquals(attrs.toJson(), ((RawBsonDocument) rs.getObject(11)).toJson());
        assertEquals(resource.toJson(), ((RawBsonDocument) rs.getObject(12)).toJson());
        assertEquals(events.toJson(), ((RawBsonDocument) rs.getObject(13)).toJson());
        assertEquals("rs", rs.getString(14));
        assertFalse(rs.next());
      }
    }
  }

  @Test
  public void testOpsCountColumn() throws Exception {
    initialize(WEEK);
    // MINUTE is the start of the minute in epoch milliseconds.
    long now = EnvironmentEdgeManager.currentTimeMillis();
    long minute = now - now % 60000L;
    byte[] hist = "histogram".getBytes(StandardCharsets.UTF_8);
    try (PreparedStatement stmt = conn.prepareStatement("UPSERT INTO PHOENIX_TRACE.OPS "
      + "(MINUTE, SERVICE, NAME, SERVER, COUNT, ERRORS, HIST) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
      for (int i = 0; i < 2; i++) {
        stmt.setLong(1, minute - i * 60000L);
        stmt.setString(2, "client");
        stmt.setString(3, "executeQuery");
        stmt.setString(4, "trace-a");
        stmt.setLong(5, 10L + i);
        stmt.setLong(6, i);
        stmt.setBytes(7, hist);
        stmt.executeUpdate();
      }
      // A second server has its own row in the same minute.
      stmt.setLong(1, minute);
      stmt.setString(2, "client");
      stmt.setString(3, "executeQuery");
      stmt.setString(4, "trace-b");
      stmt.setLong(5, 5L);
      stmt.setLong(6, 0L);
      stmt.setBytes(7, hist);
      stmt.executeUpdate();
    }
    conn.commit();
    try (PreparedStatement stmt = conn.prepareStatement("SELECT MINUTE, SERVER, COUNT, ERRORS, "
      + "HIST FROM PHOENIX_TRACE.OPS WHERE MINUTE >= ? AND SERVICE = ? ORDER BY MINUTE DESC, "
      + "SERVER")) {
      stmt.setLong(1, minute - 60000L);
      stmt.setString(2, "client");
      try (ResultSet rs = stmt.executeQuery()) {
        assertTrue(rs.next());
        assertEquals(minute, rs.getLong(1));
        assertEquals("trace-a", rs.getString(2));
        assertEquals(10L, rs.getLong(3));
        assertEquals(0L, rs.getLong(4));
        assertArrayEquals(hist, rs.getBytes(5));
        assertTrue(rs.next());
        assertEquals(minute, rs.getLong(1));
        assertEquals("trace-b", rs.getString(2));
        assertEquals(5L, rs.getLong(3));
        assertTrue(rs.next());
        assertEquals(minute - 60000L, rs.getLong(1));
        assertEquals("trace-a", rs.getString(2));
        assertEquals(11L, rs.getLong(3));
        assertEquals(1L, rs.getLong(4));
        assertFalse(rs.next());
      }
    }
    try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(
      "SELECT SUM(COUNT), SUM(ERRORS), COUNT(*) FROM PHOENIX_TRACE.OPS WHERE NAME = 'executeQuery'")) {
      assertTrue(rs.next());
      assertEquals(26L, rs.getLong(1));
      assertEquals(1L, rs.getLong(2));
      assertEquals(3L, rs.getLong(3));
    }
  }

  @Test
  public void testInitCommand() throws Exception {
    Configuration conf = new Configuration(config);
    conf.set(TraceServerConfig.RETENTION_DAYS_KEY, "3");
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    TraceServerMain main = new TraceServerMain(conf, new PrintStream(out, true, "UTF-8"),
      new PrintStream(err, true, "UTF-8"));

    assertEquals(TraceServerMain.EXIT_OK,
      main.run(new String[] { "init", "--jdbc-url", getUrl() }));
    String messages = new String(err.toByteArray(), StandardCharsets.UTF_8);
    for (String name : ALL_OBJECTS) {
      assertTrue(messages, messages.contains("Created " + name));
    }
    assertAllTtls(3 * DAY);

    err.reset();
    assertEquals(TraceServerMain.EXIT_OK,
      main.run(new String[] { "init", "--jdbc-url", getUrl(), "--retention-days", "5" }));
    messages = new String(err.toByteArray(), StandardCharsets.UTF_8);
    assertTrue(messages, messages.contains("Changed the TTL of " + TraceSchema.Spans.FULL_NAME));
    assertAllTtls(5 * DAY);

    err.reset();
    assertEquals(TraceServerMain.EXIT_OK,
      main.run(new String[] { "init", "--jdbc-url", getUrl(), "--retention-days", "5" }));
    messages = new String(err.toByteArray(), StandardCharsets.UTF_8);
    assertTrue(messages, messages.contains("Nothing changed"));
    assertEquals("", new String(out.toByteArray(), StandardCharsets.UTF_8));
  }
}
