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

import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.arrayValue;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.boolValue;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.bytesValue;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.doubleValue;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.emptyValue;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.event;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.id;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.intValue;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.keyValue;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.kvlistValue;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.message;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.request;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.resource;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.resourceSpans;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.scopeSpans;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.span;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.spanId;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.stringValue;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.traceId;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.apache.phoenix.traceserver.PatternList;
import org.apache.phoenix.traceserver.TraceServerConfig;
import org.apache.phoenix.traceserver.ingest.OtlpDecodeException.Reason;
import org.apache.phoenix.traceserver.model.AttributeKeys;
import org.apache.phoenix.traceserver.model.SpanRecord;
import org.bson.BsonArray;
import org.bson.BsonBinary;
import org.bson.BsonBoolean;
import org.bson.BsonDocument;
import org.bson.BsonDouble;
import org.bson.BsonInt64;
import org.bson.BsonNull;
import org.bson.BsonString;
import org.bson.BsonValue;
import org.junit.Test;

import org.apache.phoenix.thirdparty.com.google.protobuf.WireFormat;

public class OtlpDecoderTest {

  private static final String PRINCIPAL = "CN=client";

  /** Large limits, so only the test of a limit reaches it. */
  private static final IngestLimits WIDE =
    new IngestLimits(1 << 20, 1 << 20, 100, 64, 64, 1024, 16);

  /** Small limits: 4 attributes, 8 key characters, 32 value bytes, 2 events. */
  private static final IngestLimits SMALL = new IngestLimits(1 << 20, 1 << 20, 100, 4, 8, 32, 2);

  private static OtlpDecoder.Result decode(IngestLimits limits, AttributePolicy policy,
    OtlpEncoder request) throws IOException {
    return decode(limits, policy, request.toByteArray());
  }

  private static OtlpDecoder.Result decode(IngestLimits limits, AttributePolicy policy, byte[] body)
    throws IOException {
    return new OtlpDecoder(limits, policy).decode(new ByteArrayInputStream(body), PRINCIPAL);
  }

  private static OtlpDecoder.Result decode(OtlpEncoder request) throws IOException {
    return decode(WIDE, AttributePolicy.NONE, request);
  }

  /** Wraps spans in one resource spans with no resource. */
  private static OtlpEncoder requestOf(OtlpEncoder... spans) {
    return request(resourceSpans(null, scopeSpans(spans)));
  }

  private static OtlpEncoder simpleSpan(int n) {
    return span(traceId(n), spanId(n), "span-" + n);
  }

  private static SpanRecord single(OtlpDecoder.Result result) {
    assertEquals(1, result.getSpans().size());
    return result.getSpans().get(0);
  }

  private static void assertMalformed(byte[] body) throws IOException {
    try {
      decode(WIDE, AttributePolicy.NONE, body);
      fail("The body must be refused");
    } catch (OtlpDecodeException e) {
      assertEquals(Reason.MALFORMED, e.getReason());
      assertEquals(Reason.MALFORMED.name(), e.getReason().name());
    }
  }

  @Test
  public void testFullMapping() throws IOException {
    OtlpEncoder span =
      span(traceId(1), spanId(2), "SELECT").parent(spanId(3)).kind(SpanRecord.KIND_SERVER)
        .times(1000L, 3500L).attribute(keyValue(AttributeKeys.PHOENIX_USER, stringValue("alice")))
        .attribute(keyValue(AttributeKeys.TENANT_ID, stringValue("t1")))
        .attribute(keyValue(AttributeKeys.TRACE_SESSION_ID, intValue(42)))
        .attribute(keyValue("b", boolValue(true))).attribute(keyValue("d", doubleValue(1.5)))
        .attribute(keyValue("arr", arrayValue(intValue(1), stringValue("x"))))
        .attribute(keyValue("kv", kvlistValue(keyValue("inner", boolValue(false)))))
        .attribute(keyValue("bytes", bytesValue(new byte[] { 1, 2, 3 })))
        .attribute(keyValue("empty", emptyValue())).attribute(keyValue("novalue", null))
        .event(event(2000L, "retry", keyValue("attempt", intValue(2))))
        .status(SpanRecord.STATUS_ERROR, "boom");
    OtlpEncoder res = resource(keyValue(AttributeKeys.SERVICE_NAME, stringValue("phoenix-client")),
      keyValue("host.name", stringValue("h1")));
    OtlpDecoder.Result result = decode(request(resourceSpans(res, scopeSpans(span))));
    SpanRecord r = single(result);
    assertFalse(result.isTruncated(0));
    assertEquals(0, result.getTruncatedSpans());
    assertEquals(0, result.getRejectedSpans());
    assertArrayEquals(traceId(1), r.getTraceId());
    assertArrayEquals(spanId(2), r.getSpanId());
    assertArrayEquals(spanId(3), r.getParentSpanId());
    assertFalse(r.isRoot());
    assertEquals("SELECT", r.getName());
    assertEquals(SpanRecord.KIND_SERVER, r.getKind());
    assertEquals(1000L, r.getStartNs());
    assertEquals(2500L, r.getDurationNs());
    assertEquals(SpanRecord.STATUS_ERROR, r.getStatus());
    assertEquals("boom", r.getStatusMessage());
    assertEquals("phoenix-client", r.getService());
    assertEquals(PRINCIPAL, r.getIngestPrincipal());
    assertEquals("alice", r.getPhoenixUser());
    assertEquals("t1", r.getTenantId());
    assertEquals(Long.valueOf(42), r.getSessionId());

    BsonDocument attributes = r.getAttributes();
    assertEquals(new BsonBoolean(true), attributes.get("b"));
    assertEquals(new BsonDouble(1.5), attributes.get("d"));
    assertEquals(new BsonArray(Arrays.<BsonValue> asList(new BsonInt64(1), new BsonString("x"))),
      attributes.get("arr"));
    assertEquals(new BsonDocument("inner", BsonBoolean.FALSE), attributes.get("kv"));
    assertEquals(new BsonBinary(new byte[] { 1, 2, 3 }), attributes.get("bytes"));
    assertEquals(BsonNull.VALUE, attributes.get("empty"));
    assertEquals(BsonNull.VALUE, attributes.get("novalue"));
    assertEquals(new BsonString("h1"), r.getResource().get("host.name"));

    BsonArray events = r.getEvents().getArray(SpanRecord.EVENTS_FIELD);
    assertEquals(1, events.size());
    BsonDocument e = events.get(0).asDocument();
    assertEquals("retry", e.getString(SpanRecord.EVENT_NAME).getValue());
    assertEquals(2000L, e.getInt64(SpanRecord.EVENT_TIME_NS).getValue());
    assertEquals(new BsonInt64(2), e.getDocument(SpanRecord.EVENT_ATTRIBUTES).get("attempt"));
  }

