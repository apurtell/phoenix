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

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class AuditTextTest {

  @Test
  public void testSanitize() {
    assertEquals("-", AuditText.sanitize(null));
    assertEquals("", AuditText.sanitize(""));
    assertEquals("CN=a,O=b", AuditText.sanitize("CN=a,O=b"));
    assertEquals("a?b?c?", AuditText.sanitize("a\nb\rc\u0000"));
    StringBuilder longText = new StringBuilder();
    for (int i = 0; i < AuditText.MAX_LENGTH + 10; i++) {
      longText.append('x');
    }
    String cut = AuditText.sanitize(longText.toString());
    assertEquals(AuditText.MAX_LENGTH + 3, cut.length());
    assertEquals("...", cut.substring(AuditText.MAX_LENGTH));
    assertEquals(longText.substring(0, AuditText.MAX_LENGTH),
      AuditText.sanitize(longText.substring(0, AuditText.MAX_LENGTH)));
  }
}
