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
package org.apache.phoenix.traceserver.store;

import org.apache.phoenix.traceserver.model.AttributeKeys;
import org.apache.phoenix.traceserver.model.SpanRecord;
import org.bson.BsonDocument;
import org.bson.BsonInt64;
import org.bson.BsonString;
import org.bson.RawBsonDocument;
import org.bson.codecs.BsonDocumentCodec;

/** Builds spans for the store tests. */
final class TestSpans {

  private TestSpans() {
  }

  /** Returns a valid trace id with the given number in its last bytes. */
  static byte[] traceId(int n) {
    byte[] id = new byte[16];
    id[0] = 1;
    id[12] = (byte) (n >>> 24);
    id[13] = (byte) (n >>> 16);
    id[14] = (byte) (n >>> 8);
    id[15] = (byte) n;
    return id;
  }

  /** Returns a valid span id with the given number in its last bytes. */
  static byte[] spanId(int n) {
    byte[] id = new byte[8];
    id[0] = 2;
    id[6] = (byte) (n >>> 8);
    id[7] = (byte) n;
    return id;
  }

  static SpanRecord root(int trace, String service, String name, long startNs) {
    return span(trace, 1, 0, service, name, startNs, 1000, false);
  }

  /** Returns a root span with the user, tenant and session attributes. */
  static SpanRecord rootWithIdentity(int trace, String service, String name, long startNs,
    String user, String tenant, long session) {
    BsonDocument attrs = new BsonDocument(AttributeKeys.PHOENIX_USER, new BsonString(user))
      .append(AttributeKeys.TENANT_ID, new BsonString(tenant))
      .append(AttributeKeys.TRACE_SESSION_ID, new BsonInt64(session));
    return SpanRecord.newBuilder().setTraceId(traceId(trace)).setSpanId(spanId(1))
      .setService(service).setName(name).setStartNs(startNs).setEndNs(startNs + 1000)
      .setAttributes(new RawBsonDocument(attrs, new BsonDocumentCodec()))
      .setIngestPrincipal("token:test").build();
  }

  static SpanRecord child(int trace, int span, String service, String name, long startNs) {
    return span(trace, span, 1, service, name, startNs, 1000, false);
  }

  static SpanRecord span(int trace, int span, int parent, String service, String name, long startNs,
    long durationNs, boolean error) {
    SpanRecord.Builder b = SpanRecord.newBuilder().setTraceId(traceId(trace))
      .setSpanId(spanId(span)).setService(service).setName(name).setStartNs(startNs)
      .setEndNs(startNs + durationNs).setIngestPrincipal("token:test");
    if (parent > 0) {
      b.setParentSpanId(spanId(parent));
    }
    if (error) {
      b.setStatus(SpanRecord.STATUS_ERROR, "failed");
    }
    return b.build();
  }

  /** Returns a span with an attribute document of about the given size in bytes. */
  static SpanRecord large(int trace, int span, long startNs, int bytes) {
    StringBuilder sb = new StringBuilder(bytes);
    for (int i = 0; i < bytes; i++) {
      sb.append('x');
    }
    BsonDocument doc = new BsonDocument("k", new BsonString(sb.toString()));
    RawBsonDocument raw = new RawBsonDocument(doc, new BsonDocumentCodec());
    return SpanRecord.newBuilder().setTraceId(traceId(trace)).setSpanId(spanId(span))
      .setParentSpanId(spanId(1)).setService("svc").setName("op").setStartNs(startNs)
      .setEndNs(startNs + 1).setAttributes(raw).build();
  }
}
