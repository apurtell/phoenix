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
package org.apache.phoenix.traceserver.model;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;

/**
 * Counters of the trace server for the status view. The ingest listener and the storage writer
 * write the counters, and the status API reads a snapshot. All methods are thread safe and do not
 * block.
 * <p>
 * The ingest counters are kept per ingest identity. The number of identities has a limit, so the
 * memory use has a limit too. When the limit is reached, the counters of new identities go to the
 * {@link #OTHER_IDENTITY} entry. An identity keeps its counters for the life of the process, so the
 * status view shows totals since the start. Only authenticated and allowed identities get their own
 * counters. The writer counters are global.
 */
public final class ServerStats {

  /** The default limit on the number of ingest identities with their own counters. */
  public static final int DEFAULT_MAX_IDENTITIES = 1024;

  /** The entry that collects the counters of identities above the limit. */
  public static final String OTHER_IDENTITY = "<other>";

  /** The entry for requests that have no authenticated and allowed identity. */
  public static final String UNAUTHENTICATED_IDENTITY = "<unauthenticated>";

  /** The identity of every sender to an ingest listener without authentication. */
  public static final String ANONYMOUS_IDENTITY = "<anonymous>";

  /** An ingest counter that is kept per identity. */
  public enum Counter {
    /** Spans that the sink put on the queue. */
    SPANS_ACCEPTED,
    /** Accepted spans that lost attributes, events or text to a per-item limit. */
    SPANS_TRUNCATED,
    /** Spans that the sink dropped because the queue was full. */
    SPANS_DROPPED,
    /** Spans that the ingest listener rejected, for example for a bad id. */
    SPANS_REJECTED,
    /** Spans that the rate limit refused. */
    SPANS_RATE_LIMITED,
    /** Requests that the ingest listener refused as a whole. */
    REQUESTS_REJECTED,
    /** Root spans of kind server. They show a server that samples new traces. */
    ROOT_SERVER_KIND,
    /** Root spans from a server service name. They show a server that samples new traces. */
    ROOT_SERVER_SERVICE
  }

  private static final Counter[] COUNTERS = Counter.values();

  private final Clock clock;
  private final int maxIdentities;
  private final long startMillis;
  private final ConcurrentHashMap<String, LongAdder[]> identities = new ConcurrentHashMap<>();
  private final AtomicInteger reserved = new AtomicInteger();
  private final LongAdder[] overflow = newCounters();
  private final LongAdder batches = new LongAdder();
  private final LongAdder spansWritten = new LongAdder();
  private final AtomicLong lastBatchNanos = new AtomicLong();
  private final AtomicLong maxBatchNanos = new AtomicLong();
  private final LongAdder writerErrors = new LongAdder();
  private final LongAdder spansLost = new LongAdder();
  private final LongAdder spansTombstoned = new LongAdder();
  private final LongAdder tokenReloads = new LongAdder();
  private final LongAdder tokenReloadFailures = new LongAdder();
  private final LongAdder redeletesDropped = new LongAdder();
  private final LongAdder redeleteFailures = new LongAdder();
  private volatile LongSupplier queueDepth = () -> 0L;

  /** Makes the counters with the default identity limit. */
  public ServerStats(Clock clock) {
    this(clock, DEFAULT_MAX_IDENTITIES);
  }

  /**
   * Makes the counters.
   * @param clock         the clock for the start time and the snapshot time
   * @param maxIdentities the limit on the number of identities with their own counters
   */
  public ServerStats(Clock clock, int maxIdentities) {
    if (maxIdentities < 0) {
      throw new IllegalArgumentException("The identity limit must not be negative");
    }
    this.clock = Objects.requireNonNull(clock, "clock");
    this.maxIdentities = maxIdentities;
    this.startMillis = clock.currentTimeMillis();
  }

