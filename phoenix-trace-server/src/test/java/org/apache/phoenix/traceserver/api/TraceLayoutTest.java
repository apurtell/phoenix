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

import static org.apache.phoenix.traceserver.api.ApiFixtures.span;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.phoenix.traceserver.model.SpanRecord;
import org.apache.phoenix.traceserver.model.TraceIds;
import org.junit.Test;

/** Tests the server side layout of a trace. */
public class TraceLayoutTest {

  private static Map<String, TraceLayout.Node> byName(TraceLayout layout) {
    Map<String, TraceLayout.Node> result = new HashMap<>();
    for (TraceLayout.Node n : layout.displayOrder()) {
      result.put(n.span.getName(), n);
    }
    return result;
  }

  private static List<String> names(TraceLayout layout) {
    List<String> result = new ArrayList<>();
    for (TraceLayout.Node n : layout.displayOrder()) {
      result.add(n.span.getName());
    }
    return result;
  }

  @Test
  public void testTreeOrderDepthAndSelfTime() {
    // root [0,100) has a [10,40) and b [50,90); a has a1 [20,30).
    List<SpanRecord> spans = Arrays.asList(span(1, 4, 2, "s2", "a1", 20, 30, false),
      span(1, 3, 1, "s1", "b", 50, 90, true), span(1, 2, 1, "s2", "a", 10, 40, false),
      span(1, 1, 0, "s1", "root", 0, 100, false));
    TraceLayout layout = TraceLayout.compute(spans);
    assertEquals(Arrays.asList("root", "a", "a1", "b"), names(layout));
    assertEquals(1, layout.roots());
    assertEquals(0, layout.orphans());
    assertEquals(1, layout.topLevel());
    assertFalse(layout.hasSyntheticRoot());
    assertEquals(0, layout.startNs());
    assertEquals(100, layout.endNs());
    assertEquals(100, layout.spanOfTimeNs());
    Map<String, TraceLayout.Node> n = byName(layout);
    assertEquals(0, n.get("root").depth);
    assertEquals(1, n.get("a").depth);
    assertEquals(2, n.get("a1").depth);
    assertEquals(30, n.get("root").selfNs);
    assertEquals(20, n.get("a").selfNs);
    assertEquals(10, n.get("a1").selfNs);
    assertEquals(40, n.get("b").selfNs);
    assertEquals(0.5, layout.left(n.get("b")), 1e-9);
    assertEquals(0.4, layout.width(n.get("b")), 1e-9);
    // The path goes from the end back: b ends last, then a ends before b starts.
    assertTrue(n.get("root").critical);
    assertTrue(n.get("b").critical);
    assertTrue(n.get("a").critical);
    assertTrue(n.get("a1").critical);
    Map<String, TraceLayout.ServiceTime> services = layout.services();
    assertEquals(Arrays.asList("s1", "s2"), new ArrayList<>(services.keySet()));
    assertEquals(70, services.get("s1").selfNs);
    assertEquals(2, services.get("s1").spans);
    assertEquals(1, services.get("s1").errors);
    assertEquals(30, services.get("s2").selfNs);
    // Each part of the path has one owner: root owns 30, b owns 40, a owns 20 and a1 owns 10.
    assertEquals(70, services.get("s1").criticalNs);
    assertEquals(30, services.get("s2").criticalNs);
  }

  @Test
  public void testChildlessSpanThatOutlivesParentIsClipped() {
    // The scanner span [10,270) has no children and runs far past its parent RPC [10,15).
    List<SpanRecord> spans = Arrays.asList(span(1, 1, 0, "c", "query", 0, 300, false),
      span(1, 2, 1, "rs", "rpc", 10, 15, false), span(1, 3, 2, "rs", "opened", 10, 270, false));
    TraceLayout layout = TraceLayout.compute(spans);
    Map<String, TraceLayout.Node> n = byName(layout);
    assertEquals(5, n.get("opened").selfNs);
    assertEquals(0, n.get("rpc").selfNs);
    assertEquals(295, n.get("query").selfNs);
    assertEquals(5, layout.services().get("rs").selfNs);
  }

  @Test
  public void testRootSpanIsNotClipped() {
    // Two roots do not clip each other. A root keeps its whole duration as self time.
    List<SpanRecord> spans = Arrays.asList(span(1, 1, 0, "a", "first", 0, 50, false),
      span(1, 2, 0, "a", "second", 20, 200, false));
    Map<String, TraceLayout.Node> n = byName(TraceLayout.compute(spans));
    assertEquals(50, n.get("first").selfNs);
    assertEquals(180, n.get("second").selfNs);
  }

