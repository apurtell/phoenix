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
package org.apache.phoenix.traceserver.ingest;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.apache.hadoop.conf.Configuration;
import org.apache.phoenix.traceserver.TraceServerConfig;
import org.apache.phoenix.traceserver.model.ManualClock;
import org.junit.Test;

/** Reads the ingest limits, the attribute policy and the rate limit from the configuration. */
public class IngestConfigurationTest {

  @Test
  public void testDefaultLimits() {
    IngestLimits limits = IngestLimits.fromConfiguration(new Configuration(false));
    assertEquals(TraceServerConfig.DEFAULT_INGEST_MAX_REQUEST_BYTES, limits.getMaxRequestBytes());
    assertEquals(TraceServerConfig.DEFAULT_INGEST_MAX_DECOMPRESSED_BYTES,
      limits.getMaxDecompressedBytes());
    assertEquals(TraceServerConfig.DEFAULT_INGEST_MAX_SPANS_PER_REQUEST,
      limits.getMaxSpansPerRequest());
    assertEquals(TraceServerConfig.DEFAULT_INGEST_MAX_ATTRIBUTES_PER_SPAN,
      limits.getMaxAttributesPerSpan());
    assertEquals(TraceServerConfig.DEFAULT_INGEST_MAX_ATTRIBUTE_KEY_LENGTH,
      limits.getMaxAttributeKeyLength());
    assertEquals(TraceServerConfig.DEFAULT_INGEST_MAX_ATTRIBUTE_VALUE_BYTES,
      limits.getMaxAttributeValueBytes());
    assertEquals(TraceServerConfig.DEFAULT_INGEST_MAX_EVENTS_PER_SPAN,
      limits.getMaxEventsPerSpan());
  }

  @Test
  public void testConfiguredLimits() {
    Configuration conf = new Configuration(false);
    conf.set(TraceServerConfig.INGEST_MAX_REQUEST_BYTES_KEY, "10");
    conf.set(TraceServerConfig.INGEST_MAX_DECOMPRESSED_BYTES_KEY, "20");
    conf.set(TraceServerConfig.INGEST_MAX_SPANS_PER_REQUEST_KEY, "30");
    conf.set(TraceServerConfig.INGEST_MAX_ATTRIBUTES_PER_SPAN_KEY, "40");
    conf.set(TraceServerConfig.INGEST_MAX_ATTRIBUTE_KEY_LENGTH_KEY, "50");
    conf.set(TraceServerConfig.INGEST_MAX_ATTRIBUTE_VALUE_BYTES_KEY, "60");
    conf.set(TraceServerConfig.INGEST_MAX_EVENTS_PER_SPAN_KEY, "70");
    IngestLimits limits = IngestLimits.fromConfiguration(conf);
    assertEquals(10, limits.getMaxRequestBytes());
    assertEquals(20, limits.getMaxDecompressedBytes());
    assertEquals(30, limits.getMaxSpansPerRequest());
    assertEquals(40, limits.getMaxAttributesPerSpan());
    assertEquals(50, limits.getMaxAttributeKeyLength());
    assertEquals(60, limits.getMaxAttributeValueBytes());
    assertEquals(70, limits.getMaxEventsPerSpan());

    conf.set(TraceServerConfig.INGEST_MAX_EVENTS_PER_SPAN_KEY, "0");
    try {
      IngestLimits.fromConfiguration(conf);
      fail("A limit must be positive");
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage().contains(TraceServerConfig.INGEST_MAX_EVENTS_PER_SPAN_KEY));
    }
  }

  @Test
  public void testAttributePolicyFromConfiguration() {
    Configuration conf = new Configuration(false);
    AttributePolicy none = AttributePolicy.fromConfiguration(conf);
    assertFalse(none.isDropped("db.query.text"));
    assertFalse(none.isRedacted("db.query.text"));

    conf.set(TraceServerConfig.ATTRIBUTES_DROP_KEY, "db\\.query\\..*, secret");
    conf.set(TraceServerConfig.ATTRIBUTES_REDACT_KEY, "phoenix\\.user");
    AttributePolicy policy = AttributePolicy.fromConfiguration(conf);
    assertTrue(policy.isDropped("db.query.text"));
    assertTrue(policy.isDropped("secret"));
    assertFalse(policy.isDropped("secret.key"));
    assertTrue(policy.isRedacted("phoenix.user"));
    assertFalse(policy.isRedacted("phoenix.tenant.id"));

    conf.set(TraceServerConfig.ATTRIBUTES_REDACT_KEY, "(");
    try {
      AttributePolicy.fromConfiguration(conf);
      fail("A pattern must compile");
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage().contains(TraceServerConfig.ATTRIBUTES_REDACT_KEY));
    }
  }

  @Test
  public void testRateLimiterFromConfiguration() {
    ManualClock clock = new ManualClock(1000L);
    Configuration conf = new Configuration(false);
    conf.set(TraceServerConfig.INGEST_RATE_SPANS_PER_SECOND_KEY, "1");
    conf.set(TraceServerConfig.INGEST_RATE_BURST_SPANS_KEY, "3");
    IngestRateLimiter limiter = IngestRateLimiter.fromConfiguration(conf, clock);
    assertEquals(0, limiter.tryAcquire("a", 3));
    assertEquals(1, limiter.tryAcquire("a", 1));

    conf.set(TraceServerConfig.INGEST_RATE_BURST_SPANS_KEY, "-1");
    try {
      IngestRateLimiter.fromConfiguration(conf, clock);
      fail("The burst must be positive");
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage().contains(TraceServerConfig.INGEST_RATE_BURST_SPANS_KEY));
    }
  }
}
