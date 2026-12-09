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

import static org.apache.phoenix.traceserver.api.ApiFixtures.spanId;
import static org.apache.phoenix.traceserver.api.ApiFixtures.traceId;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.apache.phoenix.traceserver.api.TraceStore.SpanLink;
import org.junit.Test;

/** Tests the service dependency map. */
public class ServiceMapTest {

  private static SpanLink link(int trace, int span, int parent, String service, boolean error) {
    return new SpanLink(traceId(trace), spanId(span), parent == 0 ? null : spanId(parent), service,
      error);
  }

  @Test
  public void testEdgesAndCounts() {
    List<SpanLink> links = new ArrayList<>();
    links.add(link(1, 1, 0, "client", false));
    links.add(link(1, 2, 1, "server", true));
    links.add(link(1, 3, 2, "server", false));
    links.add(link(1, 4, 9, "lost", false));
    links.add(link(2, 1, 0, "client", false));
    links.add(link(2, 2, 1, "server", false));
    links.add(link(2, 3, 1, null, false));
    // A parent id of another trace does not link.
    links.add(link(3, 5, 1, "other", false));
    ServiceMap map = ServiceMap.build(links, 10);
    assertFalse(map.isTruncated());
    List<ServiceMap.Service> services = map.services();
    assertEquals(5, services.size());
    assertEquals("", services.get(0).name);
    assertEquals("server", services.get(4).name);
    assertEquals(3, services.get(4).spans);
    assertEquals(1, services.get(4).errors);
    List<ServiceMap.Edge> edges = map.edges();
    assertEquals(2, edges.size());
    assertEquals("client", edges.get(0).from);
    assertEquals("server", edges.get(0).to);
    assertEquals(2, edges.get(0).calls);
    assertEquals(1, edges.get(0).errors);
    assertEquals("", edges.get(1).to);
    assertEquals(1, edges.get(1).calls);
  }

  @Test
  public void testEdgeCap() {
    List<SpanLink> links = new ArrayList<>();
    links.add(link(1, 1, 0, "a", false));
    links.add(link(1, 2, 1, "b", false));
    links.add(link(1, 3, 1, "c", false));
    links.add(link(1, 4, 1, "b", false));
    ServiceMap map = ServiceMap.build(links, 1);
    assertTrue(map.isTruncated());
    assertEquals(1, map.edges().size());
    assertEquals(2, map.edges().get(0).calls);
    assertEquals(3, map.services().size());
  }
}
