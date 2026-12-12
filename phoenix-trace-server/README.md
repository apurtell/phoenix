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

The Phoenix trace server stores and shows OpenTelemetry traces of Phoenix statements. It receives spans over OTLP/HTTP, writes them to Phoenix tables, and serves a JSON API and a web UI. This guide tells operators how to install, configure and run it.

## Architecture

A trace involves four parts.

- **Clients.** The Phoenix launchers (`sqlline.py`, `psql.py`, `pherf-standalone.py` and `performance.py`) attach the OpenTelemetry Java agent and the `phoenix` sampler. The `-trace` tarball supplies both. The client decides which statements to trace.
- **HBase masters and region servers.** The HBase launcher attaches the agent. The servers never start a trace. They record spans only when the parent span from the client is sampled.
- **The trace server.** One process has two listeners. The ingest listener accepts `POST /v1/traces` over TLS on port 4318, or over plain HTTP when `ingest.authentication` is `none`. The UI listener serves the web UI and the JSON API below `/api` on port 8864.
- **Phoenix tables.** The trace server writes spans to tables in the `PHOENIX_TRACE` schema. HBase removes old rows with the table TTL.

The ingest path never waits for storage. Spans go to a bounded queue in memory, and one writer thread commits them to Phoenix in batches.

## Installing

Do these steps in this order:

