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

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.TracerProvider;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import org.apache.phoenix.job.JobManager.JobCallable;
import org.apache.phoenix.monitoring.TaskExecutionMetricsHolder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.apache.phoenix.thirdparty.com.google.common.base.Preconditions;

/**
 * Central tracing facade for Apache Phoenix using OpenTelemetry. All methods are no-ops with zero
 * overhead when no OpenTelemetry SDK is configured.
 * <p>
 * Adapted from Apache HBase's {@code org.apache.hadoop.hbase.trace.TraceUtil} (HBASE-22120). The
 * span helpers, the future and runnable wrappers, and the throwing functional interfaces are taken
 * from it largely verbatim.
 * @see <a href="https://issues.apache.org/jira/browse/PHOENIX-5215">PHOENIX-5215</a>
 */
public final class PhoenixTracing {

  private static final Logger LOGGER = LoggerFactory.getLogger(PhoenixTracing.class);

  private static final String INSTRUMENTATION_NAME = "org.apache.phoenix";

  /**
   * True when the client asks for this trace. The {@code phoenix} sampler reads it on root spans
   * only.
   */
  public static final AttributeKey<Boolean> TRACE_REQUESTED =
    AttributeKey.booleanKey("phoenix.trace.requested");

  /**
   * The sampling ratio, from 0.0 to 1.0, that the {@code phoenix} sampler applies to a requested
   * root span.
   */
  public static final AttributeKey<Double> TRACE_RATIO =
    AttributeKey.doubleKey("phoenix.trace.ratio");

  /** The session id that TRACE ON makes. It groups the statement traces of one session. */
  public static final AttributeKey<Long> TRACE_SESSION_ID =
    AttributeKey.longKey("phoenix.trace.session.id");

  /** The short user name of the principal of the connection. */
  public static final AttributeKey<String> PHOENIX_USER = AttributeKey.stringKey("phoenix.user");

  /** The tenant id of the connection, when the connection has a tenant. */
  public static final AttributeKey<String> TENANT_ID = AttributeKey.stringKey("phoenix.tenant.id");

  /** The logical Phoenix name of the target table. The key comes from the semantic conventions. */
  public static final AttributeKey<String> DB_COLLECTION_NAME =
    AttributeKey.stringKey("db.collection.name");

  /** The SQL text of the statement. Phoenix records it only on request. */
  public static final AttributeKey<String> DB_QUERY_TEXT = AttributeKey.stringKey("db.query.text");

  /** The prefix of the span attributes that carry custom connection annotations. */
  public static final String ANNOTATION_ATTRIBUTE_PREFIX = "phoenix.annotation.";

  /** The root span of a query. It stays open until the result set closes. */
  public static final String STATEMENT_QUERY_SPAN = "phoenix.statement.query";

  /** The root span of a mutation or a DDL statement. */
  public static final String STATEMENT_EXECUTE_SPAN = "phoenix.statement.execute";

  /** The span of an explicit commit. */
  public static final String CONNECTION_COMMIT_SPAN = "phoenix.connection.commit";

  /** The span of an explicit rollback. */
  public static final String CONNECTION_ROLLBACK_SPAN = "phoenix.connection.rollback";

  /** The span of the scans of one table in a query. The table is in {@link #DB_COLLECTION_NAME}. */
  public static final String QUERY_EXECUTE_SPAN = "phoenix.query.execute";

  /**
   * The span of the mutation writes to one table in a commit. The table is in
   * {@link #DB_COLLECTION_NAME}.
   */
  public static final String MUTATION_BATCH_WRITE_SPAN = "phoenix.mutation.batch.write";

  /** The span of a retry of the mutation writes to one table. A metadata cache miss causes it. */
  public static final String MUTATION_BATCH_RETRY_SPAN = "phoenix.mutation.batch.retry";

  private PhoenixTracing() {
  }

  /**
   * Returns the global tracer for Phoenix. The tracer is obtained from {@link GlobalOpenTelemetry}
   * on each call (the OTel SDK caches it internally, so there is no performance penalty). This
   * avoids issues with eager initialization when the SDK has not been configured yet.
   */
  public static Tracer getTracer() {
    return GlobalOpenTelemetry.getTracer(INSTRUMENTATION_NAME);
  }

