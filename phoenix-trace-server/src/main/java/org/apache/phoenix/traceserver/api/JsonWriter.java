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

import java.io.Flushable;
import java.io.IOException;
import java.io.Writer;

/**
 * A small streaming JSON writer for the query API. It writes each token directly to the output, so
 * a large response does not need a second copy in memory.
 * <p>
 * The output is ASCII only. The writer escapes every character that is not printable ASCII. It also
 * escapes the characters {@code < > & '}, so a browser cannot read a JSON response as HTML or
 * script. A lone surrogate becomes U+FFFD.
 * <p>
 * The API sends 64-bit integers as JSON strings, because JavaScript numbers cannot hold every
 * 64-bit value. {@link #value(long)} writes a string. {@link #number(int)} and
 * {@link #number(double)} write JSON numbers.
 */
final class JsonWriter implements Flushable {

  /** The maximum nesting depth of objects and arrays. */
  static final int MAX_DEPTH = 64;

  private static final char[] HEX = "0123456789abcdef".toCharArray();

  private final Writer out;
  private final boolean[] inObject = new boolean[MAX_DEPTH + 1];
  private final boolean[] hasElements = new boolean[MAX_DEPTH + 1];
  private int depth;
  private boolean afterName;
  private boolean done;

  JsonWriter(Writer out) {
    this.out = out;
  }

  /** Returns the current nesting depth. */
  int depth() {
    return depth;
  }

  /** Starts an object. */
  JsonWriter beginObject() throws IOException {
    open(true);
    out.write('{');
    return this;
  }

  /** Ends the current object. */
  JsonWriter endObject() throws IOException {
    close(true);
    out.write('}');
    return this;
  }

  /** Starts an array. */
  JsonWriter beginArray() throws IOException {
    open(false);
    out.write('[');
    return this;
  }

  /** Ends the current array. */
  JsonWriter endArray() throws IOException {
    close(false);
    out.write(']');
    return this;
  }

  /** Writes the name of the next member of the current object. */
  JsonWriter name(String name) throws IOException {
    if (depth == 0 || !inObject[depth] || afterName) {
      throw new IllegalStateException("A name is only valid inside an object, before a value");
    }
    if (hasElements[depth]) {
      out.write(',');
    }
    hasElements[depth] = true;
    writeString(name);
    out.write(':');
    afterName = true;
    return this;
  }

  /** Writes a string value. A null value writes JSON null. */
  JsonWriter value(String value) throws IOException {
    beforeValue();
    if (value == null) {
      out.write("null");
    } else {
      writeString(value);
    }
    return this;
  }

  /** Writes a 64-bit integer as a JSON string. */
  JsonWriter value(long value) throws IOException {
    beforeValue();
    out.write('"');
    out.write(Long.toString(value));
    out.write('"');
    return this;
  }

  /** Writes a 64-bit integer as a JSON string. A null value writes JSON null. */
  JsonWriter value(Long value) throws IOException {
    if (value == null) {
      return nullValue();
    }
    return value(value.longValue());
  }

  /** Writes a boolean value. */
  JsonWriter value(boolean value) throws IOException {
    beforeValue();
    out.write(value ? "true" : "false");
    return this;
  }

  /** Writes a 32-bit integer as a JSON number. */
  JsonWriter number(int value) throws IOException {
    beforeValue();
    out.write(Integer.toString(value));
    return this;
  }

  /**
   * Writes a double as a JSON number. JSON has no value for NaN and the infinities, so the writer
   * writes them as strings.
   */
  JsonWriter number(double value) throws IOException {
    if (Double.isNaN(value) || Double.isInfinite(value)) {
      return value(Double.toString(value));
    }
    beforeValue();
    out.write(Double.toString(value));
    return this;
  }

  /** Writes JSON null. */
  JsonWriter nullValue() throws IOException {
    beforeValue();
    out.write("null");
    return this;
  }

  @Override
  public void flush() throws IOException {
    out.flush();
  }

  private void open(boolean object) throws IOException {
    if (depth == MAX_DEPTH) {
      throw new IllegalStateException("The JSON nesting is deeper than " + MAX_DEPTH);
    }
    beforeValue();
    depth++;
    inObject[depth] = object;
    hasElements[depth] = false;
  }

  private void close(boolean object) {
    if (depth == 0 || inObject[depth] != object || afterName) {
      throw new IllegalStateException("The JSON " + (object ? "object" : "array") + " is not open");
    }
    depth--;
    if (depth == 0) {
      done = true;
    }
  }

  private void beforeValue() throws IOException {
    if (depth == 0) {
      if (done) {
        throw new IllegalStateException("The JSON document is complete");
      }
      if (afterName) {
        throw new IllegalStateException("A name needs an object");
      }
      // A document has one top-level value.
      done = true;
      return;
    }
    if (inObject[depth]) {
      if (!afterName) {
        throw new IllegalStateException("A value inside an object needs a name");
      }
      afterName = false;
      return;
    }
    if (hasElements[depth]) {
      out.write(',');
    }
    hasElements[depth] = true;
  }

  private void writeString(String s) throws IOException {
    out.write('"');
    int n = s.length();
    for (int i = 0; i < n; i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"':
          out.write("\\\"");
          break;
        case '\\':
          out.write("\\\\");
          break;
        case '\n':
          out.write("\\n");
          break;
        case '\r':
          out.write("\\r");
          break;
        case '\t':
          out.write("\\t");
          break;
        case '\b':
          out.write("\\b");
          break;
        case '\f':
          out.write("\\f");
          break;
        case '<':
        case '>':
        case '&':
        case '\'':
          writeEscape(c);
          break;
        default:
          if (c >= 0x20 && c < 0x7f) {
            out.write(c);
          } else if (
            Character.isHighSurrogate(c) && i + 1 < n && Character.isLowSurrogate(s.charAt(i + 1))
          ) {
            writeEscape(c);
            writeEscape(s.charAt(++i));
          } else if (Character.isSurrogate(c)) {
            writeEscape('\ufffd');
          } else {
            writeEscape(c);
          }
          break;
      }
    }
    out.write('"');
  }

  private void writeEscape(char c) throws IOException {
    out.write('\\');
    out.write('u');
    out.write(HEX[(c >> 12) & 0xf]);
    out.write(HEX[(c >> 8) & 0xf]);
    out.write(HEX[(c >> 4) & 0xf]);
    out.write(HEX[c & 0xf]);
  }
}
