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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

public class LatencyHistogramTest {

  private static void assertDecodeFails(byte[] bytes) {
    try {
      LatencyHistogram.decode(bytes);
      fail("Expected a rejection");
    } catch (IllegalArgumentException e) {
      // Expected.
    }
  }

  private static void assertDecodeFails(int... values) {
    byte[] bytes = new byte[values.length];
    for (int i = 0; i < values.length; i++) {
      bytes[i] = (byte) values[i];
    }
    assertDecodeFails(bytes);
  }

  @Test
  public void testBoundsAreFixed() {
    assertEquals(0, LatencyHistogram.lowerBoundNanos(0));
    assertEquals(1000, LatencyHistogram.lowerBoundNanos(1));
    assertEquals(1189, LatencyHistogram.lowerBoundNanos(2));
    assertEquals(2000, LatencyHistogram.lowerBoundNanos(5));
    assertEquals(1024000, LatencyHistogram.lowerBoundNanos(41));
    assertEquals(1000L << 30, LatencyHistogram.lowerBoundNanos(LatencyHistogram.BUCKETS - 1));
    for (int i = 1; i < LatencyHistogram.BUCKETS; i++) {
      assertTrue(LatencyHistogram.lowerBoundNanos(i) > LatencyHistogram.lowerBoundNanos(i - 1));
    }
  }

  @Test
  public void testBucketOf() {
    assertEquals(0, LatencyHistogram.bucketOf(-5));
    assertEquals(0, LatencyHistogram.bucketOf(0));
    assertEquals(0, LatencyHistogram.bucketOf(999));
    assertEquals(1, LatencyHistogram.bucketOf(1000));
    assertEquals(1, LatencyHistogram.bucketOf(1188));
    assertEquals(2, LatencyHistogram.bucketOf(1189));
    assertEquals(40, LatencyHistogram.bucketOf(1000000));
    assertEquals(41, LatencyHistogram.bucketOf(1024000));
    assertEquals(LatencyHistogram.BUCKETS - 1, LatencyHistogram.bucketOf(1000L << 30));
    assertEquals(LatencyHistogram.BUCKETS - 1, LatencyHistogram.bucketOf(Long.MAX_VALUE));
    for (int i = 0; i < LatencyHistogram.BUCKETS; i++) {
      assertEquals(i, LatencyHistogram.bucketOf(LatencyHistogram.lowerBoundNanos(i)));
    }
  }

  @Test
  public void testRecordAndPercentiles() {
    LatencyHistogram h = new LatencyHistogram();
    assertEquals(0, h.count());
    assertEquals(0, h.percentile(0.5));
    for (int i = 0; i < 98; i++) {
      h.record(1000000);
    }
    h.record(500);
    h.record(Long.MAX_VALUE);
    assertEquals(100, h.count());
    assertEquals(98, h.bucketCount(40));
    assertEquals(500, h.percentile(0.0));
    assertEquals(500, h.percentile(0.01));
    long p50 = h.percentile(0.5);
    assertTrue(
      p50 > LatencyHistogram.lowerBoundNanos(40) && p50 < LatencyHistogram.lowerBoundNanos(41));
    assertEquals(p50, h.percentile(0.99));
    assertEquals(1000L << 30, h.percentile(1.0));
  }

  @Test
  public void testPercentileRejectsBadQuantile() {
    LatencyHistogram h = new LatencyHistogram();
    for (double q : new double[] { -0.1, 1.1, Double.NaN }) {
      try {
        h.percentile(q);
        fail("Expected a rejection");
      } catch (IllegalArgumentException e) {
        // Expected.
      }
    }
    try {
      h.record(1, -1);
      fail("Expected a rejection");
    } catch (IllegalArgumentException e) {
      // Expected.
    }
  }

  @Test
  public void testMergeAndSaturation() {
    LatencyHistogram a = new LatencyHistogram();
    LatencyHistogram b = new LatencyHistogram();
    a.record(2000, 3);
    b.record(2000, 2);
    b.record(5000000);
    a.merge(b);
    assertEquals(6, a.count());
    assertEquals(5, a.bucketCount(LatencyHistogram.bucketOf(2000)));
    LatencyHistogram big = new LatencyHistogram();
    big.record(1, Long.MAX_VALUE);
    big.record(1, 1);
    assertEquals(Long.MAX_VALUE, big.count());
    assertEquals(Long.MAX_VALUE, big.bucketCount(0));
    big.record(Long.MAX_VALUE, Long.MAX_VALUE);
    assertEquals(500, big.percentile(0.5));
    assertEquals(500, big.percentile(1.0));
  }

  @Test
  public void testEncodeRoundTrip() {
    LatencyHistogram empty = new LatencyHistogram();
    assertArrayEquals(new byte[] { 1, 0 }, empty.encode());
    assertEquals(empty, LatencyHistogram.decode(empty.encode()));
    LatencyHistogram h = new LatencyHistogram();
    h.record(0, 2);
    h.record(1000, 300);
    h.record(Long.MAX_VALUE, Long.MAX_VALUE - 302);
    byte[] bytes = h.encode();
    assertArrayEquals(new byte[] { 1, 3, 1, 2, 1, (byte) 0xAC, 2, 120, (byte) 0xD1, (byte) 0xFD,
      (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x7F }, bytes);
    LatencyHistogram back = LatencyHistogram.decode(bytes);
    assertEquals(h, back);
    assertEquals(h.hashCode(), back.hashCode());
    assertEquals(Long.MAX_VALUE, back.count());
    assertNotEquals(h, empty);
    assertNotEquals(h, "a string");
  }

  @Test
  public void testSaturatedRoundTrip() {
    LatencyHistogram a = new LatencyHistogram();
    a.record(2000, Long.MAX_VALUE);
    LatencyHistogram b = new LatencyHistogram();
    b.record(0, Long.MAX_VALUE);
    b.record(5000000, 7);
    a.merge(b);
    assertEquals(Long.MAX_VALUE, a.count());
    LatencyHistogram back = LatencyHistogram.decode(a.encode());
    assertEquals(a, back);
    assertEquals(Long.MAX_VALUE, back.count());
    assertEquals(Long.MAX_VALUE, back.bucketCount(0));
    assertEquals(7, back.bucketCount(LatencyHistogram.bucketOf(5000000)));
    assertEquals(500, back.percentile(0.5));
  }

  @Test
  public void testDecodeRejectsBadBytes() {
    assertDecodeFails(new byte[0]);
    assertDecodeFails((byte[]) null);
    assertDecodeFails(1);
    assertDecodeFails(2, 0);
    assertDecodeFails(new byte[LatencyHistogram.MAX_ENCODED_BYTES + 1]);
    // More buckets than the histogram has.
    assertDecodeFails(1, 123);
    // The data ends too early.
    assertDecodeFails(1, 1, 1);
    assertDecodeFails(1, 1);
    assertDecodeFails(1, 0x80);
    // A zero distance repeats a bucket.
    assertDecodeFails(1, 2, 1, 1, 0, 1);
    // A distance past the last bucket.
    assertDecodeFails(1, 1, 123, 1);
    assertDecodeFails(1, 2, 100, 1, 30, 1);
    // An empty bucket.
    assertDecodeFails(1, 1, 1, 0);
    // A value with more than nine bytes.
    assertDecodeFails(1, 1, 1, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 1);
    // Bytes after the end.
    assertDecodeFails(1, 0, 0);
  }
}
