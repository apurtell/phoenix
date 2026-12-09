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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.IntConsumer;
import org.apache.hadoop.conf.Configuration;
import org.apache.phoenix.traceserver.model.Clock;
import org.apache.phoenix.traceserver.model.ServerStats;
import org.apache.phoenix.traceserver.model.SpanRecord;
import org.apache.phoenix.traceserver.model.SpanSink;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class TraceServerMainTest {

  @Rule
  public TemporaryFolder folder = new TemporaryFolder();

  private Configuration conf;
  private ByteArrayOutputStream outBytes;
  private ByteArrayOutputStream errBytes;
  private Path file;

  @Before
  public void setUp() throws IOException {
    conf = new Configuration(false);
    // The token commands refuse a directory that group or others can write, so the test does not
    // depend on the umask.
    Files.setPosixFilePermissions(folder.getRoot().toPath(),
      PosixFilePermissions.fromString("rwx------"));
    file = folder.getRoot().toPath().resolve("tokens");
  }

  private int run(String... args) throws UnsupportedEncodingException {
    outBytes = new ByteArrayOutputStream();
    errBytes = new ByteArrayOutputStream();
    PrintStream out = new PrintStream(outBytes, true, "UTF-8");
    PrintStream err = new PrintStream(errBytes, true, "UTF-8");
    return new TraceServerMain(conf, out, err).run(args);
  }

  private String out() {
    return new String(outBytes.toByteArray(), StandardCharsets.UTF_8);
  }

  private String err() {
    return new String(errBytes.toByteArray(), StandardCharsets.UTF_8);
  }

  private void assertUsage(int status) {
    assertEquals(TraceServerMain.EXIT_USAGE, status);
    assertTrue(err(), err().contains(TraceServerMain.USAGE));
    assertEquals("", out());
  }

  @Test
  public void testNoArgumentsPrintsUsage() throws Exception {
    assertUsage(run());
    assertTrue(err().contains("No command"));
    assertUsage(new TraceServerMain(conf, new PrintStream(outBytes = new ByteArrayOutputStream()),
      new PrintStream(errBytes = new ByteArrayOutputStream())).run(null));
  }

  @Test
  public void testHelpPrintsUsage() throws Exception {
    for (String help : new String[] { "help", "-h", "--help" }) {
      assertEquals(TraceServerMain.EXIT_OK, run(help));
      assertEquals(TraceServerMain.USAGE, out());
      assertEquals("", err());
    }
  }

  @Test
  public void testUnknownCommandPrintsUsage() throws Exception {
    assertUsage(run("bogus"));
    assertTrue(err(), err().contains("Unknown command: bogus"));
  }

  /** Records the hooks that serve adds and removes. */
  private static final class FakeHooks implements TraceServerMain.ShutdownHooks {
    final List<Thread> added = new CopyOnWriteArrayList<>();
    final List<Thread> removed = new CopyOnWriteArrayList<>();
    final List<IntConsumer> signals = new CopyOnWriteArrayList<>();
    final List<Integer> halts = new CopyOnWriteArrayList<>();

    @Override
    public void add(Thread hook) {
      added.add(hook);
    }

    @Override
    public void remove(Thread hook) {
      removed.add(hook);
    }

    @Override
    public void onStopSignal(IntConsumer handler) {
      signals.add(handler);
    }

    @Override
    public void halt(int status) {
      halts.add(status);
    }
  }

  /** A writer whose stop runs a task with the server statistics. */
  private interface WriterStop {
    void run(ServerStats stats) throws Exception;
  }

  /** Daemon parts that do nothing. A non-null failure fails the UI start. */
  private static TraceServer.Components components(String uiFailure) {
    return components(uiFailure, stats -> {
    }, -1);
  }

  /**
   * Daemon parts that do nothing, except that the writer stop runs a task. The writer reports the
   * given number of open rollup minutes.
   */
  private static TraceServer.Components components(String uiFailure, WriterStop writerStop,
    int openMinutes) {
    return new TraceServer.Components() {
      @Override
      public void login(Configuration c) {
      }

      @Override
      public SchemaInitializer.Check checkSchema(Configuration c) {
        return new SchemaInitializer.Check(Collections.emptyList(), Collections.emptyList());
      }

      @Override
      public TraceServer.WriterPart writer(Configuration c, ServerStats stats, Clock clock) {
        return new TraceServer.WriterPart() {
          @Override
          public void start() {
          }

          @Override
          public void stop() throws Exception {
            writerStop.run(stats);
          }

          @Override
          public int openRollupMinutes() {
            return openMinutes;
          }

          @Override
          public int offer(String ingestPrincipal, List<SpanRecord> spans) {
            return 0;
          }

          @Override
          public void markDeleted(byte[] traceId) {
          }
        };
      }

      @Override
      public TraceServer.Part ingest(Configuration c, SpanSink sink, ServerStats stats,
        Clock clock) {
        return part(null);
      }

      @Override
      public TraceServer.Part ui(Configuration c, Clock clock, ServerStats stats, SpanSink sink) {
        return part(uiFailure);
      }

      @Override
      public Runnable audit(ServerStats stats) {
        return () -> {
        };
      }
    };
  }

  /** Daemon parts that do nothing, except that the schema check blocks until a release. */
  private static TraceServer.Components blockingCheck(CountDownLatch inCheck,
    CountDownLatch release) {
    TraceServer.Components base = components(null);
    return new TraceServer.Components() {
      @Override
      public void login(Configuration c) throws IOException {
        base.login(c);
      }

      @Override
      public SchemaInitializer.Check checkSchema(Configuration c) throws SQLException {
        inCheck.countDown();
        try {
          assertTrue(release.await(30, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        return base.checkSchema(c);
      }

      @Override
      public TraceServer.WriterPart writer(Configuration c, ServerStats stats, Clock clock) {
        return base.writer(c, stats, clock);
      }

      @Override
      public TraceServer.Part ingest(Configuration c, SpanSink sink, ServerStats stats, Clock clock)
        throws IOException {
        return base.ingest(c, sink, stats, clock);
      }

      @Override
      public TraceServer.Part ui(Configuration c, Clock clock, ServerStats stats, SpanSink sink)
        throws IOException {
        return base.ui(c, clock, stats, sink);
      }

      @Override
      public Runnable audit(ServerStats stats) {
        return base.audit(stats);
      }
    };
  }

  private static TraceServer.Part part(String failure) {
    return new TraceServer.Part() {
      @Override
      public void start() throws IOException {
        if (failure != null) {
          throw new IOException(failure);
        }
      }

      @Override
      public void stop() {
      }
    };
  }

  private TraceServerMain serveMain(Function<Configuration, TraceServer> servers, FakeHooks hooks)
    throws UnsupportedEncodingException {
    outBytes = new ByteArrayOutputStream();
    errBytes = new ByteArrayOutputStream();
    return new TraceServerMain(conf, new PrintStream(outBytes, true, "UTF-8"),
      new PrintStream(errBytes, true, "UTF-8"), new SecureRandom(), servers, hooks);
  }

  @Test
  public void testServeRunsUntilShutdownHook() throws Exception {
    FakeHooks hooks = new FakeHooks();
    AtomicReference<TraceServer> server = new AtomicReference<>();
    AtomicReference<Configuration> seen = new AtomicReference<>();
    TraceServerMain main = serveMain(c -> {
      seen.set(c);
      server.set(new TraceServer(c, components(null), Clock.SYSTEM, 3_600_000L));
      return server.get();
    }, hooks);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<Integer> status =
        executor.submit(() -> main.run(new String[] { "serve", "--jdbc-url", "jdbc:x:y" }));
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
      while ((server.get() == null || !server.get().isRunning()) && System.nanoTime() < deadline) {
        Thread.sleep(5);
      }
      assertTrue(server.get().isRunning());
      assertEquals(1, hooks.added.size());
      assertTrue(hooks.removed.isEmpty());
      // The JVM runs the hook on a signal.
      hooks.added.get(0).run();
      assertEquals(TraceServerMain.EXIT_OK, (int) status.get(30, TimeUnit.SECONDS));
    } finally {
      executor.shutdownNow();
    }
    assertEquals(hooks.added, hooks.removed);
    // A clean stop in the hook leaves the exit status to the JVM.
    assertTrue(hooks.halts.isEmpty());
    assertTrue(server.get().isStopped());
    assertEquals("jdbc:x:y", seen.get().get(TraceServerConfig.JDBC_URL_KEY));
    // The command option does not change the configuration of the caller.
    assertEquals(null, conf.get(TraceServerConfig.JDBC_URL_KEY));
    assertEquals("", out());
  }

  @Test
  public void testServeStopsOnSignal() throws Exception {
    FakeHooks hooks = new FakeHooks();
    AtomicReference<TraceServer> server = new AtomicReference<>();
    TraceServerMain main = serveMain(c -> {
      server.set(new TraceServer(c, components(null), Clock.SYSTEM, 3_600_000L));
      return server.get();
    }, hooks);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<Integer> status = executor.submit(() -> main.run(new String[] { "serve" }));
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
      while ((server.get() == null || !server.get().isRunning()) && System.nanoTime() < deadline) {
        Thread.sleep(5);
      }
      assertTrue(server.get().isRunning());
      assertEquals(1, hooks.signals.size());
      // The handler stops the server before the JVM runs any shutdown hook.
      hooks.signals.get(0).accept(15);
      assertTrue(server.get().isStopped());
      // A signal after the stop has no effect.
      hooks.signals.get(0).accept(2);
      assertEquals(TraceServerMain.EXIT_OK, (int) status.get(30, TimeUnit.SECONDS));
    } finally {
      executor.shutdownNow();
    }
    assertEquals(hooks.added, hooks.removed);
    assertTrue(hooks.halts.isEmpty());
    // A JVM without the signal name keeps the shutdown hook as the only stop.
    assertFalse(TraceServerMain.installSignalHandler("NO-SUCH-SIGNAL", n -> {
    }));
  }

  /** Starts serve on the executor and waits until the server runs. */
  private Future<Integer> startServe(ExecutorService executor, TraceServerMain main,
    AtomicReference<TraceServer> server) throws InterruptedException {
    Future<Integer> status = executor.submit(() -> main.run(new String[] { "serve" }));
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while ((server.get() == null || !server.get().isRunning()) && System.nanoTime() < deadline) {
      Thread.sleep(5);
    }
    assertTrue(server.get().isRunning());
    return status;
  }

  @Test
  public void testServeExitsWithFailureWhenTheStopLosesSpans() throws Exception {
    FakeHooks hooks = new FakeHooks();
    AtomicReference<TraceServer> server = new AtomicReference<>();
    TraceServerMain main = serveMain(c -> {
      server.set(new TraceServer(c, components(null, stats -> stats.writerError(3), -1),
        Clock.SYSTEM, 3_600_000L));
      return server.get();
    }, hooks);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<Integer> status = startServe(executor, main, server);
      hooks.signals.get(0).accept(15);
      assertEquals(TraceServerMain.EXIT_FAILURE, (int) status.get(30, TimeUnit.SECONDS));
    } finally {
      executor.shutdownNow();
    }
    assertTrue(server.get().isStopped());
    assertTrue(hooks.halts.isEmpty());
  }

  @Test
  public void testServeExitsWithFailureWhenAPartStopFails() throws Exception {
    FakeHooks hooks = new FakeHooks();
    AtomicReference<TraceServer> server = new AtomicReference<>();
    TraceServerMain main = serveMain(c -> {
      server.set(new TraceServer(c, components(null, stats -> {
        throw new IOException("stop failed");
      }, -1), Clock.SYSTEM, 3_600_000L));
      return server.get();
    }, hooks);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<Integer> status = startServe(executor, main, server);
      // The shutdown hook path gives the same status as a signal. The hook also halts the JVM
      // with that status, because the JVM shutdown does not wait for serve to return.
      hooks.added.get(0).run();
      assertEquals(Collections.singletonList(TraceServerMain.EXIT_FAILURE), hooks.halts);
      assertEquals(TraceServerMain.EXIT_FAILURE, (int) status.get(30, TimeUnit.SECONDS));
    } finally {
      executor.shutdownNow();
    }
    assertTrue(err().contains("stopped with errors during the JVM shutdown"));
  }

  @Test
  public void testSecondSignalDuringTheStopHalts() throws Exception {
    FakeHooks hooks = new FakeHooks();
    AtomicReference<TraceServer> server = new AtomicReference<>();
    CountDownLatch inStop = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    TraceServerMain main = serveMain(c -> {
      server.set(new TraceServer(c, components(null, stats -> {
        stats.setQueueDepthSupplier(() -> 42L);
        inStop.countDown();
        assertTrue(release.await(30, TimeUnit.SECONDS));
      }, 4), Clock.SYSTEM, 3_600_000L));
      return server.get();
    }, hooks);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<Integer> status = startServe(executor, main, server);
      // The JVM runs each signal handler on a new thread.
      Future<?> first = executor.submit(() -> hooks.signals.get(0).accept(15));
      assertTrue(inStop.await(30, TimeUnit.SECONDS));
      assertTrue(server.get().isStopInProgress());
      hooks.signals.get(0).accept(15);
      assertEquals(Collections.singletonList(TraceServerMain.EXIT_FAILURE), hooks.halts);
      assertTrue(err(), err().contains("42 spans on the writer queue"));
      assertTrue(err(), err().contains("4 minutes of operation rollups"));
      // The fake halt returns, so the first stop can end.
      release.countDown();
      first.get(30, TimeUnit.SECONDS);
      assertEquals(TraceServerMain.EXIT_OK, (int) status.get(30, TimeUnit.SECONDS));
    } finally {
      release.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  public void testSignalDuringAHookStopHalts() throws Exception {
    FakeHooks hooks = new FakeHooks();
    AtomicReference<TraceServer> server = new AtomicReference<>();
    CountDownLatch inStop = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    TraceServerMain main = serveMain(c -> {
      server.set(new TraceServer(c, components(null, stats -> {
        inStop.countDown();
        assertTrue(release.await(30, TimeUnit.SECONDS));
      }, -1), Clock.SYSTEM, 3_600_000L));
      return server.get();
    }, hooks);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<Integer> status = startServe(executor, main, server);
      Future<?> hook = executor.submit(hooks.added.get(0));
      assertTrue(inStop.await(30, TimeUnit.SECONDS));
      hooks.signals.get(0).accept(2);
      assertEquals(Collections.singletonList(TraceServerMain.EXIT_FAILURE), hooks.halts);
      assertTrue(err(), err().contains("an unknown number of minutes"));
      release.countDown();
      hook.get(30, TimeUnit.SECONDS);
      assertEquals(TraceServerMain.EXIT_OK, (int) status.get(30, TimeUnit.SECONDS));
    } finally {
      release.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  public void testSignalAfterTheStopOfABlockedStartHalts() throws Exception {
    FakeHooks hooks = new FakeHooks();
    AtomicReference<TraceServer> server = new AtomicReference<>();
    CountDownLatch inCheck = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    TraceServerMain main = serveMain(c -> {
      server.set(new TraceServer(c, blockingCheck(inCheck, release), Clock.SYSTEM, 3_600_000L));
      return server.get();
    }, hooks);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<Integer> status = executor.submit(() -> main.run(new String[] { "serve" }));
      assertTrue(inCheck.await(30, TimeUnit.SECONDS));
      // No part started, so the first signal stops the server at once.
      hooks.signals.get(0).accept(15);
      assertTrue(server.get().isStopped());
      assertTrue(hooks.halts.isEmpty());
      // The start still blocks, so serve cannot return. The next signal halts.
      hooks.signals.get(0).accept(15);
      assertEquals(Collections.singletonList(TraceServerMain.EXIT_FAILURE), hooks.halts);
      // The fake halt returns. The start then ends, and serve gives the result of the clean stop.
      release.countDown();
      assertEquals(TraceServerMain.EXIT_OK, (int) status.get(30, TimeUnit.SECONDS));
    } finally {
      release.countDown();
      executor.shutdownNow();
    }
    assertFalse(err(), err().contains("did not start"));
    assertEquals(hooks.added, hooks.removed);
    // After serve returns, a signal only logs.
    hooks.signals.get(0).accept(2);
    assertEquals(1, hooks.halts.size());
  }

  @Test
  public void testServeNeedsServerIdWithIngestPortZero() throws Exception {
    conf.setInt(TraceServerConfig.HTTP_PORT_KEY, 0);
    conf.setInt(TraceServerConfig.INGEST_PORT_KEY, 0);
    FakeHooks hooks = new FakeHooks();
    TraceServerMain main = serveMain(TraceServer::new, hooks);
    assertEquals(TraceServerMain.EXIT_FAILURE, main.run(new String[] { "serve" }));
    assertTrue(err(), err().contains(TraceServerConfig.INGEST_PORT_KEY));
    assertTrue(err(), err().contains(TraceServerConfig.SERVER_ID_KEY));
    assertEquals(hooks.added, hooks.removed);
  }

  @Test
  public void testServeStartFailureExitsWithFailure() throws Exception {
    FakeHooks hooks = new FakeHooks();
    AtomicReference<TraceServer> server = new AtomicReference<>();
    TraceServerMain main = serveMain(c -> {
      server.set(new TraceServer(c, components("no port"), Clock.SYSTEM, 3_600_000L));
      return server.get();
    }, hooks);
    assertEquals(TraceServerMain.EXIT_FAILURE, main.run(new String[] { "serve" }));
    assertTrue(err(), err().contains("ERROR: The trace server did not start: no port"));
    assertFalse(err(), err().contains(TraceServerMain.USAGE));
    assertEquals(1, hooks.added.size());
    assertEquals(hooks.added, hooks.removed);
    assertTrue(server.get().isStopped());
  }

  @Test
  public void testServeConfigurationFailureExitsWithFailure() throws Exception {
    FakeHooks hooks = new FakeHooks();
    TraceServerMain main = serveMain(c -> {
      throw new IllegalArgumentException("bad setting");
    }, hooks);
    assertEquals(TraceServerMain.EXIT_FAILURE, main.run(new String[] { "serve" }));
    assertTrue(err(), err().contains("bad setting"));
    assertTrue(hooks.added.isEmpty());
  }

  @Test
  public void testServeInterruptStopsServer() throws Exception {
    FakeHooks hooks = new FakeHooks();
    AtomicReference<TraceServer> server = new AtomicReference<>();
    TraceServerMain main = serveMain(c -> {
      server.set(new TraceServer(c, components(null), Clock.SYSTEM, 3_600_000L));
      return server.get();
    }, hooks);
    AtomicInteger status = new AtomicInteger(-1);
    Thread t = new Thread(() -> status.set(main.run(new String[] { "serve" })));
    t.start();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while ((server.get() == null || !server.get().isRunning()) && System.nanoTime() < deadline) {
      Thread.sleep(5);
    }
    t.interrupt();
    t.join(30_000);
    assertFalse(t.isAlive());
    assertEquals(TraceServerMain.EXIT_OK, status.get());
    assertTrue(server.get().isStopped());
    assertEquals(hooks.added, hooks.removed);
  }

  @Test
  public void testServeUsageErrors() throws Exception {
    assertUsage(run("serve", "extra"));
    assertTrue(err(), err().contains("Unexpected argument for serve: extra"));
    assertUsage(run("serve", "--bogus"));
    assertUsage(run("serve", "--jdbc-url"));
  }

  @Test
  public void testServeWithoutClusterFails() throws Exception {
    conf.set(TraceServerConfig.SERVER_ID_KEY, "test-server");
    conf.setInt(TraceServerConfig.HTTP_PORT_KEY, 0);
    conf.setInt(TraceServerConfig.INGEST_PORT_KEY, 0);
    TlsTestCerts certs = TlsTestCerts.create(folder.newFolder("tls"), "CN=localhost", "CN=client");
    conf.set(TraceServerConfig.INGEST_AUTHENTICATION_KEY, "mtls");
    certs.configureServer(conf, TraceServerConfig.INGEST_SSL_PREFIX);
    FakeHooks hooks = new FakeHooks();
    TraceServerMain main = serveMain(TraceServer::new, hooks);
    assertEquals(TraceServerMain.EXIT_FAILURE,
      main.run(new String[] { "serve", "--jdbc-url", "jdbc:no-such-driver:x" }));
    assertTrue(err(), err().contains("ERROR: The trace server did not start"));
    assertEquals(hooks.added, hooks.removed);
  }

  @Test
  public void testTokenCreatePrintsExactlyOneLine() throws Exception {
    assertEquals(TraceServerMain.EXIT_OK, run("token", "create", "rs", "--file", file.toString()));
    String printed = out();
    assertTrue(printed, printed.endsWith(System.lineSeparator()));
    String[] lines = printed.split("\\R", -1);
    assertEquals(Arrays.toString(lines), 2, lines.length);
    assertEquals("", lines[1]);
    String token = lines[0];
    assertEquals(43, token.length());
    assertFalse(err(), err().contains(token));
    assertEquals("rs", IngestTokens.load(file).verify(token));
    assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
  }

  @Test
  public void testTokenFileFromConfiguration() throws Exception {
    conf.set(TraceServerConfig.INGEST_TOKENS_FILE_KEY, file.toString());
    assertEquals(TraceServerMain.EXIT_OK, run("token", "create", "a"));
    assertEquals(TraceServerMain.EXIT_OK, run("token", "list"));
    assertEquals("a" + System.lineSeparator(), out());
    // The option has precedence over the configuration.
    Path other = folder.getRoot().toPath().resolve("other");
    assertEquals(TraceServerMain.EXIT_OK, run("token", "create", "b", "--file", other.toString()));
    assertEquals(Arrays.asList("a"), IngestTokens.load(file).names());
    assertEquals(Arrays.asList("b"), IngestTokens.load(other).names());
  }

  @Test
  public void testTokenWithoutFileIsUsageError() throws Exception {
    for (String[] args : new String[][] { { "token", "create", "a" }, { "token", "list" },
      { "token", "revoke", "a" } }) {
      assertUsage(run(args));
      assertTrue(err(), err().contains(TraceServerConfig.INGEST_TOKENS_FILE_KEY));
    }
  }

  @Test
  public void testTokenUsageErrors() throws Exception {
    String path = file.toString();
    assertUsage(run("token"));
    assertUsage(run("token", "rotate", "a", "--file", path));
    assertUsage(run("token", "create", "--file", path));
    assertUsage(run("token", "create", "a", "b", "--file", path));
    assertUsage(run("token", "create", "bad name", "--file", path));
    assertUsage(run("token", "list", "extra", "--file", path));
    assertUsage(run("token", "revoke", "--file", path));
    assertUsage(run("token", "list", "--bogus", "--file", path));
    assertUsage(run("token", "list", "--file"));
    assertFalse(Files.exists(file));
  }

  @Test
  public void testTokenCreateDuplicateFails() throws Exception {
    String path = file.toString();
    assertEquals(TraceServerMain.EXIT_OK, run("token", "create", "a", "--file", path));
    assertEquals(TraceServerMain.EXIT_FAILURE, run("token", "create", "a", "--file", path));
    assertEquals("", out());
    assertTrue(err(), err().contains("already exists"));
  }

  @Test
  public void testTokenListAndRevoke() throws Exception {
    String path = file.toString();
    assertEquals(TraceServerMain.EXIT_OK, run("token", "list", "--file", path));
    assertEquals("", out());
    run("token", "create", "a", "--file", path);
    run("token", "create", "b", "--file", path);
    assertEquals(TraceServerMain.EXIT_OK, run("token", "list", "--file", path));
    assertEquals("a" + System.lineSeparator() + "b" + System.lineSeparator(), out());
    assertEquals(TraceServerMain.EXIT_OK, run("token", "revoke", "a", "--file", path));
    assertEquals("", out());
    assertEquals(Arrays.asList("b"), IngestTokens.load(file).names());
    assertEquals(TraceServerMain.EXIT_FAILURE, run("token", "revoke", "a", "--file", path));
    assertTrue(err(), err().contains("No token"));
  }

  @Test
  public void testWideTokenFileGetsWarning() throws Exception {
    String path = file.toString();
    run("token", "create", "a", "--file", path);
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
    assertEquals(TraceServerMain.EXIT_OK, run("token", "list", "--file", path));
    assertTrue(err(), err().contains("WARNING"));
    assertTrue(err(), err().contains("chmod 600"));
    // A command that does not rewrite the file does not claim to fix the mode.
    assertEquals(TraceServerMain.EXIT_FAILURE, run("token", "revoke", "nosuch", "--file", path));
    assertTrue(err(), err().contains("chmod 600"));
    assertFalse(err(), err().contains("rewrote"));
    assertEquals(TraceServerMain.EXIT_FAILURE, run("token", "create", "a", "--file", path));
    assertTrue(err(), err().contains("chmod 600"));
    assertFalse(err(), err().contains("rewrote"));
    assertEquals("rw-r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
    assertEquals(TraceServerMain.EXIT_OK, run("token", "create", "b", "--file", path));
    assertTrue(err(), err().contains("rewrote it with mode 0600"));
    assertFalse(err(), err().contains("WARNING"));
    assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
    assertEquals(TraceServerMain.EXIT_OK, run("token", "list", "--file", path));
    assertFalse(err(), err().contains("WARNING"));
  }

  @Test
  public void testMalformedTokenFileFails() throws Exception {
    Files.write(file, Arrays.asList("not a token line"), StandardCharsets.UTF_8);
    assertEquals(TraceServerMain.EXIT_FAILURE, run("token", "list", "--file", file.toString()));
    assertTrue(err(), err().contains("Line 1"));
    assertFalse(err(), err().contains("not a token line"));
  }

  @Test
  public void testInitUsageErrors() throws Exception {
    assertUsage(run("init", "--retention-days", "0"));
    assertUsage(run("init", "--retention-days", "x"));
    assertUsage(run("init", "--retention-days"));
    assertUsage(run("init", "extra"));
    assertUsage(run("init", "--bogus"));
  }

  @Test
  public void testInitUsesConfiguredJdbcUrl() throws IOException {
    // No driver accepts these URLs, so the error names the URL that init used.
    conf.set(TraceServerConfig.JDBC_URL_KEY, "jdbc:none:configured");
    assertEquals(TraceServerMain.EXIT_FAILURE, run("init"));
    assertTrue(err(), err().contains("jdbc:none:configured"));
    assertEquals(TraceServerMain.EXIT_FAILURE, run("init", "--jdbc-url", "jdbc:none:option"));
    assertTrue(err(), err().contains("jdbc:none:option"));
    assertFalse(err(), err().contains("jdbc:none:configured"));
  }

  @Test
  public void testInitBadConfiguredRetentionFails() throws IOException {
    conf.set(TraceServerConfig.RETENTION_DAYS_KEY, "-3");
    assertEquals(TraceServerMain.EXIT_FAILURE, run("init"));
    assertTrue(err(), err().contains(TraceServerConfig.RETENTION_DAYS_KEY));
    assertFalse(err(), err().contains(TraceServerMain.USAGE));
  }

  @Test
  public void testUnsafeTokenDirectoryFailsWithoutToken() throws Exception {
    String path = file.toString();
    assertEquals(TraceServerMain.EXIT_OK, run("token", "create", "a", "--file", path));
    List<String> before = Files.readAllLines(file, StandardCharsets.UTF_8);
    Set<String> names = new HashSet<>(Arrays.asList(folder.getRoot().list()));
    Files.setPosixFilePermissions(folder.getRoot().toPath(),
      PosixFilePermissions.fromString("rwxrwx---"));
    assertEquals(TraceServerMain.EXIT_FAILURE, run("token", "create", "b", "--file", path));
    assertEquals("", out());
    assertTrue(err(), err().contains("ERROR"));
    assertTrue(err(), err().contains("group or others"));
    assertEquals(TraceServerMain.EXIT_FAILURE, run("token", "revoke", "a", "--file", path));
    assertTrue(err(), err().contains("group or others"));
    assertEquals(before, Files.readAllLines(file, StandardCharsets.UTF_8));
    assertEquals(names, new HashSet<>(Arrays.asList(folder.getRoot().list())));
    // A command that only reads the file still works.
    assertEquals(TraceServerMain.EXIT_OK, run("token", "list", "--file", path));
    assertEquals("a" + System.lineSeparator(), out());
  }
}
