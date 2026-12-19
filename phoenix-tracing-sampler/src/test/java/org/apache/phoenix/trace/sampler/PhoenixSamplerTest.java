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
package org.apache.phoenix.trace.sampler;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.IdGenerator;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import io.opentelemetry.sdk.trace.samplers.SamplingDecision;
import io.opentelemetry.sdk.trace.samplers.SamplingResult;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

/**
 * Tests the decisions of {@link PhoenixSampler}. The ratio tests compare each decision with the
 * decision of the SDK ratio sampler for many random trace ids.
 */
public class PhoenixSamplerTest {

  private static final int TRACE_COUNT = 5000;
  private static final String NAME = "test.span";
  private static final List<LinkData> NO_LINKS = Collections.emptyList();
  private static final IdGenerator IDS = IdGenerator.random();

  private static List<String> traceIds() {
    List<String> ids = new ArrayList<>(TRACE_COUNT);
    for (int i = 0; i < TRACE_COUNT; i++) {
      ids.add(IDS.generateTraceId());
    }
    return ids;
  }

  private static Attributes requested(double ratio) {
    return Attributes.builder().put(PhoenixSampler.TRACE_REQUESTED, true)
      .put(PhoenixSampler.TRACE_RATIO, ratio).build();
  }

  private static SamplingDecision decide(Sampler sampler, Context parent, String traceId,
    Attributes attributes) {
    return sampler.shouldSample(parent, traceId, NAME, SpanKind.CLIENT, attributes, NO_LINKS)
      .getDecision();
  }

  private static SamplingDecision decideRoot(Sampler sampler, String traceId,
    Attributes attributes) {
    return decide(sampler, Context.root(), traceId, attributes);
  }

  /**
   * Checks that the sampler gives each root the same decision as the SDK ratio sampler at the
   * expected ratio. Returns the number of sampled roots.
   */
  private static int assertSameAsRatio(Sampler sampler, Attributes attributes,
    double expectedRatio) {
    Sampler reference = Sampler.traceIdRatioBased(expectedRatio);
    int sampled = 0;
    for (String traceId : traceIds()) {
      SamplingDecision expected = decideRoot(reference, traceId, Attributes.empty());
      SamplingDecision actual = decideRoot(sampler, traceId, attributes);
      assertEquals("Decision for trace " + traceId, expected, actual);
      if (actual == SamplingDecision.RECORD_AND_SAMPLE) {
        sampled++;
      }
    }
    return sampled;
  }

  private static void assertAllDropped(Sampler sampler, Attributes attributes) {
    assertEquals(0, assertSameAsRatio(sampler, attributes, 0.0));
  }

  private static void assertAllSampled(Sampler sampler, Attributes attributes) {
    assertEquals(TRACE_COUNT, assertSameAsRatio(sampler, attributes, 1.0));
  }

  private static Context parent(boolean sampled, boolean remote) {
    String traceId = IDS.generateTraceId();
    String spanId = IDS.generateSpanId();
    TraceFlags flags = sampled ? TraceFlags.getSampled() : TraceFlags.getDefault();
    SpanContext context = remote
      ? SpanContext.createFromRemoteParent(traceId, spanId, flags, TraceState.getDefault())
      : SpanContext.create(traceId, spanId, flags, TraceState.getDefault());
    return Context.root().with(Span.wrap(context));
  }

  @Test
  public void testRequestedRootAtRatioZeroDrops() {
    assertAllDropped(PhoenixSampler.create(0.0), requested(0.0));
    // A requested ratio of 0.0 also overrides a baseline of 1.0.
    assertAllDropped(PhoenixSampler.create(1.0), requested(0.0));
  }

  @Test
  public void testRequestedRootAtRatioOneSamples() {
    assertAllSampled(PhoenixSampler.create(0.0), requested(1.0));
    assertAllSampled(PhoenixSampler.create(0.5), requested(1.0));
  }

  @Test
  public void testRequestedRootAtIntermediateRatios() {
    PhoenixSampler sampler = PhoenixSampler.create(0.0);
    for (double ratio : new double[] { 0.0001, 0.01, 0.1, 0.25, 0.5, 0.75, 0.9, 0.999 }) {
      int sampled = assertSameAsRatio(sampler, requested(ratio), ratio);
      double share = (double) sampled / TRACE_COUNT;
      assertTrue("Share " + share + " for ratio " + ratio, Math.abs(share - ratio) < 0.05);
    }
  }

  @Test
  public void testRequestedRatiosThatAlternate() {
    // When roots alternate between two ratios, each root must get the decision for its own ratio.
    PhoenixSampler sampler = PhoenixSampler.create(0.0);
    Sampler low = Sampler.traceIdRatioBased(0.2);
    Sampler high = Sampler.traceIdRatioBased(0.7);
    for (String traceId : traceIds()) {
      assertEquals(decideRoot(low, traceId, Attributes.empty()),
        decideRoot(sampler, traceId, requested(0.2)));
      assertEquals(decideRoot(high, traceId, Attributes.empty()),
        decideRoot(sampler, traceId, requested(0.7)));
    }
  }

