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

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.apache.hadoop.hbase.client.ColumnFamilyDescriptor;
import org.apache.hadoop.hbase.client.TableDescriptor;
import org.apache.phoenix.jdbc.PhoenixConnection;
import org.apache.phoenix.query.QueryServices;
import org.apache.phoenix.query.QueryServicesOptions;
import org.apache.phoenix.schema.PTable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Creates the trace tables and indexes, and keeps their TTL equal to the configured retention.
 * <p>
 * The initializer creates only the objects that do not exist. It does not run CREATE on an existing
 * table, because Phoenix can then change the HBase table descriptor. For an existing table, it
 * reads the TTL of the table and of its indexes from the HBase table descriptors. Phoenix keeps a
 * literal table TTL there. The initializer issues ALTER TABLE only when a TTL differs from the
 * target, because an ALTER can make HBase reopen the regions of the table. Phoenix applies the new
 * TTL to the indexes of the table too.
 * <p>
 * The initializer issues no GRANT statements.
 * <p>
 * The startup check of the daemon also reads the columns of each table and index from the catalog.
 * It compares them with the definitions in {@link TraceSchema}. The initializer does not repair a
 * wrong column, because a CREATE with IF NOT EXISTS does not change an existing table.
 */
public class SchemaInitializer {

  private static final Logger LOGGER = LoggerFactory.getLogger(SchemaInitializer.class);

  /**
   * A change of the TTL of one table and its indexes. The old TTL is the first value that differs
   * from the target, from the table or from one of its indexes.
   */
  public static final class TtlChange {
    private final String table;
    private final int oldTtlSeconds;
    private final int newTtlSeconds;

    TtlChange(String table, int oldTtlSeconds, int newTtlSeconds) {
      this.table = table;
      this.oldTtlSeconds = oldTtlSeconds;
      this.newTtlSeconds = newTtlSeconds;
    }

    public String table() {
      return table;
    }

    public int oldTtlSeconds() {
      return oldTtlSeconds;
    }

    public int newTtlSeconds() {
      return newTtlSeconds;
    }

    @Override
    public String toString() {
      return "Changed the TTL of " + table + " from " + oldTtlSeconds + " to " + newTtlSeconds
        + " seconds";
    }
  }

  /** What one run of the initializer did. */
  public static final class Result {
    private final List<String> created = new ArrayList<>();
    private final List<TtlChange> ttlChanges = new ArrayList<>();

    /** Returns the full names of the tables and indexes that this run created, in order. */
    public List<String> created() {
      return Collections.unmodifiableList(created);
    }

    /** Returns the TTL changes that this run made, in order. Each one is one ALTER TABLE. */
    public List<TtlChange> ttlChanges() {
      return Collections.unmodifiableList(ttlChanges);
    }

    /** Returns true if this run changed nothing. */
    public boolean isNoOp() {
      return created.isEmpty() && ttlChanges.isEmpty();
    }
  }

  /** The result of the startup check. */
  public static final class Check {
    private final List<String> missing;
    private final List<String> wrongColumns;

    Check(List<String> missing, List<String> wrongColumns) {
      this.missing = Collections.unmodifiableList(new ArrayList<>(missing));
      this.wrongColumns = Collections.unmodifiableList(new ArrayList<>(wrongColumns));
    }

    /** Returns the full names of the tables and indexes that do not exist. */
    public List<String> missing() {
      return missing;
    }

    /** Returns one description for each column that is missing or wrong. */
    public List<String> wrongColumns() {
      return wrongColumns;
    }

    /** Returns true if all objects exist and all columns match. */
    public boolean isValid() {
      return missing.isEmpty() && wrongColumns.isEmpty();
    }

    /** Returns the message for the operator, or an empty string if the check found no problem. */
    public String message() {
      StringBuilder sb = new StringBuilder();
      if (!missing.isEmpty()) {
        sb.append("The trace schema is not complete. These objects do not exist: ")
          .append(String.join(", ", missing)).append(". Run 'traceserver.py init' first.");
      }
      if (!wrongColumns.isEmpty()) {
        if (sb.length() > 0) {
          sb.append(' ');
        }
        sb.append("The trace tables do not match this trace server: ")
          .append(String.join("; ", wrongColumns))
          .append(". Drop the trace tables and run 'traceserver.py init' again."
            + " The drop deletes the stored traces.");
      }
      return sb.toString();
    }
  }

