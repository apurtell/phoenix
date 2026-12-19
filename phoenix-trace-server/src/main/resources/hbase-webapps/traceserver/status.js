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

// The Status view for administrators: the ingest, writer and maintenance
// counters of the trace server that answers the request.
//
// The counters are totals since the server started. The rates come from the
// server, over a short window that all administrators share. The view does
// not poll, because each read goes to the audit log and moves the shared
// rate window. The Refresh button reads the counters again.
//
// The page hides this view from viewers, but the server makes the decision.
// A viewer who opens the view sees a notice, and a refusal from the server
// shows the same notice.

import { h, append, clear } from './dom.js';
import { fmtCount, fmtDuration, fmtEpochMs, fmtRate, toBig } from './fmt.js';
import { banner, dataTable, emptyState, kvTable, loading, mono, notice,
  renderError, section, timeMs, viewHeader } from './widgets.js';

const ZERO = BigInt('0');
const NS_PER_MS = BigInt('1000000');
const MS_PER_SECOND = BigInt('1000');
const SECONDS_PER_MINUTE = BigInt('60');
const SECONDS_PER_HOUR = BigInt('3600');
const SECONDS_PER_DAY = BigInt('86400');

const FORBIDDEN = 'You are not authorized for this view.';

// The ingest counters in a fixed order. A warn counter shows a problem when
// it is above zero. A violation counter shows a break of the sampling
// contract.
const COUNTERS = Object.freeze([
  Object.freeze({ key: 'spans_accepted', label: 'Spans accepted',
    short: 'Accepted', warn: false }),
  Object.freeze({ key: 'spans_truncated', label: 'Spans truncated',
    short: 'Truncated', warn: true,
    title: 'Accepted spans that lost attributes, events or text to a limit' }),
  Object.freeze({ key: 'spans_dropped', label: 'Spans dropped (queue full)',
    short: 'Dropped', warn: true }),
  Object.freeze({ key: 'spans_rejected', label: 'Spans rejected',
    short: 'Rejected', warn: true }),
  Object.freeze({ key: 'spans_rate_limited', label: 'Spans rate limited',
    short: 'Rate limited', warn: true }),
  Object.freeze({ key: 'requests_rejected', label: 'Requests rejected',
    short: 'Requests rejected', warn: true }),
  Object.freeze({ key: 'root_server_kind', label: 'Root spans of kind server',
    short: 'Server-kind roots', warn: true, violation: true }),
  Object.freeze({ key: 'root_server_service',
    label: 'Root spans from a server service', short: 'Server-service roots',
    warn: true, violation: true })
]);

function isPositive(value) {
  const v = toBig(value);
  return v !== null && v > ZERO;
}

/** Makes a count element. A warn count above zero gets the warn colour. */
function count(value, warn) {
  return h('span', { class: 'num' + (warn && isPositive(value) ?
    ' text-warn' : '') }, fmtCount(value));
}

/** Formats a number of seconds (a BigInt) as days, hours, minutes and seconds. */
function fmtSeconds(total) {
  if (total === null) {
    return '-';
  }
  let rest = total < ZERO ? ZERO : total;
  const days = rest / SECONDS_PER_DAY;
  rest -= days * SECONDS_PER_DAY;
  const hours = rest / SECONDS_PER_HOUR;
  rest -= hours * SECONDS_PER_HOUR;
  const minutes = rest / SECONDS_PER_MINUTE;
  const seconds = rest - minutes * SECONDS_PER_MINUTE;
  const parts = [];
  if (days > ZERO) {
    parts.push(String(days) + ' d');
  }
  if (hours > ZERO) {
    parts.push(String(hours) + ' h');
  }
  if (minutes > ZERO) {
    parts.push(String(minutes) + ' min');
  }
  if (seconds > ZERO || parts.length === 0) {
    parts.push(String(seconds) + ' s');
  }
  return parts.join(' ');
}

