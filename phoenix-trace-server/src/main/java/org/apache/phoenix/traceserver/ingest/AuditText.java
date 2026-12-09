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

/** Makes client texts safe for the audit log. */
final class AuditText {

  /** The longest text in one audit field. */
  static final int MAX_LENGTH = 512;

  private AuditText() {
  }

  /**
   * Makes a text safe for one log line. A control character becomes a question mark, so a client
   * cannot add a false log line. A long text is cut.
   */
  static String sanitize(String text) {
    if (text == null) {
      return "-";
    }
    int length = Math.min(text.length(), MAX_LENGTH);
    StringBuilder sb = new StringBuilder(length + 3);
    for (int i = 0; i < length; i++) {
      char c = text.charAt(i);
      sb.append(Character.isISOControl(c) ? '?' : c);
    }
    if (text.length() > MAX_LENGTH) {
      sb.append("...");
    }
    return sb.toString();
  }
}
