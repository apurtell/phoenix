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

import java.io.Closeable;
import java.nio.ByteBuffer;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.DoNotRetryIOException;
import org.apache.phoenix.traceserver.TraceServerConfig;
import org.apache.phoenix.traceserver.model.Clock;
import org.apache.phoenix.traceserver.model.ServerStats;
import org.apache.phoenix.traceserver.model.SpanRecord;
import org.apache.phoenix.traceserver.model.SpanSink;
import org.apache.phoenix.traceserver.model.TraceIds;
import org.bson.RawBsonDocument;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The storage writer. It puts accepted spans on a bounded queue, and one background thread writes
 * them to the trace tables in batches.
 * <p>
 * {@link #offer} never blocks. The queue has a limit on the number of spans and a limit on their
 * estimated size. When the queue is full, the spans that do not fit are dropped and counted for
 * their ingest identity. A span that is too large for one storage cell is dropped too. The writer
 * thread takes a batch when the batch is full or its estimated size reaches a byte limit. It also
 * takes a batch when the flush interval has passed since its first span. The byte limit keeps one
 * commit well below the Phoenix mutation size limit. A batch writes one SPANS row per span and one
 * TRACES row per root span, and then commits.
 * <p>
 * A failed commit is not retried. The writer rolls back, drops the batch and counts the lost spans.
 * A data error leaves the connection open. Any other failure closes the connection, and the writer
 * opens a new connection after an exponential backoff. The queue keeps the new spans during the
 * backoff, so ingest never waits for storage.
 * <p>
 * The writer drops the spans of deleted traces just before it writes a batch. A deletion waits for
 * the batch in flight, so the deletion API can remove the rows of that batch after the wait. The
 * writer adds each stored span to the operation rollups. Each rollup pass runs in its own commit. A
 * pass reads the stored rows of each ready minute, adds the delta and writes the sums back. The
 * delta leaves memory before the commit and is never written again. Thus a failed pass can lose
 * counts but never counts a span twice. The rows hold absolute values, so a storage retry of the
 * same write is harmless. Each trace server reads and writes only the rollup rows with its own
 * server id, so many servers can write the same tables.
 * <p>
 * When the writer stops, it seals the queue before its last count of the queue. An offer that adds
 * spans after the seal removes them again and counts them as lost. Thus each accepted span is
 * either written or counted as lost.
 * <p>
 * The connection never asks for a trace of its own statements. Logs show counts and error codes
 * only, never span values.
 */
public final class SpanWriter implements SpanSink, Closeable {

  private static final Logger LOGGER = LoggerFactory.getLogger(SpanWriter.class);

  /** The largest estimated size of one batch. It is far below the default mutation size limit. */
  static final long MAX_BATCH_BYTES = 8L * 1024 * 1024;

  /**
   * The largest estimated size of one span. It is well below the HBase cell size limit of 10 MiB,
   * so one large span cannot make a full batch fail.
   */
  static final long MAX_SPAN_BYTES = 4L * 1024 * 1024;

  /** The estimated size of the key, column names and fixed columns of one row. */
  static final long ROW_OVERHEAD_BYTES = 1024;

  /** The first wait before a new connection after a failure. */
  static final long INITIAL_BACKOFF_MS = 500;

  /** The longest wait before a new connection after failures. */
  static final long MAX_BACKOFF_MS = 30_000;

  /** The time between two rollup passes. A pass also runs when too many minutes are open. */
  static final long OPS_PASS_INTERVAL_MS = 15_000;

  /** The shortest time between two passes when too many minutes are open. It limits read load. */
  static final long MIN_FORCED_PASS_MS = 1_000;

  /** The longest time that a deletion waits for the batch in flight. */
  public static final long DELETE_FENCE_TIMEOUT_MS = 30_000;

  /** The drain waits at most this number of short pauses for the offers in progress. */
  static final int OFFER_WAIT_ROUNDS = 10_000;

  /** The length of one pause while the drain waits for offers in progress. */
  static final long OFFER_WAIT_NANOS = 100_000;

  /** The time between two loads of the DELETED table. */
  public static final long TOMBSTONE_REFRESH_MS = 60_000;

  /** The longest time that close spends to write the spans on the queue. */
  static final long DRAIN_TIMEOUT_MS = 30_000;

  /** The extra time that close waits for the writer thread after the drain time. */
  static final long JOIN_MARGIN_MS = 5_000;

  /** The part of the drain time that the drain keeps for the last rollup pass. */
  static final long OPS_FLUSH_RESERVE_MS = 5_000;

  /** The longest wait of the writer thread for a new span. */
  static final long MAX_POLL_MS = 100;

  static final String THREAD_NAME = "phoenix-trace-span-writer";

  private final SpanStore.Factory factory;
  private final ServerStats stats;
  private final Clock clock;
  private final ArrayBlockingQueue<SpanRecord> queue;
  private final int batchSize;
  private final long flushIntervalNanos;
  private final long maxBatchBytes;
  private final long maxQueueBytes;
  private final long maxSpanBytes;
  private final TombstoneCache tombstones;
  private final OpsAggregator ops;
  private final CountDownLatch stopLatch = new CountDownLatch(1);
  private final Object lifecycle = new Object();
  private final AtomicLong queuedBytes = new AtomicLong();
  private final AtomicInteger offersInFlight = new AtomicInteger();
  private final AtomicBoolean warnedOversized = new AtomicBoolean();

  private volatile boolean accepting = true;
  private volatile boolean stopping;
  // The end of the drain time. Close sets it before it sets stopping.
  private volatile long stopDeadlineNanos;
  // True after the last count of the queue. A span that joins the queue after the seal is lost.
  private volatile boolean sealed;
  /** The open rollup minutes for readers outside the writer thread. Only that thread sets it. */
  private volatile int openRollupMinutes;
  // Runs in an offer after the check of accepting. Only tests set it.
  private volatile Runnable offerHook;
  private volatile int offerWaitRounds = OFFER_WAIT_ROUNDS;

  // The deletion fence. Guarded by fence.
  private final Object fence = new Object();
  private long batchesChecked;
  private long batchesDone;
  // The highest batch count for which a deletion stopped its wait after the timeout.
  private long timedOutTarget;

  // Guarded by lifecycle.
  private long joinMillis = DRAIN_TIMEOUT_MS + JOIN_MARGIN_MS;
  private long joinMarginMillis = JOIN_MARGIN_MS;

  // Guarded by lifecycle.
  private Thread thread;
  private boolean initialized;
  private boolean closed;

  // Used only by the writer thread, or by the caller before the thread starts or with no thread.
  private SpanStore store;
  private final List<SpanRecord> pending = new ArrayList<>();
  private long pendingBytes;
  private long pendingSinceNanos;
  private long backoffNanos = TimeUnit.MILLISECONDS.toNanos(INITIAL_BACKOFF_MS);
  private long nextConnectNanos;
  private long lastOpsPassNanos;
  private long lastRefreshNanos;
  private boolean warnedOutOfWindow;

  /**
   * Makes a writer from the trace server configuration. The writer opens no connection until
   * {@link #start()}.
   * @throws IllegalArgumentException if a writer setting is not valid. The message names the key.
   */
  public SpanWriter(Configuration conf, ServerStats stats, Clock clock) {
    this(JdbcSpanStore.factory(TraceServerConfig.jdbcUrl(conf), TraceServerConfig.serverId(conf)),
      stats, clock,
      TraceServerConfig.positiveInt(conf, TraceServerConfig.QUEUE_CAPACITY_KEY,
        TraceServerConfig.DEFAULT_QUEUE_CAPACITY),
      TraceServerConfig.positiveInt(conf, TraceServerConfig.WRITER_BATCH_SIZE_KEY,
        TraceServerConfig.DEFAULT_WRITER_BATCH_SIZE),
      TraceServerConfig.positiveLong(conf, TraceServerConfig.WRITER_FLUSH_INTERVAL_MS_KEY,
        TraceServerConfig.DEFAULT_WRITER_FLUSH_INTERVAL_MS),
      MAX_BATCH_BYTES, TraceServerConfig.queueMaxBytes(conf), MAX_SPAN_BYTES,
      new TombstoneCache(clock), new OpsAggregator());
  }

  SpanWriter(SpanStore.Factory factory, ServerStats stats, Clock clock, int queueCapacity,
    int batchSize, long flushIntervalMs, long maxBatchBytes, TombstoneCache tombstones,
    OpsAggregator ops) {
    this(factory, stats, clock, queueCapacity, batchSize, flushIntervalMs, maxBatchBytes,
      TraceServerConfig.defaultQueueMaxBytes(), MAX_SPAN_BYTES, tombstones, ops);
  }

  SpanWriter(SpanStore.Factory factory, ServerStats stats, Clock clock, int queueCapacity,
    int batchSize, long flushIntervalMs, long maxBatchBytes, long maxQueueBytes, long maxSpanBytes,
    TombstoneCache tombstones, OpsAggregator ops) {
    if (
      queueCapacity < 1 || batchSize < 1 || flushIntervalMs < 1 || maxBatchBytes < 1
        || maxQueueBytes < 1 || maxSpanBytes < 1
    ) {
      throw new IllegalArgumentException("Writer limits must be positive");
    }
    this.factory = Objects.requireNonNull(factory, "factory");
    this.stats = Objects.requireNonNull(stats, "stats");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.queue = new ArrayBlockingQueue<>(queueCapacity);
    this.batchSize = batchSize;
    this.flushIntervalNanos = TimeUnit.MILLISECONDS.toNanos(flushIntervalMs);
    this.maxBatchBytes = maxBatchBytes;
    this.maxQueueBytes = maxQueueBytes;
    this.maxSpanBytes = maxSpanBytes;
    this.tombstones = Objects.requireNonNull(tombstones, "tombstones");
    this.ops = Objects.requireNonNull(ops, "ops");
    this.nextConnectNanos = clock.nanoTime();
  }

  /**
   * Opens the connection, loads the deleted traces and starts the writer thread. The writer must
   * know the deleted traces before it writes, so a failure stops the start.
   * @throws SQLException if the connection or the load fails
   */
  public void start() throws SQLException {
    synchronized (lifecycle) {
      if (closed || thread != null) {
        throw new IllegalStateException("The span writer is closed or started already");
      }
      initialize();
      Thread t = new Thread(this::run, THREAD_NAME);
      t.setDaemon(true);
      t.start();
      thread = t;
    }
  }

  /** Does the start work without the thread, so tests can drive the writer step by step. */
  void initialize() throws SQLException {
    synchronized (lifecycle) {
      if (initialized) {
        throw new IllegalStateException("The span writer is initialized already");
      }
      stats.setQueueDepthSupplier(queue::size);
      store = factory.open();
      try {
        loadTombstones();
      } catch (SQLException | RuntimeException e) {
        closeStoreQuietly();
        throw e;
      }
      long now = clock.nanoTime();
      lastOpsPassNanos = now;
      initialized = true;
    }
  }

  @Override
  public int offer(String ingestPrincipal, List<SpanRecord> spans) {
    if (spans == null || spans.isEmpty()) {
      return 0;
    }
    for (SpanRecord s : spans) {
      Objects.requireNonNull(s, "A span list must not hold null");
    }
    int accepted = 0;
    int oversized = 0;
    // The drain waits for this count, so no span joins the queue after the drain counts it.
    offersInFlight.incrementAndGet();
    try {
      if (accepting) {
        Runnable hook = offerHook;
        if (hook != null) {
          hook.run();
        }
        for (SpanRecord s : spans) {
          long size = estimateBytes(s);
          // An oversized span ends the offer, so the accepted spans stay a prefix of the list.
          if (size > maxSpanBytes) {
            oversized++;
            break;
          }
          if (!reserveBytes(size)) {
            break;
          }
          if (!queue.offer(s)) {
            queuedBytes.addAndGet(-size);
            break;
          }
          accepted++;
        }
      }
    } finally {
      offersInFlight.decrementAndGet();
    }
    if (accepted > 0 && sealed) {
      // The writer counted the queue before these spans arrived, so no one else writes or counts
      // them. The volatile seal and the queue lock order the two counts.
      int late = clearQueue();
      if (late > 0) {
        stats.writerError(late);
      }
    }
    if (oversized > 0 && warnedOversized.compareAndSet(false, true)) {
      LOGGER.warn("The span writer drops spans that are larger than {} bytes", maxSpanBytes);
    }
    stats.add(ingestPrincipal, ServerStats.Counter.SPANS_ACCEPTED, accepted);
    stats.add(ingestPrincipal, ServerStats.Counter.SPANS_DROPPED, spans.size() - accepted);
    return accepted;
  }

  /** Reserves queue space for a span. Returns false if the queue has no space for it. */
  private boolean reserveBytes(long size) {
    if (queuedBytes.addAndGet(size) <= maxQueueBytes) {
      return true;
    }
    queuedBytes.addAndGet(-size);
    return false;
  }

  /**
   * Marks a trace as deleted. After this method returns, the writer stores no new spans of the
   * trace. Thus the deletion API calls it before it deletes the stored rows of the trace.
   * <p>
   * A batch that the writer checked before the mark can still store spans of the trace. Thus the
   * method waits until that batch ends, for at most {@link #DELETE_FENCE_TIMEOUT_MS}. After a
   * timeout, the method logs a warning.
   */
  @Override
  public void markDeleted(byte[] traceId) {
    tombstones.markDeleted(traceId);
    awaitBatchInFlight();
  }

  /**
   * Marks many traces as deleted. One wait for the batch in flight covers all of them.
   */
  @Override
  public void markDeleted(List<byte[]> traceIds) {
    for (byte[] id : traceIds) {
      tombstones.markDeleted(id);
    }
    awaitBatchInFlight();
  }

  /**
   * Waits until the batches that started their tombstone check before now end. When a wait for a
   * batch times out, later deletions do not wait for that batch again. The slow batch is past the
   * fence already, so one more wait adds no safety.
   */
  private void awaitBatchInFlight() {
    long deadline = clock.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DELETE_FENCE_TIMEOUT_MS);
    synchronized (fence) {
      long target = batchesChecked;
      if (target <= timedOutTarget) {
        return;
      }
      while (batchesDone < target) {
        long left = deadline - clock.nanoTime();
        if (left <= 0) {
          timedOutTarget = target;
          LOGGER.warn("A deletion did not wait for the batch in flight, which can still store"
            + " spans of the deleted trace");
          return;
        }
        try {
          fence.wait(Math.max(1, Math.min(TimeUnit.NANOSECONDS.toMillis(left), MAX_POLL_MS)));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return;
        }
      }
    }
  }

  /**
   * Stops the writer. New spans are dropped from now on. The drain time of
   * {@link #DRAIN_TIMEOUT_MS} starts now. The writer writes the spans on the queue until
   * {@link #OPS_FLUSH_RESERVE_MS} before the end of that time. Then it writes all open rollup
   * minutes and closes the connection. Spans that are still on the queue then count as lost.
   */
  @Override
  public void close() {
    shutdown();
  }

  /**
   * Stops the writer in the same way as {@link #close()}.
   * @return false if the writer thread is still alive after its interrupt. That thread can still
   *         hold spans, and the process loses them when it exits.
   */
  public boolean shutdown() {
    Thread t;
    boolean drainHere;
    long join;
    long margin;
    synchronized (lifecycle) {
      if (closed) {
        // A repeated call does not wait again. It reports the state of the thread now.
        return thread == null || !thread.isAlive();
      }
      closed = true;
      accepting = false;
      stopDeadlineNanos = clock.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DRAIN_TIMEOUT_MS);
      stopping = true;
      stopLatch.countDown();
      t = thread;
      drainHere = t == null && initialized;
      join = joinMillis;
      margin = joinMarginMillis;
    }
    if (t == null) {
      if (drainHere) {
        drain();
      } else {
        discardQueue();
      }
      return true;
    }
    try {
      t.join(join);
      if (t.isAlive()) {
        LOGGER.warn("The span writer did not stop in time, so close interrupts it");
        t.interrupt();
        t.join(margin);
      }
    } catch (InterruptedException e) {
      t.interrupt();
      Thread.currentThread().interrupt();
    }
    if (t.isAlive()) {
      LOGGER.error("The span writer thread did not end after its interrupt. About {} spans stay"
        + " on the queue and are lost at exit", stats.snapshot().getQueueDepth());
      return false;
    }
    return true;
  }

  /** Sets the join times of close. Unit tests use short times. */
  void setJoinTimeouts(long joinMillis, long marginMillis) {
    synchronized (lifecycle) {
      this.joinMillis = joinMillis;
      this.joinMarginMillis = marginMillis;
    }
  }

  /**
   * The loop of the writer thread. An unexpected error does not stop the thread, because with no
   * writer thread the queue fills and drops all new spans. A virtual machine error stops the
   * writer. The writer then refuses new spans and counts the queued spans as lost.
   */
  private void run() {
    while (!stopping) {
      try {
        step(nextWaitMillis());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        break;
      } catch (VirtualMachineError e) {
        stopAfterFatalError(e);
        throw e;
      } catch (Throwable e) {
        LOGGER.error("The span writer had an unexpected error: {}", describe(e));
        if (!pause()) {
          break;
        }
      }
    }
    drain();
  }

  /** Waits a short time after an unexpected error. Returns false if the thread is interrupted. */
  private boolean pause() {
    try {
      stopLatch.await(MAX_POLL_MS, TimeUnit.MILLISECONDS);
      return true;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  /** Stops the writer after a virtual machine error and counts the spans it holds as lost. */
  private void stopAfterFatalError(Throwable e) {
    accepting = false;
    awaitOffers();
    sealed = true;
    int left = pending.size() + clearQueue();
    pending.clear();
    pendingBytes = 0;
    stats.writerError(left);
    closeStoreQuietly();
    LOGGER.error("The span writer stops after a fatal error and loses {} spans: {}", left,
      describe(e));
  }

  /**
   * Runs one writer cycle. The cycle connects if needed and loads the deleted traces when due. It
   * takes spans from the queue, writes the batch when due and runs a rollup pass when due.
   * @param waitMillis the longest wait for a span on an empty queue. Tests use zero.
   */
  void step(long waitMillis) throws InterruptedException {
    long now = clock.nanoTime();
    if (store == null && !reconnect(now)) {
      if (waitMillis > 0) {
        stopLatch.await(waitMillis, TimeUnit.MILLISECONDS);
      }
      return;
    }
    if (
      now - lastRefreshNanos >= TimeUnit.MILLISECONDS.toNanos(TOMBSTONE_REFRESH_MS)
        && !refreshTombstones()
    ) {
      // The pending spans wait in memory for the new connection.
      return;
    }
    fill(waitMillis);
    if (isBatchDue(clock.nanoTime())) {
      writeBatch();
    }
    flushOps(false);
  }

  /** Returns the wait of the writer thread for the next cycle. */
  long nextWaitMillis() {
    long now = clock.nanoTime();
    long waitNanos;
    if (store == null) {
      waitNanos = nextConnectNanos - now;
    } else if (pending.isEmpty()) {
      waitNanos = TimeUnit.MILLISECONDS.toNanos(MAX_POLL_MS);
    } else {
      waitNanos = pendingSinceNanos + flushIntervalNanos - now;
    }
    long waitMillis = TimeUnit.NANOSECONDS.toMillis(Math.max(0, waitNanos));
    return Math.min(waitMillis, MAX_POLL_MS);
  }

  private boolean reconnect(long now) {
    if (now - nextConnectNanos < 0) {
      return false;
    }
    return openStore(now);
  }

  private boolean openStore(long now) {
    try {
      store = factory.open();
      LOGGER.info("The span writer opened a new connection");
      return true;
    } catch (SQLException | RuntimeException e) {
      LOGGER.warn("The span writer could not open a connection: {}", describe(e));
      scheduleReconnect(now);
      return false;
    }
  }

  private void scheduleReconnect(long now) {
    nextConnectNanos = now + backoffNanos;
    backoffNanos = Math.min(backoffNanos * 2, TimeUnit.MILLISECONDS.toNanos(MAX_BACKOFF_MS));
  }

  /** Takes spans from the queue until the batch is full or the queue is empty. */
  private void fill(long waitMillis) throws InterruptedException {
    long wait = waitMillis;
    while (pending.size() < batchSize && pendingBytes < maxBatchBytes) {
      SpanRecord s = queue.poll();
      if (s == null) {
        if (wait <= 0) {
          return;
        }
        s = queue.poll(wait, TimeUnit.MILLISECONDS);
        wait = 0;
        if (s == null) {
          return;
        }
      }
      if (pending.isEmpty()) {
        pendingSinceNanos = clock.nanoTime();
      }
      long size = estimateBytes(s);
      queuedBytes.addAndGet(-size);
      pending.add(s);
      pendingBytes += size;
    }
  }

  /** Removes all spans from the queue and returns their number. */
  private int clearQueue() {
    int n = 0;
    for (SpanRecord s = queue.poll(); s != null; s = queue.poll()) {
      queuedBytes.addAndGet(-estimateBytes(s));
      n++;
    }
    return n;
  }

  /**
   * Waits a bounded time for the offers in progress. Call it after the writer stops to accept
   * spans. The wait lets the writer store most late spans. The seal handles an offer that is still
   * in progress after the wait.
   */
  private void awaitOffers() {
    int rounds = offerWaitRounds;
    for (int i = 0; offersInFlight.get() > 0 && i < rounds; i++) {
      LockSupport.parkNanos(OFFER_WAIT_NANOS);
    }
  }

  private boolean isBatchDue(long now) {
    return !pending.isEmpty() && (pending.size() >= batchSize || pendingBytes >= maxBatchBytes
      || now - pendingSinceNanos >= flushIntervalNanos || stopping);
  }

  /**
   * Writes the pending spans in one commit. A failure drops them. The deletion fence records the
   * start of the batch before its tombstone check. It records the end after the commit or the
   * rollback.
   * <p>
   * The writer loads the deleted traces first when the cache is old. Thus the check never uses a
   * cache that is older than {@link #TOMBSTONE_REFRESH_MS}. If the load fails, the spans stay
   * pending for the new connection.
   */
  private void writeBatch() {
    if (
      store != null && clock.nanoTime() - lastRefreshNanos
          >= TimeUnit.MILLISECONDS.toNanos(TOMBSTONE_REFRESH_MS)
        && !refreshTombstones()
    ) {
      return;
    }
    synchronized (fence) {
      batchesChecked++;
    }
    try {
      writeCheckedBatch();
    } finally {
      synchronized (fence) {
        batchesDone++;
        fence.notifyAll();
      }
    }
  }

  private void writeCheckedBatch() {
    long checkedNanos = clock.nanoTime();
    List<SpanRecord> batch = new ArrayList<>(pending.size());
    int deleted = 0;
    for (SpanRecord s : pending) {
      if (tombstones.isDeleted(s.getTraceId())) {
        deleted++;
      } else {
        batch.add(s);
      }
    }
    pending.clear();
    pendingBytes = 0;
    if (deleted > 0) {
      stats.spansTombstoned(deleted);
    }
    if (batch.isEmpty()) {
      return;
    }
    if (store == null) {
      stats.writerError(batch.size());
      return;
    }
    long start = clock.nanoTime();
    try {
      for (SpanRecord s : batch) {
        store.upsertSpan(s);
        if (s.isRoot()) {
          store.upsertTrace(s);
        }
      }
      store.commit();
    } catch (SQLException | RuntimeException e) {
      fail(batch.size(), "a batch of " + batch.size() + " spans", e);
      return;
    } catch (Error e) {
      // The writes must not stay on the connection. The thread loop decides the next step.
      fail(batch.size(), "a batch of " + batch.size() + " spans", e);
      throw e;
    }
    long end = clock.nanoTime();
    stats.batchWritten(batch.size(), end - start);
    backoffNanos = TimeUnit.MILLISECONDS.toNanos(INITIAL_BACKOFF_MS);
    if (end - checkedNanos > TimeUnit.MILLISECONDS.toNanos(DELETE_FENCE_TIMEOUT_MS)) {
      removeLateDeletes(batch, end - checkedNanos);
    }
    long nowMillis = clock.currentTimeMillis();
    for (SpanRecord s : batch) {
      if (!ops.add(s, nowMillis) && !warnedOutOfWindow) {
        warnedOutOfWindow = true;
        LOGGER.warn("Spans with a start time far from now do not go into the operation rollups");
      }
    }
    openRollupMinutes = ops.openMinutes();
  }

  /**
   * Removes the spans of a late batch that belong to traces deleted after the tombstone check. A
   * batch is late when its commit ends more than {@link #DELETE_FENCE_TIMEOUT_MS} after the check.
   * A deletion then stops its wait for the batch, and the second deletion can come before the
   * commit. Thus the writer loads the deleted traces again and removes those rows itself.
   */
  private void removeLateDeletes(List<SpanRecord> batch, long lateNanos) {
    int removed = 0;
    try {
      loadTombstones();
      Set<ByteBuffer> traces = new HashSet<>();
      for (SpanRecord s : batch) {
        if (!tombstones.isDeleted(s.getTraceId())) {
          continue;
        }
        removed++;
        if (traces.add(ByteBuffer.wrap(s.getTraceId()))) {
          store.deleteSpans(s.getTraceId());
        }
        if (s.isRoot()) {
          store.deleteTrace(s);
        }
      }
      if (removed > 0) {
        store.commit();
      }
    } catch (SQLException | RuntimeException e) {
      fail(0, "the removal of deleted spans from a late batch", e);
      return;
    } catch (Error e) {
      fail(0, "the removal of deleted spans from a late batch", e);
      throw e;
    }
    LOGGER.warn(
      "A batch of {} spans ended {} ms after its check of the deleted traces. The writer"
        + " removed {} spans of traces that were deleted in that time",
      batch.size(), TimeUnit.NANOSECONDS.toMillis(lateNanos), removed);
  }

  /**
   * Runs a rollup pass when it is due, or always if {@code all} is true. With {@code all}, the pass
   * takes every open minute.
   */
  private void flushOps(boolean all) {
    long now = clock.nanoTime();
    long since = now - lastOpsPassNanos;
    boolean due = since >= TimeUnit.MILLISECONDS.toNanos(OPS_PASS_INTERVAL_MS)
      || ops.isOverLimit() && since >= TimeUnit.MILLISECONDS.toNanos(MIN_FORCED_PASS_MS);
    if (!all && !due) {
      return;
    }
    if (store == null) {
      // The deltas stay in memory until the writer has a connection again.
      return;
    }
    lastOpsPassNanos = now;
    TreeMap<Long, Map<OpsKey, OpsCell>> ready =
      all ? ops.takeAll() : ops.takeDue(clock.currentTimeMillis());
    openRollupMinutes = ops.openMinutes();
    if (ready.isEmpty()) {
      return;
    }
    try {
      // Read all stored rows before the first write, because a read does not see the writes that
      // are not committed yet. One read covers many minutes.
      Map<Long, Map<OpsKey, OpsCell>> stored = store.readOps(ready.keySet());
      for (Map.Entry<Long, Map<OpsKey, OpsCell>> e : ready.entrySet()) {
        Map<OpsKey, OpsCell> old = stored.get(e.getKey());
        Map<OpsKey, OpsCell> rows = OpsAggregator.merge(old == null ? new HashMap<>() : old,
          e.getValue(), ops.maxKeysPerMinute());
        for (Map.Entry<OpsKey, OpsCell> row : rows.entrySet()) {
          store.upsertOps(e.getKey(), row.getKey(), row.getValue());
        }
      }
      store.commit();
    } catch (SQLException | RuntimeException e) {
      fail(0, "the rollups of " + ready.size() + " minutes", e);
    } catch (Error e) {
      fail(0, "the rollups of " + ready.size() + " minutes", e);
      throw e;
    }
  }

  /** Loads the recent rows of the DELETED table into the cache. */
  private void loadTombstones() throws SQLException {
    // The age of the cache counts from the start of the load, because rows that come after the
    // start can be missing.
    long started = clock.nanoTime();
    long[] invalid = { 0 };
    store.loadTombstones(clock.currentTimeNanos(), tombstones.maxEntries(), (id, deletedNs) -> {
      if (TraceIds.isValidTraceId(id)) {
        tombstones.add(id, deletedNs);
      } else {
        invalid[0]++;
      }
    });
    tombstones.expire();
    lastRefreshNanos = started;
    if (invalid[0] > 0) {
      LOGGER.warn("The DELETED table holds {} rows with a trace id that is not valid", invalid[0]);
    }
  }

  /**
   * Loads the DELETED table again. A failure keeps the cache. The connection is probably broken, so
   * the writer closes it and loads the table again on the new connection.
   * @return false if the load failed
   */
  private boolean refreshTombstones() {
    try {
      loadTombstones();
      return true;
    } catch (SQLException | RuntimeException e) {
      LOGGER.warn("The span writer could not load the deleted traces: {}", describe(e));
      closeStoreQuietly();
      scheduleReconnect(clock.nanoTime());
      return false;
    }
  }

  /**
   * Handles a failed commit: count the loss and roll back. A data error keeps the connection,
   * because the connection works and a new connection does not help. Any other failure closes the
   * connection and schedules a new connection.
   */
  private void fail(long spansLost, String what, Throwable e) {
    stats.writerError(spansLost);
    LOGGER.warn("The span writer lost {}: {}", what, describe(e));
    boolean keep = isDataError(e);
    try {
      store.rollback();
    } catch (SQLException | RuntimeException ignored) {
      // The connection closes next, which also discards the writes.
      keep = false;
    }
    if (keep) {
      return;
    }
    closeStoreQuietly();
    scheduleReconnect(clock.nanoTime());
  }

  /**
   * Returns true if a failure comes from the data of the commit and not from the connection. These
   * are SQL data, constraint and limit errors, and bad arguments. They also include HBase errors
   * that a retry cannot fix, such as a cell that is too large.
   */
  static boolean isDataError(Throwable t) {
    int depth = 0;
    for (Throwable c = t; c != null && depth < 5; c = c.getCause(), depth++) {
      if (c instanceof IllegalArgumentException || c instanceof DoNotRetryIOException) {
        return true;
      }
      if (c instanceof SQLException) {
        String state = ((SQLException) c).getSQLState();
        if (
          state != null
            && (state.startsWith("22") || state.startsWith("23") || state.startsWith("LIM"))
        ) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * Writes the spans on the queue until the queue is empty or the span part of the drain time ends.
   * Then writes all open rollup minutes and closes the connection. The span part ends
   * {@link #OPS_FLUSH_RESERVE_MS} before the drain time, so the rollup pass gets time before close
   * interrupts the thread. With no connection, the drain tries to connect once and does not wait
   * for the backoff.
   */
  private void drain() {
    awaitOffers();
    long end = stopping
      ? stopDeadlineNanos
      : clock.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DRAIN_TIMEOUT_MS);
    long deadline = end - TimeUnit.MILLISECONDS.toNanos(OPS_FLUSH_RESERVE_MS);
    boolean triedConnect = false;
    while ((!pending.isEmpty() || !queue.isEmpty()) && clock.nanoTime() - deadline < 0) {
      if (store == null) {
        if (triedConnect) {
          break;
        }
        triedConnect = true;
        if (!openStore(clock.nanoTime())) {
          break;
        }
      }
      try {
        fill(0);
      } catch (InterruptedException e) {
        // A fill with no wait does not block, so this exception does not occur.
        Thread.currentThread().interrupt();
        break;
      }
      writeBatch();
    }
    if (store == null && !triedConnect && ops.openMinutes() > 0) {
      openStore(clock.nanoTime());
    }
    flushOps(true);
    sealed = true;
    int left = pending.size() + clearQueue();
    pending.clear();
    pendingBytes = 0;
    if (left > 0) {
      stats.writerError(left);
      LOGGER.warn("The span writer stopped with {} spans that it did not write", left);
    }
    int lostMinutes = ops.takeAll().size();
    openRollupMinutes = 0;
    if (lostMinutes > 0) {
      // The loss counts as a writer error, so the stop of the daemon is not clean.
      stats.writerError(0);
      LOGGER.warn("The span writer stopped with the rollups of {} minutes not written",
        lostMinutes);
    }
    closeStoreQuietly();
  }

  /** Drops the queue of a writer that never started. */
  private void discardQueue() {
    awaitOffers();
    sealed = true;
    int left = clearQueue();
    if (left > 0) {
      stats.writerError(left);
      LOGGER.warn("The span writer closed before its start with {} spans on the queue", left);
    }
  }

  private void closeStoreQuietly() {
    if (store == null) {
      return;
    }
    try {
      store.close();
    } catch (SQLException | RuntimeException e) {
      LOGGER.debug("Close of the writer connection failed: {}", describe(e));
    }
    store = null;
  }

  /**
   * Returns the estimated mutation size of a span in bytes. It counts the BSON documents, the text
   * columns at three bytes per character, and a fixed overhead per row. A root span also writes a
   * TRACES row.
   */
  static long estimateBytes(SpanRecord s) {
    long bytes =
      ROW_OVERHEAD_BYTES + documentBytes(s.getAttributes()) + documentBytes(s.getResource())
        + documentBytes(s.getEvents()) + textBytes(s.getService()) + textBytes(s.getName())
        + textBytes(s.getStatusMessage()) + textBytes(s.getIngestPrincipal());
    if (s.isRoot()) {
      bytes += ROW_OVERHEAD_BYTES + textBytes(s.getService()) + textBytes(s.getName())
        + textBytes(s.getPhoenixUser()) + textBytes(s.getTenantId());
    }
    return bytes;
  }

  private static long documentBytes(RawBsonDocument doc) {
    return doc == null ? 0 : doc.getByteBuffer().remaining();
  }

  private static long textBytes(String s) {
    // One UTF-16 character takes at most three bytes in UTF-8.
    return s == null ? 0 : 3L * s.length();
  }

  /**
   * Describes an error for the log by its classes and SQL codes. The messages can hold span values,
   * so the description leaves them out.
   */
  static String describe(Throwable t) {
    StringBuilder sb = new StringBuilder();
    int depth = 0;
    for (Throwable c = t; c != null && depth < 5; c = c.getCause(), depth++) {
      if (depth > 0) {
        sb.append(" caused by ");
      }
      sb.append(c.getClass().getName());
      if (c instanceof SQLException) {
        SQLException se = (SQLException) c;
        sb.append(" (SQLState ").append(se.getSQLState()).append(", error code ")
          .append(se.getErrorCode()).append(')');
      }
    }
    return sb.toString();
  }

  /**
   * Returns the number of rollup minutes in memory that the writer did not write yet. The value
   * comes from the last change on the writer thread, so it can be a little old.
   */
  public int openRollupMinutes() {
    return openRollupMinutes;
  }

  // Package-private views and controls for the tests.

  /** Sets a task that runs in each offer after the check of accepting. */
  void setOfferHook(Runnable hook) {
    this.offerHook = hook;
  }

  /** Sets the number of pauses that the stop waits for the offers in progress. */
  void setOfferWaitRounds(int rounds) {
    this.offerWaitRounds = rounds;
  }

  int pendingCount() {
    return pending.size();
  }

  int queueSize() {
    return queue.size();
  }

  long queuedBytes() {
    return queuedBytes.get();
  }

  boolean isConnected() {
    return store != null;
  }

  long backoffMillis() {
    return TimeUnit.NANOSECONDS.toMillis(backoffNanos);
  }

  OpsAggregator ops() {
    return ops;
  }

  TombstoneCache tombstones() {
    return tombstones;
  }

  boolean isAlive() {
    synchronized (lifecycle) {
      return thread != null && thread.isAlive();
    }
  }
}
