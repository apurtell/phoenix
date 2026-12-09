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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Names and DDL of the trace tables in the PHOENIX_TRACE schema. The schema initializer and the
 * trace server use the same definitions, so the queries always match the tables.
 * <p>
 * All DDL uses IF NOT EXISTS. DDL takes no bind parameters, so each TTL is a literal number of
 * seconds. The indexes have INCLUDE columns, so they cover the trace server queries and the
 * optimizer selects them. The indexes get the TTL of their table.
 */
public final class TraceSchema {

  /** The schema that holds all trace tables. */
  public static final String SCHEMA = "PHOENIX_TRACE";

  /** Number of salt buckets of the TRACES table. */
  public static final int TRACES_SALT_BUCKETS = 8;

  /** Fixed TTL of the DELETED table, in seconds. It is longer than any exporter retry window. */
  public static final int DELETED_TTL_SECONDS = 86400;

  /** One row per span. */
  public static final class Spans {
    public static final String TABLE = "SPANS";
    public static final String FULL_NAME = SCHEMA + "." + TABLE;
    public static final String TRACE_ID = "TRACE_ID";
    public static final String SPAN_ID = "SPAN_ID";
    public static final String PARENT_ID = "PARENT_ID";
    public static final String SERVICE = "SERVICE";
    public static final String NAME = "NAME";
    public static final String KIND = "KIND";
    public static final String START_NS = "START_NS";
    public static final String DURATION_NS = "DURATION_NS";
    public static final String STATUS = "STATUS";
    public static final String STATUS_MSG = "STATUS_MSG";
    public static final String ATTRS = "ATTRS";
    public static final String RESOURCE = "RESOURCE";
    public static final String EVENTS = "EVENTS";
    public static final String INGEST_PRINCIPAL = "INGEST_PRINCIPAL";

    private Spans() {
    }
  }

  /** One row per root span. This table drives the trace list and the trace search. */
  public static final class Traces {
    public static final String TABLE = "TRACES";
    public static final String FULL_NAME = SCHEMA + "." + TABLE;
    public static final String START_NS = "START_NS";
    public static final String TRACE_ID = "TRACE_ID";
    public static final String SERVICE = "SERVICE";
    public static final String ROOT_NAME = "ROOT_NAME";
    public static final String DURATION_NS = "DURATION_NS";
    public static final String ERROR = "ERROR";
    public static final String PHOENIX_USER = "PHOENIX_USER";
    public static final String TENANT_ID = "TENANT_ID";
    public static final String SESSION_ID = "SESSION_ID";

    /** Index for the lookup of all traces of one TRACE ON session. */
    public static final String BY_SESSION_INDEX = "TRACES_BY_SESSION";
    /** Index for the trace list of one user, newest first. */
    public static final String BY_USER_INDEX = "TRACES_BY_USER";
    /** Index for the lookup of one trace by its id, for scope checks and deletion. */
    public static final String BY_ID_INDEX = "TRACES_BY_ID";

    private Traces() {
    }
  }

  /** Trace ids that an administrator deleted. The writer drops late spans for these ids. */
  public static final class Deleted {
    public static final String TABLE = "DELETED";
    public static final String FULL_NAME = SCHEMA + "." + TABLE;
    public static final String TRACE_ID = "TRACE_ID";
    public static final String DELETED_BY = "DELETED_BY";
    public static final String DELETED_NS = "DELETED_NS";

    private Deleted() {
    }
  }

  /** Per-minute rollups of call counts, error counts and latency histograms. */
  public static final class Ops {
    public static final String TABLE = "OPS";
    public static final String FULL_NAME = SCHEMA + "." + TABLE;
    public static final String MINUTE = "MINUTE";
    public static final String SERVICE = "SERVICE";
    public static final String NAME = "NAME";
    public static final String COUNT = "COUNT";
    public static final String ERRORS = "ERRORS";
    public static final String HIST = "HIST";

    private Ops() {
    }
  }

  /** How a table gets its TTL. */
  public enum TtlPolicy {
    /** The TTL is the configured retention. */
    RETENTION,
    /** The TTL is a fixed value that does not depend on the configuration. */
    FIXED
  }

