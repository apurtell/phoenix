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

// Shared parts of the views: headers, buttons, banners, the error states,
// the confirmation dialog, the sortable table, the cut value with its shared
// box, the filter form and the time window control. Every part builds its
// DOM through dom.js, so trace data enters the page only as text.

import { h, append, byId, clear, setAttr, text, uid } from './dom.js';
import { ApiError, isAbort } from './api.js';
import { compareDecimal, fmtCount, fmtDuration, fmtEpochMs, fmtEpochMsUtc,
  fmtEpochNs, fmtEpochNsUtc } from './fmt.js';
import { RANGES, readWindow, windowParams } from './state.js';

// The same set as the ISO control characters that the API rejects.
const CONTROL_CHARS = new RegExp('[\\u0000-\\u001f\\u007f-\\u009f]');
const LOCAL_INPUT = new RegExp('^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}');

/** The longest text value that the API accepts for a filter. */
export const MAX_FILTER_TEXT = 256;

/**
 * Returns an error text if a filter value breaks the API rules (more than
 * 256 characters or a control character), or null if the value is good.
 */
export function checkFilterText(value) {
  const t = value === null || value === undefined ? '' : String(value);
  if (t.length > MAX_FILTER_TEXT) {
    return 'A filter value can have at most 256 characters.';
  }
  if (CONTROL_CHARS.test(t)) {
    return 'A filter value cannot hold control characters.';
  }
  return null;
}

/**
 * Makes a button. kind is 'primary', 'danger' or null. onClick can be null
 * when the caller adds its own listener.
 */
export function button(label, onClick, opts) {
  const o = opts || {};
  let cls = 'btn';
  if (o.kind) {
    cls += ' btn-' + o.kind;
  }
  const b = h('button', { type: o.type || 'button', class: cls,
    title: o.title || null, disabled: o.disabled === true }, label);
  if (onClick) {
    b.addEventListener('click', onClick);
  }
  return b;
}

/** Makes the Refresh button of a view. The views do not poll. */
export function refreshButton(onClick) {
  return button('Refresh', onClick, { title: 'Read the data again' });
}

/**
 * Makes the header of a view: a heading, then a tool bar with the given
 * actions and a Refresh button that calls ctx.refresh.
 */
export function viewHeader(title, ctx, actions) {
  // The shell moves the focus to the heading after a route change. A script
  // can focus the heading, but the Tab key does not stop on it.
  return h('div', { class: 'view-header' },
    h('h2', { class: 'view-title', tabindex: -1 }, title),
    h('div', { class: 'toolbar' }, actions || null,
      refreshButton(function () {
        ctx.refresh();
      })));
}

/**
 * Tells a screen reader user about a change through the live region of the
 * shell. The region is cleared first and set in a later task, so the same
 * text is announced again.
 */
export function announce(message) {
  const region = byId('ui-status');
  text(region, '');
  setTimeout(function () {
    text(region, message);
  }, 0);
}

/** Makes a titled section of a view. */
export function section(title, ...children) {
  return h('section', { class: 'section' },
    h('h3', { class: 'section-title' }, title), children);
}

/** Makes a small label. kind is 'info', 'ok', 'warn', 'error' or null. */
export function badge(label, kind) {
  return h('span', { class: 'badge' + (kind ? ' badge-' + kind : '') },
    label);
}

/** Makes a short paragraph of help or status text. */
export function notice(message, kind) {
  return h('p', { class: 'notice' + (kind ? ' notice-' + kind : '') },
    message);
}

/**
 * Makes a banner. kind is 'info', 'warn' or 'error'. With opts.retry, the
 * banner has a Retry button that calls it.
 */
export function banner(kind, message, opts) {
  const o = opts || {};
  return h('div', { class: 'banner banner-' + kind,
    role: kind === 'error' ? 'alert' : 'status' },
    h('span', { class: 'banner-text' }, message),
    o.detail ? h('span', { class: 'banner-detail' }, o.detail) : null,
    o.retry ? button(o.retryLabel || 'Retry', o.retry) : null);
}

/** Makes the text that shows when a view has no rows. */
export function emptyState(message) {
  return h('p', { class: 'empty' }, message);
}

