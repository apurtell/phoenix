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
from phoenix_utils import tryDecode
import datetime
import getpass
import os
import os.path
import shlex
import signal
import subprocess
import sys
import tempfile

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
  serve [ARGS...]     Run the trace server in the foreground. This is the
                      command when no command is given.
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

The init and token commands run in the foreground. The script gives their
arguments to the trace server unchanged, and exits with their exit code.
This build does not have the trace server daemon yet. Thus serve, and the
process that start runs, stop with an error.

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

default_dir = os.path.join(tempfile.gettempdir(), 'phoenix')

def usage(out):
    out.write(USAGE % {'default_dir': default_dir})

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

pid_dir = os.getenv('HBASE_PID_DIR') or default_dir
log_dir = os.getenv('HBASE_LOG_DIR') or default_dir
phoenix_file_basename = 'phoenix-%s-traceserver' % getpass.getuser()
phoenix_log_file = '%s.log' % phoenix_file_basename
phoenix_out_file = '%s.out' % phoenix_file_basename
phoenix_pid_file = '%s.pid' % phoenix_file_basename
opts = os.getenv('PHOENIX_TRACESERVER_OPTS', '')

log_file_path = os.path.join(log_dir, phoenix_log_file)
out_file_path = os.path.join(log_dir, phoenix_out_file)
pid_file_path = os.path.join(pid_dir, phoenix_pid_file)

def classpath():
    """
    Return the trace server classpath. The trace server jar holds only the
    trace server classes, and the embedded client jar supplies Phoenix and HBase.
    """
    for (jar, description) in [(phoenix_utils.phoenix_traceserver_jar, 'phoenix-trace-server-*-runnable.jar'),
                               (phoenix_utils.phoenix_client_embedded_jar, 'phoenix-client-embedded-hbase-*.jar')]:
        if not jar:
            sys.exit("ERROR: Cannot find %s. Looked in the source tree build output,"
                     " the installation directory and PHOENIX_CLASS_PATH." % description)
    entries = [phoenix_utils.hbase_conf_dir, phoenix_utils.hadoop_conf,
               phoenix_utils.phoenix_traceserver_jar, phoenix_utils.slf4j_backend_jar,
               phoenix_utils.logging_jar, phoenix_utils.otel_jars, phoenix_utils.bson_jar,
               phoenix_utils.phoenix_client_embedded_jar]
    # Java reads an empty classpath entry as the current directory, so the script drops empty entries.
    parts = []
    for entry in entries:
        parts.extend(p for p in (entry or '').split(os.pathsep) if p)
    return os.pathsep.join(parts)

def java_cmd(subcommand, args, root_logger, log_dir, log_file):
    """
    Return the Java command as a list of arguments. The list goes to the
    operating system without a shell, so no argument needs quotes.
    """
    #    -Xdebug -Xrunjdwp:transport=dt_socket,address=5005,server=y,suspend=n
    cmd = [phoenix_utils.java]
    cmd.extend(phoenix_utils.jvm_module_flags.split())
    cmd.extend(['-cp', classpath(),
                '-Dproc_phoenixtraceserver',
                '-Dlog4j2.configurationFile=file:' + os.path.join(phoenix_utils.current_dir, "log4j2.properties"),
                '-Dpsql.root.logger=' + root_logger,
                '-Dpsql.log.dir=' + log_dir,
                '-Dpsql.log.file=' + log_file])
    cmd.extend(shlex.split(opts, posix=(os.name != 'nt')))
    # These flags come after the user options, so they always apply. They disable the agent and the SDK,
    # also when JAVA_TOOL_OPTIONS attaches an agent. Thus the trace server never traces its own writes.
    cmd.extend(['-Dotel.javaagent.enabled=false', '-Dotel.sdk.disabled=true'])
    cmd.extend([MAIN_CLASS, subcommand])
    cmd.extend(args)
    return cmd

if command == 'start':
    if not daemon_supported:
        sys.stderr.write("daemon mode not supported on this platform{}".format(os.linesep))
        sys.exit(-1)

    cmd = java_cmd('serve', command_args, 'INFO,DRFA', log_dir, phoenix_log_file)

    # run in the background
    for d in [os.path.dirname(out_file_path), os.path.dirname(pid_file_path)]:
        if not os.path.exists(d):
            os.makedirs(d)
    with open(out_file_path, 'a+') as out:
        context = daemon.DaemonContext(
            pidfile = daemon.PidFile(pid_file_path, 'Trace Server already running, PID file found: %s' % pid_file_path),
            stdout = out,
            stderr = out,
        )
        print('starting Trace Server, logging to %s' % log_file_path)
        with context:
            # this block is the main() for the forked daemon process
            child = None

            # notify the child when we're killed
            def handler(signum, frame):
                if child:
                    child.send_signal(signum)
                sys.exit(0)
            signal.signal(signal.SIGTERM, handler)

            print('%s launching %s' % (datetime.datetime.now(), phoenix_utils.shell_quote(cmd)))
            child = subprocess.Popen(cmd)
            sys.exit(child.wait())

elif command == 'stop':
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
    with open(pid_file_path, 'r') as p:
        pid = int(p.read())
    if not pid:
        sys.exit("cannot read PID file, %s" % pid_file_path)

    print("stopping Trace Server pid %s" % pid)
    with open(out_file_path, 'a+') as out:
        out.write("%s terminating Trace Server%s" % (datetime.datetime.now(), os.linesep))
    os.kill(pid, signal.SIGTERM)

else:
    # Run in the foreground and log to the console. The Java exit code is the script exit code.
    cmd = java_cmd(command, command_args, 'INFO,console', '.', 'psql.log')
    if os.name == 'nt':
        sys.exit(subprocess.call(cmd))
    os.execvp(cmd[0], cmd)
