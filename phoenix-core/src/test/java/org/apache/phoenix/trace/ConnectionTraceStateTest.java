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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import org.apache.phoenix.query.QueryServicesOptions;
import org.junit.Test;

/**
 * Tests how {@link ConnectionTraceState} reads the tracing properties and which sampling attributes
 * it adds to a root span.
 */
public class ConnectionTraceStateTest {

  private static final double DELTA = 0.0;

  private static Attributes attributesOf(ConnectionTraceState state) {
    AttributesBuilder builder = Attributes.builder();
    state.addTo(builder);
    return builder.build();
  }

  @Test
  public void testFrequencyNeverIsNotRequested() {
    assertSame(ConnectionTraceState.NOT_REQUESTED,
      ConnectionTraceState.fromConfiguration("never", "0.5"));
    assertSame(ConnectionTraceState.NOT_REQUESTED,
      ConnectionTraceState.fromConfiguration(null, null));
    assertSame(ConnectionTraceState.NOT_REQUESTED,
      ConnectionTraceState.fromConfiguration("  ", null));
  }

  @Test
  public void testFrequencyAlwaysAsksForEveryTrace() {
    ConnectionTraceState state = ConnectionTraceState.fromConfiguration("always", "0.5");
    assertTrue(state.isRequested());
    assertEquals(1.0, state.getRatio(), DELTA);
    assertFalse(state.hasSession());
  }

  @Test
  public void testFrequencyIsCaseInsensitive() {
    assertTrue(ConnectionTraceState.fromConfiguration(" ALWAYS ", null).isRequested());
    assertEquals(0.25, ConnectionTraceState.fromConfiguration("Probability", "0.25").getRatio(),
      DELTA);
  }

  @Test
  public void testFrequencyProbabilityUsesThreshold() {
    ConnectionTraceState state = ConnectionTraceState.fromConfiguration("probability", "0.25");
    assertTrue(state.isRequested());
    assertEquals(0.25, state.getRatio(), DELTA);
    assertEquals(0.0, ConnectionTraceState.fromConfiguration("probability", "0").getRatio(), DELTA);
    assertEquals(1.0, ConnectionTraceState.fromConfiguration("probability", "1").getRatio(), DELTA);
  }

  @Test
  public void testBadThresholdUsesDefault() {
    double fallback = QueryServicesOptions.DEFAULT_TRACING_PROBABILITY_THRESHOLD;
    for (String threshold : new String[] { null, "", "abc", "1.5", "-0.1", "NaN" }) {
      ConnectionTraceState state = ConnectionTraceState.fromConfiguration("probability", threshold);
      assertTrue(state.isRequested());
      assertEquals("Threshold " + threshold, fallback, state.getRatio(), DELTA);
    }
  }

  @Test
  public void testUnknownFrequencyIsNotRequested() {
    assertSame(ConnectionTraceState.NOT_REQUESTED,
      ConnectionTraceState.fromConfiguration("sometimes", "0.5"));
  }

  @Test
  public void testRequestedClampsRatio() {
    assertEquals(1.0, ConnectionTraceState.requested(1.5, 1L).getRatio(), DELTA);
    assertEquals(0.0, ConnectionTraceState.requested(-1.0, 1L).getRatio(), DELTA);
    assertEquals(0.0, ConnectionTraceState.requested(Double.NaN, 1L).getRatio(), DELTA);
  }

  @Test
  public void testNewSessionIdIsNonZeroAndRandom() {
    ConnectionTraceState.SessionIds ids = new ConnectionTraceState.SessionIds();
    long first = ids.next();
    long second = ids.next();
    assertNotEquals(ConnectionTraceState.NO_SESSION, first);
    assertNotEquals(ConnectionTraceState.NO_SESSION, second);
    assertNotEquals(first, second);
    assertNotEquals(first, new ConnectionTraceState.SessionIds().next());
  }

  @Test
  public void testSessionIdsWithSameSeedMatch() {
    ConnectionTraceState.SessionIds first = new ConnectionTraceState.SessionIds(42L);
    ConnectionTraceState.SessionIds second = new ConnectionTraceState.SessionIds(42L);
    for (int i = 0; i < 5; i++) {
      long id = first.next();
      assertNotEquals(ConnectionTraceState.NO_SESSION, id);
      assertEquals(id, second.next());
    }
    assertNotEquals(new ConnectionTraceState.SessionIds(42L).next(),
      new ConnectionTraceState.SessionIds(43L).next());
  }

  @Test
  public void testNotRequestedAddsNoAttributes() {
    assertTrue(attributesOf(ConnectionTraceState.NOT_REQUESTED).isEmpty());
  }

  @Test
  public void testRequestedAddsSamplingAttributes() {
    Attributes withoutSession =
      attributesOf(ConnectionTraceState.requested(0.5, ConnectionTraceState.NO_SESSION));
    assertEquals(Boolean.TRUE, withoutSession.get(PhoenixTracing.TRACE_REQUESTED));
    assertEquals(0.5, withoutSession.get(PhoenixTracing.TRACE_RATIO), DELTA);
    assertNull(withoutSession.get(PhoenixTracing.TRACE_SESSION_ID));

    Attributes withSession = attributesOf(ConnectionTraceState.requested(0.5, 7L));
    assertEquals(Long.valueOf(7L), withSession.get(PhoenixTracing.TRACE_SESSION_ID));
    assertEquals(3, withSession.size());
  }
}