  @Test
  public void testDefaultsAndRootSpans() throws IOException {
    OtlpEncoder emptyParent = simpleSpan(1).parent(new byte[0]);
    OtlpEncoder noParent = simpleSpan(2);
    OtlpEncoder zeroParent = simpleSpan(3).parent(id(8, 0));
    OtlpDecoder.Result result = decode(requestOf(emptyParent, noParent, zeroParent));
    assertEquals(3, result.getSpans().size());
    for (SpanRecord r : result.getSpans()) {
      assertTrue(r.isRoot());
      assertNull(r.getService());
      assertEquals(SpanRecord.KIND_UNSPECIFIED, r.getKind());
      assertEquals(SpanRecord.STATUS_UNSET, r.getStatus());
      assertNull(r.getStatusMessage());
      assertNull(r.getEvents());
      assertSame(SpanRecord.EMPTY_DOCUMENT, r.getAttributes());
      assertSame(SpanRecord.EMPTY_DOCUMENT, r.getResource());
    }
    // A span with no name field has an empty name.
    OtlpEncoder noName = message().bytes(1, traceId(4)).bytes(2, spanId(4));
    assertEquals("", single(decode(requestOf(noName))).getName());
  }

  @Test
  public void testInvalidIdsAreRejected() throws IOException {
    OtlpDecoder.Result result = decode(requestOf(span(id(15, 1), spanId(1), "short trace"),
      span(id(16, 0), spanId(1), "zero trace"), span(traceId(1), id(9, 1), "long span"),
      span(traceId(1), id(8, 0), "zero span"), message().bytes(1, traceId(1)).string(5, "no span"),
      message().bytes(2, spanId(1)).string(5, "no trace"), simpleSpan(1).parent(id(7, 1)),
      simpleSpan(2)));
    assertEquals(7, result.getRejectedSpans());
    assertEquals("span-2", single(result).getName());
  }

  @Test
  public void testUnknownFieldsAreSkipped() throws IOException {
    OtlpEncoder unknown =
      message().varint(100, 7).fixed64(101, 8).fixed32(102, 9).string(103, "unknown");
    OtlpEncoder value = stringValue("v").varint(99, 1);
    OtlpEncoder kv = keyValue("k", value).fixed32(50, 1);
    OtlpEncoder span =
      simpleSpan(1).raw(unknown.toByteArray()).varint(3 /* trace state */, 0).string(3, "state")
        .fixed32(16, 1).message(13, message().bytes(1, traceId(9))).varint(10, 1).varint(12, 1)
        .varint(14, 1).attribute(kv).event(event(1L, "e").varint(4, 1).raw(unknown.toByteArray()))
        .message(15, message().varint(3, 1).raw(unknown.toByteArray()));
    OtlpEncoder scope = scopeSpans(span).string(3, "schema").raw(unknown.toByteArray());
    OtlpEncoder res =
      resource(keyValue("r", stringValue("x"))).varint(2, 3).raw(unknown.toByteArray());
    OtlpEncoder rs = resourceSpans(res, scope).string(3, "schema").raw(unknown.toByteArray());
    OtlpEncoder req = request(rs).raw(unknown.toByteArray());
    OtlpDecoder.Result result = decode(req);
    SpanRecord r = single(result);
    assertFalse(result.isTruncated(0));
    assertEquals(new BsonString("v"), r.getAttributes().get("k"));
    assertEquals(new BsonString("x"), r.getResource().get("r"));
    assertEquals(SpanRecord.STATUS_OK, r.getStatus());
    assertEquals(1, r.getEvents().getArray(SpanRecord.EVENTS_FIELD).size());
  }

