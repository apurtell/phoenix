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

import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.request;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.resourceSpans;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.scopeSpans;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.span;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.spanId;
import static org.apache.phoenix.traceserver.ingest.OtlpEncoder.traceId;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.zip.CRC32;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipException;
import javax.security.auth.x500.X500Principal;
import javax.servlet.ReadListener;
import javax.servlet.ServletInputStream;
import javax.servlet.ServletOutputStream;
import javax.servlet.WriteListener;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.apache.phoenix.traceserver.IngestTokens;
import org.apache.phoenix.traceserver.PatternList;
import org.apache.phoenix.traceserver.TraceServerConfig.IngestAuthentication;
import org.apache.phoenix.traceserver.ingest.IngestServlet.ContentEncoding;
import org.apache.phoenix.traceserver.model.ManualClock;
import org.apache.phoenix.traceserver.model.ServerStats;
import org.apache.phoenix.traceserver.model.ServerStats.Counter;
import org.apache.phoenix.traceserver.model.SpanRecord;
import org.apache.phoenix.traceserver.model.SpanSink;
import org.junit.Test;
import org.slf4j.Logger;

public class IngestServletTest {

  private static final String TOKEN = "servlet-test-token";
  private static final String CERTIFICATE_ATTRIBUTE = "javax.servlet.request.X509Certificate";

  private final ManualClock clock = new ManualClock(1000L);
  private final ServerStats stats = new ServerStats(clock);
  private final List<SpanRecord> accepted = new ArrayList<>();
  private int capacity = Integer.MAX_VALUE;
  private RuntimeException sinkFailure;

  private final SpanSink sink = new SpanSink() {
    @Override
    public int offer(String ingestPrincipal, List<SpanRecord> spans) {
      if (sinkFailure != null) {
        throw sinkFailure;
      }
      int n = Math.min(capacity, spans.size());
      accepted.addAll(spans.subList(0, n));
      return n;
    }

    @Override
    public void markDeleted(byte[] traceId) {
      throw new UnsupportedOperationException();
    }
  };

  /** A request with a valid token, a valid path, method and content type, and no body. */
  private static final class Request {
    private String path = IngestServlet.TRACES_PATH;
    private String method = "POST";
    private String contentType = IngestServlet.PROTOBUF;
    private List<String> encodings = Collections.emptyList();
    private long contentLength = -1;
    private byte[] body = new byte[0];
    private String authorization = "Bearer " + TOKEN;
    private X509Certificate[] chain;
    private boolean closed;
    // A read failure that the body gives after its bytes, or null.
    private IOException failure;
  }

  /** The recorded response. */
  private static final class Response {
    private final HttpServletResponse mock = mock(HttpServletResponse.class);
    private final ByteArrayOutputStream body = new ByteArrayOutputStream();
  }

  private IngestServlet servlet(IngestAuthentication mode, IngestLimits limits) throws IOException {
    IngestTokens tokens = tokens();
    IngestAuthenticator authenticator =
      new IngestAuthenticator(mode, PatternList.compile("subjects", "CN=allowed", false),
        () -> tokens, stats, mock(Logger.class), clock);
    IngestProcessor processor = new IngestProcessor(new OtlpDecoder(limits, AttributePolicy.NONE),
      new IngestRateLimiter(clock, 1000, 1000, 16), sink, stats, Collections.<String> emptySet());
    return new IngestServlet(authenticator, processor, limits);
  }

  private static IngestTokens tokens() throws IOException {
    Path file = Files.createTempFile("ingest-servlet-", ".tokens");
    try {
      Files.write(file,
        ("rs:" + IngestTokens.sha256Hex(TOKEN) + "\n").getBytes(StandardCharsets.UTF_8));
      return IngestTokens.load(file);
    } finally {
      Files.delete(file);
    }
  }

  private IngestServlet servlet() throws IOException {
    return servlet(IngestAuthentication.MTLS_OR_TOKEN,
      new IngestLimits(1000, 2000, 100, 16, 64, 256, 4));
  }