  @Test
  public void testGrandchildUnderClippedParentIsClipped() {
    // The parent [0,100) has a child [50,300). The child is clipped to [50,100). Its own children
    // clip to that interval, not to the raw interval of the child.
    List<SpanRecord> spans = Arrays.asList(span(1, 1, 0, "c", "parent", 0, 100, false),
      span(1, 2, 1, "c", "child", 50, 300, false), span(1, 3, 2, "rs", "overlap", 60, 400, false),
      span(1, 4, 2, "rs", "outside", 200, 250, false));
    Map<String, TraceLayout.Node> n = byName(TraceLayout.compute(spans));
    assertEquals(40, n.get("overlap").selfNs);
    assertEquals(0, n.get("outside").selfNs);
    // The child covers [50,100) minus the grandchild [60,100), so it keeps 10 ns.
    assertEquals(10, n.get("child").selfNs);
    assertEquals(50, n.get("parent").selfNs);
  }

  @Test
  public void testConcurrentLifetimeSpansDoNotCountTwice() {
    // Three scanner lifetime spans start together under one query. Only the longest is critical.
    // Each scanner has a short RPC, and the second RPC has a server child that lives long.
    List<SpanRecord> spans = Arrays.asList(span(1, 1, 0, "client", "query", 0, 300, false),
      span(1, 2, 1, "client", "scan1", 0, 290, false),
      span(1, 3, 1, "client", "scan2", 0, 280, false),
      span(1, 4, 1, "client", "scan3", 0, 270, false), span(1, 5, 2, "rs", "rpc1", 5, 10, false),
      span(1, 6, 3, "rs", "rpc2", 5, 10, false), span(1, 7, 6, "rs", "opened", 5, 260, false));
    TraceLayout layout = TraceLayout.compute(spans);
    Map<String, TraceLayout.Node> n = byName(layout);
    assertTrue(n.get("scan1").critical);
    assertFalse(n.get("scan2").critical);
    assertFalse(n.get("scan3").critical);
    Map<String, TraceLayout.ServiceTime> services = layout.services();
    assertEquals(295, services.get("client").criticalNs);
    assertEquals(5, services.get("rs").criticalNs);
    assertEquals(layout.spanOfTimeNs(),
      services.get("client").criticalNs + services.get("rs").criticalNs);
    // The self time of the overlapping scanners adds up to more than the trace duration, and
    // the server child counts only inside its clipped parent.
    assertEquals(10 + 285 + 275 + 270, services.get("client").selfNs);
    assertEquals(5 + 0 + 5, services.get("rs").selfNs);
  }

  @Test
  public void testServicesSortByCriticalPathTime() {
    // Two parallel "busy" spans give that service more self time than the "path" service, but only
    // the span of "path" is on the critical path.
    List<SpanRecord> spans = Arrays.asList(span(1, 1, 0, "root", "query", 0, 100, false),
      span(1, 2, 1, "path", "main", 0, 100, false), span(1, 3, 1, "busy", "side1", 0, 90, false),
      span(1, 4, 1, "busy", "side2", 0, 80, false));
    TraceLayout layout = TraceLayout.compute(spans);
    Map<String, TraceLayout.ServiceTime> services = layout.services();
    assertEquals(Arrays.asList("path", "busy", "root"), new ArrayList<>(services.keySet()));
    assertEquals(100, services.get("path").criticalNs);
    assertEquals(0, services.get("busy").criticalNs);
    assertEquals(170, services.get("busy").selfNs);
    assertEquals(0, services.get("root").criticalNs);
    long total = 0;
    for (TraceLayout.ServiceTime s : services.values()) {
      total += s.criticalNs;
    }
    assertEquals(layout.spanOfTimeNs(), total);
  }

  @Test
  public void testServiceTiesBreakBySelfTimeThenName() {
    // Two roots run one after the other, so both services own the same critical time and have the
    // same self time. The name breaks the tie.
    List<SpanRecord> spans = Arrays.asList(span(1, 1, 0, "b", "one", 0, 50, false),
      span(1, 2, 0, "a", "two", 50, 100, false));
    Map<String, TraceLayout.ServiceTime> services = TraceLayout.compute(spans).services();
    assertEquals(Arrays.asList("a", "b"), new ArrayList<>(services.keySet()));
    assertEquals(50, services.get("a").criticalNs);
    assertEquals(50, services.get("b").criticalNs);
  }