  @Test
  public void testUnknownValueKindsAreSkipped() throws IOException {
    OtlpEncoder arr = message().message(5, message().message(1, stringValue("a")).varint(2, 1));
    OtlpEncoder kvl = message().message(6,
      message().message(1, keyValue("a", intValue(1)).varint(3, 1)).fixed64(2, 1));
    SpanRecord r = single(decode(requestOf(simpleSpan(1).attribute(keyValue("arr", arr))
      .attribute(keyValue("kvl", kvl)).attribute(keyValue("odd", message().varint(20, 1))))));
    assertEquals(new BsonArray(Arrays.<BsonValue> asList(new BsonString("a"))),
      r.getAttributes().get("arr"));
    assertEquals(new BsonDocument("a", new BsonInt64(1)), r.getAttributes().get("kvl"));
    assertEquals(BsonNull.VALUE, r.getAttributes().get("odd"));
  }

  @Test
  public void testGroupsAndBadWireTypesAreMalformed() throws IOException {
    for (int wireType : new int[] { WireFormat.WIRETYPE_START_GROUP, WireFormat.WIRETYPE_END_GROUP,
      6, 7 }) {
      assertMalformed(requestOf(simpleSpan(1).tag(30, wireType)).toByteArray());
      assertMalformed(message().tag(30, wireType).toByteArray());
    }
  }

  @Test
  public void testBadEncodingsAreMalformed() throws IOException {
    // Field number zero.
    assertMalformed(new byte[] { 0x00 });
    assertMalformed(new byte[] { 0x0a, 0x02, 0x02, 0x00 });
    // A varint of more than ten bytes.
    byte[] longVarint = new byte[12];
    Arrays.fill(longVarint, (byte) 0xff);
    longVarint[0] = 0x08;
    assertMalformed(longVarint);
    // A negative length.
    assertMalformed(message().tag(1, WireFormat.WIRETYPE_LENGTH_DELIMITED)
      .raw(new byte[] { -1, -1, -1, -1, 0x0f }).toByteArray());
    assertMalformed(message().tag(40, WireFormat.WIRETYPE_LENGTH_DELIMITED)
      .raw(new byte[] { -1, -1, -1, -1, 0x0f }).toByteArray());
    // A length past the end of the parent message.
    OtlpEncoder rs = message().tag(2, WireFormat.WIRETYPE_LENGTH_DELIMITED).raw(new byte[] { 50 });
    assertMalformed(request(rs).toByteArray());
  }

  @Test
  public void testEveryTruncatedPrefixIsMalformed() throws IOException {
    OtlpEncoder span = simpleSpan(1).parent(spanId(2)).kind(2).times(1, 2)
      .attribute(keyValue("k", arrayValue(intValue(1), doubleValue(2), bytesValue(new byte[3]))))
      .event(event(5, "e", keyValue("a", boolValue(true)))).status(2, "bad");
    byte[] body =
      request(resourceSpans(resource(keyValue("s", stringValue("v"))), scopeSpans(span)))
        .toByteArray();
    assertEquals(1, decode(WIDE, AttributePolicy.NONE, body).getSpans().size());
    for (int n = 1; n < body.length; n++) {
      assertMalformed(Arrays.copyOf(body, n));
    }
  }

  @Test
  public void testSpanCountLimit() throws IOException {
    IngestLimits three = new IngestLimits(1 << 20, 1 << 20, 3, 4, 8, 32, 2);
    assertEquals(3,
      decode(three, AttributePolicy.NONE,
        request(
          resourceSpans(null, scopeSpans(simpleSpan(1), simpleSpan(2)), scopeSpans(simpleSpan(3)))))
            .getSpans().size());
    // A span that is not valid also counts against the limit.
    try {
      decode(three, AttributePolicy.NONE,
        request(resourceSpans(null, scopeSpans(simpleSpan(1), simpleSpan(2))),
          resourceSpans(null, scopeSpans(span(id(16, 0), spanId(1), "x"), simpleSpan(4)))));
      fail("The request has too many spans");
    } catch (OtlpDecodeException e) {
      assertEquals(Reason.TOO_MANY_SPANS, e.getReason());
    }
  }

  @Test
  public void testAttributeCountLimit() throws IOException {
    OtlpEncoder span = simpleSpan(1);
    for (int i = 0; i < 6; i++) {
      span.attribute(keyValue("k" + i, intValue(i)));
    }
    OtlpDecoder.Result result = decode(SMALL, AttributePolicy.NONE, requestOf(span));
    BsonDocument attributes = single(result).getAttributes();
    assertTrue(result.isTruncated(0));
    assertEquals(1, result.getTruncatedSpans());
    assertEquals(Arrays.asList("k0", "k1", "k2", "k3"),
      Arrays.asList(attributes.keySet().toArray()));

    // A repeated key replaces the value and does not count again.
    OtlpEncoder repeat = simpleSpan(2);
    for (int i = 0; i < 4; i++) {
      repeat.attribute(keyValue("k" + i, intValue(i)));
    }
    repeat.attribute(keyValue("k0", stringValue("last")));
    result = decode(SMALL, AttributePolicy.NONE, requestOf(repeat));
    assertFalse(result.isTruncated(0));
    assertEquals(new BsonString("last"), single(result).getAttributes().get("k0"));
    assertEquals(4, single(result).getAttributes().size());
  }

