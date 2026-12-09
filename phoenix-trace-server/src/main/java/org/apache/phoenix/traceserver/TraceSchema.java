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
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Names and DDL of the trace tables in the PHOENIX_TRACE schema. The schema initializer and the
 * trace server use the same definitions, so the queries always match the tables.
 * <p>
 * All DDL uses IF NOT EXISTS. DDL takes no bind parameters, so each TTL is a literal number of
 * seconds. The indexes have INCLUDE columns, so they cover the trace server queries and the
 * optimizer selects them. The indexes get the TTL of their table.
 * <p>
 * The column definitions here are the only source of the DDL and of the startup schema check. Thus
 * the check always expects the columns that {@code init} creates.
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

  /**
   * Per-minute rollups of call counts, error counts and latency histograms. Each trace server
   * writes only its own rows, so many servers can share the table. A reader adds the rows of all
   * servers.
   * <p>
   * Each server keeps at most 1000 service and operation keys per minute. The cap applies to each
   * server alone, so a minute can hold up to 1000 keys from each server. The API adds the rows of
   * all servers for each key.
   */
  public static final class Ops {
    public static final String TABLE = "OPS";
    public static final String FULL_NAME = SCHEMA + "." + TABLE;
    /** The start of the minute, in milliseconds since the epoch. */
    public static final String MINUTE = "MINUTE";
    public static final String SERVICE = "SERVICE";
    public static final String NAME = "NAME";
    /** The id of the trace server that writes the row. */
    public static final String SERVER = "SERVER";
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

  /** A column of a trace table, as the DDL declares it. */
  public static final class Column {
    private final String name;
    private final String typeName;
    private final Integer maxLength;
    private final boolean notNull;

    Column(String name, String typeName, Integer maxLength, boolean notNull) {
      this.name = name;
      this.typeName = typeName;
      this.maxLength = maxLength;
      this.notNull = notNull;
    }

    public String name() {
      return name;
    }

    /** Returns the SQL type name without the length, for example BINARY or VARCHAR. */
    public String typeName() {
      return typeName;
    }

    /** Returns the fixed length of a BINARY column, or null for a type with no length. */
    public Integer maxLength() {
      return maxLength;
    }

    /** Returns the type as the DDL gives it, for example BINARY(16). */
    public String type() {
      return maxLength == null ? typeName : typeName + "(" + maxLength + ")";
    }

    public boolean isNotNull() {
      return notNull;
    }

    String ddl() {
      return name + " " + type() + (notNull ? " NOT NULL" : "");
    }
  }

  private static Column column(String name, String typeName) {
    return new Column(name, typeName, null, false);
  }

  private static Column binary(String name, int length, boolean notNull) {
    return new Column(name, "BINARY", length, notNull);
  }

  private static Column notNull(String name, String typeName) {
    return new Column(name, typeName, null, true);
  }

  /** Returns a key part of a DDL: the column name, with DESC for a descending part. */
  private static String desc(String name) {
    return name + " DESC";
  }

  /** Returns the column name of a key part of a DDL. */
  private static String keyName(String part) {
    int space = part.indexOf(' ');
    return space < 0 ? part : part.substring(0, space);
  }

  private static List<String> keyNames(List<String> parts) {
    List<String> names = new ArrayList<>(parts.size());
    for (String part : parts) {
      names.add(keyName(part));
    }
    return Collections.unmodifiableList(names);
  }

  /** A trace table, in the order of creation. */
  public enum Table {
    SPANS(Spans.TABLE, TtlPolicy.RETENTION, "",
      Arrays.asList(binary(Spans.TRACE_ID, 16, true), binary(Spans.SPAN_ID, 8, true),
        binary(Spans.PARENT_ID, 8, false), column(Spans.SERVICE, "VARCHAR"),
        column(Spans.NAME, "VARCHAR"), column(Spans.KIND, "TINYINT"),
        column(Spans.START_NS, "BIGINT"), column(Spans.DURATION_NS, "BIGINT"),
        column(Spans.STATUS, "TINYINT"), column(Spans.STATUS_MSG, "VARCHAR"),
        column(Spans.ATTRS, "JSON"), column(Spans.RESOURCE, "JSON"), column(Spans.EVENTS, "JSON"),
        column(Spans.INGEST_PRINCIPAL, "VARCHAR")),
      Arrays.asList(Spans.TRACE_ID, Spans.SPAN_ID)),
    TRACES(Traces.TABLE, TtlPolicy.RETENTION, "SALT_BUCKETS = " + TRACES_SALT_BUCKETS + ", ",
      Arrays.asList(notNull(Traces.START_NS, "BIGINT"), binary(Traces.TRACE_ID, 16, true),
        column(Traces.SERVICE, "VARCHAR"), column(Traces.ROOT_NAME, "VARCHAR"),
        column(Traces.DURATION_NS, "BIGINT"), column(Traces.ERROR, "BOOLEAN"),
        column(Traces.PHOENIX_USER, "VARCHAR"), column(Traces.TENANT_ID, "VARCHAR"),
        column(Traces.SESSION_ID, "BIGINT")),
      Arrays.asList(desc(Traces.START_NS), Traces.TRACE_ID)),
    DELETED(Deleted.TABLE, TtlPolicy.FIXED, "",
      Arrays.asList(binary(Deleted.TRACE_ID, 16, true), column(Deleted.DELETED_BY, "VARCHAR"),
        column(Deleted.DELETED_NS, "BIGINT")),
      Arrays.asList(Deleted.TRACE_ID)),
    OPS(Ops.TABLE, TtlPolicy.RETENTION, "",
      Arrays.asList(notNull(Ops.MINUTE, "BIGINT"), notNull(Ops.SERVICE, "VARCHAR"),
        notNull(Ops.NAME, "VARCHAR"), notNull(Ops.SERVER, "VARCHAR"), column(Ops.COUNT, "BIGINT"),
        column(Ops.ERRORS, "BIGINT"), column(Ops.HIST, "VARBINARY")),
      Arrays.asList(desc(Ops.MINUTE), Ops.SERVICE, Ops.NAME, Ops.SERVER));

    private final String tableName;
    private final TtlPolicy ttlPolicy;
    /** The table options before the TTL. Each option ends with a comma and a space. */
    private final String options;
    private final List<Column> columns;
    /** The parts of the primary key as the DDL gives them, in key order. */
    private final List<String> keyParts;

    Table(String tableName, TtlPolicy ttlPolicy, String options, List<Column> columns,
      List<String> keyParts) {
      this.tableName = tableName;
      this.ttlPolicy = ttlPolicy;
      this.options = options;
      this.columns = Collections.unmodifiableList(columns);
      this.keyParts = Collections.unmodifiableList(keyParts);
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

    /** Returns the columns in the order of the DDL. */
    public List<Column> columns() {
      return columns;
    }

    /** Returns the column with this name, or null if the table has no such column. */
    public Column findColumn(String name) {
      for (Column c : columns) {
        if (c.name().equals(name)) {
          return c;
        }
      }
      return null;
    }

    /** Returns the names of the primary key columns, in key order. */
    public List<String> primaryKey() {
      return keyNames(keyParts);
    }

    /** Returns the TTL in seconds that this table must have for the given retention. */
    public int ttlSeconds(int retentionSeconds) {
      return ttlPolicy == TtlPolicy.FIXED ? DELETED_TTL_SECONDS : retentionSeconds;
    }

    /** Returns the CREATE TABLE statement for the given retention. */
    public String createDdl(int retentionSeconds) {
      List<String> definitions = new ArrayList<>(columns.size());
      for (Column c : columns) {
        definitions.add(c.ddl());
      }
      return "CREATE TABLE IF NOT EXISTS " + fullName() + " (" + String.join(", ", definitions)
        + ", CONSTRAINT PK PRIMARY KEY (" + String.join(", ", keyParts) + ")) " + options + "TTL = "
        + ttlSeconds(retentionSeconds);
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
    TRACES_BY_SESSION(Traces.BY_SESSION_INDEX, Table.TRACES, Arrays.asList(Traces.SESSION_ID),
      Arrays.asList(Traces.SERVICE, Traces.ROOT_NAME, Traces.DURATION_NS, Traces.ERROR,
        Traces.PHOENIX_USER, Traces.TENANT_ID)),
    TRACES_BY_USER(Traces.BY_USER_INDEX, Table.TRACES,
      Arrays.asList(Traces.PHOENIX_USER, desc(Traces.START_NS)),
      Arrays.asList(Traces.SERVICE, Traces.ROOT_NAME, Traces.DURATION_NS, Traces.ERROR,
        Traces.TENANT_ID, Traces.SESSION_ID)),
    TRACES_BY_ID(Traces.BY_ID_INDEX, Table.TRACES, Arrays.asList(Traces.TRACE_ID),
      Arrays.asList(Traces.PHOENIX_USER));

    private final String indexName;
    private final Table table;
    /** The indexed columns as the DDL gives them, in key order. */
    private final List<String> keyParts;
    private final List<String> included;

    Index(String indexName, Table table, List<String> keyParts, List<String> included) {
      this.indexName = indexName;
      this.table = table;
      this.keyParts = Collections.unmodifiableList(keyParts);
      this.included = Collections.unmodifiableList(included);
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

    /** Returns the names of the indexed columns, in key order. */
    public List<String> indexedColumns() {
      return keyNames(keyParts);
    }

    /** Returns the names of the INCLUDE columns. */
    public List<String> includedColumns() {
      return included;
    }

    /**
     * Returns the names of the row key columns of the index, in key order. Phoenix puts the indexed
     * columns first, and then the primary key columns of the table that are not indexed.
     */
    public List<String> keyColumns() {
      List<String> result = new ArrayList<>(indexedColumns());
      for (String name : table.primaryKey()) {
        if (!result.contains(name)) {
          result.add(name);
        }
      }
      return Collections.unmodifiableList(result);
    }

    /** Returns the CREATE INDEX statement. The index gets the TTL of its table. */
    public String createDdl() {
      return "CREATE INDEX IF NOT EXISTS " + indexName + " ON " + table.fullName() + " ("
        + String.join(", ", keyParts) + ") INCLUDE (" + String.join(", ", included) + ")";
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
    return Table.SPANS.createDdl(ttlSeconds);
  }

  public static String createTracesTable(int ttlSeconds) {
    return Table.TRACES.createDdl(ttlSeconds);
  }

  public static String createDeletedTable() {
    return Table.DELETED.createDdl(DELETED_TTL_SECONDS);
  }

  public static String createOpsTable(int ttlSeconds) {
    return Table.OPS.createDdl(ttlSeconds);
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
