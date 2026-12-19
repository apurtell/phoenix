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
package org.apache.phoenix.traceserver.model;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.bson.BsonArray;
import org.bson.BsonDocument;
import org.bson.BsonDouble;
import org.bson.BsonInt32;
import org.bson.BsonInt64;
import org.bson.BsonString;
import org.bson.RawBsonDocument;
import org.bson.codecs.BsonDocumentCodec;
import org.junit.Test;

public class SpanRecordTest {

  private static final byte[] TRACE = { 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16 };
  private static final byte[] SPAN = { 1, 1, 1, 1, 1, 1, 1, 1 };
  private static final byte[] PARENT = { 2, 2, 2, 2, 2, 2, 2, 2 };

  private static RawBsonDocument raw(BsonDocument doc) {
    return new RawBsonDocument(doc, new BsonDocumentCodec());
  }

  private static SpanRecord.Builder minimal() {
    return SpanRecord.newBuilder().setTraceId(TRACE).setSpanId(SPAN).setName("op");
  }

  private static void assertBuilderRejects(Runnable r) {
    try {
      r.run();
      fail("Expected a rejection");
    } catch (IllegalArgumentException e) {
      // Expected.
    }
  }

  @Test
  public void testMinimalRecordHasDefaults() {
    SpanRecord r = minimal().build();
    assertArrayEquals(TRACE, r.getTraceId());
    assertArrayEquals(SPAN, r.getSpanId());
    assertNull(r.getParentSpanId());
    assertTrue(r.isRoot());
    assertFalse(r.isError());
    assertNull(r.getService());
    assertEquals("op", r.getName());
    assertEquals(SpanRecord.KIND_UNSPECIFIED, r.getKind());
    assertEquals(SpanRecord.STATUS_UNSET, r.getStatus());
    assertNull(r.getStatusMessage());
    assertEquals(0, r.getStartNs());
    assertEquals(0, r.getDurationNs());
    assertSame(SpanRecord.EMPTY_DOCUMENT, r.getAttributes());
    assertSame(SpanRecord.EMPTY_DOCUMENT, r.getResource());
    assertTrue(r.getAttributes().isEmpty());
    assertNull(r.getEvents());
    assertNull(r.getPhoenixUser());
    assertNull(r.getTenantId());
    assertNull(r.getSessionId());
    assertNull(r.getIngestPrincipal());
  }

  @Test
  public void testFullRecord() {
    BsonDocument attrs = new BsonDocument().append(AttributeKeys.PHOENIX_USER, new BsonString("al"))
      .append(AttributeKeys.TENANT_ID, new BsonString("t1"))
      .append(AttributeKeys.TRACE_SESSION_ID, new BsonInt64(Long.MIN_VALUE));
    BsonDocument resource =
      new BsonDocument(AttributeKeys.SERVICE_NAME, new BsonString("phoenix-client"));
    BsonArray list = new BsonArray();
    list.add(new BsonDocument(SpanRecord.EVENT_NAME, new BsonString("exception"))
      .append(SpanRecord.EVENT_TIME_NS, new BsonInt64(200))
      .append(SpanRecord.EVENT_ATTRIBUTES, new BsonDocument()));
    BsonDocument events = new BsonDocument(SpanRecord.EVENTS_FIELD, list);
    SpanRecord r = minimal().setParentSpanId(PARENT).setService("phoenix-client")
      .setKind(SpanRecord.KIND_CLIENT).setStartNs(100).setEndNs(350)
      .setStatus(SpanRecord.STATUS_ERROR, "boom").setAttributes(raw(attrs))
      .setResource(raw(resource)).setEvents(raw(events)).setIngestPrincipal("token:rs").build();
    assertArrayEquals(PARENT, r.getParentSpanId());
    assertFalse(r.isRoot());
    assertTrue(r.isError());
    assertEquals("phoenix-client", r.getService());
    assertEquals(SpanRecord.KIND_CLIENT, r.getKind());
    assertEquals(100, r.getStartNs());
    assertEquals(250, r.getDurationNs());
    assertEquals("boom", r.getStatusMessage());
    assertEquals("al", r.getPhoenixUser());
    assertEquals("t1", r.getTenantId());
    assertEquals(Long.valueOf(Long.MIN_VALUE), r.getSessionId());
    assertEquals(raw(resource), r.getResource());
    assertTrue(r.getEvents().containsKey(SpanRecord.EVENTS_FIELD));
    assertEquals("token:rs", r.getIngestPrincipal());
  }

