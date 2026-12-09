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

from __future__ import print_function
import os
import fnmatch
import re
import shlex
import subprocess
import sys
import zipfile
import xml.etree.ElementTree as ET

zk_tls_args = ""

def find(pattern, classPaths):
    paths = classPaths.split(os.pathsep)

    # for each class path
    for path in paths:
        # remove * if it's at the end of path
        if ((path is not None) and (len(path) > 0) and (path[-1] == '*')) :
            path = path[:-1]

        for root, dirs, files in os.walk(path):
            # sort the file names so *-client always precedes *-thin-client
            files.sort()
            for name in files:
                if fnmatch.fnmatch(name, pattern):
                    return os.path.join(root, name)

    return ""

def tryDecode(input):
    """ Python 2/3 compatibility hack
    """
    try:
        return input.decode()
    except:
        return input

def tryQuote(unquoted_input):
    """ Python 2/3 compatibility hack
    """
    try:
        from shlex import quote as cmd_quote
    except ImportError:
        from pipes import quote as cmd_quote
    return cmd_quote(unquoted_input)

def findFileInPathWithoutRecursion(pattern, path):
    if not os.path.exists(path):
        return ""
    files = [f for f in os.listdir(path) if os.path.isfile(os.path.join(path,f))]
    # sort the file names so *-client always precedes *-thin-client
    files.sort()
    for name in files:
        if fnmatch.fnmatch(name, pattern):
            return os.path.join(path, name)

    return ""

def findFilesInPathWithoutRecursion(pattern, path):
    if not os.path.exists(path):
        return ""
    files = [f for f in os.listdir(path) if os.path.isfile(os.path.join(path,f))]
    files.sort()
    return os.pathsep.join(os.path.join(path, name) for name in files if fnmatch.fnmatch(name, pattern))

def which(command):
    for path in os.environ["PATH"].split(os.pathsep):
        if os.path.exists(os.path.join(path, command)):
            return os.path.join(path, command)
    return None

def findClasspath(command_name):
    command_path = which(command_name)
    if command_path is None:
        # We don't have this command, so we can't get its classpath
        return ''
    command = "%s%s" %(command_path, ' classpath')
    return tryDecode(subprocess.Popen(command, shell=True, stdout=subprocess.PIPE).stdout.read())

