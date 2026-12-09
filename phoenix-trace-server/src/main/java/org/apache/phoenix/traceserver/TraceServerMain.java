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
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.HBaseConfiguration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.apache.phoenix.thirdparty.org.apache.commons.cli.CommandLine;
import org.apache.phoenix.thirdparty.org.apache.commons.cli.DefaultParser;
import org.apache.phoenix.thirdparty.org.apache.commons.cli.Option;
import org.apache.phoenix.thirdparty.org.apache.commons.cli.Options;
import org.apache.phoenix.thirdparty.org.apache.commons.cli.ParseException;

/**
 * The main class of the trace server. The first argument selects a subcommand:
 * <ul>
 * <li>{@code serve}: run the trace server daemon. This build does not have the daemon, so the
 * command stops with exit status 2.</li>
 * <li>{@code init [--jdbc-url URL] [--retention-days N]}: create the trace tables, or set their TTL
 * to the configured retention.</li>
 * <li>{@code token create NAME [--file PATH]}: make an ingest token, print it once and store its
 * digest.</li>
 * <li>{@code token list [--file PATH]}: print the token names.</li>
 * <li>{@code token revoke NAME [--file PATH]}: remove a token.</li>
 * <li>{@code help}: print the usage.</li>
 * </ul>
 * The configuration comes from hbase-site.xml on the classpath.
 * <p>
 * Exit status:
 * <ul>
 * <li>0: the command completed.</li>
 * <li>1: the command failed at run time. Examples are a cluster or file error and a token directory
 * that is not safe. A token name that is already used or that is not found also gives 1.</li>
 * <li>2: the command line is not valid, a necessary setting is missing, or the command is not
 * available in this build.</li>
 * </ul>
 * Standard output gets only the result: the new token from {@code token create}, and the names from
 * {@code token list}. All other messages go to standard error, so a script can capture the result.
 */
public final class TraceServerMain {

  private static final Logger LOGGER = LoggerFactory.getLogger(TraceServerMain.class);

  public static final int EXIT_OK = 0;
  public static final int EXIT_FAILURE = 1;
  public static final int EXIT_USAGE = 2;

  static final String USAGE = "Usage: traceserver.py <command> [options]\n" + "Commands:\n"
    + "  serve                       Run the trace server. This build does not have the\n"
    + "                              trace server yet, so the command stops with an error.\n"
    + "  init [--jdbc-url URL] [--retention-days N]\n"
    + "                              Create the trace tables, or set their TTL to the\n"
    + "                              configured retention.\n"
    + "  token create NAME [--file PATH]\n"
    + "                              Make an ingest token. The token is shown only once.\n"
    + "  token list [--file PATH]    Show the token names.\n"
    + "  token revoke NAME [--file PATH]\n"
    + "                              Remove an ingest token.\n"
    + "  help                        Show this message.\n" + "The --file option overrides "
    + TraceServerConfig.INGEST_TOKENS_FILE_KEY + ".\n"
    + "token create and token revoke refuse a token directory that group or others can\n"
    + "write, or that a different user owns. Root can use the directory of the service user.\n"
    + "They also refuse a symbolic link at the token file. When root runs them, root must own\n"
    + "each directory above the token directory, and group and others must not write to it.\n";

  private static final String OPT_JDBC_URL = "jdbc-url";
  private static final String OPT_RETENTION_DAYS = "retention-days";
  private static final String OPT_FILE = "file";

  /** A subcommand. It gets the arguments that follow its name. */
  private interface Command {
    int run(List<String> args) throws Exception;
  }

  /** Signals a command line that is not valid. */
  private static final class UsageException extends Exception {
    private static final long serialVersionUID = 1L;

    UsageException(String message) {
      super(message);
    }
  }

  private final Configuration conf;
  private final PrintStream out;
  private final PrintStream err;
  private final SecureRandom random;
  private final Map<String, Command> commands = new LinkedHashMap<>();

  public TraceServerMain(Configuration conf, PrintStream out, PrintStream err) {
    this(conf, out, err, new SecureRandom());
  }