  @Test
  public void testParallelChildIsNotCritical() {
    // a [10,90) and b [20,60) overlap, so b runs in parallel with a.
    List<SpanRecord> spans = Arrays.asList(span(1, 1, 0, "s", "root", 0, 100, false),
      span(1, 2, 1, "s", "a", 10, 90, false), span(1, 3, 1, "s", "b", 20, 60, false),
      span(1, 4, 1, "s", "c", 0, 5, false));
    Map<String, TraceLayout.Node> n = byName(TraceLayout.compute(spans));
    assertTrue(n.get("a").critical);
    assertFalse(n.get("b").critical);
    assertTrue(n.get("c").critical);
    // The children cover [0,5) and [10,90), so the root has 15 ns of its own time.
    assertEquals(15, n.get("root").selfNs);
  }

  @Test
  public void testDescendantsAfterParentEndNotCritical() {
    // An execute span runs two region scans. Under the scan that ends last, the first RPC has a
    // server child. That child runs long after the RPC ends, in parallel with the next RPC.
    List<SpanRecord> spans = Arrays.asList(span(1, 1, 0, "c", "query", 0, 441, false),
      span(1, 2, 1, "c", "execute", 5, 441, false), span(1, 3, 2, "c", "scanA", 5, 361, false),
      span(1, 4, 2, "c", "scanB", 6, 440, false), span(1, 5, 4, "rs", "rpc1", 6, 13, false),
      span(1, 6, 5, "rs", "getScanner", 7, 8, false), span(1, 7, 5, "rs", "opened", 8, 440, false),
      span(1, 8, 7, "rs", "next", 100, 400, false), span(1, 9, 4, "rs", "rpc2", 13, 439, false),
      span(1, 10, 9, "rs", "rpc2inner", 14, 438, false),
      span(1, 11, 4, "rs", "rpc3", 439, 440, false));
    Map<String, TraceLayout.Node> n = byName(TraceLayout.compute(spans));
    assertTrue(n.get("execute").critical);
    assertTrue(n.get("scanB").critical);
    assertFalse(n.get("scanA").critical);
    assertTrue(n.get("rpc3").critical);
    assertTrue(n.get("rpc2").critical);
    assertTrue(n.get("rpc2inner").critical);
    assertTrue(n.get("rpc1").critical);
    // The server child counts only up to the end of rpc1, and it stays on the path. Its own child
    // runs after the end of rpc1, so that child is not critical.
    assertTrue(n.get("opened").critical);
    assertTrue(n.get("getScanner").critical);
    assertFalse(n.get("next").critical);
  }

  @Test
  public void testCriticalEndOfChildThatOutlivesParent() {
    // The scan RPC [6,13) has a server child [8,440) that lives as long as the scanner.
    List<SpanRecord> spans = Arrays.asList(span(1, 1, 0, "c", "query", 0, 441, false),
      span(1, 2, 1, "c", "scan", 5, 440, false), span(1, 3, 2, "rs", "rpc1", 6, 13, false),
      span(1, 4, 3, "rs", "getScanner", 7, 8, false), span(1, 5, 3, "rs", "opened", 8, 440, false),
      span(1, 6, 2, "rs", "rpc2", 13, 440, false));
    Map<String, TraceLayout.Node> n = byName(TraceLayout.compute(spans));
    assertEquals(441, n.get("query").criticalEndNs);
    assertEquals(440, n.get("scan").criticalEndNs);
    assertEquals(440, n.get("rpc2").criticalEndNs);
    assertEquals(13, n.get("rpc1").criticalEndNs);
    // The server child is critical only up to the clipped end of its parent.
    assertTrue(n.get("opened").critical);
    assertEquals(n.get("rpc1").criticalEndNs, n.get("opened").criticalEndNs);
    assertTrue(n.get("getScanner").critical);
    assertEquals(8, n.get("getScanner").criticalEndNs);
  }

  @Test
  public void testLastScanUnderExecuteStaysCritical() {
    // All scans except scanA end after the execute span. The scan that ends last is critical.
    List<SpanRecord> spans = Arrays.asList(span(1, 1, 0, "c", "query", 0, 441, false),
      span(1, 2, 1, "c", "execute", 5, 400, false), span(1, 3, 2, "c", "scanA", 5, 380, false),
      span(1, 4, 2, "c", "scanC", 6, 410, false), span(1, 5, 2, "c", "scanB", 7, 420, false));
    Map<String, TraceLayout.Node> n = byName(TraceLayout.compute(spans));
    assertTrue(n.get("execute").critical);
    assertTrue(n.get("scanB").critical);
    assertFalse(n.get("scanC").critical);
    assertFalse(n.get("scanA").critical);
  }

