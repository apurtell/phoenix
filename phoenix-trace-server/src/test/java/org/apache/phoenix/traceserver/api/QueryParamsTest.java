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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Arrays;
import javax.servlet.http.HttpServletResponse;
import org.junit.Test;

/** Tests the strict query string parser. */
public class QueryParamsTest {

  private interface Call {
    void run() throws ApiException;
  }

  private static void expectBadRequest(Call call) {
    try {
      call.run();
      fail("expected a bad request");
    } catch (ApiException e) {
      assertEquals(HttpServletResponse.SC_BAD_REQUEST, e.getStatus());
    }
  }

  @Test
  public void testParsesAndDecodes() throws ApiException {
    QueryParams p = QueryParams.parse("a=x%20y&b=%3Cz%3E&c&&d=", "a", "b", "c", "d", "e");
    assertEquals("x y", p.text("a"));
    assertEquals("<z>", p.text("b"));
    assertTrue(p.has("c"));
    assertNull(p.text("c"));
    assertNull(p.text("d"));
    assertFalse(p.has("e"));
    assertNull(p.text("e"));
  }

  @Test
  public void testEmptyQuery() throws ApiException {
    assertFalse(QueryParams.parse(null, "a").has("a"));
    assertFalse(QueryParams.parse("", "a").has("a"));
    assertEquals(7, QueryParams.parse(null).longValue("x", 0, 10, 7));
  }

  @Test
  public void testRejectsBadQueries() {
    expectBadRequest(() -> QueryParams.parse("zz=1", "a"));
    expectBadRequest(() -> QueryParams.parse("a=1&a=2", "a"));
    expectBadRequest(() -> QueryParams.parse("a=%zz", "a"));
    char[] longQuery = new char[QueryParams.MAX_QUERY_LENGTH + 1];
    Arrays.fill(longQuery, 'a');
    expectBadRequest(() -> QueryParams.parse(new String(longQuery), "a"));
  }

  @Test
  public void testIgnoresTheProxyUserParameter() throws ApiException {
    expectBadRequest(() -> QueryParams.parse("doAs=bob", "a"));
    expectBadRequest(() -> QueryParams.parse("doAs=bob", false, "a"));
    QueryParams p = QueryParams.parse("doAs=bob&DOAS=carol&a=1", true, "a");
    assertEquals("1", p.text("a"));
    assertFalse(p.has("doAs"));
    expectBadRequest(() -> QueryParams.parse("doAsX=bob", true, "a"));
  }

  @Test
  public void testText() throws ApiException {
    char[] longValue = new char[QueryParams.MAX_TEXT_LENGTH + 1];
    Arrays.fill(longValue, 'v');
    QueryParams p =
      QueryParams.parse("a=" + new String(longValue) + "&b=x%0Ay&c=ok", "a", "b", "c");
    expectBadRequest(() -> p.text("a"));
    expectBadRequest(() -> p.text("b"));
    assertEquals("ok", p.text("c"));
  }

  @Test
  public void testNumbers() throws ApiException {
    QueryParams p = QueryParams.parse("a=5&b=x&c=11&d=-1&e=", "a", "b", "c", "d", "e");
    assertEquals(5, p.longValue("a", 0, 10, 0));
    assertEquals(5, p.intValue("a", 0, 10, 0));
    assertEquals(3, p.longValue("e", 0, 10, 3));
    assertEquals(4, p.longValue("missing", 0, 10, 4));
    expectBadRequest(() -> p.longValue("b", 0, 10, 0));
    expectBadRequest(() -> p.longValue("c", 0, 10, 0));
    expectBadRequest(() -> p.longValue("d", 0, 10, 0));
  }

  @Test
  public void testBooleanAndChoice() throws ApiException {
    QueryParams p = QueryParams.parse("t=true&f=false&x=TRUE&c=two&e=", "t", "f", "x", "c", "e");
    assertTrue(p.booleanValue("t", false));
    assertFalse(p.booleanValue("f", true));
    assertTrue(p.booleanValue("e", true));
    expectBadRequest(() -> p.booleanValue("x", false));
    assertEquals("two", p.choice("c", "one", "one", "two"));
    assertEquals("one", p.choice("e", "one", "one", "two"));
    expectBadRequest(() -> p.choice("c", "one", "one", "three"));
  }
}
