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

/**
 * Conversion between the binary trace and span ids and their hexadecimal text. The API and the UI
 * use lowercase hexadecimal text. A valid id has the exact length and is not all zero, as the W3C
 * trace context requires. Error messages do not repeat the input, because the input comes from the
 * network.
 */
public final class TraceIds {

  /** Length of a trace id in bytes. */
  public static final int TRACE_ID_BYTES = 16;

  /** Length of a span id in bytes. */
  public static final int SPAN_ID_BYTES = 8;

  /** Length of a trace id in hexadecimal characters. */
  public static final int TRACE_ID_HEX_LENGTH = TRACE_ID_BYTES * 2;

  /** Length of a span id in hexadecimal characters. */
  public static final int SPAN_ID_HEX_LENGTH = SPAN_ID_BYTES * 2;

  private static final char[] HEX = "0123456789abcdef".toCharArray();

  private TraceIds() {
  }

  /** Returns the lowercase hexadecimal text of the bytes. */
  public static String toHex(byte[] bytes) {
    char[] out = new char[bytes.length * 2];
    for (int i = 0; i < bytes.length; i++) {
      int b = bytes[i] & 0xff;
      out[2 * i] = HEX[b >>> 4];
      out[2 * i + 1] = HEX[b & 0x0f];
    }
    return String.valueOf(out);
  }

  /**
   * Parses a trace id. Uppercase and lowercase digits are both valid.
   * @throws IllegalArgumentException if the text is not a valid trace id
   */
  public static byte[] parseTraceId(String hex) {
    return parse(hex, TRACE_ID_BYTES, "trace id");
  }

  /**
   * Parses a span id. Uppercase and lowercase digits are both valid.
   * @throws IllegalArgumentException if the text is not a valid span id
   */
  public static byte[] parseSpanId(String hex) {
    return parse(hex, SPAN_ID_BYTES, "span id");
  }

  /** Returns true if the bytes are a valid trace id. */
  public static boolean isValidTraceId(byte[] id) {
    return id != null && id.length == TRACE_ID_BYTES && !isAllZero(id);
  }

  /** Returns true if the bytes are a valid span id. */
  public static boolean isValidSpanId(byte[] id) {
    return id != null && id.length == SPAN_ID_BYTES && !isAllZero(id);
  }

  /** Returns true if all bytes are zero. An empty array is all zero. */
  public static boolean isAllZero(byte[] bytes) {
    for (byte b : bytes) {
      if (b != 0) {
        return false;
      }
    }
    return true;
  }

  private static byte[] parse(String hex, int length, String what) {
    if (hex == null || hex.length() != length * 2) {
      throw new IllegalArgumentException(
        "A " + what + " must have " + (length * 2) + " hexadecimal characters");
    }
    byte[] out = new byte[length];
    for (int i = 0; i < length; i++) {
      int high = digit(hex.charAt(2 * i));
      int low = digit(hex.charAt(2 * i + 1));
      if (high < 0 || low < 0) {
        throw new IllegalArgumentException("A " + what + " must have hexadecimal characters only");
      }
      out[i] = (byte) ((high << 4) | low);
    }
    if (isAllZero(out)) {
      throw new IllegalArgumentException("A " + what + " must not be all zero");
    }
    return out;
  }

  private static int digit(char c) {
    if (c >= '0' && c <= '9') {
      return c - '0';
    }
    if (c >= 'a' && c <= 'f') {
      return c - 'a' + 10;
    }
    if (c >= 'A' && c <= 'F') {
      return c - 'A' + 10;
    }
    return -1;
  }
}
