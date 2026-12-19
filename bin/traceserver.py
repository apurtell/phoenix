#!/usr/bin/env python
############################################################################
#
# Licensed to the Apache Software Foundation (ASF) under one
# or more contributor license agreements.  See the NOTICE file
# distributed with this work for additional information
# regarding copyright ownership.  The ASF licenses this file
# to you under the Apache License, Version 2.0 (the
# "License"); you may not use this file except in compliance
# with the License.  You may obtain a copy of the License at
#
# http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
############################################################################

#
# Script to handle launching the trace server process.
#
# usage: traceserver.py [start|stop|serve|init|token] [ARGS...]
#

from __future__ import print_function
import datetime
import getpass
import os
import os.path
import shlex
import signal
import subprocess
import sys
import tempfile

from phoenix_utils import tryDecode

try:
    import daemon
    daemon_supported = True
except ImportError:
    # daemon script not supported on some platforms (windows?)
    daemon_supported = False

import phoenix_utils

MAIN_CLASS = 'org.apache.phoenix.traceserver.TraceServerMain'

USAGE = """usage: traceserver.py COMMAND [ARGS...]

Commands:
  start [ARGS...]     Run the trace server in the background. A PID file
                      prevents a second instance.
  stop                Stop the trace server that "start" started.
  serve [--jdbc-url URL]
                      Run the trace server in the foreground. This is the
                      command when no command is given. Run init first.
  init [--jdbc-url URL] [--retention-days N]
                      Create the missing trace tables and indexes, and set
                      the TTL of existing tables to the retention period.
  token create NAME [--file PATH]
                      Make a new ingest token. The token shows only once.
  token list [--file PATH]
                      Show the token names.
  token revoke NAME [--file PATH]
                      Remove a token.
  help                Show this text.

The serve, init and token commands run in the foreground. The script gives
their arguments to the trace server unchanged, and exits with their exit code.

Stop and exit status of serve:
  SIGTERM or SIGINT to the JVM of serve starts a clean stop. The writer
  drains its queue before the JVM shutdown hooks run. The exit code is 0, or
  1 if the stop fails or loses spans. A second SIGTERM or SIGINT during the
  stop logs what is lost and halts at once with exit code 1. SIGHUP and all
  other exit paths are unclean: the drain runs at the same time as the other
  JVM shutdown hooks and can lose spans. If that drain fails or loses spans,
  the exit code is 1. Otherwise the JVM sets the exit code.
  "stop" sends one SIGTERM to the "start" process and returns at once. That
  process sends the signal to the JVM and waits until the JVM exits. The PID
  file stays during the drain, so a second "stop" halts the JVM, and "start"
  refuses to run. The result of the stop is in the log and the .out file.

Environment:
  JAVA_HOME                 Java installation to use.
  HBASE_CONF_DIR            HBase configuration directory. The default is
                            $HBASE_HOME/conf, then /etc/hbase/conf.
  SKIP_HBASE_ENV            When set, do not read hbase-env.sh from the
                            HBase configuration directory.
  PHOENIX_TRACESERVER_OPTS  More JVM options for the trace server.
  HBASE_LOG_DIR             Directory for the log and .out files of "start".
                            The default is %(default_dir)s.
  HBASE_PID_DIR             Directory for the PID file of "start". The
                            default is %(default_dir)s.

The trace server never runs the OpenTelemetry Java agent or SDK, even when
JAVA_TOOL_OPTIONS attaches the agent. This prevents the trace server from
tracing its own writes.
"""

FOREGROUND_COMMANDS = ['serve', 'init', 'token']

DEFAULT_DIR = os.path.join(tempfile.gettempdir(), 'phoenix')

def usage(stream):
    """Write the usage text to a stream."""
    stream.write(USAGE % {'default_dir': DEFAULT_DIR})

def classpath():
    """
    Return the trace server classpath. The trace server jar holds only the
    trace server classes, and the embedded client jar supplies Phoenix and HBase.
    """
    required = [
        (phoenix_utils.phoenix_traceserver_jar, 'phoenix-trace-server-*-runnable.jar'),
        (phoenix_utils.phoenix_client_embedded_jar, 'phoenix-client-embedded-hbase-*.jar')]
    for (jar, description) in required:
        if not jar:
            sys.exit("ERROR: Cannot find %s. Looked in the source tree build output,"
                     " the installation directory and PHOENIX_CLASS_PATH." % description)
    entries = [phoenix_utils.hbase_conf_dir, phoenix_utils.hadoop_conf,
               phoenix_utils.phoenix_traceserver_jar, phoenix_utils.slf4j_backend_jar,
               phoenix_utils.logging_jar, phoenix_utils.otel_jars, phoenix_utils.bson_jar,
               phoenix_utils.phoenix_client_embedded_jar]
    # Java reads an empty classpath entry as the current directory.
    # The script drops empty entries.
    parts = []
    for entry in entries:
        parts.extend(p for p in (entry or '').split(os.pathsep) if p)
    return os.pathsep.join(parts)

