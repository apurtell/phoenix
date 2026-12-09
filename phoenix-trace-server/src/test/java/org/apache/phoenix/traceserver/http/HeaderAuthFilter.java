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
import javax.servlet.Filter;
import javax.servlet.FilterChain;
import javax.servlet.FilterConfig;
import javax.servlet.ServletException;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletRequestWrapper;
import javax.servlet.http.HttpServletResponse;

/**
 * A test authentication filter. The request header {@value #USER_HEADER} names the user. A request
 * without the header gets 401, as from a real authentication handler.
 */
public final class HeaderAuthFilter implements Filter {

  /** The request header that names the user. */
  public static final String USER_HEADER = "X-Test-User";

  @Override
  public void init(FilterConfig config) {
    // The filter has no configuration.
  }

  @Override
  public void destroy() {
    // The filter holds no resources.
  }

  @Override
  public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
    throws IOException, ServletException {
    HttpServletRequest req = (HttpServletRequest) request;
    String user = req.getHeader(USER_HEADER);
    if (user == null) {
      HttpServletResponse resp = (HttpServletResponse) response;
      resp.setHeader("WWW-Authenticate", "Test");
      resp.sendError(HttpServletResponse.SC_UNAUTHORIZED, "no user");
      return;
    }
    chain.doFilter(new HttpServletRequestWrapper(req) {
      @Override
      public String getRemoteUser() {
        return user;
      }
    }, response);
  }
}
