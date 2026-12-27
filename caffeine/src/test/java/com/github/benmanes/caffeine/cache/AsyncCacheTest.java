/*
 * Copyright 2018 Ben Manes. All Rights Reserved.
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

import static com.github.benmanes.caffeine.cache.AsyncCacheSubject.assertThat;
import static com.github.benmanes.caffeine.cache.CacheContext.intern;
import static com.github.benmanes.caffeine.cache.CacheContextSubject.assertThat;
import static com.github.benmanes.caffeine.cache.RemovalCause.EXPLICIT;
import static com.github.benmanes.caffeine.cache.RemovalCause.REPLACED;
import static com.github.benmanes.caffeine.testing.Awaits.await;
import static com.github.benmanes.caffeine.testing.CollectionSubject.assertThat;
import static com.github.benmanes.caffeine.testing.FutureSubject.assertThat;
import static com.github.benmanes.caffeine.testing.IntSubject.assertThat;
import static com.github.benmanes.caffeine.testing.LoggingEvents.logEvents;
import static com.github.benmanes.caffeine.testing.MapSubject.assertThat;
import static com.github.benmanes.caffeine.testing.Nullness.nullBiFunction;
import static com.github.benmanes.caffeine.testing.Nullness.nullCollection;
import static com.github.benmanes.caffeine.testing.Nullness.nullFunction;
import static com.github.benmanes.caffeine.testing.Nullness.nullFuture;
import static com.github.benmanes.caffeine.testing.Nullness.nullKey;
import static com.github.benmanes.caffeine.testing.Nullness.nullMap;
import static com.github.benmanes.caffeine.testing.Nullness.nullRef;
import static com.github.benmanes.caffeine.testing.Nullness.nullValue;
import static com.github.benmanes.caffeine.testing.Threads.executor;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static com.google.common.truth.Truth.assertThat;
import static java.lang.Thread.State.BLOCKED;
import static java.lang.Thread.State.WAITING;
import static java.util.Objects.requireNonNull;
import static java.util.function.Function.identity;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.slf4j.event.Level.ERROR;
import static org.slf4j.event.Level.TRACE;
import static org.slf4j.event.Level.WARN;

import java.io.IOException;
import java.time.Duration;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import com.github.benmanes.caffeine.cache.CacheSpec.CacheExecutor;
import com.github.benmanes.caffeine.cache.CacheSpec.CacheExpiry;
import com.github.benmanes.caffeine.cache.CacheSpec.CacheWeigher;
import com.github.benmanes.caffeine.cache.CacheSpec.Compute;
import com.github.benmanes.caffeine.cache.CacheSpec.ExecutorFailure;
import com.github.benmanes.caffeine.cache.CacheSpec.Expire;
import com.github.benmanes.caffeine.cache.CacheSpec.Implementation;
import com.github.benmanes.caffeine.cache.CacheSpec.Listener;
import com.github.benmanes.caffeine.cache.CacheSpec.Loader;
import com.github.benmanes.caffeine.cache.CacheSpec.Maximum;
import com.github.benmanes.caffeine.cache.CacheSpec.Population;
import com.github.benmanes.caffeine.cache.CacheSpec.ReferenceType;
import com.github.benmanes.caffeine.cache.CacheSpec.Stats;
import com.github.benmanes.caffeine.cache.LocalAsyncCache.AsyncBulkCompleter.NullMapCompletionException;
import com.github.benmanes.caffeine.cache.RemovalListeners.ConsumingRemovalListener;
import com.github.benmanes.caffeine.testing.ExpectedError;
import com.github.benmanes.caffeine.testing.Int;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;
import com.google.common.primitives.Ints;

/**
 * The test cases for the {@link AsyncCache} interface that simulate the most generic usages.
 *
 * @author ben.manes@gmail.com (Ben Manes)
 */
@CheckNoEvictions @CheckMaxLogLevel(TRACE)
final class AsyncCacheTest {

