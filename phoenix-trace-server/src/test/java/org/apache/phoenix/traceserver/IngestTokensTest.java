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
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class IngestTokensTest {

  private static final Pattern LINE = Pattern.compile("[A-Za-z0-9._-]{1,64}:[0-9a-f]{64}");
  private static final Pattern BASE64URL = Pattern.compile("[A-Za-z0-9_-]{43}");

  @Rule
  public TemporaryFolder folder = new TemporaryFolder();

  private final SecureRandom random = new SecureRandom();
  private Path file;

  /** A user for the tests of the directory decision. Two users with the same name are equal. */
  private static final class TestUser implements UserPrincipal {
    private final String name;

    TestUser(String name) {
      this.name = name;
    }

    @Override
    public String getName() {
      return name;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof TestUser && ((TestUser) other).name.equals(name);
    }

    @Override
    public int hashCode() {
      return name.hashCode();
    }
  }

  private static final UserPrincipal SERVICE = new TestUser("phoenix");
  private static final UserPrincipal OTHER = new TestUser("mallory");
  private static final UserPrincipal ROOT = new TestUser("root");
  private static final Path SERVICE_DIR = Paths.get("/srv/phoenix");
  private static final Set<PosixFilePermission> MODE_0700 =
    PosixFilePermissions.fromString("rwx------");
  private static final Set<PosixFilePermission> MODE_0755 =
    PosixFilePermissions.fromString("rwxr-xr-x");

  @Before
  public void setUp() throws IOException {
    // The umask decides the mode of the temporary folder. The token commands refuse a directory
    // that group or others can write, so set a safe mode.
    Files.setPosixFilePermissions(folder.getRoot().toPath(), MODE_0700);
    file = folder.getRoot().toPath().resolve("tokens");
  }

  private static UserPrincipal decide(UserPrincipal dirOwner, Set<PosixFilePermission> mode,
    UserPrincipal caller, boolean root, UserPrincipal fileOwner) throws IOException {
    return IngestTokens.checkDirectory(SERVICE_DIR, dirOwner, mode,
      new IngestTokens.Caller(caller, root), fileOwner);
  }

  private static void assertRefused(String expected, UserPrincipal dirOwner,
    Set<PosixFilePermission> mode, UserPrincipal caller, boolean root, UserPrincipal fileOwner) {
    try {
      decide(dirOwner, mode, caller, root, fileOwner);
      fail("The directory must be refused");
    } catch (IOException e) {
      assertTrue(e.getMessage(), e.getMessage().contains(expected));
      assertTrue(e.getMessage(), e.getMessage().contains(SERVICE_DIR.toString()));
    }
  }

  /** Checks that create and revoke fail and that they create no file in the folder. */
  private void assertChangesRefused(String expected) throws IOException {
    Set<String> before = new HashSet<>(Arrays.asList(folder.getRoot().list()));
    try {
      IngestTokens.load(file).create("a", random);
      fail("create must fail");
    } catch (IOException e) {
      assertTrue(e.getMessage(), e.getMessage().contains(expected));
    }
    try {
      IngestTokens.load(file).revoke("a");
      fail("revoke must fail");
    } catch (IOException e) {
      assertTrue(e.getMessage(), e.getMessage().contains(expected));
    }
    assertEquals(before, new HashSet<>(Arrays.asList(folder.getRoot().list())));
  }

  private String mode(Path path) throws IOException {
    return PosixFilePermissions.toString(Files.getPosixFilePermissions(path));
  }

  private List<String> fileLines() throws IOException {
    return Files.readAllLines(file, StandardCharsets.UTF_8);
  }

  @Test
  public void testNewTokenIsBase64UrlOf256Bits() {
    String token = IngestTokens.newToken(random);
    assertEquals(43, token.length());
    assertTrue(token, BASE64URL.matcher(token).matches());
    assertEquals(32, Base64.getUrlDecoder().decode(token).length);
  }

  @Test
  public void testNewTokensAreUnique() {
    Set<String> tokens = new HashSet<>();
    for (int i = 0; i < 1000; i++) {
      assertTrue(tokens.add(IngestTokens.newToken(random)));
    }
  }

  @Test
  public void testSha256HexIsLowercaseDigestOfUtf8() throws Exception {
    byte[] digest =
      MessageDigest.getInstance("SHA-256").digest("abc".getBytes(StandardCharsets.UTF_8));
    StringBuilder expected = new StringBuilder();
    for (byte b : digest) {
      expected.append(String.format("%02x", b));
    }
    assertEquals(expected.toString(), IngestTokens.sha256Hex("abc"));
    assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
      IngestTokens.sha256Hex("abc"));
  }

  @Test
  public void testCreateWritesNameAndDigestWithMode0600() throws IOException {
    IngestTokens tokens = IngestTokens.load(file);
    assertFalse(Files.exists(file));
    String token = tokens.create("regionservers", random);
    assertEquals("rw-------", mode(file));
    List<String> lines = fileLines();
    assertEquals(1, lines.size());
    assertTrue(lines.get(0), LINE.matcher(lines.get(0)).matches());
    assertEquals("regionservers:" + IngestTokens.sha256Hex(token), lines.get(0));
    assertFalse(new String(Files.readAllBytes(file), StandardCharsets.UTF_8).contains(token));
  }

  @Test
  public void testRewriteKeepsMode0600() throws IOException {
    IngestTokens tokens = IngestTokens.load(file);
    tokens.create("a", random);
    tokens.create("b", random);
    assertEquals("rw-------", mode(file));
    assertTrue(tokens.revoke("a"));
    assertEquals("rw-------", mode(file));
    assertEquals(Arrays.asList("b"), IngestTokens.load(file).names());
  }

  @Test
  public void testRewriteTightensWideMode() throws IOException {
    IngestTokens.load(file).create("old", random);
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
    assertTrue(IngestTokens.isGroupOrOtherAccessible(file));
    IngestTokens.load(file).create("new", random);
    assertEquals("rw-------", mode(file));
    assertFalse(IngestTokens.isGroupOrOtherAccessible(file));
    assertEquals(Arrays.asList("old", "new"), IngestTokens.load(file).names());
  }

  @Test
  public void testGroupOrOtherAccess() throws IOException {
    Files.createFile(file);
    for (String mode : new String[] { "rw-------", "r--------" }) {
      Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(mode));
      assertFalse(mode, IngestTokens.isGroupOrOtherAccessible(file));
    }
    for (String mode : new String[] { "rw-r-----", "rw--w----", "rw----r--", "rw-----w-",
      "rw------x" }) {
      Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(mode));
      assertTrue(mode, IngestTokens.isGroupOrOtherAccessible(file));
    }
  }

  @Test
  public void testRewriteLeavesNoTemporaryFile() throws IOException {
    IngestTokens tokens = IngestTokens.load(file);
    tokens.create("a", random);
    tokens.revoke("a");
    // Only the token file and its lock file remain.
    Set<String> names = new HashSet<>(Arrays.asList(folder.getRoot().list()));
    assertEquals(new HashSet<>(Arrays.asList("tokens", ".tokens.lock")), names);
    assertEquals("rw-------", mode(folder.getRoot().toPath().resolve(".tokens.lock")));
  }

  @Test
  public void testStaleInstanceDoesNotUndoRevoke() throws IOException {
    IngestTokens setup = IngestTokens.load(file);
    String old = setup.create("old", random);
    setup.create("keep", random);
    // Two commands load the same content, then change it one after the other.
    IngestTokens first = IngestTokens.load(file);
    IngestTokens second = IngestTokens.load(file);
    assertTrue(first.revoke("old"));
    second.create("new", random);
    assertEquals(Arrays.asList("keep", "new"), IngestTokens.load(file).names());
    assertNull(IngestTokens.load(file).verify(old));
    assertEquals(Arrays.asList("keep", "new"), second.names());
    // A revoke on a stale instance sees that the name is gone.
    assertFalse(second.revoke("old"));
    try {
      first.create("new", random);
      fail("A name that another command added must fail");
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("new"));
    }
    assertEquals(Arrays.asList("keep", "new"), IngestTokens.load(file).names());
  }

  @Test
  public void testLockFileLinkIsNotFollowed() throws IOException {
    Path victim = folder.newFile("victim").toPath();
    Files.write(victim, Arrays.asList("unchanged"), StandardCharsets.UTF_8);
    Files.setPosixFilePermissions(victim, PosixFilePermissions.fromString("rw-r--r--"));
    Files.createSymbolicLink(folder.getRoot().toPath().resolve(".tokens.lock"), victim);
    try {
      IngestTokens.load(file).create("a", random);
      fail("A symbolic link at the lock file must fail");
    } catch (IOException e) {
      // expected
    }
    assertFalse(Files.exists(file));
    assertEquals(Arrays.asList("unchanged"), Files.readAllLines(victim, StandardCharsets.UTF_8));
    assertEquals("rw-r--r--", mode(victim));
  }

  @Test
  public void testCreateRejectsDuplicateName() throws IOException {
    IngestTokens tokens = IngestTokens.load(file);
    tokens.create("dup", random);
    List<String> before = fileLines();
    try {
      IngestTokens.load(file).create("dup", random);
      fail("A duplicate name must fail");
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("dup"));
    }
    assertEquals(before, fileLines());
  }

  @Test
  public void testCreateRejectsInvalidNames() throws IOException {
    StringBuilder longName = new StringBuilder();
    for (int i = 0; i < 65; i++) {
      longName.append('x');
    }
    for (String name : new String[] { "", "a b", "a:b", "a/b", "#a", "na\u00efve",
      longName.toString(), null }) {
      assertFalse(String.valueOf(name), IngestTokens.isValidName(name));
      try {
        IngestTokens.load(file).create(name, random);
        fail("The name must fail: " + name);
      } catch (IllegalArgumentException e) {
        // expected
      }
    }
    assertFalse(Files.exists(file));
    for (String name : new String[] { "a", "A-Z_0.9", longName.substring(1) }) {
      assertTrue(name, IngestTokens.isValidName(name));
    }
  }

  @Test
  public void testRevokePresentAndAbsent() throws IOException {
    IngestTokens tokens = IngestTokens.load(file);
    tokens.create("keep", random);
    tokens.create("drop", random);
    assertTrue(IngestTokens.load(file).revoke("drop"));
    assertEquals(Arrays.asList("keep"), IngestTokens.load(file).names());
    List<String> before = fileLines();
    assertFalse(IngestTokens.load(file).revoke("drop"));
    assertFalse(IngestTokens.load(file).revoke("missing"));
    assertEquals(before, fileLines());
  }

  @Test
  public void testListGivesNamesInFileOrder() throws IOException {
    IngestTokens tokens = IngestTokens.load(file);
    assertTrue(tokens.names().isEmpty());
    tokens.create("c", random);
    tokens.create("a", random);
    tokens.create("b", random);
    assertEquals(Arrays.asList("c", "a", "b"), IngestTokens.load(file).names());
    assertTrue(IngestTokens.load(file).contains("a"));
    assertFalse(IngestTokens.load(file).contains("d"));
  }

  @Test
  public void testRewriteKeepsCommentsAndBlankLines() throws IOException {
    String digest = IngestTokens.sha256Hex("x");
    Files.write(file, Arrays.asList("# Trace ingest tokens", "", "first:" + digest,
      "  # indented comment", "second:" + IngestTokens.sha256Hex("y")), StandardCharsets.UTF_8);
    IngestTokens tokens = IngestTokens.load(file);
    assertEquals(Arrays.asList("first", "second"), tokens.names());
    assertTrue(tokens.revoke("second"));
    tokens.create("third", random);
    List<String> lines = fileLines();
    assertEquals(5, lines.size());
    assertEquals("# Trace ingest tokens", lines.get(0));
    assertEquals("", lines.get(1));
    assertEquals("first:" + digest, lines.get(2));
    assertEquals("  # indented comment", lines.get(3));
    assertTrue(lines.get(4), lines.get(4).startsWith("third:"));
  }

  @Test
  public void testLoadRejectsMalformedLinesWithoutShowingThem() throws IOException {
    String digest = IngestTokens.sha256Hex("secret-token");
    for (String bad : new String[] { "nocolon", "name:" + digest.substring(1), "bad name:" + digest,
      "name:g" + digest.substring(1), ":" + digest }) {
      Files.write(file, Arrays.asList("# header", bad), StandardCharsets.UTF_8);
      try {
        IngestTokens.load(file);
        fail("The line must fail: " + bad);
      } catch (IOException e) {
        assertTrue(e.getMessage(), e.getMessage().contains("Line 2"));
        assertFalse(e.getMessage(), e.getMessage().contains(bad));
        assertFalse(e.getMessage(), e.getMessage().contains(digest.substring(1, 20)));
      }
    }
  }

  @Test
  public void testLoadRejectsRepeatedName() throws IOException {
    Files.write(file,
      Arrays.asList("a:" + IngestTokens.sha256Hex("x"), "a:" + IngestTokens.sha256Hex("y")),
      StandardCharsets.UTF_8);
    try {
      IngestTokens.load(file);
      fail("A repeated name must fail");
    } catch (IOException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("Line 2"));
    }
  }

  @Test
  public void testVerifyMatchesAndRejects() throws IOException {
    IngestTokens tokens = IngestTokens.load(file);
    String first = tokens.create("first", random);
    String second = tokens.create("second", random);
    IngestTokens loaded = IngestTokens.load(file);
    assertEquals("first", loaded.verify(first));
    assertEquals("second", loaded.verify(second));
    assertNull(loaded.verify(IngestTokens.newToken(random)));
    assertNull(loaded.verify(first.substring(1)));
    assertNull(loaded.verify(first + "x"));
    assertNull(loaded.verify(""));
    assertNull(loaded.verify(null));
    assertTrue(loaded.revoke("first"));
    assertNull(IngestTokens.load(file).verify(first));
    assertEquals("second", IngestTokens.load(file).verify(second));
  }

  @Test
  public void testVerifyAcceptsUppercaseHexInFile() throws IOException {
    Files.write(file, Arrays.asList("upper:" + IngestTokens.sha256Hex("tok").toUpperCase()),
      StandardCharsets.UTF_8);
    assertEquals("upper", IngestTokens.load(file).verify("tok"));
  }

  @Test
  public void testExceptionsDoNotShowTokenValues() throws IOException {
    IngestTokens tokens = IngestTokens.load(file);
    String token = tokens.create("name", random);
    try {
      tokens.create("name", random);
      fail("A duplicate name must fail");
    } catch (IllegalArgumentException e) {
      assertFalse(e.getMessage().contains(token));
      assertFalse(e.getMessage().contains(IngestTokens.sha256Hex(token)));
    }
    // A failed write leaves the instance without the new name.
    Path missingDir = folder.getRoot().toPath().resolve("missing").resolve("tokens");
    IngestTokens orphan = IngestTokens.load(missingDir);
    try {
      orphan.create("other", random);
      fail("A write to a missing directory must fail");
    } catch (IOException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("does not exist"));
    }
    assertTrue(orphan.names().isEmpty());
  }

  @Test
  public void testTokenValuesDiffer() throws IOException {
    IngestTokens tokens = IngestTokens.load(file);
    assertNotEquals(tokens.create("a", random), tokens.create("b", random));
  }

  @Test
  public void testGroupWritableDirectoryIsRefused() throws IOException {
    for (String mode : new String[] { "rwx-w----", "rwxrwx---", "rwxrwxr-x" }) {
      Files.setPosixFilePermissions(folder.getRoot().toPath(),
        PosixFilePermissions.fromString(mode));
      assertChangesRefused("group or others");
    }
  }

  @Test
  public void testOtherWritableDirectoryIsRefused() throws IOException {
    for (String mode : new String[] { "rwx----w-", "rwxr-xrwx", "rwxrwxrwx" }) {
      Files.setPosixFilePermissions(folder.getRoot().toPath(),
        PosixFilePermissions.fromString(mode));
      assertChangesRefused("group or others");
    }
  }

  @Test
  public void testReadOnlyUseOfUnsafeDirectoryWorks() throws IOException {
    String token = IngestTokens.load(file).create("a", random);
    Files.setPosixFilePermissions(folder.getRoot().toPath(),
      PosixFilePermissions.fromString("rwxrwxrwx"));
    IngestTokens loaded = IngestTokens.load(file);
    assertEquals(Arrays.asList("a"), loaded.names());
    assertEquals("a", loaded.verify(token));
  }

  @Test
  public void testDirectoryThatOthersCanReadIsAccepted() throws IOException {
    Files.setPosixFilePermissions(folder.getRoot().toPath(), MODE_0755);
    String token = IngestTokens.load(file).create("a", random);
    assertEquals("a", IngestTokens.load(file).verify(token));
    assertTrue(IngestTokens.load(file).revoke("a"));
  }

  @Test
  public void testChangeRefusesLinkAtFileName() throws IOException {
    // The umask decides the mode of a new folder, so set a safe mode.
    Path other = folder.newFolder("other").toPath();
    Files.setPosixFilePermissions(other, MODE_0700);
    Path real = other.resolve("tokens");
    IngestTokens.load(real).create("a", random);
    List<String> before = Files.readAllLines(real, StandardCharsets.UTF_8);
    Files.createSymbolicLink(file, real);
    assertChangesRefused("symbolic link");
    assertEquals(before, Files.readAllLines(real, StandardCharsets.UTF_8));
    // A link to a file that does not exist is also refused.
    Files.delete(file);
    Files.createSymbolicLink(file, other.resolve("absent"));
    assertChangesRefused("symbolic link");
    assertFalse(Files.exists(other.resolve("absent"), LinkOption.NOFOLLOW_LINKS));
    // A read follows the link.
    Files.delete(file);
    Files.createSymbolicLink(file, real);
    assertEquals(Arrays.asList("a"), IngestTokens.load(file).names());
  }

  @Test
  public void testChangeResolvesLinkedDirectory() throws IOException {
    Path real = folder.newFolder("real").toPath();
    Files.setPosixFilePermissions(real, MODE_0700);
    Path alias = folder.getRoot().toPath().resolve("alias");
    Files.createSymbolicLink(alias, real);
    String token = IngestTokens.load(alias.resolve("tokens")).create("a", random);
    assertEquals("a", IngestTokens.load(real.resolve("tokens")).verify(token));
    assertTrue(IngestTokens.load(alias.resolve("tokens")).revoke("a"));
    assertTrue(IngestTokens.load(real.resolve("tokens")).names().isEmpty());
  }

  @Test
  public void testCurrentCallerOwnsNewFiles() throws IOException {
    IngestTokens.Caller caller = IngestTokens.currentCaller();
    assertEquals(Files.getOwner(folder.newFile("probe").toPath()), caller.user());
    assertEquals("root".equals(caller.user().getName()), caller.isRoot());
  }

  @Test
  public void testOwnerOfSafeDirectoryIsAccepted() throws IOException {
    assertNull(decide(SERVICE, MODE_0700, SERVICE, false, null));
    assertNull(decide(SERVICE, MODE_0755, SERVICE, false, SERVICE));
    // A file of a different user is left to the owner check of the rewrite.
    assertNull(decide(SERVICE, MODE_0700, SERVICE, false, OTHER));
    assertNull(decide(ROOT, MODE_0755, ROOT, true, null));
  }

  @Test
  public void testWritableDirectoryIsRefusedForEveryCaller() {
    for (String mode : new String[] { "rwx-w----", "rwx----w-", "rwxrwxrwx" }) {
      Set<PosixFilePermission> permissions = PosixFilePermissions.fromString(mode);
      assertRefused("group or others", SERVICE, permissions, SERVICE, false, null);
      assertRefused("group or others", SERVICE, permissions, ROOT, true, null);
      assertRefused("group or others", ROOT, permissions, ROOT, true, null);
    }
  }

  @Test
  public void testDirectoryOfOtherUserIsRefused() {
    assertRefused("has the owner phoenix", SERVICE, MODE_0700, OTHER, false, null);
    assertRefused("has the owner phoenix", SERVICE, MODE_0755, OTHER, false, SERVICE);
    assertRefused("has the owner root", ROOT, MODE_0755, SERVICE, false, null);
  }

  @Test
  public void testRootInServiceDirectoryGivesFilesToServiceUser() throws IOException {
    assertEquals(SERVICE, decide(SERVICE, MODE_0700, ROOT, true, null));
    assertEquals(SERVICE, decide(SERVICE, MODE_0755, ROOT, true, SERVICE));
  }

  @Test
  public void testRootRefusesFileOfThirdUserInServiceDirectory() {
    assertRefused("has the owner mallory", SERVICE, MODE_0700, ROOT, true, OTHER);
    assertRefused("same owner", SERVICE, MODE_0700, ROOT, true, ROOT);
  }

  @Test
  public void testRootAcceptsSafeAncestor() throws IOException {
    IngestTokens.checkAncestor(SERVICE_DIR.getParent(), ROOT, true, MODE_0755);
    IngestTokens.checkAncestor(SERVICE_DIR.getParent(), ROOT, true, MODE_0700);
  }

  @Test
  public void testRootRefusesAncestorOfOtherUser() {
    // The service user can replace its own directories, so root refuses them above the token
    // directory.
    assertAncestorRefused("has the owner phoenix", SERVICE, false, MODE_0755);
    assertAncestorRefused("has the owner mallory", OTHER, false, MODE_0700);
  }

  @Test
  public void testRootRefusesWritableAncestor() {
    // The mode of /tmp is 1777. The sticky bit does not stop a rename by the owner of the entry.
    for (String mode : new String[] { "rwxrwxrwx", "rwxrwxr-x", "rwx----w-" }) {
      assertAncestorRefused("group or others", ROOT, true, PosixFilePermissions.fromString(mode));
    }
  }

  private static void assertAncestorRefused(String expected, UserPrincipal owner, boolean rootOwned,
    Set<PosixFilePermission> mode) {
    try {
      IngestTokens.checkAncestor(SERVICE_DIR.getParent(), owner, rootOwned, mode);
      fail("The directory must be refused");
    } catch (IOException e) {
      assertTrue(e.getMessage(), e.getMessage().contains(expected));
      assertTrue(e.getMessage(), e.getMessage().contains(SERVICE_DIR.getParent().toString()));
    }
  }
}