  /** A trace table, in the order of creation. */
  public enum Table {
    SPANS(Spans.TABLE, TtlPolicy.RETENTION),
    TRACES(Traces.TABLE, TtlPolicy.RETENTION),
    DELETED(Deleted.TABLE, TtlPolicy.FIXED),
    OPS(Ops.TABLE, TtlPolicy.RETENTION);

    private final String tableName;
    private final TtlPolicy ttlPolicy;

    Table(String tableName, TtlPolicy ttlPolicy) {
      this.tableName = tableName;
      this.ttlPolicy = ttlPolicy;
    }

    public String tableName() {
      return tableName;
    }

    public String fullName() {
      return SCHEMA + "." + tableName;
    }

    public TtlPolicy ttlPolicy() {
      return ttlPolicy;
    }

    /** Returns the TTL in seconds that this table must have for the given retention. */
    public int ttlSeconds(int retentionSeconds) {
      return ttlPolicy == TtlPolicy.FIXED ? DELETED_TTL_SECONDS : retentionSeconds;
    }

    /** Returns the CREATE TABLE statement for the given retention. */
    public String createDdl(int retentionSeconds) {
      int ttl = ttlSeconds(retentionSeconds);
      switch (this) {
        case SPANS:
          return createSpansTable(ttl);
        case TRACES:
          return createTracesTable(ttl);
        case DELETED:
          return createDeletedTable();
        case OPS:
          return createOpsTable(ttl);
        default:
          throw new IllegalStateException("Unknown table " + this);
      }
    }

    /** Returns the indexes of this table, in the order of creation. */
    public List<Index> indexes() {
      List<Index> result = new ArrayList<>();
      for (Index index : Index.values()) {
        if (index.table() == this) {
          result.add(index);
        }
      }
      return Collections.unmodifiableList(result);
    }
  }

  /** A secondary index on a trace table. */
  public enum Index {
    TRACES_BY_SESSION(Traces.BY_SESSION_INDEX, Table.TRACES,
      "(" + Traces.SESSION_ID + ") INCLUDE (" + Traces.SERVICE + ", " + Traces.ROOT_NAME + ", "
        + Traces.DURATION_NS + ", " + Traces.ERROR + ", " + Traces.PHOENIX_USER + ", "
        + Traces.TENANT_ID + ")"),
    TRACES_BY_USER(Traces.BY_USER_INDEX, Table.TRACES,
      "(" + Traces.PHOENIX_USER + ", " + Traces.START_NS + " DESC) INCLUDE (" + Traces.SERVICE
        + ", " + Traces.ROOT_NAME + ", " + Traces.DURATION_NS + ", " + Traces.ERROR + ", "
        + Traces.TENANT_ID + ", " + Traces.SESSION_ID + ")"),
    TRACES_BY_ID(Traces.BY_ID_INDEX, Table.TRACES,
      "(" + Traces.TRACE_ID + ") INCLUDE (" + Traces.PHOENIX_USER + ")");

    private final String indexName;
    private final Table table;
    private final String columns;

    Index(String indexName, Table table, String columns) {
      this.indexName = indexName;
      this.table = table;
      this.columns = columns;
    }

    public String indexName() {
      return indexName;
    }

    public String fullName() {
      return SCHEMA + "." + indexName;
    }

    public Table table() {
      return table;
    }

    /** Returns the CREATE INDEX statement. The index gets the TTL of its table. */
    public String createDdl() {
      return "CREATE INDEX IF NOT EXISTS " + indexName + " ON " + table.fullName() + " " + columns;
    }
  }

  private TraceSchema() {
  }

  /**
   * Returns the CREATE SCHEMA statement. Phoenix accepts it only when namespace mapping is enabled.
   */
  public static String createSchema() {
    return "CREATE SCHEMA IF NOT EXISTS " + SCHEMA;
  }

