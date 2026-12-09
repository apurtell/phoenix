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

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

/**
 * A latency histogram with fixed log scale buckets. The writer keeps one histogram per minute,
 * service and operation, and stores its encoded form in the HIST column of the OPS table. The API
 * merges the stored histograms and estimates percentiles from the merged buckets.
 * <p>
 * Bucket 0 holds latencies below one microsecond. Buckets 1 to 120 start at one microsecond, and
 * the bounds grow by a ratio of the fourth root of two. Thus each bucket is about 19 percent wider
 * than the bucket below it. The last bucket holds all latencies from about 1074 seconds upward. The
 * bounds never change, because stored histograms use them.
 * <p>
 * The encoding starts with a version byte and the number of non-empty buckets. Then each non-empty
 * bucket has one pair of variable-length integers. The first is the distance from the index of the
 * previous non-empty bucket. The second is the count.
 * <p>
 * This class is not thread safe.
 */
public final class LatencyHistogram {

  /** Number of buckets. */
  public static final int BUCKETS = 122;

  /** Version byte of the encoding. */
  public static final byte ENCODING_VERSION = 1;

  /** The largest length of a valid encoding in bytes. */
  public static final int MAX_ENCODED_BYTES = 2 + BUCKETS * (1 + 9);

  private static final long FIRST_BOUND_NANOS = 1000L;
  private static final int STEPS_PER_DOUBLING = 4;
  private static final long[] LOWER_BOUNDS = lowerBounds();

  private final long[] counts = new long[BUCKETS];
  private long total;

  private static long[] lowerBounds() {
    long[] bounds = new long[BUCKETS];
    bounds[0] = 0;
    for (int i = 1; i < BUCKETS; i++) {
      // StrictMath gives the same bounds on every JVM.
      bounds[i] =
        Math.round(FIRST_BOUND_NANOS * StrictMath.pow(2.0, (i - 1) / (double) STEPS_PER_DOUBLING));
    }
    return bounds;
  }

  /** Returns the smallest latency in nanoseconds that goes into a bucket. */
  public static long lowerBoundNanos(int bucket) {
    return LOWER_BOUNDS[bucket];
  }

  /** Returns the bucket of a latency in nanoseconds. A negative latency goes into bucket 0. */
  public static int bucketOf(long nanos) {
    if (nanos <= 0) {
      return 0;
    }
    int i = Arrays.binarySearch(LOWER_BOUNDS, nanos);
    return i >= 0 ? i : -i - 2;
  }

  /** Records one latency in nanoseconds. */
  public void record(long nanos) {
    record(nanos, 1);
  }

  /**
   * Records the same latency more than once.
   * @throws IllegalArgumentException if the number of times is negative
   */
  public void record(long nanos, long times) {
    if (times < 0) {
      throw new IllegalArgumentException("The number of times must not be negative");
    }
    int b = bucketOf(nanos);
    counts[b] = saturatedAdd(counts[b], times);
    total = saturatedAdd(total, times);
  }

  /** Adds all counts of another histogram to this histogram. */
  public void merge(LatencyHistogram other) {
    for (int i = 0; i < BUCKETS; i++) {
      counts[i] = saturatedAdd(counts[i], other.counts[i]);
    }
    total = saturatedAdd(total, other.total);
  }

  /** Returns the number of recorded latencies. */
  public long count() {
    return total;
  }

  /** Returns the count of one bucket. */
  public long bucketCount(int bucket) {
    return counts[bucket];
  }

  /**
   * Returns an estimate of a percentile in nanoseconds. The estimate is the geometric middle of the
   * bucket that holds the percentile. Bucket 0 gives half a microsecond, and the last bucket gives
   * its lower bound.
   * @param quantile a value from 0 to 1, for example 0.99 for the 99th percentile
   * @return the estimate, or 0 if the histogram is empty
   * @throws IllegalArgumentException if the quantile is not from 0 to 1
   */
  public long percentile(double quantile) {
    if (!(quantile >= 0.0 && quantile <= 1.0)) {
      throw new IllegalArgumentException("A quantile must be from 0 to 1");
    }
    if (total == 0) {
      return 0;
    }
    long rank = Math.max(1, (long) Math.ceil(quantile * total));
    long seen = 0;
    int bucket = BUCKETS - 1;
    for (int i = 0; i < BUCKETS; i++) {
      seen = saturatedAdd(seen, counts[i]);
      if (seen >= rank) {
        bucket = i;
        break;
      }
    }
    if (bucket == 0) {
      return FIRST_BOUND_NANOS / 2;
    }
    if (bucket == BUCKETS - 1) {
      return LOWER_BOUNDS[bucket];
    }
    return Math.round(StrictMath.sqrt((double) LOWER_BOUNDS[bucket] * LOWER_BOUNDS[bucket + 1]));
  }

