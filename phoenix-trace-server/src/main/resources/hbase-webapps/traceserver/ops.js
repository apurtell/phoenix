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

// The Operations view: a table of call counts, errors and latency
// percentiles for each service and operation in the time window.
//
// The server sorts the rows and applies the row limit. A click on a column
// header sorts only the rows that the server returned, in the page. The
// time window, the service filter, the server sort and the limit are in the
// route parameters, so a link keeps the view.
//
// The service suggestions come from a second call. That call uses the
// window that the first response echoes, so both calls read the same
// minutes.

import { h, append, clear } from './dom.js';
import { ApiError, isAbort } from './api.js';
import { errorRate, fmtCount, fmtDuration, fmtPercent, serviceClass,
  toBig } from './fmt.js';
import { readWindow, windowQuery, withParams } from './state.js';
import { checkFilterText, dataTable, emptyState, filterForm, loading, notice,
  renderError, section, timeMs, viewHeader, windowControl } from './widgets.js';

// The sort orders of the server. The server sorts the name order up and
// every other order down.
const SORTS = Object.freeze([
  Object.freeze({ value: 'count', label: 'Most calls', key: 'count', dir: 'desc' }),
  Object.freeze({ value: 'errors', label: 'Most errors', key: 'errors', dir: 'desc' }),
  Object.freeze({ value: 'p99', label: 'Slowest p99', key: 'p99Ns', dir: 'desc' }),
  Object.freeze({ value: 'name', label: 'Operation name', key: 'name', dir: 'asc' })
]);
const DEFAULT_SORT = 'count';

const LIMITS = Object.freeze(['100', '1000', '5000']);
const DEFAULT_LIMIT = '1000';

const PERCENTILE_TITLE = 'An estimate from a log-scale latency histogram';

function sortOf(value) {
  return SORTS.find(function (item) {
    return item.value === value;
  }) || null;
}

/**
 * Reads the filters of the view from the route parameters. A value that is
 * not valid is replaced by its default, and its name goes to the bad list.
 */
function readFilters(params) {
  const bad = [];
  let service = params.service === undefined ? '' : String(params.service).trim();
  if (checkFilterText(service) !== null) {
    bad.push('service');
    service = '';
  }
  let sort = params.sort === undefined ? DEFAULT_SORT : params.sort;
  if (sortOf(sort) === null) {
    bad.push('sort');
    sort = DEFAULT_SORT;
  }
  let limit = params.limit === undefined ? DEFAULT_LIMIT : params.limit;
  if (LIMITS.indexOf(limit) < 0) {
    bad.push('limit');
    limit = DEFAULT_LIMIT;
  }
  return { service: service, sort: sort, limit: limit, bad: bad };
}

function filterControls(ctx, filters) {
  return filterForm({
    fields: [
      { name: 'service', label: 'Service', type: 'text', suggest: true,
        placeholder: 'All services', size: 'long',
        title: 'The exact service name of the operations data' },
      { name: 'sort', label: 'Server sort', type: 'select',
        options: SORTS.map(function (item) {
          return { value: item.value, label: item.label };
        }) },
      { name: 'limit', label: 'Rows', type: 'select',
        options: LIMITS.map(function (value) {
          return { value: value, label: fmtCount(value) };
        }) }
    ],
    values: filters,
    submitLabel: 'Apply',
    onSubmit: function (values) {
      ctx.navigate('ops', null, withParams(ctx.params, {
        service: values.service,
        sort: values.sort === DEFAULT_SORT ? null : values.sort,
        limit: values.limit === DEFAULT_LIMIT ? null : values.limit
      }));
    }
  });
}

/** Makes the service cell: a colour mark and the name as text. */
function serviceCell(row) {
  return h('span', { class: 'ops-service ' + serviceClass(row.service) },
    h('span', { class: 'swatch', 'aria-hidden': 'true' }), row.service);
}

function errorsCell(row) {
  const errors = toBig(row.errors);
  const text = fmtCount(row.errors);
  return errors !== null && errors > BigInt('0') ?
    h('span', { class: 'text-error' }, text) : text;
}

// An operation without histogram samples has null percentiles. The cell
// shows a dash, and the decimal sort puts the row below every value in the
// descending order.
function percentileColumn(key, label) {
  return { key: key, label: label, sort: 'decimal', className: 'num',
    title: PERCENTILE_TITLE,
    cell: function (row) {
      return fmtDuration(row[key]);
    } };
}

