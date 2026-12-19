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

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.security.cert.X509Certificate;
import java.util.Enumeration;
import java.util.Locale;
import java.util.Objects;
import java.util.zip.CRC32;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipException;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.apache.phoenix.traceserver.ingest.IngestAuthenticator.Decision;
import org.apache.phoenix.traceserver.ingest.IngestProcessor.Outcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The OTLP/HTTP servlet. It serves only {@code POST /v1/traces} with a binary protobuf body and
 * gzip or identity content encoding. Authentication comes first, so a sender without an allowed
 * identity learns nothing about the paths. Each response has a protobuf body with a fixed message
 * and never a stack trace.
 * <p>
 * The servlet applies the size limits while it reads. A declared length over the limit gives 413
 * before the read. The body stream stops at the compressed limit. The gzip stream stops at the
 * decompressed limit, so a compression bomb cannot use more memory than the limit.
 */
final class IngestServlet extends HttpServlet {

  private static final long serialVersionUID = 1L;

  private static final Logger LOGGER = LoggerFactory.getLogger(IngestServlet.class);

  /** The OTLP/HTTP trace export path. */
  static final String TRACES_PATH = "/v1/traces";
  /** The only content type that the listener accepts and sends. */
  static final String PROTOBUF = "application/x-protobuf";

  static final String MESSAGE_NOT_FOUND = "The listener serves only " + TRACES_PATH;
  static final String MESSAGE_METHOD = "The listener accepts only POST";
  static final String MESSAGE_CONTENT_TYPE = "The content type must be " + PROTOBUF;
  static final String MESSAGE_CONTENT_ENCODING = "The content encoding must be gzip or identity";
  static final String MESSAGE_INTERNAL = "The server cannot process the request";

  private static final String CERTIFICATE_ATTRIBUTE = "javax.servlet.request.X509Certificate";
  private static final int GZIP_BUFFER_BYTES = 8192;

  /** The gzip method byte of deflate. */
  private static final int GZIP_DEFLATE = 8;
  private static final int GZIP_FHCRC = 0x02;
  private static final int GZIP_FEXTRA = 0x04;
  private static final int GZIP_FNAME = 0x08;
  private static final int GZIP_FCOMMENT = 0x10;
  /** The flag bits that RFC 1952 reserves. A reader must refuse a header that sets one. */
  private static final int GZIP_RESERVED = 0xe0;
  /** A gzip header with no optional fields, for the inflater after the header check. */
  private static final byte[] PLAIN_GZIP_HEADER =
    { 0x1f, (byte) 0x8b, GZIP_DEFLATE, 0, 0, 0, 0, 0, 0, (byte) 0xff };

  private final transient IngestAuthenticator authenticator;
  private final transient IngestProcessor processor;
  private final transient IngestLimits limits;

  IngestServlet(IngestAuthenticator authenticator, IngestProcessor processor, IngestLimits limits) {
    this.authenticator = Objects.requireNonNull(authenticator, "authenticator");
    this.processor = Objects.requireNonNull(processor, "processor");
    this.limits = Objects.requireNonNull(limits, "limits");
  }

  @Override
  protected void service(HttpServletRequest request, HttpServletResponse response)
    throws IOException {
    Object attribute = request.getAttribute(CERTIFICATE_ATTRIBUTE);
    X509Certificate[] chain =
      attribute instanceof X509Certificate[] ? (X509Certificate[]) attribute : null;
    Decision decision = authenticator.authenticate(chain, request.getHeader("Authorization"),
      request.getRemoteAddr());
    if (!decision.isAllowed()) {
      if (
        decision.getStatus() == HttpServletResponse.SC_UNAUTHORIZED && authenticator.offersBearer()
      ) {
        response.setHeader("WWW-Authenticate", "Bearer");
      }
      send(response, new Outcome(decision.getStatus(),
        OtlpResponses.status(decision.getStatus(), decision.getMessage()), 0));
      return;
    }
    String principal = decision.getPrincipal();
    Outcome outcome;
    try {
      outcome = handle(principal, request);
    } catch (RuntimeException e) {
      LOGGER.warn("An ingest request failed", e);
      outcome = processor.reject(principal, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
        MESSAGE_INTERNAL, 0);
    }
    send(response, outcome);
  }

  private Outcome handle(String principal, HttpServletRequest request) {
    if (!TRACES_PATH.equals(request.getRequestURI())) {
      return processor.reject(principal, HttpServletResponse.SC_NOT_FOUND, MESSAGE_NOT_FOUND, 0);
    }
    if (!"POST".equals(request.getMethod())) {
      return processor.reject(principal, HttpServletResponse.SC_METHOD_NOT_ALLOWED, MESSAGE_METHOD,
        0);
    }
    if (!isProtobuf(request.getContentType())) {
      return processor.reject(principal, HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE,
        MESSAGE_CONTENT_TYPE, 0);
    }
    ContentEncoding encoding = contentEncoding(request.getHeaders("Content-Encoding"));
    if (encoding == ContentEncoding.UNSUPPORTED) {
      return processor.reject(principal, HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE,
        MESSAGE_CONTENT_ENCODING, 0);
    }
    if (request.getContentLengthLong() > limits.getMaxRequestBytes()) {
      return processor.reject(principal, HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE,
        IngestProcessor.MESSAGE_TOO_LARGE, 0);
    }
    // An identity with an empty bucket gets 429 before the server reads and decodes the body.
    Outcome limited = processor.checkRateLimit(principal);
    if (limited != null) {
      return limited;
    }
    InputStream body;
    GZIPInputStream inflated = null;
    try {
      body = new LimitedInputStream(request.getInputStream(), limits.getMaxRequestBytes(),
        "The compressed request body is larger than the limit");
      if (encoding == ContentEncoding.GZIP) {
        // The header check comes first, so a bad header or a slow client holds no native memory.
        inflated = new GZIPInputStream(checkGzipHeader(body), GZIP_BUFFER_BYTES);
        body = inflated;
      }
    } catch (RequestTooLargeException e) {
      return processor.reject(principal, HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE,
        IngestProcessor.MESSAGE_TOO_LARGE, 0);
    } catch (IOException e) {
      return processor.unreadable(principal, e);
    }
    body = new LimitedInputStream(body, limits.getMaxDecompressedBytes(),
      "The decompressed request body is larger than the limit");
    try {
      return processor.process(principal, body);
    } finally {
      if (inflated != null) {
        closeQuietly(inflated);
      }
    }
  }

