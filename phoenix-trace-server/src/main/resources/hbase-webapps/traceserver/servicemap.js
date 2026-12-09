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

// The Service Map view: a directed graph of the calls between services.
//
// The server counts the calls and the errors from a sample of the most
// recent traces in the window, so the view labels the map as approximate.
// The server gives no node positions. The view uses a deterministic layered
// layout, so the same data always gives the same picture:
// - a depth-first search in name order finds the edges that close a cycle;
// - the longest path from a source gives the column of each service;
// - in each column, the services start in name order, and then one pass
//   moves each service near the mean height of its callers.
// An edge to the next column is one curve in the gap between the columns.
// An edge that skips a column runs in a lane above or below the services,
// so it never crosses a service of a middle column. An edge that closes a
// cycle runs in a lane below the services. The ends of the edges at one side
// of a service spread over its height. Each label goes on its own edge, at
// the nearest free place to the middle of the edge.
// Each edge has an error rate class. Colour is not the only cue: the line
// width and the dash pattern change too. The tables below the graph hold the
// same data for keyboard and screen reader users.

import { h, s, append, clear, uid } from './dom.js';
import { fmtCount, fmtPercent, errorRate, serviceLabel, toBig,
  traceServiceClasses } from './fmt.js';
import { readWindow, windowQuery, withParams } from './state.js';
import { banner, badge, dataTable, emptyState, loading, notice, renderError,
  section, timeMs, viewHeader, windowControl } from './widgets.js';

const ZERO = BigInt('0');
const TWENTY = BigInt('20');

// The geometry of the graph, in SVG user units.
const PAD = 24;
const NODE_W = 190;
const NODE_H = 48;
const COL_GAP = 150;
const ROW_GAP = 30;
// The lanes above and below the services. The first lane is LANE_GAP from
// the services, and each next lane is LANE_STEP farther out. The space for
// the lanes has no limit, so two lanes never get the same height.
const LANE_GAP = 24;
const LANE_STEP = 16;
const MAX_LABEL = 24;
const LINE_H = 14;
// The estimated width in px of one character of an 11px edge label.
const LABEL_CHAR_W = 6.2;
// The distance in px between two trial places of a label on a straight lane.
const LABEL_STEP = 6;
// The number of trial places of a label on one curve.
const CURVE_STEPS = 32;
// The free space in px that a label keeps around it.
const LABEL_MARGIN = 2;
// The length and the width of an arrowhead, in user units. The size does
// not change with the line width. Thus the arrowheads at one side of a
// service do not overlap.
const ARROW_SIZE = 8;

// A larger graph is not drawn, because it is not legible. The tables still
// list every service and every edge.
const MAX_DRAW_NODES = 150;
const MAX_DRAW_EDGES = 1000;

const RATE_CLASSES = Object.freeze(['none', 'low', 'high']);

/** Compares two names by code unit, so the order does not depend on the locale. */
function compareName(a, b) {
  return a < b ? -1 : (a > b ? 1 : 0);
}

/**
 * Returns the error rate class of a count pair: none for no errors, low for
 * less than 5 percent, and high for 5 percent or more.
 */
function rateClass(errors, calls) {
  const e = toBig(errors);
  const c = toBig(calls);
  if (e === null || c === null || e <= ZERO) {
    return 'none';
  }
  return e * TWENTY >= c ? 'high' : 'low';
}

function nameOf(value) {
  return value === null || value === undefined ? '' : String(value);
}

function shortLabel(name) {
  const label = serviceLabel(name);
  return label.length > MAX_LABEL ? label.slice(0, MAX_LABEL - 3) + '...' :
    label;
}

/**
 * Collects the services of the map in name order. A service that occurs
 * only in an edge gets a node without counts.
 */
function collectNodes(body) {
  const byName = new Map();
  (Array.isArray(body.services) ? body.services : []).forEach(function (svc) {
    const name = nameOf(svc.service);
    if (!byName.has(name)) {
      byName.set(name, { name: name, spans: svc.spans, errors: svc.errors });
    }
  });
  (Array.isArray(body.edges) ? body.edges : []).forEach(function (edge) {
    [nameOf(edge.from), nameOf(edge.to)].forEach(function (name) {
      if (!byName.has(name)) {
        byName.set(name, { name: name, spans: null, errors: null });
      }
    });
  });
  return Array.from(byName.values()).sort(function (a, b) {
    return compareName(a.name, b.name);
  });
}