  @Test
  public void testKeyLengthLimit() throws IOException {
    String emoji = "\uD83D\uDE00";
    OtlpDecoder.Result result = decode(SMALL, AttributePolicy.NONE,
      requestOf(simpleSpan(1).attribute(keyValue("abcdefghij", intValue(1)))
        .attribute(keyValue("abcdefg" + emoji, intValue(2)))
        .attribute(keyValue(new String(new char[100]).replace('\0', 'x'), intValue(3)))
        .attribute(keyValue("abcdefgh", intValue(4)))));
    BsonDocument attributes = single(result).getAttributes();
    assertTrue(result.isTruncated(0));
    // The key "abcdefgh" fits, so the fourth attribute replaces the value of the first.
    assertEquals(new BsonInt64(4), attributes.get("abcdefgh"));
    assertEquals(new BsonInt64(2), attributes.get("abcdefg"));
    assertEquals(new BsonInt64(3), attributes.get("xxxxxxxx"));
    assertEquals(3, attributes.size());

    // A key of exactly the limit is not truncated.
    result = decode(SMALL, AttributePolicy.NONE,
      requestOf(simpleSpan(1).attribute(keyValue("abcdef" + emoji, intValue(1)))));
    assertFalse(result.isTruncated(0));
    assertEquals(new BsonInt64(1), single(result).getAttributes().get("abcdef" + emoji));
  }

  @Test
  public void testStringValueBudget() throws IOException {
    String ascii = new String(new char[40]).replace('\0', 'a');
    String accents = "a" + new String(new char[20]).replace('\0', '\u00e9');
    OtlpDecoder.Result result = decode(SMALL, AttributePolicy.NONE,
      requestOf(simpleSpan(1).attribute(keyValue("ascii", stringValue(ascii)))
        .attribute(keyValue("accents", stringValue(accents)))));
    BsonDocument attributes = single(result).getAttributes();
    assertTrue(result.isTruncated(0));
    assertEquals(ascii.substring(0, 32), attributes.getString("ascii").getValue());
    // The cut does not split the two byte character at bytes 31 and 32.
    assertEquals(accents.substring(0, 16), attributes.getString("accents").getValue());

    // A value of exactly the limit is not truncated.
    result = decode(SMALL, AttributePolicy.NONE,
      requestOf(simpleSpan(1).attribute(keyValue("a", stringValue(ascii.substring(0, 32))))));
    assertFalse(result.isTruncated(0));
  }

  @Test
  public void testInvalidUtf8IsReplaced() throws IOException {
    byte[] bad = new byte[32];
    Arrays.fill(bad, (byte) 0xff);
    OtlpDecoder.Result result = decode(SMALL, AttributePolicy.NONE,
      requestOf(simpleSpan(1).attribute(keyValue("bad", message().bytes(1, bad)))));
    String value = single(result).getAttributes().getString("bad").getValue();
    // Each replacement character needs three bytes, so ten fit in the budget of 32.
    assertEquals(new String(new char[10]).replace('\0', '\uFFFD'), value);
    assertTrue(result.isTruncated(0));
  }

  @Test
  public void testComplexValueBudget() throws IOException {
    OtlpEncoder[] ints = new OtlpEncoder[10];
    for (int i = 0; i < ints.length; i++) {
      ints[i] = intValue(i);
    }
    OtlpDecoder.Result result = decode(SMALL, AttributePolicy.NONE,
      requestOf(simpleSpan(1).attribute(keyValue("ints", arrayValue(ints)))));
    // The array costs five bytes, each element three and each int eight, so two elements fit.
    assertEquals(2, single(result).getAttributes().getArray("ints").size());
    assertTrue(result.isTruncated(0));

    result = decode(SMALL, AttributePolicy.NONE,
      requestOf(simpleSpan(1).attribute(keyValue("bytes", bytesValue(new byte[40])))));
    assertEquals(32, single(result).getAttributes().getBinary("bytes").getData().length);
    assertTrue(result.isTruncated(0));

    // Each key-value entry costs two bytes plus its key bytes and its value.
    result = decode(SMALL, AttributePolicy.NONE,
      requestOf(simpleSpan(1).attribute(keyValue("kv", kvlistValue(keyValue("a", intValue(1)),
        keyValue("b", intValue(2)), keyValue("c", intValue(3)), keyValue("d", intValue(4)))))));
    assertEquals(2, single(result).getAttributes().getDocument("kv").size());
    assertTrue(result.isTruncated(0));

    // A number or a bool that does not fit is not stored.
    OtlpEncoder big = stringValue(new String(new char[30]).replace('\0', 'x'));
    result = decode(SMALL, AttributePolicy.NONE,
      requestOf(
        simpleSpan(1).attribute(keyValue("i", message().raw(big.toByteArray()).varint(3, 5)))
          .attribute(keyValue("b",
            message().raw(stringValue(new String(new char[32]).replace('\0', 'x')).toByteArray())
              .varint(2, 1)))
          .attribute(keyValue("d", message().raw(big.toByteArray()).doubleValue(4, 1.0)))
          .attribute(keyValue("ok", boolValue(true)))));
    BsonDocument attributes = single(result).getAttributes();
    assertTrue(result.isTruncated(0));
    assertFalse(attributes.containsKey("i"));
    assertFalse(attributes.containsKey("b"));
    assertFalse(attributes.containsKey("d"));
    assertEquals(BsonBoolean.TRUE, attributes.get("ok"));
  }

