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

import static org.apache.phoenix.traceserver.api.ApiFixtures.span;
import static org.apache.phoenix.traceserver.api.ApiFixtures.traceId;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.sql.SQLException;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.phoenix.traceserver.model.ManualClock;
import org.apache.phoenix.traceserver.model.ServerStats;
import org.apache.phoenix.traceserver.model.TraceIds;
import org.apache.phoenix.traceserver.store.SpanWriter;
import org.junit.Before;
import org.junit.Test;

public class RedeleterTest {
  private ServerStats stats;
  private FakeTraceStore store;
  private ManualScheduler scheduler;

  @Before
  public void setUp() {
    stats = new ServerStats(new ManualClock(1000));
    store = new FakeTraceStore();
    scheduler = new ManualScheduler();
  }

  private Redeleter redeleter(int maxPending) {
    return new Redeleter(store.factory(), stats, scheduler, maxPending);
  }

  private void addTrace(int n) {
    store.addTrace(traceId(n), 1000L * n, "svc", "root", 10L, false, "alice", null, null);
    store.addSpans(span(n, 1, 0, "svc", "root", 1000L * n, 1000L * n + 10, false));
  }

  @Test
  public void testSecondDeletionRunsAfterTheRefresh() {
    Redeleter r = redeleter(Redeleter.MAX_PENDING_TRACES);
    assertTrue(Redeleter.DELAY_MS > SpanWriter.TOMBSTONE_REFRESH_MS);
    assertEquals(0, r.schedule(Collections.emptyList()));
    assertTrue(scheduler.tasks.isEmpty());
    assertEquals(2, r.schedule(Arrays.asList(traceId(1), traceId(2))));
    assertEquals(Arrays.asList(Redeleter.DELAY_MS), scheduler.delays);
    assertEquals(2, r.pending());
    // Another trace server wrote spans before it knew of the deletion.
    addTrace(1);
    addTrace(2);
    addTrace(3);
    assertEquals(0, store.opened);
    assertEquals(1, scheduler.runAll());
    String hex1 = TraceIds.toHex(traceId(1));
    String hex2 = TraceIds.toHex(traceId(2));
    assertEquals(Arrays.asList("find:" + hex1, "spans:" + hex1, "trace:" + hex1, "find:" + hex2,
      "spans:" + hex2, "trace:" + hex2), store.calls);
    assertEquals(1, store.traces.size());
    assertEquals(1, store.spans.size());
    assertEquals(1, store.opened);
    assertEquals(1, store.closed);
    assertEquals(0, r.pending());
    ServerStats.Snapshot s = stats.snapshot();
    assertEquals(0, s.getRedeletesDropped());
    assertEquals(0, s.getRedeleteFailures());
    // The second deletion writes no tombstone.
    assertTrue(store.tombstones.isEmpty());
  }

  @Test
  public void testLimitDropsAndCounts() {
    Redeleter r = redeleter(3);
    assertEquals(2, r.schedule(Arrays.asList(traceId(1), traceId(2))));
    assertEquals(1, r.schedule(Arrays.asList(traceId(3), traceId(4))));
    assertEquals(0, r.schedule(Arrays.asList(traceId(5))));
    assertEquals(3, r.pending());
    assertEquals(2, stats.snapshot().getRedeletesDropped());
    assertEquals(2, scheduler.runAll());
    assertEquals(0, r.pending());
    // The places are free again after the run.
    assertEquals(1, r.schedule(Arrays.asList(traceId(6))));
  }

  @Test
  public void testFailureCountsTheRemainingTraces() {
    Redeleter r = redeleter(Redeleter.MAX_PENDING_TRACES);
    store.failDeleteSpansAt = 2;
    r.schedule(Arrays.asList(traceId(1), traceId(2), traceId(3)));
    scheduler.runAll();
    assertEquals(2, stats.snapshot().getRedeleteFailures());
    assertEquals(1, store.closed);
    assertEquals(0, r.pending());

    Redeleter broken = new Redeleter(() -> {
      throw new SQLException("no cluster");
    }, stats, scheduler, Redeleter.MAX_PENDING_TRACES);
    broken.schedule(Arrays.asList(traceId(1), traceId(2)));
    scheduler.runAll();
    assertEquals(4, stats.snapshot().getRedeleteFailures());

    store.failDeleteSpansAt = 0;
    store.runtimeFailure = new IllegalStateException("bad state");
    r.schedule(Arrays.asList(traceId(1)));
    scheduler.runAll();
    assertEquals(5, stats.snapshot().getRedeleteFailures());
  }

  @Test
  public void testCloseDropsTheWaitingTraces() {
    Redeleter r = redeleter(Redeleter.MAX_PENDING_TRACES);
    r.schedule(Arrays.asList(traceId(1), traceId(2)));
    r.close();
    assertTrue(scheduler.stopped);
    assertEquals(0, r.pending());
    assertEquals(2, stats.snapshot().getRedeletesDropped());
    // A task that the scheduler still runs after the stop does nothing.
    scheduler.runAll();
    assertTrue(store.calls.isEmpty());
    assertEquals(0, store.opened);
    // A deletion after the stop gets no second deletion and is counted.
    assertEquals(0, r.schedule(Arrays.asList(traceId(3))));
    assertEquals(3, stats.snapshot().getRedeletesDropped());
    r.close();
    assertEquals(3, stats.snapshot().getRedeletesDropped());
  }

  @Test
  public void testRejectedScheduleIsCounted() {
    Redeleter r = redeleter(Redeleter.MAX_PENDING_TRACES);
    scheduler.reject = true;
    assertEquals(0, r.schedule(Arrays.asList(traceId(1), traceId(2))));
    assertEquals(0, r.pending());
    assertEquals(2, stats.snapshot().getRedeletesDropped());
  }

  @Test
  public void testThreadScheduler() throws Exception {
    Redeleter.ThreadScheduler s = new Redeleter.ThreadScheduler();
    assertFalse(s.isStarted());
    CountDownLatch ran = new CountDownLatch(1);
    s.schedule(ran::countDown, 0);
    assertTrue(s.isStarted());
    assertTrue(ran.await(10, TimeUnit.SECONDS));
    AtomicBoolean late = new AtomicBoolean();
    s.schedule(() -> late.set(true), TimeUnit.HOURS.toMillis(1));
    s.shutdown();
    assertFalse(late.get());
    try {
      s.schedule(() -> late.set(true), 0);
      fail("A stopped scheduler must refuse a task");
    } catch (RejectedExecutionException e) {
      // Expected.
    }
    s.shutdown();
    // A scheduler that never started stops with no thread.
    Redeleter.ThreadScheduler idle = new Redeleter.ThreadScheduler();
    idle.shutdown();
    assertFalse(idle.isStarted());
    try {
      idle.schedule(() -> late.set(true), 0);
      fail("A stopped scheduler must refuse a task");
    } catch (RejectedExecutionException e) {
      // Expected.
    }
    assertFalse(late.get());
  }

  @Test
  public void testRealSchedulerStopsWithTheRedeleter() {
    Redeleter r = new Redeleter(store.factory(), stats);
    assertEquals(1, r.schedule(Arrays.asList(traceId(1))));
    r.close();
    assertEquals(1, stats.snapshot().getRedeletesDropped());
    assertEquals(0, store.opened);
  }
}
