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
import java.io.UncheckedIOException;

import org.apache.phoenix.thirdparty.com.google.protobuf.CodedOutputStream;
import org.apache.phoenix.thirdparty.com.google.protobuf.WireFormat;

/**
 * Encodes the protobuf response bodies of the ingest listener. A success has an
 * ExportTraceServiceResponse body. An error has a google.rpc.Status body, as the OTLP/HTTP
 * specification requires. The messages are fixed texts or server counts, never client data.
 */
public final class OtlpResponses {

  /** The gRPC status codes that the listener uses in a google.rpc.Status body. */
  static final int GRPC_INVALID_ARGUMENT = 3;
  static final int GRPC_NOT_FOUND = 5;
  static final int GRPC_PERMISSION_DENIED = 7;
  static final int GRPC_RESOURCE_EXHAUSTED = 8;
  static final int GRPC_UNIMPLEMENTED = 12;
  static final int GRPC_INTERNAL = 13;
  static final int GRPC_UNAVAILABLE = 14;
  static final int GRPC_UNAUTHENTICATED = 16;

  // ExportTraceServiceResponse.partial_success
  private static final int RESPONSE_PARTIAL_SUCCESS = 1;
  // ExportTracePartialSuccess.rejected_spans and error_message
  private static final int PARTIAL_REJECTED_SPANS = 1;
  private static final int PARTIAL_ERROR_MESSAGE = 2;
  // google.rpc.Status.code and message
  private static final int STATUS_CODE = 1;
  private static final int STATUS_MESSAGE = 2;

  private static final byte[] EMPTY = new byte[0];

  private OtlpResponses() {
  }

  /**
   * Encodes an ExportTraceServiceResponse. With no rejected spans and no message, the body is
   * empty, which is a full success.
   * @param rejectedSpans the number of spans that the server did not accept
   * @param errorMessage  the reason, or null
   */
  public static byte[] exportResponse(long rejectedSpans, String errorMessage) {
    boolean hasMessage = errorMessage != null && !errorMessage.isEmpty();
    if (rejectedSpans == 0 && !hasMessage) {
      return EMPTY;
    }
    int partialSize = 0;
    if (rejectedSpans != 0) {
      partialSize += CodedOutputStream.computeInt64Size(PARTIAL_REJECTED_SPANS, rejectedSpans);
    }
    if (hasMessage) {
      partialSize += CodedOutputStream.computeStringSize(PARTIAL_ERROR_MESSAGE, errorMessage);
    }
    int size = CodedOutputStream.computeTagSize(RESPONSE_PARTIAL_SUCCESS)
      + CodedOutputStream.computeUInt32SizeNoTag(partialSize) + partialSize;
    byte[] bytes = new byte[size];
    CodedOutputStream out = CodedOutputStream.newInstance(bytes);
    try {
      out.writeTag(RESPONSE_PARTIAL_SUCCESS, WireFormat.WIRETYPE_LENGTH_DELIMITED);
      out.writeUInt32NoTag(partialSize);
      if (rejectedSpans != 0) {
        out.writeInt64(PARTIAL_REJECTED_SPANS, rejectedSpans);
      }
      if (hasMessage) {
        out.writeString(PARTIAL_ERROR_MESSAGE, errorMessage);
      }
      out.checkNoSpaceLeft();
    } catch (IOException e) {
      // The array has the exact size, so a write cannot fail.
      throw new UncheckedIOException(e);
    }
    return bytes;
  }

  /**
   * Encodes a google.rpc.Status for an error response.
   * @param httpStatus the HTTP status of the response. It selects the gRPC code.
   * @param message    a fixed message
   */
  public static byte[] status(int httpStatus, String message) {
    int code = grpcCode(httpStatus);
    int size = CodedOutputStream.computeInt32Size(STATUS_CODE, code)
      + CodedOutputStream.computeStringSize(STATUS_MESSAGE, message);
    byte[] bytes = new byte[size];
    CodedOutputStream out = CodedOutputStream.newInstance(bytes);
    try {
      out.writeInt32(STATUS_CODE, code);
      out.writeString(STATUS_MESSAGE, message);
      out.checkNoSpaceLeft();
    } catch (IOException e) {
      // The array has the exact size, so a write cannot fail.
      throw new UncheckedIOException(e);
    }
    return bytes;
  }

  /** Returns the gRPC status code for an HTTP status, as in the gRPC HTTP mapping. */
  static int grpcCode(int httpStatus) {
    switch (httpStatus) {
      case 400:
        return GRPC_INVALID_ARGUMENT;
      case 401:
        return GRPC_UNAUTHENTICATED;
      case 403:
        return GRPC_PERMISSION_DENIED;
      case 404:
        return GRPC_NOT_FOUND;
      case 405:
      case 415:
        return GRPC_UNIMPLEMENTED;
      case 413:
      case 429:
        return GRPC_RESOURCE_EXHAUSTED;
      case 503:
        return GRPC_UNAVAILABLE;
      default:
        return GRPC_INTERNAL;
    }
  }
}