  /** A column of a table or an index as the catalog gives it. */
  static final class CatalogColumn {
    private final String name;
    private final String typeName;
    private final Integer maxLength;
    private final boolean nullable;
    private final int keySeq;

    /**
     * @param name      the column name without a column family
     * @param maxLength the declared length, or null for a type with no length
     * @param keySeq    the position in the primary key from 1, or 0 if the column is not a key
     */
    CatalogColumn(String name, String typeName, Integer maxLength, boolean nullable, int keySeq) {
      this.name = name;
      this.typeName = typeName;
      this.maxLength = maxLength;
      this.nullable = nullable;
      this.keySeq = keySeq;
    }

    String name() {
      return name;
    }

    String type() {
      return maxLength == null ? typeName : typeName + "(" + maxLength + ")";
    }
  }

  /**
   * The cluster operations of the initializer. Production uses a Phoenix connection. Unit tests
   * supply a fake, so they can test the decisions without a cluster.
   */
  interface Catalog {
    /** Returns true if Phoenix maps schemas to HBase namespaces. */
    boolean isNamespaceMapped() throws SQLException;

    /** Returns true if a table or an index with this name exists in the trace schema. */
    boolean exists(String name) throws SQLException;

    /** Returns the TTL of each column family of the HBase table of a table or an index. */
    int[] columnFamilyTtls(String fullName) throws SQLException;

    /** Returns the columns of a table or an index in the trace schema. */
    List<CatalogColumn> columns(String name) throws SQLException;

    /** Runs one DDL statement. */
    void execute(String sql) throws SQLException;
  }

  private final Catalog catalog;

  /**
   * @param connection a Phoenix connection. The caller owns the connection and closes it.
   */
  public SchemaInitializer(Connection connection) {
    this(new JdbcCatalog(connection));
  }

  SchemaInitializer(Catalog catalog) {
    this.catalog = catalog;
  }

  /**
   * Creates the missing trace objects and makes the TTL of each table match its target.
   * @param retentionSeconds the TTL for the tables that follow the configured retention
   */
  public Result initialize(int retentionSeconds) throws SQLException {
    if (retentionSeconds <= 0) {
      throw new IllegalArgumentException("The retention must be positive: " + retentionSeconds);
    }
    Result result = new Result();
    if (catalog.isNamespaceMapped()) {
      catalog.execute(TraceSchema.createSchema());
    }
    for (TraceSchema.Table table : TraceSchema.Table.values()) {
      int targetTtl = table.ttlSeconds(retentionSeconds);
      if (!catalog.exists(table.tableName())) {
        catalog.execute(table.createDdl(retentionSeconds));
        result.created.add(table.fullName());
        LOGGER.info("Created {} with a TTL of {} seconds", table.fullName(), targetTtl);
      } else {
        int currentTtl = currentTtlSeconds(table.fullName(), targetTtl);
        // An index can differ from its table, for example after an earlier ALTER failed. The
        // ALTER of the table sets the TTL of its indexes too.
        for (TraceSchema.Index index : table.indexes()) {
          if (currentTtl == targetTtl && catalog.exists(index.indexName())) {
            currentTtl = currentTtlSeconds(index.fullName(), targetTtl);
          }
        }
        if (currentTtl != targetTtl) {
          catalog.execute(TraceSchema.alterTtl(table, targetTtl));
          TtlChange change = new TtlChange(table.fullName(), currentTtl, targetTtl);
          result.ttlChanges.add(change);
          LOGGER.info("Changed the TTL of {} from {} to {} seconds", table.fullName(), currentTtl,
            targetTtl);
        }
      }
      for (TraceSchema.Index index : table.indexes()) {
        if (!catalog.exists(index.indexName())) {
          catalog.execute(index.createDdl());
          result.created.add(index.fullName());
          LOGGER.info("Created the index {} on {}", index.fullName(), table.fullName());
        }
      }
    }
    return result;
  }