function opsTable(body, sort) {
  const columns = [
    { key: 'service', label: 'Service', sort: 'text', cell: serviceCell },
    { key: 'name', label: 'Operation', sort: 'text', className: 'ops-name' },
    { key: 'count', label: 'Calls', sort: 'decimal', className: 'num',
      cell: function (row) {
        return fmtCount(row.count);
      } },
    { key: 'errors', label: 'Errors', sort: 'decimal', className: 'num',
      cell: errorsCell },
    { key: 'rate', label: 'Error rate', sort: 'number', className: 'num',
      value: function (row) {
        return errorRate(row.errors, row.count);
      },
      cell: function (row) {
        return fmtPercent(row.errors, row.count);
      } },
    percentileColumn('p50Ns', 'p50 (approx.)'),
    percentileColumn('p95Ns', 'p95 (approx.)'),
    percentileColumn('p99Ns', 'p99 (approx.)')
  ];
  const order = sortOf(sort);
  return dataTable({
    columns: columns,
    rows: Array.isArray(body.ops) ? body.ops : [],
    sortKey: order.key,
    sortDir: order.dir,
    caption: 'Operations in the window. A column header sorts the rows shown.',
    empty: 'No operations in this window.'
  });
}

/** Asks for the service names of the window and adds them as suggestions. */
async function loadServices(ctx, form, body) {
  try {
    const services = await ctx.api.get('services',
      { from: body.from, to: body.to });
    if (ctx.isCurrent() && Array.isArray(services.services)) {
      form.setSuggestions('service', services.services);
    }
  } catch (err) {
    // The suggestions are optional. The table stays without them.
    if (!isAbort(err) && !(err instanceof ApiError)) {
      throw err;
    }
  }
}

function notes(body, filters) {
  const out = [];
  out.push(h('p', { class: 'notice ops-window' }, 'Window: ',
    timeMs(body.from), ' to ', timeMs(body.to),
    '. The data has one-minute resolution, so the server rounds the ' +
    'window to whole minutes.'));
  if (body.truncated === true) {
    out.push(notice('The result is incomplete. The server reached a row ' +
      'limit, or returned only the top ' + fmtCount(filters.limit) +
      ' operations in its sort order. A column sort orders only the rows ' +
      'shown.', 'warn'));
  }
  if (typeof body.badHistograms === 'number' && body.badHistograms > 0) {
    out.push(notice(fmtCount(body.badHistograms) + ' latency histograms ' +
      'could not be read. Their calls and errors are counted, but the ' +
      'percentiles do not include them.', 'warn'));
  }
  return out;
}

/** Draws the Operations view into main. */
export async function render(main, ctx) {
  const win = readWindow(ctx.params);
  const filters = readFilters(ctx.params);
  const form = filterControls(ctx, filters);
  const results = h('div', { class: 'ops-results' },
    loading('Loading operations'));
  append(main, viewHeader('Operations', ctx),
    windowControl(ctx.params, function (p) {
      ctx.navigate('ops', null, withParams(ctx.params, p));
    }),
    form.element);
  if (!win.valid) {
    append(main, notice('The time window in the link is not valid. The ' +
      'view shows the default window.', 'warn'));
  }
  if (filters.bad.length > 0) {
    append(main, notice('Some filter values in the link are not valid and ' +
      'are not used: ' + filters.bad.join(', ') + '.', 'warn'));
  }
  append(main, results);

  const query = windowQuery(win, Date.now());
  query.service = filters.service;
  query.sort = filters.sort;
  query.limit = filters.limit;
  let body;
  try {
    body = await ctx.api.get('ops', query);
  } catch (err) {
    if (isAbort(err) || !ctx.isCurrent()) {
      return;
    }
    clear(results);
    renderError(results, err, { retry: ctx.refresh });
    return;
  }
  if (!ctx.isCurrent()) {
    return;
  }
  clear(results);
  const rows = Array.isArray(body.ops) ? body.ops : [];
  append(results, notes(body, filters));
  if (rows.length === 0) {
    append(results, emptyState(filters.service === '' ?
      'No operations in this window.' :
      'No operations of this service in this window.'));
  } else {
    append(results, opsTable(body, filters.sort));
  }
  append(results, section('About this data',
    notice('The counts add up the data of every trace server. The ' +
      'percentiles are estimates from log-scale histograms.'),
    notice('HBase table operations show only the verb, so these names can ' +
      'differ from the span names in the trace detail.')));
  // The view is ready when the table shows. The suggestions come later and
  // do not delay the focus or the announcement of the view. The page error
  // handler records a fault of the call.
  loadServices(ctx, form, body);
}
