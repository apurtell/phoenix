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

import java.io.IOException;
import org.junit.Test;

import org.apache.phoenix.thirdparty.com.google.protobuf.CodedInputStream;

public class OtlpResponsesTest {

  /** The decoded fields of a response body. */
  private static final class Fields {
    private long code;
    private long rejected;
    private String message;
    private boolean partialSuccess;
  }

  private static Fields decodeExportResponse(byte[] body) throws IOException {
    Fields fields = new Fields();
    CodedInputStream in = CodedInputStream.newInstance(body);
    for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
      assertEquals((1 << 3) | 2, tag);
      fields.partialSuccess = true;
      int old = in.pushLimit(in.readRawVarint32());
      for (int t = in.readTag(); t != 0; t = in.readTag()) {
        if (t == ((1 << 3) | 0)) {
          fields.rejected = in.readInt64();
        } else {
          assertEquals((2 << 3) | 2, t);
          fields.message = in.readString();
        }
      }
      in.popLimit(old);
    }
    return fields;
  }

  private static Fields decodeStatus(byte[] body) throws IOException {
    Fields fields = new Fields();
    CodedInputStream in = CodedInputStream.newInstance(body);
    for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
      if (tag == ((1 << 3) | 0)) {
        fields.code = in.readInt32();
      } else {
        assertEquals((2 << 3) | 2, tag);
        fields.message = in.readString();
      }
    }
    return fields;
  }

  @Test
  public void testFullSuccessIsEmpty() {
    assertEquals(0, OtlpResponses.exportResponse(0, null).length);
    assertEquals(0, OtlpResponses.exportResponse(0, "").length);
  }

  @Test
  public void testPartialSuccess() throws IOException {
    Fields both = decodeExportResponse(OtlpResponses.exportResponse(12, "some spans"));
    assertEquals(true, both.partialSuccess);
    assertEquals(12, both.rejected);
    assertEquals("some spans", both.message);

    Fields count = decodeExportResponse(OtlpResponses.exportResponse(300, null));
    assertEquals(300, count.rejected);
    assertEquals(null, count.message);

    Fields message = decodeExportResponse(OtlpResponses.exportResponse(0, "note"));
    assertEquals(0, message.rejected);
    assertEquals("note", message.message);
  }

  @Test
  public void testStatus() throws IOException {
    Fields status = decodeStatus(OtlpResponses.status(429, "slow down"));
    assertEquals(OtlpResponses.GRPC_RESOURCE_EXHAUSTED, status.code);
    assertEquals("slow down", status.message);
  }

  @Test
  public void testGrpcCodes() {
    assertEquals(OtlpResponses.GRPC_INVALID_ARGUMENT, OtlpResponses.grpcCode(400));
    assertEquals(OtlpResponses.GRPC_UNAUTHENTICATED, OtlpResponses.grpcCode(401));
    assertEquals(OtlpResponses.GRPC_PERMISSION_DENIED, OtlpResponses.grpcCode(403));
    assertEquals(OtlpResponses.GRPC_NOT_FOUND, OtlpResponses.grpcCode(404));
    assertEquals(OtlpResponses.GRPC_UNIMPLEMENTED, OtlpResponses.grpcCode(405));
    assertEquals(OtlpResponses.GRPC_UNIMPLEMENTED, OtlpResponses.grpcCode(415));
    assertEquals(OtlpResponses.GRPC_RESOURCE_EXHAUSTED, OtlpResponses.grpcCode(413));
    assertEquals(OtlpResponses.GRPC_RESOURCE_EXHAUSTED, OtlpResponses.grpcCode(429));
    assertEquals(OtlpResponses.GRPC_UNAVAILABLE, OtlpResponses.grpcCode(503));
    assertEquals(OtlpResponses.GRPC_INTERNAL, OtlpResponses.grpcCode(500));
  }
}
