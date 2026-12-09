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
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.apache.hadoop.conf.Configuration;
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
      assertUsage(run(help));
      assertFalse(err().contains("ERROR"));
    }
  }

  @Test
  public void testUnknownCommandPrintsUsage() throws Exception {
    assertUsage(run("bogus"));
    assertTrue(err(), err().contains("Unknown command: bogus"));
  }

  @Test
  public void testServeIsNotAvailable() throws Exception {
    assertEquals(TraceServerMain.EXIT_USAGE, run("serve"));
    assertTrue(err(), err().contains("not available"));
    assertEquals("", out());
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