  @Test
  public void testNestedValuesThatDoNotFit() throws IOException {
    OtlpEncoder long30 = stringValue(new String(new char[30]).replace('\0', 'x'));
    OtlpEncoder nestedInts = arrayValue(long30, intValue(1), boolValue(true));
    OtlpEncoder nestedKv = kvlistValue(keyValue("abcdefghijk", long30), keyValue("y", intValue(1)),
      keyValue("n\0ul", intValue(1)));
    OtlpDecoder.Result result = decode(SMALL, AttributePolicy.NONE,
      requestOf(
        simpleSpan(1).attribute(keyValue("arr", nestedInts)).attribute(keyValue("kv", nestedKv))
          .attribute(keyValue("kvnul", kvlistValue(keyValue("n\0ul", intValue(1)))))
          .attribute(keyValue("nokey", kvlistValue(message().message(2, intValue(1)))))));
    BsonDocument attributes = single(result).getAttributes();
    assertTrue(result.isTruncated(0));
    // The nested string gets the rest of the budget, so the int and the bool after it do not fit.
    BsonArray arr = attributes.getArray("arr");
    assertEquals(new BsonString(new String(new char[19]).replace('\0', 'x')), arr.get(0));
    assertEquals(1, arr.size());
    // The key of an entry is cut to the key limit and also uses the value budget.
    assertTrue(attributes.getDocument("kv").isEmpty());
    assertTrue(attributes.getDocument("kvnul").isEmpty());
    assertEquals(new BsonDocument("", new BsonInt64(1)), attributes.getDocument("nokey"));
  }

  @Test
  public void testValueBudgetBoundsStoredBytes() throws IOException {
    // Nested empty values are small on the wire. The budget charges their stored size.
    OtlpEncoder[] empties = new OtlpEncoder[4000];
    for (int i = 0; i < empties.length; i++) {
      empties[i] = arrayValue();
    }
    OtlpEncoder[] strings = new OtlpEncoder[4000];
    for (int i = 0; i < strings.length; i++) {
      strings[i] = i % 2 == 0 ? stringValue("") : bytesValue(new byte[0]);
    }
    OtlpDecoder.Result result =
      decode(requestOf(simpleSpan(1).attribute(keyValue("a", arrayValue(empties)))
        .attribute(keyValue("s", arrayValue(strings)))));
    assertTrue(result.isTruncated(0));
    BsonDocument attributes = single(result).getAttributes();
    assertTrue(attributes.getArray("a").size() < 128);
    assertTrue(attributes.getArray("s").size() < 128);
    // Each stored value uses at most its budget plus the bytes of its key and type.
    int size = single(result).getAttributes().getByteBuffer().remaining();
    assertTrue("size " + size, size <= 2 * (WIDE.getMaxAttributeValueBytes() + 8) + 5);
  }

  @Test
  public void testRequestDocumentLimit() throws IOException {
    IngestLimits tight = new IngestLimits(1 << 20, 2048, 100, 64, 64, 1024, 16);
    String text = new String(new char[1000]).replace('\0', 'v');
    // One span with a large value fits. Three such spans do not.
    assertEquals(1, decode(tight, AttributePolicy.NONE,
      requestOf(simpleSpan(1).attribute(keyValue("k", stringValue(text))))).getSpans().size());
    try {
      decode(tight, AttributePolicy.NONE,
        requestOf(simpleSpan(1).attribute(keyValue("k", stringValue(text))),
          simpleSpan(2).attribute(keyValue("k", stringValue(text))),
          simpleSpan(3).attribute(keyValue("k", stringValue(text)))));
      fail("The documents of the request are larger than the limit");
    } catch (RequestTooLargeException expected) {
      // Expected.
    }
    // Event attributes and the resource count as well.
    OtlpEncoder events = simpleSpan(1);
    for (int i = 0; i < 3; i++) {
      events.event(event(i, "e", keyValue("k", stringValue(text))));
    }
    try {
      decode(tight, AttributePolicy.NONE, requestOf(events));
      fail("The events of the request are larger than the limit");
    } catch (RequestTooLargeException expected) {
      // Expected.
    }
    OtlpEncoder big = resource(keyValue("a", stringValue(text)), keyValue("b", stringValue(text)),
      keyValue("c", stringValue(text)));
    try {
      decode(tight, AttributePolicy.NONE, request(resourceSpans(big, scopeSpans(simpleSpan(1)))));
      fail("The resource is larger than the limit");
    } catch (RequestTooLargeException expected) {
      // Expected.
    }
  }

  @Test
  public void testValueDepthLimit() throws IOException {
    OtlpEncoder value = stringValue("deep");
    for (int i = 0; i < IngestLimits.MAX_VALUE_DEPTH + 2; i++) {
      value = i % 2 == 0 ? arrayValue(value) : kvlistValue(keyValue("k", value));
    }
    OtlpDecoder.Result result = decode(requestOf(simpleSpan(1).attribute(keyValue("deep", value))));
    assertTrue(result.isTruncated(0));
    assertEquals(IngestLimits.MAX_VALUE_DEPTH, depth(single(result).getAttributes().get("deep")));

    OtlpEncoder fits = stringValue("ok");
    for (int i = 0; i < IngestLimits.MAX_VALUE_DEPTH; i++) {
      fits = arrayValue(fits);
    }
    result = decode(requestOf(simpleSpan(1).attribute(keyValue("fits", fits))));
    assertFalse(result.isTruncated(0));
    assertEquals(IngestLimits.MAX_VALUE_DEPTH, depth(single(result).getAttributes().get("fits")));
  }

