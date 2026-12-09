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
package org.apache.phoenix.traceserver;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * An immutable list of compiled regular expressions from one configuration value. A text matches
 * the list when one pattern matches the full text. Partial matches do not count, so a pattern does
 * not match more than the operator wrote.
 */
public final class PatternList {

  /** A list with no patterns. It matches no text. */
  public static final PatternList EMPTY = new PatternList(Collections.emptyList());

  private final List<Pattern> patterns;

  private PatternList(List<Pattern> patterns) {
    this.patterns = patterns;
  }

  /**
   * Compiles the patterns in a configuration value. The value has one pattern per line. When commas
   * also separate patterns, a pattern cannot hold a comma. Blank entries are ignored, and the space
   * around each entry is removed.
   * @param key             the configuration key, for the error message
   * @param value           the configuration value, or null
   * @param commaSeparators true if commas also separate patterns
   * @throws IllegalArgumentException if a pattern does not compile. The message names the key.
   */
  public static PatternList compile(String key, String value, boolean commaSeparators) {
    if (value == null) {
      return EMPTY;
    }
    String[] entries = value.split(commaSeparators ? "[,\\r\\n]" : "[\\r\\n]");
    List<Pattern> compiled = new ArrayList<>();
    for (String entry : entries) {
      String regex = entry.trim();
      if (regex.isEmpty()) {
        continue;
      }
      try {
        compiled.add(Pattern.compile(regex));
      } catch (PatternSyntaxException e) {
        throw new IllegalArgumentException(key + " has a regular expression that is not valid: "
          + e.getDescription() + " in '" + regex + "'", e);
      }
    }
    return compiled.isEmpty() ? EMPTY : new PatternList(Collections.unmodifiableList(compiled));
  }

  /** Returns true if one pattern matches the full text. */
  public boolean matchesAny(CharSequence text) {
    for (Pattern p : patterns) {
      if (p.matcher(text).matches()) {
        return true;
      }
    }
    return false;
  }

  /** Returns true if the list has no patterns. */
  public boolean isEmpty() {
    return patterns.isEmpty();
  }

  /** Returns the number of patterns. */
  public int size() {
    return patterns.size();
  }

  @Override
  public String toString() {
    return patterns.toString();
  }
}
