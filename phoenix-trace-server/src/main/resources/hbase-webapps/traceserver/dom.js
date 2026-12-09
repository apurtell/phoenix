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

// This module is the only place that makes elements and sets attributes.
// Trace data can hold hostile text. Text goes into the DOM only as text nodes.
// The attribute setter uses an allow-list and fails closed on all other names.
// A link can point only to a route of this page, never to another URL.

const SVG_NS = 'http://www.w3.org/2000/svg';

// These tags can load code, load a resource, add styles or change the page base.
const BLOCKED_TAGS = new Set([
  'script', 'iframe', 'frame', 'frameset', 'object', 'embed', 'base',
  'link', 'meta', 'template', 'portal', 'image', 'use', 'foreignobject',
  'animate', 'animatemotion', 'animatetransform', 'set', 'audio', 'video',
  'source', 'track', 'img', 'picture', 'canvas', 'applet', 'style'
]);

const PLAIN_ATTRS = new Set([
  'class', 'title', 'role', 'tabindex', 'type', 'value', 'placeholder',
  'min', 'max', 'step', 'maxlength', 'size', 'colspan', 'rowspan', 'scope',
  'autocomplete', 'spellcheck', 'inputmode', 'datetime', 'lang', 'dir',
  'x', 'y', 'x1', 'y1', 'x2', 'y2', 'cx', 'cy', 'r', 'rx', 'ry', 'dx', 'dy',
  'width', 'height', 'd', 'points', 'viewBox', 'transform', 'text-anchor',
  'dominant-baseline', 'refX', 'refY', 'markerWidth', 'markerHeight',
  'markerUnits', 'orient', 'preserveAspectRatio', 'focusable'
]);

const BOOLEAN_ATTRS = new Set([
  'disabled', 'readonly', 'checked', 'selected', 'hidden', 'open',
  'required', 'multiple', 'novalidate'
]);

// These attributes hold an element id. An id is a fixed name with the ui
// prefix, so trace data never names an element (no DOM clobbering).
const ID_ATTRS = new Set(['id', 'for', 'list']);

const ID_VALUE = new RegExp('^ui-[a-z0-9-]{1,64}$');
const MARKER_VALUE = new RegExp('^url\\(#ui-[a-z0-9-]{1,64}\\)$');
const ARIA_OR_DATA = new RegExp('^(aria|data)-[a-z][a-z0-9-]{0,40}$');
const ROUTE_HREF = new RegExp('^#/(traces|trace/[0-9a-f]{32}|' +
  'session/-?[0-9]{1,19}|search|ops|map|status)' +
  '(\\?[A-Za-z0-9*._~%&=+-]{0,4096})?$');
const TAG_NAME = new RegExp('^[a-zA-Z][a-zA-Z0-9]{0,30}$');

function checkTag(tag) {
  if (typeof tag !== 'string' || !TAG_NAME.test(tag) ||
      BLOCKED_TAGS.has(tag.toLowerCase())) {
    throw new Error('dom: tag not permitted: ' + String(tag));
  }
}

/**
 * Sets or removes one attribute. A value of null, undefined or false
 * removes the attribute. A value of true sets an empty value. The function
 * throws for a name that is not on the allow-list, and for an id, a marker
 * or a link value that does not have the permitted form.
 */
export function setAttr(el, name, value) {
  if (value === null || value === undefined || value === false) {
    if (PLAIN_ATTRS.has(name) || BOOLEAN_ATTRS.has(name) ||
        ID_ATTRS.has(name) || ARIA_OR_DATA.test(name) ||
        name === 'href' || name === 'marker-end') {
      el.removeAttribute(name);
      return;
    }
    throw new Error('dom: attribute not permitted: ' + String(name));
  }
  if (BOOLEAN_ATTRS.has(name)) {
    el.setAttribute(name, '');
    return;
  }
  const text = value === true ? '' : String(value);
  if (PLAIN_ATTRS.has(name) || ARIA_OR_DATA.test(name)) {
    el.setAttribute(name, text);
  } else if (ID_ATTRS.has(name)) {
    if (!ID_VALUE.test(text)) {
      throw new Error('dom: id value not permitted');
    }
    el.setAttribute(name, text);
  } else if (name === 'marker-end') {
    if (!MARKER_VALUE.test(text)) {
      throw new Error('dom: marker value not permitted');
    }
    el.setAttribute(name, text);
  } else if (name === 'href') {
    if (!ROUTE_HREF.test(text)) {
      throw new Error('dom: link target not permitted');
    }
    el.setAttribute(name, text);
  } else {
    throw new Error('dom: attribute not permitted: ' + String(name));
  }
}

/** Sets each own property of attrs as an attribute through setAttr. */
export function setAttrs(el, attrs) {
  if (attrs) {
    Object.keys(attrs).forEach(function (name) {
      setAttr(el, name, attrs[name]);
    });
  }
  return el;
}

/**
 * Appends children to a parent. A child is a node, a string, a number, an
 * array of children, or null, undefined or a boolean (these add nothing).
 * A string or a number becomes a text node.
 */
export function append(parent, ...children) {
  children.forEach(function (child) {
    if (child === null || child === undefined || typeof child === 'boolean') {
      return;
    }
    if (Array.isArray(child)) {
      append(parent, ...child);
    } else if (typeof child === 'string' || typeof child === 'number') {
      parent.appendChild(document.createTextNode(String(child)));
    } else if (child instanceof Node) {
      parent.appendChild(child);
    } else {
      throw new Error('dom: child not permitted');
    }
  });
  return parent;
}

/** Makes an HTML element with attributes and children. */
export function h(tag, attrs, ...children) {
  checkTag(tag);
  const el = document.createElement(tag);
  setAttrs(el, attrs);
  return append(el, ...children);
}

/** Makes an SVG element with attributes and children. */
export function s(tag, attrs, ...children) {
  checkTag(tag);
  const el = document.createElementNS(SVG_NS, tag);
  setAttrs(el, attrs);
  return append(el, ...children);
}

/** Makes a document fragment that holds the children. */
export function frag(...children) {
  return append(document.createDocumentFragment(), ...children);
}

/** Makes a link to a route of this page. The route comes from state.href. */
export function link(route, label, attrs) {
  const a = h('a', attrs || null, label);
  setAttr(a, 'href', route);
  return a;
}

/** Removes all children of a node and returns the node. */
export function clear(node) {
  while (node.firstChild) {
    node.removeChild(node.firstChild);
  }
  return node;
}

/** Replaces the content of a node with one text value. */
export function text(node, value) {
  node.textContent = value === null || value === undefined ? '' : String(value);
  return node;
}

/** Replaces the children of a node with new children. */
export function replace(node, ...children) {
  return append(clear(node), ...children);
}

/** Returns the element of the page shell with a fixed id, or null. */
export function byId(id) {
  if (!ID_VALUE.test(id)) {
    throw new Error('dom: id value not permitted');
  }
  return document.getElementById(id);
}

let nextId = 0;

/** Returns a new unique element id with the ui prefix. */
export function uid(prefix) {
  nextId += 1;
  return 'ui-' + (prefix || 'id') + '-' + String(nextId);
}
