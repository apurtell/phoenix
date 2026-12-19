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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import java.util.concurrent.TimeUnit;
import org.apache.phoenix.traceserver.model.ManualClock;
import org.junit.Test;

public class IngestRateLimiterTest {

  private final ManualClock clock = new ManualClock(1000L);

  @Test
  public void testBucketFillsAtTheRate() {
    IngestRateLimiter limiter = new IngestRateLimiter(clock, 5, 10, 16);
    assertEquals(0, limiter.tryAcquire("a", 10));
    assertEquals(1, limiter.tryAcquire("a", 1));
    clock.advance(1, TimeUnit.SECONDS);
    assertEquals(0, limiter.tryAcquire("a", 5));
    assertEquals(1, limiter.tryAcquire("a", 1));
    // The bucket never holds more than the burst.
    clock.advance(1, TimeUnit.HOURS);
    assertEquals(0, limiter.tryAcquire("a", 10));
    assertEquals(1, limiter.tryAcquire("a", 1));
  }

  @Test
  public void testLargeRequestNeedsAFullBucket() {
    IngestRateLimiter limiter = new IngestRateLimiter(clock, 5, 10, 16);
    assertEquals(0, limiter.tryAcquire("a", 5));
    // A request larger than the burst needs a full bucket: five more tokens at five per second.
    assertEquals(1, limiter.tryAcquire("a", 25));
    clock.advance(1, TimeUnit.SECONDS);
    assertEquals(0, limiter.tryAcquire("a", 25));
    // The bucket is now at -15, and one span needs 16 tokens.
    assertEquals(4, limiter.tryAcquire("a", 1));
    clock.advance(4, TimeUnit.SECONDS);
    assertEquals(0, limiter.tryAcquire("a", 1));
  }

  @Test
  public void testEmptyBucketCheckAndRelease() {
    IngestRateLimiter limiter = new IngestRateLimiter(clock, 2, 4, 16);
    assertEquals(0, limiter.retryAfterIfEmpty("a"));
    assertEquals(0, limiter.tryAcquire("a", 4));
    // The check takes nothing, so it gives the same answer each time.
    assertEquals(1, limiter.retryAfterIfEmpty("a"));
    assertEquals(1, limiter.retryAfterIfEmpty("a"));
    // Spans that the server gives back fill the bucket, but not above the burst.
    limiter.release("a", 3);
    assertEquals(0, limiter.retryAfterIfEmpty("a"));
    assertEquals(1, limiter.tryAcquire("a", 4));
    limiter.release("a", 100);
    assertEquals(0, limiter.tryAcquire("a", 4));
    assertEquals(1, limiter.tryAcquire("a", 1));
    limiter.release("a", 0);
    limiter.release("a", -1);
    assertEquals(1, limiter.retryAfterIfEmpty("a"));
  }

  @Test
  public void testRetryAfterHasACap() {
    IngestRateLimiter limiter = new IngestRateLimiter(clock, 1, 1000, 16);
    assertEquals(0, limiter.tryAcquire("a", 1000));
    assertEquals(IngestRateLimiter.MAX_RETRY_AFTER_SECONDS, limiter.tryAcquire("a", 1000));
  }

  @Test
  public void testIdentitiesHaveTheirOwnBuckets() {
    IngestRateLimiter limiter = new IngestRateLimiter(clock, 1, 2, 2);
    assertEquals(0, limiter.tryAcquire("a", 2));
    assertEquals(0, limiter.tryAcquire("b", 2));
    assertEquals(1, limiter.tryAcquire("a", 1));
    assertEquals(2, limiter.bucketCount());
    // New identities after the bound share one overflow bucket.
    assertEquals(0, limiter.tryAcquire("c", 2));
    assertEquals(1, limiter.tryAcquire("d", 1));
    assertEquals(1, limiter.tryAcquire(null, 1));
    assertEquals(2, limiter.bucketCount());
    assertEquals(0, limiter.tryAcquire("a", 0));
    assertEquals(0, limiter.tryAcquire("a", -1));
  }

  @Test
  public void testUnauthenticatedIdentityHasABucket() {
    IngestRateLimiter limiter = new IngestRateLimiter(clock, 1, 2, 4);
    assertEquals(0, limiter.tryAcquire(null, 2));
    assertEquals(1, limiter.tryAcquire(null, 1));
    assertEquals(1, limiter.bucketCount());
  }

  @Test
  public void testInvalidArguments() {
    for (long[] args : new long[][] { { 0, 1, 1 }, { 1, 0, 1 }, { 1, 1, 0 } }) {
      try {
        new IngestRateLimiter(clock, args[0], args[1], (int) args[2]);
        fail("The arguments must be positive");
      } catch (IllegalArgumentException e) {
        // expected
      }
    }
  }
}
