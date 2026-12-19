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
package org.apache.phoenix.traceserver.http;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import javax.servlet.Filter;
import javax.servlet.http.HttpServlet;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.http.HttpServer;
import org.apache.hadoop.security.authentication.server.AuthenticationFilter;
import org.apache.hadoop.security.authentication.server.LdapAuthenticationHandler;
import org.apache.hadoop.security.http.RestCsrfPreventionFilter;
import org.apache.phoenix.traceserver.TlsPolicy;
import org.apache.phoenix.traceserver.TraceServerConfig;
import org.apache.phoenix.traceserver.TraceServerConfig.TlsStores;
import org.apache.phoenix.traceserver.TraceServerConfig.UiAuthentication;
import org.apache.phoenix.traceserver.api.ApiServlet;
import org.apache.phoenix.traceserver.api.AuditLog;
import org.apache.phoenix.traceserver.model.Clock;
import org.apache.phoenix.traceserver.model.ServerStats;
import org.apache.phoenix.traceserver.model.SpanSink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.apache.hbase.thirdparty.org.eclipse.jetty.server.Handler;
import org.apache.hbase.thirdparty.org.eclipse.jetty.server.Server;
import org.apache.hbase.thirdparty.org.eclipse.jetty.server.ServerConnector;
import org.apache.hbase.thirdparty.org.eclipse.jetty.server.SslConnectionFactory;
import org.apache.hbase.thirdparty.org.eclipse.jetty.servlet.FilterHolder;
import org.apache.hbase.thirdparty.org.eclipse.jetty.servlet.FilterMapping;
import org.apache.hbase.thirdparty.org.eclipse.jetty.servlet.ServletContextHandler;
import org.apache.hbase.thirdparty.org.eclipse.jetty.servlet.ServletHandler;
import org.apache.hbase.thirdparty.org.eclipse.jetty.servlet.ServletHolder;
import org.apache.hbase.thirdparty.org.eclipse.jetty.util.ssl.SslContextFactory;

/**
 * The UI and query API listener. It is a thin adapter around the HBase HTTP server. Thus the UI
 * uses the same authentication, TLS and filter code as the HBase web UIs.
 * <p>
 * The adapter applies the startup rules of the trace server:
 * <ul>
 * <li>When listener security is in effect, which is the default on a secure cluster, the listener
 * needs an authentication scheme and TLS. Otherwise the server does not start.</li>
 * <li>LDAP sends passwords, so it needs TLS on the listener and a protected connection to the LDAP
 * server: an {@code ldaps} URL or StartTLS.</li>
 * <li>A listener without authentication or without TLS binds only to a loopback address, unless the
 * operator permits insecure operation.</li>
 * <li>A listener without authentication runs in insecure mode. Every request acts as the insecure
 * user with the administrator role, and startup writes a warning. The guard filter then accepts
 * only a Host header with an IP address literal, {@code localhost} or a name of this host.</li>
 * </ul>
 * The HTTP server reads some settings only from its own fixed keys. The adapter copies the trace
 * server values to those keys in a private copy of the configuration. With TLS, the listener uses
 * the same TLS policy as the ingest listener.
 * <p>
 * The adapter adds two filters to every context of the server. The guard filter is first, and the
 * authorization filter is last. The guard filter permits only the UI and the query API, so the
 * default servlets of the HTTP server are not reachable. A plain error handler writes the errors
 * that the server finds before the filters run.
 */
public final class UiServer {
  private static final Logger LOGGER = LoggerFactory.getLogger(UiServer.class);

  /** The filter name of the LDAP authentication filter. */
  static final String LDAP_FILTER = "ldapAuthentication";
  /** The filter name of a test authentication filter. */
  static final String TEST_AUTH_FILTER = "testAuthentication";
  /** The filter name of the CSRF filter. */
  static final String CSRF_FILTER = "restCsrf";
  static final String GUARD_FILTER = "traceServerGuard";
  static final String AUTHORIZATION_FILTER = "traceServerAuthorization";

  // Fixed keys of the HBase HTTP server.
  static final String HBASE_MAX_THREADS_KEY = "hbase.http.max.threads";
  static final String HBASE_CSP_KEY = "hbase.http.filter.csp.value";
  static final String HBASE_HSTS_KEY = "hbase.http.filter.hsts.value";
  static final String HBASE_XFRAME_KEY = "hbase.http.filter.xframeoptions.mode";
  static final String HBASE_FILTER_INITIALIZERS_KEY = "hbase.http.filter.initializers";
  static final String HBASE_SSL_ENABLED_KEY = "hbase.ssl.enabled";

