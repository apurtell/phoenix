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
package org.apache.phoenix.traceserver.store;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.ObjLongConsumer;
import org.apache.phoenix.traceserver.model.SpanRecord;

/**
 * An in-memory span store for unit tests. It is also the factory, and each open gives a new
 * connection to the same committed data. A test can make the next operations fail.
 */
final class FakeSpanStore implements SpanStore.Factory {

  final List<SpanRecord> spans = new ArrayList<>();
  final List<SpanRecord> traces = new ArrayList<>();
  final TreeMap<Long, Map<OpsKey, OpsCell>> ops = new TreeMap<>();
  final List<Object[]> deleted = new ArrayList<>();

  int opens;
  int closes;
  int commits;
  int rollbacks;
  int opsReads;
  int tombstoneLoads;
  int spanDeletes;
  int traceDeletes;

  int failOpens;
  int failUpserts;
  int failCommits;
  int failLoads;
  boolean failRollback;
  boolean failClose;
  boolean runtimeFailures;
  boolean dataFailures;
  Runnable onUpsert;
  Runnable onLoad;

  @Override
  public SpanStore open() throws SQLException {
    opens++;
    check(failOpens > 0, () -> failOpens--);
    return new Conn();
  }

  void addDeleted(byte[] traceId, long deletedNs) {
    deleted.add(new Object[] { traceId, deletedNs });
  }

  long count(long minute, OpsKey key) {
    Map<OpsKey, OpsCell> rows = ops.get(minute);
    OpsCell cell = rows == null ? null : rows.get(key);
    return cell == null ? 0 : cell.count();
  }

  private void check(boolean fail, Runnable consume) throws SQLException {
    if (fail) {
      consume.run();
      if (runtimeFailures) {
        throw new IllegalStateException("injected");
      }
      if (dataFailures) {
        throw new SQLException("injected", "22000", 201);
      }
      throw new SQLException("injected", "08000", 42, new RuntimeException("cause"));
    }
  }

  /** One connection. Writes stay staged until commit. */
  private final class Conn implements SpanStore {
    private final List<SpanRecord> stagedSpans = new ArrayList<>();
    private final List<SpanRecord> stagedTraces = new ArrayList<>();
    private final Map<Long, Map<OpsKey, OpsCell>> stagedOps = new HashMap<>();
    private final List<byte[]> stagedSpanDeletes = new ArrayList<>();
    private final List<SpanRecord> stagedTraceDeletes = new ArrayList<>();

    @Override
    public void upsertSpan(SpanRecord span) throws SQLException {
      if (onUpsert != null) {
        onUpsert.run();
      }
      check(failUpserts > 0, () -> failUpserts--);
      stagedSpans.add(span);
    }

    @Override
    public void upsertTrace(SpanRecord root) {
      stagedTraces.add(root);
    }

    @Override
    public void deleteSpans(byte[] traceId) {
      spanDeletes++;
      stagedSpanDeletes.add(traceId);
    }

    @Override
    public void deleteTrace(SpanRecord root) {
      traceDeletes++;
      stagedTraceDeletes.add(root);
    }

    @Override
    public Map<Long, Map<OpsKey, OpsCell>> readOps(Collection<Long> minutes) {
      opsReads++;
      Map<Long, Map<OpsKey, OpsCell>> out = new HashMap<>();
      for (Long minute : minutes) {
        Map<OpsKey, OpsCell> rows = ops.get(minute);
        if (rows == null) {
          continue;
        }
        Map<OpsKey, OpsCell> copies = new HashMap<>();
        for (Map.Entry<OpsKey, OpsCell> e : rows.entrySet()) {
          OpsCell copy = new OpsCell();
          copy.merge(e.getValue());
          copies.put(e.getKey(), copy);
        }
        out.put(minute, copies);
      }
      return out;
    }

    @Override
    public void upsertOps(long minute, OpsKey key, OpsCell cell) {
      OpsCell copy = new OpsCell();
      copy.merge(cell);
      stagedOps.computeIfAbsent(minute, m -> new HashMap<>()).put(key, copy);
    }

    @Override
    public void loadTombstones(long nowNs, int limit, ObjLongConsumer<byte[]> sink)
      throws SQLException {
      tombstoneLoads++;
      if (onLoad != null) {
        onLoad.run();
      }
      check(failLoads > 0, () -> failLoads--);
      int n = 0;
      for (Object[] row : deleted) {
        if (n++ >= limit) {
          break;
        }
        sink.accept((byte[]) row[0], (Long) row[1]);
      }
    }

    @Override
    public void commit() throws SQLException {
      check(failCommits > 0, () -> failCommits--);
      commits++;
      spans.addAll(stagedSpans);
      traces.addAll(stagedTraces);
      for (byte[] id : stagedSpanDeletes) {
        spans.removeIf(s -> Arrays.equals(s.getTraceId(), id));
      }
      for (SpanRecord root : stagedTraceDeletes) {
        traces.removeIf(t -> t.getStartNs() == root.getStartNs()
          && Arrays.equals(t.getTraceId(), root.getTraceId()));
      }
      for (Map.Entry<Long, Map<OpsKey, OpsCell>> e : stagedOps.entrySet()) {
        ops.computeIfAbsent(e.getKey(), m -> new HashMap<>()).putAll(e.getValue());
      }
      clearStaged();
    }

    @Override
    public void rollback() throws SQLException {
      rollbacks++;
      clearStaged();
      check(failRollback, () -> {
      });
    }

    @Override
    public void close() throws SQLException {
      closes++;
      check(failClose, () -> {
      });
    }

    private void clearStaged() {
      stagedSpans.clear();
      stagedTraces.clear();
      stagedOps.clear();
      stagedSpanDeletes.clear();
      stagedTraceDeletes.clear();
    }
  }
}
