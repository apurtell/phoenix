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
package org.apache.phoenix.traceserver.ingest;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLEngine;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.apache.hadoop.conf.Configuration;
import org.apache.phoenix.traceserver.PatternList;
import org.apache.phoenix.traceserver.TlsPolicy;
import org.apache.phoenix.traceserver.TraceServerConfig;
import org.apache.phoenix.traceserver.TraceServerConfig.IngestAuthentication;
import org.apache.phoenix.traceserver.TraceServerConfig.TlsStores;
import org.apache.phoenix.traceserver.model.Clock;
import org.apache.phoenix.traceserver.model.ServerStats;
import org.apache.phoenix.traceserver.model.SpanSink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.apache.hbase.thirdparty.org.eclipse.jetty.http.HttpFields;
import org.apache.hbase.thirdparty.org.eclipse.jetty.http.HttpVersion;
import org.apache.hbase.thirdparty.org.eclipse.jetty.io.ssl.SslHandshakeListener;
import org.apache.hbase.thirdparty.org.eclipse.jetty.server.ConnectionLimit;
import org.apache.hbase.thirdparty.org.eclipse.jetty.server.HttpConfiguration;
import org.apache.hbase.thirdparty.org.eclipse.jetty.server.HttpConnectionFactory;
import org.apache.hbase.thirdparty.org.eclipse.jetty.server.Request;
import org.apache.hbase.thirdparty.org.eclipse.jetty.server.SecureRequestCustomizer;
import org.apache.hbase.thirdparty.org.eclipse.jetty.server.Server;
import org.apache.hbase.thirdparty.org.eclipse.jetty.server.ServerConnector;
import org.apache.hbase.thirdparty.org.eclipse.jetty.server.SslConnectionFactory;
import org.apache.hbase.thirdparty.org.eclipse.jetty.server.handler.ErrorHandler;
import org.apache.hbase.thirdparty.org.eclipse.jetty.servlet.ServletContextHandler;
import org.apache.hbase.thirdparty.org.eclipse.jetty.servlet.ServletHolder;
import org.apache.hbase.thirdparty.org.eclipse.jetty.util.BlockingArrayQueue;
import org.apache.hbase.thirdparty.org.eclipse.jetty.util.ssl.SslContextFactory;
import org.apache.hbase.thirdparty.org.eclipse.jetty.util.thread.QueuedThreadPool;

/**
 * The OTLP/HTTP ingest listener: one Jetty server with an HTTPS connector, or one plain HTTP
 * connector when authentication is none. TLS uses TLS 1.2 or later and no weak cipher suites. The
 * mtls mode needs a client certificate in the handshake. The mixed mode asks for a certificate and
 * also accepts a connection without one. The token mode does not ask for a certificate.
 * <p>
 * The server sends no version header, no stack traces and no error pages. A failed handshake counts
 * as a refused request of the unauthenticated identity and goes to the audit log. In a token mode,
 * a daemon thread examines the token file for changes.
 * <p>
 * In none mode, every request has the anonymous identity. A TLS ClientHello to the plain port gets
 * a bad request response from Jetty. The listener does not audit or count it.
 * <p>
 * The listener needs no Host header guard against DNS rebinding. It accepts only protobuf POST
 * requests. A browser sends a CORS preflight before such a request, and the listener refuses
 * OPTIONS.
 */
public final class IngestServer implements Closeable {

  private static final Logger LOGGER = LoggerFactory.getLogger(IngestServer.class);

  /** The idle timeout of a connection. */
  static final int CONNECTION_IDLE_TIMEOUT_MS = 30000;
  /** The idle time after which a thread above the minimum stops. */
  static final int THREAD_IDLE_TIMEOUT_MS = 60000;
  /**
   * The smallest capacity of the queue of requests that wait for a thread. The capacity is at least
   * the connection limit, so each open connection has space for one request.
   */
  static final int REQUEST_QUEUE_CAPACITY = 1024;
  /**
   * The smallest thread maximum. The connector uses one acceptor thread, one selector thread and
   * one reserved thread. Jetty needs at least one more thread for requests.
   */
  static final int MIN_THREADS_MAX = 4;
  /** The longest time between two token file polls. The poll uses its own interval check. */
  static final long MAX_TOKEN_POLL_PERIOD_MS = 1000;

