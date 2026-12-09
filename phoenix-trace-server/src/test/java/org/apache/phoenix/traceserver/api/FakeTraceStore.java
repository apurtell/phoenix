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
package org.apache.phoenix.traceserver.api;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import org.apache.phoenix.traceserver.model.SpanRecord;
import org.apache.phoenix.traceserver.model.TraceIds;

/**
 * An in-memory trace store for tests. It applies the same filters as the SQL of the Phoenix store,
 * and it records the order of the write calls.
 */
public final class FakeTraceStore implements TraceStore {

  /** One OPS row. */
  static final class OpsRow {
    final long minute;
    final String service;
    final String name;
    final long count;
    final long errors;
    final byte[] hist;

    OpsRow(long minute, String service, String name, long count, long errors, byte[] hist) {
      this.minute = minute;
      this.service = service;
      this.name = name;
      this.count = count;
      this.errors = errors;
      this.hist = hist;
    }
  }

  final List<TraceSummary> traces = new ArrayList<>();
  final Map<String, List<SpanRecord>> spans = new LinkedHashMap<>();
  final List<OpsRow> ops = new ArrayList<>();
  public final List<String> calls = new ArrayList<>();
  public final List<String> tombstones = new ArrayList<>();
  /** The ids of the recent tombstones, newest first. */
  final List<byte[]> recentTombstones = new ArrayList<>();
  long lastTombstonesAfterNs;
  /** The number of reads of the recent tombstones. */
  public int tombstoneReads;
  int lastTombstonesLimit;
  int unreadable;
  SQLException failure;
  RuntimeException runtimeFailure;
  /** The number of the deleteSpans call that fails, from one. Zero means no failure. */
  int failDeleteSpansAt;
  private int deleteSpansCalls;
  TraceQuery lastQuery;
  int opened;
  int closed;

  /** Adds a TRACES row. */
  public void addTrace(byte[] id, long startNs, String service, String root, Long durationNs,
    boolean error, String user, String tenant, Long session) {
    traces
      .add(new TraceSummary(id, startNs, service, root, durationNs, error, user, tenant, session));
  }

  /** Adds spans of a trace. */
  public void addSpans(SpanRecord... records) {
    for (SpanRecord r : records) {
      spans.computeIfAbsent(TraceIds.toHex(r.getTraceId()), k -> new ArrayList<>()).add(r);
    }
  }

  /**
   * Adds an OPS row.
   * @param minuteMs the start of the minute in milliseconds since the epoch
   * @param hist     the encoded latency histogram of the row
   */
  public void addOps(long minuteMs, String service, String name, long count, long errors,
    byte[] hist) {
    ops.add(new OpsRow(minuteMs, service, name, count, errors, hist));
  }

  /** Returns a factory that gives this store to each request. */
  Factory factory() {
    return () -> {
      opened++;
      return this;
    };
  }

  private void check() throws SQLException {
    if (failure != null) {
      throw failure;
    }
    if (runtimeFailure != null) {
      throw runtimeFailure;
    }
  }

  private static boolean eq(String filter, String value) {
    return filter == null || filter.equals(value);
  }

  @Override
  public List<TraceSummary> listTraces(TraceQuery q) throws SQLException {
    check();
    lastQuery = q;
    List<TraceSummary> result = new ArrayList<>();
    for (TraceSummary t : traces) {
      if (
        t.startNs < q.fromNs || t.startNs >= q.toNs || !eq(q.user, t.phoenixUser)
          || !eq(q.service, t.service) || !eq(q.rootName, t.rootName) || !eq(q.tenant, t.tenantId)
          || q.errorOnly && !t.error
      ) {
        continue;
      }
      if (q.minDurationNs != null && (t.durationNs == null || t.durationNs < q.minDurationNs)) {
        continue;
      }
      if (q.maxDurationNs != null && (t.durationNs == null || t.durationNs > q.maxDurationNs)) {
        continue;
      }
      if (
        q.cursorStartNs != null && (t.startNs > q.cursorStartNs || t.startNs == q.cursorStartNs
          && TraceIds.toHex(t.traceId).compareTo(TraceIds.toHex(q.cursorTraceId)) <= 0)
      ) {
        continue;
      }
      result.add(t);
    }
    Comparator<TraceSummary> byStart = Comparator.comparingLong((TraceSummary t) -> t.startNs)
      .reversed().thenComparing(t -> TraceIds.toHex(t.traceId));
    if (q.sort == Sort.DURATION) {
      result.sort(Comparator.comparing((TraceSummary t) -> t.durationNs,
        Comparator.nullsLast(Comparator.<Long> reverseOrder())).thenComparing(byStart));
    } else {
      result.sort(byStart);
    }
    return new ArrayList<>(result.subList(0, Math.min(q.limit, result.size())));
  }