  TraceServerMain(Configuration conf, PrintStream out, PrintStream err, SecureRandom random) {
    this.conf = conf;
    this.out = out;
    this.err = err;
    this.random = random;
    commands.put("serve", this::serve);
    commands.put("init", this::init);
    commands.put("token", this::token);
  }

  public static void main(String[] args) {
    int status = new TraceServerMain(HBaseConfiguration.create(), System.out, System.err).run(args);
    System.exit(status);
  }

  /**
   * Runs one subcommand.
   * @return the exit status
   */
  public int run(String[] args) {
    if (args == null || args.length == 0) {
      return usage("No command is given.");
    }
    String name = args[0];
    if ("help".equals(name) || "-h".equals(name) || "--help".equals(name)) {
      return usage(null);
    }
    Command command = commands.get(name);
    if (command == null) {
      return usage("Unknown command: " + name);
    }
    try {
      return command.run(Arrays.asList(args).subList(1, args.length));
    } catch (UsageException | ParseException e) {
      return usage(e.getMessage());
    } catch (Exception e) {
      LOGGER.debug("The {} command failed", name, e);
      err.println("ERROR: " + e.getMessage());
      err.flush();
      return EXIT_FAILURE;
    }
  }

  private int usage(String message) {
    if (message != null) {
      err.println("ERROR: " + message);
    }
    err.print(USAGE);
    err.flush();
    return EXIT_USAGE;
  }

  /** The daemon is not part of this build. */
  private int serve(List<String> args) {
    err.println("ERROR: The trace server daemon is not available in this build. "
      + "Only the init and token commands are available.");
    err.flush();
    return EXIT_USAGE;
  }

  private int init(List<String> args) throws ParseException, UsageException, SQLException {
    Options options = new Options();
    options.addOption(Option.builder().longOpt(OPT_JDBC_URL).hasArg().argName("URL")
      .desc("JDBC URL of the cluster").build());
    options.addOption(Option.builder().longOpt(OPT_RETENTION_DAYS).hasArg().argName("N")
      .desc("Number of days that the trace tables keep data").build());
    CommandLine cl = parse(options, args);
    if (!cl.getArgList().isEmpty()) {
      throw new UsageException("Unexpected argument for init: " + cl.getArgList().get(0));
    }
    String url = cl.getOptionValue(OPT_JDBC_URL, TraceServerConfig.DEFAULT_JDBC_URL);
    int retentionSeconds;
    if (cl.hasOption(OPT_RETENTION_DAYS)) {
      try {
        retentionSeconds = TraceServerConfig.retentionDaysToSeconds(TraceServerConfig
          .parseRetentionDays(cl.getOptionValue(OPT_RETENTION_DAYS), "--" + OPT_RETENTION_DAYS));
      } catch (IllegalArgumentException e) {
        throw new UsageException(e.getMessage());
      }
    } else {
      // A value that is not valid in hbase-site.xml is a configuration failure.
      retentionSeconds = TraceServerConfig.retentionSeconds(conf);
    }
    SchemaInitializer.Result result;
    try (Connection connection = connect(url)) {
      result = new SchemaInitializer(connection).initialize(retentionSeconds);
    }
    for (String created : result.created()) {
      err.println("Created " + created);
    }
    for (SchemaInitializer.TtlChange change : result.ttlChanges()) {
      err.println(change);
    }
    if (result.isNoOp()) {
      err.println("The trace tables exist and their TTL is correct. Nothing changed.");
    }
    err.flush();
    return EXIT_OK;
  }

  /** Opens a connection that never asks for traces of its own statements. */
  Connection connect(String url) throws SQLException {
    return DriverManager.getConnection(url, TraceServerConfig.connectionProperties());
  }

