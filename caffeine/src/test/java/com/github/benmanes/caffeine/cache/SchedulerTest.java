/*
 * Copyright 2019 Ben Manes. All Rights Reserved.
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
package com.github.benmanes.caffeine.cache;

import static com.github.benmanes.caffeine.testing.Awaits.await;
import static com.github.benmanes.caffeine.testing.LoggingEvents.logEvents;
import static com.github.benmanes.caffeine.testing.Nullness.nullRef;
import static com.github.benmanes.caffeine.testing.Threads.executor;
import static com.github.benmanes.caffeine.testing.Threads.scheduledExecutor;
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.util.concurrent.testing.TestingExecutors.sameThreadScheduledExecutor;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.slf4j.event.Level.TRACE;
import static org.slf4j.event.Level.WARN;

import java.lang.ref.WeakReference;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import com.google.common.testing.GcFinalization;
import com.google.common.testing.NullPointerTester;
import com.google.common.util.concurrent.Futures;
import com.google.errorprone.annotations.Var;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * @author ben.manes@gmail.com (Ben Manes)
 */
@CheckMaxLogLevel(TRACE)
final class SchedulerTest {
  private final NullPointerTester npeTester = new NullPointerTester();

  @ParameterizedTest @MethodSource("schedulers")
  void scheduler_null(Scheduler scheduler) {
    npeTester.testAllPublicInstanceMethods(scheduler);
  }

  @CheckMaxLogLevel(WARN)
  @ParameterizedTest @MethodSource("runnableSchedulers")
  void scheduler_exception(Scheduler scheduler) {
    var thread = new AtomicReference<@Nullable Thread>();
    Executor executor = task -> {
      thread.set(Thread.currentThread());
      throw new IllegalStateException();
    };
    var future = scheduler.schedule(executor, () -> {}, 1L, TimeUnit.NANOSECONDS);
    assertThat(future).isNotNull();
    await().untilAsserted(() -> assertThat(thread.get()).isNotNull());

    if (thread.get() == Thread.currentThread()) {
      assertThat(logEvents()
          .withMessage("Exception thrown when submitting scheduled task")
          .withThrowable(IllegalStateException.class)
          .withLevel(WARN)
          .exclusively())
          .hasSize(1);
    }
  }

  @ParameterizedTest @MethodSource("runnableSchedulers")
  void scheduler(Scheduler scheduler) {
    var executed = new AtomicBoolean();
    Runnable task = () -> executed.set(true);
    var future = scheduler.schedule(executor, task, 1L, TimeUnit.NANOSECONDS);
    assertThat(future).isNotNull();
    await().untilTrue(executed);
  }

  /* --------------- disabled --------------- */

  @Test
  void disabledScheduler() {
    var future = Scheduler.disabledScheduler()
        .schedule(Runnable::run, () -> {}, 1, TimeUnit.MINUTES);
    assertThat(future).isSameInstanceAs(DisabledFuture.instance());
  }

  @Test
  void disabledFuture() throws InterruptedException, ExecutionException, TimeoutException {
    assertThat(DisabledFuture.instance().get(0, TimeUnit.SECONDS)).isNull();
    assertThat(DisabledFuture.instance().isCancelled()).isFalse();
    assertThat(DisabledFuture.instance().cancel(false)).isFalse();
    assertThat(DisabledFuture.instance().cancel(true)).isFalse();
    assertThat(DisabledFuture.instance().isDone()).isTrue();
    assertThat(DisabledFuture.instance().get()).isNull();
  }

  @Test
  void disabledFuture_null() {
    npeTester.testAllPublicInstanceMethods(DisabledFuture.instance());
  }

  /* --------------- guarded --------------- */

  @Test
  void guardedScheduler_null() {
    Scheduler scheduler = nullRef();
    assertThrows(NullPointerException.class, () -> Scheduler.guardedScheduler(scheduler));
  }

  @Test
  void guardedScheduler_twice() {
    var scheduler = Scheduler.guardedScheduler(Scheduler.systemScheduler());
    assertThat(scheduler).isSameInstanceAs(Scheduler.guardedScheduler(scheduler));
  }

  @Test
  void guardedScheduler_nullFuture() {
    ScheduledExecutorService scheduledExecutor = Mockito.mock();
    var scheduler = Scheduler.forScheduledExecutorService(scheduledExecutor);
    Executor executor = Mockito.mock();
    Runnable command = () -> {};

    var future = Scheduler.guardedScheduler(scheduler)
        .schedule(executor, command, 1L, TimeUnit.MINUTES);
    verify(scheduledExecutor).schedule(any(Runnable.class), eq(1L), eq(TimeUnit.MINUTES));
    assertThat(future).isSameInstanceAs(DisabledFuture.instance());
  }

