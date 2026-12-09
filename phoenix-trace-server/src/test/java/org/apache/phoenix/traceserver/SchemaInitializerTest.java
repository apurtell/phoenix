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

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;

public class SchemaInitializerTest {

  private static final int DAY = 86400;
  private static final int RETENTION = 7 * DAY;

  /** A catalog in memory. It records the DDL and does not apply it. */
  private static final class FakeCatalog implements SchemaInitializer.Catalog {
    private final boolean namespaceMapped;
    /** The TTLs of the column families of each object that exists, by full name. */
    private final Map<String, int[]> objects = new HashMap<>();
    private final List<String> executed = new ArrayList<>();
    private final List<String> ttlReads = new ArrayList<>();
    /** The columns of an object that differ from the columns that init creates, by name. */
    private final Map<String, List<SchemaInitializer.CatalogColumn>> columns = new HashMap<>();
    private final List<String> columnReads = new ArrayList<>();

    FakeCatalog(boolean namespaceMapped) {
      this.namespaceMapped = namespaceMapped;
    }

    /** Adds every table and index with the TTL that the retention gives it. */
    FakeCatalog withAll(int retentionSeconds) {
      for (TraceSchema.Table table : TraceSchema.Table.values()) {
        int ttl = table.ttlSeconds(retentionSeconds);
        with(table.fullName(), ttl, ttl);
        for (TraceSchema.Index index : table.indexes()) {
          with(index.fullName(), ttl);
        }
      }
      return this;
    }

    FakeCatalog with(String fullName, int... ttls) {
      objects.put(fullName, ttls);
      return this;
    }

    FakeCatalog without(String fullName) {
      objects.remove(fullName);
      return this;
    }

    /** Replaces one column of an object, or removes it if the column is null. */
    FakeCatalog withColumn(String name, String columnName, SchemaInitializer.CatalogColumn column) {
      List<SchemaInitializer.CatalogColumn> list = new ArrayList<>(defaultColumns(name));
      if (columns.containsKey(name)) {
        list = columns.get(name);
      }
      List<SchemaInitializer.CatalogColumn> result = new ArrayList<>();
      for (SchemaInitializer.CatalogColumn c : list) {
        if (!c.name().equals(columnName)) {
          result.add(c);
        } else if (column != null) {
          result.add(column);
        }
      }
      columns.put(name, result);
      return this;
    }

    @Override
    public List<SchemaInitializer.CatalogColumn> columns(String name) {
      columnReads.add(name);
      List<SchemaInitializer.CatalogColumn> list = columns.get(name);
      return list != null ? list : defaultColumns(name);
    }

    @Override
    public boolean isNamespaceMapped() {
      return namespaceMapped;
    }

    @Override
    public boolean exists(String name) {
      return objects.containsKey(TraceSchema.SCHEMA + "." + name);
    }

    @Override
    public int[] columnFamilyTtls(String fullName) throws SQLException {
      int[] ttls = objects.get(fullName);
      if (ttls == null) {
        throw new SQLException("No such object: " + fullName);
      }
      ttlReads.add(fullName);
      return ttls;
    }

    @Override
    public void execute(String sql) {
      executed.add(sql);
    }
  }

  /**
   * Returns the columns that Phoenix gives for an object that init created. An indexed column that
   * allows null values and has a fixed width gets the DECIMAL type in the index.
   */
  private static List<SchemaInitializer.CatalogColumn> defaultColumns(String name) {
    List<SchemaInitializer.CatalogColumn> result = new ArrayList<>();
    for (TraceSchema.Table table : TraceSchema.Table.values()) {
      if (table.tableName().equals(name)) {
        for (TraceSchema.Column c : table.columns()) {
          result.add(new SchemaInitializer.CatalogColumn(c.name(), c.typeName(), c.maxLength(),
            !c.isNotNull(), table.primaryKey().indexOf(c.name()) + 1));
        }
      }
    }
    for (TraceSchema.Index index : TraceSchema.Index.values()) {
      if (index.indexName().equals(name)) {
        List<String> all = new ArrayList<>(index.keyColumns());
        all.addAll(index.includedColumns());
        for (String column : all) {
          TraceSchema.Column c = index.table().findColumn(column);
          boolean changed = index.indexedColumns().contains(column) && !c.isNotNull()
            && Arrays.asList("BIGINT", "TINYINT", "BOOLEAN").contains(c.typeName());
          result.add(new SchemaInitializer.CatalogColumn(column, changed ? "DECIMAL" : c.typeName(),
            changed ? null : c.maxLength(), true, index.keyColumns().indexOf(column) + 1));
        }
      }
    }
    return result;
  }

