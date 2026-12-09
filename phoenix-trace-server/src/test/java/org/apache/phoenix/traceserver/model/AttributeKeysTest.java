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

import static org.junit.Assert.assertEquals;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.AttributeType;
import org.apache.phoenix.trace.PhoenixTracing;
import org.junit.Test;

/**
 * The trace server keeps its own copy of the attribute keys that the Phoenix client writes. These
 * tests make sure that the two copies agree.
 */
public class AttributeKeysTest {

  private static void assertKey(AttributeKey<?> client, String server, AttributeType type) {
    assertEquals(client.getKey(), server);
    assertEquals(type, client.getType());
  }

  @Test
  public void testSamplingKeysMatchClient() {
    assertKey(PhoenixTracing.TRACE_REQUESTED, AttributeKeys.TRACE_REQUESTED, AttributeType.BOOLEAN);
    assertKey(PhoenixTracing.TRACE_RATIO, AttributeKeys.TRACE_RATIO, AttributeType.DOUBLE);
  }

  @Test
  public void testStatementKeysMatchClient() {
    assertKey(PhoenixTracing.TRACE_SESSION_ID, AttributeKeys.TRACE_SESSION_ID, AttributeType.LONG);
    assertKey(PhoenixTracing.PHOENIX_USER, AttributeKeys.PHOENIX_USER, AttributeType.STRING);
    assertKey(PhoenixTracing.TENANT_ID, AttributeKeys.TENANT_ID, AttributeType.STRING);
    assertKey(PhoenixTracing.DB_COLLECTION_NAME, AttributeKeys.DB_COLLECTION_NAME,
      AttributeType.STRING);
    assertKey(PhoenixTracing.DB_QUERY_TEXT, AttributeKeys.DB_QUERY_TEXT, AttributeType.STRING);
    assertEquals(PhoenixTracing.ANNOTATION_ATTRIBUTE_PREFIX, AttributeKeys.ANNOTATION_PREFIX);
  }
}
