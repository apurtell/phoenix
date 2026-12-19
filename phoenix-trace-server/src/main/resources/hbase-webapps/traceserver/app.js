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

// The entry module of the page. It reads the caller from api/me, draws the
// shell and sends each route of the URL fragment to its view. Each route
// has its own abort signal, so a route change stops the requests of the
// previous view. The server enforces every role check. The shell hides the
// admin controls only to keep the page clear for a viewer.
//
// The module writes markers on the html element for the browser load test:
// data-ui-ready names the view after its render settles, data-ui-error
// holds the last script error, and data-ui-csp holds the last policy
// violation.

import { h, append, clear, link, replace, setAttr, byId, text } from './dom.js';
import { ApiError, createApi, getMe, isAbort, onAuthLost } from './api.js';
import { ROUTES, href, parseHash } from './state.js';
import { announce, banner, button, closeValueBox, errorState,
  loading } from './widgets.js';
import { render as renderTraces } from './traces.js';
import { render as renderTrace } from './trace.js';
import { render as renderSearch, renderSession } from './search.js';
import { render as renderOps } from './ops.js';
import { render as renderMap } from './servicemap.js';
import { render as renderStatus } from './status.js';

const VIEWS = Object.freeze({
  traces: renderTraces,
  trace: renderTrace,
  session: renderSession,
  search: renderSearch,
  ops: renderOps,
  map: renderMap,
  status: renderStatus
});

// The nav entries. A detail route marks the entry of its parent view.
const NAV = Object.freeze(['traces', 'search', 'ops', 'map', 'status']);
const NAV_PARENT = Object.freeze({ trace: 'traces', session: 'search' });

const MAX_MARKER = 300;

const app = { me: null, controller: null, seq: 0, stopped: false,
  flash: null, flashEl: null };

// The banner kinds that a flash message can use.
const FLASH_KINDS = Object.freeze(['info', 'warn', 'error']);

function mark(name, value) {
  setAttr(document.documentElement, name, value);
}

function describe(reason) {
  if (reason instanceof Error) {
    return reason.name + ': ' + reason.message;
  }
  return String(reason);
}

function recordError(message) {
  mark('data-ui-error', String(message).slice(0, MAX_MARKER));
}

window.addEventListener('error', function (event) {
  recordError('error: ' + (event.message || 'script error'));
});

window.addEventListener('unhandledrejection', function (event) {
  // A route change aborts the requests of the previous view. That is not
  // a fault.
  if (!isAbort(event.reason)) {
    recordError('rejection: ' + describe(event.reason));
  }
});

window.addEventListener('securitypolicyviolation', function (event) {
  mark('data-ui-csp', (String(event.violatedDirective) + ' ' +
    String(event.blockedURI || '')).slice(0, MAX_MARKER));
});

function shell() {
  return {
    nav: byId('ui-nav'),
    user: byId('ui-user'),
    banners: byId('ui-banners'),
    main: byId('ui-main'),
    status: byId('ui-status')
  };
}

function drawShell(me) {
  const els = shell();
  clear(els.nav);
  NAV.forEach(function (view) {
    if (!ROUTES[view].admin || me.admin) {
      append(els.nav, link(href(view, null, null), ROUTES[view].title,
        { class: 'nav-link', 'data-view': view }));
    }
  });
  replace(els.user, h('span', { class: 'user-name' }, me.user), ' - ',
    me.admin ? 'admin' : 'viewer', ', scope ', me.scope);
  clear(els.banners);
  if (me.insecure) {
    append(els.banners, banner('warn', 'Insecure mode: authentication is ' +
      'off, and every caller acts as the administrator ' + me.user + '.'));
  }
}

function setActiveNav(view) {
  const active = NAV_PARENT[view] || view;
  const nav = shell().nav;
  Array.prototype.forEach.call(nav.children, function (el) {
    const on = el.dataset.view === active;
    el.classList.toggle('active', on);
    setAttr(el, 'aria-current', on ? 'page' : null);
  });
}

function showAuthLost() {
  app.stopped = true;
  if (app.controller) {
    app.controller.abort();
  }
  replace(shell().main, banner('error',
    'Your sign-in has expired. Reload the page to sign in again.',
    { retry: function () {
      location.reload();
    }, retryLabel: 'Reload' }));
}

// A view can leave a message for the next route, for example after a
// deletion that moves to another view. The shell shows the message once in
// the banner region and removes it at the route after that.
function showFlash(els) {
  if (app.flashEl) {
    app.flashEl.remove();
    app.flashEl = null;
  }
  if (app.flash) {
    app.flashEl = banner(app.flash.kind, app.flash.text);
    append(els.banners, app.flashEl);
    app.flash = null;
  }
}