  private static final Pattern HEADER_NAME = Pattern.compile("[A-Za-z0-9-]+");

  private final HttpServer server;
  private final HttpServlet api;
  private final boolean insecure;
  private final String bindAddress;
  private final boolean tls;
  private final String authMode;

  /**
   * Makes the listener. The listener binds on {@link #start()}.
   * @param sink the span sink that drops late spans of deleted traces, or null if no writer runs
   * @throws IllegalArgumentException if the configuration breaks a startup rule
   * @throws IOException              if the HTTP server cannot be built
   */
  public UiServer(Configuration conf, Clock clock, ServerStats stats, SpanSink sink)
    throws IOException {
    this(conf, new ApiServlet(conf, clock, stats, sink), null, null);
  }

  /**
   * Makes the listener with a given API servlet. A test can also give an authentication filter.
   * With a test filter, the authentication setting has no effect and the startup rules for insecure
   * mode do not apply.
   * @param testAuthFilter the class name of a test authentication filter, or null
   * @param testAuthParams the parameters of the test filter, or null
   */
  UiServer(Configuration conf, HttpServlet api, String testAuthFilter,
    Map<String, String> testAuthParams) throws IOException {
    this.api = Objects.requireNonNull(api, "api");
    int port = TraceServerConfig.port(conf, TraceServerConfig.HTTP_PORT_KEY,
      TraceServerConfig.DEFAULT_HTTP_PORT);
    boolean secureListeners = TraceServerConfig.requireSecureListeners(conf);
    UiAuthentication auth = TraceServerConfig.uiAuthentication(conf);
    boolean tls = TraceServerConfig.strictBoolean(conf, TraceServerConfig.HTTP_SSL_ENABLED_KEY,
      TraceServerConfig.DEFAULT_HTTP_SSL_ENABLED);
    boolean authenticated = testAuthFilter != null || auth != UiAuthentication.NONE;
    String bind =
      TraceServerConfig.bindAddress(conf, TraceServerConfig.HTTP_BIND_ADDRESS_KEY, secureListeners);
    checkStartupRules(conf, secureListeners, auth, authenticated, tls, bind);
    String csrfHeader = csrfHeader(conf);
    String hsts = tls ? hsts(conf) : null;
    this.insecure = !authenticated;
    this.bindAddress = bind;
    this.tls = tls;
    this.authMode = testAuthFilter != null ? "test" : auth.name().toLowerCase(Locale.ROOT);

    HttpServer.Builder builder = new HttpServer.Builder().setName(TraceServerConfig.WEBAPP_NAME)
      .setAppDir(TraceServerConfig.WEBAPPS_DIR).setConf(serverConf(conf, hsts)).setFindPort(false)
      .addEndpoint(endpoint(tls, bind, port));
    if (tls) {
      TlsStores stores = TlsStores.fromConfiguration(conf, TraceServerConfig.HTTP_SSL_PREFIX);
      if (!stores.hasKeyStore()) {
        throw new IllegalArgumentException(
          TraceServerConfig.HTTP_SSL_PREFIX + "keystore.location must be set when "
            + TraceServerConfig.HTTP_SSL_ENABLED_KEY + " is true");
      }
      builder.keyStore(stores.getKeyStoreLocation(), stores.getKeyStorePassword(),
        stores.getKeyStoreType());
      builder.keyPassword(
        stores.getKeyPassword() != null ? stores.getKeyPassword() : stores.getKeyStorePassword());
      if (stores.hasTrustStore()) {
        builder.trustStore(stores.getTrustStoreLocation(), stores.getTrustStorePassword(),
          stores.getTrustStoreType());
      }
      builder.needsClientAuth(false);
    }
    boolean kerberos = testAuthFilter == null && auth == UiAuthentication.KERBEROS;
    builder.setSecurityEnabled(kerberos);
    if (kerberos) {
      builder.setUsernameConfKey(TraceServerConfig.HTTP_SPNEGO_PRINCIPAL_KEY)
        .setKeytabConfKey(TraceServerConfig.HTTP_SPNEGO_KEYTAB_KEY)
        .setKerberosNameRulesKey(TraceServerConfig.HTTP_SPNEGO_NAME_RULES_KEY)
        .setSignatureSecretFileKey(TraceServerConfig.HTTP_SIGNATURE_SECRET_FILE_KEY);
    }
    this.server = builder.build();
    if (tls) {
      applyTlsPolicy(server);
    }

    if (testAuthFilter != null) {
      server.addGlobalFilter(TEST_AUTH_FILTER, testAuthFilter, testAuthParams);
    } else if (auth == UiAuthentication.LDAP) {
      server.addGlobalFilter(LDAP_FILTER, AuthenticationFilter.class.getName(), ldapParams(conf));
    }
    Map<String, String> csrf = new HashMap<>();
    csrf.put("custom-header", csrfHeader);
    csrf.put("methods-to-ignore", "GET,HEAD");
    server.addGlobalFilter(CSRF_FILTER, RestCsrfPreventionFilter.class.getName(), csrf);

    AuditLog audit = new AuditLog();
    UiGuardFilter guard =
      new UiGuardFilter(csrfHeader, hsts, audit, insecure ? insecureHosts(bind) : null);
    UiAuthorizationFilter authorization =
      new UiAuthorizationFilter(TraceServerConfig.adminAcl(conf), TraceServerConfig.viewerAcl(conf),
        TraceServerConfig.viewerScope(conf), insecure ? TraceServerConfig.insecureUser(conf) : null,
        audit);
    Server jetty = server.getWebAppContext().getServer();
    jetty.setErrorHandler(new PlainErrorHandler(hsts));
    for (Handler h : jetty.getChildHandlersByClass(ServletContextHandler.class)) {
      ServletContextHandler context = (ServletContextHandler) h;
      context.setErrorHandler(new PlainErrorHandler(hsts));
      ServletHandler handler = context.getServletHandler();
      handler.addFilter(holder(GUARD_FILTER, guard));
      handler.prependFilterMapping(mapping(GUARD_FILTER));
      handler.addFilter(holder(AUTHORIZATION_FILTER, authorization), mapping(AUTHORIZATION_FILTER));
    }
    server.addUnprivilegedServlet("/api/*", new ServletHolder(api));

    if (insecure) {
      LOGGER.warn("The UI listener has no authentication. Every request acts as the "
        + "administrator '{}'. Use this mode only for local development or on a private "
        + "test network.", TraceServerConfig.insecureUser(conf));
    }
  }

