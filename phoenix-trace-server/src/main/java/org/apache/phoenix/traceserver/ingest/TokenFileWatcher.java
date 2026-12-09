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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.apache.phoenix.traceserver.IngestTokens;
import org.apache.phoenix.traceserver.model.Clock;
import org.apache.phoenix.traceserver.model.ServerStats;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Holds the current bearer tokens and reloads the token file when it changes.
 * <p>
 * A poll examines the file at most once in each reload interval on the clock. A change of the
 * modification time, the size, the file key, the owner or the permissions starts a reload. A
 * rewrite of the token file renames a new file over the old one, so the file key changes also
 * within one second.
 * <p>
 * A reload refuses a file that allows access by group or others. It also refuses a file with an
 * owner other than root or the user of this process. Such a file revokes every token, as a deleted
 * file does, because a different user can have read or changed the tokens. The tokens come back
 * only when a later poll finds a change of the file that passes the checks.
 * <p>
 * A reload that fails for a different reason keeps the old tokens. Examples are a read error and a
 * file that does not parse. The next poll tries the reload again, so a transient read error does
 * not hide a change. The watcher counts and audits a failure only once until the file or the error
 * changes. A file that no longer exists gives an empty token set, so a deleted file revokes every
 * token. The audit log names the added and removed tokens, never a token value or digest.
 * <p>
 * At start, a missing file gives an empty set with a warning, and a file that fails a check stops
 * the start.
 */
public final class TokenFileWatcher implements Supplier<IngestTokens> {

  private static final Logger LOGGER = LoggerFactory.getLogger(TokenFileWatcher.class);

  private final Path file;
  private final Clock clock;
  private final long intervalNanos;
  private final ServerStats stats;
  private final Logger audit;
  private final UserPrincipal processUser;
  private final Reader reader;
  private volatile IngestTokens current;
  private FileState lastState;
  private long lastPollNanos;
  private Object failedState;
  private String failedReason;

  /** The failed state of a file whose attributes cannot be read. */
  private static final Object UNREADABLE = new Object();

  /** Reads the tokens of a file. Tests supply a reader that fails, to make a failure that ends. */
  interface Reader {
    IngestTokens read(Path file) throws IOException;
  }

  private TokenFileWatcher(Path file, Clock clock, long intervalMs, ServerStats stats, Logger audit,
    UserPrincipal processUser, Reader reader) {
    this.file = file;
    this.clock = clock;
    this.intervalNanos = TimeUnit.MILLISECONDS.toNanos(intervalMs);
    this.stats = stats;
    this.audit = audit;
    this.processUser = processUser;
    this.reader = reader;
  }

  /**
   * Loads the token file and makes a watcher.
   * @param intervalMs the shortest time between two examinations of the file
   * @throws IOException if the file fails a check or is not valid
   */
  public static TokenFileWatcher open(Path file, Clock clock, long intervalMs, ServerStats stats,
    Logger audit) throws IOException {
    return open(file, clock, intervalMs, stats, audit, IngestTokens.processUser());
  }

  /** Loads the token file and makes a watcher that trusts the files of the given user. */
  static TokenFileWatcher open(Path file, Clock clock, long intervalMs, ServerStats stats,
    Logger audit, UserPrincipal processUser) throws IOException {
    return open(file, clock, intervalMs, stats, audit, processUser, IngestTokens::load);
  }

  /** Loads the token file and makes a watcher that reads the file with the given reader. */
  static TokenFileWatcher open(Path file, Clock clock, long intervalMs, ServerStats stats,
    Logger audit, UserPrincipal processUser, Reader reader) throws IOException {
    Objects.requireNonNull(file, "file");
    Objects.requireNonNull(processUser, "processUser");
    Objects.requireNonNull(reader, "reader");
    Objects.requireNonNull(clock, "clock");
    Objects.requireNonNull(stats, "stats");
    Objects.requireNonNull(audit, "audit");
    if (intervalMs <= 0) {
      throw new IllegalArgumentException("The reload interval must be positive");
    }
    TokenFileWatcher watcher =
      new TokenFileWatcher(file, clock, intervalMs, stats, audit, processUser, reader);
    FileState state = FileState.read(file);
    if (state == null) {
      LOGGER.warn("The ingest token file {} does not exist. No bearer token is valid until an "
        + "operator creates a token.", file);
      watcher.current = IngestTokens.empty(file);
    } else {
      watcher.current = watcher.load(state);
    }
    // The lock gives the first state to every later poll, from any thread.
    synchronized (watcher) {
      watcher.lastState = state;
      watcher.lastPollNanos = clock.nanoTime();
    }
    audit.info("Ingest token file loaded: file={} tokens={}", file, watcher.current.names());
    return watcher;
  }