  private final Server server;
  private final BlockingArrayQueue<Runnable> requestQueue;
  private final ServerConnector connector;
  /** The TLS factory of the listener, or null without TLS. */
  private final SslContextFactory.Server sslContextFactory;
  private final TokenFileWatcher tokenWatcher;
  private final long tokenPollPeriodMs;
  private final IngestAuthentication mode;
  private ScheduledExecutorService tokenPoller;

  /**
   * Makes the ingest listener. The configured port can be 0 for a free port, and {@link #getPort()}
   * gives the port after start. When the listeners require security, the default bind address is
   * all addresses. Otherwise it is the loopback address.
   * @throws IllegalArgumentException if the configuration is not valid. The message names the key.
   * @throws IOException              if a store password or the token file cannot be read
   */
  public IngestServer(Configuration conf, SpanSink sink, ServerStats stats, Clock clock)
    throws IOException {
    Objects.requireNonNull(conf, "conf");
    Objects.requireNonNull(sink, "sink");
    Objects.requireNonNull(stats, "stats");
    Objects.requireNonNull(clock, "clock");
    int port = TraceServerConfig.port(conf, TraceServerConfig.INGEST_PORT_KEY,
      TraceServerConfig.DEFAULT_INGEST_PORT);
    int maxConnections = TraceServerConfig.ingestMaxConnections(conf);
    boolean secureListeners = TraceServerConfig.requireSecureListeners(conf);
    Logger audit = LoggerFactory.getLogger(TraceServerConfig.AUDIT_LOGGER_NAME);
    this.mode = TraceServerConfig.ingestAuthentication(conf);
    String bind = TraceServerConfig.bindAddress(conf, TraceServerConfig.INGEST_BIND_ADDRESS_KEY,
      secureListeners);
    checkStartupRules(conf, secureListeners, mode, bind);
    PatternList allowedSubjects = TraceServerConfig.allowedSubjects(conf);
    IngestLimits limits = IngestLimits.fromConfiguration(conf);
    AttributePolicy policy = AttributePolicy.fromConfiguration(conf);
    IngestRateLimiter rateLimiter = IngestRateLimiter.fromConfiguration(conf, clock);
    int maxThreads = TraceServerConfig.positiveInt(conf, TraceServerConfig.INGEST_THREADS_MAX_KEY,
      TraceServerConfig.DEFAULT_INGEST_THREADS_MAX);
    int minThreads = TraceServerConfig.positiveInt(conf, TraceServerConfig.INGEST_THREADS_MIN_KEY,
      TraceServerConfig.DEFAULT_INGEST_THREADS_MIN);
    if (maxThreads < MIN_THREADS_MAX) {
      throw new IllegalArgumentException(TraceServerConfig.INGEST_THREADS_MAX_KEY
        + " must be at least " + MIN_THREADS_MAX + ", but the value is " + maxThreads);
    }
    if (minThreads > maxThreads) {
      throw new IllegalArgumentException(
        TraceServerConfig.INGEST_THREADS_MIN_KEY + " (" + minThreads + ") must not be larger than "
          + TraceServerConfig.INGEST_THREADS_MAX_KEY + " (" + maxThreads + ")");
    }
    TlsStores stores = null;
    if (mode.usesTls()) {
      stores = TlsStores.fromConfiguration(conf, TraceServerConfig.INGEST_SSL_PREFIX);
      if (!stores.hasKeyStore()) {
        throw new IllegalArgumentException(TraceServerConfig.INGEST_SSL_PREFIX
          + "keystore.location must name the key store. The ingest listener uses TLS unless "
          + TraceServerConfig.INGEST_AUTHENTICATION_KEY + " is none.");
      }
    }
    if (mode.allowsCertificate() && !stores.hasTrustStore()) {
      throw new IllegalArgumentException(TraceServerConfig.INGEST_SSL_PREFIX
        + "truststore.location must name the trust store for client certificates when "
        + TraceServerConfig.INGEST_AUTHENTICATION_KEY + " allows mtls");
    }
    if (mode.allowsToken()) {
      String file = conf.getTrimmed(TraceServerConfig.INGEST_TOKENS_FILE_KEY);
      if (file == null || file.isEmpty()) {
        throw new IllegalArgumentException(
          TraceServerConfig.INGEST_TOKENS_FILE_KEY + " must name the token file when "
            + TraceServerConfig.INGEST_AUTHENTICATION_KEY + " allows token");
      }
      long intervalMs =
        TraceServerConfig.positiveLong(conf, TraceServerConfig.INGEST_TOKENS_RELOAD_INTERVAL_MS_KEY,
          TraceServerConfig.DEFAULT_INGEST_TOKENS_RELOAD_INTERVAL_MS);
      this.tokenWatcher = TokenFileWatcher.open(Paths.get(file), clock, intervalMs, stats, audit);
      this.tokenPollPeriodMs = Math.min(intervalMs, MAX_TOKEN_POLL_PERIOD_MS);
    } else {
      this.tokenWatcher = null;
      this.tokenPollPeriodMs = 0;
    }
    IngestAuthenticator authenticator =
      new IngestAuthenticator(mode, allowedSubjects, tokenWatcher, stats, audit, clock);
    IngestProcessor processor = new IngestProcessor(new OtlpDecoder(limits, policy), rateLimiter,
      sink, stats, TraceServerConfig.serverServiceNames(conf));

    // The queue grows when it must, so a high connection limit does not reserve memory at start.
    this.requestQueue = new BlockingArrayQueue<>(REQUEST_QUEUE_CAPACITY, REQUEST_QUEUE_CAPACITY,
      Math.max(REQUEST_QUEUE_CAPACITY, maxConnections));
    QueuedThreadPool pool =
      new QueuedThreadPool(maxThreads, minThreads, THREAD_IDLE_TIMEOUT_MS, requestQueue);
    pool.setName("traceserver-ingest");
    pool.setDaemon(true);
    this.server = new Server(pool);
    this.sslContextFactory = mode.usesTls() ? sslContextFactory(stores, mode) : null;

    HttpConfiguration httpConfig = new HttpConfiguration();
    httpConfig.setSendServerVersion(false);
    httpConfig.setSendXPoweredBy(false);
    httpConfig.setSendDateHeader(false);
    // Both connectors use one acceptor and one selector, so the thread minimum stays valid.
    if (sslContextFactory != null) {
      httpConfig.setSecureScheme("https");
      httpConfig.addCustomizer(new SecureRequestCustomizer());
      this.connector = new ServerConnector(server, 1, 1,
        new SslConnectionFactory(sslContextFactory, HttpVersion.HTTP_1_1.asString()),
        new HttpConnectionFactory(httpConfig));
      connector.addBean(new HandshakeAudit(authenticator));
    } else {
      this.connector = new ServerConnector(server, 1, 1, new HttpConnectionFactory(httpConfig));
    }
    connector.setHost(bind);
    connector.setPort(port);
    connector.setIdleTimeout(CONNECTION_IDLE_TIMEOUT_MS);
    server.addConnector(connector);
    // The limit keeps file descriptors free for the rest of the server.
    server.addBean(new ConnectionLimit(maxConnections, connector));

    ErrorHandler errorHandler = new SilentErrorHandler();
    ServletContextHandler context = new ServletContextHandler(ServletContextHandler.NO_SESSIONS);
    context.setContextPath("/");
    context.setErrorHandler(errorHandler);
    context.addServlet(new ServletHolder(new IngestServlet(authenticator, processor, limits)),
      "/*");
    server.setHandler(context);
    server.setErrorHandler(errorHandler);
    server.setStopAtShutdown(false);

    if (mode == IngestAuthentication.NONE) {
      LOGGER.warn(
        "The ingest listener has no authentication and no TLS. Every sender acts as the ingest "
          + "identity '{}', and all senders share one rate limit. Use this mode only on a private "
          + "network.",
        ServerStats.ANONYMOUS_IDENTITY);
    }
  }

