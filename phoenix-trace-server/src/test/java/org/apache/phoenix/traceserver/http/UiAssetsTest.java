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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.phoenix.traceserver.TraceServerConfig;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * Checks the static UI assets without a browser. The checks enforce the rules that the content
 * security policy and the safe DOM design need. A small scanner splits each script into names,
 * numbers, strings and punctuation. Thus a rule for code never matches comment or string text, and
 * a rule for strings never matches code. The scanner also checks the module graph: every import
 * resolves to a named export, and every asset is reachable from the page.
 */
public class UiAssetsTest {

  private static final String ASSET_DIR = TraceServerConfig.WEBAPPS_DIR + "/traceserver";
  private static final String ENTRY = "app.js";
  private static final String INDEX = "index.html";
  private static final String DOM_MODULE = "dom.js";
  private static final String API_MODULE = "api.js";
  private static final String HEADER = "Licensed to the Apache Software Foundation (ASF)";
  private static final int HEADER_LINES = 25;
  /** The SVG namespace is the only URL in a script. Only the DOM module holds it. */
  private static final String SVG_NS = "http://www.w3.org/2000/svg";
  private static final List<String> SHELL_IDS =
    Arrays.asList("ui-nav", "ui-user", "ui-banners", "ui-main", "ui-status");
  private static final List<String> APP_MARKERS = Arrays.asList("data-ui-ready", "data-ui-error",
    "data-ui-csp", "error", "unhandledrejection", "securitypolicyviolation");

  private static final Pattern ASSET_NAME = Pattern.compile("[a-z][a-z0-9]*\\.(js|css)");
  private static final Pattern SPECIFIER = Pattern.compile("\\./([a-z][a-z0-9]*\\.js)");

  /** Names that can run text as code, parse markup, open a channel or stop the page. */
  private static final Set<String> BANNED_NAMES =
    set("eval", "Function", "innerHTML", "outerHTML", "insertAdjacentHTML", "srcdoc", "cssText",
      "XMLHttpRequest", "WebSocket", "EventSource", "sendBeacon", "debugger", "alert", "prompt",
      "confirm", "DOMParser", "parseFromString", "createContextualFragment", "Worker",
      "SharedWorker", "importScripts", "execScript", "postMessage", "writeln", "cookie", "with",
      "setHTML", "setHTMLUnsafe", "parseHTMLUnsafe", "execCommand", "adoptedStyleSheets",
      "insertRule", "CSSStyleSheet", "attributeStyleMap", "Image", "Audio", "setInterval");

  /** Properties that set a style, a resource URL or a navigation target. */
  private static final Set<String> BANNED_MEMBERS =
    set("style", "href", "src", "srcset", "write", "writeln", "action", "formAction");

  /** Only the DOM module makes elements, sets attributes and looks up elements by id. */
  private static final Set<String> DOM_ONLY =
    set("createElement", "createElementNS", "createTextNode", "createDocumentFragment",
      "setAttribute", "setAttributeNS", "setAttributeNode", "removeAttribute", "removeAttributeNS",
      "toggleAttribute", "getElementById");

  /** Attribute and property names that a string must not carry outside the DOM module. */
  private static final Set<String> BANNED_STRINGS = set("style", "src", "srcset", "srcdoc",
    "innerhtml", "outerhtml", "csstext", "xlink:href", "href");

  /** Words that start with "on" but do not name an event handler. */
  private static final Set<String> NOT_HANDLERS = set("one", "once", "only", "onto");

  private static final Pattern HANDLER = Pattern.compile("on[a-z]+");

  /**
   * Field names of 64-bit values. The API sends them as decimal or hex strings, because a
   * JavaScript number loses precision above 2^53. Thus a script converts them with the fmt module
   * and never does number arithmetic or number comparison on them. The pattern matches every name
   * that ends in Id, Ns or Nanos on purpose. Thus the rule also covers a 64-bit field that the API
   * adds later, without a change to this list.
   */
  private static final Pattern INT64_FIELD = Pattern.compile("[a-z][A-Za-z0-9]*(Ns|Nanos|Id)");

  /** Operators that make a number of a 64-bit field. */
  private static final Set<String> INT64_OPERATORS =
    set("-", "*", "/", "%", "<", ">", "<=", ">=", "+=", "-=", "*=", "/=", "%=", "++", "--");

  /** Functions that make a number of their first argument. */
  private static final Set<String> TO_NUMBER = set("Number", "parseInt", "parseFloat");

  /** Global objects that hold the functions of TO_NUMBER as members. */
  private static final Set<String> NUMBER_HOLDERS = set("Number", "window", "self", "globalThis");

  /** Global objects that can open a window or a document. */
  private static final Set<String> OPEN_RECEIVERS =
    set("window", "document", "self", "globalThis", "top", "parent");

  /** The view modules. Each one starts its view with the shared view header. */
  private static final List<String> VIEW_MODULES =
    Arrays.asList("traces.js", "trace.js", "search.js", "ops.js", "servicemap.js", "status.js");
  private static final Pattern URL_SCHEME =
    Pattern.compile("(^|[^a-z0-9+.-])(https?|javascript|vbscript|data|file|ftp|wss?|blob):",
      Pattern.CASE_INSENSITIVE);
  private static final Pattern MARKUP = Pattern.compile(
    "<\\s*/?\\s*(script|style|iframe|frame|frameset|img|svg|object|embed|link|meta|base|form|"
      + "input|a|body|html|math|template|textarea|video|audio|source)(\\s|/|>|$)",
    Pattern.CASE_INSENSITIVE);

  /** After these names, a slash starts a regular expression and not a division. */
  private static final Set<String> REGEX_AFTER = set("return", "typeof", "instanceof", "in", "of",
    "new", "delete", "void", "throw", "case", "do", "else", "yield", "await");

  /** Punctuators, longest first. */
  private static final List<String> PUNCTUATORS =
    Arrays.asList(">>>=", "...", "===", "!==", "**=", "<<=", ">>=", ">>>", "&&=", "||=", "??=",
      "=>", "==", "!=", "<=", ">=", "&&", "||", "??", "?.", "++", "--", "+=", "-=", "*=", "/=",
      "%=", "&=", "|=", "^=", "**", "<<", ">>", "{", "}", "(", ")", "[", "]", ";", ",", "<", ">",
      "+", "-", "*", "/", "%", "&", "|", "^", "!", "~", "?", ":", "=", ".");

  /** Syntax that is newer than ECMAScript 2018 or that the policy does not permit. */
  private static final Set<String> BANNED_PUNCTUATORS = set("?.", "??", "??=", "&&=", "||=");

  private static final Pattern CSS_BANNED = Pattern
    .compile("url\\(|@import|expression\\(|behavior\\s*:|-moz-binding|@font-face|image-set\\(|"
      + "javascript:|://", Pattern.CASE_INSENSITIVE);

  /** The blocks of views.css and the class prefixes that their selectors must use. */
  private static final Map<String, List<String>> VIEW_BLOCKS = new LinkedHashMap<>();

  static {
    VIEW_BLOCKS.put("trace", Collections.singletonList(".trace-"));
    VIEW_BLOCKS.put("map", Collections.singletonList(".map-"));
    VIEW_BLOCKS.put("status-ops", Arrays.asList(".status-", ".ops-"));
  }

  /**
   * The allow-lists of the DOM module and their exact members. A change to a list changes the
   * security policy of the page, so it needs a change here too.
   */
  private static final Map<String, Set<String>> DOM_SETS = new LinkedHashMap<>();

  /**
   * Attribute names that no allow-list of the DOM module holds, also after a change of the pins.
   */
  private static final Set<String> DOM_NEVER =
    set("style", "src", "srcset", "srcdoc", "href", "xlink:href", "fill", "stroke", "opacity");

  /** The patterns of the DOM module and their exact sources. */
  private static final Map<String, String> DOM_PATTERNS = new LinkedHashMap<>();

