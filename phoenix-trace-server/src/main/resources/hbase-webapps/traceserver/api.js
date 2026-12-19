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

// The only module that talks to the server. All requests are same-origin
// and relative, so the page also works behind a gateway path prefix. The
// API writes its errors as JSON with fixed texts. The filters in front of
// it write plain text. The page never shows a plain text body; it shows a
// fixed text for the status instead. After a 401, the module sends no more
// requests, because only a reload can sign the user in again.

const PATH = new RegExp('^[A-Za-z0-9_-]{1,64}(/[A-Za-z0-9_-]{1,64}){0,3}$');
const JSON_TYPE = new RegExp('^application/json', 'i');
const MAX_QUERY = 4096;

const STATUS_TEXT = Object.freeze({
  400: 'The server refused the request.',
  401: 'Your sign-in has expired. Reload the page to sign in again.',
  403: 'You are not authorized for this view.',
  404: 'Not found.',
  405: 'The server refused the request method.',
  429: 'The server is busy. Try again later.',
  500: 'The server had an internal error.',
  503: 'The trace store is not available. Try again later.'
});

/** The error of a failed API call. kind is a fixed name of the failure. */
export class ApiError extends Error {
  constructor(status, kind, message) {
    super(message);
    this.name = 'ApiError';
    this.status = status;
    this.kind = kind;
  }
}

function kindOf(status) {
  if (status === 400 || status === 405) {
    return 'badRequest';
  }
  if (status === 401) {
    return 'auth';
  }
  if (status === 403) {
    return 'forbidden';
  }
  if (status === 404) {
    return 'notFound';
  }
  if (status === 429 || status === 503) {
    return 'unavailable';
  }
  return 'internal';
}

let authLost = false;
const authListeners = [];

/** Registers a function that runs once when a request gets 401. */
export function onAuthLost(listener) {
  authListeners.push(listener);
}

function loseAuth() {
  if (!authLost) {
    authLost = true;
    authListeners.forEach(function (listener) {
      listener();
    });
  }
}

/** Returns true if the error comes from an aborted request. */
export function isAbort(err) {
  return err !== null && typeof err === 'object' && err.name === 'AbortError';
}

/** Returns the display text of an error. An aborted request has none. */
export function errorText(err) {
  if (isAbort(err)) {
    return '';
  }
  if (err instanceof ApiError) {
    return err.message;
  }
  return 'The page had an unexpected error.';
}

function queryOf(params) {
  const query = new URLSearchParams();
  if (params) {
    Object.keys(params).forEach(function (name) {
      const value = params[name];
      if (value !== null && value !== undefined && value !== '') {
        query.append(name, String(value));
      }
    });
  }
  return query.toString();
}

function urlOf(path, params) {
  if (typeof path !== 'string' || !PATH.test(path)) {
    throw new ApiError(0, 'badRequest', 'The request path is not valid.');
  }
  const qs = queryOf(params);
  if (qs.length > MAX_QUERY) {
    throw new ApiError(0, 'badRequest', 'The filter values are too long.');
  }
  return 'api/' + path + (qs === '' ? '' : '?' + qs);
}

async function errorOf(resp) {
  const status = resp.status;
  const kind = kindOf(status);
  let message = STATUS_TEXT[status] || 'The server answered with status ' +
    String(status) + '.';
  if (JSON_TYPE.test(resp.headers.get('Content-Type') || '')) {
    try {
      const body = JSON.parse(await resp.text());
      if (body && typeof body.error === 'string' && status !== 401) {
        // The API error texts are fixed strings that hold no stored data.
        message = body.error;
      }
    } catch (e) {
      if (isAbort(e)) {
        throw e;
      }
      // A broken error body keeps the fixed text of the status.
    }
  }
  return new ApiError(status, kind, message);
}

async function request(method, path, params, headers, signal) {
  if (authLost) {
    throw new ApiError(401, 'auth', STATUS_TEXT[401]);
  }
  const url = urlOf(path, params);
  let resp;
  try {
    resp = await fetch(url, {
      method: method,
      headers: headers,
      credentials: 'same-origin',
      cache: 'no-store',
      signal: signal || null
    });
  } catch (e) {
    if (isAbort(e)) {
      throw e;
    }
    throw new ApiError(0, 'network', 'The server did not answer.');
  }
  if (!resp.ok) {
    const err = await errorOf(resp);
    if (err.kind === 'auth') {
      loseAuth();
    }
    throw err;
  }
  let body;
  try {
    if (!JSON_TYPE.test(resp.headers.get('Content-Type') || '')) {
      throw new TypeError('not JSON');
    }
    body = JSON.parse(await resp.text());
  } catch (e) {
    if (isAbort(e)) {
      throw e;
    }
    // A store failure after the response starts can cut the body short.
    throw new ApiError(resp.status, 'malformed',
      'The response was incomplete. Try again.');
  }
  if (body === null || typeof body !== 'object') {
    throw new ApiError(resp.status, 'malformed',
      'The response was incomplete. Try again.');
  }
  return body;
}

/** Reads the caller from api/me. The page calls this once at start. */
export function getMe(signal) {
  return request('GET', 'me', null, { Accept: 'application/json' }, signal);
}

/**
 * Returns the API client of one route. get and post take a path below api/,
 * for example 'traces' or 'traces/<hex>/delete'. A path segment holds only
 * letters, digits, '-' and '_'. get drops empty parameter values. post sends
 * the CSRF header that api/me names. The signal aborts every call of the
 * route when the route changes.
 */
export function createApi(me, signal) {
  const csrfHeader = me && typeof me.csrfHeader === 'string' &&
    me.csrfHeader !== '' ? me.csrfHeader : 'X-XSRF-HEADER';
  return Object.freeze({
    signal: signal,
    get: function (path, params) {
      return request('GET', path, params, { Accept: 'application/json' },
        signal);
    },
    post: function (path) {
      const headers = { Accept: 'application/json' };
      headers[csrfHeader] = '1';
      return request('POST', path, null, headers, signal);
    }
  });
}
