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
package org.apache.phoenix.traceserver.api;

import java.util.Objects;
import org.apache.phoenix.traceserver.TraceServerConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The security audit log of the UI listener. It records authentication failures, authorization
 * denials, query API reads and deletions. Each record names the user, the request path and the
 * target id. A record never holds a span attribute value or a query parameter value.
 * <p>
 * The log cleans every text value: it keeps printable ASCII, replaces other characters with a
 * question mark, and limits the length. A request thus cannot forge a log line.
 */
public final class AuditLog {

  /** The maximum length of one text value in an audit record. */
  static final int MAX_VALUE_LENGTH = 256;

  /** The request attribute that marks a request whose denial is already in the audit log. */
  public static final String AUDITED_ATTRIBUTE = AuditLog.class.getName() + ".audited";

  private static final Logger AUDIT = LoggerFactory.getLogger(TraceServerConfig.AUDIT_LOGGER_NAME);

  private final Logger logger;

  /** Makes an audit log that writes to the audit logger category. */
  public AuditLog() {
    this(AUDIT);
  }

  AuditLog(Logger logger) {
    this.logger = Objects.requireNonNull(logger, "logger");
  }

  /** Records a successful read of the query API. */
  public void read(String user, String path) {
    logger.info("UI read: user={} path={}", clean(user), clean(path));
  }

  /** Records a request that the server refused after authentication, or for a missing user. */
  public void denied(String user, int status, String path, String reason) {
    logger.warn("UI denied: user={} status={} path={} reason={}", clean(user), status, clean(path),
      clean(reason));
  }

  /** Records a failed authentication. */
  public void authenticationFailed(int status, String path, String remoteAddress) {
    logger.warn("UI authentication failed: status={} path={} remote={}", status, clean(path),
      clean(remoteAddress));
  }

  /** Records a deletion by an administrator. */
  public void deleted(String user, String kind, String target, long traces, long spans) {
    logger.info("UI delete: user={} {}={} traces={} spans={}", clean(user), clean(kind),
      clean(target), traces, spans);
  }

  /**
   * Records a deletion that failed. The counts show the rows that the deletion removed before the
   * failure.
   */
  public void deleteFailed(String user, String kind, String target, long traces, long spans) {
    logger.warn("UI delete failed: user={} {}={} traces={} spans={}", clean(user), clean(kind),
      clean(target), traces, spans);
  }

  /** Returns the text with only printable ASCII and at most {@link #MAX_VALUE_LENGTH} chars. */
  static String clean(String value) {
    if (value == null) {
      return "-";
    }
    int n = Math.min(value.length(), MAX_VALUE_LENGTH);
    StringBuilder sb = new StringBuilder(n + 3);
    for (int i = 0; i < n; i++) {
      char c = value.charAt(i);
      sb.append(c >= 0x20 && c < 0x7f ? c : '?');
    }
    if (value.length() > MAX_VALUE_LENGTH) {
      sb.append("...");
    }
    return sb.toString();
  }
}
