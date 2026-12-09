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
package org.apache.phoenix.traceserver.model;

import java.util.Arrays;
import java.util.Objects;
import org.bson.BsonValue;
import org.bson.RawBsonDocument;

/**
 * One decoded span, ready for storage. The ingest listener makes these records, and the storage
 * writer puts each record into one row of the SPANS table. A root span also gives one row of the
 * TRACES table.
 * <p>
 * A record is immutable. The id arrays are copied in and out. The builder does not copy the BSON
 * documents. It takes ownership of their bytes, and no code changes these bytes after the call. The
 * attribute and resource documents hold the OpenTelemetry attributes as BSON values: string,
 * boolean, int64, double, binary, array and document. The events document holds one array field
 * {@link #EVENTS_FIELD}. Each element of the array is a document with the fields
 * {@link #EVENT_NAME}, {@link #EVENT_TIME_NS} and {@link #EVENT_ATTRIBUTES}.
 * <p>
 * The builder reads the Phoenix user, the tenant id and the session id from the span attributes.
 * Thus these values always agree with the stored attributes.
 * <p>
 * The ingest principal is the authenticated identity that sent the span. The ingest listener sets
 * it on each record, and the storage writer stores it with the span.
 */
public final class SpanRecord {

  /** Span kind of the OpenTelemetry protocol: not specified. */
  public static final int KIND_UNSPECIFIED = 0;
  /** Span kind of the OpenTelemetry protocol: internal. */
  public static final int KIND_INTERNAL = 1;
  /** Span kind of the OpenTelemetry protocol: server. */
  public static final int KIND_SERVER = 2;
  /** Span kind of the OpenTelemetry protocol: client. */
  public static final int KIND_CLIENT = 3;
  /** Span kind of the OpenTelemetry protocol: producer. */
  public static final int KIND_PRODUCER = 4;
  /** Span kind of the OpenTelemetry protocol: consumer. */
  public static final int KIND_CONSUMER = 5;

  /** Status code of the OpenTelemetry protocol: not set. */
  public static final int STATUS_UNSET = 0;
  /** Status code of the OpenTelemetry protocol: success. */
  public static final int STATUS_OK = 1;
  /** Status code of the OpenTelemetry protocol: error. */
  public static final int STATUS_ERROR = 2;

  /** Field of the events document that holds the array of events. */
  public static final String EVENTS_FIELD = "events";
  /** Field of an event that holds the event name as a string. */
  public static final String EVENT_NAME = "name";
  /** Field of an event that holds the event time as int64 nanoseconds since the epoch. */
  public static final String EVENT_TIME_NS = "timeNs";
  /** Field of an event that holds the event attributes as a document. */
  public static final String EVENT_ATTRIBUTES = "attributes";

  /** A document with no fields. */
  public static final RawBsonDocument EMPTY_DOCUMENT =
    new RawBsonDocument(new byte[] { 5, 0, 0, 0, 0 });

  private final byte[] traceId;
  private final byte[] spanId;
  private final byte[] parentSpanId;
  private final String service;
  private final String name;
  private final int kind;
  private final long startNs;
  private final long durationNs;
  private final int status;
  private final String statusMessage;
  private final RawBsonDocument attributes;
  private final RawBsonDocument resource;
  private final RawBsonDocument events;
  private final String phoenixUser;
  private final String tenantId;
  private final Long sessionId;
  private final String ingestPrincipal;

  private SpanRecord(Builder b) {
    this.traceId = b.traceId;
    this.spanId = b.spanId;
    this.parentSpanId = b.parentSpanId;
    this.service = b.service;
    this.name = b.name;
    this.kind = b.kind;
    this.startNs = b.startNs;
    this.durationNs = duration(b.startNs, b.endNs);
    this.status = b.status;
    this.statusMessage = b.statusMessage;
    this.attributes = b.attributes;
    this.resource = b.resource;
    this.events = b.events;
    this.phoenixUser = stringAttribute(b.attributes, AttributeKeys.PHOENIX_USER);
    this.tenantId = stringAttribute(b.attributes, AttributeKeys.TENANT_ID);
    this.sessionId = longAttribute(b.attributes, AttributeKeys.TRACE_SESSION_ID);
    this.ingestPrincipal = b.ingestPrincipal;
  }

  /** Returns a new builder. */
  public static Builder newBuilder() {
    return new Builder();
  }