/** Makes the text that shows while a view waits for the server. */
export function loading(message) {
  return h('p', { class: 'loading', role: 'status' }, message || 'Loading');
}

/**
 * Makes the state of a failed API call, or returns null for an aborted
 * call. opts.notFound replaces the text of a 404, and opts.retry adds a
 * Retry button to a transient failure.
 */
export function errorState(err, opts) {
  const o = opts || {};
  if (isAbort(err)) {
    return null;
  }
  if (!(err instanceof ApiError)) {
    return banner('error', 'The page had an unexpected error.');
  }
  switch (err.kind) {
    case 'auth':
      return banner('error', err.message);
    case 'forbidden':
      return banner('warn', o.forbidden || err.message);
    case 'notFound':
      return banner('info', o.notFound || err.message);
    case 'badRequest':
      return banner('error', err.message);
    default:
      return banner('error', err.message, { retry: o.retry || null });
  }
}

/**
 * Shows the state of a failed call in a container. It does nothing for an
 * aborted call. It throws an error that is not an API error, because that
 * is a fault of the page and the shell records it.
 */
export function renderError(container, err, opts) {
  if (isAbort(err)) {
    return;
  }
  if (!(err instanceof ApiError)) {
    throw err;
  }
  append(container, errorState(err, opts));
}

/**
 * Asks for a confirmation in a modal dialog. opts holds title, message,
 * detail (shown in a fixed-width font), confirmLabel and danger. The promise
 * gives true only when the user picks the confirm button.
 */
export function confirmDialog(opts) {
  const o = opts || {};
  return new Promise(function (resolve) {
    const titleId = uid('dialog');
    const messageId = o.message ? uid('dialog') : null;
    const detailId = o.detail ? uid('dialog') : null;
    const ok = button(o.confirmLabel || 'Confirm', null,
      { kind: o.danger ? 'danger' : 'primary' });
    const cancel = button('Cancel', null, null);
    // The description holds the warning and the id. A screen reader reads
    // them together with the title.
    const described = [messageId, detailId].filter(function (id) {
      return id !== null;
    }).join(' ');
    const dialog = h('dialog', { class: 'dialog', 'aria-labelledby': titleId,
      'aria-describedby': described || null },
      h('h3', { id: titleId, class: 'dialog-title' }, o.title || 'Confirm'),
      o.message ? h('p', { id: messageId }, o.message) : null,
      o.detail ? h('p', { id: detailId, class: 'mono' }, o.detail) : null,
      h('div', { class: 'dialog-actions' }, cancel, ok));
    let confirmed = false;
    ok.addEventListener('click', function () {
      confirmed = true;
      dialog.close();
    });
    cancel.addEventListener('click', function () {
      dialog.close();
    });
    dialog.addEventListener('close', function () {
      dialog.remove();
      resolve(confirmed);
    });
    document.body.appendChild(dialog);
    dialog.showModal();
    cancel.focus();
  });
}

/** Makes a local time element for milliseconds since the epoch. */
export function timeMs(ms) {
  const utc = fmtEpochMsUtc(ms);
  return h('time', { class: 'ts', title: 'UTC ' + utc }, fmtEpochMs(ms));
}

/** Makes a local time element for nanoseconds since the epoch. */
export function timeNs(ns) {
  const utc = fmtEpochNsUtc(ns);
  return h('time', { class: 'ts', title: 'UTC ' + utc }, fmtEpochNs(ns));
}

/** Makes a duration element for nanoseconds. */
export function duration(ns) {
  return h('span', { class: 'num' }, fmtDuration(ns));
}

/** Makes an inline element with a fixed-width font, for ids. */
export function mono(value) {
  return h('code', { class: 'mono' }, value === null || value === undefined ?
    '-' : String(value));
}

/**
 * Makes a two-column table of labels and values. pairs is an array of
 * [label, value], where a value is a node, a string or null.
 */
export function kvTable(pairs) {
  const body = h('tbody', null);
  pairs.forEach(function (pair) {
    append(body, h('tr', null, h('th', { scope: 'row' }, pair[0]),
      h('td', null, pair[1] === null || pair[1] === undefined ? '-' : pair[1])));
  });
  return h('table', { class: 'kv' }, body);
}

