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
package org.apache.phoenix.traceserver.store;

import static org.junit.Assert.assertEquals;

import org.apache.phoenix.traceserver.model.LatencyHistogram;
import org.junit.Test;

public class OpsCellTest {

  private static final OpsKey KEY = new OpsKey("s", "n");

  @Test
  public void testRecordAndMerge() {
    OpsCell a = new OpsCell();
    a.record(10, false);
    a.record(20, true);
    OpsCell b = new OpsCell();
    b.record(30, true);
    a.merge(b);
    assertEquals(3, a.count());
    assertEquals(2, a.errors());
    assertEquals(3, a.histogram().count());
  }

  @Test
  public void testFromStoredRoundTrip() {
    LatencyHistogram h = new LatencyHistogram();
    h.record(5);
    h.record(500);
    OpsCell c = OpsCell.fromStored(KEY, 2, 1, h.encode());
    assertEquals(2, c.count());
    assertEquals(1, c.errors());
    assertEquals(h, c.histogram());
  }

  @Test
  public void testFromStoredBadValues() {
    OpsCell c = OpsCell.fromStored(KEY, -5, -1, new byte[] { 99, 1, 2 });
    assertEquals(0, c.count());
    assertEquals(0, c.errors());
    assertEquals(0, c.histogram().count());
    assertEquals(0, OpsCell.fromStored(KEY, 1, 0, null).histogram().count());
    assertEquals(0, OpsCell.fromStored(KEY, 1, 0, new byte[0]).histogram().count());
  }

  @Test
  public void testSaturation() {
    assertEquals(Long.MAX_VALUE, OpsCell.saturatedAdd(Long.MAX_VALUE, 1));
    assertEquals(Long.MAX_VALUE, OpsCell.saturatedAdd(Long.MAX_VALUE - 1, Long.MAX_VALUE));
    assertEquals(5, OpsCell.saturatedAdd(2, 3));
    OpsCell big = OpsCell.fromStored(KEY, Long.MAX_VALUE, Long.MAX_VALUE, null);
    big.record(1, true);
    assertEquals(Long.MAX_VALUE, big.count());
    assertEquals(Long.MAX_VALUE, big.errors());
  }
}
