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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import javax.security.auth.x500.X500Principal;
import org.apache.phoenix.traceserver.IngestTokens;
import org.apache.phoenix.traceserver.PatternList;
import org.apache.phoenix.traceserver.TraceServerConfig.IngestAuthentication;
import org.apache.phoenix.traceserver.ingest.IngestAuthenticator.Decision;
import org.apache.phoenix.traceserver.model.ManualClock;
import org.apache.phoenix.traceserver.model.ServerStats;
import org.apache.phoenix.traceserver.model.ServerStats.Counter;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.Mockito;
import org.mockito.invocation.Invocation;
import org.slf4j.Logger;

public class IngestAuthenticatorTest {

  private static final String TOKEN = "s3cr3t-token-value";
  private static final String ALLOWED_DN = "CN=rs1.example.com,O=Apache";
  private static final String OTHER_DN = "CN=evil\\0Ahost,O=Other";

  @Rule
  public TemporaryFolder folder = new TemporaryFolder();

  private final ManualClock clock = new ManualClock(1000L);
  private final ServerStats stats = new ServerStats(clock);
  private final Logger audit = mock(Logger.class);
  private Supplier<IngestTokens> tokens;
  private PatternList allowed;

  @Before
  public void setUp() throws IOException {
    Path file = folder.newFile("tokens").toPath();
    Files.write(file, ("# ingest tokens\nrs:" + IngestTokens.sha256Hex(TOKEN) + "\n")
      .getBytes(StandardCharsets.UTF_8));
    IngestTokens loaded = IngestTokens.load(file);
    tokens = () -> loaded;
    allowed = PatternList.compile("subjects", "CN=rs\\d+\\.example\\.com,O=Apache", false);
  }

  private static X509Certificate[] chain(String dn) {
    X509Certificate cert = mock(X509Certificate.class);
    when(cert.getSubjectX500Principal()).thenReturn(new X500Principal(dn));
    return new X509Certificate[] { cert };
  }

  private IngestAuthenticator authenticator(IngestAuthentication mode) {
    return new IngestAuthenticator(mode, allowed, tokens, stats, audit, clock);
  }

  private long refused() {
    ServerStats.IdentityCounts counts =
      stats.snapshot().getIdentities().get(ServerStats.UNAUTHENTICATED_IDENTITY);
    return counts == null ? 0 : counts.get(Counter.REQUESTS_REJECTED);
  }

  /** Checks that no audit call shows the token value or its digest. */
  private void assertNoSecretInAudit() {
    String digest = IngestTokens.sha256Hex(TOKEN);
    for (Invocation invocation : Mockito.mockingDetails(audit).getInvocations()) {
      for (Object argument : invocation.getArguments()) {
        String text = String.valueOf(argument);
        assertFalse(text, text.contains(TOKEN));
        assertFalse(text, text.contains(digest));
      }
    }
  }

  private static void assertRefused(Decision decision, int status, String message) {
    assertFalse(decision.isAllowed());
    assertNull(decision.getPrincipal());
    assertEquals(status, decision.getStatus());
    assertEquals(message, decision.getMessage());
  }

  @Test
  public void testCertificateModes() {
    IngestAuthenticator mtls = authenticator(IngestAuthentication.MTLS);
    assertFalse(mtls.offersBearer());
    Decision ok = mtls.authenticate(chain(ALLOWED_DN), null, "10.0.0.1:5000");
    assertTrue(ok.isAllowed());
    assertEquals("CN=rs1.example.com,O=Apache", ok.getPrincipal());
    assertEquals(0, ok.getStatus());
    assertNull(ok.getMessage());

    assertRefused(mtls.authenticate(chain(OTHER_DN), "Bearer " + TOKEN, "10.0.0.2:5000"), 403,
      IngestAuthenticator.MESSAGE_FORBIDDEN);
    assertRefused(mtls.authenticate(null, "Bearer " + TOKEN, "10.0.0.3:5000"), 401,
      IngestAuthenticator.MESSAGE_UNAUTHENTICATED);
    assertRefused(mtls.authenticate(new X509Certificate[0], null, "10.0.0.3:5000"), 401,
      IngestAuthenticator.MESSAGE_UNAUTHENTICATED);
    assertEquals(3, refused());
    // The audit line names the refused subject with control characters made safe.
    String subject = new X500Principal(OTHER_DN).getName(X500Principal.RFC2253);
    String safe = AuditText.sanitize(subject);
    assertFalse(safe.contains("\n"));
    Mockito.verify(audit).warn("Ingest request refused: remote={} reason={}", "10.0.0.2:5000",
      "the client certificate subject " + safe + " is not allowed");
    assertNoSecretInAudit();
  }

