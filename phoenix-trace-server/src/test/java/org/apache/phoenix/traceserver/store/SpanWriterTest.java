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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.DoNotRetryIOException;
import org.apache.phoenix.traceserver.TraceServerConfig;
import org.apache.phoenix.traceserver.model.ManualClock;
import org.apache.phoenix.traceserver.model.ServerStats;
import org.apache.phoenix.traceserver.model.ServerStats.Counter;
import org.apache.phoenix.traceserver.model.ServerStats.Snapshot;
import org.apache.phoenix.traceserver.model.SpanRecord;
import org.junit.Test;

public class SpanWriterTest {

  private static final String PRINCIPAL = "token:test";
  /** A time 30 seconds into a minute, so spans at this time fall in one minute. */
  private static final long START_MILLIS =
    1_700_000_030_000L - 1_700_000_030_000L % 60_000 + 30_000;

  private final ManualClock clock = new ManualClock(START_MILLIS);
  private final ServerStats stats = new ServerStats(clock);
  private final FakeSpanStore store = new FakeSpanStore();

  private SpanWriter writer(int capacity, int batch, long flushMs, long maxBytes) {
    return writer(capacity, batch, flushMs, maxBytes, new OpsAggregator());
  }

  private SpanWriter writer(int capacity, int batch, long flushMs, long maxBytes,
    OpsAggregator ops) {
    return new SpanWriter(store, stats, clock, capacity, batch, flushMs, maxBytes,
      new TombstoneCache(clock), ops);
  }

  private long nowNs() {
    return clock.currentTimeNanos();
  }

