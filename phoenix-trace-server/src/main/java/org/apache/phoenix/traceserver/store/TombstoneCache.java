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

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import org.apache.phoenix.traceserver.TraceSchema;
import org.apache.phoenix.traceserver.model.Clock;
import org.apache.phoenix.traceserver.model.TraceIds;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The ids of the traces that an administrator deleted, held in memory. The writer drops the late
 * spans of these traces.
 * <p>
 * The DELETED table is the durable copy. The writer loads it at start and again at intervals, and a
 * deletion on this server adds its id at once. An entry expires at the same time as its table row,
 * 24 hours after the deletion.
 * <p>
 * The cache has a size limit. When it is full, the oldest deletion goes out, so the newest
 * deletions stay. The first time this occurs, the cache logs a warning.
 * <p>
 * All methods are thread safe. The deletion API and the writer use the cache at the same time.
 */
final class TombstoneCache {

  private static final Logger LOGGER = LoggerFactory.getLogger(TombstoneCache.class);

  /** The default largest number of entries. */
  static final int DEFAULT_MAX_ENTRIES = 100_000;

  /** The life of an entry, the same as the TTL of the DELETED table. */
  static final long TTL_NANOS = TimeUnit.SECONDS.toNanos(TraceSchema.DELETED_TTL_SECONDS);

  private final Clock clock;
  private final int maxEntries;
  private final Map<ByteBuffer, Long> deletedAt = new HashMap<>();
  private final TreeSet<Entry> byTime = new TreeSet<>();
  private boolean warnedFull;

  TombstoneCache(Clock clock) {
    this(clock, DEFAULT_MAX_ENTRIES);
  }

  TombstoneCache(Clock clock, int maxEntries) {
    if (maxEntries < 1) {
      throw new IllegalArgumentException("The tombstone limit must be positive");
    }
    this.clock = Objects.requireNonNull(clock, "clock");
    this.maxEntries = maxEntries;
  }

  /**
   * Adds a trace that this server deleted now.
   * @throws IllegalArgumentException if the id is not a valid trace id
   */
  void markDeleted(byte[] traceId) {
    add(traceId, clock.currentTimeNanos());
  }

  /**
   * Adds a deleted trace. An id that is already present keeps the later deletion time. An entry
   * that is already expired is not added. A deletion time after now counts as now.
   * @param traceId   the 16 byte trace id
   * @param deletedNs the deletion time in nanoseconds since the epoch
   * @throws IllegalArgumentException if the id is not a valid trace id
   */
  synchronized void add(byte[] traceId, long deletedNs) {
    if (!TraceIds.isValidTraceId(traceId)) {
      throw new IllegalArgumentException("A trace id must be 16 bytes and not all zero");
    }
    long now = clock.currentTimeNanos();
    if (isExpired(deletedNs, now)) {
      return;
    }
    // A deletion time in the future comes from clock skew. It counts as now, so the entry still
    // expires within the TTL.
    long at = Math.min(deletedNs, now);
    ByteBuffer key = ByteBuffer.wrap(traceId.clone());
    Long prior = deletedAt.get(key);
    if (prior != null) {
      if (prior >= at) {
        return;
      }
      byTime.remove(new Entry(prior, key));
    }
    deletedAt.put(key, at);
    byTime.add(new Entry(at, key));
    while (deletedAt.size() > maxEntries) {
      Entry oldest = byTime.pollFirst();
      deletedAt.remove(oldest.key);
      if (!warnedFull) {
        warnedFull = true;
        LOGGER.warn("The tombstone cache holds {} deleted traces, its limit. The oldest deletions"
          + " leave the cache, so late spans of these traces can be stored again.", maxEntries);
      }
    }
  }

  /** Returns true if the trace is deleted and its entry has not expired. */
  synchronized boolean isDeleted(byte[] traceId) {
    if (traceId == null || deletedAt.isEmpty()) {
      return false;
    }
    ByteBuffer key = ByteBuffer.wrap(traceId);
    Long at = deletedAt.get(key);
    if (at == null) {
      return false;
    }
    if (isExpired(at, clock.currentTimeNanos())) {
      deletedAt.remove(key);
      byTime.remove(new Entry(at, key));
      return false;
    }
    return true;
  }

  /** Removes all expired entries. */
  synchronized void expire() {
    long now = clock.currentTimeNanos();
    while (!byTime.isEmpty() && isExpired(byTime.first().deletedNs, now)) {
      deletedAt.remove(byTime.pollFirst().key);
    }
  }

  /** Returns the number of entries, with entries that expired and are not removed yet. */
  synchronized int size() {
    return deletedAt.size();
  }

  int maxEntries() {
    return maxEntries;
  }

  private static boolean isExpired(long deletedNs, long nowNs) {
    if (deletedNs >= nowNs) {
      return false;
    }
    long age = nowNs - deletedNs;
    // A negative age means that the subtraction overflowed, so the deletion is very old.
    return age < 0 || age >= TTL_NANOS;
  }

  /** An entry in deletion time order. Equal times sort by the trace id. */
  private static final class Entry implements Comparable<Entry> {
    private final long deletedNs;
    private final ByteBuffer key;

    Entry(long deletedNs, ByteBuffer key) {
      this.deletedNs = deletedNs;
      this.key = key;
    }

    @Override
    public int compareTo(Entry o) {
      int c = Long.compare(deletedNs, o.deletedNs);
      return c != 0 ? c : key.compareTo(o.key);
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Entry && compareTo((Entry) o) == 0;
    }

    @Override
    public int hashCode() {
      return 31 * Long.hashCode(deletedNs) + key.hashCode();
    }
  }
}