def setPath(): # pylint: disable=too-many-statements,too-many-branches
    PHOENIX_CLIENT_EMBEDDED_JAR_PATTERN = "phoenix-client-embedded-hbase-*[!s].jar"
    PHOENIX_CLIENT_LITE_JAR_PATTERN = "phoenix-client-lite-hbase-*[!s].jar"
    PHOENIX_TRACESERVER_JAR_PATTERN = "phoenix-trace-server-*-runnable.jar"
    PHOENIX_TESTS_JAR_PATTERN = "phoenix-core-*-tests*.jar"
    PHOENIX_PHERF_JAR_PATTERN = "phoenix-pherf-*[!s].jar"
    SLF4J_BACKEND_JAR_PATTERN = "log4j-slf4j*.jar"
    LOGGING_JAR_PATTERN = "log4j-core*.jar"
    LOGGING_JAR_PATTERN2 = "log4j-api*.jar"
    LOGGING_JAR_PATTERN3 = "log4j-1.2-api*.jar"
    LOGGING_JAR_PATTERN4 = "jul-to-slf4j*.jar"
    LOGGING_JAR_PATTERN5 = "jcl-over-slf4j*.jar"
    SQLLINE_WITH_DEPS_PATTERN = "sqlline-*-jar-with-dependencies.jar"
    OTEL_JAR_PATTERN = "opentelemetry-*.jar"
    BSON_JAR_PATTERN = "bson-*.jar"


    OVERRIDE_SLF4J_BACKEND = "OVERRIDE_SLF4J_BACKEND_JAR_LOCATION"
    OVERRIDE_LOGGING = "OVERRIDE_LOGGING_JAR_LOCATION"
    OVERRIDE_SQLLINE = "OVERRIDE_SQLLINE_JAR_LOCATION"

    # Backward support old env variable PHOENIX_LIB_DIR replaced by PHOENIX_CLASS_PATH
    global phoenix_class_path
    phoenix_class_path = os.getenv('PHOENIX_LIB_DIR','')
    if phoenix_class_path == "":
        phoenix_class_path = os.getenv('PHOENIX_CLASS_PATH','')

    global hbase_conf_dir
    # if HBASE_CONF_DIR set explicitly, use that
    hbase_conf_dir = os.getenv('HBASE_CONF_DIR', os.getenv('HBASE_CONF_PATH'))
    if not hbase_conf_dir:
        # else fall back to HBASE_HOME
        if os.getenv('HBASE_HOME'):
            hbase_conf_dir = os.path.join(os.getenv('HBASE_HOME'), "conf")
        elif os.name == 'posix':
            # default to the bigtop configuration dir
            hbase_conf_dir = '/etc/hbase/conf'
        else:
            # Try to provide something valid
            hbase_conf_dir = '.'

    hbase_site_file = os.path.join(hbase_conf_dir, "hbase-site.xml")
    try:
        global zk_tls_args
        # hbase-site.xml is optional; without it there are no ZK TLS properties to apply
        if os.path.isfile(hbase_site_file):
            root = ET.parse(hbase_site_file).getroot()
        else:
            root = ET.Element("configuration")
        zk_hbase_prefix = "hbase.zookeeper.property."
        zkcfg = {
            prop.find("name").text[len(zk_hbase_prefix):]: prop.find("value").text
            for prop in root.findall("property")
            if prop.find("name").text.startswith(zk_hbase_prefix)
        }
        if 'client.secure' in zkcfg and zkcfg.get('client.secure').lower() == 'true':
            zk_tls_args = '-Dzookeeper.client.secure=true ' + \
                '-Dzookeeper.clientCnxnSocket=' + zkcfg['clientCnxnSocket'] + ' ' + \
                '-Dzookeeper.ssl.trustStore.location=' + zkcfg['ssl.trustStore.location'] + ' ' + \
                '-Dzookeeper.ssl.trustStore.type=' + zkcfg['ssl.trustStore.type'] + ' ' + \
                '-Dzookeeper.ssl.trustStore.password=' + zkcfg['ssl.trustStore.password'] + ' '
    except Exception as e:
        sys.exit(
            "ERROR: Failed to parse ZooKeeper TLS properties from '%s': %s"
            % (hbase_site_file, repr(e))
        )

    global current_dir
    current_dir = os.path.dirname(os.path.abspath(__file__))

    global pherf_conf_path
    pherf_conf_path = os.path.join(current_dir, "config")
    pherf_properties_file = find("pherf.properties", pherf_conf_path)
    if pherf_properties_file == "":
        pherf_conf_path = os.path.join(current_dir, "..", "phoenix-pherf", "config")

    global phoenix_embedded_jar_path
    phoenix_embedded_jar_path = os.path.join(current_dir, "..", "phoenix-client-parent" , "phoenix-client-embedded", "target","*")

    global phoenix_client_embedded_jar
    phoenix_client_embedded_jar = find(PHOENIX_CLIENT_EMBEDDED_JAR_PATTERN, phoenix_embedded_jar_path)
    if phoenix_client_embedded_jar == "":
        phoenix_client_embedded_jar = findFileInPathWithoutRecursion(PHOENIX_CLIENT_EMBEDDED_JAR_PATTERN, os.path.join(current_dir, ".."))
    if phoenix_client_embedded_jar == "":
        phoenix_client_embedded_jar = find(PHOENIX_CLIENT_EMBEDDED_JAR_PATTERN, phoenix_class_path)

    global phoenix_lite_jar_path
    phoenix_lite_jar_path = os.path.join(current_dir, "..", "phoenix-client-parent" , "phoenix-client-lite", "target","*")

    global phoenix_client_lite_jar
    phoenix_client_lite_jar = find(PHOENIX_CLIENT_LITE_JAR_PATTERN, phoenix_lite_jar_path)
    if phoenix_client_lite_jar == "":
        phoenix_client_lite_jar = findFileInPathWithoutRecursion(PHOENIX_CLIENT_LITE_JAR_PATTERN, os.path.join(current_dir, ".."))
    if phoenix_client_lite_jar == "":
        phoenix_client_lite_jar = find(PHOENIX_CLIENT_LITE_JAR_PATTERN, phoenix_class_path)

    global phoenix_test_jar_path
    phoenix_test_jar_path = os.path.join(current_dir, "..", "phoenix-core", "target","*")

    global hadoop_conf
    hadoop_conf = os.getenv('HADOOP_CONF_DIR', None)
    if not hadoop_conf:
        if os.name == 'posix':
            # Try to provide a sane configuration directory for Hadoop if not otherwise provided.
            # If there's no jaas file specified by the caller, this is necessary when Kerberos is enabled.
            hadoop_conf = '/etc/hadoop/conf'
        else:
            # Try to provide something valid..
            hadoop_conf = '.'

    global hadoop_classpath
    if (os.name != 'nt'):
        hadoop_classpath = findClasspath('hadoop').rstrip()
    else:
        hadoop_classpath = os.getenv('HADOOP_CLASSPATH', '').rstrip()

    global testjar
    testjar = find(PHOENIX_TESTS_JAR_PATTERN, phoenix_test_jar_path)
    if testjar == "":
        testjar = findFileInPathWithoutRecursion(PHOENIX_TESTS_JAR_PATTERN, os.path.join(current_dir, "..", 'lib'))
    if testjar == "":
        testjar = find(PHOENIX_TESTS_JAR_PATTERN, phoenix_class_path)

    global phoenix_traceserver_jar
    phoenix_traceserver_jar = find(
        PHOENIX_TRACESERVER_JAR_PATTERN,
        os.path.join(current_dir, "..", "phoenix-trace-server", "target", "*"))
    if phoenix_traceserver_jar == "":
        phoenix_traceserver_jar = findFileInPathWithoutRecursion(PHOENIX_TRACESERVER_JAR_PATTERN, os.path.join(current_dir, "..", "lib"))
    if phoenix_traceserver_jar == "":
        phoenix_traceserver_jar = findFileInPathWithoutRecursion(PHOENIX_TRACESERVER_JAR_PATTERN, os.path.join(current_dir, ".."))

    global phoenix_pherf_jar
    phoenix_pherf_jar = find(PHOENIX_PHERF_JAR_PATTERN, os.path.join(current_dir, "..", "phoenix-pherf", "target", "*"))
    if phoenix_pherf_jar == "":
        phoenix_pherf_jar = findFileInPathWithoutRecursion(PHOENIX_PHERF_JAR_PATTERN, os.path.join(current_dir, "..", "lib"))
    if phoenix_pherf_jar == "":
        phoenix_pherf_jar = findFileInPathWithoutRecursion(PHOENIX_PHERF_JAR_PATTERN, os.path.join(current_dir, ".."))

    global sqlline_with_deps_jar
    sqlline_with_deps_jar = os.environ.get(OVERRIDE_SQLLINE)
    if sqlline_with_deps_jar is None or sqlline_with_deps_jar == "":
        sqlline_with_deps_jar = findFileInPathWithoutRecursion(SQLLINE_WITH_DEPS_PATTERN, os.path.join(current_dir, "..","lib"))

    global slf4j_backend_jar
    slf4j_backend_jar = os.environ.get(OVERRIDE_SLF4J_BACKEND)
    if slf4j_backend_jar is None or slf4j_backend_jar == "":
        slf4j_backend_jar = findFileInPathWithoutRecursion(SLF4J_BACKEND_JAR_PATTERN, os.path.join(current_dir, "..","lib"))

    # The client jars do not bundle the OpenTelemetry API, so add the copies from lib.
    global otel_jars
    otel_jars = findFilesInPathWithoutRecursion(OTEL_JAR_PATTERN, os.path.join(current_dir, "..", "lib"))

    # Include the unbundled BSON library from lib on the client runtime classpath.
    global bson_jar
    bson_jar = findFileInPathWithoutRecursion(BSON_JAR_PATTERN, os.path.join(current_dir, "..", "lib"))

    global logging_jar
    logging_jar = os.environ.get(OVERRIDE_LOGGING)
    if logging_jar is None or logging_jar == "":
        logging_jar = findFileInPathWithoutRecursion(LOGGING_JAR_PATTERN, os.path.join(current_dir, "..","lib"))
        logging_jar += ":"+findFileInPathWithoutRecursion(LOGGING_JAR_PATTERN2, os.path.join(current_dir, "..","lib"))
        logging_jar += ":"+findFileInPathWithoutRecursion(LOGGING_JAR_PATTERN3, os.path.join(current_dir, "..","lib"))
        logging_jar += ":"+findFileInPathWithoutRecursion(LOGGING_JAR_PATTERN4, os.path.join(current_dir, "..","lib"))
        logging_jar += ":"+findFileInPathWithoutRecursion(LOGGING_JAR_PATTERN5, os.path.join(current_dir, "..","lib"))

    __read_hbase_env()
    __set_java()
    __set_jvm_flags()
    return ""