  /**
   * Applies the startup rules of the none mode. The other modes have no rules here. Each refusal
   * names the setting to change.
   * @param secureListeners true if the listeners require security
   * @param bind            the bind address of the listener
   * @throws IllegalArgumentException if the configuration breaks a rule
   */
  static void checkStartupRules(Configuration conf, boolean secureListeners,
    IngestAuthentication mode, String bind) {
    if (mode != IngestAuthentication.NONE) {
      return;
    }
    // The insecure permission does not waive this rule. Only the listener security key does.
    if (secureListeners) {
      throw new IllegalArgumentException(TraceServerConfig.secureListenersCause(conf) + ", so "
        + TraceServerConfig.INGEST_AUTHENTICATION_KEY
        + " must be mtls, token, or mtls,token. The value none needs "
        + TraceServerConfig.SECURITY_REQUIRE_SECURE_LISTENERS_KEY + " set to false");
    }
    // A key that the none mode does not use shows a wrong mode or a typing error.
    List<String> unused = new ArrayList<>();
    for (String suffix : conf.getPropsWithPrefix(TraceServerConfig.INGEST_SSL_PREFIX).keySet()) {
      String key = TraceServerConfig.INGEST_SSL_PREFIX + suffix;
      if (isSet(conf, key)) {
        unused.add(key);
      }
    }
    for (String key : new String[] { TraceServerConfig.INGEST_TOKENS_FILE_KEY,
      TraceServerConfig.INGEST_ALLOWED_SUBJECTS_KEY,
      TraceServerConfig.INGEST_TOKENS_RELOAD_INTERVAL_MS_KEY }) {
      if (isSet(conf, key)) {
        unused.add(key);
      }
    }
    if (!unused.isEmpty()) {
      Collections.sort(unused);
      throw new IllegalArgumentException(TraceServerConfig.INGEST_AUTHENTICATION_KEY
        + " is none, so the ingest listener serves plain HTTP and does not use "
        + String.join(", ", unused) + ". Remove these settings, or set "
        + TraceServerConfig.INGEST_AUTHENTICATION_KEY + " to mtls, token, or mtls,token");
    }
    if (!TraceServerConfig.isLoopback(bind) && !TraceServerConfig.allowInsecure(conf)) {
      throw new IllegalArgumentException("The ingest listener has no authentication and no TLS, "
        + "so it binds only to a loopback address. Set "
        + TraceServerConfig.SECURITY_ALLOW_INSECURE_KEY + " to true to bind it to " + bind);
    }
  }

