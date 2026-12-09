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

import java.util.List;

/**
 * The boundary between the ingest listener and the storage writer. The ingest listener gives each
 * decoded and accepted request to the sink. The sink puts the spans on a bounded queue, and a
 * background writer stores them.
 * <p>
 * The sink never blocks an ingest thread. When the queue is full, the sink drops the spans that do
 * not fit. The sink records the accepted and the dropped spans in {@link ServerStats}. The ingest
 * listener records the spans and requests that it rejects or limits before the sink.
 */
public interface SpanSink {

  /**
   * Offers the spans of one ingest request. The sink accepts the spans in list order until the
   * queue is full, and drops the remaining spans. The sink stores the principal of each record. The
   * ingest listener sets the request principal on each record, so the two values are the same.
   * @param ingestPrincipal the ingest identity of the request: the subject DN of the client
   *                        certificate, or {@code token:<name>} for a bearer token. The sink counts
   *                        the accepted and dropped spans under this identity.
   * @param spans           the spans of the request
   * @return the number of spans that the sink accepted
   */
  int offer(String ingestPrincipal, List<SpanRecord> spans);

  /**
   * Tells the writer that an administrator deleted a trace. The writer then drops late spans of the
   * trace.
   * <p>
   * A deletion uses this order:
   * <ol>
   * <li>The caller writes the DELETED row, so the deletion also survives a restart and reaches the
   * other trace servers.</li>
   * <li>The caller calls this method. The method can block for up to 30 seconds while the writer
   * ends the batch in flight. After the method returns, this writer stores no new span of the
   * trace.</li>
   * <li>The caller deletes the SPANS rows and the TRACES rows of the trace.</li>
   * </ol>
   * Another trace server sees the DELETED row only at its next refresh of the deleted traces. Thus
   * the caller deletes the rows a second time after that refresh.
   * @param traceId the 16 byte trace id
   */
  void markDeleted(byte[] traceId);

  /**
   * Tells the writer that an administrator deleted many traces. The order of
   * {@link #markDeleted(byte[])} applies to each trace. A writer can wait once for the batch in
   * flight, not once for each trace.
   * @param traceIds the 16 byte trace ids
   */
  default void markDeleted(List<byte[]> traceIds) {
    for (byte[] id : traceIds) {
      markDeleted(id);
    }
  }
}
