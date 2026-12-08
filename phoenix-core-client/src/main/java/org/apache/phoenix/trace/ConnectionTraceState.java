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

import io.opentelemetry.api.common.AttributesBuilder;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import net.jcip.annotations.Immutable;
import org.apache.phoenix.query.QueryServices;
import org.apache.phoenix.query.QueryServicesOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The tracing request of a connection. It tells the sampler whether the client asks for the traces
 * of its statements, at which ratio, and in which TRACE ON session.
 * <p>
 * Instances are immutable. A connection replaces its instance when TRACE ON or TRACE OFF runs, so a
 * statement always sees one consistent state.
 */
@Immutable
public final class ConnectionTraceState {

  private static final Logger LOGGER = LoggerFactory.getLogger(ConnectionTraceState.class);

  /** The tracing frequency that asks for no traces. */
  public static final String FREQUENCY_NEVER = "never";

  /** The tracing frequency that asks for the trace of every statement. */
  public static final String FREQUENCY_ALWAYS = "always";

  /** The tracing frequency that asks for traces at the configured probability threshold. */
  public static final String FREQUENCY_PROBABILITY = "probability";

  // A bad configuration value is the same on every connection. One warning per process is enough.
  private static final AtomicBoolean WARNED_FREQUENCY = new AtomicBoolean();
  private static final AtomicBoolean WARNED_THRESHOLD = new AtomicBoolean();

  /** No session id. TRACE ON never makes this value. */
  public static final long NO_SESSION = 0L;

  /** The state of a connection that does not ask for traces. */
  public static final ConnectionTraceState NOT_REQUESTED =
    new ConnectionTraceState(false, 0.0, NO_SESSION);

  private final boolean requested;
  private final double ratio;
  private final long sessionId;

  private ConnectionTraceState(boolean requested, double ratio, long sessionId) {
    this.requested = requested;
    this.ratio = ratio;
    this.sessionId = sessionId;
  }

  /**
   * Make the state of a connection that asks for traces.
   * @param ratio     the sampling ratio. This method clamps it to the range 0.0 to 1.0.
   * @param sessionId the TRACE ON session id, or {@link #NO_SESSION}
   */
  public static ConnectionTraceState requested(double ratio, long sessionId) {
    double clamped = Double.isNaN(ratio) ? 0.0 : Math.max(0.0, Math.min(1.0, ratio));
    return new ConnectionTraceState(true, clamped, sessionId);
  }

  /**
   * Make the default state of a connection from its tracing properties. A connection uses this
   * state when no TRACE ON session is active.
   * <p>
   * The frequency {@code always} asks for every trace at ratio 1.0. The frequency
   * {@code probability} asks for traces at the probability threshold. The frequency {@code never},
   * a missing value and an unknown value ask for no traces. An unknown frequency or a bad threshold
   * logs one warning per process. A bad threshold falls back to its default.
   * @param frequency the value of {@link QueryServices#TRACING_FREQ_ATTRIB}, or {@code null}
   * @param threshold the value of {@link QueryServices#TRACING_PROBABILITY_THRESHOLD_ATTRIB}, or
   *                  {@code null}
   */
  public static ConnectionTraceState fromConfiguration(String frequency, String threshold) {
    String value = frequency == null ? FREQUENCY_NEVER : frequency.trim().toLowerCase(Locale.ROOT);
    switch (value) {
      case FREQUENCY_NEVER:
      case "":
        return NOT_REQUESTED;
      case FREQUENCY_ALWAYS:
        return requested(1.0, NO_SESSION);
      case FREQUENCY_PROBABILITY:
        return requested(parseThreshold(threshold), NO_SESSION);
      default:
        if (WARNED_FREQUENCY.compareAndSet(false, true)) {
          LOGGER.warn(
            "Unknown value of {}. Valid values are {}, {} and {}. Tracing is not requested.",
            QueryServices.TRACING_FREQ_ATTRIB, FREQUENCY_NEVER, FREQUENCY_ALWAYS,
            FREQUENCY_PROBABILITY);
        }
        return NOT_REQUESTED;
    }
  }

  private static double parseThreshold(String threshold) {
    if (threshold == null || threshold.trim().isEmpty()) {
      return QueryServicesOptions.DEFAULT_TRACING_PROBABILITY_THRESHOLD;
    }
    double ratio;
    try {
      ratio = Double.parseDouble(threshold.trim());
    } catch (NumberFormatException e) {
      ratio = Double.NaN;
    }
    if (!(ratio >= 0.0 && ratio <= 1.0)) {
      if (WARNED_THRESHOLD.compareAndSet(false, true)) {
        LOGGER.warn("The value of {} is not a number from 0.0 to 1.0. The default {} applies.",
          QueryServices.TRACING_PROBABILITY_THRESHOLD_ATTRIB,
          QueryServicesOptions.DEFAULT_TRACING_PROBABILITY_THRESHOLD);
      }
      return QueryServicesOptions.DEFAULT_TRACING_PROBABILITY_THRESHOLD;
    }
    return ratio;
  }

  /**
   * A source of TRACE ON session ids for one connection. Two sources with the same seed give the
   * same ids in the same order. The ids only group traces, so the source need not be secure. A
   * source is safe for use by many threads.
   */
  public static final class SessionIds {
    private final SplittableRandom random;

    /** Make a source with a random seed. */
    public SessionIds() {
      this(ThreadLocalRandom.current().nextLong());
    }

    /** Make a source with the given seed. */
    public SessionIds(long seed) {
      this.random = new SplittableRandom(seed);
    }

    /** Returns the next session id. The id is never {@link #NO_SESSION}. */
    public synchronized long next() {
      long id;
      do {
        id = random.nextLong();
      } while (id == NO_SESSION);
      return id;
    }
  }

  public boolean isRequested() {
    return requested;
  }

  public double getRatio() {
    return ratio;
  }

  public long getSessionId() {
    return sessionId;
  }

  public boolean hasSession() {
    return sessionId != NO_SESSION;
  }

  /**
   * Add the sampling attributes to the attributes of a root span. A state that does not ask for
   * traces adds nothing, because the sampler treats a missing request as no request.
   */
  public void addTo(AttributesBuilder attributes) {
    if (!requested) {
      return;
    }
    attributes.put(PhoenixTracing.TRACE_REQUESTED, Boolean.TRUE);
    attributes.put(PhoenixTracing.TRACE_RATIO, Double.valueOf(ratio));
    if (hasSession()) {
      attributes.put(PhoenixTracing.TRACE_SESSION_ID, Long.valueOf(sessionId));
    }
  }

  @Override
  public String toString() {
    return "ConnectionTraceState [requested=" + requested + ", ratio=" + ratio + ", sessionId="
      + sessionId + "]";
  }
}
