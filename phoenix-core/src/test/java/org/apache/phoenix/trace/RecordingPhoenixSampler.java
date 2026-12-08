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
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import io.opentelemetry.sdk.trace.samplers.SamplingResult;
import java.util.ArrayList;
import java.util.List;
import org.apache.phoenix.trace.sampler.PhoenixSampler;

/**
 * A test sampler that keeps the name and the attributes of every root span that it sees. Thus a
 * test can examine the attributes that a root span has when it starts.
 * <p>
 * The real {@code phoenix} sampler at a baseline ratio of 0.0 makes all decisions. Thus tests get
 * the same decisions as a client with the default sampler configuration.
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
  private final PhoenixSampler delegate = PhoenixSampler.create(0.0);

  @Override
  public SamplingResult shouldSample(Context parentContext, String traceId, String name,
    SpanKind spanKind, Attributes attributes, List<LinkData> parentLinks) {
    if (!Span.fromContext(parentContext).getSpanContext().isValid()) {
      synchronized (roots) {
        roots.add(new RootRequest(name, spanKind, attributes));
      }
    }
    return delegate.shouldSample(parentContext, traceId, name, spanKind, attributes, parentLinks);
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
