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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The file of ingest bearer tokens. The file holds one {@code name:sha256-hex} line for each token.
 * The hex value is the lowercase SHA-256 digest of the UTF-8 bytes of the token. Blank lines and
 * lines that start with {@code #} are comments, and a rewrite keeps them.
 * <p>
 * The file never holds a token value. A new token is shown once, when it is made. Each rewrite
 * writes a new file with mode 0600 in the same directory and then renames it over the old file.
 * Thus a reader sees either the old file or the new file. The file never allows access by group or
 * others, not even for a short time.
 * <p>
 * Each change holds an exclusive lock on a lock file in the same directory. Under the lock, the
 * change reads the file again and applies to the current content. Thus two commands in different
 * processes do not lose a change, and a revoke cannot come back.
 * <p>
 * A change trusts only the owner of the directory of the token file. Thus a change refuses a
 * directory that group or others can write, and a directory that a different user owns. Root can
 * change the file of the service user in the directory of that user, and the new files then get
 * that user as owner. A change refuses a symbolic link at the name of the token file, because the
 * owner of the directory can point a link at any file.
 * <p>
 * When root makes a change, root must own each directory above the directory of the token file, and
 * group and others must not write to it. Otherwise a different user can replace the directory with
 * a link during the change. Root then writes in a directory that the user selects. This rule
 * applies only to root. For other callers, a user who can replace the directory can also replace
 * the file that the trace server reads. Thus the rule adds no protection for them. After the lock,
 * the change checks the directory again and stops if the directory changed during the wait.
 * <p>
 * The verify operation compares digests in constant time and examines every entry. Messages and
 * exceptions show token names only, never token values or digests.
 * <p>
 * An instance is not safe for concurrent changes by threads of one process. An instance that does
 * not change is safe to share between threads.
 */
public final class IngestTokens {

  private static final Logger LOGGER = LoggerFactory.getLogger(IngestTokens.class);

  /** The pattern that a token name must match. */
  public static final Pattern NAME_PATTERN = Pattern.compile("[A-Za-z0-9._-]{1,64}");

  /** Number of random bytes in a token: 256 bits. */
  public static final int TOKEN_BYTES = 32;

  /** Number of bytes in a SHA-256 digest. */
  private static final int DIGEST_BYTES = 32;

  private static final Set<PosixFilePermission> OWNER_ONLY = Collections
    .unmodifiableSet(EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));

  private static final Set<PosixFilePermission> GROUP_OR_OTHER = Collections
    .unmodifiableSet(EnumSet.of(PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_WRITE,
      PosixFilePermission.GROUP_EXECUTE, PosixFilePermission.OTHERS_READ,
      PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_EXECUTE));

  private static final FileAttribute<Set<PosixFilePermission>> OWNER_ONLY_ATTRIBUTE =
    PosixFilePermissions.asFileAttribute(OWNER_ONLY);

  /** Creates a new file for writing. The open fails if the name exists, also as a link. */
  private static final Set<OpenOption> CREATE_NEW_NO_LINKS =
    Collections.unmodifiableSet(new HashSet<OpenOption>(Arrays.asList(StandardOpenOption.CREATE_NEW,
      StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)));

  /** Number of names to try for a temporary file before the rewrite stops. */
  private static final int MAX_TEMP_ATTEMPTS = 10;

  private static final SecureRandom TEMP_NAMES = new SecureRandom();

  private static final char[] HEX = "0123456789abcdef".toCharArray();

  /** A change to the lines of the file. It returns false if the file must not change. */
  private interface Change {
    boolean apply(List<Line> lines);
  }

  /** One line of the file. A comment line has no name and no digest. */
  private static final class Line {
    private final String text;
    private final String name;
    private final byte[] digest;

    private Line(String text, String name, byte[] digest) {
      this.text = text;
      this.name = name;
      this.digest = digest;
    }

    private boolean isEntry() {
      return name != null;
    }

    private String format() {
      return isEntry() ? name + ":" + toHex(digest) : text;
    }
  }

  private final Path file;
  private final List<Line> lines;

  private IngestTokens(Path file, List<Line> lines) {
    this.file = file;
    this.lines = lines;
  }

  /**
   * Returns an empty set of tokens for a file. The method does not read the file. A reader uses it
   * when the file does not exist, so a file that appears later always gets the trust check.
   */
  public static IngestTokens empty(Path file) {
    return new IngestTokens(file, new ArrayList<>());
  }

  /**
   * Reads a token file. A file that does not exist gives an empty set of tokens.
   * @throws IOException if the file cannot be read or a line is not valid
   */
  public static IngestTokens load(Path file) throws IOException {
    return new IngestTokens(file, readLines(file));
  }

  /**
   * Reads the lines of a token file. A change reads with {@link LinkOption#NOFOLLOW_LINKS}, so it
   * never reads a different file through a link.
   */
  private static List<Line> readLines(Path file, LinkOption... options) throws IOException {
    List<Line> lines = new ArrayList<>();
    if (Files.exists(file, options)) {
      List<String> texts = new ArrayList<>();
      // The decoder refuses bytes that are not valid UTF-8, as Files.readAllLines does.
      try (BufferedReader reader =
        new BufferedReader(new InputStreamReader(Files.newInputStream(file, options),
          StandardCharsets.UTF_8.newDecoder()))) {
        for (String text = reader.readLine(); text != null; text = reader.readLine()) {
          texts.add(text);
        }
      }
      List<String> names = new ArrayList<>();
      for (int i = 0; i < texts.size(); i++) {
        Line line = parse(file, i + 1, texts.get(i));
        if (line.isEntry()) {
          if (names.contains(line.name)) {
            throw new IOException(
              "Line " + (i + 1) + " of " + file + " repeats the token name " + line.name);
          }
          names.add(line.name);
        }
        lines.add(line);
      }
    }
    return lines;
  }

  private static Line parse(Path file, int lineNumber, String text) throws IOException {
    String trimmed = text.trim();
    if (trimmed.isEmpty() || trimmed.startsWith("#")) {
      return new Line(text, null, null);
    }
    int colon = trimmed.indexOf(':');
    String name = colon < 0 ? "" : trimmed.substring(0, colon);
    byte[] digest = colon < 0 ? null : fromHex(trimmed.substring(colon + 1));
    if (!isValidName(name) || digest == null) {
      // The message does not show the line, because the line can hold a digest.
      throw new IOException("Line " + lineNumber + " of " + file
        + " is not valid. Each token line must have the form name:sha256-hex.");
    }
    return new Line(null, name, digest);
  }

  /** Returns true if the name is a valid token name. */
  public static boolean isValidName(String name) {
    return name != null && NAME_PATTERN.matcher(name).matches();
  }

  /** Returns the path of the token file. */
  public Path file() {
    return file;
  }

  /** Returns the token names, in file order. */
  public List<String> names() {
    List<String> result = new ArrayList<>();
    for (Line line : lines) {
      if (line.isEntry()) {
        result.add(line.name);
      }
    }
    return Collections.unmodifiableList(result);
  }

  /** Returns true if the file has a token with this name. */
  public boolean contains(String name) {
    return names().contains(name);
  }

  private static boolean containsName(List<Line> lines, String name) {
    for (Line line : lines) {
      if (line.isEntry() && line.name.equals(name)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Makes a new token, adds its digest to the file and writes the file. The check for a duplicate
   * name uses the current content of the file under the lock.
   * @return the new token. This is the only copy of the token value.
   * @throws IllegalArgumentException if the name is not valid or is already in the file
   * @throws IOException              if the file cannot be written
   */
  public String create(String name, SecureRandom random) throws IOException {
    if (!isValidName(name)) {
      throw new IllegalArgumentException(
        "The token name '" + name + "' is not valid. A name has 1 to "
          + "64 characters from A-Z, a-z, 0-9, '.', '_' and '-'.");
    }
    String token = newToken(random);
    Line entry = new Line(null, name, sha256(token));
    update(current -> {
      if (containsName(current, name)) {
        throw new IllegalArgumentException(
          "A token with the name " + name + " already exists in " + file);
      }
      current.add(entry);
      return true;
    });
    return token;
  }

  /**
   * Removes the token with this name and writes the file. The search for the name uses the current
   * content of the file under the lock.
   * @return false if the file has no token with this name. The file does not change in that case.
   * @throws IOException if the file cannot be written
   */
  public boolean revoke(String name) throws IOException {
    return update(current -> {
      for (Iterator<Line> it = current.iterator(); it.hasNext();) {
        Line line = it.next();
        if (line.isEntry() && line.name.equals(name)) {
          it.remove();
          return true;
        }
      }
      return false;
    });
  }

  /**
   * Finds the token that a client presents.
   * @return the name of the matching token, or null if no token matches
   */
  public String verify(String presentedToken) {
    if (presentedToken == null || presentedToken.isEmpty()) {
      return null;
    }
    byte[] presented = sha256(presentedToken);
    String match = null;
    // Compare with every entry, so the time does not show which entry matched.
    for (Line line : lines) {
      if (line.isEntry()) {
        boolean equal = MessageDigest.isEqual(presented, line.digest);
        if (equal && match == null) {
          match = line.name;
        }
      }
    }
    return match;
  }

  /**
   * Returns true if the permissions of an existing file allow any access by group or others.
   * @throws IOException if the file system has no POSIX permissions or the file cannot be read
   */
  public static boolean isGroupOrOtherAccessible(Path file) throws IOException {
    Set<PosixFilePermission> permissions;
    try {
      permissions = Files.getPosixFilePermissions(file);
    } catch (UnsupportedOperationException e) {
      throw new IOException("The file system of " + file + " has no POSIX file permissions", e);
    }
    for (PosixFilePermission permission : permissions) {
      if (GROUP_OR_OTHER.contains(permission)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Checks that the trace server can trust a token file before it reads the file. The file must not
   * allow access by group or others, and its owner must be the user of this process or root.
   * Otherwise a different user can read or change the tokens. The check follows a symbolic link, as
   * the read does.
   * @param owner       the owner of the file
   * @param processUser the user that runs this process
   * @throws UntrustedFileException if the file fails a check. The message names the file and the
   *                                fix.
   * @throws IOException            if the attributes of the file cannot be read
   */
  public static void checkTrusted(Path file, UserPrincipal owner, UserPrincipal processUser)
    throws IOException {
    if (isGroupOrOtherAccessible(file)) {
      throw new UntrustedFileException("The ingest token file " + file
        + " allows access by group or others. Set the mode to 0600.");
    }
    if (!owner.equals(processUser) && !isRootOwned(file, owner)) {
      throw new UntrustedFileException("The ingest token file " + file + " has the owner "
        + owner.getName() + ", but the trace server runs as " + processUser.getName());
    }
  }

  /**
   * Signals a token file that fails the owner or the permission check. A read error is a different
   * failure, because it can go away without a change of the file.
   */
  public static final class UntrustedFileException extends IOException {
    private static final long serialVersionUID = 1L;

    UntrustedFileException(String message) {
      super(message);
    }
  }

  /** Returns a new random token: 256 bits in base64url form with no padding, 43 characters. */
  public static String newToken(SecureRandom random) {
    byte[] bytes = new byte[TOKEN_BYTES];
    random.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  /** Returns the lowercase hex SHA-256 digest of the UTF-8 bytes of the token. */
  public static String sha256Hex(String token) {
    return toHex(sha256(token));
  }

  private static byte[] sha256(String token) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException e) {
      // Every Java platform must supply SHA-256.
      throw new IllegalStateException("SHA-256 is not available", e);
    }
  }

  private static String toHex(byte[] bytes) {
    char[] chars = new char[bytes.length * 2];
    for (int i = 0; i < bytes.length; i++) {
      chars[2 * i] = HEX[(bytes[i] >> 4) & 0xf];
      chars[2 * i + 1] = HEX[bytes[i] & 0xf];
    }
    return String.valueOf(chars);
  }

  private static byte[] fromHex(String hex) {
    if (hex.length() != DIGEST_BYTES * 2) {
      return null;
    }
    byte[] bytes = new byte[DIGEST_BYTES];
    for (int i = 0; i < bytes.length; i++) {
      int high = Character.digit(hex.charAt(2 * i), 16);
      int low = Character.digit(hex.charAt(2 * i + 1), 16);
      if (high < 0 || low < 0) {
        return null;
      }
      bytes[i] = (byte) ((high << 4) | low);
    }
    return bytes;
  }

  /** The user that runs this process. */
  static final class Caller {
    private final UserPrincipal user;
    private final boolean root;

    Caller(UserPrincipal user, boolean root) {
      this.user = user;
      this.root = root;
    }

    UserPrincipal user() {
      return user;
    }

    boolean isRoot() {
      return root;
    }
  }

  /**
   * Returns the user that runs this process. The method creates and deletes a temporary file in the
   * default temporary directory, and uses the owner of that file. The owner of a new file is the
   * effective user of the process, and the token commands create their files as that user. The
   * method does not use the user.name system property, because a command line can set it.
   */
  public static UserPrincipal processUser() throws IOException {
    return currentCaller().user();
  }

  /** Returns the user that runs this process and whether that user is root. */
  static Caller currentCaller() throws IOException {
    Path probe = Files.createTempFile("phoenix-traceserver-", ".tmp");
    try {
      UserPrincipal user = Files.getOwner(probe, LinkOption.NOFOLLOW_LINKS);
      return new Caller(user, isRootOwned(probe, user, LinkOption.NOFOLLOW_LINKS));
    } finally {
      Files.deleteIfExists(probe);
    }
  }

  /** Returns true if root owns the file. The check uses the user id if the file system has it. */
  private static boolean isRootOwned(Path path, UserPrincipal owner, LinkOption... options)
    throws IOException {
    try {
      Object uid = Files.getAttribute(path, "unix:uid", options);
      if (uid instanceof Integer) {
        return (Integer) uid == 0;
      }
    } catch (UnsupportedOperationException | IllegalArgumentException e) {
      LOGGER.debug("The file system of {} does not show user ids", path, e);
    }
    return "root".equals(owner.getName());
  }

  /**
   * Decides if a change can use the directory of the token file.
   * <p>
   * The directory must not allow group or others to write. Otherwise a different user can replace
   * the token file or its lock file. The caller must own the directory. As an exception, root can
   * use a directory that a service user owns. That user must then own the token file, or the token
   * file must not exist. New files then get the service user as owner, so that the trace server can
   * still read them.
   * @param dir       the real path of the directory, for the messages
   * @param dirOwner  the owner of the directory
   * @param dirMode   the permissions of the directory
   * @param caller    the user that runs this process
   * @param fileOwner the owner of the token file, or null if the file does not exist
   * @return the owner for a new token file or lock file, or null if the caller is that owner
   * @throws IOException if the change must not use the directory
   */
  static UserPrincipal checkDirectory(Path dir, UserPrincipal dirOwner,
    Set<PosixFilePermission> dirMode, Caller caller, UserPrincipal fileOwner) throws IOException {
    if (
      dirMode.contains(PosixFilePermission.GROUP_WRITE)
        || dirMode.contains(PosixFilePermission.OTHERS_WRITE)
    ) {
      throw new IOException("The directory " + dir + " of the token file allows group or others "
        + "to write. Remove that permission, for example with chmod go-w " + dir + ".");
    }
    if (dirOwner.equals(caller.user())) {
      return null;
    }
    if (!caller.isRoot()) {
      throw new IOException("The directory " + dir + " of the token file has the owner "
        + dirOwner.getName() + ". Only that user or root can change the token file.");
    }
    if (fileOwner != null && !fileOwner.equals(dirOwner)) {
      throw new IOException("The token file in " + dir + " has the owner " + fileOwner.getName()
        + ", but its directory has the owner " + dirOwner.getName() + ". Give the file and the "
        + "directory the same owner.");
    }
    return dirOwner;
  }

  /**
   * Decides if root can make a change below a directory. Root must own the directory, and group and
   * others must not write to it. Otherwise a different user can replace a directory below it with a
   * link while root makes the change. A sticky directory such as /tmp is also refused.
   * @param ancestor  the real path of a directory above the directory of the token file
   * @param owner     the owner of that directory
   * @param rootOwned true if root owns that directory
   * @param mode      the permissions of that directory
   * @throws IOException if root must not make the change
   */
  static void checkAncestor(Path ancestor, UserPrincipal owner, boolean rootOwned,
    Set<PosixFilePermission> mode) throws IOException {
    if (!rootOwned) {
      throw new IOException("The directory " + ancestor + " above the token file has the owner "
        + owner.getName() + ". When root changes the token file, root must own each directory "
        + "above the directory of the token file.");
    }
    if (
      mode.contains(PosixFilePermission.GROUP_WRITE)
        || mode.contains(PosixFilePermission.OTHERS_WRITE)
    ) {
      throw new IOException("The directory " + ancestor + " above the token file allows group or "
        + "others to write. When root changes the token file, no directory above the directory of "
        + "the token file can allow that.");
    }
  }

  /** The result of the check before a change. */
  private static final class Checked {
    private final Object dirKey;
    private final UserPrincipal owner;

    private Checked(Object dirKey, UserPrincipal owner) {
      this.dirKey = dirKey;
      this.owner = owner;
    }
  }

  /**
   * Checks the token file and its directory before a change. The check reads the attributes and
   * does not follow a symbolic link. For root, the check also applies to each directory above.
   */
  private static Checked check(Path target, Caller caller) throws IOException {
    Path dir = directoryOf(target);
    PosixFileAttributes attributes = posixAttributes(dir);
    UserPrincipal fileOwner = Files.exists(target, LinkOption.NOFOLLOW_LINKS)
      ? Files.getOwner(target, LinkOption.NOFOLLOW_LINKS)
      : null;
    UserPrincipal owner =
      checkDirectory(dir, attributes.owner(), attributes.permissions(), caller, fileOwner);
    if (Files.isSymbolicLink(target)) {
      throw new IOException("The token file " + target + " is a symbolic link. A change does not "
        + "follow a link. Set the path of the real file in the configuration or with --file.");
    }
    if (caller.isRoot()) {
      for (Path ancestor = dir.getParent(); ancestor != null; ancestor = ancestor.getParent()) {
        PosixFileAttributes above = posixAttributes(ancestor);
        checkAncestor(ancestor, above.owner(),
          isRootOwned(ancestor, above.owner(), LinkOption.NOFOLLOW_LINKS), above.permissions());
      }
    }
    return new Checked(attributes.fileKey(), owner);
  }

  /** Returns the directory of the token file. A path with no directory cannot hold a file. */
  private static Path directoryOf(Path target) throws IOException {
    Path dir = target.getParent();
    if (dir == null) {
      throw new IOException("The token file " + target + " has no directory");
    }
    return dir;
  }

  /** Reads the POSIX attributes of a path. The read does not follow a symbolic link. */
  private static PosixFileAttributes posixAttributes(Path path) throws IOException {
    try {
      return Files.readAttributes(path, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    } catch (UnsupportedOperationException e) {
      throw new IOException("The file system of " + path + " has no POSIX file permissions", e);
    }
  }

  /**
   * Applies a change to the current content of the file and writes the file. The directory check
   * comes first, so a change does not create a file in a directory that it does not trust. An
   * exclusive lock on a lock file next to the token file excludes other commands for the full
   * operation. The lock file stays after the operation, because a delete can let two processes lock
   * different files. The change gets the content that is in the file under the lock, not the
   * content of this instance. Thus a concurrent command in a different process cannot undo this
   * change. After the operation, this instance holds the content that is in the file.
   * <p>
   * The wait for the lock can be long, and a different process can change the path in that time.
   * Thus the check runs again under the lock. The change stops if the path now gives a different
   * directory.
   * @return false if the change did not apply. The file does not change in that case.
   */
  private boolean update(Change change) throws IOException {
    Path target = resolveTarget();
    Caller caller = currentCaller();
    Checked first = check(target, caller);
    try (FileChannel lockChannel = openLock(target, first.owner);
      FileLock lock = lockChannel.lock()) {
      Checked checked = check(target, caller);
      if (!target.equals(resolveTarget()) || !Objects.equals(first.dirKey, checked.dirKey)) {
        throw new IOException("The directory " + target.getParent() + " of the token file "
          + "changed during the command. No change was made. Run the command again.");
      }
      List<Line> current = readLines(target, LinkOption.NOFOLLOW_LINKS);
      List<Line> changed = new ArrayList<>(current);
      boolean applied = change.apply(changed);
      if (applied) {
        store(target, changed, checked.owner);
      }
      lines.clear();
      lines.addAll(applied ? changed : current);
      return applied;
    }
  }

  /**
   * Returns the path that a rewrite replaces. The path is the real path of the directory and the
   * configured file name. A symbolic link at the file name is not followed, so the owner of the
   * directory cannot point the change at a different file.
   */
  private Path resolveTarget() throws IOException {
    Path absolute = file.toAbsolutePath();
    Path dir = absolute.getParent();
    if (dir == null || !Files.isDirectory(dir)) {
      throw new IOException("The directory of the token file " + absolute + " does not exist");
    }
    return dir.toRealPath().resolve(absolute.getFileName());
  }

  /**
   * Opens the lock file of the token file. A new lock file gets mode 0600 and the owner of the
   * token file, so the owner of the token file can always lock it. The open never follows a
   * symbolic link.
   * @param owner the owner for a new file if the token file does not exist, or null
   */
  private static FileChannel openLock(Path target, UserPrincipal owner) throws IOException {
    Path lockFile = target.resolveSibling("." + target.getFileName() + ".lock");
    FileChannel channel;
    try {
      channel = FileChannel.open(lockFile, CREATE_NEW_NO_LINKS, OWNER_ONLY_ATTRIBUTE);
    } catch (FileAlreadyExistsException e) {
      try {
        return FileChannel.open(lockFile, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
      } catch (AccessDeniedException denied) {
        throw new IOException("Cannot open the lock file " + lockFile + ". Run the command as "
          + "the owner of the lock file or as root.", denied);
      }
    } catch (UnsupportedOperationException e) {
      throw new IOException(
        "The file system of " + target.getParent() + " has no POSIX file permissions", e);
    }
    boolean ready = false;
    try {
      posixView(lockFile).setPermissions(OWNER_ONLY);
      keepOwner(target, lockFile, owner);
      ready = true;
      return channel;
    } finally {
      if (!ready) {
        // A lock file that the owner of the token file cannot open blocks later commands.
        channel.close();
        Files.deleteIfExists(lockFile);
      }
    }
  }

  /**
   * Writes the file. The new content goes to a new temporary file with mode 0600 in the same
   * directory. A rename then replaces the old file in one step. Thus the file has mode 0600 after
   * the rewrite, also when the old file had wider permissions. A sync of the directory then makes
   * the rename durable.
   * <p>
   * One descriptor creates and writes the temporary file. The later changes to its mode and owner
   * do not follow a symbolic link. Thus a user who can write the directory cannot make this
   * operation change a different file.
   * @param owner the owner for a new file if the token file does not exist, or null
   */
  private static void store(Path target, List<Line> lines, UserPrincipal owner) throws IOException {
    Path dir = directoryOf(target);
    StringBuilder content = new StringBuilder();
    for (Line line : lines) {
      content.append(line.format()).append('\n');
    }
    ByteBuffer buffer = ByteBuffer.wrap(content.toString().getBytes(StandardCharsets.UTF_8));
    Path temp = null;
    FileChannel channel = null;
    for (int attempt = 0; channel == null; attempt++) {
      byte[] suffix = new byte[8];
      TEMP_NAMES.nextBytes(suffix);
      temp = dir.resolve("." + target.getFileName() + "." + toHex(suffix) + ".tmp");
      try {
        channel = FileChannel.open(temp, CREATE_NEW_NO_LINKS, OWNER_ONLY_ATTRIBUTE);
      } catch (FileAlreadyExistsException e) {
        if (attempt + 1 >= MAX_TEMP_ATTEMPTS) {
          throw e;
        }
      } catch (UnsupportedOperationException e) {
        throw new IOException("The file system of " + dir + " has no POSIX file permissions", e);
      }
    }
    boolean moved = false;
    try {
      try (FileChannel open = channel) {
        // The process umask can only remove permissions, so set the exact mode again.
        posixView(temp).setPermissions(OWNER_ONLY);
        while (buffer.hasRemaining()) {
          open.write(buffer);
        }
        open.force(true);
      }
      keepOwner(target, temp, owner);
      Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      moved = true;
    } finally {
      if (!moved) {
        Files.deleteIfExists(temp);
      }
    }
    syncDirectory(dir);
  }

  /**
   * Syncs a directory, so that a rename in it survives a crash. Some platforms cannot open a
   * directory. The rename is complete at this point, so a failure here does not stop the command.
   */
  private static void syncDirectory(Path dir) {
    try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
      channel.force(true);
    } catch (IOException e) {
      LOGGER.debug("Cannot sync the directory {}", dir, e);
    }
  }

  /** Returns the POSIX attribute view of a path. The view does not follow a symbolic link. */
  private static PosixFileAttributeView posixView(Path path) throws IOException {
    PosixFileAttributeView view =
      Files.getFileAttributeView(path, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
    if (view == null) {
      throw new IOException("The file system of " + path + " has no POSIX file permissions");
    }
    return view;
  }

  /**
   * Gives a new file the owner of the token file. The trace server can then still read the file
   * after an administrator changes it. If the token file does not exist, the new file gets the
   * owner from the directory check. The rewrite stops if the owner cannot be set.
   * @param fallback the owner if the token file does not exist, or null to keep the caller
   */
  private static void keepOwner(Path target, Path path, UserPrincipal fallback) throws IOException {
    UserPrincipal owner = Files.exists(target, LinkOption.NOFOLLOW_LINKS)
      ? Files.getOwner(target, LinkOption.NOFOLLOW_LINKS)
      : fallback;
    if (owner == null) {
      return;
    }
    PosixFileAttributeView view = posixView(path);
    if (!owner.equals(view.getOwner())) {
      try {
        view.setOwner(owner);
      } catch (IOException e) {
        throw new IOException("Cannot give " + path + " the owner " + owner.getName()
          + ". Run the command as " + owner.getName() + " or as root.", e);
      }
    }
  }
}
