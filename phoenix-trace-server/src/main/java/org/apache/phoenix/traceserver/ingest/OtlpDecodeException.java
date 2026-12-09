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

import java.io.IOException;

/**
 * The server cannot accept a request body. The listener sends 400 Bad Request. The message is a
 * fixed text and never holds client data, so the listener can send it to the client.
 */
public final class OtlpDecodeException extends IOException {

  private static final long serialVersionUID = 1L;

  /** The cause of the rejection. */
  public enum Reason {
    /** The body is not a valid OTLP export request. */
    MALFORMED("The request body is not a valid OTLP protobuf export request"),
    /** The request has more spans than the limit. */
    TOO_MANY_SPANS("The request has more spans than the server accepts in one request");

    private final String message;

    Reason(String message) {
      this.message = message;
    }
  }

  private final Reason reason;

  OtlpDecodeException(Reason reason) {
    super(reason.message);
    this.reason = reason;
  }

  OtlpDecodeException(Reason reason, Throwable cause) {
    super(reason.message, cause);
    this.reason = reason;
  }

  /** Returns the cause of the rejection. */
  public Reason getReason() {
    return reason;
  }
}
