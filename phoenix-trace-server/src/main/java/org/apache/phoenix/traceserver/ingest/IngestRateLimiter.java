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
package org.apache.phoenix.traceserver.ingest;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.apache.hadoop.conf.Configuration;
import org.apache.phoenix.traceserver.TraceServerConfig;
import org.apache.phoenix.traceserver.model.Clock;
import org.apache.phoenix.traceserver.model.ServerStats;

/**
 * A token bucket rate limit for spans, with one bucket for each ingest identity. A bucket starts
 * full, holds at most the burst size, and fills at the configured rate on the monotonic time of the
 * clock.
 * <p>
 * A request passes when the bucket holds at least its span count, or the full burst for a request
 * that is larger than the burst. A passed request takes its full span count, so the bucket can go
 * below zero. Thus one large request still passes with a full bucket, and the next requests wait
 * until the bucket fills again.
 * <p>
 * The number of buckets has the same bound as the identities in {@link ServerStats}. When the bound
 * is reached, new identities share one overflow bucket. Only authenticated and allowed identities
 * get a bucket, so the bound is not a risk in normal use.
 */
public final class IngestRateLimiter {

  /** The longest Retry-After value, in seconds. A client then tries again and gets a new value. */
  static final long MAX_RETRY_AFTER_SECONDS = 60;

  private static final double NANOS_PER_SECOND = TimeUnit.SECONDS.toNanos(1);

  private final Clock clock;
  private final double ratePerSecond;
  private final double burst;
  private final int maxBuckets;
  private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();
  /** Makes the check of the bucket limit and the add of a bucket one step. */
  private final Object addLock = new Object();
  private final Bucket overflow;

  /**
   * Makes a rate limiter.
   * @param ratePerSecond the spans per second for each identity
   * @param burst         the size of each bucket
   * @param maxBuckets    the largest number of identity buckets
   */
  public IngestRateLimiter(Clock clock, long ratePerSecond, long burst, int maxBuckets) {
    if (ratePerSecond <= 0 || burst <= 0 || maxBuckets <= 0) {
      throw new IllegalArgumentException(
        "The rate, the burst and the bucket count must be positive");
    }
    this.clock = Objects.requireNonNull(clock, "clock");
    this.ratePerSecond = ratePerSecond;
    this.burst = burst;
    this.maxBuckets = maxBuckets;
    this.overflow = new Bucket(clock.nanoTime(), this.burst);
  }

  /**
   * Makes a rate limiter from the configuration.
   * @throws IllegalArgumentException if a value is not positive. The message names the key.
   */
  public static IngestRateLimiter fromConfiguration(Configuration conf, Clock clock) {
    return new IngestRateLimiter(clock,
      TraceServerConfig.positiveLong(conf, TraceServerConfig.INGEST_RATE_SPANS_PER_SECOND_KEY,
        TraceServerConfig.DEFAULT_INGEST_RATE_SPANS_PER_SECOND),
      TraceServerConfig.positiveLong(conf, TraceServerConfig.INGEST_RATE_BURST_SPANS_KEY,
        TraceServerConfig.DEFAULT_INGEST_RATE_BURST_SPANS),
      ServerStats.DEFAULT_MAX_IDENTITIES);
  }

  /**
   * Takes spans from the bucket of the identity.
   * @param identity the authenticated ingest identity
   * @param spans    the number of spans in the request
   * @return 0 if the request passes, or else the seconds until the request can pass
   */
  public long tryAcquire(String identity, int spans) {
    if (spans <= 0) {
      return 0;
    }
    return bucket(identity).tryAcquire(clock.nanoTime(), spans);
  }

  /**
   * Examines the bucket of the identity and takes nothing.
   * @return 0 if the bucket holds at least one span, or else the seconds until it does
   */
  public long retryAfterIfEmpty(String identity) {
    return bucket(identity).retryAfterIfEmpty(clock.nanoTime());
  }

  /** Gives spans back to the bucket of the identity, for a request that the server did not take. */
  public void release(String identity, int spans) {
    if (spans > 0) {
      bucket(identity).release(spans);
    }
  }

  /** Returns the number of identity buckets, without the overflow bucket. */
  int bucketCount() {
    return buckets.size();
  }

  private Bucket bucket(String identity) {
    String key = identity == null ? ServerStats.UNAUTHENTICATED_IDENTITY : identity;
    Bucket bucket = buckets.get(key);
    if (bucket != null) {
      return bucket;
    }
    synchronized (addLock) {
      bucket = buckets.get(key);
      if (bucket == null) {
        if (buckets.size() >= maxBuckets) {
          return overflow;
        }
        bucket = new Bucket(clock.nanoTime(), burst);
        buckets.put(key, bucket);
      }
      return bucket;
    }
  }

  /** One token bucket. */
  private final class Bucket {
    private double tokens;
    private long lastNanos;

    private Bucket(long nowNanos, double tokens) {
      this.lastNanos = nowNanos;
      this.tokens = tokens;
    }

    private synchronized long tryAcquire(long nowNanos, int spans) {
      refill(nowNanos);
      double needed = Math.min(spans, burst);
      if (tokens >= needed) {
        tokens -= spans;
        return 0;
      }
      return retryAfter(needed);
    }

    private synchronized long retryAfterIfEmpty(long nowNanos) {
      refill(nowNanos);
      return tokens >= 1 ? 0 : retryAfter(1);
    }

    private synchronized void release(int spans) {
      tokens = Math.min(burst, tokens + spans);
    }

    private void refill(long nowNanos) {
      long elapsed = nowNanos - lastNanos;
      if (elapsed > 0) {
        tokens = Math.min(burst, tokens + elapsed * ratePerSecond / NANOS_PER_SECOND);
        lastNanos = nowNanos;
      }
    }

    private long retryAfter(double needed) {
      double seconds = Math.ceil((needed - tokens) / ratePerSecond);
      return (long) Math.max(1, Math.min(MAX_RETRY_AFTER_SECONDS, seconds));
    }
  }
}
