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
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class OpsAggregatorTest {

  private static final long NOW = 1_700_000_040_000L;
  private static final long MINUTE = OpsAggregator.minuteOf(TimeUnit.MILLISECONDS.toNanos(NOW));

  private static long ns(long millis) {
    return TimeUnit.MILLISECONDS.toNanos(millis);
  }

  @Test
  public void testMinuteOf() {
    assertEquals(0, OpsAggregator.minuteOf(0));
    assertEquals(0, OpsAggregator.minuteOf(OpsAggregator.MINUTE_NANOS - 1));
    assertEquals(60_000, OpsAggregator.minuteOf(OpsAggregator.MINUTE_NANOS));
    assertEquals(-60_000, OpsAggregator.minuteOf(-1));
    assertEquals(1_700_000_040_000L - 1_700_000_040_000L % 60_000, MINUTE);
  }

  @Test
  public void testNormalizeName() {
    assertEquals("SCAN", OpsAggregator.normalizeName("SCAN default:T"));
    assertEquals("GET", OpsAggregator.normalizeName("GET ns1:MY_TABLE"));
    assertEquals("CHECK_AND_MUTATE", OpsAggregator.normalizeName("CHECK_AND_MUTATE T1"));
    assertEquals("PUT", OpsAggregator.normalizeName("PUT T"));
    assertEquals(OpsAggregator.UNKNOWN, OpsAggregator.normalizeName(null));
    assertEquals(OpsAggregator.UNKNOWN, OpsAggregator.normalizeName(""));
    assertEquals("executeQuery", OpsAggregator.normalizeName("executeQuery"));
    assertEquals("Scan default:T", OpsAggregator.normalizeName("Scan default:T"));
    assertEquals("SCAN a b", OpsAggregator.normalizeName("SCAN a b"));
    assertEquals("SCAN", OpsAggregator.normalizeName("SCAN"));
    assertEquals("a" + OpsAggregator.REPLACEMENT + "b" + OpsAggregator.REPLACEMENT,
      OpsAggregator.normalizeName("a\u0000b\n"));
    char[] longName = new char[500];
    Arrays.fill(longName, 'n');
    assertEquals(OpsAggregator.MAX_NAME_LENGTH,
      OpsAggregator.normalizeName(new String(longName)).length());
    // Truncation does not split a surrogate pair.
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < 200; i++) {
      sb.appendCodePoint(0x1F600);
    }
    String truncated = OpsAggregator.normalizeName(sb.toString());
    assertEquals(OpsAggregator.MAX_NAME_LENGTH, truncated.codePointCount(0, truncated.length()));
    assertFalse(Character.isHighSurrogate(truncated.charAt(truncated.length() - 1)));
  }

  @Test
  public void testNormalizeService() {
    assertEquals(OpsAggregator.UNKNOWN, OpsAggregator.normalizeService(null));
    assertEquals(OpsAggregator.UNKNOWN, OpsAggregator.normalizeService(""));
    assertEquals("SCAN default:T", OpsAggregator.normalizeService("SCAN default:T"));
    assertEquals("svc" + OpsAggregator.REPLACEMENT, OpsAggregator.normalizeService("svc\t"));
  }

  @Test
  public void testAddCountsAndErrors() {
    OpsAggregator agg = new OpsAggregator();
    long start = ns(NOW);
    assertTrue(agg.add(TestSpans.span(1, 1, 0, "svc", "SCAN default:A", start, 100, false), NOW));
    assertTrue(agg.add(TestSpans.span(1, 2, 1, "svc", "SCAN default:B", start, 200, true), NOW));
    assertTrue(agg.add(TestSpans.span(1, 3, 1, null, "op", start, 5, false), NOW));
    assertEquals(1, agg.openMinutes());
    Map<OpsKey, OpsCell> cells = agg.takeAll().get(MINUTE);
    OpsCell scan = cells.get(new OpsKey("svc", "SCAN"));
    assertEquals(2, scan.count());
    assertEquals(1, scan.errors());
    assertEquals(2, scan.histogram().count());
    assertEquals(1, cells.get(new OpsKey(OpsAggregator.UNKNOWN, "op")).count());
    assertEquals(0, agg.openMinutes());
  }

  @Test
  public void testTimeWindow() {
    OpsAggregator agg = new OpsAggregator();
    long late = NOW - OpsAggregator.MAX_LATE_MILLIS - OpsAggregator.MINUTE_MILLIS;
    long early = NOW + OpsAggregator.MAX_EARLY_MILLIS + OpsAggregator.MINUTE_MILLIS;
    assertFalse(agg.add(TestSpans.root(1, "s", "n", ns(late)), NOW));
    assertFalse(agg.add(TestSpans.root(1, "s", "n", ns(early)), NOW));
    assertTrue(agg.add(TestSpans.root(1, "s", "n", ns(NOW - OpsAggregator.MAX_LATE_MILLIS)), NOW));
    assertEquals(2, agg.outOfWindowCount());
    assertEquals(1, agg.openMinutes());
  }

  @Test
  public void testKeyLimitUsesOtherKey() {
    OpsAggregator agg = new OpsAggregator(3, 4, 0);
    long start = ns(NOW);
    for (int i = 0; i < 5; i++) {
      agg.add(TestSpans.root(i + 1, "svc", "op" + i, start), NOW);
    }
    agg.add(TestSpans.root(9, "svc", "op0", start), NOW);
    Map<OpsKey, OpsCell> cells = agg.takeAll().get(MINUTE);
    assertEquals(3, cells.size());
    assertEquals(2, cells.get(new OpsKey("svc", "op0")).count());
    assertEquals(1, cells.get(new OpsKey("svc", "op1")).count());
    assertEquals(3, cells.get(OpsAggregator.OTHER_KEY).count());
    assertEquals(3, agg.maxKeysPerMinute());
  }

  @Test
  public void testTakeDueHonorsGrace() {
    OpsAggregator agg = new OpsAggregator(10, 10, 30_000);
    agg.add(TestSpans.root(1, "s", "n", ns(MINUTE)), MINUTE);
    assertTrue(agg.takeDue(MINUTE + 89_999).isEmpty());
    TreeMap<Long, Map<OpsKey, OpsCell>> due = agg.takeDue(MINUTE + 90_000);
    assertEquals(1, due.size());
    assertTrue(due.containsKey(MINUTE));
    assertEquals(0, agg.openMinutes());
  }

  @Test
  public void testTakeDueOverLimitTakesFarthestMinutes() {
    OpsAggregator agg = new OpsAggregator(10, 2, 60_000);
    long now = MINUTE;
    agg.add(TestSpans.root(1, "s", "n", ns(now)), now);
    agg.add(TestSpans.root(1, "s", "n", ns(now + 60_000)), now);
    agg.add(TestSpans.root(1, "s", "n", ns(now + 120_000)), now);
    agg.add(TestSpans.root(1, "s", "n", ns(now - 60_000)), now);
    assertTrue(agg.isOverLimit());
    TreeMap<Long, Map<OpsKey, OpsCell>> due = agg.takeDue(now);
    assertFalse(agg.isOverLimit());
    assertEquals(2, due.size());
    assertTrue(due.containsKey(now + 120_000));
    assertTrue(due.containsKey(now + 60_000) || due.containsKey(now - 60_000));
    assertEquals(2, agg.openMinutes());
  }

  @Test
  public void testMergeAddsToStoredRows() {
    OpsKey a = new OpsKey("s", "a");
    OpsKey b = new OpsKey("s", "b");
    OpsKey c = new OpsKey("s", "c");
    Map<OpsKey, OpsCell> stored = new HashMap<>();
    stored.put(a, cell(2, 1));
    stored.put(c, cell(7, 0));
    Map<OpsKey, OpsCell> delta = new HashMap<>();
    delta.put(a, cell(3, 1));
    delta.put(b, cell(1, 0));
    Map<OpsKey, OpsCell> rows = OpsAggregator.merge(stored, delta, 10);
    assertEquals(2, rows.size());
    assertEquals(5, rows.get(a).count());
    assertEquals(2, rows.get(a).errors());
    assertEquals(5, rows.get(a).histogram().count());
    assertEquals(1, rows.get(b).count());
    assertFalse(rows.containsKey(c));
  }

  @Test
  public void testMergeAtKeyLimitUsesOtherKey() {
    Map<OpsKey, OpsCell> stored = new HashMap<>();
    stored.put(new OpsKey("s", "a"), cell(1, 0));
    stored.put(OpsAggregator.OTHER_KEY, cell(4, 0));
    Map<OpsKey, OpsCell> delta = new HashMap<>();
    delta.put(new OpsKey("s", "b"), cell(2, 0));
    delta.put(new OpsKey("s", "c"), cell(3, 0));
    delta.put(new OpsKey("s", "a"), cell(1, 1));
    Map<OpsKey, OpsCell> rows = OpsAggregator.merge(stored, delta, 3);
    assertEquals(2, rows.size());
    assertEquals(9, rows.get(OpsAggregator.OTHER_KEY).count());
    assertEquals(2, rows.get(new OpsKey("s", "a")).count());
    assertSame(stored.get(OpsAggregator.OTHER_KEY), rows.get(OpsAggregator.OTHER_KEY));
  }

  @Test
  public void testLimitsValidated() {
    for (int[] bad : new int[][] { { 1, 1, 0 }, { 2, 0, 0 }, { 2, 1, -1 } }) {
      try {
        new OpsAggregator(bad[0], bad[1], bad[2]);
        fail("Limits must be validated: " + Arrays.toString(bad));
      } catch (IllegalArgumentException e) {
        // Expected.
      }
    }
  }

  @Test
  public void testOpsKey() {
    OpsKey k = new OpsKey("s", "n");
    assertEquals(k, new OpsKey("s", "n"));
    assertFalse(k.equals(new OpsKey("s", "m")));
    assertFalse(k.equals(new OpsKey("t", "n")));
    assertFalse(k.equals("s/n"));
    assertEquals(k.hashCode(), new OpsKey("s", "n").hashCode());
    assertEquals("s/n", k.toString());
    assertEquals("s", k.service());
    assertEquals("n", k.name());
    try {
      new OpsKey(null, "n");
      fail("A null service must be refused");
    } catch (NullPointerException e) {
      // Expected.
    }
  }

  static OpsCell cell(long count, long errors) {
    OpsCell c = new OpsCell();
    for (long i = 0; i < count; i++) {
      c.record(1000, i < errors);
    }
    return c;
  }
}