def shell_quote(args):
    """
    Return the platform specific shell quoted string. Handles Windows and *nix platforms.

    :param args: array of shell arguments
    :return: shell quoted string
    """
    if os.name == 'nt':
        return subprocess.list2cmdline(args)
    else:
        # pipes module isn't available on Windows
        return " ".join([tryQuote(tryDecode(v)) for v in args])

# The client launchers attach the OpenTelemetry Java agent and the Phoenix
# sampler only when PHOENIX_OTEL_TRACING_ENABLED is true. The agent comes from
# the -trace overlay or from an HBase installation. The sampler comes from the
# -trace overlay or from the build output of a source tree.
OTEL_TRACING_ENABLED_ENV = "PHOENIX_OTEL_TRACING_ENABLED"
OTEL_AGENT_PATH_ENV = "OPENTELEMETRY_JAVAAGENT_PATH"
OTEL_AGENT_JAR_PREFIX = "opentelemetry-javaagent-"
OTEL_SAMPLER_JAR_PREFIX = "phoenix-tracing-sampler-"

def otel_tracing_enabled():
    """Return True when the user turned on OpenTelemetry tracing for the client launchers."""
    return os.getenv(OTEL_TRACING_ENABLED_ENV, '').strip().lower() == 'true'

def _version_key(version):
    """
    Return a tuple of the leading numeric version parts, for example (2, 30, 0).
    A value without a numeric prefix sorts before all real versions.
    """
    match = re.match(r'\s*(\d+(?:\.\d+)*)', version or '')
    if match is None:
        return ()
    return tuple(int(part) for part in match.group(1).split('.'))