  /**
   * Adds to an ingest counter.
   * @param identity the ingest identity, or null if the request has no authenticated and allowed
   *                 identity
   * @param counter  the counter
   * @param n        the amount to add. A value that is not positive has no effect.
   */
  public void add(String identity, Counter counter, long n) {
    if (n > 0) {
      countersFor(identity)[counter.ordinal()].add(n);
    }
  }

  /** Adds one to an ingest counter. */
  public void increment(String identity, Counter counter) {
    add(identity, counter, 1);
  }

  /** Sets the source of the current queue depth. The storage writer calls this at start. */
  public void setQueueDepthSupplier(LongSupplier supplier) {
    this.queueDepth = Objects.requireNonNull(supplier, "supplier");
  }

  /** Records one committed batch of the writer and its latency. */
  public void batchWritten(long spans, long latencyNanos) {
    batches.increment();
    spansWritten.add(Math.max(0, spans));
    long latency = Math.max(0, latencyNanos);
    lastBatchNanos.set(latency);
    maxBatchNanos.accumulateAndGet(latency, Math::max);
  }

  /** Records one failed batch of the writer and the spans that the failure lost. */
  public void writerError(long spansLost) {
    writerErrors.increment();
    this.spansLost.add(Math.max(0, spansLost));
  }

  /** Records spans that the writer dropped because their trace was deleted. */
  public void spansTombstoned(long n) {
    spansTombstoned.add(Math.max(0, n));
  }

  /** Records a reload of the ingest token file. */
  public void tokenFileReloaded() {
    tokenReloads.increment();
  }

  /** Records a failed reload of the ingest token file. */
  public void tokenFileReloadFailed() {
    tokenReloadFailures.increment();
  }

  /**
   * Records deleted traces that do not get their second deletion, because the queue of second
   * deletions is full or the server stops.
   */
  public void redeletesDropped(long n) {
    redeletesDropped.add(Math.max(0, n));
  }

  /** Records deleted traces whose second deletion failed. */
  public void redeleteFailed(long n) {
    redeleteFailures.add(Math.max(0, n));
  }

  /**
   * Returns a copy of all counters. The copy reads each counter once, so updates that run at the
   * same time can show in some counters and not in others.
   */
  public Snapshot snapshot() {
    Map<String, IdentityCounts> perIdentity = new TreeMap<>();
    for (Map.Entry<String, LongAdder[]> e : identities.entrySet()) {
      perIdentity.put(e.getKey(), new IdentityCounts(e.getValue()));
    }
    IdentityCounts other = new IdentityCounts(overflow);
    if (!other.isZero()) {
      perIdentity.put(OTHER_IDENTITY, other);
    }
    return new Snapshot(this, Collections.unmodifiableMap(perIdentity));
  }

  private LongAdder[] countersFor(String identity) {
    String key = identity == null ? UNAUTHENTICATED_IDENTITY : identity;
    LongAdder[] counters = identities.get(key);
    if (counters != null) {
      return counters;
    }
    // Reserve a place before the insert, so that concurrent inserts never pass the limit.
    if (reserved.incrementAndGet() > maxIdentities) {
      reserved.decrementAndGet();
      return overflow;
    }
    LongAdder[] created = newCounters();
    LongAdder[] prior = identities.putIfAbsent(key, created);
    if (prior != null) {
      reserved.decrementAndGet();
      return prior;
    }
    return created;
  }

  private static LongAdder[] newCounters() {
    LongAdder[] counters = new LongAdder[COUNTERS.length];
    for (int i = 0; i < counters.length; i++) {
      counters[i] = new LongAdder();
    }
    return counters;
  }

  /** The ingest counters of one identity at the time of a snapshot. */
  public static final class IdentityCounts {
    private final Map<Counter, Long> values = new EnumMap<>(Counter.class);

    private IdentityCounts(LongAdder[] counters) {
      for (Counter c : COUNTERS) {
        values.put(c, counters[c.ordinal()].sum());
      }
    }