  static {
    DOM_SETS.put("BLOCKED_TAGS",
      set("script", "iframe", "frame", "frameset", "object", "embed", "base", "link", "meta",
        "template", "portal", "image", "use", "foreignobject", "animate", "animatemotion",
        "animatetransform", "set", "audio", "video", "source", "track", "img", "picture", "canvas",
        "applet", "style"));
    DOM_SETS.put("PLAIN_ATTRS",
      set("class", "title", "role", "tabindex", "type", "value", "placeholder", "min", "max",
        "step", "maxlength", "size", "colspan", "rowspan", "scope", "autocomplete", "spellcheck",
        "inputmode", "datetime", "lang", "dir", "x", "y", "x1", "y1", "x2", "y2", "cx", "cy", "r",
        "rx", "ry", "dx", "dy", "width", "height", "d", "points", "viewBox", "transform",
        "text-anchor", "dominant-baseline", "refX", "refY", "markerWidth", "markerHeight",
        "markerUnits", "orient", "preserveAspectRatio", "focusable"));
    DOM_SETS.put("BOOLEAN_ATTRS", set("disabled", "readonly", "checked", "selected", "hidden",
      "open", "required", "multiple", "novalidate"));
    DOM_SETS.put("ID_ATTRS", set("id", "for", "list"));
    DOM_PATTERNS.put("ID_VALUE", "^ui-[a-z0-9-]{1,64}$");
    DOM_PATTERNS.put("MARKER_VALUE", "^url\\(#ui-[a-z0-9-]{1,64}\\)$");
    DOM_PATTERNS.put("ARIA_OR_DATA", "^(aria|data)-[a-z][a-z0-9-]{0,40}$");
    DOM_PATTERNS.put("ROUTE_HREF",
      "^#/(traces|trace/[0-9a-f]{32}|session/-?[0-9]{1,19}|search|ops|map|status)"
        + "(\\?[A-Za-z0-9*._~%&=+-]{0,4096})?$");
    DOM_PATTERNS.put("TAG_NAME", "^[a-zA-Z][a-zA-Z0-9]{0,30}$");
  }

  private static Path dir;
  private static Map<String, String> assets;

  @BeforeClass
  public static void setUpClass() throws IOException, URISyntaxException {
    URL url = UiAssetsTest.class.getClassLoader().getResource(ASSET_DIR);
    assertNotNull("missing " + ASSET_DIR + " on the class path", url);
    assertEquals("the assets must be a directory", "file", url.getProtocol());
    dir = Paths.get(url.toURI());
    assets = new TreeMap<>();
    try (DirectoryStream<Path> files = Files.newDirectoryStream(dir)) {
      for (Path p : files) {
        assertFalse("the asset directory must be flat: " + p, Files.isDirectory(p));
        assets.put(p.getFileName().toString(),
          new String(Files.readAllBytes(p), StandardCharsets.ISO_8859_1));
      }
    }
    assertTrue("missing " + INDEX, assets.containsKey(INDEX));
    assertTrue("missing " + ENTRY, assets.containsKey(ENTRY));
  }

  @Test
  public void testEveryAssetIsAllowed() {
    List<String> problems = new ArrayList<>();
    assertTrue(UiGuardFilter.isAllowedPath("/"));
    assertTrue(UiGuardFilter.isAllowedPath("/" + INDEX));
    for (String name : assets.keySet()) {
      if (!INDEX.equals(name) && !ASSET_NAME.matcher(name).matches()) {
        problems.add(name + ": an asset is index.html or a flat lower case .js or .css file");
      }
      if (!UiGuardFilter.isAllowedPath("/" + name)) {
        problems.add(name + ": the UI guard filter does not serve this name");
      }
    }
    assertNoProblems(problems);
  }

  @Test
  public void testAssetsAreAsciiAndClean() throws IOException {
    List<String> problems = new ArrayList<>();
    for (Map.Entry<String, String> e : assets.entrySet()) {
      checkClean(e.getKey(), e.getValue(), problems);
    }
    checkClean(".jshintrc", jshintrc(), problems);
    assertNoProblems(problems);
  }

  @Test
  public void testJshintConfig() throws IOException {
    String config = jshintrc();
    for (String option : Arrays.asList("\"esversion\": 9", "\"module\": true", "\"browser\": true",
      "\"undef\": true", "\"unused\": true", "\"devel\": false", "\"BigInt\": false")) {
      assertTrue("missing jshint option " + option, config.contains(option));
    }
  }

  @Test
  public void testIndexHtml() {
    List<String> problems = new ArrayList<>();
    checkIndex(assets.get(INDEX), cssAssets(), problems);
    assertNoProblems(problems);
  }

  /** The services table sorts by critical path time and explains both time columns. */
  @Test
  public void testServicesTableExplainsTimes() {
    String trace = assets.get("trace.js");
    assertTrue("missing trace.js", trace != null);
    assertTrue(trace.contains("sortKey: 'criticalNs'"));
    assertTrue(trace.contains("label: 'Critical path time'"));
    assertTrue(trace.contains("label: 'Self time'"));
    assertTrue(trace.contains("Time that no child span covers."));
    assertTrue(
      trace.contains("It includes waiting ") && trace.contains("that the trace does not show."));
    assertTrue(trace.contains("title: SELF_TIME_TIP"));
    assertTrue(trace.contains("title: CRITICAL_TIME_TIP"));
  }

  /** Feeds changed copies of the shell, each with one known problem, to the page check. */
  @Test
  public void testIndexCheckFindsProblems() {
    String html = assets.get(INDEX);
    String script = "<script type=\"module\" src=\"" + ENTRY + "\"></script>";
    String main = "<main id=\"ui-main\" class=\"app-main\">";
    List<String[]> changes = Arrays.asList(
      new String[] {
        script, "<script type=\"module\" src=\"" + ENTRY + "\">f();</script>", "no inline code" },
      new String[] { script, script + script, "needs exactly one" },
      new String[] { main, "<main id=\"ui-main\" onclick=\"f()\" class=\"app-main\">",
        "banned attribute onclick" },
      new String[] { main, "<main id=\"ui-main\" style=\"color: red\" class=\"app-main\">",
        "banned attribute style" },
      new String[] { script, script + "<link rel=\"stylesheet\" href=\"https://a.example/a.css\">",
        "external URL" },
      new String[] { "id=\"ui-status\"", "id=\"ui-other\"", "no region ui-status" },
      new String[] { "<link rel=\"stylesheet\" href=\"views.css\">", "",
        "does not load views.css" },
      new String[] { main, main + "<iframe></iframe>", "no <iframe> element" },
      new String[] { script, script + "<meta http-equiv=\"refresh\" content=\"0\">",
        "banned attribute http-equiv" },
      new String[] { "class=\"app-main\"", "class=app-main", "need double quotes" },
      new String[] { "id=\"ui-main\"", "id=\"main\"", "the ui- prefix" });
    for (String[] change : changes) {
      String changed = html.replace(change[0], change[1]);
      assertFalse("the shell no longer holds " + change[0], changed.equals(html));
      List<String> found = new ArrayList<>();
      checkIndex(changed, cssAssets(), found);
      assertTrue("the page check missed '" + change[2] + "': " + found,
        String.join("\n", found).contains(change[2]));
    }
    List<String> problems = new ArrayList<>();
    checkIndex(html.replace(main, main + "<!-- see https://a.example/ -->"), cssAssets(), problems);
    assertNoProblems(problems);
  }

  /** Feeds files with one known fault each to the file check. */
  @Test
  public void testCleanCheckFindsProblems() {
    String header = "/*\n * " + HEADER + "\n */\n";
    List<String> problems = new ArrayList<>();
    checkClean("sample.js", header + "x = 1;\n", problems);
    assertNoProblems(problems);
    List<String[]> faults =
      Arrays.asList(new String[] { header + "x = 1; \n", "trailing white space" },
        new String[] { header + "\tx = 1;\n", "tab character" },
        new String[] { header + "x = 1;\r\n", "carriage return" },
        new String[] { header + "x = '\u00e9';\n", "not printable ASCII" },
        new String[] { header + "x = 1;", "does not end with a new line" },
        new String[] { "x = 1;\n", "no Apache license header" });
    for (String[] fault : faults) {
      List<String> found = new ArrayList<>();
      checkClean("sample.js", fault[0], found);
      assertTrue("the file check missed '" + fault[1] + "': " + found,
        String.join("\n", found).contains(fault[1]));
    }
  }

  @Test
  public void testScriptsAreSafe() {
    List<String> problems = new ArrayList<>();
    for (String name : jsAssets()) {
      checkScript(name, lex(name, assets.get(name), problems), problems);
    }
    assertNoProblems(problems);
  }

  @Test
  public void testModuleGraph() {
    List<String> problems = new ArrayList<>();
    Map<String, String> sources = new TreeMap<>();
    for (String name : jsAssets()) {
      sources.put(name, assets.get(name));
    }
    checkGraph(sources, problems);
    assertNoProblems(problems);
  }