  @Override
  public List<TraceKey> findTrace(byte[] traceId) throws SQLException {
    check();
    calls.add("find:" + TraceIds.toHex(traceId));
    List<TraceKey> keys = new ArrayList<>();
    for (TraceSummary t : traces) {
      if (Arrays.equals(t.traceId, traceId)) {
        keys.add(new TraceKey(t.startNs, t.traceId, t.phoenixUser));
      }
    }
    return keys;
  }

  @Override
  public SpanBatch readSpans(byte[] traceId, int maxSpans, long maxBytes) throws SQLException {
    check();
    List<SpanRecord> all = spans.getOrDefault(TraceIds.toHex(traceId), new ArrayList<>());
    boolean truncated = all.size() > maxSpans;
    return new SpanBatch(new ArrayList<>(all.subList(0, Math.min(maxSpans, all.size()))), truncated,
      unreadable);
  }

  @Override
  public List<TraceSummary> sessionTraces(long sessionId, String user, int limit)
    throws SQLException {
    check();
    List<TraceSummary> result = new ArrayList<>();
    for (TraceSummary t : traces) {
      if (Objects.equals(t.sessionId, sessionId) && eq(user, t.phoenixUser)) {
        result.add(t);
      }
    }
    result.sort(Comparator.comparingLong((TraceSummary t) -> t.startNs).reversed());
    return new ArrayList<>(result.subList(0, Math.min(limit, result.size())));
  }

  @Override
  public List<String> services(long fromMinute, long toMinute, int limit) throws SQLException {
    check();
    TreeSet<String> names = new TreeSet<>();
    for (OpsRow r : ops) {
      if (r.minute >= fromMinute && r.minute <= toMinute) {
        names.add(r.service);
      }
    }
    List<String> result = new ArrayList<>(names);
    return new ArrayList<>(result.subList(0, Math.min(limit, result.size())));
  }

  @Override
  public void scanOps(long fromMinute, long toMinute, String service, OpsConsumer consumer)
    throws SQLException {
    check();
    for (OpsRow r : ops) {
      if (r.minute >= fromMinute && r.minute <= toMinute && eq(service, r.service)) {
        if (!consumer.accept(r.service, r.name, r.count, r.errors, r.hist)) {
          return;
        }
      }
    }
  }

  @Override
  public List<byte[]> recentTraceIds(long fromNs, long toNs, int limit) throws SQLException {
    check();
    List<TraceSummary> sorted = new ArrayList<>(traces);
    sorted.sort(Comparator.comparingLong((TraceSummary t) -> t.startNs).reversed());
    List<byte[]> result = new ArrayList<>();
    for (TraceSummary t : sorted) {
      if (t.startNs >= fromNs && t.startNs < toNs && result.size() < limit) {
        result.add(t.traceId);
      }
    }
    return result;
  }

  @Override
  public List<SpanLink> spanLinks(List<byte[]> traceIds, int maxSpans) throws SQLException {
    check();
    List<SpanLink> links = new ArrayList<>();
    for (byte[] id : traceIds) {
      for (SpanRecord s : spans.getOrDefault(TraceIds.toHex(id), new ArrayList<>())) {
        if (links.size() < maxSpans) {
          links.add(new SpanLink(s.getTraceId(), s.getSpanId(), s.getParentSpanId(), s.getService(),
            s.isError()));
        }
      }
    }
    return links;
  }

  @Override
  public List<byte[]> recentTombstones(long afterNs, int limit) throws SQLException {
    check();
    tombstoneReads++;
    lastTombstonesAfterNs = afterNs;
    lastTombstonesLimit = limit;
    return new ArrayList<>(recentTombstones.subList(0, Math.min(limit, recentTombstones.size())));
  }

  @Override
  public void writeTombstone(byte[] traceId, String deletedBy, long deletedNs) throws SQLException {
    check();
    calls.add("tombstone:" + TraceIds.toHex(traceId));
    tombstones.add(TraceIds.toHex(traceId) + "/" + deletedBy + "/" + deletedNs);
  }

  @Override
  public long deleteSpans(byte[] traceId) throws SQLException {
    check();
    if (++deleteSpansCalls == failDeleteSpansAt) {
      throw new SQLException("delete failed");
    }
    calls.add("spans:" + TraceIds.toHex(traceId));
    List<SpanRecord> removed = spans.remove(TraceIds.toHex(traceId));
    return removed == null ? 0 : removed.size();
  }

  @Override
  public long deleteTraceRow(TraceKey key) throws SQLException {
    check();
    calls.add("trace:" + TraceIds.toHex(key.traceId));
    long n = 0;
    for (Iterator<TraceSummary> it = traces.iterator(); it.hasNext();) {
      TraceSummary t = it.next();
      if (t.startNs == key.startNs && Arrays.equals(t.traceId, key.traceId)) {
        it.remove();
        n++;
      }
    }
    return n;
  }

  @Override
  public void close() {
    closed++;
  }
}