  /** Returns a copy of the 16 byte trace id. */
  public byte[] getTraceId() {
    return traceId.clone();
  }

  /** Returns a copy of the 8 byte span id. */
  public byte[] getSpanId() {
    return spanId.clone();
  }

  /** Returns a copy of the 8 byte parent span id, or null for a root span. */
  public byte[] getParentSpanId() {
    return parentSpanId == null ? null : parentSpanId.clone();
  }

  /** Returns the service name from the resource, or null if the resource has none. */
  public String getService() {
    return service;
  }

  /** Returns the span name. */
  public String getName() {
    return name;
  }

  /** Returns the span kind, one of the KIND constants. */
  public int getKind() {
    return kind;
  }

  /** Returns the start time in nanoseconds since the epoch. */
  public long getStartNs() {
    return startNs;
  }

  /** Returns the duration in nanoseconds. It is zero when the end is not after the start. */
  public long getDurationNs() {
    return durationNs;
  }

  /** Returns the status code, one of the STATUS constants. */
  public int getStatus() {
    return status;
  }

  /** Returns the status message, or null if the span has none. */
  public String getStatusMessage() {
    return statusMessage;
  }

  /** Returns the span attributes. The document is never null. */
  public RawBsonDocument getAttributes() {
    return attributes;
  }

  /** Returns the resource attributes. The document is never null. */
  public RawBsonDocument getResource() {
    return resource;
  }

  /** Returns the events document, or null if the span has no events. */
  public RawBsonDocument getEvents() {
    return events;
  }

  /** Returns the Phoenix user attribute, or null if the span has no string value for it. */
  public String getPhoenixUser() {
    return phoenixUser;
  }

  /** Returns the tenant id attribute, or null if the span has no string value for it. */
  public String getTenantId() {
    return tenantId;
  }

  /** Returns the session id attribute, or null if the span has no integer value for it. */
  public Long getSessionId() {
    return sessionId;
  }

  /**
   * Returns the ingest principal: the certificate subject or the token identity that sent the span.
   * It is null if no principal is set.
   */
  public String getIngestPrincipal() {
    return ingestPrincipal;
  }

  /** Returns true if the span has no parent. */
  public boolean isRoot() {
    return parentSpanId == null;
  }

