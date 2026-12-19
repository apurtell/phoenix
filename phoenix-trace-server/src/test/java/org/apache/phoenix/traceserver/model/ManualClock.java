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

import java.util.concurrent.TimeUnit;

/** A clock that moves only when a test moves it. */
public final class ManualClock implements Clock {

  private long nanos;
  private long millis;

  /** Makes a clock at the given wall clock time. */
  public ManualClock(long millis) {
    this.millis = millis;
    this.nanos = TimeUnit.MILLISECONDS.toNanos(millis);
  }

  /** Moves both the monotonic and the wall clock time forward. */
  public synchronized void advance(long amount, TimeUnit unit) {
    nanos += unit.toNanos(amount);
    millis += unit.toMillis(amount);
  }

  @Override
  public synchronized long nanoTime() {
    return nanos;
  }

  @Override
  public synchronized long currentTimeMillis() {
    return millis;
  }
}