  /**
   * Returns the full names of the trace tables and indexes that do not exist. The method reads the
   * catalog and changes nothing, so the daemon can refuse to start without the schema.
   */
  public List<String> missing() throws SQLException {
    List<String> missing = new ArrayList<>();
    for (TraceSchema.Table table : TraceSchema.Table.values()) {
      if (!catalog.exists(table.tableName())) {
        missing.add(table.fullName());
      }
      for (TraceSchema.Index index : table.indexes()) {
        if (!catalog.exists(index.indexName())) {
          missing.add(index.fullName());
        }
      }
    }
    return missing;
  }

  /**
   * Checks the trace schema for the daemon start. The method finds the missing tables and indexes.
   * For each object that exists, it compares the columns with {@link TraceSchema}: the name, the
   * type, the null rule of a table column and the position in the primary key. It reads the catalog
   * and changes nothing.
   */
  public Check check() throws SQLException {
    List<String> missing = new ArrayList<>();
    List<String> wrong = new ArrayList<>();
    for (TraceSchema.Table table : TraceSchema.Table.values()) {
      if (catalog.exists(table.tableName())) {
        checkTable(table, wrong);
      } else {
        missing.add(table.fullName());
      }
      for (TraceSchema.Index index : table.indexes()) {
        if (catalog.exists(index.indexName())) {
          checkIndex(index, wrong);
        } else {
          missing.add(index.fullName());
        }
      }
    }
    return new Check(missing, wrong);
  }

  private void checkTable(TraceSchema.Table table, List<String> wrong) throws SQLException {
    Map<String, CatalogColumn> actual = byName(catalog.columns(table.tableName()));
    List<String> key = table.primaryKey();
    for (TraceSchema.Column column : table.columns()) {
      String where = table.fullName() + "." + column.name();
      CatalogColumn found = actual.get(column.name());
      if (found == null) {
        wrong.add(where + " does not exist");
        continue;
      }
      checkType(where, column, found, wrong);
      if (column.isNotNull() && found.nullable) {
        wrong.add(where + " allows null values, but it must be NOT NULL");
      } else if (!column.isNotNull() && !found.nullable) {
        wrong.add(where + " is NOT NULL, but it must allow null values");
      }
      checkKey(where, key.indexOf(column.name()) + 1, found.keySeq, wrong);
    }
  }

  /**
   * Checks the columns of an index. Phoenix changes the type and the null rule of some index
   * columns. An indexed column that allows null values can get a type with a variable width. Thus
   * the method does not check the type of such a column, and it does not check the null rules.
   */
  private void checkIndex(TraceSchema.Index index, List<String> wrong) throws SQLException {
    Map<String, CatalogColumn> actual = byName(catalog.columns(index.indexName()));
    List<String> key = index.keyColumns();
    Set<String> indexed = new HashSet<>(index.indexedColumns());
    List<String> expected = new ArrayList<>(key);
    expected.addAll(index.includedColumns());
    for (String name : expected) {
      String where = index.fullName() + "." + name;
      CatalogColumn found = actual.get(name);
      if (found == null) {
        wrong.add(where + " does not exist");
        continue;
      }
      TraceSchema.Column column = index.table().findColumn(name);
      if (!indexed.contains(name) || column.isNotNull()) {
        checkType(where, column, found, wrong);
      }
      checkKey(where, key.indexOf(name) + 1, found.keySeq, wrong);
    }
  }

  private static Map<String, CatalogColumn> byName(List<CatalogColumn> columns) {
    Map<String, CatalogColumn> result = new HashMap<>();
    for (CatalogColumn c : columns) {
      result.put(c.name, c);
    }
    return result;
  }

  private static void checkType(String where, TraceSchema.Column column, CatalogColumn found,
    List<String> wrong) {
    if (
      !column.typeName().equals(found.typeName)
        || !Objects.equals(column.maxLength(), found.maxLength)
    ) {
      wrong.add(
        where + " has the type " + found.type() + ", but it must have the type " + column.type());
    }
  }

