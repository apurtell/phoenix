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
package org.apache.phoenix.trace;

import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.phoenix.util.ReadOnlyProps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.apache.phoenix.thirdparty.com.google.common.annotations.VisibleForTesting;

/**
 * Finds the retired tracing properties in a client configuration and logs a deprecation warning.
 * <p>
 * These properties configured the removed trace sink, trace reader and custom trace annotations.
 * These properties are retired, and Phoenix ignores them. The warning names the keys and never
 * their values, because a value can hold sensitive data. A process logs the warning at most once.
 */
public final class RetiredTraceProperties {

  private static final Logger LOGGER = LoggerFactory.getLogger(RetiredTraceProperties.class);

  // The public constants for these keys are removed, so the list holds literal strings.
  private static final List<String> RETIRED_KEYS =
    Collections.unmodifiableList(Arrays.asList("phoenix.trace.enabled", "phoenix.trace.batchSize",
      "phoenix.trace.threadPoolSize", "phoenix.trace.traceBufferSize",
      "phoenix.trace.read.pagesize", "phoenix.trace.statsTableName"));

  private static final String RETIRED_KEY_PREFIX = "phoenix.trace.custom.annotation";

  private static final AtomicBoolean WARNED = new AtomicBoolean();

  // The last services configuration that held no retired key. Many connections share one
  // configuration, so the scan of a clean configuration runs once and not on every connection.
  private static volatile WeakReference<Map<String, String>> lastCleanConfig =
    new WeakReference<>(null);

  private RetiredTraceProperties() {
  }

  /**
   * Log one deprecation warning per process when the connection properties or the services
   * configuration hold a retired tracing property.
   * @param info   the connection properties, or {@code null}
   * @param config the services configuration, or {@code null}
   * @return {@code true} when this call logged the warning
   */
  public static boolean warnIfPresent(Properties info, ReadOnlyProps config) {
    if (WARNED.get()) {
      return false;
    }
    SortedSet<String> found = new TreeSet<>();
    if (info != null) {
      addRetiredKeys(info.stringPropertyNames(), found);
    }
    if (config != null) {
      Map<String, String> configMap = config.asMap();
      if (lastCleanConfig.get() != configMap) {
        SortedSet<String> inConfig = new TreeSet<>();
        addRetiredKeys(configMap.keySet(), inConfig);
        if (inConfig.isEmpty()) {
          lastCleanConfig = new WeakReference<>(configMap);
        }
        found.addAll(inConfig);
      }
    }
    if (!found.isEmpty() && WARNED.compareAndSet(false, true)) {
      LOGGER.warn("The client configuration holds the retired tracing properties {}. Phoenix "
        + "ignores these properties. Tracing now uses OpenTelemetry.", found);
      return true;
    }
    return false;
  }

  /** Forget the earlier warning and the clean configuration, so a test can start fresh. */
  @VisibleForTesting
  static void resetForTest() {
    WARNED.set(false);
    lastCleanConfig = new WeakReference<>(null);
  }

  /**
   * Add the retired tracing keys among the given keys to the result.
   * @param keys   the keys to check
   * @param result the set that receives the retired keys
   */
  @VisibleForTesting
  static void addRetiredKeys(Iterable<String> keys, SortedSet<String> result) {
    for (String key : keys) {
      if (isRetired(key)) {
        result.add(key);
      }
    }
  }

  /** Tell whether a key is a retired tracing property. */
  @VisibleForTesting
  static boolean isRetired(String key) {
    return key != null && (RETIRED_KEYS.contains(key) || key.startsWith(RETIRED_KEY_PREFIX));
  }
}
