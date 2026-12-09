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

// The Trace Detail view: a summary, an SVG waterfall, a side panel for the
// selected span and a table of critical path time per service.
//
// The server computes the layout. It sends the spans in display order with
// the depth, the bar position as fractions of the trace, the critical path,
// the clock skew and the orphan flags. This view only draws that layout and
// never sorts or measures the spans again.
//
// All 64-bit values stay strings. The view uses BigInt only for the axis
// ticks, the event offsets, the service shares and the critical part of a
// span. Trace data goes into the page only as text, through dom.js and the
// shared widgets.

import { h, s, append, clear, link, replace, setAttr } from './dom.js';
import { fmtCount, fmtCountOf, fmtDuration, fmtPercent, errorRate, kindLabel,
  normSessionId, renderValue, serviceLabel, statusLabel, traceServiceClasses,
  toBig } from './fmt.js';
import { href } from './state.js';
import { badge, button, closeValueBox, confirmDialog, cutValue, dataTable,
  emptyState, kvTable, loading, mono, notice, renderError, section, timeNs,
  viewHeader } from './widgets.js';

// The root span attribute that holds the session id of a statement trace.
const SESSION_ATTR = 'phoenix.trace.session.id';

const NOT_FOUND = 'Trace not found. The trace does not exist, it has ' +
  'expired, or you cannot see it.';

// Waterfall geometry in CSS pixels.
const ROW_H = 22;
const BAR_PAD = 5;
const AXIS_H = 28;
const TICKS = 5;
const CHAR_W = 7;
// A shortened row label keeps a short stub of the service name. The span
// name keeps a minimum number of characters.
const SVC_STUB = 6;
const MIN_NAME = 4;
const INDENT = 12;
const MAX_INDENT_SHARE = 0.5;
const FLAG_W = 44;
const DUR_W = 76;
const MIN_WIDTH = 560;
const FALLBACK_WIDTH = 960;
const PAGE_ROWS = 10;
const ELLIPSIS = '\u2026';

// The tooltips of the two time measures. Self time cannot tell waiting from
// work, because the trace does not show what a span waits for.
const SELF_TIME_TIP = 'Time that no child span covers. It includes waiting ' +
  'that the trace does not show.';
const CRITICAL_TIME_TIP = 'Time on the critical path that the spans of this ' +
  'service own. The critical path is the chain of spans that sets the ' +
  'trace duration, so the times of all services add up to the duration.';

function num(value) {
  return typeof value === 'number' && Number.isFinite(value) ? value : 0;
}

function fraction(value) {
  return Math.min(1, Math.max(0, num(value)));
}

function px(value) {
  return Math.round(value * 10) / 10;
}

function plural(count, one, many) {
  return fmtCount(count) + ' ' + (count === 1 ? one : many);
}

function cut(textValue, max) {
  if (max <= 1) {
    return '';
  }
  return textValue.length <= max ? textValue :
    textValue.slice(0, max - 1) + ELLIPSIS;
}

function spanName(span) {
  const n = span.name;
  return n === null || n === undefined || n === '' ? '(no name)' : String(n);
}

function depthOf(span) {
  const d = span.depth;
  return Number.isInteger(d) && d > 0 ? Math.min(d, 256) : 0;
}

