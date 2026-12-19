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
package org.apache.phoenix.traceserver.api;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.bson.BsonArray;
import org.bson.BsonDocument;
import org.bson.BsonValue;
import org.bson.types.ObjectId;

/**
 * Writes BSON documents from the trace tables as JSON. The writer keeps the value types where JSON
 * can hold them:
 * <ul>
 * <li>documents become objects, and arrays become arrays;</li>
 * <li>strings, booleans, null, 32-bit integers and doubles keep their JSON type;</li>
 * <li>64-bit integers and decimals become strings, because JavaScript numbers lose precision;</li>
 * <li>binary values become {@code {"$binary": "<base64>"}};</li>
 * <li>dates become {@code {"$date": "<epoch millis>"}}, and object ids become {@code {"$oid":
 * "<hex>"}};</li>
 * <li>other BSON types become {@code {"$unsupported": "<type name>"}}, without their content.</li>
 * </ul>
 * The writer decodes a document completely before it writes the first token. A corrupt document
 * thus becomes JSON null, and the output stays valid.
 */
final class BsonJson {

  /** The maximum nesting depth of a BSON value. Deeper values become a fixed string. */
  static final int MAX_BSON_DEPTH = 32;

  /** The text that replaces a value below {@link #MAX_BSON_DEPTH}. */
  static final String TOO_DEEP = "<nested too deep>";

  private BsonJson() {
  }

  /**
   * Writes a document. Null writes JSON null.
   * @return false if the document is corrupt. The writer then writes JSON null.
   */
  static boolean write(JsonWriter w, BsonDocument document) throws IOException {
    if (document == null) {
      w.nullValue();
      return true;
    }
    List<Map.Entry<String, BsonValue>> entries;
    try {
      entries = decode(document);
    } catch (RuntimeException e) {
      w.nullValue();
      return false;
    }
    writeEntries(w, entries, 1);
    return true;
  }

  /** Decodes the whole document, so that a decode error comes before any output. */
  private static List<Map.Entry<String, BsonValue>> decode(BsonDocument document) {
    List<Map.Entry<String, BsonValue>> entries = new ArrayList<>(document.entrySet());
    // A raw document decodes its nested documents lazily. Copying each value forces the decode.
    List<BsonValue> pending = new ArrayList<>();
    for (Map.Entry<String, BsonValue> e : entries) {
      pending.add(e.getValue());
    }
    while (!pending.isEmpty()) {
      BsonValue v = pending.remove(pending.size() - 1);
      if (v.isDocument()) {
        pending.addAll(v.asDocument().values());
      } else if (v.isArray()) {
        pending.addAll(v.asArray().getValues());
      }
    }
    return entries;
  }

  private static void writeEntries(JsonWriter w, List<Map.Entry<String, BsonValue>> entries,
    int depth) throws IOException {
    w.beginObject();
    for (Map.Entry<String, BsonValue> e : entries) {
      w.name(e.getKey());
      writeValue(w, e.getValue(), depth + 1);
    }
    w.endObject();
  }

  private static void writeValue(JsonWriter w, BsonValue v, int depth) throws IOException {
    if ((v.isDocument() || v.isArray()) && depth > MAX_BSON_DEPTH) {
      w.value(TOO_DEEP);
      return;
    }
    switch (v.getBsonType()) {
      case DOCUMENT:
        writeEntries(w, new ArrayList<>(v.asDocument().entrySet()), depth);
        break;
      case ARRAY:
        writeArray(w, v.asArray(), depth);
        break;
      case STRING:
        w.value(v.asString().getValue());
        break;
      case INT32:
        w.number(v.asInt32().getValue());
        break;
      case INT64:
        w.value(v.asInt64().getValue());
        break;
      case DOUBLE:
        w.number(v.asDouble().getValue());
        break;
      case BOOLEAN:
        w.value(v.asBoolean().getValue());
        break;
      case NULL:
      case UNDEFINED:
        w.nullValue();
        break;
      case DECIMAL128:
        w.value(v.asDecimal128().getValue().toString());
        break;
      case BINARY:
        w.beginObject().name("$binary")
          .value(Base64.getEncoder().encodeToString(v.asBinary().getData())).endObject();
        break;
      case DATE_TIME:
        w.beginObject().name("$date").value(v.asDateTime().getValue()).endObject();
        break;
      case OBJECT_ID:
        ObjectId id = v.asObjectId().getValue();
        w.beginObject().name("$oid").value(id.toHexString()).endObject();
        break;
      default:
        w.beginObject().name("$unsupported").value(v.getBsonType().name()).endObject();
        break;
    }
  }

  private static void writeArray(JsonWriter w, BsonArray array, int depth) throws IOException {
    w.beginArray();
    for (BsonValue item : array.getValues()) {
      writeValue(w, item, depth + 1);
    }
    w.endArray();
  }
}
