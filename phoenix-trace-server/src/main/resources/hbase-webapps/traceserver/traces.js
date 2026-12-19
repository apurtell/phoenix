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

// The Traces view: the list of recent traces with filters. The filters and
// the time window are in the route parameters, so a link keeps the view.
// The view checks each value before it sends a request. A value that is not
// valid is left out, and a notice tells the user.
//
// The first response echoes the time window that the server used. The next
// pages and the service suggestions use that window, so all the data comes
// from the same window. Only the start sort has more pages.
//
// The module also makes the shared table of trace summaries.

import { h, append, clear, link, replace, setAttr } from './dom.js';
import { ApiError, isAbort } from './api.js';
import { fmtCountOf, normSessionId, normTraceId, serviceClass, serviceLabel,
  toBig } from './fmt.js';
import { href, readWindow, windowQuery, withParams } from './state.js';
import { announce, badge, button, checkFilterText, dataTable, duration,
  emptyState, filterForm, loading, mono, notice, renderError, section, timeMs,
  timeNs, viewHeader, windowControl } from './widgets.js';

// The root span names of Phoenix statements. They fill the suggestion list
// of the root operation filter.
const ROOT_NAMES = Object.freeze(['phoenix.statement.query',
  'phoenix.statement.execute', 'phoenix.connection.commit',
  'phoenix.connection.rollback']);

const LIMITS = Object.freeze(['50', '100', '200', '500']);
const DEFAULT_LIMIT = '50';
const MAX_LIMIT = BigInt('500');
const DEFAULT_SORT = 'start';

// The API takes a duration in milliseconds up to the largest long value
// divided by one million.
const MAX_DURATION_MS = BigInt('9223372036854');
const DIGITS = new RegExp('^[0-9]{1,13}$');

// The view keeps the rows of all loaded pages. This bound keeps the page
// small. Narrower filters find older traces.
const MAX_ROWS = 5000;

// The service suggestions leave out this name. The operations data uses it
// for a span without a service, and it never matches a trace summary.
const UNKNOWN_SERVICE = '<unknown>';

const TEXT_FILTERS = Object.freeze(['service', 'op', 'user', 'tenant']);

/** Returns true if a value is a permitted duration filter in milliseconds. */
function isDurationMs(value) {
  return typeof value === 'string' && DIGITS.test(value) &&
    toBig(value) <= MAX_DURATION_MS;
}

/** Returns true if a value is a permitted page size. */
function isLimit(value) {
  const v = typeof value === 'string' && DIGITS.test(value) ?
    toBig(value) : null;
  return v !== null && v >= BigInt('1') && v <= MAX_LIMIT;
}

/**
 * Reads the filters of the view from the route parameters. Returns the
 * filters and the names of the parameters that were not valid. For an
 * own-scope viewer, the server always applies the user of the caller, so
 * the view ignores a user parameter.
 */
function readFilters(params, own) {
  const out = { error: false, sort: DEFAULT_SORT, limit: DEFAULT_LIMIT };
  const bad = [];
  TEXT_FILTERS.forEach(function (name) {
    const value = params[name];
    if (value === undefined || value === '' || (own && name === 'user')) {
      return;
    }
    if (checkFilterText(value) !== null) {
      bad.push(name);
    } else {
      out[name] = value;
    }
  });
  ['minDurationMs', 'maxDurationMs'].forEach(function (name) {
    const value = params[name];
    if (value === undefined || value === '') {
      return;
    }
    if (isDurationMs(value)) {
      out[name] = value;
    } else {
      bad.push(name);
    }
  });
  if (out.minDurationMs !== undefined && out.maxDurationMs !== undefined &&
      toBig(out.minDurationMs) > toBig(out.maxDurationMs)) {
    bad.push('maxDurationMs');
    delete out.maxDurationMs;
  }
  if (params.error !== undefined) {
    if (params.error === 'true') {
      out.error = true;
    } else if (params.error !== 'false' && params.error !== '') {
      bad.push('error');
    }
  }
  if (params.sort !== undefined) {
    if (params.sort === 'start' || params.sort === 'duration') {
      out.sort = params.sort;
    } else {
      bad.push('sort');
    }
  }
  if (params.limit !== undefined) {
    if (isLimit(params.limit)) {
      out.limit = String(toBig(params.limit));
    } else {
      bad.push('limit');
    }
  }
  return { filters: out, bad: bad };
}

