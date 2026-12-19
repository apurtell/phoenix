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

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.util.ArrayList;
import java.util.List;

/**
 * An OpenTelemetry SDK for tests. It exports finished spans to memory and samples with a
 * {@link RecordingPhoenixSampler}.
 * <p>
 * The SDK is global for the whole JVM, and test forks run many test classes. A test installs the
 * SDK before it starts a cluster or a driver, and closes it when it is done. Both steps reset the
 * global instance.
 */
public final class InMemoryTracingSdk implements AutoCloseable {

  private final InMemorySpanExporter exporter = InMemorySpanExporter.create();
  private final RecordingPhoenixSampler sampler = new RecordingPhoenixSampler();
  private final SdkTracerProvider tracerProvider;

  private InMemoryTracingSdk() {
    tracerProvider = SdkTracerProvider.builder().setSampler(sampler)
      .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();
  }

  /** Make the SDK and install it as the global instance. */
  public static InMemoryTracingSdk install() {
    GlobalOpenTelemetry.resetForTest();
    InMemoryTracingSdk sdk = new InMemoryTracingSdk();
    GlobalOpenTelemetry.set(OpenTelemetrySdk.builder().setTracerProvider(sdk.tracerProvider)
      .setPropagators(ContextPropagators.create(W3CTraceContextPropagator.getInstance())).build());
    return sdk;
  }

  public RecordingPhoenixSampler getSampler() {
    return sampler;
  }

  /** Returns the spans that ended so far. */
  public List<SpanData> getFinishedSpans() {
    return exporter.getFinishedSpanItems();
  }

  /** Returns the ended spans with the given name, in order of their end. */
  public List<SpanData> getFinishedSpans(String name) {
    List<SpanData> result = new ArrayList<>();
    for (SpanData span : getFinishedSpans()) {
      if (span.getName().equals(name)) {
        result.add(span);
      }
    }
    return result;
  }

  /** Returns the ended spans of the given trace. */
  public List<SpanData> getTrace(String traceId) {
    List<SpanData> result = new ArrayList<>();
    for (SpanData span : getFinishedSpans()) {
      if (span.getTraceId().equals(traceId)) {
        result.add(span);
      }
    }
    return result;
  }

  /** Forget the spans and the roots seen so far. */
  public void reset() {
    exporter.reset();
    sampler.reset();
  }

  /** Shut down the SDK and remove it as the global instance. */
  @Override
  public void close() {
    try {
      tracerProvider.close();
    } finally {
      GlobalOpenTelemetry.resetForTest();
    }
  }
}