  /* --------------- getIfPresent --------------- */

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getIfPresent_nullKey(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.getIfPresent(nullKey()));
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getIfPresent_absent(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.getIfPresent(context.absentKey())).isNull();
    assertThat(context).stats().hits(0).misses(1).success(0).failures(0);
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING },
      population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void getIfPresent_present(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.getIfPresent(context.firstKey()))
        .succeedsWith(context.original().get(context.firstKey()));
    assertThat(cache.getIfPresent(context.middleKey()))
        .succeedsWith(context.original().get(context.middleKey()));
    assertThat(cache.getIfPresent(context.lastKey()))
        .succeedsWith(context.original().get(context.lastKey()));
    assertThat(context).stats().hits(3).misses(0).success(0).failures(0);
  }

  /* --------------- getFunc --------------- */

  @CacheSpec
  @ParameterizedTest
  void getFunc_nullKey(AsyncCache<Int, @Nullable Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.get(nullKey(), key -> null));
  }

  @CacheSpec
  @ParameterizedTest
  void getFunc_nullLoader(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThrows(NullPointerException.class, () -> cache.get(context.absentKey(), nullFunction()));
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void getFunc_present_nullLoader(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThrows(NullPointerException.class, () -> cache.get(context.firstKey(), nullFunction()));
  }

  @CacheSpec
  @ParameterizedTest
  void getFunc_nullKeyAndLoader(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.get(nullKey(), nullFunction()));
  }

  @CacheSpec
  @ParameterizedTest
  void getFunc_absent_null(AsyncCache<Int, @Nullable Int> cache, CacheContext context) {
    Int key = context.absentKey();
    var valueFuture = cache.get(key, k -> null);
    assertThat(context).stats().hits(0).misses(1).success(0).failures(1);

    assertThat(valueFuture).succeedsWithNull();
    assertThat(cache).doesNotContainKey(key);
  }

  @ParameterizedTest
  @CacheSpec(executor = CacheExecutor.THREADED, executorFailure = ExecutorFailure.IGNORED)
  void getFunc_absent_null_async(
      AsyncCache<Int, @Nullable Int> cache, CacheContext context) {
    Int key = context.absentKey();
    var ready = new AtomicBoolean();
    var done = new AtomicBoolean();
    var valueFuture = cache.get(key, k -> {
      await().untilTrue(ready);
      return null;
    });
    var completed = valueFuture.whenComplete((r, e) -> done.set(true));

    ready.set(true);
    await().untilTrue(done);
    await().untilAsserted(() -> assertThat(cache).doesNotContainKey(context.absentKey()));
    assertThat(context).stats().hits(0).misses(1).success(0).failures(1);

    assertThat(completed).isDone();
    assertThat(valueFuture).succeedsWithNull();
    assertThat(cache).doesNotContainKey(key);
  }

  @CacheSpec
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  void getFunc_absent_failure(AsyncCache<Int, Int> cache, CacheContext context) {
    var valueFuture = cache.get(context.absentKey(), k -> { throw new IllegalStateException(); });
    assertThat(context).stats().hits(0).misses(1).success(0).failures(1);

    assertThat(valueFuture).hasCompletedExceptionally();
    assertThat(cache).doesNotContainKey(context.absentKey());
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withUnderlyingCause(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(executor = CacheExecutor.THREADED, executorFailure = ExecutorFailure.IGNORED)
  void getFunc_absent_failure_async(AsyncCache<Int, Int> cache, CacheContext context) {
    Int key = context.absentKey();
    var done = new AtomicBoolean();
    var valueFuture = cache.get(key, k -> {
      throw new IllegalStateException();
    });
    var completed = valueFuture.whenComplete((r, e) -> done.set(true));

    await().untilTrue(done);
    await().untilAsserted(() -> assertThat(cache).doesNotContainKey(key));
    await().untilAsserted(() -> assertThat(cache).hasSize(context.initialSize()));

    assertThat(completed).isDone();
    assertThat(valueFuture).hasCompletedExceptionally();
    assertThat(context).stats().hits(0).misses(1).success(0).failures(1);
  }

  @ParameterizedTest
  @CacheSpec(executor = CacheExecutor.THREADED, executorFailure = ExecutorFailure.IGNORED)
  void getFunc_absent_cancelled(AsyncCache<Int, @Nullable Int> cache, CacheContext context) {
    var done = new AtomicBoolean();
    var valueFuture = cache.get(context.absentKey(), k -> {
      await().until(done::get);
      return null;
    });
    var completed = valueFuture.whenComplete((r, e) -> done.set(true));
    valueFuture.cancel(true);

    await().untilTrue(done);
    assertThat(context).stats().hits(0).misses(1).success(0).failures(1);

    assertThat(completed).isDone();
    assertThat(valueFuture).isDone();
    await().untilAsserted(() -> assertThat(cache).doesNotContainKey(context.absentKey()));
  }

  @CacheSpec
  @ParameterizedTest
  void getFunc_absent(AsyncCache<Int, Int> cache, CacheContext context) {
    Int key = context.absentKey();
    var value = cache.get(key, k -> context.absentValue());
    assertThat(value).succeedsWith(context.absentValue());
    assertThat(cache).containsEntry(key, context.absentValue());
    assertThat(context).stats().hits(0).misses(1).success(1).failures(0);
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void getFunc_present(AsyncCache<Int, Int> cache, CacheContext context) {
    Function<Int, Int> loader = key -> { throw new AssertionError(); };
    assertThat(cache.get(context.firstKey(), loader))
        .succeedsWith(context.original().get(context.firstKey()));
    assertThat(cache.get(context.middleKey(), loader))
        .succeedsWith(context.original().get(context.middleKey()));
    assertThat(cache.get(context.lastKey(), loader))
        .succeedsWith(context.original().get(context.lastKey()));
    assertThat(context).stats().hits(3).misses(0).success(0).failures(0);
  }

  /* --------------- getBiFunc --------------- */

  @CacheSpec
  @ParameterizedTest
  void getBiFunc_nullKey(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.get(nullKey(), (key, executor) -> CompletableFuture.completedFuture(nullRef())));
  }

  @CacheSpec
  @ParameterizedTest
  void getBiFunc_nullLoader(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThrows(NullPointerException.class, () ->
        cache.get(context.absentKey(), nullBiFunction()));
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void getBiFunc_present_nullLoader(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThrows(NullPointerException.class, () ->
        cache.get(context.firstKey(), nullBiFunction()));
  }

  @CacheSpec
  @ParameterizedTest
  void getBiFunc_nullKeyAndLoader(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.get(nullKey(), nullBiFunction()));
  }

  @CacheSpec
  @ParameterizedTest
  void getBiFunc_throwsCheckedException(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThrows(IOException.class, () -> cache.get(context.absentKey(),
        (key, executor) -> { throw uncheckedThrow(new IOException()); }));
    assertThat(context).stats().hits(0).misses(1).success(0).failures(1);
    assertThat(cache).doesNotContainKey(context.absentKey());
  }

  @CacheSpec
  @ParameterizedTest
  void getBiFunc_throwsRuntimeException(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThrows(IllegalStateException.class, () ->
        cache.get(context.absentKey(), (key, executor) -> { throw new IllegalStateException(); }));
    assertThat(context).stats().hits(0).misses(1).success(0).failures(1);
    assertThat(cache).doesNotContainKey(context.absentKey());
  }

  @CacheSpec
  @ParameterizedTest
  void getBiFunc_throwsError(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThrows(ExpectedError.class, () ->
        cache.get(context.absentKey(), (key, executor) -> { throw ExpectedError.INSTANCE; }));
    assertThat(context).stats().hits(0).misses(1).success(0).failures(1);
    assertThat(cache).doesNotContainKey(context.absentKey());
  }

  @CacheSpec
  @ParameterizedTest
  void getBiFunc_absent_null(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThrows(NullPointerException.class, () ->
        cache.get(context.absentKey(), (k, executor) -> nullFuture()));
  }

  @CacheSpec
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  void getBiFunc_absent_failure_before(AsyncCache<Int, Int> cache, CacheContext context) {
    var failedFuture = new CompletableFuture<Int>();
    failedFuture.completeExceptionally(new IllegalStateException());

    Int key = context.absentKey();
    var valueFuture = cache.get(key, (k, executor) -> failedFuture);
    assertThat(context).stats().hits(0).misses(1).success(0).failures(1);

    assertThat(valueFuture).hasCompletedExceptionally();
    assertThat(cache).doesNotContainKey(key);
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withThrowable(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @CacheSpec
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  void getBiFunc_absent_failure_after(AsyncCache<Int, Int> cache, CacheContext context) {
    var failedFuture = new CompletableFuture<Int>();

    Int key = context.absentKey();
    var valueFuture = cache.get(key, (k, executor) -> failedFuture);
    failedFuture.completeExceptionally(new IllegalStateException());
    assertThat(context).stats().hits(0).misses(1).success(0).failures(1);

    assertThat(valueFuture).hasCompletedExceptionally();
    assertThat(cache).doesNotContainKey(key);
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withThrowable(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @CacheSpec
  @ParameterizedTest
  void getBiFunc_absent_cancelled(AsyncCache<Int, Int> cache, CacheContext context) {
    var cancelledFuture = cache.get(context.absentKey(),
        (k, executor) -> new CompletableFuture<>());
    cancelledFuture.cancel(true);

    assertThat(context).stats().hits(0).misses(1).success(0).failures(1);
    assertThat(cache).doesNotContainKey(context.absentKey());
  }

  @CacheSpec
  @ParameterizedTest
  void getBiFunc_absent(AsyncCache<Int, Int> cache, CacheContext context) {
    Int key = context.absentKey();
    var value = cache.get(key, (k, executor) -> context.absentValue().toFuture());
    assertThat(value).succeedsWith(context.absentValue());
    assertThat(cache).containsEntry(key, context.absentValue());
    assertThat(context).stats().hits(0).misses(1).success(1).failures(0);
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void getBiFunc_present(AsyncCache<Int, Int> cache, CacheContext context) {
    BiFunction<Int, Executor, CompletableFuture<Int>> loader =
        (key, executor) -> { throw new AssertionError(); };
    assertThat(cache.get(context.firstKey(), loader))
        .succeedsWith(context.original().get(context.firstKey()));
    assertThat(cache.get(context.middleKey(), loader))
        .succeedsWith(context.original().get(context.middleKey()));
    assertThat(cache.get(context.lastKey(), loader))
        .succeedsWith(context.original().get(context.lastKey()));
    assertThat(context).stats().hits(3).misses(0).success(0).failures(0);
  }

  /* --------------- getAllFunc --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllFunction_nullKeys(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.getAll(nullCollection(), keys -> { throw new AssertionError(); }));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllFunction_nullKeys_nullFunction(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.getAll(nullCollection(), nullFunction()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllFunction_nullFunction(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThrows(NullPointerException.class, () ->
        cache.getAll(context.original().keySet(), nullFunction()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllFunction_nullKey(AsyncCache<Int, Int> cache, CacheContext context) {
    var key1 = Iterables.get(context.absentKeys(), 0);
    var key2 = Iterables.get(context.absentKeys(), 1);
    var inputs = List.of(
        Collections.singleton(nullKey()),
        Arrays.asList(key1, nullKey()),
        Arrays.asList(nullKey(), key1, key2),
        Arrays.asList(key1, nullKey(), key2),
        Arrays.asList(key1, key2, nullKey()));
    for (var keys : inputs) {
      assertThrows(NullPointerException.class, () -> cache.getAll(
          keys, keysToLoad -> { throw new AssertionError(); }));
      assertThat(cache).doesNotContainKey(key1);
      assertThat(cache).doesNotContainKey(key2);
    }
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllFunction_iterable_empty(AsyncCache<Int, Int> cache) {
    var result = cache.getAll(List.of(), keys -> { throw new AssertionError(); }).join();
    assertThat(result).isExhaustivelyEmpty();
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllFunction_nullLookup(AsyncCache<Int, Int> cache, CacheContext context) {
    var result = cache.getAll(context.firstMiddleLastKeys(),
        keys -> Maps.toMap(keys, Int::negate)).join();
    assertThat(result.containsValue(null)).isFalse();
    assertThat(result.containsKey(null)).isFalse();
    assertThat(result.get(null)).isNull();
  }

  @CacheSpec
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  void getAllFunction_immutable_keys(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = cache.getAll(context.absentKeys(), keys -> {
      keys.clear();
      return Map.of();
    });
    assertThat(future).failsWith(CompletionException.class)
        .hasCauseThat().isInstanceOf(UnsupportedOperationException.class);
  }

  @CacheSpec
  @ParameterizedTest
  void getAllFunction_immutable_result(AsyncCache<Int, Int> cache, CacheContext context) {
    var result = cache.getAll(context.firstMiddleLastKeys(),
        keys -> keys.stream().collect(toImmutableMap(identity(), identity()))).join();
    assertThrows(UnsupportedOperationException.class, result::clear);
  }

  @CacheSpec
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  void getAllFunction_absent_null(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.getAll(context.absentKeys(), keys -> nullMap()))
        .failsWith(NullMapCompletionException.class);
    assertThat(context).stats().hits(0).misses(context.absentKeys().size()).success(0).failures(1);
  }

  @CacheSpec
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  void getAllFunction_absent_failure(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.getAll(context.absentKeys(), keys -> { throw new IllegalStateException(); }))
        .failsWith(CompletionException.class)
        .hasCauseThat().isInstanceOf(IllegalStateException.class);
    int misses = context.absentKeys().size();
    assertThat(context).stats().hits(0).misses(misses).success(0).failures(1);
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withUnderlyingCause(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @CacheSpec
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  void getAllFunction_absent_badMap(AsyncCache<Int, Int> cache, CacheContext context) {
    // A misbehaving result map must fail the batch, not strand the requested proxies.
    Map<Int, Int> badMap = new AbstractMap<>() {
      @Override public Set<Entry<Int, Int>> entrySet() {
        throw new IllegalStateException();
      }
    };
    assertThat(cache.getAll(context.absentKeys(), keys -> badMap))
        .failsWith(CompletionException.class)
        .hasCauseThat().isInstanceOf(IllegalStateException.class);
    for (var key : context.absentKeys()) {
      assertThat(cache).doesNotContainKey(key);
    }
  }

  @CacheSpec
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  void getAllFunction_absent_duplicateMapping(AsyncCache<Int, Int> cache, CacheContext context) {
    // An ambiguous result, e.g. from an identity map, is rejected rather than picking a mapping
    var duplicates = new IdentityHashMap<Int, Int>();
    duplicates.put(new Int(context.absentKey()), context.absentValue());
    duplicates.put(new Int(context.absentKey()), context.absentValue().negate());
    assertThat(cache.getAll(context.absentKeys(), keys -> duplicates))
        .failsWith(CompletionException.class)
        .hasCauseThat().isInstanceOf(IllegalArgumentException.class);
    int count = context.absentKeys().size();
    assertThat(context).stats().hits(0).misses(count).success(0).failures(1);
    assertThat(cache).hasSize(context.initialSize());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, keys = ReferenceType.STRONG,
      expireAfterAccess = Expire.DISABLED, expireAfterWrite = Expire.DISABLED,
      refreshAfterWrite = Expire.DISABLED, expiry = CacheExpiry.DISABLED, stats = Stats.DISABLED)
  void getAllFunction_absent_collisions(AsyncCache<Object, Int> cache) {
    // Keys that share a hash code must not degrade the batch to a quadratic number of comparisons
    var comparisons = new AtomicInteger();
    final class Key implements Comparable<Key> {
      final int id;

      Key(int id) {
        this.id = id;
      }
      @Override public int compareTo(Key key) {
        return Integer.compare(id, key.id);
      }
      @Override public boolean equals(@Nullable Object o) {
        comparisons.incrementAndGet();
        return (o instanceof Key) && (id == ((Key) o).id);
      }
      @Override public int hashCode() {
        return 0; // to put keys in one bucket
      }
    }

    int count = 2_000;
    var mappings = new HashMap<Key, Int>();
    for (int i = 0; i < count; i++) {
      mappings.put(new Key(i), Int.valueOf(i));
    }
    assertThat(cache.getAll(mappings.keySet(), keys -> mappings).join()).hasSize(count);
    assertThat(comparisons.get()).isLessThan((count * count) / 4);
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllFunction_absent(AsyncCache<Int, Int> cache, CacheContext context) {
    var result = cache.getAll(context.absentKeys(), keys -> context.absent()).join();
    int count = context.absentKeys().size();
    assertThat(result).hasSize(count);
    assertThat(context).stats().hits(0).misses(count).success(1).failures(0);
  }

  @CacheSpec
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  void getAllFunction_absent_nullMapping(AsyncCache<Int, Int> cache, CacheContext context) {
    // A null value is not a valid mapping, so the batch is rejected rather than silently dropped
    context.absent().put(context.absentKey(), nullValue());
    assertThat(cache.getAll(context.absentKeys(), keys -> context.absent()))
        .failsWith(CompletionException.class)
        .hasCauseThat().isInstanceOf(NullPointerException.class);
    int count = context.absentKeys().size();
    assertThat(context).stats().hits(0).misses(count).success(0).failures(1);
    assertThat(cache).hasSize(context.initialSize());
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllFunction_present_partial(AsyncCache<Int, Int> cache, CacheContext context) {
    var expect = new HashMap<Int, Int>();
    expect.put(context.firstKey(), context.firstKey().negate());
    expect.put(context.middleKey(), context.middleKey().negate());
    expect.put(context.lastKey(), context.lastKey().negate());
    var result = cache.getAll(expect.keySet(), keys -> {
      assertThat(keys).hasSizeLessThan(expect.size());
      return keys.stream().collect(toImmutableMap(identity(), Int::negate));
    }).join();

    assertThat(result).isEqualTo(expect);
    assertThat(context).stats().hits(expect.size()).misses(0).success(0).failures(0);
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING },
      executor = { CacheExecutor.DIRECT, CacheExecutor.THREADED })
  void getAllFunction_exceeds(AsyncCache<Int, Int> cache, CacheContext context) {
    var result = cache.getAll(context.absentKeys(), keys -> {
      var moreKeys = new ArrayList<Int>(keys);
      for (int i = 0; i < 10; i++) {
        moreKeys.add(Int.valueOf(ThreadLocalRandom.current().nextInt()));
      }
      return intern(Maps.toMap(moreKeys, Int::negate));
    }).join();

    assertThat(result).containsExactlyKeys(context.absentKeys());
    assertThat(cache).hasSizeGreaterThan(context.initialSize() + context.absentKeys().size());
    assertThat(context).stats().hits(0).misses(result.size()).success(1).failures(0);
  }

  @CacheSpec
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  void getAllFunction_exceeds_nullMapping(AsyncCache<Int, Int> cache, CacheContext context) {
    // A null value anywhere in the result, even an unrequested extra, rejects the whole batch
    context.absent().put(context.absentKey(), nullValue());
    var expectedKeys = Sets.filter(context.absentKeys(), key -> !context.absentKey().equals(key));
    assertThat(cache.getAll(expectedKeys, keys -> context.absent()))
        .failsWith(CompletionException.class)
        .hasCauseThat().isInstanceOf(NullPointerException.class);
    int count = expectedKeys.size();
    assertThat(context).stats().hits(0).misses(count).success(0).failures(1);
    assertThat(cache).hasSize(context.initialSize());
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllFunction_different(AsyncCache<Int, Int> cache, CacheContext context) {
    var actual = Maps.uniqueIndex(context.absentKeys(), Int::negate);
    var result = cache.getAll(context.absentKeys(), keys -> actual).join();

    assertThat(result).isEmpty();
    assertThat(cache).hasSize(context.initialSize() + actual.size());
    assertThat(cache.synchronous().asMap()).containsAtLeastEntriesIn(actual);
    assertThat(context).stats().hits(0).misses(actual.size()).success(1).failures(0);
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllFunction_duplicates(AsyncCache<Int, Int> cache, CacheContext context) {
    var absentKeys = ImmutableSet.copyOf(Iterables.limit(context.absentKeys(),
        Ints.saturatedCast(context.maximum().max() - context.initialSize())));
    var keys = Iterables.concat(absentKeys, absentKeys,
        context.original().keySet(), context.original().keySet());
    var result = cache.getAll(keys, keysToLoad -> {
      assertThat(keysToLoad).containsNoDuplicates();
      return keysToLoad.stream().collect(toImmutableMap(identity(), Int::negate));
    }).join();

    assertThat(context).stats().hits(context.initialSize())
        .misses(absentKeys.size()).success(1).failures(0);
    assertThat(result).containsExactlyKeys(keys);
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllFunction_present_ordered_absent(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var keys = new ArrayList<>(context.absentKeys());
    Collections.shuffle(keys);

    var result = cache.getAll(keys, keysToLoad -> {
      return keysToLoad.stream().collect(toImmutableMap(identity(), Int::negate));
    }).join();
    assertThat(result).containsExactlyKeys(keys).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllFunction_present_ordered_partial(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var keys = new ArrayList<>(context.original().keySet());
    keys.addAll(context.absentKeys());
    Collections.shuffle(keys);

    var result = cache.getAll(keys, keysToLoad -> {
      return keysToLoad.stream().collect(toImmutableMap(identity(), Int::negate));
    }).join();
    assertThat(result).containsExactlyKeys(keys).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllFunction_present_ordered_present(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var keys = new ArrayList<>(context.original().keySet());
    Collections.shuffle(keys);

    var result = cache.getAll(keys, keysToLoad -> { throw new AssertionError(); }).join();
    assertThat(result).containsExactlyKeys(keys).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllFunction_present_ordered_exceeds(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var keys = new ArrayList<>(context.original().keySet());
    keys.addAll(context.absentKeys());
    Collections.shuffle(keys);

    var result = cache.getAll(keys, keysToLoad -> {
      var moreKeys = new ArrayList<Int>(keysToLoad);
      for (int i = 0; i < 10; i++) {
        moreKeys.add(Int.valueOf(ThreadLocalRandom.current().nextInt()));
      }
      return intern(Maps.toMap(moreKeys, Int::negate));
    }).join();
    assertThat(result).containsExactlyKeys(keys).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING },
      executor = CacheExecutor.THREADED)
  void getAllFunction_canceled_individual(AsyncCache<Int, Int> cache, CacheContext context) {
    var ready = new AtomicBoolean();
    var bulk = cache.getAll(context.absentKeys(), keysToLoad -> {
      await().untilTrue(ready);
      return Maps.toMap(keysToLoad, Int::negate);
    });
    for (var key : context.absentKeys()) {
      var future = cache.getIfPresent(key);
      requireNonNull(future);
      future.cancel(true);
      assertThat(future).hasCompletedExceptionally();
    }
    ready.set(true);
    bulk.join();

    await().untilAsserted(() -> {
      for (var key : context.absentKeys()) {
        assertThat(cache).containsKey(key);
      }
    });
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING },
      executor = CacheExecutor.THREADED)
  void getAllFunction_canceled_bulk(AsyncCache<Int, Int> cache, CacheContext context) {
    var ready = new AtomicBoolean();
    var bulk = cache.getAll(context.absentKeys(), keysToLoad -> {
      await().untilTrue(ready);
      return Maps.toMap(keysToLoad, Int::negate);
    });
    var pending = context.absentKeys().stream()
        .map(key -> requireNonNull(cache.getIfPresent(key))).collect(toImmutableList());

    bulk.cancel(true);
    ready.set(true);

    CompletableFuture.allOf(pending.toArray(CompletableFuture[]::new))
        .orTimeout(10, TimeUnit.SECONDS)
        .join();
    for (var key : context.absentKeys()) {
      assertThat(cache).containsKey(key);
    }
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllFunction_badLoader(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.getAll(context.absentKeys(), keysToLoad -> { throw new LoadAllException(); }))
        .failsWith(CompletionException.class).hasCauseThat().isInstanceOf(LoadAllException.class);
    assertThat(cache).hasSize(context.initialSize());
  }

  /* --------------- getAllBiFunc --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllBifunction_nullKeys(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.getAll(nullCollection(), (keys, executor) -> { throw new AssertionError(); }));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllBifunction_nullKeys_nullBifunction(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.getAll(nullCollection(), nullBiFunction()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllBifunction_nullBifunction(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThrows(NullPointerException.class, () ->
        cache.getAll(context.original().keySet(), nullBiFunction()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllBifunction_nullKey(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> {
      cache.getAll(Collections.singletonList(nullKey()),
          (keys, executor) -> { throw new AssertionError(); });
    });
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllBifunction_iterable_empty(AsyncCache<Int, Int> cache) {
    var result = cache.getAll(List.of(),
        (keys, executor) -> { throw new AssertionError(); }).join();
    assertThat(result).isExhaustivelyEmpty();
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllBiFunction_nullLookup(AsyncCache<Int, Int> cache, CacheContext context) {
    var result = cache.getAll(context.firstMiddleLastKeys(), (keys, executor) ->
        CompletableFuture.completedFuture(Maps.toMap(keys, Int::negate))).join();
    assertThat(result.containsValue(null)).isFalse();
    assertThat(result.containsKey(null)).isFalse();
    assertThat(result.get(null)).isNull();
  }

  @CacheSpec
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  void getAllBifunction_immutable_keys(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThrows(UnsupportedOperationException.class, () -> {
      cache.getAll(context.absentKeys(), (keys, executor) -> {
        throw assertThrows(UnsupportedOperationException.class, keys::clear);
      });
    });
  }

  @CacheSpec
  @ParameterizedTest
  void getAllBifunction_immutable_result(AsyncCache<Int, Int> cache, CacheContext context) {
    var result = cache.getAll(context.firstMiddleLastKeys(), (keys, executor) -> {
      return CompletableFuture.completedFuture(
          keys.stream().collect(toImmutableMap(identity(), identity())));
    }).join();
    assertThrows(UnsupportedOperationException.class, result::clear);
  }

  @CacheSpec
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  void getAllBifunction_absent_null(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = CompletableFuture.completedFuture(nullMap());
    assertThat(cache.getAll(context.absentKeys(), (keys, executor) -> future))
        .failsWith(NullMapCompletionException.class);
  }

  @CacheSpec
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  void getAllBifunction_absent_nullValue(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThrows(NullPointerException.class, () ->
        cache.getAll(context.absentKeys(), (keys, executor) -> nullFuture()));
  }

  @CacheSpec
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  void getAllBifunction_absent_failure_checkedException(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var future = cache.getAll(context.absentKeys(),
        (keys, executor) -> CompletableFuture.failedFuture(new IOException()));
    assertThat(future).failsWith(CompletionException.class)
        .hasCauseThat().isInstanceOf(IOException.class);
    assertThat(context).stats().hits(0).misses(context.absentKeys().size()).success(0).failures(1);
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withThrowable(IOException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, loader = Loader.DISABLED, stats = Stats.DISABLED,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.VALUE, removalListener = Listener.DISABLED,
      evictionListener = Listener.DISABLED, expireAfterAccess = Expire.DISABLED,
      expireAfterWrite = Expire.DISABLED, expiry = CacheExpiry.DISABLED)
  void getAllBifunction_omittedKey_replacedDuringCompletion(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var loading = new CompletableFuture<Map<Int, Int>>();
    var batch = cache.getAll(Int.listOf(1, 2, 3), (keys, executor) -> loading);
    var key = Int.valueOf(2);
    var waiter = cache.getAll(List.of(key), (keys, executor) -> { throw new AssertionError(); });
    var proxy = requireNonNull(cache.asMap().get(key));
    var replacement = Int.futureOf(7);

    // Completing the omitted key runs the dependent before the bulk load removes its proxy
    var write = proxy.thenRun(() -> cache.put(key, replacement));
    assertThat(waiter).isNotDone();
    var loaded = Int.mapOf(1, 2, 3, 5);
    loading.complete(loaded);

    assertThat(write).isDone();
    assertThat(write).succeedsWithNull();
    assertThat(proxy).succeedsWithNull();
    assertThat(batch).isDone();
    assertThat(batch).succeedsWith(loaded);
    assertThat(waiter).isDone();
    assertThat(waiter).succeedsWith(Map.of());
    assertThat(cache.asMap().get(key)).isSameInstanceAs(replacement);
    context.cleanUp();
    assertThat(context).hasWeightedSize(14);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.EMPTY, removalListener = Listener.DISABLED,
      evictionListener = Listener.DISABLED, loader = Loader.DISABLED, stats = Stats.ENABLED,
      weigher = CacheWeigher.DISABLED, expireAfterAccess = Expire.DISABLED,
      expireAfterWrite = Expire.DISABLED, expiry = CacheExpiry.DISABLED)
  void getAllBifunction_failure_releasesWaiters(AsyncCache<Int, Int> cache, CacheContext context) {
    var key = context.absentKey();
    var other = Iterables.get(context.absentKeys(), 1);
    var loading = new CompletableFuture<Map<Int, Int>>();
    var owner = cache.getAll(List.of(key, other), (keys, executor) -> loading);
    var waiter = cache.getAll(List.of(key), (keys, executor) -> { throw new AssertionError(); });
    var pending = requireNonNull(cache.asMap().get(other));
    assertThat(waiter).isNotDone();

    // Replacing the key detaches its proxy, but the second caller is still waiting on it
    var replacement = context.absentValue().toFuture();
    cache.put(key, replacement);
    var failure = new IllegalStateException();
    loading.completeExceptionally(failure);

    for (var future : List.of(owner, waiter, pending)) {
      assertThat(future).isDone();
      assertThat(future).failsWith(CompletionException.class)
          .hasCauseThat().isSameInstanceAs(failure);
    }
    assertThat(cache.asMap().get(key)).isSameInstanceAs(replacement);
    assertThat(cache.asMap()).doesNotContainKey(other);
  }

  @CacheSpec
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  void getAllBifunction_absent_failure_runtimeException(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var future = cache.getAll(context.absentKeys(),
        (keys, executor) -> CompletableFuture.failedFuture(new IllegalStateException()));
    assertThat(future).failsWith(CompletionException.class)
        .hasCauseThat().isInstanceOf(IllegalStateException.class);
    assertThat(context).stats().hits(0).misses(context.absentKeys().size()).success(0).failures(1);
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withThrowable(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @CacheSpec
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  void getAllBifunction_absent_failure_error(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var future = cache.getAll(context.absentKeys(),
        (keys, executor) -> CompletableFuture.failedFuture(ExpectedError.INSTANCE));
    assertThat(future).failsWith(CompletionException.class)
        .hasCauseThat().isInstanceOf(ExpectedError.class);
    assertThat(context).stats().hits(0).misses(context.absentKeys().size()).success(0).failures(1);
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withThrowable(ExpectedError.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @CacheSpec
  @ParameterizedTest
  void getAllBifunction_absent_failure_timeout(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var future = cache.getAll(context.absentKeys(),
        (keys, executor) -> CompletableFuture.failedFuture(new TimeoutException()));
    assertThat(future).failsWith(CompletionException.class)
        .hasCauseThat().isInstanceOf(TimeoutException.class);
    assertThat(context).stats().hits(0).misses(context.absentKeys().size()).success(0).failures(1);
    assertThat(logEvents()).isEmpty();
  }

  @CacheSpec
  @ParameterizedTest
  void getAllBifunction_absent_failure_canceled(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var future = cache.getAll(context.absentKeys(),
        (keys, executor) -> CompletableFuture.failedFuture(new CancellationException()));
    assertThat(future).failsWith(CompletionException.class)
        .hasCauseThat().isInstanceOf(CancellationException.class);
    assertThat(context).stats().hits(0).misses(context.absentKeys().size()).success(0).failures(1);
    assertThat(logEvents()).isEmpty();
  }

  @CacheSpec
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  void getAllBifunction_absent_throwsCheckedException(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var error = assertThrows(CompletionException.class, () -> {
      cache.getAll(context.absentKeys(),
          (keys, executor) -> { throw uncheckedThrow(new IOException()); });
    });
    assertThat(error).hasCauseThat().isInstanceOf(IOException.class);

    int misses = context.absentKeys().size();
    assertThat(context).stats().hits(0).misses(misses).success(0).failures(1);
    assertThat(cache).doesNotContainKey(context.absentKey());
  }

  @CacheSpec
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  void getAllBifunction_absent_throwsRuntimeException(
      AsyncCache<Int, Int> cache, CacheContext context) {
    assertThrows(IllegalStateException.class, () -> {
      cache.getAll(context.absentKeys(),
          (keys, executor) -> { throw new IllegalStateException(); });
    });

    int misses = context.absentKeys().size();
    assertThat(context).stats().hits(0).misses(misses).success(0).failures(1);
    assertThat(cache).doesNotContainKey(context.absentKey());
  }

  @CacheSpec
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  void getAllBifunction_absent_throwsError(
      AsyncCache<Int, Int> cache, CacheContext context) {
    assertThrows(ExpectedError.class, () ->
        cache.getAll(context.absentKeys(), (keys, executor) -> { throw ExpectedError.INSTANCE; }));
    int misses = context.absentKeys().size();
    assertThat(context).stats().hits(0).misses(misses).success(0).failures(1);
    assertThat(cache).doesNotContainKey(context.absentKey());
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllBifunction_absent(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = cache.getAll(context.absentKeys(),
        (keys, executor) -> CompletableFuture.completedFuture(context.absent()));
    assertThat(future).succeedsWith(context.absent());

    int count = context.absentKeys().size();
    assertThat(context).stats().hits(0).misses(count).success(1).failures(0);
  }

  @CacheSpec
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  void getAllBifunction_absent_nullMapping(AsyncCache<Int, Int> cache, CacheContext context) {
    // A null value is not a valid mapping, so the batch is rejected rather than silently dropped
    context.absent().put(context.absentKey(), nullValue());
    assertThat(cache.getAll(context.absentKeys(), (keys, executor) ->
        CompletableFuture.completedFuture(context.absent())))
        .failsWith(CompletionException.class)
        .hasCauseThat().isInstanceOf(NullPointerException.class);
    int count = context.absentKeys().size();
    assertThat(context).stats().hits(0).misses(count).success(0).failures(1);
    assertThat(cache).hasSize(context.initialSize());
  }

  @CacheSpec
  @ParameterizedTest
  void getAllBifunction_absent_emptyMap(AsyncCache<Int, Int> cache, CacheContext context) {
    var result = cache.getAll(context.absentKeys(), (keys, executor) ->
        CompletableFuture.completedFuture(Map.of())).join();
    assertThat(result).isEmpty();
    int count = context.absentKeys().size();
    assertThat(context).stats().hits(0).misses(count).success(0).failures(1);
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllBifunction_present_partial(AsyncCache<Int, Int> cache, CacheContext context) {
    var expect = new HashMap<Int, Int>();
    expect.put(context.firstKey(), context.firstKey().negate());
    expect.put(context.middleKey(), context.middleKey().negate());
    expect.put(context.lastKey(), context.lastKey().negate());
    var result = cache.getAll(expect.keySet(), (keys, executor) -> {
      assertThat(keys.size()).isLessThan(expect.size());
      return CompletableFuture.completedFuture(
          keys.stream().collect(toImmutableMap(identity(), Int::negate)));
    }).join();

    assertThat(result).containsExactlyEntriesIn(expect);
    assertThat(context).stats().hits(expect.size()).misses(0).success(0).failures(0);
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING },
      executor = { CacheExecutor.DIRECT, CacheExecutor.THREADED })
  void getAllBifunction_exceeds(AsyncCache<Int, Int> cache, CacheContext context) {
    var result = cache.getAll(context.absentKeys(), (keys, executor) -> {
      var moreKeys = new ArrayList<Int>(keys);
      for (int i = 0; i < 10; i++) {
        moreKeys.add(Int.valueOf(ThreadLocalRandom.current().nextInt()));
      }
      return CompletableFuture.completedFuture(intern(Maps.toMap(moreKeys, Int::negate)));
    }).join();

    assertThat(result).containsExactlyKeys(context.absentKeys());
    assertThat(cache).hasSizeGreaterThan(context.initialSize() + context.absentKeys().size());
    assertThat(context).stats().hits(0).misses(result.size()).success(1).failures(0);
  }

  @CacheSpec
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  void getAllBifunction_exceeds_nullMapping(AsyncCache<Int, Int> cache, CacheContext context) {
    // A null value anywhere in the result, even an unrequested extra, rejects the whole batch
    context.absent().put(context.absentKey(), nullValue());
    var expectedKeys = Sets.filter(context.absentKeys(), key -> !context.absentKey().equals(key));
    assertThat(cache.getAll(expectedKeys, (keys, executor) ->
        CompletableFuture.completedFuture(context.absent())))
        .failsWith(CompletionException.class)
        .hasCauseThat().isInstanceOf(NullPointerException.class);
    int count = expectedKeys.size();
    assertThat(context).stats().hits(0).misses(count).success(0).failures(1);
    assertThat(cache).hasSize(context.initialSize());
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllBifunction_different(AsyncCache<Int, Int> cache, CacheContext context) {
    var actual = Maps.uniqueIndex(context.absentKeys(), Int::negate);
    var result = cache.getAll(context.absentKeys(), (keys, executor) -> {
      return CompletableFuture.completedFuture(actual);
    }).join();

    assertThat(result).isEmpty();
    assertThat(cache).hasSize(context.initialSize() + actual.size());
    assertThat(cache.synchronous().asMap()).containsAtLeastEntriesIn(actual);
    assertThat(context).stats().hits(0).misses(actual.size()).success(1).failures(0);
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllBifunction_duplicates(AsyncCache<Int, Int> cache, CacheContext context) {
    var absentKeys = ImmutableSet.copyOf(Iterables.limit(context.absentKeys(),
        Ints.saturatedCast(context.maximum().max() - context.initialSize())));
    var keys = Iterables.concat(absentKeys, absentKeys,
        context.original().keySet(), context.original().keySet());
    var result = cache.getAll(keys, (keysToLoad, executor) -> {
      assertThat(keysToLoad).containsNoDuplicates();
      return CompletableFuture.completedFuture(
          keysToLoad.stream().collect(toImmutableMap(identity(), Int::negate)));
    }).join();

    assertThat(result).containsExactlyKeys(keys);
    assertThat(context).stats().hits(context.initialSize())
        .misses(absentKeys.size()).success(1).failures(0);
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllBifunction_present_ordered_absent(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var keys = new ArrayList<>(context.absentKeys());
    Collections.shuffle(keys);

    var result = cache.getAll(keys, (keysToLoad, executor) -> {
      assertThat(keysToLoad).containsExactlyElementsIn(context.absentKeys());
      return CompletableFuture.completedFuture(
          keysToLoad.stream().collect(toImmutableMap(identity(), Int::negate)));
    }).join();
    assertThat(result).containsExactlyKeys(keys).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllBifunction_present_ordered_partial(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var keys = new ArrayList<>(context.original().keySet());
    keys.addAll(context.absentKeys());
    Collections.shuffle(keys);

    var result = cache.getAll(keys, (keysToLoad, executor) -> {
      assertThat(keysToLoad).containsExactlyElementsIn(context.absentKeys());
      return CompletableFuture.completedFuture(
          keysToLoad.stream().collect(toImmutableMap(identity(), Int::negate)));
    }).join();
    assertThat(result).containsExactlyKeys(keys).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllBifunction_present_ordered_present(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var keys = new ArrayList<>(context.original().keySet());
    Collections.shuffle(keys);

    var result = cache.getAll(keys, (keysToLoad, executor) -> {
      throw new AssertionError();
    }).join();
    assertThat(result).containsExactlyKeys(keys).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING },
      executor = CacheExecutor.THREADED)
  void getAllBifunction_canceled_individual(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var ready = new AtomicBoolean();
    var bulk = cache.getAll(context.absentKeys(), (keysToLoad, executor) -> {
      return CompletableFuture.supplyAsync(() -> {
        await().untilTrue(ready);
        return Maps.toMap(keysToLoad, Int::negate);
      }, executor);
    });
    for (var key : context.absentKeys()) {
      var future = cache.getIfPresent(key);
      requireNonNull(future);
      future.cancel(true);
      assertThat(future).hasCompletedExceptionally();
    }
    ready.set(true);
    bulk.join();

    await().untilAsserted(() -> {
      for (var key : context.absentKeys()) {
        assertThat(cache).containsKey(key);
      }
    });
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING },
      executor = CacheExecutor.THREADED)
  void getAllBifunction_canceled_bulk(AsyncCache<Int, Int> cache, CacheContext context) {
    var ready = new AtomicBoolean();
    var bulk = cache.getAll(context.absentKeys(), (keysToLoad, executor) -> {
      return CompletableFuture.supplyAsync(() -> {
        await().untilTrue(ready);
        return Maps.toMap(keysToLoad, Int::negate);
      }, executor);
    });
    var pending = context.absentKeys().stream()
        .map(key -> requireNonNull(cache.getIfPresent(key))).collect(toImmutableList());
    bulk.cancel(true);
    ready.set(true);

    CompletableFuture.allOf(pending.toArray(CompletableFuture[]::new))
        .orTimeout(10, TimeUnit.SECONDS)
        .join();
    for (var key : context.absentKeys()) {
      assertThat(cache).containsKey(key);
    }
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllBifunction_present_ordered_exceeds(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var keys = new ArrayList<>(context.original().keySet());
    keys.addAll(context.absentKeys());
    Collections.shuffle(keys);

    var result = cache.getAll(keys, (keysToLoad, executor) -> {
      var moreKeys = new ArrayList<Int>(keysToLoad);
      for (int i = 0; i < 10; i++) {
        moreKeys.add(Int.valueOf(ThreadLocalRandom.current().nextInt()));
      }
      return CompletableFuture.completedFuture(intern(Maps.toMap(moreKeys, Int::negate)));
    }).join();
    assertThat(result).containsExactlyKeys(keys).inOrder();
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllBifunction_badLoader(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThrows(LoadAllException.class, () ->
        cache.getAll(context.absentKeys(), (keys, executor) -> { throw new LoadAllException(); }));
    assertThat(cache).hasSize(context.initialSize());
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllBifunction_early_success(AsyncCache<Int, Int> cache, CacheContext context) {
    var key = context.absentKeys().iterator().next();
    var value = Int.valueOf(Integer.MAX_VALUE);

    var bulk = new CompletableFuture<Map<Int, Int>>();
    var result = cache.getAll(context.absentKeys(), (keysToLoad, executor) -> bulk);
    var future = cache.asMap().get(key);

    requireNonNull(future);
    future.complete(value);
    bulk.complete(context.absent()); // obtrudes the future's value

    assertThat(future).succeedsWith(context.absent().get(key));
    assertThat(result.join()).containsExactlyEntriesIn(context.absent());
    assertThat(cache.synchronous().asMap()).containsAtLeastEntriesIn(context.absent());
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllBifunction_early_failure(AsyncCache<Int, Int> cache, CacheContext context) {
    var key = context.absentKeys().iterator().next();
    var error = new IllegalStateException();

    var bulk = new CompletableFuture<Map<Int, Int>>();
    var result = cache.getAll(context.absentKeys(), (keysToLoad, executor) -> bulk);
    var future = cache.asMap().get(key);

    requireNonNull(future);
    future.completeExceptionally(error);

    bulk.complete(context.absent());
    assertThat(future).succeedsWith(context.absent().get(key));
    assertThat(cache.synchronous().asMap()).containsAtLeastEntriesIn(context.absent());
    if (result.isCompletedExceptionally()) {
      assertThat(result).failsWith(CompletionException.class)
          .hasCauseThat().isSameInstanceAs(error);
    } else {
      assertThat(result.join()).containsExactlyEntriesIn(context.absent());
    }
    assertThat(logEvents()).isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.SINGLETON, expiry = CacheExpiry.MOCKITO)
  void getAllBifunction_expiryFails(AsyncCache<Int, Int> cache, CacheContext context) {
    var error = new IllegalStateException();
    var pending = new ArrayList<CompletableFuture<Int>>();
    var absentKeys = List.of(context.absentKey(), Iterables.get(context.absentKeys(), 1));
    when(context.expiry().expireAfterRead(any(), any(), anyLong(), anyLong()))
        .thenAnswer(invocation -> {
          for (var key : absentKeys) {
            pending.add(requireNonNull(cache.asMap().get(key)));
          }
          throw error;
        }).thenReturn(context.expiryTime().timeNanos());

    var keys = new ArrayList<>(absentKeys);
    keys.add(context.firstKey());
    var thrown = assertThrows(IllegalStateException.class, () ->
        cache.getAll(keys, (keysToLoad, executor) -> { throw new AssertionError(); }));
    assertThat(thrown).isSameInstanceAs(error);

    assertThat(pending).hasSize(absentKeys.size());
    for (var future : pending) {
      assertThat(future).isDone();
      assertThat(future).failsWith(CompletionException.class)
          .hasCauseThat().isSameInstanceAs(error);
    }
    assertThat(cache).containsExactlyEntriesIn(context.original());
    assertThat(context).stats().hits(0).misses(0).success(0).failures(0);
    assertThat(cache.get(context.absentKey(), (key, executor) -> context.absentValue().toFuture()))
        .succeedsWith(context.absentValue());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.SINGLETON, expiry = CacheExpiry.MOCKITO)
  void getAllBifunction_expiryFails_replaced(AsyncCache<Int, Int> cache, CacheContext context) {
    var error = new IllegalStateException();
    var replacement = context.absentValue().toFuture();
    var pending = new AtomicReference<@Nullable CompletableFuture<Int>>();
    when(context.expiry().expireAfterRead(any(), any(), anyLong(), anyLong()))
        .thenAnswer(invocation -> {
          pending.set(requireNonNull(cache.asMap().get(context.absentKey())));
          var writer = CompletableFuture.runAsync(
              () -> cache.put(context.absentKey(), replacement), executor);
          await().until(writer::isDone);
          writer.join();
          throw error;
        }).thenReturn(context.expiryTime().timeNanos());

    var keys = List.of(context.absentKey(), context.firstKey());
    var thrown = assertThrows(IllegalStateException.class, () ->
        cache.getAll(keys, (keysToLoad, executor) -> { throw new AssertionError(); }));
    assertThat(thrown).isSameInstanceAs(error);

    var future = requireNonNull(pending.get());
    assertThat(future).isDone();
    assertThat(future).failsWith(CompletionException.class)
        .hasCauseThat().isSameInstanceAs(error);
    assertThat(cache.asMap().get(context.absentKey())).isSameInstanceAs(replacement);
    assertThat(cache.synchronous().asMap()).containsAtLeastEntriesIn(context.original());
    assertThat(context).stats().hits(0).misses(0).success(0).failures(0);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.EMPTY, loader = Loader.DISABLED, stats = Stats.ENABLED,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO, expiry = CacheExpiry.DISABLED,
      removalListener = Listener.DISABLED, evictionListener = Listener.DISABLED,
      expireAfterAccess = Expire.DISABLED, expireAfterWrite = Expire.DISABLED)
  void getAll_weigherFails_laterSuccessPreservesFailure(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var error = new IllegalStateException();
    when(context.weigher().weigh(any(), any())).thenReturn(1).thenThrow(error).thenReturn(1);

    var loading = new CompletableFuture<Map<Int, Int>>();
    var result = cache.getAll(Int.listOf(1, 2, 3), (keys, executor) -> loading);
    loading.complete(Int.mapOf(1, 10, 2, 20, 3, 30));

    assertThat(result).isDone();
    assertThat(result).failsWith(CompletionException.class).hasCauseThat().isSameInstanceAs(error);
    assertThat(cache).hasSize(2);
    assertThat(context).stats().misses(3).success(0).failures(1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.EMPTY, stats = Stats.ENABLED,
      maximumSize = Maximum.UNREACHABLE, weigher = CacheWeigher.MOCKITO)
  void getAll_weigherFails_preservesConcurrentReplacement(
      AsyncCache<Int, Int> cache, CacheContext context) throws InterruptedException {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var error = new IllegalStateException();
    when(context.weigher().weigh(any(), any())).thenAnswer(invocation -> {
      entered.countDown();
      assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
      throw error;
    }).thenReturn(99);

    var key = context.absentKey();
    var replacement = intern(Int.valueOf(99)).toFuture();
    var loader = new CompletableFuture<Map<Int, Int>>();
    var result = cache.getAll(Set.of(key), (keys, executor) -> loader);
    var completion = CompletableFuture.runAsync(
        () -> loader.complete(Map.of(key, context.absentValue())), executor);
    try {
      assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
      cache.put(key, replacement);
    } finally {
      release.countDown();
      await().until(completion::isDone);
    }
    assertThat(completion).succeedsWithNull();
    assertThat(result).isDone();
    assertThat(result).failsWith(CompletionException.class)
        .hasCauseThat().isSameInstanceAs(error);

    cache.synchronous().cleanUp();
    assertThat(cache.asMap().get(key)).isSameInstanceAs(replacement);
    assertThat(cache).containsExactlyEntriesIn(Map.of(key, Int.valueOf(99)));
    assertThat(context).hasWeightedSize(99);
    assertThat(context).stats().hits(0).misses(1).success(0).failures(1);
  }

  /* --------------- put --------------- */

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void put_nullKey(AsyncCache<Int, Int> cache, CacheContext context) {
    var value = context.absentValue().toFuture();
    assertThrows(NullPointerException.class, () -> cache.put(nullKey(), value));
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void put_nullValue(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThrows(NullPointerException.class, () -> cache.put(context.absentKey(), nullFuture()));
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void put_nullKeyAndValue(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.put(nullKey(), nullFuture()));
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void put_insert_failure_before(AsyncCache<Int, Int> cache, CacheContext context) {
    var failedFuture = CompletableFuture.<Int>failedFuture(new IllegalStateException());

    cache.put(context.absentKey(), failedFuture);
    assertThat(cache).hasSize(context.initialSize());
    assertThat(cache).doesNotContainKey(context.absentKey());
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withThrowable(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void put_insert_failure_after(AsyncCache<Int, Int> cache, CacheContext context) {
    var failedFuture = new CompletableFuture<Int>();

    cache.put(context.absentKey(), failedFuture);
    failedFuture.completeExceptionally(new IllegalStateException());
    assertThat(cache).doesNotContainKey(context.absentKey());
    assertThat(cache).hasSize(context.initialSize());
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withThrowable(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void put_insert_failure_after_noLog(AsyncCache<Int, Int> cache, CacheContext context) {
    var future1 = new CompletableFuture<@Nullable Int>();
    var future2 = new CompletableFuture<Int>();
    var future3 = new CompletableFuture<Int>();
    cache.put(Iterables.get(context.absentKeys(), 0), future1);
    cache.put(Iterables.get(context.absentKeys(), 1), future2);
    cache.put(Iterables.get(context.absentKeys(), 2), future3);
    future1.complete(null);
    future2.completeExceptionally(new TimeoutException());
    future3.completeExceptionally(new CancellationException());
    assertThat(cache).doesNotContainKey(Iterables.get(context.absentKeys(), 0));
    assertThat(cache).doesNotContainKey(Iterables.get(context.absentKeys(), 1));
    assertThat(cache).doesNotContainKey(Iterables.get(context.absentKeys(), 2));
    assertThat(cache).hasSize(context.initialSize());
    assertThat(logEvents()).isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void put_insert_null(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = CompletableFuture.completedFuture(nullValue());

    cache.put(context.absentKey(), future);
    assertThat(cache).hasSize(context.initialSize());
    assertThat(cache).doesNotContainKey(context.absentKey());
    assertThat(logEvents()).isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void put_insert(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<Int>();
    cache.put(context.absentKey(), future);
    assertThat(cache).hasSize(context.initialSize() + 1);
    assertThat(context).stats().hits(0).misses(0).success(0).failures(0);
    assertThat(cache.getIfPresent(context.absentKey())).isSameInstanceAs(future);

    future.complete(context.absentValue());
    assertThat(cache).hasSize(context.initialSize() + 1);
    assertThat(context).stats().hits(1).misses(0).success(1).failures(0);
    assertThat(cache).containsEntry(context.absentKey(), context.absentValue());
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void put_insert_completed(AsyncCache<Int, Int> cache, CacheContext context) {
    var value = context.absentValue().toFuture();
    cache.put(context.absentKey(), value);
    assertThat(cache).hasSize(context.initialSize() + 1);
    assertThat(context).stats().hits(0).misses(0).success(0).failures(0);
    assertThat(cache).containsEntry(context.absentKey(), context.absentValue());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, implementation = Implementation.Caffeine,
      compute = Compute.ASYNC, keys = ReferenceType.STRONG, values = ReferenceType.STRONG,
      stats = Stats.DISABLED, maximumSize = Maximum.UNREACHABLE, weigher = CacheWeigher.TEN,
      loader = Loader.IDENTITY, executor = CacheExecutor.DEFAULT,
      removalListener = Listener.DISABLED, evictionListener = Listener.DISABLED,
      expiry = CacheExpiry.MOCKITO, expiryTime = Expire.ONE_MINUTE,
      expireAfterAccess = Expire.DISABLED, expireAfterWrite = Expire.DISABLED,
      refreshAfterWrite = Expire.DISABLED)
  void put_completesBeforeRegistration_finalizesMetadata(CacheContext context) {
    var future = new CompletableFuture<Int>();
    var completedOnSubmit = new AtomicBoolean();
    var dependentsAtCompletion = new AtomicInteger(-1);
    context.caffeine().executor(task -> {
      if (completedOnSubmit.compareAndSet(false, true)) {
        dependentsAtCompletion.set(future.getNumberOfDependents());
        future.complete(context.absentValue());
      }
      task.run();
    });
    var cache = context.buildAsync(Loader.IDENTITY);
    cache.put(context.absentKey(), future);
    cache.synchronous().cleanUp();

    assertThat(completedOnSubmit.get()).isTrue();
    assertThat(dependentsAtCompletion.get()).isEqualTo(0);
    assertThat(future).succeedsWith(context.absentValue());
    assertThat(cache).containsEntry(context.absentKey(), context.absentValue());
    assertThat(cache.synchronous().policy().eviction().orElseThrow().weightedSize()).hasValue(10);
    assertThat(cache.synchronous().policy().expireVariably().orElseThrow()
        .getExpiresAfter(context.absentKey())).hasValue(Duration.ofMinutes(1));
    verify(context.expiry()).expireAfterCreate(any(), any(), anyLong());
    verify(context.expiry(), never()).expireAfterUpdate(any(), any(), anyLong(), anyLong());

    context.ticker().advance(Duration.ofMinutes(2));
    cache.synchronous().cleanUp();
    assertThat(cache).isEmpty();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY)
  void put_readyFuture_doesNotRecordALoad(AsyncCache<Int, Int> cache, CacheContext context) {
    cache.put(context.absentKey(), context.absentValue().toFuture());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, stats = Stats.ENABLED)
  void put_inFlightFuture_recordsTheLoad(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<Int>();
    cache.put(context.absentKey(), future);
    future.complete(context.absentValue());

    assertThat(context).stats().hits(0).misses(0).success(1).failures(0);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expiry = CacheExpiry.MOCKITO)
  void put_sameInstance_completionRegisteredOnce(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<Int>();
    cache.put(context.absentKey(), future);
    cache.put(context.absentKey(), future);
    assertThat(cache).hasSize(context.initialSize() + 1);
    assertThat(cache.getIfPresent(context.absentKey())).isSameInstanceAs(future);

    // A write records no load, so the finalization the handler performs is what counts it, arriving
    // as the creation that the async sentinel routes it to
    future.complete(context.absentValue());
    assertThat(context).removalNotifications().isEmpty();
    verify(context.expiry()).expireAfterCreate(any(), any(), anyLong());
    verify(context.expiry(), never()).expireAfterUpdate(any(), any(), anyLong(), anyLong());
    assertThat(context).stats().hits(1).misses(0).success(1).failures(0);
    assertThat(cache).containsEntry(context.absentKey(), context.absentValue());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expiry = CacheExpiry.MOCKITO)
  void put_reregisteredInstance_completionRegisteredTwice(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var f1 = new CompletableFuture<Int>();
    var f2 = new CompletableFuture<Int>();
    cache.put(context.absentKey(), f1);
    cache.put(context.absentKey(), f2);
    cache.put(context.absentKey(), f1);
    assertThat(cache).hasSize(context.initialSize() + 1);
    assertThat(cache.getIfPresent(context.absentKey())).isSameInstanceAs(f1);

    // Re-inserting a previously registered instance re-registers its completion handler, as the
    // identity dedup only skips consecutive same-instance puts. A single completion then runs
    // handleCompletion twice, but the second finalizes nothing: the entry no longer carries the
    // async sentinel, so the quiet replace preserves its expiration rather than charging the
    // creation again as an update. The load is still counted once per handler.
    f1.complete(context.absentValue());
    verify(context.expiry()).expireAfterCreate(any(), any(), anyLong());
    verify(context.expiry(), never()).expireAfterUpdate(any(), any(), anyLong(), anyLong());
    assertThat(context).stats().hits(1).misses(0).success(2).failures(0);
    assertThat(cache).containsEntry(context.absentKey(), context.absentValue());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.UNREACHABLE, weigher = CacheWeigher.TEN)
  void put_sameInstance_completesDuringWrite(AsyncCache<Int, Int> cache, CacheContext context) {
    // The put weighs the in-flight future, then waits for the entry that the load installs with
    // the completed future, so it registers no completion and must not leave the in-flight weight
    var future = new CompletableFuture<Int>();
    var computing = new AtomicBoolean();
    var writer = new AtomicReference<@Nullable Thread>();
    var put = CompletableFuture.runAsync(() -> {
      await().untilTrue(computing);
      writer.set(Thread.currentThread());
      cache.put(context.absentKey(), future);
    }, executor);

    var result = cache.get(context.absentKey(), (key, executor) -> {
      computing.set(true);
      await().until(() -> isBlockedOnBin(writer.get()));
      future.complete(context.absentValue());
      return future;
    });
    assertThat(result).succeedsWith(context.absentValue());
    assertThat(put).succeedsWithNull();

    assertThat(cache).containsEntry(context.absentKey(), context.absentValue());
    assertThat(cache.synchronous().policy().eviction().orElseThrow()
        .weightOf(context.absentKey())).hasValue(10);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.UNREACHABLE, weigher = CacheWeigher.MOCKITO)
  void put_sameInstance_completesDuringWrite_weigherFails(
      AsyncCache<Int, Int> cache, CacheContext context) {
    // The load's insertion weighs the completed value, and the put's re-finalization of the
    // completion it raced weighs it again; a weigher that throws there removes the mapping. The
    // put runs on this thread, where its log is captured, and the load on another
    var error = new IllegalStateException();
    when(context.weigher().weigh(any(), any())).thenReturn(10).thenThrow(error);
    var future = new CompletableFuture<Int>();
    var computing = new AtomicBoolean();
    var writer = Thread.currentThread();
    var loaded = new AtomicReference<@Nullable CompletableFuture<Int>>();
    var load = CompletableFuture.runAsync(() -> loaded.set(
        cache.get(context.absentKey(), (key, executor) -> {
          computing.set(true);
          await().until(() -> isBlockedOnBin(writer));
          future.complete(context.absentValue());
          return future;
        })), executor);

    await().untilTrue(computing);
    cache.put(context.absentKey(), future);
    assertThat(load).succeedsWithNull();
    assertThat(loaded.get()).succeedsWith(context.absentValue());

    assertThat(cache).doesNotContainKey(context.absentKey());
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withThrowable(error)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  /** Returns whether the thread is waiting to lock a hash bin of a {@link ConcurrentHashMap}. */
  private static boolean isBlockedOnBin(@Nullable Thread thread) {
    if ((thread == null) || (thread.getState() != BLOCKED)) {
      return false;
    }
    var stackTrace = thread.getStackTrace();
    return (stackTrace.length > 0)
        && stackTrace[0].getClassName().equals(ConcurrentHashMap.class.getName());
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = { Population.SINGLETON, Population.FULL })
  void put_replace_failure_before(AsyncCache<Int, Int> cache, CacheContext context) {
    var failedFuture = CompletableFuture.<Int>failedFuture(new IllegalStateException());

    cache.put(context.middleKey(), failedFuture);
    assertThat(cache).hasSize(context.initialSize() - 1);
    assertThat(cache).doesNotContainKey(context.middleKey());
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withThrowable(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = { Population.SINGLETON, Population.FULL })
  void put_replace_failure_after(AsyncCache<Int, Int> cache, CacheContext context) {
    var failedFuture = new CompletableFuture<Int>();

    cache.put(context.middleKey(), failedFuture);
    failedFuture.completeExceptionally(new IllegalStateException());
    assertThat(cache).doesNotContainKey(context.middleKey());
    assertThat(cache).hasSize(context.initialSize() - 1);
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withThrowable(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, loader = Loader.DISABLED, stats = Stats.DISABLED,
      removalListener = Listener.CONSUMING, evictionListener = Listener.DISABLED,
      weigher = CacheWeigher.DISABLED, expireAfterAccess = Expire.DISABLED,
      expireAfterWrite = Expire.DISABLED, expiry = CacheExpiry.DISABLED)
  void put_pendingReplacements_notifyByIdentity(AsyncCache<Int, Int> cache, CacheContext context) {
    var listener = (ConsumingRemovalListener<Int, Int>) context.removalListener();
    var key = context.absentKey();
    var original = context.absentValue();
    var replacement = new Int(original);
    var first = new CompletableFuture<Int>();
    var middle = new CompletableFuture<Int>();
    var last = new CompletableFuture<Int>();
    cache.put(key, first);
    cache.put(key, middle);
    cache.put(key, last);

    // The middle future decides which replacement changed the value by identity
    first.complete(original);
    last.complete(replacement);
    assertThat(listener.removed()).isEmpty();
    middle.complete(original);

    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(key, original).exclusively();
    assertThat(Iterables.getOnlyElement(listener.removed()).value()).isSameInstanceAs(original);
    context.clearRemovalNotifications();

    assertThat(cache.asMap().remove(key)).isSameInstanceAs(last);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(key, replacement).exclusively();
    assertThat(Iterables.getOnlyElement(listener.removed()).value()).isSameInstanceAs(replacement);
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void put_replace_nullValue(AsyncCache<Int, Int> cache, CacheContext context) {
    var removed = new HashMap<Int, Int>();
    var value = CompletableFuture.completedFuture(nullValue());
    for (Int key : context.firstMiddleLastKeys()) {
      cache.put(key, value);
      assertThat(cache).doesNotContainKey(key);
      removed.put(key, requireNonNull(context.original().get(key)));
    }
    int count = context.firstMiddleLastKeys().size();
    assertThat(cache).hasSize(context.initialSize() - count);
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(removed).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void put_replace_differentValue(AsyncCache<Int, Int> cache, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      var newValue = context.absentValue().toFuture();
      cache.put(key, newValue);
      assertThat(cache).containsEntry(key, newValue);
      replaced.put(key, requireNonNull(context.original().get(key)));
    }

    assertThat(cache).hasSize(context.initialSize());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  @ParameterizedTest
  @CheckMaxLogLevel(ERROR)
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      executor = CacheExecutor.REJECTING, executorFailure = ExecutorFailure.EXPECTED,
      removalListener = Listener.CONSUMING)
  void put_replace_differentValue_rejectingExecutor(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      var newValue = context.absentValue().toFuture();
      cache.put(key, newValue);
      assertThat(cache).containsEntry(key, newValue);
      replaced.put(key, requireNonNull(context.original().get(key)));
    }

    assertThat(cache).hasSize(context.initialSize());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  /* --------------- misc --------------- */

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.EMPTY,
      executor = CacheExecutor.DIRECT, removalListener = Listener.MOCKITO)
  void removalListener_interrupted_inFlight(AsyncCache<Int, Int> cache, CacheContext context) {
    // The future's dependent stage would otherwise swallow the listener's failure
    doAnswer(invocation -> { throw uncheckedThrow(new InterruptedException()); })
        .when(context.removalListener()).onRemoval(any(), any(), any());
    var future = new CompletableFuture<Int>();
    cache.put(context.absentKey(), future);
    cache.asMap().remove(context.absentKey());
    try {
      future.complete(context.absentValue());
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
    assertThat(logEvents()
        .withMessage("Exception thrown by removal listener")
        .withThrowable(InterruptedException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(ERROR)
  @CacheSpec(population = Population.EMPTY, executor = CacheExecutor.REJECTING,
      executorFailure = ExecutorFailure.EXPECTED, removalListener = Listener.MOCKITO)
  void removalListener_submit_error_log_inFlight(
      AsyncCache<Int, Int> cache, CacheContext context) {
    // The removal submits a task and so does the completion, on the thread completing the future
    // The fallback runs on the completing thread and must guard the listener too
    doAnswer(invocation -> { throw uncheckedThrow(new InterruptedException()); })
        .when(context.removalListener()).onRemoval(any(), any(), any());
    var future = new CompletableFuture<Int>();
    cache.put(context.absentKey(), future);
    cache.asMap().remove(context.absentKey());
    try {
      future.complete(context.absentValue());
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
    assertThat(logEvents()
        .withMessage("Exception thrown by removal listener")
        .withThrowable(InterruptedException.class)
        .withLevel(WARN))
        .hasSize(1);
    assertThat(logEvents()
        .withMessage("Exception thrown when submitting removal listener")
        .withThrowable(RejectedExecutionException.class)
        .withLevel(ERROR))
        .hasSize(2);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void remove_incomplete(AsyncCache<Int, Int> cache, CacheContext context) {
    checkRetryWhenIncomplete(cache, context, map ->
        map.remove(context.firstKey(), context.absentValue()));
    assertThat(cache).doesNotContainKey(context.firstKey());
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void replace_incomplete(AsyncCache<Int, Int> cache, CacheContext context) {
    checkRetryWhenIncomplete(cache, context, map ->
        map.replace(context.firstKey(), context.absentValue()));
    assertThat(cache).doesNotContainKey(context.firstKey());
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void replaceConditionally_incomplete(AsyncCache<Int, Int> cache, CacheContext context) {
    checkRetryWhenIncomplete(cache, context, map ->
        map.replace(context.firstKey(), context.absentValue(), context.absentValue()));
    assertThat(cache).doesNotContainKey(context.firstKey());
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void computeIfPresent_incomplete(AsyncCache<Int, Int> cache, CacheContext context) {
    checkRetryWhenIncomplete(cache, context, map ->
        map.computeIfPresent(context.firstKey(), (k, v) -> context.absentValue()));
    assertThat(cache).doesNotContainKey(context.firstKey());
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void compute_incomplete(AsyncCache<Int, Int> cache, CacheContext context) {
    checkRetryWhenIncomplete(cache, context, map ->
        map.compute(context.firstKey(), (k, v) -> context.absentValue()));
    assertThat(cache).containsEntry(context.firstKey(), context.absentValue());
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void merge_incomplete(AsyncCache<Int, Int> cache, CacheContext context) {
    checkRetryWhenIncomplete(cache, context, map ->
        map.merge(context.firstKey(), context.absentValue(), (v1, v2) -> null));
    assertThat(cache).containsEntry(context.firstKey(), context.absentValue());
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void remove_incomplete_loaded(AsyncCache<Int, Int> cache, CacheContext context) {
    checkWaitsWhenIncomplete(cache, context, map ->
        map.remove(context.firstKey(), context.absentValue()));
    assertThat(cache).containsEntry(context.firstKey(), context.absentKey());
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void replace_incomplete_loaded(AsyncCache<Int, Int> cache, CacheContext context) {
    checkWaitsWhenIncomplete(cache, context, map ->
        map.replace(context.firstKey(), context.absentValue()));
    assertThat(cache).containsEntry(context.firstKey(), context.absentValue());
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void replaceConditionally_incomplete_loaded(AsyncCache<Int, Int> cache, CacheContext context) {
    checkWaitsWhenIncomplete(cache, context, map ->
        map.replace(context.firstKey(), context.absentKey(), context.absentValue()));
    assertThat(cache).containsEntry(context.firstKey(), context.absentValue());
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void computeIfPresent_incomplete_loaded(AsyncCache<Int, Int> cache, CacheContext context) {
    checkWaitsWhenIncomplete(cache, context, map ->
        map.computeIfPresent(context.firstKey(), (k, v) -> context.absentValue()));
    assertThat(cache).containsEntry(context.firstKey(), context.absentValue());
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void compute_incomplete_loaded(AsyncCache<Int, Int> cache, CacheContext context) {
    checkWaitsWhenIncomplete(cache, context, map -> map.compute(context.firstKey(),
        (k, v) -> (v == null) ? context.absentKey() : context.absentValue()));
    assertThat(cache).containsEntry(context.firstKey(), context.absentValue());
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void merge_incomplete_loaded(AsyncCache<Int, Int> cache, CacheContext context) {
    checkWaitsWhenIncomplete(cache, context, map ->
        map.merge(context.firstKey(), context.absentValue(), (v1, v2) -> null));
    assertThat(cache).doesNotContainKey(context.firstKey());
  }

  /**
   * Runs the write while a load of the entry is in flight and completes the load with a value once
   * the writer waits on it, so only a write that waited reaches the state that the caller asserts.
   */
  private static void checkWaitsWhenIncomplete(AsyncCache<Int, Int> cache,
      CacheContext context, Consumer<Map<Int, Int>> write) {
    var done = new AtomicBoolean();
    var started = new AtomicBoolean();
    var writer = new AtomicReference<@Nullable Thread>();
    var writeTask = new AtomicReference<@Nullable CompletableFuture<?>>();
    var future = new CompletableFuture<Int>();
    cache.asMap().compute(context.firstKey(), (k, v) -> {
      writeTask.set(CompletableFuture.runAsync(() -> {
        writer.set(Thread.currentThread());
        started.set(true);
        write.accept(cache.synchronous().asMap());
        done.set(true);
      }, executor));
      await().untilTrue(started);
      var threadState = EnumSet.of(BLOCKED, WAITING);
      await().until(() -> {
        var thread = writer.get();
        return (thread != null) && threadState.contains(thread.getState());
      });
      return future;
    });
    await().until(() -> done.get() || isJoining(requireNonNull(writer.get())));
    future.complete(context.absentKey());
    var task = requireNonNull(writeTask.get());
    await().until(task::isDone);
    assertThat(task).succeedsWithNull();
  }

  private static boolean isJoining(Thread thread) {
    return (thread.getState() == WAITING) && Arrays.stream(thread.getStackTrace()).anyMatch(frame ->
        frame.getClassName().equals(CompletableFuture.class.getName())
            && frame.getMethodName().equals("join"));
  }

  private static void checkRetryWhenIncomplete(AsyncCache<Int, Int> cache,
      CacheContext context, Consumer<Map<Int, Int>> write) {
    var done = new AtomicBoolean();
    var started = new AtomicBoolean();
    var writer = new AtomicReference<@Nullable Thread>();
    var writeTask = new AtomicReference<@Nullable CompletableFuture<?>>();
    var future = new CompletableFuture<Int>() {
      @Override public boolean isDone() {
        return done.get() && super.isDone();
      }
    };
    cache.asMap().compute(context.firstKey(), (k, v) -> {
      writeTask.set(CompletableFuture.runAsync(() -> {
        writer.set(Thread.currentThread());
        started.set(true);
        write.accept(cache.synchronous().asMap());
        done.set(true);
      }, executor));
      await().untilTrue(started);
      var threadState = EnumSet.of(BLOCKED, WAITING);
      await().until(() -> {
        var thread = writer.get();
        return (thread != null) && threadState.contains(thread.getState());
      });
      return future;
    });
    future.completeExceptionally(new Exception());
    var task = requireNonNull(writeTask.get());
    await().until(task::isDone);
    assertThat(task).succeedsWithNull();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, removalListener = Listener.MOCKITO)
  void removalListener_nullValue(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<@Nullable Int>();
    cache.put(context.absentKey(), future);
    future.complete(null);

    // A typed any() matches only non-null arguments, so it could not see a null value delivered
    verifyNoInteractions(context.removalListener());
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.EMPTY, stats = Stats.ENABLED,
      maximumSize = Maximum.UNREACHABLE, weigher = CacheWeigher.MOCKITO)
  void handleCompletion_weigherFails_preservesConcurrentReplacement(
      AsyncCache<Int, Int> cache, CacheContext context) throws InterruptedException {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var error = new IllegalStateException();
    when(context.weigher().weigh(any(), any())).thenAnswer(invocation -> {
      entered.countDown();
      assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
      throw error;
    }).thenReturn(99);

    var key = context.absentKey();
    var replacement = intern(Int.valueOf(99)).toFuture();
    var future = new CompletableFuture<Int>();
    cache.put(key, future);
    var completion = CompletableFuture.runAsync(
        () -> future.complete(context.absentValue()), executor);
    try {
      assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
      cache.put(key, replacement);
    } finally {
      release.countDown();
      await().until(completion::isDone);
    }
    assertThat(completion).succeedsWithNull();
    assertThat(future).succeedsWith(context.absentValue());

    cache.synchronous().cleanUp();
    assertThat(cache.asMap().get(key)).isSameInstanceAs(replacement);
    assertThat(cache).containsExactlyEntriesIn(Map.of(key, Int.valueOf(99)));
    assertThat(context).hasWeightedSize(99);
    assertThat(context).stats().hits(0).misses(0).success(0).failures(1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(ERROR)
  @CacheSpec(population = Population.EMPTY)
  void handleCompletion_brokenFuture_inFlight(
      AsyncCache<Int, Int> cache, CacheContext context) {
    CompletableFuture<Int> future = Mockito.spy();
    ArgumentCaptor<BiConsumer<@Nullable Int, @Nullable Throwable>> captor =
        ArgumentCaptor.captor();
    doReturn(future).when(future).whenComplete(captor.capture());
    cache.put(context.absentKey(), future);

    assertThat(future.isDone()).isFalse();
    assertThat(future.isCompletedExceptionally()).isFalse();

    var futureToString = future.toString();
    captor.getValue().accept(context.absentValue(), /* error */ null);

    assertThat(context).stats().hits(0).misses(0).success(0).failures(1);
    assertThat(cache).doesNotContainKey(context.absentKey());
    assertThat(logEvents()
        .withMessage(msg -> msg.contains("An invalid state was detected"))
        .withMessage(msg -> msg.contains("key: " + context.absentKey()))
        .withMessage(msg -> msg.contains("key type: " + Int.class.getName()))
        .withMessage(msg -> msg.contains("value type: " + Int.class.getName()))
        .withMessage(msg -> msg.contains("future: " + futureToString))
        .withThrowable(IllegalStateException.class)
        .withLevel(ERROR)
        .exclusively())
        .hasSize(1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(ERROR)
  @CacheSpec(population = Population.EMPTY)
  void handleCompletion_brokenFuture_cancel(
      AsyncCache<Int, Int> cache, CacheContext context) {
    CompletableFuture<Int> future = Mockito.spy();
    ArgumentCaptor<BiConsumer<@Nullable Int, @Nullable Throwable>> captor =
        ArgumentCaptor.captor();
    doReturn(future).when(future).whenComplete(captor.capture());
    cache.put(context.absentKey(), future);

    future.cancel(true);
    assertThat(future).isDone();
    assertThat(future.isCancelled()).isTrue();
    assertThat(future).hasCompletedExceptionally();

    var futureToString = future.toString();
    captor.getValue().accept(context.absentValue(), /* error */ null);

    assertThat(context).stats().hits(0).misses(0).success(0).failures(1);
    assertThat(cache).doesNotContainKey(context.absentKey());
    assertThat(logEvents()
        .withMessage(msg -> msg.contains("An invalid state was detected"))
        .withMessage(msg -> msg.contains("key: " + context.absentKey()))
        .withMessage(msg -> msg.contains("key type: " + Int.class.getName()))
        .withMessage(msg -> msg.contains("value type: " + Int.class.getName()))
        .withMessage(msg -> msg.contains("future: " + futureToString))
        .withThrowable(IllegalStateException.class)
        .withLevel(ERROR)
        .exclusively())
        .hasSize(1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(ERROR)
  @CacheSpec(population = Population.EMPTY)
  void handleCompletion_brokenFuture_nullValue(
      AsyncCache<Int, Int> cache, CacheContext context) {
    CompletableFuture<@Nullable Int> future = Mockito.spy();
    ArgumentCaptor<BiConsumer<@Nullable Int, @Nullable Throwable>> captor =
        ArgumentCaptor.captor();
    doReturn(future).when(future).whenComplete(captor.capture());
    cache.put(context.absentKey(), future);

    future.complete(null);
    assertThat(future).isDone();
    assertThat(future.isCancelled()).isFalse();
    assertThat(future.isCompletedExceptionally()).isFalse();

    var futureToString = future.toString();
    captor.getValue().accept(context.absentValue(), /* error */ null);

    assertThat(context).stats().hits(0).misses(0).success(0).failures(1);
    assertThat(cache).doesNotContainKey(context.absentKey());
    assertThat(logEvents()
        .withMessage(msg -> msg.contains("An invalid state was detected"))
        .withMessage(msg -> msg.contains("key: " + context.absentKey()))
        .withMessage(msg -> msg.contains("key type: " + Int.class.getName()))
        .withMessage(msg -> msg.contains("value type: " + Int.class.getName()))
        .withMessage(msg -> msg.contains("future: " + futureToString))
        .withThrowable(IllegalStateException.class)
        .withLevel(ERROR)
        .exclusively())
        .hasSize(1);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY)
  void handleCompletion_completedWrite_obtrudedNull(
      AsyncCache<Int, Int> cache, CacheContext context) {
    // the write observes a completed value, so a result changed during it is not a load failure
    var future = new CompletableFuture<@Nullable Int>() {
      @Override public @Nullable Int join() {
        var value = super.join();
        obtrudeValue(null);
        return value;
      }
    };
    future.complete(context.absentValue());
    cache.put(context.absentKey(), future);

    assertThat(context).stats().hits(0).misses(0).success(0).failures(0);
    assertThat(cache).doesNotContainKey(context.absentKey());
  }

  @ParameterizedTest
  @CheckMaxLogLevel(ERROR)
  @CacheSpec(population = Population.EMPTY)
  void handleCompletion_completedWrite_brokenFuture(
      AsyncCache<Int, Int> cache, CacheContext context) {
    // reports a failure after the write observes the value, but completes its dependents with it
    var future = new CompletableFuture<Int>() {
      boolean broken;

      @Override public boolean isCompletedExceptionally() {
        boolean failed = broken;
        broken = true;
        return failed;
      }
    };
    future.complete(context.absentValue());
    cache.put(context.absentKey(), future);

    assertThat(context).stats().hits(0).misses(0).success(0).failures(0);
    assertThat(cache).doesNotContainKey(context.absentKey());
    assertThat(logEvents()
        .withMessage(msg -> msg.contains("An invalid state was detected"))
        .withThrowable(IllegalStateException.class)
        .withLevel(ERROR)
        .exclusively())
        .hasSize(1);
  }

  @CacheSpec
  @ParameterizedTest
  void serialize(AsyncCache<Int, Int> cache) {
    assertThat(cache).isReserialize();
  }

  @SuppressWarnings({"TypeParameterUnusedInFormals", "unchecked"})
  private static <E extends Throwable> E uncheckedThrow(Throwable throwable) throws E {
    throw (E) throwable;
  }

  private static final class LoadAllException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    LoadAllException() {
      super(/* message= */ null, /* cause= */ null,
          /* enableSuppression= */ false, /* writableStackTrace= */ false);
    }
  }
}
