<!--
Licensed to the Apache Software Foundation (ASF) under one or more
contributor license agreements.  See the NOTICE file distributed with
this work for additional information regarding copyright ownership.
The ASF licenses this file to You under the Apache License, Version 2.0
(the "License"); you may not use this file except in compliance with
the License.  You may obtain a copy of the License at

http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
-->

# Phoenix Trace Server

This module builds the trace server for Phoenix OpenTelemetry traces. The build makes a thin jar, `phoenix-trace-server-<version>-runnable.jar`. The jar holds only the classes of this module. At run time, `phoenix-client-embedded` supplies Phoenix, HBase and Hadoop, and the launcher supplies the logging jars.

Use `bin/traceserver.py` to run the trace server. The launcher finds the jars, reads the HBase configuration directory, and runs the main class `org.apache.phoenix.traceserver.TraceServerMain`. The configuration comes from `hbase-site.xml`.

## Commands

- `init [--jdbc-url URL] [--retention-days N]` creates the missing trace tables and indexes. It also sets the TTL of existing tables to the retention period, which `phoenix.traceserver.retention.days` sets. The default is 7 days.
- `token create NAME [--file PATH]` makes a new ingest token. It prints the token once and stores only its SHA-256 digest.
- `token list [--file PATH]` shows the token names.
- `token revoke NAME [--file PATH]` removes a token.
- `serve` is the trace server daemon. This build does not have the daemon yet, so the command stops with an error.

The token commands use the file that `phoenix.traceserver.ingest.tokens.file` sets, unless `--file` gives a different path. The commands that change the file refuse a directory that group or others can write, or that a different user owns. Root can use the directory of the service user. The commands also refuse a symbolic link at the token file. When root runs them, root must own each directory above the token directory, and group and others must not write to it.
