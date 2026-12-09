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
package org.apache.phoenix.traceserver;

import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.security.SecurityUtil;
import org.apache.hadoop.security.UserGroupInformation;
import org.apache.phoenix.traceserver.http.UiServer;
import org.apache.phoenix.traceserver.ingest.IngestAuditSummary;
import org.apache.phoenix.traceserver.ingest.IngestServer;
import org.apache.phoenix.traceserver.model.Clock;
import org.apache.phoenix.traceserver.model.ServerStats;
import org.apache.phoenix.traceserver.model.SpanRecord;
import org.apache.phoenix.traceserver.model.SpanSink;
import org.apache.phoenix.traceserver.store.SpanWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The trace server daemon. It connects the span writer, the ingest listener and the UI listener,
 * and it owns their start and stop order.
 * <p>
 * The start has these steps:
 * <ol>
 * <li>Make all parts. Each listener applies its own startup rules here, and no part binds a port or
 * opens a connection.</li>
 * <li>On a secure cluster, log in from the keytab. This occurs before the first Phoenix
 * connection.</li>
 * <li>Make sure that the trace tables and indexes exist and that their columns match the trace
 * schema. The daemon does not create or change them.</li>
 * <li>Start the span writer, then the ingest listener, then the UI listener. The writer must accept
 * spans before the ingest listener can give it spans.</li>
 * <li>Schedule the ingest audit summary.</li>
 * </ol>
 * The stop is idempotent and occurs in the opposite order. A start that fails stops the parts that
 * it made in the same way, and then gives the failure to the caller.
 */
final class TraceServer {

  private static final Logger LOGGER = LoggerFactory.getLogger(TraceServer.class);

  /** The period of the ingest audit summary. */
  static final long AUDIT_PERIOD_MS = 60_000;

  /** One part of the daemon that starts and stops. */
  interface Part {
    void start() throws Exception;

    /** Stops the part. A part that did not start must also accept this call. */
    void stop() throws Exception;

    /** Returns the bound port, or -1 if the part has no port or did not start. */
    default int port() {
      return -1;
    }
  }

