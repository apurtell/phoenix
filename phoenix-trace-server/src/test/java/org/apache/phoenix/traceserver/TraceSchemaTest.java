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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Arrays;
import java.util.List;
import org.apache.hadoop.conf.Configuration;
import org.junit.Test;

public class TraceSchemaTest {

  private static final int WEEK = 7 * 86400;

  @Test
  public void testSpansDdl() {
    assertEquals(
      "CREATE TABLE IF NOT EXISTS PHOENIX_TRACE.SPANS (TRACE_ID BINARY(16) NOT NULL, "
        + "SPAN_ID BINARY(8) NOT NULL, PARENT_ID BINARY(8), SERVICE VARCHAR, NAME VARCHAR, "
        + "KIND TINYINT, START_NS BIGINT, DURATION_NS BIGINT, STATUS TINYINT, STATUS_MSG VARCHAR, "
        + "ATTRS JSON, RESOURCE JSON, EVENTS JSON, INGEST_PRINCIPAL VARCHAR, "
        + "CONSTRAINT PK PRIMARY KEY (TRACE_ID, SPAN_ID)) TTL = 604800",
      TraceSchema.createSpansTable(WEEK));
  }

  @Test
  public void testTracesDdl() {
    assertEquals(
      "CREATE TABLE IF NOT EXISTS PHOENIX_TRACE.TRACES (START_NS BIGINT NOT NULL, "
        + "TRACE_ID BINARY(16) NOT NULL, SERVICE VARCHAR, ROOT_NAME VARCHAR, DURATION_NS BIGINT, "
        + "ERROR BOOLEAN, PHOENIX_USER VARCHAR, TENANT_ID VARCHAR, SESSION_ID BIGINT, "
        + "CONSTRAINT PK PRIMARY KEY (START_NS DESC, TRACE_ID)) SALT_BUCKETS = 8, TTL = 604800",
      TraceSchema.createTracesTable(WEEK));
  }

  @Test
  public void testDeletedDdlHasFixedTtl() {
    String expected = "CREATE TABLE IF NOT EXISTS PHOENIX_TRACE.DELETED (TRACE_ID BINARY(16) "
      + "NOT NULL, DELETED_BY VARCHAR, DELETED_NS BIGINT, "
      + "CONSTRAINT PK PRIMARY KEY (TRACE_ID)) TTL = 86400";
    assertEquals(expected, TraceSchema.createDeletedTable());
    assertEquals(expected, TraceSchema.Table.DELETED.createDdl(WEEK));
    assertEquals(expected, TraceSchema.Table.DELETED.createDdl(3600));
    assertEquals(86400, TraceSchema.Table.DELETED.ttlSeconds(WEEK));
    assertEquals(TraceSchema.TtlPolicy.FIXED, TraceSchema.Table.DELETED.ttlPolicy());
  }

  @Test
  public void testOpsDdl() {
    assertEquals(
      "CREATE TABLE IF NOT EXISTS PHOENIX_TRACE.OPS (MINUTE BIGINT NOT NULL, "
        + "SERVICE VARCHAR NOT NULL, NAME VARCHAR NOT NULL, SERVER VARCHAR NOT NULL, "
        + "COUNT BIGINT, ERRORS BIGINT, HIST VARBINARY, "
        + "CONSTRAINT PK PRIMARY KEY (MINUTE DESC, SERVICE, NAME, SERVER)) TTL = 3600",
      TraceSchema.createOpsTable(3600));
  }

  @Test
  public void testIndexDdl() {
    assertEquals(
      "CREATE INDEX IF NOT EXISTS TRACES_BY_SESSION ON PHOENIX_TRACE.TRACES "
        + "(SESSION_ID) INCLUDE (SERVICE, ROOT_NAME, DURATION_NS, ERROR, PHOENIX_USER, TENANT_ID)",
      TraceSchema.Index.TRACES_BY_SESSION.createDdl());
    assertEquals("CREATE INDEX IF NOT EXISTS TRACES_BY_USER ON PHOENIX_TRACE.TRACES "
      + "(PHOENIX_USER, START_NS DESC) INCLUDE (SERVICE, ROOT_NAME, DURATION_NS, ERROR, "
      + "TENANT_ID, SESSION_ID)", TraceSchema.Index.TRACES_BY_USER.createDdl());
    assertEquals("CREATE INDEX IF NOT EXISTS TRACES_BY_ID ON PHOENIX_TRACE.TRACES "
      + "(TRACE_ID) INCLUDE (PHOENIX_USER)", TraceSchema.Index.TRACES_BY_ID.createDdl());
    for (TraceSchema.Index index : TraceSchema.Index.values()) {
      assertEquals(TraceSchema.Table.TRACES, index.table());
      assertEquals("PHOENIX_TRACE." + index.indexName(), index.fullName());
      assertFalse(index.createDdl(), index.createDdl().contains("TTL"));
    }
    assertEquals(Arrays.asList(TraceSchema.Index.values()), TraceSchema.Table.TRACES.indexes());
    assertTrue(TraceSchema.Table.SPANS.indexes().isEmpty());
    assertTrue(TraceSchema.Table.DELETED.indexes().isEmpty());
    assertTrue(TraceSchema.Table.OPS.indexes().isEmpty());
  }