    /** Returns the value of a counter. */
    public long get(Counter counter) {
      return values.get(counter);
    }

    /** Returns true if all counters are zero. */
    public boolean isZero() {
      for (long v : values.values()) {
        if (v != 0) {
          return false;
        }
      }
      return true;
    }
  }

  /** An immutable copy of all counters. */
  public static final class Snapshot {
    private final long timeMillis;
    private final long startMillis;
    private final long queueDepth;
    private final long batches;
    private final long spansWritten;
    private final long lastBatchNanos;
    private final long maxBatchNanos;
    private final long writerErrors;
    private final long spansLost;
    private final long spansTombstoned;
    private final long tokenReloads;
    private final long tokenReloadFailures;
    private final long redeletesDropped;
    private final long redeleteFailures;
    private final Map<String, IdentityCounts> identities;

    private Snapshot(ServerStats s, Map<String, IdentityCounts> identities) {
      this.timeMillis = s.clock.currentTimeMillis();
      this.startMillis = s.startMillis;
      this.queueDepth = s.queueDepth.getAsLong();
      this.batches = s.batches.sum();
      this.spansWritten = s.spansWritten.sum();
      this.lastBatchNanos = s.lastBatchNanos.get();
      this.maxBatchNanos = s.maxBatchNanos.get();
      this.writerErrors = s.writerErrors.sum();
      this.spansLost = s.spansLost.sum();
      this.spansTombstoned = s.spansTombstoned.sum();
      this.tokenReloads = s.tokenReloads.sum();
      this.tokenReloadFailures = s.tokenReloadFailures.sum();
      this.redeletesDropped = s.redeletesDropped.sum();
      this.redeleteFailures = s.redeleteFailures.sum();
      this.identities = identities;
    }

    /** Returns the wall clock time of the snapshot in milliseconds since the epoch. */
    public long getTimeMillis() {
      return timeMillis;
    }

    /** Returns the wall clock time at which the counters started. */
    public long getStartMillis() {
      return startMillis;
    }

    /** Returns the number of spans on the writer queue. */
    public long getQueueDepth() {
      return queueDepth;
    }

    /** Returns the number of committed writer batches. */
    public long getBatches() {
      return batches;
    }

    /** Returns the number of spans in committed writer batches. */
    public long getSpansWritten() {
      return spansWritten;
    }

    /** Returns the latency of the last committed batch in nanoseconds. */
    public long getLastBatchNanos() {
      return lastBatchNanos;
    }

    /** Returns the largest latency of a committed batch in nanoseconds. */
    public long getMaxBatchNanos() {
      return maxBatchNanos;
    }

    /** Returns the number of failed writer batches. */
    public long getWriterErrors() {
      return writerErrors;
    }

    /** Returns the number of spans that failed writer batches lost. */
    public long getSpansLost() {
      return spansLost;
    }

    /** Returns the number of late spans that the writer dropped for deleted traces. */
    public long getSpansTombstoned() {
      return spansTombstoned;
    }

    /** Returns the number of reloads of the ingest token file. */
    public long getTokenReloads() {
      return tokenReloads;
    }

    /** Returns the number of failed reloads of the ingest token file. */
    public long getTokenReloadFailures() {
      return tokenReloadFailures;
    }

    /** Returns the number of deleted traces that did not get their second deletion. */
    public long getRedeletesDropped() {
      return redeletesDropped;
    }

    /** Returns the number of deleted traces whose second deletion failed. */
    public long getRedeleteFailures() {
      return redeleteFailures;
    }

    /** Returns the ingest counters by identity, sorted by identity. */
    public Map<String, IdentityCounts> getIdentities() {
      return identities;
    }

    /** Returns the sum of one ingest counter over all identities. */
    public long total(Counter counter) {
      long sum = 0;
      for (IdentityCounts c : identities.values()) {
        sum += c.get(counter);
      }
      return sum;
    }
  }
}