  public static String createSpansTable(int ttlSeconds) {
    return "CREATE TABLE IF NOT EXISTS " + Spans.FULL_NAME + " (" + Spans.TRACE_ID
      + " BINARY(16) NOT NULL, " + Spans.SPAN_ID + " BINARY(8) NOT NULL, " + Spans.PARENT_ID
      + " BINARY(8), " + Spans.SERVICE + " VARCHAR, " + Spans.NAME + " VARCHAR, " + Spans.KIND
      + " TINYINT, " + Spans.START_NS + " BIGINT, " + Spans.DURATION_NS + " BIGINT, " + Spans.STATUS
      + " TINYINT, " + Spans.STATUS_MSG + " VARCHAR, " + Spans.ATTRS + " JSON, " + Spans.RESOURCE
      + " JSON, " + Spans.EVENTS + " JSON, " + Spans.INGEST_PRINCIPAL
      + " VARCHAR, CONSTRAINT PK PRIMARY KEY (" + Spans.TRACE_ID + ", " + Spans.SPAN_ID
      + ")) TTL = " + ttlSeconds;
  }

  public static String createTracesTable(int ttlSeconds) {
    return "CREATE TABLE IF NOT EXISTS " + Traces.FULL_NAME + " (" + Traces.START_NS
      + " BIGINT NOT NULL, " + Traces.TRACE_ID + " BINARY(16) NOT NULL, " + Traces.SERVICE
      + " VARCHAR, " + Traces.ROOT_NAME + " VARCHAR, " + Traces.DURATION_NS + " BIGINT, "
      + Traces.ERROR + " BOOLEAN, " + Traces.PHOENIX_USER + " VARCHAR, " + Traces.TENANT_ID
      + " VARCHAR, " + Traces.SESSION_ID + " BIGINT, CONSTRAINT PK PRIMARY KEY (" + Traces.START_NS
      + " DESC, " + Traces.TRACE_ID + ")) SALT_BUCKETS = " + TRACES_SALT_BUCKETS + ", TTL = "
      + ttlSeconds;
  }

  public static String createDeletedTable() {
    return "CREATE TABLE IF NOT EXISTS " + Deleted.FULL_NAME + " (" + Deleted.TRACE_ID
      + " BINARY(16) NOT NULL, " + Deleted.DELETED_BY + " VARCHAR, " + Deleted.DELETED_NS
      + " BIGINT, CONSTRAINT PK PRIMARY KEY (" + Deleted.TRACE_ID + ")) TTL = "
      + DELETED_TTL_SECONDS;
  }

  public static String createOpsTable(int ttlSeconds) {
    return "CREATE TABLE IF NOT EXISTS " + Ops.FULL_NAME + " (" + Ops.MINUTE + " BIGINT NOT NULL, "
      + Ops.SERVICE + " VARCHAR NOT NULL, " + Ops.NAME + " VARCHAR NOT NULL, " + Ops.COUNT
      + " BIGINT, " + Ops.ERRORS + " BIGINT, " + Ops.HIST
      + " VARBINARY, CONSTRAINT PK PRIMARY KEY (" + Ops.MINUTE + " DESC, " + Ops.SERVICE + ", "
      + Ops.NAME + ")) TTL = " + ttlSeconds;
  }

  /** Returns the statement that sets the TTL of a table. Phoenix applies it to the indexes too. */
  public static String alterTtl(Table table, int ttlSeconds) {
    return "ALTER TABLE " + table.fullName() + " SET TTL = " + ttlSeconds;
  }

  /**
   * Returns all DDL statements in the order of creation.
   * @param retentionSeconds the TTL of the tables that follow the retention
   * @param namespaceMapped  true if Phoenix maps schemas to HBase namespaces
   */
  public static List<String> ddlStatements(int retentionSeconds, boolean namespaceMapped) {
    List<String> result = new ArrayList<>();
    if (namespaceMapped) {
      result.add(createSchema());
    }
    for (Table table : Table.values()) {
      result.add(table.createDdl(retentionSeconds));
      for (Index index : table.indexes()) {
        result.add(index.createDdl());
      }
    }
    return Collections.unmodifiableList(result);
  }

  /** Returns the names of all trace tables, in the order of creation. */
  public static List<String> tableNames() {
    List<String> result = new ArrayList<>();
    for (Table table : Table.values()) {
      result.add(table.tableName());
    }
    return Collections.unmodifiableList(result);
  }
}
