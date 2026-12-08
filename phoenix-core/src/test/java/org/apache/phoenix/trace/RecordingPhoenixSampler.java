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
package org.apache.phoenix.trace;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import io.opentelemetry.sdk.trace.samplers.SamplingResult;
import java.util.ArrayList;
import java.util.List;

/**
 * A test sampler that acts like the planned {@code phoenix} sampler at a baseline ratio of 0.0.
 * <p>
 * A span with a valid parent follows the decision of the parent. A root span is sampled only when
 * it asks for a trace and the trace id passes the requested ratio. The sampler also keeps the name
 * and the attributes of every root that it sees. A test can thus check what the sampler saw before
 * the span started.
 */
public final class RecordingPhoenixSampler implements Sampler {

  /** The name and the initial attributes of one root span, as the sampler saw them. */
  public static final class RootRequest {
    private final String name;
    private final SpanKind kind;
    private final Attributes attributes;

    RootRequest(String name, SpanKind kind, Attributes attributes) {
      this.name = name;
      this.kind = kind;
      this.attributes = attributes;
    }

    public String getName() {
      return name;
    }

    public SpanKind getKind() {
      return kind;
    }

    public Attributes getAttributes() {
      return attributes;
    }
  }

  private final List<RootRequest> roots = new ArrayList<>();

  @Override
  public SamplingResult shouldSample(Context parentContext, String traceId, String name,
    SpanKind spanKind, Attributes attributes, List<LinkData> parentLinks) {
    SpanContext parent = Span.fromContext(parentContext).getSpanContext();
    if (parent.isValid()) {
      return parent.isSampled() ? SamplingResult.recordAndSample() : SamplingResult.drop();
    }
    synchronized (roots) {
      roots.add(new RootRequest(name, spanKind, attributes));
    }
    if (!Boolean.TRUE.equals(attributes.get(PhoenixTracing.TRACE_REQUESTED))) {
      return SamplingResult.drop();
    }
    Double ratio = attributes.get(PhoenixTracing.TRACE_RATIO);
    if (ratio == null) {
      return SamplingResult.drop();
    }
    return Sampler.traceIdRatioBased(ratio).shouldSample(parentContext, traceId, name, spanKind,
      attributes, parentLinks);
  }

  @Override
  public String getDescription() {
    return "RecordingPhoenixSampler";
  }

  /** Returns the roots seen so far, in order. */
  public List<RootRequest> getRoots() {
    synchronized (roots) {
      return new ArrayList<>(roots);
    }
  }

  /** Returns the roots with the given name seen so far, in order. */
  public List<RootRequest> getRoots(String name) {
    List<RootRequest> result = new ArrayList<>();
    for (RootRequest root : getRoots()) {
      if (root.getName().equals(name)) {
        result.add(root);
      }
    }
    return result;
  }

  /** Forget the roots seen so far. */
  public void reset() {
    synchronized (roots) {
      roots.clear();
    }
  }
}
