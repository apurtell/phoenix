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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.sql.SQLException;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Tests the root span helpers of {@link PhoenixTracing} against an in-memory SDK.
 */
public class PhoenixTracingTest {

  private static final String ROOT = "test.root";

  private InMemoryTracingSdk sdk;

  @Before
  public void setUp() {
    sdk = InMemoryTracingSdk.install();
  }

  @After
  public void tearDown() {
    sdk.close();
  }

  private static Attributes requestedAttributes() {
    return Attributes.builder().put(PhoenixTracing.TRACE_REQUESTED, true)
      .put(PhoenixTracing.TRACE_RATIO, 1.0).put(PhoenixTracing.TRACE_SESSION_ID, 42L)
      .put(PhoenixTracing.PHOENIX_USER, "alice").put(PhoenixTracing.TENANT_ID, "t1")
      .put(AttributeKey.stringKey(PhoenixTracing.ANNOTATION_ATTRIBUTE_PREFIX + "app"), "billing")
      .build();
  }

  /** Start a sampled span that stands for the span of an instrumented application. */
  private static Span startApplicationSpan(boolean requested) {
    return PhoenixTracing.getTracer().spanBuilder("app.request").setNoParent()
      .setAttribute(PhoenixTracing.TRACE_REQUESTED, requested)
      .setAttribute(PhoenixTracing.TRACE_RATIO, 1.0).startSpan();
  }

  private SpanData onlyFinishedSpan(String name) {
    List<SpanData> spans = sdk.getFinishedSpans(name);
    assertEquals("Ended spans named " + name + ": " + spans, 1, spans.size());
    return spans.get(0);
  }

  @Test
  public void testStartRootSpanSamplerSeesAllAttributes() {
    Attributes attributes = requestedAttributes();
    Span span = PhoenixTracing.startRootSpan(ROOT, attributes);
    span.end();

    List<RecordingPhoenixSampler.RootRequest> roots = sdk.getSampler().getRoots(ROOT);
    assertEquals(1, roots.size());
    assertEquals(SpanKind.CLIENT, roots.get(0).getKind());
    assertEquals(attributes.asMap(), roots.get(0).getAttributes().asMap());

    SpanData data = onlyFinishedSpan(ROOT);
    assertEquals(SpanKind.CLIENT, data.getKind());
    assertFalse(data.getParentSpanContext().isValid());
    assertEquals(attributes.asMap(), data.getAttributes().asMap());
  }

  @Test
  public void testStartRootSpanWithoutRequestIsNotSampled() {
    Span span = PhoenixTracing.startRootSpan(ROOT, Attributes.builder()
      .put(PhoenixTracing.TRACE_REQUESTED, false).put(PhoenixTracing.TRACE_RATIO, 1.0).build());
    assertFalse(span.isRecording());
    span.end();
    assertEquals(1, sdk.getSampler().getRoots(ROOT).size());
    assertTrue(sdk.getFinishedSpans().isEmpty());
  }

  @Test
  public void testStartRootSpanWithoutAmbientSpanIsRoot() {
    Span first = PhoenixTracing.startRootSpan(ROOT, requestedAttributes());
    first.end();
    Span second = PhoenixTracing.startRootSpan(ROOT, requestedAttributes());
    second.end();

    List<SpanData> spans = sdk.getFinishedSpans(ROOT);
    assertEquals(2, spans.size());
    for (SpanData span : spans) {
      assertFalse(span.getParentSpanContext().isValid());
    }
    assertNotEquals(spans.get(0).getTraceId(), spans.get(1).getTraceId());
  }

  @Test
  public void testStartRootSpanIsChildOfValidAmbientSpan() {
    Span parent = startApplicationSpan(true);
    assertTrue(parent.isRecording());
    try (Scope ignored = parent.makeCurrent()) {
      // The child asks for no trace, but it follows its sampled parent.
      Span child = PhoenixTracing.startRootSpan(ROOT, Attributes.empty());
      assertTrue(child.isRecording());
      child.end();
    } finally {
      parent.end();
    }

    SpanData child = onlyFinishedSpan(ROOT);
    assertEquals(parent.getSpanContext().getTraceId(), child.getTraceId());
    assertEquals(parent.getSpanContext().getSpanId(), child.getParentSpanId());
    assertEquals(SpanKind.CLIENT, child.getKind());
    // The sampler sees only the application span as a root.
    assertTrue(sdk.getSampler().getRoots(ROOT).isEmpty());
  }

