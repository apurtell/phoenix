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

/**
 * A source of time for the trace server. Code that measures or stamps time takes a clock, so tests
 * can control the time.
 */
public interface Clock {

  /** The clock of the system. */
  Clock SYSTEM = new Clock() {
    @Override
    public long nanoTime() {
      return System.nanoTime();
    }

    @Override
    public long currentTimeMillis() {
      return System.currentTimeMillis();
    }
  };

  /**
   * Returns a monotonic time in nanoseconds. Only the difference between two values has a meaning.
   * Use it to measure durations.
   */
  long nanoTime();

  /** Returns the wall clock time in milliseconds since the epoch. */
  long currentTimeMillis();

  /** Returns the wall clock time in nanoseconds since the epoch, at millisecond precision. */
  default long currentTimeNanos() {
    return TimeUnit.MILLISECONDS.toNanos(currentTimeMillis());
  }
}