  /** Returns the current tokens. */
  @Override
  public IngestTokens get() {
    return current;
  }

  /** Examines the file if the reload interval has passed, and reloads it if it changed. */
  public synchronized void poll() {
    long now = clock.nanoTime();
    if (now - lastPollNanos < intervalNanos) {
      return;
    }
    lastPollNanos = now;
    FileState state;
    try {
      state = FileState.read(file);
    } catch (IOException e) {
      failed(UNREADABLE, e);
      return;
    }
    if (Objects.equals(state, lastState)) {
      clearFailure();
      return;
    }
    IngestTokens next;
    try {
      next = state == null ? IngestTokens.empty(file) : load(state);
    } catch (IngestTokens.UntrustedFileException e) {
      revoke(state, e);
      return;
    } catch (IOException | RuntimeException e) {
      // The state stays new, so the next poll tries the reload again.
      failed(state, e);
      return;
    }
    lastState = state;
    clearFailure();
    IngestTokens old = current;
    current = next;
    stats.tokenFileReloaded();
    audit.info("Ingest token file reloaded: file={} added={} removed={}", file,
      difference(next.names(), old.names()), difference(old.names(), next.names()));
  }

  /**
   * Revokes every token after a file failed the owner or the permission check. The state of that
   * file becomes the last state. Thus only a later change of the file can load tokens again, also
   * when the change restores the old attributes.
   */
  private void revoke(FileState state, IngestTokens.UntrustedFileException e) {
    lastState = state;
    clearFailure();
    IngestTokens old = current;
    current = IngestTokens.empty(file);
    stats.tokenFileReloadFailed();
    // The message shows the path, the owner names and the fix only.
    audit.warn("Ingest token file is not trusted: file={} reason={}. Every token is revoked:"
      + " removed={}", file, e.getMessage(), old.names());
  }

  private IngestTokens load(FileState state) throws IOException {
    IngestTokens.checkTrusted(file, state.owner, processUser);
    return reader.read(file);
  }

  /** Counts and audits a failure, unless the same failure of the same file state came last. */
  private void failed(Object state, Exception e) {
    String reason = e.getClass().getName() + ": " + e.getMessage();
    if (failedReason != null && Objects.equals(state, failedState) && reason.equals(failedReason)) {
      return;
    }
    failedState = state;
    failedReason = reason;
    stats.tokenFileReloadFailed();
    // The messages of the token file show the path, line numbers and names only.
    audit.warn("Ingest token file reload failed: file={} reason={}. The old tokens stay valid.",
      file, e.getMessage());
  }

  private void clearFailure() {
    failedState = null;
    failedReason = null;
  }

  private static List<String> difference(List<String> a, List<String> b) {
    List<String> result = new ArrayList<>(a);
    result.removeAll(b);
    return result;
  }

  /** The attributes of the token file that show a change. */
  private static final class FileState {
    private final FileTime modified;
    private final long size;
    private final Object fileKey;
    private final UserPrincipal owner;
    private final Set<PosixFilePermission> permissions;

    private FileState(PosixFileAttributes attributes) {
      this.modified = attributes.lastModifiedTime();
      this.size = attributes.size();
      this.fileKey = attributes.fileKey();
      this.owner = attributes.owner();
      this.permissions = attributes.permissions();
    }

    /** Returns the state of the file, or null if the file does not exist. */
    private static FileState read(Path file) throws IOException {
      try {
        return new FileState(Files.readAttributes(file, PosixFileAttributes.class));
      } catch (NoSuchFileException e) {
        return null;
      } catch (UnsupportedOperationException e) {
        throw new IOException("The file system of " + file + " has no POSIX file permissions", e);
      }
    }

    @Override
    public boolean equals(Object o) {
      if (!(o instanceof FileState)) {
        return false;
      }
      FileState other = (FileState) o;
      return modified.equals(other.modified) && size == other.size
        && Objects.equals(fileKey, other.fileKey) && owner.equals(other.owner)
        && permissions.equals(other.permissions);
    }

    @Override
    public int hashCode() {
      return Objects.hash(modified, size, fileKey, owner, permissions);
    }
  }
}
