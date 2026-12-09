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
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.phoenix.traceserver.api.TraceStore.TraceKey;
import org.apache.phoenix.traceserver.model.ServerStats;
import org.apache.phoenix.traceserver.store.SpanWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Deletes the rows of deleted traces a second time, after the other trace servers know of the
 * deletion.
 * <p>
 * Another trace server learns of a deletion only at its next load of the DELETED table. Until then,
 * that server can still write spans of the trace. The second deletion removes these spans. It runs
 * after the load interval and the longest batch of a writer.
 * <p>
 * One thread runs the second deletions. The thread starts at the first deletion, so a server that
 * deletes nothing has no extra thread. A limit on the number of traces that wait protects the heap.
 * When the limit or a stop drops a trace, the server logs it and counts it. The DELETED row stays,
 * so the drop affects only the spans that another server wrote before it knew of the deletion.
 * <p>
 * The log messages hold only counts and the class of a failure. They hold no trace data.
 */
final class Redeleter implements AutoCloseable {
  private static final Logger LOGGER = LoggerFactory.getLogger(Redeleter.class);

  /** The time from the first deletion to the second deletion. */
  static final long DELAY_MS = SpanWriter.TOMBSTONE_REFRESH_MS + SpanWriter.DELETE_FENCE_TIMEOUT_MS;

  /** The largest number of traces that wait for their second deletion. */
  static final int MAX_PENDING_TRACES = 10_000;

  /** The longest time that a stop waits for a second deletion in progress. */
  static final long STOP_WAIT_MS = 5_000;

  /** Runs a task once after a delay. Tests replace it, so they control the time. */
  interface Scheduler {
    /**
     * Runs a task once after a delay.
     * @throws RejectedExecutionException if the scheduler stopped
     */
    void schedule(Runnable task, long delayMs);

    /** Stops the scheduler. Tasks that did not start never run. */
    void shutdown();
  }

  private final TraceStore.Factory stores;
  private final ServerStats stats;
  private final Scheduler scheduler;
  private final int maxPending;
  private final AtomicInteger pending = new AtomicInteger();
  private final Set<Batch> waiting = ConcurrentHashMap.newKeySet();
  private volatile boolean closed;

  /** Makes the redeleter with its own thread. */
  Redeleter(TraceStore.Factory stores, ServerStats stats) {
    this(stores, stats, new ThreadScheduler(), MAX_PENDING_TRACES);
  }

  Redeleter(TraceStore.Factory stores, ServerStats stats, Scheduler scheduler, int maxPending) {
    this.stores = Objects.requireNonNull(stores, "stores");
    this.stats = Objects.requireNonNull(stats, "stats");
    this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
    this.maxPending = maxPending;
  }

  /**
   * Schedules the second deletion of traces. The method does not wait for the deletion.
   * @param traceIds the 16 byte ids of the deleted traces
   * @return the number of traces that got a second deletion
   */
  int schedule(List<byte[]> traceIds) {
    int wanted = traceIds.size();
    if (wanted == 0) {
      return 0;
    }
    int taken = closed ? 0 : reserve(wanted);
    if (taken > 0) {
      Batch batch = new Batch(new ArrayList<>(traceIds.subList(0, taken)));
      waiting.add(batch);
      try {
        scheduler.schedule(batch, DELAY_MS);
      } catch (RejectedExecutionException e) {
        // The scheduler stopped. The first claim decides who counts the drop.
        if (batch.claim()) {
          taken = 0;
        }
      }
      if (closed && batch.claim()) {
        // The stop can miss a batch that joins the set after its scan. The first claim decides
        // who counts the drop.
        taken = 0;
      }
    }
    int dropped = wanted - taken;
    if (dropped > 0) {
      stats.redeletesDropped(dropped);
      LOGGER.warn("{} deleted traces get no second deletion. Spans that other trace servers wrote "
        + "before they knew of the deletion can stay until they expire.", dropped);
    }
    return taken;
  }

  /** Takes up to the given number of places below the limit and returns the number it took. */
  private int reserve(int wanted) {
    while (true) {
      int now = pending.get();
      int taken = Math.min(wanted, Math.max(0, maxPending - now));
      if (taken == 0 || pending.compareAndSet(now, now + taken)) {
        return taken;
      }
    }
  }

  /** Returns the number of traces that wait for their second deletion. */
  int pending() {
    return pending.get();
  }

  /**
   * Stops the thread. The traces that wait are dropped and counted. A deletion in progress gets a
   * short time to end.
   */
  @Override
  public void close() {
    closed = true;
    scheduler.shutdown();
    long dropped = 0;
    for (Batch b : waiting) {
      if (b.claim()) {
        dropped += b.traceIds.size();
      }
    }
    if (dropped > 0) {
      stats.redeletesDropped(dropped);
      LOGGER.info("The server stopped before the second deletion of {} deleted traces", dropped);
    }
  }

  /** The traces of one deletion request. A batch runs once or is dropped once. */
  private final class Batch implements Runnable {
    private final List<byte[]> traceIds;
    private final AtomicBoolean claimed = new AtomicBoolean();

    Batch(List<byte[]> traceIds) {
      this.traceIds = traceIds;
    }

    /** Takes the batch for a run or a drop. Only the first claim succeeds. */
    boolean claim() {
      if (!claimed.compareAndSet(false, true)) {
        return false;
      }
      waiting.remove(this);
      pending.addAndGet(-traceIds.size());
      return true;
    }

    @Override
    public void run() {
      if (claim()) {
        redelete(traceIds);
      }
    }
  }

  /**
   * Deletes the SPANS rows and the TRACES rows of each trace. The first failure ends the run, and
   * the traces that remain count as failed.
   */
  private void redelete(List<byte[]> traceIds) {
    int done = 0;
    try (TraceStore store = stores.open()) {
      for (byte[] traceId : traceIds) {
        List<TraceKey> keys = store.findTrace(traceId);
        store.deleteSpans(traceId);
        for (TraceKey k : keys) {
          store.deleteTraceRow(k);
        }
        done++;
      }
    } catch (SQLException | RuntimeException e) {
      int failed = traceIds.size() - done;
      if (failed > 0) {
        stats.redeleteFailed(failed);
        LOGGER.warn("The second deletion failed for {} deleted traces: {}", failed,
          e.getClass().getName());
      }
    }
  }

  /** Runs the tasks on one daemon thread that starts at the first task. */
  static final class ThreadScheduler implements Scheduler {
    private ScheduledThreadPoolExecutor executor;
    private boolean stopped;

    @Override
    public synchronized void schedule(Runnable task, long delayMs) {
      if (stopped) {
        throw new RejectedExecutionException("The scheduler stopped");
      }
      if (executor == null) {
        executor = new ScheduledThreadPoolExecutor(1, r -> {
          Thread t = new Thread(r, "trace-server-redelete");
          t.setDaemon(true);
          return t;
        });
        executor.setRemoveOnCancelPolicy(true);
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
      }
      executor.schedule(task, delayMs, TimeUnit.MILLISECONDS);
    }

    @Override
    public void shutdown() {
      ScheduledThreadPoolExecutor e;
      synchronized (this) {
        stopped = true;
        e = executor;
      }
      if (e == null) {
        return;
      }
      e.shutdownNow();
      try {
        if (!e.awaitTermination(STOP_WAIT_MS, TimeUnit.MILLISECONDS)) {
          LOGGER.warn("A second deletion did not end in {} ms after the stop", STOP_WAIT_MS);
        }
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
      }
    }

    /** Returns true if the thread started. */
    synchronized boolean isStarted() {
      return executor != null;
    }
  }
}
