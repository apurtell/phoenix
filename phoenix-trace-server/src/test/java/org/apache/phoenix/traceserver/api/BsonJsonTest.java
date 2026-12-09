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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.bson.BsonArray;
import org.bson.BsonBinary;
import org.bson.BsonBoolean;
import org.bson.BsonDateTime;
import org.bson.BsonDecimal128;
import org.bson.BsonDocument;
import org.bson.BsonDouble;
import org.bson.BsonInt32;
import org.bson.BsonInt64;
import org.bson.BsonNull;
import org.bson.BsonObjectId;
import org.bson.BsonRegularExpression;
import org.bson.BsonString;
import org.bson.BsonUndefined;
import org.bson.RawBsonDocument;
import org.bson.codecs.BsonDocumentCodec;
import org.bson.types.Decimal128;
import org.bson.types.ObjectId;
import org.junit.Test;

/** Tests the conversion of BSON documents to JSON. */
public class BsonJsonTest {

  private static String write(BsonDocument doc, boolean expectedOk) throws IOException {
    StringWriter out = new StringWriter();
    JsonWriter json = new JsonWriter(out);
    assertEquals(expectedOk, BsonJson.write(json, doc));
    json.flush();
    return out.toString();
  }

  static RawBsonDocument raw(BsonDocument doc) {
    return new RawBsonDocument(doc, new BsonDocumentCodec());
  }

  @Test
  public void testTypes() throws IOException {
    BsonDocument doc = new BsonDocument();
    doc.put("s", new BsonString("v<"));
    doc.put("i32", new BsonInt32(7));
    doc.put("i64", new BsonInt64(9007199254740993L));
    doc.put("d", new BsonDouble(2.5));
    doc.put("b", BsonBoolean.TRUE);
    doc.put("n", BsonNull.VALUE);
    doc.put("u", new BsonUndefined());
    doc.put("dec", new BsonDecimal128(Decimal128.parse("1.25")));
    doc.put("bin", new BsonBinary(new byte[] { 1, 2, 3 }));
    doc.put("dt", new BsonDateTime(1234L));
    doc.put("oid", new BsonObjectId(new ObjectId("0123456789abcdef01234567")));
    doc.put("re", new BsonRegularExpression("a.*"));
    BsonArray array = new BsonArray();
    array.add(new BsonInt32(1));
    array.add(new BsonDocument("k", new BsonString("x")));
    doc.put("arr", array);
    assertEquals(
      "{\"s\":\"v\\u003c\",\"i32\":7,\"i64\":\"9007199254740993\",\"d\":2.5,"
        + "\"b\":true,\"n\":null,\"u\":null,\"dec\":\"1.25\",\"bin\":{\"$binary\":\"AQID\"},"
        + "\"dt\":{\"$date\":\"1234\"},\"oid\":{\"$oid\":\"0123456789abcdef01234567\"},"
        + "\"re\":{\"$unsupported\":\"REGULAR_EXPRESSION\"},\"arr\":[1,{\"k\":\"x\"}]}",
      write(doc, true));
  }

  @Test
  public void testNullDocument() throws IOException {
    assertEquals("null", write(null, true));
  }

  @Test
  public void testRawDocument() throws IOException {
    BsonDocument doc = new BsonDocument("a", new BsonDocument("b", new BsonInt64(1)));
    assertEquals("{\"a\":{\"b\":\"1\"}}", write(raw(doc), true));
  }

  @Test
  public void testCorruptDocumentWritesNull() throws IOException {
    BsonDocument doc = new BsonDocument("a", new BsonDocument("b", new BsonString("xyz")));
    ByteBuffer src = raw(doc).getByteBuffer().asNIO();
    byte[] bytes = new byte[src.remaining()];
    src.get(bytes);
    // Make the length of the inner string point past the end of the document.
    ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    boolean changed = false;
    for (int i = 0; i + 4 < bytes.length; i++) {
      if (buf.getInt(i) == 4 && bytes[i + 4] == 'x') {
        buf.putInt(i, 1000);
        changed = true;
      }
    }
    assertTrue(changed);
    assertEquals("null", write(new RawBsonDocument(bytes), false));
  }

  @Test
  public void testDeepNestingIsCut() throws IOException {
    BsonDocument doc = new BsonDocument();
    BsonDocument current = doc;
    for (int i = 0; i < BsonJson.MAX_BSON_DEPTH + 5; i++) {
      BsonDocument next = new BsonDocument();
      current.put("x", next);
      current = next;
    }
    BsonArray deepArray = new BsonArray();
    BsonArray a = deepArray;
    for (int i = 0; i < BsonJson.MAX_BSON_DEPTH + 5; i++) {
      BsonArray next = new BsonArray();
      a.add(next);
      a = next;
    }
    doc.put("y", deepArray);
    String json = write(doc, true);
    assertTrue(json, json.contains("nested too deep"));
    assertFalse(json, json.contains("{}"));
    assertFalse(json, json.contains("[]"));
  }
}
