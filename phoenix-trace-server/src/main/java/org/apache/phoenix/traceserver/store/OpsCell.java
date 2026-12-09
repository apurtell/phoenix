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

import org.apache.phoenix.traceserver.model.LatencyHistogram;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The values of one rollup row: the call count, the error count and the latency histogram. The
 * counts saturate at {@link Long#MAX_VALUE}, as the histogram does. This class is not thread safe.
 */
final class OpsCell {

  private static final Logger LOGGER = LoggerFactory.getLogger(OpsCell.class);

  private long count;
  private long errors;
  private final LatencyHistogram histogram;

  OpsCell() {
    this(0, 0, new LatencyHistogram());
  }

  private OpsCell(long count, long errors, LatencyHistogram histogram) {
    this.count = count;
    this.errors = errors;
    this.histogram = histogram;
  }

  /**
   * Makes a cell from the column values of a stored row. Null and negative counts read as zero. A
   * histogram that does not decode reads as empty, so the counts still merge. The log shows only
   * the key, never a span value.
   */
  static OpsCell fromStored(OpsKey key, long count, long errors, byte[] hist) {
    LatencyHistogram histogram = new LatencyHistogram();
    if (hist != null && hist.length > 0) {
      try {
        histogram = LatencyHistogram.decode(hist);
      } catch (IllegalArgumentException e) {
        LOGGER.warn("Stored latency histogram of operation {} does not decode; it starts empty",
          key);
      }
    }
    return new OpsCell(Math.max(0, count), Math.max(0, errors), histogram);
  }

  /** Adds one call with its duration and its error flag. */
  void record(long durationNs, boolean error) {
    count = saturatedAdd(count, 1);
    if (error) {
      errors = saturatedAdd(errors, 1);
    }
    histogram.record(durationNs);
  }

  /** Adds all values of another cell to this cell. */
  void merge(OpsCell other) {
    count = saturatedAdd(count, other.count);
    errors = saturatedAdd(errors, other.errors);
    histogram.merge(other.histogram);
  }

  long count() {
    return count;
  }

  long errors() {
    return errors;
  }

  LatencyHistogram histogram() {
    return histogram;
  }

  static long saturatedAdd(long a, long b) {
    long sum = a + b;
    // Both values are not negative, so a negative sum means that the addition overflowed.
    return sum < 0 ? Long.MAX_VALUE : sum;
  }
}
