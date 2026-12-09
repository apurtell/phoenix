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
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import org.apache.phoenix.traceserver.TraceServerConfig;
import org.apache.phoenix.traceserver.ingest.OtlpDecodeException.Reason;
import org.apache.phoenix.traceserver.model.AttributeKeys;
import org.apache.phoenix.traceserver.model.SpanRecord;
import org.apache.phoenix.traceserver.model.TraceIds;
import org.bson.BsonArray;
import org.bson.BsonBinary;
import org.bson.BsonBoolean;
import org.bson.BsonDocument;
import org.bson.BsonDouble;
import org.bson.BsonInt64;
import org.bson.BsonNull;
import org.bson.BsonString;
import org.bson.BsonValue;
import org.bson.RawBsonDocument;
import org.bson.codecs.BsonDocumentCodec;

import org.apache.phoenix.thirdparty.com.google.protobuf.CodedInputStream;
import org.apache.phoenix.thirdparty.com.google.protobuf.InvalidProtocolBufferException;
import org.apache.phoenix.thirdparty.com.google.protobuf.WireFormat;

/**
 * Decodes an OTLP ExportTraceServiceRequest into span records. The decoder reads the protobuf wire
 * format directly from a stream, so the server needs no generated message classes. It never holds a
 * field value that is larger than its limit.
 * <p>
 * Request limits reject the full request: a body that is not valid protobuf, a truncated body, a
 * group field, or more spans than the limit. The stored documents of one request can use at most
 * the decompressed body limit. Item limits keep the span: the decoder truncates long keys, values,
 * names and messages, and drops attributes and events after the count limits. Such a span has the
 * truncated mark in the result. A span with a missing or invalid trace id or span id, or a parent
 * span id of the wrong length, is not valid. The decoder counts it and does not return it.
 * <p>
 * The decoder skips unknown fields by their wire type. It also skips links, the trace state, the
 * flags, the instrumentation scope and the dropped counts, because the store has no place for them.
 * The attribute policy applies to the keys of span, resource and event attributes first. The rule
 * for the exception message key also applies to the span status message, because the two often hold
 * the same text. Then the decoder builds the record, so the derived record values agree with the
 * stored attributes.
 * <p>
 * An instance has no request state and is safe to share between threads.
 */
public final class OtlpDecoder {

  private static final int VARINT = WireFormat.WIRETYPE_VARINT;
  private static final int FIXED64 = WireFormat.WIRETYPE_FIXED64;
  private static final int LENGTH = WireFormat.WIRETYPE_LENGTH_DELIMITED;
  private static final int FIXED32 = WireFormat.WIRETYPE_FIXED32;

  // ExportTraceServiceRequest
  private static final int REQUEST_RESOURCE_SPANS = tag(1, LENGTH);
  // ResourceSpans
  private static final int RESOURCE_SPANS_RESOURCE = tag(1, LENGTH);
  private static final int RESOURCE_SPANS_SCOPE_SPANS = tag(2, LENGTH);
  // ScopeSpans
  private static final int SCOPE_SPANS_SPANS = tag(2, LENGTH);
  // Resource
  private static final int RESOURCE_ATTRIBUTES = tag(1, LENGTH);
  // Span
  private static final int SPAN_TRACE_ID = tag(1, LENGTH);
  private static final int SPAN_SPAN_ID = tag(2, LENGTH);
  private static final int SPAN_PARENT_SPAN_ID = tag(4, LENGTH);
  private static final int SPAN_NAME = tag(5, LENGTH);
  private static final int SPAN_KIND = tag(6, VARINT);
  private static final int SPAN_START_TIME = tag(7, FIXED64);
  private static final int SPAN_END_TIME = tag(8, FIXED64);
  private static final int SPAN_ATTRIBUTES = tag(9, LENGTH);
  private static final int SPAN_EVENTS = tag(11, LENGTH);
  private static final int SPAN_STATUS = tag(15, LENGTH);
  // Span.Event
  private static final int EVENT_TIME = tag(1, FIXED64);
  private static final int EVENT_NAME = tag(2, LENGTH);
  private static final int EVENT_ATTRIBUTES = tag(3, LENGTH);
  // Status
  private static final int STATUS_MESSAGE = tag(2, LENGTH);
  private static final int STATUS_CODE = tag(3, VARINT);
  // KeyValue
  private static final int KEY_VALUE_KEY = tag(1, LENGTH);
  private static final int KEY_VALUE_VALUE = tag(2, LENGTH);
  // AnyValue
  private static final int ANY_STRING = tag(1, LENGTH);
  private static final int ANY_BOOL = tag(2, VARINT);
  private static final int ANY_INT = tag(3, VARINT);
  private static final int ANY_DOUBLE = tag(4, FIXED64);
  private static final int ANY_ARRAY = tag(5, LENGTH);
  private static final int ANY_KVLIST = tag(6, LENGTH);
  private static final int ANY_BYTES = tag(7, LENGTH);
  // ArrayValue and KeyValueList
  private static final int LIST_VALUES = tag(1, LENGTH);