  private static Response send(IngestServlet servlet, Request r) throws IOException {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getRequestURI()).thenReturn(r.path);
    when(request.getMethod()).thenReturn(r.method);
    when(request.getContentType()).thenReturn(r.contentType);
    when(request.getHeaders("Content-Encoding")).thenReturn(Collections.enumeration(r.encodings));
    when(request.getContentLengthLong()).thenReturn(r.contentLength);
    when(request.getHeader("Authorization")).thenReturn(r.authorization);
    when(request.getRemoteAddr()).thenReturn("10.0.0.1");
    when(request.getAttribute(CERTIFICATE_ATTRIBUTE)).thenReturn(r.chain);
    ByteArrayInputStream in = new ByteArrayInputStream(r.body);
    when(request.getInputStream()).thenReturn(new ServletInputStream() {
      @Override
      public int read() throws IOException {
        int b = in.read();
        if (b < 0 && r.failure != null) {
          throw r.failure;
        }
        return b;
      }

      @Override
      public int read(byte[] b, int off, int len) throws IOException {
        int n = in.read(b, off, len);
        if (n < 0 && r.failure != null) {
          throw r.failure;
        }
        return n;
      }

      @Override
      public boolean isFinished() {
        return in.available() == 0;
      }

      @Override
      public boolean isReady() {
        return true;
      }

      @Override
      public void setReadListener(ReadListener listener) {
        throw new UnsupportedOperationException();
      }

      @Override
      public void close() {
        r.closed = true;
      }
    });
    Response response = new Response();
    when(response.mock.getOutputStream()).thenReturn(new ServletOutputStream() {
      @Override
      public void write(int b) {
        response.body.write(b);
      }

      @Override
      public boolean isReady() {
        return true;
      }

      @Override
      public void setWriteListener(WriteListener listener) {
        throw new UnsupportedOperationException();
      }
    });
    servlet.service(request, response.mock);
    return response;
  }

  private static void assertStatus(Response response, int status, String message) {
    verify(response.mock).setStatus(status);
    verify(response.mock).setContentType(IngestServlet.PROTOBUF);
    verify(response.mock).setHeader("X-Content-Type-Options", "nosniff");
    verify(response.mock).setHeader("Cache-Control", "no-store");
    assertArrayEquals(OtlpResponses.status(status, message), response.body.toByteArray());
    verify(response.mock).setContentLength(response.body.size());
  }

  private static byte[] spans(int n) {
    OtlpEncoder scope = scopeSpans();
    for (int i = 1; i <= n; i++) {
      scope.message(2, span(traceId(i), spanId(i), "s" + i));
    }
    return request(resourceSpans(null, scope)).toByteArray();
  }

  private static byte[] gzip(byte[] data) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
      gz.write(data);
    }
    return out.toByteArray();
  }

  private long rejected(String identity) {
    ServerStats.IdentityCounts counts = stats.snapshot().getIdentities().get(identity);
    return counts == null ? 0 : counts.get(Counter.REQUESTS_REJECTED);
  }

  private static X509Certificate[] chain(String dn) {
    X509Certificate cert = mock(X509Certificate.class);
    when(cert.getSubjectX500Principal()).thenReturn(new X500Principal(dn));
    return new X509Certificate[] { cert };
  }

  @Test
  public void testAcceptedRequest() throws IOException {
    Request r = new Request();
    r.body = spans(2);
    r.contentLength = r.body.length;
    r.contentType = "Application/X-Protobuf; charset=binary";
    r.encodings = Collections.singletonList("identity");
    Response response = send(servlet(), r);
    verify(response.mock).setStatus(200);
    verify(response.mock).setContentLength(0);
    verify(response.mock, never()).setHeader(eq("Retry-After"), anyString());
    assertEquals(0, response.body.size());
    assertEquals(2, accepted.size());
    assertEquals("token:rs", accepted.get(0).getIngestPrincipal());
  }

  @Test
  public void testCertificateIdentity() throws IOException {
    Request r = new Request();
    r.body = spans(1);
    r.chain = chain("CN=allowed");
    r.authorization = null;
    verify(send(servlet(), r).mock).setStatus(200);
    assertEquals("CN=allowed", accepted.get(0).getIngestPrincipal());

    // A certificate attribute of the wrong type is no certificate.
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getAttribute(CERTIFICATE_ATTRIBUTE)).thenReturn("CN=allowed");
    when(request.getRemoteAddr()).thenReturn("10.0.0.1");
    HttpServletResponse response = mock(HttpServletResponse.class);
    ByteArrayOutputStream body = new ByteArrayOutputStream();
    when(response.getOutputStream()).thenReturn(new ServletOutputStream() {
      @Override
      public void write(int b) {
        body.write(b);
      }

      @Override
      public boolean isReady() {
        return true;
      }

      @Override
      public void setWriteListener(WriteListener listener) {
        throw new UnsupportedOperationException();
      }
    });
    servlet().service(request, response);
    verify(response).setStatus(401);
  }

  @Test
  public void testRefusedIdentities() throws IOException {
    Request r = new Request();
    r.authorization = null;
    Response response = send(servlet(), r);
    assertStatus(response, 401, IngestAuthenticator.MESSAGE_UNAUTHENTICATED);
    verify(response.mock).setHeader("WWW-Authenticate", "Bearer");

    r.chain = chain("CN=other");
    response = send(servlet(), r);
    assertStatus(response, 403, IngestAuthenticator.MESSAGE_FORBIDDEN);
    verify(response.mock, never()).setHeader(eq("WWW-Authenticate"), anyString());

    // The mtls mode does not offer the bearer scheme.
    r.chain = null;
    response = send(
      servlet(IngestAuthentication.MTLS, new IngestLimits(1000, 2000, 100, 16, 64, 256, 4)), r);
    assertStatus(response, 401, IngestAuthenticator.MESSAGE_UNAUTHENTICATED);
    verify(response.mock, never()).setHeader(eq("WWW-Authenticate"), anyString());
    assertEquals(3, rejected(ServerStats.UNAUTHENTICATED_IDENTITY));
  }

  @Test
  public void testAuthenticationComesBeforeThePath() throws IOException {
    Request r = new Request();
    r.authorization = "Bearer wrong";
    r.path = "/v1/metrics";
    r.method = "GET";
    assertStatus(send(servlet(), r), 401, IngestAuthenticator.MESSAGE_UNAUTHENTICATED);
  }

  @Test
  public void testRequestChecks() throws IOException {
    IngestServlet servlet = servlet();
    Request r = new Request();
    r.path = "/v1/metrics";
    assertStatus(send(servlet, r), 404, IngestServlet.MESSAGE_NOT_FOUND);

    r = new Request();
    r.method = "GET";
    Response response = send(servlet, r);
    assertStatus(response, 405, IngestServlet.MESSAGE_METHOD);
    verify(response.mock).setHeader("Allow", "POST");

    r = new Request();
    r.contentType = "application/json";
    assertStatus(send(servlet, r), 415, IngestServlet.MESSAGE_CONTENT_TYPE);

    r = new Request();
    r.contentType = null;
    assertStatus(send(servlet, r), 415, IngestServlet.MESSAGE_CONTENT_TYPE);

    r = new Request();
    r.encodings = Collections.singletonList("deflate");
    assertStatus(send(servlet, r), 415, IngestServlet.MESSAGE_CONTENT_ENCODING);

    r = new Request();
    r.encodings = Arrays.asList("gzip", "gzip");
    assertStatus(send(servlet, r), 415, IngestServlet.MESSAGE_CONTENT_ENCODING);

    r = new Request();
    r.contentLength = 1001;
    response = send(servlet, r);
    assertStatus(response, 413, IngestProcessor.MESSAGE_TOO_LARGE);
    verify(response.mock).setHeader("Connection", "close");
    assertEquals(7, rejected("token:rs"));
  }

  @Test
  public void testBodyLimits() throws IOException {
    IngestServlet servlet = servlet();
    // A body with no declared length stops at the compressed limit.
    Request r = new Request();
    r.body = OtlpEncoder.message().bytes(100, new byte[1001]).toByteArray();
    assertStatus(send(servlet, r), 413, IngestProcessor.MESSAGE_TOO_LARGE);

    // A gzip body stops at the decompressed limit.
    r = new Request();
    r.encodings = Collections.singletonList("gzip");
    r.body = gzip(OtlpEncoder.message().bytes(100, new byte[100000]).toByteArray());
    assertTrue(r.body.length < 1000);
    assertStatus(send(servlet, r), 413, IngestProcessor.MESSAGE_TOO_LARGE);
    // The servlet closes the gzip stream also after a refusal.
    assertTrue(r.closed);

    // The gzip header already passes the compressed limit.
    IngestServlet tiny =
      servlet(IngestAuthentication.TOKEN, new IngestLimits(5, 2000, 100, 16, 64, 256, 4));
    r.body = gzip(spans(1));
    assertStatus(send(tiny, r), 413, IngestProcessor.MESSAGE_TOO_LARGE);

    // A body that is not gzip.
    r = new Request();
    r.encodings = Collections.singletonList("GZIP");
    r.body = spans(1);
    assertStatus(send(servlet, r), 400, IngestProcessor.MESSAGE_UNREADABLE);

    // A valid gzip body.
    r.body = gzip(spans(3));
    r.closed = false;
    verify(send(servlet, r).mock).setStatus(200);
    assertEquals(3, accepted.size());
    assertTrue(r.closed);
  }

  /** Returns a gzip body whose header has all optional fields, with a valid header check. */
  private static byte[] gzipWithFields(byte[] data) throws IOException {
    byte[] plain = gzip(data);
    ByteArrayOutputStream header = new ByteArrayOutputStream();
    header.write(new byte[] { 0x1f, (byte) 0x8b, 8, 0x1e, 0, 0, 0, 0, 0, (byte) 0xff });
    header.write(new byte[] { 3, 0, 'a', 'b', 'c' });
    header.write("name\0comment\0".getBytes(StandardCharsets.US_ASCII));
    CRC32 crc = new CRC32();
    crc.update(header.toByteArray());
    int check = (int) crc.getValue() & 0xffff;
    header.write(check & 0xff);
    header.write(check >>> 8);
    header.write(plain, 10, plain.length - 10);
    return header.toByteArray();
  }

  private static void assertBadHeader(byte[] body, Class<? extends IOException> type) {
    try {
      IngestServlet.checkGzipHeader(new ByteArrayInputStream(body));
      fail("The gzip header must be refused");
    } catch (IOException e) {
      assertEquals(type, e.getClass());
    }
  }

  @Test
  public void testGzipHeaderCheck() throws IOException {
    byte[] data = spans(2);
    byte[] full = gzipWithFields(data);
    try (GZIPInputStream in =
      new GZIPInputStream(IngestServlet.checkGzipHeader(new ByteArrayInputStream(full)))) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[256];
      for (int n = in.read(buf); n >= 0; n = in.read(buf)) {
        out.write(buf, 0, n);
      }
      assertArrayEquals(data, out.toByteArray());
    }
    byte[] plain = gzip(data);
    byte[] magic = plain.clone();
    magic[1] = (byte) 0x8c;
    assertBadHeader(magic, ZipException.class);
    byte[] method = plain.clone();
    method[2] = 7;
    assertBadHeader(method, ZipException.class);
    byte[] reserved = plain.clone();
    reserved[3] = 0x20;
    assertBadHeader(reserved, ZipException.class);
    byte[] badCheck = full.clone();
    badCheck[25] ^= 1;
    assertBadHeader(badCheck, ZipException.class);
    assertBadHeader(Arrays.copyOf(plain, 9), EOFException.class);
    assertBadHeader(Arrays.copyOf(full, 20), EOFException.class);

    // The servlet accepts a header with all optional fields.
    Request r = new Request();
    r.encodings = Collections.singletonList("gzip");
    r.body = gzipWithFields(spans(3));
    verify(send(servlet(), r).mock).setStatus(200);
    assertEquals(3, accepted.size());
  }

  @Test
  public void testSlowBodyGetsRequestTimeout() throws IOException {
    IngestServlet servlet = servlet();
    long before = stats.snapshot().total(Counter.REQUESTS_REJECTED);
    // The HTTP server reports its idle timeout as an I/O error with a timeout as the cause.
    Request r = new Request();
    r.body = Arrays.copyOf(spans(1), 3);
    r.failure = new IOException(new TimeoutException("Idle timeout expired"));
    Response response = send(servlet, r);
    assertStatus(response, 408, IngestProcessor.MESSAGE_TIMEOUT);
    verify(response.mock).setHeader("Connection", "close");

    // The timeout can also come while the servlet reads the gzip header.
    r = new Request();
    r.encodings = Collections.singletonList("gzip");
    r.failure = new IOException(new TimeoutException("Idle timeout expired"));
    response = send(servlet, r);
    assertStatus(response, 408, IngestProcessor.MESSAGE_TIMEOUT);
    verify(response.mock).setHeader("Connection", "close");
    assertEquals(before + 2, stats.snapshot().total(Counter.REQUESTS_REJECTED));
    assertTrue(accepted.isEmpty());
  }

  @Test
  public void testRetryAfter() throws IOException {
    capacity = 0;
    Request r = new Request();
    r.body = spans(1);
    Response response = send(servlet(), r);
    assertStatus(response, 503, IngestProcessor.MESSAGE_QUEUE_FULL);
    verify(response.mock).setHeader("Retry-After",
      Long.toString(IngestProcessor.QUEUE_FULL_RETRY_AFTER_SECONDS));
  }

  @Test
  public void testInternalErrorShowsNoDetails() throws IOException {
    sinkFailure = new IllegalStateException("secret detail");
    Request r = new Request();
    r.body = spans(1);
    assertStatus(send(servlet(), r), 500, IngestServlet.MESSAGE_INTERNAL);
    assertEquals(1, rejected("token:rs"));
  }

  @Test
  public void testIsProtobuf() {
    assertTrue(IngestServlet.isProtobuf("application/x-protobuf"));
    assertTrue(IngestServlet.isProtobuf(" APPLICATION/X-PROTOBUF ;x=y"));
    assertFalse(IngestServlet.isProtobuf("application/json"));
    assertFalse(IngestServlet.isProtobuf("application/x-protobuf2"));
    assertFalse(IngestServlet.isProtobuf(""));
    assertFalse(IngestServlet.isProtobuf(null));
  }

  @Test
  public void testContentEncoding() {
    assertEquals(ContentEncoding.IDENTITY, IngestServlet.contentEncoding(null));
    assertEquals(ContentEncoding.IDENTITY,
      IngestServlet.contentEncoding(Collections.<String> emptyEnumeration()));
    assertEquals(ContentEncoding.IDENTITY, IngestServlet.contentEncoding(enumeration("identity")));
    assertEquals(ContentEncoding.IDENTITY, IngestServlet.contentEncoding(enumeration(" ")));
    assertEquals(ContentEncoding.IDENTITY,
      IngestServlet.contentEncoding(enumeration((String) null)));
    assertEquals(ContentEncoding.GZIP, IngestServlet.contentEncoding(enumeration(" GZip ")));
    assertEquals(ContentEncoding.UNSUPPORTED, IngestServlet.contentEncoding(enumeration("br")));
    assertEquals(ContentEncoding.UNSUPPORTED,
      IngestServlet.contentEncoding(enumeration("gzip, identity")));
    assertEquals(ContentEncoding.UNSUPPORTED,
      IngestServlet.contentEncoding(enumeration("identity", "gzip")));
  }

  private static Enumeration<String> enumeration(String... values) {
    return Collections.enumeration(Arrays.asList(values));
  }
}
