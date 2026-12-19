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

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import io.opentelemetry.sdk.trace.samplers.SamplingResult;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * The {@code phoenix} sampler. It lets the Phoenix client decide which traces to sample.
 * <p>
 * A span with a valid parent, local or remote, follows the sampled flag of the parent. A root span
 * can set {@link #TRACE_REQUESTED} to true. Then the sampler applies the ratio test with the ratio
 * in {@link #TRACE_RATIO}. When the span has no ratio, the sampler uses 1.0. When the ratio is NaN
 * or is outside [0, 1], the sampler handles the root as not requested. All other root spans get the
 * ratio test with the baseline ratio.
 * <p>
 * The sampler uses the ratio test of the SDK. Thus a trace id gets the same decision as with the
 * built-in {@code traceidratio} sampler at the same ratio.
 * <p>
 * The sampler reads only span attributes. It has no dependency on Phoenix, so it keeps its own copy
 * of the attribute keys. It uses only the SDK API that older SDK releases also have. Thus a client
 * can load an older agent or SDK, for example from an HBase installation or the host application.
 */
public final class PhoenixSampler implements Sampler {

  /** True when the client requests the trace. The sampler reads this key only on root spans. */
  public static final AttributeKey<Boolean> TRACE_REQUESTED =
    AttributeKey.booleanKey("phoenix.trace.requested");

  /** The ratio, from 0.0 to 1.0, that the sampler applies to a requested root span. */
  public static final AttributeKey<Double> TRACE_RATIO =
    AttributeKey.doubleKey("phoenix.trace.ratio");

  private static final double FULL_RATIO = 1.0d;

  /**
   * The number of slots in the ratio cache. It must be a power of two, because a bit mask selects
   * the slot.
   */
  private static final int CACHE_SLOTS = 8;

  /** A ratio sampler and its ratio. The fields are final, so threads can safely share an entry. */
  private static final class RatioSampler {
    private final double ratio;
    private final Sampler sampler;

    RatioSampler(double ratio) {
      this.ratio = ratio;
      this.sampler = Sampler.traceIdRatioBased(ratio);
    }
  }

  private final double baseline;
  private final Sampler baselineSampler;
  private final Sampler fullSampler;
  private final String description;

  /**
   * A small cache of ratio samplers for recent requested ratios other than 1.0 and the baseline.
   * Different connections can request different ratios, so the cache has more than one entry. The
   * cache size is fixed, because a client can request any ratio. A new ratio replaces the entry in
   * its slot, so a collision costs only a new ratio sampler.
   */
  private final AtomicReferenceArray<RatioSampler> ratioCache =
    new AtomicReferenceArray<>(CACHE_SLOTS);

  private PhoenixSampler(double baseline) {
    this.baseline = baseline;
    this.baselineSampler = Sampler.traceIdRatioBased(baseline);
    this.fullSampler = Double.compare(baseline, FULL_RATIO) == 0
      ? baselineSampler
      : Sampler.traceIdRatioBased(FULL_RATIO);
    this.description = String.format(Locale.ROOT, "PhoenixSampler{baseline=%.6f}", baseline);
  }

  /**
   * Makes a sampler with the given baseline ratio.
   * @param baselineRatio the ratio for root spans that the client does not request
   * @return the new sampler
   * @throws IllegalArgumentException if the ratio is NaN or is outside [0, 1]
   */
  public static PhoenixSampler create(double baselineRatio) {
    if (!isValidRatio(baselineRatio)) {
      throw new IllegalArgumentException("ratio must be in range [0.0, 1.0]: " + baselineRatio);
    }
    return new PhoenixSampler(baselineRatio);
  }

  /** Returns true when the ratio is in [0, 1]. NaN is not valid. */
  static boolean isValidRatio(double ratio) {
    return ratio >= 0.0d && ratio <= 1.0d;
  }

  /** Returns the baseline ratio. */
  public double getBaseline() {
    return baseline;
  }

  @Override
  public SamplingResult shouldSample(Context parentContext, String traceId, String name,
    SpanKind spanKind, Attributes attributes, List<LinkData> parentLinks) {
    SpanContext parent = Span.fromContext(parentContext).getSpanContext();
    if (parent.isValid()) {
      return parent.isSampled() ? SamplingResult.recordAndSample() : SamplingResult.drop();
    }
    return rootSampler(attributes).shouldSample(parentContext, traceId, name, spanKind, attributes,
      parentLinks);
  }

  /** Selects the ratio sampler for a root span from the attributes of the span. */
  private Sampler rootSampler(Attributes attributes) {
    if (!Boolean.TRUE.equals(attributes.get(TRACE_REQUESTED))) {
      return baselineSampler;
    }
    Double requested = attributes.get(TRACE_RATIO);
    if (requested == null) {
      return fullSampler;
    }
    double ratio = requested.doubleValue();
    if (!isValidRatio(ratio)) {
      return baselineSampler;
    }
    if (Double.compare(ratio, FULL_RATIO) == 0) {
      return fullSampler;
    }
    if (Double.compare(ratio, baseline) == 0) {
      return baselineSampler;
    }
    return requestedSampler(ratio);
  }

  /** Returns the ratio sampler for a requested ratio. On a cache miss, it makes and keeps one. */
  Sampler requestedSampler(double ratio) {
    int slot = slotOf(ratio);
    RatioSampler entry = ratioCache.get(slot);
    if (entry == null || Double.compare(entry.ratio, ratio) != 0) {
      entry = new RatioSampler(ratio);
      ratioCache.set(slot, entry);
    }
    return entry.sampler;
  }

  /**
   * Returns the cache slot of the ratio. It mixes the bits, so near ratios go to different slots.
   */
  private static int slotOf(double ratio) {
    long bits = Double.doubleToLongBits(ratio);
    int hash = (int) (bits ^ (bits >>> 32));
    hash ^= hash >>> 16;
    hash *= 0x85ebca6b;
    hash ^= hash >>> 13;
    return hash & (CACHE_SLOTS - 1);
  }

  @Override
  public String getDescription() {
    return description;
  }

  @Override
  public String toString() {
    return getDescription();
  }
}