/** Tells whether any edge in the lane uses a column gap of the item. */
function sharesGap(laneItems, item) {
  return laneItems.some(function (other) {
    return other.lo <= item.hi && item.lo <= other.hi;
  });
}

/**
 * Puts each lane edge in a lane. Two edges share a lane only when they use
 * no common column gap, so their lines never run on top of each other.
 * Short edges take the lanes near the services. Returns the number of lanes.
 */
function packLanes(items, routes) {
  items.sort(function (a, b) {
    return (a.hi - a.lo) - (b.hi - b.lo) || a.lo - b.lo || a.k - b.k;
  });
  const lanes = [];
  items.forEach(function (item) {
    let lane = 0;
    while (lane < lanes.length && sharesGap(lanes[lane], item)) {
      lane += 1;
    }
    if (lane === lanes.length) {
      lanes.push([]);
    }
    lanes[lane].push(item);
    routes[item.k].lane = lane;
  });
  return lanes.length;
}

function laneSpace(count) {
  return count === 0 ? 0 : LANE_GAP + (count - 1) * LANE_STEP;
}

/**
 * Computes the layered layout. Returns the node boxes, the route of each
 * edge, and the size of the drawing.
 */
function layout(nodes, edges) {
  const n = nodes.length;
  const index = new Map();
  nodes.forEach(function (node, i) {
    index.set(node.name, i);
  });
  const out = nodes.map(function () {
    return [];
  });
  const callers = nodes.map(function () {
    return [];
  });
  edges.forEach(function (edge, k) {
    if (edge.from !== edge.to) {
      out[index.get(edge.from)].push(k);
    }
  });
  out.forEach(function (list) {
    list.sort(function (a, b) {
      return compareName(edges[a].to, edges[b].to);
    });
  });

  // A depth-first search in name order. An edge to a service on the search
  // path closes a cycle, and the layout treats it as a back edge.
  const visit = new Array(n).fill(0);
  const back = new Set();
  const post = [];
  function dfs(v) {
    visit[v] = 1;
    out[v].forEach(function (k) {
      const w = index.get(edges[k].to);
      if (visit[w] === 1) {
        back.add(k);
      } else if (visit[w] === 0) {
        dfs(w);
      }
    });
    visit[v] = 2;
    post.push(v);
  }
  for (let v = 0; v < n; v += 1) {
    if (visit[v] === 0) {
      dfs(v);
    }
  }

  // The reverse post order is a topological order of the other edges, so
  // one pass gives the longest path rank of each service.
  const rank = new Array(n).fill(0);
  for (let i = post.length - 1; i >= 0; i -= 1) {
    const v = post[i];
    const ks = out[v];
    for (let j = 0; j < ks.length; j += 1) {
      const k = ks[j];
      if (!back.has(k)) {
        const w = index.get(edges[k].to);
        rank[w] = Math.max(rank[w], rank[v] + 1);
        callers[w].push(v);
      }
    }
  }

  const columns = [];
  for (let v = 0; v < n; v += 1) {
    while (columns.length <= rank[v]) {
      columns.push([]);
    }
    columns[rank[v]].push(v);
  }
  const tallest = columns.reduce(function (max, col) {
    return Math.max(max, col.length);
  }, 0);
  const innerH = tallest * NODE_H + Math.max(0, tallest - 1) * ROW_GAP;
  const boxes = new Array(n);

  // One barycenter pass from left to right. The callers of a column are
  // all in earlier columns, so their heights are already known.
  columns.forEach(function (col, r) {
    const keyed = col.map(function (v) {
      let center = Infinity;
      if (callers[v].length > 0) {
        center = callers[v].reduce(function (sum, u) {
          return sum + boxes[u].y + NODE_H / 2;
        }, 0) / callers[v].length;
      }
      return { v: v, center: center };
    });
    keyed.sort(function (a, b) {
      if (a.center !== b.center) {
        return a.center < b.center ? -1 : 1;
      }
      return a.v - b.v;
    });
    const colH = col.length * NODE_H + (col.length - 1) * ROW_GAP;
    const top = PAD + Math.round((innerH - colH) / 2);
    keyed.forEach(function (item, i) {
      boxes[item.v] = { x: PAD + r * (NODE_W + COL_GAP),
        y: top + i * (NODE_H + ROW_GAP) };
    });
  });

  // An edge that skips a column takes the lane side that is nearer to its
  // two services. A back edge always runs below the services.
  const mid = PAD + innerH / 2;
  const routes = new Array(edges.length).fill(null);
  const above = [];
  const below = [];
  const backs = [];
  edges.forEach(function (edge, k) {
    if (edge.from === edge.to) {
      return;
    }
    const v = index.get(edge.from);
    const w = index.get(edge.to);
    let kind = 'next';
    if (back.has(k)) {
      kind = 'back';
    } else if (rank[w] > rank[v] + 1) {
      kind = (boxes[v].y + boxes[w].y + NODE_H) / 2 <= mid ? 'above' : 'below';
    }
    routes[k] = { kind: kind, from: v, to: w, lane: 0, y: 0, y1: 0, y2: 0 };
    // A lane edge uses the column gaps from the gap after its left service
    // to the gap before its right service.
    const item = { k: k, lo: Math.min(rank[v], rank[w]),
      hi: Math.max(rank[v], rank[w]) - 1 };
    if (kind === 'above') {
      above.push(item);
    } else if (kind === 'below') {
      below.push(item);
    } else if (kind === 'back') {
      backs.push(item);
    }
  });
  const upSpace = laneSpace(packLanes(above, routes));
  const belowLanes = packLanes(below, routes);
  const downSpace = laneSpace(belowLanes + packLanes(backs, routes));
  boxes.forEach(function (box) {
    box.y += upSpace;
  });
  const top = PAD + upSpace;
  const bottom = top + innerH;
  routes.forEach(function (route) {
    if (route === null || route.kind === 'next') {
      return;
    }
    if (route.kind === 'above') {
      route.y = top - (LANE_GAP + route.lane * LANE_STEP);
    } else {
      // The back lanes are outside the lanes of the skip edges below.
      const lane = route.lane + (route.kind === 'back' ? belowLanes : 0);
      route.y = bottom + LANE_GAP + lane * LANE_STEP;
    }
  });
  spreadPorts(routes, boxes);

  return {
    boxes: boxes,
    routes: routes,
    width: 2 * PAD + columns.length * NODE_W +
      Math.max(0, columns.length - 1) * COL_GAP,
    height: 2 * PAD + upSpace + innerH + downSpace
  };
}

