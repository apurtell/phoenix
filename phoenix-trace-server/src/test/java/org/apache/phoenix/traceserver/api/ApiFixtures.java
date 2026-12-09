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

import java.util.function.Supplier;
import javax.servlet.http.HttpServlet;
import org.apache.hadoop.conf.Configuration;
import org.apache.phoenix.traceserver.TraceServerConfig;
import org.apache.phoenix.traceserver.model.Clock;
import org.apache.phoenix.traceserver.model.ServerStats;
import org.apache.phoenix.traceserver.model.SpanRecord;
import org.apache.phoenix.traceserver.model.SpanSink;
import org.bson.BsonDocument;
import org.bson.BsonString;
import org.bson.RawBsonDocument;
import org.bson.codecs.BsonDocumentCodec;
import org.slf4j.Logger;

/** Test data and test factories of the query API. */
public final class ApiFixtures {

  private ApiFixtures() {
  }

  /** Returns a 16 byte trace id from a seed. */
  public static byte[] traceId(int seed) {
    byte[] id = new byte[16];
    id[0] = 0x11;
    id[15] = (byte) seed;
    id[14] = (byte) (seed >> 8);
    return id;
  }

  /** Returns an 8 byte span id from a seed. */
  public static byte[] spanId(int seed) {
    byte[] id = new byte[8];
    id[0] = 0x22;
    id[7] = (byte) seed;
    id[6] = (byte) (seed >> 8);
    return id;
  }

  /** Returns a span. A parent seed of zero makes a root span. */
  public static SpanRecord span(int trace, int span, int parent, String service, String name,
    long startNs, long endNs, boolean error) {
    SpanRecord.Builder b =
      SpanRecord.newBuilder().setTraceId(traceId(trace)).setSpanId(spanId(span))
        .setParentSpanId(parent == 0 ? null : spanId(parent)).setService(service).setName(name)
        .setStartNs(startNs).setEndNs(endNs).setKind(SpanRecord.KIND_INTERNAL);
    if (error) {
      b.setStatus(SpanRecord.STATUS_ERROR, "failed");
    }
    return b.build();
  }

  /** Returns a span with a string attribute. */
  public static SpanRecord span(int trace, int span, int parent, String service, String name,
    long startNs, long endNs, String key, String value) {
    return SpanRecord.newBuilder().setTraceId(traceId(trace)).setSpanId(spanId(span))
      .setParentSpanId(parent == 0 ? null : spanId(parent)).setService(service).setName(name)
      .setStartNs(startNs).setEndNs(endNs).setAttributes(document(key, value)).build();
  }

  /** Returns a raw document with one string field. */
  public static RawBsonDocument document(String key, String value) {
    return new RawBsonDocument(new BsonDocument(key, new BsonString(value)),
      new BsonDocumentCodec());
  }

  /**
   * Returns an API servlet on a test store. The supplier gives a store for each request.
   */
  public static HttpServlet servlet(Configuration conf, Clock clock, ServerStats stats,
    SpanSink sink, Supplier<FakeTraceStore> stores) {
    return new ApiServlet(conf, clock, stats, sink, stores::get, new AuditLog());
  }

  /**
   * Returns an API servlet on the trace tables of a cluster. Its second deletion of a deleted trace
   * waits for the given delay and not for the production delay, so a test can see it.
   */
  public static HttpServlet servlet(Configuration conf, Clock clock, ServerStats stats,
    SpanSink sink, long redeleteDelayMs) {
    TraceStore.Factory stores = PhoenixTraceStore.factory(TraceServerConfig.jdbcUrl(conf));
    Redeleter.ThreadScheduler thread = new Redeleter.ThreadScheduler();
    Redeleter.Scheduler scheduler = new Redeleter.Scheduler() {
      @Override
      public void schedule(Runnable task, long delayMs) {
        thread.schedule(task, redeleteDelayMs);
      }

      @Override
      public void shutdown() {
        thread.shutdown();
      }
    };
    return new ApiServlet(conf, clock, stats, sink, stores, new AuditLog(),
      new Redeleter(stores, stats, scheduler, Redeleter.MAX_PENDING_TRACES));
  }

  /** Returns an audit log that writes to the given logger. */
  public static AuditLog auditLog(Logger logger) {
    return new AuditLog(logger);
  }
}