  /**
   * Create a {@link SpanKind#INTERNAL} span. This is the default for most Phoenix operations (query
   * compilation, mutation processing, index maintenance, etc.).
   * <p>
   * The span is parented to the current one where there is one, and is a root span otherwise.
   * Server side it is always a child, because HBase makes an IPC span current around coprocessor
   * execution. Client side Phoenix runs in the application's JVM, so it is the root unless the
   * application is itself instrumented. That root is what gets trace context onto the RPC and links
   * the query to the HBase side spans.
   */
  public static Span createSpan(String name) {
    return createSpan(name, SpanKind.INTERNAL);
  }

  /**
   * Create a span with the given {@code kind}. Note that OpenTelemetry expects at most one
   * {@link SpanKind#CLIENT} span and one {@link SpanKind#SERVER} span per traced request, so use
   * this with caution for kinds other than {@link SpanKind#INTERNAL}.
   */
  private static Span createSpan(String name, SpanKind kind) {
    return getTracer().spanBuilder(name).setSpanKind(kind).startSpan();
  }

  /**
   * Create a {@link SpanKind#CLIENT} span. Use this for outgoing RPC calls from Phoenix client to
   * HBase (e.g., scan requests, mutation commits).
   */
  public static Span createClientSpan(String name) {
    return createSpan(name, SpanKind.CLIENT);
  }

  /**
   * Create a {@link SpanKind#SERVER} span from a remote context. Use this for operations that
   * originate from a remote call, such as coprocessor endpoints. The parent context is typically
   * extracted from RPC headers.
   */
  public static Span createRemoteSpan(String name, Context ctx) {
    return getTracer().spanBuilder(name).setParent(ctx).setSpanKind(SpanKind.SERVER).startSpan();
  }

  /**
   * Start the root span of a statement or a transaction operation. The span is
   * {@link SpanKind#CLIENT}.
   * <p>
   * All initial attributes go on the span builder before the span starts, so the sampler sees them.
   * The sampling attributes have an effect only on a true root.
   * <p>
   * The parent is the current context. When the calling thread has a valid span, the new span is
   * its child. The child follows the sampling decision of its parent. An instrumented host
   * application can supply such a span. Otherwise the new span is the root of a new trace.
   * <p>
   * Tracing must never fail a statement. If the tracing runtime fails, this method logs the
   * failure. It then returns the invalid span, which does nothing.
   * @param name       the low cardinality name of the span
   * @param attributes the initial attributes, or {@code null} for none
   * @return the started span. The caller must end it.
   */
  public static Span startRootSpan(String name, Attributes attributes) {
    try {
      SpanBuilder builder =
        getTracer().spanBuilder(name).setSpanKind(SpanKind.CLIENT).setParent(Context.current());
      if (attributes != null && !attributes.isEmpty()) {
        builder.setAllAttributes(attributes);
      }
      return builder.startSpan();
    } catch (RuntimeException e) {
      LOGGER.debug("Cannot start the span {}", name, e);
      return Span.getInvalid();
    }
  }

  /**
   * Start the span of a transaction operation, such as a commit or a rollback. When a span is
   * current, the new span is a plain child. An example is the root span of a statement that commits
   * in autocommit mode. Otherwise the operation is a unit of work of its own. The new span is then
   * a root span with the attributes from the supplier, as a statement root span is.
   * @param name       the low cardinality name of the span
   * @param attributes supplies the root attributes. It runs only when the span is a root.
   * @return the started span. The caller must end it.
   */
  public static Span startSpanOrRoot(String name, Supplier<Attributes> attributes) {
    if (Span.current().getSpanContext().isValid()) {
      return createSpan(name);
    }
    return startRootSpan(name, attributes);
  }

  /**
   * Start the root span of a statement or a transaction operation, as
   * {@link #startRootSpan(String, Attributes)} does. The attributes come from a supplier. If the
   * supplier fails, the span starts without attributes, so a tracing failure never fails the
   * statement. Without an SDK the span keeps no attributes, so the supplier does not run.
   */
  public static Span startRootSpan(String name, Supplier<Attributes> attributes) {
    if (GlobalOpenTelemetry.getTracerProvider() == TracerProvider.noop()) {
      return startRootSpan(name, (Attributes) null);
    }
    Attributes rootAttributes;
    try {
      rootAttributes = attributes.get();
    } catch (RuntimeException e) {
      LOGGER.debug("Cannot build the attributes of the span {}", name, e);
      rootAttributes = null;
    }
    return startRootSpan(name, rootAttributes);
  }

