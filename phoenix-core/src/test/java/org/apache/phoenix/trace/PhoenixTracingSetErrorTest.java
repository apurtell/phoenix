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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.StatusCode;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

/**
 * Tests the error status that {@link PhoenixTracing#setError(Span, Throwable)} sets. The test uses
 * a recording span from the OpenTelemetry API only, so it does not need an SDK.
 */
public class PhoenixTracingSetErrorTest {

  /** A span that keeps the exceptions and the status that it gets. */
  private static final class RecordingSpan implements Span {
    private final List<Throwable> exceptions = new ArrayList<>();
    private StatusCode statusCode = StatusCode.UNSET;
    private String statusDescription;

    @Override
    public <T> Span setAttribute(AttributeKey<T> key, T value) {
      return this;
    }

    @Override
    public Span addEvent(String name, Attributes attributes) {
      return this;
    }

    @Override
    public Span addEvent(String name, Attributes attributes, long timestamp, TimeUnit unit) {
      return this;
    }

    @Override
    public Span setStatus(StatusCode code, String description) {
      statusCode = code;
      statusDescription = description;
      return this;
    }

    @Override
    public Span recordException(Throwable exception, Attributes additionalAttributes) {
      exceptions.add(exception);
      return this;
    }

    @Override
    public Span updateName(String name) {
      return this;
    }

    @Override
    public void end() {
    }

    @Override
    public void end(long timestamp, TimeUnit unit) {
    }

    @Override
    public SpanContext getSpanContext() {
      return SpanContext.getInvalid();
    }

    @Override
    public boolean isRecording() {
      return true;
    }
  }

  @Test
  public void testSetErrorUsesTheExceptionMessage() {
    RecordingSpan span = new RecordingSpan();
    SQLException error = new SQLException("Table undefined. tableName=T");
    PhoenixTracing.setError(span, error);
    assertEquals(StatusCode.ERROR, span.statusCode);
    assertEquals("Table undefined. tableName=T", span.statusDescription);
    assertEquals(1, span.exceptions.size());
    assertSame(error, span.exceptions.get(0));
  }

  @Test
  public void testSetErrorUsesTheClassNameWhenTheMessageIsNull() {
    RecordingSpan span = new RecordingSpan();
    IllegalStateException error = new IllegalStateException();
    PhoenixTracing.setError(span, error);
    assertEquals(StatusCode.ERROR, span.statusCode);
    assertEquals(IllegalStateException.class.getName(), span.statusDescription);
    assertEquals(1, span.exceptions.size());
    assertSame(error, span.exceptions.get(0));
  }

  @Test
  public void testSetErrorUsesTheClassNameWhenTheMessageIsEmpty() {
    RecordingSpan span = new RecordingSpan();
    RuntimeException error = new RuntimeException("");
    PhoenixTracing.setError(span, error);
    assertEquals(StatusCode.ERROR, span.statusCode);
    assertEquals(RuntimeException.class.getName(), span.statusDescription);
    assertEquals(1, span.exceptions.size());
    assertSame(error, span.exceptions.get(0));
  }

  @Test
  public void testSetErrorAcceptsNullError() {
    RecordingSpan span = new RecordingSpan();
    PhoenixTracing.setError(span, null);
    assertEquals(StatusCode.ERROR, span.statusCode);
    assertEquals("", span.statusDescription);
    assertEquals(1, span.exceptions.size());
    assertNull(span.exceptions.get(0));
  }
}
