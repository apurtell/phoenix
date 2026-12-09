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
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.phoenix.traceserver.IngestTokens;
import org.apache.phoenix.traceserver.model.ManualClock;
import org.apache.phoenix.traceserver.model.ServerStats;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.Mockito;
import org.mockito.invocation.Invocation;
import org.slf4j.Logger;

public class TokenFileWatcherTest {

  private static final long INTERVAL_MS = 1000;

  @Rule
  public TemporaryFolder folder = new TemporaryFolder();

  private final ManualClock clock = new ManualClock(1000L);
  private final ServerStats stats = new ServerStats(clock);
  private final Logger audit = mock(Logger.class);
  private Path file;
  private long mtime = 1_000_000_000L;

  @Before
  public void setUp() {
    file = folder.getRoot().toPath().resolve("tokens");
  }

  /** Writes the token file with one line for each token, as a rename over the old file. */
  private void write(String perms, String... names) throws IOException {
    StringBuilder sb = new StringBuilder("# tokens\n");
    for (String name : names) {
      sb.append(name).append(":").append(IngestTokens.sha256Hex("token-" + name)).append("\n");
    }
    writeText(perms, sb.toString());
  }

  private void writeText(String perms, String text) throws IOException {
    Path tmp = folder.getRoot().toPath().resolve("tokens.tmp");
    Files.write(tmp, text.getBytes(StandardCharsets.UTF_8));
    Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString(perms));
    // Each write has a new modification time, so a change shows also on a coarse clock.
    mtime += 10_000;
    Files.setLastModifiedTime(tmp, FileTime.fromMillis(mtime));
    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
  }

  private TokenFileWatcher open() throws IOException {
    return TokenFileWatcher.open(file, clock, INTERVAL_MS, stats, audit);
  }

  private void tick() {
    clock.advance(INTERVAL_MS, TimeUnit.MILLISECONDS);
  }

  private void assertNoSecretInAudit(String... names) {
    for (Invocation invocation : Mockito.mockingDetails(audit).getInvocations()) {
      for (Object argument : invocation.getArguments()) {
        String text = String.valueOf(argument);
        for (String name : names) {
          assertTrue(text, !text.contains("token-" + name));
          assertTrue(text, !text.contains(IngestTokens.sha256Hex("token-" + name)));
        }
      }
    }
  }

  @Test
  public void testReloadOnChange() throws IOException {
    write("rw-------", "a", "b");
    TokenFileWatcher watcher = open();
    assertEquals(Arrays.asList("a", "b"), watcher.get().names());
    assertEquals("a", watcher.get().verify("token-a"));
    verify(audit).info("Ingest token file loaded: file={} tokens={}", file,
      Arrays.asList("a", "b"));

    write("rw-------", "b", "c");
    // The poll waits for the interval.
    watcher.poll();
    assertEquals(Arrays.asList("a", "b"), watcher.get().names());
    tick();
    watcher.poll();
    assertEquals(Arrays.asList("b", "c"), watcher.get().names());
    assertEquals(null, watcher.get().verify("token-a"));
    assertEquals(1, stats.snapshot().getTokenReloads());
    verify(audit).info("Ingest token file reloaded: file={} added={} removed={}", file,
      Collections.singletonList("c"), Collections.singletonList("a"));

    // No change gives no reload.
    tick();
    watcher.poll();
    assertEquals(1, stats.snapshot().getTokenReloads());
    assertNoSecretInAudit("a", "b", "c");
  }

  private static final String UNTRUSTED =
    "Ingest token file is not trusted: file={} reason={}. Every token is revoked: removed={}";

  @Test
  public void testUntrustedFileRevokesAllTokens() throws IOException {
    write("rw-------", "a");
    TokenFileWatcher watcher = open();

    write("rw-r--r--", "b");
    tick();
    watcher.poll();
    assertTrue(watcher.get().names().isEmpty());
    assertEquals(null, watcher.get().verify("token-a"));
    assertEquals(null, watcher.get().verify("token-b"));
    assertEquals(1, stats.snapshot().getTokenReloadFailures());
    assertEquals(0, stats.snapshot().getTokenReloads());
    verify(audit).warn(eq(UNTRUSTED), eq(file), contains("0600"),
      eq(Collections.singletonList("a")));

    // The same file gives one failure only, and the tokens stay revoked.
    tick();
    watcher.poll();
    assertEquals(1, stats.snapshot().getTokenReloadFailures());
    assertTrue(watcher.get().names().isEmpty());

    // A fix of the mode loads the tokens of the file.
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    tick();
    watcher.poll();
    assertEquals(Collections.singletonList("b"), watcher.get().names());
    assertEquals(1, stats.snapshot().getTokenReloads());

    // A second bad mode revokes again. The tokens come back when the old mode returns.
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw----r--"));
    tick();
    watcher.poll();
    assertTrue(watcher.get().names().isEmpty());
    assertEquals(2, stats.snapshot().getTokenReloadFailures());
    verify(audit).warn(eq(UNTRUSTED), eq(file), contains("0600"),
      eq(Collections.singletonList("b")));
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    tick();
    watcher.poll();
    assertEquals(Collections.singletonList("b"), watcher.get().names());
    assertEquals(2, stats.snapshot().getTokenReloads());
    assertNoSecretInAudit("a", "b");
  }

  @Test
  public void testWrongOwnerRevokesAllTokens() throws IOException {
    // Root owns no file of the test, so any user other than the owner fails the owner check.
    UserPrincipal other = () -> "trace-test-other-user";
    TokenFileWatcher watcher = TokenFileWatcher.open(file, clock, INTERVAL_MS, stats, audit, other);
    write("rw-------", "a");
    tick();
    watcher.poll();
    assertTrue(watcher.get().names().isEmpty());
    assertEquals(1, stats.snapshot().getTokenReloadFailures());
    verify(audit).warn(eq(UNTRUSTED), eq(file), contains("trace-test-other-user"),
      eq(Collections.emptyList()));
    assertNoSecretInAudit("a");
  }

  @Test
  public void testParseErrorKeepsTheOldTokens() throws IOException {
    write("rw-------", "a");
    TokenFileWatcher watcher = open();

    writeText("rw-------", "not a token line\n");
    tick();
    watcher.poll();
    assertEquals(Collections.singletonList("a"), watcher.get().names());
    assertEquals("a", watcher.get().verify("token-a"));
    assertEquals(1, stats.snapshot().getTokenReloadFailures());
    verify(audit).warn(
      eq("Ingest token file reload failed: file={} reason={}. The old tokens " + "stay valid."),
      eq(file), anyString());
    verify(audit, never()).warn(eq(UNTRUSTED), Mockito.<Object> any(), Mockito.<Object> any(),
      Mockito.<Object> any());

    // The same bad file gives one failure only.
    tick();
    watcher.poll();
    assertEquals(1, stats.snapshot().getTokenReloadFailures());

    write("rw-------", "b");
    tick();
    watcher.poll();
    assertEquals(Collections.singletonList("b"), watcher.get().names());
    assertEquals(1, stats.snapshot().getTokenReloads());
    assertNoSecretInAudit("a", "b");
  }

  @Test
  public void testDeletedFileRevokesAllTokens() throws IOException {
    write("rw-------", "a");
    TokenFileWatcher watcher = open();
    Files.delete(file);
    tick();
    watcher.poll();
    assertTrue(watcher.get().names().isEmpty());
    assertEquals(null, watcher.get().verify("token-a"));
    assertEquals(1, stats.snapshot().getTokenReloads());

    // A new file gives new tokens.
    write("rw-------", "c");
    tick();
    watcher.poll();
    assertEquals(Collections.singletonList("c"), watcher.get().names());
  }

  @Test
  public void testMissingFileAtStart() throws IOException {
    TokenFileWatcher watcher = open();
    assertTrue(watcher.get().names().isEmpty());
    tick();
    watcher.poll();
    assertEquals(0, stats.snapshot().getTokenReloads());
    // A file that appears later gets the trust check before its tokens are valid.
    write("rw-r-----", "x");
    tick();
    watcher.poll();
    assertTrue(watcher.get().names().isEmpty());
    assertEquals(0, stats.snapshot().getTokenReloads());
    write("rw-------", "a");
    tick();
    watcher.poll();
    assertEquals(Collections.singletonList("a"), watcher.get().names());
  }

  @Test
  public void testUnsafeFileStopsTheStart() throws IOException {
    write("rw-r-----", "a");
    try {
      open();
      fail("A file that group can read must stop the start");
    } catch (IOException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("0600"));
    }
    verify(audit, never()).info(anyString(), Mockito.<Object> any(), Mockito.<Object> any());
  }

  @Test
  public void testFileThatCannotBeExamined() throws IOException {
    // Root can examine any file.
    Assume.assumeFalse("root".equals(System.getProperty("user.name")));
    write("rw-------", "a");
    TokenFileWatcher watcher = open();
    // A file in a directory that cannot be searched cannot be examined.
    Files.setPosixFilePermissions(folder.getRoot().toPath(),
      PosixFilePermissions.fromString("rw-------"));
    try {
      tick();
      watcher.poll();
    } finally {
      Files.setPosixFilePermissions(folder.getRoot().toPath(),
        PosixFilePermissions.fromString("rwx------"));
    }
    assertEquals(Collections.singletonList("a"), watcher.get().names());
    assertEquals(1, stats.snapshot().getTokenReloadFailures());

    // A lasting error counts once. After the error clears, a new error counts again.
    Files.setPosixFilePermissions(folder.getRoot().toPath(),
      PosixFilePermissions.fromString("rw-------"));
    try {
      tick();
      watcher.poll();
    } finally {
      Files.setPosixFilePermissions(folder.getRoot().toPath(),
        PosixFilePermissions.fromString("rwx------"));
    }
    assertEquals(1, stats.snapshot().getTokenReloadFailures());
    tick();
    watcher.poll();
    assertEquals(0, stats.snapshot().getTokenReloads());
    Files.setPosixFilePermissions(folder.getRoot().toPath(),
      PosixFilePermissions.fromString("rw-------"));
    try {
      tick();
      watcher.poll();
    } finally {
      Files.setPosixFilePermissions(folder.getRoot().toPath(),
        PosixFilePermissions.fromString("rwx------"));
    }
    assertEquals(2, stats.snapshot().getTokenReloadFailures());
  }

  @Test
  public void testTransientFailureIsRetried() throws IOException {
    write("rw-------", "a");
    // The reader fails once after the first load. Newer JDKs do not stop a file read on an
    // interrupt, so a failure of the reader is the only failure that ends on all JDKs.
    AtomicInteger reads = new AtomicInteger();
    TokenFileWatcher watcher = TokenFileWatcher.open(file, clock, INTERVAL_MS, stats, audit,
      IngestTokens.processUser(), f -> {
        if (reads.incrementAndGet() == 2) {
          throw new IOException("transient read failure");
        }
        return IngestTokens.load(f);
      });
    write("rw-------", "b");
    tick();
    watcher.poll();
    assertEquals(Collections.singletonList("a"), watcher.get().names());
    assertEquals(1, stats.snapshot().getTokenReloadFailures());
    // The file does not change, but the next poll reads it again and revokes the old token.
    tick();
    watcher.poll();
    assertEquals(Collections.singletonList("b"), watcher.get().names());
    assertEquals(1, stats.snapshot().getTokenReloads());
    assertEquals(1, stats.snapshot().getTokenReloadFailures());
  }

  @Test
  public void testIntervalMustBePositive() throws IOException {
    try {
      TokenFileWatcher.open(file, clock, 0, stats, audit);
      fail("The interval must be positive");
    } catch (IllegalArgumentException e) {
      assertEquals("The reload interval must be positive", e.getMessage());
    }
  }
}