  private static SchemaInitializer.CatalogColumn column(String name, String type, Integer length,
    boolean nullable, int keySeq) {
    return new SchemaInitializer.CatalogColumn(name, type, length, nullable, keySeq);
  }

  private static List<String> allNames() {
    List<String> names = new ArrayList<>();
    for (TraceSchema.Table table : TraceSchema.Table.values()) {
      names.add(table.fullName());
      for (TraceSchema.Index index : table.indexes()) {
        names.add(index.fullName());
      }
    }
    return names;
  }

  @Test
  public void testFirstRunCreatesAllObjectsInOrder() throws SQLException {
    FakeCatalog catalog = new FakeCatalog(false);
    SchemaInitializer.Result result = new SchemaInitializer(catalog).initialize(RETENTION);
    assertEquals(TraceSchema.ddlStatements(RETENTION, false), catalog.executed);
    assertEquals(allNames(), result.created());
    assertTrue(result.ttlChanges().isEmpty());
    assertFalse(result.isNoOp());
    assertTrue(catalog.ttlReads.isEmpty());
  }

  @Test
  public void testMissingListsAbsentObjectsAndChangesNothing() throws SQLException {
    FakeCatalog empty = new FakeCatalog(false);
    assertEquals(allNames(), new SchemaInitializer(empty).missing());
    FakeCatalog all = new FakeCatalog(false).withAll(RETENTION);
    assertTrue(new SchemaInitializer(all).missing().isEmpty());
    String spans = TraceSchema.Table.SPANS.fullName();
    String byId = TraceSchema.Index.TRACES_BY_ID.fullName();
    all.without(spans).without(byId);
    assertEquals(Arrays.asList(spans, byId), new SchemaInitializer(all).missing());
    assertTrue(empty.executed.isEmpty());
    assertTrue(all.executed.isEmpty());
    assertTrue(all.ttlReads.isEmpty());
  }

  @Test
  public void testCheckAcceptsTheSchemaOfInit() throws SQLException {
    FakeCatalog catalog = new FakeCatalog(false).withAll(RETENTION);
    SchemaInitializer.Check check = new SchemaInitializer(catalog).check();
    assertTrue(check.wrongColumns().toString(), check.isValid());
    assertEquals("", check.message());
    // Each table and each index is read once.
    assertEquals(allNames().size(), catalog.columnReads.size());
    assertTrue(catalog.executed.isEmpty());
    assertTrue(catalog.ttlReads.isEmpty());
  }