/** The number of characters (code points) that a cut value shows. */
export const CUT_AT = 100;

/**
 * The longest text in characters (code points) that shows in full. The
 * threshold is two times CUT_AT. Thus a cut always hides more characters
 * than it shows.
 */
export const CUT_ABOVE = 200;

const ELLIPSIS = '\u2026';
const VALUE_BOX_ID = 'ui-value-popover';
const BOX_CLOSE_MS = 150;

// The values that the user expanded in place. The set lives in module
// memory, so the state stays across renders and route changes. A page
// reload clears it.
const expandedValues = new Set();

// The one shared box that shows the full text of a cut value. A short
// delay before the box closes lets the pointer move from the value into
// the box.
const valueBox = { el: null, textEl: null, cue: null, anchor: null,
  timer: 0, overBox: false, overValue: false };

// The cue is a visual hint only. It is aria-hidden, so a screen reader
// reads only the value.
const BOX_CUE_TEXT = 'Scroll for the rest \u2193';

function cancelBoxClose() {
  if (valueBox.timer !== 0) {
    clearTimeout(valueBox.timer);
    valueBox.timer = 0;
  }
}

// A box that the keyboard focus opened stays open until a blur or Escape.
// A value that has the focus from a mouse press does not keep the box.
function scheduleBoxClose() {
  cancelBoxClose();
  valueBox.timer = setTimeout(function () {
    valueBox.timer = 0;
    const anchor = valueBox.anchor;
    if (!valueBox.overBox && !valueBox.overValue &&
        !(anchor !== null && anchor.matches(':focus-visible'))) {
      closeValueBox();
    }
  }, BOX_CLOSE_MS);
}

/** Returns the shared box. The first call makes it and adds it to the page. */
function boxElement() {
  if (valueBox.el !== null) {
    return valueBox.el;
  }
  const textEl = h('span', { class: 'value-popover-text' });
  const cue = h('div', { class: 'value-popover-cue', 'aria-hidden': 'true',
    hidden: true }, BOX_CUE_TEXT);
  const el = h('div', { id: VALUE_BOX_ID, class: 'value-popover',
    role: 'tooltip', hidden: true }, textEl, cue);
  el.addEventListener('scroll', updateBoxCue);
  // The box height follows the free space near its anchor. Thus the script
  // checks the cue again when the box size changes.
  if (typeof ResizeObserver === 'function') {
    new ResizeObserver(updateBoxCue).observe(el);
  }
  el.addEventListener('pointerenter', function () {
    valueBox.overBox = true;
    cancelBoxClose();
  });
  // A text selection can drag the pointer out of the box. The box then
  // stays open until the user releases the button outside it.
  el.addEventListener('pointerleave', function (event) {
    if (event.buttons === 0) {
      valueBox.overBox = false;
      scheduleBoxClose();
      return;
    }
    const anchor = valueBox.anchor;
    document.addEventListener('pointerup', function () {
      if (valueBox.anchor === anchor && !el.matches(':hover')) {
        valueBox.overBox = false;
        scheduleBoxClose();
      }
    }, { once: true });
  });
  document.addEventListener('keydown', function (event) {
    if (event.key === 'Escape' && valueBox.anchor !== null) {
      closeValueBox();
    }
  });
  append(document.body, el);
  valueBox.el = el;
  valueBox.textEl = textEl;
  valueBox.cue = cue;
  return el;
}

/**
 * Shows the scroll cue while a part of the value is below the visible
 * area of the box. Overlay scroll bars can stay hidden, so the cue tells
 * the user that more text follows. The cue hides at the end of the value.
 */
function updateBoxCue() {
  const el = valueBox.el;
  if (el === null || el.hidden) {
    return;
  }
  // The one-pixel margin absorbs the rounding of fractional sizes.
  const scrollable = el.scrollHeight > el.clientHeight + 1;
  const atEnd = el.scrollTop + el.clientHeight >= el.scrollHeight - 1;
  valueBox.cue.hidden = !scrollable || atEnd;
}

