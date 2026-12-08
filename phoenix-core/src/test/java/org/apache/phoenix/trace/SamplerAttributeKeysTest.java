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

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.AttributeType;
import org.apache.phoenix.trace.sampler.PhoenixSampler;
import org.junit.Test;

/**
 * The client and the {@code phoenix} sampler each keep a copy of the sampling attribute keys,
 * because the sampler has no Phoenix dependency. These tests make sure that the two copies agree.
 */
public class SamplerAttributeKeysTest {

  private static void assertSameKey(AttributeKey<?> client, AttributeKey<?> sampler) {
    assertEquals(sampler.getKey(), client.getKey());
    assertEquals(sampler.getType(), client.getType());
    assertEquals(sampler, client);
  }

  @Test
  public void testTraceRequestedKeyMatchesSampler() {
    assertSameKey(PhoenixTracing.TRACE_REQUESTED, PhoenixSampler.TRACE_REQUESTED);
    assertEquals(AttributeType.BOOLEAN, PhoenixTracing.TRACE_REQUESTED.getType());
  }

  @Test
  public void testTraceRatioKeyMatchesSampler() {
    assertSameKey(PhoenixTracing.TRACE_RATIO, PhoenixSampler.TRACE_RATIO);
    assertEquals(AttributeType.DOUBLE, PhoenixTracing.TRACE_RATIO.getType());
  }
}
