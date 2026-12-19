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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.apache.phoenix.traceserver.model.LatencyHistogram;
import org.junit.Test;

/** Tests the merge of OPS rows. */
public class OpsSummaryTest {

  private static byte[] histogram(long nanos, long times) {
    LatencyHistogram h = new LatencyHistogram();
    h.record(nanos, times);
    return h.encode();
  }

  @Test
  public void testMergesRowsAndPercentiles() {
    OpsSummary s = new OpsSummary(100, 100);
    assertTrue(s.accept("svc", "op", 90, 1, histogram(1_000_000L, 90)));
    assertTrue(s.accept("svc", "op", 10, 2, histogram(1_000_000_000L, 10)));
    assertTrue(s.accept("svc", "other", 5, 0, null));
    assertTrue(s.accept("svc", "bad", 1, 0, new byte[] { 99 }));
    assertTrue(s.accept("svc", "neg", -5, -1, null));
    List<OpsSummary.Op> ops = s.sorted(OpsSummary.Sort.COUNT, 10);
    assertEquals(4, ops.size());
    OpsSummary.Op op = ops.get(0);
    assertEquals("op", op.name);
    assertEquals(100, op.count);
    assertEquals(3, op.errors);
    assertTrue(op.p50() < op.p99());
    assertTrue(op.p50() <= op.p95());
    assertEquals(1, s.badHistograms());
    assertFalse(s.isTruncated());
    assertEquals(0, ops.get(3).count);
  }

  @Test
  public void testSortOrders() {
    OpsSummary s = new OpsSummary(100, 100);
    s.accept("b", "x", 1, 5, histogram(1000L, 1));
    s.accept("a", "y", 3, 0, histogram(1_000_000_000L, 3));
    s.accept("a", "x", 2, 1, histogram(1000L, 2));
    assertEquals("y", s.sorted(OpsSummary.Sort.COUNT, 10).get(0).name);
    assertEquals("b", s.sorted(OpsSummary.Sort.ERRORS, 10).get(0).service);
    assertEquals("y", s.sorted(OpsSummary.Sort.P99, 10).get(0).name);
    List<OpsSummary.Op> byName = s.sorted(OpsSummary.Sort.NAME, 10);
    assertEquals("a", byName.get(0).service);
    assertEquals("x", byName.get(0).name);
    assertEquals("b", byName.get(2).service);
    assertFalse(s.isTruncated());
    assertEquals(2, s.sorted(OpsSummary.Sort.NAME, 2).size());
    assertTrue(s.isTruncated());
  }

  @Test
  public void testEmptyHistogramHasNoPercentiles() {
    OpsSummary s = new OpsSummary(100, 100);
    s.accept("s", "none", 7, 0, null);
    s.accept("s", "bad", 9, 0, new byte[] { 99 });
    s.accept("s", "blank", 8, 0, new LatencyHistogram().encode());
    s.accept("s", "zero", 1, 0, histogram(0L, 1));
    List<OpsSummary.Op> ops = s.sorted(OpsSummary.Sort.P99, 10);
    assertEquals(4, ops.size());
    OpsSummary.Op zero = ops.get(0);
    assertEquals("zero", zero.name);
    assertFalse(zero.isEmpty());
    assertNotNull(zero.p50());
    assertEquals(LatencyHistogram.decode(histogram(0L, 1)).percentile(0.99), (long) zero.p99());
    for (OpsSummary.Op op : ops.subList(1, 4)) {
      assertTrue(op.isEmpty());
      assertNull(op.p50());
      assertNull(op.p95());
      assertNull(op.p99());
    }
    assertEquals("bad", ops.get(1).name);
    assertEquals("blank", ops.get(2).name);
    assertEquals("none", ops.get(3).name);
  }

  @Test
  public void testCaps() {
    OpsSummary rows = new OpsSummary(2, 100);
    assertTrue(rows.accept("s", "a", 1, 0, null));
    assertTrue(rows.accept("s", "a", 1, 0, null));
    assertFalse(rows.accept("s", "a", 1, 0, null));
    assertTrue(rows.isTruncated());
    assertEquals(2, rows.sorted(OpsSummary.Sort.COUNT, 10).get(0).count);

    OpsSummary ops = new OpsSummary(100, 1);
    assertTrue(ops.accept("s", "a", 1, 0, null));
    assertTrue(ops.accept("s", "b", 1, 0, null));
    assertTrue(ops.accept("s", "a", 1, 0, null));
    assertTrue(ops.isTruncated());
    List<OpsSummary.Op> result = ops.sorted(OpsSummary.Sort.COUNT, 10);
    assertEquals(1, result.size());
    assertEquals(2, result.get(0).count);
  }

  @Test
  public void testCountsSaturate() {
    OpsSummary s = new OpsSummary(100, 100);
    s.accept("s", "a", Long.MAX_VALUE, Long.MAX_VALUE, null);
    s.accept("s", "a", Long.MAX_VALUE, 1, null);
    OpsSummary.Op op = s.sorted(OpsSummary.Sort.COUNT, 1).get(0);
    assertEquals(Long.MAX_VALUE, op.count);
    assertEquals(Long.MAX_VALUE, op.errors);
  }
}