def read_jar_version(jar_path):
    """
    Return the Implementation-Version of a jar manifest, or None when the jar
    or the attribute cannot be read.
    """
    try:
        jar = zipfile.ZipFile(jar_path)
        try:
            manifest = tryDecode(jar.read('META-INF/MANIFEST.MF'))
        finally:
            jar.close()
    except Exception:  # pylint: disable=broad-except
        # Any unreadable jar means that no version is known.
        return None
    # A manifest line that starts with a space continues the previous line.
    manifest = manifest.replace('\r\n', '\n').replace('\r', '\n').replace('\n ', '')
    for line in manifest.split('\n'):
        (name, sep, value) = line.partition(':')
        if sep and name.strip() == 'Implementation-Version':
            return value.strip()
    return None

def _find_versioned_jars(directory, prefix):
    """
    Return the jars in a directory whose names are the prefix and a version.
    Source, test and javadoc jars do not match.
    """
    if not os.path.isdir(directory):
        return []
    jars = []
    for name in sorted(os.listdir(directory)):
        path = os.path.join(directory, name)
        if not (name.startswith(prefix) and name.endswith('.jar') and os.path.isfile(path)):
            continue
        version = name[len(prefix):-len('.jar')]
        if not re.match(r'\d', version):
            continue
        if re.search(r'-(sources|test-sources|tests|javadoc)$', version):
            continue
        jars.append(path)
    return jars