/**
 * Spreads the end points of the edges at each side of a service over its
 * height. A forward edge leaves the right side of its caller and enters
 * the left side of its callee. A back edge does the opposite. At each side,
 * the ends go in the order of the height of the far end, so the lines
 * cross less near the service.
 */
function spreadPorts(routes, boxes) {
  const sides = new Map();
  function add(v, side, k, end, far) {
    const key = v + side;
    if (!sides.has(key)) {
      sides.set(key, []);
    }
    sides.get(key).push({ v: v, k: k, end: end, far: far });
  }
  routes.forEach(function (route, k) {
    if (route === null) {
      return;
    }
    const lane = route.kind !== 'next';
    const forward = route.kind !== 'back';
    add(route.from, forward ? 'r' : 'l', k, 'y1',
      lane ? route.y : boxes[route.to].y + NODE_H / 2);
    add(route.to, forward ? 'l' : 'r', k, 'y2',
      lane ? route.y : boxes[route.from].y + NODE_H / 2);
  });
  sides.forEach(function (list) {
    list.sort(function (a, b) {
      return a.far - b.far || a.k - b.k || compareName(a.end, b.end);
    });
    // The ports keep at least one arrowhead width between them. When the
    // side is too short for this, the ports fill the side evenly. The ports
    // always stay inside the side of the service.
    const n = list.length;
    const pitch = Math.max(NODE_H / (n + 1),
      Math.min(ARROW_SIZE, (NODE_H - ARROW_SIZE) / Math.max(1, n - 1)));
    const first = (NODE_H - (n - 1) * pitch) / 2;
    list.forEach(function (port, i) {
      routes[port.k][port.end] = boxes[port.v].y +
        Math.round(first + i * pitch);
    });
  });
}

