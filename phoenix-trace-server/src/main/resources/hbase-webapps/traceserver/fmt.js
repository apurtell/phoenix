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

// Display helpers. The API sends every 64-bit value as a decimal string.
// These helpers keep such values exact: they use BigInt or string work and
// never pass an id or a nanosecond time through Number. Only a value at
// display scale, for example a ratio, becomes a Number.

const DECIMAL = new RegExp('^-?[0-9]{1,40}$');
const TRACE_ID = new RegExp('^[0-9a-fA-F]{32}$');
const ZERO_ID = new RegExp('^0{32}$');
const SESSION_ID = new RegExp('^-?[0-9]{1,19}$');
const INT64_MIN = BigInt('-9223372036854775808');
const INT64_MAX = BigInt('9223372036854775807');
const ZERO = BigInt('0');
const TEN = BigInt('10');
const DASH = '-';

/** The labels of the span kind codes 0 to 5. */
export const KIND_LABELS = Object.freeze(['Unspecified', 'Internal', 'Server',
  'Client', 'Producer', 'Consumer']);

/** The labels of the span status codes 0 to 2. */
export const STATUS_LABELS = Object.freeze(['Unset', 'OK', 'Error']);

/** The number of service colour classes, svc-0 to svc-11. */
export const SERVICE_CLASSES = 12;

/** Returns true if the value is a decimal integer string or a safe integer. */
export function isDecimal(value) {
  if (typeof value === 'number') {
    return Number.isSafeInteger(value);
  }
  return typeof value === 'string' && DECIMAL.test(value);
}

/** Returns the value as a BigInt, or null if it is not a decimal integer. */
export function toBig(value) {
  return isDecimal(value) ? BigInt(String(value)) : null;
}

/**
 * Compares two decimal values exactly, for a sort. A value that is not a
 * decimal integer sorts before every number.
 */
export function compareDecimal(a, b) {
  const x = toBig(a);
  const y = toBig(b);
  if (x === null || y === null) {
    return (x === null ? 0 : 1) - (y === null ? 0 : 1);
  }
  return x < y ? -1 : (x > y ? 1 : 0);
}

/** Puts a decimal point into the digits of scaled, which has places decimals. */
function withPlaces(scaled, places) {
  const negative = scaled < ZERO;
  let digits = String(negative ? -scaled : scaled);
  if (places > 0) {
    while (digits.length <= places) {
      digits = '0' + digits;
    }
    digits = digits.slice(0, digits.length - places) + '.' +
      digits.slice(digits.length - places);
  }
  return (negative ? '-' : '') + digits;
}

/** Divides with rounding half away from zero. */
function roundDiv(value, divisor) {
  const half = divisor / BigInt('2');
  return value < ZERO ? (value - half) / divisor : (value + half) / divisor;
}

const UNITS = [
  { name: 's', size: BigInt('1000000000') },
  { name: 'ms', size: BigInt('1000000') },
  { name: 'us', size: BigInt('1000') }
];

/**
 * Formats a duration in nanoseconds (a decimal string) with a unit of ns,
 * us, ms or s and about three significant digits. Returns a dash for a
 * missing value. A value that is not a decimal integer shows as it is.
 */
export function fmtDuration(ns) {
  if (ns === null || ns === undefined || ns === '') {
    return DASH;
  }
  const v = toBig(ns);
  if (v === null) {
    return String(ns);
  }
  const abs = v < ZERO ? -v : v;
  for (let i = 0; i < UNITS.length; i += 1) {
    const unit = UNITS[i];
    if (abs >= unit.size) {
      const whole = abs / unit.size;
      let places = whole >= BigInt('100') ? 0 : (whole >= TEN ? 1 : 2);
      let scaled = roundDiv(v * TEN ** BigInt(places), unit.size);
      let absScaled = scaled < ZERO ? -scaled : scaled;
      // The rounding can add a digit, for example 9.996 ms. One decimal
      // less keeps about three significant digits.
      while (places > 0 && absScaled >= BigInt('1000')) {
        places -= 1;
        scaled = roundDiv(v * TEN ** BigInt(places), unit.size);
        absScaled = scaled < ZERO ? -scaled : scaled;
      }
      if (places === 0 && i > 0 && absScaled >= BigInt('1000')) {
        // The value rounds up to the next unit, for example 999.6 us.
        const up = UNITS[i - 1];
        return withPlaces(roundDiv(v * BigInt('100'), up.size), 2) + ' ' +
          up.name;
      }
      return withPlaces(scaled, places) + ' ' + unit.name;
    }
  }
  return String(v) + ' ns';
}