  /**
   * Reads and checks the gzip header of the first member, with the rules of RFC 1952. The returned
   * stream gives a plain header and then the rest of the body. The servlet calls this method before
   * it makes the inflater, because the inflater uses native memory from its start.
   * @throws ZipException if the header is not valid
   * @throws EOFException if the body ends in the header
   */
  static InputStream checkGzipHeader(InputStream in) throws IOException {
    CRC32 crc = new CRC32();
    if (readByte(in, crc) != 0x1f || readByte(in, crc) != 0x8b) {
      throw new ZipException("Not in GZIP format");
    }
    if (readByte(in, crc) != GZIP_DEFLATE) {
      throw new ZipException("Unsupported compression method");
    }
    int flags = readByte(in, crc);
    if ((flags & GZIP_RESERVED) != 0) {
      throw new ZipException("Reserved gzip flags are set");
    }
    // The modification time, the extra flags and the operating system.
    for (int i = 0; i < 6; i++) {
      readByte(in, crc);
    }
    if ((flags & GZIP_FEXTRA) != 0) {
      int length = readByte(in, crc) | readByte(in, crc) << 8;
      for (int i = 0; i < length; i++) {
        readByte(in, crc);
      }
    }
    if ((flags & GZIP_FNAME) != 0) {
      skipString(in, crc);
    }
    if ((flags & GZIP_FCOMMENT) != 0) {
      skipString(in, crc);
    }
    if ((flags & GZIP_FHCRC) != 0) {
      int expected = (int) crc.getValue() & 0xffff;
      if ((readByte(in, crc) | readByte(in, crc) << 8) != expected) {
        throw new ZipException("Corrupt GZIP header");
      }
    }
    return new SequenceInputStream(new ByteArrayInputStream(PLAIN_GZIP_HEADER), in);
  }

  /** Skips a string of the gzip header, which ends with a zero byte. */
  private static void skipString(InputStream in, CRC32 crc) throws IOException {
    while (readByte(in, crc) != 0) {
      // The limit of the compressed body bounds this loop.
    }
  }

  private static int readByte(InputStream in, CRC32 crc) throws IOException {
    int b = in.read();
    if (b < 0) {
      throw new EOFException("The request body ends in the gzip header");
    }
    crc.update(b);
    return b;
  }

  /** Closes a gzip stream. This frees its native memory at once, and not only after a GC. */
  static void closeQuietly(InputStream inflated) {
    try {
      inflated.close();
    } catch (IOException e) {
      LOGGER.debug("Cannot close a gzip request stream: {}", e.getClass().getName());
    }
  }

  /** Returns true for the protobuf media type. Parameters and case do not matter. */
  static boolean isProtobuf(String contentType) {
    if (contentType == null) {
      return false;
    }
    int semicolon = contentType.indexOf(';');
    String media = semicolon < 0 ? contentType : contentType.substring(0, semicolon);
    return PROTOBUF.equalsIgnoreCase(media.trim());
  }

  /** The content encodings of a request body. */
  enum ContentEncoding {
    /** The body has no encoding. */
    IDENTITY,
    /** The body is one gzip stream. */
    GZIP,
    /** The body has an encoding that the listener does not accept. */
    UNSUPPORTED
  }

  /** Decides the content encoding. Two headers or an encoding other than gzip are unsupported. */
  static ContentEncoding contentEncoding(Enumeration<String> headers) {
    if (headers == null || !headers.hasMoreElements()) {
      return ContentEncoding.IDENTITY;
    }
    String value = headers.nextElement();
    if (headers.hasMoreElements()) {
      return ContentEncoding.UNSUPPORTED;
    }
    String encoding = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    if (encoding.isEmpty() || "identity".equals(encoding)) {
      return ContentEncoding.IDENTITY;
    }
    return "gzip".equals(encoding) ? ContentEncoding.GZIP : ContentEncoding.UNSUPPORTED;
  }

  private static void send(HttpServletResponse response, Outcome outcome) throws IOException {
    int status = outcome.getStatus();
    response.setStatus(status);
    response.setContentType(PROTOBUF);
    response.setHeader("X-Content-Type-Options", "nosniff");
    response.setHeader("Cache-Control", "no-store");
    if (outcome.getRetryAfterSeconds() > 0) {
      response.setHeader("Retry-After", Long.toString(outcome.getRetryAfterSeconds()));
    }
    if (status == HttpServletResponse.SC_METHOD_NOT_ALLOWED) {
      response.setHeader("Allow", "POST");
    }
    if (
      status == HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE
        || status == HttpServletResponse.SC_REQUEST_TIMEOUT
    ) {
      // The servlet does not read the rest of the body, so the connection must close.
      response.setHeader("Connection", "close");
    }
    byte[] body = outcome.getBody();
    response.setContentLength(body.length);
    response.getOutputStream().write(body);
  }
}