/** Returns the API parameters of the filters, without the time window. */
function filterQuery(filters) {
  return {
    service: filters.service || null,
    op: filters.op || null,
    user: filters.user || null,
    tenant: filters.tenant || null,
    minDurationMs: filters.minDurationMs || null,
    maxDurationMs: filters.maxDurationMs || null,
    error: filters.error ? 'true' : null,
    sort: filters.sort,
    limit: filters.limit
  };
}

/**
 * Checks the values of the filter form. Returns the route parameter
 * changes, or an error text.
 */
function formChanges(values, own) {
  const min = values.minDurationMs;
  const max = values.maxDurationMs;
  if (min !== '' && !isDurationMs(min)) {
    return { error: 'The minimum duration must be a whole number of ' +
      'milliseconds.' };
  }
  if (max !== '' && !isDurationMs(max)) {
    return { error: 'The maximum duration must be a whole number of ' +
      'milliseconds.' };
  }
  if (min !== '' && max !== '' && toBig(min) > toBig(max)) {
    return { error: 'The minimum duration is more than the maximum ' +
      'duration.' };
  }
  return {
    changes: {
      service: values.service,
      op: values.op,
      user: own ? null : values.user,
      tenant: values.tenant,
      minDurationMs: min,
      maxDurationMs: max,
      error: values.error === 'true' ? 'true' : null,
      sort: values.sort === DEFAULT_SORT ? null : values.sort,
      limit: values.limit === DEFAULT_LIMIT ? null : values.limit
    }
  };
}

function limitOptions(current) {
  const values = LIMITS.indexOf(current) < 0 ? LIMITS.concat([current]) :
    LIMITS;
  return values.map(function (v) {
    return { value: v, label: v };
  });
}

function makeForm(ctx, filters, own) {
  const form = filterForm({
    fields: [
      { name: 'service', label: 'Service', suggest: true,
        hint: 'Suggestions can hold services without root spans.' },
      { name: 'op', label: 'Root operation', suggest: true, size: 'long',
        hint: 'The exact name of the root span.' },
      { name: 'user', label: 'User', readonly: own,
        hint: own ? 'You see your own traces only.' : null },
      { name: 'tenant', label: 'Tenant' },
      { name: 'minDurationMs', label: 'Min duration (ms)', type: 'number',
        min: 0, step: 1, size: 'short' },
      { name: 'maxDurationMs', label: 'Max duration (ms)', type: 'number',
        min: 0, step: 1, size: 'short' },
      { name: 'sort', label: 'Sort by', type: 'select', options: [
        { value: 'start', label: 'Start time' },
        { value: 'duration', label: 'Duration' }] },
      { name: 'limit', label: 'Page size', type: 'select',
        options: limitOptions(filters.limit) },
      { name: 'error', label: 'Errors only', type: 'checkbox' }
    ],
    values: {
      service: filters.service || '',
      op: filters.op || '',
      user: own ? ctx.me.user : (filters.user || ''),
      tenant: filters.tenant || '',
      minDurationMs: filters.minDurationMs || '',
      maxDurationMs: filters.maxDurationMs || '',
      sort: filters.sort,
      limit: filters.limit,
      error: filters.error ? 'true' : ''
    },
    submitLabel: 'Apply',
    onSubmit: function (values) {
      const result = formChanges(values, own);
      if (result.error) {
        form.setError(result.error);
        return;
      }
      ctx.navigate('traces', null, withParams(ctx.params, result.changes));
    }
  });
  form.setSuggestions('op', ROOT_NAMES);
  return form;
}

function traceLink(row, content) {
  const id = normTraceId(row.traceId);
  return id === null ? content : link(href('trace', id, null), content);
}

function serviceCell(row) {
  return h('span', null, h('span', { class: 'swatch ' +
    serviceClass(row.service), 'aria-hidden': 'true' }),
    serviceLabel(row.service));
}