  /**
   * Shows that a stop ended the start. A stop signal or a shutdown hook starts such a stop. The
   * start itself did not fail, so the caller can report the result of the stop.
   */
  static final class StopDuringStartException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    StopDuringStartException(String message) {
      super(message);
    }
  }

  /** The span writer as a part. The listeners give it spans and deletions. */
  interface WriterPart extends Part, SpanSink {
    /** Returns the number of rollup minutes in memory, or -1 if the part does not know it. */
    default int openRollupMinutes() {
      return -1;
    }
  }

  /**
   * Makes the parts of the daemon. Production uses {@link DefaultComponents}. Tests supply fakes,
   * so they can test the order and the failure paths without a cluster.
   */
  interface Components {
    /** Logs in to Kerberos. The daemon calls this only on a secure cluster. */
    void login(Configuration conf) throws IOException;

    /** Checks that the trace tables and indexes exist and that their columns match. */
    SchemaInitializer.Check checkSchema(Configuration conf) throws SQLException;

    WriterPart writer(Configuration conf, ServerStats stats, Clock clock);

    Part ingest(Configuration conf, SpanSink sink, ServerStats stats, Clock clock)
      throws IOException;

    Part ui(Configuration conf, Clock clock, ServerStats stats, SpanSink sink) throws IOException;

    /** Returns the periodic audit task. */
    Runnable audit(ServerStats stats);
  }

  private final Configuration conf;
  private final Components components;
  private final Clock clock;
  private final long auditPeriodMs;
  private final ServerStats stats;
  private final CountDownLatch stopped = new CountDownLatch(1);
  /** The parts in start order. The stop goes from the end to the start. */
  private final List<Part> parts = new ArrayList<>(3);
  /** The writer part. A signal handler reads it without the lock of the server. */
  private volatile WriterPart writer;
  // The start thread sets these fields. A stop and a port query read them under the lock of the
  // server. The fields are volatile so that those reads see the values of the start thread.
  private volatile Part ingest;
  private volatile Part ui;
  private volatile Runnable audit;
  private ScheduledExecutorService auditScheduler;
  private boolean starting;
  private boolean running;
  private boolean stopping;
  /** Set when a stop begins. A signal handler reads it without the lock of the server. */
  private volatile boolean stopBegun;
  private boolean stopClean;
  /**
   * Set when the start has no more work that can block: it failed, or the daemon runs. A signal
   * handler reads it without the lock of the server.
   */
  private volatile boolean startEnded;

  TraceServer(Configuration conf) {
    this(conf, new DefaultComponents(), Clock.SYSTEM, AUDIT_PERIOD_MS);
  }

  TraceServer(Configuration conf, Components components, Clock clock, long auditPeriodMs) {
    this.conf = Objects.requireNonNull(conf, "conf");
    this.components = Objects.requireNonNull(components, "components");
    this.clock = Objects.requireNonNull(clock, "clock");
    if (auditPeriodMs <= 0) {
      throw new IllegalArgumentException("The audit period must be positive: " + auditPeriodMs);
    }
    this.auditPeriodMs = auditPeriodMs;
    this.stats = new ServerStats(clock);
  }

  /**
   * Starts the daemon. If a step fails, the method stops the parts that it made and then throws.
   * @throws StopDuringStartException if a stop began before or during the start
   * @throws IllegalStateException    if the daemon started already, or if the trace schema is not
   *                                  complete or does not match
   * @throws Exception                if a part cannot start
   */
  void start() throws Exception {
    try {
      synchronized (this) {
        if (starting) {
          throw new IllegalStateException("The trace server started already");
        }
        if (stopping) {
          throw new StopDuringStartException("The trace server stopped before the start");
        }
        starting = true;
      }
      try {
        startParts();
      } catch (Exception | Error e) {
        LOGGER.debug("The trace server did not start, so it stops the parts that it made", e);
        stop();
        throw e;
      }
    } finally {
      startEnded = true;
    }
  }

  private void startParts() throws Exception {
    if (
      TraceServerConfig.isSecureCluster(conf) && !TraceServerConfig.requireSecureListeners(conf)
    ) {
      LOGGER.warn(
        "{} is false on a secure cluster. The listeners do not apply the secure cluster rules, "
          + "but the Phoenix connections still log in with Kerberos.",
        TraceServerConfig.SECURITY_REQUIRE_SECURE_LISTENERS_KEY);
    }
    WriterPart writer = add(components.writer(conf, stats, clock));
    this.writer = writer;
    ingest = add(components.ingest(conf, writer, stats, clock));
    ui = add(components.ui(conf, clock, stats, writer));
    login();
    SchemaInitializer.Check check = components.checkSchema(conf);
    if (!check.isValid()) {
      throw new IllegalStateException(check.message());
    }
    for (Part part : parts) {
      checkNotStopping();
      part.start();
    }
    audit = components.audit(stats);
    ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
      Thread t = new Thread(r, "traceserver-audit");
      t.setDaemon(true);
      return t;
    });
    synchronized (this) {
      if (stopping) {
        scheduler.shutdownNow();
      }
      checkNotStopping();
      auditScheduler = scheduler;
      scheduler.scheduleAtFixedRate(audit, auditPeriodMs, auditPeriodMs, TimeUnit.MILLISECONDS);
      running = true;
      startEnded = true;
    }
    LOGGER.info("The trace server started with the server id {}", TraceServerConfig.serverId(conf));
  }

  private synchronized <T extends Part> T add(T part) {
    parts.add(Objects.requireNonNull(part, "part"));
    return part;
  }

  /** A stop from a signal or a shutdown hook can occur during the start. The start then ends. */
  private synchronized void checkNotStopping() {
    if (stopping) {
      throw new StopDuringStartException("The trace server stopped during the start");
    }
  }

  /**
   * Logs in from the keytab on a secure cluster. On an insecure cluster, the Kerberos settings have
   * no effect. The store login follows cluster security. The listener security key does not change
   * it.
   */
  private void login() throws IOException {
    String principal = conf.getTrimmed(TraceServerConfig.KERBEROS_PRINCIPAL_KEY, "");
    String keytab = conf.getTrimmed(TraceServerConfig.KERBEROS_KEYTAB_KEY, "");
    if (!TraceServerConfig.isSecureCluster(conf)) {
      if (!principal.isEmpty() || !keytab.isEmpty()) {
        LOGGER.warn("The cluster is not secure, so the trace server ignores {} and {}",
          TraceServerConfig.KERBEROS_PRINCIPAL_KEY, TraceServerConfig.KERBEROS_KEYTAB_KEY);
      }
      return;
    }
    if (principal.isEmpty()) {
      throw new IllegalArgumentException("The cluster is secure, so the trace server needs "
        + TraceServerConfig.KERBEROS_PRINCIPAL_KEY + ". Set it to the principal of the server.");
    }
    if (keytab.isEmpty()) {
      throw new IllegalArgumentException("The cluster is secure, so the trace server needs "
        + TraceServerConfig.KERBEROS_KEYTAB_KEY + ". Set it to the keytab of the server.");
    }
    components.login(conf);
  }

  /**
   * Stops the daemon. The UI listener and the ingest listener stop first, so no new spans arrive.
   * Then the span writer drains its queue. Last, the audit summary stops and writes the counts
   * since its previous run. A failure of one part does not stop the others. A second call has no
   * effect and returns the result of the first stop. A call from a different thread during a stop
   * waits until that stop ends.
   * @return true if all parts stopped and the writer recorded no error and no lost span during the
   *         stop
   */
  synchronized boolean stop() {
    if (stopping) {
      return stopClean;
    }
    stopping = true;
    stopBegun = true;
    running = false;
    ServerStats.Snapshot before = stats.snapshot();
    boolean clean = true;
    try {
      for (int i = parts.size() - 1; i >= 0; i--) {
        Part part = parts.get(i);
        try {
          part.stop();
        } catch (Exception | Error e) {
          clean = false;
          LOGGER.warn("A part of the trace server did not stop cleanly", e);
        }
      }
      if (auditScheduler != null) {
        auditScheduler.shutdownNow();
        try {
          auditScheduler.awaitTermination(auditPeriodMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        audit.run();
      }
      ServerStats.Snapshot after = stats.snapshot();
      long errors = after.getWriterErrors() - before.getWriterErrors();
      long lost = after.getSpansLost() - before.getSpansLost();
      if (errors > 0 || lost > 0) {
        clean = false;
        LOGGER.warn("The span writer had {} errors and lost {} spans during the stop", errors,
          lost);
      }
      if (starting) {
        LOGGER.info(clean ? "The trace server stopped" : "The trace server stopped with errors");
      }
    } finally {
      stopClean = clean;
      stopped.countDown();
    }
    return clean;
  }

  /** Returns true if a stop began and did not end. The method does not wait for the stop. */
  boolean isStopInProgress() {
    return stopBegun && !isStopped();
  }

  /**
   * Describes the data that a halt loses now. The method does not wait for the stop, so the values
   * are approximate.
   */
  String describeLoss() {
    WriterPart w = writer;
    int minutes = w == null ? -1 : w.openRollupMinutes();
    return stats.snapshot().getQueueDepth() + " spans on the writer queue and "
      + (minutes < 0 ? "an unknown number of" : String.valueOf(minutes))
      + " minutes of operation rollups in memory";
  }

  /** Waits until a stop ends. */
  void awaitStop() throws InterruptedException {
    stopped.await();
  }

  /** Returns true if the start ended and no stop began. */
  synchronized boolean isRunning() {
    return running;
  }

  /**
   * Returns true if the start has no more work that can block. The start failed, or the daemon
   * runs. The method does not take the lock of the server.
   */
  boolean isStartEnded() {
    return startEnded;
  }

  /** Returns true if a stop ended. */
  boolean isStopped() {
    return stopped.getCount() == 0;
  }

  ServerStats stats() {
    return stats;
  }

  /** Returns the ingest port, or -1 before the start. */
  synchronized int ingestPort() {
    return ingest == null ? -1 : ingest.port();
  }

  /** Returns the UI port, or -1 before the start. */
  synchronized int uiPort() {
    return ui == null ? -1 : ui.port();
  }

  /** Makes the production parts. */
  static class DefaultComponents implements Components {

    /**
     * Logs in from the keytab. The Hadoop login resolves {@code _HOST} in the principal to the
     * local host name. The Hadoop login does nothing when Hadoop security is off, so the method
     * refuses that case.
     */
    @Override
    public void login(Configuration conf) throws IOException {
      UserGroupInformation.setConfiguration(conf);
      if (!UserGroupInformation.isSecurityEnabled()) {
        throw new IllegalArgumentException("HBase security is on, but Hadoop security is off. "
          + "Set hadoop.security.authentication to kerberos.");
      }
      SecurityUtil.login(conf, TraceServerConfig.KERBEROS_KEYTAB_KEY,
        TraceServerConfig.KERBEROS_PRINCIPAL_KEY);
      LOGGER.info("The trace server logged in as {}",
        UserGroupInformation.getCurrentUser().getUserName());
    }

    @Override
    public SchemaInitializer.Check checkSchema(Configuration conf) throws SQLException {
      try (Connection connection = DriverManager.getConnection(TraceServerConfig.jdbcUrl(conf),
        TraceServerConfig.connectionProperties())) {
        return new SchemaInitializer(connection).check();
      }
    }

    @Override
    public WriterPart writer(Configuration conf, ServerStats stats, Clock clock) {
      return new WriterAdapter(new SpanWriter(conf, stats, clock));
    }

    @Override
    public Part ingest(Configuration conf, SpanSink sink, ServerStats stats, Clock clock)
      throws IOException {
      IngestServer server = new IngestServer(conf, sink, stats, clock);
      return new Part() {
        @Override
        public void start() throws IOException {
          server.start();
        }

        @Override
        public void stop() throws IOException {
          server.close();
        }

        @Override
        public int port() {
          return server.getPort();
        }
      };
    }

    @Override
    public Part ui(Configuration conf, Clock clock, ServerStats stats, SpanSink sink)
      throws IOException {
      return uiPart(new UiServer(conf, clock, stats, sink));
    }

    /** Returns a UI listener as a part. */
    static Part uiPart(UiServer server) {
      return new Part() {
        private boolean started;

        @Override
        public void start() throws IOException {
          server.start();
          started = true;
        }

        @Override
        public void stop() throws Exception {
          server.stop();
        }

        @Override
        public int port() {
          return started ? server.getPort() : -1;
        }
      };
    }

    @Override
    public Runnable audit(ServerStats stats) {
      return new IngestAuditSummary(stats,
        LoggerFactory.getLogger(TraceServerConfig.AUDIT_LOGGER_NAME));
    }
  }

  /** The span writer as a part. */
  static final class WriterAdapter implements WriterPart {
    private final SpanWriter writer;

    WriterAdapter(SpanWriter writer) {
      this.writer = writer;
    }

    @Override
    public void start() throws SQLException {
      writer.start();
    }

    /** A writer thread that does not end makes the stop fail, because it can still hold spans. */
    @Override
    public void stop() {
      if (!writer.shutdown()) {
        throw new IllegalStateException("The span writer thread did not end in time");
      }
    }

    @Override
    public int offer(String ingestPrincipal, List<SpanRecord> spans) {
      return writer.offer(ingestPrincipal, spans);
    }

    @Override
    public void markDeleted(byte[] traceId) {
      writer.markDeleted(traceId);
    }

    @Override
    public void markDeleted(List<byte[]> traceIds) {
      writer.markDeleted(traceIds);
    }

    @Override
    public int openRollupMinutes() {
      return writer.openRollupMinutes();
    }
  }
}
