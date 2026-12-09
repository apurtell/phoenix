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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.phoenix.traceserver.model.LatencyHistogram;

/**
 * Merges the per-minute OPS rows of a time range into one row for each service and operation. The
 * counts add up, and the histograms merge, so the percentiles cover the whole range.
 * <p>
 * Two caps bound the work: the number of rows to read and the number of distinct operations. When a
 * cap applies, the summary is marked as truncated. A histogram that does not decode is skipped and
 * counted, and its row still adds to the counts.
 * <p>
 * An operation whose rows give no histogram samples has no percentiles. Its percentiles are null,
 * and the p99 order puts it last.
 */
final class OpsSummary implements TraceStore.OpsConsumer {

  /** The sort orders of the result. */
  enum Sort {
    COUNT,
    ERRORS,
    P99,
    NAME
  }

  /** The merged values of one service and operation. */
  static final class Op {
    final String service;
    final String name;
    long count;
    long errors;
    final LatencyHistogram histogram = new LatencyHistogram();

    Op(String service, String name) {
      this.service = service;
      this.name = name;
    }

    /** Returns true if no row of the operation gave a histogram sample. */
    boolean isEmpty() {
      return histogram.count() == 0;
    }

    /** Returns the 50th percentile in nanoseconds, or null if the histogram has no samples. */
    Long p50() {
      return percentile(0.50);
    }

    /** Returns the 95th percentile in nanoseconds, or null if the histogram has no samples. */
    Long p95() {
      return percentile(0.95);
    }

    /** Returns the 99th percentile in nanoseconds, or null if the histogram has no samples. */
    Long p99() {
      return percentile(0.99);
    }

    /**
     * An empty histogram has no percentile. A null value keeps it apart from a real small latency.
     */
    private Long percentile(double quantile) {
      return isEmpty() ? null : histogram.percentile(quantile);
    }
  }

  private final int maxRows;
  private final int maxOps;
  private final Map<List<String>, Op> ops = new HashMap<>();
  private int rows;
  private boolean truncated;
  private int badHistograms;

  OpsSummary(int maxRows, int maxOps) {
    this.maxRows = maxRows;
    this.maxOps = maxOps;
  }

  @Override
  public boolean accept(String service, String name, long count, long errors, byte[] histogram) {
    if (++rows > maxRows) {
      truncated = true;
      return false;
    }
    List<String> key = Arrays.asList(service, name);
    Op op = ops.get(key);
    if (op == null) {
      if (ops.size() >= maxOps) {
        truncated = true;
        return true;
      }
      op = new Op(service, name);
      ops.put(key, op);
    }
    op.count = TraceLayout.add(op.count, Math.max(0, count));
    op.errors = TraceLayout.add(op.errors, Math.max(0, errors));
    if (histogram != null) {
      try {
        op.histogram.merge(LatencyHistogram.decode(histogram));
      } catch (IllegalArgumentException e) {
        badHistograms++;
      }
    }
    return true;
  }

  /** Returns true if a cap cut the summary. */
  boolean isTruncated() {
    return truncated;
  }

  /** Returns the number of histograms that did not decode. */
  int badHistograms() {
    return badHistograms;
  }

  /** Returns at most {@code limit} operations in the given order. */
  List<Op> sorted(Sort sort, int limit) {
    List<Op> result = new ArrayList<>(ops.values());
    Comparator<Op> byName = Comparator.comparing((Op o) -> String.valueOf(o.service))
      .thenComparing(o -> String.valueOf(o.name));
    Comparator<Op> order;
    switch (sort) {
      case ERRORS:
        order = Comparator.comparingLong((Op o) -> o.errors).reversed().thenComparing(byName);
        break;
      case P99:
        // An operation with no samples has no p99, so it goes after every operation that has one.
        order = Comparator.comparing(Op::isEmpty)
          .thenComparing(
            Comparator.comparingLong((Op o) -> o.histogram.percentile(0.99)).reversed())
          .thenComparing(byName);
        break;
      case NAME:
        order = byName;
        break;
      default:
        order = Comparator.comparingLong((Op o) -> o.count).reversed().thenComparing(byName);
        break;
    }
    result.sort(order);
    if (result.size() > limit) {
      truncated = true;
      return new ArrayList<>(result.subList(0, limit));
    }
    return result;
  }
}