  /**
   * Whether a trace is already being recorded on this thread. Use it to skip work that exists only
   * to populate a span, such as building attribute values.
   * <p>
   * This asks whether a trace is already running, not whether one ought to be started. It is a
   * cheap guard for a few hot call sites, not a global policy: {@link #createSpan} always starts a
   * span, so most call sites create one regardless of what this returns.
   * <p>
   * Sampling belongs to the OpenTelemetry SDK. Phoenix only asks for traces. TRACE ON and the
   * {@code phoenix.trace.frequency} property put sampling attributes on statement root spans. A
   * sampler such as {@code phoenix} reads them.
   * @return {@code true} if the current span is recording, {@code false} if tracing is off or no
   *         SDK is configured.
   */
  public static boolean isRecording() {
    return Span.current().isRecording();
  }

  /**
   * Record an exception on the given span and set its status to {@link StatusCode#ERROR}. The
   * status description is the exception message, or the exception class name when the message is
   * null or empty.
   */
  public static void setError(Span span, Throwable error) {
    span.recordException(error);
    // The status description gives the failure reason directly. A reader does not have to open
    // the exception event.
    span.setStatus(StatusCode.ERROR, describeError(error));
  }

  private static String describeError(Throwable error) {
    if (error == null) {
      return "";
    }
    String message = error.getMessage();
    return message == null || message.isEmpty() ? error.getClass().getName() : message;
  }

  /**
   * Trace the execution of a synchronous operation that may throw. Creates a span, runs the
   * operation, and automatically handles success/error status and span lifecycle.
   *
   * <pre>
   * PhoenixTracing.trace(() -&gt; {
   *   doSomeWork();
   * }, "phoenix.operation.name");
   * </pre>
   */
  public static <T extends Throwable> void trace(ThrowingRunnable<T> runnable, String spanName)
    throws T {
    trace(runnable, () -> createSpan(spanName));
  }

  /**
   * Trace the execution of a synchronous operation that may throw, using a custom span supplier.
   * This allows callers to customize the span (e.g., set attributes before starting).
   */
  public static <T extends Throwable> void trace(ThrowingRunnable<T> runnable,
    Supplier<Span> spanSupplier) throws T {
    Span span = spanSupplier.get();
    try (Scope ignored = span.makeCurrent()) {
      runnable.run();
      span.setStatus(StatusCode.OK);
    } catch (Throwable e) {
      setError(span, e);
      throw e;
    } finally {
      span.end();
    }
  }

  /**
   * Trace the execution of a synchronous operation that returns a value and may throw.
   *
   * <pre>
   * QueryPlan plan = PhoenixTracing.trace(() -&gt; {
   *   return compiler.compile(sql);
   * }, "phoenix.query.compile");
   * </pre>
   */
  public static <R, T extends Throwable> R trace(ThrowingCallable<R, T> callable, String spanName)
    throws T {
    return trace(callable, () -> createSpan(spanName));
  }

  /**
   * Trace the execution of a synchronous operation that returns a value and may throw, using a
   * custom span supplier.
   */
  public static <R, T extends Throwable> R trace(ThrowingCallable<R, T> callable,
    Supplier<Span> spanSupplier) throws T {
    Span span = spanSupplier.get();
    try (Scope ignored = span.makeCurrent()) {
      R result = callable.call();
      span.setStatus(StatusCode.OK);
      return result;
    } catch (Throwable e) {
      setError(span, e);
      throw e;
    } finally {
      span.end();
    }
  }

  /**
   * Trace an asynchronous operation that returns a {@link CompletableFuture}. The span is ended
   * when the future completes (either successfully or with an error).
   *
   * <pre>
   * CompletableFuture&lt;Result&gt; future = PhoenixTracing.tracedFuture(() -&gt; {
   *   return asyncOperation();
   * }, "phoenix.async.operation");
   * </pre>
   */
  public static <T> CompletableFuture<T> tracedFuture(Supplier<CompletableFuture<T>> action,
    String spanName) {
    return tracedFuture(action, () -> createSpan(spanName));
  }

  /**
   * Trace an asynchronous operation that returns a {@link CompletableFuture}, using a custom span
   * supplier.
   */
  public static <T> CompletableFuture<T> tracedFuture(Supplier<CompletableFuture<T>> action,
    Supplier<Span> spanSupplier) {
    Span span = spanSupplier.get();
    try (Scope ignored = span.makeCurrent()) {
      CompletableFuture<T> future = action.get();
      endSpan(future, span);
      return future;
    }
  }

  /**
   * Wrap the provided {@link Runnable} in a traced {@link Runnable}. The returned runnable will
   * create a span, execute the original runnable, and end the span.
   */
  public static Runnable tracedRunnable(Runnable runnable, String spanName) {
    return tracedRunnable(runnable, () -> createSpan(spanName));
  }