  /** Feeds small module graphs with one known problem each to the graph check. */
  @Test
  public void testGraphCheckFindsProblems() {
    String b = "export function a() { return 1; }";
    List<String> problems = new ArrayList<>();
    checkGraph(graph("import { a } from './b.js'; a();", b), problems);
    assertNoProblems(problems);
    assertGraphProblem("import cycle",
      graph("import { a } from './b.js'; export function c() { return a(); }",
        "import { c } from './app.js'; export function a() { return c(); }"));
    assertGraphProblem("does not export z", graph("import { z } from './b.js'; z();", b));
    assertGraphProblem("no module ./c.js",
      graph("import { a } from './b.js'; import { e } from './c.js'; a(e);", b));
    Map<String, String> unreachable = graph("import { a } from './b.js'; a();", b);
    unreachable.put("d.js", "export const D = 1;");
    assertGraphProblem("d.js: no import path", unreachable);
    assertGraphProblem("imported twice",
      graph("import { a } from './b.js'; import { a } from './b.js'; a();", b));
    assertGraphProblem("exported twice",
      graph("import { a } from './b.js'; a();", b + " export const a = 2;"));
    assertGraphProblem("a specifier has the form", graph("import { a } from 'b.js'; a();", b));
  }

  /** Returns a graph of an entry module and a module b.js. */
  private static Map<String, String> graph(String entry, String b) {
    Map<String, String> sources = new TreeMap<>();
    sources.put(ENTRY, entry);
    sources.put("b.js", b);
    return sources;
  }

  private static void assertGraphProblem(String expected, Map<String, String> sources) {
    List<String> found = new ArrayList<>();
    checkGraph(sources, found);
    assertTrue("the graph check missed '" + expected + "' in " + sources + ": " + found,
      String.join("\n", found).contains(expected));
  }

  /**
   * Checks the module graph of the scripts: every import resolves to a named export, every module
   * is reachable from the entry module, and the graph has no cycle.
   */
  static void checkGraph(Map<String, String> sources, List<String> problems) {
    Map<String, Module> modules = new TreeMap<>();
    for (Map.Entry<String, String> e : sources.entrySet()) {
      modules.put(e.getKey(),
        parseModule(e.getKey(), lex(e.getKey(), e.getValue(), problems), problems));
    }
    for (Module m : modules.values()) {
      for (Import imp : m.imports) {
        Matcher spec = SPECIFIER.matcher(imp.spec);
        if (!spec.matches()) {
          problems
            .add(m.file + ":" + imp.line + ": a specifier has the form ./name.js: " + imp.spec);
          continue;
        }
        Module target = modules.get(spec.group(1));
        if (target == null) {
          problems.add(m.file + ":" + imp.line + ": no module " + imp.spec);
        } else if (!target.exports.contains(imp.name)) {
          problems.add(m.file + ":" + imp.line + ": " + imp.spec + " does not export " + imp.name);
        }
      }
    }
    Set<String> reached = new HashSet<>();
    Deque<String> todo = new ArrayDeque<>(Collections.singleton(ENTRY));
    while (!todo.isEmpty()) {
      String name = todo.pop();
      Module m = modules.get(name);
      if (m != null && reached.add(name)) {
        todo.addAll(m.deps());
      }
    }
    for (String name : modules.keySet()) {
      if (!reached.contains(name)) {
        problems.add(name + ": no import path from " + ENTRY + " reaches this module");
      }
    }
    checkCycles(modules, problems);
  }

  @Test
  public void testViewsUseTheHeader() {
    List<String> problems = new ArrayList<>();
    for (String name : VIEW_MODULES) {
      String text = assets.get(name);
      if (text == null) {
        problems.add(name + ": the view module is missing");
        continue;
      }
      boolean header = false;
      for (Import imp : parseModule(name, lex(name, text, problems), problems).imports) {
        header |= imp.name.equals("viewHeader") && imp.spec.equals("./widgets.js");
      }
      if (!header) {
        problems.add(name + ": a view starts with viewHeader from ./widgets.js");
      }
    }
    assertNoProblems(problems);
  }

  @Test
  public void testCssIsLocal() {
    List<String> problems = new ArrayList<>();
    for (String name : cssAssets()) {
      checkCss(name, assets.get(name), problems);
    }
    assertNoProblems(problems);
  }

  /** Feeds one style sheet for each banned construct, and good sheets, to the style check. */
  @Test
  public void testCssCheckFindsBans() {
    List<String> bad = Arrays.asList("a { background: url(x); }", "@import 'a.css';",
      "a { width: expression(1); }", "a { behavior: url(a.htc); }", "a { behavior : x; }",
      "a { -moz-binding: x; }", "@font-face { font-family: a; }",
      "a { background: image-set('a.png' 1x); }", "a { cursor: javascript:x; }",
      "a { content: 'http://example.org'; }", "a { color: red; ", "a { color: red; } }");
    for (String sample : bad) {
      List<String> found = new ArrayList<>();
      checkCss("sample.css", sample, found);
      assertFalse("the style check missed a ban in: " + sample, found.isEmpty());
    }
    for (String sample : Arrays.asList("/* url(x) */ a { color: red; }",
      "@media (max-width: 40em) { a { display: none; } }", "a::after { content: \" / \"; }")) {
      List<String> found = new ArrayList<>();
      checkCss("sample.css", sample, found);
      assertEquals("the style check rejects a good sheet: " + sample,
        Collections.<String> emptyList(), found);
    }
  }

  /** Checks that a style sheet loads and runs nothing external and that its braces balance. */
  static void checkCss(String name, String raw, List<String> problems) {
    String css = stripCssComments(raw);
    Matcher m = CSS_BANNED.matcher(css);
    while (m.find()) {
      problems.add(name + ": the style sheet loads or runs external content: " + m.group());
    }
    int depth = 0;
    for (int i = 0; i < css.length() && depth >= 0; i++) {
      depth += css.charAt(i) == '{' ? 1 : (css.charAt(i) == '}' ? -1 : 0);
    }
    if (depth != 0) {
      problems.add(name + ": the braces do not balance");
    }
  }

  @Test
  public void testDomPolicy() {
    List<String> problems = new ArrayList<>();
    String src = assets.get(DOM_MODULE);
    checkDomPolicy(lex(DOM_MODULE, src, problems), problems);
    assertNoProblems(problems);
  }

  /**
   * Feeds changed copies of the DOM module to the policy check. Each copy makes the policy weaker
   * or makes a list that the check cannot read.
   */
  @Test
  public void testDomPolicyCheckFindsChanges() {
    String src = assets.get(DOM_MODULE);
    List<String[]> changes =
      Arrays.asList(new String[] { "'class', 'title',", "'class', 'style', 'title'," },
        new String[] { "'script', 'iframe',", "'iframe'," },
        new String[] { "'applet', 'style'", "'applet'" },
        new String[] { "'novalidate'", "'novalidate', 'inert'" },
        new String[] { "'focusable'", "'focusable', 'onload'" },
        new String[] { "['id', 'for', 'list']", "['id', 'for', 'list', 'href']" },
        new String[] { "{0,4096})?$')", "{0,4096})?')" },
        new String[] { "'^ui-[a-z0-9-]{1,64}$'", "'^ui-[a-z0-9_-]{1,64}$'" },
        new String[] { "new RegExp('^[a-zA-Z]", "new RegExp(lead + '^[a-zA-Z]" },
        new String[] { "const ARIA_OR_DATA", "const ARIA_OR_DATA_OLD" },
        new String[] { "const BOOLEAN_ATTRS",
          "const EXTRA_ATTRS = new Set(['style']);\nconst BOOLEAN_ATTRS" },
        new String[] { "export function setAttr(el, name, value) {",
          "export function setAttr(el, name, value) {\n  if (name === 'style') {\n"
            + "    el.setAttribute(name, value);\n    return;\n  }" });
    for (String[] change : changes) {
      String changed = src.replace(change[0], change[1]);
      assertFalse("the DOM module no longer holds " + change[0], changed.equals(src));
      List<String> found = new ArrayList<>();
      checkDomPolicy(lex(DOM_MODULE, changed, new ArrayList<String>()), found);
      assertFalse("the policy check missed the change of " + change[0] + " to " + change[1],
        found.isEmpty());
    }
  }

