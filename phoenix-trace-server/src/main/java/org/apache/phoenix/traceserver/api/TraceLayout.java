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

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.phoenix.traceserver.model.SpanRecord;
import org.apache.phoenix.traceserver.model.TraceIds;

/**
 * The server side layout of one trace. The browser only draws the result.
 * <p>
 * The layout links each span to its parent. A span without a parent is a root. A span whose parent
 * is missing, is the span itself, or is part of a cycle is an orphan. When the trace has orphans or
 * does not have exactly one root, a synthetic root holds all roots and orphans.
 * <p>
 * Host clocks can differ, so a child can start before its parent. The layout keeps the raw times
 * and moves the visual start of such a child to the visual start of its parent. The move applies to
 * the whole subtree of the child, and the child gets a clock skew flag.
 * <p>
 * The layout also finds the critical path, the critical path time of each service, and the self
 * time of each service. The critical path starts at the child that ends last. Then it goes back in
 * time through the children that end before the selected child starts. Each child counts only
 * inside the interval of its parent.
 * <p>
 * The same clipping rule applies to self time. A span counts only the part of its interval that is
 * inside the clipped interval of its parent. A root span has no clip. The self time of a span is
 * its clipped duration minus the union of the clipped intervals of its children. It includes time
 * in which the span waits for work that the trace does not show.
 * <p>
 * The critical path time of a service adds up the parts of the critical path that the spans of the
 * service own. A span owns its critical interval minus the critical intervals of its critical
 * children. No part of the path has two owners, so overlapping spans never count twice.
 * <p>
 * All algorithms are iterative, so a deep trace cannot exhaust the stack.
 */
final class TraceLayout {

  /** The layout values of one span. */
  static final class Node {
    final SpanRecord span;
    int parent = -1;
    boolean orphan;
    int depth;
    long visualStartNs;
    long visualEndNs;
    long skewNs;
    boolean critical;
    /**
     * The end of the critical part of the bar, in visual time. A child that ends after its parent
     * is critical only up to the clipped end of that parent.
     */
    long criticalEndNs;
    /** The part of the critical path that this span owns, and that no critical child covers. */
    long criticalOwnNs;
    long selfNs;
    final List<Integer> children = new ArrayList<>();

    Node(SpanRecord span) {
      this.span = span;
    }

    boolean isSkewed() {
      return skewNs > 0;
    }
  }

  /** The time and the span counts of one service. */
  static final class ServiceTime {
    long criticalNs;
    long selfNs;
    int spans;
    int errors;
  }

  private final List<Node> nodes;
  private final List<Integer> order;
  private final List<Integer> top;
  private final int roots;
  private final int orphans;
  private final long startNs;
  private final long endNs;
  private final Map<String, ServiceTime> services;

  private TraceLayout(List<Node> nodes, List<Integer> order, List<Integer> top, int roots,
    int orphans, long startNs, long endNs, Map<String, ServiceTime> services) {
    this.nodes = nodes;
    this.order = order;
    this.top = top;
    this.roots = roots;
    this.orphans = orphans;
    this.startNs = startNs;
    this.endNs = endNs;
    this.services = services;
  }

  /** Returns the nodes in display order: depth first, children by start time. */
  List<Node> displayOrder() {
    List<Node> result = new ArrayList<>(order.size());
    for (int i : order) {
      result.add(nodes.get(i));
    }
    return result;
  }

  /** Returns the number of spans without a parent id. */
  int roots() {
    return roots;
  }

  /** Returns the number of spans whose parent is missing or that close a cycle. */
  int orphans() {
    return orphans;
  }

  /** Returns true if a synthetic root holds the top-level spans. */
  boolean hasSyntheticRoot() {
    return orphans > 0 || roots != 1;
  }

  /** Returns the number of top-level spans: the roots and the orphans. */
  int topLevel() {
    return top.size();
  }

  /** Returns the visual start of the trace in nanoseconds since the epoch. */
  long startNs() {
    return startNs;
  }

  /** Returns the visual end of the trace in nanoseconds since the epoch. */
  long endNs() {
    return endNs;
  }

  /** Returns the visual duration of the trace, at least one nanosecond. */
  long spanOfTimeNs() {
    return Math.max(1, subtract(endNs, startNs));
  }

  /**
   * Returns the times and the span counts by service name. The order is the critical path time from
   * high to low, then the self time from high to low, then the name.
   */
  Map<String, ServiceTime> services() {
    return services;
  }

  /** Returns the left edge of the bar of a node as a fraction of the trace. */
  double left(Node n) {
    return subtract(n.visualStartNs, startNs) / (double) spanOfTimeNs();
  }

  /** Returns the width of the bar of a node as a fraction of the trace. */
  double width(Node n) {
    return subtract(n.visualEndNs, n.visualStartNs) / (double) spanOfTimeNs();
  }