  @Test
  public void testCheckNamesEachWrongColumn() throws SQLException {
    String spans = TraceSchema.Spans.TABLE;
    String traces = TraceSchema.Traces.TABLE;
    String byUser = TraceSchema.Traces.BY_USER_INDEX;
    String byId = TraceSchema.Traces.BY_ID_INDEX;
    FakeCatalog catalog = new FakeCatalog(false).withAll(RETENTION)
      .withColumn(spans, TraceSchema.Spans.ATTRS, null)
      .withColumn(spans, TraceSchema.Spans.KIND, column("KIND", "VARCHAR", null, true, 0))
      .withColumn(spans, TraceSchema.Spans.TRACE_ID, column("TRACE_ID", "BINARY", 16, true, 1))
      .withColumn(spans, TraceSchema.Spans.SPAN_ID, column("SPAN_ID", "BINARY", 16, false, 2))
      .withColumn(traces, TraceSchema.Traces.START_NS, column("START_NS", "BIGINT", null, false, 2))
      .withColumn(traces, TraceSchema.Traces.TRACE_ID, column("TRACE_ID", "BINARY", 16, false, 1))
      .withColumn(traces, TraceSchema.Traces.ERROR, column("ERROR", "BOOLEAN", null, false, 0))
      .withColumn(TraceSchema.Ops.TABLE, TraceSchema.Ops.COUNT,
        column("COUNT", "BIGINT", null, true, 5))
      .withColumn(TraceSchema.Deleted.TABLE, TraceSchema.Deleted.TRACE_ID,
        column("TRACE_ID", "BINARY", 16, false, 0))
      .withColumn(byUser, TraceSchema.Traces.SESSION_ID, null)
      .withColumn(byId, TraceSchema.Traces.TRACE_ID, column("TRACE_ID", "VARBINARY", null, true, 1))
      .withColumn(byId, TraceSchema.Traces.PHOENIX_USER,
        column("PHOENIX_USER", "VARCHAR", null, true, 3));
    SchemaInitializer.Check check = new SchemaInitializer(catalog).check();
    assertFalse(check.isValid());
    assertTrue(check.missing().isEmpty());
    assertEquals(
      Arrays.asList("PHOENIX_TRACE.SPANS.TRACE_ID allows null values, but it must be NOT NULL",
        "PHOENIX_TRACE.SPANS.SPAN_ID has the type BINARY(16), but it must have the type BINARY(8)",
        "PHOENIX_TRACE.SPANS.KIND has the type VARCHAR, but it must have the type TINYINT",
        "PHOENIX_TRACE.SPANS.ATTRS does not exist",
        "PHOENIX_TRACE.TRACES.START_NS is key column 2, but it must be key column 1",
        "PHOENIX_TRACE.TRACES.TRACE_ID is key column 1, but it must be key column 2",
        "PHOENIX_TRACE.TRACES.ERROR is NOT NULL, but it must allow null values",
        "PHOENIX_TRACE.TRACES_BY_USER.SESSION_ID does not exist",
        "PHOENIX_TRACE.TRACES_BY_ID.TRACE_ID has the type VARBINARY, but it must have the type"
          + " BINARY(16)",
        "PHOENIX_TRACE.TRACES_BY_ID.PHOENIX_USER is in the primary key, but it must not be",
        "PHOENIX_TRACE.DELETED.TRACE_ID is not in the primary key, but it must be key column 1",
        "PHOENIX_TRACE.OPS.COUNT is in the primary key, but it must not be"),
      check.wrongColumns());
    String message = check.message();
    assertTrue(message, message.contains("PHOENIX_TRACE.SPANS.ATTRS does not exist"));
    assertTrue(message, message.contains("Drop the trace tables"));
    assertTrue(message, message.contains("'traceserver.py init' again"));
    assertFalse(message, message.contains("not complete"));
    assertTrue(catalog.executed.isEmpty());
  }

  @Test
  public void testCheckListsMissingObjectsAndSkipsTheirColumns() throws SQLException {
    String spans = TraceSchema.Table.SPANS.fullName();
    FakeCatalog catalog = new FakeCatalog(false).withAll(RETENTION).without(spans)
      .withColumn(TraceSchema.Ops.TABLE, TraceSchema.Ops.HIST, null);
    SchemaInitializer.Check check = new SchemaInitializer(catalog).check();
    assertEquals(Collections.singletonList(spans), check.missing());
    assertEquals(Collections.singletonList("PHOENIX_TRACE.OPS.HIST does not exist"),
      check.wrongColumns());
    assertFalse(catalog.columnReads.contains(TraceSchema.Spans.TABLE));
    String message = check.message();
    assertTrue(message, message.startsWith("The trace schema is not complete. These objects do not"
      + " exist: " + spans + ". Run 'traceserver.py init' first. "));
    assertTrue(message, message.contains("PHOENIX_TRACE.OPS.HIST does not exist"));
    try {
      check.missing().add("X");
      fail("The missing list must not change");
    } catch (UnsupportedOperationException e) {
      // expected
    }
  }

