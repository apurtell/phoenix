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
import java.util.List;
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
    public void execute(String sql) throws SQLException {
      LOGGER.debug("Executing {}", sql);
      try (Statement statement = connection.createStatement()) {
        statement.execute(sql);
      }
    }
  }
}
