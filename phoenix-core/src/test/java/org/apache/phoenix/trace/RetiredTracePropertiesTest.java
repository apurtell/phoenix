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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.SortedSet;
import java.util.TreeSet;
import org.apache.phoenix.query.QueryServicesOptions;
import org.apache.phoenix.util.ReadOnlyProps;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Tests which tracing properties count as retired, and that a process warns about them once.
 */
public class RetiredTracePropertiesTest {

  @Before
  public void setUp() {
    RetiredTraceProperties.resetForTest();
  }

  @After
  public void tearDown() {
    RetiredTraceProperties.resetForTest();
  }

  private static ReadOnlyProps config(String... keys) {
    Map<String, String> map = new HashMap<>();
    for (String key : keys) {
      map.put(key, "value");
    }
    return new ReadOnlyProps(map);
  }

  private static Properties info(String... keys) {
    Properties info = new Properties();
    for (String key : keys) {
      info.setProperty(key, "secret");
    }
    return info;
  }

  @Test
  public void testDefaultsHoldNoRetiredKey() {
    SortedSet<String> found = new TreeSet<>();
    RetiredTraceProperties.addRetiredKeys(
      QueryServicesOptions.withDefaults().getProps(ReadOnlyProps.EMPTY_PROPS).asMap().keySet(),
      found);
    assertTrue(found.toString(), found.isEmpty());
  }

  @Test
  public void testRetiredKeys() {
    for (String key : new String[] { "phoenix.trace.enabled", "phoenix.trace.batchSize",
      "phoenix.trace.threadPoolSize", "phoenix.trace.traceBufferSize",
      "phoenix.trace.read.pagesize", "phoenix.trace.statsTableName",
      "phoenix.trace.custom.annotation", "phoenix.trace.custom.annotation.app" }) {
      assertTrue(key, RetiredTraceProperties.isRetired(key));
    }
  }

  @Test
  public void testLiveKeysAreNotRetired() {
    for (String key : new String[] { "phoenix.trace.frequency",
      "phoenix.trace.probability.threshold", "phoenix.trace.statement.text.enabled",
      "phoenix.annotation.app", "phoenix.trace", "phoenix.trace.enabled.x", null }) {
      assertFalse(String.valueOf(key), RetiredTraceProperties.isRetired(key));
    }
  }

  @Test
  public void testAddRetiredKeysKeepsOnlyRetiredKeys() {
    SortedSet<String> found = new TreeSet<>();
    RetiredTraceProperties
      .addRetiredKeys(Arrays.asList("phoenix.trace.frequency", "phoenix.trace.threadPoolSize",
        "phoenix.trace.custom.annotation.k", "hbase.zookeeper.quorum"), found);
    assertEquals(new TreeSet<>(
      Arrays.asList("phoenix.trace.custom.annotation.k", "phoenix.trace.threadPoolSize")), found);
  }

  @Test
  public void testCleanConfigurationDoesNotWarn() {
    ReadOnlyProps clean = config("phoenix.trace.frequency", "hbase.zookeeper.quorum");
    assertFalse(RetiredTraceProperties.warnIfPresent(info("phoenix.annotation.app"), clean));
    assertFalse(RetiredTraceProperties.warnIfPresent(null, null));
    assertFalse(RetiredTraceProperties.warnIfPresent(new Properties(), ReadOnlyProps.EMPTY_PROPS));
  }

  @Test
  public void testRetiredConnectionPropertyWarnsOnce() {
    ReadOnlyProps clean = config("phoenix.trace.frequency");
    assertTrue(RetiredTraceProperties.warnIfPresent(info("phoenix.trace.batchSize"), clean));
    assertFalse(RetiredTraceProperties.warnIfPresent(info("phoenix.trace.batchSize"), clean));
    assertFalse(
      RetiredTraceProperties.warnIfPresent(info(), config("phoenix.trace.threadPoolSize")));
  }

  @Test
  public void testRetiredConfigurationPropertyWarnsOnce() {
    ReadOnlyProps retired = config("phoenix.trace.custom.annotation.app");
    assertTrue(RetiredTraceProperties.warnIfPresent(null, retired));
    assertFalse(RetiredTraceProperties.warnIfPresent(null, retired));
  }

  @Test
  public void testCleanConfigurationIsRememberedButInfoIsAlwaysChecked() {
    ReadOnlyProps clean = config("hbase.zookeeper.quorum");
    assertFalse(RetiredTraceProperties.warnIfPresent(info(), clean));
    // The same clean configuration with a retired connection property still warns.
    assertTrue(RetiredTraceProperties.warnIfPresent(info("phoenix.trace.enabled"), clean));
  }
}
