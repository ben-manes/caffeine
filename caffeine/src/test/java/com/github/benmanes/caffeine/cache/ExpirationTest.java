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
package com.github.benmanes.caffeine.cache;

import static com.github.benmanes.caffeine.cache.Async.ASYNC_EXPIRY;
import static com.github.benmanes.caffeine.cache.AsyncCacheSubject.assertThat;
import static com.github.benmanes.caffeine.cache.CacheContext.intern;
import static com.github.benmanes.caffeine.cache.CacheContextSubject.assertThat;
import static com.github.benmanes.caffeine.cache.CacheSpec.Expiration.AFTER_ACCESS;
import static com.github.benmanes.caffeine.cache.CacheSpec.Expiration.AFTER_WRITE;
import static com.github.benmanes.caffeine.cache.CacheSpec.Expiration.VARIABLE;
import static com.github.benmanes.caffeine.cache.CacheSubject.assertThat;
import static com.github.benmanes.caffeine.cache.Pacer.TOLERANCE;
import static com.github.benmanes.caffeine.cache.RemovalCause.EXPIRED;
import static com.github.benmanes.caffeine.cache.RemovalCause.EXPLICIT;
import static com.github.benmanes.caffeine.testing.Awaits.await;
import static com.github.benmanes.caffeine.testing.FutureSubject.assertThat;
import static com.github.benmanes.caffeine.testing.LoggingEvents.logEvents;
import static com.github.benmanes.caffeine.testing.MapSubject.assertThat;
import static com.github.benmanes.caffeine.testing.Nullness.nullRef;
import static com.github.benmanes.caffeine.testing.Threads.executor;
import static com.google.common.base.Functions.identity;
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static java.util.Map.entry;
import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.slf4j.event.Level.TRACE;
import static org.slf4j.event.Level.WARN;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.params.ParameterizedTest;
import org.mockito.ArgumentCaptor;
import org.mockito.stubbing.Answer;

import com.github.benmanes.caffeine.cache.CacheSpec.CacheExecutor;
import com.github.benmanes.caffeine.cache.CacheSpec.CacheExpiry;
import com.github.benmanes.caffeine.cache.CacheSpec.CacheScheduler;
import com.github.benmanes.caffeine.cache.CacheSpec.CacheWeigher;
import com.github.benmanes.caffeine.cache.CacheSpec.Compute;
import com.github.benmanes.caffeine.cache.CacheSpec.Expire;
import com.github.benmanes.caffeine.cache.CacheSpec.Implementation;
import com.github.benmanes.caffeine.cache.CacheSpec.Listener;
import com.github.benmanes.caffeine.cache.CacheSpec.Loader;
import com.github.benmanes.caffeine.cache.CacheSpec.Maximum;
import com.github.benmanes.caffeine.cache.CacheSpec.Population;
import com.github.benmanes.caffeine.cache.CacheSpec.ReferenceType;
import com.github.benmanes.caffeine.cache.CacheSpec.StartTime;
import com.github.benmanes.caffeine.cache.CacheSpec.Stats;
import com.github.benmanes.caffeine.testing.Int;
import com.google.common.base.Splitter;
import com.google.common.collect.ArrayListMultimap;
import com.google.common.collect.Maps;
import com.google.common.collect.Multimaps;
import com.google.common.collect.Range;
import com.google.errorprone.annotations.Var;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * The test cases for caches that support an expiration policy.
 *
 * @author ben.manes@gmail.com (Ben Manes)
 */