/** Returns nanoseconds (a decimal string) as milliseconds with three decimals. */
export function nsToMs(ns) {
  const v = toBig(ns);
  if (v === null) {
    return DASH;
  }
  return withPlaces(roundDiv(v, BigInt('1000')), 3);
}

/**
 * Returns a count with comma group separators and a noun. The noun is one
 * for a count of exactly 1, and many for all other counts.
 */
export function fmtCountOf(value, one, many) {
  const v = toBig(value);
  return fmtCount(value) + ' ' + (v !== null && v === BigInt('1') ? one : many);
}

/** Returns a decimal string with comma group separators. */
export function fmtCount(value) {
  if (value === null || value === undefined || value === '') {
    return DASH;
  }
  if (!isDecimal(value)) {
    return String(value);
  }
  const text = String(value);
  const negative = text.charAt(0) === '-';
  let digits = negative ? text.slice(1) : text;
  let out = '';
  while (digits.length > 3) {
    out = ',' + digits.slice(digits.length - 3) + out;
    digits = digits.slice(0, digits.length - 3);
  }
  return (negative ? '-' : '') + digits + out;
}

/**
 * Formats a rate per second. The API sends a rate as a JSON number, or as
 * a string when the value is not finite.
 */
export function fmtRate(value) {
  if (typeof value !== 'number' || !Number.isFinite(value)) {
    return value === null || value === undefined ? DASH : String(value);
  }
  return (value >= 100 ? value.toFixed(0) : value.toFixed(1)) + '/s';
}

/**
 * Returns errors divided by calls as a Number from 0 to 1, or null if calls
 * is zero or a value is not a decimal integer.
 */
export function errorRate(errors, calls) {
  const e = toBig(errors);
  const c = toBig(calls);
  if (e === null || c === null || c <= ZERO) {
    return null;
  }
  return Number(e * BigInt('1000000') / c) / 1000000;
}

/** Formats errors divided by calls as a percentage with one decimal. */
export function fmtPercent(errors, calls) {
  const e = toBig(errors);
  const c = toBig(calls);
  if (e === null || c === null || c <= ZERO) {
    return DASH;
  }
  return withPlaces(roundDiv(e * BigInt('1000'), c), 1) + '%';
}

function pad(n, width) {
  let t = String(n);
  while (t.length < width) {
    t = '0' + t;
  }
  return t;
}

/**
 * Returns a Date for milliseconds since the epoch, or null. A value out of
 * the Date range gives null, because attribute data can hold any number.
 */
function dateOf(ms) {
  if (!isDecimal(ms)) {
    return null;
  }
  const d = new Date(Number(String(ms)));
  return Number.isNaN(d.getTime()) ? null : d;
}

/**
 * Formats milliseconds since the epoch (a decimal string) as local time:
 * YYYY-MM-DD HH:MM:SS.mmm +hh:mm. It returns a dash for a value that is not
 * a decimal or that is out of the Date range. Every value in the Date range
 * converts to Number exactly.
 */
export function fmtEpochMs(ms) {
  const d = dateOf(ms);
  if (d === null) {
    return DASH;
  }
  const offset = -d.getTimezoneOffset();
  const sign = offset < 0 ? '-' : '+';
  const abs = Math.abs(offset);
  return d.getFullYear() + '-' + pad(d.getMonth() + 1, 2) + '-' +
    pad(d.getDate(), 2) + ' ' + pad(d.getHours(), 2) + ':' +
    pad(d.getMinutes(), 2) + ':' + pad(d.getSeconds(), 2) + '.' +
    pad(d.getMilliseconds(), 3) + ' ' + sign + pad(Math.floor(abs / 60), 2) +
    ':' + pad(abs % 60, 2);
}

/** Formats milliseconds since the epoch as an ISO 8601 UTC time, or a dash. */
export function fmtEpochMsUtc(ms) {
  const d = dateOf(ms);
  return d === null ? DASH : d.toISOString();
}

/** Returns nanoseconds since the epoch as a millisecond decimal string. */
export function nsToEpochMs(ns) {
  const v = toBig(ns);
  return v === null ? null : String(v / BigInt('1000000'));
}

/** Formats nanoseconds since the epoch as local time. */
export function fmtEpochNs(ns) {
  const ms = nsToEpochMs(ns);
  return ms === null ? DASH : fmtEpochMs(ms);
}

/** Formats nanoseconds since the epoch as an ISO 8601 UTC time. */
export function fmtEpochNsUtc(ns) {
  const ms = nsToEpochMs(ns);
  return ms === null ? DASH : fmtEpochMsUtc(ms);
}

/** Returns the label of a span kind code. */
export function kindLabel(kind) {
  return KIND_LABELS[kind] || 'Kind ' + String(kind);
}

