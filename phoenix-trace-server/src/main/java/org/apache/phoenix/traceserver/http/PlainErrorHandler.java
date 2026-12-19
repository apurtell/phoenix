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
package org.apache.phoenix.traceserver.http;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.apache.hbase.thirdparty.org.eclipse.jetty.http.HttpFields;
import org.apache.hbase.thirdparty.org.eclipse.jetty.server.Request;
import org.apache.hbase.thirdparty.org.eclipse.jetty.server.handler.ErrorHandler;

/**
 * The error handler of the UI listener. The server uses it for the errors that it finds before the
 * guard filter runs, for example a protected path or a malformed request. The body is the same
 * short plain text that the guard filter writes, and it has the security headers. The handler never
 * shows the server name, the request or a stack trace.
 */
final class PlainErrorHandler extends ErrorHandler {

  private final String hsts;

  /**
   * Makes the handler.
   * @param hsts the Strict-Transport-Security value, or null if the listener has no TLS
   */
  PlainErrorHandler(String hsts) {
    this.hsts = hsts;
    setShowStacks(false);
    setShowServlet(false);
    setShowMessageInTitle(false);
  }

  /** Returns true, so every refused method gets the plain body and the security headers. */
  @Override
  public boolean errorPageForMethod(String method) {
    return true;
  }

  @Override
  protected void generateAcceptableResponse(Request baseRequest, HttpServletRequest request,
    HttpServletResponse response, int code, String message) throws IOException {
    baseRequest.setHandled(true);
    String uri = request.getRequestURI();
    boolean api = uri != null && uri.startsWith(UiGuardFilter.API_PREFIX);
    new UiGuardFilter.GuardedResponse(response, api, hsts).writePlainError(code);
  }

  @Override
  public ByteBuffer badMessageError(int status, String reason, HttpFields fields) {
    // The reason can repeat parts of the request, so the body has only the fixed text.
    fields.put("Content-Type", UiGuardFilter.PLAIN_TEXT);
    fields.put("X-Content-Type-Options", "nosniff");
    return ByteBuffer
      .wrap((status + " " + UiGuardFilter.reason(status) + "\n").getBytes(StandardCharsets.UTF_8));
  }
}
