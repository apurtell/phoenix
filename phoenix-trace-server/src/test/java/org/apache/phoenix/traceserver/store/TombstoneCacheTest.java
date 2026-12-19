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

import java.util.concurrent.TimeUnit;
import org.apache.phoenix.traceserver.model.ManualClock;
import org.junit.Test;

public class TombstoneCacheTest {

  private final ManualClock clock = new ManualClock(1_700_000_000_000L);

  private long now() {
    return clock.currentTimeNanos();
  }

  @Test
  public void testMarkDeletedAndExpiry() {
    TombstoneCache cache = new TombstoneCache(clock);
    assertFalse(cache.isDeleted(TestSpans.traceId(1)));
    cache.markDeleted(TestSpans.traceId(1));
    assertTrue(cache.isDeleted(TestSpans.traceId(1)));
    assertFalse(cache.isDeleted(TestSpans.traceId(2)));
    assertFalse(cache.isDeleted(null));
    clock.advance(23, TimeUnit.HOURS);
    assertTrue(cache.isDeleted(TestSpans.traceId(1)));
    clock.advance(1, TimeUnit.HOURS);
    assertFalse(cache.isDeleted(TestSpans.traceId(1)));
    assertEquals(0, cache.size());
  }

  @Test
  public void testAddSkipsExpiredAndClampsFuture() {
    TombstoneCache cache = new TombstoneCache(clock);
    cache.add(TestSpans.traceId(1), now() - TombstoneCache.TTL_NANOS);
    cache.add(TestSpans.traceId(2), Long.MIN_VALUE);
    assertEquals(0, cache.size());
    cache.add(TestSpans.traceId(3), now() + TimeUnit.DAYS.toNanos(30));
    assertTrue(cache.isDeleted(TestSpans.traceId(3)));
    clock.advance(24, TimeUnit.HOURS);
    assertFalse(cache.isDeleted(TestSpans.traceId(3)));
  }

  @Test
  public void testLaterDeletionWins() {
    TombstoneCache cache = new TombstoneCache(clock);
    byte[] id = TestSpans.traceId(1);
    cache.add(id, now() - TimeUnit.HOURS.toNanos(20));
    cache.add(id, now() - TimeUnit.HOURS.toNanos(2));
    cache.add(id, now() - TimeUnit.HOURS.toNanos(10));
    assertEquals(1, cache.size());
    clock.advance(10, TimeUnit.HOURS);
    cache.expire();
    assertTrue(cache.isDeleted(id));
    clock.advance(12, TimeUnit.HOURS);
    cache.expire();
    assertEquals(0, cache.size());
  }

  @Test
  public void testLimitKeepsNewest() {
    TombstoneCache cache = new TombstoneCache(clock, 2);
    assertEquals(2, cache.maxEntries());
    cache.add(TestSpans.traceId(1), now() - 3);
    cache.add(TestSpans.traceId(2), now() - 1);
    cache.add(TestSpans.traceId(3), now() - 2);
    cache.add(TestSpans.traceId(4), now());
    assertEquals(2, cache.size());
    assertFalse(cache.isDeleted(TestSpans.traceId(1)));
    assertFalse(cache.isDeleted(TestSpans.traceId(3)));
    assertTrue(cache.isDeleted(TestSpans.traceId(2)));
    assertTrue(cache.isDeleted(TestSpans.traceId(4)));
  }

  @Test
  public void testEqualTimesKeepDistinctIds() {
    TombstoneCache cache = new TombstoneCache(clock);
    cache.add(TestSpans.traceId(1), now());
    cache.add(TestSpans.traceId(2), now());
    assertEquals(2, cache.size());
    clock.advance(1, TimeUnit.DAYS);
    cache.expire();
    assertEquals(0, cache.size());
  }

  @Test
  public void testInvalidIdAndLimit() {
    TombstoneCache cache = new TombstoneCache(clock);
    for (byte[] bad : new byte[][] { null, new byte[16], new byte[8] }) {
      try {
        cache.markDeleted(bad);
        fail("An invalid trace id must be refused");
      } catch (IllegalArgumentException e) {
        // Expected.
      }
    }
    try {
      new TombstoneCache(clock, 0);
      fail("The limit must be positive");
    } catch (IllegalArgumentException e) {
      // Expected.
    }
  }
}
