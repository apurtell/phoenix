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

import org.apache.hbase.thirdparty.org.eclipse.jetty.util.ssl.SslContextFactory;

/**
 * The TLS policy of both listeners. The listeners allow only TLS 1.2 and TLS 1.3, and they refuse
 * weak cipher suites and renegotiation. One policy for both listeners keeps their TLS posture the
 * same.
 */
public final class TlsPolicy {

  /** The TLS protocols that a listener allows. */
  private static final String[] PROTOCOLS = { "TLSv1.3", "TLSv1.2" };

  /** The protocols that a listener never allows, also if a JDK enables them. */
  private static final String[] EXCLUDED_PROTOCOLS =
    { "SSL", "SSLv2", "SSLv2Hello", "SSLv3", "TLSv1", "TLSv1.1" };

  /**
   * Weak cipher suites, as regular expressions. They add to the default exclusions of Jetty, which
   * already remove NULL, anonymous, export, MD5, SHA1 and RSA key exchange suites.
   */
  private static final String[] EXCLUDED_CIPHER_SUITES =
    { "^.*_RC4_.*$", "^.*_DES_.*$", "^.*_3DES_.*$", "^.*_DES40_.*$", "^.*_EXPORT.*$", "^.*_CBC_.*$",
      "^.*_NULL_.*$", "^.*_anon_.*$" };

  private TlsPolicy() {
  }

  /** Applies the policy to a TLS factory. Call it before the factory starts. */
  public static void apply(SslContextFactory.Server factory) {
    factory.setIncludeProtocols(PROTOCOLS);
    factory.addExcludeProtocols(EXCLUDED_PROTOCOLS);
    factory.addExcludeCipherSuites(EXCLUDED_CIPHER_SUITES);
    factory.setRenegotiationAllowed(false);
  }
}