/** Returns the label of a span status code. */
export function statusLabel(status) {
  return STATUS_LABELS[status] || 'Status ' + String(status);
}

/** Returns the text form of a service name. A missing name is empty. */
function serviceKey(name) {
  return name === null || name === undefined ? '' : String(name);
}

/** Returns the hash class index of a service name: 0 to 11. */
function serviceIndex(key) {
  let hash = 2166136261;
  for (let i = 0; i < key.length; i += 1) {
    hash = Math.imul(hash ^ key.charCodeAt(i), 16777619);
  }
  return (hash >>> 0) % SERVICE_CLASSES;
}

/**
 * Returns the colour class of a service: svc-0 to svc-11. The class comes
 * from a stable hash of the name, so a service has the same colour in
 * every view of many traces. Two services can share a class.
 */
export function serviceClass(name) {
  return 'svc-' + String(serviceIndex(serviceKey(name)));
}

/**
 * Returns a function that gives the colour class of each service of one
 * trace. Two services of the trace get different classes while a free
 * class remains. Each service starts at its hash class. If an earlier
 * service has that class, it takes the next free class. The services take
 * classes in name order, so the span order does not change the result.
 * A name that is not in the list gets its hash class.
 */
export function traceServiceClasses(names) {
  const keys = [];
  const seen = new Set();
  names.forEach(function (name) {
    const key = serviceKey(name);
    if (!seen.has(key)) {
      seen.add(key);
      keys.push(key);
    }
  });
  keys.sort();
  const used = new Set();
  const classes = new Map();
  keys.forEach(function (key) {
    let index = serviceIndex(key);
    if (used.size < SERVICE_CLASSES) {
      while (used.has(index)) {
        index = (index + 1) % SERVICE_CLASSES;
      }
    }
    used.add(index);
    classes.set(key, 'svc-' + String(index));
  });
  return function (name) {
    const cls = classes.get(serviceKey(name));
    return cls === undefined ? serviceClass(name) : cls;
  };
}

/** Returns the display label of a service. An empty name has a fixed label. */
export function serviceLabel(name) {
  return name === null || name === undefined || name === '' ?
    '(no service)' : String(name);
}

/** Returns true if the value is 32 hexadecimal digits and not all zero. */
export function isTraceId(value) {
  return typeof value === 'string' && TRACE_ID.test(value) &&
    !ZERO_ID.test(value);
}

/** Returns the lower case form of a valid trace id, or null. */
export function normTraceId(value) {
  const t = typeof value === 'string' ? value.trim() : '';
  return isTraceId(t) ? t.toLowerCase() : null;
}

/**
 * Returns true if the value is a nonzero signed 64-bit decimal integer, as
 * the API accepts it. The value can be a string or a number, because a
 * stored attribute can be an int32 (a JSON number) or an int64 (a string).
 */
export function isSessionId(value) {
  if (typeof value !== 'string' && typeof value !== 'number') {
    return false;
  }
  const t = String(value);
  if (t.length > 20 || !SESSION_ID.test(t)) {
    return false;
  }
  const v = BigInt(t);
  return v !== ZERO && v >= INT64_MIN && v <= INT64_MAX;
}

/** Returns the trimmed text of a valid session id, or null. */
export function normSessionId(value) {
  const t = typeof value === 'number' ? String(value) :
    (typeof value === 'string' ? value.trim() : '');
  return isSessionId(t) ? t : null;
}

/**
 * Returns an attribute, resource or event value as display text. Wrapper
 * objects of the API ($binary, $date, $oid, $unsupported) get a readable
 * form. An array shows its string items as they are, with no JSON quotes or
 * escapes. Some server text already holds its own escapes, so the view does
 * not escape it again. An empty string item shows as a marker. The caller
 * inserts the result as text only.
 */
export function renderValue(value) {
  if (value === null || value === undefined) {
    return 'null';
  }
  if (typeof value !== 'object') {
    return String(value);
  }
  if (!Array.isArray(value)) {
    const keys = Object.keys(value);
    if (keys.length === 1) {
      const key = keys[0];
      const inner = value[key];
      if (key === '$binary') {
        return 'binary (base64) ' + String(inner);
      }
      if (key === '$date') {
        return 'date ' + fmtEpochMsUtc(inner);
      }
      if (key === '$oid') {
        return 'object id ' + String(inner);
      }
      if (key === '$unsupported') {
        return 'unsupported type ' + String(inner);
      }
    }
  }
  if (Array.isArray(value)) {
    return '[' + value.map(function (item) {
      if (typeof item === 'string') {
        return item === '' ? '(empty)' : item;
      }
      return renderValue(item);
    }).join(', ') + ']';
  }
  return JSON.stringify(value);
}
