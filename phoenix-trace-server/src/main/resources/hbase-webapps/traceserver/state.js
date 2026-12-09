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

// The hash router and the shared time window. The server serves only the
// index page and flat assets, so every view lives in the URL fragment.
// Filters and the time window are in the fragment query, so a link or a
// reload keeps the view. The functions here do not read or change the page.

import { normSessionId, normTraceId, isDecimal, toBig } from './fmt.js';

/** The routes of the page. arg tells which path argument a route takes. */
export const ROUTES = Object.freeze({
  traces: Object.freeze({ title: 'Traces', arg: null, admin: false }),
  trace: Object.freeze({ title: 'Trace', arg: 'traceId', admin: false }),
  session: Object.freeze({ title: 'Session', arg: 'sessionId', admin: false }),
  search: Object.freeze({ title: 'Search', arg: null, admin: false }),
  ops: Object.freeze({ title: 'Operations', arg: null, admin: false }),
  map: Object.freeze({ title: 'Service Map', arg: null, admin: false }),
  status: Object.freeze({ title: 'Status', arg: null, admin: true })
});

/** The route that an empty or unknown fragment shows. */
export const DEFAULT_VIEW = 'traces';

/** The relative time ranges, in milliseconds. */
export const RANGES = Object.freeze({
  '15m': 900000,
  '1h': 3600000,
  '6h': 21600000,
  '24h': 86400000,
  '7d': 604800000
});

/** The range that a view uses when the fragment names none. */
export const DEFAULT_RANGE = '24h';

const MAX_TIME_MS = BigInt('9000000000000');

function argOf(view, raw) {
  const kind = ROUTES[view].arg;
  if (kind === 'traceId') {
    return normTraceId(raw);
  }
  if (kind === 'sessionId') {
    return normSessionId(raw);
  }
  return null;
}

/** Returns a plain object of the first value of each query name. */
function paramsOf(query) {
  const out = {};
  new URLSearchParams(query).forEach(function (value, name) {
    if (!Object.prototype.hasOwnProperty.call(out, name)) {
      out[name] = value;
    }
  });
  return out;
}

/**
 * Parses a URL fragment such as '#/trace/<hex>?a=b'. Returns
 * { view, arg, params, valid }. An unknown view gives the default view with
 * valid false. A route that needs an argument and has a bad one keeps its
 * view, with arg null and valid false. A trace id becomes lower case.
 */
export function parseHash(hash) {
  const fallback = { view: DEFAULT_VIEW, arg: null, params: {}, valid: false };
  const text = typeof hash === 'string' ? hash : '';
  if (text === '' || text === '#' || text === '#/') {
    return { view: DEFAULT_VIEW, arg: null, params: {}, valid: true };
  }
  if (text.slice(0, 2) !== '#/') {
    return fallback;
  }
  const q = text.indexOf('?');
  const path = q < 0 ? text.slice(2) : text.slice(2, q);
  const query = q < 0 ? '' : text.slice(q + 1);
  const parts = path.split('/');
  const view = parts[0];
  if (!Object.prototype.hasOwnProperty.call(ROUTES, view)) {
    return fallback;
  }
  let params;
  let rawArg = null;
  try {
    params = paramsOf(query);
    if (parts.length > 1) {
      rawArg = decodeURIComponent(parts.slice(1).join('/'));
    }
  } catch (e) {
    // A user can edit the fragment, so a bad escape is a bad route.
    if (!(e instanceof URIError)) {
      throw e;
    }
    return fallback;
  }
  const needsArg = ROUTES[view].arg !== null;
  if (!needsArg) {
    return { view: view, arg: null, params: params, valid: rawArg === null };
  }
  const arg = argOf(view, rawArg);
  return { view: view, arg: arg, params: params, valid: arg !== null };
}

/**
 * Builds the fragment of a route, for a link or for navigation. Empty
 * parameter values are left out. The function throws for an unknown view or
 * for a bad argument, so a link never holds data that is not checked.
 */
export function href(view, arg, params) {
  if (!Object.prototype.hasOwnProperty.call(ROUTES, view)) {
    throw new Error('state: unknown view ' + String(view));
  }
  let out = '#/' + view;
  if (ROUTES[view].arg !== null) {
    const norm = argOf(view, arg);
    if (norm === null) {
      throw new Error('state: bad route argument');
    }
    out += '/' + norm;
  }
  const query = new URLSearchParams();
  if (params) {
    Object.keys(params).forEach(function (name) {
      const value = params[name];
      if (value !== null && value !== undefined && value !== '') {
        query.append(name, String(value));
      }
    });
  }
  const qs = query.toString();
  return qs === '' ? out : out + '?' + qs;
}

/**
 * Returns a copy of params with the changes applied. A change to null,
 * undefined or an empty string removes the name.
 */
export function withParams(params, changes) {
  const out = {};
  Object.keys(params || {}).forEach(function (name) {
    out[name] = params[name];
  });
  Object.keys(changes || {}).forEach(function (name) {
    const value = changes[name];
    if (value === null || value === undefined || value === '') {
      delete out[name];
    } else {
      out[name] = String(value);
    }
  });
  return out;
}

function validMs(value) {
  if (!isDecimal(value)) {
    return false;
  }
  const v = toBig(value);
  return v >= BigInt('0') && v <= MAX_TIME_MS;
}

/**
 * Reads the time window of a view from the route parameters. The window is
 * either a relative range (range=15m|1h|6h|24h|7d) or absolute from and to
 * values in milliseconds. Returns { range, from, to, valid }. For an absolute
 * window, range is null. An unknown or bad window gives the default range
 * with valid false.
 */
export function readWindow(params) {
  const p = params || {};
  if (p.from !== undefined || p.to !== undefined) {
    if (validMs(p.from) && validMs(p.to) && toBig(p.from) < toBig(p.to)) {
      return { range: null, from: String(p.from), to: String(p.to), valid: true };
    }
    return { range: DEFAULT_RANGE, from: null, to: null, valid: false };
  }
  if (p.range === undefined) {
    return { range: DEFAULT_RANGE, from: null, to: null, valid: true };
  }
  if (Object.prototype.hasOwnProperty.call(RANGES, p.range)) {
    return { range: p.range, from: null, to: null, valid: true };
  }
  return { range: DEFAULT_RANGE, from: null, to: null, valid: false };
}

/** Returns the route parameters that select a window, for withParams. */
export function windowParams(win) {
  if (win.range !== null) {
    return { range: win.range, from: null, to: null };
  }
  return { range: null, from: win.from, to: win.to };
}

/**
 * Returns the API parameters of a window at the time nowMs (a Number from
 * Date.now()). A relative range sends from only, so the server clock sets
 * the end. A browser clock that is behind the server thus does not hide
 * recent traces. A view calls this once per load. Later pages and companion
 * calls use the from and to values that the first response echoes.
 */
export function windowQuery(win, nowMs) {
  if (win.range === null) {
    return { from: win.from, to: win.to };
  }
  const from = Math.max(0, Math.floor(nowMs) - RANGES[win.range]);
  return { from: String(from) };
}
