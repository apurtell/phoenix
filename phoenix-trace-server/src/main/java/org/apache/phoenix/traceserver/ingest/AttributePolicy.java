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

import java.util.Objects;
import org.apache.hadoop.conf.Configuration;
import org.apache.phoenix.traceserver.PatternList;
import org.apache.phoenix.traceserver.TraceServerConfig;

/**
 * The operator policy for attribute keys. The server does not store a dropped attribute. A redacted
 * attribute keeps its key, and its value becomes {@link TraceServerConfig#REDACTED_VALUE}. Drop has
 * priority over redact. The policy applies to the top level keys of span, resource and event
 * attributes. It applies after key truncation, so a pattern matches the key that the server stores.
 * <p>
 * The span status message of an error span often repeats the exception message of the exception
 * event. Thus the status message follows the rule for {@link #EXCEPTION_MESSAGE_KEY}. A drop rule
 * removes the status message, and a redact rule replaces it with the redacted value.
 */
public final class AttributePolicy {

  /** A policy that keeps every attribute. */
  public static final AttributePolicy NONE =
    new AttributePolicy(PatternList.EMPTY, PatternList.EMPTY);

  /** The event attribute key whose rule also applies to the span status message. */
  public static final String EXCEPTION_MESSAGE_KEY = "exception.message";

  private final PatternList drop;
  private final PatternList redact;

  AttributePolicy(PatternList drop, PatternList redact) {
    this.drop = Objects.requireNonNull(drop, "drop");
    this.redact = Objects.requireNonNull(redact, "redact");
  }

  /**
   * Reads the policy from the configuration.
   * @throws IllegalArgumentException if a pattern does not compile. The message names the key.
   */
  public static AttributePolicy fromConfiguration(Configuration conf) {
    return new AttributePolicy(TraceServerConfig.attributeDropPatterns(conf),
      TraceServerConfig.attributeRedactPatterns(conf));
  }

  /** Returns true if the server must not store the attribute. */
  public boolean isDropped(String key) {
    return !drop.isEmpty() && drop.matchesAny(key);
  }

  /** Returns true if the server must hide the value of the attribute. */
  public boolean isRedacted(String key) {
    return !redact.isEmpty() && redact.matchesAny(key);
  }

  /** Returns true if the policy drops or redacts the span status message. */
  public boolean hidesStatusMessage() {
    return isDropped(EXCEPTION_MESSAGE_KEY) || isRedacted(EXCEPTION_MESSAGE_KEY);
  }

  /**
   * Returns the span status message that the server stores. The result is null when the rule for
   * the exception message drops the key. It is the redacted value when that rule redacts the key.
   * An empty or absent message stays as it is, so the policy does not make a message from nothing.
   */
  public String statusMessage(String message) {
    if (message == null || message.isEmpty()) {
      return message;
    }
    if (isDropped(EXCEPTION_MESSAGE_KEY)) {
      return null;
    }
    if (isRedacted(EXCEPTION_MESSAGE_KEY)) {
      return TraceServerConfig.REDACTED_VALUE;
    }
    return message;
  }
}