/**
 * Returns the segments of the line of an edge. A segment is a cubic curve
 * (eight numbers) or a straight line (four numbers). Each curve stays in
 * one column gap, so no line crosses a service.
 */
function routeSegments(route, boxes) {
  const a = boxes[route.from];
  const b = boxes[route.to];
  const half = COL_GAP / 2;
  if (route.kind === 'next') {
    const x1 = a.x + NODE_W;
    const x2 = b.x;
    const cx = x1 + half;
    return [[x1, route.y1, cx, route.y1, cx, route.y2, x2, route.y2]];
  }
  const dir = route.kind === 'back' ? -1 : 1;
  const x1 = dir > 0 ? a.x + NODE_W : a.x;
  const x2 = dir > 0 ? b.x : b.x + NODE_W;
  const xa = x1 + dir * half;
  const xb = x2 - dir * half;
  const q = dir * half / 2;
  return [[x1, route.y1, x1 + q, route.y1, x1 + q, route.y, xa, route.y],
    [xa, route.y, xb, route.y],
    [xb, route.y, xb + q, route.y, xb + q, route.y2, x2, route.y2]];
}

function pathData(segs) {
  let d = 'M ' + segs[0][0] + ' ' + segs[0][1];
  segs.forEach(function (p) {
    if (p.length === 8) {
      d += ' C ' + p[2] + ' ' + p[3] + ', ' + p[4] + ' ' + p[5] + ', ' +
        p[6] + ' ' + p[7];
    } else {
      d += ' L ' + p[2] + ' ' + p[3];
    }
  });
  return d;
}

function cubicAt(p, t) {
  const u = 1 - t;
  const a = u * u * u;
  const b = 3 * u * u * t;
  const c = 3 * u * t * t;
  const d = t * t * t;
  return { x: a * p[0] + b * p[2] + c * p[4] + d * p[6],
    y: a * p[1] + b * p[3] + c * p[5] + d * p[7] };
}

/**
 * Returns the trial places of the label of an edge, nearest first. The
 * best place is the middle of the edge. For a lane edge, it is the middle
 * of the lane.
 */
function labelPlaces(segs) {
  const points = [];
  let length = 0;
  let prev = null;
  let preferred = 0;
  segs.forEach(function (p, si) {
    const curve = p.length === 8;
    const steps = curve ? CURVE_STEPS :
      Math.max(1, Math.ceil(Math.abs(p[2] - p[0]) / LABEL_STEP));
    const start = length;
    for (let i = 0; i <= steps; i += 1) {
      const t = i / steps;
      const pt = curve ? cubicAt(p, t) :
        { x: p[0] + (p[2] - p[0]) * t, y: p[1] + (p[3] - p[1]) * t };
      if (prev !== null) {
        length += Math.hypot(pt.x - prev.x, pt.y - prev.y);
      }
      prev = pt;
      points.push({ x: Math.round(pt.x), y: Math.round(pt.y), at: length });
    }
    if (segs.length === 1 || si === 1) {
      preferred = segs.length === 1 ? length / 2 : (start + length) / 2;
    }
  });
  return points.sort(function (a, b) {
    return Math.abs(a.at - preferred) - Math.abs(b.at - preferred);
  });
}

function labelLines(edge) {
  const errors = toBig(edge.errors);
  const lines = [counted(edge.calls, 'call')];
  if (errors !== null && errors > ZERO) {
    lines.push(counted(edge.errors, 'error') + ' (' +
      fmtPercent(edge.errors, edge.calls) + ')');
  }
  return lines;
}

/**
 * Returns the plate box of a label with its middle at (x, y). The size is
 * an estimate from the text length, because the SVG is not in the page yet.
 */
function plateBox(x, y, lines) {
  let chars = 0;
  lines.forEach(function (line) {
    chars = Math.max(chars, line.length);
  });
  const w = Math.round(chars * LABEL_CHAR_W) + 6;
  const ht = lines.length * LINE_H + 2;
  return { x: x - w / 2, y: y - ht / 2, w: w, h: ht };
}

function boxesMeet(a, b) {
  return a.x < b.x + b.w + LABEL_MARGIN && b.x < a.x + a.w + LABEL_MARGIN &&
    a.y < b.y + b.h + LABEL_MARGIN && b.y < a.y + a.h + LABEL_MARGIN;
}

