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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

import org.apache.phoenix.thirdparty.com.google.protobuf.CodedOutputStream;
import org.apache.phoenix.thirdparty.com.google.protobuf.WireFormat;

/** Builds OTLP protobuf bytes for tests. Each method writes one field in the given order. */
public final class OtlpEncoder {

  private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
  private final CodedOutputStream out = CodedOutputStream.newInstance(bytes);

  static OtlpEncoder message() {
    return new OtlpEncoder();
  }

  OtlpEncoder varint(int field, long value) {
    try {
      out.writeUInt64(field, value);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return this;
  }

  OtlpEncoder fixed64(int field, long value) {
    try {
      out.writeFixed64(field, value);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return this;
  }

  OtlpEncoder fixed32(int field, int value) {
    try {
      out.writeFixed32(field, value);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return this;
  }

  OtlpEncoder doubleValue(int field, double value) {
    try {
      out.writeDouble(field, value);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return this;
  }

  OtlpEncoder bytes(int field, byte[] value) {
    try {
      out.writeByteArray(field, value);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return this;
  }

  OtlpEncoder string(int field, String value) {
    return bytes(field, value.getBytes(StandardCharsets.UTF_8));
  }

  OtlpEncoder message(int field, OtlpEncoder value) {
    return bytes(field, value.toByteArray());
  }

  /** Writes a raw tag, for wire types that the helpers do not write. */
  OtlpEncoder tag(int field, int wireType) {
    try {
      out.writeTag(field, wireType);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return this;
  }

  /** Writes raw bytes with no tag. */
  OtlpEncoder raw(byte[] value) {
    try {
      out.writeRawBytes(value);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return this;
  }

  public byte[] toByteArray() {
    try {
      out.flush();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return bytes.toByteArray();
  }

  // OTLP messages.

  public static OtlpEncoder request(OtlpEncoder... resourceSpans) {
    OtlpEncoder m = message();
    for (OtlpEncoder r : resourceSpans) {
      m.message(1, r);
    }
    return m;
  }

  public static OtlpEncoder resourceSpans(OtlpEncoder resource, OtlpEncoder... scopeSpans) {
    OtlpEncoder m = message();
    if (resource != null) {
      m.message(1, resource);
    }
    for (OtlpEncoder s : scopeSpans) {
      m.message(2, s);
    }
    return m;
  }

  public static OtlpEncoder resource(OtlpEncoder... attributes) {
    OtlpEncoder m = message();
    for (OtlpEncoder a : attributes) {
      m.message(1, a);
    }
    return m;
  }

  public static OtlpEncoder scopeSpans(OtlpEncoder... spans) {
    OtlpEncoder m = message();
    m.message(1, message().string(1, "scope").string(2, "1.0"));
    for (OtlpEncoder s : spans) {
      m.message(2, s);
    }
    return m;
  }

  /** A span with a trace id, a span id and a name. */
  public static OtlpEncoder span(byte[] traceId, byte[] spanId, String name) {
    return message().bytes(1, traceId).bytes(2, spanId).string(5, name);
  }

  public OtlpEncoder parent(byte[] parentSpanId) {
    return bytes(4, parentSpanId);
  }

  public OtlpEncoder kind(int kind) {
    return varint(6, kind);
  }

  public OtlpEncoder times(long startNs, long endNs) {
    return fixed64(7, startNs).fixed64(8, endNs);
  }

  public OtlpEncoder attribute(OtlpEncoder keyValue) {
    return message(9, keyValue);
  }

  OtlpEncoder event(OtlpEncoder event) {
    return message(11, event);
  }

  public OtlpEncoder status(int code, String text) {
    OtlpEncoder s = message();
    if (text != null) {
      s.string(2, text);
    }
    s.varint(3, code);
    return message(15, s);
  }

  static OtlpEncoder event(long timeNs, String name, OtlpEncoder... attributes) {
    OtlpEncoder m = message().fixed64(1, timeNs).string(2, name);
    for (OtlpEncoder a : attributes) {
      m.message(3, a);
    }
    return m;
  }

  public static OtlpEncoder keyValue(String key, OtlpEncoder value) {
    OtlpEncoder m = message().string(1, key);
    if (value != null) {
      m.message(2, value);
    }
    return m;
  }

  public static OtlpEncoder stringValue(String value) {
    return message().string(1, value);
  }

  static OtlpEncoder boolValue(boolean value) {
    return message().varint(2, value ? 1 : 0);
  }

  public static OtlpEncoder intValue(long value) {
    return message().varint(3, value);
  }

  static OtlpEncoder doubleValue(double value) {
    return message().doubleValue(4, value);
  }

  static OtlpEncoder arrayValue(OtlpEncoder... values) {
    OtlpEncoder list = message();
    for (OtlpEncoder v : values) {
      list.message(1, v);
    }
    return message().message(5, list);
  }

  static OtlpEncoder kvlistValue(OtlpEncoder... keyValues) {
    OtlpEncoder list = message();
    for (OtlpEncoder kv : keyValues) {
      list.message(1, kv);
    }
    return message().message(6, list);
  }

  static OtlpEncoder bytesValue(byte[] value) {
    return message().bytes(7, value);
  }

  static OtlpEncoder emptyValue() {
    return message();
  }

  /** Returns an id of the given length with all bytes set to the value. */
  static byte[] id(int length, int value) {
    byte[] id = new byte[length];
    java.util.Arrays.fill(id, (byte) value);
    return id;
  }

  public static byte[] traceId(int value) {
    return id(16, value);
  }

  public static byte[] spanId(int value) {
    return id(8, value);
  }

  static final int WIRE_GROUP = WireFormat.WIRETYPE_START_GROUP;
}
