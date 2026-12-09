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
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.security.User;
import org.apache.hadoop.security.authorize.AccessControlList;
import org.apache.phoenix.query.QueryServices;

/**
 * Configuration keys and default values of the trace server. The values come from hbase-site.xml on
 * the classpath.
 */
public final class TraceServerConfig {

  /** Number of days that the trace tables keep their data. */
  public static final String RETENTION_DAYS_KEY = "phoenix.traceserver.retention.days";
  public static final int DEFAULT_RETENTION_DAYS = 7;

  /** Path of the file that holds the names and SHA-256 digests of the ingest bearer tokens. */
  public static final String INGEST_TOKENS_FILE_KEY = "phoenix.traceserver.ingest.tokens.file";

  /** JDBC URL that lets the Phoenix driver find the cluster from hbase-site.xml. */
  public static final String DEFAULT_JDBC_URL = "jdbc:phoenix";

  /** Seconds in one day. */
  public static final int SECONDS_PER_DAY = 86400;

  /** The largest retention in days whose value in seconds fits in an int. */
  public static final int MAX_RETENTION_DAYS = Integer.MAX_VALUE / SECONDS_PER_DAY;

  /** Prefix of all trace server configuration keys. */
  public static final String PREFIX = "phoenix.traceserver.";

  // Storage connection and service identity

  /** JDBC URL of the Phoenix connections of the trace server. */
  public static final String JDBC_URL_KEY = PREFIX + "jdbc.url";

  /** Kerberos principal of the trace server for its Phoenix connections on a secure cluster. */
  public static final String KERBEROS_PRINCIPAL_KEY = PREFIX + "kerberos.principal";

  /** Keytab file of the trace server principal. */
  public static final String KERBEROS_KEYTAB_KEY = PREFIX + "kerberos.keytab";

  // UI and query API listener

  /** Bind address of the UI listener. With no value, see {@link #bindAddress}. */
  public static final String HTTP_BIND_ADDRESS_KEY = PREFIX + "http.bind.address";

  /** Port of the UI listener. */
  public static final String HTTP_PORT_KEY = PREFIX + "http.port";
  public static final int DEFAULT_HTTP_PORT = 8864;

  /**
   * Authentication of the UI listener: kerberos, ldap or none. None is valid only when listener
   * security is off.
   */
  public static final String HTTP_AUTHENTICATION_KEY = PREFIX + "http.authentication";

  /** SPNEGO principal of the UI listener. The text _HOST becomes the host name. */
  public static final String HTTP_SPNEGO_PRINCIPAL_KEY = PREFIX + "http.spnego.kerberos.principal";

  /** Keytab file of the SPNEGO principal. */
  public static final String HTTP_SPNEGO_KEYTAB_KEY = PREFIX + "http.spnego.kerberos.keytab";

  /** Kerberos name rules that map an authenticated principal to a short user name. */
  public static final String HTTP_SPNEGO_NAME_RULES_KEY =
    PREFIX + "http.spnego.kerberos.name.rules";

  /**
   * True to let a trusted gateway act for other users through the doAs parameter. The HBase HTTP
   * server reads only its own fixed key for this setting. Thus the UI adapter copies the value to
   * that key in the configuration that it gives to the HTTP server.
   */
  public static final String HTTP_SPNEGO_PROXYUSER_ENABLE_KEY =
    PREFIX + "http.spnego.kerberos.proxyuser.enable";
  public static final boolean DEFAULT_HTTP_SPNEGO_PROXYUSER_ENABLE = false;

  /** File with the secret that signs the authentication cookie of the UI listener. */
  public static final String HTTP_SIGNATURE_SECRET_FILE_KEY = PREFIX + "http.signature.secret.file";

  /** URL of the LDAP server for LDAP authentication of the UI listener. */
  public static final String HTTP_LDAP_PROVIDER_URL_KEY = PREFIX + "http.ldap.providerurl";

  /** Base distinguished name for LDAP binds of OpenLDAP style directories. */
  public static final String HTTP_LDAP_BASE_DN_KEY = PREFIX + "http.ldap.basedn";

  /** Domain for LDAP binds of Active Directory style directories. */
  public static final String HTTP_LDAP_BIND_DOMAIN_KEY = PREFIX + "http.ldap.binddomain";

  /** True to use StartTLS on the LDAP connection. */
  public static final String HTTP_LDAP_ENABLE_START_TLS_KEY = PREFIX + "http.ldap.enablestarttls";
  public static final boolean DEFAULT_HTTP_LDAP_ENABLE_START_TLS = false;

