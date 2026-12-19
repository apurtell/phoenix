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

import java.security.cert.X509Certificate;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import javax.security.auth.x500.X500Principal;
import org.apache.phoenix.traceserver.IngestTokens;
import org.apache.phoenix.traceserver.PatternList;
import org.apache.phoenix.traceserver.TraceServerConfig.IngestAuthentication;
import org.apache.phoenix.traceserver.model.Clock;
import org.apache.phoenix.traceserver.model.ServerStats;
import org.apache.phoenix.traceserver.model.ServerStats.Counter;
import org.slf4j.Logger;

/**
 * Decides the ingest identity of a request.
 * <p>
 * A client certificate gives the RFC 2253 subject DN as the identity. The subject must match an
 * allowed subject pattern. With no patterns, every certificate that the trust store accepts is
 * allowed. A bearer token gives {@code token:<name>} as the identity.
 * <p>
 * In the mixed mode, an allowed certificate has priority. A certificate that is not allowed refuses
 * the request, also when the request has a valid token. Thus a token cannot hide a refused host.
 * Without a certificate, the request must have a valid token.
 * <p>
 * Each refusal counts under the unauthenticated identity, so a refused sender never gets an
 * identity slot. The audit log names the refused subject or token name, never a token value.
 * <p>
 * The audit log gets a limited number of refusal lines in each minute, so a flood of refused
 * requests cannot fill the disk. The counter stays exact, and the ingest summary shows it.
 * <p>
 * In none mode, every request has the anonymous identity, and the authenticator refuses nothing.
 */
public final class IngestAuthenticator {

  /** The prefix of a token identity. */
  public static final String TOKEN_PRINCIPAL_PREFIX = "token:";

  private static final String BEARER = "Bearer";
  static final String MESSAGE_UNAUTHENTICATED =
    "The request needs a trusted client certificate or a valid bearer token";
  static final String MESSAGE_FORBIDDEN = "The client certificate subject may not send spans";

  /** The largest number of refusal audit lines in one window. */
  static final int MAX_REFUSAL_AUDIT_LINES = 100;
  /** The length of a refusal audit window. */
  static final long REFUSAL_AUDIT_WINDOW_NANOS = TimeUnit.MINUTES.toNanos(1);
  static final String AUDIT_SUPPRESSED = "Ingest refusal audit lines are suppressed until the "
    + "next minute. The ingest summary counts every refused request.";

  private final IngestAuthentication mode;
  private final PatternList allowedSubjects;
  private final Supplier<IngestTokens> tokens;
  private final ServerStats stats;
  private final Logger audit;
  private final Clock clock;
  private long auditWindowStartNanos;
  private int auditWindowLines;

  /**
   * Makes an authenticator.
   * @param tokens the current token set. It can be null when the mode does not allow tokens.
   * @param clock  the clock of the refusal audit windows
   */
  public IngestAuthenticator(IngestAuthentication mode, PatternList allowedSubjects,
    Supplier<IngestTokens> tokens, ServerStats stats, Logger audit, Clock clock) {
    this.mode = Objects.requireNonNull(mode, "mode");
    this.allowedSubjects = Objects.requireNonNull(allowedSubjects, "allowedSubjects");
    if (mode.allowsToken() && tokens == null) {
      throw new IllegalArgumentException("A token mode needs a token set");
    }
    this.tokens = tokens;
    this.stats = Objects.requireNonNull(stats, "stats");
    this.audit = Objects.requireNonNull(audit, "audit");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.auditWindowStartNanos = clock.nanoTime();
  }

  /** The result of authentication. */
  public static final class Decision {
    private final String principal;
    private final int status;
    private final String message;

    private Decision(String principal, int status, String message) {
      this.principal = principal;
      this.status = status;
      this.message = message;
    }

    /** Returns true if the request has an allowed identity. */
    public boolean isAllowed() {
      return principal != null;
    }

    /** Returns the identity, or null if the request is refused. */
    public String getPrincipal() {
      return principal;
    }

    /** Returns 401 or 403 for a refused request. */
    public int getStatus() {
      return status;
    }

    /** Returns the fixed message for the client. */
    public String getMessage() {
      return message;
    }
  }

  /**
   * Authenticates a request.
   * @param chain         the client certificate chain from TLS, or null
   * @param authorization the Authorization header, or null
   * @param remote        the remote address, for the audit log
   */
  public Decision authenticate(X509Certificate[] chain, String authorization, String remote) {
    if (mode == IngestAuthentication.NONE) {
      return new Decision(ServerStats.ANONYMOUS_IDENTITY, 0, null);
    }
    if (mode.allowsCertificate() && chain != null && chain.length > 0) {
      String subject = chain[0].getSubjectX500Principal().getName(X500Principal.RFC2253);
      if (allowedSubjects.isEmpty() || allowedSubjects.matchesAny(subject)) {
        return new Decision(subject, 0, null);
      }
      return refuse(403, MESSAGE_FORBIDDEN, remote,
        "the client certificate subject " + AuditText.sanitize(subject) + " is not allowed");
    }
    if (!mode.allowsToken()) {
      return refuse(401, MESSAGE_UNAUTHENTICATED, remote, "no client certificate");
    }
    String token = bearerToken(authorization);
    if (token == null) {
      return refuse(401, MESSAGE_UNAUTHENTICATED, remote,
        authorization == null
          ? "no client certificate and no bearer token"
          : "the Authorization header is not a bearer token");
    }
    String name = tokens.get().verify(token);
    if (name == null) {
      return refuse(401, MESSAGE_UNAUTHENTICATED, remote, "an unknown bearer token");
    }
    return new Decision(TOKEN_PRINCIPAL_PREFIX + name, 0, null);
  }

  /** Returns true if a 401 response must offer the bearer scheme. */
  public boolean offersBearer() {
    return mode.allowsToken();
  }

  /**
   * Counts and audits a refusal that comes before authentication, for example a failed TLS
   * handshake.
   */
  void refuseUnauthenticated(String remote, String reason) {
    stats.increment(null, Counter.REQUESTS_REJECTED);
    int line = nextAuditLine();
    if (line < MAX_REFUSAL_AUDIT_LINES) {
      audit.warn("Ingest request refused: remote={} reason={}", AuditText.sanitize(remote),
        AuditText.sanitize(reason));
    } else if (line == MAX_REFUSAL_AUDIT_LINES) {
      audit.warn(AUDIT_SUPPRESSED);
    }
  }

  /** Returns the number of refusals before this one in the current audit window. */
  private synchronized int nextAuditLine() {
    long now = clock.nanoTime();
    if (now - auditWindowStartNanos >= REFUSAL_AUDIT_WINDOW_NANOS) {
      auditWindowStartNanos = now;
      auditWindowLines = 0;
    }
    int line = auditWindowLines;
    if (line <= MAX_REFUSAL_AUDIT_LINES) {
      auditWindowLines++;
    }
    return line;
  }

  private Decision refuse(int status, String message, String remote, String reason) {
    refuseUnauthenticated(remote, reason);
    return new Decision(null, status, message);
  }

  /** Returns the token of a bearer Authorization header, or null. The scheme ignores case. */
  static String bearerToken(String authorization) {
    if (authorization == null) {
      return null;
    }
    String value = authorization.trim();
    if (
      value.length() <= BEARER.length() || !value.regionMatches(true, 0, BEARER, 0, BEARER.length())
        || value.charAt(BEARER.length()) != ' '
    ) {
      return null;
    }
    String token = value.substring(BEARER.length() + 1).trim();
    return token.isEmpty() ? null : token;
  }
}