  @Test
  public void testStartRootSpanFollowsDroppedAmbientSpan() {
    Span parent = startApplicationSpan(false);
    assertFalse(parent.isRecording());
    assertTrue(parent.getSpanContext().isValid());
    try (Scope ignored = parent.makeCurrent()) {
      Span child = PhoenixTracing.startRootSpan(ROOT, requestedAttributes());
      assertFalse(child.isRecording());
      assertEquals(parent.getSpanContext().getTraceId(), child.getSpanContext().getTraceId());
      child.end();
    } finally {
      parent.end();
    }
    assertTrue(sdk.getFinishedSpans().isEmpty());
  }

  @Test
  public void testStartRootSpanSupplierFailureDropsOnlyAttributes() {
    Span parent = startApplicationSpan(true);
    try (Scope ignored = parent.makeCurrent()) {
      Span child = PhoenixTracing.startRootSpan(ROOT, () -> {
        throw new IllegalStateException("attributes failed");
      });
      assertTrue(child.getSpanContext().isValid());
      child.end();
    } finally {
      parent.end();
    }
    SpanData child = onlyFinishedSpan(ROOT);
    assertTrue(child.getAttributes().isEmpty());
  }

  @Test
  public void testStartRootSpanWithoutSdkIsInvalid() {
    GlobalOpenTelemetry.resetForTest();
    Span span = PhoenixTracing.startRootSpan(ROOT, requestedAttributes());
    assertFalse(span.getSpanContext().isValid());
    assertFalse(span.isRecording());
    span.end();
  }

  @Test
  public void testStartRootSpanWithoutSdkSkipsTheSupplier() {
    GlobalOpenTelemetry.resetForTest();
    Span span = PhoenixTracing.startRootSpan(ROOT, () -> {
      throw new AssertionError("The supplier must not run without an SDK");
    });
    assertFalse(span.getSpanContext().isValid());
    span.end();
    span = PhoenixTracing.startSpanOrRoot(ROOT, () -> {
      throw new AssertionError("The supplier must not run without an SDK");
    });
    assertFalse(span.getSpanContext().isValid());
    span.end();
  }

  @Test
  public void testStartSpanOrRootIsInternalChildWhenSpanIsCurrent() {
    Span parent = startApplicationSpan(true);
    try (Scope ignored = parent.makeCurrent()) {
      Span child = PhoenixTracing.startSpanOrRoot(ROOT, () -> {
        fail("A child span does not need the root attributes");
        return Attributes.empty();
      });
      child.end();
    } finally {
      parent.end();
    }
    SpanData child = onlyFinishedSpan(ROOT);
    assertEquals(SpanKind.INTERNAL, child.getKind());
    assertEquals(parent.getSpanContext().getSpanId(), child.getParentSpanId());
  }

  @Test
  public void testStartSpanOrRootIsRootWithoutCurrentSpan() {
    Attributes attributes = requestedAttributes();
    Span span = PhoenixTracing.startSpanOrRoot(ROOT, () -> attributes);
    span.end();
    SpanData data = onlyFinishedSpan(ROOT);
    assertEquals(SpanKind.CLIENT, data.getKind());
    assertFalse(data.getParentSpanContext().isValid());
    assertEquals(attributes.asMap(), data.getAttributes().asMap());
  }

  @Test
  public void testSetErrorRecordsStatusAndException() {
    Span span = PhoenixTracing.startRootSpan(ROOT, requestedAttributes());
    PhoenixTracing.setError(span, new SQLException("boom"));
    span.end();

    SpanData data = onlyFinishedSpan(ROOT);
    assertEquals(StatusCode.ERROR, data.getStatus().getStatusCode());
    EventData exception = null;
    for (EventData event : data.getEvents()) {
      if ("exception".equals(event.getName())) {
        exception = event;
      }
    }
    assertNotNull("No exception event in " + data.getEvents(), exception);
    assertEquals(SQLException.class.getName(),
      exception.getAttributes().get(AttributeKey.stringKey("exception.type")));
    assertEquals("boom",
      exception.getAttributes().get(AttributeKey.stringKey("exception.message")));
  }
}
