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
package org.apache.phoenix.traceserver.store;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.phoenix.traceserver.model.SpanRecord;

/**
 * Per-minute operation rollups for the OPS table. A rollup row has a minute, a service and a
 * normalized operation name. It holds the call count, the error count and a latency histogram.
 * <p>
 * The minute comes from the span start time. The aggregator keeps each minute open in memory until
 * a grace period after the minute ends, so most late spans still join the open minute. Then the
 * writer takes the minute as a delta and merges it into the stored row. A span for a minute that
 * the writer took already opens a new delta for that minute. The writer merges this delta too, so a
 * late span still counts.
 * <p>
 * The name of a table operation is an upper case verb, one space and the table name, for example
 * {@code SCAN default:T}. Such a name maps to its verb, so table names do not make new keys. The
 * aggregator also limits the name length, the number of keys in a minute and the number of open
 * minutes. Keys above the limit go into one {@link #OTHER} key.
 * <p>
 * The key limit applies to each trace server, because each server writes its own OPS rows. The
 * query API adds the rows of all servers. Thus a minute can show more keys than the limit when more
 * than one server runs, but each server adds at most the limit.
 * <p>
 * This class is not thread safe. Only the writer thread uses it.
 */
final class OpsAggregator {

  /** Length of one rollup minute in milliseconds. */
  static final long MINUTE_MILLIS = 60_000L;

  /** Length of one rollup minute in nanoseconds. */
  static final long MINUTE_NANOS = 60_000_000_000L;

  /** The service and name of the key that collects all keys above the limit. */
  static final String OTHER = "<other>";

  /** The service or name of a span that has none. */
  static final String UNKNOWN = "<unknown>";

  /** The key that collects all keys above the limit. */
  static final OpsKey OTHER_KEY = new OpsKey(OTHER, OTHER);

  /** The largest length of a service or a name in a rollup key, in characters. */
  static final int MAX_NAME_LENGTH = 128;

  /** The largest number of keys in one minute, with the other key. */
  static final int MAX_KEYS_PER_MINUTE = 1000;

  /** The largest number of open minutes. Above it, the writer takes minutes early. */
  static final int MAX_OPEN_MINUTES = 16;

  /** The time that a minute stays open after its end. */
  static final long GRACE_MILLIS = 60_000L;

  /** Spans that start more than this time before now do not go into a rollup. */
  static final long MAX_LATE_MILLIS = 24L * 60 * MINUTE_MILLIS;

  /** Spans that start more than this time after now do not go into a rollup. */
  static final long MAX_EARLY_MILLIS = 10L * MINUTE_MILLIS;

  /** A table operation name: an upper case verb, one space and one word with no space. */
  private static final Pattern TABLE_OPERATION = Pattern.compile("([A-Z][A-Z0-9_]{0,63}) \\S+");

  /** The character that replaces a control character in a rollup key. */
  static final char REPLACEMENT = '\uFFFD';

  private final int maxKeysPerMinute;
  private final int maxOpenMinutes;
  private final long graceMillis;
  private final TreeMap<Long, Map<OpsKey, OpsCell>> open = new TreeMap<>();
  private long outOfWindow;

  OpsAggregator() {
    this(MAX_KEYS_PER_MINUTE, MAX_OPEN_MINUTES, GRACE_MILLIS);
  }

  OpsAggregator(int maxKeysPerMinute, int maxOpenMinutes, long graceMillis) {
    if (maxKeysPerMinute < 2 || maxOpenMinutes < 1 || graceMillis < 0) {
      throw new IllegalArgumentException("Rollup limits are not valid");
    }
    this.maxKeysPerMinute = maxKeysPerMinute;
    this.maxOpenMinutes = maxOpenMinutes;
    this.graceMillis = graceMillis;
  }

  /** Returns the start of the minute of a span start time, in milliseconds since the epoch. */
  static long minuteOf(long startNs) {
    return Math.floorDiv(startNs, MINUTE_NANOS) * MINUTE_MILLIS;
  }

  /**
   * Returns the rollup name of a span name. A table operation name maps to its verb. The result has
   * no control characters and at most {@link #MAX_NAME_LENGTH} characters.
   */
  static String normalizeName(String name) {
    if (name == null || name.isEmpty()) {
      return UNKNOWN;
    }
    Matcher m = TABLE_OPERATION.matcher(name);
    if (m.matches()) {
      return m.group(1);
    }
    return clean(name);
  }

  /** Returns the rollup service of a span service. */
  static String normalizeService(String service) {
    if (service == null || service.isEmpty()) {
      return UNKNOWN;
    }
    return clean(service);
  }