  /** Returns the encoded form of the histogram. */
  public byte[] encode() {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(ENCODING_VERSION);
    int nonEmpty = 0;
    for (long c : counts) {
      if (c != 0) {
        nonEmpty++;
      }
    }
    writeVarLong(out, nonEmpty);
    int previous = -1;
    for (int i = 0; i < BUCKETS; i++) {
      if (counts[i] != 0) {
        writeVarLong(out, i - previous);
        writeVarLong(out, counts[i]);
        previous = i;
      }
    }
    return out.toByteArray();
  }

  /**
   * Decodes a histogram. The bytes come from storage, so the decoder checks all values.
   * @throws IllegalArgumentException if the bytes are not a valid encoding
   */
  public static LatencyHistogram decode(byte[] bytes) {
    if (bytes == null || bytes.length < 2 || bytes.length > MAX_ENCODED_BYTES) {
      throw new IllegalArgumentException("A histogram encoding has a length that is not valid");
    }
    if (bytes[0] != ENCODING_VERSION) {
      throw new IllegalArgumentException("Unknown histogram encoding version " + bytes[0]);
    }
    int[] pos = { 1 };
    long nonEmpty = readVarLong(bytes, pos);
    if (nonEmpty > BUCKETS) {
      throw new IllegalArgumentException("A histogram has too many buckets");
    }
    LatencyHistogram h = new LatencyHistogram();
    long index = -1;
    for (long n = 0; n < nonEmpty; n++) {
      long delta = readVarLong(bytes, pos);
      long count = readVarLong(bytes, pos);
      if (delta < 1 || delta > BUCKETS) {
        throw new IllegalArgumentException("A histogram has a bucket index that is not valid");
      }
      index += delta;
      if (index >= BUCKETS) {
        throw new IllegalArgumentException("A histogram has a bucket index that is not valid");
      }
      if (count < 1) {
        throw new IllegalArgumentException("A histogram has an empty bucket in its encoding");
      }
      h.counts[(int) index] = count;
      // The total saturates as in record and merge. Thus decode accepts every output of encode.
      h.total = saturatedAdd(h.total, count);
    }
    if (pos[0] != bytes.length) {
      throw new IllegalArgumentException("A histogram encoding has bytes after its end");
    }
    return h;
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof LatencyHistogram && Arrays.equals(counts, ((LatencyHistogram) o).counts);
  }

  @Override
  public int hashCode() {
    return Arrays.hashCode(counts);
  }

  private static long saturatedAdd(long a, long b) {
    long sum = a + b;
    // Both values are not negative, so a negative sum means that the addition overflowed.
    return sum < 0 ? Long.MAX_VALUE : sum;
  }

  private static void writeVarLong(ByteArrayOutputStream out, long value) {
    long v = value;
    while ((v & ~0x7FL) != 0) {
      out.write((int) ((v & 0x7F) | 0x80));
      v >>>= 7;
    }
    out.write((int) v);
  }

  /** Reads an unsigned value of at most 63 bits, in at most nine bytes. */
  private static long readVarLong(byte[] bytes, int[] pos) {
    long result = 0;
    for (int shift = 0; shift < 63; shift += 7) {
      if (pos[0] >= bytes.length) {
        throw new IllegalArgumentException("A histogram encoding ends too early");
      }
      int b = bytes[pos[0]++] & 0xFF;
      result |= (long) (b & 0x7F) << shift;
      if ((b & 0x80) == 0) {
        return result;
      }
    }
    throw new IllegalArgumentException("A histogram has a value that is too large");
  }
}
