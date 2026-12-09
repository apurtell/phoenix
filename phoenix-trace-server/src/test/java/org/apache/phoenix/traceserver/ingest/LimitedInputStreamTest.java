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
package org.apache.phoenix.traceserver.ingest;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import org.junit.Test;

public class LimitedInputStreamTest {

  private static InputStream stream(int size, long limit) {
    return new LimitedInputStream(new ByteArrayInputStream(new byte[size]), limit, "over");
  }

  @Test
  public void testExactLimitIsValid() throws IOException {
    InputStream in = stream(10, 10);
    byte[] buffer = new byte[64];
    assertEquals(10, in.read(buffer, 0, buffer.length));
    assertEquals(-1, in.read(buffer, 0, buffer.length));
    assertEquals(-1, in.read());
    assertEquals(0, in.read(buffer, 0, 0));
  }

  @Test
  public void testBulkReadPastTheLimit() throws IOException {
    InputStream in = stream(11, 10);
    byte[] buffer = new byte[64];
    try {
      in.read(buffer, 0, buffer.length);
      fail("The read must stop at the limit");
    } catch (RequestTooLargeException e) {
      assertEquals("over", e.getMessage());
    }
    // A read after the limit throws before it reads.
    try {
      in.read(buffer, 0, 1);
      fail("The read must stop at the limit");
    } catch (RequestTooLargeException e) {
      assertEquals("over", e.getMessage());
    }
  }

  @Test
  public void testSingleBytesPastTheLimit() throws IOException {
    InputStream in =
      new LimitedInputStream(new ByteArrayInputStream(new byte[] { 1, 2, 3 }), 2, "over");
    assertEquals(1, in.read());
    assertEquals(2, in.read());
    try {
      in.read();
      fail("The read must stop at the limit");
    } catch (RequestTooLargeException e) {
      assertEquals("over", e.getMessage());
    }
  }

  @Test
  public void testSkipCountsTheBytes() throws IOException {
    assertEquals(0, stream(100, 50).skip(0));
    assertEquals(20, stream(20, 50).skip(100));
    try {
      stream(20000, 10000).skip(15000);
      fail("The skip must stop at the limit");
    } catch (RequestTooLargeException e) {
      assertEquals("over", e.getMessage());
    }
  }

  @Test
  public void testMarkIsNotSupported() throws IOException {
    InputStream in = stream(10, 10);
    assertFalse(in.markSupported());
    in.mark(5);
    try {
      in.reset();
      fail("A reset must fail");
    } catch (IOException e) {
      assertEquals("mark and reset are not supported", e.getMessage());
    }
  }

  @Test
  public void testBytesPassThrough() throws IOException {
    byte[] data = { 1, 2, 3, 4, 5 };
    InputStream in = new LimitedInputStream(new ByteArrayInputStream(data), 100, "over");
    byte[] buffer = new byte[10];
    int n = in.read(buffer, 2, 8);
    assertEquals(5, n);
    assertArrayEquals(data, Arrays.copyOfRange(buffer, 2, 7));
  }
}
