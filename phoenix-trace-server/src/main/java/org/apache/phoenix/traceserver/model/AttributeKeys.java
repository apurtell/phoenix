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

/**
 * Span and resource attribute keys that the trace server reads. The trace server does not compile
 * against the OpenTelemetry API, so it keeps its own copy of the keys that the Phoenix client
 * writes. A unit test makes sure that the two copies agree.
 */
public final class AttributeKeys {

  /** Boolean attribute. It is true on a root span that the Phoenix client asks to sample. */
  public static final String TRACE_REQUESTED = "phoenix.trace.requested";

  /** Double attribute. It holds the sampling ratio of a requested root span. */
  public static final String TRACE_RATIO = "phoenix.trace.ratio";

  /** Long attribute. It holds the id of the TRACE ON session of a statement root span. */
  public static final String TRACE_SESSION_ID = "phoenix.trace.session.id";

  /** String attribute. It holds the short user name of the Phoenix connection. */
  public static final String PHOENIX_USER = "phoenix.user";

  /** String attribute. It holds the tenant id of a tenant connection. */
  public static final String TENANT_ID = "phoenix.tenant.id";

  /** String attribute. It holds the full name of the Phoenix table of the operation. */
  public static final String DB_COLLECTION_NAME = "db.collection.name";

  /** String attribute. It holds the SQL text when the client enables statement text. */
  public static final String DB_QUERY_TEXT = "db.query.text";

  /** Prefix of the attributes that come from the annotation properties of a connection. */
  public static final String ANNOTATION_PREFIX = "phoenix.annotation.";

  /** Resource attribute. It holds the name of the service that sends the span. */
  public static final String SERVICE_NAME = "service.name";

  private AttributeKeys() {
  }
}