  /** Returns true if the span status is an error. */
  public boolean isError() {
    return status == STATUS_ERROR;
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof SpanRecord)) {
      return false;
    }
    SpanRecord other = (SpanRecord) o;
    return kind == other.kind && startNs == other.startNs && durationNs == other.durationNs
      && status == other.status && Arrays.equals(traceId, other.traceId)
      && Arrays.equals(spanId, other.spanId) && Arrays.equals(parentSpanId, other.parentSpanId)
      && Objects.equals(service, other.service) && name.equals(other.name)
      && Objects.equals(statusMessage, other.statusMessage) && attributes.equals(other.attributes)
      && resource.equals(other.resource) && Objects.equals(events, other.events)
      && Objects.equals(ingestPrincipal, other.ingestPrincipal);
  }

  @Override
  public int hashCode() {
    return 31 * Arrays.hashCode(traceId) + Arrays.hashCode(spanId);
  }

  /**
   * Returns a short description for logs. It holds no attribute values and no status message,
   * because these can hold user data.
   */
  @Override
  public String toString() {
    return "SpanRecord{trace=" + TraceIds.toHex(traceId) + ", span=" + TraceIds.toHex(spanId)
      + ", parent=" + (parentSpanId == null ? "none" : TraceIds.toHex(parentSpanId)) + ", service="
      + service + ", name=" + name + ", kind=" + kind + ", status=" + status + "}";
  }

  private static long duration(long start, long end) {
    if (end <= start) {
      return 0;
    }
    long d = end - start;
    // A negative difference means that the subtraction overflowed.
    return d < 0 ? Long.MAX_VALUE : d;
  }

  private static String stringAttribute(RawBsonDocument doc, String key) {
    BsonValue value = doc.get(key);
    return value != null && value.isString() ? value.asString().getValue() : null;
  }

  private static Long longAttribute(RawBsonDocument doc, String key) {
    BsonValue value = doc.get(key);
    if (value == null) {
      return null;
    }
    if (value.isInt64()) {
      return value.asInt64().getValue();
    }
    if (value.isInt32()) {
      return (long) value.asInt32().getValue();
    }
    return null;
  }

  /** Builds a {@link SpanRecord}. The trace id, the span id and the name are required. */
  public static final class Builder {
    private byte[] traceId;
    private byte[] spanId;
    private byte[] parentSpanId;
    private String service;
    private String name;
    private int kind = KIND_UNSPECIFIED;
    private long startNs;
    private long endNs;
    private int status = STATUS_UNSET;
    private String statusMessage;
    private RawBsonDocument attributes = EMPTY_DOCUMENT;
    private RawBsonDocument resource = EMPTY_DOCUMENT;
    private RawBsonDocument events;
    private String ingestPrincipal;

    private Builder() {
    }

    /**
     * Sets the trace id.
     * @throws IllegalArgumentException if the id is not 16 bytes or is all zero
     */
    public Builder setTraceId(byte[] id) {
      if (!TraceIds.isValidTraceId(id)) {
        throw new IllegalArgumentException("A trace id must be 16 bytes and not all zero");
      }
      this.traceId = id.clone();
      return this;
    }

    /**
     * Sets the span id.
     * @throws IllegalArgumentException if the id is not 8 bytes or is all zero
     */
    public Builder setSpanId(byte[] id) {
      if (!TraceIds.isValidSpanId(id)) {
        throw new IllegalArgumentException("A span id must be 8 bytes and not all zero");
      }
      this.spanId = id.clone();
      return this;
    }

    /**
     * Sets the parent span id. The protocol sends an empty id for a root span, so null, an empty
     * array and an all-zero id all make a root span.
     * @throws IllegalArgumentException if the id is not empty and not 8 bytes
     */
    public Builder setParentSpanId(byte[] id) {
      if (id == null || TraceIds.isAllZero(id)) {
        this.parentSpanId = null;
        return this;
      }
      if (id.length != TraceIds.SPAN_ID_BYTES) {
        throw new IllegalArgumentException("A parent span id must be empty or 8 bytes");
      }
      this.parentSpanId = id.clone();
      return this;
    }

    /** Sets the service name. Null means that the resource has no service name. */
    public Builder setService(String service) {
      this.service = service;
      return this;
    }

    /** Sets the span name. */
    public Builder setName(String name) {
      this.name = Objects.requireNonNull(name, "name");
      return this;
    }

    /**
     * Sets the span kind.
     * @throws IllegalArgumentException if the kind is not one of the KIND constants
     */
    public Builder setKind(int kind) {
      if (kind < KIND_UNSPECIFIED || kind > KIND_CONSUMER) {
        throw new IllegalArgumentException("Unknown span kind " + kind);
      }
      this.kind = kind;
      return this;
    }

    /** Sets the start time in nanoseconds since the epoch. */
    public Builder setStartNs(long startNs) {
      this.startNs = startNs;
      return this;
    }

    /** Sets the end time in nanoseconds since the epoch. */
    public Builder setEndNs(long endNs) {
      this.endNs = endNs;
      return this;
    }

    /**
     * Sets the status code and the status message. The message can be null.
     * @throws IllegalArgumentException if the code is not one of the STATUS constants
     */
    public Builder setStatus(int status, String message) {
      if (status < STATUS_UNSET || status > STATUS_ERROR) {
        throw new IllegalArgumentException("Unknown status code " + status);
      }
      this.status = status;
      this.statusMessage = message;
      return this;
    }

    /** Sets the span attributes. The record takes ownership of the document bytes. */
    public Builder setAttributes(RawBsonDocument attributes) {
      this.attributes = Objects.requireNonNull(attributes, "attributes");
      return this;
    }

    /** Sets the resource attributes. The record takes ownership of the document bytes. */
    public Builder setResource(RawBsonDocument resource) {
      this.resource = Objects.requireNonNull(resource, "resource");
      return this;
    }

    /**
     * Sets the events document. Null means that the span has no events. The record takes ownership
     * of the document bytes.
     */
    public Builder setEvents(RawBsonDocument events) {
      this.events = events;
      return this;
    }

    /** Sets the ingest principal. Null means that no principal is known. */
    public Builder setIngestPrincipal(String principal) {
      this.ingestPrincipal = principal;
      return this;
    }

    /**
     * Returns the record.
     * @throws IllegalStateException if the trace id, the span id or the name is not set
     */
    public SpanRecord build() {
      if (traceId == null || spanId == null || name == null) {
        throw new IllegalStateException("A span record needs a trace id, a span id and a name");
      }
      return new SpanRecord(this);
    }
  }
}