/**
 * Shows the full text of a cut value in the shared box. A CSS anchor on
 * the value places the box, so the script sets no position.
 */
function openValueBox(anchor, full) {
  cancelBoxClose();
  if (valueBox.anchor === anchor) {
    return;
  }
  closeValueBox();
  const el = boxElement();
  text(valueBox.textEl, full);
  anchor.classList.add('value-anchor');
  setAttr(anchor, 'aria-describedby', VALUE_BOX_ID);
  valueBox.anchor = anchor;
  el.hidden = false;
  el.scrollTop = 0;
  // A new value can keep the same box size, and then no resize occurs.
  // Thus the script checks the cue now.
  updateBoxCue();
}

/**
 * Closes the shared box of the cut values. A view calls this function
 * before it replaces the content that holds the values.
 */
export function closeValueBox() {
  cancelBoxClose();
  // A removed value gets no pointer leave, so the close clears both flags.
  valueBox.overBox = false;
  valueBox.overValue = false;
  const anchor = valueBox.anchor;
  valueBox.anchor = null;
  if (anchor !== null) {
    anchor.classList.remove('value-anchor');
    setAttr(anchor, 'aria-describedby', null);
  }
  if (valueBox.el !== null) {
    valueBox.el.hidden = true;
    text(valueBox.textEl, '');
    valueBox.cue.hidden = true;
  }
}

/** Returns true when the user selected text inside an element. */
function hasSelectionIn(el) {
  const sel = window.getSelection();
  return sel !== null && !sel.isCollapsed && el.contains(sel.anchorNode);
}

/**
 * Makes a value element for text that can be long. A text of at most
 * CUT_ABOVE characters shows unchanged. A longer text shows its first CUT_AT
 * characters, an ellipsis and a muted count of all its characters. The
 * count uses code points, so a cut never splits a surrogate pair.
 * A hover or a focus shows the full text in the shared box. A click, Enter
 * or Space expands the value in place, and the next one cuts it again.
 * opts holds tag ('span' or 'p'), className, and stateKey. A value with a
 * stateKey keeps its expanded state until a page reload.
 */
export function cutValue(value, opts) {
  const o = opts || {};
  const full = value === null || value === undefined ? '' : String(value);
  const tag = o.tag || 'span';
  const cls = o.className || '';
  // A text of at most CUT_ABOVE code units cannot have more code points.
  const chars = full.length > CUT_ABOVE ? Array.from(full) : null;
  if (chars === null || chars.length <= CUT_ABOVE) {
    return h(tag, { class: cls || null }, full);
  }
  const head = chars.slice(0, CUT_AT).join('');
  const key = typeof o.stateKey === 'string' ? o.stateKey : null;
  let expanded = key !== null && expandedValues.has(key);
  const body = h('span', { class: 'value-cut-text' });
  const more = h('span', { class: 'value-cut-more muted' },
    ELLIPSIS + ' (' + fmtCount(chars.length) + ' chars)');
  const el = h(tag, { class: (cls ? cls + ' ' : '') + 'value-cut',
    tabindex: 0, role: 'button', 'aria-expanded': 'false',
    'data-full-length': chars.length }, body, more);

  function draw() {
    text(body, expanded ? full : head);
    more.hidden = expanded;
    setAttr(el, 'aria-expanded', expanded ? 'true' : 'false');
  }

  function toggle() {
    expanded = !expanded;
    if (key !== null && expanded) {
      expandedValues.add(key);
    } else if (key !== null) {
      expandedValues.delete(key);
    }
    closeValueBox();
    draw();
  }

  // The open step can close the box of another value and clear the flag.
  // Thus the flag goes on after the open step. Only the value that owns
  // the box closes it on a leave.
  el.addEventListener('pointerenter', function () {
    if (!expanded) {
      openValueBox(el, full);
    }
    valueBox.overValue = true;
  });
  el.addEventListener('pointerleave', function () {
    valueBox.overValue = false;
    if (valueBox.anchor === el) {
      scheduleBoxClose();
    }
  });
  el.addEventListener('focus', function () {
    if (!expanded) {
      openValueBox(el, full);
    }
  });
  // A press in the box moves the focus away from the value. The box then
  // stays open, so the user can select its text.
  el.addEventListener('blur', function () {
    if (valueBox.anchor === el && !valueBox.overBox) {
      closeValueBox();
    }
  });
  // A click that ends a text selection does not toggle the value.
  el.addEventListener('click', function () {
    if (!hasSelectionIn(el)) {
      toggle();
    }
  });
  el.addEventListener('keydown', function (event) {
    if (event.key === 'Enter' || event.key === ' ') {
      event.preventDefault();
      toggle();
    }
  });
  draw();
  return el;
}