/** Tells whether the box meets any of the other boxes. */
function meetsAny(others, box) {
  return others.some(function (other) {
    return boxesMeet(other, box);
  });
}

/**
 * Places each label at the first trial place on its own edge where it
 * covers no other label and no service. The labels go in edge order, so
 * the edges with the most calls get the best places. When no place is
 * free, the label can cover a service. As a last step, it can also cover
 * a label.
 */
function placeLabels(items, nodeBoxes, width, height) {
  const placed = [];
  items.forEach(function (item) {
    const tests = [nodeBoxes.concat(placed), placed];
    let found = null;
    for (let pass = 0; pass < tests.length && found === null; pass += 1) {
      for (let i = 0; i < item.places.length; i += 1) {
        const at = item.places[i];
        const box = plateBox(at.x, at.y, item.lines);
        if (box.x >= 0 && box.y >= 0 && box.x + box.w <= width &&
            box.y + box.h <= height && !meetsAny(tests[pass], box)) {
          found = at;
          break;
        }
      }
    }
    if (found === null) {
      found = item.places[0];
    }
    item.label = { x: found.x, y: found.y, lines: item.lines };
    placed.push(plateBox(found.x, found.y, item.lines));
  });
}

function arrowMarkers(ids) {
  return s('defs', null, RATE_CLASSES.map(function (rate) {
    return s('marker', { id: ids[rate], viewBox: '0 0 10 10', refX: 10,
      refY: 5, markerWidth: ARROW_SIZE, markerHeight: ARROW_SIZE,
      markerUnits: 'userSpaceOnUse',
      orient: 'auto' },
    s('path', { d: 'M 0 0 L 10 5 L 0 10 z',
      class: 'map-arrow map-err-' + rate }));
  }));
}

/** Formats a count with a word in the singular or the plural form. */
function counted(value, word) {
  return fmtCount(value) + ' ' + word + (String(value) === '1' ? '' : 's');
}

function edgeTitle(edge) {
  return serviceLabel(edge.from) + ' to ' + serviceLabel(edge.to) + ': ' +
    counted(edge.calls, 'call') + ', ' + counted(edge.errors, 'error') + ' (' +
    fmtPercent(edge.errors, edge.calls) + ')';
}

/**
 * Makes the label of an edge. y is the middle of the label. A plate below
 * the text hides the edge lines that cross the label.
 */
function edgeLabel(label) {
  const top = label.y - (label.lines.length - 1) * LINE_H / 2;
  const plate = plateBox(label.x, label.y, label.lines);
  return [s('rect', { class: 'map-edge-plate', x: plate.x, y: plate.y,
    width: plate.w, height: plate.h, rx: 3 }),
  s('text', { class: 'map-edge-label', x: label.x, y: top,
    'text-anchor': 'middle', 'dominant-baseline': 'middle' },
  label.lines.map(function (line, i) {
    return s('tspan', { x: label.x, dy: i === 0 ? 0 : LINE_H }, line);
  }))];
}

/**
 * Makes the SVG drawing of one edge with its arrow. Returns the drawing and
 * the trial places of its label.
 */
function drawEdge(edge, route, geo, ids) {
  const rate = rateClass(edge.errors, edge.calls);
  const segs = routeSegments(route, geo.boxes);
  const el = s('g', { class: 'map-edge map-err-' + rate +
    (route.kind === 'back' ? ' map-edge-back' : '') },
  s('title', null, edgeTitle(edge)),
  s('path', { class: 'map-edge-line', d: pathData(segs),
    'marker-end': 'url(#' + ids[rate] + ')' }));
  return { el: el, places: labelPlaces(segs), lines: labelLines(edge) };
}

function nodeText(node) {
  if (node.spans === null) {
    return 'no span counts';
  }
  return counted(node.spans, 'span') + ', ' + counted(node.errors, 'error');
}

