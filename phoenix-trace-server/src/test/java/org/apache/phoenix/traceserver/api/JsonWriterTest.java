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
import static org.junit.Assert.fail;

import java.io.IOException;
import java.io.StringWriter;
import org.junit.Test;

/** Tests the streaming JSON writer. */
public class JsonWriterTest {

  private final StringWriter out = new StringWriter();
  private final JsonWriter json = new JsonWriter(out);

  private static String text(String value) throws IOException {
    StringWriter w = new StringWriter();
    new JsonWriter(w).value(value).flush();
    return w.toString();
  }

  @Test
  public void testObjectsArraysAndScalars() throws IOException {
    json.beginObject();
    json.name("s").value("x").name("n").value((String) null);
    json.name("l").value(Long.MAX_VALUE).name("bl").value(Long.valueOf(-5)).name("nl")
      .value((Long) null);
    json.name("b").value(true).name("f").value(false).name("i").number(42);
    json.name("d").number(1.5).name("nan").number(Double.NaN).name("inf")
      .number(Double.POSITIVE_INFINITY);
    json.name("a").beginArray().number(1).nullValue().beginObject().endObject().beginArray()
      .endArray().endArray();
    json.endObject();
    json.flush();
    assertEquals("{\"s\":\"x\",\"n\":null,\"l\":\"9223372036854775807\",\"bl\":\"-5\",\"nl\":null,"
      + "\"b\":true,\"f\":false,\"i\":42,\"d\":1.5,\"nan\":\"NaN\",\"inf\":\"Infinity\","
      + "\"a\":[1,null,{},[]]}", out.toString());
    assertEquals(0, json.depth());
  }

  @Test
  public void testEscaping() throws IOException {
    assertEquals("\"a\\\"b\\\\c\"", text("a\"b\\c"));
    assertEquals("\"\\n\\r\\t\\b\\f\"", text("\n\r\t\b\f"));
    assertEquals("\"\\u003cscript\\u003e\\u0026\\u0027\"", text("<script>&'"));
    assertEquals("\"\\u0000\\u001f\\u007f\\u00e9\\u2028\"", text("\u0000\u001f\u007f\u00e9\u2028"));
    assertEquals("\"\\ud83d\\ude00\"", text("\ud83d\ude00"));
    assertEquals("\"\\ufffdx\\ufffd\"", text("\ud83dx\ude00"));
    assertEquals("\"\\ufffd\"", text("\ud83d"));
    assertEquals("\"/ok\"", text("/ok"));
  }

  private interface Step {
    void run(JsonWriter w) throws IOException;
  }

  private static void expectMisuse(Step step) throws IOException {
    JsonWriter w = new JsonWriter(new StringWriter());
    try {
      step.run(w);
      fail("expected IllegalStateException");
    } catch (IllegalStateException e) {
      // Expected.
    }
  }

  @Test
  public void testMisuseThrows() throws IOException {
    expectMisuse(w -> w.name("x"));
    expectMisuse(w -> w.beginArray().name("x"));
    expectMisuse(w -> w.beginObject().value("x"));
    expectMisuse(w -> w.beginObject().name("a").name("b"));
    expectMisuse(w -> w.beginObject().endArray());
    expectMisuse(w -> w.beginArray().endObject());
    expectMisuse(w -> w.endObject());
    expectMisuse(w -> w.beginObject().name("a").endObject());
    expectMisuse(w -> w.value("x").value("y"));
    expectMisuse(w -> w.beginObject().endObject().beginObject());
    expectMisuse(w -> {
      for (int i = 0; i <= JsonWriter.MAX_DEPTH; i++) {
        w.beginArray();
      }
    });
  }

  @Test
  public void testMaximumDepthIsAllowed() throws IOException {
    for (int i = 0; i < JsonWriter.MAX_DEPTH; i++) {
      json.beginArray();
    }
    assertEquals(JsonWriter.MAX_DEPTH, json.depth());
    for (int i = 0; i < JsonWriter.MAX_DEPTH; i++) {
      json.endArray();
    }
    assertEquals(0, json.depth());
  }
}