function sortValue(column, row) {
  return column.value ? column.value(row) : row[column.key];
}

function comparator(column) {
  if (column.sort === 'decimal') {
    return function (a, b) {
      return compareDecimal(sortValue(column, a), sortValue(column, b));
    };
  }
  if (column.sort === 'number') {
    return function (a, b) {
      const x = Number(sortValue(column, a));
      const y = Number(sortValue(column, b));
      const xn = Number.isFinite(x);
      const yn = Number.isFinite(y);
      if (!xn || !yn) {
        return (xn ? 1 : 0) - (yn ? 1 : 0);
      }
      return x - y;
    };
  }
  return function (a, b) {
    const x = sortValue(column, a);
    const y = sortValue(column, b);
    return String(x === null || x === undefined ? '' : x)
      .localeCompare(String(y === null || y === undefined ? '' : y));
  };
}

/**
 * Makes a data table with sortable column headers. opts holds:
 * columns: [{ key, label, sort ('text', 'decimal', 'number' or false),
 *   value(row), cell(row), className, title }];
 * rows: the row objects; sortKey and sortDir ('asc' or 'desc'): the first
 * order; caption; empty: the text for no rows; rowClass(row): a class for a
 * row; onSort(key, dir): called after a header click.
 * A header click sorts the given rows in the page. The sort is stable.
 */
export function dataTable(opts) {
  const columns = opts.columns;
  const rows = (opts.rows || []).slice();
  const state = { key: opts.sortKey || null, dir: opts.sortDir || 'asc' };
  const head = h('tr', null);
  const body = h('tbody', null);
  const headers = [];

  function draw() {
    let ordered = rows.map(function (row, index) {
      return { row: row, index: index };
    });
    const column = columns.find(function (c) {
      return c.key === state.key && c.sort !== false;
    });
    if (column) {
      const cmp = comparator(column);
      const sign = state.dir === 'desc' ? -1 : 1;
      ordered.sort(function (a, b) {
        return sign * cmp(a.row, b.row) || a.index - b.index;
      });
    }
    headers.forEach(function (item) {
      // A column without a sort gets no aria-sort, so it does not show as
      // sortable.
      if (item.column.sort === false) {
        return;
      }
      const active = item.column.key === state.key;
      const dir = state.dir === 'desc' ? 'descending' : 'ascending';
      setSort(item, active ? dir : 'none');
    });
    clear(body);
    if (ordered.length === 0) {
      append(body, h('tr', null, h('td', { class: 'empty',
        colspan: columns.length }, opts.empty || 'No rows.')));
      return;
    }
    ordered.forEach(function (item) {
      const tr = h('tr', { class: opts.rowClass ? opts.rowClass(item.row) :
        null });
      columns.forEach(function (c) {
        const content = c.cell ? c.cell(item.row) : sortValue(c, item.row);
        append(tr, h('td', { class: c.className || null },
          content === null || content === undefined ? '-' : content));
      });
      append(body, tr);
    });
  }

  function setSort(item, value) {
    const mark = value === 'ascending' ? ' sort-asc' :
      (value === 'descending' ? ' sort-desc' : '');
    if (item.button) {
      item.button.className = 'th-sort' + mark;
    }
    setAttr(item.th, 'aria-sort', value);
  }

  columns.forEach(function (c) {
    let content = c.label;
    let btn = null;
    if (c.sort !== false) {
      btn = h('button', { type: 'button', class: 'th-sort',
        title: c.title || null }, c.label);
      btn.addEventListener('click', function () {
        if (state.key === c.key) {
          state.dir = state.dir === 'asc' ? 'desc' : 'asc';
        } else {
          state.key = c.key;
          state.dir = c.sort === 'text' || !c.sort ? 'asc' : 'desc';
        }
        draw();
        if (opts.onSort) {
          opts.onSort(state.key, state.dir);
        }
      });
      content = btn;
    }
    const th = h('th', { scope: 'col', class: c.className || null,
      title: btn ? null : c.title || null }, content);
    headers.push({ column: c, th: th, button: btn });
    append(head, th);
  });
  draw();
  return h('div', { class: 'table-wrap' },
    h('table', { class: 'data-table' },
      opts.caption ? h('caption', null, opts.caption) : null,
      h('thead', null, head), body));
}

