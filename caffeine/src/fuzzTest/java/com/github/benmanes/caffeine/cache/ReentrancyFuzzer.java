/*
 * Copyright 2026 Ben Manes. All Rights Reserved.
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

import static com.github.benmanes.caffeine.cache.CacheSubject.assertThat;
import static com.github.benmanes.caffeine.testing.Nullness.nullRef;
import static com.google.common.truth.Truth.assertWithMessage;
import static java.util.Locale.US;
import static java.util.Objects.requireNonNull;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.FuzzTest;
import com.github.benmanes.caffeine.testing.Threads;
import com.google.common.base.Throwables;
import com.google.common.collect.ContiguousSet;
import com.google.errorprone.annotations.Var;

/**
 * A fuzzer that exercises maintenance re-entered from a removal listener. The same-thread executor
 * delivers each notification inline, so the listener's operations run a nested maintenance cycle
 * while an eviction or expiration scan, including the timer wheel's, is in progress, and that scan
 * must neither corrupt the policy nor fail to end. Entries expire after seconds and the clock
 * advances often, so the scans run with the listener active. An asynchronous cache also holds
 * futures in flight, which never expire, so the scans reposition them past entries that have.
 * Completing a future may first run the listener's operations in a stage that precedes the cache's
 * handler, so the scans also meet a completed entry that still holds the async sentinel. An input
 * runs on another thread, so one that never returns fails with that thread's stack instead of
 * stalling the fuzzer.
 */
final class ReentrancyFuzzer {
  private static final Operation[] OPERATIONS = Operation.values();
  private static final Reentry[] REENTRIES = Reentry.values();
  /** The largest key; a small key space keeps the listener's operations on scanned entries. */
  private static final int MAX_KEY = 7;
  /** Every key that an operation may choose. */
  private static final ContiguousSet<Integer> KEYS = ContiguousSet.closed(0, MAX_KEY);
  /** The nesting depth at which the listener stops re-entering the cache. */
  private static final int MAX_DEPTH = 2;
  /** The time allowed for an input, above the validation's own 10 second waits. */
  private static final long TIMEOUT_SECONDS = 30;

  // These tests require the environment variable JAZZER_FUZZ=1 to try new input arguments

  @FuzzTest(maxDuration = "2m")
  void cache(FuzzedDataProvider data) throws InterruptedException {
    var worker = new AtomicReference<Thread>();
    var future = Threads.executor.submit(() -> {
      worker.set(Thread.currentThread());
      fuzz(data);
    });
    try {
      future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    } catch (ExecutionException e) {
      Throwables.throwIfUnchecked(requireNonNull(e.getCause()));
      throw new AssertionError(e);
    } catch (TimeoutException e) {
      var message = new StringBuilder(String.format(US,
          "Operations did not complete within %ds, stopped at:", TIMEOUT_SECONDS));
      for (var frame : requireNonNull(worker.get()).getStackTrace()) {
        message.append("\n\tat ").append(frame);
      }
      throw new AssertionError(message.toString(), e);
    }
  }

  /** Runs fuzzed operations against a cache whose removal listener re-enters it. */
  private static void fuzz(FuzzedDataProvider data) {
    var ticker = new AtomicLong(data.consumeLong());
    long duration = TimeUnit.SECONDS.toNanos(data.consumeInt(1, 60));
    var listener = new ReentrantListener(data, ticker);
    var builder = newBuilder(data, ticker, duration, listener);
    var inFlight = new ArrayList<CompletableFuture<Integer>>();
    var asyncCache = data.consumeBoolean() ? builder.buildAsync() : null;
    var cache = (asyncCache == null) ? builder.build() : asyncCache.synchronous();
    listener.cache = cache;

    int operations = data.consumeInt(10, 160);
    for (int i = 0; i < operations; i++) {
      execute(OPERATIONS[data.consumeInt(0, OPERATIONS.length - 1)],
          data, cache, asyncCache, inFlight, listener, ticker, duration);
    }

    // Validate without the listener changing the cache under it
    listener.enabled = false;
    var failure = listener.failure;
    if (failure != null) {
      throw new AssertionError("A re-entrant operation failed", failure);
    }
    if (asyncCache == null) {
      assertThat(cache).isValid();
    } else {
      // A future in flight never expires, so each is completed before the final checks
      AsyncCacheSubject.assertThat(asyncCache).isValidInFlight();
      inFlight.forEach(future -> future.complete(0));
      AsyncCacheSubject.assertThat(asyncCache).isValid();
    }

    // Every entry has expired after the duration elapses, so none may remain
    ticker.addAndGet(TimeUnit.HOURS.toNanos(1));
    cache.cleanUp();
    assertWithMessage("entries remain after every expiration elapsed")
        .that(cache.estimatedSize()).isEqualTo(0);
  }

  /** Returns a builder of an expiring cache with a fuzzed configuration and the listener. */
  private static Caffeine<Integer, Integer> newBuilder(FuzzedDataProvider data,
      AtomicLong ticker, long duration, ReentrantListener listener) {
    var builder = Caffeine.newBuilder().executor(Runnable::run).ticker(ticker::get);

    // Expire after access, after write, both, or variably, which schedules on the timer wheel
    int expiration = data.consumeInt(0, 3);
    if (expiration == 3) {
      builder.expireAfter(Expiry.accessing((Integer key, Integer value) ->
          Duration.ofNanos(duration)));
    } else {
      if (expiration != 1) {
        builder.expireAfterAccess(Duration.ofNanos(duration));
      }
      if (expiration != 0) {
        builder.expireAfterWrite(Duration.ofNanos(duration));
      }
    }

    // Bound by size, by weight, or not at all
    int bound = data.consumeInt(0, 2);
    if (bound == 1) {
      builder.maximumSize(data.consumeInt(2, KEYS.size() + 1));
    } else if (bound == 2) {
      builder.maximumWeight(data.consumeInt(2, 2 * KEYS.size()));
      builder.weigher((Integer key, Integer value) -> value);
    }

    return builder.removalListener(listener);
  }

