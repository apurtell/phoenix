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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;

/** A scheduler that runs its tasks only when a test asks for it. */
public final class ManualScheduler implements Redeleter.Scheduler {
  final List<Runnable> tasks = new ArrayList<>();
  final List<Long> delays = new ArrayList<>();
  boolean stopped;
  /** Makes each schedule call fail, as a stopped executor does. */
  boolean reject;

  @Override
  public synchronized void schedule(Runnable task, long delayMs) {
    if (stopped || reject) {
      throw new RejectedExecutionException("stopped");
    }
    tasks.add(task);
    delays.add(delayMs);
  }

  @Override
  public synchronized void shutdown() {
    stopped = true;
  }

  /** Runs the tasks that wait, in order, and returns their number. */
  public int runAll() {
    List<Runnable> run;
    synchronized (this) {
      run = new ArrayList<>(tasks);
      tasks.clear();
      delays.clear();
    }
    for (Runnable r : run) {
      r.run();
    }
    return run.size();
  }
}
