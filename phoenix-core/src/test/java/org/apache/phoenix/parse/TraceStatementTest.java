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
package org.apache.phoenix.parse;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.math.BigDecimal;
import java.sql.SQLException;
import org.apache.phoenix.exception.SQLExceptionCode;
import org.junit.Test;

/**
 * Tests the parsing and the validation of TRACE ON and TRACE OFF.
 */
public class TraceStatementTest {

  private static final double DELTA = 0.0;

  private static TraceStatement parse(String sql) throws SQLException {
    BindableStatement statement = new SQLParser(sql).parseStatement();
    assertTrue(statement.getClass().getName(), statement instanceof TraceStatement);
    return (TraceStatement) statement;
  }

  private static void assertInvalidRatio(String sql) {
    try {
      parse(sql);
      fail("Expected an invalid sampling ratio: " + sql);
    } catch (SQLException e) {
      assertEquals(sql + ": " + e, SQLExceptionCode.INVALID_TRACE_SAMPLING_RATIO.getErrorCode(),
        e.getErrorCode());
      assertEquals(SQLExceptionCode.INVALID_TRACE_SAMPLING_RATIO.getSQLState(), e.getSQLState());
    }
  }

  @Test
  public void testTraceOnWithoutSamplingUsesRatioOne() throws Exception {
    TraceStatement statement = parse("TRACE ON");
    assertTrue(statement.isTraceOn());
    assertEquals(1.0, statement.getSamplingRate(), DELTA);
  }

  @Test
  public void testTraceOff() throws Exception {
    TraceStatement statement = parse("trace off");
    assertFalse(statement.isTraceOn());
  }

  @Test
  public void testValidSamplingRatios() throws Exception {
    assertEquals(0.0, parse("TRACE ON WITH SAMPLING 0").getSamplingRate(), DELTA);
    assertEquals(0.5, parse("TRACE ON WITH SAMPLING 0.5").getSamplingRate(), DELTA);
    assertEquals(1.0, parse("TRACE ON WITH SAMPLING 1").getSamplingRate(), DELTA);
    assertEquals(0.0, parse("TRACE ON WITH SAMPLING 0.0").getSamplingRate(), DELTA);
    assertEquals(1.0, parse("TRACE ON WITH SAMPLING 1.0").getSamplingRate(), DELTA);
    assertEquals(0.1, parse("TRACE ON WITH SAMPLING 1e-1").getSamplingRate(), DELTA);
    assertEquals(0.0, parse("TRACE ON WITH SAMPLING -0").getSamplingRate(), DELTA);
  }

  @Test
  public void testSamplingRatioAboveOneIsInvalid() {
    assertInvalidRatio("TRACE ON WITH SAMPLING 1.5");
    assertInvalidRatio("TRACE ON WITH SAMPLING 2");
    assertInvalidRatio("TRACE ON WITH SAMPLING 1.0000001");
  }

  @Test
  public void testNegativeSamplingRatioIsInvalid() {
    assertInvalidRatio("TRACE ON WITH SAMPLING -0.1");
    assertInvalidRatio("TRACE ON WITH SAMPLING -1");
  }

  @Test
  public void testNonNumericSamplingRatioIsInvalid() {
    assertInvalidRatio("TRACE ON WITH SAMPLING 'abc'");
    assertInvalidRatio("TRACE ON WITH SAMPLING '0.5'");
    assertInvalidRatio("TRACE ON WITH SAMPLING TRUE");
    assertInvalidRatio("TRACE ON WITH SAMPLING NULL");
  }

  @Test
  public void testToSamplingRatio() throws Exception {
    assertEquals(0.25, TraceStatement.toSamplingRatio(new BigDecimal("0.25"), false), DELTA);
    assertEquals(1.0, TraceStatement.toSamplingRatio(Integer.valueOf(1), false), DELTA);
    assertEquals(0.0, TraceStatement.toSamplingRatio(Long.valueOf(0), true), DELTA);
    try {
      TraceStatement.toSamplingRatio(new BigDecimal("0.25"), true);
      fail("A negative ratio is invalid");
    } catch (SQLException e) {
      assertEquals(SQLExceptionCode.INVALID_TRACE_SAMPLING_RATIO.getErrorCode(), e.getErrorCode());
    }
  }
}
