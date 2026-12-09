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
package org.apache.phoenix.traceserver.model;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

public class TraceIdsTest {

  private static void assertRejected(String hex, boolean trace) {
    try {
      if (trace) {
        TraceIds.parseTraceId(hex);
      } else {
        TraceIds.parseSpanId(hex);
      }
      fail("Expected a rejection");
    } catch (IllegalArgumentException e) {
      // The message must not repeat the input.
      if (hex != null && !hex.isEmpty()) {
        assertFalse(e.getMessage(), e.getMessage().contains(hex));
      }
    }
  }

  @Test
  public void testRoundTrip() {
    byte[] trace = new byte[16];
    for (int i = 0; i < trace.length; i++) {
      trace[i] = (byte) (i * 17 + 1);
    }
    String hex = TraceIds.toHex(trace);
    assertEquals("0112233445566778899aabbccddeef00", hex);
    assertArrayEquals(trace, TraceIds.parseTraceId(hex));
    assertArrayEquals(trace, TraceIds.parseTraceId(hex.toUpperCase()));
    byte[] span = { (byte) 0xff, 0, 0, 0, 0, 0, 0, 1 };
    assertEquals("ff00000000000001", TraceIds.toHex(span));
    assertArrayEquals(span, TraceIds.parseSpanId("FF00000000000001"));
  }

  @Test
  public void testRejectsBadText() {
    assertRejected(null, true);
    assertRejected("", true);
    assertRejected("0112233445566778899aabbccddeeff", true);
    assertRejected("0112233445566778899aabbccddeeff00", true);
    assertRejected("0112233445566778899aabbccddeeffg", true);
    assertRejected("0112233445566778899aabbccddeeff/", true);
    assertRejected("0112233445566778899aabbccddeeff:", true);
    assertRejected("0112233445566778899aabbccddeeff@", true);
    assertRejected("0112233445566778899aabbccddeeffG", true);
    assertRejected("0112233445566778899aabbccddeeff`", true);
    assertRejected("g112233445566778899aabbccddeeff0", true);
    assertRejected("00000000000000000000000000000000", true);
    assertRejected("0000000000000000", false);
    assertRejected("00000000000001", false);
    assertRejected("zz00000000000001", false);
  }

  @Test
  public void testValidity() {
    assertTrue(
      TraceIds.isValidTraceId(new byte[] { 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0 }));
    assertFalse(TraceIds.isValidTraceId(new byte[16]));
    assertFalse(TraceIds.isValidTraceId(new byte[8]));
    assertFalse(TraceIds.isValidTraceId(null));
    assertTrue(TraceIds.isValidSpanId(new byte[] { 0, 0, 0, 0, 0, 0, 0, 2 }));
    assertFalse(TraceIds.isValidSpanId(new byte[8]));
    assertFalse(TraceIds.isValidSpanId(new byte[16]));
    assertFalse(TraceIds.isValidSpanId(null));
    assertTrue(TraceIds.isAllZero(new byte[0]));
    assertEquals(32, TraceIds.TRACE_ID_HEX_LENGTH);
    assertEquals(16, TraceIds.SPAN_ID_HEX_LENGTH);
  }
}
