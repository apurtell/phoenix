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

import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import org.apache.phoenix.traceserver.model.ServerStats;
import org.apache.phoenix.traceserver.model.ServerStats.Counter;
import org.apache.phoenix.traceserver.model.SpanRecord;
import org.apache.phoenix.traceserver.model.SpanSink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Processes the body of one authenticated ingest request. The order is decode, rate limit, count
 * and offer to the sink. The result is an HTTP outcome that the servlet sends.
 * <p>
 * The span counters change only for a request that passes the rate limit and that the sink does not
 * refuse as a whole. Thus the counters do not count a span again when an exporter retries a request
 * after 429 or 503. The truncated and root span counters count only the spans that the sink
 * accepts. Root spans with the server kind or a server service name break the client sampling
 * contract. The server counts them for each identity and still stores them.
 */
public final class IngestProcessor {

  private static final Logger LOGGER = LoggerFactory.getLogger(IngestProcessor.class);

  /** The Retry-After value, in seconds, when the sink queue is full. */
  static final long QUEUE_FULL_RETRY_AFTER_SECONDS = 5;

  static final String MESSAGE_TOO_LARGE = "The request body is larger than the server accepts";
  static final String MESSAGE_UNREADABLE = "The request body cannot be read";
  static final String MESSAGE_TIMEOUT = "The request body did not arrive in time";
  static final String MESSAGE_RATE_LIMITED = "The span rate limit of the identity is exceeded";
  static final String MESSAGE_QUEUE_FULL = "The server span queue is full";
  static final String MESSAGE_INVALID_SPANS =
    "Spans without a valid trace id, span id or parent span id were rejected";
  static final String MESSAGE_INVALID_AND_QUEUE_FULL =
    "Spans without valid ids were rejected, and the server span queue is full";

  private final OtlpDecoder decoder;
  private final IngestRateLimiter rateLimiter;
  private final SpanSink sink;
  private final ServerStats stats;
  private final Set<String> serverServiceNames;

  public IngestProcessor(OtlpDecoder decoder, IngestRateLimiter rateLimiter, SpanSink sink,
    ServerStats stats, Set<String> serverServiceNames) {
    this.decoder = Objects.requireNonNull(decoder, "decoder");
    this.rateLimiter = Objects.requireNonNull(rateLimiter, "rateLimiter");
    this.sink = Objects.requireNonNull(sink, "sink");
    this.stats = Objects.requireNonNull(stats, "stats");
    this.serverServiceNames = Objects.requireNonNull(serverServiceNames, "serverServiceNames");
  }

  /** The HTTP result of a request. */
  public static final class Outcome {
    private final int status;
    private final byte[] body;
    private final long retryAfterSeconds;

    Outcome(int status, byte[] body, long retryAfterSeconds) {
      this.status = status;
      this.body = body;
      this.retryAfterSeconds = retryAfterSeconds;
    }

    /** Returns the HTTP status. */
    public int getStatus() {
      return status;
    }

    /** Returns a copy of the protobuf body. */
    public byte[] getBody() {
      return body.clone();
    }

    /** Returns the Retry-After value in seconds, or 0 for no header. */
    public long getRetryAfterSeconds() {
      return retryAfterSeconds;
    }
  }

  /**
   * Checks the rate limit before the servlet reads the body. An identity with an empty bucket
   * cannot pass with any span count, so the server does not spend work on the body.
   * @return a 429 outcome, or null if the request can go on
   */
  public Outcome checkRateLimit(String principal) {
    long retryAfter = rateLimiter.retryAfterIfEmpty(principal);
    return retryAfter > 0 ? reject(principal, 429, MESSAGE_RATE_LIMITED, retryAfter) : null;
  }