  @Test
  public void testDerivedAttributesNeedTheRightTypes() {
    BsonDocument attrs = new BsonDocument().append(AttributeKeys.PHOENIX_USER, new BsonInt32(7))
      .append(AttributeKeys.TENANT_ID, new BsonDouble(1.5))
      .append(AttributeKeys.TRACE_SESSION_ID, new BsonInt32(42));
    SpanRecord r = minimal().setAttributes(raw(attrs)).build();
    assertNull(r.getPhoenixUser());
    assertNull(r.getTenantId());
    assertEquals(Long.valueOf(42), r.getSessionId());
    attrs.put(AttributeKeys.TRACE_SESSION_ID, new BsonString("42"));
    assertNull(minimal().setAttributes(raw(attrs)).build().getSessionId());
  }

  @Test
  public void testIdsAreCopied() {
    byte[] trace = TRACE.clone();
    byte[] parent = PARENT.clone();
    SpanRecord r = minimal().setTraceId(trace).setParentSpanId(parent).build();
    trace[0] = 99;
    parent[0] = 99;
    assertArrayEquals(TRACE, r.getTraceId());
    assertArrayEquals(PARENT, r.getParentSpanId());
    byte[] out = r.getSpanId();
    out[0] = 99;
    assertArrayEquals(SPAN, r.getSpanId());
    assertNotSame(r.getTraceId(), r.getTraceId());
  }

  @Test
  public void testEmptyOrZeroParentMakesRoot() {
    assertTrue(minimal().setParentSpanId(new byte[0]).build().isRoot());
    assertTrue(minimal().setParentSpanId(new byte[8]).build().isRoot());
    assertTrue(minimal().setParentSpanId(PARENT).setParentSpanId(null).build().isRoot());
  }

  @Test
  public void testDuration() {
    assertEquals(0, minimal().setStartNs(10).setEndNs(5).build().getDurationNs());
    assertEquals(0, minimal().setStartNs(10).setEndNs(10).build().getDurationNs());
    assertEquals(Long.MAX_VALUE,
      minimal().setStartNs(Long.MIN_VALUE).setEndNs(Long.MAX_VALUE).build().getDurationNs());
  }

  @Test
  public void testValidation() {
    final SpanRecord.Builder b = SpanRecord.newBuilder();
    assertBuilderRejects(() -> b.setTraceId(new byte[16]));
    assertBuilderRejects(() -> b.setTraceId(SPAN));
    assertBuilderRejects(() -> b.setSpanId(new byte[8]));
    assertBuilderRejects(() -> b.setSpanId(TRACE));
    assertBuilderRejects(() -> b.setParentSpanId(TRACE));
    assertBuilderRejects(() -> b.setKind(-1));
    assertBuilderRejects(() -> b.setKind(6));
    assertBuilderRejects(() -> b.setStatus(-1, null));
    assertBuilderRejects(() -> b.setStatus(3, null));
    try {
      b.setName(null);
      fail("Expected a rejection");
    } catch (NullPointerException e) {
      // Expected.
    }
    try {
      b.setAttributes(null);
      fail("Expected a rejection");
    } catch (NullPointerException e) {
      // Expected.
    }
    try {
      b.setResource(null);
      fail("Expected a rejection");
    } catch (NullPointerException e) {
      // Expected.
    }
  }

