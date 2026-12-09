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

import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.id;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.keyValue;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.request;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.resource;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.resourceSpans;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.scopeSpans;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.span;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.spanId;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.stringValue;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.traceId;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.phoenix.traceserver.ingest.IngestProcessor.Outcome;
import org.apache.phoenix.traceserver.model.AttributeKeys;
import org.apache.phoenix.traceserver.model.ManualClock;
import org.apache.phoenix.traceserver.model.ServerStats;
import org.apache.phoenix.traceserver.model.ServerStats.Counter;
import org.apache.phoenix.traceserver.model.ServerStats.IdentityCounts;
import org.apache.phoenix.traceserver.model.SpanRecord;
import org.apache.phoenix.traceserver.model.SpanSink;
import org.junit.Test;

public class IngestProcessorTest {

  private static final String PRINCIPAL = "token:rs";

  private final ManualClock clock = new ManualClock(1000L);
  private final ServerStats stats = new ServerStats(clock);
  private final FakeSink sink = new FakeSink();

  /** A sink that accepts a set number of spans per offer. */
  private static final class FakeSink implements SpanSink {
    private int capacity = Integer.MAX_VALUE;
    private final List<SpanRecord> accepted = new ArrayList<>();
    private int offers;

    @Override
    public int offer(String ingestPrincipal, List<SpanRecord> spans) {
      offers++;
      int n = Math.min(capacity, spans.size());
      accepted.addAll(spans.subList(0, Math.max(0, n)));
      return n;
    }

    @Override
    public void markDeleted(byte[] traceId) {
      throw new UnsupportedOperationException();
    }
  }

  private IngestProcessor processor(long rate, long burst) {
    IngestLimits limits = new IngestLimits(1 << 20, 1 << 20, 100, 4, 64, 64, 4);
    return new IngestProcessor(new OtlpDecoder(limits, AttributePolicy.NONE),
      new IngestRateLimiter(clock, rate, burst, 16), sink, stats,
      new HashSet<>(Arrays.asList("hbase-regionserver")));
  }

  private IngestProcessor processor() {
    return processor(1000, 1000);
  }

  private static InputStream body(OtlpEncoder request) {
    return new ByteArrayInputStream(request.toByteArray());
  }

  private long count(Counter counter) {
    IdentityCounts counts = stats.snapshot().getIdentities().get(PRINCIPAL);
    return counts == null ? 0 : counts.get(counter);
  }

  private static OtlpEncoder valid(int n) {
    return span(traceId(n), spanId(n), "s" + n).parent(spanId(100));
  }

  private static OtlpEncoder invalid() {
    return span(id(16, 0), spanId(1), "bad");
  }

  private static OtlpEncoder truncated(int n) {
    return span(traceId(n), spanId(n), "t" + n).parent(spanId(100))
      .attribute(keyValue("a", stringValue(new String(new char[100]).replace('\0', 'a'))));
  }

  @Test
  public void testAllSpansAccepted() {
    OtlpEncoder rootServer = span(traceId(1), spanId(1), "root").kind(SpanRecord.KIND_SERVER);
    OtlpEncoder rootService = span(traceId(2), spanId(2), "root2");
    OtlpEncoder rs = resourceSpans(
      resource(keyValue(AttributeKeys.SERVICE_NAME, stringValue("hbase-regionserver"))),
      scopeSpans(rootServer, rootService, truncated(3), valid(4)));
    Outcome outcome = processor().process(PRINCIPAL, body(request(rs)));
    assertEquals(200, outcome.getStatus());
    assertEquals(0, outcome.getBody().length);
    assertEquals(0, outcome.getRetryAfterSeconds());
    assertEquals(4, sink.accepted.size());
    assertEquals(PRINCIPAL, sink.accepted.get(0).getIngestPrincipal());
    assertEquals(1, count(Counter.SPANS_TRUNCATED));
    assertEquals(1, count(Counter.ROOT_SERVER_KIND));
    assertEquals(2, count(Counter.ROOT_SERVER_SERVICE));
    assertEquals(0, count(Counter.SPANS_REJECTED));
    assertEquals(0, count(Counter.REQUESTS_REJECTED));
  }

  @Test
  public void testInvalidSpansGivePartialSuccess() {
    Outcome outcome = processor().process(PRINCIPAL,
      body(request(resourceSpans(null, scopeSpans(valid(1), invalid(), invalid())))));
    assertEquals(200, outcome.getStatus());
    assertArrayEquals(OtlpResponses.exportResponse(2, IngestProcessor.MESSAGE_INVALID_SPANS),
      outcome.getBody());
    assertEquals(1, sink.accepted.size());
    assertEquals(2, count(Counter.SPANS_REJECTED));
  }

