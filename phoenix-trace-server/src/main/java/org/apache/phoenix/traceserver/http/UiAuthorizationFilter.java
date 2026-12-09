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
import java.util.Objects;
import java.util.function.Function;
import javax.servlet.Filter;
import javax.servlet.FilterChain;
import javax.servlet.FilterConfig;
import javax.servlet.ServletException;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.apache.hadoop.security.UserGroupInformation;
import org.apache.hadoop.security.authorize.AccessControlList;
import org.apache.phoenix.traceserver.TraceServerConfig.ViewerScope;
import org.apache.phoenix.traceserver.api.ApiCaller;
import org.apache.phoenix.traceserver.api.AuditLog;

/**
 * The last filter of every context of the UI listener. It runs after authentication and decides the
 * roles of the user.
 * <p>
 * The filter maps the authenticated name to a short user name with the Kerberos name rules. A user
 * on the administrator list is an administrator and also a viewer. A user on the viewer list is a
 * viewer. Any other user gets 403. A request without an authenticated user gets 401.
 * <p>
 * When the listener has no authentication, every request acts as the configured insecure user, with
 * the administrator role. Startup permits this mode only when listener security is off. On a secure
 * cluster, this needs security.require-secure-listeners set to false.
 * <p>
 * The filter puts an {@link ApiCaller} on the request for the query API.
 */
final class UiAuthorizationFilter implements Filter {

  private final AccessControlList adminAcl;
  private final AccessControlList viewerAcl;
  private final ViewerScope scope;
  private final String insecureUser;
  private final AuditLog audit;
  private final Function<String, UserGroupInformation> users;

  /**
   * Makes the filter.
   * @param insecureUser the user of every request when the listener has no authentication, or null
   *                     if the listener authenticates its users
   */
  UiAuthorizationFilter(AccessControlList adminAcl, AccessControlList viewerAcl, ViewerScope scope,
    String insecureUser, AuditLog audit) {
    this(adminAcl, viewerAcl, scope, insecureUser, audit, UserGroupInformation::createRemoteUser);
  }

  UiAuthorizationFilter(AccessControlList adminAcl, AccessControlList viewerAcl, ViewerScope scope,
    String insecureUser, AuditLog audit, Function<String, UserGroupInformation> users) {
    this.adminAcl = Objects.requireNonNull(adminAcl, "adminAcl");
    this.viewerAcl = Objects.requireNonNull(viewerAcl, "viewerAcl");
    this.scope = Objects.requireNonNull(scope, "scope");
    this.insecureUser = insecureUser;
    this.audit = Objects.requireNonNull(audit, "audit");
    this.users = Objects.requireNonNull(users, "users");
  }

  @Override
  public void init(FilterConfig config) {
    // The filter has no configuration of its own.
  }

  @Override
  public void destroy() {
    // The filter holds no resources.
  }

  @Override
  public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
    throws IOException, ServletException {
    HttpServletRequest req = (HttpServletRequest) request;
    HttpServletResponse resp = (HttpServletResponse) response;
    ApiCaller caller = caller(req, resp);
    if (caller != null) {
      req.setAttribute(ApiCaller.ATTRIBUTE, caller);
      chain.doFilter(req, resp);
    }
  }

  /**
   * Returns the caller of a request, or null after an error response. The audit log gets each
   * refusal, and the request gets a mark, so the guard filter does not log the refusal again.
   */
  ApiCaller caller(HttpServletRequest req, HttpServletResponse resp) throws IOException {
    if (insecureUser != null) {
      return new ApiCaller(insecureUser, true, scope, true);
    }
    String name = req.getRemoteUser();
    if (name == null || name.isEmpty()) {
      req.setAttribute(AuditLog.AUDITED_ATTRIBUTE, Boolean.TRUE);
      audit.authenticationFailed(HttpServletResponse.SC_UNAUTHORIZED, req.getRequestURI(),
        req.getRemoteAddr());
      resp.sendError(HttpServletResponse.SC_UNAUTHORIZED);
      return null;
    }
    UserGroupInformation ugi;
    String user;
    try {
      ugi = users.apply(name);
      user = ugi.getShortUserName();
    } catch (IllegalArgumentException e) {
      deny(req, resp, name, "no short user name");
      return null;
    }
    boolean admin = adminAcl.isUserAllowed(ugi);
    if (!admin && !viewerAcl.isUserAllowed(ugi)) {
      deny(req, resp, user, "not an admin or a viewer");
      return null;
    }
    return new ApiCaller(user, admin, scope, false);
  }

  private void deny(HttpServletRequest req, HttpServletResponse resp, String user, String reason)
    throws IOException {
    req.setAttribute(AuditLog.AUDITED_ATTRIBUTE, Boolean.TRUE);
    audit.denied(user, HttpServletResponse.SC_FORBIDDEN, req.getRequestURI(), reason);
    resp.sendError(HttpServletResponse.SC_FORBIDDEN);
  }
}
