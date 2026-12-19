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

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.security.ssl.KeyStoreTestUtil;

/**
 * Self-signed certificates and key stores for TLS tests. The server and the client each have a key
 * store with their own key and a trust store with the certificate of the other side. Thus the
 * stores support mutual TLS.
 */
public final class TlsTestCerts {

  /** Password of all stores and keys. */
  public static final String PASSWORD = "test-password";

  /** Store type of all stores. */
  public static final String STORE_TYPE = "jks";

  private static final String KEY_ALGORITHM = "RSA";
  private static final String SIGNATURE_ALGORITHM = "SHA256withRSA";
  private static final int VALID_DAYS = 30;

  private final File serverKeyStore;
  private final File serverTrustStore;
  private final File clientKeyStore;
  private final File clientTrustStore;
  private final X509Certificate serverCertificate;
  private final X509Certificate clientCertificate;

  private TlsTestCerts(File dir, String serverDn, String clientDn) throws Exception {
    KeyPair serverKeys = KeyStoreTestUtil.generateKeyPair(KEY_ALGORITHM);
    KeyPair clientKeys = KeyStoreTestUtil.generateKeyPair(KEY_ALGORITHM);
    serverCertificate =
      KeyStoreTestUtil.generateCertificate(serverDn, serverKeys, VALID_DAYS, SIGNATURE_ALGORITHM);
    clientCertificate =
      KeyStoreTestUtil.generateCertificate(clientDn, clientKeys, VALID_DAYS, SIGNATURE_ALGORITHM);
    serverKeyStore = new File(dir, "server-keystore.jks");
    serverTrustStore = new File(dir, "server-truststore.jks");
    clientKeyStore = new File(dir, "client-keystore.jks");
    clientTrustStore = new File(dir, "client-truststore.jks");
    KeyStoreTestUtil.createKeyStore(serverKeyStore.getPath(), PASSWORD, "server",
      serverKeys.getPrivate(), serverCertificate);
    KeyStoreTestUtil.createKeyStore(clientKeyStore.getPath(), PASSWORD, "client",
      clientKeys.getPrivate(), clientCertificate);
    KeyStoreTestUtil.createTrustStore(serverTrustStore.getPath(), PASSWORD, "client",
      clientCertificate);
    KeyStoreTestUtil.createTrustStore(clientTrustStore.getPath(), PASSWORD, "server",
      serverCertificate);
  }

  /**
   * Makes the certificates and writes the stores into a directory.
   * @param serverDn the subject of the server certificate, for example CN=localhost
   * @param clientDn the subject of the client certificate
   */
  public static TlsTestCerts create(File dir, String serverDn, String clientDn) throws Exception {
    return new TlsTestCerts(dir, serverDn, clientDn);
  }

  public File getServerKeyStore() {
    return serverKeyStore;
  }

  public File getServerTrustStore() {
    return serverTrustStore;
  }

  public File getClientKeyStore() {
    return clientKeyStore;
  }

  public File getClientTrustStore() {
    return clientTrustStore;
  }

  public X509Certificate getServerCertificate() {
    return serverCertificate;
  }

  public X509Certificate getClientCertificate() {
    return clientCertificate;
  }

  /** Sets the server stores in a configuration, below a listener prefix. */
  public void configureServer(Configuration conf, String prefix) {
    conf.set(prefix + "keystore.location", serverKeyStore.getPath());
    conf.set(prefix + "keystore.password", PASSWORD);
    conf.set(prefix + "keystore.keypassword", PASSWORD);
    conf.set(prefix + "keystore.type", STORE_TYPE);
    conf.set(prefix + "truststore.location", serverTrustStore.getPath());
    conf.set(prefix + "truststore.password", PASSWORD);
    conf.set(prefix + "truststore.type", STORE_TYPE);
  }

  /** Returns a TLS context with the server key and the trust in the client certificate. */
  public SSLContext serverContext() throws Exception {
    return context(serverKeyStore, serverTrustStore);
  }

  /** Returns a TLS context with the client key and the trust in the server certificate. */
  public SSLContext clientContext() throws Exception {
    return context(clientKeyStore, clientTrustStore);
  }

  /** Returns a TLS context with the trust in the server certificate and no client key. */
  public SSLContext clientContextWithoutKey() throws Exception {
    return context(null, clientTrustStore);
  }

  private static SSLContext context(File keyStore, File trustStore) throws Exception {
    KeyManagerFactory kmf = null;
    if (keyStore != null) {
      kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
      kmf.init(load(keyStore), PASSWORD.toCharArray());
    }
    TrustManagerFactory tmf =
      TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    tmf.init(load(trustStore));
    SSLContext ctx = SSLContext.getInstance("TLS");
    ctx.init(kmf == null ? null : kmf.getKeyManagers(), tmf.getTrustManagers(), null);
    return ctx;
  }

  private static KeyStore load(File file) throws Exception {
    KeyStore ks = KeyStore.getInstance(STORE_TYPE);
    try (InputStream in = new FileInputStream(file)) {
      ks.load(in, PASSWORD.toCharArray());
    }
    return ks;
  }
}