  /** Computes the layout of the spans of one trace. */
  static TraceLayout compute(List<SpanRecord> spans) {
    List<Node> nodes = new ArrayList<>(spans.size());
    Map<ByteBuffer, Integer> byId = new HashMap<>();
    for (SpanRecord s : spans) {
      byId.putIfAbsent(ByteBuffer.wrap(s.getSpanId()), nodes.size());
      nodes.add(new Node(s));
    }
    int roots = 0;
    int orphans = 0;
    for (int i = 0; i < nodes.size(); i++) {
      Node n = nodes.get(i);
      if (n.span.isRoot()) {
        roots++;
        continue;
      }
      Integer p = byId.get(ByteBuffer.wrap(n.span.getParentSpanId()));
      if (p == null || p == i) {
        n.orphan = true;
        orphans++;
      } else {
        n.parent = p;
      }
    }
    orphans += breakCycles(nodes);

    List<Integer> top = new ArrayList<>();
    for (int i = 0; i < nodes.size(); i++) {
      Node n = nodes.get(i);
      if (n.parent < 0) {
        top.add(i);
      } else {
        nodes.get(n.parent).children.add(i);
      }
    }
    Comparator<Integer> byStart = startOrder(nodes);
    top.sort(byStart);
    for (Node n : nodes) {
      n.children.sort(byStart);
    }

    List<Integer> order = placeNodes(nodes, top);
    long start = Long.MAX_VALUE;
    long end = Long.MIN_VALUE;
    for (Node n : nodes) {
      start = Math.min(start, n.visualStartNs);
      end = Math.max(end, n.visualEndNs);
    }
    if (nodes.isEmpty()) {
      start = 0;
      end = 0;
    }
    markCriticalPath(nodes, top, start, end);
    Map<String, ServiceTime> services = serviceTimes(nodes, order);
    return new TraceLayout(nodes, order, top, roots, orphans, start, end, services);
  }

  /** Turns the first span of each parent cycle into an orphan. Returns the number of orphans. */
  private static int breakCycles(List<Node> nodes) {
    byte[] state = new byte[nodes.size()];
    int broken = 0;
    List<Integer> path = new ArrayList<>();
    for (int i = 0; i < nodes.size(); i++) {
      path.clear();
      int j = i;
      while (j >= 0 && state[j] == 0) {
        state[j] = 1;
        path.add(j);
        j = nodes.get(j).parent;
      }
      if (j >= 0 && state[j] == 1) {
        nodes.get(j).parent = -1;
        nodes.get(j).orphan = true;
        broken++;
      }
      for (int k : path) {
        state[k] = 2;
      }
    }
    return broken;
  }

  private static Comparator<Integer> startOrder(List<Node> nodes) {
    return (a, b) -> {
      SpanRecord x = nodes.get(a).span;
      SpanRecord y = nodes.get(b).span;
      int c = Long.compare(x.getStartNs(), y.getStartNs());
      return c != 0 ? c : TraceIds.toHex(x.getSpanId()).compareTo(TraceIds.toHex(y.getSpanId()));
    };
  }

  /**
   * Sets the depth and the visual times of each node, and returns the display order. A child moves
   * with its parent, and never starts before the visual start of its parent.
   */
  private static List<Integer> placeNodes(List<Node> nodes, List<Integer> top) {
    List<Integer> order = new ArrayList<>(nodes.size());
    Deque<Integer> stack = new ArrayDeque<>();
    for (int i = top.size() - 1; i >= 0; i--) {
      Node n = nodes.get(top.get(i));
      n.visualStartNs = n.span.getStartNs();
      stack.push(top.get(i));
    }
    while (!stack.isEmpty()) {
      int i = stack.pop();
      Node n = nodes.get(i);
      n.visualEndNs = add(n.visualStartNs, n.span.getDurationNs());
      order.add(i);
      long shift = subtract(n.visualStartNs, n.span.getStartNs());
      for (int k = n.children.size() - 1; k >= 0; k--) {
        int ci = n.children.get(k);
        Node c = nodes.get(ci);
        long candidate = add(c.span.getStartNs(), shift);
        if (candidate < n.visualStartNs) {
          c.skewNs = subtract(n.visualStartNs, candidate);
          c.visualStartNs = n.visualStartNs;
        } else {
          c.visualStartNs = candidate;
        }
        c.depth = n.depth + 1;
        stack.push(ci);
      }
    }
    return order;
  }

  /**
   * Marks the critical path. For each node on the path, the walk starts at the end of the node. It
   * picks the child that ends last, and then repeats from the start of that child. A child that
   * overlaps an already selected child runs in parallel, so the walk skips it.
   * <p>
   * The walk clips each child to the interval of its parent. A child that ends after its parent
   * counts only up to the end of the parent, because the parent does not wait for the rest. The
   * walk then examines the children of that child only inside the clipped interval. The child
   * itself stays on the path. Its children that start after the end of the parent are not critical.
   * The clipped end of each node on the path is the end of its critical part.
   * <p>
   * The walk also records the part of the path that each node owns. That part is the critical
   * interval of the node minus the critical intervals of its critical children.
   */
  private static void markCriticalPath(List<Node> nodes, List<Integer> top, long start, long end) {
    long[] from = new long[nodes.size()];
    long[] to = new long[nodes.size()];
    long[] owned = new long[nodes.size()];
    Deque<Integer> work = new ArrayDeque<>();
    selectCritical(nodes, top, -1, start, end, from, to, owned, work);
    while (!work.isEmpty()) {
      int i = work.pop();
      Node n = nodes.get(i);
      n.critical = true;
      n.criticalEndNs = to[i];
      selectCritical(nodes, n.children, i, from[i], to[i], from, to, owned, work);
    }
    for (int i = 0; i < owned.length; i++) {
      nodes.get(i).criticalOwnNs = Math.max(0, owned[i]);
    }
  }