@CheckMaxLogLevel(TRACE)
final class ExpirationTest {

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, implementation = Implementation.Caffeine,
      compute = Compute.ASYNC, keys = ReferenceType.STRONG, values = ReferenceType.STRONG,
      stats = Stats.DISABLED, maximumSize = Maximum.DISABLED, weigher = CacheWeigher.DISABLED,
      loader = Loader.DISABLED, executor = CacheExecutor.DIRECT,
      removalListener = Listener.MOCKITO, evictionListener = Listener.DISABLED,
      expiry = CacheExpiry.DISABLED, expireAfterAccess = Expire.ONE_MINUTE,
      expireAfterWrite = Expire.DISABLED, refreshAfterWrite = Expire.DISABLED)
  void expireAfterAccess_removalListener_removesScanTail(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var keys = context.absentKeys().iterator();
    Int a = keys.next();
    Int b = keys.next();
    Int c = keys.next();
    Int d = keys.next();

    // In-flight loads are the entries that the scan moves behind its tail rather than stopping at
    var loadB = new CompletableFuture<Int>();
    var loadC = new CompletableFuture<Int>();
    doAnswer(invocation -> {
      Int key = invocation.getArgument(0);
      RemovalCause cause = invocation.getArgument(2);
      if (a.equals(key) && (cause == EXPIRED)) {
        cache.synchronous().invalidate(d);
        cache.synchronous().cleanUp();
      }
      return null;
    }).when(context.removalListener()).onRemoval(any(), any(), any());

    cache.put(a, a.toFuture());
    context.ticker().advance(Duration.ofSeconds(30));
    cache.put(b, loadB);
    cache.put(c, loadC);
    context.ticker().advance(Duration.ofSeconds(15));
    cache.put(d, d.toFuture());
    context.ticker().advance(Duration.ofSeconds(16));
    var cleanup = CompletableFuture.runAsync(cache.synchronous()::cleanUp, executor);
    try {
      await().until(cleanup::isDone);
    } catch (RuntimeException | Error failure) {
      if (!cleanup.isDone()) {
        try {
          // Release a scan stuck reordering the in-flight entries by completing them
          loadB.complete(b);
          loadC.complete(c);
          await().until(cleanup::isDone);
        } catch (RuntimeException | Error recoveryFailure) {
          failure.addSuppressed(recoveryFailure);
        }
      }
      throw failure;
    }
    cleanup.join();
    loadB.complete(b);
    loadC.complete(c);

    assertThat(cache).containsExactlyEntriesIn(Map.of(b, b, c, c));
    verify(context.removalListener()).onRemoval(a, a, EXPIRED);
    verify(context.removalListener()).onRemoval(d, d, EXPLICIT);
    verifyNoMoreInteractions(context.removalListener());

    context.ticker().advance(Duration.ofSeconds(61));
    cache.synchronous().cleanUp();
    assertThat(cache).isEmpty();
    verify(context.removalListener()).onRemoval(b, b, EXPIRED);
    verify(context.removalListener()).onRemoval(c, c, EXPIRED);
    verifyNoMoreInteractions(context.removalListener());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, implementation = Implementation.Caffeine,
      compute = Compute.ASYNC, keys = ReferenceType.STRONG, values = ReferenceType.STRONG,
      stats = Stats.DISABLED, maximumSize = Maximum.DISABLED, weigher = CacheWeigher.DISABLED,
      loader = Loader.DISABLED, executor = CacheExecutor.DIRECT,
      removalListener = Listener.MOCKITO, evictionListener = Listener.DISABLED,
      expiry = CacheExpiry.DISABLED, mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE },
      expireAfterAccess = { Expire.DISABLED, Expire.ONE_MINUTE },
      expireAfterWrite = { Expire.DISABLED, Expire.ONE_MINUTE },
      refreshAfterWrite = Expire.DISABLED)
  void expire_removalListener_renewsScanSuccessors(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var keys = context.absentKeys().iterator();
    Int a = keys.next();
    Int b = keys.next();
    Int c = keys.next();
    Int d = keys.next();

    // The listener renews the scan's successors as in-flight loads, which the scan moves behind its
    // tail rather than stopping at
    var loadB = new CompletableFuture<Int>();
    var loadC = new CompletableFuture<Int>();
    doAnswer(invocation -> {
      Int key = invocation.getArgument(0);
      RemovalCause cause = invocation.getArgument(2);
      if (a.equals(key) && (cause == EXPIRED)) {
        cache.put(b, loadB);
        cache.put(c, loadC);
        cache.synchronous().cleanUp();
      }
      return null;
    }).when(context.removalListener()).onRemoval(any(), any(), any());

    cache.put(a, a.toFuture());
    context.ticker().advance(Duration.ofSeconds(30));
    cache.put(b, b.toFuture());
    cache.put(c, c.toFuture());
    context.ticker().advance(Duration.ofSeconds(15));
    cache.put(d, d.toFuture());
    context.ticker().advance(Duration.ofSeconds(16));
    var cleanup = CompletableFuture.runAsync(cache.synchronous()::cleanUp, executor);
    try {
      await().until(cleanup::isDone);
    } catch (RuntimeException | Error failure) {
      if (!cleanup.isDone()) {
        try {
          // Release a scan stuck reordering the renewed entries by completing their loads
          loadB.complete(b);
          loadC.complete(c);
          await().until(cleanup::isDone);
        } catch (RuntimeException | Error recoveryFailure) {
          failure.addSuppressed(recoveryFailure);
        }
      }
      throw failure;
    }
    cleanup.join();
    loadB.complete(b);
    loadC.complete(c);

    assertThat(cache).containsExactlyEntriesIn(Map.of(b, b, c, c, d, d));
    verify(context.removalListener()).onRemoval(a, a, EXPIRED);
    verifyNoMoreInteractions(context.removalListener());

    context.ticker().advance(Duration.ofSeconds(61));
    cache.synchronous().cleanUp();
    assertThat(cache).isEmpty();
    verify(context.removalListener()).onRemoval(b, b, EXPIRED);
    verify(context.removalListener()).onRemoval(c, c, EXPIRED);
    verify(context.removalListener()).onRemoval(d, d, EXPIRED);
    verifyNoMoreInteractions(context.removalListener());
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.IMMEDIATELY},
      expireAfterWrite = {Expire.DISABLED, Expire.IMMEDIATELY},
      expiryTime = Expire.IMMEDIATELY, population = Population.EMPTY,
      evictionListener = { Listener.CONSUMING, Listener.DISABLED, Listener.REJECTING })
  void expire_zero(Cache<Int, Int> cache, CacheContext context) {
    cache.put(context.absentKey(), context.absentValue());
    if (context.isZeroWeighted() && context.isGuava()) {
      // Guava translates to maximumSize=0, which won't evict
      assertThat(cache).hasSize(1);
      assertThat(context).notifications().isEmpty();
    } else {
      runVariableExpiration(context);
      assertThat(cache).isEmpty();
      assertThat(context).notifications().withCause(EXPIRED)
          .contains(context.absentKey(), context.absentValue())
          .exclusively();
    }
  }

  @ParameterizedTest
  @CacheSpec(population = {Population.EMPTY, Population.FULL}, removalListener = Listener.CONSUMING,
      mustExpireWithAnyOf = {AFTER_ACCESS, AFTER_WRITE, VARIABLE}, expiryTime = Expire.ONE_MINUTE,
      expiry = {CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS},
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void expire_inFlight_nonBlocking(AsyncCache<Int, Int> cache, CacheContext context) {
    var stuck = new CompletableFuture<Int>();
    cache.put(context.absentKey(), stuck);

    context.ticker().advance(Duration.ofMinutes(2));
    cache.synchronous().cleanUp();

    assertThat(cache).containsExactlyEntriesIn(Map.of(context.absentKey(), stuck));
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
    stuck.complete(context.absentValue());
  }

  @ParameterizedTest
  @CacheSpec(population = {Population.EMPTY, Population.FULL}, removalListener = Listener.CONSUMING,
      mustExpireWithAnyOf = {AFTER_ACCESS, AFTER_WRITE, VARIABLE}, expiryTime = Expire.ONE_MINUTE,
      expiry = {CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS},
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void expire_inFlight_nonBlocking_atHead(AsyncCache<Int, Int> cache, CacheContext context) {
    // An in-flight future at the head of a time ordered queue must not block the expiration of
    // trailing entries.
    cache.synchronous().invalidateAll();
    var stuck = new CompletableFuture<Int>();
    cache.put(context.absentKey(), stuck);
    cache.synchronous().putAll(context.original());

    context.ticker().advance(Duration.ofMinutes(2));
    cache.synchronous().cleanUp();

    assertThat(cache).containsExactlyEntriesIn(Map.of(context.absentKey(), stuck));
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original());
    stuck.complete(context.absentValue());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, removalListener = Listener.CONSUMING,
      mustExpireWithAnyOf = {AFTER_ACCESS, AFTER_WRITE, VARIABLE}, expiryTime = Expire.ONE_MINUTE,
      expiry = {CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS},
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void expire_inFlight_nonBlocking_atHead_multiple(
      AsyncCache<Int, Int> cache, CacheContext context) {
    // Multiple in-flight futures form a contiguous prefix at the deque head, and the scan must move
    // past all of them with successive moveToBack calls. This catches a rewrite of the loop
    // boundary or of the next capture that skips the second and later in-flight entries.
    var stuck = new HashMap<Int, CompletableFuture<Int>>();
    var completed = new HashMap<Int, Int>();
    @Var int i = 0;
    for (var entry : context.absent().entrySet()) {
      if (i++ < 3) {
        var future = new CompletableFuture<Int>();
        stuck.put(entry.getKey(), future);
        cache.put(entry.getKey(), future);
      } else {
        completed.put(entry.getKey(), entry.getValue());
        cache.put(entry.getKey(), entry.getValue().toFuture());
      }
    }

    context.ticker().advance(Duration.ofMinutes(2));
    cache.synchronous().cleanUp();

    assertThat(cache.synchronous()).hasSize(stuck.size());
    stuck.forEach((key, future) -> assertThat(cache).containsEntry(key, future));
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(completed).exclusively();
    stuck.values().forEach(f -> f.complete(context.absentValue()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.IMMEDIATELY},
      expireAfterWrite = {Expire.DISABLED, Expire.IMMEDIATELY},
      expiryTime = Expire.IMMEDIATELY, population = Population.EMPTY,
      evictionListener = Listener.REJECTING, weigher = CacheWeigher.DISABLED)
  void expire_evictionListener_failure(Cache<Int, Int> cache, CacheContext context) {
    cache.put(context.absentKey(), context.absentValue());
    runVariableExpiration(context);
    assertThat(cache).isEmpty();

    assertThat(context).evictionNotifications().hasSize(1);
    assertThat(logEvents()
        .withMessage("Exception thrown by eviction listener")
        .withThrowable(RejectedExecutionException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      expiryTime = Expire.ONE_MINUTE, population = Population.EMPTY,
      evictionListener = Listener.MOCKITO, weigher = CacheWeigher.DISABLED)
  void expire_evictionListener_interrupted(Cache<Int, Int> cache, CacheContext context) {
    // The listener's failure is logged rather than propagated, so a non-Java listener's
    // InterruptedException must restore the interrupt status of the thread it ran on
    doAnswer(invocation -> { throw uncheckedThrow(new InterruptedException()); })
        .when(context.evictionListener()).onRemoval(any(), any(), any());
    cache.put(context.absentKey(), context.absentValue());
    context.ticker().advance(Duration.ofMinutes(2));
    try {
      cache.put(context.absentKey(), context.absentValue());
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
    assertThat(logEvents()
        .withMessage("Exception thrown by eviction listener")
        .withThrowable(InterruptedException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, scheduler = CacheScheduler.MOCKITO,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE})
  void schedule(Cache<Int, Int> cache, CacheContext context) {
    when(context.scheduler().schedule(eq(context.executor()), any(), anyLong(),
        eq(TimeUnit.NANOSECONDS))).then(invocation -> DisabledFuture.instance());

    cache.put(context.absentKey(), context.absentValue());

    long minError = TimeUnit.MINUTES.toNanos(1) - TOLERANCE;
    long maxError = TimeUnit.MINUTES.toNanos(1) + TOLERANCE;
    var task1 = ArgumentCaptor.forClass(Runnable.class);
    var delay1 = ArgumentCaptor.forClass(long.class);

    verify(context.scheduler()).schedule(any(), task1.capture(), delay1.capture(), any());
    assertThat(delay1.getValue()).isIn(Range.closed(minError, maxError));
    var duration = Duration.ofNanos(delay1.getValue());

    context.ticker().advance(duration);
    task1.getValue().run();

    if (context.expiresVariably()) {
      var task2 = ArgumentCaptor.forClass(Runnable.class);
      var delay2 = ArgumentCaptor.forClass(long.class);
      verify(context.scheduler(), times(2))
          .schedule(any(), task2.capture(), delay2.capture(), any());

      // scheduled a timerWheel cascade, run next schedule
      assertThat(delay2.getAllValues()).hasSize(2);
      context.ticker().advance(duration);
      task2.getValue().run();
    }

    assertThat(cache).isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, scheduler = CacheScheduler.MOCKITO,
      mustExpireWithAnyOf = VARIABLE, expiry = CacheExpiry.WRITE, expiryTime = Expire.ONE_MINUTE)
  void setExpiresAfter_reschedules(Cache<Int, Int> cache, CacheContext context) {
    when(context.scheduler().schedule(any(), any(), anyLong(), any()))
        .then(invocation -> DisabledFuture.instance());
    cache.put(context.absentKey(), context.absentValue());

    var delay1 = ArgumentCaptor.forClass(long.class);
    verify(context.scheduler()).schedule(any(), any(), delay1.capture(), any());

    // Shortening the expiry must re-arm the scheduler through the lossless write path so the
    // entry is evicted at the new, sooner deadline rather than the original one.
    cache.policy().expireVariably().orElseThrow()
        .setExpiresAfter(context.absentKey(), 1, TimeUnit.SECONDS);

    var delay2 = ArgumentCaptor.forClass(long.class);
    verify(context.scheduler(), times(2)).schedule(any(), any(), delay2.capture(), any());
    assertThat(delay2.getValue()).isLessThan(delay1.getValue());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, scheduler = CacheScheduler.MOCKITO,
      executor = CacheExecutor.DIRECT, mustExpireWithAnyOf = VARIABLE,
      expiry = CacheExpiry.CREATE, expiryTime = Expire.ONE_MINUTE,
      maximumSize = Maximum.DISABLED, keys = ReferenceType.STRONG, values = ReferenceType.STRONG,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX,
          StartTime.ONE_MINUTE_BEFORE_ZERO})
  @SuppressWarnings("CheckReturnValue")
  void schedule_spentBudget_overdueBucket(Cache<Int, Int> cache, CacheContext context) {
    when(context.scheduler().schedule(any(), any(), anyLong(), any()))
        .then(invocation -> new CompletableFuture<>());
    var policy = cache.policy().expireVariably().orElseThrow();
    for (int i = 0; i <= BoundedLocalCache.EXPIRATION_THRESHOLD; i++) {
      policy.put(Int.valueOf(i), Int.valueOf(i), 1, TimeUnit.MINUTES);
    }
    policy.put(context.absentKey(), context.absentValue(), 1, TimeUnit.HOURS);

    var task1 = ArgumentCaptor.forClass(Runnable.class);
    verify(context.scheduler()).schedule(any(), task1.capture(), anyLong(), any());

    // The fire flushes the minute's bucket whole, which spends the budget, so the hour's entry is
    // overdue when the next fire is scheduled and must not wait for its bucket's original time
    context.ticker().advance(Duration.ofHours(2));
    task1.getValue().run();

    var task2 = ArgumentCaptor.forClass(Runnable.class);
    var delay2 = ArgumentCaptor.forClass(long.class);
    verify(context.scheduler(), times(2)).schedule(any(), task2.capture(), delay2.capture(), any());
    assertThat(delay2.getValue()).isAtMost(TOLERANCE);
    context.ticker().advance(Duration.ofNanos(delay2.getValue()));
    task2.getValue().run();
    assertThat(cache).isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, scheduler = CacheScheduler.MOCKITO,
      executor = CacheExecutor.DIRECT, removalListener = Listener.MOCKITO,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE }, expiry = CacheExpiry.DISABLED,
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      maximumSize = Maximum.DISABLED, keys = ReferenceType.STRONG, values = ReferenceType.STRONG)
  void schedule_writeDuringCycle_nextExpiration(Cache<Int, Int> cache, CacheContext context) {
    // The listener's write stands in for a concurrent write landing while the cycle runs
    doAnswer(invocation -> {
      cache.put(context.absentKey(), context.absentValue());
      return null;
    }).when(context.removalListener()).onRemoval(any(), any(), any());
    when(context.scheduler().schedule(any(), any(), anyLong(), any()))
        .then(invocation -> new CompletableFuture<>());

    cache.put(Int.valueOf(1), Int.valueOf(1));
    context.ticker().advance(Duration.ofSeconds(50));
    cache.put(Int.valueOf(2), Int.valueOf(2));

    var task = ArgumentCaptor.forClass(Runnable.class);
    verify(context.scheduler()).schedule(any(), task.capture(), anyLong(), any());

    // The fire expires the first entry and no step reaches its limit, so the next fire waits for
    // the second entry rather than coming at once
    context.ticker().advance(Duration.ofSeconds(11));
    task.getValue().run();

    long expected = TimeUnit.SECONDS.toNanos(49);
    var delay = ArgumentCaptor.forClass(long.class);
    verify(context.scheduler(), times(2)).schedule(any(), any(), delay.capture(), any());
    assertThat(delay.getValue()).isIn(Range.closed(expected - TOLERANCE, expected + TOLERANCE));
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, scheduler = CacheScheduler.MOCKITO,
      executor = CacheExecutor.DIRECT, removalListener = Listener.CONSUMING,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE }, expiry = CacheExpiry.DISABLED,
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      maximumSize = Maximum.DISABLED, keys = ReferenceType.STRONG, values = ReferenceType.STRONG)
  void setExpiresAfter_duringSnapshot_expiresAtOnce(Cache<Int, Int> cache, CacheContext context) {
    when(context.scheduler().schedule(any(), any(), anyLong(), any()))
        .then(invocation -> new CompletableFuture<>());
    cache.put(context.absentKey(), context.absentValue());
    context.ticker().advance(Duration.ofSeconds(30));

    // A snapshot holds the eviction lock after its maintenance while another thread shortens the
    // duration to one that the entry has already outlived
    var inSnapshot = new CompletableFuture<Boolean>();
    var release = new CompletableFuture<Boolean>();
    var snapshot = CompletableFuture.supplyAsync(() -> {
      var policy = cache.policy().expireAfterWrite()
          .or(() -> cache.policy().expireAfterAccess()).orElseThrow();
      return policy.oldest(entries -> {
        inSnapshot.complete(true);
        return release.orTimeout(10, TimeUnit.SECONDS).join();
      });
    }, executor);
    await().until(inSnapshot::isDone);

    var shortener = new AtomicReference<Thread>();
    var shorten = CompletableFuture.runAsync(() -> {
      shortener.set(Thread.currentThread());
      cache.policy().expireAfterAccess().ifPresent(policy ->
          policy.setExpiresAfter(Duration.ofSeconds(10)));
      cache.policy().expireAfterWrite().ifPresent(policy ->
          policy.setExpiresAfter(Duration.ofSeconds(10)));
    }, executor);
    await().until(() -> {
      var thread = shortener.get();
      return shorten.isDone()
          || ((thread != null) && (thread.getState() != Thread.State.RUNNABLE));
    });
    release.complete(true);
    assertThat(shorten.orTimeout(10, TimeUnit.SECONDS)).succeedsWithNull();
    assertThat(snapshot).succeedsWith(true);

    // No further cache call is made, so only the setter itself can expire the entry
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.absentKey(), context.absentValue()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, scheduler = CacheScheduler.MOCKITO,
      executor = CacheExecutor.DIRECT, compute = Compute.ASYNC,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE }, expiry = CacheExpiry.DISABLED,
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      maximumSize = {Maximum.DISABLED, Maximum.UNREACHABLE}, weigher = CacheWeigher.DISABLED,
      keys = ReferenceType.STRONG, values = ReferenceType.STRONG, stats = Stats.DISABLED,
      loader = Loader.DISABLED, removalListener = Listener.DISABLED,
      evictionListener = Listener.DISABLED, startTime = {StartTime.RANDOM,
          StartTime.ONE_MINUTE_FROM_MAX, StartTime.ONE_MINUTE_BEFORE_ZERO})
  void schedule_asyncCompletion_nextExpiration(AsyncCache<Int, Int> cache, CacheContext context) {
    when(context.scheduler().schedule(any(), any(), anyLong(), any()))
        .then(invocation -> new CompletableFuture<>());
    var keys = context.absentKeys().iterator();
    Int k0 = keys.next();
    Int k1 = keys.next();
    Int k2 = keys.next();
    var f1 = new CompletableFuture<Int>();
    cache.put(k0, k0.toFuture());
    context.ticker().advance(Duration.ofSeconds(30));
    cache.put(k1, f1);
    cache.put(k2, k2.toFuture());
    cache.synchronous().cleanUp();

    // Dependents run newest first, so this stage's cycle runs before the completion handler dates
    // k1, and the next fire must wait for k2 rather than a full duration. The pending fire is
    // overdue by then, so the cycle reschedules rather than keeping it.
    context.ticker().advance(Duration.ofSeconds(31));
    var policy = cache.synchronous().policy();
    var hook = f1.thenRun(() -> {
      assertThat(policy.expireAfterAccess().flatMap(expiration -> expiration.ageOf(k1))).isEmpty();
      assertThat(policy.expireAfterWrite().flatMap(expiration -> expiration.ageOf(k1))).isEmpty();
      cache.synchronous().cleanUp();

      // Write times are even, so an odd clock leaves the delay a nanosecond short
      long expected = TimeUnit.SECONDS.toNanos(29);
      var delay = ArgumentCaptor.forClass(long.class);
      verify(context.scheduler(), atLeast(1)).schedule(any(), any(), delay.capture(), any());
      assertThat(delay.getValue()).isIn(Range.closed(expected - 1, expected));
    });
    var completion = CompletableFuture.runAsync(() -> f1.complete(k1), executor);
    await().until(completion::isDone);
    assertThat(hook).succeedsWithNull();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, scheduler = CacheScheduler.MOCKITO,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE})
  void schedule_immediate(Cache<Int, Int> cache, CacheContext context) {
    when(context.scheduler().schedule(any(), any(), anyLong(), any())).then(invocation -> {
      invocation.<Runnable>getArgument(1).run();
      return new CompletableFuture<>();
    });

    cache.put(context.absentKey(), context.absentValue());
    verify(context.scheduler()).schedule(any(), any(), anyLong(), any());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, scheduler = CacheScheduler.MOCKITO,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE})
  void schedule_immediate_completed(Cache<Int, Int> cache, CacheContext context) {
    var invocations = new AtomicInteger();
    when(context.scheduler().schedule(any(), any(), anyLong(), any())).then(invocation -> {
      if (invocations.incrementAndGet() <= 10) {
        invocation.<Runnable>getArgument(1).run();
      }
      return CompletableFuture.completedFuture(null);
    });

    cache.put(context.absentKey(), context.absentValue());
    assertThat(invocations.get()).isEqualTo(2);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, scheduler = CacheScheduler.MOCKITO,
      mustExpireWithAnyOf = {AFTER_ACCESS, AFTER_WRITE, VARIABLE},
      expiry = {CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS},
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      removalListener = Listener.MOCKITO)
  void schedule_delay(Cache<Int, Duration> cache, CacheContext context) {
    var actualExpirationPeriods = new HashMap<Int, Duration>();
    Answer<@Nullable Void> onRemoval = invocation -> {
      Int key = invocation.getArgument(0);
      Duration value = invocation.getArgument(1);
      actualExpirationPeriods.put(key, Duration.ofNanos(context.ticker().read()).minus(value));
      return null;
    };
    var future1 = new CompletableFuture<@Nullable Void>();
    var future2 = new CompletableFuture<@Nullable Void>();
    var future3 = new CompletableFuture<@Nullable Void>();
    var original = new HashMap<Int, Duration>();
    doAnswer(onRemoval).when(context.removalListener()).onRemoval(any(), any(), any());
    when(context.scheduler().schedule(any(), any(), anyLong(), any()))
        .then(invocation -> future1)
        .then(invocation -> future2)
        .then(invocation -> future3);

    Int key1 = Int.valueOf(1);
    var value1 = Duration.ofNanos(context.ticker().read());
    original.put(key1, value1);
    cache.put(key1, value1);

    var insertDelay = Duration.ofMillis(10);
    context.ticker().advance(insertDelay);

    Int key2 = Int.valueOf(2);
    var value2 = Duration.ofNanos(context.ticker().read());
    original.put(key2, value2);
    cache.put(key2, value2);

    var delay1 = ArgumentCaptor.forClass(long.class);
    var task1 = ArgumentCaptor.forClass(Runnable.class);
    verify(context.scheduler()).schedule(any(), task1.capture(), delay1.capture(), any());
    var expireKey1 = Duration.ofNanos(1 + delay1.getValue()).minus(insertDelay);
    context.ticker().advance(expireKey1);
    task1.getValue().run();
    future1.complete(null);

    var delay2 = ArgumentCaptor.forClass(long.class);
    var task2 = ArgumentCaptor.forClass(Runnable.class);
    verify(context.scheduler(), times(2)).schedule(any(), task2.capture(), delay2.capture(), any());
    var expireKey2 = Duration.ofNanos(1 + delay2.getValue());
    context.ticker().advance(expireKey2);
    task2.getValue().run();
    future2.complete(null);

    if (context.expiresVariably()) {
      var task3 = ArgumentCaptor.forClass(Runnable.class);
      context.ticker().advance(Duration.ofNanos(TOLERANCE));
      verify(context.scheduler(), atLeast(2)).schedule(any(), task3.capture(), anyLong(), any());
      if (task3.getAllValues().size() > 2) {
        task3.getValue().run();
        future3.complete(null);
      }
    }

    var maxExpirationPeriod = context.expiryTime().duration().plusNanos(TOLERANCE);
    assertThat(actualExpirationPeriods.get(key1)).isAtMost(maxExpirationPeriod);
    assertThat(actualExpirationPeriods.get(key2)).isAtMost(maxExpirationPeriod);
    assertThat(actualExpirationPeriods).hasSize(original.size());
  }

  /* --------------- Cache --------------- */

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(implementation = Implementation.Caffeine, compute = Compute.SYNC,
      population = Population.SINGLETON, executor = CacheExecutor.DIRECT,
      expireAfterWrite = Expire.ONE_MINUTE)
  void get_expired_throwsInterruptedException(Cache<Int, Int> cache, CacheContext context) {
    // Checked exceptions from non-Java callbacks must restore interruption on expired reloads.
    context.ticker().advance(Duration.ofMinutes(2));
    var failure = new InterruptedException();
    try {
      var error = assertThrows(CompletionException.class, () -> cache.get(context.firstKey(),
          key -> { throw uncheckedThrow(failure); }));
      assertThat(error).hasCauseThat().isSameInstanceAs(failure);
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
    assertThat(cache).isEmpty();
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.WRITE },
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE})
  void get_writeTime(Cache<Int, Int> cache, CacheContext context) {
    var value = cache.get(context.absentKey(), k -> {
      context.ticker().advance(Duration.ofMinutes(5));
      return context.absentValue();
    });
    assertThat(cache).hasSize(1);
    assertThat(value).isEqualTo(context.absentValue());
    assertThat(cache).containsEntry(context.absentKey(), context.absentValue());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.MOCKITO },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void put_insert(Cache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(2));
    cache.put(context.firstKey(), context.absentValue());

    runVariableExpiration(context);
    assertThat(cache).hasSize(1);
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();

    if (context.expiryType() == CacheExpiry.MOCKITO) {
      verify(context.expiry()).expireAfterCreate(any(), any(), anyLong());
      verifyNoMoreInteractions(context.expiry());
    }
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.MOCKITO },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void put_replace(Cache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));

    cache.put(context.firstKey(), context.absentValue());
    cache.put(context.absentKey(), context.absentValue());
    context.clearRemovalNotifications(); // Ignore replacement notification
    if (context.expiryType() == CacheExpiry.MOCKITO) {
      verify(context.expiry()).expireAfterUpdate(
          eq(context.firstKey()), any(), anyLong(), anyLong());
      verify(context.expiry()).expireAfterCreate(eq(context.absentKey()), any(), anyLong());
      verifyNoMoreInteractions(context.expiry());
    }

    context.ticker().advance(Duration.ofSeconds(45));
    assertThat(cache).containsEntry(context.firstKey(), context.absentValue());
    assertThat(cache).containsEntry(context.absentKey(), context.absentValue());
    assertThat(cache).doesNotContainKey(context.middleKey());

    cache.cleanUp();
    assertThat(cache).hasSize(2);

    var expected = new HashMap<>(context.original());
    expected.remove(context.firstKey());
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(expected).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.COLLECTION, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = {AFTER_ACCESS, AFTER_WRITE, VARIABLE},
      expiry = {CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS},
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE})
  void put_weighted(Cache<Int, List<Int>> cache, CacheContext context) {
    var value = intern(List.of(context.absentValue()));
    cache.put(context.absentKey(), value);
    assertThat(context).hasWeightedSize(1);

    context.ticker().advance(Duration.ofMinutes(1));
    assertThat(context).hasWeightedSize(1);

    var newValue = intern(List.copyOf(context.absent().values()));
    cache.put(context.absentKey(), newValue);
    assertThat(context).hasWeightedSize(context.absent().size());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void putAll_insert(Cache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(2));
    cache.putAll(Map.of(context.firstKey(), context.absentValue(),
        context.middleKey(), context.absentValue(), context.lastKey(), context.absentValue()));

    assertThat(cache).hasSize(3);
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void putAll_replace(Cache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));

    cache.putAll(Map.of(
        context.firstKey(), context.absentValue(),
        context.absentKey(), context.absentValue()));
    context.clearRemovalNotifications(); // Ignore replacement notification

    context.ticker().advance(Duration.ofSeconds(45));
    assertThat(cache).containsEntry(context.firstKey(), context.absentValue());
    assertThat(cache).containsEntry(context.absentKey(), context.absentValue());
    assertThat(cache).doesNotContainKey(context.middleKey());

    cache.cleanUp();
    assertThat(cache).hasSize(2);

    var expected = new HashMap<>(context.original());
    expected.remove(context.firstKey());
    assertThat(context).notifications().withCause(EXPIRED).contains(expected).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void invalidate(Cache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(2));
    cache.invalidate(context.firstKey());

    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void invalidateAll_iterable(Cache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(2));
    cache.invalidateAll(context.firstMiddleLastKeys());

    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void invalidateAll_full(Cache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(1));
    cache.invalidateAll();

    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      expiryTime = Expire.ONE_MINUTE, startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void estimatedSize(Cache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(2));
    assertThat(cache).hasSize(context.initialSize());
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      expiryTime = Expire.ONE_MINUTE, startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void cleanUp(Cache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(2));
    cache.cleanUp();

    assertThat(cache).isEmpty();
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  /* --------------- LoadingCache --------------- */

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, loader = Loader.IDENTITY, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void refresh(LoadingCache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(2));
    Int key = context.firstKey();

    assertThat(cache.refresh(key)).succeedsWith(key);
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  /* --------------- AsyncCache --------------- */

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void getIfPresent_inFlight(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<@Nullable Int>();
    cache.put(context.absentKey(), future);
    assertThat(cache.getIfPresent(context.absentKey())).isSameInstanceAs(future);
    context.ticker().advance(Duration.ofMinutes(5));
    assertThat(cache.getIfPresent(context.absentKey())).isSameInstanceAs(future);
    context.ticker().advance(Duration.ofNanos(ASYNC_EXPIRY).plus(Duration.ofMinutes(5)));
    assertThat(cache.getIfPresent(context.absentKey())).isSameInstanceAs(future);
    future.complete(null);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      removalListener = Listener.CONSUMING, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void get(AsyncCache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(2));

    cache.get(context.firstKey(), k -> k).join();
    cache.get(context.middleKey(), k -> context.absentValue()).join();
    cache.get(context.lastKey(), (k, executor) -> context.absentValue().toFuture()).join();

    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.WRITE },
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE})
  void get_writeTime(AsyncCache<Int, Int> cache, CacheContext context) {
    Int key = context.absentKey();
    Int value = context.absentValue();

    cache.get(key, k -> {
      context.ticker().advance(Duration.ofMinutes(5));
      return value;
    }).join();
    assertThat(cache).hasSize(1);
    assertThat(cache).containsEntry(key, value);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, removalListener = Listener.CONSUMING,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE }, expiryTime = Expire.ONE_MINUTE,
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void get_async(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = cache.get(context.absentKey(), (k, e) -> new CompletableFuture<>());
    context.ticker().advance(Duration.ofMinutes(2));
    cache.synchronous().cleanUp();

    assertThat(context).notifications().isEmpty();
    future.complete(context.absentValue());
    context.ticker().advance(Duration.ofSeconds(30));
    assertThat(cache).containsEntry(context.absentKey(), future);

    context.ticker().advance(Duration.ofMinutes(1));
    assertThat(cache).doesNotContainKey(context.absentKey());

    cache.synchronous().cleanUp();
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.absentKey(), context.absentValue()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void get_inFlight(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<@Nullable Int>();
    cache.put(context.absentKey(), future);
    assertThat(cache.get(context.absentKey(), k -> k)).isSameInstanceAs(future);
    context.ticker().advance(Duration.ofMinutes(5));
    assertThat(cache.get(context.absentKey(), k -> k)).isSameInstanceAs(future);
    future.complete(null);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.SINGLETON, removalListener = Listener.CONSUMING,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
          startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void getAll(AsyncCache<Int, Int> cache, CacheContext context) {
    var keys = context.firstMiddleLastKeys();
    context.ticker().advance(Duration.ofMinutes(2));
    cache.getAll(context.firstMiddleLastKeys(),
        keysToLoad -> Maps.toMap(keysToLoad, identity())).join();

    var expected = Maps.toMap(keys, identity());
    assertThat(cache.getAll(keys, keysToLoad -> Maps.toMap(keysToLoad, identity())).join())
        .containsExactlyEntriesIn(expected).inOrder();
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void put_insert(AsyncCache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(2));
    cache.put(context.firstKey(), intern(context.absentValue().toFuture()));

    runVariableExpiration(context);
    assertThat(cache).hasSize(1);
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, removalListener = Listener.CONSUMING,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void put_insert_async(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<Int>();
    cache.put(context.absentKey(), future);
    context.ticker().advance(Duration.ofMinutes(2));
    cache.synchronous().cleanUp();

    assertThat(context).notifications().isEmpty();
    future.complete(context.absentValue());
    context.ticker().advance(Duration.ofSeconds(30));
    assertThat(cache).containsEntry(context.absentKey(), future);

    context.ticker().advance(Duration.ofMinutes(1));
    assertThat(cache).doesNotContainKey(context.absentKey());

    cache.synchronous().cleanUp();
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.absentKey(), context.absentValue()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void put_replace(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = context.absentValue().toFuture();
    context.ticker().advance(Duration.ofSeconds(30));

    cache.put(context.firstKey(), future);
    cache.put(context.absentKey(), future);
    context.clearRemovalNotifications(); // Ignore replacement notification

    context.ticker().advance(Duration.ofSeconds(45));
    assertThat(cache).containsEntry(context.firstKey(), context.absentValue());
    assertThat(cache).containsEntry(context.absentKey(), context.absentValue());
    assertThat(cache).doesNotContainKey(context.middleKey());

    cache.synchronous().cleanUp();
    assertThat(cache).hasSize(2);

    var expected = new HashMap<>(context.original());
    expected.remove(context.firstKey());
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(expected).exclusively();
  }

  /* --------------- Map --------------- */

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void isEmpty(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(2));
    assertThat(map.isEmpty()).isFalse();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void size(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(2));
    assertThat(map.size()).isEqualTo(context.initialSize());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void containsKey(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(2));
    assertThat(map.containsKey(context.firstKey())).isFalse();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void containsKey_inFlight(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<@Nullable Int>();
    cache.put(context.absentKey(), future);
    assertThat(cache.asMap().containsKey(context.absentKey())).isTrue();
    assertThat(cache.synchronous().asMap().containsKey(context.absentKey())).isFalse();
    context.ticker().advance(Duration.ofMinutes(5));
    assertThat(cache.asMap().containsKey(context.absentKey())).isTrue();
    assertThat(cache.synchronous().asMap().containsKey(context.absentKey())).isFalse();
    context.ticker().advance(Duration.ofNanos(ASYNC_EXPIRY).plus(Duration.ofMinutes(5)));
    assertThat(cache.asMap().containsKey(context.absentKey())).isTrue();
    assertThat(cache.synchronous().asMap().containsKey(context.absentKey())).isFalse();
    future.complete(null);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void containsValue(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(2));
    assertThat(map.containsValue(context.original().get(context.firstKey()))).isFalse();
  }

  @ParameterizedTest
  @SuppressWarnings("CollectionUndefinedEquality")
  @CacheSpec(population = Population.EMPTY, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void containsValue_inFlight(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<@Nullable Int>();
    cache.put(context.absentKey(), future);
    assertThat(cache.asMap().containsValue(future)).isTrue();
    context.ticker().advance(Duration.ofMinutes(5));
    assertThat(cache.asMap().containsValue(future)).isTrue();
    context.ticker().advance(Duration.ofNanos(ASYNC_EXPIRY).plus(Duration.ofMinutes(5)));
    assertThat(cache.asMap().containsValue(future)).isTrue();
    future.complete(null);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void clear(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(2));
    map.clear();

    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, removalListener = Listener.CONSUMING,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE }, expiryTime = Expire.ONE_MINUTE,
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void clear_inFlight(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<Int>();
    cache.put(context.absentKey(), future);
    context.ticker().advance(Duration.ofNanos(ASYNC_EXPIRY).plus(Duration.ofMinutes(5)));
    cache.asMap().clear();

    future.complete(context.absentValue());
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.absentKey(), context.absentValue()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE})
  void putIfAbsent(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));
    assertThat(map.putIfAbsent(context.firstKey(), context.absentValue()))
        .isEqualTo(context.original().get(context.firstKey()));

    context.ticker().advance(Duration.ofMinutes(2));
    assertThat(map.putIfAbsent(context.firstKey(), context.absentValue())).isNull();
  }

  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.COLLECTION, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE})
  void putIfAbsent_weighted(Map<Int, List<Int>> map, CacheContext context) {
    var value = intern(List.of(context.absentValue()));
    map.put(context.absentKey(), value);
    context.ticker().advance(Duration.ofMinutes(1));

    var newValue = intern(List.copyOf(context.absent().values()));
    map.putIfAbsent(context.absentKey(), newValue);
    assertThat(context).hasWeightedSize(context.absent().size());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void putIfAbsent_inFlight(AsyncCache<Int, Int> cache, CacheContext context) {
    var f1 = new CompletableFuture<Int>();
    var f2 = new CompletableFuture<Int>();
    cache.put(context.absentKey(), f1);
    assertThat(cache.asMap().putIfAbsent(context.absentKey(), f2)).isSameInstanceAs(f1);
    context.ticker().advance(Duration.ofNanos(ASYNC_EXPIRY).plus(Duration.ofMinutes(5)));
    assertThat(cache.asMap().putIfAbsent(context.absentKey(), f2)).isSameInstanceAs(f1);
    f1.complete(nullRef());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.MOCKITO },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void put_insert(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(2));
    assertThat(map.put(context.firstKey(), context.absentValue())).isNull();

    assertThat(map).hasSize(1);
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();

    if (context.expiryType() == CacheExpiry.MOCKITO) {
      verify(context.expiry()).expireAfterCreate(any(), any(), anyLong());
      verifyNoMoreInteractions(context.expiry());
    }
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.MOCKITO },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void put_replace(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));

    assertThat(map.put(context.firstKey(), context.absentValue())).isNotNull();
    assertThat(map.put(context.absentKey(), context.absentValue())).isNull();
    context.clearRemovalNotifications(); // Ignore replacement notification
    if (context.expiryType() == CacheExpiry.MOCKITO) {
      verify(context.expiry()).expireAfterUpdate(
          eq(context.firstKey()), any(), anyLong(), anyLong());
      verify(context.expiry()).expireAfterCreate(eq(context.absentKey()), any(), anyLong());
      verifyNoMoreInteractions(context.expiry());
    }

    context.ticker().advance(Duration.ofSeconds(45));
    assertThat(map).containsEntry(context.firstKey(), context.absentValue());
    assertThat(map).containsEntry(context.absentKey(), context.absentValue());
    assertThat(map).doesNotContainKey(context.middleKey());

    context.cleanUp();
    assertThat(map).hasSize(2);

    var expected = new HashMap<>(context.original());
    expected.remove(context.firstKey());
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(expected).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void put_inFlight(AsyncCache<Int, Int> cache, CacheContext context) {
    var f1 = new CompletableFuture<Int>();
    var f2 = new CompletableFuture<Int>();
    var f3 = new CompletableFuture<Int>();
    var f4 = new CompletableFuture<Int>();
    cache.put(context.absentKey(), f1);
    assertThat(cache.asMap().put(context.absentKey(), f2)).isSameInstanceAs(f1);
    context.ticker().advance(Duration.ofMinutes(5));
    assertThat(cache.asMap().put(context.absentKey(), f3)).isSameInstanceAs(f2);
    context.ticker().advance(Duration.ofNanos(ASYNC_EXPIRY).plus(Duration.ofMinutes(5)));
    assertThat(cache.asMap().put(context.absentKey(), f4)).isSameInstanceAs(f3);
    f4.complete(nullRef());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void replace(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(2));
    assertThat(map.replace(context.firstKey(), context.absentValue())).isNull();

    if (!map.isEmpty()) {
      context.cleanUp();
    }
    assertThat(map).isExhaustivelyEmpty();
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void replace_updated(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));
    assertThat(map.replace(context.firstKey(), context.absentValue())).isNotNull();
    context.ticker().advance(Duration.ofSeconds(45));

    context.cleanUp();
    assertThat(map).hasSize(1);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void replace_inFlight(AsyncCache<Int, Int> cache, CacheContext context) {
    var f1 = new CompletableFuture<Int>();
    var f2 = new CompletableFuture<Int>();
    var f3 = new CompletableFuture<Int>();
    var f4 = new CompletableFuture<Int>();
    cache.put(context.absentKey(), f1);
    assertThat(cache.asMap().replace(context.absentKey(), f2)).isSameInstanceAs(f1);
    context.ticker().advance(Duration.ofMinutes(5));
    assertThat(cache.asMap().replace(context.absentKey(), f3)).isSameInstanceAs(f2);
    context.ticker().advance(Duration.ofNanos(ASYNC_EXPIRY).plus(Duration.ofMinutes(5)));
    assertThat(cache.asMap().replace(context.absentKey(), f4)).isSameInstanceAs(f3);
    f4.complete(nullRef());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void replaceConditionally(Map<Int, Int> map, CacheContext context) {
    Int key = context.firstKey();
    context.ticker().advance(Duration.ofMinutes(2));
    assertThat(map.replace(key,
        requireNonNull(context.original().get(key)), context.absentValue())).isFalse();

    if (!map.isEmpty()) {
      context.cleanUp();
    }
    assertThat(map).isExhaustivelyEmpty();
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(compute = Compute.SYNC, population = Population.FULL,
      implementation = Implementation.Caffeine, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void replaceConditionally_expired_maintenance(Map<Int, Int> map, CacheContext context) {
    Int key = context.firstKey();
    context.ticker().advance(Duration.ofMinutes(2));
    assertThat(map.replace(key,
        requireNonNull(context.original().get(key)), context.absentValue())).isFalse();

    assertWithMessage("an expired entry did not schedule the maintenance cycle")
        .that(map).isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void replaceConditionally_updated(Map<Int, Int> map, CacheContext context) {
    Int key = context.firstKey();
    context.ticker().advance(Duration.ofSeconds(30));
    assertThat(map.replace(key,
        requireNonNull(context.original().get(key)), context.absentValue())).isTrue();
    context.ticker().advance(Duration.ofSeconds(45));

    context.cleanUp();
    assertThat(map).hasSize(1);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void replaceConditionally_inFlight(AsyncCache<Int, Int> cache, CacheContext context) {
    var f1 = new CompletableFuture<Int>();
    var f2 = new CompletableFuture<Int>();
    var f3 = new CompletableFuture<Int>();
    var f4 = new CompletableFuture<Int>();
    cache.put(context.absentKey(), f1);
    assertThat(cache.asMap().replace(context.absentKey(), f1, f2)).isTrue();
    context.ticker().advance(Duration.ofMinutes(5));
    assertThat(cache.asMap().replace(context.absentKey(), f2, f3)).isTrue();
    context.ticker().advance(Duration.ofNanos(ASYNC_EXPIRY).plus(Duration.ofMinutes(5)));
    assertThat(cache.asMap().replace(context.absentKey(), f3, f4)).isTrue();
    f4.complete(nullRef());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void remove(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(2));
    assertThat(map.remove(context.firstKey())).isNull();
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE})
  void remove_inFlight(AsyncCache<Int, Int> cache, CacheContext context) {
    var f1 = new CompletableFuture<Int>();
    cache.put(context.absentKey(), f1);
    assertThat(cache.asMap().remove(context.absentKey())).isSameInstanceAs(f1);

    var f2 = new CompletableFuture<Int>();
    cache.put(context.absentKey(), f2);
    context.ticker().advance(Duration.ofMinutes(5));
    assertThat(cache.asMap().remove(context.absentKey())).isSameInstanceAs(f2);

    var f3 = new CompletableFuture<Int>();
    cache.put(context.absentKey(), f3);
    context.ticker().advance(Duration.ofNanos(ASYNC_EXPIRY).plus(Duration.ofMinutes(5)));
    assertThat(cache.asMap().remove(context.absentKey())).isSameInstanceAs(f3);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void removeConditionally(Map<Int, Int> map, CacheContext context) {
    Int key = context.firstKey();
    context.ticker().advance(Duration.ofMinutes(2));
    assertThat(map.remove(key, context.original().get(key))).isFalse();

    if (!map.isEmpty()) {
      context.cleanUp();
    }
    assertThat(map).isExhaustivelyEmpty();
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE})
  void removeConditionally_inFlight(AsyncCache<Int, Int> cache, CacheContext context) {
    var f1 = new CompletableFuture<Int>();
    cache.put(context.absentKey(), f1);
    assertThat(cache.asMap().remove(context.absentKey(), f1)).isTrue();

    var f2 = new CompletableFuture<Int>();
    cache.put(context.absentKey(), f2);
    context.ticker().advance(Duration.ofMinutes(5));
    assertThat(cache.asMap().remove(context.absentKey(), f2)).isTrue();

    var f3 = new CompletableFuture<Int>();
    cache.put(context.absentKey(), f3);
    context.ticker().advance(Duration.ofNanos(ASYNC_EXPIRY).plus(Duration.ofMinutes(5)));
    assertThat(cache.asMap().remove(context.absentKey(), f3)).isTrue();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.MOCKITO },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void computeIfAbsent_prescreen(Map<Int, Int> map, CacheContext context) {
    Int key = context.firstKey();
    context.ticker().advance(Duration.ofMinutes(2));
    var result = map.computeIfAbsent(key, k -> context.absentValue());
    assertThat(result).isEqualTo(context.absentValue());

    assertThat(map).hasSize(1);
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();

    if (context.expiryType() == CacheExpiry.MOCKITO) {
      verify(context.expiry()).expireAfterCreate(any(), any(), anyLong());
      verifyNoMoreInteractions(context.expiry());
    }
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, maximumSize = Maximum.FULL,
      expiryTime = Expire.ONE_MINUTE, mustExpireWithAnyOf = {AFTER_ACCESS, AFTER_WRITE, VARIABLE},
      expiry = {CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS},
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void computeIfAbsent_expiresInCompute(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(2));

    assertThat(map.computeIfAbsent(context.firstKey(), k -> null)).isNull();
    assertThat(context.cache()).whenCleanedUp().isEmpty();
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, maximumSize = Maximum.FULL,
      weigher = CacheWeigher.COLLECTION, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = {AFTER_ACCESS, AFTER_WRITE, VARIABLE},
      expiry = {CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS},
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE})
  void computeIfAbsent_weighted(Map<Int, List<Int>> map, CacheContext context) {
    var value = intern(List.of(context.absentValue()));
    map.put(context.absentKey(), value);
    context.ticker().advance(Duration.ofMinutes(1));

    var newValue = intern(List.copyOf(context.absent().values()));
    map.computeIfAbsent(context.absentKey(), k -> newValue);
    assertThat(context).hasWeightedSize(context.absent().size());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.WRITE },
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE})
  void computeIfAbsent_writeTime(Map<Int, Int> map, CacheContext context) {
    Int key = context.absentKey();
    Int value = context.absentValue();

    map.computeIfAbsent(key, k -> {
      context.ticker().advance(Duration.ofMinutes(5));
      return value;
    });
    assertThat(map).hasSize(1);
    assertThat(map).containsKey(key);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.ACCESS, CacheExpiry.WRITE },
      expireAfterAccess = { Expire.DISABLED, Expire.ONE_MINUTE },
      expireAfterWrite = { Expire.DISABLED, Expire.ONE_MINUTE },
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void computeIfAbsent_error(Cache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(2));
    assertThrows(IllegalStateException.class, () -> {
      cache.asMap().computeIfAbsent(context.firstKey(),
          key -> { throw new IllegalStateException(); });
    });
    assertThat(cache.policy().expireAfterAccess()
        .flatMap(policy -> policy.ageOf(context.firstKey()))).isEmpty();
    assertThat(cache.policy().expireAfterWrite()
        .flatMap(policy -> policy.ageOf(context.firstKey()))).isEmpty();
    assertThat(cache.policy().expireVariably()
        .flatMap(policy -> policy.getExpiresAfter(context.firstKey()))).isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, maximumSize = Maximum.FULL,
      weigher = CacheWeigher.MOCKITO, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = {AFTER_ACCESS, AFTER_WRITE, VARIABLE},
      expiry = {CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS},
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      evictionListener = Listener.CONSUMING)
  void computeIfAbsent_weigherFails_expired(Cache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofHours(1));
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    assertThrows(IllegalStateException.class, () ->
        cache.asMap().computeIfAbsent(context.firstKey(), identity()));

    assertThat(cache.asMap()).doesNotContainKey(context.firstKey());
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.firstKey(), context.original().get(context.firstKey()));
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.MOCKITO },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE})
  void computeIfAbsent_inFlight(AsyncCache<Int, Int> cache, CacheContext context) {
    var f1 = new CompletableFuture<Int>();
    cache.put(context.absentKey(), f1);
    assertThat(cache.asMap().computeIfAbsent(
        context.absentKey(), key -> null)).isSameInstanceAs(f1);
    context.ticker().advance(Duration.ofMinutes(5));
    assertThat(cache.asMap().computeIfAbsent(
        context.absentKey(), key -> null)).isSameInstanceAs(f1);
    context.ticker().advance(Duration.ofNanos(ASYNC_EXPIRY).plus(Duration.ofMinutes(5)));
    assertThat(cache.asMap().computeIfAbsent(
        context.absentKey(), key -> null)).isSameInstanceAs(f1);
    f1.complete(nullRef());

    if (context.expiryType() == CacheExpiry.MOCKITO) {
      verifyNoInteractions(context.expiry());
    }
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.MOCKITO },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void computeIfPresent_prescreen(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(2));
    assertThat(map.computeIfPresent(context.firstKey(), (k, v) -> {
      throw new AssertionError("Should never be called");
    })).isNull();

    assertThat(map).isExhaustivelyEmpty();
    if (context.isGuava()) {
      context.cleanUp();
    }

    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();

    if (context.expiryType() == CacheExpiry.MOCKITO) {
      verifyNoInteractions(context.expiry());
    }
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, maximumSize = Maximum.FULL,
      expiryTime = Expire.ONE_MINUTE, mustExpireWithAnyOf = {AFTER_ACCESS, AFTER_WRITE, VARIABLE},
      expiry = {CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS},
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void computeIfPresent_expiresInCompute(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(59));
    context.ticker().setAutoIncrementStep(Duration.ofSeconds(1));

    assertThat(map.computeIfPresent(context.firstKey(), (k, v) -> {
      throw new AssertionError("Should never be called");
    })).isNull();
    assertThat(context.cache()).whenCleanedUp().isEmpty();
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.WRITE },
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE})
  void computeIfPresent_writeTime(Map<Int, Int> map, CacheContext context) {
    Int key = context.firstKey();
    Int value = context.absentValue();

    map.computeIfPresent(key, (k, v) -> {
      context.ticker().advance(Duration.ofMinutes(5));
      return value;
    });
    context.cleanUp();
    assertThat(map).hasSize(1);
    assertThat(map).containsKey(key);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, compute = Compute.SYNC,
      expiryTime = Expire.ONE_MINUTE, mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.ACCESS, CacheExpiry.WRITE })
  void computeIfPresent_error(Cache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));
    var access = cache.policy().expireAfterAccess()
        .flatMap(policy -> policy.ageOf(context.firstKey()));
    var write = cache.policy().expireAfterWrite()
        .flatMap(policy -> policy.ageOf(context.firstKey()));
    var variable = cache.policy().expireVariably()
        .flatMap(policy -> policy.getExpiresAfter(context.firstKey()));
    assertThrows(IllegalStateException.class, () -> {
      cache.asMap().computeIfPresent(context.firstKey(),
          (key, value) -> { throw new IllegalStateException(); });
    });

    assertThat(access).isEqualTo(cache.policy().expireAfterAccess()
        .flatMap(policy -> policy.ageOf(context.firstKey())));
    assertThat(write).isEqualTo(cache.policy().expireAfterWrite()
        .flatMap(policy -> policy.ageOf(context.firstKey())));
    assertThat(variable).isEqualTo(cache.policy().expireVariably()
        .flatMap(policy -> policy.getExpiresAfter(context.firstKey())));
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.MOCKITO },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE})
  void computeIfPresent_inFlight(
      AsyncCache<Int, @Nullable Int> cache, CacheContext context) {
    var f1 = new CompletableFuture<@Nullable Int>();
    var f2 = new CompletableFuture<@Nullable Int>();
    cache.put(context.absentKey(), f1);
    cache.asMap().computeIfPresent(context.absentKey(), (k, f) -> {
      assertThat(f).isSameInstanceAs(f1);
      return f2;
    });

    var f3 = new CompletableFuture<@Nullable Int>();
    context.ticker().advance(Duration.ofMinutes(5));
    cache.asMap().computeIfPresent(context.absentKey(), (k, f) -> {
      assertThat(f).isSameInstanceAs(f2);
      return f3;
    });

    var f4 = new CompletableFuture<@Nullable Int>();
    context.ticker().advance(Duration.ofNanos(ASYNC_EXPIRY).plus(Duration.ofMinutes(5)));
    assertThat(cache.asMap().computeIfPresent(context.absentKey(), (k, f) -> {
      assertThat(f).isSameInstanceAs(f3);
      return f4;
    })).isSameInstanceAs(f4);
    f4.complete(null);

    if (context.expiryType() == CacheExpiry.MOCKITO) {
      verifyNoInteractions(context.expiry());
    }
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.MOCKITO },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void compute(Map<Int, Int> map, CacheContext context) {
    Int key = context.firstKey();
    Int value = context.absentValue();
    context.ticker().advance(Duration.ofMinutes(2));
    assertThat(map.compute(key, (k, v) -> {
      assertThat(v).isNull();
      return value;
    })).isEqualTo(value);

    var evicted = ArrayListMultimap.<Int, Int>create();
    var difference = Maps.difference(context.original(), map);
    evicted.putAll(Multimaps.forMap(difference.entriesOnlyOnRight()));
    evicted.putAll(Multimaps.forMap(difference.entriesOnlyOnLeft()));
    evicted.put(key, requireNonNull(context.original().get(key)));

    assertThat(evicted).hasSize(context.original().size() - map.size() + 1);
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(evicted.entries())
        .exclusively();

    if (context.expiryType() == CacheExpiry.MOCKITO) {
      verify(context.expiry()).expireAfterCreate(any(), any(), anyLong());
      verifyNoMoreInteractions(context.expiry());
    }
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, maximumSize = Maximum.FULL,
      weigher = CacheWeigher.COLLECTION, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = {AFTER_ACCESS, AFTER_WRITE, VARIABLE},
      expiry = {CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS},
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE})
  void compute_weighted(Map<Int, List<Int>> map, CacheContext context) {
    var value = intern(List.of(context.absentValue()));
    map.put(context.absentKey(), value);
    context.ticker().advance(Duration.ofMinutes(1));

    var newValue = intern(List.copyOf(context.absent().values()));
    map.compute(context.absentKey(), (k, v) -> newValue);
    assertThat(context).hasWeightedSize(context.absent().size());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.WRITE },
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE})
  void compute_writeTime(Map<Int, Int> map, CacheContext context) {
    Int key = context.firstKey();
    Int value = context.absentValue();

    map.compute(key, (k, v) -> {
      context.ticker().advance(Duration.ofMinutes(5));
      return value;
    });
    context.cleanUp();
    assertThat(map).hasSize(1);
    assertThat(map).containsKey(key);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.ACCESS, CacheExpiry.WRITE },
      expireAfterAccess = { Expire.DISABLED, Expire.ONE_MINUTE },
      expireAfterWrite = { Expire.DISABLED, Expire.ONE_MINUTE },
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void compute_absent_error(Cache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(2));
    assertThrows(IllegalStateException.class, () -> {
      cache.asMap().compute(context.firstKey(),
          (key, value) -> { throw new IllegalStateException(); });
    });

    assertThat(cache.policy().expireAfterAccess()
        .flatMap(policy -> policy.ageOf(context.firstKey()))).isEmpty();
    assertThat(cache.policy().expireAfterWrite()
        .flatMap(policy -> policy.ageOf(context.firstKey()))).isEmpty();
    assertThat(cache.policy().expireVariably()
        .flatMap(policy -> policy.getExpiresAfter(context.firstKey()))).isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, compute = Compute.SYNC,
      expiryTime = Expire.ONE_MINUTE, mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.ACCESS, CacheExpiry.WRITE },
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void compute_present_error(Cache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));
    var access = cache.policy().expireAfterAccess()
        .flatMap(policy -> policy.ageOf(context.firstKey()));
    var write = cache.policy().expireAfterWrite()
        .flatMap(policy -> policy.ageOf(context.firstKey()));
    var variable = cache.policy().expireVariably()
        .flatMap(policy -> policy.getExpiresAfter(context.firstKey()));
    assertThrows(IllegalStateException.class, () -> {
      cache.asMap().compute(context.firstKey(),
          (key, value) -> { throw new IllegalStateException(); });
    });

    assertThat(access).isEqualTo(cache.policy().expireAfterAccess()
        .flatMap(policy -> policy.ageOf(context.firstKey())));
    assertThat(write).isEqualTo(cache.policy().expireAfterWrite()
        .flatMap(policy -> policy.ageOf(context.firstKey())));
    assertThat(variable).isEqualTo(cache.policy().expireVariably()
        .flatMap(policy -> policy.getExpiresAfter(context.firstKey())));
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, maximumSize = Maximum.FULL,
      weigher = CacheWeigher.MOCKITO, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = {AFTER_ACCESS, AFTER_WRITE, VARIABLE},
      expiry = {CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS},
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      evictionListener = Listener.CONSUMING)
  void compute_weigherFails_expired(Cache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofHours(1));
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    assertThrows(IllegalStateException.class, () ->
        cache.asMap().compute(context.firstKey(), (k, v) -> context.absentValue()));

    assertThat(cache.asMap()).doesNotContainKey(context.firstKey());
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.firstKey(), context.original().get(context.firstKey()));
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, maximumSize = Maximum.FULL,
      weigher = CacheWeigher.MOCKITO, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = {AFTER_ACCESS, AFTER_WRITE, VARIABLE},
      expiry = {CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS},
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      evictionListener = Listener.CONSUMING)
  void merge_weigherFails_expired(Cache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofHours(1));
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    assertThrows(IllegalStateException.class, () ->
        cache.asMap().merge(context.firstKey(), context.absentValue(),
            (oldValue, v) -> { throw new AssertionError("Should never be called"); }));

    assertThat(cache.asMap()).doesNotContainKey(context.firstKey());
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.firstKey(), context.original().get(context.firstKey()));
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.MOCKITO },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE})
  void compute_inFlight(AsyncCache<Int, @Nullable Int> cache, CacheContext context) {
    var f1 = new CompletableFuture<@Nullable Int>();
    var f2 = new CompletableFuture<@Nullable Int>();
    cache.put(context.absentKey(), f1);
    cache.asMap().compute(context.absentKey(), (k, f) -> {
      assertThat(f).isSameInstanceAs(f1);
      return f2;
    });

    var f3 = new CompletableFuture<@Nullable Int>();
    context.ticker().advance(Duration.ofMinutes(5));
    cache.asMap().compute(context.absentKey(), (k, f) -> {
      assertThat(f).isSameInstanceAs(f2);
      return f3;
    });

    var f4 = new CompletableFuture<@Nullable Int>();
    context.ticker().advance(Duration.ofNanos(ASYNC_EXPIRY).plus(Duration.ofMinutes(5)));
    assertThat(cache.asMap().compute(context.absentKey(), (k, f) -> {
      assertThat(f).isSameInstanceAs(f3);
      return f4;
    })).isSameInstanceAs(f4);
    f4.complete(null);

    if (context.expiryType() == CacheExpiry.MOCKITO) {
      verifyNoInteractions(context.expiry());
    }
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void merge(Map<Int, Int> map, CacheContext context) {
    Int key = context.firstKey();
    Int value = context.absentValue();
    context.ticker().advance(Duration.ofMinutes(2));
    assertThat(map.merge(key, value, (oldValue, v) -> {
      throw new AssertionError("Should never be called");
    })).isEqualTo(value);

    var evicted = ArrayListMultimap.<Int, Int>create();
    var difference = Maps.difference(context.original(), map);
    evicted.putAll(Multimaps.forMap(difference.entriesOnlyOnRight()));
    evicted.putAll(Multimaps.forMap(difference.entriesOnlyOnLeft()));
    evicted.put(key, requireNonNull(context.original().get(key)));

    assertThat(evicted).hasSize(context.original().size() - map.size() + 1);
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(evicted.entries())
        .exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, maximumSize = Maximum.FULL,
      weigher = CacheWeigher.COLLECTION, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = {AFTER_ACCESS, AFTER_WRITE, VARIABLE},
      expiry = {CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS},
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE})
  void merge_weighted(Cache<Int, List<Int>> cache, CacheContext context) {
    var value = intern(List.of(context.absentValue()));
    cache.put(context.absentKey(), value);
    context.ticker().advance(Duration.ofMinutes(1));

    var newValue = intern(List.copyOf(context.absent().values()));
    cache.asMap().merge(context.absentKey(), newValue,
        (oldValue, v) -> { throw new AssertionError("Should never be called"); });
    assertThat(context).hasWeightedSize(context.absent().size());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.WRITE },
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE})
  void merge_writeTime(Map<Int, Int> map, CacheContext context) {
    Int key = context.firstKey();
    Int value = context.absentValue();

    map.merge(key, value, (oldValue, v) -> {
      context.ticker().advance(Duration.ofMinutes(5));
      return value;
    });
    context.cleanUp();
    assertThat(map).hasSize(1);
    assertThat(map).containsKey(key);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING },
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void keySet_toArray(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(context.expiryTime().duration().multipliedBy(2));
    assertThat(map.keySet().toArray(new Int[0])).isEmpty();
    assertThat(map.keySet().toArray(Int[]::new)).isEmpty();
    assertThat(map.keySet().toArray()).isEmpty();
  }

  @ParameterizedTest
  @SuppressFBWarnings("MUI_USE_CONTAINSKEY")
  @CacheSpec(implementation = Implementation.Caffeine,
      population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void keySet_contains(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(10));
    for (var key : context.original().keySet()) {
      assertThat(map.keySet().contains(key)).isFalse();
    }
  }

  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine,
      population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void keySet_iterator(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(10));
    assertThat(map.keySet().iterator().hasNext()).isFalse();
    assertThat(map).isExhaustivelyEmpty();
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void keySet_iterator_traversal(Map<Int, Int> map, CacheContext context) {
    var iterator = map.keySet().iterator();
    assertThat(iterator.next()).isNotNull();
    assertThat(iterator.hasNext()).isTrue();

    context.ticker().advance(Duration.ofMinutes(10));
    assertThat(iterator.hasNext()).isTrue();
    assertThat(iterator.next()).isNotNull();
    assertThat(iterator.hasNext()).isFalse();

    assertThat(map).isExhaustivelyEmpty();
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @SuppressWarnings("RedundantCollectionOperation")
  @CacheSpec(population = Population.EMPTY, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void keySet_inFlight(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<@Nullable Int>();
    cache.put(context.absentKey(), future);
    assertThat(cache.asMap().keySet().contains(context.absentKey())).isTrue();

    context.ticker().advance(Duration.ofMinutes(5));
    assertThat(cache.asMap().keySet().contains(context.absentKey())).isTrue();

    context.ticker().advance(Duration.ofNanos(ASYNC_EXPIRY).plus(Duration.ofMinutes(5)));
    assertThat(cache.asMap().keySet().contains(context.absentKey())).isTrue();
    assertThat(cache.asMap().keySet()).containsExactly(context.absentKey());
    var keys = new ArrayList<Int>();
    cache.asMap().keySet().spliterator().forEachRemaining(keys::add);
    assertThat(cache.asMap().keySet().spliterator().tryAdvance(keys::add)).isTrue();
    assertThat(keys).containsExactly(context.absentKey(), context.absentKey());
    future.complete(null);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING },
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void keySpliterator_forEachRemaining(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(context.expiryTime().duration().multipliedBy(2));
    map.keySet().spliterator().forEachRemaining(key -> Assertions.fail());
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING },
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void keySpliterator_tryAdvance(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(context.expiryTime().duration().multipliedBy(2));
    assertThat(map.keySet().spliterator().tryAdvance(key -> Assertions.fail())).isFalse();
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @SuppressWarnings("SimplifyStreamApiCallChains")
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING },
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX},
      implementation = Implementation.Caffeine)
  void keyStream_toArray(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(context.expiryTime().duration().multipliedBy(2));
    assertThat(map.keySet().stream().toArray(Int[]::new)).isEmpty();
    assertThat(map.keySet().stream().toArray()).isEmpty();
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @SuppressWarnings("SimplifyStreamApiCallChains")
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING },
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void keyStream_toArray_async(AsyncCache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(context.expiryTime().duration().multipliedBy(2));
    assertThat(cache.asMap().keySet().stream().toArray(Int[]::new)).isEmpty();
    assertThat(cache.asMap().keySet().stream().toArray()).isEmpty();
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING },
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void values_toArray(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(context.expiryTime().duration().multipliedBy(2));
    assertThat(map.values().toArray(new Int[0])).isEmpty();
    assertThat(map.values().toArray(Int[]::new)).isEmpty();
    assertThat(map.values().toArray()).isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine,
      population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void values_contains(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(10));
    for (var value : context.original().values()) {
      assertThat(map.values().contains(value)).isFalse();
    }
  }

  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, expiryTime = Expire.ONE_MINUTE,
      population = {Population.SINGLETON, Population.PARTIAL, Population.FULL},
      mustExpireWithAnyOf = {AFTER_ACCESS, AFTER_WRITE, VARIABLE},
      expiry = {CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS},
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void values_iterator(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(10));
    assertThat(map.values().iterator().hasNext()).isFalse();
    assertThat(map).isExhaustivelyEmpty();
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void values_iterator_traversal(Map<Int, Int> map, CacheContext context) {
    var iterator = map.values().iterator();
    assertThat(iterator.next()).isNotNull();
    assertThat(iterator.hasNext()).isTrue();

    context.ticker().advance(Duration.ofMinutes(10));
    assertThat(iterator.hasNext()).isTrue();
    assertThat(iterator.next()).isNotNull();
    assertThat(iterator.hasNext()).isFalse();

    assertThat(map).isExhaustivelyEmpty();
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @SuppressWarnings({"CollectionUndefinedEquality", "RedundantCollectionOperation"})
  @CacheSpec(population = Population.EMPTY, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE})
  void values_inFlight(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<@Nullable Int>();
    cache.put(context.absentKey(), future);
    assertThat(cache.asMap().values().contains(future)).isTrue();

    context.ticker().advance(Duration.ofMinutes(5));
    assertThat(cache.asMap().values().contains(future)).isTrue();

    context.ticker().advance(Duration.ofNanos(ASYNC_EXPIRY).plus(Duration.ofMinutes(5)));
    assertThat(cache.asMap().values().contains(future)).isTrue();
    var values = new ArrayList<CompletableFuture<Int>>();
    cache.asMap().values().spliterator().forEachRemaining(values::add);
    assertThat(cache.asMap().values().spliterator().tryAdvance(values::add)).isTrue();
    assertThat(values).containsExactly(future, future);
    future.complete(null);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING },
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void valueSpliterator_forEachRemaining(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(context.expiryTime().duration().multipliedBy(2));
    map.values().spliterator().forEachRemaining(value -> Assertions.fail());
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING },
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void valueSpliterator_tryAdvance(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(context.expiryTime().duration().multipliedBy(2));
    assertThat(map.values().spliterator().tryAdvance(value -> Assertions.fail())).isFalse();
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @SuppressWarnings("SimplifyStreamApiCallChains")
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING },
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX},
      implementation = Implementation.Caffeine)
  void valueStream_toArray(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(context.expiryTime().duration().multipliedBy(2));
    assertThat(map.values().stream().toArray(Int[]::new)).isEmpty();
    assertThat(map.values().stream().toArray()).isEmpty();
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @SuppressWarnings("SimplifyStreamApiCallChains")
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING },
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void valueStream_toArray_async(AsyncCache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(context.expiryTime().duration().multipliedBy(2));
    assertThat(cache.asMap().values().stream().toArray(CompletableFuture<?>[]::new)).isEmpty();
    assertThat(cache.asMap().values().stream().toArray()).isEmpty();
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING },
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void entrySet_toArray(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(context.expiryTime().duration().multipliedBy(2));
    assertThat(map.entrySet().toArray(new Map.Entry<?, ?>[0])).isEmpty();
    assertThat(map.entrySet().toArray(Map.Entry<?, ?>[]::new)).isEmpty();
    assertThat(map.entrySet().toArray()).isEmpty();
  }

  @ParameterizedTest
  @SuppressFBWarnings("MUI_USE_CONTAINSKEY")
  @CacheSpec(implementation = Implementation.Caffeine,
      population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void entrySet_contains(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(10));
    for (var entry : context.original().entrySet()) {
      assertThat(map.entrySet().contains(entry)).isFalse();
    }
  }

  @ParameterizedTest
  @SuppressWarnings("ModifyingCollectionWithItself")
  @SuppressFBWarnings("DMI_VACUOUS_SELF_COLLECTION_CALL")
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.FULL,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void entrySet_containsAll_self(Map<Int, Int> map, CacheContext context) {
    // Each probe reads the ticker after the traversal did, so it finds the entry expired
    context.ticker().setAutoIncrementStep(Duration.ofMinutes(1));
    var entries = map.entrySet();
    assertThat(entries.containsAll(entries)).isTrue();
  }

  @ParameterizedTest
  @SuppressWarnings("ModifyingCollectionWithItself")
  @SuppressFBWarnings("DMI_VACUOUS_SELF_COLLECTION_CALL")
  @CacheSpec(population = Population.FULL,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void entrySet_containsAll_self_async(AsyncCache<Int, Int> cache, CacheContext context) {
    context.ticker().setAutoIncrementStep(Duration.ofMinutes(1));
    var entries = cache.asMap().entrySet();
    assertThat(entries.containsAll(entries)).isTrue();
  }

  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine,
      population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void entrySet_iterator(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(10));
    assertThat(map.entrySet().iterator().hasNext()).isFalse();
    assertThat(map).isExhaustivelyEmpty();
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void entrySet_iterator_traversal(Map<Int, Int> map, CacheContext context) {
    var iterator = map.entrySet().iterator();
    assertThat(iterator.next()).isNotNull();
    assertThat(iterator.hasNext()).isTrue();

    context.ticker().advance(Duration.ofMinutes(10));
    assertThat(iterator.hasNext()).isTrue();
    assertThat(iterator.next()).isNotNull();
    assertThat(iterator.hasNext()).isFalse();

    assertThat(map).isExhaustivelyEmpty();
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE})
  void entrySet_inFlight(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<@Nullable Int>();
    cache.put(context.absentKey(), future);
    assertThat(cache.asMap().entrySet().contains(entry(context.absentKey(), future))).isTrue();

    context.ticker().advance(Duration.ofMinutes(5));
    assertThat(cache.asMap().entrySet().contains(entry(context.absentKey(), future))).isTrue();

    context.ticker().advance(Duration.ofNanos(ASYNC_EXPIRY).plus(Duration.ofMinutes(5)));
    assertThat(cache.asMap().entrySet().contains(entry(context.absentKey(), future))).isTrue();
    assertThat(cache.asMap().entrySet()).containsExactly(entry(context.absentKey(), future));
    var entries = new ArrayList<Map.Entry<Int, CompletableFuture<Int>>>();
    cache.asMap().entrySet().spliterator().forEachRemaining(entries::add);
    assertThat(cache.asMap().entrySet().spliterator().tryAdvance(entries::add)).isTrue();
    assertThat(entries).containsExactly(
        entry(context.absentKey(), future), entry(context.absentKey(), future));
    future.complete(null);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING },
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void entrySpliterator_forEachRemaining(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(context.expiryTime().duration().multipliedBy(2));
    map.entrySet().spliterator().forEachRemaining(entry -> Assertions.fail());
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING },
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void entrySpliterator_tryAdvance(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(context.expiryTime().duration().multipliedBy(2));
    assertThat(map.entrySet().spliterator().tryAdvance(entry -> Assertions.fail())).isFalse();
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @SuppressWarnings("SimplifyStreamApiCallChains")
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING },
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX},
      implementation = Implementation.Caffeine)
  void entryStream_toArray(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(context.expiryTime().duration().multipliedBy(2));
    assertThat(map.entrySet().stream().toArray(Map.Entry<?, ?>[]::new)).isEmpty();
    assertThat(map.entrySet().stream().toArray()).isEmpty();
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @SuppressWarnings("SimplifyStreamApiCallChains")
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING },
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void entryStream_toArray_async(AsyncCache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(context.expiryTime().duration().multipliedBy(2));
    assertThat(cache.asMap().entrySet().stream().toArray(Map.Entry<?, ?>[]::new)).isEmpty();
    assertThat(cache.asMap().entrySet().stream().toArray()).isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void entrySet_equals(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));
    map.putAll(context.absent());

    context.ticker().advance(Duration.ofSeconds(45));
    assertThat(map.entrySet().equals(context.absent().entrySet())).isFalse();
    assertThat(context.absent().entrySet().equals(map.entrySet())).isFalse();

    context.cleanUp();
    assertThat(map.entrySet().equals(context.absent().entrySet())).isTrue();
    assertThat(context.absent().entrySet().equals(map.entrySet())).isTrue();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void entrySet_hashCode(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));
    map.putAll(context.absent());

    context.ticker().advance(Duration.ofSeconds(45));
    assertThat(map.entrySet().hashCode()).isEqualTo(context.absent().entrySet().hashCode());

    context.cleanUp();
    assertThat(map.entrySet().hashCode()).isEqualTo(context.absent().entrySet().hashCode());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void equals(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));
    map.putAll(context.absent());

    context.ticker().advance(Duration.ofSeconds(45));
    assertThat(map.equals(context.absent())).isFalse();
    assertThat(context.absent().equals(map)).isFalse();

    context.cleanUp();
    assertThat(map.equals(context.absent())).isTrue();
    assertThat(context.absent().equals(map)).isTrue();

    // AbstractMap may be non-symmetric if the size is equal but the iterator is empty
    context.ticker().advance(Duration.ofMinutes(1));
    assertThat(map.equals(context.absent()) && context.absent().equals(map)).isFalse();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void equals_inFlight(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<@Nullable Int>();
    cache.put(context.absentKey(), future);
    context.ticker().advance(Duration.ofNanos(ASYNC_EXPIRY).plus(Duration.ofMinutes(5)));
    assertThat(cache.asMap().equals(Map.of(context.absentKey(), future))).isTrue();
    future.complete(null);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void hashCode(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));
    map.putAll(context.absent());

    context.ticker().advance(Duration.ofSeconds(45));
    assertThat(map.hashCode()).isEqualTo(context.absent().hashCode());

    context.cleanUp();
    assertThat(map.hashCode()).isEqualTo(context.absent().hashCode());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void hashCode_inFlight(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<@Nullable Int>();
    cache.put(context.absentKey(), future);
    context.ticker().advance(Duration.ofNanos(ASYNC_EXPIRY).plus(Duration.ofMinutes(5)));
    assertThat(cache.asMap().hashCode()).isEqualTo(Map.of(context.absentKey(), future).hashCode());
    future.complete(null);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void toString(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));
    map.putAll(context.absent());

    context.ticker().advance(Duration.ofSeconds(45));
    assertThat(parseToString(map)).containsExactlyEntriesIn(parseToString(context.absent()));

    context.cleanUp();
    assertThat(parseToString(map)).containsExactlyEntriesIn(parseToString(context.absent()));
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expiryTime = Expire.ONE_MINUTE,
      mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void toString_inFlight(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<@Nullable Int>();
    cache.put(context.absentKey(), future);
    context.ticker().advance(Duration.ofNanos(ASYNC_EXPIRY).plus(Duration.ofMinutes(5)));
    assertThat(cache.asMap().toString()).isEqualTo(Map.of(context.absentKey(), future).toString());
    future.complete(null);
  }

  private static Map<String, String> parseToString(Map<Int, Int> map) {
    return Splitter.on(',').trimResults().omitEmptyStrings().withKeyValueSeparator("=")
        .split(map.toString().replaceAll("[{}]", ""));
  }

  /* --------------- Policy --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      expiryTime = Expire.ONE_MINUTE, mustExpireWithAnyOf = { AFTER_ACCESS, AFTER_WRITE, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS },
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE},
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void getIfPresentQuietly_expired(Cache<Int, Int> cache, CacheContext context) {
    assertThat(cache.policy().getIfPresentQuietly(context.firstKey())).isNotNull();
    context.ticker().advance(Duration.ofMinutes(10));
    assertThat(cache.policy().getIfPresentQuietly(context.firstKey())).isNull();
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, implementation = Implementation.Caffeine,
      compute = Compute.SYNC, keys = ReferenceType.STRONG, values = ReferenceType.STRONG,
      stats = Stats.DISABLED, maximumSize = Maximum.UNREACHABLE, weigher = CacheWeigher.DISABLED,
      loader = Loader.IDENTITY, executor = CacheExecutor.DIRECT,
      removalListener = Listener.DISABLED, evictionListener = Listener.DISABLED,
      expiry = CacheExpiry.DISABLED, refreshAfterWrite = Expire.DISABLED,
      mustExpireWithAnyOf = {AFTER_ACCESS, AFTER_WRITE},
      expireAfterAccess = {Expire.DISABLED, Expire.FOREVER},
      expireAfterWrite = {Expire.DISABLED, Expire.FOREVER})
  void getEntryIfPresentQuietly_concurrentWrite_saturatedExpiration(CacheContext context) {
    var snapshotThread = new AtomicReference<Thread>();
    var sampled = new AtomicBoolean();
    var released = new AtomicBoolean();
    context.caffeine().ticker = () -> {
      long now = context.ticker().read();
      if ((Thread.currentThread() == snapshotThread.get()) && sampled.compareAndSet(false, true)) {
        await().untilTrue(released);
      }
      return now;
    };
    var cache = context.build(Loader.IDENTITY);
    Int key = context.absentKey();
    Int replacement = intern(context.absentValue().add(1));
    cache.put(key, context.absentValue());
    var snapshot = CompletableFuture.supplyAsync(() -> {
      snapshotThread.set(Thread.currentThread());
      return cache.policy().getEntryIfPresentQuietly(key);
    }, executor);
    try {
      await().untilTrue(sampled);
      // Publish newer timestamps after the snapshot sampled its clock.
      context.ticker().advance(Duration.ofSeconds(2));
      cache.put(key, replacement);
    } finally {
      released.set(true);
    }
    await().until(snapshot::isDone);

    var entry = requireNonNull(snapshot.join());
    assertThat(entry.getValue()).isEqualTo(replacement);
    assertThat(cache.policy().getIfPresentQuietly(key)).isEqualTo(replacement);
    assertThat(entry.expiresAfter()).isEqualTo(Duration.ofNanos(Long.MAX_VALUE));
  }

  @SuppressWarnings({"TypeParameterUnusedInFormals", "unchecked"})
  private static <E extends Throwable> E uncheckedThrow(Throwable throwable) throws E {
    throw (E) throwable;
  }

  /**
   * Ensures that variable expiration is run, as it may not have due to expiring in coarse batches.
   */
  private static void runVariableExpiration(CacheContext context) {
    if (context.expiresVariably()) {
      // Variable expires in coarse buckets at a time
      context.ticker().advance(Duration.ofSeconds(2));
      context.cleanUp();
    }
  }
}