  /** Executes a fuzzed operation against the cache. */
  @SuppressWarnings({"CheckReturnValue", "FutureReturnValueIgnored"})
  private static void execute(Operation operation, FuzzedDataProvider data,
      Cache<Integer, Integer> cache, @Nullable AsyncCache<Integer, Integer> asyncCache,
      List<CompletableFuture<Integer>> inFlight, ReentrantListener listener, AtomicLong ticker,
      long duration) {
    switch (operation) {
      case PUT_IN_FLIGHT: {
        int key = data.consumeInt(0, MAX_KEY);
        if (asyncCache == null) {
          cache.put(key, data.consumeInt(0, 2));
        } else {
          var future = new CompletableFuture<Integer>();
          asyncCache.put(key, future);
          inFlight.add(future);
        }
        break;
      }
      case COMPLETE: {
        // A value replaces the entry quietly, while null or a failure removes it
        if (!inFlight.isEmpty()) {
          var future = inFlight.remove(data.consumeInt(0, inFlight.size() - 1));
          if (data.consumeBoolean()) {
            // Runs first as the newest dependent, before the handler finalizes the entry
            future.whenComplete((value, error) -> listener.reenterCache());
          }
          int outcome = data.consumeInt(0, 4);
          if (outcome == 3) {
            future.complete(nullRef());
          } else if (outcome == 4) {
            future.completeExceptionally(new IllegalStateException());
          } else {
            future.complete(outcome);
          }
        }
        break;
      }
      case PUT: {
        cache.put(data.consumeInt(0, MAX_KEY), data.consumeInt(0, 2));
        break;
      }
      case GET: {
        cache.getIfPresent(data.consumeInt(0, MAX_KEY));
        break;
      }
      case INVALIDATE: {
        cache.invalidate(data.consumeInt(0, MAX_KEY));
        break;
      }
      case CLEAN_UP: {
        cache.cleanUp();
        break;
      }
      case ADVANCE: {
        ticker.addAndGet(data.consumeLong(0, duration));
        break;
      }
      case TICK: {
        ticker.addAndGet(data.consumeLong(0, TimeUnit.SECONDS.toNanos(2)));
        break;
      }
    }
  }

  /** Performs a fuzzed operation from within a removal notification. */
  @SuppressWarnings("CheckReturnValue")
  private static void reenter(Reentry reentry, FuzzedDataProvider data,
      Cache<Integer, Integer> cache, AtomicLong ticker) {
    switch (reentry) {
      case GET: {
        cache.getIfPresent(data.consumeInt(0, MAX_KEY));
        break;
      }
      case PUT: {
        cache.put(data.consumeInt(0, MAX_KEY), data.consumeInt(0, 2));
        break;
      }
      case INVALIDATE: {
        cache.invalidate(data.consumeInt(0, MAX_KEY));
        break;
      }
      case CLEAN_UP: {
        cache.cleanUp();
        break;
      }
      case GET_ALL_PRESENT: {
        cache.getAllPresent(KEYS);
        break;
      }
      case PUT_ALL: {
        // Rewrites every present entry with its own value, renewing it without a replacement
        cache.putAll(cache.getAllPresent(KEYS));
        break;
      }
      case SET_MAXIMUM: {
        long maximum = data.consumeLong(1, KEYS.size());
        cache.policy().eviction().ifPresent(eviction -> eviction.setMaximum(maximum));
        break;
      }
      case TICK: {
        // Time passes while the listener runs, so a nested cycle can see a later clock
        ticker.addAndGet(data.consumeLong(0, TimeUnit.SECONDS.toNanos(2)));
        break;
      }
    }
  }

  /**
   * A removal listener that re-enters the cache with fuzzed operations, up to a nesting depth. The
   * cache logs and swallows a listener's failure, and a completion stage holds its own, so the
   * listener keeps the first for the verdict.
   */
  private static final class ReentrantListener implements RemovalListener<Integer, Integer> {
    private final FuzzedDataProvider data;
    private final AtomicLong ticker;

    @Var @Nullable Cache<Integer, Integer> cache;
    @Var @Nullable Throwable failure;
    @Var boolean enabled = true;
    @Var private int depth;

    ReentrantListener(FuzzedDataProvider data, AtomicLong ticker) {
      this.ticker = ticker;
      this.data = data;
    }

    @Override
    public void onRemoval(@Nullable Integer key, @Nullable Integer value, RemovalCause cause) {
      reenterCache();
    }

    /** Performs fuzzed operations on the cache, unless disabled or at the nesting depth. */
    void reenterCache() {
      var target = cache;
      if (!enabled || (target == null) || (depth == MAX_DEPTH)) {
        return;
      }
      depth++;
      try {
        int operations = data.consumeInt(0, 3);
        for (int i = 0; i < operations; i++) {
          reenter(REENTRIES[data.consumeInt(0, REENTRIES.length - 1)], data, target, ticker);
        }
      } catch (RuntimeException | Error e) {
        if (failure == null) {
          failure = e;
        }
      } finally {
        depth--;
      }
    }
  }

  private enum Operation { PUT, PUT_IN_FLIGHT, COMPLETE, GET, INVALIDATE, CLEAN_UP, ADVANCE, TICK }

  private enum Reentry { GET, PUT, INVALIDATE, CLEAN_UP, GET_ALL_PRESENT, PUT_ALL, SET_MAXIMUM, TICK }
}