function sessionCell(row) {
  if (row.sessionId === null || row.sessionId === undefined) {
    return null;
  }
  const id = normSessionId(row.sessionId);
  return id === null ? mono(row.sessionId) :
    link(href('session', id, null), id, { class: 'mono' });
}

/**
 * Makes a table of trace summaries.
 * opts holds sortKey, sortDir, onSort, empty, caption and showSession
 * (default true). Each row links to the Trace Detail view. The table has
 * no actions, because a trace is deleted only in the Trace Detail view.
 */
export function traceTable(rows, opts) {
  const o = opts || {};
  const columns = [
    { key: 'startNs', label: 'Start', sort: 'decimal',
      cell: function (row) {
        return timeNs(row.startNs);
      } },
    { key: 'durationNs', label: 'Duration', sort: 'decimal', className: 'num',
      cell: function (row) {
        return duration(row.durationNs);
      } },
    { key: 'service', label: 'Service', sort: 'text',
      value: function (row) {
        return serviceLabel(row.service);
      },
      cell: serviceCell },
    { key: 'rootName', label: 'Root operation', sort: 'text',
      cell: function (row) {
        return traceLink(row, row.rootName === null ||
          row.rootName === undefined ? '(no name)' : String(row.rootName));
      } },
    { key: 'error', label: 'Status', sort: 'number',
      value: function (row) {
        return row.error === true ? 1 : 0;
      },
      cell: function (row) {
        return row.error === true ? badge('Error', 'error') : '';
      } },
    { key: 'user', label: 'User', sort: 'text' },
    { key: 'tenant', label: 'Tenant', sort: 'text' }
  ];
  if (o.showSession !== false) {
    columns.push({ key: 'sessionId', label: 'Session', sort: 'decimal',
      cell: sessionCell });
  }
  columns.push({ key: 'traceId', label: 'Trace id', sort: 'text',
    cell: function (row) {
      return traceLink(row, mono(row.traceId));
    } });
  return dataTable({
    columns: columns,
    rows: rows,
    caption: o.caption || null,
    sortKey: o.sortKey || null,
    sortDir: o.sortDir || 'asc',
    onSort: o.onSort || null,
    empty: o.empty || 'No traces.'
  });
}

/**
 * Returns a notice if a trace id shows in more than one row, or null. The
 * store can hold two summary rows of one trace after an ingest retry.
 */
export function duplicateNotice(rows) {
  const seen = new Set();
  const repeated = rows.some(function (row) {
    if (seen.has(row.traceId)) {
      return true;
    }
    seen.add(row.traceId);
    return false;
  });
  return repeated ? notice('Some traces show in more than one row, because ' +
    'the store holds more than one summary row for them.') : null;
}

/** Returns the trace rows of a response, or an empty list. */
export function summaries(body) {
  return Array.isArray(body.traces) ? body.traces : [];
}

/**
 * Reads the service names of the window for the suggestion list. The list
 * is a help only, so a failure of the call does not change the view.
 */
async function loadSuggestions(ctx, form, win) {
  let body;
  try {
    body = await ctx.api.get('services', { from: win.from, to: win.to });
  } catch (e) {
    if (isAbort(e) || e instanceof ApiError) {
      return;
    }
    throw e;
  }
  if (!ctx.isCurrent() || !Array.isArray(body.services)) {
    return;
  }
  form.setSuggestions('service', body.services.filter(function (name) {
    return typeof name === 'string' && name !== '' && name !== UNKNOWN_SERVICE;
  }));
}