  /**
   * Checks the allow-lists and the patterns of the DOM module against the pinned values. Each one
   * is a constant of string literals, so the check reads it from the tokens. A new list needs a pin
   * too. Outside the blocked tags, no string of the module names a banned attribute or an event
   * handler. The link attribute is the only exception, because the route pattern guards it.
   */
  static void checkDomPolicy(List<Token> t, List<String> problems) {
    Map<String, Set<String>> sets = new HashMap<>();
    Map<String, String> patterns = new HashMap<>();
    int blockedFrom = -1;
    int blockedTo = -1;
    for (int i = 0; i + 5 < t.size(); i++) {
      if (
        !t.get(i).is("const") || t.get(i + 1).kind != Kind.NAME || !at(t, i + 2, "=")
          || !at(t, i + 3, "new")
      ) {
        continue;
      }
      String name = t.get(i + 1).text;
      if (at(t, i + 4, "Set") && !DOM_SETS.containsKey(name)) {
        problems.add(DOM_MODULE + ": " + name + " is a list with no pin");
        continue;
      }
      boolean isSet = at(t, i + 4, "Set") && DOM_SETS.containsKey(name);
      boolean isPattern = at(t, i + 4, "RegExp") && DOM_PATTERNS.containsKey(name);
      if (!isSet && !isPattern) {
        continue;
      }
      if (!at(t, i + 5, "(") || isSet && !at(t, i + 6, "[")) {
        problems.add(DOM_MODULE + ": " + name + " is not made of string literals");
        continue;
      }
      List<String> parts = new ArrayList<>();
      String sep = isSet ? "," : "+";
      int j = isSet ? i + 7 : i + 6;
      String close = isSet ? "]" : ")";
      boolean literal = true;
      while (j < t.size() && !at(t, j, close)) {
        Token part = t.get(j);
        if (part.kind == Kind.STRING) {
          parts.add(part.text);
        } else if (!part.is(sep)) {
          literal = false;
          break;
        }
        j++;
      }
      if (!literal || j >= t.size()) {
        problems.add(DOM_MODULE + ": " + name + " is not made of string literals");
      } else if (isSet) {
        if (name.equals("BLOCKED_TAGS")) {
          blockedFrom = i + 7;
          blockedTo = j;
        }
        sets.put(name, new HashSet<>(parts));
        for (String part : parts) {
          boolean handler = HANDLER.matcher(part.toLowerCase(Locale.ROOT)).matches();
          if (!name.equals("BLOCKED_TAGS") && (DOM_NEVER.contains(part) || handler)) {
            problems.add(DOM_MODULE + ": " + name + " permits the attribute " + part);
          }
        }
      } else {
        patterns.put(name, String.join("", parts));
      }
    }
    for (int i = 0; i < t.size(); i++) {
      Token tok = t.get(i);
      if (tok.kind != Kind.STRING || i >= blockedFrom && i < blockedTo) {
        continue;
      }
      String lower = tok.text.toLowerCase(Locale.ROOT);
      boolean handler = HANDLER.matcher(lower).matches() && !NOT_HANDLERS.contains(lower);
      if (handler || DOM_NEVER.contains(tok.text) && !tok.text.equals("href")) {
        problems.add(DOM_MODULE + ":" + tok.line + ": a string names the attribute " + tok.text);
      }
    }
    for (Map.Entry<String, Set<String>> e : DOM_SETS.entrySet()) {
      Set<String> found = sets.get(e.getKey());
      if (found == null) {
        problems.add(DOM_MODULE + ": no allow-list " + e.getKey());
      } else if (!found.equals(e.getValue())) {
        problems.add(DOM_MODULE + ": " + e.getKey() + " is " + new TreeSet<>(found)
          + " and not the pinned " + new TreeSet<>(e.getValue()));
      }
    }
    for (Map.Entry<String, String> e : DOM_PATTERNS.entrySet()) {
      String found = patterns.get(e.getKey());
      if (found == null) {
        problems.add(DOM_MODULE + ": no pattern " + e.getKey());
      } else if (!found.equals(e.getValue())) {
        problems.add(
          DOM_MODULE + ": " + e.getKey() + " is " + found + " and not the pinned " + e.getValue());
      }
    }
  }

  @Test
  public void testViewsCssBlocks() {
    List<String> problems = new ArrayList<>();
    checkViewBlocks(assets.get("views.css"), problems);
    assertNoProblems(problems);
  }

  @Test
  public void testAppMarkers() {
    List<String> problems = new ArrayList<>();
    Set<String> strings = new HashSet<>();
    for (Token t : lex(ENTRY, assets.get(ENTRY), problems)) {
      if (t.kind == Kind.STRING) {
        strings.add(t.text);
      }
    }
    for (String s : APP_MARKERS) {
      if (!strings.contains(s)) {
        problems.add(ENTRY + ": the shell does not write or listen for " + s);
      }
    }
    for (String id : SHELL_IDS) {
      if (!strings.contains(id)) {
        problems.add(ENTRY + ": the shell does not use the region " + id);
      }
    }
    assertNoProblems(problems);
  }

  /**
   * Feeds known bad and good fragments to the scanner and to the block check of views.css. If a
   * check misses a ban, the asset tests pass without it. Thus each ban has a sample here. The page
   * check, the style check, the graph check and the file check have samples of their own.
   */
  @Test
  public void testScannerFindsBans() {
    List<String> bad = Arrays.asList("el.innerHTML = x;", "eval('1');", "new Function('a');",
      "setTimeout('f()', 1);", "el.onclick = f;", "el.style.color = c;", "a.href = b;",
      "img.src = b;", "x = `t`;", "x = /ab/.test(y);", "return /a/;", "x = a?.b;", "x = a ?? b;",
      "x = 1n;", "x = 1_000;", "a ||= b;", "try { f(); } catch { g(); }", "location.href = u;",
      "location.assign(u);", "location = u;", "window.open(u);", "open(u);", "document.write(s);",
      "import('./x.js');", "new Worker(u);", "new DOMParser();", "r.createContextualFragment(s);",
      "x = 'https://example.org/';", "x = 'javascript:f()';", "x = '//example.org';",
      "x = '<script>';", "setAttr(el, 'onclick', f);", "x = 'on\\x63lick';",
      "setAttr(el, 'style', s);", "x = 'src';", "x = 'href';", "fetch('api/me');",
      "document.createElement('div');", "el.setAttribute('a', b);", "f((x);", "f(x));",
      "class A { #p = 1; }", "x = new XMLHttpRequest();", "debugger;",
      "import * as a from './a.js';", "import a from './a.js'; a();", "export default 1;",
      "export { a };", "import { a } from './a.js';", "import './a.js';", "x = 'a",
      "el.setHTML(s);", "el.setHTMLUnsafe(s);", "Document.parseHTMLUnsafe(s);",
      "document.execCommand('x');", "document.adoptedStyleSheets = [];", "s.insertRule(r);",
      "new CSSStyleSheet();", "el.attributeStyleMap.set(a, b);", "new Image();", "new Audio(u);",
      "setInterval(f, 1000);", "document.open();", "self.open(u);", "x = Number(s.startNs);",
      "x = a.durationNs - b;", "x = +t.sessionId;", "x = a.startNs < b.startNs;",
      "x = parseInt(t.traceId, 16);", "x = Math.floor(s.selfNs / 2);", "x = Math.max(a.b.endNs);",
      "x = b - a.startNs;", "total += s.durationNs;", "s.offsetNs++;", "x = parseFloat(a.skewNs);",
      "if (a.startNs >= b) { f(); }", "return +a.spanId;", "window.location = u;",
      "document.location.assign(u);", "window.location.replace(u);", "self.location.assign(u);",
      "document.location.replace(u);", "window.location.href = u;", "top.open(u);",
      "parent.open(u);", "x = Number.parseInt(s.startNs);", "x = Number.parseFloat(a.skewNs);",
      "x = window.parseInt(t.traceId, 16);", "x = Math.max(0, s.startNs);",
      "x = Math.min(a, b, s.durationNs);", "location.host = h;", "window.location.search = q;",
      "x = self.parseInt(s.startNs);", "x = window.Number.parseInt(s.startNs);",
      "x = Math.floor(s.startNs + 0.5);");
    for (String sample : bad) {
      assertFalse("the scanner missed a ban in: " + sample, scan(sample).isEmpty());
    }
    List<String> good = Arrays.asList("const a = b / c / d;", "x = (a + b) / 2;", "x = a[1] / 2;",
      "const r = new RegExp('^a/b$');", "x = '<redacted>';", "x = 'metadata: 1';",
      "el.hidden = true;", "location.hash = h;", "location.reload();", "x = a?.5:1;", "x = a ** 2;",
      "x = 1e-3;", "x = 0x1f;", "dialog.showModal();", "import { a, b as c } from './a.js'; a(c);",
      "export function f() { return 1; }", "export const A = 1;",
      "export async function g() { await f(); }", "export class E extends Error {}",
      "try { f(); } catch (e) { g(e); }", "x = { onSort: f }; o.onSort(k);", "x = 'once';",
      "// eval('1') in a comment", "/* el.innerHTML */ x = 1;", "x = 'id ' + t.traceId;",
      "x = toBig(a.startNs) - toBig(b.startNs);", "x = s.left * w;", "x = a.startNs === b.startNs;",
      "f(-1, s.offsetNs);", "x = fmtDuration(s.durationNs);", "x = a.startNs + ' ns';",
      "x = (a.startNs);", "x = f(a)[0].startNs;", "x = BigInt(s.startNs) + x;",
      "x = o.Number(a.startNs);", "x = a.spanIds.length - 1;", "doc.open = 1;",
      "window.location.hash = h;", "x = g(Math.max(a, b), s.startNs);", "x = [0, s.startNs];",
      "x = o.Number.parseInt(s.startNs);", "x = Math.max(w, s.traceId.length);",
      "x = Math.max(0, s.startNs ? 1 : 0);", "x = Math.min(w, a.spanId === b ? 1 : 2);",
      "x = Math.max(s.traceId.length, w);", "x = o.window.Number.parseInt(s.startNs);");
    for (String sample : good) {
      assertEquals("the scanner rejects a good fragment: " + sample,
        Collections.<String> emptyList(), scan(sample));
    }
    List<String> problems = new ArrayList<>();
    checkScript(DOM_MODULE, lex(DOM_MODULE, "const n = '" + SVG_NS + "'; x = 'href';", problems),
      problems);
    assertNoProblems(problems);
    checkScript(API_MODULE, lex(API_MODULE, "fetch(u);", problems), problems);
    assertNoProblems(problems);
    String blocks = "/* trace */\n.trace-a, .trace-b rect { fill: none; }\n"
      + "@media (max-width: 40em) { .trace-a { display: none; } }\n/* end trace */\n"
      + "/* map */\n@keyframes map-pulse { from { opacity: 0; } }\n/* end map */\n"
      + "/* status-ops */\n.ops-x { color: red; }\n.status-y { color: red; }\n"
      + "/* end status-ops */\n";
    checkViewBlocks(blocks, problems);
    assertNoProblems(problems);
    for (String broken : Arrays.asList(blocks.replace(".trace-b", ".other"),
      blocks.replace("map-pulse", "pulse"), blocks.replace("/* end map */", ""),
      blocks + ".ops-z { color: red; }\n", blocks.replace("{ opacity: 0; }", "{"))) {
      List<String> found = new ArrayList<>();
      checkViewBlocks(broken, found);
      assertFalse("the block check missed a problem in:\n" + broken, found.isEmpty());
    }
  }