  /**
   * Applies the TLS policy of the trace server to each TLS connector. The HTTP server sets only the
   * stores, so without this step the listener uses the wider defaults of Jetty and the JDK.
   */
  private static void applyTlsPolicy(HttpServer server) {
    for (ServerConnector connector : server.getServerConnectors()) {
      SslConnectionFactory ssl = connector.getConnectionFactory(SslConnectionFactory.class);
      if (ssl != null) {
        SslContextFactory factory = ssl.getSslContextFactory();
        if (!(factory instanceof SslContextFactory.Server)) {
          throw new IllegalStateException("The UI listener has an unknown TLS factory");
        }
        TlsPolicy.apply((SslContextFactory.Server) factory);
      }
    }
  }

  /** Returns the TLS factory of the listener, or null without TLS. Tests read its settings. */
  SslContextFactory sslContextFactory() {
    for (ServerConnector connector : server.getServerConnectors()) {
      SslConnectionFactory ssl = connector.getConnectionFactory(SslConnectionFactory.class);
      if (ssl != null) {
        return ssl.getSslContextFactory();
      }
    }
    return null;
  }

  private static FilterHolder holder(String name, Filter filter) {
    FilterHolder holder = new FilterHolder(filter);
    holder.setName(name);
    return holder;
  }

  private static FilterMapping mapping(String name) {
    FilterMapping mapping = new FilterMapping();
    mapping.setFilterName(name);
    mapping.setPathSpec("/*");
    mapping.setDispatches(FilterMapping.ALL);
    return mapping;
  }

  /**
   * Applies the startup rules. Each refusal names the setting to change.
   * @throws IllegalArgumentException if the configuration breaks a rule
   */
  static void checkStartupRules(Configuration conf, boolean secureListeners, UiAuthentication auth,
    boolean authenticated, boolean tls, String bind) {
    if (secureListeners && (!authenticated || !tls)) {
      // The default UI authentication is none, so this refusal usually shows a missing setting.
      // Thus the message names the UI keys and not the listener security key.
      throw new IllegalArgumentException(
        TraceServerConfig.secureListenersCause(conf) + ", so the UI listener needs "
          + TraceServerConfig.HTTP_AUTHENTICATION_KEY + " set to kerberos or ldap and "
          + TraceServerConfig.HTTP_SSL_ENABLED_KEY + " set to true");
    }
    if (auth == UiAuthentication.LDAP) {
      checkLdap(conf, tls);
    }
    if (
      (!authenticated || !tls) && !TraceServerConfig.isLoopback(bind)
        && !TraceServerConfig.allowInsecure(conf)
    ) {
      throw new IllegalArgumentException("The UI listener has no authentication or no TLS, so it "
        + "binds only to a loopback address. Set " + TraceServerConfig.SECURITY_ALLOW_INSECURE_KEY
        + " to true to bind it to " + bind);
    }
  }

