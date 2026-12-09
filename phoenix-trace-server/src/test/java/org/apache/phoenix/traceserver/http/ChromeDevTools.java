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

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.bson.BsonBoolean;
import org.bson.BsonDocument;
import org.bson.BsonDouble;
import org.bson.BsonInt32;
import org.bson.BsonString;
import org.bson.BsonValue;

/**
 * A small client of the Chrome DevTools protocol for browser tests. It starts Chrome on one page
 * and sends commands to that page. A test can then move the pointer and run probe scripts.
 * <p>
 * The client has only the parts of the WebSocket protocol that a local DevTools endpoint uses. It
 * sends one masked text frame for each command. It reads text frames, continuation frames, pings
 * and a close. The bson library reads and writes the JSON of the protocol.
 */
final class ChromeDevTools implements Closeable {

  /** The largest message that the client reads from Chrome. */
  private static final int MAX_MESSAGE = 16 * 1024 * 1024;

  private final Process process;
  private final Socket socket;
  private final DataInputStream in;
  private final OutputStream out;
  private final Random random = new Random();
  private int nextId;

  private ChromeDevTools(Process process, Socket socket) throws IOException {
    this.process = process;
    this.socket = socket;
    this.in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
    this.out = socket.getOutputStream();
  }

  /**
   * Starts Chrome and connects to its first page. The command must not name a debugging port. The
   * client adds a port that Chrome selects, and the URL of the page.
   */
  static ChromeDevTools open(List<String> command, File profile, String url, File log,
    long timeoutSeconds) throws IOException, InterruptedException {
    List<String> full = new ArrayList<>(command);
    full.add("--remote-debugging-port=0");
    full.add(url);
    Process p = new ProcessBuilder(full).redirectErrorStream(true).redirectOutput(log).start();
    try {
      long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
      int port = debuggingPort(new File(profile, "DevToolsActivePort"), p, end);
      URI target = URI.create(pageSocketUrl(port, p, end));
      Socket s = new Socket();
      s.connect(new InetSocketAddress("127.0.0.1", target.getPort()), 10_000);
      s.setSoTimeout((int) TimeUnit.SECONDS.toMillis(timeoutSeconds));
      ChromeDevTools client = new ChromeDevTools(p, s);
      client.handshake(target);
      return client;
    } catch (IOException | RuntimeException e) {
      stop(p);
      throw e;
    }
  }

  /**
   * Runs a script in the page and returns its string result. The script can return a promise. A
   * script error or a rejected promise throws.
   */
  String evaluate(String expression) throws IOException {
    BsonDocument result =
      call("Runtime.evaluate", new BsonDocument("expression", new BsonString(expression))
        .append("awaitPromise", BsonBoolean.TRUE).append("returnByValue", BsonBoolean.TRUE));
    if (result.containsKey("exceptionDetails")) {
      BsonDocument details = result.getDocument("exceptionDetails");
      BsonValue exception = details.get("exception");
      String text = exception != null && exception.isDocument()
        && exception.asDocument().containsKey("description")
          ? exception.asDocument().getString("description").getValue()
          : details.toJson();
      throw new IOException("The script failed: " + text);
    }
    BsonDocument value = result.getDocument("result");
    if (!value.containsKey("value") || !value.get("value").isString()) {
      throw new IOException("The script did not return a string: " + value.toJson());
    }
    return value.getString("value").getValue();
  }

  /** Moves the pointer to a point of the page, in CSS pixels of the viewport. */
  void mouseMove(double x, double y) throws IOException {
    call("Input.dispatchMouseEvent", new BsonDocument("type", new BsonString("mouseMoved"))
      .append("x", new BsonDouble(x)).append("y", new BsonDouble(y)));
  }

  /** Closes the connection and stops Chrome. */
  @Override
  public void close() throws IOException {
    try {
      socket.close();
    } finally {
      stop(process);
    }
  }

  /** Sends one command and returns its result. The client skips the events before the answer. */
  private BsonDocument call(String method, BsonDocument params) throws IOException {
    int id = ++nextId;
    BsonDocument message = new BsonDocument("id", new BsonInt32(id))
      .append("method", new BsonString(method)).append("params", params);
    send(0x1, message.toJson().getBytes(StandardCharsets.UTF_8));
    while (true) {
      BsonDocument answer = BsonDocument.parse(receive());
      if (!answer.containsKey("id") || answer.getNumber("id").intValue() != id) {
        continue;
      }
      if (answer.containsKey("error")) {
        throw new IOException(method + " failed: " + answer.get("error"));
      }
      return answer.getDocument("result");
    }
  }

  private void handshake(URI target) throws IOException {
    byte[] nonce = new byte[16];
    random.nextBytes(nonce);
    String request =
      "GET " + target.getRawPath() + " HTTP/1.1\r\nHost: 127.0.0.1:" + target.getPort()
        + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" + "Sec-WebSocket-Key: "
        + Base64.getEncoder().encodeToString(nonce) + "\r\nSec-WebSocket-Version: 13\r\n\r\n";
    out.write(request.getBytes(StandardCharsets.US_ASCII));
    out.flush();
    String status = readLine();
    if (!status.startsWith("HTTP/1.1 101")) {
      throw new IOException("No WebSocket upgrade: " + status);
    }
    while (!readLine().isEmpty()) {
      // The client does not need the response headers.
    }
  }

