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

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Scope;
import java.sql.SQLException;
import org.apache.phoenix.iterate.DelegateResultIterator;
import org.apache.phoenix.iterate.ResultIterator;
import org.apache.phoenix.schema.tuple.Tuple;

/**
 * A result iterator that manages an OpenTelemetry span lifecycle. The span is ended when the
 * iterator is closed. Events are added to the span as results are iterated.
 * <p>
 * The span is current during each call to next() and close(), and not between the calls. A scope
 * must close on the thread that opened it, and different threads can call the iterator. The scan
 * tasks copy the current context when they start, so their HBase client spans are children of this
 * span.
 * <p>
 * The span becomes current only when the caller runs in the context that created the iterator. A
 * cursor keeps one iterator for many FETCH statements, and each statement has its own trace. A call
 * from another context keeps that context, so its spans stay in the trace of the caller.
 */
public class TracingIterator extends DelegateResultIterator {

  private final Span span;
  private final SpanContext creator;
  private boolean started;

  /**
   * @param span     the OpenTelemetry span to manage
   * @param iterator delegate iterator
   */
  public TracingIterator(Span span, ResultIterator iterator) {
    super(iterator);
    this.span = span;
    this.creator = Span.current().getSpanContext();
  }

  /** Makes the span current if the caller runs in the context that created this iterator. */
  private Scope enter() {
    return creator.equals(Span.current().getSpanContext()) ? span.makeCurrent() : Scope.noop();
  }

  @Override
  public void close() throws SQLException {
    try (Scope ignored = enter()) {
      super.close();
      span.setStatus(StatusCode.OK);
    } finally {
      span.end();
    }
  }

  @Override
  public Tuple next() throws SQLException {
    if (!started) {
      span.addEvent("First request completed");
      started = true;
    }
    try (Scope ignored = enter()) {
      return super.next();
    }
  }

  @Override
  public String toString() {
    return "TracingIterator [span=" + span + ", started=" + started + "]";
  }
}