  @Test
  public void testBuildNeedsIdsAndName() {
    SpanRecord.Builder[] incomplete = { SpanRecord.newBuilder().setSpanId(SPAN).setName("n"),
      SpanRecord.newBuilder().setTraceId(TRACE).setName("n"),
      SpanRecord.newBuilder().setTraceId(TRACE).setSpanId(SPAN) };
    for (SpanRecord.Builder b : incomplete) {
      try {
        b.build();
        fail("Expected a failure");
      } catch (IllegalStateException e) {
        // Expected.
      }
    }
  }

  @Test
  public void testEqualsAndHashCode() {
    SpanRecord a = minimal().setService("s").setStatus(SpanRecord.STATUS_OK, "m").build();
    SpanRecord b = minimal().setService("s").setStatus(SpanRecord.STATUS_OK, "m").build();
    assertEquals(a, a);
    assertEquals(a, b);
    assertEquals(a.hashCode(), b.hashCode());
    assertNotEquals(a, "a string");
    assertNotEquals(a, null);
    assertNotEquals(a, minimal().setService("s").setStatus(SpanRecord.STATUS_OK, "x").build());
    assertNotEquals(a, minimal().setService("t").setStatus(SpanRecord.STATUS_OK, "m").build());
    assertNotEquals(a, minimal().setService("s").build());
    assertNotEquals(a, minimal().setService("s").setStatus(SpanRecord.STATUS_OK, "m")
      .setKind(SpanRecord.KIND_SERVER).build());
    assertNotEquals(a,
      minimal().setService("s").setStatus(SpanRecord.STATUS_OK, "m").setStartNs(1).build());
    assertNotEquals(a,
      minimal().setService("s").setStatus(SpanRecord.STATUS_OK, "m").setEndNs(1).build());
    assertNotEquals(a, minimal().setService("s").setStatus(SpanRecord.STATUS_OK, "m")
      .setTraceId(new byte[] { 9, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0 }).build());
    assertNotEquals(a,
      minimal().setService("s").setStatus(SpanRecord.STATUS_OK, "m").setSpanId(PARENT).build());
    assertNotEquals(a, minimal().setService("s").setStatus(SpanRecord.STATUS_OK, "m")
      .setParentSpanId(PARENT).build());
    assertNotEquals(a,
      minimal().setService("s").setStatus(SpanRecord.STATUS_OK, "m").setName("other").build());
    RawBsonDocument doc = raw(new BsonDocument("k", new BsonString("v")));
    assertNotEquals(a,
      minimal().setService("s").setStatus(SpanRecord.STATUS_OK, "m").setAttributes(doc).build());
    assertNotEquals(a,
      minimal().setService("s").setStatus(SpanRecord.STATUS_OK, "m").setResource(doc).build());
    assertNotEquals(a,
      minimal().setService("s").setStatus(SpanRecord.STATUS_OK, "m").setEvents(doc).build());
    assertNotEquals(a, minimal().setService("s").setStatus(SpanRecord.STATUS_OK, "m")
      .setIngestPrincipal("CN=host").build());
  }

  @Test
  public void testToStringHidesUserData() {
    BsonDocument attrs =
      new BsonDocument(AttributeKeys.DB_QUERY_TEXT, new BsonString("SELECT secret"));
    SpanRecord root = minimal().setService("svc").setStatus(SpanRecord.STATUS_ERROR, "private")
      .setAttributes(raw(attrs)).build();
    String text = root.toString();
    assertTrue(text, text.contains(TraceIds.toHex(TRACE)));
    assertTrue(text, text.contains("parent=none"));
    assertFalse(text, text.contains("secret"));
    assertFalse(text, text.contains("private"));
    String child = minimal().setParentSpanId(PARENT).build().toString();
    assertTrue(child, child.contains(TraceIds.toHex(PARENT)));
  }
}