  @Test
  public void testNamespaceMappingCreatesSchemaFirst() throws SQLException {
    FakeCatalog catalog = new FakeCatalog(true);
    new SchemaInitializer(catalog).initialize(RETENTION);
    assertEquals(TraceSchema.ddlStatements(RETENTION, true), catalog.executed);
    assertEquals(TraceSchema.createSchema(), catalog.executed.get(0));
  }

  @Test
  public void testExistingObjectsWithTargetTtlChangeNothing() throws SQLException {
    FakeCatalog catalog = new FakeCatalog(false).withAll(RETENTION);
    SchemaInitializer.Result result = new SchemaInitializer(catalog).initialize(RETENTION);
    assertTrue(catalog.executed.isEmpty());
    assertTrue(result.isNoOp());
    assertTrue(result.created().isEmpty());
    assertTrue(result.ttlChanges().isEmpty());
    // The table TTL matches, so each index of the table is read too.
    assertTrue(catalog.ttlReads.containsAll(allNames()));
  }

  @Test
  public void testRetentionChangeAltersEachRetentionTable() throws SQLException {
    FakeCatalog catalog = new FakeCatalog(false).withAll(RETENTION);
    int newRetention = 30 * DAY;
    SchemaInitializer.Result result = new SchemaInitializer(catalog).initialize(newRetention);
    List<String> expected = new ArrayList<>();
    List<String> changed = new ArrayList<>();
    for (TraceSchema.Table table : TraceSchema.Table.values()) {
      if (table.ttlPolicy() == TraceSchema.TtlPolicy.RETENTION) {
        expected.add(TraceSchema.alterTtl(table, newRetention));
        changed.add(table.fullName());
      }
    }
    assertEquals(expected, catalog.executed);
    assertEquals(changed.size(), result.ttlChanges().size());
    for (int i = 0; i < changed.size(); i++) {
      SchemaInitializer.TtlChange change = result.ttlChanges().get(i);
      assertEquals(changed.get(i), change.table());
      assertEquals(RETENTION, change.oldTtlSeconds());
      assertEquals(newRetention, change.newTtlSeconds());
    }
    assertTrue(result.created().isEmpty());
    assertFalse(result.isNoOp());
    // A table that differs needs no read of its indexes.
    assertFalse(catalog.ttlReads.contains(TraceSchema.Index.TRACES_BY_ID.fullName()));
  }

  @Test
  public void testDeletedTableGetsFixedTtl() throws SQLException {
    FakeCatalog catalog = new FakeCatalog(false).withAll(RETENTION)
      .with(TraceSchema.Deleted.FULL_NAME, RETENTION, RETENTION);
    SchemaInitializer.Result result = new SchemaInitializer(catalog).initialize(RETENTION);
    assertEquals(
      Collections.singletonList(
        TraceSchema.alterTtl(TraceSchema.Table.DELETED, TraceSchema.DELETED_TTL_SECONDS)),
      catalog.executed);
    SchemaInitializer.TtlChange change = result.ttlChanges().get(0);
    assertEquals(TraceSchema.Deleted.FULL_NAME, change.table());
    assertEquals(RETENTION, change.oldTtlSeconds());
    assertEquals(TraceSchema.DELETED_TTL_SECONDS, change.newTtlSeconds());
    assertEquals("Changed the TTL of " + TraceSchema.Deleted.FULL_NAME + " from " + RETENTION
      + " to " + TraceSchema.DELETED_TTL_SECONDS + " seconds", change.toString());
  }