  /** True to use TLS on the UI listener. */
  public static final String HTTP_SSL_ENABLED_KEY = PREFIX + "http.ssl.enabled";
  public static final boolean DEFAULT_HTTP_SSL_ENABLED = false;

  /** Prefix of the key store and trust store keys of the UI listener. See {@link TlsStores}. */
  public static final String HTTP_SSL_PREFIX = PREFIX + "http.ssl.";

  /** Request header that a state change through the UI listener must carry. */
  public static final String HTTP_CSRF_HEADER_KEY = PREFIX + "http.csrf.header";
  public static final String DEFAULT_HTTP_CSRF_HEADER = "X-XSRF-HEADER";

  /** Value of the Strict-Transport-Security header. The UI listener sends it only with TLS. */
  public static final String HTTP_HSTS_VALUE_KEY = PREFIX + "http.hsts.value";
  public static final String DEFAULT_HTTP_HSTS_VALUE = "max-age=63072000;includeSubDomains";

  /**
   * The largest number of threads of the UI listener. The HBase HTTP server reads only its own
   * fixed key for this setting. Thus the UI adapter copies the value to that key.
   */
  public static final String HTTP_THREADS_MAX_KEY = PREFIX + "http.threads.max";
  public static final int DEFAULT_HTTP_THREADS_MAX = 16;

  /** The fixed Content-Security-Policy of every response of the UI listener. */
  public static final String CONTENT_SECURITY_POLICY =
    "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; "
      + "frame-ancestors 'none'; base-uri 'none'; form-action 'none'";

  /** Name of the web application directory of the UI listener, below {@link #WEBAPPS_DIR}. */
  public static final String WEBAPP_NAME = "traceserver";

  /** Classpath directory of the web applications. The UI assets are in the runnable jar. */
  public static final String WEBAPPS_DIR = "hbase-webapps";

  // OTLP ingest listener

  /** Bind address of the ingest listener. With no value, see {@link #bindAddress}. */
  public static final String INGEST_BIND_ADDRESS_KEY = PREFIX + "ingest.bind.address";

  /** Port of the ingest listener. */
  public static final String INGEST_PORT_KEY = PREFIX + "ingest.port";
  public static final int DEFAULT_INGEST_PORT = 4318;

  /** Authentication of the ingest listener: mtls, token, mtls,token, or none. */
  public static final String INGEST_AUTHENTICATION_KEY = PREFIX + "ingest.authentication";
  public static final String DEFAULT_INGEST_AUTHENTICATION = "mtls";

  /**
   * Regular expressions, one per line, for the client certificate subjects that may send spans.
   * Subjects use the RFC 2253 form. With no value, every certificate that the trust store accepts
   * may send spans.
   */
  public static final String INGEST_ALLOWED_SUBJECTS_KEY = PREFIX + "ingest.allowed.subjects";

  /** Interval in milliseconds between two checks of the token file for changes. */
  public static final String INGEST_TOKENS_RELOAD_INTERVAL_MS_KEY =
    PREFIX + "ingest.tokens.reload.interval.ms";
  public static final long DEFAULT_INGEST_TOKENS_RELOAD_INTERVAL_MS = 10000L;

  /**
   * Prefix of the key store and trust store keys of the ingest listener. TLS is on unless
   * authentication is none.
   */
  public static final String INGEST_SSL_PREFIX = PREFIX + "ingest.ssl.";

  /** The largest compressed body of one ingest request in bytes. */
  public static final String INGEST_MAX_REQUEST_BYTES_KEY = PREFIX + "ingest.max.request.bytes";
  public static final int DEFAULT_INGEST_MAX_REQUEST_BYTES = 4 * 1024 * 1024;

  /** The largest decompressed body of one ingest request in bytes. */
  public static final String INGEST_MAX_DECOMPRESSED_BYTES_KEY =
    PREFIX + "ingest.max.decompressed.bytes";
  public static final int DEFAULT_INGEST_MAX_DECOMPRESSED_BYTES = 16 * 1024 * 1024;

  /** The largest number of spans in one ingest request. */
  public static final String INGEST_MAX_SPANS_PER_REQUEST_KEY =
    PREFIX + "ingest.max.spans.per.request";
  public static final int DEFAULT_INGEST_MAX_SPANS_PER_REQUEST = 10000;

  /** The largest number of attributes that a span keeps. */
  public static final String INGEST_MAX_ATTRIBUTES_PER_SPAN_KEY =
    PREFIX + "ingest.max.attributes.per.span";
  public static final int DEFAULT_INGEST_MAX_ATTRIBUTES_PER_SPAN = 128;

