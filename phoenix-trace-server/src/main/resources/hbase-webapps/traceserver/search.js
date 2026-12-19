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

// The Search view and the Session view. Search jumps to a trace or a
// session by its id. The view checks an id before it navigates, so the
// server gets only ids of the correct form. A session id is a signed 64-bit
// integer and stays a string, because Number cannot hold every such value.
//
// The Session view lists the traces of one session. An administrator can
// purge the whole session after a confirmation, and the result shows the
// deleted counts. A single trace is deleted only in the Trace Detail view.
// The server checks the role again, so the hidden controls are only a
// convenience.

import { h, append, clear, link, replace, setAttr } from './dom.js';
import { ApiError } from './api.js';
import { fmtCountOf, normSessionId, normTraceId, toBig } from './fmt.js';
import { href } from './state.js';
import { announce, banner, button, confirmDialog, filterForm, loading,
  notice, renderError, section, viewHeader } from './widgets.js';
import { duplicateNotice, summaries, traceTable } from './traces.js';

const ZERO = BigInt('0');

// A second deletion follows each purge, after the response.
const LATE_SPANS = 'Late spans from other servers can show for a short ' +
  'time, until the second deletion runs.';

// These kinds of failure can leave a deletion partly done.
const PARTIAL_KINDS = Object.freeze(['unavailable', 'internal', 'network',
  'malformed']);

function isOwnScope(me) {
  return !me.admin && me.scope === 'own';
}

function isZero(value) {
  const v = toBig(value);
  return v !== null && v === ZERO;
}

/** Draws the Search view into main. */
export function render(main, ctx) {
  const traceForm = filterForm({
    fields: [{ name: 'traceId', label: 'Trace id', size: 'long',
      placeholder: '32 hexadecimal digits' }],
    submitLabel: 'Open trace',
    onSubmit: function (values) {
      const id = normTraceId(values.traceId);
      if (id === null) {
        traceForm.setError('A trace id has 32 hexadecimal digits and is ' +
          'not all zero.');
        return;
      }
      ctx.navigate('trace', id, null);
    }
  });
  const sessionForm = filterForm({
    fields: [{ name: 'sessionId', label: 'Session id', size: 'long',
      placeholder: 'For example -4611686018427387904' }],
    submitLabel: 'Open session',
    onSubmit: function (values) {
      const id = normSessionId(values.sessionId);
      if (id === null) {
        sessionForm.setError('A session id is a nonzero signed 64-bit ' +
          'integer, written in decimal digits with an optional minus sign.');
        return;
      }
      ctx.navigate('session', id, null);
    }
  });
  append(main, viewHeader('Search', ctx),
    isOwnScope(ctx.me) ? notice('You see your own traces only.') : null,
    section('Find a trace',
      notice('Open a trace by its id. Upper and lower case letters are ' +
        'the same.'),
      traceForm.element),
    section('Find a session',
      notice('List the statement traces of a TRACE ON session. A session ' +
        'id can be negative.'),
      sessionForm.element,
      ctx.me.admin ? notice('To purge a session, open it and use Purge ' +
        'session.') : null));
}

/**
 * Returns the result text of a deletion from the deleted counts. Zero
 * counts are not an error, because a deletion is idempotent.
 */
function deletedText(body, nothing) {
  if (isZero(body.deletedTraces) && isZero(body.deletedSpans)) {
    return 'Nothing to delete. ' + nothing;
  }
  return 'Deleted ' + fmtCountOf(body.deletedTraces, 'trace row', 'trace rows') +
    ' and ' + fmtCountOf(body.deletedSpans, 'span', 'spans') + '.';
}

/**
 * Purges a session after a confirmation. The server deletes at most 1000
 * traces per call. If more remain, the result offers the next call. The
 * result goes to the live region too, and the focus goes back to the purge
 * button, because the dialog and the busy state remove the focus.
 */