  private static boolean isSet(Configuration conf, String key) {
    String value = conf.getTrimmed(key);
    return value != null && !value.isEmpty();
  }

  private static SslContextFactory.Server sslContextFactory(TlsStores stores,
    IngestAuthentication mode) {
    SslContextFactory.Server factory = new SslContextFactory.Server();
    factory.setKeyStorePath(stores.getKeyStoreLocation());
    factory.setKeyStoreType(stores.getKeyStoreType());
    if (stores.getKeyStorePassword() != null) {
      factory.setKeyStorePassword(stores.getKeyStorePassword());
    }
    String keyPassword =
      stores.getKeyPassword() != null ? stores.getKeyPassword() : stores.getKeyStorePassword();
    if (keyPassword != null) {
      factory.setKeyManagerPassword(keyPassword);
    }
    if (stores.hasTrustStore()) {
      factory.setTrustStorePath(stores.getTrustStoreLocation());
      factory.setTrustStoreType(stores.getTrustStoreType());
      if (stores.getTrustStorePassword() != null) {
        factory.setTrustStorePassword(stores.getTrustStorePassword());
      }
    }
    TlsPolicy.apply(factory);
    factory.setEndpointIdentificationAlgorithm(null);
    if (mode == IngestAuthentication.MTLS) {
      factory.setNeedClientAuth(true);
    } else if (mode == IngestAuthentication.MTLS_OR_TOKEN) {
      factory.setWantClientAuth(true);
    }
    return factory;
  }