/** Makes the SVG drawing of one service. */
function drawNode(node, box, colourOf) {
  const errors = toBig(node.errors);
  const hasErrors = errors !== null && errors > ZERO;
  const label = serviceLabel(node.name);
  return s('g', { class: 'map-node ' + colourOf(node.name) +
    (hasErrors ? ' map-node-err' : ''), tabindex: 0, role: 'img',
    'aria-label': label + ': ' + nodeText(node) },
  s('title', null, label + ': ' + nodeText(node)),
  s('rect', { class: 'map-node-box', x: box.x, y: box.y, width: NODE_W,
    height: NODE_H, rx: 6, ry: 6 }),
  s('rect', { class: 'map-node-strip', x: box.x, y: box.y, width: 6,
    height: NODE_H, rx: 3, ry: 3 }),
  s('text', { class: 'map-node-label', x: box.x + 14, y: box.y + 20 },
    shortLabel(node.name)),
  s('text', { class: 'map-node-count', x: box.x + 14, y: box.y + 38 },
    nodeText(node)));
}

/**
 * Makes the SVG graph. Hover or focus on a service marks its edges and
 * fades the other edges.
 */
function drawGraph(nodes, edges, colourOf) {
  const geo = layout(nodes, edges);
  const ids = {};
  RATE_CLASSES.forEach(function (rate) {
    ids[rate] = uid('map-arrow-' + rate);
  });
  const svg = s('svg', { class: 'map-graph', width: geo.width,
    height: geo.height, viewBox: '0 0 ' + geo.width + ' ' + geo.height,
    role: 'group', 'aria-label': 'Service map graph' }, arrowMarkers(ids));
  const edgeEls = [];
  edges.forEach(function (edge, k) {
    if (geo.routes[k] === null) {
      return;
    }
    const drawn = drawEdge(edge, geo.routes[k], geo, ids);
    edgeEls.push({ edge: edge, el: drawn.el, places: drawn.places,
      lines: drawn.lines });
    append(svg, drawn.el);
  });
  placeLabels(edgeEls, geo.boxes.map(function (box) {
    return { x: box.x, y: box.y, w: NODE_W, h: NODE_H };
  }), geo.width, geo.height);
  // The labels go in a layer above all edge lines, so that a later line
  // does not cross the text of an earlier label.
  edgeEls.forEach(function (item) {
    item.labelEl = s('g', { class: 'map-edge map-err-' +
      rateClass(item.edge.errors, item.edge.calls) },
    edgeLabel(item.label));
    append(svg, item.labelEl);
  });
  nodes.forEach(function (node, v) {
    const el = drawNode(node, geo.boxes[v], colourOf);
    function highlight() {
      svg.classList.add('map-hl-on');
      el.classList.add('map-hl');
      edgeEls.forEach(function (item) {
        const on = item.edge.from === node.name || item.edge.to === node.name;
        item.el.classList.toggle('map-hl', on);
        item.labelEl.classList.toggle('map-hl', on);
      });
    }
    function unhighlight() {
      svg.classList.remove('map-hl-on');
      el.classList.remove('map-hl');
      edgeEls.forEach(function (item) {
        item.el.classList.remove('map-hl');
        item.labelEl.classList.remove('map-hl');
      });
    }
    el.addEventListener('mouseenter', highlight);
    el.addEventListener('focus', highlight);
    el.addEventListener('mouseleave', unhighlight);
    el.addEventListener('blur', unhighlight);
    append(svg, el);
  });
  return h('div', { class: 'map-scroll' }, svg);
}

function legend() {
  return h('p', { class: 'map-legend' }, 'Lines: ',
    h('span', { class: 'map-legend-item map-err-none' },
      h('span', { class: 'map-legend-line', 'aria-hidden': 'true' }),
      'no errors'),
    h('span', { class: 'map-legend-item map-err-low' },
      h('span', { class: 'map-legend-line', 'aria-hidden': 'true' }),
      'errors below 5%'),
    h('span', { class: 'map-legend-item map-err-high' },
      h('span', { class: 'map-legend-line', 'aria-hidden': 'true' }),
      'errors of 5% or more (dashed)'),
    h('span', { class: 'map-legend-item' },
      'Edges that skip a column run above or below the services. Edges ' +
      'that close a cycle run below the graph.'));
}

function serviceCell(name, colourOf) {
  return h('span', { class: 'map-service ' + colourOf(name) },
    h('span', { class: 'swatch', 'aria-hidden': 'true' }), serviceLabel(name));
}

function rateColumn(errorsKey, callsKey) {
  return { key: 'rate', label: 'Error rate', sort: 'number', className: 'num',
    value: function (row) {
      return errorRate(row[errorsKey], row[callsKey]);
    },
    cell: function (row) {
      return fmtPercent(row[errorsKey], row[callsKey]);
    } };
}

