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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class ClockTest {

  @Test
  public void testSystemClockFollowsSystemTime() {
    long before = System.currentTimeMillis();
    long nanosBefore = System.nanoTime();
    long millis = Clock.SYSTEM.currentTimeMillis();
    long nanos = Clock.SYSTEM.nanoTime();
    assertTrue(millis >= before);
    assertTrue(nanos - nanosBefore >= 0);
    long wallNanos = Clock.SYSTEM.currentTimeNanos();
    assertTrue(wallNanos >= TimeUnit.MILLISECONDS.toNanos(before));
  }

  @Test
  public void testCurrentTimeNanosUsesWallClock() {
    ManualClock clock = new ManualClock(1234L);
    assertEquals(1234L * 1000000L, clock.currentTimeNanos());
    clock.advance(2, TimeUnit.SECONDS);
    assertEquals(3234L, clock.currentTimeMillis());
    assertEquals(3234L * 1000000L, clock.nanoTime());
  }
}
