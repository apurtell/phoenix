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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.util.Arrays;
import org.junit.Test;
import org.slf4j.Logger;

/** Tests the audit log records. */
public class AuditLogTest {

  @Test
  public void testRecords() {
    Logger logger = mock(Logger.class);
    AuditLog audit = new AuditLog(logger);
    audit.read("alice", "/api/traces");
    verify(logger).info(anyString(), eq("alice"), eq("/api/traces"));
    audit.denied("bob\nforged", 403, "/api/status", "not an admin");
    verify(logger).warn(anyString(), eq("bob?forged"), eq(403), eq("/api/status"),
      eq("not an admin"));
    audit.authenticationFailed(401, "/", null);
    verify(logger).warn(anyString(), eq(401), eq("/"), eq("-"));
    audit.deleted("alice", "trace", "ab", 1, 2);
    verify(logger).info(anyString(), eq("alice"), eq("trace"), eq("ab"), eq(1L), eq(2L));
    audit.deleteFailed("alice", "session", "7", 3, 4);
    verify(logger).warn(anyString(), eq("alice"), eq("session"), eq("7"), eq(3L), eq(4L));
  }

  @Test
  public void testClean() {
    assertEquals("-", AuditLog.clean(null));
    assertEquals("a?b?c", AuditLog.clean("a\u00e9b\u0001c"));
    char[] longValue = new char[AuditLog.MAX_VALUE_LENGTH + 10];
    Arrays.fill(longValue, 'x');
    String cleaned = AuditLog.clean(new String(longValue));
    assertEquals(AuditLog.MAX_VALUE_LENGTH + 3, cleaned.length());
    assertTrue(cleaned.endsWith("..."));
    assertNotNull(new AuditLog());
  }
}