function fieldControl(field, value, id, listId) {
  const common = { id: id, class: 'field-input', title: field.title || null };
  if (field.type === 'select') {
    const select = h('select', common);
    (field.options || []).forEach(function (opt) {
      append(select, h('option', { value: opt.value,
        selected: String(opt.value) === String(value) }, opt.label));
    });
    return select;
  }
  if (field.type === 'checkbox') {
    return h('input', { id: id, class: 'field-check', type: 'checkbox',
      checked: value === 'true', title: field.title || null });
  }
  const input = h('input', {
    id: id,
    class: 'field-input' + (field.size ? ' field-' + field.size : ''),
    type: field.type || 'text',
    value: value === null || value === undefined ? '' : String(value),
    placeholder: field.placeholder || null,
    readonly: field.readonly === true,
    min: field.min === undefined ? null : field.min,
    max: field.max === undefined ? null : field.max,
    step: field.step === undefined ? null : field.step,
    maxlength: field.type === 'text' || !field.type ? MAX_FILTER_TEXT : null,
    list: listId,
    spellcheck: 'false',
    autocomplete: 'off',
    title: field.title || null
  });
  return input;
}

/**
 * Makes a filter form. opts holds:
 * fields: [{ name, label, type ('text', 'number', 'checkbox', 'select' or
 *   'datetime-local'), options: [{ value, label }], placeholder, readonly,
 *   hint, size ('short' or 'long'), min, max, step, title, suggest (true to
 *   add a suggestion list) }];
 * values: the current string values by name; submitLabel;
 * onSubmit(values): called with the string values by name. A checked box
 *   gives 'true' and a clear box gives ''.
 * The form checks text values before onSubmit and never submits natively.
 * Returns { element, values(), setSuggestions(name, list), setError(text) }.
 */
export function filterForm(opts) {
  const values = opts.values || {};
  const controls = {};
  const lists = {};
  const error = h('p', { class: 'field-error', role: 'alert', hidden: true });
  const form = h('form', { class: 'filter-form', novalidate: true });
  opts.fields.forEach(function (field) {
    const id = uid('field');
    const listId = field.suggest ? uid('list') : null;
    const control = fieldControl(field, values[field.name], id, listId);
    controls[field.name] = { field: field, control: control };
    const wrap = h('div', { class: 'field' + (field.type === 'checkbox' ?
      ' field-inline' : '') });
    if (field.type === 'checkbox') {
      append(wrap, control, h('label', { for: id }, field.label));
    } else {
      append(wrap, h('label', { for: id, class: 'field-label' }, field.label),
        control);
    }
    if (listId) {
      const list = h('datalist', { id: listId });
      lists[field.name] = list;
      append(wrap, list);
    }
    if (field.hint) {
      append(wrap, h('span', { class: 'field-hint' }, field.hint));
    }
    append(form, wrap);
  });
  append(form, h('div', { class: 'field field-actions' },
    button(opts.submitLabel || 'Apply', null, { type: 'submit',
      kind: 'primary' })), error);

  function read() {
    const out = {};
    Object.keys(controls).forEach(function (name) {
      const item = controls[name];
      if (item.field.type === 'checkbox') {
        out[name] = item.control.checked ? 'true' : '';
      } else {
        out[name] = String(item.control.value).trim();
      }
    });
    return out;
  }

  function setError(message) {
    clear(error);
    if (message) {
      append(error, message);
      error.hidden = false;
    } else {
      error.hidden = true;
    }
  }

  form.addEventListener('submit', function (event) {
    event.preventDefault();
    const out = read();
    const bad = Object.keys(out).map(function (name) {
      return checkFilterText(out[name]);
    }).find(function (message) {
      return message !== null;
    });
    if (bad) {
      setError(bad);
      return;
    }
    setError(null);
    opts.onSubmit(out);
  });

  return {
    element: form,
    values: read,
    setError: setError,
    setSuggestions: function (name, list) {
      const target = lists[name];
      if (!target) {
        return;
      }
      clear(target);
      (list || []).forEach(function (item) {
        append(target, h('option', { value: String(item) }));
      });
    }
  };
}