/** Draws the Traces view into main. */
export async function render(main, ctx) {
  const own = !ctx.me.admin && ctx.me.scope === 'own';
  const read = readFilters(ctx.params, own);
  const filters = read.filters;
  const win = readWindow(ctx.params);
  const form = makeForm(ctx, filters, own);
  const results = h('div', null, loading('Loading traces'));
  append(main, viewHeader('Traces', ctx),
    windowControl(ctx.params, function (p) {
      ctx.navigate('traces', null, withParams(ctx.params, p));
    }),
    form.element);
  if (!win.valid) {
    append(main, notice('The time window in the link is not valid. The ' +
      'view shows the default window.', 'warn'));
  }
  if (read.bad.length > 0) {
    append(main, notice('The link has filter values that are not valid. ' +
      'The view leaves them out: ' + read.bad.join(', ') + '.', 'warn'));
  }
  append(main, results);

  const query = filterQuery(filters);
  const first = withParams(query, windowQuery(win, Date.now()));
  let body;
  try {
    body = await ctx.api.get('traces', first);
  } catch (e) {
    if (ctx.isCurrent()) {
      clear(results);
      renderError(results, e, { retry: ctx.refresh });
    }
    return;
  }
  if (!ctx.isCurrent()) {
    return;
  }
  // Later pages and the suggestions use the window of the first response.
  const echoed = { from: body.from, to: body.to };
  const page = {
    rows: summaries(body).slice(),
    cursor: typeof body.nextCursor === 'string' ? body.nextCursor : null,
    sortKey: null,
    sortDir: 'asc'
  };
  drawResults(ctx, results, filters, query, echoed, page);
  // The view is ready when the results show. The suggestions come later and
  // do not delay the focus or the announcement of the view. The page error
  // handler records a fault of the call.
  loadSuggestions(ctx, form, echoed);
}

/** Draws the list of loaded rows, with the paging control below it. */
function drawResults(ctx, results, filters, query, echoed, page) {
  const tableBox = h('div', null);
  // The paging box takes the focus when the last page loads and the paging
  // button goes away, because the box is where that button was.
  const more = h('div', { tabindex: -1 });
  const summary = h('p', { class: 'muted' });

  function drawTable() {
    replace(tableBox, traceTable(page.rows, {
      sortKey: page.sortKey,
      sortDir: page.sortDir,
      onSort: function (key, dir) {
        page.sortKey = key;
        page.sortDir = dir;
      },
      caption: 'Traces in the window',
      empty: 'No traces with a root span in this window.'
    }), duplicateNotice(page.rows));
    replace(summary, String(page.rows.length) +
      (page.rows.length === 1 ? ' trace from ' : ' traces from '),
      timeMs(echoed.from), ' to ', timeMs(echoed.to), '.');
  }

  /** Draws the paging control and returns its button, or null. */
  function drawMore() {
    clear(more);
    if (filters.sort !== 'start') {
      append(more, notice('The duration sort shows the longest ' +
        filters.limit + ' traces only. It has no further pages.'));
      return null;
    }
    if (page.cursor === null) {
      return null;
    }
    if (page.rows.length >= MAX_ROWS) {
      append(more, notice('The view shows at most ' + String(MAX_ROWS) +
        ' traces. Narrow the filters or the time window to see older ' +
        'traces.'));
      return null;
    }
    const next = button('Load older traces', loadMore);
    append(more, next);
    return next;
  }

  // A new draw removes the button that had the focus. The focus then goes
  // to the new button, or to the paging box when no more pages exist. A
  // focus that the user moved during the load stays where it is. The page
  // does not scroll, so the first new rows stay in view.
  function refocus(next) {
    const active = document.activeElement;
    if (active && active !== document.body && active.isConnected) {
      return;
    }
    (next || more).focus({ preventScroll: true });
  }

  async function loadMore(event) {
    setAttr(event.currentTarget, 'disabled', true);
    const status = loading('Loading older traces');
    append(more, status);
    let next;
    try {
      next = await ctx.api.get('traces', withParams(query,
        { from: echoed.from, to: echoed.to, cursor: page.cursor }));
    } catch (e) {
      if (ctx.isCurrent()) {
        refocus(drawMore());
        renderError(more, e, null);
      }
      return;
    }
    if (!ctx.isCurrent()) {
      return;
    }
    const added = summaries(next);
    page.rows = page.rows.concat(added);
    page.cursor = typeof next.nextCursor === 'string' ? next.nextCursor : null;
    drawTable();
    refocus(drawMore());
    announce('Loaded ' + fmtCountOf(String(added.length), 'older trace',
      'older traces') + '.');
  }

  drawTable();
  if (page.rows.length === 0) {
    append(tableBox, emptyState('A trace shows here only after its root ' +
      'span arrives. Spans of a trace can exist before that.'));
  }
  drawMore();
  replace(results, section('Results', summary, tableBox, more));
}