  /** The largest length of an attribute key in characters. Longer keys are truncated. */
  public static final String INGEST_MAX_ATTRIBUTE_KEY_LENGTH_KEY =
    PREFIX + "ingest.max.attribute.key.length";
  public static final int DEFAULT_INGEST_MAX_ATTRIBUTE_KEY_LENGTH = 256;

  /** The largest size of an attribute value in bytes. Longer values are truncated. */
  public static final String INGEST_MAX_ATTRIBUTE_VALUE_BYTES_KEY =
    PREFIX + "ingest.max.attribute.value.bytes";
  public static final int DEFAULT_INGEST_MAX_ATTRIBUTE_VALUE_BYTES = 4096;

  /** The largest number of events that a span keeps. */
  public static final String INGEST_MAX_EVENTS_PER_SPAN_KEY = PREFIX + "ingest.max.events.per.span";
  public static final int DEFAULT_INGEST_MAX_EVENTS_PER_SPAN = 128;

  /** Sustained ingest rate of one identity in spans per second. */
  public static final String INGEST_RATE_SPANS_PER_SECOND_KEY =
    PREFIX + "ingest.rate.spans.per.second";
  public static final long DEFAULT_INGEST_RATE_SPANS_PER_SECOND = 10000L;

  /** Size in spans of the token bucket of one identity. */
  public static final String INGEST_RATE_BURST_SPANS_KEY = PREFIX + "ingest.rate.burst.spans";
  public static final long DEFAULT_INGEST_RATE_BURST_SPANS = 20000L;

  /** The largest number of threads of the ingest listener. */
  public static final String INGEST_THREADS_MAX_KEY = PREFIX + "ingest.threads.max";
  public static final int DEFAULT_INGEST_THREADS_MAX = 32;

  /** The smallest number of threads of the ingest listener. */
  public static final String INGEST_THREADS_MIN_KEY = PREFIX + "ingest.threads.min";
  public static final int DEFAULT_INGEST_THREADS_MIN = 8;

  /**
   * The largest number of open connections of the ingest listener. At the limit, the listener
   * accepts no new connection until a connection closes. Each connection uses one file descriptor,
   * so the value must stay below the descriptor limit of the process. There is no other upper
   * limit, so a host with a high descriptor limit can use a high value.
   * <p>
   * The {@link #INGEST_THREADS_MAX_KEY} setting sets how many requests run at the same time. The
   * other requests wait in a queue, which has space for one request of each connection.
   */
  public static final String INGEST_MAX_CONNECTIONS_KEY = PREFIX + "ingest.max.connections";
  public static final int DEFAULT_INGEST_MAX_CONNECTIONS = 1024;

  // Storage writer

  /** Capacity in spans of the queue between the ingest listener and the writer. */
  public static final String QUEUE_CAPACITY_KEY = PREFIX + "queue.capacity";
  public static final int DEFAULT_QUEUE_CAPACITY = 100000;

  /** Number of spans at which the writer commits a batch. */
  public static final String WRITER_BATCH_SIZE_KEY = PREFIX + "writer.batch.size";
  public static final int DEFAULT_WRITER_BATCH_SIZE = 1000;

  /** The longest time in milliseconds that a span waits in a batch before the writer commits. */
  public static final String WRITER_FLUSH_INTERVAL_MS_KEY = PREFIX + "writer.flush.interval.ms";
  public static final long DEFAULT_WRITER_FLUSH_INTERVAL_MS = 1000L;

  /**
   * The largest estimated size in bytes of all spans on the writer queue. It protects the heap.
   * With no value, the limit is a quarter of the maximum heap, but not more than
   * {@link #MAX_DEFAULT_QUEUE_MAX_BYTES}.
   */
  public static final String QUEUE_MAX_BYTES_KEY = PREFIX + "queue.max.bytes";
  /** The largest default of {@link #QUEUE_MAX_BYTES_KEY}. */
  public static final long MAX_DEFAULT_QUEUE_MAX_BYTES = 256L * 1024 * 1024;

  /**
   * The id of this trace server in the operation rollups. Each server writes only the rollup rows
   * with its own id, so many servers can write the same tables. The id must be different on each
   * server. With no value, the id is the canonical host name, a colon and the configured ingest
   * port. An ingest port of 0 gives no stable id, so then this key must be set.
   */
  public static final String SERVER_ID_KEY = PREFIX + "server.id";
  /** The largest length of a server id in characters. */
  public static final int MAX_SERVER_ID_LENGTH = 512;

  // Data policy and access control

  /**
   * Regular expressions, one per line or comma, for attribute keys that ingest removes. A pattern
   * must match the full key. A rule that matches exception.message also removes the span status
   * message, because the status message of an error span often repeats the exception message.
   */
  public static final String ATTRIBUTES_DROP_KEY = PREFIX + "attributes.drop";