  private static void checkKey(String where, int expected, int actual, List<String> wrong) {
    if (expected == actual) {
      return;
    }
    if (expected == 0) {
      wrong.add(where + " is in the primary key, but it must not be");
    } else if (actual == 0) {
      wrong.add(where + " is not in the primary key, but it must be key column " + expected);
    } else {
      wrong.add(where + " is key column " + actual + ", but it must be key column " + expected);
    }
  }

  /**
   * Returns the TTL of a table or an index. Phoenix keeps the same TTL in all column families. If a
   * family differs from the target, the method returns the TTL of that family, so the caller sets
   * the TTL again.
   */
  private int currentTtlSeconds(String fullName, int targetTtl) throws SQLException {
    int[] ttls = catalog.columnFamilyTtls(fullName);
    if (ttls.length == 0) {
      throw new SQLException("The HBase table of " + fullName + " has no column family");
    }
    for (int ttl : ttls) {
      if (ttl != targetTtl) {
        return ttl;
      }
    }
    return targetTtl;
  }

  /** The catalog of a Phoenix connection. It reads the TTL from the HBase table descriptors. */
  private static final class JdbcCatalog implements Catalog {
    private final Connection connection;

    JdbcCatalog(Connection connection) {
      this.connection = connection;
    }

    @Override
    public boolean isNamespaceMapped() throws SQLException {
      return connection.unwrap(PhoenixConnection.class).getQueryServices().getProps().getBoolean(
        QueryServices.IS_NAMESPACE_MAPPING_ENABLED,
        QueryServicesOptions.DEFAULT_IS_NAMESPACE_MAPPING_ENABLED);
    }

    @Override
    public boolean exists(String name) throws SQLException {
      DatabaseMetaData metaData = connection.getMetaData();
      // The name is a LIKE pattern, where _ matches any character. Thus compare the names.
      try (ResultSet rs = metaData.getTables(null, TraceSchema.SCHEMA, name, null)) {
        while (rs.next()) {
          if (
            TraceSchema.SCHEMA.equals(rs.getString("TABLE_SCHEM"))
              && name.equals(rs.getString("TABLE_NAME"))
          ) {
            return true;
          }
        }
      }
      return false;
    }

    @Override
    public int[] columnFamilyTtls(String fullName) throws SQLException {
      PhoenixConnection phoenixConnection = connection.unwrap(PhoenixConnection.class);
      PTable ptable = phoenixConnection.getTable(fullName);
      TableDescriptor descriptor = phoenixConnection.getQueryServices()
        .getTableDescriptor(ptable.getPhysicalName().getBytes());
      ColumnFamilyDescriptor[] families = descriptor.getColumnFamilies();
      int[] ttls = new int[families.length];
      for (int i = 0; i < families.length; i++) {
        ttls[i] = families[i].getTimeToLive();
      }
      return ttls;
    }

    @Override
    public List<CatalogColumn> columns(String name) throws SQLException {
      List<CatalogColumn> result = new ArrayList<>();
      // The name is a LIKE pattern, so compare the names of the rows.
      try (
        ResultSet rs = connection.getMetaData().getColumns(null, TraceSchema.SCHEMA, name, null)) {
        while (rs.next()) {
          if (
            !TraceSchema.SCHEMA.equals(rs.getString("TABLE_SCHEM"))
              || !name.equals(rs.getString("TABLE_NAME"))
          ) {
            continue;
          }
          String column = rs.getString("COLUMN_NAME");
          // An index column name starts with the column family and a colon.
          column = column.substring(column.indexOf(':') + 1);
          String typeName = rs.getString("TYPE_NAME");
          int size = rs.getInt("COLUMN_SIZE");
          Integer maxLength = rs.wasNull() ? null : size;
          boolean nullable = rs.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls;
          int keySeq = rs.getShort("KEY_SEQ");
          if (rs.wasNull()) {
            keySeq = 0;
          }
          result.add(new CatalogColumn(column, typeName, maxLength, nullable, keySeq));
        }
      }
      return result;
    }

    @Override
    public void execute(String sql) throws SQLException {
      LOGGER.debug("Executing {}", sql);
      try (Statement statement = connection.createStatement()) {
        statement.execute(sql);
      }
    }
  }
}
