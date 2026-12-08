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
package org.apache.phoenix.trace.sampler;

import io.opentelemetry.sdk.autoconfigure.spi.ConfigProperties;
import io.opentelemetry.sdk.autoconfigure.spi.ConfigurationException;
import io.opentelemetry.sdk.autoconfigure.spi.traces.ConfigurableSamplerProvider;
import io.opentelemetry.sdk.trace.samplers.Sampler;

/**
 * Makes the {@link PhoenixSampler} available to SDK autoconfiguration under the name
 * {@code phoenix}.
 * <p>
 * The OpenTelemetry Java agent loads this provider from an agent extension jar. An application that
 * uses SDK autoconfiguration loads it from the classpath. The baseline ratio comes from
 * {@code otel.traces.sampler.arg} and is 0.0 when the property is not set. A value that is not a
 * number in [0, 1] causes the SDK configuration to fail, as the built-in {@code traceidratio}
 * sampler does.
 */
public final class PhoenixSamplerProvider implements ConfigurableSamplerProvider {

  /** The sampler name for {@code otel.traces.sampler}. */
  public static final String NAME = "phoenix";

  /** The property that holds the baseline ratio. */
  public static final String SAMPLER_ARG = "otel.traces.sampler.arg";

  /**
   * The baseline when the property is not set. The sampler then drops roots that are not requested.
   */
  public static final double DEFAULT_BASELINE = 0.0d;

  @Override
  public Sampler createSampler(ConfigProperties config) {
    Double configured = config.getDouble(SAMPLER_ARG);
    double baseline = configured == null ? DEFAULT_BASELINE : configured.doubleValue();
    if (!PhoenixSampler.isValidRatio(baseline)) {
      throw new ConfigurationException("Invalid value for property " + SAMPLER_ARG
        + ". Must be a number in [0.0, 1.0]: " + configured);
    }
    return PhoenixSampler.create(baseline);
  }

  @Override
  public String getName() {
    return NAME;
  }
}