  /**
   * Limits the length and replaces the control characters. A NUL character in a key column breaks
   * the row key, and the other control characters make the operations view hard to read.
   */
  private static String clean(String s) {
    int end = s.length();
    if (s.codePointCount(0, end) > MAX_NAME_LENGTH) {
      end = s.offsetByCodePoints(0, MAX_NAME_LENGTH);
    }
    StringBuilder sb = null;
    for (int i = 0; i < end; i++) {
      char c = s.charAt(i);
      if (Character.isISOControl(c)) {
        if (sb == null) {
          sb = new StringBuilder(end);
          sb.append(s, 0, i);
        }
        sb.append(REPLACEMENT);
      } else if (sb != null) {
        sb.append(c);
      }
    }
    if (sb != null) {
      return sb.toString();
    }
    return end == s.length() ? s : s.substring(0, end);
  }

  /**
   * Adds one stored span to its minute.
   * @param nowMillis the current wall clock time
   * @return false if the span start is outside of the rollup time window, so the span does not
   *         count
   */
  boolean add(SpanRecord span, long nowMillis) {
    long minute = minuteOf(span.getStartNs());
    if (minute < nowMillis - MAX_LATE_MILLIS || minute > nowMillis + MAX_EARLY_MILLIS) {
      outOfWindow++;
      return false;
    }
    Map<OpsKey, OpsCell> cells = open.get(minute);
    if (cells == null) {
      cells = new HashMap<>();
      open.put(minute, cells);
    }
    OpsKey key = new OpsKey(normalizeService(span.getService()), normalizeName(span.getName()));
    if (!cells.containsKey(key) && cells.size() >= maxKeysPerMinute - 1) {
      // Keep one place for the other key, so a minute never has more keys than the limit.
      key = OTHER_KEY;
    }
    OpsCell cell = cells.get(key);
    if (cell == null) {
      cell = new OpsCell();
      cells.put(key, cell);
    }
    cell.record(span.getDurationNs(), span.isError());
    return true;
  }

  /** Returns true if more minutes are open than the limit allows. */
  boolean isOverLimit() {
    return open.size() > maxOpenMinutes;
  }

  /** Returns the number of open minutes. */
  int openMinutes() {
    return open.size();
  }

  /** Returns the number of spans that were outside of the rollup time window. */
  long outOfWindowCount() {
    return outOfWindow;
  }

  /**
   * Removes and returns the minutes that are ready for storage. A minute is ready when its grace
   * period has ended. When more minutes are open than the limit allows, the minutes that are
   * farthest from now are ready too.
   * @return the deltas by minute, oldest first
   */
  TreeMap<Long, Map<OpsKey, OpsCell>> takeDue(long nowMillis) {
    TreeMap<Long, Map<OpsKey, OpsCell>> result = new TreeMap<>();
    Iterator<Map.Entry<Long, Map<OpsKey, OpsCell>>> it = open.entrySet().iterator();
    while (it.hasNext()) {
      Map.Entry<Long, Map<OpsKey, OpsCell>> e = it.next();
      if (nowMillis - e.getKey() >= MINUTE_MILLIS + graceMillis) {
        result.put(e.getKey(), e.getValue());
        it.remove();
      }
    }
    while (open.size() > maxOpenMinutes) {
      long first = open.firstKey();
      long last = open.lastKey();
      long farthest = Math.abs(nowMillis - first) >= Math.abs(last - nowMillis) ? first : last;
      result.put(farthest, open.remove(farthest));
    }
    return result;
  }

  /** Removes and returns all open minutes. */
  TreeMap<Long, Map<OpsKey, OpsCell>> takeAll() {
    TreeMap<Long, Map<OpsKey, OpsCell>> result = new TreeMap<>(open);
    open.clear();
    return result;
  }

  /**
   * Merges a delta into the stored rows of the same minute.
   * <p>
   * A delta key that the minute does not hold yet joins the other key when the minute is at the key
   * limit.
   * @param stored  the stored rows of the minute. The method can change these cells.
   * @param delta   the delta of the minute
   * @param maxKeys the largest number of keys in a minute
   * @return the rows to write, which are the stored rows that the delta changes and the new rows
   */
  static Map<OpsKey, OpsCell> merge(Map<OpsKey, OpsCell> stored, Map<OpsKey, OpsCell> delta,
    int maxKeys) {
    Map<OpsKey, OpsCell> out = new LinkedHashMap<>();
    Set<OpsKey> keys = new HashSet<>(stored.keySet());
    for (Map.Entry<OpsKey, OpsCell> e : delta.entrySet()) {
      OpsKey key = e.getKey();
      if (!keys.contains(key)) {
        if (keys.size() >= maxKeys - 1) {
          key = OTHER_KEY;
        }
        keys.add(key);
      }
      OpsCell row = out.get(key);
      if (row == null) {
        row = stored.get(key);
        if (row == null) {
          row = new OpsCell();
        }
        out.put(key, row);
      }
      row.merge(e.getValue());
    }
    return out;
  }

  int maxKeysPerMinute() {
    return maxKeysPerMinute;
  }
}
