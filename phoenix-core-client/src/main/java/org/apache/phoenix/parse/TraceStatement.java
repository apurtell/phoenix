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

import java.math.BigDecimal;
import java.sql.SQLException;
import org.apache.phoenix.exception.SQLExceptionCode;
import org.apache.phoenix.exception.SQLExceptionInfo;
import org.apache.phoenix.jdbc.PhoenixStatement.Operation;

public class TraceStatement implements BindableStatement {

  private final boolean traceOn;
  private final double samplingRate;

  public TraceStatement(boolean isOn, double samplingRate) {
    this.traceOn = isOn;
    this.samplingRate = samplingRate;
  }

  @Override
  public int getBindCount() {
    return 0;
  }

  @Override
  public Operation getOperation() {
    return Operation.QUERY;
  }

  public boolean isTraceOn() {
    return traceOn;
  }

  public double getSamplingRate() {
    return samplingRate;
  }

  /**
   * Convert the literal of TRACE ON WITH SAMPLING to a sampling ratio. The parser accepts any
   * literal there, with an optional minus sign. This method rejects values that are not numbers
   * from 0.0 to 1.0.
   * @param value    the value of the literal
   * @param negative whether a minus sign comes before the literal
   * @return the sampling ratio
   * @throws SQLException if the value is not a number from 0.0 to 1.0
   */
  public static double toSamplingRatio(Object value, boolean negative) throws SQLException {
    double ratio = Double.NaN;
    if (value instanceof BigDecimal) {
      BigDecimal decimal = negative ? ((BigDecimal) value).negate() : (BigDecimal) value;
      if (decimal.signum() >= 0 && decimal.compareTo(BigDecimal.ONE) <= 0) {
        ratio = decimal.doubleValue();
      }
    } else if (
      value instanceof Integer || value instanceof Long || value instanceof Double
        || value instanceof Float
    ) {
      double number = ((Number) value).doubleValue();
      ratio = negative ? -number : number;
    }
    if (!(ratio >= 0.0 && ratio <= 1.0)) {
      throw new SQLExceptionInfo.Builder(SQLExceptionCode.INVALID_TRACE_SAMPLING_RATIO)
        .setMessage("Value: " + (negative ? "-" : "") + value).build().buildException();
    }
    return ratio;
  }
}
