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
package org.apache.phoenix.traceserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.regex.PatternSyntaxException;
import org.junit.Test;

public class PatternListTest {

  @Test
  public void testEmptyValues() {
    assertSame(PatternList.EMPTY, PatternList.compile("k", null, true));
    assertSame(PatternList.EMPTY, PatternList.compile("k", "", true));
    assertSame(PatternList.EMPTY, PatternList.compile("k", " ,\n ,", true));
    assertTrue(PatternList.EMPTY.isEmpty());
    assertFalse(PatternList.EMPTY.matchesAny("anything"));
    assertEquals("[]", PatternList.EMPTY.toString());
  }

  @Test
  public void testCommaAndLineSeparators() {
    PatternList list = PatternList.compile("k", " db\\.query\\.text ,\n secret\\..*\r\n", true);
    assertEquals(2, list.size());
    assertFalse(list.isEmpty());
    assertTrue(list.matchesAny("db.query.text"));
    assertTrue(list.matchesAny("secret.key"));
    assertFalse(list.matchesAny("my.db.query.text"));
    assertFalse(list.matchesAny("db.query.text.extra"));
    assertTrue(list.toString().contains("secret"));
  }

  @Test
  public void testLineSeparatorsOnly() {
    PatternList list =
      PatternList.compile("k", "CN=rs[0-9]+,OU=hbase,O=example\nCN=gateway,O=example", false);
    assertEquals(2, list.size());
    assertTrue(list.matchesAny("CN=rs12,OU=hbase,O=example"));
    assertTrue(list.matchesAny("CN=gateway,O=example"));
    assertFalse(list.matchesAny("CN=evil,CN=rs1,OU=hbase,O=example"));
  }

  @Test
  public void testBadPatternNamesKey() {
    try {
      PatternList.compile("phoenix.traceserver.attributes.drop", "ok\n(bad", true);
      fail("Expected a rejection");
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("phoenix.traceserver.attributes.drop"));
      assertTrue(e.getMessage(), e.getMessage().contains("(bad"));
      assertTrue(e.getCause() instanceof PatternSyntaxException);
    }
  }
}