  /**
   * Regular expressions, one per line or comma, for attribute keys whose values ingest hides. A
   * pattern must match the full key. A rule that matches exception.message also replaces the span
   * status message with {@link #REDACTED_VALUE}. A drop rule has priority over a redact rule.
   */
  public static final String ATTRIBUTES_REDACT_KEY = PREFIX + "attributes.redact";

  /** The value that replaces a redacted attribute value. */
  public static final String REDACTED_VALUE = "<redacted>";

  /** Hadoop access control list of the administrators. */
  public static final String ACL_ADMIN_KEY = PREFIX + "acl.admin";

  /** Hadoop access control list of the viewers. */
  public static final String ACL_VIEWER_KEY = PREFIX + "acl.viewer";

  /** The access control list that admits nobody. It is the default of both lists. */
  public static final String DEFAULT_ACL = " ";

  /** The traces that a viewer who is not an administrator can see: own or all. */
  public static final String VIEWER_SCOPE_KEY = PREFIX + "viewer.scope";
  public static final String DEFAULT_VIEWER_SCOPE = "own";

  /** The user name of all UI requests when the UI listener has no authentication. */
  public static final String INSECURE_USER_KEY = PREFIX + "insecure.user";
  public static final String DEFAULT_INSECURE_USER = "anonymous";

  /** True to let an insecure trace server bind to an address that is not loopback. */
  public static final String SECURITY_ALLOW_INSECURE_KEY = PREFIX + "security.allow-insecure";
  public static final boolean DEFAULT_SECURITY_ALLOW_INSECURE = false;

  /**
   * True to apply the secure listener rules to both listeners. With no value, it follows cluster
   * security. The store login does not use it.
   */
  public static final String SECURITY_REQUIRE_SECURE_LISTENERS_KEY =
    PREFIX + "security.require-secure-listeners";

  /**
   * Service names of cluster servers. A root span from these services breaks the sampling contract.
   */
  public static final String SERVER_SERVICE_NAMES_KEY = PREFIX + "server.service.names";
  public static final String DEFAULT_SERVER_SERVICE_NAMES = "hbase-regionserver,hbase-master";

  /** Number of recent traces that the service map reads. */
  public static final String SERVICEMAP_MAX_TRACES_KEY = PREFIX + "servicemap.max.traces";
  public static final int DEFAULT_SERVICEMAP_MAX_TRACES = 500;

  /** Name of the logger for security audit events of both listeners. */
  public static final String AUDIT_LOGGER_NAME = "SecurityLogger.org.apache.phoenix.traceserver";

  /** Bind address that a listener uses by default when listener security is off. */
  public static final String LOOPBACK_ADDRESS = "127.0.0.1";

  /** Bind address that a listener uses by default when listener security is in effect. */
  public static final String WILDCARD_ADDRESS = "0.0.0.0";

  /** Authentication of the UI listener. */
  public enum UiAuthentication {
    /** Kerberos through SPNEGO. */
    KERBEROS,
    /** LDAP bind with a user name and a password. */
    LDAP,
    /** No authentication. Valid only when listener security is off. */
    NONE
  }

  /** Authentication of the ingest listener. */
  public enum IngestAuthentication {
    /** A client certificate is necessary. */
    MTLS,
    /** A bearer token is necessary. */
    TOKEN,
    /** A client certificate or, if there is no certificate, a bearer token. */
    MTLS_OR_TOKEN,
    /**
     * No authentication and no TLS. The listener serves plain HTTP, and every sender has one fixed
     * identity.
     */
    NONE;

    /** Returns true if a client certificate can authenticate a request. */
    public boolean allowsCertificate() {
      return this == MTLS || this == MTLS_OR_TOKEN;
    }

    /** Returns true if a bearer token can authenticate a request. */
    public boolean allowsToken() {
      return this == TOKEN || this == MTLS_OR_TOKEN;
    }

    /** Returns true if the listener uses TLS. */
    public boolean usesTls() {
      return this != NONE;
    }
  }

  /** The traces that a viewer who is not an administrator can see. */
  public enum ViewerScope {
    /** Only traces whose root span has the short user name of the viewer. */
    OWN,
    /** All traces. */
    ALL
  }

  private TraceServerConfig() {
  }

  /**
   * Returns the configured retention in seconds.
   * @throws IllegalArgumentException if the configured value is not a valid number of days
   */
  public static int retentionSeconds(Configuration conf) {
    String value = conf.getTrimmed(RETENTION_DAYS_KEY);
    if (value == null || value.isEmpty()) {
      return retentionDaysToSeconds(DEFAULT_RETENTION_DAYS);
    }
    return retentionDaysToSeconds(parseRetentionDays(value, RETENTION_DAYS_KEY));
  }

