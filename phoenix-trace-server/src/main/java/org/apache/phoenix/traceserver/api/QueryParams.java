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

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import javax.servlet.http.HttpServletResponse;

/**
 * The validated query parameters of one API request.
 * <p>
 * The parser reads the raw query string. The web server wraps each request in a filter that changes
 * HTML characters in parameter values. Thus the servlet parameter methods do not return the values
 * that the client sent. An unknown, repeated or malformed parameter is an error with status 400, so
 * a typing error in a filter cannot widen a result.
 * <p>
 * The proxy user filter of the HTTP server reads the impersonated user from the {@code doAs}
 * parameter. When that filter runs, the parser ignores the parameter in upper, lower or mixed case.
 */
final class QueryParams {

  /** The maximum length of the raw query string. */
  static final int MAX_QUERY_LENGTH = 4096;

  /** The maximum length of one text value. */
  static final int MAX_TEXT_LENGTH = 256;

  /** The impersonation parameter of the proxy user filter. */
  static final String DO_AS = "doas";

  private final Map<String, String> values;

  private QueryParams(Map<String, String> values) {
    this.values = values;
  }

  /**
   * Parses a raw query string.
   * @param query   the raw query string, or null
   * @param allowed the names that the endpoint accepts
   * @throws ApiException if the query string is too long or malformed, or a name is unknown or
   *                      repeated
   */
  static QueryParams parse(String query, String... allowed) throws ApiException {
    return parse(query, false, allowed);
  }

  /**
   * Parses a raw query string.
   * @param query      the raw query string, or null
   * @param ignoreDoAs true if the proxy user filter has read the {@code doAs} parameter already
   * @param allowed    the names that the endpoint accepts
   * @throws ApiException if the query string is too long or malformed, or a name is unknown or
   *                      repeated
   */
  static QueryParams parse(String query, boolean ignoreDoAs, String... allowed)
    throws ApiException {
    Set<String> names = new HashSet<>(Arrays.asList(allowed));
    if (query == null || query.isEmpty()) {
      return new QueryParams(Collections.emptyMap());
    }
    if (query.length() > MAX_QUERY_LENGTH) {
      throw badRequest("The query string is too long");
    }
    Map<String, String> values = new LinkedHashMap<>();
    for (String pair : query.split("&", -1)) {
      if (pair.isEmpty()) {
        continue;
      }
      int eq = pair.indexOf('=');
      String name = decode(eq < 0 ? pair : pair.substring(0, eq));
      String value = eq < 0 ? "" : decode(pair.substring(eq + 1));
      if (ignoreDoAs && DO_AS.equalsIgnoreCase(name)) {
        continue;
      }
      if (!names.contains(name)) {
        throw badRequest("Unknown query parameter");
      }
      if (values.put(name, value) != null) {
        throw badRequest("Repeated query parameter");
      }
    }
    return new QueryParams(values);
  }

  /** Returns true if the request has the parameter. */
  boolean has(String name) {
    return values.containsKey(name);
  }

  /**
   * Returns a text value, or null if the parameter is missing or empty.
   * @throws ApiException if the value is too long or holds a control character
   */
  String text(String name) throws ApiException {
    String v = values.get(name);
    if (v == null || v.isEmpty()) {
      return null;
    }
    if (v.length() > MAX_TEXT_LENGTH) {
      throw badRequest("The value of " + name + " is too long");
    }
    for (int i = 0; i < v.length(); i++) {
      if (Character.isISOControl(v.charAt(i))) {
        throw badRequest("The value of " + name + " holds a control character");
      }
    }
    return v;
  }

  /**
   * Returns a whole number in a range, or the default if the parameter is missing or empty.
   * @throws ApiException if the value is not a whole number in the range
   */
  long longValue(String name, long min, long max, long defaultValue) throws ApiException {
    String v = values.get(name);
    if (v == null || v.isEmpty()) {
      return defaultValue;
    }
    long n;
    try {
      n = Long.parseLong(v);
    } catch (NumberFormatException e) {
      throw badRequest("The value of " + name + " is not a whole number");
    }
    if (n < min || n > max) {
      throw badRequest("The value of " + name + " must be from " + min + " to " + max);
    }
    return n;
  }

  /**
   * Returns a whole number in a range, or the default if the parameter is missing or empty.
   * @throws ApiException if the value is not a whole number in the range
   */
  int intValue(String name, int min, int max, int defaultValue) throws ApiException {
    return (int) longValue(name, min, max, defaultValue);
  }

  /**
   * Returns a boolean, or the default if the parameter is missing or empty.
   * @throws ApiException if the value is not true or false
   */
  boolean booleanValue(String name, boolean defaultValue) throws ApiException {
    String v = values.get(name);
    if (v == null || v.isEmpty()) {
      return defaultValue;
    }
    if ("true".equals(v)) {
      return true;
    }
    if ("false".equals(v)) {
      return false;
    }
    throw badRequest("The value of " + name + " must be true or false");
  }

  /**
   * Returns one of the allowed values, or the default if the parameter is missing or empty.
   * @throws ApiException if the value is not one of the allowed values
   */
  String choice(String name, String defaultValue, String... allowed) throws ApiException {
    String v = values.get(name);
    if (v == null || v.isEmpty()) {
      return defaultValue;
    }
    for (String a : allowed) {
      if (a.equals(v)) {
        return a;
      }
    }
    throw badRequest("The value of " + name + " must be one of " + String.join(", ", allowed));
  }

  static ApiException badRequest(String message) {
    return new ApiException(HttpServletResponse.SC_BAD_REQUEST, message);
  }

  private static String decode(String s) throws ApiException {
    try {
      return URLDecoder.decode(s, "UTF-8");
    } catch (IllegalArgumentException | UnsupportedEncodingException e) {
      throw badRequest("The query string is malformed");
    }
  }
}