  /**
   * Wrap the provided {@link Runnable} in a traced {@link Runnable}, using a custom span supplier.
   */
  public static Runnable tracedRunnable(Runnable runnable, Supplier<Span> spanSupplier) {
    return () -> {
      Span span = spanSupplier.get();
      try (Scope ignored = span.makeCurrent()) {
        runnable.run();
        span.setStatus(StatusCode.OK);
      } finally {
        span.end();
      }
    };
  }

  /**
   * Wrap a {@link Callable} with the current OpenTelemetry context. This ensures that the trace
   * context is propagated when the callable is executed in a different thread (e.g., in a thread
   * pool for parallel scans).
   * <p>
   * If the callable implements {@link JobCallable}, the returned wrapper also implements
   * {@link JobCallable} so that {@link org.apache.phoenix.job.JobManager.JobFutureTask} can extract
   * the job ID and {@link TaskExecutionMetricsHolder} for request-level metrics collection.
   *
   * <pre>
   * Callable&lt;Result&gt; wrapped = PhoenixTracing.wrap(myCallable);
   * executor.submit(wrapped); // trace context is preserved
   * </pre>
   */
  @SuppressWarnings("unchecked")
  public static <V> Callable<V> wrap(Callable<V> callable) {
    if (callable instanceof JobCallable) {
      return wrapJobCallable((JobCallable<V>) callable);
    }
    return Context.current().wrap(callable);
  }

  /**
   * Wrap a {@link JobCallable} with the current OpenTelemetry context while preserving the
   * {@link JobCallable} interface. This is critical because
   * {@link org.apache.phoenix.job.JobManager.JobFutureTask} uses {@code instanceof JobCallable} to
   * extract the {@link TaskExecutionMetricsHolder} for request-level metrics (e.g.,
   * {@code TASK_EXECUTED_COUNTER}, {@code TASK_EXECUTION_TIME}).
   */
  private static <V> JobCallable<V> wrapJobCallable(JobCallable<V> callable) {
    Context context = Context.current();
    return new JobCallable<V>() {
      @Override
      public V call() throws Exception {
        try (Scope ignored = context.makeCurrent()) {
          return callable.call();
        }
      }

      @Override
      public Object getJobId() {
        return callable.getJobId();
      }

      @Override
      public TaskExecutionMetricsHolder getTaskExecutionMetric() {
        return callable.getTaskExecutionMetric();
      }
    };
  }

  /**
   * Wrap a {@link Runnable} with the current OpenTelemetry context. This ensures that the trace
   * context is propagated when the runnable is executed in a different thread.
   */
  public static Runnable wrap(Runnable runnable) {
    return Context.current().wrap(runnable);
  }

  /**
   * Finish the span when the given future completes. Sets {@link StatusCode#OK} on success, or
   * records the exception and sets {@link StatusCode#ERROR} on failure.
   */
  private static void endSpan(CompletableFuture<?> future, Span span) {
    future.whenComplete((resp, error) -> {
      if (error != null) {
        setError(span, error);
      } else {
        span.setStatus(StatusCode.OK);
      }
      span.end();
    });
  }

  /**
   * Parse a TRACE ON/OFF option string from the SQL grammar.
   * @param traceOption the option string, expected to be "ON" or "OFF" (case-insensitive)
   * @return {@code true} if tracing should be enabled, {@code false} otherwise
   * @throws IllegalArgumentException if the option is not recognized
   */
  public static boolean isTraceOn(String traceOption) {
    Preconditions.checkNotNull(traceOption, "traceOption must not be null");
    if (traceOption.equalsIgnoreCase("ON")) {
      return true;
    }
    if (traceOption.equalsIgnoreCase("OFF")) {
      return false;
    }
    throw new IllegalArgumentException("Unknown tracing option: " + traceOption);
  }

  /**
   * A {@link Runnable}-like interface that may throw a checked exception.
   * @param <T> the type of {@link Throwable} that can be thrown
   */
  @FunctionalInterface
  public interface ThrowingRunnable<T extends Throwable> {
    void run() throws T;
  }

  /**
   * A {@link Callable}-like interface that may throw a checked exception.
   * @param <R> the result type
   * @param <T> the type of {@link Throwable} that can be thrown
   */
  @FunctionalInterface
  public interface ThrowingCallable<R, T extends Throwable> {
    R call() throws T;
  }
}