  /**
   * Parses a retention value in days.
   * @param value  the text to parse
   * @param source the configuration key or option that supplied the text, for the error message
   * @throws IllegalArgumentException if the text is not a valid number of days
   */
  public static int parseRetentionDays(String value, String source) {
    int days;
    try {
      days = Integer.parseInt(value.trim());
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(
        source + " must be a whole number of days, but the value is '" + value + "'");
    }
    // Validate the value before it becomes seconds.
    retentionDaysToSeconds(days, source);
    return days;
  }

  /**
   * Converts a retention in days to seconds.
   * @throws IllegalArgumentException if the days are not positive or the seconds do not fit in an
   *                                  int
   */
  public static int retentionDaysToSeconds(int days) {
    return retentionDaysToSeconds(days, RETENTION_DAYS_KEY);
  }

  private static int retentionDaysToSeconds(int days, String source) {
    if (days <= 0 || days > MAX_RETENTION_DAYS) {
      throw new IllegalArgumentException(source + " must be between 1 and " + MAX_RETENTION_DAYS
        + " days, but the value is " + days);
    }
    return days * SECONDS_PER_DAY;
  }

  /**
   * Returns the properties for every Phoenix connection that the trace server opens. The trace
   * server never asks for a trace of its own statements, so its writes cannot feed back into the
   * trace tables.
   */
  public static Properties connectionProperties() {
    Properties props = new Properties();
    props.setProperty(QueryServices.TRACING_FREQ_ATTRIB, "never");
    return props;
  }

  /** Returns the JDBC URL of the Phoenix connections. */
  public static String jdbcUrl(Configuration conf) {
    String url = conf.getTrimmed(JDBC_URL_KEY);
    return url == null || url.isEmpty() ? DEFAULT_JDBC_URL : url;
  }

  /**
   * Returns the bind address of a listener. With no configured address, the listener binds to all
   * addresses when the listeners require security, and to the loopback address otherwise.
   * @param key    the bind address key of the listener
   * @param secure true if the listeners require security
   */
  public static String bindAddress(Configuration conf, String key, boolean secure) {
    String address = conf.getTrimmed(key);
    if (address != null && !address.isEmpty()) {
      return address;
    }
    return secure ? WILDCARD_ADDRESS : LOOPBACK_ADDRESS;
  }

  /** Returns true if the address is a loopback address. A name that does not resolve is not. */
  public static boolean isLoopback(String address) {
    try {
      return InetAddress.getByName(address).isLoopbackAddress();
    } catch (UnknownHostException e) {
      return false;
    }
  }

  /**
   * Returns the configured port. Zero tells the listener to bind to a free port that the system
   * selects.
   * @throws IllegalArgumentException if the value is not a port from 0 to 65535. The message names
   *                                  the key.
   */
  public static int port(Configuration conf, String key, int defaultValue) {
    String text = conf.getTrimmed(key);
    if (text == null || text.isEmpty()) {
      return defaultValue;
    }
    int port;
    try {
      port = Integer.parseInt(text);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(
        key + " must be a port from 0 to 65535, but the value is '" + text + "'");
    }
    if (port < 0 || port > 65535) {
      throw new IllegalArgumentException(
        key + " must be a port from 0 to 65535, but the value is " + port);
    }
    return port;
  }

  /**
   * Returns true if the cluster uses Kerberos authentication. The rule is the rule of the HBase
   * client, so the trace server and the cluster agree. It decides the store login and the default
   * of the listener security key.
   */
  public static boolean isSecureCluster(Configuration conf) {
    return User.isHBaseSecurityEnabled(conf);
  }

  /**
   * Returns true if both listeners apply the secure listener rules. With no value, the result
   * follows cluster security.
   * @throws IllegalArgumentException if the value is not true or false. The message names the key.
   */
  public static boolean requireSecureListeners(Configuration conf) {
    return strictBoolean(conf, SECURITY_REQUIRE_SECURE_LISTENERS_KEY, isSecureCluster(conf));
  }

  /**
   * Returns the cause of the secure listener rules for startup messages. Use it only when the
   * listeners require security.
   */
  public static String secureListenersCause(Configuration conf) {
    String text = conf.getTrimmed(SECURITY_REQUIRE_SECURE_LISTENERS_KEY);
    if (text != null && !text.isEmpty()) {
      return SECURITY_REQUIRE_SECURE_LISTENERS_KEY + " is true";
    }
    return "The cluster is secure";
  }