  @Test
  public void testEmptySubjectListAllowsEveryTrustedCertificate() {
    IngestAuthenticator mtls = new IngestAuthenticator(IngestAuthentication.MTLS, PatternList.EMPTY,
      null, stats, audit, clock);
    assertEquals("CN=anyone", mtls.authenticate(chain("CN=anyone"), null, "r").getPrincipal());
  }

  @Test
  public void testTokenMode() {
    IngestAuthenticator token = authenticator(IngestAuthentication.TOKEN);
    assertTrue(token.offersBearer());
    Decision ok = token.authenticate(null, "Bearer " + TOKEN, "10.0.0.1:5000");
    assertEquals(IngestAuthenticator.TOKEN_PRINCIPAL_PREFIX + "rs", ok.getPrincipal());
    // A certificate does not count in the token mode.
    assertEquals("token:rs",
      token.authenticate(chain(OTHER_DN), "bearer " + TOKEN, "r").getPrincipal());
    assertRefused(token.authenticate(chain(ALLOWED_DN), null, "r"), 401,
      IngestAuthenticator.MESSAGE_UNAUTHENTICATED);
    assertRefused(token.authenticate(null, "Basic " + TOKEN, "r"), 401,
      IngestAuthenticator.MESSAGE_UNAUTHENTICATED);
    assertRefused(token.authenticate(null, "Bearer " + TOKEN + "x", "r"), 401,
      IngestAuthenticator.MESSAGE_UNAUTHENTICATED);
    assertEquals(3, refused());
    Mockito.verify(audit).warn("Ingest request refused: remote={} reason={}", "r",
      "an unknown bearer token");
    Mockito.verify(audit).warn("Ingest request refused: remote={} reason={}", "r",
      "the Authorization header is not a bearer token");
    Mockito.verify(audit).warn("Ingest request refused: remote={} reason={}", "r",
      "no client certificate and no bearer token");
    assertNoSecretInAudit();
  }

  @Test
  public void testMixedMode() {
    IngestAuthenticator mixed = authenticator(IngestAuthentication.MTLS_OR_TOKEN);
    assertTrue(mixed.offersBearer());
    // An allowed certificate has priority over a token.
    assertEquals(ALLOWED_DN,
      mixed.authenticate(chain(ALLOWED_DN), "Bearer wrong", "r").getPrincipal());
    // A certificate that is not allowed refuses the request, also with a valid token.
    assertRefused(mixed.authenticate(chain(OTHER_DN), "Bearer " + TOKEN, "r"), 403,
      IngestAuthenticator.MESSAGE_FORBIDDEN);
    assertEquals("token:rs", mixed.authenticate(null, "Bearer " + TOKEN, "r").getPrincipal());
    assertRefused(mixed.authenticate(null, null, "r"), 401,
      IngestAuthenticator.MESSAGE_UNAUTHENTICATED);
    assertEquals(2, refused());
    assertNoSecretInAudit();
  }

  @Test
  public void testRefuseUnauthenticated() {
    IngestAuthenticator mtls = authenticator(IngestAuthentication.MTLS);
    mtls.refuseUnauthenticated("1.2.3.4:5\n", "the TLS handshake failed: x\ny");
    assertEquals(1, refused());
    Mockito.verify(audit).warn("Ingest request refused: remote={} reason={}", "1.2.3.4:5?",
      "the TLS handshake failed: x?y");
  }

