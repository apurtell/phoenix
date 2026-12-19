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
package org.apache.phoenix.traceserver.api;

import java.util.Objects;
import org.apache.phoenix.traceserver.TraceServerConfig.ViewerScope;

/**
 * The authorized caller of one UI request. The authorization filter makes it and stores it as a
 * request attribute. The query API reads it and applies the roles and the scope. A request without
 * this attribute gets no data.
 */
public final class ApiCaller {

  /** The name of the request attribute that holds the caller. */
  public static final String ATTRIBUTE = ApiCaller.class.getName();

  private final String user;
  private final boolean admin;
  private final ViewerScope scope;
  private final boolean insecure;

  /**
   * Makes a caller.
   * @param user     the short user name. The {@code own} scope compares it to the Phoenix user of a
   *                 trace.
   * @param admin    true if the caller is an administrator
   * @param scope    the viewer scope. It has no effect for an administrator.
   * @param insecure true if the UI listener has no authentication
   */
  public ApiCaller(String user, boolean admin, ViewerScope scope, boolean insecure) {
    this.user = Objects.requireNonNull(user, "user");
    this.admin = admin;
    this.scope = Objects.requireNonNull(scope, "scope");
    this.insecure = insecure;
  }

  /** Returns the short user name. */
  public String getUser() {
    return user;
  }

  /** Returns true if the caller is an administrator. */
  public boolean isAdmin() {
    return admin;
  }

  /** Returns true if the UI listener has no authentication. */
  public boolean isInsecure() {
    return insecure;
  }

  /** Returns the scope that applies to this caller: always {@code all} for an administrator. */
  public ViewerScope effectiveScope() {
    return admin ? ViewerScope.ALL : scope;
  }

  /**
   * Returns the Phoenix user that every visible trace must have, or null if the caller sees all
   * traces.
   */
  String scopeUser() {
    return effectiveScope() == ViewerScope.ALL ? null : user;
  }

  @Override
  public String toString() {
    return "ApiCaller{user=" + user + ", admin=" + admin + ", scope=" + scope + ", insecure="
      + insecure + "}";
  }
}