  private int token(List<String> args) throws ParseException, UsageException, IOException {
    if (args.isEmpty()) {
      throw new UsageException("The token command needs an action: create, list or revoke.");
    }
    String action = args.get(0);
    Options options = new Options();
    options.addOption(Option.builder().longOpt(OPT_FILE).hasArg().argName("PATH")
      .desc("Path of the token file").build());
    CommandLine cl = parse(options, args.subList(1, args.size()));
    List<String> positional = cl.getArgList();
    switch (action) {
      case "create":
        return tokenCreate(tokenName(action, positional), tokenFile(cl));
      case "list":
        if (!positional.isEmpty()) {
          throw new UsageException("Unexpected argument for token list: " + positional.get(0));
        }
        return tokenList(tokenFile(cl));
      case "revoke":
        return tokenRevoke(tokenName(action, positional), tokenFile(cl));
      default:
        throw new UsageException("Unknown token action: " + action);
    }
  }

  private static String tokenName(String action, List<String> positional) throws UsageException {
    if (positional.size() != 1) {
      throw new UsageException("token " + action + " needs exactly one token name.");
    }
    String name = positional.get(0);
    if (!IngestTokens.isValidName(name)) {
      throw new UsageException("The token name '" + name + "' is not valid. A name has 1 to 64 "
        + "characters from A-Z, a-z, 0-9, '.', '_' and '-'.");
    }
    return name;
  }

  private Path tokenFile(CommandLine cl) throws UsageException {
    String value = cl.getOptionValue(OPT_FILE);
    if (value == null) {
      value = conf.getTrimmed(TraceServerConfig.INGEST_TOKENS_FILE_KEY);
    }
    if (value == null || value.isEmpty()) {
      throw new UsageException("No token file is configured. Set "
        + TraceServerConfig.INGEST_TOKENS_FILE_KEY + " in hbase-site.xml or use --file PATH.");
    }
    return Paths.get(value);
  }

  /** Returns true if the token file exists and allows access by group or others. */
  private static boolean isWide(Path file) throws IOException {
    return Files.exists(file) && IngestTokens.isGroupOrOtherAccessible(file);
  }

  /**
   * Reports the mode of a token file that allowed access by group or others. The message depends on
   * the result, because only a completed rewrite sets the mode to 0600.
   */
  private void reportWideMode(Path file, boolean wide, boolean rewritten) {
    if (!wide) {
      return;
    }
    if (rewritten) {
      err.println("NOTE: The token file " + file + " allowed access by group or others. "
        + "This command rewrote it with mode 0600.");
    } else {
      err.println("WARNING: The token file " + file + " allows access by group or others. "
        + "Set its mode to 0600, for example with chmod 600.");
    }
    err.flush();
  }

  private int tokenCreate(String name, Path file) throws IOException {
    boolean wide = isWide(file);
    String token;
    try {
      // The name is valid here. Thus a failure means that the name is already in the file.
      token = IngestTokens.load(file).create(name, random);
    } catch (IllegalArgumentException e) {
      err.println("ERROR: " + e.getMessage());
      reportWideMode(file, wide, false);
      return EXIT_FAILURE;
    } catch (IOException | RuntimeException e) {
      reportWideMode(file, wide, false);
      throw e;
    }
    out.println(token);
    out.flush();
    err.println(
      "Created the token " + name + " in " + file + ". Keep the token now. It is not shown again.");
    reportWideMode(file, wide, true);
    return EXIT_OK;
  }

  private int tokenList(Path file) throws IOException {
    reportWideMode(file, isWide(file), false);
    for (String name : IngestTokens.load(file).names()) {
      out.println(name);
    }
    out.flush();
    return EXIT_OK;
  }

  private int tokenRevoke(String name, Path file) throws IOException {
    boolean wide = isWide(file);
    boolean revoked;
    try {
      revoked = IngestTokens.load(file).revoke(name);
    } catch (IOException | RuntimeException e) {
      reportWideMode(file, wide, false);
      throw e;
    }
    if (!revoked) {
      err.println("ERROR: No token with the name " + name + " exists in " + file);
      reportWideMode(file, wide, false);
      return EXIT_FAILURE;
    }
    err.println("Revoked the token " + name + " in " + file);
    reportWideMode(file, wide, true);
    return EXIT_OK;
  }

  private static CommandLine parse(Options options, List<String> args) throws ParseException {
    return new DefaultParser().parse(options, args.toArray(new String[0]));
  }
}