  /**
   * Decodes and handles one request body.
   * @param principal the authenticated and allowed ingest identity
   * @param body      the decompressed body, with the size limits applied
   */
  public Outcome process(String principal, InputStream body) {
    OtlpDecoder.Result result;
    try {
      result = decoder.decode(body, principal);
    } catch (RequestTooLargeException e) {
      return reject(principal, 413, MESSAGE_TOO_LARGE, 0);
    } catch (OtlpDecodeException e) {
      return reject(principal, 400, e.getMessage(), 0);
    } catch (IOException e) {
      return unreadable(principal, e);
    }
    List<SpanRecord> spans = result.getSpans();
    int invalid = result.getRejectedSpans();
    int total = spans.size() + invalid;
    if (total == 0) {
      return new Outcome(200, OtlpResponses.exportResponse(0, null), 0);
    }
    long retryAfter = rateLimiter.tryAcquire(principal, total);
    if (retryAfter > 0) {
      stats.add(principal, Counter.SPANS_RATE_LIMITED, total);
      return reject(principal, 429, MESSAGE_RATE_LIMITED, retryAfter);
    }
    int accepted = 0;
    if (!spans.isEmpty()) {
      accepted = Math.max(0, Math.min(spans.size(), sink.offer(principal, spans)));
      if (accepted == 0) {
        // The server stores none of the spans, so the retry must not pay for them again.
        rateLimiter.release(principal, total);
        return reject(principal, 503, MESSAGE_QUEUE_FULL, QUEUE_FULL_RETRY_AFTER_SECONDS);
      }
    }
    stats.add(principal, Counter.SPANS_REJECTED, invalid);
    countAccepted(principal, result, accepted);
    int dropped = spans.size() - accepted;
    String message = null;
    if (invalid > 0 && dropped > 0) {
      message = MESSAGE_INVALID_AND_QUEUE_FULL;
    } else if (invalid > 0) {
      message = MESSAGE_INVALID_SPANS;
    } else if (dropped > 0) {
      message = MESSAGE_QUEUE_FULL;
    }
    return new Outcome(200, OtlpResponses.exportResponse((long) invalid + dropped, message), 0);
  }

  /**
   * Rejects a request whose body cannot be read. A slow client gets 408. A bad gzip stream or a
   * broken connection gets 400. The message of the failure can hold client data, so the response
   * and the log show only the exception type.
   */
  Outcome unreadable(String principal, IOException e) {
    if (isTimeout(e)) {
      LOGGER.debug("An ingest request body did not arrive in time: {}", e.getClass().getName());
      return reject(principal, 408, MESSAGE_TIMEOUT, 0);
    }
    LOGGER.debug("Cannot read an ingest request body: {}", e.getClass().getName());
    return reject(principal, 400, MESSAGE_UNREADABLE, 0);
  }

  /**
   * Returns true if a read failed because the body did not arrive in time. The HTTP server reports
   * its idle timeout as an I/O error with a timeout as the cause.
   */
  static boolean isTimeout(Throwable t) {
    Throwable c = t;
    for (int depth = 0; c != null && depth < 5; depth++, c = c.getCause()) {
      if (c instanceof TimeoutException || c instanceof SocketTimeoutException) {
        return true;
      }
    }
    return false;
  }

  /**
   * Counts a request that the listener rejects after authentication. The rejection counts under the
   * identity, because only an authenticated and allowed identity comes here.
   */
  Outcome reject(String principal, int status, String message, long retryAfterSeconds) {
    stats.increment(principal, Counter.REQUESTS_REJECTED);
    return new Outcome(status, OtlpResponses.status(status, message), retryAfterSeconds);
  }

  private void countAccepted(String principal, OtlpDecoder.Result result, int accepted) {
    List<SpanRecord> spans = result.getSpans();
    long truncated = 0;
    long serverKind = 0;
    long serverService = 0;
    for (int i = 0; i < accepted; i++) {
      if (result.isTruncated(i)) {
        truncated++;
      }
      SpanRecord span = spans.get(i);
      if (span.isRoot()) {
        if (span.getKind() == SpanRecord.KIND_SERVER) {
          serverKind++;
        }
        if (span.getService() != null && serverServiceNames.contains(span.getService())) {
          serverService++;
        }
      }
    }
    stats.add(principal, Counter.SPANS_TRUNCATED, truncated);
    stats.add(principal, Counter.ROOT_SERVER_KIND, serverKind);
    stats.add(principal, Counter.ROOT_SERVER_SERVICE, serverService);
  }
}