  private String readLine() throws IOException {
    StringBuilder sb = new StringBuilder();
    for (int c; (c = in.read()) != '\n';) {
      if (c < 0) {
        throw new IOException("The connection ended in the handshake");
      }
      if (c != '\r') {
        sb.append((char) c);
      }
    }
    return sb.toString();
  }

  /** Sends one final frame. A client frame must have a mask. */
  private void send(int opcode, byte[] payload) throws IOException {
    ByteArrayOutputStream frame = new ByteArrayOutputStream(payload.length + 14);
    frame.write(0x80 | opcode);
    if (payload.length < 126) {
      frame.write(0x80 | payload.length);
    } else if (payload.length <= 0xffff) {
      frame.write(0x80 | 126);
      frame.write(payload.length >>> 8);
      frame.write(payload.length & 0xff);
    } else {
      frame.write(0x80 | 127);
      for (int shift = 56; shift >= 0; shift -= 8) {
        frame.write((int) (((long) payload.length >>> shift) & 0xff));
      }
    }
    byte[] mask = new byte[4];
    random.nextBytes(mask);
    frame.write(mask, 0, 4);
    for (int i = 0; i < payload.length; i++) {
      frame.write(payload[i] ^ mask[i & 3]);
    }
    frame.writeTo(out);
    out.flush();
  }

  /** Reads one text message. The client answers a ping and skips a pong. */
  private String receive() throws IOException {
    ByteArrayOutputStream message = new ByteArrayOutputStream();
    while (true) {
      int b0 = in.readUnsignedByte();
      int b1 = in.readUnsignedByte();
      int opcode = b0 & 0x0f;
      long length = b1 & 0x7f;
      if (length == 126) {
        length = in.readUnsignedShort();
      } else if (length == 127) {
        length = in.readLong();
      }
      if ((b1 & 0x80) != 0 || length < 0 || message.size() + length > MAX_MESSAGE) {
        throw new IOException("A frame from Chrome is not valid");
      }
      byte[] payload = new byte[(int) length];
      in.readFully(payload);
      if (opcode == 0x8) {
        throw new IOException("Chrome closed the DevTools connection");
      } else if (opcode == 0x9) {
        send(0xA, payload);
      } else if (opcode != 0xA) {
        message.write(payload, 0, payload.length);
        if ((b0 & 0x80) != 0) {
          return new String(message.toByteArray(), StandardCharsets.UTF_8);
        }
      }
    }
  }

  /** Waits until Chrome writes the port file, and returns the port. */
  private static int debuggingPort(File file, Process p, long end)
    throws IOException, InterruptedException {
    while (true) {
      if (file.isFile()) {
        List<String> lines = Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
        if (lines.size() >= 2) {
          return Integer.parseInt(lines.get(0).trim());
        }
      }
      checkAlive(p, end, "Chrome wrote no DevTools port");
      Thread.sleep(50);
    }
  }

  /** Waits until Chrome lists a page, and returns the WebSocket URL of the page. */
  private static String pageSocketUrl(int port, Process p, long end)
    throws IOException, InterruptedException {
    while (true) {
      HttpURLConnection c =
        (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/json/list").openConnection();
      c.setConnectTimeout(5_000);
      c.setReadTimeout(5_000);
      String body;
      try (InputStream s = c.getInputStream()) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int n; (n = s.read(buf)) > 0;) {
          b.write(buf, 0, n);
        }
        body = new String(b.toByteArray(), StandardCharsets.UTF_8);
      } finally {
        c.disconnect();
      }
      for (BsonValue v : BsonDocument.parse("{\"targets\": " + body + "}").getArray("targets")) {
        BsonDocument t = v.asDocument();
        if (
          "page".equals(t.getString("type", new BsonString("")).getValue())
            && t.containsKey("webSocketDebuggerUrl")
        ) {
          return t.getString("webSocketDebuggerUrl").getValue();
        }
      }
      checkAlive(p, end, "Chrome listed no page");
      Thread.sleep(50);
    }
  }

  private static void checkAlive(Process p, long end, String what) throws IOException {
    if (!p.isAlive()) {
      throw new IOException(what + ". Chrome ended with exit code " + p.exitValue());
    }
    if (System.nanoTime() - end > 0) {
      throw new IOException(what + " in time");
    }
  }

  private static void stop(Process p) {
    p.destroy();
    try {
      if (!p.waitFor(10, TimeUnit.SECONDS)) {
        p.destroyForcibly();
        p.waitFor(10, TimeUnit.SECONDS);
      }
    } catch (InterruptedException e) {
      p.destroyForcibly();
      Thread.currentThread().interrupt();
    }
  }
}