  /**
   * Returns the largest number of open connections of the ingest listener.
   * @throws IllegalArgumentException if the value is not a positive int. The message names the key.
   */
  public static int ingestMaxConnections(Configuration conf) {
    return positiveInt(conf, INGEST_MAX_CONNECTIONS_KEY, DEFAULT_INGEST_MAX_CONNECTIONS);
  }

  /**
   * Returns the limit in bytes of the writer queue.
   * @throws IllegalArgumentException if the value is not a positive long. The message names the
   *                                  key.
   */
  public static long queueMaxBytes(Configuration conf) {
    return positiveLong(conf, QUEUE_MAX_BYTES_KEY, defaultQueueMaxBytes());
  }

  /** Returns the default limit of the writer queue: a quarter of the maximum heap, with a cap. */
  public static long defaultQueueMaxBytes() {
    return Math.max(1, Math.min(MAX_DEFAULT_QUEUE_MAX_BYTES, Runtime.getRuntime().maxMemory() / 4));
  }

  /**
   * Returns the server id of the operation rollups. The value is trimmed.
   * @throws IllegalArgumentException if the id is empty, too long or holds a control character. It
   *                                  is also thrown if there is no id and the ingest port is 0 or
   *                                  the local host name is not known. The message names the keys.
   */
  public static String serverId(Configuration conf) {
    String id = conf.getTrimmed(SERVER_ID_KEY);
    if (id == null || id.isEmpty()) {
      id = defaultServerId(conf);
    }
    return checkServerId(id);
  }

  private static String defaultServerId(Configuration conf) {
    int port = port(conf, INGEST_PORT_KEY, DEFAULT_INGEST_PORT);
    if (port == 0) {
      // A port that the system picks changes at each start, and the old rollup rows then keep an
      // id that no server owns.
      throw new IllegalArgumentException(INGEST_PORT_KEY + " is 0, so " + SERVER_ID_KEY
        + " must be set to an id that is different on each trace server");
    }
    try {
      return InetAddress.getLocalHost().getCanonicalHostName() + ":" + port;
    } catch (UnknownHostException e) {
      // A fixed fallback can give two servers the same id, so the start stops instead.
      throw new IllegalArgumentException("The local host name is not known, so " + SERVER_ID_KEY
        + " must be set to an id that is different on each trace server", e);
    }
  }

  /**
   * Checks a server id.
   * @return the id
   * @throws IllegalArgumentException if the id is empty, too long or holds a control character
   */
  static String checkServerId(String id) {
    if (id.isEmpty()) {
      throw new IllegalArgumentException(SERVER_ID_KEY + " must not be empty");
    }
    if (id.length() > MAX_SERVER_ID_LENGTH) {
      throw new IllegalArgumentException(SERVER_ID_KEY + " must have at most "
        + MAX_SERVER_ID_LENGTH + " characters, but the value has " + id.length());
    }
    for (int i = 0; i < id.length(); i++) {
      if (Character.isISOControl(id.charAt(i))) {
        throw new IllegalArgumentException(SERVER_ID_KEY + " must not hold control characters");
      }
    }
    return id;
  }

  /**
   * Returns a positive int value. With no value, the default applies.
   * @throws IllegalArgumentException if the value is not a positive int. The message names the key.
   */
  public static int positiveInt(Configuration conf, String key, int defaultValue) {
    long value = positiveLong(conf, key, defaultValue);
    if (value > Integer.MAX_VALUE) {
      throw new IllegalArgumentException(
        key + " must be at most " + Integer.MAX_VALUE + ", but the value is " + value);
    }
    return (int) value;
  }

  /**
   * Returns a positive long value. With no value, the default applies.
   * @throws IllegalArgumentException if the value is not a positive long. The message names the
   *                                  key.
   */
  public static long positiveLong(Configuration conf, String key, long defaultValue) {
    String text = conf.getTrimmed(key);
    if (text == null || text.isEmpty()) {
      return defaultValue;
    }
    long value;
    try {
      value = Long.parseLong(text);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(
        key + " must be a whole number, but the value is '" + text + "'");
    }
    if (value <= 0) {
      throw new IllegalArgumentException(key + " must be positive, but the value is " + value);
    }
    return value;
  }

  /**
   * Returns a boolean value. With no value, the default applies. Unlike
   * {@link Configuration#getBoolean}, a value that is not true or false is an error, so a typing
   * error cannot turn a security control off.
   * @throws IllegalArgumentException if the value is not true or false. The message names the key.
   */
  public static boolean strictBoolean(Configuration conf, String key, boolean defaultValue) {
    String text = conf.getTrimmed(key);
    if (text == null || text.isEmpty()) {
      return defaultValue;
    }
    if ("true".equalsIgnoreCase(text)) {
      return true;
    }
    if ("false".equalsIgnoreCase(text)) {
      return false;
    }
    throw new IllegalArgumentException(
      key + " must be true or false, but the value is '" + text + "'");
  }