  // The value budget charges the BSON size of each part of a value. Thus the budget also limits the
  // stored bytes and the heap of a nested value.
  /** The value budget cost of an int or a double. */
  static final int NUMBER_COST = 8;
  /** The value budget cost of a bool. */
  static final int BOOL_COST = 1;
  /**
   * The value budget cost of each array element and key-value list entry: the type byte and the end
   * of the key. The cost of the key text comes on top.
   */
  static final int ELEMENT_COST = 2;
  /** The value budget cost of an array or a key-value list: the length and the end byte. */
  static final int CONTAINER_COST = 5;
  /** The value budget cost of the length header of a nested string or byte array. */
  static final int NESTED_HEADER_COST = 5;

  private static final BsonDocumentCodec CODEC = new BsonDocumentCodec();

  private final IngestLimits limits;
  private final AttributePolicy policy;
  private final int maxKeyBytes;

  public OtlpDecoder(IngestLimits limits, AttributePolicy policy) {
    this.limits = Objects.requireNonNull(limits, "limits");
    this.policy = Objects.requireNonNull(policy, "policy");
    // A UTF-16 character needs at most three UTF-8 bytes, and a surrogate pair needs four.
    this.maxKeyBytes = (int) Math.min(Integer.MAX_VALUE, 4L * limits.getMaxAttributeKeyLength());
  }

  private static int tag(int fieldNumber, int wireType) {
    return (fieldNumber << 3) | wireType;
  }

  /** The decoded spans of one request. */
  public static final class Result {
    private final List<SpanRecord> spans;
    private final BitSet truncated;
    private final int rejectedSpans;

    Result(List<SpanRecord> spans, BitSet truncated, int rejectedSpans) {
      this.spans = Collections.unmodifiableList(spans);
      this.truncated = truncated;
      this.rejectedSpans = rejectedSpans;
    }

    /** Returns the valid spans, in request order. */
    public List<SpanRecord> getSpans() {
      return spans;
    }

    /** Returns true if an item limit changed the span at the index. */
    public boolean isTruncated(int index) {
      return truncated.get(index);
    }

    /** Returns the number of valid spans that an item limit changed. */
    public int getTruncatedSpans() {
      return truncated.cardinality();
    }

    /** Returns the number of spans that are not valid. */
    public int getRejectedSpans() {
      return rejectedSpans;
    }
  }