  private static int depth(BsonValue value) {
    int max = 0;
    if (value.isArray()) {
      for (BsonValue v : value.asArray()) {
        max = Math.max(max, depth(v));
      }
      return max + 1;
    }
    if (value.isDocument()) {
      for (BsonValue v : value.asDocument().values()) {
        max = Math.max(max, depth(v));
      }
      return max + 1;
    }
    return 0;
  }

  @Test
  public void testEventLimit() throws IOException {
    OtlpEncoder span = simpleSpan(1);
    for (int i = 0; i < 4; i++) {
      span.event(event(i, "e" + i));
    }
    OtlpDecoder.Result result = decode(SMALL, AttributePolicy.NONE, requestOf(span));
    assertTrue(result.isTruncated(0));
    BsonArray events = single(result).getEvents().getArray(SpanRecord.EVENTS_FIELD);
    assertEquals(2, events.size());
    assertEquals("e1", events.get(1).asDocument().getString(SpanRecord.EVENT_NAME).getValue());

    // Event attributes have the same limits as span attributes.
    OtlpEncoder event = event(1, new String(new char[40]).replace('\0', 'n'));
    for (int i = 0; i < 5; i++) {
      event.message(3, keyValue("a" + i, intValue(i)));
    }
    result = decode(SMALL, AttributePolicy.NONE, requestOf(simpleSpan(1).event(event)));
    assertTrue(result.isTruncated(0));
    BsonDocument e =
      single(result).getEvents().getArray(SpanRecord.EVENTS_FIELD).get(0).asDocument();
    assertEquals(32, e.getString(SpanRecord.EVENT_NAME).getValue().length());
    assertEquals(4, e.getDocument(SpanRecord.EVENT_ATTRIBUTES).size());
  }

  @Test
  public void testNameAndStatusMessageLimits() throws IOException {
    String longText = new String(new char[50]).replace('\0', 'z');
    OtlpDecoder.Result result =
      decode(SMALL, AttributePolicy.NONE, requestOf(span(traceId(1), spanId(1), longText),
        simpleSpan(2).status(1, longText), simpleSpan(3).status(2, "")));
    assertEquals(3, result.getSpans().size());
    assertEquals(2, result.getTruncatedSpans());
    assertEquals(longText.substring(0, 32), result.getSpans().get(0).getName());
    assertEquals(longText.substring(0, 32), result.getSpans().get(1).getStatusMessage());
    assertEquals(SpanRecord.STATUS_OK, result.getSpans().get(1).getStatus());
    // An empty status message is no message.
    assertNull(result.getSpans().get(2).getStatusMessage());
    assertFalse(result.isTruncated(2));
  }

  @Test
  public void testNulKeysAreDropped() throws IOException {
    OtlpDecoder.Result result = decode(requestOf(simpleSpan(1)
      .attribute(keyValue("a\0b", intValue(1))).attribute(keyValue("ok", intValue(2)))));
    assertTrue(result.isTruncated(0));
    assertEquals(new BsonDocument("ok", new BsonInt64(2)), single(result).getAttributes());
  }

  @Test
  public void testAttributePolicy() throws IOException {
    AttributePolicy policy =
      new AttributePolicy(PatternList.compile("drop", "secret\\..*,abcdefgh", true),
        PatternList.compile("redact", "password,secret\\.both", true));
    assertTrue(policy.isDropped("secret.both"));
    assertTrue(policy.isRedacted("secret.both"));
    assertFalse(policy.isDropped("password"));
    assertFalse(AttributePolicy.NONE.isDropped("x"));
    assertFalse(AttributePolicy.NONE.isRedacted("x"));

    OtlpEncoder span = simpleSpan(1).attribute(keyValue("secret.a", intValue(1)))
      .attribute(keyValue("secret.both", intValue(2)))
      .attribute(keyValue("password", stringValue(new String(new char[40]).replace('\0', 'p'))))
      .attribute(keyValue("a", intValue(1))).attribute(keyValue("b", intValue(2)))
      .attribute(keyValue("c", intValue(3)))
      // The policy matches the key after the cut to eight characters.
      .attribute(keyValue("abcdefghij", intValue(4)))
      .event(event(1, "e", keyValue("password", intValue(1)), keyValue("secret.x", intValue(1))));
    OtlpEncoder res = resource(keyValue("password", stringValue("hunter2")),
      keyValue("secret.r", stringValue("x")), keyValue("ok", stringValue("y")));
    OtlpDecoder.Result result =
      decode(SMALL, policy, request(resourceSpans(res, scopeSpans(span))));
    SpanRecord r = single(result);
    BsonDocument attributes = r.getAttributes();
    // Dropped keys do not count against the limit of four. A dropped key does not mark the span,
    // also when the key was cut. A redacted value does not mark the span.
    assertFalse(result.isTruncated(0));
    assertEquals(Arrays.asList("password", "a", "b", "c"),
      Arrays.asList(attributes.keySet().toArray()));
    assertEquals(new BsonString(TraceServerConfig.REDACTED_VALUE), attributes.get("password"));
    assertEquals(new BsonDocument("password", new BsonString(TraceServerConfig.REDACTED_VALUE))
      .append("ok", new BsonString("y")), r.getResource());
    assertEquals(new BsonDocument("password", new BsonString(TraceServerConfig.REDACTED_VALUE)),
      r.getEvents().getArray(SpanRecord.EVENTS_FIELD).get(0).asDocument()
        .getDocument(SpanRecord.EVENT_ATTRIBUTES));
  }