  /**
   * Returns the authentication of the UI listener. With no value, the UI listener has no
   * authentication.
   * @throws IllegalArgumentException if the value is not kerberos, ldap or none
   */
  public static UiAuthentication uiAuthentication(Configuration conf) {
    return parseEnum(conf, HTTP_AUTHENTICATION_KEY, UiAuthentication.class, UiAuthentication.NONE);
  }

  /**
   * Returns the authentication of the ingest listener. The value is a comma separated set of the
   * methods mtls and token, or the value none. None does not combine with the other methods.
   * @throws IllegalArgumentException if the value is empty, holds a different method, or combines
   *                                  none with mtls or token
   */
  public static IngestAuthentication ingestAuthentication(Configuration conf) {
    String text = conf.getTrimmed(INGEST_AUTHENTICATION_KEY, DEFAULT_INGEST_AUTHENTICATION);
    boolean mtls = false;
    boolean token = false;
    boolean none = false;
    for (String method : text.split(",")) {
      String m = method.trim().toLowerCase(Locale.ROOT);
      if (m.equals("mtls")) {
        mtls = true;
      } else if (m.equals("token")) {
        token = true;
      } else if (m.equals("none")) {
        none = true;
      } else {
        throw new IllegalArgumentException(INGEST_AUTHENTICATION_KEY
          + " must be mtls, token, mtls,token, or none, but the value is '" + text + "'");
      }
    }
    if (none) {
      if (mtls || token) {
        throw new IllegalArgumentException(INGEST_AUTHENTICATION_KEY
          + " must not combine none with mtls or token, but the value is '" + text + "'");
      }
      return IngestAuthentication.NONE;
    }
    if (mtls && token) {
      return IngestAuthentication.MTLS_OR_TOKEN;
    }
    return mtls ? IngestAuthentication.MTLS : IngestAuthentication.TOKEN;
  }

  /**
   * Returns the viewer scope. With no value, viewers see their own traces only.
   * @throws IllegalArgumentException if the value is not own or all
   */
  public static ViewerScope viewerScope(Configuration conf) {
    return parseEnum(conf, VIEWER_SCOPE_KEY, ViewerScope.class, ViewerScope.OWN);
  }

  /**
   * Returns the patterns of the attribute keys that ingest removes.
   * @throws IllegalArgumentException if a pattern does not compile
   */
  public static PatternList attributeDropPatterns(Configuration conf) {
    return PatternList.compile(ATTRIBUTES_DROP_KEY, conf.get(ATTRIBUTES_DROP_KEY), true);
  }

  /**
   * Returns the patterns of the attribute keys whose values ingest hides.
   * @throws IllegalArgumentException if a pattern does not compile
   */
  public static PatternList attributeRedactPatterns(Configuration conf) {
    return PatternList.compile(ATTRIBUTES_REDACT_KEY, conf.get(ATTRIBUTES_REDACT_KEY), true);
  }

  /**
   * Returns the patterns of the client certificate subjects that may send spans. Only line breaks
   * separate the patterns, because a subject holds commas.
   * @throws IllegalArgumentException if a pattern does not compile
   */
  public static PatternList allowedSubjects(Configuration conf) {
    return PatternList.compile(INGEST_ALLOWED_SUBJECTS_KEY, conf.get(INGEST_ALLOWED_SUBJECTS_KEY),
      false);
  }

  /** Returns the service names of cluster servers. */
  public static Set<String> serverServiceNames(Configuration conf) {
    Set<String> names = new LinkedHashSet<>();
    for (String name : conf.get(SERVER_SERVICE_NAMES_KEY, DEFAULT_SERVER_SERVICE_NAMES)
      .split(",")) {
      String trimmed = name.trim();
      if (!trimmed.isEmpty()) {
        names.add(trimmed);
      }
    }
    return Collections.unmodifiableSet(names);
  }

  /** Returns the access control list of the administrators. With no value, it admits nobody. */
  public static AccessControlList adminAcl(Configuration conf) {
    return new AccessControlList(conf.get(ACL_ADMIN_KEY, DEFAULT_ACL));
  }

  /** Returns the access control list of the viewers. With no value, it admits nobody. */
  public static AccessControlList viewerAcl(Configuration conf) {
    return new AccessControlList(conf.get(ACL_VIEWER_KEY, DEFAULT_ACL));
  }

