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
import java.util.List;
import javax.servlet.http.HttpServlet;
import org.apache.hadoop.conf.Configuration;
import org.apache.phoenix.traceserver.model.Clock;
import org.apache.phoenix.traceserver.model.ServerStats;

/**
 * A trace store that lets concurrent requests share one test store. A browser sends requests in
 * parallel, and the test store is not thread safe. Thus each call holds one lock.
 */
public final class LockedTraceStore implements TraceStore {

  private final TraceStore store;
  private final Object lock;

  private LockedTraceStore(TraceStore store, Object lock) {
    this.store = store;
    this.lock = lock;
  }

  /**
   * Returns an API servlet on one shared test store. Deletions change the store, so they stay in
   * effect for later requests.
   */
  public static HttpServlet servlet(Configuration conf, Clock clock, ServerStats stats,
    FakeTraceStore store) {
    Object lock = new Object();
    return new ApiServlet(conf, clock, stats, null, () -> new LockedTraceStore(store, lock),
      new AuditLog());
  }

  @Override
  public List<TraceSummary> listTraces(TraceQuery query) throws SQLException {
    synchronized (lock) {
      return store.listTraces(query);
    }
  }

  @Override
  public List<TraceKey> findTrace(byte[] traceId) throws SQLException {
    synchronized (lock) {
      return store.findTrace(traceId);
    }
  }

  @Override
  public SpanBatch readSpans(byte[] traceId, int maxSpans, long maxBytes) throws SQLException {
    synchronized (lock) {
      return store.readSpans(traceId, maxSpans, maxBytes);
    }
  }

  @Override
  public List<TraceSummary> sessionTraces(long sessionId, String user, int limit)
    throws SQLException {
    synchronized (lock) {
      return store.sessionTraces(sessionId, user, limit);
    }
  }

  @Override
  public List<String> services(long fromMinute, long toMinute, int limit) throws SQLException {
    synchronized (lock) {
      return store.services(fromMinute, toMinute, limit);
    }
  }

  @Override
  public void scanOps(long fromMinute, long toMinute, String service, OpsConsumer consumer)
    throws SQLException {
    synchronized (lock) {
      store.scanOps(fromMinute, toMinute, service, consumer);
    }
  }

  @Override
  public List<byte[]> recentTraceIds(long fromNs, long toNs, int limit) throws SQLException {
    synchronized (lock) {
      return store.recentTraceIds(fromNs, toNs, limit);
    }
  }

  @Override
  public List<SpanLink> spanLinks(List<byte[]> traceIds, int maxSpans) throws SQLException {
    synchronized (lock) {
      return store.spanLinks(traceIds, maxSpans);
    }
  }

  @Override
  public List<byte[]> recentTombstones(long afterNs, int limit) throws SQLException {
    synchronized (lock) {
      return store.recentTombstones(afterNs, limit);
    }
  }

  @Override
  public void writeTombstone(byte[] traceId, String deletedBy, long deletedNs) throws SQLException {
    synchronized (lock) {
      store.writeTombstone(traceId, deletedBy, deletedNs);
    }
  }

  @Override
  public long deleteSpans(byte[] traceId) throws SQLException {
    synchronized (lock) {
      return store.deleteSpans(traceId);
    }
  }

  @Override
  public long deleteTraceRow(TraceKey key) throws SQLException {
    synchronized (lock) {
      return store.deleteTraceRow(key);
    }
  }

  @Override
  public void close() throws SQLException {
    synchronized (lock) {
      store.close();
    }
  }
}