  private static List<String> scan(String sample) {
    List<String> problems = new ArrayList<>();
    List<Token> tokens = lex("sample.js", sample, problems);
    checkScript("sample.js", tokens, problems);
    parseModule("sample.js", tokens, problems);
    return problems;
  }

  private static void assertNoProblems(List<String> problems) {
    assertTrue(problems.size() + " problems:\n  " + String.join("\n  ", problems),
      problems.isEmpty());
  }

  @SafeVarargs
  private static <T> Set<T> set(T... values) {
    return Collections.unmodifiableSet(new HashSet<>(Arrays.asList(values)));
  }

  private static List<String> jsAssets() {
    List<String> out = new ArrayList<>();
    for (String name : assets.keySet()) {
      if (name.endsWith(".js")) {
        out.add(name);
      }
    }
    return out;
  }

  private static List<String> cssAssets() {
    List<String> out = new ArrayList<>();
    for (String name : assets.keySet()) {
      if (name.endsWith(".css")) {
        out.add(name);
      }
    }
    return out;
  }

  private static String jshintrc() throws IOException {
    Path p = Paths.get(System.getProperty("basedir", "."), ".jshintrc");
    assertTrue("missing " + p, Files.isRegularFile(p));
    return new String(Files.readAllBytes(p), StandardCharsets.ISO_8859_1);
  }

