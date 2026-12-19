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
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import org.apache.hadoop.conf.Configuration;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class TlsTestCertsTest {

  private static final String SERVER_DN = "CN=localhost,O=Apache Phoenix";
  private static final String CLIENT_DN = "CN=rs1.example.com,OU=hbase,O=Apache Phoenix";

  @Rule
  public TemporaryFolder folder = new TemporaryFolder();

  /** Runs one TLS handshake and returns the subject of the client certificate, or null. */
  private static String handshake(TlsTestCerts certs, boolean clientKey) throws Exception {
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try (SSLServerSocket server = (SSLServerSocket) certs.serverContext().getServerSocketFactory()
      .createServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      server.setNeedClientAuth(true);
      server.setSoTimeout(30000);
      Future<String> peer = pool.submit(() -> {
        try (SSLSocket s = (SSLSocket) server.accept()) {
          s.setSoTimeout(30000);
          InputStream in = s.getInputStream();
          int b = in.read();
          s.getOutputStream().write(b);
          s.getOutputStream().flush();
          return s.getSession().getPeerPrincipal().getName();
        }
      });
      try (SSLSocket client =
        (SSLSocket) (clientKey ? certs.clientContext() : certs.clientContextWithoutKey())
          .getSocketFactory()
          .createSocket(InetAddress.getLoopbackAddress(), server.getLocalPort())) {
        client.setSoTimeout(30000);
        OutputStream out = client.getOutputStream();
        out.write(42);
        out.flush();
        int echoed = client.getInputStream().read();
        if (clientKey) {
          assertEquals(42, echoed);
        }
      }
      return peer.get(30, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  public void testMutualTlsHandshake() throws Exception {
    TlsTestCerts certs = TlsTestCerts.create(folder.getRoot(), SERVER_DN, CLIENT_DN);
    assertEquals(CLIENT_DN, handshake(certs, true));
    assertEquals(SERVER_DN, certs.getServerCertificate().getSubjectX500Principal().getName());
    assertEquals(CLIENT_DN, certs.getClientCertificate().getSubjectX500Principal().getName());
  }

  @Test
  public void testServerRefusesClientWithoutCertificate() throws Exception {
    TlsTestCerts certs = TlsTestCerts.create(folder.getRoot(), SERVER_DN, CLIENT_DN);
    try {
      handshake(certs, false);
      fail("The server must refuse a client without a certificate");
    } catch (IOException | ExecutionException e) {
      // Expected. The side that sees the failure first depends on timing.
    }
  }

  @Test
  public void testConfigureServerFeedsTlsStores() throws Exception {
    TlsTestCerts certs = TlsTestCerts.create(folder.getRoot(), SERVER_DN, CLIENT_DN);
    Configuration conf = new Configuration(false);
    certs.configureServer(conf, TraceServerConfig.INGEST_SSL_PREFIX);
    TraceServerConfig.TlsStores stores =
      TraceServerConfig.TlsStores.fromConfiguration(conf, TraceServerConfig.INGEST_SSL_PREFIX);
    assertTrue(stores.hasKeyStore());
    assertTrue(stores.hasTrustStore());
    assertEquals(certs.getServerKeyStore().getPath(), stores.getKeyStoreLocation());
    assertEquals(certs.getServerTrustStore().getPath(), stores.getTrustStoreLocation());
    assertEquals(TlsTestCerts.PASSWORD, stores.getKeyStorePassword());
    assertEquals(TlsTestCerts.PASSWORD, stores.getKeyPassword());
    assertEquals(TlsTestCerts.PASSWORD, stores.getTrustStorePassword());
    assertEquals(TlsTestCerts.STORE_TYPE, stores.getKeyStoreType());
    assertEquals(TlsTestCerts.STORE_TYPE, stores.getTrustStoreType());
    assertTrue(certs.getClientKeyStore().isFile());
    assertTrue(certs.getClientTrustStore().isFile());
  }
}
