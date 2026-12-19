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

import org.apache.phoenix.traceserver.model.ServerStats;

/**
 * Keeps the snapshots that give the rates of the status endpoint. The server statistics hold only
 * totals since the start, so a rate is the difference of two snapshots divided by their time
 * difference.
 * <p>
 * The window keeps two snapshots that are at least {@link #WINDOW_MS} apart. The rate uses the
 * older one, so it covers between one and two windows. Before a second snapshot exists, the rate
 * covers the time since the start of the server.
 */
final class RateWindow {

  /** The minimum time between the two kept snapshots, in milliseconds. */
  static final long WINDOW_MS = 10_000;

  private ServerStats.Snapshot older;
  private ServerStats.Snapshot newer;

  /**
   * Adds a snapshot and returns the baseline of the rates, or null if the rates cover the time
   * since the start of the server.
   */
  synchronized ServerStats.Snapshot update(ServerStats.Snapshot now) {
    if (newer == null) {
      newer = now;
      return null;
    }
    if (now.getTimeMillis() - newer.getTimeMillis() >= WINDOW_MS) {
      older = newer;
      newer = now;
    }
    return older;
  }

  /** Returns a rate per second. */
  static double perSecond(long now, long base, long elapsedMs) {
    return (now - base) * 1000.0 / Math.max(1, elapsedMs);
  }
}
