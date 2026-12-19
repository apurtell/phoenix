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
package org.apache.phoenix.traceserver.http;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import org.apache.hadoop.conf.Configuration;
import org.apache.phoenix.traceserver.TraceServerConfig;
import org.apache.phoenix.traceserver.api.ApiFixtures;
import org.apache.phoenix.traceserver.api.FakeTraceStore;
import org.apache.phoenix.traceserver.api.LockedTraceStore;
import org.apache.phoenix.traceserver.model.Clock;
import org.apache.phoenix.traceserver.model.LatencyHistogram;
import org.apache.phoenix.traceserver.model.ServerStats;
import org.apache.phoenix.traceserver.model.SpanRecord;
import org.apache.phoenix.traceserver.model.TraceIds;
import org.bson.BsonArray;
import org.bson.BsonBinary;
import org.bson.BsonBoolean;
import org.bson.BsonDateTime;
import org.bson.BsonDecimal128;
import org.bson.BsonDocument;
import org.bson.BsonDouble;
import org.bson.BsonInt32;
import org.bson.BsonInt64;
import org.bson.BsonNull;
import org.bson.BsonObjectId;
import org.bson.BsonString;
import org.bson.RawBsonDocument;
import org.bson.codecs.BsonDocumentCodec;
import org.bson.types.Decimal128;
import org.bson.types.ObjectId;
import org.junit.After;
import org.junit.FixMethodOrder;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runners.MethodSorters;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Loads each route of the UI in a headless Chrome and checks the page that results. The test runs
 * only when the system property {@value #CHROME_KEY} names a Chrome executable. A second mode keeps
 * the same server open for manual checks when the system property {@value #HOLD_KEY} gives a number
 * of seconds.
 * <p>
 * The system property {@value #ARGS_KEY} gives more Chrome flags, separated by white space. They
 * come after the fixed flags, so a host can add a flag such as --no-sandbox that it needs. The
 * default is no extra flags.
 * <p>
 * The server is an insecure loopback listener, so Chrome is the insecure admin user. The store
 * holds fixed data that covers the special cases of each view. Chrome advances virtual time, so the
 * test does not poll. The page sets markers on the html element, and the test reads them from the
 * dumped DOM.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class UiBrowserLoadTest {

  private static final Logger LOGGER = LoggerFactory.getLogger(UiBrowserLoadTest.class);

  /** The system property that gives the path of the Chrome executable. */
  static final String CHROME_KEY = "traceserver.chrome";

  /** The system property that gives more Chrome flags, separated by white space. */
  static final String ARGS_KEY = "traceserver.chrome.args";

  /** The system property that gives the number of seconds to keep the server open. */
  static final String HOLD_KEY = "traceserver.ui.hold";

  /** The longest hold. It stays below the fork timeout of the test plugin. */
  static final long MAX_HOLD_SECONDS = 1500;

  /** The wall clock limit of one Chrome run. */
  static final long CHROME_TIMEOUT_SECONDS = 90;

  /** The virtual time in milliseconds that Chrome gives each page before it dumps the DOM. */
  static final String VIRTUAL_TIME_BUDGET_MS = "10000";

  /** The message that Chrome prints when it stops at shutdown. */
  static final String TEARDOWN_WATCHDOG = "Teardown watchdog expired";

  /** A negative session id above 2^53 in magnitude. A JavaScript number cannot hold it exactly. */
  static final long SESSION_ID = -7340032000000000123L;

  /** Text that makes markup if a view inserts it as HTML. */
  static final String HOSTILE = "<img src=x onerror=alert(1)>";

  /** The hostile text as the DOM serializer writes it in a text node. */
  static final String HOSTILE_TEXT = "&lt;img src=x onerror=alert(1)&gt;";

  /** A service name with a character that is not ASCII. */
  static final String UNICODE_SERVICE = "caf\u00e9-service";

  /** The number of code points that the side panel shows of a long value. */
  static final int CUT_AT = 100;

  /** The largest number of code points that the side panel shows in full. */
  static final int CUT_ABOVE = 200;

  /** A long value like a process command line. It starts with hostile text. */
  static final String LONG_VALUE = longCommandLine();

  /** A value over the cut threshold with a surrogate pair at the cut position. */
  static final String SURROGATE_VALUE =
    repeat('a', CUT_AT - 1) + "\ud83d\ude00" + repeat('b', CUT_ABOVE - CUT_AT + 20);

  /** A value just over the cut threshold. Its full text fits in the shared box. */
  static final String SHORT_CUT_VALUE = repeat('s', CUT_ABOVE + 1);

  /** A value of exactly the cut threshold in code points, but longer in UTF-16 code units. */
  static final String EDGE_VALUE = repeat('c', CUT_ABOVE - 2) + "\ud83d\ude00" + "c";

  /** A value longer than the cut length but under the cut threshold. It shows in full. */
  static final String MID_VALUE = repeat('m', CUT_AT + 50);

  /** The number of nanoseconds in one millisecond. */
  private static final long MS = 1_000_000L;
  private static final long MINUTE_MS = 60_000L;

  /** The trace seeds of the fixed data. */
  static final int RICH = 1;
  static final int ORPHANS = 2;
  static final int NO_ROOT = 3;
  static final int UNKNOWN = 250;

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  private UiServer server;

  /**
   * One route, the view that it shows, text that the dumped DOM must hold, and text that it must
   * not hold. A route can also give the number of service colours that its bars and swatches use.
   */
  private static final class Route {
    final String fragment;
    final String view;
    final List<String> expected;
    final List<String> absent;
    final int colours;

    Route(String fragment, String view, String... expected) {
      this(fragment, view, Arrays.asList(expected), Collections.<String> emptyList(), -1);
    }

    private Route(String fragment, String view, List<String> expected, List<String> absent,
      int colours) {
      this.fragment = fragment;
      this.view = view;
      this.expected = expected;
      this.absent = absent;
      this.colours = colours;
    }

    /** Returns this route with text that the dumped DOM must not hold. */
    Route without(String... texts) {
      return new Route(fragment, view, expected, Arrays.asList(texts), colours);
    }

    /** Returns this route with the number of service colours that the page must use. */
    Route withColours(int count) {
      return new Route(fragment, view, expected, absent, count);
    }
  }

  /** One element start tag of the dumped DOM. */
  private static final class Tag {
    final String name;
    final Map<String, String> attributes;

    Tag(String name, Map<String, String> attributes) {
      this.name = name;
      this.attributes = attributes;
    }
  }

  @After
  public void tearDown() throws Exception {
    if (server != null) {
      server.stop();
    }
  }

  @Test
  public void testEveryRouteLoads() throws Exception {
    String chrome = System.getProperty(CHROME_KEY);
    assumeTrue("Set -D" + CHROME_KEY + "=<path of Chrome> to run this test",
      chrome != null && !chrome.trim().isEmpty());
    File executable = new File(chrome.trim());
    assertTrue("Not an executable file: " + executable,
      executable.isFile() && executable.canExecute());
    String base = startServer();
    List<String> failures = new ArrayList<>();
    for (Route route : routes()) {
      String url = base + route.fragment;
      String dump = runChrome(executable, url, failures);
      if (dump != null) {
        checkPage(url, route, dump, failures);
      }
    }
    assertTrue("Routes that failed:\n" + String.join("\n", failures), failures.isEmpty());
  }

  @Test
  public void testHoldOpen() throws Exception {
    String hold = System.getProperty(HOLD_KEY);
    assumeTrue("Set -D" + HOLD_KEY + "=<seconds> to keep the server open",
      hold != null && !hold.trim().isEmpty());
    long seconds = 0;
    try {
      seconds = Long.parseLong(hold.trim());
    } catch (NumberFormatException e) {
      fail(HOLD_KEY + " must be a number of seconds: " + hold);
    }
    assertTrue(HOLD_KEY + " must be positive: " + hold, seconds > 0);
    if (seconds > MAX_HOLD_SECONDS) {
      LOGGER.warn("The hold of {} seconds is above the limit. The server stays open {} seconds.",
        seconds, MAX_HOLD_SECONDS);
      seconds = MAX_HOLD_SECONDS;
    }
    String base = startServer();
    StringBuilder text = new StringBuilder();
    text.append("The UI is open at ").append(base).append(" for ").append(seconds)
      .append(" seconds. The routes are:");
    for (Route route : routes()) {
      text.append("\n  ").append(base).append(route.fragment);
    }
    LOGGER.info(text.toString());
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
    for (long left; (left = end - System.nanoTime()) > 0;) {
      Thread.sleep(Math.max(1, TimeUnit.NANOSECONDS.toMillis(left)));
    }
  }

  @Test
  public void testPageChecks() {
    List<String> failures = new ArrayList<>();
    Route route = new Route("#/x", "traces", "Rows");
    String good = "<!DOCTYPE html>\n<html lang=\"en\" data-ui-ready=\"traces\"><head>"
      + "<script type=\"module\" src=\"app.js\"></script></head><body class=\"a\">" + "<p title=\""
      + HOSTILE + "\" class=\"notice notice-error\">Rows " + HOSTILE_TEXT
      + "</p><form class=\"f\" novalidate=\"\"></form><!-- <img src=x> --></body></html>";
    checkPage("good", route, good, failures);
    assertTrue(failures.toString(), failures.isEmpty());

    String[] bad = { "<html data-ui-ready=\"trace\">Rows</html>",
      "<html data-ui-ready=\"traces\" data-ui-error=\"x &gt; y\">Rows</html>",
      "<html data-ui-ready=\"traces\" data-ui-csp=\"script-src\">Rows</html>",
      "<html data-ui-ready=\"traces\"><div class=\"banner banner-error\">Rows</div></html>",
      "<html data-ui-ready=\"traces\"><p class=\"loading\">Rows</p></html>",
      "<html data-ui-ready=\"traces\"><img src=x onerror=alert(1)>Rows</html>",
      "<html data-ui-ready=\"traces\"><b onclick='f()'>Rows</b></html>",
      "<html data-ui-ready=\"traces\"><script>f()</script>Rows</html>",
      "<html data-ui-ready=\"traces\"><form action=\"/x\">Rows</form></html>",
      "<html data-ui-ready=\"traces\"></html>", "<body>Rows</body>" };
    for (String page : bad) {
      failures.clear();
      checkPage("bad", route, page, failures);
      assertEquals(page, 1, failures.size());
    }

    List<Tag> tags = tags("<a x='1 > 2' y=\"&quot;&amp;&lt;&#39;\" z=3 w><br/>");
    assertEquals(2, tags.size());
    assertEquals("1 > 2", tags.get(0).attributes.get("x"));
    assertEquals("\"&<'", tags.get(0).attributes.get("y"));
    assertEquals("3", tags.get(0).attributes.get("z"));
    assertEquals("", tags.get(0).attributes.get("w"));
    assertEquals("br", tags.get(1).name);
    assertTrue(tags.get(1).attributes.isEmpty());
  }

  /**
   * Loads the service map in Chrome and checks the colours and the layout of the graph. The fixed
   * data has six services in four columns, and two of its edges skip a column.
   */
  @Test
  public void testServiceMapLayout() throws Exception {
    String chrome = System.getProperty(CHROME_KEY);
    assumeTrue("Set -D" + CHROME_KEY + "=<path of Chrome> to run this test",
      chrome != null && !chrome.trim().isEmpty());
    File executable = new File(chrome.trim());
    assertTrue("Not an executable file: " + executable,
      executable.isFile() && executable.canExecute());
    String url = startServer() + "#/map";
    List<String> failures = new ArrayList<>();
    String dump = runChrome(executable, url, failures);
    assertTrue(String.join("\n", failures), failures.isEmpty());
    String problem = pageProblem(new Route("#/map", "map", "map-graph"), dump);
    if (problem == null) {
      problem = mapProblem(dump);
    }
    if (problem != null) {
      LOGGER.info("Dumped DOM of {}:\n{}", url, dump);
    }
    assertTrue(url + ": " + problem, problem == null);
  }

  @Test
  public void testMapChecks() {
    String nodes = mapNode("svc-1", 0) + mapNode("svc-2", 200) + mapNode("svc-3", 400);
    String cells = mapCell("svc-1") + mapCell("svc-2") + mapCell("svc-3");
    // The edge from the first service to the third runs in a lane above the middle service.
    String lane = "C 150 20, 150 -20, 175 -20 L 375 -20 C 380 -20, 380 20, 400 20";
    String skip = mapPath("M 100 20 " + lane);
    String next = mapPath("M 100 30 C 150 30, 150 30, 200 30");
    String plates = mapPlate(250, -28, 40, 16) + mapPlate(130, 22, 40, 16);
    assertEquals(null, mapProblem(nodes + skip + next + plates + cells));

    String[] bad = {
      // Two services share a colour.
      mapNode("svc-1", 0) + mapNode("svc-1", 200) + mapNode("svc-3", 400) + skip + plates + cells,
      // A table uses a colour that the graph does not use.
      nodes + skip + plates + cells + mapCell("svc-4"),
      // Two labels overlap.
      nodes + skip + plates + mapPlate(260, -30, 40, 16) + cells,
      // A label covers a service.
      nodes + skip + plates + mapPlate(190, 10, 40, 16) + cells,
      // An edge crosses the middle service.
      nodes + skip + mapPath("M 100 20 C 200 20, 300 20, 400 20") + plates + cells,
      // No edge skips a column, so the lane routes are not covered.
      nodes + next + plates + cells, "<html></html>" };
    for (String page : bad) {
      assertTrue(page, mapProblem(page) != null);
    }
  }

  /**
   * Loads the rich trace in Chrome and checks the critical part of a span that ends after its
   * parent. The outline covers only the first part of the bar.
   */
  @Test
  public void testCriticalPartOfLongChild() throws Exception {
    String chrome = System.getProperty(CHROME_KEY);
    assumeTrue("Set -D" + CHROME_KEY + "=<path of Chrome> to run this test",
      chrome != null && !chrome.trim().isEmpty());
    File executable = new File(chrome.trim());
    assertTrue("Not an executable file: " + executable,
      executable.isFile() && executable.canExecute());
    String rich = TraceIds.toHex(ApiFixtures.traceId(RICH));
    String url = startServer() + "#/trace/" + rich;
    List<String> failures = new ArrayList<>();
    String dump = runChrome(executable, url, failures);
    assertTrue(String.join("\n", failures), failures.isEmpty());
    String problem = pageProblem(new Route("#/trace/" + rich, "trace", "trace-rows"), dump);
    if (problem == null) {
      problem = criticalPartProblem(dump);
    }
    if (problem != null) {
      LOGGER.info("Dumped DOM of {}:\n{}", url, dump);
    }
    assertTrue(url + ": " + problem, problem == null);
  }

  @Test
  public void testCriticalPartChecks() {
    String good = critBar("trace-bar svc-1 trace-crit", 0, 100) + critBar("trace-bar svc-2", 10, 60)
      + critPart(10, 30);
    assertEquals(null, criticalPartProblem(good));
    String[] bad = {
      // No bar has a critical part.
      critBar("trace-bar svc-1 trace-crit", 0, 100),
      // The critical part is as long as the bar.
      critBar("trace-bar svc-2", 10, 60) + critPart(10, 60),
      // The critical part does not start at the bar start.
      critBar("trace-bar svc-2", 10, 60) + critPart(20, 30),
      // The bar of a partly critical span has the full outline too.
      critBar("trace-bar svc-2 trace-crit", 10, 60) + critPart(10, 30),
      // The critical part has no bar.
      critPart(10, 30), "<html></html>" };
    for (String page : bad) {
      assertTrue(page, criticalPartProblem(page) != null);
    }
  }

  /**
   * Loads the rich trace in Chrome and checks the long values of the side panel. A value longer
   * than the cut threshold shows cut. A value at or under the threshold shows in full.
   */
  @Test
  public void testLongValuesShowCut() throws Exception {
    String chrome = System.getProperty(CHROME_KEY);
    assumeTrue("Set -D" + CHROME_KEY + "=<path of Chrome> to run this test",
      chrome != null && !chrome.trim().isEmpty());
    File executable = new File(chrome.trim());
    assertTrue("Not an executable file: " + executable,
      executable.isFile() && executable.canExecute());
    String rich = TraceIds.toHex(ApiFixtures.traceId(RICH));
    String url = startServer() + "#/trace/" + rich;
    List<String> failures = new ArrayList<>();
    String dump = runChrome(executable, url, failures);
    assertTrue(String.join("\n", failures), failures.isEmpty());
    String problem = pageProblem(new Route("#/trace/" + rich, "trace", "trace-rows"), dump);
    if (problem == null) {
      problem = cutValueProblem(dump);
    }
    if (problem != null) {
      LOGGER.info("Dumped DOM of {}:\n{}", url, dump);
    }
    assertTrue(url + ": " + problem, problem == null);
  }

  @Test
  public void testCutValueChecks() {
    String full = plainValue(EDGE_VALUE) + plainValue(MID_VALUE) + plainValue("GET");
    String good = cutMarkup(LONG_VALUE, "false") + cutMarkup(SURROGATE_VALUE, "false")
      + cutMarkup(SHORT_CUT_VALUE, "false") + full;
    assertEquals(null, cutValueProblem(good));
    String cuts = cutMarkup(SURROGATE_VALUE, "false") + cutMarkup(SHORT_CUT_VALUE, "false");
    String head = cutHead(SURROGATE_VALUE);
    String[] bad = {
      // A long value shows in full.
      plainValue(LONG_VALUE) + cuts + full,
      // The cut splits the surrogate pair.
      cutMarkup(LONG_VALUE, "false") + cuts.replace(head, head.substring(0, head.length() - 1))
        + full,
      // A value just over the cut threshold shows in full.
      cutMarkup(LONG_VALUE, "false") + cutMarkup(SURROGATE_VALUE, "false")
        + plainValue(SHORT_CUT_VALUE) + full,
      // A value at the cut threshold shows cut.
      cutMarkup(LONG_VALUE, "false") + cuts + cutMarkup(EDGE_VALUE, "false") + plainValue(MID_VALUE)
        + plainValue("GET"),
      // A value under the cut threshold shows cut.
      cutMarkup(LONG_VALUE, "false") + cuts + plainValue(EDGE_VALUE) + cutMarkup(MID_VALUE, "false")
        + plainValue("GET"),
      // A cut value shows as expanded.
      cutMarkup(LONG_VALUE, "true") + cuts + full,
      // The count is missing.
      cutMarkup(LONG_VALUE, "false").replace(" chars)", ")") + cuts + full,
      // A cut value has no full length.
      cutMarkup(LONG_VALUE, "false").replace("data-full-length", "data-length") + cuts + full,
      // A cut value is not a button.
      cutMarkup(LONG_VALUE, "false").replace(" role=\"button\"", "") + cuts + full,
      // The box is open after the load.
      good.replace("aria-expanded=\"false\"",
        "aria-expanded=\"false\" aria-describedby=\"ui-value-popover\""),
      "<html></html>" };
    for (String page : bad) {
      assertTrue(page, cutValueProblem(page) != null);
    }
  }

  /**
   * Hovers the long value of the side panel in Chrome and checks the shared box. The box holds the
   * full value. A cue shows while more text follows below the visible part, and the cue hides at
   * the end of the text. A focus on a short cut value then shows that value in the box, and the cue
   * does not show.
   */
  @Test
  public void testValueBoxShowsScrollCue() throws Exception {
    String chrome = System.getProperty(CHROME_KEY);
    assumeTrue("Set -D" + CHROME_KEY + "=<path of Chrome> to run this test",
      chrome != null && !chrome.trim().isEmpty());
    File executable = new File(chrome.trim());
    assertTrue("Not an executable file: " + executable,
      executable.isFile() && executable.canExecute());
    String rich = TraceIds.toHex(ApiFixtures.traceId(RICH));
    String url = startServer() + "#/trace/" + rich;
    File profile = tmp.newFolder();
    File log = tmp.newFile();
    String longCut = cutSelector(LONG_VALUE);
    String shortCut = cutSelector(SHORT_CUT_VALUE);
    try (ChromeDevTools page =
      ChromeDevTools.open(chromeCommand(executable, profile, "--window-size=1280,900"), profile,
        url, log, CHROME_TIMEOUT_SECONDS)) {
      waitReady(page, longCut + "," + shortCut);
      BsonDocument at = BsonDocument.parse(page.evaluate("(function () { var el = "
        + "document.querySelector('" + longCut + "'); el.scrollIntoView({ block: 'center' }); "
        + "var r = el.getClientRects()[0]; return JSON.stringify({ x: r.left + Math.min(r.width"
        + " / 2, 20), y: r.top + r.height / 2 }); })()"));
      page.mouseMove(at.getNumber("x").doubleValue(), at.getNumber("y").doubleValue());

      BsonDocument open = boxState(page, "");
      assertTrue("The box does not show: " + brief(open), open.getBoolean("shown").getValue());
      assertEquals(LONG_VALUE, open.getString("text").getValue());
      assertEquals("ui-value-popover", open.getString("describedBy").getValue());
      assertEquals("true", open.getString("cueAriaHidden").getValue());
      assertTrue("The long value fits in the box: " + brief(open),
        open.getBoolean("scrollable").getValue());
      assertTrue("The cue does not show: " + brief(open), open.getBoolean("cueShown").getValue());
      assertTrue("The cue is not at the lower edge of the box: " + brief(open),
        open.getBoolean("cueAtBottom").getValue());

      BsonDocument end = boxState(page, "box.scrollTop = box.scrollHeight;");
      assertTrue("The box is not at the end: " + brief(end), end.getBoolean("atEnd").getValue());
      assertTrue("The cue shows at the end: " + brief(end), !end.getBoolean("cueShown").getValue());

      BsonDocument top = boxState(page, "box.scrollTop = 0;");
      assertTrue("The cue does not show again: " + brief(top),
        top.getBoolean("cueShown").getValue());

      BsonDocument fits = boxState(page, "document.querySelector('" + shortCut + "').focus();");
      assertTrue("The box does not show: " + brief(fits), fits.getBoolean("shown").getValue());
      assertEquals(SHORT_CUT_VALUE, fits.getString("text").getValue());
      assertTrue("The short value does not fit: " + brief(fits),
        !fits.getBoolean("scrollable").getValue());
      assertTrue("The cue shows for a value that fits: " + brief(fits),
        !fits.getBoolean("cueShown").getValue());
    } catch (AssertionError | IOException e) {
      LOGGER.info("Chrome output for {}:\n{}", url, read(log));
      throw e;
    }
  }

  /** Returns a box state without the long text of the value, for a failure message. */
  private static String brief(BsonDocument state) {
    BsonDocument copy = state.clone();
    copy.remove("text");
    return copy.toJson();
  }

  /** Returns the selector of the cut element of a value. */
  private static String cutSelector(String value) {
    return ".value-cut[data-full-length=\"" + value.codePointCount(0, value.length()) + "\"]";
  }

  /**
   * Waits until the trace view is ready and shows both given elements. A navigation of the page
   * ends the wait script, so the wait then starts again on the new page.
   */
  private static void waitReady(ChromeDevTools page, String selector) throws Exception {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(CHROME_TIMEOUT_SECONDS);
    while (true) {
      try {
        page.evaluate(readyScript(selector));
        return;
      } catch (IOException e) {
        if (!String.valueOf(e.getMessage()).contains("context") || System.nanoTime() - end > 0) {
          throw e;
        }
        Thread.sleep(50);
      }
    }
  }

  /**
   * Returns a script that waits until the trace view is ready and shows both given elements. A new
   * page can have no root element yet, and the wait then continues.
   */
  private static String readyScript(String selector) {
    return "new Promise(function (resolve, reject) { var end = Date.now() + 30000; "
      + "(function poll() { var html = document.documentElement || "
      + "document.createElement('html'); "
      + "if (html.hasAttribute('data-ui-error')) { reject(new Error(html.getAttribute("
      + "'data-ui-error'))); } else if (html.getAttribute('data-ui-ready') === 'trace' && "
      + "document.querySelectorAll('" + selector + "').length === 2) { resolve('ready'); } "
      + "else if (Date.now() > end) { reject(new Error('not ready: ' + html.getAttribute("
      + "'data-ui-ready'))); } else { setTimeout(poll, 50); } })(); })";
  }

  /**
   * Runs an action on the shared box, waits two frames, and returns the state of the box. The
   * action refers to the box through the variable box. The state has the value text, the overflow,
   * the scroll position, and the visibility and place of the cue.
   */
  private static BsonDocument boxState(ChromeDevTools page, String action) throws IOException {
    return BsonDocument.parse(page.evaluate("new Promise(function (resolve) { "
      + "var box = document.getElementById('ui-value-popover'); " + action + " "
      + "requestAnimationFrame(function () { requestAnimationFrame(function () { "
      + "if (box === null) { resolve('{\"shown\": false}'); return; } "
      + "var value = box.querySelector('.value-popover-text'); "
      + "var cue = box.querySelector('.value-popover-cue'); "
      + "var anchor = document.querySelector('.value-anchor'); "
      + "var b = box.getBoundingClientRect(); var c = cue === null ? null : "
      + "cue.getBoundingClientRect(); resolve(JSON.stringify({ "
      + "shown: !box.hidden && b.height > 0, " + "text: value === null ? null : value.textContent, "
      + "describedBy: anchor === null ? null : anchor.getAttribute('aria-describedby'), "
      + "scrollable: box.scrollHeight > box.clientHeight + 1, "
      + "atEnd: box.scrollTop + box.clientHeight >= box.scrollHeight - 1, "
      + "cueShown: c !== null && !cue.hidden && c.height > 0, "
      + "cueAtBottom: c !== null && c.height > 0 && Math.abs(c.bottom - b.bottom) <= 3, "
      + "cueAriaHidden: cue === null ? null : cue.getAttribute('aria-hidden') })); }); }); })"));
  }

  /** Returns the routes to load. Each view shows at least one route. */
  private static List<Route> routes() {
    String rich = TraceIds.toHex(ApiFixtures.traceId(RICH));
    String orphans = TraceIds.toHex(ApiFixtures.traceId(ORPHANS));
    String noRoot = TraceIds.toHex(ApiFixtures.traceId(NO_ROOT));
    String unknown = TraceIds.toHex(ApiFixtures.traceId(UNKNOWN));
    return Arrays.asList(new Route("", "traces", "app-gateway", HOSTILE_TEXT),
      new Route("#/traces", "traces", "app-gateway", HOSTILE_TEXT, "GET /health"),
      // The trace of bob has no error, so the filters must leave it out.
      new Route("#/traces?sort=duration&error=true&minDurationMs=1&user=alice", "traces",
        "GET /orders").without("GET /health"),
      // The rich trace has six services, and two pairs of them share a hash colour.
      new Route("#/trace/" + rich, "trace", "Trace " + rich, "trace-rows").withColours(6),
      // The rich id has no hex letters, so the unknown id shows that the view lower-cases the id.
      new Route("#/trace/" + unknown.toUpperCase(Locale.ROOT), "trace", "Trace " + unknown,
        "Trace not found"),
      new Route("#/trace/" + orphans, "trace", "Trace " + orphans, "trace-rows"),
      new Route("#/trace/" + noRoot, "trace", "Trace " + noRoot, "trace-rows", "flush"),
      new Route("#/trace/" + unknown, "trace", "Trace not found"),
      new Route("#/trace/not-hex", "trace", "The trace id is not valid."),
      new Route("#/search", "search"),
      new Route("#/session/" + SESSION_ID, "session", "Session " + SESSION_ID),
      new Route("#/session/1x", "session", "The session id is not valid."),
      // An operation without histogram samples shows a dash for each percentile.
      new Route("#/ops", "ops", "phoenix-server", UNICODE_SERVICE,
        "no histogram</td>" + opsCells("3", "0", "0.0%"),
        "bad histogram</td>" + opsCells("4", "<span class=\"text-error\">1</span>", "25.0%")),
      new Route("#/map", "map", "map-graph", "hbase-regionserver"),
      new Route("#/status", "status", "token:loader"), new Route("#/nowhere", "traces"));
  }

  /** Returns the cells after the name of an operation without percentiles. A cell is markup. */
  private static String opsCells(String calls, String errors, String rate) {
    StringBuilder sb = new StringBuilder();
    for (String cell : Arrays.asList(calls, errors, rate, "-", "-", "-")) {
      sb.append("<td class=\"num\">").append(cell).append("</td>");
    }
    return sb.toString();
  }

  /** Starts the insecure loopback listener on the fixed data and returns its base URL. */
  private String startServer() throws Exception {
    Configuration conf = new Configuration();
    conf.set(TraceServerConfig.HTTP_BIND_ADDRESS_KEY, "127.0.0.1");
    conf.setInt(TraceServerConfig.HTTP_PORT_KEY, 0);
    conf.set(TraceServerConfig.ACL_ADMIN_KEY, "admin");
    conf.set(TraceServerConfig.ACL_VIEWER_KEY, "viewer");
    // The time window of each view ends now, so the data uses the real clock.
    long nowMs = Clock.SYSTEM.currentTimeMillis();
    FakeTraceStore store = new FakeTraceStore();
    addTraces(store, nowMs * MS);
    addOps(store, nowMs);
    ServerStats stats = new ServerStats(Clock.SYSTEM);
    addStats(stats);
    server = UiFixtures.server(conf, LockedTraceStore.servlet(conf, Clock.SYSTEM, stats, store));
    server.start();
    assertTrue(server.isInsecure());
    return "http://127.0.0.1:" + server.getPort() + "/";
  }

  /**
   * Runs Chrome on one URL and returns the dumped DOM. Returns null and records a failure when
   * Chrome does not end in time or ends with an error.
   */
  private String runChrome(File chrome, String url, List<String> failures) throws Exception {
    File profile = tmp.newFolder();
    File out = tmp.newFile();
    File err = tmp.newFile();
    List<String> command =
      chromeCommand(chrome, profile, "--virtual-time-budget=" + VIRTUAL_TIME_BUDGET_MS);
    command.add("--dump-dom");
    command.add(url);
    // Files hold the output, so a full pipe cannot stop Chrome.
    Process p = new ProcessBuilder(command).redirectOutput(out).redirectError(err).start();
    if (!p.waitFor(CHROME_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
      p.destroyForcibly();
      p.waitFor(10, TimeUnit.SECONDS);
      failures.add(url + ": Chrome did not end in " + CHROME_TIMEOUT_SECONDS + " seconds");
      return null;
    }
    String dump = read(out);
    if (p.exitValue() != 0) {
      String errors = read(err);
      // Chrome on macOS can stop at shutdown after it writes the DOM. The page checks still
      // examine the dump, so an incomplete page still fails.
      if (errors.contains(TEARDOWN_WATCHDOG) && !dump.isEmpty()) {
        LOGGER.warn("Chrome stopped at shutdown on {} with exit code {}", url, p.exitValue());
        return dump;
      }
      failures.add(url + ": Chrome exit code " + p.exitValue() + "\n" + errors);
      return null;
    }
    return dump;
  }

  /**
   * Returns the Chrome command without a URL. The fixed flags come first, then the given flags, and
   * then the flags of the system property {@value #ARGS_KEY}.
   */
  private static List<String> chromeCommand(File chrome, File profile, String... flags) {
    List<String> command = new ArrayList<>(Arrays.asList(chrome.getAbsolutePath(), "--headless=new",
      "--disable-gpu", "--no-first-run", "--no-default-browser-check",
      "--user-data-dir=" + profile.getAbsolutePath(), "--disable-extensions", "--disable-sync",
      "--disable-background-networking", "--disable-component-update", "--no-proxy-server",
      "--use-mock-keychain", "--password-store=basic"));
    command.addAll(Arrays.asList(flags));
    for (String arg : System.getProperty(ARGS_KEY, "").trim().split("\\s+")) {
      if (!arg.isEmpty()) {
        command.add(arg);
      }
    }
    return command;
  }

  /** Checks the dumped DOM of one route. It records at most one failure. */
  private static void checkPage(String url, Route route, String dump, List<String> failures) {
    String problem = pageProblem(route, dump);
    if (problem != null) {
      failures.add(url + ": " + problem);
      LOGGER.info("Dumped DOM of {}:\n{}", url, dump);
    } else {
      LOGGER.info("Route {} is ready as {} with no error and no policy violation", url, route.view);
    }
  }

  private static String pageProblem(Route route, String dump) {
    List<Tag> tags = tags(dump);
    Tag html = null;
    for (Tag t : tags) {
      if (t.name.equals("html")) {
        html = t;
        break;
      }
    }
    if (html == null) {
      return "no html element";
    }
    String error = html.attributes.get("data-ui-error");
    if (error != null) {
      return "script error: " + error;
    }
    String csp = html.attributes.get("data-ui-csp");
    if (csp != null) {
      return "policy violation: " + csp;
    }
    String ready = html.attributes.get("data-ui-ready");
    if (!route.view.equals(ready)) {
      return "ready marker is " + ready + ", expected " + route.view;
    }
    int scripts = 0;
    for (Tag t : tags) {
      if (t.name.equals("script")) {
        // The page has one module script from the same origin, and no other script.
        if (
          ++scripts > 1 || t.attributes.size() != 2 || !"module".equals(t.attributes.get("type"))
            || !"app.js".equals(t.attributes.get("src"))
        ) {
          return "unexpected script element " + t.attributes;
        }
      }
      if (
        t.name.equals("img") || t.name.equals("iframe") || t.name.equals("object")
          || t.name.equals("embed") || t.name.equals("base")
      ) {
        return "unexpected " + t.name + " element " + t.attributes;
      }
      // A form only collects input for a script. It never sends itself to a URL.
      if (
        t.name.equals("form")
          && (t.attributes.containsKey("action") || t.attributes.containsKey("method"))
      ) {
        return "a form with a target " + t.attributes;
      }
      for (String name : t.attributes.keySet()) {
        if (name.startsWith("on")) {
          return "event handler attribute " + name + " on " + t.name;
        }
      }
      List<String> classes = classTokens(t);
      if (classes.contains("banner-error")) {
        return "error banner";
      }
      if (classes.contains("loading")) {
        return "a view did not finish loading";
      }
    }
    for (String text : route.expected) {
      if (!dump.contains(text)) {
        return "the page does not contain " + text;
      }
    }
    for (String text : route.absent) {
      if (dump.contains(text)) {
        return "the page contains " + text;
      }
    }
    if (route.colours >= 0) {
      Set<String> colours = new TreeSet<>();
      for (Tag t : tags) {
        List<String> classes = classTokens(t);
        if (classes.contains("swatch") || classes.contains("trace-bar")) {
          for (String c : classes) {
            if (c.startsWith("svc-")) {
              colours.add(c);
            }
          }
        }
      }
      if (colours.size() != route.colours) {
        return "the bars and swatches use " + colours + ", expected " + route.colours
          + " service colours";
      }
    }
    return null;
  }

  private static List<String> classTokens(Tag t) {
    String value = t.attributes.get("class");
    if (value == null || value.trim().isEmpty()) {
      return new ArrayList<>();
    }
    return Arrays.asList(value.trim().split("\\s+"));
  }

  /**
   * Returns the element start tags of serialized HTML in document order. The serializer escapes the
   * less-than sign in text, so each one outside a quoted value starts markup. Comments and
   * declarations are skipped. Script and style text is not parsed, because the page has none.
   */
  private static List<Tag> tags(String text) {
    List<Tag> out = new ArrayList<>();
    int n = text.length();
    int i = 0;
    while ((i = text.indexOf('<', i)) >= 0) {
      if (text.startsWith("<!--", i)) {
        int end = text.indexOf("-->", i + 4);
        i = end < 0 ? n : end + 3;
        continue;
      }
      if (i + 1 >= n || !Character.isLetter(text.charAt(i + 1))) {
        int end = text.indexOf('>', i + 1);
        i = end < 0 ? n : end + 1;
        continue;
      }
      int j = i + 1;
      while (j < n && !isSpace(text.charAt(j)) && text.charAt(j) != '>' && text.charAt(j) != '/') {
        j++;
      }
      String name = text.substring(i + 1, j).toLowerCase(Locale.ROOT);
      Map<String, String> attributes = new LinkedHashMap<>();
      while (j < n && text.charAt(j) != '>') {
        char c = text.charAt(j);
        if (isSpace(c) || c == '/') {
          j++;
          continue;
        }
        int k = j;
        while (
          k < n && !isSpace(text.charAt(k)) && text.charAt(k) != '=' && text.charAt(k) != '>'
            && text.charAt(k) != '/'
        ) {
          k++;
        }
        String key = text.substring(j, k).toLowerCase(Locale.ROOT);
        String value = "";
        if (k < n && text.charAt(k) == '=') {
          k++;
          if (k < n && (text.charAt(k) == '"' || text.charAt(k) == '\'')) {
            int close = text.indexOf(text.charAt(k), k + 1);
            close = close < 0 ? n : close;
            value = text.substring(k + 1, close);
            k = Math.min(n, close + 1);
          } else {
            int start = k;
            while (k < n && !isSpace(text.charAt(k)) && text.charAt(k) != '>') {
              k++;
            }
            value = text.substring(start, k);
          }
        }
        attributes.put(key, unescape(value));
        j = k;
      }
      out.add(new Tag(name, attributes));
      i = Math.min(n, j + 1);
    }
    return out;
  }

  private static boolean isSpace(char c) {
    return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f';
  }

  private static String unescape(String value) {
    return value.replace("&quot;", "\"").replace("&#39;", "'").replace("&lt;", "<")
      .replace("&gt;", ">").replace("&nbsp;", " ").replace("&amp;", "&");
  }

  /**
   * Checks the service map graph of a dumped DOM. Each service has its own colour, and the tables
   * use the same colours as the graph. No two edge labels overlap, no label covers a service, and
   * no edge line crosses a service. At least one edge must skip a column, so that the check covers
   * the lane routes. Returns null when the graph passes, or else the first problem.
   */
  static String mapProblem(String dump) {
    List<String> nodeColours = new ArrayList<>();
    Set<String> cellColours = new TreeSet<>();
    List<double[]> boxes = new ArrayList<>();
    List<double[]> plates = new ArrayList<>();
    List<String> paths = new ArrayList<>();
    try {
      for (Tag t : tags(dump)) {
        List<String> classes = classTokens(t);
        if (t.name.equals("g") && classes.contains("map-node")) {
          nodeColours.add(serviceColour(classes));
        } else if (t.name.equals("span") && classes.contains("map-service")) {
          cellColours.add(serviceColour(classes));
        } else if (t.name.equals("rect") && classes.contains("map-node-box")) {
          boxes.add(rectOf(t));
        } else if (t.name.equals("rect") && classes.contains("map-edge-plate")) {
          plates.add(rectOf(t));
        } else if (t.name.equals("path") && classes.contains("map-edge-line")) {
          paths.add(t.attributes.get("d"));
        }
      }
    } catch (RuntimeException e) {
      return "a graph element has no valid geometry: " + e;
    }
    if (boxes.isEmpty() || boxes.size() != nodeColours.size()) {
      return "the graph has " + boxes.size() + " boxes and " + nodeColours.size() + " services";
    }
    Set<String> distinct = new TreeSet<>(nodeColours);
    if (distinct.size() != nodeColours.size()) {
      return "the services share colours: " + nodeColours;
    }
    if (!distinct.equals(cellColours)) {
      return "the tables use " + cellColours + ", but the graph uses " + distinct;
    }
    for (int i = 0; i < plates.size(); i++) {
      for (int j = i + 1; j < plates.size(); j++) {
        if (overlaps(plates.get(i), plates.get(j))) {
          return "edge labels " + i + " and " + j + " overlap";
        }
      }
      for (double[] box : boxes) {
        if (overlaps(plates.get(i), box)) {
          return "edge label " + i + " covers a service";
        }
      }
    }
    boolean skips = false;
    for (String d : paths) {
      List<double[]> points = pathPoints(d);
      if (points == null) {
        return "an edge path has an unknown form: " + d;
      }
      double minX = Double.MAX_VALUE;
      double maxX = -Double.MAX_VALUE;
      for (double[] p : points) {
        minX = Math.min(minX, p[0]);
        maxX = Math.max(maxX, p[0]);
        for (double[] box : boxes) {
          // An end point is on the side of a box, so only the inner part counts.
          if (
            p[0] > box[0] + 1 && p[0] < box[0] + box[2] - 1 && p[1] > box[1] + 1
              && p[1] < box[1] + box[3] - 1
          ) {
            return "the edge " + d + " crosses a service at " + p[0] + "," + p[1];
          }
        }
      }
      for (double[] box : boxes) {
        if (minX < box[0] && box[0] + box[2] < maxX) {
          skips = true;
        }
      }
    }
    return skips ? null : "no edge skips a column";
  }

  private static String serviceColour(List<String> classes) {
    for (String c : classes) {
      if (c.startsWith("svc-")) {
        return c;
      }
    }
    return "";
  }

  /** Returns the x, y, width and height of a rect element. */
  private static double[] rectOf(Tag t) {
    return new double[] { Double.parseDouble(t.attributes.get("x")),
      Double.parseDouble(t.attributes.get("y")), Double.parseDouble(t.attributes.get("width")),
      Double.parseDouble(t.attributes.get("height")) };
  }

  private static boolean overlaps(double[] a, double[] b) {
    return a[0] < b[0] + b[2] && b[0] < a[0] + a[2] && a[1] < b[1] + b[3] && b[1] < a[1] + a[3];
  }

  /**
   * Returns points along an SVG path of absolute move, line and cubic commands. Returns null for
   * any other form.
   */
  private static List<double[]> pathPoints(String d) {
    if (d == null) {
      return null;
    }
    List<double[]> out = new ArrayList<>();
    String[] tokens = d.trim().split("[\\s,]+");
    double x = 0;
    double y = 0;
    try {
      int i = 0;
      while (i < tokens.length) {
        String command = tokens[i++];
        if (command.equals("M")) {
          x = Double.parseDouble(tokens[i++]);
          y = Double.parseDouble(tokens[i++]);
          out.add(new double[] { x, y });
        } else if (command.equals("L") || command.equals("C")) {
          int count = command.equals("L") ? 2 : 6;
          double[] c = new double[count];
          for (int k = 0; k < count; k++) {
            c[k] = Double.parseDouble(tokens[i++]);
          }
          for (int step = 1; step <= 40; step++) {
            double t = step / 40.0;
            double u = 1 - t;
            if (count == 2) {
              out.add(new double[] { x + (c[0] - x) * t, y + (c[1] - y) * t });
            } else {
              out.add(new double[] {
                u * u * u * x + 3 * u * u * t * c[0] + 3 * u * t * t * c[2] + t * t * t * c[4],
                u * u * u * y + 3 * u * u * t * c[1] + 3 * u * t * t * c[3] + t * t * t * c[5] });
            }
          }
          x = c[count - 2];
          y = c[count - 1];
        } else {
          return null;
        }
      }
    } catch (RuntimeException e) {
      return null;
    }
    return out;
  }

  private static String mapNode(String colour, int x) {
    return "<g class=\"map-node " + colour + "\"><rect class=\"map-node-box\" x=\"" + x
      + "\" y=\"0\" width=\"100\" height=\"48\"></rect></g>";
  }

  private static String mapCell(String colour) {
    return "<span class=\"map-service " + colour + "\"><span class=\"swatch\"></span>s</span>";
  }

  private static String mapPath(String d) {
    return "<path class=\"map-edge-line\" d=\"" + d + "\"></path>";
  }

  private static String mapPlate(int x, int y, int w, int h) {
    return "<rect class=\"map-edge-plate\" x=\"" + x + "\" y=\"" + y + "\" width=\"" + w
      + "\" height=\"" + h + "\"></rect>";
  }

  /**
   * Checks the critical parts of the waterfall bars in a dumped DOM. Each critical part follows its
   * bar, starts at the bar start and is shorter than the bar. The bar of a critical part has no
   * full critical outline. At least one critical part must show. Returns null when the page passes.
   * Otherwise it returns the first problem.
   */
  static String criticalPartProblem(String dump) {
    Tag bar = null;
    int parts = 0;
    try {
      for (Tag t : tags(dump)) {
        if (!t.name.equals("rect")) {
          continue;
        }
        List<String> classes = classTokens(t);
        if (classes.contains("trace-bar")) {
          bar = t;
        } else if (classes.contains("trace-crit-part")) {
          if (bar == null) {
            return "a critical part has no bar";
          }
          double[] b = rectOf(bar);
          double[] p = rectOf(t);
          if (classTokens(bar).contains("trace-crit")) {
            return "a partly critical bar has the full outline";
          }
          if (Math.abs(p[0] - b[0]) > 0.05) {
            return "a critical part starts at " + p[0] + ", but its bar starts at " + b[0];
          }
          if (p[2] >= b[2]) {
            return "a critical part is " + p[2] + " wide, but its bar is " + b[2] + " wide";
          }
          parts++;
          bar = null;
        }
      }
    } catch (RuntimeException e) {
      return "a bar has no valid geometry: " + e;
    }
    return parts > 0 ? null : "no bar has a critical part";
  }

  private static String critBar(String classes, int x, int w) {
    return "<rect class=\"" + classes + "\" x=\"" + x + "\" y=\"5\" width=\"" + w
      + "\" height=\"12\"></rect>";
  }

  private static String critPart(int x, int w) {
    return "<rect class=\"trace-crit-part\" x=\"" + x + "\" y=\"5\" width=\"" + w
      + "\" height=\"12\"></rect>";
  }

  /**
   * Checks the long values of the side panel in a dumped DOM. Each long value shows the first
   * {@value #CUT_AT} code points, an ellipsis and a count of all its code points. The cut element
   * is a collapsed button with the full length, and the shared box is not open. A value of at most
   * {@value #CUT_ABOVE} code points shows in full. Returns null when the page passes, or else the
   * first problem.
   */
  static String cutValueProblem(String dump) {
    for (String value : Arrays.asList(LONG_VALUE, SURROGATE_VALUE, SHORT_CUT_VALUE)) {
      String body = "<span class=\"value-cut-text\">" + htmlText(cutHead(value)) + "</span>"
        + "<span class=\"value-cut-more muted\">\u2026 (" + cutCount(value) + " chars)</span>";
      int at = dump.indexOf(body);
      if (at < 0) {
        return "no cut form of the value that starts with " + value.substring(0, 20);
      }
      int start = dump.lastIndexOf('<', at - 1);
      List<Tag> found = start < 0 ? Collections.<Tag> emptyList() : tags(dump.substring(start, at));
      if (found.size() != 1 || !classTokens(found.get(0)).contains("value-cut")) {
        return "the cut text of " + value.substring(0, 20) + " is not in a value-cut element";
      }
      Map<String, String> a = found.get(0).attributes;
      String length = String.valueOf(value.codePointCount(0, value.length()));
      if (
        !"button".equals(a.get("role")) || !"0".equals(a.get("tabindex"))
          || !"false".equals(a.get("aria-expanded")) || !length.equals(a.get("data-full-length"))
          || a.containsKey("aria-describedby")
      ) {
        return "a cut value has the attributes " + a + ", expected a collapsed button of length "
          + length;
      }
    }
    for (String value : Arrays.asList(EDGE_VALUE, MID_VALUE, "GET")) {
      if (!dump.contains(plainValue(value))) {
        return "the value that starts with " + value.substring(0, Math.min(20, value.length()))
          + " does not show in full";
      }
    }
    return null;
  }

  /** Returns the first {@value #CUT_AT} code points of a value. */
  private static String cutHead(String value) {
    return value.substring(0, value.offsetByCodePoints(0, CUT_AT));
  }

  /** Returns the code point count of a value with comma group separators. */
  private static String cutCount(String value) {
    return String.format(Locale.ROOT, "%,d", value.codePointCount(0, value.length()));
  }

  /** Returns the markup of a cut value as the page makes it. */
  private static String cutMarkup(String value, String expanded) {
    return "<span class=\"trace-value mono value-cut\" tabindex=\"0\" role=\"button\" "
      + "aria-expanded=\"" + expanded + "\" data-full-length=\""
      + value.codePointCount(0, value.length()) + "\"><span class=\"value-cut-text\">"
      + htmlText(cutHead(value)) + "</span><span class=\"value-cut-more muted\">\u2026 ("
      + cutCount(value) + " chars)</span></span>";
  }

  /** Returns the markup of a value that shows in full. */
  private static String plainValue(String value) {
    return "<span class=\"trace-value mono\">" + htmlText(value) + "</span>";
  }

  /** Returns text as the DOM serializer writes it in a text node. */
  private static String htmlText(String value) {
    return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
  }

  private static String longCommandLine() {
    StringBuilder sb = new StringBuilder(HOSTILE).append(" java -Xmx4g -cp ");
    for (int i = 0; i < 120; i++) {
      sb.append(i == 0 ? "" : ":").append("/opt/phoenix/lib/phoenix-lib-").append(i).append(".jar");
    }
    return sb.append(" org.apache.phoenix.Main").toString();
  }

  private static String repeat(char c, int count) {
    char[] chars = new char[count];
    Arrays.fill(chars, c);
    return new String(chars);
  }

  private static RawBsonDocument raw(BsonDocument doc) {
    return new RawBsonDocument(doc, new BsonDocumentCodec());
  }

  /** Returns a span of a fixed trace. A parent seed of zero makes a root span. */
  private static SpanRecord span(int trace, int span, int parent, String service, String name,
    int kind, long startNs, long durationNs, String error, BsonDocument attributes,
    BsonDocument resource, BsonDocument events) {
    SpanRecord.Builder b = SpanRecord.newBuilder().setTraceId(ApiFixtures.traceId(trace))
      .setSpanId(ApiFixtures.spanId(span))
      .setParentSpanId(parent == 0 ? null : ApiFixtures.spanId(parent)).setService(service)
      .setName(name).setKind(kind).setStartNs(startNs).setEndNs(startNs + durationNs)
      .setIngestPrincipal("CN=client");
    b.setStatus(error == null ? SpanRecord.STATUS_OK : SpanRecord.STATUS_ERROR, error);
    if (attributes != null) {
      b.setAttributes(raw(attributes));
    }
    if (resource != null) {
      b.setResource(raw(resource));
    }
    if (events != null) {
      b.setEvents(raw(events));
    }
    return b.build();
  }

  /** Returns one span event in the form of the events document. */
  private static BsonDocument event(String name, long timeNs, BsonDocument attributes) {
    return new BsonDocument("name", new BsonString(name)).append("timeNs", new BsonInt64(timeNs))
      .append("attributes", attributes);
  }

  private static BsonDocument resource(String service, String host) {
    BsonDocument doc = new BsonDocument();
    if (service != null) {
      doc.append("service.name", new BsonString(service));
    }
    return doc.append("host.name", new BsonString(host));
  }

  /**
   * Adds the fixed traces. The data has a trace with many value types, clock skew and an error, a
   * trace with an orphan span, a trace without its root, the traces of one session, and more list
   * rows. Several traces go from one service to another and back, so the service map has a cycle.
   */
  private static void addTraces(FakeTraceStore store, long nowNs) {
    long t1 = nowNs - 5 * MINUTE_MS * MS;
    BsonDocument rootAttrs = new BsonDocument().append("phoenix.user", new BsonString("alice"))
      .append("phoenix.tenant.id", new BsonString("tenant-1"))
      .append("phoenix.trace.session.id", new BsonInt64(SESSION_ID))
      .append("http.method", new BsonString("GET")).append("http.status_code", new BsonInt32(500))
      .append("retry.count", new BsonInt64(Long.MAX_VALUE)).append("ratio", new BsonDouble(0.25))
      .append("cached", BsonBoolean.FALSE).append("missing", BsonNull.VALUE)
      .append("payload", new BsonBinary(new byte[] { 0, 1, 2, (byte) 0xff }))
      .append("deadline", new BsonDateTime(1_700_000_000_123L))
      .append("object", new BsonObjectId(new ObjectId("0123456789abcdef01234567")))
      .append("amount", new BsonDecimal128(Decimal128.parse("12.50")))
      .append("tags", new BsonArray(Arrays.asList(new BsonString("a"), new BsonInt64(-1L))))
      .append("nested",
        new BsonDocument("depth", new BsonDocument("leaf", new BsonString(HOSTILE))))
      .append("password", new BsonString("<redacted>"))
      .append("process.command_args", new BsonString(LONG_VALUE))
      .append("emoji.cut", new BsonString(SURROGATE_VALUE))
      .append("emoji.edge", new BsonString(EDGE_VALUE))
      .append("mid.full", new BsonString(MID_VALUE))
      .append("short.cut", new BsonString(SHORT_CUT_VALUE));
    BsonDocument statement = new BsonDocument("db.statement",
      new BsonString("SELECT * FROM T WHERE NAME = '" + HOSTILE + "'")).append("phoenix.user",
        new BsonString("alice"));
    BsonDocument thrown = new BsonDocument("exception.type", new BsonString("java.io.IOException"))
      .append("exception.message", new BsonString("<script>alert(1)</script>"))
      .append("exception.stacktrace", new BsonString("java.io.IOException\n\tat a.b(C.java:1)"));
    BsonDocument exception = new BsonDocument("events",
      new BsonArray(Arrays.asList(event("exception", t1 + 40 * MS, thrown),
        event("retry", t1 + 50 * MS, new BsonDocument()))));
    store.addSpans(
      span(RICH, 1, 0, "app-gateway", "GET /orders", SpanRecord.KIND_SERVER, t1, 120 * MS, null,
        rootAttrs, resource("app-gateway", "gw1"), null),
      span(RICH, 2, 1, "phoenix-client", "executeQuery", SpanRecord.KIND_CLIENT, t1 + 5 * MS,
        105 * MS, null, statement, resource("phoenix-client", "app1"), null),
      // This span starts before its parent, so the layout adjusts it for clock skew.
      span(RICH, 3, 2, "hbase-regionserver", "scan region", SpanRecord.KIND_SERVER, t1 + 2 * MS,
        70 * MS, null, null, resource("hbase-regionserver", "rs1"), null),
      span(RICH, 4, 3, "phoenix-server", "coprocessor " + HOSTILE, SpanRecord.KIND_INTERNAL,
        t1 + 20 * MS, 35 * MS, "region moved: " + HOSTILE, null, resource("phoenix-server", "rs1"),
        exception),
      span(RICH, 5, 4, "hbase-regionserver", "read block", SpanRecord.KIND_INTERNAL, t1 + 25 * MS,
        20 * MS, null, null, resource("hbase-regionserver", "rs2"), null),
      // This span ends after its parent, so only its first part is on the critical path.
      span(RICH, 9, 5, "hbase-regionserver", "scanner open", SpanRecord.KIND_INTERNAL, t1 + 30 * MS,
        30 * MS, null, null, resource("hbase-regionserver", "rs2"), null),
      span(RICH, 6, 2, null, "unnamed work", SpanRecord.KIND_UNSPECIFIED, t1 + 80 * MS, 20 * MS,
        null, null, resource(null, "app1"), null),
      span(RICH, 7, 1, UNICODE_SERVICE, "render \u00fc\u4e2d", SpanRecord.KIND_PRODUCER,
        t1 + 111 * MS, 7 * MS, null, null, resource(UNICODE_SERVICE, "gw1"), null),
      span(RICH, 8, 7, "app-gateway", "notify", SpanRecord.KIND_CONSUMER, t1 + 115 * MS, 0, null,
        null, null, null));
    store.addTrace(ApiFixtures.traceId(RICH), t1, "app-gateway", "GET /orders", 120 * MS, true,
      "alice", "tenant-1", SESSION_ID);

    // The second span names a parent that the store does not have.
    long t2 = nowNs - 7 * MINUTE_MS * MS;
    store.addSpans(
      span(ORPHANS, 1, 0, "app-gateway", "GET /health", SpanRecord.KIND_SERVER, t2, 10 * MS, null,
        null, null, null),
      span(ORPHANS, 2, 99, "phoenix-client", "late query", SpanRecord.KIND_CLIENT, t2 + 3 * MS,
        4 * MS, null, null, null, null));
    store.addTrace(ApiFixtures.traceId(ORPHANS), t2, "app-gateway", "GET /health", 10 * MS, false,
      "bob", null, null);

    // The root of this trace has not arrived, so the row has no root name and no duration.
    long t3 = nowNs - 9 * MINUTE_MS * MS;
    store.addSpans(
      span(NO_ROOT, 1, 98, "phoenix-server", "scan", SpanRecord.KIND_SERVER, t3, 8 * MS, null, null,
        null, null),
      span(NO_ROOT, 2, 1, "hbase-regionserver", "get", SpanRecord.KIND_INTERNAL, t3 + MS, 2 * MS,
        "timeout", null, null, null),
      span(NO_ROOT, 3, 97, "phoenix-server", "flush", SpanRecord.KIND_INTERNAL, t3 + 9 * MS, MS,
        null, null, null, null));
    store.addTrace(ApiFixtures.traceId(NO_ROOT), t3, "phoenix-server", null, null, true, null, null,
      null);

    // More statements of the session, and list rows with other users, tenants and errors.
    String[] users = { "alice", "bob", null, "carol" };
    String[] services = { "phoenix-client", "app-gateway", "phoenix-server", UNICODE_SERVICE };
    for (int seed = 10; seed < 40; seed++) {
      long start = nowNs - (11 + seed) * MINUTE_MS * MS - seed * MS;
      boolean error = seed % 5 == 0;
      boolean session = seed < 16;
      String service = services[seed % services.length];
      String root = seed == 12 ? HOSTILE : (session ? "SELECT " + seed : "UPSERT " + seed);
      long duration = (seed * 37 % 200 + 1) * MS;
      store.addTrace(ApiFixtures.traceId(seed), start, service, root, duration, error,
        session ? "alice" : users[seed % users.length], seed % 3 == 0 ? "tenant-" + seed : null,
        session ? SESSION_ID : null);
      store.addSpans(
        span(seed, 1, 0, service, root, SpanRecord.KIND_CLIENT, start, duration, null, null, null,
          null),
        span(seed, 2, 1, "phoenix-server", "execute", SpanRecord.KIND_SERVER, start + MS,
          duration / 2, error ? "failed" : null, null, null, null),
        span(seed, 3, 2, "hbase-regionserver", "scan", SpanRecord.KIND_SERVER, start + 2 * MS,
          duration / 4, null, null, null, null));
    }
  }

  /** Adds OPS rows for the last half hour, with an empty and a bad histogram. */
  private static void addOps(FakeTraceStore store, long nowMs) {
    long minute = Math.floorDiv(nowMs, MINUTE_MS) * MINUTE_MS;
    String[][] ops = { { "phoenix-server", "execute" }, { "phoenix-server", "scan" },
      { "hbase-regionserver", "get" }, { "app-gateway", "GET /orders" },
      { UNICODE_SERVICE, "render " + HOSTILE }, { "phoenix-client", "executeQuery" } };
    for (int m = 0; m < 30; m++) {
      for (int i = 0; i < ops.length; i++) {
        LatencyHistogram h = new LatencyHistogram();
        h.record((i + 1) * 3 * MS, 50 + m);
        h.record((i + 1) * 40 * MS, 5);
        h.record(Long.MAX_VALUE / 4, 1);
        store.addOps(minute - m * MINUTE_MS, ops[i][0], ops[i][1], 56 + m, m % 4 == 0 ? i : 0,
          h.encode());
      }
    }
    store.addOps(minute, "phoenix-server", "no histogram", 3, 0, null);
    store.addOps(minute, "phoenix-server", "bad histogram", 4, 1, new byte[] { 9, 9, 9 });
  }

  /** Adds counters of several identities, the writer counters and the queue depth. */
  private static void addStats(ServerStats stats) {
    stats.add("CN=rs1.example.com,O=Test", ServerStats.Counter.SPANS_ACCEPTED, 12000);
    stats.add("CN=rs1.example.com,O=Test", ServerStats.Counter.SPANS_TRUNCATED, 3);
    stats.add("CN=rs1.example.com,O=Test", ServerStats.Counter.ROOT_SERVER_KIND, 2);
    stats.add("CN=rs1.example.com,O=Test", ServerStats.Counter.ROOT_SERVER_SERVICE, 1);
    stats.add("token:loader", ServerStats.Counter.SPANS_ACCEPTED, 400);
    stats.add("token:loader", ServerStats.Counter.SPANS_DROPPED, 5);
    stats.add("token:loader", ServerStats.Counter.SPANS_RATE_LIMITED, 7);
    stats.add(HOSTILE, ServerStats.Counter.SPANS_ACCEPTED, 1);
    stats.add(null, ServerStats.Counter.REQUESTS_REJECTED, 4);
    stats.add(null, ServerStats.Counter.SPANS_REJECTED, 9);
    stats.batchWritten(12000, 4_000_000L);
    stats.batchWritten(400, 12_500_000L);
    stats.writerError(10);
    stats.spansTombstoned(3);
    stats.tokenFileReloaded();
    stats.tokenFileReloadFailed();
    stats.redeletesDropped(1);
    stats.redeleteFailed(2);
    stats.setQueueDepthSupplier(() -> 17);
  }

  private static String read(File f) throws IOException {
    return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
  }
}