  @Test
  void guardedScheduler() {
    var future = Scheduler.guardedScheduler((r, e, d, u) -> Futures.immediateVoidFuture())
        .schedule(Runnable::run, () -> {}, 1, TimeUnit.MINUTES);
    assertThat(future).isSameInstanceAs(Futures.immediateVoidFuture());
  }

  @Test
  @CheckMaxLogLevel(WARN)
  void guardedScheduler_exception() {
    var future = Scheduler.guardedScheduler((r, e, d, u) -> { throw new IllegalStateException(); })
        .schedule(Runnable::run, () -> {}, 1, TimeUnit.MINUTES);
    assertThat(future).isSameInstanceAs(DisabledFuture.instance());
    assertThat(logEvents()
        .withMessage("Exception thrown by scheduler; discarded task")
        .withThrowable(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  /* --------------- ScheduledExecutorService --------------- */

  @Test
  void scheduledExecutorService_null() {
    @SuppressWarnings({"PMD.CloseResource", "resource"})
    ScheduledExecutorService executor = nullRef();
    assertThrows(NullPointerException.class, () -> Scheduler.forScheduledExecutorService(executor));
  }

  @Test
  void scheduledExecutorService_schedule() {
    ScheduledExecutorService scheduledExecutor = Mockito.mock();
    ScheduledFuture<?> scheduled = Mockito.mock();
    when(scheduledExecutor.schedule(any(Runnable.class), anyLong(), any()))
        .thenAnswer(invocation -> scheduled);
    var task = ArgumentCaptor.forClass(Runnable.class);
    Executor executor = Mockito.mock();
    Runnable command = () -> {};

    var scheduler = Scheduler.forScheduledExecutorService(scheduledExecutor);
    var future = scheduler.schedule(executor, command, 1L, TimeUnit.MINUTES);
    assertThat(future).isSameInstanceAs(scheduled);

    verify(scheduledExecutor).isShutdown();
    verify(scheduledExecutor).schedule(task.capture(), eq(1L), eq(TimeUnit.MINUTES));
    verifyNoMoreInteractions(scheduledExecutor);

    task.getValue().run();
    verify(executor).execute(command);
    verifyNoMoreInteractions(executor);
  }

  @Test
  void scheduledExecutorService_shutdown() {
    ScheduledExecutorService scheduledExecutor = Mockito.mock();
    Executor executor = Mockito.mock();

    when(scheduledExecutor.isShutdown()).thenReturn(true);
    var scheduler = Scheduler.forScheduledExecutorService(scheduledExecutor);
    var future = scheduler.schedule(executor, () -> {}, 1L, TimeUnit.MINUTES);
    assertThat(future).isSameInstanceAs(DisabledFuture.instance());

    verify(scheduledExecutor).isShutdown();
    verifyNoMoreInteractions(scheduledExecutor);
    verifyNoInteractions(executor);
  }

  /* --------------- system --------------- */

  @Test
  @SuppressFBWarnings("DLS_DEAD_LOCAL_STORE_OF_NULL")
  @SuppressWarnings({"PMD.UnusedAssignment", "UnusedAssignment"})
  void systemScheduler_cancel() {
    var executed = new AtomicBoolean();
    @Var Runnable command = () -> executed.set(true);
    @Var Future<?> future = Scheduler.systemScheduler()
        .schedule(executor, command, 1, TimeUnit.DAYS);

    var signal = new WeakReference<>(command);
    command = null;

    assertThat(future.cancel(false)).isTrue();
    var cancelled = new WeakReference<>(future);
    future = null;

    // The JDK's delayed task is removed, so nothing it holds outlives the cancel
    GcFinalization.awaitClear(signal);
    GcFinalization.awaitClear(cancelled);
  }

  /* --------------- providers --------------- */

  private static Stream<Scheduler> schedulers() {
    return Stream.of(
        Scheduler.forScheduledExecutorService(sameThreadScheduledExecutor()),
        Scheduler.forScheduledExecutorService(scheduledExecutor),
        Scheduler.disabledScheduler(),
        Scheduler.systemScheduler());
  }

  private static Stream<Scheduler> runnableSchedulers() {
    return Stream.of(
        Scheduler.forScheduledExecutorService(sameThreadScheduledExecutor()),
        Scheduler.forScheduledExecutorService(scheduledExecutor),
        Scheduler.systemScheduler());
  }
}