  @Test
  public void testOnlyInvalidSpans() {
    Outcome outcome =
      processor().process(PRINCIPAL, body(request(resourceSpans(null, scopeSpans(invalid())))));
    assertEquals(200, outcome.getStatus());
    assertArrayEquals(OtlpResponses.exportResponse(1, IngestProcessor.MESSAGE_INVALID_SPANS),
      outcome.getBody());
    assertEquals(0, sink.offers);
    assertEquals(1, count(Counter.SPANS_REJECTED));
  }

  @Test
  public void testSinkDropsSomeSpans() {
    sink.capacity = 2;
    Outcome outcome = processor().process(PRINCIPAL, body(
      request(resourceSpans(null, scopeSpans(valid(1), valid(2), truncated(3), truncated(4))))));
    assertEquals(200, outcome.getStatus());
    assertArrayEquals(OtlpResponses.exportResponse(2, IngestProcessor.MESSAGE_QUEUE_FULL),
      outcome.getBody());
    // Only accepted spans count as truncated.
    assertEquals(0, count(Counter.SPANS_TRUNCATED));

    outcome = processor().process(PRINCIPAL,
      body(request(resourceSpans(null, scopeSpans(valid(1), valid(2), valid(3), invalid())))));
    assertArrayEquals(
      OtlpResponses.exportResponse(2, IngestProcessor.MESSAGE_INVALID_AND_QUEUE_FULL),
      outcome.getBody());
    assertEquals(1, count(Counter.SPANS_REJECTED));
  }

  @Test
  public void testFullQueueGivesServiceUnavailable() {
    sink.capacity = 0;
    Outcome outcome = processor().process(PRINCIPAL,
      body(request(resourceSpans(null, scopeSpans(valid(1), invalid())))));
    assertEquals(503, outcome.getStatus());
    assertEquals(IngestProcessor.QUEUE_FULL_RETRY_AFTER_SECONDS, outcome.getRetryAfterSeconds());
    assertArrayEquals(OtlpResponses.status(503, IngestProcessor.MESSAGE_QUEUE_FULL),
      outcome.getBody());
    // A retry sends the spans again, so the server does not count them now.
    assertEquals(0, count(Counter.SPANS_REJECTED));
    assertEquals(1, count(Counter.REQUESTS_REJECTED));

    // A sink that returns a value out of range is held to the list.
    sink.capacity = -5;
    assertEquals(503, processor()
      .process(PRINCIPAL, body(request(resourceSpans(null, scopeSpans(valid(1)))))).getStatus());
  }

  @Test
  public void testRateLimit() {
    IngestProcessor processor = processor(1, 2);
    OtlpEncoder two = request(resourceSpans(null, scopeSpans(valid(1), invalid())));
    assertEquals(200, processor.process(PRINCIPAL, body(two)).getStatus());
    Outcome outcome = processor.process(PRINCIPAL, body(two));
    assertEquals(429, outcome.getStatus());
    assertEquals(2, outcome.getRetryAfterSeconds());
    assertArrayEquals(OtlpResponses.status(429, IngestProcessor.MESSAGE_RATE_LIMITED),
      outcome.getBody());
    assertEquals(2, count(Counter.SPANS_RATE_LIMITED));
    assertEquals(1, count(Counter.SPANS_REJECTED));
    assertEquals(1, count(Counter.REQUESTS_REJECTED));
  }

  @Test
  public void testRateLimitCheckBeforeTheBody() {
    IngestProcessor processor = processor(1, 2);
    assertNull(processor.checkRateLimit(PRINCIPAL));
    OtlpEncoder two = request(resourceSpans(null, scopeSpans(valid(1), valid(2))));
    assertEquals(200, processor.process(PRINCIPAL, body(two)).getStatus());
    // The bucket is empty, so the check refuses the request before the body is read.
    Outcome outcome = processor.checkRateLimit(PRINCIPAL);
    assertEquals(429, outcome.getStatus());
    assertEquals(1, outcome.getRetryAfterSeconds());
    assertArrayEquals(OtlpResponses.status(429, IngestProcessor.MESSAGE_RATE_LIMITED),
      outcome.getBody());
    assertEquals(1, count(Counter.REQUESTS_REJECTED));
    assertEquals(0, count(Counter.SPANS_RATE_LIMITED));
    clock.advance(1, TimeUnit.SECONDS);
    assertNull(processor.checkRateLimit(PRINCIPAL));
  }