  /** Checks the bytes and the lines of one file, and the license header near its top. */
  private static void checkClean(String name, String text, List<String> problems) {
    int line = 1;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c == '\n') {
        if (i > 0 && text.charAt(i - 1) == ' ') {
          problems.add(name + ":" + line + ": trailing white space");
        }
        line++;
      } else if (c == '\t') {
        problems.add(name + ":" + line + ": tab character");
      } else if (c == '\r') {
        problems.add(name + ":" + line + ": carriage return");
      } else if (c < 0x20 || c > 0x7e) {
        problems.add(name + ":" + line + ": character that is not printable ASCII");
      }
    }
    if (text.isEmpty() || text.charAt(text.length() - 1) != '\n') {
      problems.add(name + ": the file does not end with a new line");
    }
    String[] lines = text.split("\n", HEADER_LINES + 1);
    boolean found = false;
    for (int i = 0; i < Math.min(lines.length, HEADER_LINES); i++) {
      found |= lines[i].contains(HEADER);
    }
    if (!found) {
      problems.add(name + ": no Apache license header in the first " + HEADER_LINES + " lines");
    }
  }

  // ---- The script scanner ----

  enum Kind {
    NAME,
    NUMBER,
    STRING,
    PUNCT
  }

  /** One token of a script. A string token holds its decoded value. */
  static final class Token {
    final Kind kind;
    final String text;
    final int line;

    Token(Kind kind, String text, int line) {
      this.kind = kind;
      this.text = text;
      this.line = line;
    }

    boolean is(String s) {
      return kind != Kind.STRING && text.equals(s);
    }
  }

  /** Splits a script into tokens. It reports syntax that the asset rules do not permit. */
  static List<Token> lex(String file, String src, List<String> problems) {
    return new Lexer(file, src, problems).run();
  }

  private static final class Lexer {
    private final String file;
    private final String src;
    private final List<String> problems;
    private final List<Token> tokens = new ArrayList<>();
    private int pos;
    private int line = 1;

    Lexer(String file, String src, List<String> problems) {
      this.file = file;
      this.src = src;
      this.problems = problems;
    }

    private void problem(int at, String message) {
      problems.add(file + ":" + at + ": " + message);
    }

    private char peek(int ahead) {
      int i = pos + ahead;
      return i < src.length() ? src.charAt(i) : '\0';
    }

    List<Token> run() {
      while (pos < src.length()) {
        char c = src.charAt(pos);
        if (c == '\n') {
          line++;
          pos++;
        } else if (c == ' ' || c == '\t' || c == '\r') {
          pos++;
        } else if (c == '/' && peek(1) == '/') {
          while (pos < src.length() && src.charAt(pos) != '\n') {
            pos++;
          }
        } else if (c == '/' && peek(1) == '*') {
          int end = src.indexOf("*/", pos + 2);
          if (end < 0) {
            problem(line, "comment without an end");
            break;
          }
          for (int i = pos; i < end; i++) {
            line += src.charAt(i) == '\n' ? 1 : 0;
          }
          pos = end + 2;
        } else if (c == '\'' || c == '"') {
          string(c);
        } else if (c == '`') {
          problem(line, "template literal; use string concatenation");
          int end = src.indexOf('`', pos + 1);
          pos = end < 0 ? src.length() : end + 1;
          tokens.add(new Token(Kind.STRING, "", line));
        } else if (c == '/' && regexAllowed()) {
          regex();
        } else if (isDigit(c) || (c == '.' && isDigit(peek(1)))) {
          number();
        } else if (Character.isLetter(c) || c == '_' || c == '$') {
          int start = pos;
          while (pos < src.length() && isNamePart(src.charAt(pos))) {
            pos++;
          }
          tokens.add(new Token(Kind.NAME, src.substring(start, pos), line));
        } else if (c == '#') {
          problem(line, "private class member; it is newer than ECMAScript 2018");
          pos++;
        } else {
          punct(c);
        }
      }
      checkBrackets();
      return tokens;
    }

    private static boolean isDigit(char c) {
      return c >= '0' && c <= '9';
    }

    private static boolean isNamePart(char c) {
      return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    /** A slash starts a regular expression after an operator or after some keywords. */
    private boolean regexAllowed() {
      if (tokens.isEmpty()) {
        return true;
      }
      Token prev = tokens.get(tokens.size() - 1);
      if (prev.kind == Kind.PUNCT) {
        return !prev.text.equals(")") && !prev.text.equals("]");
      }
      return prev.kind == Kind.NAME && REGEX_AFTER.contains(prev.text);
    }

    private void regex() {
      problem(line, "regular expression literal; use new RegExp with a string");
      pos++;
      boolean inClass = false;
      while (pos < src.length() && src.charAt(pos) != '\n') {
        char c = src.charAt(pos);
        if (c == '\\') {
          pos += 2;
          continue;
        }
        pos++;
        if (c == '[') {
          inClass = true;
        } else if (c == ']') {
          inClass = false;
        } else if (c == '/' && !inClass) {
          break;
        }
      }
      while (pos < src.length() && Character.isLetter(src.charAt(pos))) {
        pos++;
      }
      tokens.add(new Token(Kind.STRING, "", line));
    }

    private void number() {
      int start = pos;
      boolean radix = src.charAt(pos) == '0' && "xXoObB".indexOf(peek(1)) >= 0;
      pos++;
      while (pos < src.length()) {
        char c = src.charAt(pos);
        char prev = src.charAt(pos - 1);
        if (isNamePart(c) || c == '.') {
          pos++;
        } else if ((c == '+' || c == '-') && !radix && (prev == 'e' || prev == 'E')) {
          pos++;
        } else {
          break;
        }
      }
      String text = src.substring(start, pos);
      if (text.indexOf('_') >= 0) {
        problem(line, "numeric separator; it is newer than ECMAScript 2018");
      }
      if (text.endsWith("n")) {
        problem(line, "BigInt literal; use BigInt with a string");
      }
      tokens.add(new Token(Kind.NUMBER, text, line));
    }

    private void string(char quote) {
      int start = line;
      StringBuilder sb = new StringBuilder();
      pos++;
      while (true) {
        if (pos >= src.length() || src.charAt(pos) == '\n') {
          problem(start, "string without an end");
          return;
        }
        char c = src.charAt(pos);
        if (c == quote) {
          pos++;
          break;
        }
        if (c != '\\') {
          sb.append(c);
          pos++;
          continue;
        }
        char e = peek(1);
        pos += 2;
        switch (e) {
          case 'n':
            sb.append('\n');
            break;
          case 't':
            sb.append('\t');
            break;
          case 'r':
            sb.append('\r');
            break;
          case 'b':
            sb.append('\b');
            break;
          case 'f':
            sb.append('\f');
            break;
          case 'v':
            sb.append((char) 0x0b);
            break;
          case '0':
            sb.append((char) 0);
            break;
          case '\n':
            line++;
            break;
          case 'x':
            sb.append(hex(2));
            break;
          case 'u':
            if (peek(0) == '{') {
              int end = src.indexOf('}', pos);
              int len = end < 0 ? -1 : end - pos - 1;
              pos++;
              sb.append(len > 0 && len <= 6 ? hex(len) : '?');
              pos = end < 0 ? pos : end + 1;
            } else {
              sb.append(hex(4));
            }
            break;
          default:
            sb.append(e);
        }
      }
      tokens.add(new Token(Kind.STRING, sb.toString(), start));
    }

    private char hex(int digits) {
      if (pos + digits > src.length()) {
        problem(line, "bad escape in a string");
        return '?';
      }
      try {
        char c = (char) Integer.parseInt(src.substring(pos, pos + digits), 16);
        pos += digits;
        return c;
      } catch (NumberFormatException e) {
        problem(line, "bad escape in a string");
        return '?';
      }
    }

    private void punct(char c) {
      for (String p : PUNCTUATORS) {
        if (src.startsWith(p, pos)) {
          // In "a?.5:b" the question mark is a conditional and ".5" is a number.
          if (p.equals("?.") && isDigit(peek(2))) {
            continue;
          }
          if (BANNED_PUNCTUATORS.contains(p)) {
            problem(line, "operator " + p + "; it is newer than ECMAScript 2018");
          }
          tokens.add(new Token(Kind.PUNCT, p, line));
          pos += p.length();
          return;
        }
      }
      problem(line, "character not permitted in a script: " + (c < 0x7f ? "" + c : "?"));
      pos++;
    }

    private void checkBrackets() {
      Deque<Token> open = new ArrayDeque<>();
      for (Token t : tokens) {
        if (t.is("(") || t.is("[") || t.is("{")) {
          open.push(t);
        } else if (t.is(")") || t.is("]") || t.is("}")) {
          String want = t.is(")") ? "(" : (t.is("]") ? "[" : "{");
          if (open.isEmpty() || !open.pop().text.equals(want)) {
            problem(t.line, "bracket " + t.text + " does not match");
            return;
          }
        }
      }
      if (!open.isEmpty()) {
        problem(open.peek().line, "bracket " + open.peek().text + " is not closed");
      }
    }
  }

  private static boolean at(List<Token> t, int i, String s) {
    return i >= 0 && i < t.size() && t.get(i).is(s);
  }

  /** Checks the names, the members and the strings of one script against the bans. */
  static void checkScript(String file, List<Token> t, List<String> problems) {
    boolean dom = DOM_MODULE.equals(file);
    for (int i = 0; i < t.size(); i++) {
      Token tok = t.get(i);
      String where = file + ":" + tok.line + ": ";
      if (tok.kind == Kind.STRING) {
        checkString(file, tok.text, where, problems);
        continue;
      }
      if (tok.kind != Kind.NAME) {
        continue;
      }
      String name = tok.text;
      boolean member = at(t, i - 1, ".");
      if (BANNED_NAMES.contains(name)) {
        problems.add(where + "banned name " + name);
      }
      if (DOM_ONLY.contains(name) && !dom) {
        problems.add(where + name + " is permitted only in " + DOM_MODULE);
      }
      if (name.equals("fetch") && !API_MODULE.equals(file)) {
        problems.add(where + "fetch is permitted only in " + API_MODULE);
      }
      if (member && (BANNED_MEMBERS.contains(name) || HANDLER.matcher(name).matches())) {
        problems.add(where + "banned property ." + name);
      }
      // A member such as window.location or document.location navigates the same way. An
      // assignment to a part of the location other than the hash loads a new page too.
      if (name.equals("location")) {
        boolean assign = at(t, i + 1, "=");
        boolean nav = at(t, i + 1, ".")
          && (at(t, i + 2, "href") || at(t, i + 2, "assign") || at(t, i + 2, "replace"));
        boolean part = at(t, i + 1, ".") && i + 2 < t.size() && t.get(i + 2).kind == Kind.NAME
          && !at(t, i + 2, "hash") && (at(t, i + 3, "=") || at(t, i + 3, "+="));
        if (assign || nav || part) {
          problems.add(where + "navigation away from the page");
        }
      }
      if (
        name.equals("open") && at(t, i + 1, "(")
          && (!member || i >= 2 && t.get(i - 2).kind == Kind.NAME
            && OPEN_RECEIVERS.contains(t.get(i - 2).text))
      ) {
        problems.add(where + "window.open or document.open");
      }
      if (member && INT64_FIELD.matcher(name).matches()) {
        checkInt64Use(t, i, where, problems);
      }
      if (name.equals("import") && (at(t, i + 1, "(") || at(t, i + 1, "."))) {
        problems.add(where + "dynamic import");
      }
      if (
        (name.equals("setTimeout") || name.equals("setInterval")) && at(t, i + 1, "(")
          && i + 2 < t.size() && t.get(i + 2).kind == Kind.STRING
      ) {
        problems.add(where + "timer with a string body");
      }
      if (name.equals("catch") && at(t, i + 1, "{")) {
        problems.add(where + "catch without a binding; it is newer than ECMAScript 2018");
      }
    }
  }

  /**
   * Checks one use of a 64-bit field. The field is the last name of a member chain such as a.b.c.
   * An operator next to the chain, or a number function around it, makes a number of the field. A
   * number function makes a number of the field only when the field is the whole argument, or the
   * start of a sum.
   */
  private static void checkInt64Use(List<Token> t, int i, String where, List<String> problems) {
    String field = "the 64-bit field ." + t.get(i).text;
    if (
      i + 1 < t.size() && t.get(i + 1).kind == Kind.PUNCT
        && INT64_OPERATORS.contains(t.get(i + 1).text)
    ) {
      problems.add(where + "number operator " + t.get(i + 1).text + " after " + field);
      return;
    }
    // A member, an index or a call after the field makes a value of another type.
    if (at(t, i + 1, ".") || at(t, i + 1, "[") || at(t, i + 1, "(") || at(t, i + 1, "?.")) {
      return;
    }
    boolean wholeArgument = at(t, i + 1, ",") || at(t, i + 1, ")") || at(t, i + 1, "+");
    // Go back to the first name of the chain. A chain with an index or a call is not checked.
    int start = i;
    while (at(t, start - 1, ".") && start >= 2 && t.get(start - 2).kind == Kind.NAME) {
      start -= 2;
    }
    if (at(t, start - 1, ".") || start == 0) {
      return;
    }
    Token before = t.get(start - 1);
    if (before.kind != Kind.PUNCT) {
      return;
    }
    if (INT64_OPERATORS.contains(before.text)) {
      problems.add(where + "number operator " + before.text + " before " + field);
    } else if (before.is("+") && isUnary(t, start - 1)) {
      problems.add(where + "unary + on " + field);
    } else if (!wholeArgument) {
      // The field is only a part of the argument, for example the test of a conditional.
      return;
    } else if (before.is("(") && start >= 2 && t.get(start - 2).kind == Kind.NAME) {
      String fn = t.get(start - 2).text;
      boolean math = at(t, start - 3, ".") && at(t, start - 4, "Math");
      // Number.parseInt, window.parseInt and window.Number.parseInt are the same functions as the
      // global names.
      boolean global = !at(t, start - 3, ".")
        || start >= 4 && !at(t, start - 5, ".") && t.get(start - 4).kind == Kind.NAME
          && NUMBER_HOLDERS.contains(t.get(start - 4).text)
        || start >= 6 && at(t, start - 4, "Number") && at(t, start - 5, ".")
          && t.get(start - 6).kind == Kind.NAME && !at(t, start - 6, "Number")
          && NUMBER_HOLDERS.contains(t.get(start - 6).text) && !at(t, start - 7, ".");
      if (math || TO_NUMBER.contains(fn) && global) {
        problems.add(where + fn + " makes a number of " + field);
      }
    } else if (before.is(",")) {
      // A Math function makes a number of each argument, not only of the first one.
      int open = enclosingParen(t, start - 1);
      if (open >= 3 && at(t, open - 2, ".") && at(t, open - 3, "Math")) {
        problems.add(where + "Math." + t.get(open - 1).text + " makes a number of " + field);
      }
    }
  }

  /**
   * Returns the index of the parenthesis that holds the token at index i at the same depth, or -1
   * when a bracket or a brace holds it.
   */
  private static int enclosingParen(List<Token> t, int i) {
    int depth = 0;
    for (int j = i - 1; j >= 0; j--) {
      Token tok = t.get(j);
      if (tok.is(")") || tok.is("]") || tok.is("}")) {
        depth++;
      } else if (tok.is("(") || tok.is("[") || tok.is("{")) {
        if (depth == 0) {
          return tok.is("(") ? j : -1;
        }
        depth--;
      }
    }
    return -1;
  }

  /** Returns true when the plus sign at index i has no left operand. */
  private static boolean isUnary(List<Token> t, int i) {
    if (i == 0) {
      return true;
    }
    Token prev = t.get(i - 1);
    if (prev.kind == Kind.PUNCT) {
      return !prev.is(")") && !prev.is("]") && !prev.is("}");
    }
    return prev.kind == Kind.NAME && REGEX_AFTER.contains(prev.text);
  }

  /** Checks one decoded string value. */
  private static void checkString(String file, String value, String where, List<String> problems) {
    boolean dom = DOM_MODULE.equals(file);
    String lower = value.toLowerCase(Locale.ROOT);
    if (
      !(dom && SVG_NS.equals(value)) && (URL_SCHEME.matcher(value).find() || value.startsWith("//"))
    ) {
      problems.add(where + "a string holds an external URL");
    }
    if (MARKUP.matcher(value).find()) {
      problems.add(where + "a string holds markup");
    }
    if (!dom && BANNED_STRINGS.contains(lower)) {
      problems.add(where + "a string names the banned attribute " + lower);
    }
    if (HANDLER.matcher(lower).matches() && !NOT_HANDLERS.contains(lower)) {
      problems.add(where + "a string names the event handler " + lower);
    }
  }

  /** One named import. */
  static final class Import {
    final String name;
    final String spec;
    final int line;

    Import(String name, String spec, int line) {
      this.name = name;
      this.spec = spec;
      this.line = line;
    }
  }

  /** The imports and exports of one module. */
  static final class Module {
    final String file;
    final List<Import> imports = new ArrayList<>();
    final Set<String> exports = new HashSet<>();

    Module(String file) {
      this.file = file;
    }

    Set<String> deps() {
      Set<String> out = new HashSet<>();
      for (Import imp : imports) {
        Matcher m = SPECIFIER.matcher(imp.spec);
        if (m.matches()) {
          out.add(m.group(1));
        }
      }
      return out;
    }
  }

  /**
   * Reads the import and export statements. Only named imports and inline named exports are
   * permitted. An imported name that the module never uses is a problem.
   */
  static Module parseModule(String file, List<Token> t, List<String> problems) {
    Module m = new Module(file);
    Set<Integer> importTokens = new HashSet<>();
    Map<String, Integer> locals = new HashMap<>();
    for (int i = 0; i < t.size(); i++) {
      Token tok = t.get(i);
      String where = file + ":" + tok.line + ": ";
      if (tok.is("import") && !at(t, i + 1, "(") && !at(t, i + 1, ".")) {
        int j = i + 1;
        if (!at(t, j, "{")) {
          problems.add(where + "an import needs a list of names in braces");
          continue;
        }
        j++;
        List<String[]> names = new ArrayList<>();
        while (j < t.size() && !at(t, j, "}")) {
          Token n = t.get(j);
          if (n.kind != Kind.NAME) {
            problems.add(where + "bad import list");
            break;
          }
          String local = n.text;
          if (at(t, j + 1, "as") && j + 2 < t.size()) {
            local = t.get(j + 2).text;
            j += 2;
          }
          names.add(new String[] { n.text, local });
          j++;
          if (at(t, j, ",")) {
            j++;
          }
        }
        if (!at(t, j + 1, "from") || j + 2 >= t.size() || t.get(j + 2).kind != Kind.STRING) {
          problems.add(where + "an import needs from and a string specifier");
          continue;
        }
        String spec = t.get(j + 2).text;
        int end = at(t, j + 3, ";") ? j + 3 : j + 2;
        for (int k = i; k <= end; k++) {
          importTokens.add(k);
        }
        for (String[] pair : names) {
          m.imports.add(new Import(pair[0], spec, tok.line));
          if (locals.put(pair[1], tok.line) != null) {
            problems.add(where + "the name " + pair[1] + " is imported twice");
          }
        }
        i = end;
      } else if (tok.is("export")) {
        int j = i + 1;
        if (at(t, j, "async")) {
          j++;
        }
        boolean decl = at(t, j, "function") || at(t, j, "const") || at(t, j, "let")
          || at(t, j, "var") || at(t, j, "class");
        if (!decl || j + 1 >= t.size() || t.get(j + 1).kind != Kind.NAME) {
          problems.add(where + "only inline named exports are permitted");
          continue;
        }
        if (!m.exports.add(t.get(j + 1).text)) {
          problems.add(where + "the name " + t.get(j + 1).text + " is exported twice");
        }
      }
    }
    for (Map.Entry<String, Integer> e : locals.entrySet()) {
      boolean used = false;
      for (int i = 0; i < t.size() && !used; i++) {
        used = !importTokens.contains(i) && t.get(i).kind == Kind.NAME
          && t.get(i).text.equals(e.getKey()) && !at(t, i - 1, ".");
      }
      if (!used) {
        problems.add(file + ":" + e.getValue() + ": the import " + e.getKey() + " is not used");
      }
    }
    return m;
  }

  private static void checkCycles(Map<String, Module> modules, List<String> problems) {
    Map<String, Integer> state = new HashMap<>();
    for (String name : modules.keySet()) {
      visit(name, modules, state, new ArrayList<String>(), problems);
    }
  }

  private static void visit(String name, Map<String, Module> modules, Map<String, Integer> state,
    List<String> path, List<String> problems) {
    Integer s = state.get(name);
    if (s != null && s == 2) {
      return;
    }
    path.add(name);
    if (s != null && s == 1) {
      problems.add("import cycle: " + String.join(" -> ", path));
      path.remove(path.size() - 1);
      return;
    }
    state.put(name, 1);
    Module m = modules.get(name);
    if (m != null) {
      for (String dep : m.deps()) {
        visit(dep, modules, state, path, problems);
      }
    }
    state.put(name, 2);
    path.remove(path.size() - 1);
  }

  // ---- The page and the style sheets ----

  private static final Pattern HTML_COMMENT = Pattern.compile("<!--.*?-->", Pattern.DOTALL);
  private static final Pattern HTML_TAG =
    Pattern.compile("<(/?)([a-zA-Z][a-zA-Z0-9]*)([^>]*)>", Pattern.DOTALL);
  private static final Pattern HTML_ATTR =
    Pattern.compile("\\s+([a-zA-Z][a-zA-Z0-9-]*)(?:=\"([^\"<>]*)\")?");
  private static final Set<String> HTML_BANNED_TAGS =
    set("style", "iframe", "frame", "frameset", "object", "embed", "base", "form", "img", "svg",
      "math", "template", "applet", "portal", "video", "audio", "source", "picture", "input", "a");

  /** Checks the static shell: one module script, local style sheets and no inline code. */
  static void checkIndex(String raw, List<String> css, List<String> problems) {
    String html = HTML_COMMENT.matcher(raw).replaceAll("");
    if (html.contains("://") || html.toLowerCase(Locale.ROOT).contains("javascript:")) {
      problems.add(INDEX + ": the page holds an external URL");
    }
    int scripts = 0;
    Set<String> ids = new HashSet<>();
    Set<String> sheets = new HashSet<>();
    Matcher tag = HTML_TAG.matcher(html);
    while (tag.find()) {
      if (!tag.group(1).isEmpty()) {
        continue;
      }
      String name = tag.group(2).toLowerCase(Locale.ROOT);
      String rest = tag.group(3);
      if (rest.endsWith("/")) {
        rest = rest.substring(0, rest.length() - 1);
      }
      Map<String, String> attrs = new LinkedHashMap<>();
      Matcher a = HTML_ATTR.matcher(rest);
      int end = 0;
      while (a.find() && a.start() == end) {
        attrs.put(a.group(1).toLowerCase(Locale.ROOT), a.group(2) == null ? "" : a.group(2));
        end = a.end();
      }
      if (!rest.substring(end).trim().isEmpty()) {
        problems.add(INDEX + ": attributes of <" + name + "> need double quotes: " + rest);
      }
      if (HTML_BANNED_TAGS.contains(name)) {
        problems.add(INDEX + ": the shell has no <" + name + "> element");
      }
      for (Map.Entry<String, String> e : attrs.entrySet()) {
        String n = e.getKey();
        if (
          n.startsWith("on") || n.equals("style") || n.equals("srcdoc") || n.equals("http-equiv")
        ) {
          problems.add(INDEX + ": banned attribute " + n + " on <" + name + ">");
        }
        if (n.equals("id")) {
          ids.add(e.getValue());
          if (!e.getValue().matches("ui-[a-z0-9-]{1,64}")) {
            problems.add(INDEX + ": an id has the ui- prefix: " + e.getValue());
          }
        }
        if (
          (n.equals("href") || n.equals("src")) && !name.equals("link") && !name.equals("script")
        ) {
          problems.add(INDEX + ": <" + name + "> loads a resource");
        }
      }
      if (name.equals("script")) {
        scripts++;
        Map<String, String> want = new LinkedHashMap<>();
        want.put("type", "module");
        want.put("src", ENTRY);
        int close = html.indexOf("</script>", tag.end());
        if (!want.equals(attrs) || close != tag.end()) {
          problems.add(INDEX + ": the script is <script type=\"module\" src=\"" + ENTRY
            + "\"></script> with no inline code");
        }
      } else if (name.equals("link")) {
        String rel = attrs.get("rel");
        String href = attrs.get("href");
        boolean icon = "icon".equals(rel) && "data:,".equals(href) && attrs.size() == 2;
        boolean sheet = "stylesheet".equals(rel) && css.contains(href) && attrs.size() == 2;
        if (sheet) {
          sheets.add(href);
        } else if (!icon) {
          problems.add(INDEX + ": a link is a local style sheet or the empty icon: " + rest);
        }
      }
    }
    if (scripts != 1) {
      problems.add(INDEX + ": the page has " + scripts + " scripts; it needs exactly one");
    }
    for (String id : SHELL_IDS) {
      if (!ids.contains(id)) {
        problems.add(INDEX + ": the shell has no region " + id);
      }
    }
    for (String sheet : css) {
      if (!sheets.contains(sheet)) {
        problems.add(INDEX + ": the page does not load " + sheet);
      }
    }
  }

  private static String stripCssComments(String css) {
    return css.replaceAll("(?s)/\\*.*?\\*/", "");
  }

  /**
   * Checks the owned blocks of views.css. Each block appears once and in order. Rules outside a
   * block are not permitted. Each selector in a block starts with a class prefix of its owner.
   */
  static void checkViewBlocks(String css, List<String> problems) {
    int at = 0;
    for (Map.Entry<String, List<String>> e : VIEW_BLOCKS.entrySet()) {
      String begin = "/* " + e.getKey() + " */";
      String end = "/* end " + e.getKey() + " */";
      int b = css.indexOf(begin);
      int x = css.indexOf(end);
      if (b < at || x < b || css.indexOf(begin, b + 1) >= 0 || css.indexOf(end, x + 1) >= 0) {
        problems.add("views.css: the block " + e.getKey() + " needs one begin and one end"
          + " marker, in order");
        return;
      }
      if (!stripCssComments(css.substring(at, b)).trim().isEmpty()) {
        problems.add("views.css: rules outside a block before " + begin);
      }
      checkSelectors(e.getKey(), e.getValue(),
        stripCssComments(css.substring(b + begin.length(), x)), problems);
      at = x + end.length();
    }
    if (!stripCssComments(css.substring(at)).trim().isEmpty()) {
      problems.add("views.css: rules after the last block");
    }
  }

  private static void checkSelectors(String block, List<String> prefixes, String css,
    List<String> problems) {
    Deque<String> stack = new ArrayDeque<>();
    StringBuilder prelude = new StringBuilder();
    for (int i = 0; i < css.length(); i++) {
      char c = css.charAt(i);
      if (c == '{') {
        String p = prelude.toString().trim();
        String context = stack.isEmpty() ? "group" : stack.peek();
        if (p.startsWith("@media") || p.startsWith("@supports")) {
          stack.push("group");
        } else if (p.startsWith("@keyframes")) {
          checkPrefix(block, prefixes, p.substring("@keyframes".length()).trim(), "", problems);
          stack.push("frames");
        } else if (context.equals("group")) {
          for (String sel : p.split(",")) {
            checkPrefix(block, prefixes, sel.trim(), ".", problems);
          }
          stack.push("rule");
        } else {
          stack.push("rule");
        }
        prelude.setLength(0);
      } else if (c == '}') {
        if (stack.isEmpty()) {
          problems.add("views.css: a brace in the block " + block + " does not match");
          return;
        }
        stack.pop();
        prelude.setLength(0);
      } else if (c == ';') {
        prelude.setLength(0);
      } else {
        prelude.append(c);
      }
    }
    if (!stack.isEmpty()) {
      problems.add("views.css: a brace in the block " + block + " is not closed");
    }
  }

  private static void checkPrefix(String block, List<String> prefixes, String selector, String lead,
    List<String> problems) {
    for (String p : prefixes) {
      if (selector.startsWith(lead.isEmpty() ? p.substring(1) : p)) {
        return;
      }
    }
    problems.add("views.css: in the block " + block + ", the selector " + selector
      + " does not start with " + prefixes);
  }
}
