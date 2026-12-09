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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.apache.phoenix.traceserver.api.TraceStore.SpanLink;

/**
 * The service dependency map of a sample of traces. An edge goes from the service of a parent span
 * to the service of a child span when the two services differ. Each edge counts the calls and the
 * child spans with an error status. A span without a service name counts under the empty name.
 */
final class ServiceMap {

  /** The counts of one service. */
  static final class Service {
    final String name;
    long spans;
    long errors;

    Service(String name) {
      this.name = name;
    }
  }

  /** The counts of one directed edge. */
  static final class Edge {
    final String from;
    final String to;
    long calls;
    long errors;

    Edge(String from, String to) {
      this.from = from;
      this.to = to;
    }
  }

  private final Map<String, Service> services = new TreeMap<>();
  private final Map<List<String>, Edge> edges = new HashMap<>();
  private boolean truncated;

  /**
   * Builds the map from span links.
   * @param maxEdges the maximum number of distinct edges. Later new edges are not counted.
   */
  static ServiceMap build(List<SpanLink> links, int maxEdges) {
    ServiceMap map = new ServiceMap();
    Map<ByteBuffer, Map<ByteBuffer, SpanLink>> traces = new HashMap<>();
    for (SpanLink l : links) {
      traces.computeIfAbsent(ByteBuffer.wrap(l.traceId), k -> new HashMap<>())
        .put(ByteBuffer.wrap(l.spanId), l);
    }
    for (SpanLink l : links) {
      String service = name(l.service);
      Service s = map.services.computeIfAbsent(service, Service::new);
      s.spans++;
      if (l.error) {
        s.errors++;
      }
      if (l.parentId == null) {
        continue;
      }
      SpanLink parent = traces.get(ByteBuffer.wrap(l.traceId)).get(ByteBuffer.wrap(l.parentId));
      if (parent == null || name(parent.service).equals(service)) {
        continue;
      }
      List<String> key = Arrays.asList(name(parent.service), service);
      Edge e = map.edges.get(key);
      if (e == null) {
        if (map.edges.size() >= maxEdges) {
          map.truncated = true;
          continue;
        }
        e = new Edge(key.get(0), key.get(1));
        map.edges.put(key, e);
      }
      e.calls++;
      if (l.error) {
        e.errors++;
      }
    }
    return map;
  }

  private static String name(String service) {
    return service == null ? "" : service;
  }

  /** Returns the services in name order. */
  List<Service> services() {
    return new ArrayList<>(services.values());
  }

  /** Returns the edges, most calls first. */
  List<Edge> edges() {
    List<Edge> result = new ArrayList<>(edges.values());
    result.sort(Comparator.comparingLong((Edge e) -> e.calls).reversed().thenComparing(e -> e.from)
      .thenComparing(e -> e.to));
    return result;
  }

  /** Returns true if the edge cap cut the map. */
  boolean isTruncated() {
    return truncated;
  }
}