  @Test
  public void testIndexTtlDifferenceAltersItsTable() throws SQLException {
    FakeCatalog catalog = new FakeCatalog(false).withAll(RETENTION)
      .with(TraceSchema.Index.TRACES_BY_USER.fullName(), 3 * DAY);
    SchemaInitializer.Result result = new SchemaInitializer(catalog).initialize(RETENTION);
    assertEquals(
      Collections.singletonList(TraceSchema.alterTtl(TraceSchema.Table.TRACES, RETENTION)),
      catalog.executed);
    assertEquals(1, result.ttlChanges().size());
    assertEquals(TraceSchema.Traces.FULL_NAME, result.ttlChanges().get(0).table());
    assertEquals(3 * DAY, result.ttlChanges().get(0).oldTtlSeconds());
    // The read stops at the first index that differs.
    assertFalse(catalog.ttlReads.contains(TraceSchema.Index.TRACES_BY_ID.fullName()));
  }

  @Test
  public void testFirstFamilyThatDiffersGivesOldTtl() throws SQLException {
    FakeCatalog catalog = new FakeCatalog(false).withAll(RETENTION)
      .with(TraceSchema.Spans.FULL_NAME, RETENTION, 2 * DAY, 5 * DAY);
    SchemaInitializer.Result result = new SchemaInitializer(catalog).initialize(RETENTION);
    assertEquals(
      Collections.singletonList(TraceSchema.alterTtl(TraceSchema.Table.SPANS, RETENTION)),
      catalog.executed);
    assertEquals(2 * DAY, result.ttlChanges().get(0).oldTtlSeconds());
  }

  @Test
  public void testMissingIndexIsCreatedAndNotRead() throws SQLException {
    String missing = TraceSchema.Index.TRACES_BY_SESSION.fullName();
    FakeCatalog catalog = new FakeCatalog(false).withAll(RETENTION).without(missing);
    SchemaInitializer.Result result = new SchemaInitializer(catalog).initialize(RETENTION);
    assertEquals(Collections.singletonList(TraceSchema.Index.TRACES_BY_SESSION.createDdl()),
      catalog.executed);
    assertEquals(Collections.singletonList(missing), result.created());
    assertTrue(result.ttlChanges().isEmpty());
    assertFalse(catalog.ttlReads.contains(missing));
  }

  @Test
  public void testTableWithoutColumnFamilyFails() {
    FakeCatalog catalog =
      new FakeCatalog(false).withAll(RETENTION).with(TraceSchema.Ops.FULL_NAME, new int[0]);
    try {
      new SchemaInitializer(catalog).initialize(RETENTION);
      fail("A table with no column family must fail");
    } catch (SQLException e) {
      assertTrue(e.getMessage(), e.getMessage().contains(TraceSchema.Ops.FULL_NAME));
      assertTrue(e.getMessage(), e.getMessage().contains("no column family"));
    }
    assertTrue(catalog.executed.isEmpty());
  }

  @Test
  public void testNonPositiveRetentionFails() throws SQLException {
    for (int retention : new int[] { 0, -1 }) {
      FakeCatalog catalog = new FakeCatalog(true);
      try {
        new SchemaInitializer(catalog).initialize(retention);
        fail("The retention must fail: " + retention);
      } catch (IllegalArgumentException e) {
        assertTrue(e.getMessage(), e.getMessage().contains(String.valueOf(retention)));
      }
      assertTrue(catalog.executed.isEmpty());
    }
  }

  @Test
  public void testResultListsCannotChange() throws SQLException {
    SchemaInitializer.Result result =
      new SchemaInitializer(new FakeCatalog(false)).initialize(RETENTION);
    try {
      result.created().add("X");
      fail("The created list must not change");
    } catch (UnsupportedOperationException e) {
      // expected
    }
    try {
      result.ttlChanges().clear();
      fail("The TTL change list must not change");
    } catch (UnsupportedOperationException e) {
      // expected
    }
    assertEquals(allNames().size(), result.created().size());
    assertEquals(Arrays.asList(TraceSchema.Spans.FULL_NAME), result.created().subList(0, 1));
  }
}
