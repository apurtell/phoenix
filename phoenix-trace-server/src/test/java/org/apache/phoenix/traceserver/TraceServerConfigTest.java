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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Field;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.security.UserGroupInformation;
import org.apache.hadoop.security.authorize.AccessControlList;
import org.apache.phoenix.traceserver.TraceServerConfig.IngestAuthentication;
import org.apache.phoenix.traceserver.TraceServerConfig.TlsStores;
import org.apache.phoenix.traceserver.TraceServerConfig.UiAuthentication;
import org.apache.phoenix.traceserver.TraceServerConfig.ViewerScope;
import org.junit.Test;

public class TraceServerConfigTest {

  private final Configuration conf = new Configuration(false);

  private interface Call {
    void run() throws Exception;
  }

  private static void assertRejectedNamingKey(String key, Call call) throws Exception {
    try {
      call.run();
      fail("Expected a rejection");
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage(), e.getMessage().contains(key));
    }
  }

  @Test
  public void testKeysUseThePrefixAndAreUnique() throws Exception {
    Set<String> keys = new HashSet<>();
    int count = 0;
    for (Field f : TraceServerConfig.class.getFields()) {
      if (f.getName().endsWith("_KEY")) {
        String key = (String) f.get(null);
        assertTrue(key, key.startsWith(TraceServerConfig.PREFIX));
        assertTrue("Duplicate key " + key, keys.add(key));
        count++;
      }
    }
    assertTrue(String.valueOf(count), count > 40);
  }

  @Test
  public void testDefaults() {
    assertEquals(TraceServerConfig.DEFAULT_JDBC_URL, TraceServerConfig.jdbcUrl(conf));
    assertEquals(UiAuthentication.NONE, TraceServerConfig.uiAuthentication(conf));
    assertEquals(IngestAuthentication.MTLS, TraceServerConfig.ingestAuthentication(conf));
    assertEquals(ViewerScope.OWN, TraceServerConfig.viewerScope(conf));
    assertTrue(TraceServerConfig.attributeDropPatterns(conf).isEmpty());
    assertTrue(TraceServerConfig.attributeRedactPatterns(conf).isEmpty());
    assertTrue(TraceServerConfig.allowedSubjects(conf).isEmpty());
    assertEquals(new ArrayList<>(Arrays.asList("hbase-regionserver", "hbase-master")),
      new ArrayList<>(TraceServerConfig.serverServiceNames(conf)));
    assertEquals("anonymous", TraceServerConfig.insecureUser(conf));
    assertFalse(TraceServerConfig.allowInsecure(conf));
    assertEquals(8864, TraceServerConfig.port(conf, TraceServerConfig.HTTP_PORT_KEY,
      TraceServerConfig.DEFAULT_HTTP_PORT));
    assertEquals(4318, TraceServerConfig.port(conf, TraceServerConfig.INGEST_PORT_KEY,
      TraceServerConfig.DEFAULT_INGEST_PORT));
    assertEquals(TraceServerConfig.LOOPBACK_ADDRESS,
      TraceServerConfig.bindAddress(conf, TraceServerConfig.HTTP_BIND_ADDRESS_KEY, false));
    assertEquals(TraceServerConfig.WILDCARD_ADDRESS,
      TraceServerConfig.bindAddress(conf, TraceServerConfig.INGEST_BIND_ADDRESS_KEY, true));
    UserGroupInformation user = UserGroupInformation.createRemoteUser("alice");
    assertFalse(TraceServerConfig.adminAcl(conf).isUserAllowed(user));
    assertFalse(TraceServerConfig.viewerAcl(conf).isUserAllowed(user));
    assertEquals(4 * 1024 * 1024, TraceServerConfig.DEFAULT_INGEST_MAX_REQUEST_BYTES);
    assertEquals(16 * 1024 * 1024, TraceServerConfig.DEFAULT_INGEST_MAX_DECOMPRESSED_BYTES);
    assertTrue(TraceServerConfig.DEFAULT_INGEST_RATE_BURST_SPANS
        >= TraceServerConfig.DEFAULT_INGEST_MAX_SPANS_PER_REQUEST);
  }

  @Test
  public void testConfiguredValues() {
    conf.set(TraceServerConfig.JDBC_URL_KEY, " jdbc:phoenix:zk1:2181 ");
    conf.set(TraceServerConfig.HTTP_AUTHENTICATION_KEY, " Kerberos ");
    conf.set(TraceServerConfig.INGEST_AUTHENTICATION_KEY, "token , MTLS");
    conf.set(TraceServerConfig.VIEWER_SCOPE_KEY, "all");
    conf.set(TraceServerConfig.SERVER_SERVICE_NAMES_KEY, "a, ,b");
    conf.set(TraceServerConfig.INSECURE_USER_KEY, " dev ");
    conf.set(TraceServerConfig.SECURITY_ALLOW_INSECURE_KEY, "TRUE");
    conf.set(TraceServerConfig.HTTP_BIND_ADDRESS_KEY, " 10.0.0.1 ");
    conf.set(TraceServerConfig.ACL_ADMIN_KEY, "alice");
    conf.set(TraceServerConfig.ACL_VIEWER_KEY, "*");
    conf.set(TraceServerConfig.ATTRIBUTES_DROP_KEY, "db\\.query\\.text,secret\\..*");
    conf.set(TraceServerConfig.ATTRIBUTES_REDACT_KEY, "password");
    conf.set(TraceServerConfig.INGEST_ALLOWED_SUBJECTS_KEY, "CN=rs[0-9]+,O=x\nCN=gw,O=x");
    assertEquals("jdbc:phoenix:zk1:2181", TraceServerConfig.jdbcUrl(conf));
    assertEquals(UiAuthentication.KERBEROS, TraceServerConfig.uiAuthentication(conf));
    assertEquals(IngestAuthentication.MTLS_OR_TOKEN, TraceServerConfig.ingestAuthentication(conf));
    assertEquals(ViewerScope.ALL, TraceServerConfig.viewerScope(conf));
    assertEquals(new ArrayList<>(Arrays.asList("a", "b")),
      new ArrayList<>(TraceServerConfig.serverServiceNames(conf)));
    assertEquals("dev", TraceServerConfig.insecureUser(conf));
    assertTrue(TraceServerConfig.allowInsecure(conf));
    assertEquals("10.0.0.1",
      TraceServerConfig.bindAddress(conf, TraceServerConfig.HTTP_BIND_ADDRESS_KEY, false));
    UserGroupInformation alice = UserGroupInformation.createRemoteUser("alice");
    UserGroupInformation bob = UserGroupInformation.createRemoteUser("bob");
    AccessControlList admin = TraceServerConfig.adminAcl(conf);
    assertTrue(admin.isUserAllowed(alice));
    assertFalse(admin.isUserAllowed(bob));
    assertTrue(TraceServerConfig.viewerAcl(conf).isUserAllowed(bob));
    assertTrue(TraceServerConfig.attributeDropPatterns(conf).matchesAny("secret.x"));
    assertTrue(TraceServerConfig.attributeRedactPatterns(conf).matchesAny("password"));
    PatternList subjects = TraceServerConfig.allowedSubjects(conf);
    assertEquals(2, subjects.size());
    assertTrue(subjects.matchesAny("CN=rs7,O=x"));
    conf.set(TraceServerConfig.HTTP_AUTHENTICATION_KEY, "ldap");
    assertEquals(UiAuthentication.LDAP, TraceServerConfig.uiAuthentication(conf));
    conf.set(TraceServerConfig.HTTP_AUTHENTICATION_KEY, "none");
    assertEquals(UiAuthentication.NONE, TraceServerConfig.uiAuthentication(conf));
    conf.set(TraceServerConfig.INGEST_AUTHENTICATION_KEY, "token");
    assertEquals(IngestAuthentication.TOKEN, TraceServerConfig.ingestAuthentication(conf));
    conf.set(TraceServerConfig.SECURITY_ALLOW_INSECURE_KEY, "false");
    assertFalse(TraceServerConfig.allowInsecure(conf));
  }

  @Test
  public void testIngestAuthenticationMethods() {
    assertTrue(IngestAuthentication.MTLS.allowsCertificate());
    assertFalse(IngestAuthentication.MTLS.allowsToken());
    assertFalse(IngestAuthentication.TOKEN.allowsCertificate());
    assertTrue(IngestAuthentication.TOKEN.allowsToken());
    assertTrue(IngestAuthentication.MTLS_OR_TOKEN.allowsCertificate());
    assertTrue(IngestAuthentication.MTLS_OR_TOKEN.allowsToken());
    assertFalse(IngestAuthentication.NONE.allowsCertificate());
    assertFalse(IngestAuthentication.NONE.allowsToken());
    assertFalse(IngestAuthentication.NONE.usesTls());
    assertTrue(IngestAuthentication.MTLS.usesTls());
    assertTrue(IngestAuthentication.TOKEN.usesTls());
    assertTrue(IngestAuthentication.MTLS_OR_TOKEN.usesTls());
  }

  @Test
  public void testIngestAuthenticationNone() {
    for (String value : new String[] { "none", " NONE ", "none,none" }) {
      conf.set(TraceServerConfig.INGEST_AUTHENTICATION_KEY, value);
      assertEquals(value, IngestAuthentication.NONE, TraceServerConfig.ingestAuthentication(conf));
    }
    for (String value : new String[] { "none,mtls", "mtls,none", "token,none",
      "none,mtls,token" }) {
      conf.set(TraceServerConfig.INGEST_AUTHENTICATION_KEY, value);
      try {
        TraceServerConfig.ingestAuthentication(conf);
        fail("Expected a rejection of " + value);
      } catch (IllegalArgumentException e) {
        assertTrue(e.getMessage(),
          e.getMessage().contains(TraceServerConfig.INGEST_AUTHENTICATION_KEY));
        assertTrue(e.getMessage(), e.getMessage().contains("must not combine none"));
      }
    }
    conf.set(TraceServerConfig.INGEST_AUTHENTICATION_KEY, "nonee");
    try {
      TraceServerConfig.ingestAuthentication(conf);
      fail("Expected a rejection");
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("or none"));
    }
  }

  @Test
  public void testRequireSecureListeners() throws Exception {
    String key = TraceServerConfig.SECURITY_REQUIRE_SECURE_LISTENERS_KEY;
    assertFalse(TraceServerConfig.requireSecureListeners(conf));
    conf.set("hbase.security.authentication", "kerberos");
    assertTrue(TraceServerConfig.requireSecureListeners(conf));
    conf.set(key, "");
    assertTrue(TraceServerConfig.requireSecureListeners(conf));
    conf.set(key, "false");
    assertFalse(TraceServerConfig.requireSecureListeners(conf));
    assertTrue(TraceServerConfig.isSecureCluster(conf));
    conf.set("hbase.security.authentication", "simple");
    conf.set(key, " TRUE ");
    assertTrue(TraceServerConfig.requireSecureListeners(conf));
    assertFalse(TraceServerConfig.isSecureCluster(conf));
    conf.set(key, "");
    assertFalse(TraceServerConfig.requireSecureListeners(conf));
    conf.set(key, "yes");
    assertRejectedNamingKey(key, () -> TraceServerConfig.requireSecureListeners(conf));
  }

  @Test
  public void testSecureListenersCause() {
    assertEquals("The cluster is secure", TraceServerConfig.secureListenersCause(conf));
    conf.set(TraceServerConfig.SECURITY_REQUIRE_SECURE_LISTENERS_KEY, " ");
    assertEquals("The cluster is secure", TraceServerConfig.secureListenersCause(conf));
    conf.set(TraceServerConfig.SECURITY_REQUIRE_SECURE_LISTENERS_KEY, "true");
    String cause = TraceServerConfig.secureListenersCause(conf);
    assertTrue(cause, cause.contains(TraceServerConfig.SECURITY_REQUIRE_SECURE_LISTENERS_KEY));
  }

  @Test
  public void testIsLoopback() {
    assertTrue(TraceServerConfig.isLoopback("127.0.0.1"));
    assertTrue(TraceServerConfig.isLoopback("::1"));
    assertTrue(TraceServerConfig.isLoopback("localhost"));
    assertFalse(TraceServerConfig.isLoopback("0.0.0.0"));
    // An address that does not parse fails without a name lookup.
    assertFalse(TraceServerConfig.isLoopback("::zz"));
  }

  @Test
  public void testBadValuesNameTheKey() throws Exception {
    conf.set(TraceServerConfig.HTTP_AUTHENTICATION_KEY, "basic");
    assertRejectedNamingKey(TraceServerConfig.HTTP_AUTHENTICATION_KEY,
      () -> TraceServerConfig.uiAuthentication(conf));
    conf.set(TraceServerConfig.VIEWER_SCOPE_KEY, "some");
    assertRejectedNamingKey(TraceServerConfig.VIEWER_SCOPE_KEY,
      () -> TraceServerConfig.viewerScope(conf));
    for (String bad : new String[] { "none,mtls", "", "mtls,", ",token", "mtls,basic" }) {
      conf.set(TraceServerConfig.INGEST_AUTHENTICATION_KEY, bad);
      if ("mtls,".equals(bad)) {
        // A trailing empty entry has no effect.
        assertEquals(IngestAuthentication.MTLS, TraceServerConfig.ingestAuthentication(conf));
        continue;
      }
      assertRejectedNamingKey(TraceServerConfig.INGEST_AUTHENTICATION_KEY,
        () -> TraceServerConfig.ingestAuthentication(conf));
    }
    conf.set(TraceServerConfig.SECURITY_ALLOW_INSECURE_KEY, "yes");
    assertRejectedNamingKey(TraceServerConfig.SECURITY_ALLOW_INSECURE_KEY,
      () -> TraceServerConfig.allowInsecure(conf));
    conf.set(TraceServerConfig.SECURITY_REQUIRE_SECURE_LISTENERS_KEY, "yes");
    assertRejectedNamingKey(TraceServerConfig.SECURITY_REQUIRE_SECURE_LISTENERS_KEY,
      () -> TraceServerConfig.requireSecureListeners(conf));
    conf.set(TraceServerConfig.ATTRIBUTES_DROP_KEY, "[");
    assertRejectedNamingKey(TraceServerConfig.ATTRIBUTES_DROP_KEY,
      () -> TraceServerConfig.attributeDropPatterns(conf));
    conf.set(TraceServerConfig.ATTRIBUTES_REDACT_KEY, "(");
    assertRejectedNamingKey(TraceServerConfig.ATTRIBUTES_REDACT_KEY,
      () -> TraceServerConfig.attributeRedactPatterns(conf));
    conf.set(TraceServerConfig.INGEST_ALLOWED_SUBJECTS_KEY, "CN=a\n*");
    assertRejectedNamingKey(TraceServerConfig.INGEST_ALLOWED_SUBJECTS_KEY,
      () -> TraceServerConfig.allowedSubjects(conf));
  }

  @Test
  public void testNumbers() throws Exception {
    String key = TraceServerConfig.QUEUE_CAPACITY_KEY;
    assertEquals(5, TraceServerConfig.positiveInt(conf, key, 5));
    conf.set(key, "");
    assertEquals(5, TraceServerConfig.positiveInt(conf, key, 5));
    conf.set(key, " 12 ");
    assertEquals(12, TraceServerConfig.positiveInt(conf, key, 5));
    assertEquals(12L, TraceServerConfig.positiveLong(conf, key, 5L));
    conf.set(key, String.valueOf(Long.MAX_VALUE));
    assertEquals(Long.MAX_VALUE, TraceServerConfig.positiveLong(conf, key, 5L));
    for (String bad : new String[] { "0", "-1", "x", "1.5",
      String.valueOf(Integer.MAX_VALUE + 1L) }) {
      conf.set(key, bad);
      assertRejectedNamingKey(key, () -> TraceServerConfig.positiveInt(conf, key, 5));
    }
    conf.set(key, "99999999999999999999");
    assertRejectedNamingKey(key, () -> TraceServerConfig.positiveLong(conf, key, 5L));
    String port = TraceServerConfig.HTTP_PORT_KEY;
    conf.set(port, "65535");
    assertEquals(65535, TraceServerConfig.port(conf, port, 1));
    conf.set(port, "0");
    assertEquals(0, TraceServerConfig.port(conf, port, 1));
    conf.set(port, " ");
    assertEquals(1, TraceServerConfig.port(conf, port, 1));
    for (String bad : new String[] { "65536", "-1", "x", "99999999999" }) {
      conf.set(port, bad);
      assertRejectedNamingKey(port, () -> TraceServerConfig.port(conf, port, 1));
    }
  }

  @Test
  public void testSecureCluster() {
    assertFalse(TraceServerConfig.isSecureCluster(conf));
    conf.set("hbase.security.authentication", "simple");
    assertFalse(TraceServerConfig.isSecureCluster(conf));
    conf.set("hbase.security.authentication", "Kerberos");
    assertTrue(TraceServerConfig.isSecureCluster(conf));
  }

  @Test
  public void testIngestMaxConnections() throws Exception {
    String key = TraceServerConfig.INGEST_MAX_CONNECTIONS_KEY;
    assertEquals(TraceServerConfig.DEFAULT_INGEST_MAX_CONNECTIONS,
      TraceServerConfig.ingestMaxConnections(conf));
    // A host with a raised descriptor limit can use a large value.
    conf.setInt(key, 65536);
    assertEquals(65536, TraceServerConfig.ingestMaxConnections(conf));
    conf.setInt(key, Integer.MAX_VALUE);
    assertEquals(Integer.MAX_VALUE, TraceServerConfig.ingestMaxConnections(conf));
    for (String bad : new String[] { "0", "-1", "x" }) {
      conf.set(key, bad);
      assertRejectedNamingKey(key, () -> TraceServerConfig.ingestMaxConnections(conf));
    }
  }

  @Test
  public void testQueueMaxBytes() throws Exception {
    String key = TraceServerConfig.QUEUE_MAX_BYTES_KEY;
    long expected =
      Math.min(TraceServerConfig.MAX_DEFAULT_QUEUE_MAX_BYTES, Runtime.getRuntime().maxMemory() / 4);
    assertEquals(expected, TraceServerConfig.defaultQueueMaxBytes());
    assertEquals(expected, TraceServerConfig.queueMaxBytes(conf));
    conf.setLong(key, 1L << 33);
    assertEquals(1L << 33, TraceServerConfig.queueMaxBytes(conf));
    for (String bad : new String[] { "0", "-5", "x" }) {
      conf.set(key, bad);
      assertRejectedNamingKey(key, () -> TraceServerConfig.queueMaxBytes(conf));
    }
  }

  @Test
  public void testServerId() throws Exception {
    String key = TraceServerConfig.SERVER_ID_KEY;
    String host = InetAddress.getLocalHost().getCanonicalHostName();
    assertEquals(host + ":" + TraceServerConfig.DEFAULT_INGEST_PORT,
      TraceServerConfig.serverId(conf));
    conf.setInt(TraceServerConfig.INGEST_PORT_KEY, 14318);
    assertEquals(host + ":14318", TraceServerConfig.serverId(conf));
    conf.set(key, "  trace-a  ");
    assertEquals("trace-a", TraceServerConfig.serverId(conf));
    conf.set(key, " ");
    assertEquals(host + ":14318", TraceServerConfig.serverId(conf));
    StringBuilder longest = new StringBuilder();
    for (int i = 0; i < TraceServerConfig.MAX_SERVER_ID_LENGTH; i++) {
      longest.append('a');
    }
    conf.set(key, longest.toString());
    assertEquals(longest.toString(), TraceServerConfig.serverId(conf));
    conf.set(key, longest + "a");
    assertRejectedNamingKey(key, () -> TraceServerConfig.serverId(conf));
    conf.set(key, "a" + (char) 0 + "b");
    assertRejectedNamingKey(key, () -> TraceServerConfig.serverId(conf));
    conf.set(key, "a\tb");
    assertRejectedNamingKey(key, () -> TraceServerConfig.serverId(conf));
    assertRejectedNamingKey(key, () -> TraceServerConfig.checkServerId(""));
  }

  @Test
  public void testServerIdNeededWithPortZero() throws Exception {
    conf.setInt(TraceServerConfig.INGEST_PORT_KEY, 0);
    assertRejectedNamingKey(TraceServerConfig.INGEST_PORT_KEY,
      () -> TraceServerConfig.serverId(conf));
    assertRejectedNamingKey(TraceServerConfig.SERVER_ID_KEY,
      () -> TraceServerConfig.serverId(conf));
    conf.set(TraceServerConfig.SERVER_ID_KEY, "trace-b");
    assertEquals("trace-b", TraceServerConfig.serverId(conf));
  }

  @Test
  public void testStrictBoolean() throws Exception {
    String key = TraceServerConfig.HTTP_SSL_ENABLED_KEY;
    assertFalse(TraceServerConfig.strictBoolean(conf, key, false));
    assertTrue(TraceServerConfig.strictBoolean(conf, key, true));
    conf.set(key, " ");
    assertTrue(TraceServerConfig.strictBoolean(conf, key, true));
    conf.set(key, "True");
    assertTrue(TraceServerConfig.strictBoolean(conf, key, false));
    conf.set(key, "FALSE");
    assertFalse(TraceServerConfig.strictBoolean(conf, key, true));
    conf.set(key, "tru");
    assertRejectedNamingKey(key, () -> TraceServerConfig.strictBoolean(conf, key, false));
  }

  @Test
  public void testEmptyStringValuesUseDefaults() {
    conf.set(TraceServerConfig.JDBC_URL_KEY, " ");
    conf.set(TraceServerConfig.INSECURE_USER_KEY, "");
    conf.set(TraceServerConfig.HTTP_BIND_ADDRESS_KEY, " ");
    conf.set(TraceServerConfig.VIEWER_SCOPE_KEY, "");
    assertEquals(TraceServerConfig.DEFAULT_JDBC_URL, TraceServerConfig.jdbcUrl(conf));
    assertEquals(TraceServerConfig.DEFAULT_INSECURE_USER, TraceServerConfig.insecureUser(conf));
    assertEquals(TraceServerConfig.LOOPBACK_ADDRESS,
      TraceServerConfig.bindAddress(conf, TraceServerConfig.HTTP_BIND_ADDRESS_KEY, false));
    assertEquals(ViewerScope.OWN, TraceServerConfig.viewerScope(conf));
  }

  @Test
  public void testTlsStoresWithoutConfiguration() throws Exception {
    conf.set(TraceServerConfig.HTTP_SSL_PREFIX + "keystore.location", " ");
    TlsStores stores = TlsStores.fromConfiguration(conf, TraceServerConfig.HTTP_SSL_PREFIX);
    assertFalse(stores.hasKeyStore());
    assertFalse(stores.hasTrustStore());
    assertNull(stores.getKeyStoreLocation());
    assertNull(stores.getKeyStorePassword());
    assertNull(stores.getKeyPassword());
    assertNull(stores.getTrustStorePassword());
    assertEquals(TlsStores.DEFAULT_STORE_TYPE, stores.getKeyStoreType());
    assertEquals(TlsStores.DEFAULT_STORE_TYPE, stores.getTrustStoreType());
  }

  @Test
  public void testTlsStoresHidePasswords() throws Exception {
    String prefix = TraceServerConfig.HTTP_SSL_PREFIX;
    conf.set(prefix + "keystore.location", "/etc/ks.p12");
    conf.set(prefix + "keystore.type", "pkcs12");
    conf.set(prefix + "keystore.password", "sekrit-one");
    conf.set(prefix + "truststore.password", "sekrit-two");
    TlsStores stores = TlsStores.fromConfiguration(conf, prefix);
    assertEquals("pkcs12", stores.getKeyStoreType());
    assertEquals("sekrit-one", stores.getKeyStorePassword());
    String text = stores.toString();
    assertTrue(text, text.contains("/etc/ks.p12"));
    assertFalse(text, text.contains("sekrit"));
  }
}