  private static void checkLdap(Configuration conf, boolean tls) {
    if (!tls) {
      throw new IllegalArgumentException("LDAP authentication sends passwords, so "
        + TraceServerConfig.HTTP_SSL_ENABLED_KEY + " must be true");
    }
    String url = conf.getTrimmed(TraceServerConfig.HTTP_LDAP_PROVIDER_URL_KEY, "");
    if (url.isEmpty()) {
      throw new IllegalArgumentException(
        TraceServerConfig.HTTP_LDAP_PROVIDER_URL_KEY + " must be set for LDAP authentication");
    }
    boolean startTls =
      TraceServerConfig.strictBoolean(conf, TraceServerConfig.HTTP_LDAP_ENABLE_START_TLS_KEY,
        TraceServerConfig.DEFAULT_HTTP_LDAP_ENABLE_START_TLS);
    // The LDAP handler refuses an ldaps URL with StartTLS. It also needs exactly one of the base DN
    // and the bind domain. These checks refuse the same settings at startup, and each message
    // names the key.
    boolean ldaps = url.toLowerCase(Locale.ROOT).startsWith("ldaps");
    if (!ldaps && !startTls) {
      throw new IllegalArgumentException("LDAP authentication sends passwords, so "
        + TraceServerConfig.HTTP_LDAP_PROVIDER_URL_KEY + " must be an ldaps URL or "
        + TraceServerConfig.HTTP_LDAP_ENABLE_START_TLS_KEY + " must be true");
    }
    if (ldaps && startTls) {
      throw new IllegalArgumentException(
        TraceServerConfig.HTTP_LDAP_ENABLE_START_TLS_KEY + " must be false when "
          + TraceServerConfig.HTTP_LDAP_PROVIDER_URL_KEY + " is an ldaps URL");
    }
    boolean baseDn = !conf.getTrimmed(TraceServerConfig.HTTP_LDAP_BASE_DN_KEY, "").isEmpty();
    boolean domain = !conf.getTrimmed(TraceServerConfig.HTTP_LDAP_BIND_DOMAIN_KEY, "").isEmpty();
    if (baseDn == domain) {
      throw new IllegalArgumentException(
        "Exactly one of " + TraceServerConfig.HTTP_LDAP_BASE_DN_KEY + " and "
          + TraceServerConfig.HTTP_LDAP_BIND_DOMAIN_KEY + " must be set for LDAP authentication");
    }
  }

  /** Returns the parameters of the LDAP authentication filter. */
  static Map<String, String> ldapParams(Configuration conf) {
    Map<String, String> params = new HashMap<>();
    params.put(AuthenticationFilter.AUTH_TYPE, LdapAuthenticationHandler.TYPE);
    params.put(LdapAuthenticationHandler.PROVIDER_URL,
      conf.getTrimmed(TraceServerConfig.HTTP_LDAP_PROVIDER_URL_KEY));
    putIfSet(params, LdapAuthenticationHandler.BASE_DN, conf,
      TraceServerConfig.HTTP_LDAP_BASE_DN_KEY);
    putIfSet(params, LdapAuthenticationHandler.LDAP_BIND_DOMAIN, conf,
      TraceServerConfig.HTTP_LDAP_BIND_DOMAIN_KEY);
    params.put(LdapAuthenticationHandler.ENABLE_START_TLS,
      Boolean.toString(
        TraceServerConfig.strictBoolean(conf, TraceServerConfig.HTTP_LDAP_ENABLE_START_TLS_KEY,
          TraceServerConfig.DEFAULT_HTTP_LDAP_ENABLE_START_TLS)));
    putIfSet(params, AuthenticationFilter.SIGNATURE_SECRET_FILE, conf,
      TraceServerConfig.HTTP_SIGNATURE_SECRET_FILE_KEY);
    return params;
  }

  private static void putIfSet(Map<String, String> params, String name, Configuration conf,
    String key) {
    String value = conf.getTrimmed(key);
    if (value != null && !value.isEmpty()) {
      params.put(name, value);
    }
  }

