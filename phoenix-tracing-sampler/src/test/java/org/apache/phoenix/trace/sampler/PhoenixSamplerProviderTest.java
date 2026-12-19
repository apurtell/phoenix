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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdk;
import io.opentelemetry.sdk.autoconfigure.spi.ConfigurationException;
import io.opentelemetry.sdk.autoconfigure.spi.internal.DefaultConfigProperties;
import io.opentelemetry.sdk.autoconfigure.spi.traces.ConfigurableSamplerProvider;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import org.junit.Test;

/**
 * Tests that SDK autoconfiguration finds the {@code phoenix} sampler, reads its baseline, and
 * builds a tracer provider whose spans follow the sampler rules.
 */
public class PhoenixSamplerProviderTest {

  private static Sampler createSampler(Map<String, String> properties) {
    return new PhoenixSamplerProvider()
      .createSampler(DefaultConfigProperties.createFromMap(properties));
  }

  private static Sampler createSampler(String arg) {
    return createSampler(Collections.singletonMap(PhoenixSamplerProvider.SAMPLER_ARG, arg));
  }

  private static double baselineOf(Sampler sampler) {
    assertTrue("Sampler " + sampler, sampler instanceof PhoenixSampler);
    return ((PhoenixSampler) sampler).getBaseline();
  }

  @Test
  public void testProviderName() {
    assertEquals("phoenix", new PhoenixSamplerProvider().getName());
  }

  @Test
  public void testCreateSamplerWithDefaultBaseline() {
    assertEquals(0.0, baselineOf(createSampler(Collections.<String, String> emptyMap())), 0.0);
  }

  @Test
  public void testCreateSamplerWithValidBaseline() {
    assertEquals(0.0, baselineOf(createSampler("0")), 0.0);
    assertEquals(0.25, baselineOf(createSampler("0.25")), 0.0);
    assertEquals(1.0, baselineOf(createSampler("1.0")), 0.0);
    assertEquals("PhoenixSampler{baseline=0.250000}", createSampler("0.25").getDescription());
  }

  @Test
  public void testCreateSamplerWithInvalidBaselineFails() {
    for (String arg : new String[] { "abc", "0.5x", "NaN", "-0.1", "1.01", "Infinity" }) {
      try {
        createSampler(arg);
        fail("Expected a configuration failure for " + arg);
      } catch (ConfigurationException expected) {
        // expected
      }
    }
  }

  @Test
  public void testServiceLoaderFindsProvider() {
    List<String> names = new ArrayList<>();
    for (ConfigurableSamplerProvider provider : ServiceLoader
      .load(ConfigurableSamplerProvider.class, PhoenixSamplerProviderTest.class.getClassLoader())) {
      if (provider instanceof PhoenixSamplerProvider) {
        names.add(provider.getName());
      }
    }
    assertEquals(Collections.singletonList("phoenix"), names);
  }

  private static Map<String, String> autoconfigureProperties(String arg) {
    // The SDK reads OTEL_* environment variables and otel.* system properties. These values
    // override them, so the test does not depend on the environment. A null arg clears the
    // baseline property.
    Map<String, String> properties = new HashMap<>();
    properties.put("otel.sdk.disabled", "false");
    properties.put("otel.traces.sampler", "phoenix");
    properties.put("otel.traces.sampler.arg", arg);
    properties.put("otel.traces.exporter", "none");
    properties.put("otel.metrics.exporter", "none");
    properties.put("otel.logs.exporter", "none");
    return properties;
  }

  private static OpenTelemetrySdk autoconfigure(final Map<String, String> properties,
    final InMemorySpanExporter exporter) {
    return AutoConfiguredOpenTelemetrySdk.builder().addPropertiesCustomizer(config -> properties)
      .addTracerProviderCustomizer(
        (builder, config) -> builder.addSpanProcessor(SimpleSpanProcessor.create(exporter)))
      .disableShutdownHook().build().getOpenTelemetrySdk();
  }

  @Test
  public void testAutoconfiguredSdkFollowsRules() {
    InMemorySpanExporter exporter = InMemorySpanExporter.create();
    OpenTelemetrySdk sdk = autoconfigure(autoconfigureProperties(null), exporter);
    try {
      assertEquals("PhoenixSampler{baseline=0.000000}",
        sdk.getSdkTracerProvider().getSampler().getDescription());
      Tracer tracer = sdk.getTracer("test");

      Span unrequested = tracer.spanBuilder("unrequested").setNoParent().startSpan();
      assertFalse(unrequested.isRecording());
      assertFalse(unrequested.getSpanContext().isSampled());
      Span unrequestedChild =
        tracer.spanBuilder("unrequested.child").setParent(Context.root().with(unrequested))
          .setAttribute(PhoenixSampler.TRACE_REQUESTED, true).startSpan();
      assertFalse(unrequestedChild.getSpanContext().isSampled());
      unrequestedChild.end();
      unrequested.end();

      Span requested = tracer.spanBuilder("requested").setNoParent()
        .setAttribute(PhoenixSampler.TRACE_REQUESTED, true)
        .setAttribute(PhoenixSampler.TRACE_RATIO, 1.0).startSpan();
      assertTrue(requested.isRecording());
      assertTrue(requested.getSpanContext().isSampled());
      try (Scope ignored = requested.makeCurrent()) {
        Span child = tracer.spanBuilder("requested.child").startSpan();
        assertTrue(child.getSpanContext().isSampled());
        assertEquals(requested.getSpanContext().getTraceId(), child.getSpanContext().getTraceId());
        child.end();
      }
      requested.end();

      Span requestedNone = tracer.spanBuilder("requested.none").setNoParent()
        .setAttribute(PhoenixSampler.TRACE_REQUESTED, true)
        .setAttribute(PhoenixSampler.TRACE_RATIO, 0.0).startSpan();
      assertFalse(requestedNone.getSpanContext().isSampled());
      requestedNone.end();

      List<String> exported = new ArrayList<>();
      for (SpanData span : exporter.getFinishedSpanItems()) {
        exported.add(span.getName());
      }
      Collections.sort(exported);
      List<String> expected = new ArrayList<>();
      expected.add("requested");
      expected.add("requested.child");
      assertEquals(expected, exported);
    } finally {
      sdk.getSdkTracerProvider().shutdown();
    }
  }

  @Test
  public void testAutoconfiguredSdkUsesBaseline() {
    InMemorySpanExporter exporter = InMemorySpanExporter.create();
    OpenTelemetrySdk sdk = autoconfigure(autoconfigureProperties("1.0"), exporter);
    try {
      Tracer tracer = sdk.getTracer("test");
      Span root = tracer.spanBuilder("baseline").setNoParent().startSpan();
      assertTrue(root.getSpanContext().isSampled());
      root.end();
      assertEquals(1, exporter.getFinishedSpanItems().size());
    } finally {
      sdk.getSdkTracerProvider().shutdown();
    }
  }

  @Test
  public void testAutoconfiguredSdkRejectsInvalidBaseline() {
    try {
      autoconfigure(autoconfigureProperties("2.0"), InMemorySpanExporter.create());
      fail("Expected a configuration failure");
    } catch (ConfigurationException expected) {
      // expected
    }
  }
}
