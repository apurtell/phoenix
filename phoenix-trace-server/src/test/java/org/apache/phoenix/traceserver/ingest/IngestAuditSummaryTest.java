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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.util.concurrent.TimeUnit;
import org.apache.phoenix.traceserver.model.ManualClock;
import org.apache.phoenix.traceserver.model.ServerStats;
import org.apache.phoenix.traceserver.model.ServerStats.Counter;
import org.junit.Test;
import org.mockito.Mockito;
import org.slf4j.Logger;

public class IngestAuditSummaryTest {

  private static final String FORMAT =
    "Ingest summary: identity={} intervalMs={} accepted={} truncated={} dropped={} "
      + "rejected={} rateLimited={} requestsRejected={} rootServerKind={} rootServerService={}";

  private final ManualClock clock = new ManualClock(1000L);
  private final ServerStats stats = new ServerStats(clock);
  private final Logger audit = mock(Logger.class);

  @Test
  public void testSummaryShowsTheChanges() {
    stats.add("token:old", Counter.SPANS_ACCEPTED, 50);
    IngestAuditSummary summary = new IngestAuditSummary(stats, audit);
    stats.add("token:rs", Counter.SPANS_ACCEPTED, 10);
    stats.add("token:rs", Counter.SPANS_TRUNCATED, 2);
    stats.add("token:rs", Counter.SPANS_DROPPED, 3);
    stats.add("token:rs", Counter.SPANS_REJECTED, 4);
    stats.add("token:rs", Counter.SPANS_RATE_LIMITED, 5);
    stats.add("token:rs", Counter.REQUESTS_REJECTED, 6);
    stats.add("token:rs", Counter.ROOT_SERVER_KIND, 7);
    stats.add("token:rs", Counter.ROOT_SERVER_SERVICE, 8);
    stats.increment(null, Counter.REQUESTS_REJECTED);
    clock.advance(60, TimeUnit.SECONDS);
    summary.run();
    verify(audit).info(FORMAT,
      new Object[] { "token:rs", 60000L, 10L, 2L, 3L, 4L, 5L, 6L, 7L, 8L });
    verify(audit).info(FORMAT,
      new Object[] { "<unauthenticated>", 60000L, 0L, 0L, 0L, 0L, 0L, 1L, 0L, 0L });
    // The identity with no change since the start has no line.
    assertEquals(2, auditCalls());

    // The next run shows only the new counts.
    stats.add("token:old", Counter.SPANS_ACCEPTED, 1);
    clock.advance(30, TimeUnit.SECONDS);
    summary.run();
    verify(audit).info(FORMAT,
      new Object[] { "token:old", 30000L, 1L, 0L, 0L, 0L, 0L, 0L, 0L, 0L });
    assertEquals(3, auditCalls());

    clock.advance(30, TimeUnit.SECONDS);
    summary.run();
    assertEquals(3, auditCalls());
  }

  private int auditCalls() {
    return Mockito.mockingDetails(audit).getInvocations().size();
  }

  @Test
  public void testFailureDoesNotEscape() {
    Logger failing = mock(Logger.class, invocation -> {
      throw new IllegalStateException("log failed");
    });
    IngestAuditSummary summary = new IngestAuditSummary(stats, failing);
    stats.add("token:rs", Counter.SPANS_ACCEPTED, 1);
    // The task catches the failure, so a scheduler runs it again.
    summary.run();
    assertEquals(1, Mockito.mockingDetails(failing).getInvocations().size());
  }
}