/** Returns the time from start to now in milliseconds as a BigInt, or null. */
function elapsedMs(startMs, nowMs) {
  const a = toBig(startMs);
  const b = toBig(nowMs);
  return a === null || b === null ? null : b - a;
}

/** Formats a millisecond decimal string as a duration. */
function msDuration(ms) {
  const v = toBig(ms);
  return v === null ? fmtDuration(ms) : fmtDuration(String(v * NS_PER_MS));
}

function retentionText(seconds) {
  if (typeof seconds !== 'number' || !Number.isSafeInteger(seconds)) {
    return seconds === null || seconds === undefined ? '-' : String(seconds);
  }
  return fmtSeconds(BigInt(String(seconds))) + ' (' + fmtCount(seconds) +
    ' seconds)';
}

function serverSection(body) {
  const up = elapsedMs(body.startMillis, body.timeMillis);
  return section('Server',
    kvTable([
      ['Server time', timeMs(body.timeMillis)],
      ['Started', timeMs(body.startMillis)],
      ['Uptime', fmtSeconds(up === null ? null : up / MS_PER_SECOND)],
      ['Rate window', msDuration(body.rateWindowMs)],
      ['Retention', retentionText(body.retentionSeconds)]
    ]),
    notice('The rates are per second over the rate window. All ' +
      'administrators share this window, so the window can be short.'));
}

function writerSection(body) {
  return section('Writer',
    kvTable([
      ['Queue depth', count(body.queueDepth, false)],
      ['Batches written', count(body.batches, false)],
      ['Spans written', count(body.spansWritten, false)],
      ['Spans written per second', fmtRate(body.spansWrittenPerSecond)],
      ['Last batch latency', fmtDuration(body.lastBatchNanos)],
      ['Largest batch latency', fmtDuration(body.maxBatchNanos)],
      ['Writer errors', count(body.writerErrors, true)],
      ['Spans lost', count(body.spansLost, true)],
      ['Spans tombstoned', count(body.spansTombstoned, false)]
    ]),
    notice('Spans tombstoned are late spans of deleted traces. The writer ' +
      'drops them on purpose.'));
}

function maintenanceSection(body) {
  return section('Maintenance',
    kvTable([
      ['Token file reloads', count(body.tokenReloads, false)],
      ['Token file reload failures', count(body.tokenReloadFailures, true)],
      ['Repeat deletions dropped', count(body.redeletesDropped, true)],
      ['Repeat deletion failures', count(body.redeleteFailures, true)]
    ]));
}

/** Returns the counter list: the known counters, then any other names. */
function counterList(totals) {
  const known = new Set(COUNTERS.map(function (c) {
    return c.key;
  }));
  const extra = Object.keys(totals || {}).filter(function (key) {
    return !known.has(key);
  }).sort().map(function (key) {
    return { key: key, label: key, short: key, warn: false };
  });
  return COUNTERS.concat(extra);
}

function objectOf(value) {
  return value !== null && typeof value === 'object' && !Array.isArray(value) ?
    value : {};
}

function ingestSection(body, counters) {
  const totals = objectOf(body.totals);
  const rates = objectOf(body.perSecond);
  return section('Ingest totals',
    dataTable({
      columns: [
        { key: 'label', label: 'Counter', sort: false, cell: function (row) {
          return h('span', { title: row.title || null }, row.label);
        } },
        { key: 'total', label: 'Total since start', sort: false,
          className: 'num', cell: function (row) {
            return count(totals[row.key], row.warn);
          } },
        { key: 'rate', label: 'Per second', sort: false, className: 'num',
          cell: function (row) {
            return fmtRate(rates[row.key]);
          } }
      ],
      rows: counters,
      caption: 'The counters of all ingest identities together'
    }));
}