// A route change removes the old view and the control that had the focus.
// The focus then goes to the heading of the new view, so a keyboard or
// screen reader user starts at the top of it. A focus that is still in the
// page, for example on a nav link, stays where it is.
function focusView(main) {
  const active = document.activeElement;
  if (active && active !== document.body && active.isConnected) {
    return;
  }
  const heading = main.querySelector('.view-title');
  if (heading) {
    heading.focus();
  }
}

function handleViewError(err, main, ctx) {
  if (isAbort(err)) {
    return;
  }
  if (err instanceof ApiError) {
    append(main, errorState(err, { retry: ctx.refresh }));
    return;
  }
  recordError('view ' + ctx.view + ': ' + describe(err));
  append(main, banner('error', 'The page had an unexpected error.'));
}

function makeCtx(r, controller, seq) {
  const ctx = {
    me: app.me,
    api: createApi(app.me, controller.signal),
    signal: controller.signal,
    route: Object.freeze({ view: r.view, arg: r.arg, params: r.params }),
    view: r.view,
    arg: r.arg,
    params: r.params,
    navigate: function (view, arg, params) {
      const target = href(view, arg, params);
      if (target === location.hash) {
        route();
      } else {
        location.hash = target;
      }
    },
    refresh: function () {
      route();
    },
    flash: function (kind, message) {
      app.flash = { kind: FLASH_KINDS.indexOf(kind) >= 0 ? kind : 'info',
        text: String(message) };
    },
    isCurrent: function () {
      return seq === app.seq && !app.stopped;
    }
  };
  return Object.freeze(ctx);
}

function route() {
  if (app.stopped) {
    return;
  }
  let r = parseHash(location.hash);
  if (!r.valid && ROUTES[r.view].arg === null) {
    // An unknown or malformed fragment shows the default view.
    r = { view: r.view, arg: null, params: r.params, valid: true };
    history.replaceState(null, '', href(r.view, null, r.params));
  }
  app.seq += 1;
  const seq = app.seq;
  if (app.controller) {
    app.controller.abort();
  }
  const controller = new AbortController();
  app.controller = controller;
  mark('data-ui-ready', null);
  const els = shell();
  closeValueBox();
  clear(els.main);
  // The live region reads the message of the previous view with the title,
  // because a screen reader can miss a banner that shows already filled.
  const flashText = app.flash ? app.flash.text : null;
  showFlash(els);
  setActiveNav(r.view);
  document.title = ROUTES[r.view].title + ' - Phoenix Trace Server';
  text(els.status, '');
  const ctx = makeCtx(r, controller, seq);
  let result = null;
  try {
    if (ROUTES[r.view].admin && !app.me.admin) {
      append(els.main, banner('warn', 'You are not authorized for this view.'));
    } else {
      result = VIEWS[r.view](els.main, ctx);
    }
  } catch (e) {
    handleViewError(e, els.main, ctx);
  }
  Promise.resolve(result).catch(function (e) {
    if (seq === app.seq) {
      handleViewError(e, els.main, ctx);
    }
  }).then(function () {
    if (seq === app.seq) {
      mark('data-ui-ready', r.view);
      // The live region gets the title after each route, also when the view
      // stays the same. Thus a screen reader tells the user that it loaded.
      // One call holds both texts, because a second call replaces the first.
      const title = ROUTES[r.view].title;
      announce(flashText ? title + '. ' + flashText : title);
      if (seq > 1) {
        focusView(els.main);
      }
    }
  });
}

async function start() {
  const els = shell();
  replace(els.main, loading('Loading'));
  let me;
  try {
    me = await getMe(null);
  } catch (e) {
    if (!(e instanceof ApiError)) {
      throw e;
    }
    const text401 = 'You are not signed in. Reload the page to sign in.';
    replace(els.main, e.kind === 'auth' ?
      banner('error', text401, { retry: function () {
        location.reload();
      }, retryLabel: 'Reload' }) :
      errorState(e, { retry: function () {
        start();
      } }));
    mark('data-ui-ready', 'start-error');
    return;
  }
  app.me = Object.freeze(me);
  drawShell(app.me);
  onAuthLost(showAuthLost);
  window.addEventListener('hashchange', route);
  route();
}

start().catch(function (e) {
  recordError('start: ' + describe(e));
  replace(shell().main, banner('error', 'The page had an unexpected error.'),
    button('Reload', function () {
      location.reload();
    }));
});