def _pick_highest_version(jars, prefix):
    """
    Return (path, version) for the jar with the highest version. The manifest
    gives the version, and the file name is the fallback. Equal versions sort
    by file name, so the choice is deterministic.
    """
    candidates = []
    for path in jars:
        name = os.path.basename(path)
        version = read_jar_version(path) or name[len(prefix):-len('.jar')]
        candidates.append((_version_key(version), name, path, version))
    candidates.sort()
    best = candidates[-1]
    if len(candidates) > 1:
        sys.stderr.write("Found %d %s*.jar files in %s. Using %s, the highest version.%s"
                         % (len(candidates), prefix, os.path.dirname(best[2]), best[1],
                            os.linesep))
    return (best[2], best[3])

def _phoenix_home():
    return os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))

def find_otel_agent(searched):
    """
    Return (path, version) of the OpenTelemetry Java agent, or (None, None).
    The search order is OPENTELEMETRY_JAVAAGENT_PATH, then <phoenix home>/lib/trace,
    then $HBASE_HOME/lib/trace. The function adds each place it examines to searched.
    """
    explicit = os.getenv(OTEL_AGENT_PATH_ENV, '').strip()
    if explicit:
        if os.path.isfile(explicit):
            return (explicit, read_jar_version(explicit))
        # A bad setting does not stop the launcher. The search continues, as in the HBase launcher.
        sys.stderr.write("WARNING: %s is %s, which is not a file. The search for the"
                         " OpenTelemetry Java agent continues in the lib/trace directories.%s"
                         % (OTEL_AGENT_PATH_ENV, explicit, os.linesep))
        searched.append("%s=%s (not a file)" % (OTEL_AGENT_PATH_ENV, explicit))
    else:
        searched.append("%s (not set)" % OTEL_AGENT_PATH_ENV)
    directories = [os.path.join(_phoenix_home(), "lib", "trace")]
    hbase_home = os.getenv('HBASE_HOME', '').strip()
    if hbase_home:
        directories.append(os.path.join(hbase_home, "lib", "trace"))
    for directory in directories:
        searched.append(os.path.join(directory, OTEL_AGENT_JAR_PREFIX + "*.jar"))
        jars = _find_versioned_jars(directory, OTEL_AGENT_JAR_PREFIX)
        if jars:
            return _pick_highest_version(jars, OTEL_AGENT_JAR_PREFIX)
    if not hbase_home:
        searched.append("$HBASE_HOME/lib/trace (HBASE_HOME is not set)")
    return (None, None)

def find_otel_sampler(searched):
    """
    Return the path of the Phoenix sampler extension jar, or None. The search
    order is <phoenix home>/lib/trace, then the build output of a source tree.
    """
    home = _phoenix_home()
    for directory in [os.path.join(home, "lib", "trace"),
                      os.path.join(home, "phoenix-tracing-sampler", "target")]:
        searched.append(os.path.join(directory, OTEL_SAMPLER_JAR_PREFIX + "*.jar"))
        jars = _find_versioned_jars(directory, OTEL_SAMPLER_JAR_PREFIX)
        if jars:
            return _pick_highest_version(jars, OTEL_SAMPLER_JAR_PREFIX)[0]
    return None

def _split_jvm_opts(text):
    try:
        return shlex.split(text)
    except ValueError:
        return text.split()

def _sets_service_name(resource_attributes):
    for entry in resource_attributes.split(','):
        if entry.split('=', 1)[0].strip() == 'service.name':
            return True
    return False

def _jvm_opts_tokens(user_opts):
    # The JVM also reads options from these variables, so they count as user settings.
    # The tokens follow the order in which the JVM applies them, and the command line is last.
    # Thus a later token overrides an earlier one.
    text = ' '.join([os.getenv('JAVA_TOOL_OPTIONS', ''), os.getenv('JDK_JAVA_OPTIONS', ''),
                     user_opts or ''])
    return _split_jvm_opts(text)

def _user_sets_service_name(tokens):
    if os.getenv('OTEL_SERVICE_NAME', '').strip():
        return True
    if _sets_service_name(os.getenv('OTEL_RESOURCE_ATTRIBUTES', '')):
        return True
    for token in tokens:
        if token.startswith('-Dotel.service.name='):
            return True
        if (token.startswith('-Dotel.resource.attributes=')
                and _sets_service_name(token[len('-Dotel.resource.attributes='):])):
            return True
    return False

