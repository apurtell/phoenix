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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.phoenix.traceserver.model.ServerStats.Counter;
import org.apache.phoenix.traceserver.model.ServerStats.IdentityCounts;
import org.apache.phoenix.traceserver.model.ServerStats.Snapshot;
import org.junit.Test;

public class ServerStatsTest {

  private final ManualClock clock = new ManualClock(1000L);

  @Test
  public void testIdentityCounters() {
    ServerStats stats = new ServerStats(clock);
    stats.add("token:rs", Counter.SPANS_ACCEPTED, 10);
    stats.add("token:rs", Counter.SPANS_ACCEPTED, 5);
    stats.add("token:rs", Counter.SPANS_DROPPED, 0);
    stats.add("token:rs", Counter.SPANS_DROPPED, -4);
    stats.increment("token:rs", Counter.ROOT_SERVER_KIND);
    stats.increment("CN=client", Counter.SPANS_RATE_LIMITED);
    stats.increment(null, Counter.REQUESTS_REJECTED);
    Snapshot s = stats.snapshot();
    Map<String, IdentityCounts> ids = s.getIdentities();
    assertEquals(Arrays.asList("<unauthenticated>", "CN=client", "token:rs"),
      new ArrayList<>(ids.keySet()));
    IdentityCounts rs = ids.get("token:rs");
    assertEquals(15, rs.get(Counter.SPANS_ACCEPTED));
    assertEquals(0, rs.get(Counter.SPANS_DROPPED));
    assertEquals(1, rs.get(Counter.ROOT_SERVER_KIND));
    assertFalse(rs.isZero());
    assertEquals(1, ids.get(ServerStats.UNAUTHENTICATED_IDENTITY).get(Counter.REQUESTS_REJECTED));
    assertEquals(15, s.total(Counter.SPANS_ACCEPTED));
    assertEquals(1, s.total(Counter.SPANS_RATE_LIMITED));
    try {
      ids.clear();
      fail("The snapshot must be immutable");
    } catch (UnsupportedOperationException e) {
      // Expected.
    }
  }

  @Test
  public void testIdentityLimitUsesOverflowEntry() {
    ServerStats stats = new ServerStats(clock, 2);
    assertFalse(stats.snapshot().getIdentities().containsKey(ServerStats.OTHER_IDENTITY));
    stats.increment("a", Counter.SPANS_ACCEPTED);
    stats.increment("b", Counter.SPANS_ACCEPTED);
    stats.increment("c", Counter.SPANS_ACCEPTED);
    stats.increment("d", Counter.SPANS_TRUNCATED);
    stats.increment("a", Counter.SPANS_ACCEPTED);
    Map<String, IdentityCounts> ids = stats.snapshot().getIdentities();
    assertEquals(3, ids.size());
    assertEquals(2, ids.get("a").get(Counter.SPANS_ACCEPTED));
    IdentityCounts other = ids.get(ServerStats.OTHER_IDENTITY);
    assertEquals(1, other.get(Counter.SPANS_ACCEPTED));
    assertEquals(1, other.get(Counter.SPANS_TRUNCATED));
  }

  @Test
  public void testZeroIdentityLimit() {
    ServerStats stats = new ServerStats(clock, 0);
    stats.increment("a", Counter.SPANS_REJECTED);
    assertEquals(Arrays.asList(ServerStats.OTHER_IDENTITY),
      new ArrayList<>(stats.snapshot().getIdentities().keySet()));
  }

  @Test
  public void testRejectsNegativeLimit() {
    try {
      new ServerStats(clock, -1);
      fail("Expected a rejection");
    } catch (IllegalArgumentException e) {
      // Expected.
    }
  }

  @Test
  public void testConcurrentIdentitiesNeverPassTheLimit() throws Exception {
    final int limit = 16;
    final ServerStats stats = new ServerStats(clock, limit);
    final int threads = 8;
    final int perThread = 200;
    final CountDownLatch start = new CountDownLatch(1);
    List<Thread> workers = new ArrayList<>();
    for (int t = 0; t < threads; t++) {
      Thread w = new Thread(() -> {
        try {
          start.await();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return;
        }
        for (int i = 0; i < perThread; i++) {
          stats.increment("id-" + (i % 64), Counter.SPANS_ACCEPTED);
        }
      });
      workers.add(w);
      w.start();
    }
    start.countDown();
    for (Thread w : workers) {
      w.join(TimeUnit.SECONDS.toMillis(30));
    }
    Snapshot s = stats.snapshot();
    assertEquals(limit + 1, s.getIdentities().size());
    assertEquals((long) threads * perThread, s.total(Counter.SPANS_ACCEPTED));
  }

  @Test
  public void testWriterAndGlobalCounters() {
    ServerStats stats = new ServerStats(clock);
    final AtomicLong depth = new AtomicLong(7);
    Snapshot empty = stats.snapshot();
    assertEquals(0, empty.getQueueDepth());
    stats.setQueueDepthSupplier(depth::get);
    stats.batchWritten(100, 5000);
    stats.batchWritten(50, 9000);
    stats.batchWritten(-1, -1);
    stats.batchWritten(10, 3000);
    stats.writerError(20);
    stats.writerError(-5);
    stats.spansTombstoned(3);
    stats.spansTombstoned(-3);
    stats.tokenFileReloaded();
    stats.tokenFileReloadFailed();
    stats.redeletesDropped(4);
    stats.redeletesDropped(-4);
    stats.redeleteFailed(2);
    stats.redeleteFailed(-2);
    clock.advance(5, TimeUnit.SECONDS);
    Snapshot s = stats.snapshot();
    assertEquals(7, s.getQueueDepth());
    assertEquals(4, s.getBatches());
    assertEquals(160, s.getSpansWritten());
    assertEquals(3000, s.getLastBatchNanos());
    assertEquals(9000, s.getMaxBatchNanos());
    assertEquals(2, s.getWriterErrors());
    assertEquals(20, s.getSpansLost());
    assertEquals(3, s.getSpansTombstoned());
    assertEquals(1, s.getTokenReloads());
    assertEquals(1, s.getTokenReloadFailures());
    assertEquals(4, s.getRedeletesDropped());
    assertEquals(2, s.getRedeleteFailures());
    assertEquals(1000, s.getStartMillis());
    assertEquals(6000, s.getTimeMillis());
    assertTrue(s.getIdentities().isEmpty());
    depth.set(9);
    assertEquals(7, s.getQueueDepth());
    assertEquals(9, stats.snapshot().getQueueDepth());
  }

  @Test
  public void testNullArgumentsAreRejected() {
    try {
      new ServerStats(null);
      fail("Expected a rejection");
    } catch (NullPointerException e) {
      // Expected.
    }
    try {
      new ServerStats(clock).setQueueDepthSupplier(null);
      fail("Expected a rejection");
    } catch (NullPointerException e) {
      // Expected.
    }
  }
}
