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

import org.apache.hadoop.conf.Configuration;
import org.apache.phoenix.traceserver.TraceServerConfig;

/**
 * The size limits of the ingest listener. Request limits reject a full request. Item limits
 * truncate or drop a part of a span, and the span is still stored.
 */
public final class IngestLimits {

  /**
   * The largest nesting depth of array and key-value list values. The decoder skips a deeper value.
   * The limit keeps the recursion of the decoder short.
   */
  static final int MAX_VALUE_DEPTH = 8;

  private final int maxRequestBytes;
  private final int maxDecompressedBytes;
  private final int maxSpansPerRequest;
  private final int maxAttributesPerSpan;
  private final int maxAttributeKeyLength;
  private final int maxAttributeValueBytes;
  private final int maxEventsPerSpan;

  IngestLimits(int maxRequestBytes, int maxDecompressedBytes, int maxSpansPerRequest,
    int maxAttributesPerSpan, int maxAttributeKeyLength, int maxAttributeValueBytes,
    int maxEventsPerSpan) {
    this.maxRequestBytes = maxRequestBytes;
    this.maxDecompressedBytes = maxDecompressedBytes;
    this.maxSpansPerRequest = maxSpansPerRequest;
    this.maxAttributesPerSpan = maxAttributesPerSpan;
    this.maxAttributeKeyLength = maxAttributeKeyLength;
    this.maxAttributeValueBytes = maxAttributeValueBytes;
    this.maxEventsPerSpan = maxEventsPerSpan;
  }

  /**
   * Reads the limits from the configuration. With no value, a limit has its default.
   * @throws IllegalArgumentException if a value is not a positive int. The message names the key.
   */
  public static IngestLimits fromConfiguration(Configuration conf) {
    return new IngestLimits(
      TraceServerConfig.positiveInt(conf, TraceServerConfig.INGEST_MAX_REQUEST_BYTES_KEY,
        TraceServerConfig.DEFAULT_INGEST_MAX_REQUEST_BYTES),
      TraceServerConfig.positiveInt(conf, TraceServerConfig.INGEST_MAX_DECOMPRESSED_BYTES_KEY,
        TraceServerConfig.DEFAULT_INGEST_MAX_DECOMPRESSED_BYTES),
      TraceServerConfig.positiveInt(conf, TraceServerConfig.INGEST_MAX_SPANS_PER_REQUEST_KEY,
        TraceServerConfig.DEFAULT_INGEST_MAX_SPANS_PER_REQUEST),
      TraceServerConfig.positiveInt(conf, TraceServerConfig.INGEST_MAX_ATTRIBUTES_PER_SPAN_KEY,
        TraceServerConfig.DEFAULT_INGEST_MAX_ATTRIBUTES_PER_SPAN),
      TraceServerConfig.positiveInt(conf, TraceServerConfig.INGEST_MAX_ATTRIBUTE_KEY_LENGTH_KEY,
        TraceServerConfig.DEFAULT_INGEST_MAX_ATTRIBUTE_KEY_LENGTH),
      TraceServerConfig.positiveInt(conf, TraceServerConfig.INGEST_MAX_ATTRIBUTE_VALUE_BYTES_KEY,
        TraceServerConfig.DEFAULT_INGEST_MAX_ATTRIBUTE_VALUE_BYTES),
      TraceServerConfig.positiveInt(conf, TraceServerConfig.INGEST_MAX_EVENTS_PER_SPAN_KEY,
        TraceServerConfig.DEFAULT_INGEST_MAX_EVENTS_PER_SPAN));
  }

  /** Returns the largest request body, as it comes over the network. */
  public int getMaxRequestBytes() {
    return maxRequestBytes;
  }

  /** Returns the largest request body after decompression. */
  public int getMaxDecompressedBytes() {
    return maxDecompressedBytes;
  }

  /** Returns the largest number of spans in one request. */
  public int getMaxSpansPerRequest() {
    return maxSpansPerRequest;
  }

  /** Returns the largest number of attributes of a span, a resource or an event. */
  public int getMaxAttributesPerSpan() {
    return maxAttributesPerSpan;
  }

  /** Returns the largest attribute key, in UTF-16 characters. */
  public int getMaxAttributeKeyLength() {
    return maxAttributeKeyLength;
  }

  /** Returns the largest attribute value, in bytes. Names and messages have the same limit. */
  public int getMaxAttributeValueBytes() {
    return maxAttributeValueBytes;
  }

  /** Returns the largest number of events of a span. */
  public int getMaxEventsPerSpan() {
    return maxEventsPerSpan;
  }
}