  private static OtlpEncoder errorSpan(String message) {
    return simpleSpan(1).status(SpanRecord.STATUS_ERROR, message).event(
      event(1, "exception", keyValue(AttributePolicy.EXCEPTION_MESSAGE_KEY, stringValue(message))));
  }

  private static BsonDocument eventAttributes(SpanRecord r) {
    return r.getEvents().getArray(SpanRecord.EVENTS_FIELD).get(0).asDocument()
      .getDocument(SpanRecord.EVENT_ATTRIBUTES);
  }

  @Test
  public void testStatusMessageFollowsExceptionMessageRule() throws IOException {
    // Without a rule, the decoder keeps the status message and the event attribute.
    SpanRecord r = single(decode(WIDE, AttributePolicy.NONE, requestOf(errorSpan("boom"))));
    assertEquals("boom", r.getStatusMessage());
    assertEquals(new BsonString("boom"),
      eventAttributes(r).get(AttributePolicy.EXCEPTION_MESSAGE_KEY));
    assertFalse(AttributePolicy.NONE.hidesStatusMessage());

    // A drop rule removes the event attribute and the status message, but keeps the status code.
    AttributePolicy drop = new AttributePolicy(
      PatternList.compile("drop", "exception\\.message", true), PatternList.EMPTY);
    r = single(decode(WIDE, drop, requestOf(errorSpan("boom"))));
    assertEquals(SpanRecord.STATUS_ERROR, r.getStatus());
    assertNull(r.getStatusMessage());
    assertFalse(eventAttributes(r).containsKey(AttributePolicy.EXCEPTION_MESSAGE_KEY));

    // A redact rule hides both values in the same way.
    AttributePolicy redact =
      new AttributePolicy(PatternList.EMPTY, PatternList.compile("redact", "exception\\..*", true));
    r = single(decode(WIDE, redact, requestOf(errorSpan("boom"))));
    assertEquals(TraceServerConfig.REDACTED_VALUE, r.getStatusMessage());
    assertEquals(new BsonString(TraceServerConfig.REDACTED_VALUE),
      eventAttributes(r).get(AttributePolicy.EXCEPTION_MESSAGE_KEY));

    // Drop has priority over redact.
    AttributePolicy both =
      new AttributePolicy(PatternList.compile("drop", "exception\\.message", true),
        PatternList.compile("redact", "exception\\.message", true));
    assertNull(single(decode(WIDE, both, requestOf(errorSpan("boom")))).getStatusMessage());

    // Rules on other keys keep the status message.
    AttributePolicy other =
      new AttributePolicy(PatternList.compile("drop", "exception\\.type,status\\.message", true),
        PatternList.compile("redact", "exception\\.stacktrace,exception", true));
    assertFalse(other.hidesStatusMessage());
    r = single(decode(WIDE, other, requestOf(errorSpan("boom"))));
    assertEquals("boom", r.getStatusMessage());
    assertEquals(new BsonString("boom"),
      eventAttributes(r).get(AttributePolicy.EXCEPTION_MESSAGE_KEY));

    // A redacted long message does not mark the span as truncated. An empty message gives no
    // stored message.
    String longText = new String(new char[2000]).replace('\0', 'z');
    OtlpDecoder.Result result =
      decode(WIDE, redact, requestOf(simpleSpan(1).status(SpanRecord.STATUS_ERROR, longText),
        simpleSpan(2).status(SpanRecord.STATUS_ERROR, "")));
    assertEquals(TraceServerConfig.REDACTED_VALUE, result.getSpans().get(0).getStatusMessage());
    assertFalse(result.isTruncated(0));
    assertNull(result.getSpans().get(1).getStatusMessage());

    // With a rule on another key, the decoder truncates a long message and marks the span.
    result =
      decode(WIDE, other, requestOf(simpleSpan(1).status(SpanRecord.STATUS_ERROR, longText)));
    assertEquals(longText.substring(0, 1024), single(result).getStatusMessage());
    assertTrue(result.isTruncated(0));
  }

  @Test
  public void testPolicyAppliesToServiceName() throws IOException {
    OtlpEncoder rs =
      resourceSpans(resource(keyValue(AttributeKeys.SERVICE_NAME, stringValue("svc"))),
        scopeSpans(simpleSpan(1)));
    AttributePolicy redact = new AttributePolicy(PatternList.EMPTY,
      PatternList.compile("redact", AttributeKeys.SERVICE_NAME, true));
    assertEquals(TraceServerConfig.REDACTED_VALUE,
      single(decode(WIDE, redact, request(rs))).getService());
    AttributePolicy drop = new AttributePolicy(
      PatternList.compile("drop", AttributeKeys.SERVICE_NAME, true), PatternList.EMPTY);
    assertNull(single(decode(WIDE, drop, request(rs))).getService());

    // A service name that is not a string is no service name.
    OtlpEncoder number = resourceSpans(resource(keyValue(AttributeKeys.SERVICE_NAME, intValue(5))),
      scopeSpans(simpleSpan(1)));
    assertNull(single(decode(request(number))).getService());
  }

