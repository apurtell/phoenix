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
import org.apache.phoenix.traceserver.model.SpanRecord;

/**
 * The data access of the query API. The servlet opens one store for each request and closes it at
 * the end of the request. The Phoenix store runs prepared statements on one connection. Unit tests
 * use a store in memory, so they need no cluster.
 * <p>
 * The servlet validates every value before it calls the store. The store applies the caps that the
 * servlet gives, and reports when a cap cuts a result.
 */
interface TraceStore extends AutoCloseable {

  /** Opens a store for one request. */
  interface Factory {
    TraceStore open() throws SQLException;
  }

  /** Receives the OPS rows of a time range, one row at a time. */
  interface OpsConsumer {
    /**
     * Receives one row.
     * @return false to stop the scan
     */
    boolean accept(String service, String name, long count, long errors, byte[] histogram);
  }

  /** Returns the summaries of the traces that match the query, in the order of the query. */
  List<TraceSummary> listTraces(TraceQuery query) throws SQLException;

  /** Returns the TRACES rows of a trace id. A trace has more than one row only after a retry. */
  List<TraceKey> findTrace(byte[] traceId) throws SQLException;

  /**
   * Reads the spans of a trace.
   * @param maxSpans the maximum number of spans
   * @param maxBytes the maximum sum of the document sizes of the spans
   */
  SpanBatch readSpans(byte[] traceId, int maxSpans, long maxBytes) throws SQLException;

  /**
   * Returns the summaries of the traces of a session, newest first.
   * @param user the Phoenix user of every returned trace, or null for all users
   */
  List<TraceSummary> sessionTraces(long sessionId, String user, int limit) throws SQLException;

  /** Returns the service names of the OPS rows in a range of minutes, in name order. */
  List<String> services(long fromMinute, long toMinute, int limit) throws SQLException;

  /**
   * Scans the OPS rows in a range of minutes.
   * @param service the service of every row, or null for all services
   */
  void scanOps(long fromMinute, long toMinute, String service, OpsConsumer consumer)
    throws SQLException;

  /** Returns the ids of the newest traces that start in a range, newest first. */
  List<byte[]> recentTraceIds(long fromNs, long toNs, int limit) throws SQLException;

  /** Returns the links of the spans of the given traces, at most {@code maxSpans}. */
  List<SpanLink> spanLinks(List<byte[]> traceIds, int maxSpans) throws SQLException;

  /**
   * Returns the ids of the traces with a tombstone after the given time, newest first. A tombstone
   * with no deletion time is not in the result.
   */
  List<byte[]> recentTombstones(long afterNs, int limit) throws SQLException;

  /** Writes or refreshes the tombstone of a deleted trace. */
  void writeTombstone(byte[] traceId, String deletedBy, long deletedNs) throws SQLException;

  /** Deletes the spans of a trace and returns the number of deleted rows. */
  long deleteSpans(byte[] traceId) throws SQLException;

  /** Deletes one TRACES row by its full primary key and returns the number of deleted rows. */
  long deleteTraceRow(TraceKey key) throws SQLException;

  @Override
  void close() throws SQLException;

  /** The sort orders of a trace list. */
  enum Sort {
    /** Newest first. */
    START,
    /** Longest first. */
    DURATION
  }

  /** The filters, the scope and the page of a trace list. */
  final class TraceQuery {
    long fromNs;
    long toNs;
    String service;
    String rootName;
    String user;
    String tenant;
    boolean errorOnly;
    Long minDurationNs;
    Long maxDurationNs;
    Sort sort = Sort.START;
    /** The start of the last trace of the previous page, or null for the first page. */
    Long cursorStartNs;
    /** The id of the last trace of the previous page. */
    byte[] cursorTraceId;
    int limit;
  }

  /** The primary key and the owner of one TRACES row. */
  final class TraceKey {
    final long startNs;
    final byte[] traceId;
    final String phoenixUser;

    TraceKey(long startNs, byte[] traceId, String phoenixUser) {
      this.startNs = startNs;
      this.traceId = traceId;
      this.phoenixUser = phoenixUser;
    }
  }

  /** One TRACES row. */
  final class TraceSummary {
    final byte[] traceId;
    final long startNs;
    final String service;
    final String rootName;
    final Long durationNs;
    final boolean error;
    final String phoenixUser;
    final String tenantId;
    final Long sessionId;

    TraceSummary(byte[] traceId, long startNs, String service, String rootName, Long durationNs,
      boolean error, String phoenixUser, String tenantId, Long sessionId) {
      this.traceId = traceId;
      this.startNs = startNs;
      this.service = service;
      this.rootName = rootName;
      this.durationNs = durationNs;
      this.error = error;
      this.phoenixUser = phoenixUser;
      this.tenantId = tenantId;
      this.sessionId = sessionId;
    }
  }

  /** The spans of one trace, with the flags of the read. */
  final class SpanBatch {
    final List<SpanRecord> spans;
    /** True if a cap cut the result. */
    final boolean truncated;
    /** The number of rows that the store could not read as a span. */
    final int unreadable;

    SpanBatch(List<SpanRecord> spans, boolean truncated, int unreadable) {
      this.spans = spans;
      this.truncated = truncated;
      this.unreadable = unreadable;
    }
  }

  /** The parent link, the service and the status of one span. */
  final class SpanLink {
    final byte[] traceId;
    final byte[] spanId;
    final byte[] parentId;
    final String service;
    final boolean error;

    SpanLink(byte[] traceId, byte[] spanId, byte[] parentId, String service, boolean error) {
      this.traceId = traceId;
      this.spanId = spanId;
      this.parentId = parentId;
      this.service = service;
      this.error = error;
    }
  }
}