  /**
   * Selects the critical children inside the interval [start, end] of their parent. It records the
   * clipped interval of each selected child in the from and to arrays. It gives the interval of
   * each selected child to that child, and takes the interval from the parent, in the owned array.
   */
  private static void selectCritical(List<Node> nodes, List<Integer> children, int parent,
    long start, long end, long[] from, long[] to, long[] owned, Deque<Integer> work) {
    if (children.isEmpty()) {
      return;
    }
    List<Integer> byEnd = new ArrayList<>(children);
    // Children that end after the parent all clip to the same end. Among them, the child that ends
    // last comes first, so the walk selects it.
    byEnd.sort(Collections
      .reverseOrder(Comparator.comparingLong((Integer i) -> Math.min(nodes.get(i).visualEndNs, end))
        .thenComparingLong(i -> nodes.get(i).visualEndNs)));
    long cursor = end;
    for (int ci : byEnd) {
      if (cursor <= start) {
        break;
      }
      Node c = nodes.get(ci);
      long s = Math.max(c.visualStartNs, start);
      long e = Math.min(c.visualEndNs, end);
      if (s >= cursor || e > cursor) {
        continue;
      }
      from[ci] = s;
      to[ci] = e;
      owned[ci] = subtract(e, s);
      if (parent >= 0) {
        owned[parent] = subtract(owned[parent], owned[ci]);
      }
      work.push(ci);
      cursor = s;
    }
  }

  /**
   * Sets the self time of each node and sums the times by service. The order lists each parent
   * before its children. A node counts only inside the clipped interval of its parent. A child that
   * outlives a clipped parent is clipped to the interval of that parent.
   */
  private static Map<String, ServiceTime> serviceTimes(List<Node> nodes, List<Integer> order) {
    long[] from = new long[nodes.size()];
    long[] to = new long[nodes.size()];
    for (int i : order) {
      Node n = nodes.get(i);
      long s = n.visualStartNs;
      long e = n.visualEndNs;
      if (n.parent >= 0) {
        s = Math.max(s, from[n.parent]);
        e = Math.min(e, to[n.parent]);
      }
      from[i] = s;
      to[i] = Math.max(s, e);
    }
    Map<String, ServiceTime> byName = new HashMap<>();
    for (int i = 0; i < nodes.size(); i++) {
      Node n = nodes.get(i);
      long covered = 0;
      long reach = from[i];
      // The children are in start order, so one pass computes the union of their intervals.
      for (int ci : n.children) {
        long s = Math.max(from[ci], reach);
        long e = to[ci];
        if (e > s) {
          covered = add(covered, subtract(e, s));
          reach = e;
        }
      }
      n.selfNs = Math.max(0, subtract(subtract(to[i], from[i]), covered));
      String service = n.span.getService() == null ? "" : n.span.getService();
      ServiceTime t = byName.computeIfAbsent(service, k -> new ServiceTime());
      t.criticalNs = add(t.criticalNs, n.criticalOwnNs);
      t.selfNs = add(t.selfNs, n.selfNs);
      t.spans++;
      if (n.span.isError()) {
        t.errors++;
      }
    }
    List<Map.Entry<String, ServiceTime>> entries = new ArrayList<>(byName.entrySet());
    entries.sort((x, y) -> {
      int c = Long.compare(y.getValue().criticalNs, x.getValue().criticalNs);
      if (c == 0) {
        c = Long.compare(y.getValue().selfNs, x.getValue().selfNs);
      }
      return c != 0 ? c : x.getKey().compareTo(y.getKey());
    });
    Map<String, ServiceTime> services = new LinkedHashMap<>();
    for (Map.Entry<String, ServiceTime> e : entries) {
      services.put(e.getKey(), e.getValue());
    }
    return services;
  }

  /** Adds two values. The result saturates at the long range instead of overflowing. */
  static long add(long a, long b) {
    long r = a + b;
    if (((a ^ r) & (b ^ r)) < 0) {
      return a < 0 ? Long.MIN_VALUE : Long.MAX_VALUE;
    }
    return r;
  }

  /** Subtracts two values. The result saturates at the long range instead of overflowing. */
  static long subtract(long a, long b) {
    long r = a - b;
    if (((a ^ b) & (a ^ r)) < 0) {
      return a < 0 ? Long.MIN_VALUE : Long.MAX_VALUE;
    }
    return r;
  }
}