  @Test
  public void testUnknownKindAndStatusBecomeUnspecified() throws IOException {
    OtlpDecoder.Result result = decode(requestOf(simpleSpan(1).kind(9).status(7, "x"),
      simpleSpan(2).kind(-1).status(-1, null), simpleSpan(3).kind(SpanRecord.KIND_CONSUMER)));
    assertEquals(SpanRecord.KIND_UNSPECIFIED, result.getSpans().get(0).getKind());
    assertEquals(SpanRecord.STATUS_UNSET, result.getSpans().get(0).getStatus());
    assertEquals(SpanRecord.KIND_UNSPECIFIED, result.getSpans().get(1).getKind());
    assertEquals(SpanRecord.STATUS_UNSET, result.getSpans().get(1).getStatus());
    assertEquals(SpanRecord.KIND_CONSUMER, result.getSpans().get(2).getKind());
  }

  @Test
  public void testResourcesAreSharedAndCanComeLast() throws IOException {
    OtlpEncoder late = message().message(2, scopeSpans(simpleSpan(1), simpleSpan(2))).message(1,
      resource(keyValue(AttributeKeys.SERVICE_NAME, stringValue("late"))));
    OtlpEncoder other =
      resourceSpans(resource(keyValue(AttributeKeys.SERVICE_NAME, stringValue("other"))),
        scopeSpans(simpleSpan(3)));
    OtlpDecoder.Result result = decode(request(late, other));
    assertEquals(3, result.getSpans().size());
    assertEquals("late", result.getSpans().get(0).getService());
    assertEquals("late", result.getSpans().get(1).getService());
    assertSame(result.getSpans().get(0).getResource(), result.getSpans().get(1).getResource());
    assertEquals("other", result.getSpans().get(2).getService());
  }

  @Test
  public void testResourceTruncationMarksEachSpan() throws IOException {
    OtlpEncoder res = resource(keyValue("a", intValue(1)), keyValue("b", intValue(1)),
      keyValue("c", intValue(1)), keyValue("d", intValue(1)), keyValue("e", intValue(1)));
    OtlpDecoder.Result result = decode(SMALL, AttributePolicy.NONE,
      request(resourceSpans(res, scopeSpans(simpleSpan(1), simpleSpan(2))),
        resourceSpans(null, scopeSpans(simpleSpan(3)))));
    assertEquals(2, result.getTruncatedSpans());
    assertTrue(result.isTruncated(0));
    assertTrue(result.isTruncated(1));
    assertFalse(result.isTruncated(2));
    assertEquals(4, result.getSpans().get(0).getResource().size());
  }

  @Test
  public void testEmptyRequests() throws IOException {
    OtlpDecoder.Result result = decode(WIDE, AttributePolicy.NONE, new byte[0]);
    assertEquals(0, result.getSpans().size());
    assertEquals(0, result.getRejectedSpans());
    result = decode(request(resourceSpans(resource(), scopeSpans())));
    assertEquals(0, result.getSpans().size());
  }

  @Test
  public void testStreamLimitPassesThrough() throws IOException {
    byte[] body = requestOf(simpleSpan(1), simpleSpan(2)).toByteArray();
    OtlpDecoder decoder = new OtlpDecoder(WIDE, AttributePolicy.NONE);
    InputStream limited =
      new LimitedInputStream(new ByteArrayInputStream(body), body.length - 1, "too large");
    try {
      decoder.decode(limited, PRINCIPAL);
      fail("The limit must stop the decode");
    } catch (RequestTooLargeException e) {
      assertEquals("too large", e.getMessage());
    }
    InputStream exact =
      new LimitedInputStream(new ByteArrayInputStream(body), body.length, "too large");
    assertEquals(2, decoder.decode(exact, PRINCIPAL).getSpans().size());
  }

  @Test
  public void testUtf8Helpers() {
    byte[] bytes = "a\u00e9\u20ac\uD83D\uDE00".getBytes(StandardCharsets.UTF_8);
    assertEquals(10, bytes.length);
    assertEquals(1, OtlpDecoder.utf8Boundary(bytes, 1));
    assertEquals(1, OtlpDecoder.utf8Boundary(bytes, 2));
    assertEquals(3, OtlpDecoder.utf8Boundary(bytes, 3));
    assertEquals(3, OtlpDecoder.utf8Boundary(bytes, 5));
    assertEquals(6, OtlpDecoder.utf8Boundary(bytes, 6));
    assertEquals(6, OtlpDecoder.utf8Boundary(bytes, 9));
    assertEquals(10, OtlpDecoder.utf8Boundary(bytes, 10));
    assertEquals(0, OtlpDecoder.utf8Boundary(bytes, 0));
    // Only continuation bytes: the bytes are not valid and stay for the decoder to replace.
    assertEquals(2, OtlpDecoder.utf8Boundary(new byte[] { (byte) 0x80, (byte) 0x80 }, 2));

    assertEquals(10, OtlpDecoder.utf8Length("a\u00e9\u20ac\uD83D\uDE00"));
    // An unpaired surrogate becomes one replacement character of three bytes.
    assertEquals(3, OtlpDecoder.utf8Length("\uD83D"));
    assertEquals(3, OtlpDecoder.utf8Length("\uDE00"));

    assertEquals("a\u00e9", OtlpDecoder.truncateUtf8("a\u00e9\u20ac", 5));
    assertEquals("a\u00e9\u20ac", OtlpDecoder.truncateUtf8("a\u00e9\u20ac", 6));
    assertEquals("a", OtlpDecoder.truncateUtf8("a\uD83D\uDE00", 4));
    assertEquals("a\uD83D\uDE00", OtlpDecoder.truncateUtf8("a\uD83D\uDE00", 5));
    assertEquals("", OtlpDecoder.truncateUtf8("abc", 0));
  }
}
