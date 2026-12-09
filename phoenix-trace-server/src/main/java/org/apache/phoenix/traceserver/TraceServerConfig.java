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

import java.util.Properties;
import org.apache.hadoop.conf.Configuration;
import org.apache.phoenix.query.QueryServices;

/**
 * Configuration keys and default values of the trace server. The values come from hbase-site.xml on
 * the classpath.
 */
public final class TraceServerConfig {

  /** Number of days that the trace tables keep their data. */
  public static final String RETENTION_DAYS_KEY = "phoenix.traceserver.retention.days";
  public static final int DEFAULT_RETENTION_DAYS = 7;

  /** Path of the file that holds the names and SHA-256 digests of the ingest bearer tokens. */
  public static final String INGEST_TOKENS_FILE_KEY = "phoenix.traceserver.ingest.tokens.file";

  /** JDBC URL that lets the Phoenix driver find the cluster from hbase-site.xml. */
  public static final String DEFAULT_JDBC_URL = "jdbc:phoenix";

  /** Seconds in one day. */
  public static final int SECONDS_PER_DAY = 86400;

  /** The largest retention in days whose value in seconds fits in an int. */
  public static final int MAX_RETENTION_DAYS = Integer.MAX_VALUE / SECONDS_PER_DAY;

  private TraceServerConfig() {
  }

  /**
   * Returns the configured retention in seconds.
   * @throws IllegalArgumentException if the configured value is not a valid number of days
   */
  public static int retentionSeconds(Configuration conf) {
    String value = conf.getTrimmed(RETENTION_DAYS_KEY);
    if (value == null || value.isEmpty()) {
      return retentionDaysToSeconds(DEFAULT_RETENTION_DAYS);
    }
    return retentionDaysToSeconds(parseRetentionDays(value, RETENTION_DAYS_KEY));
  }

  /**
   * Parses a retention value in days.
   * @param value  the text to parse
   * @param source the configuration key or option that supplied the text, for the error message
   * @throws IllegalArgumentException if the text is not a valid number of days
   */
  public static int parseRetentionDays(String value, String source) {
    int days;
    try {
      days = Integer.parseInt(value.trim());
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(
        source + " must be a whole number of days, but the value is '" + value + "'");
    }
    // Validate the value before it becomes seconds.
    retentionDaysToSeconds(days, source);
    return days;
  }

  /**
   * Converts a retention in days to seconds.
   * @throws IllegalArgumentException if the days are not positive or the seconds do not fit in an
   *                                  int
   */
  public static int retentionDaysToSeconds(int days) {
    return retentionDaysToSeconds(days, RETENTION_DAYS_KEY);
  }

  private static int retentionDaysToSeconds(int days, String source) {
    if (days <= 0 || days > MAX_RETENTION_DAYS) {
      throw new IllegalArgumentException(source + " must be between 1 and " + MAX_RETENTION_DAYS
        + " days, but the value is " + days);
    }
    return days * SECONDS_PER_DAY;
  }

  /**
   * Returns the properties for every Phoenix connection that the trace server opens. The trace
   * server never asks for a trace of its own statements, so its writes cannot feed back into the
   * trace tables.
   */
  public static Properties connectionProperties() {
    Properties props = new Properties();
    props.setProperty(QueryServices.TRACING_FREQ_ATTRIB, "never");
    return props;
  }
}