async function purgeSession(ctx, id, box, purgeButton) {
  const yes = await confirmDialog({
    title: 'Purge session',
    message: 'This deletes the traces of all users in this session, also ' +
      'the traces that are not in the list. You cannot undo this.',
    detail: 'Session ' + id,
    confirmLabel: 'Purge',
    danger: true
  });
  if (!yes || !ctx.isCurrent()) {
    return;
  }
  setAttr(purgeButton, 'disabled', true);
  replace(box, loading('Purging the session'));
  let body;
  try {
    body = await ctx.api.post('sessions/' + id + '/delete');
  } catch (e) {
    if (!ctx.isCurrent()) {
      return;
    }
    clear(box);
    setAttr(purgeButton, 'disabled', null);
    purgeButton.focus();
    // An error banner is an alert, and a screen reader reads it. The warn
    // banner of a refusal is not an alert, so the live region reads its text.
    const forbidden = 'Only an administrator can purge a session.';
    if (e instanceof ApiError && e.kind === 'forbidden') {
      announce(forbidden);
    }
    renderError(box, e, {
      forbidden: forbidden,
      retry: function () {
        return purgeSession(ctx, id, box, purgeButton);
      }
    });
    if (e instanceof ApiError && PARTIAL_KINDS.indexOf(e.kind) >= 0) {
      append(box, notice('Some traces can be deleted already. A retry is ' +
        'safe.', 'warn'));
    }
    return;
  }
  if (!ctx.isCurrent()) {
    return;
  }
  setAttr(purgeButton, 'disabled', null);
  purgeButton.focus();
  const result = deletedText(body, 'The session has no stored traces.');
  announce(result);
  // The live region reads the result, so the result banner has no live role.
  // Thus a screen reader reads the result only once.
  const resultBanner = banner('info', result);
  setAttr(resultBanner, 'role', null);
  replace(box, resultBanner,
    body.truncated === true ? [
      notice('More traces remain in this session.', 'warn'),
      button('Purge next 1000', function () {
        return purgeSession(ctx, id, box, purgeButton);
      }, { kind: 'danger' })] : null,
    notice(LATE_SPANS + ' The list below shows the session before the ' +
      'purge. Use Refresh to read it again.'));
}

/** Draws the Session view of the session in ctx.arg into main. */
export async function renderSession(main, ctx) {
  if (!ctx.arg) {
    append(main, viewHeader('Session', ctx),
      notice('The session id is not valid.', 'warn'),
      h('p', null, link(href('search', null, null), 'Go to Search')));
    return;
  }
  const id = ctx.arg;
  const purgeBox = h('div', null);
  const listBox = h('div', null, loading('Loading the session'));
  let purgeButton = null;
  if (ctx.me.admin) {
    purgeButton = button('Purge session', function () {
      return purgeSession(ctx, id, purgeBox, purgeButton);
    }, { kind: 'danger', title: 'Delete every trace of this session' });
  }
  append(main, viewHeader('Session ' + id, ctx, purgeButton), purgeBox,
    listBox);

  let body;
  try {
    body = await ctx.api.get('sessions/' + id, null);
  } catch (e) {
    if (ctx.isCurrent()) {
      clear(listBox);
      renderError(listBox, e, {
        notFound: isOwnScope(ctx.me) ?
          'No visible traces for this session. You see your own traces ' +
          'only.' : 'No visible traces for this session.',
        retry: ctx.refresh
      });
    }
    return;
  }
  if (!ctx.isCurrent()) {
    return;
  }
  const rows = summaries(body);
  replace(listBox, section('Traces',
    h('p', { class: 'muted' }, String(rows.length) +
      (rows.length === 1 ? ' trace' : ' traces') + ', newest first.'),
    body.truncated === true ? notice('Showing the newest ' +
      String(rows.length) + ' traces. The session has more.', 'warn') : null,
    isOwnScope(ctx.me) ? notice('You see your own traces only.') : null,
    traceTable(rows, {
      showSession: false,
      caption: 'Traces of the session',
      empty: 'No traces.'
    }),
    duplicateNotice(rows)));
}
