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
package org.apache.phoenix.traceserver.api;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import java.util.concurrent.TimeUnit;
import org.apache.phoenix.traceserver.model.ManualClock;
import org.apache.phoenix.traceserver.model.ServerStats;
import org.junit.Test;

/** Tests the snapshots that give the status rates. */
public class RateWindowTest {

  @Test
  public void testKeepsSnapshotsAWindowApart() {
    ManualClock clock = new ManualClock(1_000_000L);
    ServerStats stats = new ServerStats(clock);
    RateWindow w = new RateWindow();
    ServerStats.Snapshot first = stats.snapshot();
    assertNull(w.update(first));
    clock.advance(1, TimeUnit.SECONDS);
    assertNull(w.update(stats.snapshot()));
    clock.advance(RateWindow.WINDOW_MS, TimeUnit.MILLISECONDS);
    ServerStats.Snapshot second = stats.snapshot();
    assertSame(first, w.update(second));
    clock.advance(1, TimeUnit.SECONDS);
    assertSame(first, w.update(stats.snapshot()));
    clock.advance(RateWindow.WINDOW_MS, TimeUnit.MILLISECONDS);
    assertSame(second, w.update(stats.snapshot()));
  }

  @Test
  public void testPerSecond() {
    assertEquals(5.0, RateWindow.perSecond(60, 10, 10_000), 1e-9);
    assertEquals(10_000.0, RateWindow.perSecond(10, 0, 0), 1e-9);
  }
}
