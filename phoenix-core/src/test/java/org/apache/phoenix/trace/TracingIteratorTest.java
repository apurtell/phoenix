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

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.apache.phoenix.iterate.DelegateResultIterator;
import org.apache.phoenix.iterate.ResultIterator;
import org.apache.phoenix.schema.tuple.Tuple;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Tests when a {@link TracingIterator} makes its span current, against an in-memory SDK.
 */
public class TracingIteratorTest {

  private InMemoryTracingSdk sdk;

  @Before
  public void setUp() {
    sdk = InMemoryTracingSdk.install();
  }

  @After
  public void tearDown() {
    sdk.close();
  }

  /** A delegate that records the current span of each call. */
  private static final class RecordingIterator extends DelegateResultIterator {
    final List<SpanContext> nextContexts = new ArrayList<>();
    final List<SpanContext> closeContexts = new ArrayList<>();

    RecordingIterator() {
      super(ResultIterator.EMPTY_ITERATOR);
    }

    @Override
    public Tuple next() throws SQLException {
      nextContexts.add(Span.current().getSpanContext());
      return null;
    }

    @Override
    public void close() throws SQLException {
      closeContexts.add(Span.current().getSpanContext());
    }
  }

  private static Span startRoot(String name) {
    return PhoenixTracing.getTracer().spanBuilder(name).setNoParent()
      .setAttribute(PhoenixTracing.TRACE_REQUESTED, true)
      .setAttribute(PhoenixTracing.TRACE_RATIO, 1.0).startSpan();
  }

  @Test
  public void testSpanIsCurrentInTheCreatingContext() throws Exception {
    Span root = startRoot("statement");
    assertTrue(root.isRecording());
    RecordingIterator delegate = new RecordingIterator();
    Span execute;
    TracingIterator iterator;
    try (Scope ignored = root.makeCurrent()) {
      execute = PhoenixTracing.createSpan(PhoenixTracing.QUERY_EXECUTE_SPAN);
      iterator = new TracingIterator(execute, delegate);
      iterator.next();
      iterator.next();
      iterator.close();
    } finally {
      root.end();
    }
    assertEquals(2, delegate.nextContexts.size());
    for (SpanContext context : delegate.nextContexts) {
      assertEquals(execute.getSpanContext(), context);
    }
    assertEquals(execute.getSpanContext(), delegate.closeContexts.get(0));
    // No scope stays open after the calls.
    assertFalse(Span.current().getSpanContext().isValid());
  }

  /**
   * A cursor keeps one iterator for many statements. A later statement keeps its own context, so
   * its spans do not go into the trace of the statement that created the iterator.
   */
  @Test
  public void testSpanIsNotCurrentInAnotherContext() throws Exception {
    Span first = startRoot("first.fetch");
    RecordingIterator delegate = new RecordingIterator();
    Span execute;
    TracingIterator iterator;
    try (Scope ignored = first.makeCurrent()) {
      execute = PhoenixTracing.createSpan(PhoenixTracing.QUERY_EXECUTE_SPAN);
      iterator = new TracingIterator(execute, delegate);
      iterator.next();
    } finally {
      first.end();
    }
    Span second = startRoot("second.fetch");
    try (Scope ignored = second.makeCurrent()) {
      iterator.next();
      iterator.close();
    } finally {
      second.end();
    }
    // A call with no current span also keeps its context.
    iterator.next();

    assertEquals(3, delegate.nextContexts.size());
    assertEquals(execute.getSpanContext(), delegate.nextContexts.get(0));
    assertEquals(second.getSpanContext(), delegate.nextContexts.get(1));
    assertFalse(delegate.nextContexts.get(2).isValid());
    assertEquals(second.getSpanContext(), delegate.closeContexts.get(0));

    List<SpanData> executes = sdk.getFinishedSpans(PhoenixTracing.QUERY_EXECUTE_SPAN);
    assertEquals(1, executes.size());
    assertEquals(first.getSpanContext().getSpanId(), executes.get(0).getParentSpanId());
  }
}