function violationSection(body) {
  const totals = objectOf(body.totals);
  const names = Array.isArray(body.serverServiceNames) ?
    body.serverServiceNames : [];
  const kind = totals.root_server_kind;
  const service = totals.root_server_service;
  const found = isPositive(kind) || isPositive(service);
  const nameList = names.length === 0 ? h('span', { class: 'muted' }, 'none') :
    names.map(function (name, i) {
      return [i > 0 ? ', ' : null, mono(name)];
    });
  return section('Sampling contract violations',
    found ? banner('warn', 'A server started new traces. A server must ' +
      'trace a request only when the client traces it. Make sure that the ' +
      'HBase servers use the sampler parentbased_always_off.') :
      h('p', { class: 'notice status-ok' }, 'No violations since the server ' +
        'started.'),
    kvTable([
      ['Root spans of kind server', count(kind, true)],
      ['Root spans from a server service', count(service, true)],
      ['Server service names', h('span', null, nameList)]
    ]),
    notice('A root span of kind server, or a root span from one of the ' +
      'server service names, shows a server that samples on its own.'));
}

function identityCell(counter) {
  return function (row) {
    const totals = objectOf(row.totals);
    const rates = objectOf(row.perSecond);
    return h('span', { class: 'status-pair' },
      count(totals[counter.key], counter.warn),
      h('span', { class: 'status-rate muted' }, fmtRate(rates[counter.key])));
  };
}

function hasProblem(row, counters) {
  const totals = objectOf(row.totals);
  return counters.some(function (c) {
    return c.warn && isPositive(totals[c.key]);
  });
}

function identitySection(body, counters) {
  const rows = (Array.isArray(body.identities) ? body.identities : [])
    .filter(function (row) {
      return row !== null && typeof row === 'object';
    });
  const columns = [{ key: 'identity', label: 'Identity', sort: 'text',
    className: 'status-identity', cell: function (row) {
      return mono(row.identity);
    } }];
  counters.forEach(function (c) {
    columns.push({ key: c.key, label: c.short, title: c.label, sort: 'decimal',
      className: 'num',
      value: function (row) {
        return objectOf(row.totals)[c.key];
      },
      cell: identityCell(c) });
  });
  return section('Per ingest identity',
    rows.length === 0 ? emptyState('No ingest identity has sent data since ' +
      'the server started.') :
      dataTable({
        columns: columns,
        rows: rows,
        sortKey: 'identity',
        sortDir: 'asc',
        caption: 'Totals since start, with the rate per second below each ' +
          'total',
        rowClass: function (row) {
          return hasProblem(row, counters) ? 'status-row-warn' : null;
        }
      }),
    notice('An identity is a client certificate subject or a token name. ' +
      '<unauthenticated> counts requests without an allowed identity. ' +
      '<anonymous> counts all senders to an ingest listener without authentication. ' +
      '<other> counts the identities above the tracking limit.'));
}

/** Draws the Status view into main. */
export async function render(main, ctx) {
  append(main, viewHeader('Status', ctx));
  if (!ctx.me || ctx.me.admin !== true) {
    append(main, banner('warn', FORBIDDEN));
    return;
  }
  const results = h('div', { class: 'status-results' },
    loading('Loading the server status'));
  append(main, results);
  let body;
  try {
    body = await ctx.api.get('status', null);
  } catch (err) {
    if (!ctx.isCurrent()) {
      return;
    }
    clear(results);
    renderError(results, err, { retry: ctx.refresh, forbidden: FORBIDDEN });
    return;
  }
  if (!ctx.isCurrent()) {
    return;
  }
  clear(results);
  const counters = counterList(objectOf(body.totals));
  append(results,
    notice('These counters come from the trace server that answered, as of ' +
      fmtEpochMs(body.timeMillis) + '. Other trace servers keep their own ' +
      'counters, and a refresh can reach a different server.'),
    serverSection(body),
    violationSection(body),
    writerSection(body),
    ingestSection(body, counters),
    identitySection(body, counters),
    maintenanceSection(body));
}