def _otlp_traces_protocol(tokens):
    """
    Return the OTLP traces protocol that the user sets, or None. A system
    property has precedence over an environment variable. The traces setting
    has precedence over the general setting.
    """
    for key in ['otel.exporter.otlp.traces.protocol', 'otel.exporter.otlp.protocol']:
        value = None
        for token in tokens:
            if token.startswith('-D' + key + '='):
                value = token[len('-D' + key + '='):]
        if value is None:
            value = os.getenv(key.upper().replace('.', '_'))
        if value:
            return value.strip()
    return None

def otel_agent_java_opts(tool_name, user_opts=''):
    """
    Return the JVM flags that attach the OpenTelemetry agent to a client tool.
    The list is empty when PHOENIX_OTEL_TRACING_ENABLED is not true. The agent
    runs in API-only mode, and the Phoenix sampler selects the traced roots.
    Launchers put the user options after these flags, so a user value for the
    same property wins. When the agent or the sampler is missing, the launcher
    stops before Java starts.

    :param tool_name: short tool name for the default service name
    :param user_opts: JVM options from the environment that the launcher passes
    :return: list of JVM flags
    """
    if not otel_tracing_enabled():
        return []
    agent_searched = []
    sampler_searched = []
    (agent, agent_version) = find_otel_agent(agent_searched)
    sampler = find_otel_sampler(sampler_searched)
    if agent is None or sampler is None:
        lines = ["ERROR: %s is true, but the tracing runtime is not complete."
                 % OTEL_TRACING_ENABLED_ENV]
        if agent is None:
            lines.append("The OpenTelemetry Java agent was not found. Searched:")
            lines.extend("  " + place for place in agent_searched)
        if sampler is None:
            lines.append("The Phoenix tracing sampler jar was not found. Searched:")
            lines.extend("  " + place for place in sampler_searched)
        if agent is None:
            lines.append("Install the Phoenix -trace tarball over this installation, set %s"
                         " to an agent jar, or set %s to false."
                         % (OTEL_AGENT_PATH_ENV, OTEL_TRACING_ENABLED_ENV))
        else:
            lines.append("Install the Phoenix -trace tarball over this installation,"
                         " or set %s to false." % OTEL_TRACING_ENABLED_ENV)
        sys.exit(os.linesep.join(lines))

    tokens = _jvm_opts_tokens(user_opts)
    agent_key = _version_key(agent_version)
    if agent_key and agent_key[0] < 2 and _otlp_traces_protocol(tokens) != 'http/protobuf':
        # A 1.x agent exports with gRPC by default. The trace server accepts only OTLP/HTTP.
        sys.stderr.write("WARNING: The OpenTelemetry Java agent %s has version %s. This version"
                         " exports with gRPC by default, and the Phoenix trace server accepts"
                         " only OTLP/HTTP. Set OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf, or"
                         " install the Phoenix -trace tarball to get a 2.x agent.%s"
                         % (agent, agent_version, os.linesep))

    flags = ['-javaagent:' + agent,
             '-Dotel.javaagent.extensions=' + sampler,
             '-Dotel.traces.sampler=phoenix']
    if not _user_sets_service_name(tokens):
        flags.append('-Dotel.service.name=phoenix-' + tool_name)
    flags.extend(['-Dotel.metrics.exporter=none',
                  '-Dotel.logs.exporter=none',
                  # API-only mode: the agent exports only the spans that HBase and Phoenix create.
                  '-Dotel.instrumentation.common.default-enabled=false',
                  '-Dotel.instrumentation.opentelemetry-api.enabled=true',
                  # The agent carries the trace context into the HBase client thread pools.
                  '-Dotel.instrumentation.executors.enabled=true'])
    return flags

def __set_java():
    global java_home
    global java
    java_home = os.getenv('JAVA_HOME')
    if java_home:
        java = os.path.join(java_home, 'bin', 'java')
    else:
        java = 'java'


