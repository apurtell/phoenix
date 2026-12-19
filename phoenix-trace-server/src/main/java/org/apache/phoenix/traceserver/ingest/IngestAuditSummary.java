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
import org.apache.phoenix.traceserver.model.ServerStats;
import org.apache.phoenix.traceserver.model.ServerStats.Counter;
import org.apache.phoenix.traceserver.model.ServerStats.IdentityCounts;
import org.apache.phoenix.traceserver.model.ServerStats.Snapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Writes the periodic ingest audit summary. Each run compares the current stats snapshot with the
 * snapshot of the previous run, and writes one audit line for each identity with a change. The
 * first run compares with the snapshot at construction. The owner of the task runs it once a
 * minute.
 */
public final class IngestAuditSummary implements Runnable {

  private static final Logger LOGGER = LoggerFactory.getLogger(IngestAuditSummary.class);

  private final ServerStats stats;
  private final Logger audit;
  private Snapshot previous;

  public IngestAuditSummary(ServerStats stats, Logger audit) {
    this.stats = Objects.requireNonNull(stats, "stats");
    this.audit = Objects.requireNonNull(audit, "audit");
    this.previous = stats.snapshot();
  }

  @Override
  public synchronized void run() {
    try {
      Snapshot current = stats.snapshot();
      long intervalMs = current.getTimeMillis() - previous.getTimeMillis();
      Map<String, IdentityCounts> before = previous.getIdentities();
      for (Map.Entry<String, IdentityCounts> e : current.getIdentities().entrySet()) {
        IdentityCounts old = before.get(e.getKey());
        long[] delta = new long[Counter.values().length];
        boolean changed = false;
        for (Counter counter : Counter.values()) {
          long d = e.getValue().get(counter) - (old == null ? 0 : old.get(counter));
          delta[counter.ordinal()] = d;
          changed |= d != 0;
        }
        if (changed) {
          audit.info(
            "Ingest summary: identity={} intervalMs={} accepted={} truncated={} dropped={} "
              + "rejected={} rateLimited={} requestsRejected={} rootServerKind={} "
              + "rootServerService={}",
            AuditText.sanitize(e.getKey()), intervalMs, delta[Counter.SPANS_ACCEPTED.ordinal()],
            delta[Counter.SPANS_TRUNCATED.ordinal()], delta[Counter.SPANS_DROPPED.ordinal()],
            delta[Counter.SPANS_REJECTED.ordinal()], delta[Counter.SPANS_RATE_LIMITED.ordinal()],
            delta[Counter.REQUESTS_REJECTED.ordinal()], delta[Counter.ROOT_SERVER_KIND.ordinal()],
            delta[Counter.ROOT_SERVER_SERVICE.ordinal()]);
        }
      }
      previous = current;
    } catch (RuntimeException e) {
      // A scheduled task that throws stops. The summary must keep its schedule.
      LOGGER.warn("The ingest audit summary failed", e);
    }
  }
}
