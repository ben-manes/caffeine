/*
 * Copyright 2015 Ben Manes. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.github.benmanes.caffeine.testing;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static java.util.Locale.US;
import static org.junit.jupiter.api.Assertions.fail;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;

import com.github.valfirst.slf4jtest.TestLoggerFactory;
import com.google.common.base.Stopwatch;
import com.google.common.base.Throwables;
import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.google.common.util.concurrent.Uninterruptibles;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * Shared thread pools and utilities for multithreaded tests.
 *
 * @author ben.manes@gmail.com (Ben Manes)
 */
@SuppressFBWarnings("HES_EXECUTOR_NEVER_SHUTDOWN")
public final class Threads {
  private static final Logger logger = LoggerFactory.getLogger(Threads.class);

  public static final ThreadFactory DAEMON_FACTORY =
      new ThreadFactoryBuilder().setDaemon(true).build();
  public static final ScheduledExecutorService scheduledExecutor =
      Executors.newSingleThreadScheduledExecutor(DAEMON_FACTORY);
  public static final ExecutorService executor = Executors.newCachedThreadPool(DAEMON_FACTORY);

  private static final int ITERATIONS = 40_000;
  private static final int NTHREADS = 20;
  private static final int TIMEOUT = 300;

  private Threads() {}

  /**
   * Runs the task on the given number of threads, all starting at the same time, and waits for
   * them to finish. If a task fails, the first failure is rethrown once every thread has finished.
   *
   * @param nThreads the number of threads to run the task on
   * @param task the task to run on each thread
   */
  public static void runConcurrently(int nThreads, Runnable task) {
    var startGate = new CountDownLatch(1);
    var endGate = new CountDownLatch(nThreads);
    var failure = new AtomicReference<@Nullable Throwable>();
    for (int i = 0; i < nThreads; i++) {
      executor.execute(() -> {
        try {
          Uninterruptibles.awaitUninterruptibly(startGate);
          task.run();
        } catch (Throwable t) {
          failure.compareAndSet(null, t);
          throw t;
        } finally {
          endGate.countDown();
        }
      });
    }
    startGate.countDown();
    Uninterruptibles.awaitUninterruptibly(endGate);

    var error = failure.get();
    if (error != null) {
      Throwables.throwIfUnchecked(error);
      throw new IllegalStateException(error);
    }
  }

  /** Returns whether the thread is waiting for a lock that the owner holds. */
  @SuppressWarnings("deprecation")
  public static boolean isBlockedBy(@Nullable Thread thread, Thread owner) {
    if (thread == null) {
      return false;
    }
    var info = ManagementFactory.getThreadMXBean().getThreadInfo(thread.getId());
    return (info != null) && (info.getLockOwnerId() == owner.getId());
  }

  /**
   * Runs the operations on random keys from many threads, failing if one throws or logs above
   * {@code DEBUG}, or they hang.
   */
  public static void runTest(ImmutableList<Consumer<Int>> operations) {
    var failures = new ConcurrentLinkedQueue<String>();
    var thrasher = new Thrasher(failures, operations);
    executeWithTimeOut(failures, () -> runConcurrently(NTHREADS, thrasher));
    assertThat(failures).isEmpty();
  }

  private static void executeWithTimeOut(Queue<String> failures, Runnable task) {
    var stopwatch = Stopwatch.createStarted();
    try {
      executor.submit(task).get(TIMEOUT, TimeUnit.SECONDS);
      logger.debug("\nExecuted in {} second(s)", stopwatch.elapsed(TimeUnit.SECONDS));
    } catch (ExecutionException e) {
      fail("Exception during test: " + e, e);
    } catch (TimeoutException e) {
      handleTimeout(failures, e);
    } catch (InterruptedException e) {
      fail("", e);
    }
  }

  @SuppressFBWarnings("CRLF_INJECTION_LOGS")
  private static void handleTimeout(Queue<String> failures, TimeoutException e) {
    for (var trace : Thread.getAllStackTraces().values()) {
      for (var element : trace) {
        logger.info("\tat {}", element);
      }
      if (trace.length > 0) {
        logger.info("------");
      }
    }
    for (String failure : failures) {
      logger.debug(failure);
    }
    fail("Spun forever", e);
  }

  /** Executes operations against the cache to simulate random load. */
  private static final class Thrasher implements Runnable {
    private final ImmutableList<Consumer<Int>> operations;
    private final ImmutableList<ImmutableList<Int>> sets;
    private final Queue<String> failures;
    private final AtomicInteger index;

    Thrasher(Queue<String> failures, ImmutableList<Consumer<Int>> operations) {
      this.sets = workingSets(NTHREADS, ITERATIONS);
      this.index = new AtomicInteger();
      this.operations = operations;
      this.failures = failures;
    }

    @Override
    public void run() {
      // A pooled thread may still hold the log events of an earlier test
      TestLoggerFactory.clear();

      int id = index.getAndIncrement();
      for (Int e : sets.get(id)) {
        var operation = operations.get(ThreadLocalRandom.current().nextInt(operations.size()));
        try {
          operation.accept(e);
        } catch (Throwable t) {
          failures.add(String.format(US, "Failed: key %s on operation %s%n%s",
              e, operation, Throwables.getStackTraceAsString(t)));
          return;
        }
      }

      // The cache logs, rather than throws, a problem that it catches, such as in maintenance
      var logged = TestLoggerFactory.getLoggingEvents().stream()
          .filter(event -> event.getLevel().toInt() > Level.DEBUG.toInt())
          .collect(toImmutableList());
      if (!logged.isEmpty()) {
        failures.add(String.format(US, "Logged above DEBUG: %s", logged));
      }
    }

    private static ImmutableList<ImmutableList<Int>> workingSets(int nThreads, int iterations) {
      var keys = IntStream.range(0, iterations)
          .map(i -> ThreadLocalRandom.current().nextInt(iterations / 100))
          .mapToObj(Int::valueOf)
          .collect(toImmutableList());
      return shuffle(nThreads, keys);
    }

    /**
     * Based on the passed in working set, creates N shuffled variants.
     *
     * @param samples the number of variants to create
     * @param baseline the base working set to build from
     */
    private static <T> ImmutableList<ImmutableList<T>> shuffle(
        int samples, Collection<T> baseline) {
      var workingSets = new ArrayList<ImmutableList<T>>(samples);
      var workingSet = new ArrayList<>(baseline);
      for (int i = 0; i < samples; i++) {
        Collections.shuffle(workingSet);
        workingSets.add(ImmutableList.copyOf(workingSet));
      }
      return ImmutableList.copyOf(workingSets);
    }
  }
}