  /** Returns the user name of all UI requests when the UI listener has no authentication. */
  public static String insecureUser(Configuration conf) {
    String user = conf.getTrimmed(INSECURE_USER_KEY);
    return user == null || user.isEmpty() ? DEFAULT_INSECURE_USER : user;
  }

  /**
   * Returns true if an insecure trace server may bind to an address that is not loopback.
   * @throws IllegalArgumentException if the value is not true or false
   */
  public static boolean allowInsecure(Configuration conf) {
    return strictBoolean(conf, SECURITY_ALLOW_INSECURE_KEY, DEFAULT_SECURITY_ALLOW_INSECURE);
  }

  private static <E extends Enum<E>> E parseEnum(Configuration conf, String key, Class<E> type,
    E defaultValue) {
    String text = conf.getTrimmed(key);
    if (text == null || text.isEmpty()) {
      return defaultValue;
    }
    for (E e : type.getEnumConstants()) {
      if (e.name().equalsIgnoreCase(text)) {
        return e;
      }
    }
    StringBuilder allowed = new StringBuilder();
    for (E e : type.getEnumConstants()) {
      if (allowed.length() > 0) {
        allowed.append(", ");
      }
      allowed.append(e.name().toLowerCase(Locale.ROOT));
    }
    throw new IllegalArgumentException(
      key + " must be one of " + allowed + ", but the value is '" + text + "'");
  }

  /**
   * The key store and the trust store of one TLS listener. The keys are the prefix of the listener
   * followed by keystore.location, keystore.password, keystore.type, keystore.keypassword,
   * truststore.location, truststore.password and truststore.type. Passwords can come from a Hadoop
   * credential provider.
   */
  public static final class TlsStores {

    /** Store type that applies when the configuration has no type. */
    public static final String DEFAULT_STORE_TYPE = "jks";

    private final String keyStoreLocation;
    private final String keyStorePassword;
    private final String keyStoreType;
    private final String keyPassword;
    private final String trustStoreLocation;
    private final String trustStorePassword;
    private final String trustStoreType;

    private TlsStores(Configuration conf, String prefix) throws IOException {
      this.keyStoreLocation = trimmed(conf, prefix + "keystore.location");
      this.keyStorePassword = password(conf, prefix + "keystore.password");
      this.keyStoreType = conf.getTrimmed(prefix + "keystore.type", DEFAULT_STORE_TYPE);
      this.keyPassword = password(conf, prefix + "keystore.keypassword");
      this.trustStoreLocation = trimmed(conf, prefix + "truststore.location");
      this.trustStorePassword = password(conf, prefix + "truststore.password");
      this.trustStoreType = conf.getTrimmed(prefix + "truststore.type", DEFAULT_STORE_TYPE);
    }

    /**
     * Reads the stores of one listener.
     * @param prefix {@link #HTTP_SSL_PREFIX} or {@link #INGEST_SSL_PREFIX}
     * @throws IOException if a credential provider fails
     */
    public static TlsStores fromConfiguration(Configuration conf, String prefix)
      throws IOException {
      return new TlsStores(conf, prefix);
    }

    private static String trimmed(Configuration conf, String key) {
      String value = conf.getTrimmed(key);
      return value == null || value.isEmpty() ? null : value;
    }

    private static String password(Configuration conf, String key) throws IOException {
      char[] value = conf.getPassword(key);
      return value == null ? null : String.valueOf(value);
    }

    /** Returns the key store file, or null. */
    public String getKeyStoreLocation() {
      return keyStoreLocation;
    }

    /** Returns the key store password, or null. */
    public String getKeyStorePassword() {
      return keyStorePassword;
    }

    /** Returns the key store type. */
    public String getKeyStoreType() {
      return keyStoreType;
    }

    /** Returns the password of the private key, or null if it is the key store password. */
    public String getKeyPassword() {
      return keyPassword;
    }

    /** Returns the trust store file, or null. */
    public String getTrustStoreLocation() {
      return trustStoreLocation;
    }

    /** Returns the trust store password, or null. */
    public String getTrustStorePassword() {
      return trustStorePassword;
    }

    /** Returns the trust store type. */
    public String getTrustStoreType() {
      return trustStoreType;
    }

    /** Returns true if a key store is configured. */
    public boolean hasKeyStore() {
      return keyStoreLocation != null;
    }

    /** Returns true if a trust store is configured. */
    public boolean hasTrustStore() {
      return trustStoreLocation != null;
    }

    /** Returns a description without passwords. */
    @Override
    public String toString() {
      return "TlsStores{keyStore=" + keyStoreLocation + ", keyStoreType=" + keyStoreType
        + ", trustStore=" + trustStoreLocation + ", trustStoreType=" + trustStoreType + "}";
    }
  }
}