  /**
   * Starts the listener.
   * @throws IOException if the listener cannot bind or the TLS stores cannot be read
   */
  public synchronized void start() throws IOException {
    try {
      server.start();
    } catch (IOException e) {
      stopQuietly();
      throw e;
    } catch (Exception e) {
      stopQuietly();
      throw new IOException("The ingest listener cannot start", e);
    }
    if (tokenWatcher != null) {
      tokenPoller = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "traceserver-ingest-tokens");
        t.setDaemon(true);
        return t;
      });
      tokenPoller.scheduleWithFixedDelay(this::pollTokens, tokenPollPeriodMs, tokenPollPeriodMs,
        TimeUnit.MILLISECONDS);
    }
    if (sslContextFactory == null) {
      LOGGER.info("The ingest listener is on {}:{} with TLS off and authentication none",
        connector.getHost(), getPort());
    } else {
      LOGGER.info("The ingest listener is on {}:{} with TLS on, protocols {} and authentication {}",
        connector.getHost(), getPort(), String.join(",", sslContextFactory.getSelectedProtocols()),
        mode.name().toLowerCase(Locale.ROOT));
    }
  }

  private void pollTokens() {
    try {
      tokenWatcher.poll();
    } catch (RuntimeException e) {
      // A scheduled task that throws stops. The poll must keep its schedule.
      LOGGER.warn("The token file poll failed", e);
    }
  }

  /** Returns the local port, after start. */
  public int getPort() {
    return connector.getLocalPort();
  }

  /** Returns the bind address of the listener. */
  String getHost() {
    return connector.getHost();
  }

  /** Returns the TLS protocols that the listener allows, after start. It is empty without TLS. */
  String[] getSelectedProtocols() {
    return sslContextFactory == null ? new String[0] : sslContextFactory.getSelectedProtocols();
  }

  /** Returns the cipher suites that the listener allows, after start. It is empty without TLS. */
  String[] getSelectedCipherSuites() {
    return sslContextFactory == null ? new String[0] : sslContextFactory.getSelectedCipherSuites();
  }

  /** Returns the connection limit of the listener. */
  int getMaxConnections() {
    return server.getBean(ConnectionLimit.class).getMaxConnections();
  }

  /** Returns the largest number of requests that can wait for a thread. */
  int getRequestQueueCapacity() {
    return requestQueue.getMaxCapacity();
  }

  /** Returns the token file watcher, or null when the mode does not allow tokens. */
  TokenFileWatcher getTokenWatcher() {
    return tokenWatcher;
  }

  /** Stops the listener. */
  @Override
  public synchronized void close() throws IOException {
    if (tokenPoller != null) {
      tokenPoller.shutdownNow();
      tokenPoller = null;
    }
    try {
      server.stop();
    } catch (Exception e) {
      throw new IOException("The ingest listener cannot stop", e);
    }
  }

  private void stopQuietly() {
    try {
      server.stop();
    } catch (Exception e) {
      LOGGER.debug("Cannot stop the ingest listener after a failed start", e);
    }
  }

  /** Counts and audits each failed TLS handshake. */
  private static final class HandshakeAudit implements SslHandshakeListener {
    private final IngestAuthenticator authenticator;

    private HandshakeAudit(IngestAuthenticator authenticator) {
      this.authenticator = authenticator;
    }

    @Override
    public void handshakeFailed(Event event, Throwable failure) {
      SSLEngine engine = event.getSSLEngine();
      String remote = engine.getPeerHost() + ":" + engine.getPeerPort();
      authenticator.refuseUnauthenticated(remote, "the TLS handshake failed: "
        + failure.getClass().getSimpleName() + ": " + failure.getMessage());
    }
  }

  /** An error handler that sends no body, so an error never shows server details. */
  private static final class SilentErrorHandler extends ErrorHandler {
    private SilentErrorHandler() {
      setShowStacks(false);
      setShowServlet(false);
    }

    @Override
    public void handle(String target, Request baseRequest, HttpServletRequest request,
      HttpServletResponse response) {
      baseRequest.setHandled(true);
    }

    @Override
    public ByteBuffer badMessageError(int status, String reason, HttpFields fields) {
      return ByteBuffer.allocate(0);
    }
  }
}