function isPlainObject(value) {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function hasOwn(obj, key) {
  return Object.prototype.hasOwnProperty.call(obj, key);
}

/**
 * Returns the critical part of a span that is only partly critical. A child
 * that ends after its parent is critical only up to the end of that parent.
 * The part holds its length in nanoseconds and its share of the bar. The
 * function returns null for a span that is not critical or is fully critical.
 * A span without a known critical end is fully critical.
 */
function criticalPart(span) {
  if (span.critical !== true) {
    return null;
  }
  const end = toBig(span.criticalEndNs);
  const start = toBig(span.offsetNs);
  const length = toBig(span.durationNs);
  if (end === null || start === null || length === null) {
    return null;
  }
  const part = end > start ? end - start : BigInt(0);
  if (part >= length) {
    return null;
  }
  return { ns: String(part),
    share: fraction(errorRate(String(part), String(length))) };
}

/** Returns the marks of a span as words, for labels and tooltips. */
function markWords(span) {
  const words = [];
  const part = criticalPart(span);
  if (part !== null) {
    words.push('critical path for the first ' + fmtDuration(part.ns));
  } else if (span.critical === true) {
    words.push('critical path');
  }
  if (span.error === true) {
    words.push('error');
  }
  if (span.clockSkew === true) {
    words.push('clock skew adjusted by ' + fmtDuration(span.skewNs));
  }
  if (span.orphan === true) {
    words.push('orphan');
  }
  if (span.corrupt === true) {
    words.push('partly unreadable');
  }
  return words;
}

/**
 * Finds the session id in the attributes of a root span. A stored int32
 * value arrives as a JSON number and an int64 value as a string, so the
 * value becomes a string before the check.
 */
function sessionOf(spans) {
  for (let i = 0; i < spans.length; i += 1) {
    const span = spans[i];
    const root = depthOf(span) === 0 && span.orphan !== true &&
      (span.parentId === null || span.parentId === undefined);
    if (root && isPlainObject(span.attributes) &&
        hasOwn(span.attributes, SESSION_ATTR)) {
      const v = span.attributes[SESSION_ATTR];
      const raw = typeof v === 'number' || typeof v === 'string' ?
        String(v) : null;
      return { raw: raw === null ? renderValue(v) : raw,
        id: raw === null ? null : normSessionId(raw) };
    }
  }
  return null;
}

/** Returns the difference a - b of two decimal strings, or null. */
function minus(a, b) {
  const x = toBig(a);
  const y = toBig(b);
  return x === null || y === null ? null : String(x - y);
}

/**
 * Returns the parts of a key, with a line break point after each dot and
 * each underscore. Thus a narrow key column wraps a long key between its
 * words. A key without these separators wraps at any character.
 */
function breakKey(key) {
  const out = [];
  let start = 0;
  for (let i = 0; i < key.length - 1; i += 1) {
    const c = key.charAt(i);
    if (c === '.' || c === '_') {
      out.push(key.slice(start, i + 1), h('wbr', null));
      start = i + 1;
    }
  }
  out.push(key.slice(start));
  return out;
}

/**
 * Returns the key of the expanded state of one value. The key holds the
 * trace, the span, the section and the attribute key. Thus a value keeps
 * its state when the panel shows the span again.
 */
function valueKey(place, key) {
  return JSON.stringify([place.trace, place.span, place.section, key]);
}

/** Makes the element of one value. A long value shows cut. */
function valueOf(value, place, key, tag) {
  return cutValue(renderValue(value), { tag: tag,
    className: 'trace-value mono', stateKey: valueKey(place, key) });
}

/** Returns the place of a section of the side panel. */
function placeOf(trace, span, name) {
  return { trace: String(trace.traceId), span: String(span.spanId),
    section: name };
}

/**
 * Makes a table of an attribute or resource document. place names the
 * trace, the span and the section of the document.
 */
function attrTable(doc, corrupt, place) {
  if (doc === null || doc === undefined) {
    return emptyState(corrupt ? 'None, or the data could not be decoded.' :
      'None.');
  }
  if (!isPlainObject(doc)) {
    return valueOf(doc, place, null, 'p');
  }
  const keys = Object.keys(doc).sort(function (a, b) {
    return a < b ? -1 : (a > b ? 1 : 0);
  });
  if (keys.length === 0) {
    return emptyState('None.');
  }
  return kvTable(keys.map(function (key) {
    return [h('span', { class: 'mono' }, key === '' ? '(empty key)' :
      breakKey(key)),
      valueOf(doc[key], place, key, 'span')];
  }));
}

/**
 * Makes the list of the events of a span. Each event is its own section
 * of the expanded state.
 */
function eventList(events, traceStartNs, corrupt, place) {
  if (events === null || events === undefined) {
    return emptyState(corrupt ? 'None, or the data could not be decoded.' :
      'None.');
  }
  if (!isPlainObject(events) || !Array.isArray(events.events)) {
    return valueOf(events, place, null, 'p');
  }
  if (events.events.length === 0) {
    return emptyState('None.');
  }
  const list = h('ol', { class: 'trace-events' });
  events.events.forEach(function (ev, index) {
    const evPlace = { trace: place.trace, span: place.span,
      section: 'event ' + String(index) };
    if (!isPlainObject(ev)) {
      append(list, h('li', { class: 'trace-event' },
        valueOf(ev, evPlace, null, 'span')));
      return;
    }
    const offset = minus(ev.timeNs, traceStartNs);
    const at = offset === null ? '-' : (offset.charAt(0) === '-' ?
      fmtDuration(offset) : '+' + fmtDuration(offset));
    append(list, h('li', { class: 'trace-event' },
      h('div', { class: 'trace-event-head' },
        h('span', { class: 'trace-event-name' },
          ev.name === null || ev.name === undefined ? '(no name)' :
            String(ev.name)),
        ' ', h('span', { class: 'muted', title: 'Time after the trace start' },
          at),
        ' ', timeNs(ev.timeNs)),
      attrTable(ev.attributes, false, evPlace)));
  });
  return list;
}

/** Makes the content of the side panel for one span. */
function panelContent(trace, span, colour) {
  const service = h('span', null,
    h('span', { class: 'swatch ' + colour(span.service),
      'aria-hidden': 'true' }),
    serviceLabel(span.service));
  const status = h('span', null, statusLabel(span.status),
    span.error === true ? [' ', badge('Error', 'error')] : null);
  const skew = span.clockSkew === true ?
    'The bar moved by ' + fmtDuration(span.skewNs) + ' (' +
      String(span.skewNs) + ' ns) to stay inside its parent. The raw ' +
      'start time above is not changed.' : 'None.';
  const part = criticalPart(span);
  const pairs = [
    ['Name', spanName(span)],
    ['Service', service],
    ['Span id', mono(span.spanId)],
    ['Parent id', span.parentId === null || span.parentId === undefined ?
      'None (a root span)' : mono(span.parentId)],
    ['Kind', kindLabel(span.kind)],
    ['Status', status],
    ['Status message', span.statusMessage === null ||
      span.statusMessage === undefined ? null : String(span.statusMessage)],
    ['Start', [timeNs(span.startNs), ' ', mono(String(span.startNs) + ' ns')]],
    ['Offset', fmtDuration(span.offsetNs) + ' after the trace start'],
    ['Duration', [fmtDuration(span.durationNs), ' ',
      mono(String(span.durationNs) + ' ns')]],
    [h('span', { title: SELF_TIME_TIP }, 'Self time'),
      fmtDuration(span.selfNs)],
    ['Depth', String(depthOf(span))],
    ['Ingest principal', span.ingestPrincipal === null ||
      span.ingestPrincipal === undefined ? 'Unknown' :
      mono(span.ingestPrincipal)],
    ['Critical path', part !== null ? 'Yes (first ' + fmtDuration(part.ns) +
      ')' : (span.critical === true ? 'Yes' : 'No')],
    ['Clock skew', skew],
    ['Orphan', span.orphan === true ?
      'Yes. The parent span was not received.' : 'No']
  ];
  return [
    h('h3', { class: 'trace-panel-title' }, spanName(span)),
    span.corrupt === true ? notice('Part of this span could not be ' +
      'decoded. A field that could not be decoded shows as None.', 'error') :
      null,
    kvTable(pairs),
    section('Attributes', attrTable(span.attributes, span.corrupt === true,
      placeOf(trace, span, 'attributes'))),
    section('Resource', attrTable(span.resource, span.corrupt === true,
      placeOf(trace, span, 'resource'))),
    section('Events', eventList(span.events, trace.startNs,
      span.corrupt === true, placeOf(trace, span, 'events')))
  ];
}

/** Returns the axis ticks as offsets in nanoseconds (decimal strings). */
function ticks(durationNs) {
  const total = toBig(durationNs);
  const out = [];
  for (let i = 0; i <= TICKS; i += 1) {
    out.push(total === null || total < BigInt(0) ? '0' :
      String(total * BigInt(i) / BigInt(TICKS)));
  }
  return out;
}

/**
 * Makes the waterfall. It has a fixed axis above a scroll box of rows. The
 * rows are options of a listbox: one row has the focus stop, the arrow
 * keys move the selection, and a click selects a row. The drawing follows
 * the width of the scroll box and is drawn again when the width changes.
 */
function waterfall(ctx, trace, spans, colour, onSelect) {
  const synthetic = trace.syntheticRoot === true;
  const tickNs = ticks(trace.durationNs);
  const axisWrap = h('div', { class: 'trace-axis-wrap', 'aria-hidden': 'true' });
  const scroller = h('div', { class: 'trace-scroll' });
  const element = h('div', { class: 'trace-wf' }, axisWrap, scroller);
  const st = { width: 0, selected: 0, rows: [], frame: 0 };

  function geometry(width) {
    const w = Math.max(MIN_WIDTH, Math.floor(width));
    const labelW = Math.min(420, Math.max(180, Math.round(w * 0.3)));
    const x0 = labelW + FLAG_W;
    const barW = Math.max(40, w - x0 - DUR_W);
    return { w: w, labelW: labelW, x0: x0, barW: barW };
  }

  function drawAxis(g) {
    const svg = s('svg', { class: 'trace-svg trace-axis', width: g.w,
      height: AXIS_H, viewBox: '0 0 ' + g.w + ' ' + AXIS_H });
    append(svg, s('rect', { class: 'trace-axis-bg', x: 0, y: 0, width: g.w,
      height: AXIS_H }),
    s('text', { class: 'trace-head', x: 8, y: AXIS_H / 2,
      'dominant-baseline': 'central' }, 'Span'),
    s('text', { class: 'trace-head', x: g.w - 4, y: AXIS_H / 2,
      'text-anchor': 'end', 'dominant-baseline': 'central' }, 'Duration'));
    tickNs.forEach(function (ns, i) {
      const x = px(g.x0 + g.barW * i / TICKS);
      const anchor = i === 0 ? 'start' : (i === TICKS ? 'end' : 'middle');
      append(svg, s('line', { class: 'trace-grid', x1: x, y1: AXIS_H - 6,
        x2: x, y2: AXIS_H }),
      s('text', { class: 'trace-tick', x: x, y: AXIS_H / 2 - 2,
        'text-anchor': anchor, 'dominant-baseline': 'central' },
      fmtDuration(ns)));
    });
    return svg;
  }

  function label(span, g, y, depth) {
    const indent = Math.min(depth * INDENT, g.labelW * MAX_INDENT_SHARE);
    const x = 12 + indent;
    const room = Math.floor((g.labelW - x - 4) / CHAR_W);
    // A span name that fits shows in full. The service name then uses the
    // space that is left. A span name that does not fit gives some space to a
    // short stub of the service name. Thus a child row looks different from
    // its parent when both rows have the same long span name.
    const service = serviceLabel(span.service);
    const full = spanName(span);
    const keep = Math.max(2, Math.min(service.length, SVC_STUB + 1)) + 1;
    const name = full.length <= room ? full :
      cut(full, Math.max(MIN_NAME, room - keep));
    const left = room - name.length - 1;
    const svc = left > 1 ? cut(service, left) : '';
    return s('text', { class: 'trace-name', x: px(x), y: y + ROW_H / 2,
      'dominant-baseline': 'central' }, name,
    svc === '' ? null : s('tspan', { class: 'trace-svc-name' }, ' ' + svc));
  }

  function flags(span, g, y) {
    const out = [];
    const cy = y + ROW_H / 2;
    if (span.error === true) {
      out.push(s('text', { class: 'trace-flag trace-flag-error',
        x: g.labelW + 6, y: cy, 'dominant-baseline': 'central' }, '!'));
    }
    if (span.clockSkew === true) {
      out.push(s('text', { class: 'trace-flag trace-flag-skew',
        x: g.labelW + 18, y: cy, 'dominant-baseline': 'central' }, '~'));
    }
    if (span.orphan === true) {
      out.push(s('text', { class: 'trace-flag trace-flag-orphan',
        x: g.labelW + 30, y: cy, 'dominant-baseline': 'central' }, '?'));
    }
    return out;
  }

  function barClass(span, part) {
    let cls = 'trace-bar ' + colour(span.service);
    if (span.critical === true && part === null) {
      cls += ' trace-crit';
    }
    if (span.error === true) {
      cls += ' trace-err';
    }
    if (span.orphan === true) {
      cls += ' trace-orphan';
    }
    return cls;
  }

  function tooltip(span) {
    const words = markWords(span);
    return spanName(span) + '\n' + serviceLabel(span.service) + '\n' +
      'Duration ' + fmtDuration(span.durationNs) + ', starts ' +
      fmtDuration(span.offsetNs) + ' after the trace start' +
      (words.length > 0 ? '\n' + words.join(', ') : '');
  }

  function row(span, index, g, top) {
    const y = top + index * ROW_H;
    const depth = depthOf(span) + (synthetic ? 1 : 0);
    const bx = g.x0 + fraction(span.left) * g.barW;
    const bw = Math.max(1, fraction(span.width) * g.barW);
    const barX = px(Math.min(bx, g.x0 + g.barW - 1));
    // A span that is critical for only part of its length keeps its normal
    // bar. An outline over the first part of the bar marks the critical part.
    const part = criticalPart(span);
    const words = markWords(span);
    const chosen = index === st.selected;
    const el = s('g', {
      class: 'trace-row' + (chosen ? ' trace-selected' : ''),
      role: 'option',
      tabindex: chosen ? 0 : -1,
      'aria-selected': chosen ? 'true' : 'false',
      // The level and the start tell a screen reader user the place of the
      // span in the tree and in time, which the indent and the bar show.
      'aria-label': spanName(span) + ', ' + serviceLabel(span.service) +
        ', level ' + String(depth + 1) + ', ' + fmtDuration(span.durationNs) +
        ', starts ' + fmtDuration(span.offsetNs) + ' after the trace start' +
        (words.length > 0 ? ', ' + words.join(', ') : ''),
      'data-index': index
    },
    s('title', null, tooltip(span)),
    s('rect', { class: 'trace-row-bg', x: 0, y: y, width: g.w,
      height: ROW_H }),
    span.critical === true ? s('circle', { class: 'trace-crit-dot', cx: 5,
      cy: y + ROW_H / 2, r: 3 }) : null,
    label(span, g, y, depth),
    flags(span, g, y),
    s('rect', { class: barClass(span, part), x: barX,
      y: y + BAR_PAD, width: px(bw), height: ROW_H - 2 * BAR_PAD, rx: 2 }),
    part === null ? null : s('rect', { class: 'trace-crit-part', x: barX,
      y: y + BAR_PAD, width: px(Math.max(1, bw * part.share)),
      height: ROW_H - 2 * BAR_PAD, rx: 2 }),
    s('text', { class: 'trace-dur', x: g.w - 4, y: y + ROW_H / 2,
      'text-anchor': 'end', 'dominant-baseline': 'central' },
    fmtDuration(span.durationNs)));
    return el;
  }

  function syntheticRow(g) {
    const text = 'Synthetic root: ' + plural(num(trace.roots), 'root', 'roots') +
      ', ' + plural(num(trace.orphans), 'orphan', 'orphans');
    return s('g', { class: 'trace-row-synthetic', 'aria-hidden': 'true' },
      s('title', null, 'The trace has no single root span. This row ' +
        'groups the top-level spans. The server sends no span for it.'),
      s('rect', { class: 'trace-row-bg', x: 0, y: 0, width: g.w,
        height: ROW_H }),
      s('text', { class: 'trace-name trace-synthetic-name', x: 12,
        y: ROW_H / 2, 'dominant-baseline': 'central' },
      cut(text, Math.floor((g.labelW + FLAG_W - 16) / CHAR_W))),
      s('rect', { class: 'trace-bar trace-synthetic', x: g.x0, y: BAR_PAD,
        width: g.barW, height: ROW_H - 2 * BAR_PAD, rx: 2 }),
      s('text', { class: 'trace-dur', x: g.w - 4, y: ROW_H / 2,
        'text-anchor': 'end', 'dominant-baseline': 'central' },
      fmtDuration(trace.durationNs)));
  }

  function draw(width) {
    const g = geometry(width);
    const hadFocus = element.contains(document.activeElement);
    const top = synthetic ? ROW_H : 0;
    const height = top + spans.length * ROW_H;
    const svg = s('svg', { class: 'trace-svg trace-rows', width: g.w,
      height: height, viewBox: '0 0 ' + g.w + ' ' + height, role: 'listbox',
      'aria-label': 'Spans of the trace in display order. Use the arrow ' +
        'keys to select a span.' });
    const grid = s('g', { class: 'trace-grid-lines', 'aria-hidden': 'true' });
    tickNs.forEach(function (ns, i) {
      const x = px(g.x0 + g.barW * i / TICKS);
      append(grid, s('line', { class: 'trace-grid', x1: x, y1: 0, x2: x,
        y2: height }));
    });
    append(svg, grid, synthetic ? syntheticRow(g) : null);
    st.rows = spans.map(function (span, index) {
      const el = row(span, index, g, top);
      append(svg, el);
      return el;
    });
    replace(axisWrap, drawAxis(g));
    replace(scroller, svg);
    st.width = g.w;
    svg.addEventListener('keydown', onKey);
    svg.addEventListener('click', onClick);
    if (hadFocus && st.rows[st.selected]) {
      st.rows[st.selected].focus();
    }
  }

  function rowOf(target) {
    const el = target && typeof target.closest === 'function' ?
      target.closest('.trace-row') : null;
    if (!el) {
      return -1;
    }
    const index = Number(el.dataset.index);
    return Number.isInteger(index) ? index : -1;
  }

  function select(index, focus) {
    const next = Math.min(spans.length - 1, Math.max(0, index));
    const prev = st.rows[st.selected];
    if (prev && next !== st.selected) {
      prev.classList.remove('trace-selected');
      setAttr(prev, 'tabindex', -1);
      setAttr(prev, 'aria-selected', 'false');
    }
    st.selected = next;
    const el = st.rows[next];
    if (el) {
      el.classList.add('trace-selected');
      setAttr(el, 'tabindex', 0);
      setAttr(el, 'aria-selected', 'true');
      if (focus) {
        el.focus();
        el.scrollIntoView({ block: 'nearest' });
      }
    }
    onSelect(spans[next]);
  }

  function onKey(event) {
    const index = rowOf(event.target);
    if (index < 0) {
      return;
    }
    let next;
    switch (event.key) {
      case 'ArrowDown':
        next = index + 1;
        break;
      case 'ArrowUp':
        next = index - 1;
        break;
      case 'PageDown':
        next = index + PAGE_ROWS;
        break;
      case 'PageUp':
        next = index - PAGE_ROWS;
        break;
      case 'Home':
        next = 0;
        break;
      case 'End':
        next = spans.length - 1;
        break;
      case 'Enter':
      case ' ':
        next = index;
        break;
      default:
        return;
    }
    event.preventDefault();
    select(next, true);
  }

  function onClick(event) {
    const index = rowOf(event.target);
    if (index >= 0) {
      select(index, true);
    }
  }

  function start() {
    draw(scroller.clientWidth || FALLBACK_WIDTH);
    scroller.addEventListener('scroll', function () {
      axisWrap.scrollLeft = scroller.scrollLeft;
    });
    if (typeof ResizeObserver !== 'function') {
      return;
    }
    const observer = new ResizeObserver(function () {
      if (st.frame !== 0) {
        return;
      }
      st.frame = requestAnimationFrame(function () {
        st.frame = 0;
        const width = Math.max(MIN_WIDTH, Math.floor(scroller.clientWidth));
        if (ctx.isCurrent() && scroller.clientWidth > 0 && width !== st.width) {
          draw(width);
        }
      });
    });
    observer.observe(scroller);
    ctx.signal.addEventListener('abort', function () {
      observer.disconnect();
    });
  }

  return { element: element, start: start, select: select };
}

/** Makes the legend of the waterfall marks. */
function legend() {
  return h('p', { class: 'trace-legend muted' },
    'The colour of a bar shows the service. A dot and a thick outline ' +
      'mark the critical path. When a span outlives its parent, the ' +
      'outline covers only its critical part. ',
    h('code', { class: 'mono' }, '!'),
    ' and a red outline mark an error. ',
    h('code', { class: 'mono' }, '~'),
    ' marks a bar that moved because of clock skew. ',
    h('code', { class: 'mono' }, '?'),
    ' and a dashed outline mark an orphan: its parent span was not ' +
      'received.');
}

/**
 * Makes the table of critical path time per service. The server sorts the
 * rows by that time, and the table starts in the same order.
 */
function servicesTable(trace, colour) {
  const rows = Array.isArray(trace.services) ? trace.services.filter(
    isPlainObject) : [];
  // Each part of the critical path has one owner, so the critical path time
  // of all services adds up to the part of the trace that the path covers.
  // The share divides by that total, so the column adds up to 100%. A zero
  // total shows no share.
  let total = BigInt(0);
  rows.forEach(function (r) {
    const v = toBig(r.criticalNs);
    if (v !== null && v > BigInt(0)) {
      total += v;
    }
  });
  const work = total > BigInt(0) ? String(total) : null;
  return dataTable({
    caption: 'Critical path time is the time on the critical path that the ' +
      'spans of a service own. The times of all services add up to the ' +
      'trace duration, and overlapping spans never count twice. Share is ' +
      'the critical path time of a service divided by the total. Self time ' +
      'is the time in the spans of a service that no child span covers.',
    empty: 'No services.',
    sortKey: 'criticalNs',
    sortDir: 'desc',
    rows: rows,
    columns: [
      { key: 'service', label: 'Service', sort: 'text',
        value: function (r) {
          return serviceLabel(r.service);
        },
        cell: function (r) {
          return h('span', null, h('span', { class: 'swatch ' +
            colour(r.service), 'aria-hidden': 'true' }),
          serviceLabel(r.service));
        } },
      { key: 'criticalNs', label: 'Critical path time', sort: 'decimal',
        className: 'num', title: CRITICAL_TIME_TIP,
        cell: function (r) {
          return fmtDuration(r.criticalNs);
        } },
      { key: 'share', label: 'Share of critical path', sort: 'number',
        className: 'num', title: CRITICAL_TIME_TIP,
        value: function (r) {
          return errorRate(r.criticalNs, work);
        },
        cell: function (r) {
          return fmtPercent(r.criticalNs, work);
        } },
      { key: 'selfNs', label: 'Self time', sort: 'decimal', className: 'num',
        title: SELF_TIME_TIP,
        cell: function (r) {
          return fmtDuration(r.selfNs);
        } },
      { key: 'spans', label: 'Spans', sort: 'number', className: 'num',
        cell: function (r) {
          return fmtCount(num(r.spans));
        } },
      { key: 'errors', label: 'Errors', sort: 'number', className: 'num',
        cell: function (r) {
          const n = num(r.errors);
          return n > 0 ? h('span', { class: 'text-error' }, fmtCount(n)) : '0';
        } }
    ]
  });
}

/** Makes the summary table, the badges and the notices of a trace. */
function summary(trace, spans) {
  const count = num(trace.spanCount);
  const unreadable = num(trace.unreadableSpans);
  const orphans = num(trace.orphans);
  const roots = num(trace.roots);
  const errorSpans = spans.filter(function (span) {
    return span.error === true;
  }).length;
  const session = sessionOf(spans);
  let sessionCell = 'None';
  if (session !== null && session.id !== null) {
    sessionCell = link(href('session', session.id, null), session.id,
      { class: 'mono' });
  } else if (session !== null) {
    sessionCell = [mono(session.raw), ' (not a valid session id)'];
  }
  const badges = h('div', { class: 'trace-badges' },
    trace.incomplete === true ? badge('Incomplete', 'warn') : null,
    trace.summaryRow === false ? badge('Root not yet received', 'info') : null,
    trace.truncated === true ? badge('Truncated', 'warn') : null,
    trace.syntheticRoot === true ? badge('Synthetic root', 'info') : null,
    unreadable > 0 ? badge(plural(unreadable, 'unreadable span',
      'unreadable spans'), 'warn') : null,
    errorSpans > 0 ? badge(plural(errorSpans, 'error span', 'error spans'),
      'error') : null);
  const notes = [];
  if (trace.truncated === true) {
    notes.push(notice('Showing the first ' + fmtCount(count) +
      ' spans; the trace is larger.', 'warn'));
  }
  if (trace.incomplete === true) {
    const why = [];
    if (trace.summaryRow === false) {
      why.push('the root span is not yet received');
    }
    if (roots === 0) {
      why.push('no span is a root');
    }
    if (orphans > 0) {
      why.push(plural(orphans, 'span has', 'spans have') +
        ' a parent that was not received');
    }
    notes.push(notice('This trace is incomplete' + (why.length > 0 ?
      ': ' + why.join('; ') : '') + '. Spans can still arrive.', 'warn'));
  }
  if (unreadable > 0) {
    notes.push(notice(plural(unreadable, 'span', 'spans') +
      ' could not be read and are not shown.', 'warn'));
  }
  const pairs = [
    ['Trace id', mono(trace.traceId)],
    ['User', trace.user === null || trace.user === undefined ? 'Unknown' :
      String(trace.user)],
    ['Start', spans.length > 0 ? timeNs(trace.startNs) : null],
    ['Duration', fmtDuration(trace.durationNs)],
    ['Spans', fmtCount(count)],
    ['Roots', fmtCount(roots)],
    ['Orphans', fmtCount(orphans)],
    ['Session', sessionCell]
  ];
  return h('div', { class: 'trace-summary' }, kvTable(pairs), badges, notes);
}

/**
 * Returns the result text of a trace deletion. Zero counts are not an
 * error, because a deletion is idempotent.
 */
function deletedText(body) {
  const traces = toBig(body.deletedTraces);
  const spans = toBig(body.deletedSpans);
  if (traces === null || spans === null) {
    return 'The trace is deleted.';
  }
  if (traces === BigInt(0) && spans === BigInt(0)) {
    return 'Nothing to delete. The trace is already gone.';
  }
  return 'Deleted ' + fmtCountOf(body.deletedTraces, 'trace row', 'trace rows') +
    ' and ' + fmtCountOf(body.deletedSpans, 'span', 'spans') + '.';
}

/**
 * Asks for a confirmation, deletes the trace and then shows the trace list
 * with the result message.
 * A failure shows in the status area next to the header.
 */
async function deleteTrace(ctx, id, btn, statusArea) {
  const confirmed = await confirmDialog({
    title: 'Delete trace',
    message: 'Delete this trace and all of its spans from the trace store? ' +
      'You cannot undo this. Late spans from other servers can show for a ' +
      'short time until the second deletion runs.',
    detail: id,
    confirmLabel: 'Delete',
    danger: true
  });
  if (!confirmed || !ctx.isCurrent()) {
    return;
  }
  btn.disabled = true;
  replace(statusArea, loading('Deleting the trace'));
  let body;
  try {
    body = await ctx.api.post('traces/' + id + '/delete');
  } catch (err) {
    if (!ctx.isCurrent()) {
      return;
    }
    btn.disabled = false;
    // The dialog and the busy state remove the focus, so it goes back to
    // the button.
    btn.focus();
    clear(statusArea);
    renderError(statusArea, err, {
      forbidden: 'Only an administrator can delete a trace.',
      retry: function () {
        deleteTrace(ctx, id, btn, statusArea);
      }
    });
    if (err.kind === 'unavailable' || err.kind === 'internal' ||
        err.kind === 'network' || err.kind === 'malformed') {
      append(statusArea, notice('Part of the trace can be deleted already. ' +
        'A retry is safe.', 'warn'));
    }
    return;
  }
  if (ctx.isCurrent()) {
    ctx.flash('info', deletedText(body));
    ctx.navigate('traces', null, null);
  }
}

/**
 * Returns the colour class function of one trace. It covers the services
 * of the spans and of the services table, so each service of the trace
 * has its own colour in the waterfall, the side panel and the table.
 */
function traceColours(trace, spans) {
  const names = spans.map(function (span) {
    return span.service;
  });
  if (Array.isArray(trace.services)) {
    trace.services.filter(isPlainObject).forEach(function (r) {
      names.push(r.service);
    });
  }
  return traceServiceClasses(names);
}

/** Draws a loaded trace into main. */
function drawTrace(main, ctx, trace, tools, statusArea) {
  const spans = Array.isArray(trace.spans) ? trace.spans.filter(
    isPlainObject) : [];
  if (ctx.me.admin === true) {
    const btn = button('Delete trace', null, { kind: 'danger',
      title: 'Delete this trace from the trace store' });
    btn.addEventListener('click', function () {
      deleteTrace(ctx, ctx.arg, btn, statusArea);
    });
    append(tools, btn);
  }
  append(main, summary(trace, spans));
  const colour = traceColours(trace, spans);
  if (spans.length === 0) {
    append(main, emptyState('The trace has no spans to show.'),
      section('Services', servicesTable(trace, colour)));
    return;
  }
  const panel = h('aside', { class: 'trace-panel', 'aria-label':
    'Selected span' });
  const wf = waterfall(ctx, trace, spans, colour, function (span) {
    closeValueBox();
    replace(panel, panelContent(trace, span, colour));
  });
  append(main, section('Waterfall', legend(),
    h('div', { class: 'trace-layout' }, wf.element, panel)),
  section('Services', servicesTable(trace, colour)));
  wf.start();
  wf.select(0, false);
}

/** Draws the Trace Detail view of the trace in ctx.arg into main. */
export async function render(main, ctx) {
  if (!ctx.arg) {
    append(main, viewHeader('Trace', ctx),
      notice('The trace id is not valid.', 'error'));
    return;
  }
  const tools = h('span', { class: 'trace-tools' });
  const statusArea = h('div', { class: 'trace-status', 'aria-live': 'polite' });
  const wait = loading('Loading the trace');
  append(main, viewHeader('Trace ' + ctx.arg, ctx, tools), statusArea, wait);
  let trace;
  try {
    trace = await ctx.api.get('traces/' + ctx.arg, null);
  } catch (err) {
    if (ctx.isCurrent()) {
      wait.remove();
      renderError(main, err, { notFound: NOT_FOUND, retry: ctx.refresh });
    }
    return;
  }
  if (!ctx.isCurrent()) {
    return;
  }
  wait.remove();
  drawTrace(main, ctx, trace, tools, statusArea);
}