function countColumn(key, label) {
  return { key: key, label: label, sort: 'decimal', className: 'num',
    cell: function (row) {
      return fmtCount(row[key]);
    } };
}

function edgeTable(edges, colourOf) {
  return dataTable({
    columns: [
      { key: 'from', label: 'Caller', sort: 'text', cell: function (row) {
        return serviceCell(row.from, colourOf);
      } },
      { key: 'to', label: 'Callee', sort: 'text', cell: function (row) {
        return serviceCell(row.to, colourOf);
      } },
      countColumn('calls', 'Calls'),
      countColumn('errors', 'Errors'),
      rateColumn('errors', 'calls')
    ],
    rows: edges,
    sortKey: 'calls',
    sortDir: 'desc',
    caption: 'Calls between services in the sampled traces',
    empty: 'No calls between services in the sampled traces.'
  });
}

function serviceTable(nodes, colourOf) {
  return dataTable({
    columns: [
      { key: 'name', label: 'Service', sort: 'text', cell: function (row) {
        return serviceCell(row.name, colourOf);
      } },
      countColumn('spans', 'Spans'),
      countColumn('errors', 'Errors'),
      rateColumn('errors', 'spans')
    ],
    rows: nodes,
    sortKey: 'name',
    sortDir: 'asc',
    caption: 'Services in the sampled traces',
    empty: 'No services in the sampled traces.'
  });
}

function sampleText(body) {
  const sample = typeof body.sampleTraces === 'number' ? body.sampleTraces : 0;
  const max = typeof body.maxTraces === 'number' ? body.maxTraces : null;
  let out = 'Approximate: built from the most recent ' + fmtCount(sample) +
    (sample === 1 ? ' trace' : ' traces') + ' in the window.';
  if (max !== null && sample >= max) {
    out += ' The sample limit is ' + fmtCount(max) +
      ' traces, so older traces in the window are not included.';
  }
  return out;
}

/** Draws the Service Map view into main. */
export async function render(main, ctx) {
  const win = readWindow(ctx.params);
  const results = h('div', { class: 'map-results' },
    loading('Loading the service map'));
  append(main, viewHeader('Service Map', ctx),
    windowControl(ctx.params, function (p) {
      ctx.navigate('map', null, withParams(ctx.params, p));
    }));
  if (!win.valid) {
    append(main, notice('The time window in the link is not valid. The ' +
      'view shows the default window.', 'warn'));
  }
  append(main, results);

  let body;
  try {
    body = await ctx.api.get('servicemap', windowQuery(win, Date.now()));
  } catch (err) {
    if (!ctx.isCurrent()) {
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
  const nodes = collectNodes(body);
  const edges = (Array.isArray(body.edges) ? body.edges : []).map(function (e) {
    return { from: nameOf(e.from), to: nameOf(e.to), calls: e.calls,
      errors: e.errors };
  });
  // One colour function covers all services of the map. Each service gets
  // its own class while a free class remains. The graph and both tables use
  // this function, so a service has one colour on the page.
  const colourOf = traceServiceClasses(nodes.map(function (node) {
    return node.name;
  }));
  append(results, banner('info', sampleText(body)),
    h('p', { class: 'notice map-window' }, 'Window: ', timeMs(body.from),
      ' to ', timeMs(body.to), '.'));
  if (body.truncated === true) {
    append(results, h('p', { class: 'notice notice-warn' },
      badge('Truncated', 'warn'), ' The server reached its span or edge ' +
      'limit, so some calls are not in the map.'));
  }
  if (nodes.length === 0) {
    append(results, emptyState('No traces in this window.'));
    return;
  }
  if (edges.length === 0) {
    append(results, emptyState('No calls between services in the sampled ' +
      'traces.'));
  }
  if (nodes.length > MAX_DRAW_NODES || edges.length > MAX_DRAW_EDGES) {
    append(results, notice('The map has too many services or calls to draw. ' +
      'The tables below list them all.', 'warn'));
  } else {
    append(results, section('Graph', legend(), drawGraph(nodes, edges,
      colourOf)));
  }
  append(results, section('Calls', edgeTable(edges, colourOf)),
    section('Services', serviceTable(nodes, colourOf)));
}