  @Test
  public void testOrphansSelfParentAndCycle() {
    List<SpanRecord> spans = new ArrayList<>();
    spans.add(span(1, 1, 0, "s", "root", 0, 100, false));
    spans.add(span(1, 2, 99, "s", "lost", 10, 20, false));
    spans.add(span(1, 3, 3, "s", "self", 30, 40, false));
    // x and y are each the parent of the other.
    spans.add(span(1, 4, 5, "s", "x", 50, 60, false));
    spans.add(span(1, 5, 4, "s", "y", 55, 58, false));
    TraceLayout layout = TraceLayout.compute(spans);
    assertEquals(1, layout.roots());
    assertEquals(3, layout.orphans());
    assertTrue(layout.hasSyntheticRoot());
    assertEquals(4, layout.topLevel());
    Map<String, TraceLayout.Node> n = byName(layout);
    assertTrue(n.get("lost").orphan);
    assertTrue(n.get("self").orphan);
    assertTrue(n.get("x").orphan ^ n.get("y").orphan);
    assertEquals(5, layout.displayOrder().size());
  }

  @Test
  public void testTwoRootsNeedASyntheticRoot() {
    TraceLayout layout = TraceLayout.compute(
      Arrays.asList(span(1, 1, 0, "s", "a", 0, 10, false), span(1, 2, 0, "s", "b", 5, 20, false)));
    assertEquals(2, layout.roots());
    assertTrue(layout.hasSyntheticRoot());
  }

  @Test
  public void testClockSkewMovesTheSubtree() {
    // The child starts 30 ns before its parent, and its own child moves with it.
    List<SpanRecord> spans = Arrays.asList(span(1, 1, 0, "s", "root", 100, 200, false),
      span(1, 2, 1, "s", "early", 70, 120, false), span(1, 3, 2, "s", "inner", 80, 90, false));
    TraceLayout layout = TraceLayout.compute(spans);
    Map<String, TraceLayout.Node> n = byName(layout);
    assertFalse(n.get("root").isSkewed());
    assertTrue(n.get("early").isSkewed());
    assertEquals(30, n.get("early").skewNs);
    assertEquals(100, n.get("early").visualStartNs);
    assertEquals(150, n.get("early").visualEndNs);
    assertFalse(n.get("inner").isSkewed());
    assertEquals(110, n.get("inner").visualStartNs);
    assertEquals(100, layout.startNs());
    assertEquals(200, layout.endNs());
  }

  @Test
  public void testEmptyTrace() {
    TraceLayout layout = TraceLayout.compute(Collections.<SpanRecord> emptyList());
    assertEquals(0, layout.startNs());
    assertEquals(0, layout.endNs());
    assertEquals(1, layout.spanOfTimeNs());
    assertTrue(layout.hasSyntheticRoot());
    assertTrue(layout.services().isEmpty());
  }

  @Test
  public void testDuplicateSpanIdsAndEmptyService() {
    SpanRecord a = SpanRecord.newBuilder().setTraceId(ApiFixtures.traceId(1))
      .setSpanId(ApiFixtures.spanId(1)).setName("a").setStartNs(0).setEndNs(10).build();
    SpanRecord b = SpanRecord.newBuilder().setTraceId(ApiFixtures.traceId(1))
      .setSpanId(ApiFixtures.spanId(1)).setName("b").setStartNs(0).setEndNs(10).build();
    TraceLayout layout = TraceLayout.compute(Arrays.asList(a, b));
    assertEquals(2, layout.displayOrder().size());
    assertEquals(2, layout.services().get("").spans);
    assertEquals(TraceIds.toHex(ApiFixtures.spanId(1)),
      TraceIds.toHex(layout.displayOrder().get(0).span.getSpanId()));
  }

  @Test
  public void testDeepTraceUsesNoRecursion() {
    List<SpanRecord> spans = new ArrayList<>();
    int depth = 20000;
    for (int i = 1; i <= depth; i++) {
      spans.add(span(1, i, i - 1, "s", "n" + i, i, 2L * depth - i, false));
    }
    TraceLayout layout = TraceLayout.compute(spans);
    assertEquals(depth - 1, layout.displayOrder().get(depth - 1).depth);
    assertTrue(layout.displayOrder().get(depth - 1).critical);
  }

  @Test
  public void testSaturatingArithmetic() {
    assertEquals(Long.MAX_VALUE, TraceLayout.add(Long.MAX_VALUE, 1));
    assertEquals(Long.MIN_VALUE, TraceLayout.add(Long.MIN_VALUE, -1));
    assertEquals(3, TraceLayout.add(1, 2));
    assertEquals(Long.MAX_VALUE, TraceLayout.subtract(Long.MAX_VALUE, -1));
    assertEquals(Long.MIN_VALUE, TraceLayout.subtract(Long.MIN_VALUE, 1));
    assertEquals(-1, TraceLayout.subtract(1, 2));
  }
}