  @Test
  public void testColumnModel() {
    TraceSchema.Table traces = TraceSchema.Table.TRACES;
    assertEquals(Arrays.asList("START_NS", "TRACE_ID"), traces.primaryKey());
    TraceSchema.Column traceId = traces.findColumn("TRACE_ID");
    assertEquals("BINARY(16)", traceId.type());
    assertEquals("BINARY", traceId.typeName());
    assertEquals(Integer.valueOf(16), traceId.maxLength());
    assertTrue(traceId.isNotNull());
    assertEquals("VARCHAR", traces.findColumn("SERVICE").type());
    assertFalse(traces.findColumn("SERVICE").isNotNull());
    assertEquals(null, traces.findColumn("NO_SUCH_COLUMN"));
    assertEquals(9, traces.columns().size());
    assertEquals(Arrays.asList("MINUTE", "SERVICE", "NAME", "SERVER"),
      TraceSchema.Table.OPS.primaryKey());
    // An index key holds the indexed columns, then the table key columns that are not indexed.
    assertEquals(Arrays.asList("TRACE_ID", "START_NS"),
      TraceSchema.Index.TRACES_BY_ID.keyColumns());
    assertEquals(Arrays.asList("PHOENIX_USER", "START_NS"),
      TraceSchema.Index.TRACES_BY_USER.indexedColumns());
    assertEquals(Arrays.asList("PHOENIX_USER", "START_NS", "TRACE_ID"),
      TraceSchema.Index.TRACES_BY_USER.keyColumns());
    assertEquals(Arrays.asList("PHOENIX_USER"), TraceSchema.Index.TRACES_BY_ID.includedColumns());
    for (TraceSchema.Index index : TraceSchema.Index.values()) {
      for (String name : index.includedColumns()) {
        assertTrue(name, index.table().findColumn(name) != null);
      }
      for (String name : index.keyColumns()) {
        assertTrue(name, index.table().findColumn(name) != null);
      }
    }
  }

  @Test
  public void testAlterTtl() {
    assertEquals("ALTER TABLE PHOENIX_TRACE.SPANS SET TTL = 172800",
      TraceSchema.alterTtl(TraceSchema.Table.SPANS, 172800));
    assertEquals("ALTER TABLE PHOENIX_TRACE.DELETED SET TTL = 86400",
      TraceSchema.alterTtl(TraceSchema.Table.DELETED, 86400));
  }

  @Test
  public void testRetentionTablesUseRetention() {
    for (TraceSchema.Table table : new TraceSchema.Table[] { TraceSchema.Table.SPANS,
      TraceSchema.Table.TRACES, TraceSchema.Table.OPS }) {
      assertEquals(TraceSchema.TtlPolicy.RETENTION, table.ttlPolicy());
      assertEquals(12345, table.ttlSeconds(12345));
      assertTrue(table.createDdl(12345), table.createDdl(12345).endsWith("TTL = 12345"));
      assertEquals("PHOENIX_TRACE." + table.tableName(), table.fullName());
    }
  }

  @Test
  public void testDdlStatementOrder() {
    List<String> plain = TraceSchema.ddlStatements(WEEK, false);
    assertEquals(7, plain.size());
    assertTrue(plain.get(0).startsWith("CREATE TABLE IF NOT EXISTS PHOENIX_TRACE.SPANS "));
    assertTrue(plain.get(1).startsWith("CREATE TABLE IF NOT EXISTS PHOENIX_TRACE.TRACES "));
    assertTrue(plain.get(2).startsWith("CREATE INDEX IF NOT EXISTS TRACES_BY_SESSION "));
    assertTrue(plain.get(3).startsWith("CREATE INDEX IF NOT EXISTS TRACES_BY_USER "));
    assertTrue(plain.get(4).startsWith("CREATE INDEX IF NOT EXISTS TRACES_BY_ID "));
    assertTrue(plain.get(5).startsWith("CREATE TABLE IF NOT EXISTS PHOENIX_TRACE.DELETED "));
    assertTrue(plain.get(6).startsWith("CREATE TABLE IF NOT EXISTS PHOENIX_TRACE.OPS "));
    for (String ddl : plain) {
      assertFalse(ddl, ddl.contains("GRANT"));
      assertFalse(ddl, ddl.contains("?"));
    }
    List<String> mapped = TraceSchema.ddlStatements(WEEK, true);
    assertEquals(8, mapped.size());
    assertEquals("CREATE SCHEMA IF NOT EXISTS PHOENIX_TRACE", mapped.get(0));
    assertEquals(plain, mapped.subList(1, mapped.size()));
  }

  @Test
  public void testTableNames() {
    assertEquals(Arrays.asList("SPANS", "TRACES", "DELETED", "OPS"), TraceSchema.tableNames());
  }

  @Test
  public void testRetentionConfig() {
    Configuration conf = new Configuration(false);
    assertEquals(7 * 86400, TraceServerConfig.retentionSeconds(conf));
    conf.set(TraceServerConfig.RETENTION_DAYS_KEY, " 2 ");
    assertEquals(2 * 86400, TraceServerConfig.retentionSeconds(conf));
    assertEquals(TraceServerConfig.MAX_RETENTION_DAYS * 86400,
      TraceServerConfig.retentionDaysToSeconds(TraceServerConfig.MAX_RETENTION_DAYS));
    for (String bad : new String[] { "0", "-1", "x", "1.5",
      String.valueOf(TraceServerConfig.MAX_RETENTION_DAYS + 1) }) {
      conf.set(TraceServerConfig.RETENTION_DAYS_KEY, bad);
      try {
        TraceServerConfig.retentionSeconds(conf);
        fail("The retention must fail: " + bad);
      } catch (IllegalArgumentException e) {
        assertTrue(e.getMessage(), e.getMessage().contains(TraceServerConfig.RETENTION_DAYS_KEY));
      }
    }
  }

  @Test
  public void testConnectionPropertiesDisableTracing() {
    assertEquals("never",
      TraceServerConfig.connectionProperties().getProperty("phoenix.trace.frequency"));
  }
}