1. Unpack the tarballs.
2. Make the ingest key store, unless `ingest.authentication` is `none`. When `ingest.authentication` allows `mtls`, also make a trust store.
3. Set the trace server keys in `hbase-site.xml`. See [Trace server configuration](#trace-server-configuration). Set at least `ingest.bind.address` and `ingest.authentication`. Unless the mode is `none`, also set the ingest key store. When `ingest.authentication` allows `mtls`, also set the ingest trust store. When it allows `token`, also set `ingest.tokens.file`. On a secure cluster, also set the server login. When listener security is in effect, also set the UI authentication, TLS on the UI and the roles. See [Security](#security).
4. Run `init`.
5. Create the ingest tokens. Skip this step when `ingest.authentication` is `none`.
6. Run `serve` or `start`.
7. Set up the senders.

### Tarballs

The `-bin` tarball has the trace server. The launcher is `bin/traceserver.py`. The top directory has `phoenix-trace-server-<version>-runnable.jar` and `phoenix-trace-server.jar`. The `lib` directory has the logging jars, the OpenTelemetry API, context and semconv jars, and the bson jar. The trace server needs these jars at run time. `phoenix-client-embedded` supplies Phoenix, HBase and Hadoop.

The `-trace` tarball has the tracing runtime. It uses the same top directory as the `-bin` tarball and writes only to `lib/trace`. Thus it changes no file of the `-bin` installation. Unpack it over a `-bin` installation:

```sh
tar xzf phoenix-<hbase-suffix>-<version>-bin.tar.gz -C <install-dir>
tar xzf phoenix-<hbase-suffix>-<version>-trace.tar.gz -C <install-dir>
```

The `-trace` tarball holds these files:

- `lib/trace/opentelemetry-javaagent-<agent-version>.jar`, the OpenTelemetry Java agent.
- `lib/trace/phoenix-tracing-sampler-<version>.jar`, the agent extension with the `phoenix` sampler.
- `lib/trace/hbase-env-tracing.sh.example`, the reference configuration for HBase servers.
- `lib/trace/LICENSE` and `lib/trace/NOTICE`, for the code that the agent bundles.

The trace server host needs only the `-bin` tarball. Each client host needs both tarballs. An HBase server on 2.5.0 to 2.5.11 or 2.6.0 to 2.6.2 also needs the `-trace` tarball for its agent.

### Making the TLS stores

The ingest listener uses TLS unless `ingest.authentication` is `none`. Its key store holds the private key and the certificate of the trace server. The certificate must name each host name or address that senders put in the endpoint URL. Senders check the certificate with a CA certificate in PEM form. The examples in this guide call that file `trace-ca.pem`. For a trial, the certificate can sign itself:

```sh
keytool -genkeypair -alias ingest -keyalg RSA -keysize 3072 -validity 365 \
  -dname CN=<traceserver-host> -ext SAN=dns:<traceserver-host> \
  -storetype pkcs12 -keystore <secret-dir>/ingest-keystore.p12
keytool -exportcert -rfc -alias ingest -keystore <secret-dir>/ingest-keystore.p12 \
  > <secret-dir>/trace-ca.pem
```

When `ingest.authentication` allows `mtls`, each sender also needs a client certificate and its private key, both in PEM form. The examples in this guide call these files `trace-client.pem` and `trace-client.key`. Import the CA certificate that signs the client certificates into a trust store. Set `ingest.ssl.truststore.type` to `pkcs12` for this store:

```sh
keytool -importcert -alias client-ca -file <secret-dir>/client-ca.pem \
  -storetype pkcs12 -keystore <secret-dir>/ingest-truststore.p12
```

### Creating the tables

Run `init` once before the first start. The command needs the rights to create a schema, tables and indexes. The running trace server needs only read and write access to the tables.

`init` grants no rights. It opens a Phoenix connection, and on a secure cluster the Phoenix client logs in from a keytab. Use an administrator principal with create rights. Set `hbase.myclient.principal` and `hbase.myclient.keytab` in `hbase-site.xml`, and set `hadoop.security.authentication` to `kerberos` in `core-site.xml`:

```xml
<!-- hbase-site.xml -->
<property>
  <name>hbase.myclient.principal</name>
  <value>ADMIN_PRINCIPAL@REALM</value>
</property>
<property>
  <name>hbase.myclient.keytab</name>
  <value>/KEYTAB_DIR/admin.keytab</value>
</property>

<!-- core-site.xml -->
<property>
  <name>hadoop.security.authentication</name>
  <value>kerberos</value>
</property>
```

Do not put these two `hbase.myclient` keys in the configuration of `serve`. Instead, make a copy of the normal HBase client configuration directory for `init`, add the two keys only to the `hbase-site.xml` of the copy, and point `HBASE_CONF_DIR` to the copy when you run `init`. The copy must keep all the other cluster settings, such as the ZooKeeper quorum and the server principals, because the launcher reads only the configuration in `HBASE_CONF_DIR`. When `HADOOP_CONF_DIR` does not supply `core-site.xml` with `hadoop.security.authentication=kerberos`, put that file in the copy too. If the keys stay in the configuration of `serve`, the first Phoenix connection of the daemon replaces the server login with the administrator login, and the daemon then runs with administrator rights. As an alternative, give `init` a JDBC URL that ends in the principal and the keytab with `--jdbc-url`. `init` does not read `kerberos.principal` and `kerberos.keytab`. Those keys are for `serve`.

```sh
HBASE_CONF_DIR=/INIT_CONF_DIR bin/traceserver.py init --retention-days 7
```

On a cluster with HBase ACLs, grant `READ` and `WRITE` to the trace server principal on the four tables and their indexes after `init`.

`init` creates these objects:

- `PHOENIX_TRACE.SPANS`, one row for each span.
- `PHOENIX_TRACE.TRACES`, one row for each root span, with the indexes `TRACES_BY_SESSION`, `TRACES_BY_USER` and `TRACES_BY_ID`.
- `PHOENIX_TRACE.DELETED`, the trace ids that an administrator deleted.
- `PHOENIX_TRACE.OPS`, the operation rollups for each minute.

The TTL of `SPANS`, `TRACES` and `OPS` is the retention period. The indexes follow their table. The TTL of `DELETED` is always 86400 seconds. A second run of `init` creates only the missing objects. It also changes each TTL that differs from the retention period. Thus to change the retention, set `phoenix.traceserver.retention.days` or give `--retention-days`, and run `init` again.

### Creating ingest tokens

Skip this step if all senders use client certificates. Set `phoenix.traceserver.ingest.tokens.file` first, or give `--file`. A token is 32 random bytes in base64url. `token create` makes each token from a secure random source and prints it once on standard output. The trace server does not need to run. The token file keeps only the SHA-256 digest of each token.

```sh
umask 077
bin/traceserver.py token create regionservers > <secret-dir>/regionservers.token
bin/traceserver.py token list
bin/traceserver.py token revoke <name>
```

Use one token name for each group of senders. The name is the ingest identity in the Status view and the audit log, in the form `token:<name>`. A name has 1 to 64 letters, digits, dots, hyphens or underscores. Copy each token to its senders over a secure channel. Do not put a token in a command line, a file that others can read, a ticket or a log.

## Running the trace server

The launcher reads the HBase configuration directory and `hbase-env.sh`. All trace server settings come from `hbase-site.xml` in that directory.

```sh
bin/traceserver.py serve       # run in the foreground
bin/traceserver.py start       # run in the background
bin/traceserver.py stop        # stop the background server
```

### Commands

- `start [ARGS]` runs the server in the background and writes a PID file. The PID file prevents a second instance. This command needs the Python `daemon` module. On a platform without it, run `serve` under a service manager.
- `stop` sends one SIGTERM to the background process of `start`, and returns at once.
- `serve [--jdbc-url URL]` runs the server in the foreground. This is the command when no command is given. Run `init` first.
- `init [--jdbc-url URL] [--retention-days N]` creates the missing tables and indexes and sets the TTL.
- `token create NAME [--file PATH]` makes a new ingest token.
- `token list [--file PATH]` shows the token names.
- `token revoke NAME [--file PATH]` removes a token.
- `help` shows the usage.

The token commands use the file that `phoenix.traceserver.ingest.tokens.file` sets. The `--file` option gives a different path.

### Environment

| Variable | Meaning |
| --- | --- |
| `JAVA_HOME` | The Java installation. |
| `HBASE_CONF_DIR` | The HBase configuration directory. The default is `$HBASE_HOME/conf`, then `/etc/hbase/conf`. |
| `SKIP_HBASE_ENV` | When set, the launcher does not read `hbase-env.sh`. |
| `PHOENIX_TRACESERVER_OPTS` | More JVM options, for example the heap size. |
| `HBASE_LOG_DIR` | The directory of the log and `.out` files of `start`. The default is `<tmp>/phoenix`. |
| `HBASE_PID_DIR` | The directory of the PID file of `start`. The default is `<tmp>/phoenix`. |

The files are `phoenix-<user>-traceserver.log`, `phoenix-<user>-traceserver.out` and `phoenix-<user>-traceserver.pid`.

The classpath has the configuration directory, the Hadoop configuration, the runnable trace server jar, the logging jars, the OpenTelemetry jars, the bson jar and `phoenix-client-embedded`, in this order.

The trace server never traces itself. After the user options, the launcher always adds `-Dotel.javaagent.enabled=false -Dotel.sdk.disabled=true`. Thus an agent from `JAVA_TOOL_OPTIONS` does nothing in this process. The Phoenix connections of the trace server also force `phoenix.trace.frequency=never`.

### Stopping and exit codes

SIGTERM or SIGINT starts a clean stop. The listeners close, and the writer drains its queue before the JVM shutdown hooks run. A second SIGTERM or SIGINT during the stop logs what is lost and halts the JVM at once with exit code 1. SIGHUP and all other exit paths are not clean, and they can lose spans.

`stop` sends SIGTERM to the background process of `start`. The PID file holds the PID of that process, not the PID of the JVM. That process forwards SIGTERM to the JVM and waits until the JVM exits. It forwards no other signal. A SIGINT to that process ends it and leaves the JVM running without a PID file. The PID file stays during the drain. Thus a second `stop` halts the JVM, and `start` refuses to run. The result of the stop is in the log and the `.out` file. `start` returns 0 when the background process writes the PID file, and 1 when another instance holds the PID file. The background process ends with the JVM exit code, or 128 plus the signal number, but no caller sees that code.

| Exit code | Meaning |
| --- | --- |
| 0 | The command completed. For `serve`, the server stopped cleanly. |
| 1 | A failure at run time. Examples are a cluster or file error, a token name that is in use or unknown, a server that cannot start, and a stop that fails or loses spans. |
| 2 | The command line is not valid, or a token command has no token file setting. |

Standard output gets the results of `token create` and `token list`, which are the new token and the token names. It also gets the usage text of `help` and the progress lines of `start` and `stop`. All other messages go to standard error.

### Startup checks

The server does not start when it cannot reach Phoenix, when the first load of `DELETED` fails, or when a table does not match the expected schema. The message names the missing or wrong column. The server also does not start with a setting that is not valid, and the message names the setting.

## Using the UI

Open `https://<traceserver-host>:8864/`. A UI without authentication or without TLS binds only to loopback unless `security.allow-insecure` is `true`. For that UI, open `localhost` on port 8864 from the trace server host, for example `http://localhost:8864/`, or forward the port there. Use `http` when TLS is off. The UI has these views:

- **Traces**, the recent traces, with filters.
- **Trace**, the detail of one trace as a waterfall.
- **Search** and **Session**, the traces of one `TRACE ON` session.
- **Operations**, the counts, errors and latency of each operation.
- **Service Map**, the calls between services, from a sample of recent traces.
- **Status**, the ingest counters and the state of the queue and the writer. Only an administrator sees this view.

## Client setup

### Launcher

Install the `-trace` tarball over the client installation. Then set these variables:

```sh
export PHOENIX_OTEL_TRACING_ENABLED=true
export OTEL_EXPORTER_OTLP_TRACES_ENDPOINT=https://<traceserver-host>:4318/v1/traces
export OTEL_EXPORTER_OTLP_CERTIFICATE=<path>/trace-ca.pem
# The baseline ratio for root spans that Phoenix does not request. The default is 0.0.
export OTEL_TRACES_SAMPLER_ARG=0.0
```

For mutual TLS, also set `OTEL_EXPORTER_OTLP_CLIENT_KEY` and `OTEL_EXPORTER_OTLP_CLIENT_CERTIFICATE`. For a bearer token, see [Keeping the token out of the logs](#keeping-the-token-out-of-the-logs).

The trace server accepts only `http/protobuf`. It refuses `http/json`.

The client launchers also read `hbase-env.sh` in the HBase configuration directory. A variable that `hbase-env.sh` sets replaces the value from your shell. If `hbase-env.sh` has the tracing lines of the HBase servers, the clients get the client key, the client certificate and the agent configuration file of the servers. The clients then send with the server identity, or the export fails when the client user cannot read these files. To give the clients their own settings, point `HBASE_CONF_DIR` to a client configuration directory, or set `SKIP_HBASE_ENV`.

`PHOENIX_OTEL_TRACING_ENABLED` must be `true`. Case does not matter. The launcher then searches for the agent in this order:

1. `OPENTELEMETRY_JAVAAGENT_PATH`. If this value is not a file, the launcher logs a warning and goes on with the search.
2. `<phoenix>/lib/trace`.
3. `$HBASE_HOME/lib/trace`.

In a directory with more than one agent, the jar with the highest manifest `Implementation-Version` wins. The launcher finds the sampler in `<phoenix>/lib/trace`, or in `phoenix-tracing-sampler/target` of a source tree. If the agent or the sampler is missing, the launcher stops before Java starts and lists the places it searched. A 1.x agent exports with gRPC by default, and the trace server accepts only OTLP/HTTP. Thus the launcher warns about a 1.x agent unless the protocol is `http/protobuf`.

The launcher adds these JVM options:

```text
-javaagent:<agent>
-Dotel.javaagent.extensions=<sampler>
-Dotel.traces.sampler=phoenix
-Dotel.service.name=phoenix-<tool>
-Dotel.metrics.exporter=none
-Dotel.logs.exporter=none
-Dotel.instrumentation.common.default-enabled=false
-Dotel.instrumentation.opentelemetry-api.enabled=true
-Dotel.instrumentation.executors.enabled=true
```

The tool is `sqlline`, `psql`, `pherf` or `performance`. The launcher does not add the service name when `OTEL_SERVICE_NAME`, `service.name` in `OTEL_RESOURCE_ATTRIBUTES`, or a `-D` option in `JAVA_TOOL_OPTIONS`, `JDK_JAVA_OPTIONS` or the user options sets it. The user options are `PHOENIX_OPTS`, or `HBASE_OPTS` when `PHOENIX_OPTS` is empty. `sqlline.py`, `psql.py` and `performance.py` put them after these flags, so a user value wins. `pherf-standalone.py` reads no user options. The JVM reads `JAVA_TOOL_OPTIONS` and `JDK_JAVA_OPTIONS` before the command line, so a value there does not override these flags.

The agent exports only the spans that HBase and Phoenix make through the OpenTelemetry API. The executors instrumentation carries the trace context into the HBase client thread pools. See [Lost server spans](#lost-server-spans).

### The phoenix sampler

The `phoenix` sampler lets the Phoenix client decide which traces to sample.

- A span with a valid parent follows the sampled flag of the parent.
- A root span that Phoenix requests uses the ratio of the request. With no ratio, the sampler uses 1.0. A ratio that is NaN or outside 0.0 to 1.0 counts as not requested.
- All other root spans use the baseline ratio from `otel.traces.sampler.arg` or `OTEL_TRACES_SAMPLER_ARG`. The default is 0.0. A value that is not a number from 0.0 to 1.0 makes the agent configuration fail.

With a different sampler, Phoenix cannot request traces, and `TRACE ON` has no effect.

### Client properties

Set these properties in the client `hbase-site.xml` or in the connection properties.

| Property | Default | Meaning |
| --- | --- | --- |
| `phoenix.trace.frequency` | `never` | `never`, `always` or `probability`. `always` requests every statement at ratio 1.0. An unknown value acts as `never` and logs one warning. |
| `phoenix.trace.probability.threshold` | `0.05` | The ratio for `probability`. A bad value falls back to the default with one warning. |
| `phoenix.trace.statement.text.enabled` | `false` | When true, spans record the statement text in `db.query.text`. |
| `phoenix.annotation.<key>` | none | Each connection annotation becomes a span attribute. |

Statement text can hold literal values from the application. Turn it on only where those values may go to the trace store.

These retired properties have no effect: `phoenix.trace.enabled`, `phoenix.trace.batchSize`, `phoenix.trace.threadPoolSize`, `phoenix.trace.traceBufferSize`, `phoenix.trace.read.pagesize`, `phoenix.trace.statsTableName` and all properties with the prefix `phoenix.trace.custom.annotation`. The first connection that sets any of them logs one warning for the process. The warning names all the retired properties of that connection.

### TRACE ON and TRACE OFF

`TRACE ON` asks for the traces of the next statements on the connection.

```sql
TRACE ON;
TRACE ON WITH SAMPLING 0.25;
TRACE OFF;
```

- `TRACE ON` with no sampling clause uses ratio 1.0.
- `WITH SAMPLING` needs a numeric literal from 0.0 to 1.0. Any other value fails with error 222 (`INVALID_TRACE_SAMPLING_RATIO`, SQLSTATE 22023).
- Each `TRACE ON` makes a new random session id that is not zero. It returns the id as a `BIGINT` in the column `trace_id`.
- After `TRACE ON`, each statement gets its own root span. The span has the attributes `phoenix.trace.requested`, `phoenix.trace.ratio` and `phoenix.trace.session.id`.
- `TRACE OFF` returns the id of the session that it ends. With no active session, it returns one row with `NULL`.
- If the application has an active span, the statement becomes a child of that span.

The Search view of the UI finds the traces of a session.

### Changes from the old tracing

- Each statement has its own trace.
- Span names do not hold table names. The attribute `db.collection.name` holds them.
- The old tracing web application, `SYSTEM.TRACING_STATS` and the retired properties are removed.

## Region server and master setup

`lib/trace/hbase-env-tracing.sh.example` in the `-trace` tarball is the reference configuration. Copy the lines that you need into `hbase-env.sh` on each HBase server, and restart the server. The Phoenix launchers on the same host also read this `hbase-env.sh`. See [Launcher](#launcher). The main lines use mutual TLS, the default ingest mode. The agent path is optional on HBase 2.5.12 and later 2.5 releases, and on 2.6.3 and later. The main lines are:

```sh
export HBASE_OTEL_TRACING_ENABLED=true
# Optional on HBase 2.5.12 and later 2.5 releases, and on 2.6.3 and later. See below.
# export OPENTELEMETRY_JAVAAGENT_PATH=<path>/opentelemetry-javaagent-<agent-version>.jar
export OTEL_TRACES_SAMPLER=parentbased_always_off
export OTEL_TRACES_EXPORTER=otlp
export OTEL_METRICS_EXPORTER=none
export OTEL_LOGS_EXPORTER=none
export OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf
export OTEL_EXPORTER_OTLP_TRACES_ENDPOINT=https://<traceserver-host>:4318/v1/traces
export OTEL_EXPORTER_OTLP_CERTIFICATE=<hbase-conf>/trace-ca.pem
export OTEL_EXPORTER_OTLP_CLIENT_KEY=<hbase-conf>/trace-client.key
export OTEL_EXPORTER_OTLP_CLIENT_CERTIFICATE=<hbase-conf>/trace-client.pem
export OTEL_INSTRUMENTATION_COMMON_DEFAULT_ENABLED=false
export OTEL_INSTRUMENTATION_OPENTELEMETRY_API_ENABLED=true
export OTEL_INSTRUMENTATION_EXECUTORS_ENABLED=true
export HBASE_REGIONSERVER_OPTS="$HBASE_REGIONSERVER_OPTS -Dotel.resource.attributes=service.name=hbase-regionserver"
export HBASE_MASTER_OPTS="$HBASE_MASTER_OPTS -Dotel.resource.attributes=service.name=hbase-master"
```

The HBase user must own `trace-client.key`, and its mode must be 0600.

`bin/hbase` attaches the agent when `HBASE_OTEL_TRACING_ENABLED` is true. It uses `OPENTELEMETRY_JAVAAGENT_PATH`, or the agent in `$HBASE_HOME/lib/trace`. HBase 2.5.12 and later 2.5 releases, and 2.6.3 and later, ship a 2.x agent there. HBase 2.5.0 to 2.5.11 and 2.6.0 to 2.6.2 ship agent 1.15.0, and no test covers it. On those releases, unpack the `-trace` tarball on each HBase server and set `OPENTELEMETRY_JAVAAGENT_PATH` to its agent. The servers do not need the `phoenix` sampler.

`parentbased_always_off` is the sampling contract of the servers. A server span is sampled only when its parent is sampled, so a server never starts a trace. The trace server counts the root spans that break this contract. These are root spans of the server kind, and root spans from a service in `phoenix.traceserver.server.service.names`. The trace server still stores these spans. The counts show in the Status view and as `rootServerKind` and `rootServerService` in the ingest summary of the audit log. Keep the service names `hbase-regionserver` and `hbase-master` so that these counts work.

### Keeping the token out of the logs

At startup, HBase logs its process environment and its JVM arguments. The skip list of the environment log does not match `OTEL_EXPORTER_OTLP_HEADERS`. Thus a bearer token in that variable or in a `-D` option goes to the server log. Use client certificates where you can. For a token on a production server, put the header in an agent configuration file that only the HBase user can read:

```sh
umask 077
printf 'otel.exporter.otlp.headers=Authorization=Bearer %s\n' "$(cat <secret-dir>/regionservers.token)" \
  > <hbase-conf>/trace-agent.properties
chown <hbase-user> <hbase-conf>/trace-agent.properties
chmod 0600 <hbase-conf>/trace-agent.properties
```

Then point the agent to the file in `hbase-env.sh`. The log shows only the path.

```sh
export OTEL_JAVAAGENT_CONFIGURATION_FILE=<hbase-conf>/trace-agent.properties
```

The option `-Dotel.javaagent.configuration-file=<path>` does the same. The agent in the `-trace` tarball and the agent in `$HBASE_HOME/lib/trace` accept both the variable and the option. A token in `OTEL_EXPORTER_OTLP_HEADERS` is acceptable only in a test environment. Clients can use the same kind of file.

### Lost server spans

The blocking HBase client in HBase 2.5 and 2.6 sends batch and scan RPCs from its own thread pool. That pool does not carry the trace context. Thus the region server spans of these RPCs have no parent, and the server sampler drops them. The `phoenix.index.*` spans below them are lost too. Coprocessor endpoint RPCs, for example to `SYSTEM.CATALOG`, keep their parent.

The executors instrumentation of the agent carries the context across the HBase pools on all HBase versions. Turn it on for clients and servers:

- Clients: `-Dotel.instrumentation.executors.enabled=true`. The launchers add it.
- Servers: `OTEL_INSTRUMENTATION_EXECUTORS_ENABLED=true` in `hbase-env.sh`.

An application that embeds its own OpenTelemetry SDK and runs without the agent does not get this fix.

## Trace server configuration

All settings are in `hbase-site.xml` and have the prefix `phoenix.traceserver.`. The tables below leave out the prefix.

In this guide, a secure cluster is a cluster where `hbase.security.authentication` is `kerberos`. A secure cluster also needs `hadoop.security.authentication` set to `kerberos`. Listener security is the set of strict startup rules for the two listeners. It is in effect on a secure cluster unless `security.require-secure-listeners` is `false`. See [Listener security](#listener-security).

### Example

This example is for a cluster without Kerberos. The UI has no authentication, so it binds to loopback. Senders use bearer tokens. Replace each value in capital letters.

```xml
<property>
  <name>phoenix.traceserver.server.id</name>
  <value>TRACESERVER_HOST:4318</value>
</property>
<property>
  <name>phoenix.traceserver.ingest.bind.address</name>
  <value>INGEST_ADDRESS</value>
</property>
<property>
  <name>phoenix.traceserver.ingest.authentication</name>
  <value>token</value>
</property>
<property>
  <name>phoenix.traceserver.ingest.tokens.file</name>
  <value>/SECRET_DIR/ingest-tokens</value>
</property>
<property>
  <name>phoenix.traceserver.ingest.ssl.keystore.location</name>
  <value>/SECRET_DIR/ingest-keystore.p12</value>
</property>
<property>
  <name>phoenix.traceserver.ingest.ssl.keystore.type</name>
  <value>pkcs12</value>
</property>
<property>
  <name>phoenix.traceserver.ingest.ssl.keystore.password</name>
  <value>KEYSTORE_PASSWORD</value>
</property>
```

With this example, HBase servers send the token from an agent configuration file and leave out the two client certificate lines. See [Keeping the token out of the logs](#keeping-the-token-out-of-the-logs). For mutual TLS, set `ingest.authentication` to `mtls` and add `ingest.ssl.truststore.location`, `ingest.ssl.truststore.type` and `ingest.ssl.truststore.password`.

Keep store passwords out of `hbase-site.xml` where you can. A Hadoop credential provider, set with `hadoop.security.credential.provider.path`, can supply each password. Point `HBASE_CONF_DIR` to a directory that only the service user can read, so that clients do not read the store passwords.

### Storage and identity

| Key | Default | Meaning |
| --- | --- | --- |
| `jdbc.url` | `jdbc:phoenix` | The Phoenix JDBC URL. `--jdbc-url` overrides it. |
| `kerberos.principal` | none | The login principal. Required on a secure cluster. The server replaces `_HOST`. |
| `kerberos.keytab` | none | The keytab of that principal. Required on a secure cluster. |
| `retention.days` | `7` | The table TTL in whole days, from 1 to 24855. |
| `server.id` | `<canonical-host>:<ingest-port>` | The id of this server in the operation rollups. |

Each trace server needs its own `server.id`. The key is required when `ingest.port` is 0. The id has at most 512 characters and no control characters.

### UI listener

| Key | Default | Meaning |
| --- | --- | --- |
| `http.bind.address` | see below | The bind address. |
| `http.port` | `8864` | The port. 0 picks a free port. |
| `http.authentication` | `none` | `kerberos`, `ldap` or `none`. |
| `http.spnego.kerberos.principal` | none | The SPNEGO principal. The server replaces `_HOST`. |
| `http.spnego.kerberos.keytab` | none | The SPNEGO keytab. |
| `http.spnego.kerberos.name.rules` | none | The Kerberos name rules for the short user name. |
| `http.spnego.kerberos.proxyuser.enable` | `false` | Allows `doAs` for a trusted gateway. |
| `http.signature.secret.file` | none | The file with the secret that signs the authentication cookie. |
| `http.ldap.providerurl` | none | The LDAP URL. |
| `http.ldap.basedn` | none | The base DN, for OpenLDAP style binds. |
| `http.ldap.binddomain` | none | The bind domain, for Active Directory style binds. |
| `http.ldap.enablestarttls` | `false` | Use StartTLS on the LDAP connection. |
| `http.ssl.enabled` | `false` | Serve the UI over TLS. |
| `http.ssl.*` | see below | The key store and trust store of the UI. |
| `http.csrf.header` | `X-XSRF-HEADER` | The header that each POST must have. Letters, digits and hyphens only. |
| `http.hsts.value` | `max-age=63072000;includeSubDomains` | The HSTS header. The server sends it only with TLS. Printable ASCII only. |
| `http.threads.max` | `16` | The largest number of UI threads. |
| `security.allow-insecure` | `false` | `true` lets a UI without authentication or TLS, or ingest with `none`, bind to an address that is not loopback. The value must be `true` or `false`. |
| `security.require-secure-listeners` | the cluster security | `true` applies the secure listener rules to both listeners. `false` removes them. The store login always follows the cluster. The value must be `true` or `false`. |
| `insecure.user` | `anonymous` | The user name of all requests when the UI has no authentication. |

With no bind address, the server binds to `0.0.0.0` when listener security is in effect and to `127.0.0.1` when it is not. The Content Security Policy is fixed, and `X-Frame-Options` is `DENY`. The trace server ignores the `hbase.http.*` filter and thread keys and `hbase.ssl.enabled`. It uses its own keys above.

### Ingest listener

| Key | Default | Meaning |
| --- | --- | --- |
| `ingest.bind.address` | see below | The bind address. |
| `ingest.port` | `4318` | The port. 0 picks a free port. Then `server.id` is required. |
| `ingest.authentication` | `mtls` | `mtls`, `token`, `mtls,token`, or `none`. |
| `ingest.allowed.subjects` | none | Patterns for the client certificate subjects that may send. |
| `ingest.tokens.file` | none | The token file. |
| `ingest.tokens.reload.interval.ms` | `10000` | How often the server checks the token file. |
| `ingest.ssl.*` | see below | The key store and trust store of the ingest listener. |
| `ingest.threads.max` | `32` | The largest number of ingest threads. The minimum is 4. |
| `ingest.threads.min` | `8` | The smallest number of ingest threads. It must not be more than the maximum. |
| `ingest.max.connections` | `1024` | The largest number of open connections. |

The bind address follows the same default rule as the UI. Thus when listener security is not in effect, the ingest listener binds to loopback until you set `ingest.bind.address`.

TLS is on for ingest unless the mode is `none`. The protocols are TLSv1.3 and TLSv1.2. The server refuses weak cipher suites and renegotiation. The TLS modes always require a key store. A trust store is required when `mtls` is allowed. A token file is required when `token` is allowed.

- `mtls` requires a client certificate.
- `token` requires a bearer token in the `Authorization` header.
- `mtls,token` asks for a certificate but does not require one. An allowed certificate has priority. A trusted certificate whose subject is not allowed gets 403, also with a valid token. Without a certificate, the request needs a valid token.
- `none` serves plain HTTP with no key store and no authentication. It cannot be combined with `mtls` or `token`. The server refuses it when listener security is in effect. The server also refuses it when any `ingest.ssl.*`, token or subject key is set, because those keys do nothing in this mode. The check does not see a password that comes only from a credential provider. The listener binds to an address that is not loopback only with `security.allow-insecure=true`. Every sender has the identity `<anonymous>`, and all senders share one rate limit. The server logs a warning at start. Senders use an `http://` endpoint with no CA certificate and no client certificate.

`ingest.allowed.subjects` holds regular expressions for subjects in RFC 2253 form. A pattern must match the full subject. Put one pattern on each line. A comma does not separate patterns, because subjects contain commas. With no value, every certificate that the trust store accepts may send.

Keep `ingest.max.connections` below the file descriptor limit of the process. The connection idle timeout is 30 seconds. The idle timeout of a thread is 60 seconds. The request queue holds 1024 requests or `ingest.max.connections`, whichever is larger.

### TLS stores

Each listener reads its stores from its prefix, `http.ssl.` or `ingest.ssl.`.

| Key after the prefix | Default |
| --- | --- |
| `keystore.location` | none |
| `keystore.password` | none |
| `keystore.type` | `jks` |
| `keystore.keypassword` | the key store password |
| `truststore.location` | none |
| `truststore.password` | none |
| `truststore.type` | `jks` |

A Hadoop credential provider, set with `hadoop.security.credential.provider.path`, can supply the three passwords. With `ingest.authentication` set to `none`, the server refuses every `ingest.ssl.*` key.

### Ingest limits

A request limit rejects the whole request. An item limit truncates or drops part of a span, and the server still stores the span.

| Key | Default | Meaning |
| --- | --- | --- |
| `ingest.max.request.bytes` | 4 MiB | The size of the request body as it arrives, before decompression. |
| `ingest.max.decompressed.bytes` | 16 MiB | The decompressed size. All documents in one request share it. |
| `ingest.max.spans.per.request` | `10000` | The spans in one request. |
| `ingest.max.attributes.per.span` | `128` | The attributes of a span, a resource or an event. |
| `ingest.max.attribute.key.length` | `256` | The key length in characters. The server truncates longer keys. |
| `ingest.max.attribute.value.bytes` | `4096` | The value size. The server truncates longer values, span names and status messages. |
| `ingest.max.events.per.span` | `128` | The events of a span. |

The nesting depth of values is fixed at 8.

The ingest listener answers with these status codes:

- 401 for a missing or bad bearer token.
- 403 for a certificate subject that is not allowed.
- 415 for a content type other than `application/x-protobuf`, for example from `http/json`, or a content encoding other than gzip or identity.
- 404 and 405 for a path other than `/v1/traces` or a method other than POST.
- 413 for a request over `ingest.max.request.bytes` or `ingest.max.decompressed.bytes`.
- 400 for a body that the server cannot read or decode, or that has more spans than `ingest.max.spans.per.request`.
- 408 for a body that does not arrive in time.
- 429 when the identity is over its rate limit.
- 503 when the queue cannot take any span of the request.
- 500 for an internal failure of the server.
- 200 with a partial success count when the server rejects or drops only some spans.

A 429 or 503 response has a `Retry-After` header of at most 60 seconds.

A missing client certificate in `mtls` mode, or a certificate that the trust store does not accept, fails the TLS handshake. The client then gets no status code. The server counts the failure as a rejected request and writes it to the audit log.

### Queue, rate and writer

| Key | Default | Meaning |
| --- | --- | --- |
| `ingest.rate.spans.per.second` | `10000` | The span rate of each identity. |
| `ingest.rate.burst.spans` | `20000` | The bucket size of each identity. |
| `queue.capacity` | `100000` | The spans in the writer queue. |
| `queue.max.bytes` | see below | The bytes in the writer queue. |
| `writer.batch.size` | `1000` | The spans in one commit. |
| `writer.flush.interval.ms` | `1000` | The longest time that a span waits in a batch before a commit. |

The rate limit is a token bucket for each identity. A request larger than the burst passes when the bucket is full, and the bucket then goes below zero. The default of `queue.max.bytes` is a quarter of the maximum heap, with a cap of 256 MiB.

A full queue drops spans and counts them for the identity. Ingest never waits for storage. The writer does not retry a failed commit. It drops the batch and counts it. A data error keeps the connection. After any other failure, the writer opens a new connection after a backoff from 500 ms up to 30 seconds. One batch holds at most 8 MiB. The writer drops a span over 4 MiB. The operation rollup runs every 15 seconds. A clean stop drains the queue for at most 30 seconds.

### Attribute policy

| Key | Default | Meaning |
| --- | --- | --- |
| `attributes.drop` | none | Patterns for attribute keys that the server does not store. |
| `attributes.redact` | none | Patterns for attribute keys whose values the server hides. |

See [Dropping and redacting attributes](#dropping-and-redacting-attributes).

### Authorization

| Key | Default | Meaning |
| --- | --- | --- |
| `acl.admin` | `" "`, nobody | The Hadoop ACL of the administrators. |
| `acl.viewer` | `" "`, nobody | The Hadoop ACL of the viewers. |
| `viewer.scope` | `own` | `own` or `all`. The traces that a viewer who is not an administrator sees. |

### Other settings

| Key | Default | Meaning |
| --- | --- | --- |
| `server.service.names` | `hbase-regionserver,hbase-master` | The services that must not start traces. |
| `servicemap.max.traces` | `500` | The number of recent traces that the service map reads. |

## Security

### UI authentication

The UI listener uses SPNEGO (`kerberos`), LDAP (`ldap`) or no authentication (`none`). The server checks these rules at start:

- When listener security is in effect, the UI needs `kerberos` or `ldap`, and `http.ssl.enabled=true`. `security.allow-insecure` does not waive this rule.
- LDAP sends passwords, so it needs TLS on the UI and an `http.ldap.providerurl`.
- LDAP needs an `ldaps` URL or StartTLS, but not both.
- LDAP needs exactly one of `http.ldap.basedn` and `http.ldap.binddomain`.
- A UI without authentication or without TLS binds only to a loopback address. `security.allow-insecure=true` removes that limit.

A UI without authentication is in insecure mode. The server logs a warning, and every request acts as `insecure.user` with administrator rights. In insecure mode, the Host header must be an IP address, `localhost` or the bind address. With a bind address that is not loopback, the local host names are also allowed. This check stops a hostile web page that uses DNS rebinding. Use insecure mode only for local development or on a private test network.

The trace server treats the cluster as secure when `hbase.security.authentication` is `kerberos` in `hbase-site.xml`. On a secure cluster, `hadoop.security.authentication` must also be `kerberos`. Also set `kerberos.principal` and `kerberos.keytab` for the server login, `http.ssl.keystore.password` from a credential provider, and the ingest stores. To run the listeners without these rules on a secure cluster, see [Listener security](#listener-security).

SPNEGO example:

```xml
<property>
  <name>phoenix.traceserver.http.authentication</name>
  <value>kerberos</value>
</property>
<property>
  <name>phoenix.traceserver.http.spnego.kerberos.principal</name>
  <value>HTTP/_HOST@REALM</value>
</property>
<property>
  <name>phoenix.traceserver.http.spnego.kerberos.keytab</name>
  <value>/KEYTAB_DIR/spnego.keytab</value>
</property>
<property>
  <name>phoenix.traceserver.http.ssl.enabled</name>
  <value>true</value>
</property>
<property>
  <name>phoenix.traceserver.http.ssl.keystore.location</name>
  <value>/SECRET_DIR/ui-keystore.jks</value>
</property>
<property>
  <name>phoenix.traceserver.acl.admin</name>
  <value>ADMIN_USERS ADMIN_GROUPS</value>
</property>
<property>
  <name>phoenix.traceserver.acl.viewer</name>
  <value>VIEWER_USERS VIEWER_GROUPS</value>
</property>
```

### Listener security

`security.require-secure-listeners` decides whether the two listeners apply the secure listener rules. With no value, it follows the cluster security. When the rules apply, the UI needs `kerberos` or `ldap` and TLS, the ingest listener refuses `none`, and both listeners bind to `0.0.0.0` by default. When they do not apply, both listeners bind to `127.0.0.1` by default. The loopback rule, `security.allow-insecure` and the startup warnings apply in both cases.

| Cluster secure | Key | Listener security | UI rule | Ingest `none` | Default bind | Store login |
| --- | --- | --- | --- | --- | --- | --- |
| no | unset | off | off | allowed | `127.0.0.1` | none |
| yes | unset | on | on | refused | `0.0.0.0` | keytab |
| no | `true` | on | on | refused | `0.0.0.0` | none |
| yes | `false` | off | off, with a warning | allowed | `127.0.0.1` | keytab |
| no | `false` | off | off | allowed | `127.0.0.1` | none |

The key never changes store security. On a secure cluster, the server always logs in from `kerberos.keytab`, and the Phoenix connections always use Kerberos. When the key is `false` on a secure cluster, the server logs a warning at start.

This key lets a test harness run the trace server without listener security on a private network, while the trace store is a secure Phoenix cluster:

```xml
<property>
  <name>hbase.security.authentication</name>
  <value>kerberos</value>
</property>
<property>
  <name>phoenix.traceserver.kerberos.principal</name>
  <value>traceserver/_HOST@REALM</value>
</property>
<property>
  <name>phoenix.traceserver.kerberos.keytab</name>
  <value>/KEYTAB_DIR/traceserver.keytab</value>
</property>
<property>
  <name>phoenix.traceserver.security.require-secure-listeners</name>
  <value>false</value>
</property>
<property>
  <name>phoenix.traceserver.http.authentication</name>
  <value>none</value>
</property>
<property>
  <name>phoenix.traceserver.ingest.authentication</name>
  <value>none</value>
</property>
<property>
  <name>phoenix.traceserver.http.bind.address</name>
  <value>0.0.0.0</value>
</property>
<property>
  <name>phoenix.traceserver.ingest.bind.address</name>
  <value>0.0.0.0</value>
</property>
<property>
  <name>phoenix.traceserver.security.allow-insecure</name>
  <value>true</value>
</property>
```

With this setup, every host that reaches the listeners acts as an administrator. It can read and delete all traces and sessions, and it can send spans. The server does these actions on the store with its own Kerberos login. Use this setup only on a private network that the harness controls.

### Roles

`acl.admin` and `acl.viewer` are Hadoop ACLs, in the form `user1,user2 group1,group2`. The Kerberos name rules give the short user name. The default admits nobody.

- An administrator sees all traces, reads the Status view, and deletes traces and sessions.
- A viewer sees traces as `viewer.scope` sets. With `own`, a viewer sees only the traces whose root span has the viewer as the Phoenix user. A trace of another user gives 404, so a guessed id shows nothing. With `all`, a viewer sees all traces.
- Every viewer sees the Operations and Service Map views, because they hold only aggregates.
- An administrator is also a viewer.
- Any other authenticated user gets 403. A request without authentication gets 401.

### CSRF and headers

Each POST must have the header that `http.csrf.header` names, or it gets 400. The UI sends it. The UI listener serves only GET and HEAD, and POST below `/api/`. The server sets a fixed Content Security Policy and `X-Frame-Options: DENY`. With TLS, it also sets the HSTS header.

### Ingest authentication

The ingest listener uses mutual TLS, bearer tokens, or both. With `none`, it uses no authentication. See [Ingest listener](#ingest-listener). The identity of a certificate is its RFC 2253 subject. The identity of a token is `token:<name>`. With `none`, every sender has the identity `<anonymous>`. The Status view, the counters and the rate limits use these identities.

### Token file

Each line of the token file is `name:sha256hex`. A line that starts with `#` is a comment. `token create` and `token revoke` write the file atomically at mode 0600, under a lock file.

`token create` and `token revoke` refuse these cases:

- A directory that group or others can write.
- A directory that another user owns. Root may use the directory of the service user.
- A symbolic link at the token file.
- When root runs the command, a parent directory that root does not own, or that group or others can write.

`token list` only reads the file. It warns when group or others can access the file.

The server checks the file at start and at each reload:

- At start, a missing file gives an empty token set and a warning. A file that fails a check stops the start.
- At reload, a file that group or others can access, or that a user other than root or the process user owns, revokes all tokens. A deleted file also revokes all tokens.
- At reload, a read or parse error keeps the old tokens.

A new or revoked token takes effect at the next reload, with no restart.

### Audit log

The audit logger is `SecurityLogger.org.apache.phoenix.traceserver`. Its lines go to the trace server log unless `bin/log4j2.properties` sends the logger to a different appender. The audit log records UI reads, refusals, failed authentications and deletions. UI records replace each character that is not printable ASCII with a question mark, with at most 256 characters in each value. Ingest records replace control characters with a question mark, with at most 512 characters in each value. A cut value ends in three dots. Records never hold attribute values, parameter values or token values. They show only token names.

The server writes at most 100 ingest refusal lines a minute in total. The counters stay exact. Once a minute, the server also writes a summary for each identity whose counters changed in that minute:

```text
Ingest summary: identity=token:<name> ... accepted=<n> truncated=<n> dropped=<n> rejected=<n> rateLimited=<n> requestsRejected=<n> rootServerKind=<n> rootServerService=<n>
```

With `ingest.authentication` set to `none`, the summary shows `identity=<anonymous>`.

## Sizing

Trace volume comes in bursts, and one statement can make many spans. A burst can overflow three places:

1. The span queue of the agent, on each client and server.
2. The rate limit of the identity on the trace server.
3. The writer queue of the trace server.

Size these settings for the workload:

- `OTEL_BSP_MAX_QUEUE_SIZE` on clients and servers. A larger queue holds a burst until the agent exports it. `OTEL_BSP_SCHEDULE_DELAY` sets how often the agent exports.
- `ingest.rate.spans.per.second` and `ingest.rate.burst.spans`. When many servers share one identity, for example one token for all region servers, their spans share one bucket.
- `queue.capacity` and `queue.max.bytes`. The default byte limit depends on the heap. Raise the heap with `PHOENIX_TRACESERVER_OPTS` when you raise this limit.

There is no cap on the spans of one trace, and the server does not collapse similar spans. Lost spans show as `dropped` or `rateLimited` in the ingest summary and in the Status view. Check these counters after a change to the workload.

### Attribute values

The server truncates each attribute value over `ingest.max.attribute.value.bytes`, which is 4096 bytes by default. Long exception stack traces and the process command line often pass this limit. Raise the limit if you need the full values. Then also check `ingest.max.request.bytes` and `ingest.max.decompressed.bytes`. One export batch of the agent has up to 512 spans, and one batch must fit in one request.

For example, a test cluster that must lose no span and cut no value used these settings:

| Key | Value |
| --- | --- |
| `ingest.max.attribute.value.bytes` | `65536` |
| `ingest.max.request.bytes` | `33554432` |
| `ingest.max.decompressed.bytes` | `67108864` |
| `queue.capacity` | `400000` |
| `queue.max.bytes` | `536870912` |
| `ingest.rate.spans.per.second` | `50000` |
| `ingest.rate.burst.spans` | `200000` |

That cluster ran the trace server with a 2 GiB heap. It set `OTEL_BSP_MAX_QUEUE_SIZE=65536` and `OTEL_BSP_SCHEDULE_DELAY=1000` on clients and servers. Use these values as a start, not as a rule.

## Dropping and redacting attributes

`attributes.drop` and `attributes.redact` take regular expressions. Separate them with new lines or commas. A pattern must match the full key.

- The server does not store an attribute that a drop pattern matches.
- A redacted attribute keeps its key, and its value becomes `<redacted>`.
- Drop has priority over redact.
- The policy applies to the top level keys of span, resource and event attributes. It runs after key truncation, so a pattern matches the key that the server stores.
- The status message of an error span often repeats the exception message. Thus a rule that matches `exception.message` also drops or redacts the span status message.

Example:

```xml
<property>
  <name>phoenix.traceserver.attributes.drop</name>
  <value>process\.command_line</value>
</property>
<property>
  <name>phoenix.traceserver.attributes.redact</name>
  <value>db\.query\.text
exception\.message</value>
</property>
```

## Retention and deletion

HBase removes trace rows when the table TTL expires. To change the retention, see [Creating the tables](#creating-the-tables).

An administrator can delete one trace from the Trace view, or purge a session from the Session view. A session purge deletes the traces of all users in the session. One purge deletes at most 1000 traces. When more traces remain, the UI offers a purge of the next 1000. The UI asks for a confirmation, and the audit log records each deletion. A deletion has these steps:

1. The server writes a row to `DELETED`.
2. The server waits up to 30 seconds for the writer batch in flight.
3. The server deletes the rows from `SPANS` and `TRACES`.

The writer drops late spans of a deleted trace. It keeps at most 100000 deleted ids in memory for 24 hours. The server runs a second deletion 90 seconds later. This delay is the 60 second reload of `DELETED` plus 30 seconds. At most 10000 traces can wait for the second deletion. After a restart, the server schedules the second deletions again, with a margin of 10 minutes.

The operation rollups in `OPS` do not change on deletion. They hold only counts and latency histograms.

A Phoenix `DELETE` hides the rows at once. HBase removes the data from disk at the next major compaction of the trace tables.

## JDK support

- The trace server and the sampler run on Java 8 and later.
- Phoenix uses OpenTelemetry 1.49.0. The Phoenix code that runs in region servers uses only the OpenTelemetry API of release 1.15.0, because HBase 2.5.0 to 2.5.11 and 2.6.0 to 2.6.2 ship that API.
- The sampler compiles against 1.49.0, but it uses only SDK classes that release 1.15.0 also has. It bundles no dependencies.
- On JDK 11 and later, all launchers add the JVM module flags of the `hbase` script. This includes `traceserver.py`.
- A full cluster test ran every process on JDK 17. Its HBase processes also had these options in `HBASE_OPTS` for Phoenix server code:

  ```sh
  --add-opens java.base/jdk.internal.util.random=ALL-UNNAMED
  --add-opens java.base/java.net=ALL-UNNAMED
  ```

- That cluster used HBase 2.6. No full cluster test ran on HBase 2.5, JDK 11 or JDK 21.

## Known limitations

- **Span volume.** There is no span cap for each trace and no span collapse. A burst can overflow the agent queue, the rate limit or the writer queue. See [Sizing](#sizing).
- **Attribute values.** The server truncates values over 4096 bytes by default. See [Attribute values](#attribute-values).
- **Context without the agent.** An application without the agent loses the region server spans of batch and scan RPCs. See [Lost server spans](#lost-server-spans).
- **HA connections.** If `TRACE ON` fails on one cluster of a parallel HA connection, the session ids of the two clusters drift apart.
- **Several trace servers.** Each server needs its own `server.id`. A deletion on one server reaches the others after the 60 second reload of `DELETED` and the second deletion. Each server counts only the spans that it receives, and the server counts each span at most one time. A lost span is not counted, so the counts can be low.
- **HBase ACLs.** `init` grants nothing. A table grant reaches only the indexes that exist at grant time, and a schema grant needs namespace mapping.
- **Paths with spaces.** The launchers do not quote paths with spaces. Install Phoenix in a path without spaces.