  @Test
  public void testRefusalAuditLinesAreLimited() {
    IngestAuthenticator mtls = authenticator(IngestAuthentication.MTLS);
    int floods = IngestAuthenticator.MAX_REFUSAL_AUDIT_LINES + 50;
    for (int i = 0; i < floods; i++) {
      mtls.refuseUnauthenticated("r", "flood");
    }
    // The counter is exact. The audit log has the limit of lines and one notice.
    assertEquals(floods, refused());
    Mockito.verify(audit, Mockito.times(IngestAuthenticator.MAX_REFUSAL_AUDIT_LINES))
      .warn("Ingest request refused: remote={} reason={}", "r", "flood");
    Mockito.verify(audit).warn(IngestAuthenticator.AUDIT_SUPPRESSED);

    // A new window writes lines again.
    clock.advance(1, TimeUnit.MINUTES);
    mtls.refuseUnauthenticated("r", "later");
    Mockito.verify(audit).warn("Ingest request refused: remote={} reason={}", "r", "later");
    Mockito.verify(audit).warn(IngestAuthenticator.AUDIT_SUPPRESSED);
  }

  @Test
  public void testTokenModeNeedsTokens() {
    try {
      new IngestAuthenticator(IngestAuthentication.TOKEN, allowed, null, stats, audit, clock);
      fail("A token mode needs tokens");
    } catch (IllegalArgumentException e) {
      assertEquals("A token mode needs a token set", e.getMessage());
    }
  }

  @Test
  public void testBearerToken() {
    assertNull(IngestAuthenticator.bearerToken(null));
    assertNull(IngestAuthenticator.bearerToken(""));
    assertNull(IngestAuthenticator.bearerToken("Bearer"));
    assertNull(IngestAuthenticator.bearerToken("Bearer   "));
    assertNull(IngestAuthenticator.bearerToken("Bearerabc"));
    assertNull(IngestAuthenticator.bearerToken("Bearer\tabc"));
    assertNull(IngestAuthenticator.bearerToken("Basic abc"));
    assertNull(IngestAuthenticator.bearerToken("Bear abc"));
    assertEquals("abc", IngestAuthenticator.bearerToken("Bearer abc"));
    assertEquals("abc", IngestAuthenticator.bearerToken("  BEARER   abc  "));
    assertEquals("abc", IngestAuthenticator.bearerToken("bearer abc"));
  }

  @Test
  public void testNoneModeGivesTheAnonymousIdentity() {
    IngestAuthenticator none =
      new IngestAuthenticator(IngestAuthentication.NONE, allowed, null, stats, audit, clock);
    assertFalse(none.offersBearer());
    Decision[] decisions = { none.authenticate(null, null, "10.0.0.1:5000"),
      none.authenticate(chain(OTHER_DN), "Bearer x", "10.0.0.2:5000"),
      none.authenticate(null, "Basic y", "10.0.0.3:5000") };
    for (Decision decision : decisions) {
      assertTrue(decision.isAllowed());
      assertEquals(ServerStats.ANONYMOUS_IDENTITY, decision.getPrincipal());
      assertEquals(0, decision.getStatus());
      assertNull(decision.getMessage());
    }
    Mockito.verifyNoInteractions(audit);
    assertEquals(0, refused());
  }

  @Test
  public void testAnonymousIdentityCannotCollide() {
    String anonymous = ServerStats.ANONYMOUS_IDENTITY;
    assertFalse(anonymous.equals(ServerStats.UNAUTHENTICATED_IDENTITY));
    assertFalse(anonymous.equals(ServerStats.OTHER_IDENTITY));
    // A token identity has a prefix and a name that cannot hold the angle brackets.
    assertFalse(IngestTokens.isValidName(anonymous));
    assertFalse(anonymous.startsWith(IngestAuthenticator.TOKEN_PRINCIPAL_PREFIX));
    // A certificate subject holds an equals sign and escapes the angle brackets.
    assertFalse(
      anonymous.equals(new X500Principal("CN=\\<anonymous\\>").getName(X500Principal.RFC2253)));
  }
}