  @Test
  public void testFullQueueGivesTheSpansBack() {
    IngestProcessor processor = processor(1, 2);
    OtlpEncoder two = request(resourceSpans(null, scopeSpans(valid(1), valid(2))));
    sink.capacity = 0;
    assertEquals(503, processor.process(PRINCIPAL, body(two)).getStatus());
    // The server took no span, so the retry after the queue drains passes the rate limit.
    sink.capacity = Integer.MAX_VALUE;
    assertNull(processor.checkRateLimit(PRINCIPAL));
    assertEquals(200, processor.process(PRINCIPAL, body(two)).getStatus());
    assertEquals(2, sink.accepted.size());
    assertEquals(0, count(Counter.SPANS_RATE_LIMITED));
  }

  @Test
  public void testEmptyRequest() {
    IngestProcessor processor = processor(1, 1);
    for (int i = 0; i < 3; i++) {
      Outcome outcome = processor.process(PRINCIPAL, new ByteArrayInputStream(new byte[0]));
      assertEquals(200, outcome.getStatus());
      assertEquals(0, outcome.getBody().length);
    }
    assertEquals(0, sink.offers);
    assertNull(stats.snapshot().getIdentities().get(PRINCIPAL));
  }

  @Test
  public void testBadBodies() {
    Outcome malformed = processor().process(PRINCIPAL, new ByteArrayInputStream(new byte[] { 0 }));
    assertEquals(400, malformed.getStatus());
    assertArrayEquals(
      OtlpResponses.status(400,
        new OtlpDecodeException(OtlpDecodeException.Reason.MALFORMED).getMessage()),
      malformed.getBody());

    OtlpEncoder many = scopeSpans();
    for (int i = 0; i < 101; i++) {
      many.message(2, valid(1));
    }
    Outcome tooMany = processor().process(PRINCIPAL, body(request(resourceSpans(null, many))));
    assertEquals(400, tooMany.getStatus());
    assertArrayEquals(
      OtlpResponses.status(400,
        new OtlpDecodeException(OtlpDecodeException.Reason.TOO_MANY_SPANS).getMessage()),
      tooMany.getBody());

    byte[] bytes = request(resourceSpans(null, scopeSpans(valid(1)))).toByteArray();
    Outcome tooLarge = processor().process(PRINCIPAL,
      new LimitedInputStream(new ByteArrayInputStream(bytes), 5, "over"));
    assertEquals(413, tooLarge.getStatus());
    assertArrayEquals(OtlpResponses.status(413, IngestProcessor.MESSAGE_TOO_LARGE),
      tooLarge.getBody());

    Outcome broken = processor().process(PRINCIPAL, new InputStream() {
      @Override
      public int read() throws IOException {
        throw new IOException("client data");
      }

      @Override
      public int read(byte[] b, int off, int len) throws IOException {
        throw new IOException("client data");
      }
    });
    assertEquals(400, broken.getStatus());
    assertArrayEquals(OtlpResponses.status(400, IngestProcessor.MESSAGE_UNREADABLE),
      broken.getBody());
    assertEquals(4, count(Counter.REQUESTS_REJECTED));
    assertTrue(sink.accepted.isEmpty());
  }

  @Test
  public void testSlowBodyGetsRequestTimeout() {
    for (IOException failure : new IOException[] {
      new IOException(new TimeoutException("client data")),
      new IOException(new IOException(new TimeoutException())),
      new SocketTimeoutException("client data") }) {
      Outcome slow = processor().process(PRINCIPAL, new InputStream() {
        @Override
        public int read() throws IOException {
          throw failure;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
          throw failure;
        }
      });
      assertEquals(408, slow.getStatus());
      assertArrayEquals(OtlpResponses.status(408, IngestProcessor.MESSAGE_TIMEOUT), slow.getBody());
    }
    assertEquals(3, count(Counter.REQUESTS_REJECTED));
    assertTrue(sink.accepted.isEmpty());
    assertFalse(IngestProcessor.isTimeout(new IOException("closed")));
    assertFalse(IngestProcessor.isTimeout(null));
    // The search of the causes stops after a few levels.
    Throwable deep = new TimeoutException();
    for (int i = 0; i < 5; i++) {
      deep = new IOException(deep);
    }
    assertFalse(IngestProcessor.isTimeout(deep));
  }

  @Test
  public void testRejectCountsUnderTheIdentity() {
    Outcome outcome = processor().reject(PRINCIPAL, 404, "nothing here", 0);
    assertEquals(404, outcome.getStatus());
    assertArrayEquals(OtlpResponses.status(404, "nothing here"), outcome.getBody());
    assertEquals(1, count(Counter.REQUESTS_REJECTED));
    assertEquals(Collections.singleton(PRINCIPAL), stats.snapshot().getIdentities().keySet());
  }
}