def java_cmd(subcommand, args, root_logger, logs_dir, log_file):
    """
    Return the Java command as a list of arguments. The list goes to the
    operating system without a shell, so no argument needs quotes.
    """
    #    -Xdebug -Xrunjdwp:transport=dt_socket,address=5005,server=y,suspend=n
    java_args = [phoenix_utils.java]
    java_args.extend(phoenix_utils.jvm_module_flags.split())
    log4j_config = os.path.join(phoenix_utils.current_dir, "log4j2.properties")
    java_args.extend(['-cp', classpath(),
                      '-Dproc_phoenixtraceserver',
                      '-Dlog4j2.configurationFile=file:' + log4j_config,
                      '-Dpsql.root.logger=' + root_logger,
                      '-Dpsql.log.dir=' + logs_dir,
                      '-Dpsql.log.file=' + log_file])
    if subcommand == 'serve':
        # The daemon stops on a signal before the JVM shutdown.
        # The logging system must not stop in a shutdown hook of its own.
        # Thus the messages of the drain and the stop reach the log.
        java_args.append('-Dlog4j2.shutdownHookEnabled=false')
    opts = os.getenv('PHOENIX_TRACESERVER_OPTS', '')
    java_args.extend(shlex.split(opts, posix=(os.name != 'nt')))
    # These flags come after the user options, so they always apply.
    # They disable the agent and the SDK, also when JAVA_TOOL_OPTIONS attaches an agent.
    # Thus the trace server never traces its own writes.
    java_args.extend(['-Dotel.javaagent.enabled=false', '-Dotel.sdk.disabled=true'])
    java_args.extend([MAIN_CLASS, subcommand])
    java_args.extend(args)
    return java_args

def run_daemon(command_args, logs_dir, log_file, out_file_path, pid_file_path):
    """Run the trace server in the background with a PID file."""
    if not daemon_supported:
        sys.stderr.write("daemon mode not supported on this platform{}".format(os.linesep))
        sys.exit(-1)

    cmd = java_cmd('serve', command_args, 'INFO,DRFA', logs_dir, log_file)

    # run in the background
    for directory in [os.path.dirname(out_file_path), os.path.dirname(pid_file_path)]:
        if not os.path.exists(directory):
            os.makedirs(directory)
    with open(out_file_path, 'a+') as out:
        context = daemon.DaemonContext(
            pidfile=daemon.PidFile(
                pid_file_path,
                'Trace Server already running, PID file found: %s' % pid_file_path),
            stdout=out,
            stderr=out,
        )
        print('starting Trace Server, logging to %s' % os.path.join(logs_dir, log_file))
        with context:
            # this block is the main() for the forked daemon process
            child = None
            pending = []

            # The wrapper forwards each stop signal to the JVM and keeps waiting.
            # Thus the PID file stays until the JVM exits.
            # A second "stop" reaches the JVM during its drain.
            # The wrapper keeps a signal that comes before the JVM starts.
            def handler(received, _frame):
                """Forward a stop signal to the JVM, or keep it until the JVM starts."""
                if child is None:
                    pending.append(received)
                else:
                    child.send_signal(received)
            signal.signal(signal.SIGTERM, handler)

            if pending:
                sys.exit(0)
            print('%s launching %s' % (datetime.datetime.now(), phoenix_utils.shell_quote(cmd)))
            child = subprocess.Popen(cmd)
            for received in pending:
                child.send_signal(received)
            # Popen.wait continues after the handler returns.
            # A JVM that a signal ends gives a negative code.
            # The wrapper gives 128 plus the signal number, as a shell does.
            exit_code = child.wait()
            sys.exit(128 - exit_code if exit_code < 0 else exit_code)

def stop_daemon(out_file_path, pid_file_path):
    """Send one SIGTERM to the background trace server."""
    if not daemon_supported:
        sys.stderr.write("daemon mode not supported on this platform{}".format(os.linesep))
        sys.exit(-1)

    if not os.path.exists(pid_file_path):
        sys.stderr.write("no Trace Server to stop because PID file not found, {}{}"
                         .format(pid_file_path, os.linesep))
        sys.exit(0)

    if not os.path.isfile(pid_file_path):
        sys.stderr.write("PID path exists but is not a file! {}{}"
                         .format(pid_file_path, os.linesep))
        sys.exit(1)

    pid = None
    with open(pid_file_path, 'r') as pid_file:
        pid = int(pid_file.read())
    if not pid:
        sys.exit("cannot read PID file, %s" % pid_file_path)

    print("stopping Trace Server pid %s" % pid)
    with open(out_file_path, 'a+') as out:
        out.write("%s terminating Trace Server%s" % (datetime.datetime.now(), os.linesep))
    os.kill(pid, signal.SIGTERM)

def main():
    """Run the command that the arguments name."""
    argv = [tryDecode(v) for v in sys.argv[1:]]
    if not argv:
        # With no command, the trace server runs in the foreground.
        command = 'serve'
        command_args = []
    else:
        command = argv[0]
        command_args = argv[1:]

    if command in ['help', '-h', '--help']:
        usage(sys.stdout)
        sys.exit(0)
    if command not in ['start', 'stop'] + FOREGROUND_COMMANDS:
        sys.stderr.write("Unknown command: %s%s" % (command, os.linesep))
        usage(sys.stderr)
        sys.exit(2)

    # setPath reads hbase-env.sh into the environment, so the settings below see its values.
    phoenix_utils.setPath()

    pid_dir = os.getenv('HBASE_PID_DIR') or DEFAULT_DIR
    logs_dir = os.getenv('HBASE_LOG_DIR') or DEFAULT_DIR
    file_basename = 'phoenix-%s-traceserver' % getpass.getuser()
    log_file = '%s.log' % file_basename
    out_file_path = os.path.join(logs_dir, '%s.out' % file_basename)
    pid_file_path = os.path.join(pid_dir, '%s.pid' % file_basename)

    if command == 'start':
        run_daemon(command_args, logs_dir, log_file, out_file_path, pid_file_path)
    elif command == 'stop':
        stop_daemon(out_file_path, pid_file_path)
    else:
        # Run in the foreground and log to the console.
        # The Java exit code is the script exit code.
        cmd = java_cmd(command, command_args, 'INFO,console', '.', 'psql.log')
        if os.name == 'nt':
            sys.exit(subprocess.call(cmd))
        os.execvp(cmd[0], cmd)

if __name__ == '__main__':
    main()