  /**
   * Returns the host names that an insecure listener accepts in the Host header: {@code localhost}
   * and the bind address. A listener on an address that is not a loopback address also accepts the
   * names of the local host.
   */
  static Set<String> insecureHosts(String bind) {
    Set<String> hosts = new HashSet<>();
    hosts.add("localhost");
    hosts.add(bind.toLowerCase(Locale.ROOT));
    if (!TraceServerConfig.isLoopback(bind)) {
      try {
        InetAddress local = InetAddress.getLocalHost();
        hosts.add(local.getHostName().toLowerCase(Locale.ROOT));
        hosts.add(local.getCanonicalHostName().toLowerCase(Locale.ROOT));
      } catch (UnknownHostException e) {
        LOGGER.warn("The local host name is not known. The UI accepts only IP addresses and "
          + "localhost in the Host header: {}", e.toString());
      }
    }
    return hosts;
  }

  static String csrfHeader(Configuration conf) {
    String header = conf.getTrimmed(TraceServerConfig.HTTP_CSRF_HEADER_KEY,
      TraceServerConfig.DEFAULT_HTTP_CSRF_HEADER);
    if (!HEADER_NAME.matcher(header).matches()) {
      throw new IllegalArgumentException(TraceServerConfig.HTTP_CSRF_HEADER_KEY
        + " must be a header name of letters, digits and hyphens");
    }
    return header;
  }

  static String hsts(Configuration conf) {
    String value = conf.getTrimmed(TraceServerConfig.HTTP_HSTS_VALUE_KEY,
      TraceServerConfig.DEFAULT_HTTP_HSTS_VALUE);
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c < 0x20 || c >= 0x7f) {
        throw new IllegalArgumentException(
          TraceServerConfig.HTTP_HSTS_VALUE_KEY + " must hold only printable ASCII characters");
      }
    }
    return value.isEmpty() ? null : value;
  }

  /**
   * Returns the configuration of the HTTP server. It is a copy of the trace server configuration.
   * The copy puts the trace server values in the fixed keys of the HTTP server.
   */
  static Configuration serverConf(Configuration conf, String hsts) {
    Configuration c = new Configuration(conf);
    c.setBoolean(HttpServer.HTTP_SPNEGO_AUTHENTICATION_PROXYUSER_ENABLE_KEY,
      TraceServerConfig.strictBoolean(conf, TraceServerConfig.HTTP_SPNEGO_PROXYUSER_ENABLE_KEY,
        TraceServerConfig.DEFAULT_HTTP_SPNEGO_PROXYUSER_ENABLE));
    c.setInt(HBASE_MAX_THREADS_KEY, TraceServerConfig.positiveInt(conf,
      TraceServerConfig.HTTP_THREADS_MAX_KEY, TraceServerConfig.DEFAULT_HTTP_THREADS_MAX));
    c.set(HBASE_CSP_KEY, TraceServerConfig.CONTENT_SECURITY_POLICY);
    c.set(HBASE_HSTS_KEY, hsts == null ? "" : hsts);
    c.set(HBASE_XFRAME_KEY, "DENY");
    // The guard filter sets the transport security header, so the HTTP server needs no TLS
    // resources of its own.
    c.setBoolean(HBASE_SSL_ENABLED_KEY, false);
    // The default filter initializers set a static user. The trace server has its own
    // authentication, so it uses no initializers.
    c.set(HBASE_FILTER_INITIALIZERS_KEY, "");
    c.setBoolean(HttpServer.HTTP_PRIVILEGED_CONF_KEY, true);
    return c;
  }

  private static URI endpoint(boolean tls, String bind, int port) {
    try {
      return new URI(tls ? "https" : "http", null, bind, port, null, null, null);
    } catch (URISyntaxException e) {
      throw new IllegalArgumentException(
        TraceServerConfig.HTTP_BIND_ADDRESS_KEY + " is not a valid address: " + bind, e);
    }
  }

  /**
   * Binds the listener and starts the server. Then the query API schedules the second deletion of
   * recent tombstones again, because the last stop can drop them.
   */
  public void start() throws IOException {
    server.start();
    LOGGER.info("The UI listener is on {}:{} with TLS {} and authentication {}", bindAddress,
      getPort(), tls ? "on" : "off", authMode);
    if (api instanceof ApiServlet) {
      ((ApiServlet) api).resumeSecondDeletions();
    }
  }

  /** Stops the server. */
  public void stop() throws Exception {
    server.stop();
  }

  /** Returns the bound port. Call it after {@link #start()}. */
  public int getPort() {
    return server.getPort();
  }

  /** Returns the HBase HTTP server, so a test can inspect its filters. */
  HttpServer httpServer() {
    return server;
  }

  /** Returns the bind address of the listener. */
  String bindAddress() {
    return bindAddress;
  }

  /** Returns true if the listener has no authentication. */
  public boolean isInsecure() {
    return insecure;
  }
}