  private List<SpanRecord> roots(int first, int n) {
    List<SpanRecord> out = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      out.add(TestSpans.root(first + i, "svc", "SCAN default:T" + i, nowNs()));
    }
    return out;
  }

  private void advance(long millis) {
    clock.advance(millis, TimeUnit.MILLISECONDS);
  }

  /** Waits until a condition holds, for at most ten seconds. */
  private static void await(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() - deadline > 0) {
        fail("The condition did not become true in time");
      }
      Thread.sleep(5);
    }
  }

  /** Waits for a latch and keeps the interrupt status. */
  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** Runs two cycles one millisecond apart, so a writer with a 1 ms flush interval writes. */
  private void cycle(SpanWriter w) throws InterruptedException {
    w.step(0);
    advance(1);
    w.step(0);
  }

  @Test
  public void testOfferCountsAcceptedAndDroppedPerPrincipal() throws Exception {
    SpanWriter w = writer(3, 10, 1000, SpanWriter.MAX_BATCH_BYTES);
    w.initialize();
    assertEquals(3, w.offer(PRINCIPAL, roots(1, 5)));
    assertEquals(0, w.offer(PRINCIPAL, roots(10, 1)));
    assertEquals(0, w.offer(PRINCIPAL, Collections.<SpanRecord> emptyList()));
    assertEquals(0, w.offer(PRINCIPAL, null));
    Snapshot s = stats.snapshot();
    assertEquals(3, s.getIdentities().get(PRINCIPAL).get(Counter.SPANS_ACCEPTED));
    assertEquals(3, s.getIdentities().get(PRINCIPAL).get(Counter.SPANS_DROPPED));
    assertEquals(3, s.getQueueDepth());
    try {
      w.offer(PRINCIPAL, Arrays.asList(roots(20, 1).get(0), null));
      fail("A null span must be refused");
    } catch (NullPointerException e) {
      // Expected.
    }
    assertEquals(3, w.queueSize());
  }

  @Test
  public void testBatchBySizeAndTime() throws Exception {
    SpanWriter w = writer(100, 2, 1000, SpanWriter.MAX_BATCH_BYTES);
    w.initialize();
    List<SpanRecord> spans = roots(1, 4);
    spans.add(TestSpans.child(1, 2, "svc", "child", nowNs()));
    w.offer(PRINCIPAL, spans);
    w.step(0);
    assertEquals(2, store.spans.size());
    w.step(0);
    assertEquals(4, store.spans.size());
    w.step(0);
    assertEquals(4, store.spans.size());
    assertEquals(1, w.pendingCount());
    assertEquals(SpanWriter.MAX_POLL_MS, w.nextWaitMillis());
    advance(999);
    w.step(0);
    assertEquals(4, store.spans.size());
    assertEquals(1, w.nextWaitMillis());
    advance(1);
    assertEquals(0, w.nextWaitMillis());
    w.step(0);
    assertEquals(5, store.spans.size());
    assertEquals(4, store.traces.size());
    Snapshot s = stats.snapshot();
    assertEquals(3, s.getBatches());
    assertEquals(5, s.getSpansWritten());
    assertEquals(SpanWriter.MAX_POLL_MS, w.nextWaitMillis());
  }

  @Test
  public void testBatchByBytes() throws Exception {
    SpanRecord big = TestSpans.large(1, 2, nowNs(), 10_000);
    long one = SpanWriter.estimateBytes(big);
    assertTrue(one > 10_000);
    SpanWriter w = writer(100, 100, 1000, one + one / 2);
    w.initialize();
    w.offer(PRINCIPAL, Arrays.asList(big, TestSpans.large(1, 3, nowNs(), 10_000),
      TestSpans.large(1, 4, nowNs(), 10_000)));
    w.step(0);
    assertEquals(2, store.spans.size());
    assertEquals(1, w.queueSize());
    assertTrue(SpanWriter.estimateBytes(TestSpans.root(1, "s", "n", 0))
        > SpanWriter.estimateBytes(TestSpans.child(1, 2, "s", "n", 0)));
  }

  @Test
  public void testWaitForSpan() throws Exception {
    SpanWriter w = writer(100, 1, 1000, SpanWriter.MAX_BATCH_BYTES);
    w.initialize();
    w.step(1);
    assertEquals(0, store.spans.size());
    w.offer(PRINCIPAL, roots(1, 1));
    w.step(1);
    assertEquals(1, store.spans.size());
  }

  @Test
  public void testCommitFailureDropsBatchAndBacksOff() throws Exception {
    SpanWriter w = writer(100, 2, 1000, SpanWriter.MAX_BATCH_BYTES);
    w.initialize();
    assertEquals(1, store.opens);
    store.failCommits = 1;
    w.offer(PRINCIPAL, roots(1, 3));
    w.step(0);
    assertFalse(w.isConnected());
    assertEquals(0, store.spans.size());
    assertEquals(1, store.rollbacks);
    assertEquals(1, store.closes);
    Snapshot s = stats.snapshot();
    assertEquals(1, s.getWriterErrors());
    assertEquals(2, s.getSpansLost());
    assertEquals(2 * SpanWriter.INITIAL_BACKOFF_MS, w.backoffMillis());
    assertEquals(Math.min(SpanWriter.INITIAL_BACKOFF_MS, SpanWriter.MAX_POLL_MS),
      w.nextWaitMillis());
    advance(SpanWriter.INITIAL_BACKOFF_MS - 1);
    w.step(0);
    w.step(1);
    assertEquals(1, store.opens);
    advance(1);
    w.step(0);
    assertTrue(w.isConnected());
    assertEquals(2, store.opens);
    advance(1000);
    w.step(0);
    assertEquals(1, store.spans.size());
    assertEquals(SpanWriter.INITIAL_BACKOFF_MS, w.backoffMillis());
  }

  @Test
  public void testRuntimeFailureAndQuietCleanup() throws Exception {
    SpanWriter w = writer(100, 1, 1000, SpanWriter.MAX_BATCH_BYTES);
    w.initialize();
    store.runtimeFailures = true;
    store.failUpserts = 1;
    store.failRollback = true;
    store.failClose = true;
    w.offer(PRINCIPAL, roots(1, 1));
    w.step(0);
    assertFalse(w.isConnected());
    assertEquals(1, stats.snapshot().getSpansLost());
  }

  @Test
  public void testConnectBackoffGrowsToLimit() throws Exception {
    SpanWriter w = writer(100, 1, 1000, SpanWriter.MAX_BATCH_BYTES);
    w.initialize();
    store.failCommits = 1;
    w.offer(PRINCIPAL, roots(1, 1));
    w.step(0);
    store.failOpens = 100;
    long expected = 2 * SpanWriter.INITIAL_BACKOFF_MS;
    for (int i = 0; i < 10; i++) {
      advance(SpanWriter.MAX_BACKOFF_MS);
      w.step(0);
      expected = Math.min(2 * expected, SpanWriter.MAX_BACKOFF_MS);
      assertEquals(expected, w.backoffMillis());
    }
    assertFalse(w.isConnected());
    store.failOpens = 0;
    store.runtimeFailures = true;
    store.failOpens = 1;
    advance(SpanWriter.MAX_BACKOFF_MS);
    w.step(0);
    assertFalse(w.isConnected());
    advance(SpanWriter.MAX_BACKOFF_MS);
    w.step(0);
    assertTrue(w.isConnected());
  }

  @Test
  public void testTombstonesDropSpans() throws Exception {
    store.addDeleted(TestSpans.traceId(1), nowNs());
    store.addDeleted(new byte[3], nowNs());
    SpanWriter w = writer(100, 10, 1, SpanWriter.MAX_BATCH_BYTES);
    w.initialize();
    w.markDeleted(TestSpans.traceId(3));
    assertTrue(w.tombstones().isDeleted(TestSpans.traceId(3)));
    w.offer(PRINCIPAL, roots(1, 3));
    cycle(w);
    assertEquals(1, store.spans.size());
    assertEquals(2, stats.snapshot().getSpansTombstoned());

    // A batch with only deleted spans writes nothing.
    w.offer(PRINCIPAL, roots(1, 1));
    cycle(w);
    assertEquals(1, store.spans.size());
    assertEquals(1, store.commits);

    // A refresh loads new rows of the DELETED table.
    store.addDeleted(TestSpans.traceId(4), nowNs());
    advance(SpanWriter.TOMBSTONE_REFRESH_MS);
    w.offer(PRINCIPAL, roots(4, 1));
    cycle(w);
    assertEquals(1, store.spans.size());
    assertEquals(4, stats.snapshot().getSpansTombstoned());

    // A refresh failure keeps the cache, and the writer loads again on a new connection.
    store.failLoads = 1;
    advance(SpanWriter.TOMBSTONE_REFRESH_MS);
    w.offer(PRINCIPAL, roots(3, 1));
    w.step(0);
    assertFalse(w.isConnected());
    assertEquals(1, w.queueSize());
    assertTrue(w.tombstones().isDeleted(TestSpans.traceId(3)));
    advance(SpanWriter.INITIAL_BACKOFF_MS);
    cycle(w);
    assertTrue(w.isConnected());
    assertEquals(1, store.spans.size());
    assertEquals(4, store.tombstoneLoads);
    assertEquals(0, stats.snapshot().getSpansLost());

    // The entries expire with the table rows.
    advance(TimeUnit.DAYS.toMillis(1));
    w.offer(PRINCIPAL, roots(1, 1));
    cycle(w);
    assertEquals(2, store.spans.size());
  }

  @Test
  public void testInitializeFailsClosed() throws Exception {
    store.failLoads = 1;
    SpanWriter w = writer(100, 10, 1, SpanWriter.MAX_BATCH_BYTES);
    try {
      w.start();
      fail("A start with no tombstones must fail");
    } catch (SQLException e) {
      // Expected.
    }
    assertEquals(1, store.closes);
    assertFalse(w.isAlive());
    store.failOpens = 1;
    SpanWriter w2 = writer(100, 10, 1, SpanWriter.MAX_BATCH_BYTES);
    try {
      w2.initialize();
      fail("A start with no connection must fail");
    } catch (SQLException e) {
      // Expected.
    }
    w2.initialize();
    try {
      w2.initialize();
      fail("A second initialize must fail");
    } catch (IllegalStateException e) {
      // Expected.
    }
  }

  @Test
  public void testOpsFlushAndLateMerge() throws Exception {
    SpanWriter w = writer(100, 10, 1, SpanWriter.MAX_BATCH_BYTES);
    w.initialize();
    long minute = OpsAggregator.minuteOf(nowNs());
    OpsKey scan = new OpsKey("svc", "SCAN");
    List<SpanRecord> spans = roots(1, 3);
    spans.add(TestSpans.span(9, 2, 1, "svc", "SCAN default:X", nowNs(), 10, true));
    w.offer(PRINCIPAL, spans);
    cycle(w);
    assertEquals(4, store.spans.size());
    assertEquals(1, w.ops().openMinutes());

    // The minute stays open during its grace period.
    advance(SpanWriter.OPS_PASS_INTERVAL_MS);
    w.step(0);
    assertEquals(0, store.count(minute, scan));
    advance(OpsAggregator.MINUTE_MILLIS + OpsAggregator.GRACE_MILLIS);
    w.step(0);
    assertEquals(4, store.count(minute, scan));
    assertEquals(1, store.ops.get(minute).get(scan).errors());
    assertEquals(0, w.ops().openMinutes());

    // A late span for the stored minute merges into the stored row.
    w.offer(PRINCIPAL, Arrays.asList(
      TestSpans.root(20, "svc", "SCAN default:Y", TimeUnit.MILLISECONDS.toNanos(minute + 5))));
    cycle(w);
    assertEquals(4, store.count(minute, scan));
    advance(SpanWriter.OPS_PASS_INTERVAL_MS);
    w.step(0);
    assertEquals(5, store.count(minute, scan));
    assertEquals(5, store.ops.get(minute).get(scan).histogram().count());

    // Later passes do not count the same spans again.
    advance(SpanWriter.OPS_PASS_INTERVAL_MS);
    w.step(0);
    advance(SpanWriter.OPS_PASS_INTERVAL_MS);
    w.step(0);
    assertEquals(5, store.count(minute, scan));
    assertEquals(2, store.opsReads);
  }

  @Test
  public void testOpsFailureDropsDelta() throws Exception {
    SpanWriter w = writer(100, 10, 1, SpanWriter.MAX_BATCH_BYTES);
    w.initialize();
    long minute = OpsAggregator.minuteOf(nowNs());
    OpsKey scan = new OpsKey("svc", "SCAN");
    w.offer(PRINCIPAL, roots(1, 2));
    cycle(w);
    assertEquals(2, store.spans.size());
    store.failCommits = 1;
    advance(OpsAggregator.MINUTE_MILLIS + OpsAggregator.GRACE_MILLIS);
    w.step(0);
    assertFalse(w.isConnected());
    assertEquals(0, store.count(minute, scan));
    Snapshot s = stats.snapshot();
    assertEquals(1, s.getWriterErrors());
    assertEquals(0, s.getSpansLost());
    advance(SpanWriter.INITIAL_BACKOFF_MS);
    w.step(0);
    assertTrue(w.isConnected());
    w.offer(PRINCIPAL, Arrays.asList(
      TestSpans.root(5, "svc", "SCAN default:Z", TimeUnit.MILLISECONDS.toNanos(minute + 1))));
    cycle(w);
    advance(SpanWriter.OPS_PASS_INTERVAL_MS);
    w.step(0);
    assertEquals(1, store.count(minute, scan));
  }

  @Test
  public void testOpsOverLimitForcesPass() throws Exception {
    SpanWriter w = writer(100, 10, 1, SpanWriter.MAX_BATCH_BYTES, new OpsAggregator(10, 1, 60_000));
    w.initialize();
    long minute = OpsAggregator.minuteOf(nowNs());
    w.offer(PRINCIPAL, Arrays.asList(TestSpans.root(1, "svc", "a", nowNs()),
      TestSpans.root(2, "svc", "a", nowNs() - OpsAggregator.MINUTE_NANOS)));
    cycle(w);
    // Too many open minutes do not force a pass right after the last pass.
    assertEquals(2, w.ops().openMinutes());
    advance(SpanWriter.MIN_FORCED_PASS_MS);
    w.step(0);
    assertEquals(1, w.ops().openMinutes());
    assertEquals(1, store.opsReads);
    assertEquals(1, store.count(minute - OpsAggregator.MINUTE_MILLIS, new OpsKey("svc", "a")));
  }

  @Test
  public void testOutOfWindowSpansSkipRollups() throws Exception {
    SpanWriter w = writer(100, 10, 1, SpanWriter.MAX_BATCH_BYTES);
    w.initialize();
    w.offer(PRINCIPAL,
      Arrays.asList(TestSpans.root(1, "svc", "a", 0), TestSpans.root(2, "svc", "a", 0)));
    cycle(w);
    assertEquals(2, store.spans.size());
    assertEquals(0, w.ops().openMinutes());
    assertEquals(2, w.ops().outOfWindowCount());
  }

  @Test
  public void testCloseDrainsQueueAndRollups() throws Exception {
    SpanWriter w = writer(100, 2, 1000, SpanWriter.MAX_BATCH_BYTES);
    w.initialize();
    long minute = OpsAggregator.minuteOf(nowNs());
    w.offer(PRINCIPAL, roots(1, 5));
    w.close();
    assertEquals(5, store.spans.size());
    assertEquals(5, store.count(minute, new OpsKey("svc", "SCAN")));
    assertFalse(w.isConnected());
    assertEquals(1, store.closes);
    assertEquals(0, w.offer(PRINCIPAL, roots(10, 2)));
    assertEquals(2, stats.snapshot().getIdentities().get(PRINCIPAL).get(Counter.SPANS_DROPPED));
    w.close();
    assertEquals(1, store.closes);
    try {
      w.start();
      fail("A closed writer must not start");
    } catch (IllegalStateException e) {
      // Expected.
    }
  }

  @Test
  public void testCloseWhileDisconnectedTriesOneConnect() throws Exception {
    SpanWriter w = writer(100, 1, 1000, SpanWriter.MAX_BATCH_BYTES);
    w.initialize();
    store.failCommits = 1;
    w.offer(PRINCIPAL, roots(1, 1));
    w.step(0);
    assertFalse(w.isConnected());
    w.offer(PRINCIPAL, roots(2, 3));
    store.failOpens = 1;
    w.close();
    assertEquals(0, store.spans.size());
    assertEquals(4, stats.snapshot().getSpansLost());
    assertEquals(0, w.queueSize());
  }

  @Test
  public void testCloseWhileDisconnectedReconnects() throws Exception {
    SpanWriter w = writer(100, 1, 1000, SpanWriter.MAX_BATCH_BYTES);
    w.initialize();
    store.failCommits = 1;
    w.offer(PRINCIPAL, roots(1, 1));
    w.step(0);
    w.offer(PRINCIPAL, roots(2, 3));
    w.close();
    assertEquals(3, store.spans.size());
    assertEquals(3, store.count(OpsAggregator.minuteOf(nowNs()), new OpsKey("svc", "SCAN")));
  }

  @Test
  public void testCloseReconnectsForRollupsOnly() throws Exception {
    SpanWriter w = writer(100, 1, 1000, SpanWriter.MAX_BATCH_BYTES);
    w.initialize();
    w.offer(PRINCIPAL, roots(1, 1));
    w.step(0);
    assertEquals(1, w.ops().openMinutes());
    store.failCommits = 1;
    w.offer(PRINCIPAL, roots(2, 1));
    w.step(0);
    assertFalse(w.isConnected());
    w.close();
    assertEquals(1, store.count(OpsAggregator.minuteOf(nowNs()), new OpsKey("svc", "SCAN")));
  }

  @Test
  public void testCloseLosesRollupsWithNoConnection() throws Exception {
    SpanWriter w = writer(100, 1, 1000, SpanWriter.MAX_BATCH_BYTES);
    w.initialize();
    w.offer(PRINCIPAL, roots(1, 1));
    w.step(0);
    store.failCommits = 1;
    w.offer(PRINCIPAL, roots(2, 1));
    w.step(0);
    store.failOpens = 1;
    Snapshot before = stats.snapshot();
    w.close();
    assertTrue(store.ops.isEmpty());
    assertEquals(0, w.ops().openMinutes());
    // The lost rollups count as one writer error, so the stop of the daemon is not clean.
    Snapshot after = stats.snapshot();
    assertEquals(before.getWriterErrors() + 1, after.getWriterErrors());
    assertEquals(before.getSpansLost(), after.getSpansLost());
  }

  @Test
  public void testCloseBeforeStartDropsQueue() {
    SpanWriter w = writer(100, 1, 1000, SpanWriter.MAX_BATCH_BYTES);
    w.offer(PRINCIPAL, roots(1, 2));
    w.close();
    assertEquals(2, stats.snapshot().getSpansLost());
    assertEquals(0, store.opens);
    SpanWriter empty = writer(100, 1, 1000, SpanWriter.MAX_BATCH_BYTES);
    empty.close();
    assertEquals(2, stats.snapshot().getSpansLost());
  }

  @Test
  public void testOfferDuringCloseIsCountedLost() throws Exception {
    for (boolean initialized : new boolean[] { true, false }) {
      ManualClock c = new ManualClock(START_MILLIS);
      ServerStats st = new ServerStats(c);
      FakeSpanStore fake = new FakeSpanStore();
      SpanWriter w = new SpanWriter(fake, st, c, 100, 10, 1000, SpanWriter.MAX_BATCH_BYTES,
        new TombstoneCache(c), new OpsAggregator());
      if (initialized) {
        w.initialize();
      }
      // The stop waits only a short time, so the offer is still in progress after the wait.
      w.setOfferWaitRounds(1);
      CountDownLatch inOffer = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      w.setOfferHook(() -> {
        inOffer.countDown();
        awaitQuietly(release);
      });
      AtomicInteger accepted = new AtomicInteger(-1);
      Thread t = new Thread(() -> accepted.set(w.offer(PRINCIPAL, roots(1, 3))));
      t.start();
      assertTrue(inOffer.await(10, TimeUnit.SECONDS));
      // The stop seals the queue while the offer passed the accepting check.
      w.close();
      release.countDown();
      t.join(10_000);
      assertFalse(t.isAlive());
      Snapshot s = st.snapshot();
      assertEquals(3, accepted.get());
      assertEquals(3, s.getIdentities().get(PRINCIPAL).get(Counter.SPANS_ACCEPTED));
      // Each accepted span is written or counted as lost.
      assertEquals(0, fake.spans.size());
      assertEquals(3, s.getSpansLost());
      assertEquals(0, w.queueSize());
      assertEquals(0, w.queuedBytes());
    }
  }

  @Test
  public void testThreadWritesAndDrainsOnClose() throws Exception {
    SpanWriter w = writer(1000, 3, 60_000, SpanWriter.MAX_BATCH_BYTES);
    w.start();
    assertTrue(w.isAlive());
    try {
      w.start();
      fail("A second start must fail");
    } catch (IllegalStateException e) {
      // Expected.
    }
    w.offer(PRINCIPAL, roots(1, 4));
    w.close();
    assertFalse(w.isAlive());
    assertEquals(4, store.spans.size());
    assertEquals(4, store.count(OpsAggregator.minuteOf(nowNs()), new OpsKey("svc", "SCAN")));
    assertEquals(1, store.closes);
  }

  @Test
  public void testConfigurationConstructor() {
    Configuration conf = new Configuration(false);
    conf.set(TraceServerConfig.JDBC_URL_KEY, "jdbc:phoenix:localhost");
    conf.setInt(TraceServerConfig.QUEUE_CAPACITY_KEY, 2);
    SpanWriter w = new SpanWriter(conf, stats, clock);
    assertEquals(2, w.offer(PRINCIPAL, roots(1, 3)));
    w.close();
    // The queue byte limit comes from the configuration.
    conf.setLong(TraceServerConfig.QUEUE_MAX_BYTES_KEY, 1);
    SpanWriter tiny = new SpanWriter(conf, stats, clock);
    assertEquals(0, tiny.offer(PRINCIPAL, roots(4, 1)));
    tiny.close();
    for (String key : new String[] { TraceServerConfig.QUEUE_MAX_BYTES_KEY,
      TraceServerConfig.SERVER_ID_KEY }) {
      Configuration bad = new Configuration(conf);
      bad.set(key, key.equals(TraceServerConfig.SERVER_ID_KEY) ? "a\tb" : "0");
      try {
        new SpanWriter(bad, stats, clock);
        fail("A bad value must be refused: " + key);
      } catch (IllegalArgumentException e) {
        assertTrue(e.getMessage(), e.getMessage().contains(key));
      }
    }
    conf.setInt(TraceServerConfig.WRITER_BATCH_SIZE_KEY, 0);
    try {
      new SpanWriter(conf, stats, clock);
      fail("A bad batch size must be refused");
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage().contains(TraceServerConfig.WRITER_BATCH_SIZE_KEY));
    }
    for (long[] bad : new long[][] { { 0, 1, 1, 1, 1, 1 }, { 1, 0, 1, 1, 1, 1 },
      { 1, 1, 0, 1, 1, 1 }, { 1, 1, 1, 0, 1, 1 }, { 1, 1, 1, 1, 0, 1 }, { 1, 1, 1, 1, 1, 0 } }) {
      try {
        new SpanWriter(store, stats, clock, (int) bad[0], (int) bad[1], bad[2], bad[3], bad[4],
          bad[5], new TombstoneCache(clock), new OpsAggregator());
        fail("Bad limits must be refused: " + Arrays.toString(bad));
      } catch (IllegalArgumentException e) {
        // Expected.
      }
    }
  }

  @Test
  public void testQueueByteLimit() throws Exception {
    long one = SpanWriter.estimateBytes(roots(1, 1).get(0));
    SpanWriter w = new SpanWriter(store, stats, clock, 100, 10, 1000, SpanWriter.MAX_BATCH_BYTES,
      one * 5 / 2, SpanWriter.MAX_SPAN_BYTES, new TombstoneCache(clock), new OpsAggregator());
    w.initialize();
    assertEquals(2, w.offer(PRINCIPAL, roots(1, 4)));
    assertEquals(2 * one, w.queuedBytes());
    assertEquals(2, stats.snapshot().getIdentities().get(PRINCIPAL).get(Counter.SPANS_DROPPED));
    w.step(0);
    assertEquals(0, w.queuedBytes());
    assertEquals(2, w.offer(PRINCIPAL, roots(5, 2)));
    w.close();
    assertEquals(4, store.spans.size());
    assertEquals(0, w.queuedBytes());
  }

  @Test
  public void testOversizedSpanIsDropped() throws Exception {
    SpanRecord big = TestSpans.large(1, 2, nowNs(), 10_000);
    SpanWriter w = new SpanWriter(store, stats, clock, 100, 10, 1000, SpanWriter.MAX_BATCH_BYTES,
      TraceServerConfig.defaultQueueMaxBytes(), 5_000, new TombstoneCache(clock),
      new OpsAggregator());
    w.initialize();
    List<SpanRecord> spans = new ArrayList<>(roots(1, 1));
    spans.add(big);
    spans.addAll(roots(2, 1));
    // The oversized span ends the offer, so the span after it is dropped too.
    assertEquals(1, w.offer(PRINCIPAL, spans));
    assertEquals(0, w.offer(PRINCIPAL, Arrays.asList(big)));
    assertEquals(3, stats.snapshot().getIdentities().get(PRINCIPAL).get(Counter.SPANS_DROPPED));
    w.close();
    assertEquals(1, store.spans.size());
    assertEquals(0, stats.snapshot().getSpansLost());
  }

  @Test
  public void testDataErrorKeepsConnection() throws Exception {
    SpanWriter w = writer(100, 2, 1000, SpanWriter.MAX_BATCH_BYTES);
    w.initialize();
    store.dataFailures = true;
    store.failCommits = 1;
    w.offer(PRINCIPAL, roots(1, 3));
    w.step(0);
    assertTrue(w.isConnected());
    assertEquals(1, store.rollbacks);
    assertEquals(0, store.closes);
    assertEquals(SpanWriter.INITIAL_BACKOFF_MS, w.backoffMillis());
    assertEquals(2, stats.snapshot().getSpansLost());
    w.step(0);
    advance(1000);
    w.step(0);
    assertEquals(1, store.spans.size());
    assertEquals(1, store.opens);

    // A data error with a failed rollback still opens a new connection.
    store.failCommits = 1;
    store.failRollback = true;
    w.offer(PRINCIPAL, roots(10, 2));
    w.step(0);
    assertFalse(w.isConnected());
    assertEquals(2 * SpanWriter.INITIAL_BACKOFF_MS, w.backoffMillis());
  }

  @Test
  public void testIsDataError() {
    assertTrue(SpanWriter.isDataError(new SQLException("x", "22003")));
    assertTrue(SpanWriter.isDataError(new SQLException("x", "23505")));
    assertTrue(SpanWriter.isDataError(new SQLException("x", "LIM02")));
    assertTrue(SpanWriter.isDataError(new IllegalArgumentException("x")));
    assertTrue(SpanWriter.isDataError(
      new SQLException("x", "08000", new IOException(new DoNotRetryIOException("cell")))));
    assertFalse(SpanWriter.isDataError(new SQLException("x", "08000")));
    assertFalse(SpanWriter.isDataError(new SQLException("x")));
    assertFalse(SpanWriter.isDataError(new IllegalStateException("x")));
    Throwable deep = new DoNotRetryIOException("cell");
    for (int i = 0; i < 5; i++) {
      deep = new RuntimeException(deep);
    }
    assertFalse(SpanWriter.isDataError(deep));
  }

  @Test
  public void testRefreshFailureKeepsPendingSpans() throws Exception {
    SpanWriter w = writer(100, 10, 1000, SpanWriter.MAX_BATCH_BYTES);
    w.initialize();
    w.offer(PRINCIPAL, roots(1, 2));
    w.step(0);
    assertEquals(2, w.pendingCount());
    store.failLoads = 1;
    advance(SpanWriter.TOMBSTONE_REFRESH_MS);
    w.step(0);
    assertFalse(w.isConnected());
    assertEquals(2, w.pendingCount());
    advance(SpanWriter.INITIAL_BACKOFF_MS);
    w.step(0);
    assertTrue(w.isConnected());
    assertEquals(2, store.spans.size());
    assertEquals(0, stats.snapshot().getSpansLost());
    assertEquals(0, stats.snapshot().getWriterErrors());
  }

  @Test
  public void testMarkDeletedWaitsForBatchInFlight() throws Exception {
    SpanWriter w = writer(100, 1, 1000, SpanWriter.MAX_BATCH_BYTES);
    w.initialize();
    // With no batch in flight, the mark returns at once.
    w.markDeleted(TestSpans.traceId(9));
    CountDownLatch inUpsert = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    store.onUpsert = () -> {
      inUpsert.countDown();
      awaitQuietly(release);
    };
    w.offer(PRINCIPAL, roots(1, 1));
    Thread writerThread = new Thread(() -> {
      try {
        w.step(0);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    });
    writerThread.start();
    inUpsert.await();
    Thread deleter = new Thread(() -> w.markDeleted(TestSpans.traceId(1)));
    deleter.start();
    deleter.join(200);
    assertTrue(deleter.isAlive());
    release.countDown();
    deleter.join(10_000);
    assertFalse(deleter.isAlive());
    writerThread.join(10_000);
    // The batch was checked before the mark, so it stored the span. The deletion API removes it.
    assertEquals(1, store.spans.size());
    assertTrue(w.tombstones().isDeleted(TestSpans.traceId(1)));
  }

  @Test
  public void testMarkDeletedWaitIsBounded() throws Exception {
    SpanWriter w = writer(100, 1, 1000, SpanWriter.MAX_BATCH_BYTES);
    w.initialize();
    CountDownLatch inUpsert = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    store.onUpsert = () -> {
      inUpsert.countDown();
      awaitQuietly(release);
    };
    w.offer(PRINCIPAL, roots(1, 1));
    Thread writerThread = new Thread(() -> {
      try {
        w.step(0);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    });
    writerThread.start();
    inUpsert.await();
    try {
      Thread interrupted = new Thread(() -> w.markDeleted(TestSpans.traceId(3)));
      interrupted.start();
      interrupted.join(200);
      assertTrue(interrupted.isAlive());
      interrupted.interrupt();
      interrupted.join(10_000);
      assertFalse(interrupted.isAlive());

      Thread timed = new Thread(() -> w.markDeleted(TestSpans.traceId(2)));
      timed.start();
      timed.join(200);
      assertTrue(timed.isAlive());
      advance(SpanWriter.DELETE_FENCE_TIMEOUT_MS);
      timed.join(10_000);
      assertFalse(timed.isAlive());

      // A later deletion does not wait again for the batch that timed out.
      Thread later =
        new Thread(() -> w.markDeleted(Arrays.asList(TestSpans.traceId(4), TestSpans.traceId(5))));
      later.start();
      later.join(10_000);
      assertFalse(later.isAlive());
      assertTrue(w.tombstones().isDeleted(TestSpans.traceId(4)));
      assertTrue(w.tombstones().isDeleted(TestSpans.traceId(5)));
    } finally {
      release.countDown();
      writerThread.join(10_000);
    }
  }

  @Test
  public void testMarkManyDeleted() throws Exception {
    SpanWriter w = writer(100, 1, 1000, SpanWriter.MAX_BATCH_BYTES);
    w.initialize();
    w.markDeleted(Arrays.asList(TestSpans.traceId(1), TestSpans.traceId(2)));
    w.offer(PRINCIPAL, roots(1, 3));
    w.step(0);
    w.step(0);
    w.step(0);
    assertEquals(1, store.spans.size());
    assertEquals(2, stats.snapshot().getSpansTombstoned());
  }

  @Test
  public void testLateBatchRemovesDeletedTraces() throws Exception {
    SpanWriter w = writer(100, 10, 1, SpanWriter.MAX_BATCH_BYTES);
    w.initialize();
    w.offer(PRINCIPAL, roots(1, 2));
    w.offer(PRINCIPAL, Arrays.asList(TestSpans.child(2, 2, "svc", "child", nowNs())));
    boolean[] once = { false };
    store.onUpsert = () -> {
      if (!once[0]) {
        once[0] = true;
        // Another trace server deletes trace 2 while the commit is slow.
        store.addDeleted(TestSpans.traceId(2), nowNs());
        advance(SpanWriter.DELETE_FENCE_TIMEOUT_MS + 1);
      }
    };
    cycle(w);
    assertEquals(1, store.spans.size());
    assertEquals(1, store.traces.size());
    assertEquals(1, store.spanDeletes);
    assertEquals(1, store.traceDeletes);
    assertEquals(0, stats.snapshot().getWriterErrors());

    // A batch that is not late does not load the deleted traces again.
    store.onUpsert = null;
    int loads = store.tombstoneLoads;
    w.offer(PRINCIPAL, roots(3, 1));
    cycle(w);
    assertEquals(2, store.spans.size());
    assertEquals(loads, store.tombstoneLoads);

    // A failed removal counts a writer error and closes the connection.
    store.onUpsert = () -> {
      store.onUpsert = null;
      store.failLoads = 1;
      advance(SpanWriter.DELETE_FENCE_TIMEOUT_MS + 1);
    };
    w.offer(PRINCIPAL, roots(4, 1));
    cycle(w);
    assertEquals(3, store.spans.size());
    assertFalse(w.isConnected());
    assertEquals(1, stats.snapshot().getWriterErrors());
  }

  @Test
  public void testCacheAgeCountsFromLoadStart() throws Exception {
    SpanWriter w = writer(100, 10, 1000, SpanWriter.MAX_BATCH_BYTES);
    store.onLoad = () -> advance(10_000);
    w.initialize();
    store.onLoad = null;
    advance(SpanWriter.TOMBSTONE_REFRESH_MS - 10_000);
    w.step(0);
    assertEquals(2, store.tombstoneLoads);
  }

  @Test
  public void testDrainLoadsOldCacheBeforeCheck() throws Exception {
    SpanWriter w = writer(100, 10, 60_000, SpanWriter.MAX_BATCH_BYTES);
    w.initialize();
    w.offer(PRINCIPAL, roots(1, 2));
    w.step(0);
    assertEquals(2, w.pendingCount());
    store.addDeleted(TestSpans.traceId(1), nowNs());
    advance(SpanWriter.TOMBSTONE_REFRESH_MS);
    w.close();
    assertEquals(1, store.spans.size());
    assertEquals(1, stats.snapshot().getSpansTombstoned());
    assertEquals(2, store.tombstoneLoads);
  }

  @Test
  public void testDrainKeepsTimeForRollups() throws Exception {
    SpanWriter w = writer(100, 1, 1000, SpanWriter.MAX_BATCH_BYTES);
    w.initialize();
    w.offer(PRINCIPAL, roots(1, 5));
    store.onUpsert = () -> advance(SpanWriter.DRAIN_TIMEOUT_MS - SpanWriter.OPS_FLUSH_RESERVE_MS);
    w.close();
    assertEquals(1, store.spans.size());
    assertEquals(4, stats.snapshot().getSpansLost());
    assertFalse(store.ops.isEmpty());
  }

  @Test
  public void testDrainStopsAtDeadline() throws Exception {
    SpanWriter w = writer(100, 1, 1000, SpanWriter.MAX_BATCH_BYTES);
    w.initialize();
    w.offer(PRINCIPAL, roots(1, 5));
    store.onUpsert = () -> advance(SpanWriter.DRAIN_TIMEOUT_MS);
    w.close();
    assertEquals(1, store.spans.size());
    assertEquals(4, stats.snapshot().getSpansLost());
    assertEquals(0, w.queueSize());
    assertEquals(0, w.queuedBytes());
  }

  @Test
  public void testCloseInterruptsSlowWriterThread() throws Exception {
    SpanWriter w = writer(1000, 1, 60_000, SpanWriter.MAX_BATCH_BYTES);
    CountDownLatch inUpsert = new CountDownLatch(1);
    CountDownLatch never = new CountDownLatch(1);
    store.onUpsert = () -> {
      inUpsert.countDown();
      awaitQuietly(never);
    };
    w.start();
    w.offer(PRINCIPAL, roots(1, 1));
    inUpsert.await();
    w.setJoinTimeouts(100, 10_000);
    w.close();
    assertFalse(w.isAlive());
    assertEquals(1, store.spans.size());
  }

  @Test
  public void testShutdownReportsWriterThreadThatDoesNotEnd() throws Exception {
    SpanWriter w = writer(1000, 1, 60_000, SpanWriter.MAX_BATCH_BYTES);
    CountDownLatch inUpsert = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    store.onUpsert = () -> {
      inUpsert.countDown();
      // The thread ignores its interrupt, as a client call can do.
      while (release.getCount() > 0) {
        try {
          release.await();
        } catch (InterruptedException e) {
          // Ignore the interrupt.
        }
      }
    };
    w.start();
    w.offer(PRINCIPAL, roots(1, 1));
    inUpsert.await();
    w.setJoinTimeouts(50, 50);
    try {
      assertFalse(w.shutdown());
      assertTrue(w.isAlive());
      assertFalse(w.shutdown());
    } finally {
      release.countDown();
    }
    await(() -> !w.isAlive());
    assertTrue(w.shutdown());
    w.close();
  }

  @Test
  public void testCloseKeepsCallerInterrupt() throws Exception {
    SpanWriter w = writer(1000, 1, 60_000, SpanWriter.MAX_BATCH_BYTES);
    w.start();
    Thread.currentThread().interrupt();
    w.close();
    assertTrue(Thread.interrupted());
    await(() -> !w.isAlive());
  }

  @Test
  public void testThreadSurvivesUnexpectedError() throws Exception {
    SpanWriter w = writer(1000, 1, 60_000, SpanWriter.MAX_BATCH_BYTES);
    AtomicInteger errors = new AtomicInteger(1);
    store.onUpsert = () -> {
      if (errors.getAndDecrement() > 0) {
        throw new NoClassDefFoundError("injected");
      }
    };
    w.start();
    w.offer(PRINCIPAL, roots(1, 1));
    await(() -> stats.snapshot().getWriterErrors() == 1);
    assertTrue(w.isAlive());
    w.offer(PRINCIPAL, roots(2, 1));
    // Move the clock while waiting, so the writer passes its backoff and connects again.
    await(() -> {
      advance(SpanWriter.INITIAL_BACKOFF_MS);
      return stats.snapshot().getSpansWritten() == 1;
    });
    assertTrue(w.isAlive());
    w.close();
    assertFalse(w.isAlive());
    assertEquals(1, stats.snapshot().getSpansLost());
  }

  @Test
  public void testVirtualMachineErrorStopsWriter() throws Exception {
    SpanWriter w = writer(1000, 1, 60_000, SpanWriter.MAX_BATCH_BYTES);
    CountDownLatch offered = new CountDownLatch(1);
    store.onUpsert = () -> {
      awaitQuietly(offered);
      throw new StackOverflowError("injected");
    };
    w.start();
    w.offer(PRINCIPAL, roots(1, 3));
    offered.countDown();
    await(() -> !w.isAlive());
    assertEquals(0, w.offer(PRINCIPAL, roots(5, 1)));
    assertEquals(3, stats.snapshot().getSpansLost());
    assertEquals(0, w.queueSize());
    assertFalse(w.isConnected());
    w.close();
  }

  @Test
  public void testDescribeLeavesOutMessages() {
    SQLException e = new SQLException("secret value", "08000", 7, new IOException("secret 2"));
    String d = SpanWriter.describe(e);
    assertEquals(
      "java.sql.SQLException (SQLState 08000, error code 7) caused by" + " java.io.IOException", d);
    assertFalse(d.contains("secret"));
    Throwable deep = new RuntimeException();
    for (int i = 0; i < 10; i++) {
      deep = new RuntimeException(deep);
    }
    assertEquals(5, SpanWriter.describe(deep).split(" caused by ").length);
  }
}
