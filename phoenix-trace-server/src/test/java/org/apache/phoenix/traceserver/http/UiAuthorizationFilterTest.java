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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.Map;
import javax.servlet.FilterChain;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.apache.hadoop.security.UserGroupInformation;
import org.apache.hadoop.security.authorize.AccessControlList;
import org.apache.phoenix.traceserver.TraceServerConfig.ViewerScope;
import org.apache.phoenix.traceserver.api.ApiCaller;
import org.apache.phoenix.traceserver.api.ApiFixtures;
import org.apache.phoenix.traceserver.api.AuditLog;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.Logger;

/** Tests the role decision of the authorization filter. */
public class UiAuthorizationFilterTest {

  private Logger auditLogger;
  private UiAuthorizationFilter filter;
  private HttpServletRequest req;
  private HttpServletResponse resp;
  private Map<String, Object> attributes;

  @Before
  public void setUp() {
    auditLogger = mock(Logger.class);
    filter = new UiAuthorizationFilter(new AccessControlList("admin"),
      new AccessControlList("viewer"), ViewerScope.OWN, null, ApiFixtures.auditLog(auditLogger));
    filter.init(null);
    req = mock(HttpServletRequest.class);
    resp = mock(HttpServletResponse.class);
    attributes = new HashMap<>();
    when(req.getRequestURI()).thenReturn("/api/me");
    when(req.getRemoteAddr()).thenReturn("127.0.0.1");
    when(req.getAttribute(anyString())).thenAnswer(inv -> attributes.get(inv.getArgument(0)));
    doAnswer(inv -> attributes.put(inv.getArgument(0), inv.getArgument(1))).when(req)
      .setAttribute(anyString(), any());
  }

  @Test
  public void testRoles() throws Exception {
    when(req.getRemoteUser()).thenReturn("admin");
    ApiCaller admin = filter.caller(req, resp);
    assertEquals("admin", admin.getUser());
    assertTrue(admin.isAdmin());
    assertFalse(admin.isInsecure());

    when(req.getRemoteUser()).thenReturn("viewer");
    ApiCaller viewer = filter.caller(req, resp);
    assertFalse(viewer.isAdmin());
    assertEquals(ViewerScope.OWN, viewer.effectiveScope());
    verify(resp, never()).sendError(anyInt());
  }

  @Test
  public void testRefusals() throws Exception {
    assertNull(filter.caller(req, resp));
    verify(resp).sendError(HttpServletResponse.SC_UNAUTHORIZED);
    verify(auditLogger).warn(anyString(), eq(401), eq("/api/me"), eq("127.0.0.1"));
    assertEquals(Boolean.TRUE, attributes.get(AuditLog.AUDITED_ATTRIBUTE));

    attributes.clear();
    when(req.getRemoteUser()).thenReturn("");
    assertNull(filter.caller(req, resp));
    assertEquals(Boolean.TRUE, attributes.get(AuditLog.AUDITED_ATTRIBUTE));

    attributes.clear();
    when(req.getRemoteUser()).thenReturn("mallory");
    assertNull(filter.caller(req, resp));
    verify(resp).sendError(HttpServletResponse.SC_FORBIDDEN);
    verify(auditLogger).warn(anyString(), eq("mallory"), eq(403), eq("/api/me"),
      eq("not an admin or a viewer"));
    assertEquals(Boolean.TRUE, attributes.get(AuditLog.AUDITED_ATTRIBUTE));
  }

  @Test
  public void testNameWithoutShortName() throws Exception {
    UiAuthorizationFilter strict =
      new UiAuthorizationFilter(new AccessControlList("*"), new AccessControlList("*"),
        ViewerScope.ALL, null, ApiFixtures.auditLog(auditLogger), name -> {
          throw new IllegalArgumentException("no rule");
        });
    when(req.getRemoteUser()).thenReturn("x/y@Z");
    assertNull(strict.caller(req, resp));
    verify(auditLogger).warn(anyString(), eq("x/y@Z"), eq(403), eq("/api/me"),
      eq("no short user name"));
  }

  @Test
  public void testInsecureMode() throws Exception {
    UiAuthorizationFilter insecure = new UiAuthorizationFilter(new AccessControlList(" "),
      new AccessControlList(" "), ViewerScope.OWN, "dev", ApiFixtures.auditLog(auditLogger));
    ApiCaller caller = insecure.caller(req, resp);
    assertEquals("dev", caller.getUser());
    assertTrue(caller.isAdmin());
    assertTrue(caller.isInsecure());
  }

  @Test
  public void testDoFilter() throws Exception {
    FilterChain chain = mock(FilterChain.class);
    when(req.getRemoteUser()).thenReturn("admin");
    filter.doFilter(req, resp, chain);
    verify(chain).doFilter(req, resp);
    assertTrue(attributes.get(ApiCaller.ATTRIBUTE) instanceof ApiCaller);

    FilterChain refused = mock(FilterChain.class);
    when(req.getRemoteUser()).thenReturn(null);
    attributes.clear();
    filter.doFilter(req, resp, refused);
    verify(refused, never()).doFilter(any(), any());
    assertNull(attributes.get(ApiCaller.ATTRIBUTE));
    filter.destroy();
  }

  @Test
  public void testGroupAcl() throws Exception {
    UserGroupInformation ugi =
      UserGroupInformation.createUserForTesting("gail", new String[] { "ops" });
    UiAuthorizationFilter groups =
      new UiAuthorizationFilter(new AccessControlList("nobody ops"), new AccessControlList(" "),
        ViewerScope.OWN, null, ApiFixtures.auditLog(auditLogger), name -> ugi);
    when(req.getRemoteUser()).thenReturn("gail");
    ApiCaller caller = groups.caller(req, resp);
    assertTrue(caller.isAdmin());
    assertEquals("gail", caller.getUser());
  }
}