  /**
   * Decodes a request body.
   * @param body      the decompressed body. The decoder reads it to the end.
   * @param principal the ingest principal for every record
   * @throws OtlpDecodeException if the body is not a valid request or has too many spans
   * @throws IOException         if the stream fails, for example at a size limit
   */
  public Result decode(InputStream body, String principal) throws IOException {
    CodedInputStream in = CodedInputStream.newInstance(body);
    Request request = new Request(principal);
    try {
      for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
        if (tag == REQUEST_RESOURCE_SPANS) {
          int old = enter(in);
          readResourceSpans(in, request);
          leave(in, old);
        } else {
          skipField(in, tag);
        }
      }
    } catch (InvalidProtocolBufferException e) {
      throw new OtlpDecodeException(Reason.MALFORMED, e);
    }
    return new Result(request.spans, request.truncated, request.rejected);
  }

  /** The state of one request. */
  private static final class Request {
    private final String principal;
    private final List<SpanRecord> spans = new ArrayList<>();
    private final BitSet truncated = new BitSet();
    private int rejected;
    private int seen;
    private long documentBytes;

    private Request(String principal) {
      this.principal = principal;
    }
  }

  /** The attributes of a span, a resource or an event. */
  private static final class Attributes {
    private final BsonDocument document = new BsonDocument();
    private boolean truncated;
  }

  /** The bytes that a top level attribute value can still use. */
  private static final class Budget {
    private int remaining;
    private boolean truncated;

    private Budget(int remaining) {
      this.remaining = remaining;
    }
  }

  /** A decoded string, with a mark if a limit cut it. */
  private static final class Text {
    private final String value;
    private final boolean truncated;

    private Text(String value, boolean truncated) {
      this.value = value;
      this.truncated = truncated;
    }
  }

  /** One event of a span. */
  private static final class Event {
    private long timeNs;
    private String name = "";
    private RawBsonDocument attributes;
  }

  /**
   * The fields of one span. The fields can come in any order. The resource of the span can come
   * after the span, so the decoder builds the record at the end of the resource spans. The span
   * keeps its documents in the compact BSON form, so a pending span holds little heap.
   */
  private static final class PendingSpan {
    private byte[] traceId;
    private byte[] spanId;
    private byte[] parentSpanId;
    private boolean badParent;
    private String name = "";
    private int kind;
    private long startNs;
    private long endNs;
    private int statusCode;
    private String statusMessage;
    private RawBsonDocument attributes;
    private RawBsonDocument events;
    private boolean truncated;
  }

  private void readResourceSpans(CodedInputStream in, Request request) throws IOException {
    List<PendingSpan> pending = new ArrayList<>();
    RawBsonDocument resourceDocument = SpanRecord.EMPTY_DOCUMENT;
    String service = null;
    boolean resourceTruncated = false;
    for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
      if (tag == RESOURCE_SPANS_RESOURCE) {
        int old = enter(in);
        Attributes resource = readResource(in);
        leave(in, old);
        // The spans of the resource share one document. A record never changes its documents.
        resourceDocument = toRaw(request, resource.document);
        service = serviceName(resource.document);
        resourceTruncated = resource.truncated;
      } else if (tag == RESOURCE_SPANS_SCOPE_SPANS) {
        int old = enter(in);
        readScopeSpans(in, request, pending);
        leave(in, old);
      } else {
        skipField(in, tag);
      }
    }
    for (PendingSpan span : pending) {
      addRecord(request, span, resourceDocument, service, resourceTruncated);
    }
  }

  private Attributes readResource(CodedInputStream in) throws IOException {
    Attributes resource = new Attributes();
    for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
      if (tag == RESOURCE_ATTRIBUTES) {
        int old = enter(in);
        readAttribute(in, resource);
        leave(in, old);
      } else {
        skipField(in, tag);
      }
    }
    return resource;
  }

  private void readScopeSpans(CodedInputStream in, Request request, List<PendingSpan> pending)
    throws IOException {
    for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
      if (tag == SCOPE_SPANS_SPANS) {
        // The count includes spans that are not valid, so a request cannot pass the limit with
        // spans that the server only rejects.
        request.seen++;
        if (request.seen > limits.getMaxSpansPerRequest()) {
          throw new OtlpDecodeException(Reason.TOO_MANY_SPANS);
        }
        int old = enter(in);
        pending.add(readSpan(in, request));
        leave(in, old);
      } else {
        skipField(in, tag);
      }
    }
  }

  private PendingSpan readSpan(CodedInputStream in, Request request) throws IOException {
    PendingSpan span = new PendingSpan();
    Attributes attributes = new Attributes();
    List<Event> events = new ArrayList<>();
    for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
      if (tag == SPAN_TRACE_ID) {
        span.traceId = readId(in, TraceIds.TRACE_ID_BYTES);
      } else if (tag == SPAN_SPAN_ID) {
        span.spanId = readId(in, TraceIds.SPAN_ID_BYTES);
      } else if (tag == SPAN_PARENT_SPAN_ID) {
        // An empty parent id marks a root span. Any length other than zero or eight is an error.
        int length = readLength(in);
        span.badParent = length != 0 && length != TraceIds.SPAN_ID_BYTES;
        span.parentSpanId = span.badParent ? null : in.readRawBytes(length);
        if (span.badParent) {
          in.skipRawBytes(length);
        }
      } else if (tag == SPAN_NAME) {
        Text name = readUtf8(in, limits.getMaxAttributeValueBytes());
        span.name = name.value;
        span.truncated |= name.truncated;
      } else if (tag == SPAN_KIND) {
        span.kind = in.readEnum();
      } else if (tag == SPAN_START_TIME) {
        span.startNs = in.readFixed64();
      } else if (tag == SPAN_END_TIME) {
        span.endNs = in.readFixed64();
      } else if (tag == SPAN_ATTRIBUTES) {
        int old = enter(in);
        readAttribute(in, attributes);
        leave(in, old);
      } else if (tag == SPAN_EVENTS) {
        if (events.size() >= limits.getMaxEventsPerSpan()) {
          span.truncated = true;
          skipField(in, tag);
        } else {
          int old = enter(in);
          events.add(readEvent(in, span, request));
          leave(in, old);
        }
      } else if (tag == SPAN_STATUS) {
        int old = enter(in);
        readStatus(in, span);
        leave(in, old);
      } else {
        skipField(in, tag);
      }
    }
    span.truncated |= attributes.truncated;
    span.attributes = toRaw(request, attributes.document);
    span.events = eventsDocument(request, events);
    return span;
  }

  private Event readEvent(CodedInputStream in, PendingSpan span, Request request)
    throws IOException {
    Event event = new Event();
    Attributes attributes = new Attributes();
    for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
      if (tag == EVENT_TIME) {
        event.timeNs = in.readFixed64();
      } else if (tag == EVENT_NAME) {
        Text name = readUtf8(in, limits.getMaxAttributeValueBytes());
        event.name = name.value;
        span.truncated |= name.truncated;
      } else if (tag == EVENT_ATTRIBUTES) {
        int old = enter(in);
        readAttribute(in, attributes);
        leave(in, old);
      } else {
        skipField(in, tag);
      }
    }
    span.truncated |= attributes.truncated;
    event.attributes = toRaw(request, attributes.document);
    return event;
  }

  private void readStatus(CodedInputStream in, PendingSpan span) throws IOException {
    for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
      if (tag == STATUS_MESSAGE) {
        Text message = readUtf8(in, limits.getMaxAttributeValueBytes());
        span.statusMessage = policy.statusMessage(message.value);
        // As with an attribute value, a hidden message does not mark the span as truncated.
        span.truncated |= message.truncated && !policy.hidesStatusMessage();
      } else if (tag == STATUS_CODE) {
        span.statusCode = in.readEnum();
      } else {
        skipField(in, tag);
      }
    }
  }

  /**
   * Reads one top level KeyValue into the attributes. The policy applies here. A dropped key does
   * not count against the attribute limit. A repeated key replaces the earlier value.
   */
  private void readAttribute(CodedInputStream in, Attributes target) throws IOException {
    Text key = null;
    BsonValue value = BsonNull.VALUE;
    boolean valueTruncated = false;
    for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
      if (tag == KEY_VALUE_KEY) {
        key = readKey(in);
      } else if (tag == KEY_VALUE_VALUE) {
        Budget budget = new Budget(limits.getMaxAttributeValueBytes());
        int old = enter(in);
        value = readAnyValue(in, 0, budget);
        leave(in, old);
        valueTruncated = budget.truncated;
      } else {
        skipField(in, tag);
      }
    }
    String name = key == null ? "" : key.value;
    boolean keyTruncated = key != null && key.truncated;
    if (name.indexOf('\0') >= 0) {
      // A BSON key cannot hold NUL.
      target.truncated = true;
      return;
    }
    if (policy.isDropped(name)) {
      return;
    }
    if (policy.isRedacted(name)) {
      value = new BsonString(TraceServerConfig.REDACTED_VALUE);
      valueTruncated = false;
    }
    target.truncated |= keyTruncated || valueTruncated;
    if (value == null) {
      // The value did not fit in the budget.
      target.truncated = true;
      return;
    }
    if (
      !target.document.containsKey(name)
        && target.document.size() >= limits.getMaxAttributesPerSpan()
    ) {
      target.truncated = true;
      return;
    }
    target.document.put(name, value);
  }

  /**
   * Reads an AnyValue. An empty value becomes BSON null.
   * @return the value, or null if the value does not fit in the budget or is too deep
   */
  private BsonValue readAnyValue(CodedInputStream in, int depth, Budget budget) throws IOException {
    BsonValue value = BsonNull.VALUE;
    for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
      if (tag == ANY_STRING) {
        if (depth > 0 && !charge(budget, NESTED_HEADER_COST)) {
          skipField(in, tag);
          value = null;
        } else {
          Text text = readUtf8(in, budget.remaining);
          budget.remaining -= utf8Length(text.value);
          budget.truncated |= text.truncated;
          value = new BsonString(text.value);
        }
      } else if (tag == ANY_BOOL) {
        boolean b = in.readBool();
        value = charge(budget, BOOL_COST) ? BsonBoolean.valueOf(b) : null;
      } else if (tag == ANY_INT) {
        long n = in.readInt64();
        value = charge(budget, NUMBER_COST) ? new BsonInt64(n) : null;
      } else if (tag == ANY_DOUBLE) {
        double d = in.readDouble();
        value = charge(budget, NUMBER_COST) ? new BsonDouble(d) : null;
      } else if (tag == ANY_ARRAY || tag == ANY_KVLIST) {
        if (depth >= IngestLimits.MAX_VALUE_DEPTH || !charge(budget, CONTAINER_COST)) {
          budget.truncated = true;
          skipField(in, tag);
          value = null;
        } else {
          int old = enter(in);
          value = tag == ANY_ARRAY
            ? readArray(in, depth + 1, budget)
            : readKeyValueList(in, depth + 1, budget);
          leave(in, old);
        }
      } else if (tag == ANY_BYTES) {
        if (depth > 0 && !charge(budget, NESTED_HEADER_COST)) {
          skipField(in, tag);
          value = null;
          continue;
        }
        int length = readLength(in);
        int take = Math.min(length, budget.remaining);
        byte[] bytes = in.readRawBytes(take);
        in.skipRawBytes(length - take);
        budget.remaining -= take;
        budget.truncated |= take < length;
        value = new BsonBinary(bytes);
      } else {
        skipField(in, tag);
      }
    }
    return value;
  }

  private static boolean charge(Budget budget, int cost) {
    if (budget.remaining < cost) {
      budget.truncated = true;
      return false;
    }
    budget.remaining -= cost;
    return true;
  }

  private BsonArray readArray(CodedInputStream in, int depth, Budget budget) throws IOException {
    BsonArray array = new BsonArray();
    for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
      if (tag == LIST_VALUES) {
        // The key of an array element is its index as text.
        if (!charge(budget, ELEMENT_COST + decimalDigits(array.size()))) {
          skipField(in, tag);
          continue;
        }
        int old = enter(in);
        BsonValue element = readAnyValue(in, depth, budget);
        leave(in, old);
        if (element != null) {
          array.add(element);
        }
      } else {
        skipField(in, tag);
      }
    }
    return array;
  }

  private static int decimalDigits(int n) {
    int digits = 1;
    for (int v = n; v >= 10; v /= 10) {
      digits++;
    }
    return digits;
  }

  private BsonDocument readKeyValueList(CodedInputStream in, int depth, Budget budget)
    throws IOException {
    BsonDocument document = new BsonDocument();
    for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
      if (tag == LIST_VALUES) {
        if (!charge(budget, ELEMENT_COST)) {
          skipField(in, tag);
          continue;
        }
        int old = enter(in);
        readNestedKeyValue(in, depth, budget, document);
        leave(in, old);
      } else {
        skipField(in, tag);
      }
    }
    return document;
  }

  /** Reads one KeyValue inside a value. The key uses the value budget of the attribute. */
  private void readNestedKeyValue(CodedInputStream in, int depth, Budget budget,
    BsonDocument target) throws IOException {
    String key = "";
    BsonValue value = BsonNull.VALUE;
    for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
      if (tag == KEY_VALUE_KEY) {
        Text text = readKey(in);
        key = text.value;
        budget.truncated |= text.truncated;
      } else if (tag == KEY_VALUE_VALUE) {
        int old = enter(in);
        value = readAnyValue(in, depth, budget);
        leave(in, old);
      } else {
        skipField(in, tag);
      }
    }
    if (key.indexOf('\0') >= 0 || value == null || !charge(budget, utf8Length(key))) {
      budget.truncated = true;
      return;
    }
    target.put(key, value);
  }

  /** Reads an attribute key and cuts it to the key length limit. */
  private Text readKey(CodedInputStream in) throws IOException {
    Text text = readUtf8(in, maxKeyBytes);
    int max = limits.getMaxAttributeKeyLength();
    String value = text.value;
    if (value.length() <= max) {
      return text;
    }
    int end = max;
    // Do not split a surrogate pair.
    if (Character.isHighSurrogate(value.charAt(end - 1))) {
      end--;
    }
    return new Text(value.substring(0, end), true);
  }

  /** Reads a span id or a trace id. Returns null if the length is wrong. */
  private static byte[] readId(CodedInputStream in, int expected) throws IOException {
    int length = readLength(in);
    if (length != expected) {
      in.skipRawBytes(length);
      return null;
    }
    return in.readRawBytes(length);
  }

  /**
   * Reads a string field and keeps at most maxBytes UTF-8 bytes of it. The decoder skips the rest
   * of the field and does not hold it in memory. A cut never splits a character. Bytes that are not
   * valid UTF-8 become the replacement character.
   */
  private static Text readUtf8(CodedInputStream in, int maxBytes) throws IOException {
    int length = readLength(in);
    int take = Math.min(length, maxBytes);
    byte[] bytes = in.readRawBytes(take);
    in.skipRawBytes(length - take);
    boolean truncated = take < length;
    int end = truncated ? utf8Boundary(bytes, take) : take;
    // The charset decode replaces each sequence that is not valid.
    String value = StandardCharsets.UTF_8.decode(ByteBuffer.wrap(bytes, 0, end)).toString();
    // A replacement character needs three bytes, so bytes that are not valid can grow.
    if (utf8Length(value) > maxBytes) {
      value = truncateUtf8(value, maxBytes);
      truncated = true;
    }
    return new Text(value, truncated);
  }

  /** Returns the end of the last complete UTF-8 sequence at or before the end. */
  static int utf8Boundary(byte[] bytes, int end) {
    int i = end - 1;
    int continuation = 0;
    while (i >= 0 && continuation < 3 && (bytes[i] & 0xC0) == 0x80) {
      i--;
      continuation++;
    }
    if (i < 0) {
      return end;
    }
    int lead = bytes[i] & 0xFF;
    int needed;
    if (lead >= 0xF0) {
      needed = 4;
    } else if (lead >= 0xE0) {
      needed = 3;
    } else if (lead >= 0xC0) {
      needed = 2;
    } else {
      needed = 1;
    }
    return i + needed > end ? i : end;
  }

  /** Returns the UTF-8 length of a string that has no unpaired surrogates. */
  static int utf8Length(String s) {
    int length = 0;
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c < 0x80) {
        length += 1;
      } else if (c < 0x800) {
        length += 2;
      } else if (Character.isHighSurrogate(c) && i + 1 < s.length()) {
        length += 4;
        i++;
      } else {
        length += 3;
      }
    }
    return length;
  }

  /** Cuts a string to at most maxBytes UTF-8 bytes. The cut never splits a code point. */
  static String truncateUtf8(String s, int maxBytes) {
    int bytes = 0;
    int i = 0;
    while (i < s.length()) {
      int codePoint = s.codePointAt(i);
      int size = codePoint < 0x80 ? 1 : codePoint < 0x800 ? 2 : codePoint < 0x10000 ? 3 : 4;
      if (bytes + size > maxBytes) {
        break;
      }
      bytes += size;
      i += Character.charCount(codePoint);
    }
    return s.substring(0, i);
  }

  private void addRecord(Request request, PendingSpan span, RawBsonDocument resource,
    String service, boolean resourceTruncated) {
    if (
      !TraceIds.isValidTraceId(span.traceId) || !TraceIds.isValidSpanId(span.spanId)
        || span.badParent
    ) {
      request.rejected++;
      return;
    }
    int kind = span.kind >= SpanRecord.KIND_UNSPECIFIED && span.kind <= SpanRecord.KIND_CONSUMER
      ? span.kind
      : SpanRecord.KIND_UNSPECIFIED;
    int status =
      span.statusCode >= SpanRecord.STATUS_UNSET && span.statusCode <= SpanRecord.STATUS_ERROR
        ? span.statusCode
        : SpanRecord.STATUS_UNSET;
    String statusMessage =
      span.statusMessage == null || span.statusMessage.isEmpty() ? null : span.statusMessage;
    SpanRecord record = SpanRecord.newBuilder().setTraceId(span.traceId).setSpanId(span.spanId)
      .setParentSpanId(span.parentSpanId).setService(service).setName(span.name).setKind(kind)
      .setStartNs(span.startNs).setEndNs(span.endNs).setStatus(status, statusMessage)
      .setAttributes(span.attributes).setResource(resource).setEvents(span.events)
      .setIngestPrincipal(request.principal).build();
    if (span.truncated || resourceTruncated) {
      request.truncated.set(request.spans.size());
    }
    request.spans.add(record);
  }

  private RawBsonDocument eventsDocument(Request request, List<Event> events)
    throws RequestTooLargeException {
    if (events.isEmpty()) {
      return null;
    }
    BsonArray array = new BsonArray(new ArrayList<BsonValue>(events.size()));
    long attributeBytes = 0;
    for (Event event : events) {
      array.add(new BsonDocument(SpanRecord.EVENT_NAME, new BsonString(event.name))
        .append(SpanRecord.EVENT_TIME_NS, new BsonInt64(event.timeNs))
        .append(SpanRecord.EVENT_ATTRIBUTES, event.attributes));
      attributeBytes += size(event.attributes);
    }
    RawBsonDocument document =
      new RawBsonDocument(new BsonDocument(SpanRecord.EVENTS_FIELD, array), CODEC);
    // The event attributes already count, so only the rest of the document counts here.
    charge(request, size(document) - attributeBytes);
    return document;
  }

  /** Converts a document to the compact BSON form and charges its size to the request. */
  private RawBsonDocument toRaw(Request request, BsonDocument document)
    throws RequestTooLargeException {
    RawBsonDocument raw =
      document.isEmpty() ? SpanRecord.EMPTY_DOCUMENT : new RawBsonDocument(document, CODEC);
    charge(request, size(raw));
    return raw;
  }

  private static int size(RawBsonDocument document) {
    return document.getByteBuffer().remaining();
  }

  /**
   * Charges stored document bytes to the request. The documents of one request can use at most the
   * decompressed body limit, so a small input cannot fill the heap with documents.
   */
  private void charge(Request request, long bytes) throws RequestTooLargeException {
    request.documentBytes += bytes;
    if (request.documentBytes > limits.getMaxDecompressedBytes()) {
      throw new RequestTooLargeException("The decoded request is larger than the limit");
    }
  }

  private static String serviceName(BsonDocument resource) {
    BsonValue value = resource.get(AttributeKeys.SERVICE_NAME);
    return value != null && value.isString() ? value.asString().getValue() : null;
  }

  private static int readLength(CodedInputStream in) throws IOException {
    int length = in.readRawVarint32();
    if (length < 0) {
      throw new OtlpDecodeException(Reason.MALFORMED);
    }
    return length;
  }

  /** Starts a length-delimited message and returns the old limit. */
  private static int enter(CodedInputStream in) throws IOException {
    return in.pushLimit(readLength(in));
  }

  /**
   * Ends a length-delimited message. The stream decoder ends a message at the limit or at the end
   * of the stream. Thus a message that ends before its limit is truncated.
   */
  private static void leave(CodedInputStream in, int oldLimit) throws IOException {
    if (in.getBytesUntilLimit() != 0) {
      throw new OtlpDecodeException(Reason.MALFORMED);
    }
    in.popLimit(oldLimit);
  }

  /** Skips a field by its wire type. Groups are deprecated and not valid in OTLP. */
  private static void skipField(CodedInputStream in, int tag) throws IOException {
    switch (WireFormat.getTagWireType(tag)) {
      case VARINT:
        in.readRawVarint64();
        break;
      case FIXED64:
        in.skipRawBytes(8);
        break;
      case LENGTH:
        in.skipRawBytes(readLength(in));
        break;
      case FIXED32:
        in.skipRawBytes(4);
        break;
      default:
        throw new OtlpDecodeException(Reason.MALFORMED);
    }
  }
}