def __read_hbase_env():
    if os.getenv("SKIP_HBASE_ENV"):
        return ""
    # HBase configuration folder path (where hbase-site.xml reside) for
    # HBase/Phoenix client side property override
    hbase_config_path = hbase_conf_dir

    # load hbase-env.??? to extract JAVA_HOME, HBASE_PID_DIR, HBASE_LOG_DIR
    hbase_env_path = None
    hbase_env_cmd  = None
    if os.name == 'posix':
        hbase_env_path = os.path.join(hbase_config_path, 'hbase-env.sh')
        hbase_env_cmd = ['bash', '-c', 'source %s && env' % hbase_env_path]
    elif os.name == 'nt':
        hbase_env_path = os.path.join(hbase_config_path, 'hbase-env.cmd')
        hbase_env_cmd = ['cmd.exe', '/c', 'call %s & set' % hbase_env_path]
    if not hbase_env_path or not hbase_env_cmd:
        sys.stderr.write("hbase-env file unknown on platform {}{}".format(os.name, os.linesep))
        sys.exit(-1)

    if os.path.isfile(hbase_env_path):
        p = subprocess.Popen(hbase_env_cmd, stdout = subprocess.PIPE)
        for x in p.stdout:
            (k, _, v) = tryDecode(x).partition('=')
            os.environ[k.strip()] = v.strip()

    return ""


def __set_jvm_flags():
    global jvm_module_flags
    jvm_module_flags = ""
    # This should be ASCII
    version_output = subprocess.check_output([java, "-version"], stderr=subprocess.STDOUT).decode()
    version_output = tryDecode(version_output)
    m = re.search(r'version\s"(\d+)\.(\d+)', version_output)
    if (m is None):
        # Could not find version
        return ""
    major = m.group(1)
    minor = m.group(2)
    if (major is None or minor is None):
        #Could not identify version
        return ""
    if (minor == "1"):
        major = minor
    if (int(major) >= 11):
        # Copied from hbase startup script
        jvm_module_flags = "-Dorg.apache.hbase.thirdparty.io.netty.tryReflectionSetAccessible=true \
--add-modules jdk.unsupported \
--add-opens java.base/java.nio=ALL-UNNAMED \
--add-opens java.base/sun.nio.ch=ALL-UNNAMED \
--add-opens java.base/java.lang=ALL-UNNAMED \
--add-opens java.base/jdk.internal.ref=ALL-UNNAMED \
--add-opens java.base/java.lang.reflect=ALL-UNNAMED \
--add-exports java.base/jdk.internal.misc=ALL-UNNAMED \
--add-exports java.security.jgss/sun.security.krb5=ALL-UNNAMED \
--add-exports java.base/sun.net.dns=ALL-UNNAMED \
--add-exports java.base/sun.net.util=ALL-UNNAMED"
    return ""

def common_sqlline_args(parser):
    parser.add_argument('-v', '--verbose', help='Verbosity on sqlline.', action="store_true")
    parser.add_argument('-c', '--color', help='Color setting for sqlline.', action="store_true")
    parser.add_argument('-fc', '--fastconnect',
                        help='Fetch all schemas on initial connection',
                        action="store_true")

if __name__ == "__main__":
    setPath()
    print("phoenix_class_path:", phoenix_class_path)
    print("hbase_conf_dir:", hbase_conf_dir)
    print("zk_tls_args:", zk_tls_args)
    print("current_dir:", current_dir)
    print("phoenix_embedded_jar_path:", phoenix_embedded_jar_path)
    print("phoenix_client_embedded_jar:", phoenix_client_embedded_jar)
    print("phoenix_test_jar_path:", phoenix_test_jar_path)
    print("testjar:", testjar)
    print("hadoop_classpath:", hadoop_classpath)
    print("sqlline_with_deps_jar:", sqlline_with_deps_jar)
    print("slf4j_backend_jar:", slf4j_backend_jar)
    print("logging_jar:", logging_jar)
    print("otel_jars:", otel_jars)
    print("bson_jar:", bson_jar)
    print("java_home:", java_home)
    print("java:", java)
    print("jvm_module_flags:", jvm_module_flags)