function pad2(n) {
  return n < 10 ? '0' + String(n) : String(n);
}

/**
 * Returns milliseconds since the epoch as a datetime-local input value.
 * The value keeps seconds and milliseconds, so a short window does not
 * collapse to one minute.
 */
function toLocalInput(ms) {
  if (ms === null || ms === undefined) {
    return '';
  }
  const d = new Date(Number(ms));
  const millis = d.getMilliseconds();
  return String(d.getFullYear()) + '-' + pad2(d.getMonth() + 1) + '-' +
    pad2(d.getDate()) + 'T' + pad2(d.getHours()) + ':' + pad2(d.getMinutes()) +
    ':' + pad2(d.getSeconds()) + '.' + (millis < 100 ? '0' : '') + pad2(millis);
}

/** Returns a datetime-local input value as a millisecond string, or null. */
function fromLocalInput(value) {
  if (!LOCAL_INPUT.test(value)) {
    return null;
  }
  const ms = new Date(value).getTime();
  return Number.isFinite(ms) && ms >= 0 ? String(ms) : null;
}

/**
 * Makes the time window control: a range select (15m, 1h, 6h, 24h, 7d or
 * custom) and, for a custom window, two local date and time inputs.
 * onChange gets the route parameters of the new window (range, from, to),
 * ready for state.withParams. The control reads the current window from
 * the route parameters.
 */
export function windowControl(params, onChange) {
  const win = readWindow(params);
  const selectId = uid('range');
  const fromId = uid('from');
  const toId = uid('to');
  const select = h('select', { id: selectId, class: 'field-input' });
  Object.keys(RANGES).forEach(function (name) {
    append(select, h('option', { value: name, selected: win.range === name },
      'Last ' + name));
  });
  append(select, h('option', { value: 'custom', selected: win.range === null },
    'Custom'));
  // A step of one millisecond lets the browser keep the full value.
  const from = h('input', { id: fromId, class: 'field-input',
    type: 'datetime-local', step: '0.001', value: toLocalInput(win.from) });
  const to = h('input', { id: toId, class: 'field-input',
    type: 'datetime-local', step: '0.001', value: toLocalInput(win.to) });
  const custom = h('span', { class: 'window-custom', hidden: win.range !== null },
    h('label', { for: fromId, class: 'field-label' }, 'From'), from,
    h('label', { for: toId, class: 'field-label' }, 'To'), to);
  const error = h('span', { class: 'field-error', role: 'alert', hidden: true });
  const form = h('form', { class: 'window-control', novalidate: true },
    h('label', { for: selectId, class: 'field-label' }, 'Time window'), select,
    custom, button('Apply', null, { type: 'submit' }), error);
  select.addEventListener('change', function () {
    custom.hidden = select.value !== 'custom';
  });
  form.addEventListener('submit', function (event) {
    event.preventDefault();
    if (select.value !== 'custom') {
      onChange(windowParams({ range: select.value }));
      return;
    }
    const f = fromLocalInput(from.value);
    const t = fromLocalInput(to.value);
    if (f === null || t === null || compareDecimal(f, t) >= 0) {
      clear(error);
      append(error, 'Pick a start time before the end time.');
      error.hidden = false;
      return;
    }
    error.hidden = true;
    onChange(windowParams({ range: null, from: f, to: t }));
  });
  return form;
}
