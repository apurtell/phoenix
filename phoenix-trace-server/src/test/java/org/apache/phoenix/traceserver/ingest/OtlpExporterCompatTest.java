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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.exporter.internal.otlp.traces.TraceRequestMarshaler;
import io.opentelemetry.sdk.common.InstrumentationScopeInfo;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.testing.trace.TestSpanData;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.data.StatusData;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.apache.hadoop.conf.Configuration;
import org.apache.phoenix.traceserver.model.AttributeKeys;
import org.apache.phoenix.traceserver.model.SpanRecord;
import org.apache.phoenix.traceserver.model.TraceIds;
import org.bson.BsonArray;
import org.bson.BsonBoolean;
import org.bson.BsonDocument;
import org.bson.BsonDouble;
import org.bson.BsonInt64;
import org.bson.BsonString;
import org.bson.BsonValue;
import org.junit.Test;

/** Decodes the request bytes that the real OTLP exporter writes. */
public class OtlpExporterCompatTest {

  private static final String TRACE_ID = "0af7651916cd43dd8448eb211c80319c";
  private static final String SPAN_ID = "b7ad6b7169203331";
  private static final String PARENT_ID = "00f067aa0ba902b7";

  private static OtlpDecoder.Result decode(List<SpanData> spans) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    TraceRequestMarshaler.create(spans).writeBinaryTo(out);
    IngestLimits limits = IngestLimits.fromConfiguration(new Configuration(false));
    return new OtlpDecoder(limits, AttributePolicy.NONE)
      .decode(new ByteArrayInputStream(out.toByteArray()), "token:rs");
  }

  private static SpanRecord byName(OtlpDecoder.Result result, String name) {
    for (SpanRecord span : result.getSpans()) {
      if (span.getName().equals(name)) {
        return span;
      }
    }
    throw new AssertionError("No span " + name);
  }

  @Test
  public void testExporterRequest() throws IOException {
    Resource resource = Resource.create(Attributes.builder()
      .put(AttributeKeys.SERVICE_NAME, "phoenix-client").put("host.name", "h1").build());
    SpanContext context = SpanContext.create(TRACE_ID, SPAN_ID, TraceFlags.getSampled(),
      TraceState.builder().put("k", "v").build());
    SpanContext parent =
      SpanContext.create(TRACE_ID, PARENT_ID, TraceFlags.getSampled(), TraceState.getDefault());
    Attributes attributes = Attributes.builder().put(AttributeKeys.PHOENIX_USER, "alice")
      .put(AttributeKeys.TRACE_SESSION_ID, 7L).put("flag", true).put("ratio", 0.25)
      .put(AttributeKey.stringArrayKey("tables"), Arrays.asList("A", "B"))
      .put(AttributeKey.longArrayKey("sizes"), Arrays.asList(1L, 2L)).build();
    SpanData child = TestSpanData.builder().setSpanContext(context).setParentSpanContext(parent)
      .setResource(resource)
      .setInstrumentationScopeInfo(
        InstrumentationScopeInfo.builder("phoenix").setVersion("5.4").build())
      .setName("executeQuery").setKind(SpanKind.CLIENT).setStartEpochNanos(1_000_000L)
      .setEndEpochNanos(4_000_000L).setAttributes(attributes)
      .setEvents(Collections.singletonList(
        EventData.create(2_000_000L, "retry", Attributes.of(AttributeKey.longKey("attempt"), 2L))))
      .setLinks(Collections.singletonList(LinkData.create(parent)))
      .setStatus(StatusData.create(StatusCode.ERROR, "timeout")).setHasEnded(true)
      .setTotalRecordedEvents(3).setTotalRecordedLinks(1).setTotalAttributeCount(9).build();
    SpanData root = TestSpanData.builder()
      .setSpanContext(
        SpanContext.create(TRACE_ID, PARENT_ID, TraceFlags.getSampled(), TraceState.getDefault()))
      .setResource(resource).setName("root").setKind(SpanKind.SERVER).setStartEpochNanos(1L)
      .setEndEpochNanos(9_000_000L).setStatus(StatusData.ok()).setHasEnded(true).build();

    OtlpDecoder.Result result = decode(Arrays.asList(child, root));
    assertEquals(2, result.getSpans().size());
    assertEquals(0, result.getRejectedSpans());
    assertEquals(0, result.getTruncatedSpans());

    // The exporter groups spans by resource and scope, so the order can change.
    SpanRecord c = byName(result, "executeQuery");
    assertArrayEquals(TraceIds.parseTraceId(TRACE_ID), c.getTraceId());
    assertArrayEquals(TraceIds.parseSpanId(SPAN_ID), c.getSpanId());
    assertArrayEquals(TraceIds.parseSpanId(PARENT_ID), c.getParentSpanId());
    assertEquals("executeQuery", c.getName());
    assertEquals(SpanRecord.KIND_CLIENT, c.getKind());
    assertEquals(1_000_000L, c.getStartNs());
    assertEquals(3_000_000L, c.getDurationNs());
    assertEquals(SpanRecord.STATUS_ERROR, c.getStatus());
    assertEquals("timeout", c.getStatusMessage());
    assertEquals("phoenix-client", c.getService());
    assertEquals("alice", c.getPhoenixUser());
    assertEquals(Long.valueOf(7), c.getSessionId());
    assertEquals("token:rs", c.getIngestPrincipal());
    BsonDocument a = c.getAttributes();
    assertEquals(BsonBoolean.TRUE, a.get("flag"));
    assertEquals(new BsonDouble(0.25), a.get("ratio"));
    assertEquals(new BsonArray(Arrays.<BsonValue> asList(new BsonString("A"), new BsonString("B"))),
      a.get("tables"));
    assertEquals(new BsonArray(Arrays.<BsonValue> asList(new BsonInt64(1), new BsonInt64(2))),
      a.get("sizes"));
    assertEquals(new BsonString("h1"), c.getResource().get("host.name"));
    BsonDocument event = c.getEvents().getArray(SpanRecord.EVENTS_FIELD).get(0).asDocument();
    assertEquals("retry", event.getString(SpanRecord.EVENT_NAME).getValue());
    assertEquals(2_000_000L, event.getInt64(SpanRecord.EVENT_TIME_NS).getValue());
    assertEquals(new BsonInt64(2), event.getDocument(SpanRecord.EVENT_ATTRIBUTES).get("attempt"));
    assertFalse(c.isRoot());

    SpanRecord r = byName(result, "root");
    assertTrue(r.isRoot());
    assertEquals(SpanRecord.KIND_SERVER, r.getKind());
    assertEquals(SpanRecord.STATUS_OK, r.getStatus());
    assertNull(r.getStatusMessage());
    assertNull(r.getEvents());
  }
}
