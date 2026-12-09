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
import java.util.Collection;
import java.util.Map;
import java.util.function.ObjLongConsumer;
import org.apache.phoenix.traceserver.model.SpanRecord;

/**
 * The storage operations of the span writer on one database connection. The writer is the only user
 * of a store, so a store need not be thread safe. Writes stay pending until {@link #commit()}.
 * <p>
 * This interface separates the queue, batch and failure logic of the writer from the database. The
 * unit tests use it to run that logic without a cluster.
 */
interface SpanStore extends AutoCloseable {

  /** Opens a store on a new connection. */
  interface Factory {
    SpanStore open() throws SQLException;
  }

  /** Writes one span row. */
  void upsertSpan(SpanRecord span) throws SQLException;

  /** Writes the trace summary row of a root span. */
  void upsertTrace(SpanRecord root) throws SQLException;

  /** Deletes all span rows of a trace. */
  void deleteSpans(byte[] traceId) throws SQLException;

  /** Deletes the trace summary row of a root span. */
  void deleteTrace(SpanRecord root) throws SQLException;

  /**
   * Reads the stored rollup rows of a set of minutes. The store reads many minutes in one query, so
   * a pass over many late minutes needs few reads.
   * @param minutes the minute starts in milliseconds since the epoch
   * @return the rows by minute and key. A minute with no rows has no entry.
   */
  Map<Long, Map<OpsKey, OpsCell>> readOps(Collection<Long> minutes) throws SQLException;

  /** Writes one rollup row. The row replaces the stored row with the same key. */
  void upsertOps(long minute, OpsKey key, OpsCell cell) throws SQLException;

  /**
   * Reads the recent tombstones, newest first.
   * @param nowNs the current time in nanoseconds since the epoch. A row with no deletion time gets
   *              this time.
   * @param limit the largest number of rows to read
   * @param sink  receives the trace id and the deletion time of each row
   */
  void loadTombstones(long nowNs, int limit, ObjLongConsumer<byte[]> sink) throws SQLException;

  /** Commits the pending writes. */
  void commit() throws SQLException;

  /** Discards the pending writes. */
  void rollback() throws SQLException;

  /** Closes the connection. */
  @Override
  void close() throws SQLException;
}