  @Test
  public void testRequestedRatiosThatAlternateReuseSamplers() {
    // When roots alternate between two ratios, the cache must keep and reuse both ratio samplers.
    PhoenixSampler sampler = PhoenixSampler.create(0.0);
    Sampler first = sampler.requestedSampler(0.1);
    Sampler second = sampler.requestedSampler(0.01);
    for (int i = 0; i < 10; i++) {
      assertSame(first, sampler.requestedSampler(0.1));
      assertSame(second, sampler.requestedSampler(0.01));
    }
  }

  @Test
  public void testRequestedRatioEqualToBaseline() {
    assertSameAsRatio(PhoenixSampler.create(0.3), requested(0.3), 0.3);
  }

  @Test
  public void testRequestedRootWithoutRatioSamples() {
    Attributes attributes = Attributes.of(PhoenixSampler.TRACE_REQUESTED, true);
    assertAllSampled(PhoenixSampler.create(0.0), attributes);
    assertAllSampled(PhoenixSampler.create(0.5), attributes);
  }

  @Test
  public void testInvalidRequestedRatioFallsToBaseline() {
    for (double ratio : new double[] { Double.NaN, -0.5, -Double.MIN_VALUE, 1.5,
      Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY }) {
      assertAllDropped(PhoenixSampler.create(0.0), requested(ratio));
      assertAllSampled(PhoenixSampler.create(1.0), requested(ratio));
      assertSameAsRatio(PhoenixSampler.create(0.5), requested(ratio), 0.5);
    }
  }

  @Test
  public void testRootNotRequestedUsesBaseline() {
    Attributes notRequested = Attributes.builder().put(PhoenixSampler.TRACE_REQUESTED, false)
      .put(PhoenixSampler.TRACE_RATIO, 1.0).build();
    Attributes ratioOnly = Attributes.of(PhoenixSampler.TRACE_RATIO, 1.0);
    for (Attributes attributes : new Attributes[] { Attributes.empty(), notRequested, ratioOnly }) {
      assertAllDropped(PhoenixSampler.create(0.0), attributes);
      assertAllSampled(PhoenixSampler.create(1.0), attributes);
      int sampled = assertSameAsRatio(PhoenixSampler.create(0.5), attributes, 0.5);
      assertTrue("Sampled " + sampled, sampled > 0 && sampled < TRACE_COUNT);
    }
  }

  @Test
  public void testSampledParentSamplesChild() {
    for (double baseline : new double[] { 0.0, 0.5, 1.0 }) {
      PhoenixSampler sampler = PhoenixSampler.create(baseline);
      for (boolean remote : new boolean[] { false, true }) {
        for (Attributes attributes : new Attributes[] { Attributes.empty(), requested(0.0),
          Attributes.of(PhoenixSampler.TRACE_REQUESTED, false) }) {
          for (int i = 0; i < 100; i++) {
            assertEquals(SamplingDecision.RECORD_AND_SAMPLE,
              decide(sampler, parent(true, remote), IDS.generateTraceId(), attributes));
          }
        }
      }
    }
  }

  @Test
  public void testParentNotSampledDropsChild() {
    for (double baseline : new double[] { 0.0, 0.5, 1.0 }) {
      PhoenixSampler sampler = PhoenixSampler.create(baseline);
      for (boolean remote : new boolean[] { false, true }) {
        for (Attributes attributes : new Attributes[] { Attributes.empty(), requested(1.0),
          Attributes.of(PhoenixSampler.TRACE_REQUESTED, true) }) {
          for (int i = 0; i < 100; i++) {
            assertEquals(SamplingDecision.DROP,
              decide(sampler, parent(false, remote), IDS.generateTraceId(), attributes));
          }
        }
      }
    }
  }

  @Test
  public void testParentDecisionsUseSharedResults() {
    PhoenixSampler sampler = PhoenixSampler.create(0.0);
    SamplingResult sampled = sampler.shouldSample(parent(true, false), IDS.generateTraceId(), NAME,
      SpanKind.INTERNAL, Attributes.empty(), NO_LINKS);
    SamplingResult dropped = sampler.shouldSample(parent(false, true), IDS.generateTraceId(), NAME,
      SpanKind.INTERNAL, Attributes.empty(), NO_LINKS);
    assertSame(SamplingResult.recordAndSample(), sampled);
    assertSame(SamplingResult.drop(), dropped);
  }

  @Test
  public void testDescription() {
    assertEquals("PhoenixSampler{baseline=0.000000}", PhoenixSampler.create(0.0).getDescription());
    assertEquals("PhoenixSampler{baseline=0.500000}", PhoenixSampler.create(0.5).getDescription());
    assertEquals("PhoenixSampler{baseline=1.000000}", PhoenixSampler.create(1.0).toString());
    assertEquals(0.25, PhoenixSampler.create(0.25).getBaseline(), 0.0);
  }

  @Test
  public void testInvalidBaselineFails() {
    for (double ratio : new double[] { Double.NaN, -0.1, 1.1, Double.POSITIVE_INFINITY }) {
      try {
        PhoenixSampler.create(ratio);
        fail("Expected a failure for baseline " + ratio);
      } catch (IllegalArgumentException expected) {
        // expected
      }
    }
  }

  @Test
  public void testAttributeKeys() {
    assertEquals("phoenix.trace.requested", PhoenixSampler.TRACE_REQUESTED.getKey());
    assertEquals("phoenix.trace.ratio", PhoenixSampler.TRACE_RATIO.getKey());
  }
}
