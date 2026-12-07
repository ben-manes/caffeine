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

import static com.github.benmanes.caffeine.cache.AsyncCacheSubject.assertThat;
import static com.github.benmanes.caffeine.cache.CacheContext.intern;
import static com.github.benmanes.caffeine.cache.CacheContextSubject.assertThat;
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
import static com.github.benmanes.caffeine.testing.Nullness.nullRef;
import static com.github.benmanes.caffeine.testing.Threads.executor;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.util.concurrent.Uninterruptibles.awaitUninterruptibly;
import static java.lang.Thread.State.BLOCKED;
import static java.lang.Thread.State.TERMINATED;
import static java.lang.Thread.State.WAITING;
import static java.util.Objects.requireNonNull;
import static java.util.function.Function.identity;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.slf4j.event.Level.TRACE;
import static org.slf4j.event.Level.WARN;

import java.io.Serializable;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;

import com.github.benmanes.caffeine.cache.CacheSpec.CacheExecutor;
import com.github.benmanes.caffeine.cache.CacheSpec.CacheWeigher;
import com.github.benmanes.caffeine.cache.CacheSpec.Compute;
import com.github.benmanes.caffeine.cache.CacheSpec.ExecutorFailure;
import com.github.benmanes.caffeine.cache.CacheSpec.Listener;
import com.github.benmanes.caffeine.cache.CacheSpec.Loader;
import com.github.benmanes.caffeine.cache.CacheSpec.Maximum;
import com.github.benmanes.caffeine.cache.CacheSpec.Population;
import com.github.benmanes.caffeine.cache.CacheSpec.ReferenceType;
import com.github.benmanes.caffeine.cache.CacheSpec.Stats;
import com.github.benmanes.caffeine.cache.LocalAsyncCache.AsyncBulkCompleter.NullMapCompletionException;
import com.github.benmanes.caffeine.testing.Int;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.collect.Maps;
import com.google.common.primitives.Ints;
import com.google.common.testing.FakeTicker;
import com.google.common.testing.SerializableTester;

/**
 * The test cases for the {@link AsyncLoadingCache} interface that simulate the most generic usages.
 *
 * @author ben.manes@gmail.com (Ben Manes)
 */
@CheckNoEvictions @CheckMaxLogLevel(TRACE)
final class AsyncLoadingCacheTest {

  /* --------------- getIfPresent --------------- */

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, loader = Loader.IDENTITY, stats = Stats.ENABLED)
  void getIfPresent_inFlight_recordsMissConsistentlyWithGetAllPresent(
      AsyncLoadingCache<Int, Int> cache) {
    // An in-flight future is absent to a query (getIfReady returns null), so the synchronous view
    // records a miss rather than a hit, as getAllPresent does
    var future = new CompletableFuture<@Nullable Int>();
    cache.put(Int.valueOf(1), future);

    assertThat(cache.synchronous().getIfPresent(Int.valueOf(1))).isNull();
    assertThat(cache.synchronous().getAllPresent(Int.listOf(1))).isExhaustivelyEmpty();
    assertThat(cache.synchronous().stats().hitCount()).isEqualTo(0);
    assertThat(cache.synchronous().stats().missCount()).isEqualTo(2);
    future.complete(null);

    cache.put(Int.valueOf(2), Int.futureOf(2));
    assertThat(cache.synchronous().getIfPresent(Int.valueOf(2))).isEqualTo(2);
    assertThat(cache.synchronous().stats().hitCount()).isEqualTo(1);

    assertThat(cache.synchronous().getIfPresent(Int.valueOf(3))).isNull();
    assertThat(cache.synchronous().stats().missCount()).isEqualTo(3);
  }

  /* --------------- get --------------- */

  @CacheSpec
  @ParameterizedTest
  void get_null(AsyncLoadingCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.get(nullKey()));
  }

  @CacheSpec
  @ParameterizedTest
  void get_absent(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.get(context.absentKey())).succeedsWith(context.absentValue());
    assertThat(cache).containsEntry(context.absentKey(), context.absentValue());
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(loader = Loader.EXCEPTIONAL)
  void get_absent_failure(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.get(context.absentKey())).hasCompletedExceptionally();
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
  @CacheSpec(loader = Loader.EXCEPTIONAL, executor = CacheExecutor.THREADED,
      executorFailure = ExecutorFailure.IGNORED)
  void get_absent_failure_async(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    Int key = context.absentKey();
    var done = new AtomicBoolean();
    var valueFuture = cache.get(key).whenComplete((r, e) -> done.set(true));

    await().untilTrue(done);
    await().untilAsserted(() -> assertThat(cache).doesNotContainKey(key));
    await().untilAsserted(() -> assertThat(cache).hasSize(context.initialSize()));

    assertThat(valueFuture).hasCompletedExceptionally();
    assertThat(context).stats().hits(0).misses(1).success(0).failures(1);
  }

  @ParameterizedTest
  @CacheSpec(loader = Loader.ASYNC_EXCEPTIONAL)
  void get_absent_throwsException(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    assertThrows(IllegalStateException.class, () -> cache.get(context.absentKey()));
    assertThat(context).stats().hits(0).misses(1).success(0).failures(1);
  }

  @ParameterizedTest
  @CacheSpec(loader = Loader.ASYNC_CHECKED_EXCEPTIONAL)
  void get_absent_throwsCheckedException(
      AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    var e = assertThrows(CompletionException.class, () -> cache.get(context.absentKey()));

    assertThat(e).hasCauseThat().isInstanceOf(ExecutionException.class);
    assertThat(context).stats().hits(0).misses(1).success(0).failures(1);
  }

  @ParameterizedTest
  @CacheSpec(loader = Loader.ASYNC_INTERRUPTED)
  void get_absent_interrupted(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    var e = assertThrows(CompletionException.class, () -> cache.get(context.absentKey()));

    assertThat(Thread.interrupted()).isTrue();
    assertThat(e).hasCauseThat().isInstanceOf(InterruptedException.class);
    assertThat(context).stats().hits(0).misses(1).success(0).failures(1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(loader = Loader.INTERRUPTED)
  void get_absent_interrupted_future(
      AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    var future = cache.get(context.absentKey());
    assertThat(Thread.interrupted()).isTrue();
    assertThat(future).failsWith(CompletionException.class)
        .hasCauseThat().isInstanceOf(InterruptedException.class);
    assertThat(context).stats().hits(0).misses(1).success(0).failures(1);
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void get_present(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.get(context.firstKey())).succeedsWith(context.firstKey().negate());
    assertThat(cache.get(context.middleKey())).succeedsWith(context.middleKey().negate());
    assertThat(cache.get(context.lastKey())).succeedsWith(context.lastKey().negate());
    assertThat(context).stats().hits(3).misses(0).success(0).failures(0);
  }

  /* --------------- getAll --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_iterable_null(AsyncLoadingCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.getAll(nullCollection()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(loader = { Loader.NEGATIVE, Loader.BULK_NEGATIVE },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_iterable_nullKey(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    var key1 = Iterables.get(context.absentKeys(), 0);
    var key2 = Iterables.get(context.absentKeys(), 1);
    var inputs = List.of(
        Collections.singleton(nullKey()),
        Arrays.asList(key1, nullKey()),
        Arrays.asList(nullKey(), key1, key2),
        Arrays.asList(key1, nullKey(), key2),
        Arrays.asList(key1, key2, nullKey()));
    for (var keys : inputs) {
      assertThrows(NullPointerException.class, () -> cache.getAll(keys));
      assertThat(cache).doesNotContainKey(key1);
      assertThat(cache).doesNotContainKey(key2);
    }
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(loader = { Loader.NEGATIVE, Loader.BULK_NEGATIVE },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_iterable_empty(AsyncLoadingCache<Int, Int> cache) {
    assertThat(cache.getAll(List.of()).join()).isExhaustivelyEmpty();
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(loader = Loader.BULK_MODIFY_KEYS)
  void getAll_immutable_keys_loader(
      AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    var future = cache.getAll(context.absentKeys());
    assertThat(future).failsWith(CompletionException.class)
        .hasCauseThat().isInstanceOf(UnsupportedOperationException.class);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(loader = Loader.ASYNC_BULK_MODIFY_KEYS)
  void getAll_immutable_keys_asyncLoader(
      AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    assertThrows(UnsupportedOperationException.class, () -> cache.getAll(context.absentKeys()));
  }

  @CacheSpec
  @ParameterizedTest
  void getAll_immutable_result(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    var results = cache.getAll(context.firstMiddleLastKeys()).join();
    assertThrows(UnsupportedOperationException.class, results::clear);
  }

  @CacheSpec
  @ParameterizedTest
  void getAll_nullLookup(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    var result = cache.getAll(context.firstMiddleLastKeys()).join();
    assertThat(result.containsValue(null)).isFalse();
    assertThat(result.containsKey(null)).isFalse();
    assertThat(result.get(null)).isNull();
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(loader = Loader.BULK_NULL)
  void getAll_absent_bulkNull(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.getAll(context.absentKeys())).failsWith(NullMapCompletionException.class);
    assertThat(context).stats().hits(0).misses(context.absentKeys().size()).success(0).failures(1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(loader = { Loader.EXCEPTIONAL, Loader.BULK_EXCEPTIONAL })
  void getAll_absent_failure(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.getAll(context.absentKeys())).failsWith(CompletionException.class);
    int misses = context.absentKeys().size();
    int loadFailures = (context.loader().isBulk() || context.isSync()) ? 1 : misses;
    assertThat(context).stats().hits(0).misses(misses).success(0).failures(loadFailures);
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withUnderlyingCause(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(loadFailures);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(loader = { Loader.ASYNC_EXCEPTIONAL, Loader.ASYNC_BULK_EXCEPTIONAL })
  void getAll_absent_throwsException(
      AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    assertThrows(IllegalStateException.class, () -> cache.getAll(context.absentKeys()));
    int misses = context.loader().isBulk() ? context.absentKeys().size() : 1;
    assertThat(context).stats().hits(0).misses(misses).success(0).failures(1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(loader = { Loader.ASYNC_CHECKED_EXCEPTIONAL, Loader.ASYNC_BULK_CHECKED_EXCEPTIONAL })
  void getAll_absent_throwsCheckedException(
      AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    var e = assertThrows(CompletionException.class, () -> cache.getAll(context.absentKeys()));

    assertThat(e).hasCauseThat().isInstanceOf(ExecutionException.class);
    int misses = context.loader().isBulk() ? context.absentKeys().size() : 1;
    assertThat(context).stats().hits(0).misses(misses).success(0).failures(1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(loader = { Loader.ASYNC_INTERRUPTED, Loader.ASYNC_BULK_INTERRUPTED })
  void getAll_absent_interrupted(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    var e = assertThrows(CompletionException.class, () -> cache.getAll(context.absentKeys()));

    assertThat(Thread.interrupted()).isTrue();
    assertThat(e).hasCauseThat().isInstanceOf(InterruptedException.class);
    int misses = context.loader().isBulk() ? context.absentKeys().size() : 1;
    assertThat(context).stats().hits(0).misses(misses).success(0).failures(1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(loader = Loader.BULK_INTERRUPTED)
  void getAll_absent_interrupted_future(
      AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    var future = cache.getAll(context.absentKeys());
    assertThat(Thread.interrupted()).isTrue();
    assertThat(future).failsWith(CompletionException.class)
        .hasCauseThat().isInstanceOf(InterruptedException.class);
    int misses = context.loader().isBulk() ? context.absentKeys().size() : 1;
    assertThat(context).stats().hits(0).misses(misses).success(0).failures(1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(loader = Loader.NULL)
  void getAll_absent_nullMapping(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    // A per-key loader that returns null leaves each requested key absent (not cached)
    assertThat(cache.getAll(context.absentKeys()).join()).isEmpty();
    int misses = context.absentKeys().size();
    int loadSuccess = context.isSync() ? 1 : 0;
    int loadFailure = context.isSync() ? 0 : misses;
    assertThat(context).stats().hits(0).misses(misses).success(loadSuccess).failures(loadFailure);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(loader = Loader.BULK_NULL_MAPPING)
  void getAll_absent_bulkNullMapping(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    // A bulk loader returning null values is rejected rather than silently dropped
    assertThat(cache.getAll(context.absentKeys()))
        .failsWith(CompletionException.class)
        .hasCauseThat().isInstanceOf(NullPointerException.class);
    int misses = context.absentKeys().size();
    assertThat(context).stats().hits(0).misses(misses).success(0).failures(1);
  }

  @ParameterizedTest
  @CacheSpec(loader = { Loader.NEGATIVE, Loader.BULK_NEGATIVE },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_absent(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    var expect = Maps.toMap(context.absentKeys(), Int::negate);
    var result = cache.getAll(expect.keySet()).join();
    assertThat(result).isEqualTo(expect);

    int misses = expect.size();
    int loads = context.loader().isBulk() ? 1 : misses;
    assertThat(context).stats().hits(0).misses(misses).success(loads).failures(0);
  }

  @ParameterizedTest
  @CacheSpec(loader = { Loader.NEGATIVE, Loader.BULK_NEGATIVE },
      population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_absent_partial(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    var expect = new ImmutableMap.Builder<Int, Int>()
        .putAll(Maps.toMap(context.firstMiddleLastKeys(), Int::negate))
        .putAll(Maps.toMap(context.absentKeys(), Int::negate))
        .buildOrThrow();
    var result = cache.getAll(expect.keySet()).join();
    assertThat(result).isEqualTo(expect);

    int misses = context.absentKeys().size();
    int hits = context.firstMiddleLastKeys().size();
    int loads = context.loader().isBulk() ? 1 : misses;
    assertThat(context).stats().hits(hits).misses(misses).success(loads).failures(0);
  }

  @ParameterizedTest
  @CacheSpec(loader = { Loader.NEGATIVE, Loader.BULK_NEGATIVE },
      population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_present_partial(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    var expect = new HashMap<Int, Int>();
    expect.put(context.firstKey(), context.firstKey().negate());
    expect.put(context.middleKey(), context.middleKey().negate());
    expect.put(context.lastKey(), context.lastKey().negate());
    var result = cache.getAll(expect.keySet()).join();

    assertThat(result).containsExactlyEntriesIn(expect);
    assertThat(context).stats().hits(expect.size()).misses(0).success(0).failures(0);
  }

  @ParameterizedTest
  @CacheSpec(loader = Loader.BULK_EXCEEDS_NEGATIVE,
      removalListener = { Listener.DISABLED, Listener.REJECTING },
      executor = { CacheExecutor.DIRECT, CacheExecutor.THREADED })
  void getAll_exceeds(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    var result = cache.getAll(context.absentKeys()).join();

    assertThat(result.keySet()).containsExactlyElementsIn(context.absentKeys());
    assertThat(cache).hasSizeGreaterThan(context.initialSize() + context.absentKeys().size());
    assertThat(context).stats().hits(0).misses(result.size()).success(1).failures(0);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(loader = Loader.BULK_EXCEEDS_NULL)
  void getAll_exceeds_nullMapping(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    // A bulk loader returning null values, even for unrequested extras, rejects the batch
    assertThat(cache.getAll(context.absentKeys()))
        .failsWith(CompletionException.class)
        .hasCauseThat().isInstanceOf(NullPointerException.class);
    assertThat(cache).containsExactlyEntriesIn(context.original());
    int misses = context.absentKeys().size();
    assertThat(context).stats().hits(0).misses(misses).success(0).failures(1);
  }

  @ParameterizedTest
  @CacheSpec(loader = Loader.BULK_DIFFERENT,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_different(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    var result = cache.getAll(context.absentKeys()).join();

    // The loader returns each requested key's negation as an interned key, so a weak-keyed cache
    // that compares keys by identity finds the stored entries only through those instances
    var expected = Maps.uniqueIndex(context.absentKeys(), key -> intern(key.negate()));
    assertThat(result).isEmpty();
    assertThat(cache).hasSize(context.initialSize() + expected.size());
    assertThat(cache.synchronous().asMap()).containsAtLeastEntriesIn(expected);
    assertThat(context).stats().hits(0).misses(context.absent().size()).success(1).failures(0);
  }

  @ParameterizedTest
  @CacheSpec(loader = { Loader.NEGATIVE, Loader.BULK_NEGATIVE },
      population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_duplicates(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    var absentKeys = ImmutableSet.copyOf(Iterables.limit(context.absentKeys(),
        Ints.saturatedCast(context.maximum().max() - context.initialSize())));
    var keys = Iterables.concat(absentKeys, absentKeys,
        context.original().keySet(), context.original().keySet());
    var result = cache.getAll(keys).join();
    assertThat(result).containsExactlyKeys(keys);

    int loads = context.loader().isBulk() ? 1 : absentKeys.size();
    assertThat(context).stats().hits(context.initialSize())
        .misses(absentKeys.size()).success(loads).failures(0);
  }

  @ParameterizedTest
  @CacheSpec(loader = { Loader.NEGATIVE, Loader.BULK_NEGATIVE },
      population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_present_ordered_absent(
      AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    var keys = new ArrayList<>(context.absentKeys());
    Collections.shuffle(keys);

    var result = cache.getAll(keys).join();
    assertThat(result).containsExactlyKeys(keys).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(loader = { Loader.NEGATIVE, Loader.BULK_NEGATIVE },
      population = { Population.SINGLETON, Population.PARTIAL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_present_ordered_partial(
      AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    var keys = new ArrayList<>(context.original().keySet());
    keys.addAll(context.absentKeys());
    Collections.shuffle(keys);

    var result = cache.getAll(keys).join();
    assertThat(result).containsExactlyKeys(keys).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(loader = { Loader.EXCEPTIONAL, Loader.BULK_EXCEEDS_NEGATIVE },
      population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_present_ordered_present(
      AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    var keys = new ArrayList<>(context.original().keySet());
    Collections.shuffle(keys);

    var result = cache.getAll(keys).join();
    assertThat(result).containsExactlyKeys(keys).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(loader = Loader.BULK_EXCEEDS_NEGATIVE,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_present_ordered_exceeds(
      AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    var keys = new ArrayList<>(context.original().keySet());
    keys.addAll(context.absentKeys());
    Collections.shuffle(keys);

    var result = cache.getAll(keys).join();
    assertThat(result).containsExactlyKeys(keys).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(loader = Loader.ASYNC_BULK_EXCEPTIONAL)
  void getAll_present_inserted(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    var started = new AtomicBoolean();
    var computing = new AtomicBoolean();
    var writer = new AtomicReference<@Nullable Thread>();

    var future = CompletableFuture.supplyAsync(() -> {
      started.set(true);
      await().untilTrue(computing);
      writer.set(Thread.currentThread());
      return cache.getAll(ImmutableSet.of(context.absentKey())).join();
    }, executor);

    cache.asMap().computeIfAbsent(context.absentKey(), key -> {
      await().untilTrue(started);
      computing.set(true);

      var threadState = EnumSet.of(BLOCKED, WAITING);
      await().until(() -> {
        var thread = writer.get();
        return (thread != null) && threadState.contains(thread.getState());
      });

      return CompletableFuture.completedFuture(context.absentValue());
    });

    assertThat(future).succeedsWith(ImmutableMap.of(context.absentKey(), context.absentValue()));
  }

  @ParameterizedTest
  @CacheSpec(compute = Compute.ASYNC, population = Population.EMPTY,
      removalListener = { Listener.DISABLED, Listener.REJECTING },
      executor = CacheExecutor.THREADED)
  void getAll_canceled_individual(CacheContext context) {
    var ready = new AtomicBoolean();
    var loader = new CacheLoader<Int, Int>() {
      @Override public Int load(Int key) {
        throw new IllegalStateException();
      }
      @Override public ImmutableMap<Int, Int> loadAll(Set<? extends Int> keys) {
        await().untilTrue(ready);
        return keys.stream().collect(toImmutableMap(identity(), Int::negate));
      }
    };

    var cache = context.buildAsync(loader);
    var bulk = cache.getAll(context.absentKeys());
    for (var key : context.absentKeys()) {
      var future = requireNonNull(cache.getIfPresent(key));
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
  @CacheSpec(compute = Compute.ASYNC, population = Population.EMPTY,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_lazyResult_evaluatesEachValueOnce(CacheContext context) {
    var transforms = new AtomicInteger();
    var loader = new CacheLoader<Int, Int>() {
      @Override public Int load(Int key) {
        throw new IllegalStateException();
      }
      @Override public Map<? extends Int, Int> loadAll(Set<? extends Int> keys) {
        // A lazy view re-applies the transform on every value access; the bulk completer must
        // evaluate each requested value once (fillProxies), not again in addNewEntries.
        return Maps.transformValues(Maps.toMap(keys, Int::negate), value -> {
          transforms.incrementAndGet();
          return value;
        });
      }
    };
    var cache = context.buildAsync(loader);
    var keys = context.absentKeys();
    cache.getAll(keys).join();

    assertThat(transforms.get()).isEqualTo(keys.size());
  }

  @ParameterizedTest
  @CacheSpec(compute = Compute.ASYNC, population = Population.EMPTY,
      removalListener = { Listener.DISABLED, Listener.REJECTING },
      executor = CacheExecutor.THREADED)
  void getAll_canceled_bulk(CacheContext context) {
    var ready = new AtomicBoolean();
    var loader = new CacheLoader<Int, Int>() {
      @Override public Int load(Int key) {
        throw new IllegalStateException();
      }
      @Override public ImmutableMap<Int, Int> loadAll(Set<? extends Int> keys) {
        await().untilTrue(ready);
        return keys.stream().collect(toImmutableMap(identity(), Int::negate));
      }
    };

    var cache = context.buildAsync(loader);
    var bulk = cache.getAll(context.absentKeys());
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
  @CacheSpec(compute = Compute.ASYNC, population = Population.EMPTY,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_badLoader(CacheContext context) {
    var loader = new AsyncCacheLoader<Int, Int>() {
      @Override public CompletableFuture<Int> asyncLoad(Int key, Executor executor) {
        throw new IllegalStateException();
      }
      @Override public CompletableFuture<Map<Int, Int>> asyncLoadAll(
          Set<? extends Int> keys, Executor executor) {
        throw new LoadAllException();
      }
    };
    var cache = context.buildAsync(loader);

    assertThrows(LoadAllException.class, () -> cache.getAll(context.absentKeys()));
    assertThat(cache).isEmpty();
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.EMPTY,
      loader = {Loader.BULK_NEGATIVE, Loader.BULK_EXCEEDS_NEGATIVE},
      maximumSize = Maximum.UNREACHABLE, weigher = CacheWeigher.MOCKITO)
  void getAll_weigherThrowsSharedException(
      AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    // A weigher that throws the same instance for every entry must not make the bulk completer
    // self-suppress: error.addSuppressed(error) throws IllegalArgumentException, masking the real
    // failure and leaking the proxy futures left unvisited when the exception escapes the loop.
    var expected = new LoadAllException();
    when(context.weigher().weigh(any(), any())).thenThrow(expected);
    int count = (context.loader() == Loader.BULK_EXCEEDS_NEGATIVE)
        ? 10 + context.absentKeys().size()
        : context.absentKeys().size();

    var future = cache.getAll(context.absentKeys());
    assertThat(future).failsWith(CompletionException.class)
        .hasCauseThat().isSameInstanceAs(expected);
    assertThat(cache.asMap()).isExhaustivelyEmpty();
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withThrowable(expected)
        .withLevel(WARN)
        .exclusively())
        .hasSize(count);
  }

  /* --------------- put --------------- */

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void put_replace(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    var value = context.absentValue().toFuture();
    for (Int key : context.firstMiddleLastKeys()) {
      cache.put(key, value);
      assertThat(cache.get(key)).succeedsWith(context.absentValue());
      replaced.put(key, requireNonNull(context.original().get(key)));
    }
    assertThat(cache).hasSize(context.initialSize());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  /* --------------- refresh --------------- */

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      compute = Compute.ASYNC, executor = CacheExecutor.THREADED)
  void refresh(CacheContext context) {
    var done = new AtomicBoolean();
    var cache = context.buildAsync((Int key) -> {
      await().untilTrue(done);
      return key.negate();
    });

    Int key = Int.valueOf(1);
    cache.synchronous().put(key, key);
    var original = cache.get(key);
    for (int i = 0; i < 10; i++) {
      context.ticker().advance(Duration.ofSeconds(1));
      cache.synchronous().refresh(key);

      var next = cache.get(key);
      assertThat(next).isSameInstanceAs(original);
    }
    done.set(true);
    await().untilAsserted(() -> assertThat(cache).containsEntry(key, key.negate()));
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, compute = Compute.ASYNC)
  void refresh_nullFuture_load(CacheContext context) {
    var cache = context.buildAsync((Int key, Executor executor) -> nullFuture());
    assertThrows(NullPointerException.class, () ->
        cache.synchronous().refresh(context.absentKey()));
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, compute = Compute.ASYNC)
  void refresh_nullFuture_reload(CacheContext context) {
    var cache = context.buildAsync(new AsyncCacheLoader<Int, Int>() {
      @Override public CompletableFuture<Int> asyncLoad(Int key, Executor executor) {
        throw new IllegalStateException();
      }
      @Override public CompletableFuture<Int> asyncReload(
          Int key, Int oldValue, Executor executor) {
        return nullFuture();
      }
    });
    cache.synchronous().put(context.absentKey(), context.absentValue());
    assertThrows(NullPointerException.class, () ->
        cache.synchronous().refresh(context.absentKey()));
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      compute = Compute.ASYNC, executor = CacheExecutor.THREADED)
  void refresh_deadlock(CacheContext context) {
    var future = new CompletableFuture<Int>();
    var cache = context.buildAsync((Int k, Executor e) -> future);

    // The lookup runs on another thread so that a refresh holding the key's bin while it waits for
    // the loader (#69) fails the bounded wait instead of hanging the build
    cache.synchronous().refresh(context.absentKey());
    var get = new AtomicReference<@Nullable CompletableFuture<Int>>();
    var lookup = CompletableFuture.runAsync(() -> get.set(cache.get(context.absentKey())), executor);
    await().until(lookup::isDone);
    assertThat(lookup).succeedsWithNull();

    future.complete(context.absentValue());
    assertThat(requireNonNull(get.get())).succeedsWith(context.absentValue());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, compute = Compute.ASYNC)
  void refresh_bulkAbsentKey(CacheContext context) {
    var bulk = new CompletableFuture<Map<Int, Int>>();
    var cache = context.buildAsync(new AsyncCacheLoader<Int, Int>() {
      @Override public CompletableFuture<Int> asyncLoad(Int key, Executor executor) {
        return CompletableFuture.completedFuture(context.absentValue());
      }
      @Override public CompletableFuture<Map<Int, Int>> asyncLoadAll(
          Set<? extends Int> keys, Executor executor) {
        return bulk;
      }
    });

    // A bulk load that does not fulfill a requested key obtrudes the proxy with a null value and
    // only then removes the mapping, so a dependent action observes an entry whose future is done,
    // successful and null-valued. A refresh must not spin waiting for that state to change.
    var refreshed = new AtomicReference<CompletableFuture<Int>>();
    var getAll = cache.getAll(Set.of(context.absentKey()));
    var proxy = requireNonNull(cache.getIfPresent(context.absentKey()))
        .whenComplete((value, error) ->
            refreshed.set(cache.synchronous().refresh(context.absentKey())));
    executor.execute(() -> bulk.complete(Map.of()));

    await().until(getAll::isDone);
    assertThat(proxy).succeedsWithNull();
    assertThat(getAll).succeedsWith(Map.of());
    assertThat(requireNonNull(refreshed.get())).succeedsWith(context.absentValue());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, compute = Compute.ASYNC, keys = ReferenceType.STRONG,
      maximumSize = { Maximum.DISABLED, Maximum.UNREACHABLE }, executor = CacheExecutor.THREADED)
  void refresh_absent_racingRefresh(CacheContext context) {
    var key = new RacingKey();
    var reload = new CompletableFuture<Int>();
    AsyncLoadingCache<RacingKey, Int> cache = context.buildAsync(
        new AsyncCacheLoader<RacingKey, Int>() {
          @Override public CompletableFuture<Int> asyncLoad(RacingKey k, Executor executor) {
            k.loadingThread = Thread.currentThread();
            return context.absentValue().toFuture();
          }
          @Override public CompletableFuture<Int> asyncReload(
              RacingKey k, Int oldValue, Executor executor) {
            return reload;
          }
        });

    // An absent-key refresh installs its load and then registers it. A second refresh that reloads
    // the loaded value in between owns the registration, so its reload must install its value.
    var racing = new AtomicReference<@Nullable CompletableFuture<Int>>();
    key.onHash = new Runnable() {
      @Override public void run() {
        if (cache.asMap().containsKey(key)) {
          racing.set(cache.synchronous().refresh(key));
        } else {
          key.onHash = this; // a lookup inside the load's computation, before it is visible
        }
      }
    };
    var refreshed = cache.synchronous().refresh(key);
    reload.complete(context.absentKey());

    assertThat(racing.get()).isNotNull();
    assertThat(refreshed).isSameInstanceAs(racing.get());
    assertThat(refreshed).succeedsWith(context.absentKey());
    assertThat(cache.synchronous().getIfPresent(key)).isEqualTo(context.absentKey());
    assertThat(cache.synchronous().policy().refreshes()).isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, compute = Compute.ASYNC, keys = ReferenceType.STRONG,
      maximumSize = { Maximum.DISABLED, Maximum.UNREACHABLE }, executor = CacheExecutor.THREADED)
  void refresh_absent_writtenWhileRegistering(CacheContext context) {
    var key = new RacingKey();
    var source = new AtomicReference<>(context.absentValue());
    var response = new CompletableFuture<@Nullable Void>();
    AsyncLoadingCache<RacingKey, Int> cache = context.buildAsync((RacingKey k, Executor e) -> {
      k.loadingThread = Thread.currentThread();
      var value = source.get();
      return response.thenApply(ignored -> value);
    });

    // An absent-key refresh installs its load and then registers it, so writes in between leave
    // the superseded load registered until it completes. It is never installed, and completing
    // releases its registration so that the next refresh loads again.
    key.onHash = new Runnable() {
      @Override public void run() {
        if (cache.asMap().containsKey(key)) {
          cache.synchronous().put(key, context.absentValue());
          source.set(context.absentKey());
          cache.synchronous().invalidate(key);
        } else {
          key.onHash = this; // a lookup inside the load's computation, before it is visible
        }
      }
    };
    var superseded = cache.synchronous().refresh(key);
    response.complete(null);

    assertThat(superseded).succeedsWith(context.absentValue());
    assertThat(cache).doesNotContainKey(key);
    assertThat(cache.synchronous().policy().refreshes()).isEmpty();
    assertThat(cache.synchronous().refresh(key)).succeedsWith(context.absentKey());
  }

  @ParameterizedTest
  @CacheSpec(loader = Loader.REFRESH_EXCEPTIONAL)
  void refresh_throwsException(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    var key = context.original().isEmpty() ? context.absentKey() : context.firstKey();
    assertThrows(IllegalStateException.class, () -> cache.synchronous().refresh(key));

    int failures = context.isGuava() ? 1 : 0;
    assertThat(context).stats().hits(0).misses(0).success(0).failures(failures);
  }

  @ParameterizedTest
  @CacheSpec(loader = Loader.REFRESH_CHECKED_EXCEPTIONAL)
  void refresh_throwsCheckedException(
      AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    var key = context.original().isEmpty() ? context.absentKey() : context.firstKey();
    var e = assertThrows(CompletionException.class, () -> cache.synchronous().refresh(key));
    assertThat(e).hasCauseThat().isInstanceOf(ExecutionException.class);

    int failures = context.isGuava() ? 1 : 0;
    assertThat(context).stats().hits(0).misses(0).success(0).failures(failures);
  }

  @ParameterizedTest
  @CacheSpec(loader = Loader.REFRESH_INTERRUPTED)
  void refresh_interrupted(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    var key = context.original().isEmpty() ? context.absentKey() : context.firstKey();
    var e = assertThrows(CompletionException.class, () -> cache.synchronous().refresh(key));
    assertThat(e).hasCauseThat().isInstanceOf(InterruptedException.class);
    assertThat(Thread.interrupted()).isTrue();

    int failures = context.isGuava() ? 1 : 0;
    assertThat(context).stats().hits(0).misses(0).success(0).failures(failures);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(loader = Loader.INTERRUPTED)
  void refresh_interrupted_future(
      AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    var key = context.original().isEmpty() ? context.absentKey() : context.firstKey();
    var future = cache.synchronous().refresh(key);
    assertThat(Thread.interrupted()).isTrue();
    assertThat(future).failsWith(CompletionException.class)
        .hasCauseThat().isInstanceOf(InterruptedException.class);
    assertThat(context).stats().hits(0).misses(0).success(0).failures(1);
  }

  @CacheSpec
  @ParameterizedTest
  void refresh_current_inFlight(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<Int>();
    cache.put(context.absentKey(), future);
    cache.synchronous().refresh(context.absentKey());
    assertThat(cache).containsEntry(context.absentKey(), future);
    assertThat(cache.synchronous().policy().refreshes()).isEmpty();
    future.complete(context.absentValue());
  }

  @ParameterizedTest
  @CacheSpec(compute = Compute.ASYNC, population = Population.EMPTY,
      removalListener = Listener.CONSUMING)
  void refresh_current_sameInstance(CacheContext context) {
    var future = context.absentValue().toFuture();
    var cache = context.buildAsync((key, executor) -> future);

    cache.put(context.absentKey(), future);
    cache.synchronous().refresh(context.absentKey());
    assertThat(context).notifications().isEmpty();
    await().untilAsserted(() ->
        assertThat(cache.synchronous().policy().refreshes()).isEmpty());
  }

  @CacheSpec
  @ParameterizedTest
  void refresh_current_failed(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    var future = context.absentValue().toFuture();
    cache.put(context.absentKey(), future);

    future.obtrudeException(new Exception());
    assertThat(cache.asMap()).containsKey(context.absentKey());

    cache.synchronous().refresh(context.absentKey());
    assertThat(cache).containsEntry(context.absentKey(), context.absentValue());
  }

  @ParameterizedTest
  @CacheSpec(compute = Compute.ASYNC, population = Population.EMPTY,
      removalListener = Listener.CONSUMING, executor = CacheExecutor.THREADED)
  void refresh_current_removed(CacheContext context) {
    var started = new AtomicBoolean();
    var done = new AtomicBoolean();
    var cache = context.buildAsync((Int key) -> {
      started.set(true);
      await().untilTrue(done);
      return key;
    });

    cache.put(context.absentKey(), context.absentValue().toFuture());
    cache.synchronous().refresh(context.absentKey());
    await().untilTrue(started);

    cache.synchronous().invalidate(context.absentKey());
    done.set(true);

    await().untilAsserted(() -> {
      assertThat(context).removalNotifications().containsExactlyValues(
          context.absentKey(), context.absentValue());
    });
  }

  @ParameterizedTest
  @CacheSpec(compute = Compute.ASYNC, population = Population.EMPTY,
      removalListener = Listener.CONSUMING, executor = CacheExecutor.THREADED)
  void refresh_current_replaced_null(CacheContext context) {
    // A refresh that resolves to null after a concurrent write replaced the entry must not notify,
    // as the discard path drops a null newValue
    var started = new AtomicBoolean();
    var refreshFuture = new CompletableFuture<Int>();
    var cache = context.buildAsync(new AsyncCacheLoader<Int, Int>() {
      @Override public CompletableFuture<Int> asyncLoad(Int key, Executor executor) {
        throw new IllegalStateException();
      }
      @Override public CompletableFuture<Int> asyncReload(
          Int key, Int oldValue, Executor executor) {
        started.set(true);
        return refreshFuture;
      }
    });

    cache.put(context.absentKey(), context.absentValue().toFuture());
    cache.synchronous().refresh(context.absentKey());
    await().untilTrue(started);

    cache.synchronous().put(context.absentKey(), context.absentKey().negate());
    refreshFuture.complete(nullRef());

    await().untilAsserted(() -> {
      assertThat(cache).containsEntry(context.absentKey(), context.absentKey().negate());
      assertThat(context).removalNotifications().withCause(REPLACED)
          .contains(context.absentKey(), context.absentValue())
          .exclusively();
    });
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, loader = Loader.ASYNC_INCOMPLETE)
  void refresh_preservedBy_noopMutation(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    // A no-op through the synchronous view (putIfAbsent on a present key, or a conditional replace
    // or remove whose expected value does not match) must leave an in-flight refresh intact
    var key = context.firstKey();
    var value = requireNonNull(context.original().get(key));

    cache.synchronous().refresh(key);
    assertThat(cache.synchronous().policy().refreshes()).containsKey(key);
    var future = requireNonNull(cache.synchronous().policy().refreshes().get(key));

    assertThat(cache.synchronous().asMap()
        .putIfAbsent(key, context.absentValue())).isEqualTo(value);
    assertThat(cache.synchronous().policy().refreshes()).containsKey(key);

    assertThat(cache.synchronous().asMap()
        .replace(key, context.absentValue(), context.absentValue())).isFalse();
    assertThat(cache.synchronous().policy().refreshes()).containsKey(key);

    assertThat(cache.synchronous().asMap().remove(key, context.absentValue())).isFalse();
    assertThat(cache.synchronous().policy().refreshes()).containsKey(key);

    // The preserved refresh is still live: completing it with the current value is a no-op reload
    // that clears the side mapping without firing a notification.
    future.complete(value);
    await().untilAsserted(() ->
        assertThat(cache.synchronous().policy().refreshes()).doesNotContainKey(key));
    assertThat(cache).containsEntry(key, value);
    assertThat(context).removalNotifications().isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, loader = Loader.ASYNC_INCOMPLETE)
  void refresh_discardedBy_mutation(AsyncLoadingCache<Int, Int> cache, CacheContext context) {
    // The symmetric case: a real mutation through the synchronous view discards a racing refresh
    // so a stale reload cannot overwrite the new mapping. The over-aggressive discard is
    // intentional and applies to both the bounded and unbounded implementations.
    var key = context.firstKey();
    var value = requireNonNull(context.original().get(key));

    cache.synchronous().refresh(key);
    assertThat(cache.synchronous().policy().refreshes()).containsKey(key);

    assertThat(cache.synchronous().asMap().replace(key, value, context.absentValue())).isTrue();
    assertThat(cache.synchronous().policy().refreshes()).doesNotContainKey(key);
    assertThat(cache).containsEntry(key, context.absentValue());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(key, value).exclusively();
  }

  @Test
  @SuppressWarnings("CheckReturnValue")
  void refresh_coalescesWithAutomaticRefresh() throws InterruptedException {
    // An automatic refresh registers before calling its loader, so a refresh that coalesces with
    // it while the loader runs waits for the loader's future and returns the reloaded value
    var ticker = new FakeTicker();
    var inReload = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    AsyncLoadingCache<Integer, Integer> cache = Caffeine.newBuilder()
        .refreshAfterWrite(Duration.ofMinutes(1))
        .ticker(ticker::read)
        .buildAsync(new AsyncCacheLoader<>() {
          @Override public CompletableFuture<Integer> asyncLoad(Integer key, Executor executor) {
            return CompletableFuture.completedFuture(-key);
          }
          @Override public CompletableFuture<Integer> asyncReload(
              Integer key, Integer oldValue, Executor executor) throws InterruptedException {
            inReload.countDown();
            release.await();
            return CompletableFuture.completedFuture(oldValue - 100);
          }
        });
    assertThat(cache.get(1)).succeedsWith(-1);
    ticker.advance(Duration.ofMinutes(2));

    @SuppressWarnings("FutureReturnValueIgnored")
    var reader = new Thread(() -> cache.get(1));
    reader.setDaemon(true);
    reader.start();
    assertThat(inReload.await(10, TimeUnit.SECONDS)).isTrue();

    var refreshed = new AtomicReference<CompletableFuture<Integer>>();
    var refresher = new Thread(() -> refreshed.set(cache.synchronous().refresh(1)));
    refresher.setDaemon(true);
    refresher.start();
    await().until(() -> isJoining(refresher));

    release.countDown();
    await().until(() -> refreshed.get() != null);
    assertThat(refreshed.get()).succeedsWith(-101);
    reader.join(TimeUnit.SECONDS.toMillis(10));
    assertThat(reader.isAlive()).isFalse();
    assertThat(cache).isValid();
  }

  @Test
  void refresh_completedReload_coalesces() throws InterruptedException {
    // A reload that completed before its commit ran is returned rather than removed, so a new
    // reload whose loader throws cannot discard it. The completing thread's first ticker read
    // is the commit's, before it checks ownership, so the ticker holds the commit open.
    var reload = new CompletableFuture<Integer>();
    var completer = new AtomicReference<@Nullable Thread>();
    var inCompletion = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var reloads = new AtomicInteger();
    AsyncLoadingCache<Integer, Integer> cache = Caffeine.newBuilder()
        .executor(Runnable::run)
        .expireAfterWrite(Duration.ofHours(1))
        .ticker(() -> {
          if (Thread.currentThread() == completer.get()) {
            inCompletion.countDown();
            awaitUninterruptibly(release);
          }
          return 0L;
        })
        .buildAsync(new CacheLoader<>() {
          @Override public Integer load(Integer key) {
            return 0;
          }
          @Override public CompletableFuture<Integer> asyncReload(
              Integer key, Integer oldValue, Executor executor) {
            if (reloads.incrementAndGet() == 1) {
              return reload;
            }
            throw new RejectedExecutionException();
          }
        });
    cache.put(1, CompletableFuture.completedFuture(0));
    var refresh = cache.synchronous().refresh(1);

    var thread = new Thread(() -> reload.complete(100));
    completer.set(thread);
    thread.start();
    assertThat(inCompletion.await(5, TimeUnit.SECONDS)).isTrue();
    try {
      assertThat(cache.synchronous().refresh(1)).isSameInstanceAs(refresh);
    } finally {
      release.countDown();
    }
    thread.join();
    assertThat(cache.synchronous().getIfPresent(1)).isEqualTo(100);
    assertThat(reloads.get()).isEqualTo(1);
    assertThat(cache.synchronous().policy().refreshes()).isEmpty();
    assertThat(cache).isValid();
  }

  @Test
  void refresh_registeredDuringCheck_coalesces() {
    // A refresh that saw no registration but lost the race to register coalesces with the winner,
    // which the stored future's readiness check runs between that lookup and the registration
    var reload = new CompletableFuture<Integer>();
    var reloads = new AtomicInteger();
    AsyncLoadingCache<Integer, Integer> cache = Caffeine.newBuilder()
        .executor(Runnable::run)
        .buildAsync(new CacheLoader<>() {
          @Override public Integer load(Integer key) {
            throw new UnsupportedOperationException();
          }
          @Override public CompletableFuture<Integer> asyncReload(
              Integer key, Integer oldValue, Executor executor) {
            reloads.incrementAndGet();
            return reload;
          }
        });
    var checking = new AtomicReference<@Nullable Thread>();
    var registered = new AtomicReference<@Nullable CompletableFuture<Integer>>();
    var value = new CompletableFuture<Integer>() {
      @Override public boolean isDone() {
        if (checking.compareAndSet(Thread.currentThread(), null)) {
          CompletableFuture.runAsync(
              () -> registered.set(cache.synchronous().refresh(1)), executor).join();
        }
        return super.isDone();
      }
    };
    value.complete(0);
    cache.put(1, value);

    checking.set(Thread.currentThread());
    assertThat(cache.synchronous().refresh(1)).isSameInstanceAs(registered.get());
    assertThat(reloads.get()).isEqualTo(1);

    reload.complete(100);
    assertThat(cache.synchronous().getIfPresent(1)).isEqualTo(100);
    assertThat(cache.synchronous().policy().refreshes()).isEmpty();
    assertThat(cache).isValid();
  }

  @Test
  @SuppressWarnings("CheckReturnValue")
  void refresh_inlineReload_readsCollidingKey() {
    // Each reload runs on its caller and reads a stale key that shares the other's refresh bin
    // (keys 1 and 17, and 2 and 18), so a reload that held its own bin would wait on the other
    var ticker = new FakeTicker();
    var inReload1 = new CountDownLatch(1);
    var inReload2 = new CountDownLatch(1);
    var armed = new AtomicBoolean();
    var cacheRef = new AtomicReference<AsyncLoadingCache<Integer, Integer>>();
    AsyncLoadingCache<Integer, Integer> cache = Caffeine.newBuilder()
        .refreshAfterWrite(Duration.ofMinutes(1))
        .executor(Runnable::run)
        .ticker(ticker::read)
        .buildAsync(key -> {
          if (armed.get() && (key == 1)) {
            inReload1.countDown();
            inReload2.await();
            requireNonNull(cacheRef.get()).synchronous().get(18);
          } else if (armed.get() && (key == 2)) {
            inReload2.countDown();
            inReload1.await();
            requireNonNull(cacheRef.get()).synchronous().get(17);
          }
          return -key;
        });
    cacheRef.set(cache);
    assertThat(cache.synchronous().getAll(List.of(1, 2, 17, 18))).hasSize(4);
    ticker.advance(Duration.ofMinutes(2));
    armed.set(true);

    var refresher1 = new Thread(() -> cache.synchronous().refresh(1));
    var refresher2 = new Thread(() -> cache.synchronous().refresh(2));
    refresher1.setDaemon(true);
    refresher2.setDaemon(true);
    refresher1.start();
    refresher2.start();
    await().until(() -> (refresher1.getState() == TERMINATED)
        && (refresher2.getState() == TERMINATED));
    assertThat(cache).isValid();
  }

  /* --------------- AsyncCacheLoader --------------- */

  @Test
  void asyncLoadAll() {
    AsyncCacheLoader<Int, Int> loader = (key, executor) -> key.negate().toFuture();
    assertThrows(UnsupportedOperationException.class, () ->
        loader.asyncLoadAll(Set.of(), Runnable::run));
  }

  @Test
  void asyncReload() throws Exception {
    AsyncCacheLoader<Int, Int> loader = (key, executor) -> key.negate().toFuture();
    var future = loader.asyncReload(Int.valueOf(1), Int.valueOf(2), Runnable::run);
    assertThat(future).succeedsWith(-1);
  }

  @Test
  void bulk_function_null() {
    assertThrows(NullPointerException.class, () -> AsyncCacheLoader.bulk(nullFunction()));
  }

  @Test
  void bulk_function_absent() throws Exception {
    AsyncCacheLoader<Int, Int> loader = AsyncCacheLoader.bulk(keys -> Map.of());
    assertThat(loader.asyncLoadAll(Set.of(), Runnable::run)).succeedsWith(Map.of());
    assertThat(loader.asyncLoad(Int.valueOf(1), Runnable::run)).succeedsWithNull();
  }

  @Test
  void bulk_function_present() throws Exception {
    AsyncCacheLoader<Int, Int> loader = AsyncCacheLoader.bulk(keys -> {
      return keys.stream().collect(toImmutableMap(identity(), identity()));
    });
    assertThat(loader.asyncLoadAll(Int.setOf(1, 2), Runnable::run))
        .succeedsWith(Int.mapOf(1, 1, 2, 2));
    assertThat(loader.asyncLoad(Int.valueOf(1), Runnable::run)).succeedsWith(1);
  }

  @Test
  void bulk_function_serialize() throws Exception {
    SerializableBulkFunction mappingFunction = keys ->
        keys.stream().collect(toImmutableMap(identity(), identity()));
    AsyncCacheLoader<Int, Int> loader = AsyncCacheLoader.bulk(mappingFunction);
    var reserialized = SerializableTester.reserialize(loader);
    assertThat(reserialized.asyncLoadAll(Int.setOf(1, 2), Runnable::run))
        .succeedsWith(Int.mapOf(1, 1, 2, 2));
    assertThat(reserialized.asyncLoad(Int.valueOf(1), Runnable::run)).succeedsWith(1);
  }

  @Test
  void bulk_bifunction_null() {
    assertThrows(NullPointerException.class, () -> AsyncCacheLoader.bulk(nullBiFunction()));
  }

  @Test
  void bulk_absent() throws Exception {
    BiFunction<Set<? extends Int>, Executor, CompletableFuture<Map<Int, Int>>> f =
        (keys, executor) -> CompletableFuture.completedFuture(Map.of());
    var loader = AsyncCacheLoader.bulk(f);
    assertThat(loader.asyncLoadAll(Set.of(), Runnable::run)).succeedsWith(Map.of());
    assertThat(loader.asyncLoad(Int.valueOf(1), Runnable::run)).succeedsWithNull();
  }

  @Test
  void bulk_present() throws Exception {
    BiFunction<Set<? extends Int>, Executor, CompletableFuture<Map<Int, Int>>> f =
        (keys, executor) -> {
          ImmutableMap<Int, Int> results = keys.stream()
              .collect(toImmutableMap(identity(), identity()));
          return CompletableFuture.completedFuture(results);
        };
    var loader = AsyncCacheLoader.bulk(f);
    assertThat(loader.asyncLoadAll(Int.setOf(1, 2), Runnable::run))
        .succeedsWith(Int.mapOf(1, 1, 2, 2));
    assertThat(loader.asyncLoad(Int.valueOf(1), Runnable::run)).succeedsWith(1);
  }

  @Test
  void bulk_bifunction_serialize() throws Exception {
    SerializableBulkBiFunction mappingFunction = (keys, executor) -> {
      ImmutableMap<Int, Int> results = keys.stream()
          .collect(toImmutableMap(identity(), identity()));
      return CompletableFuture.completedFuture(results);
    };
    AsyncCacheLoader<Int, Int> loader = AsyncCacheLoader.bulk(mappingFunction);
    var reserialized = SerializableTester.reserialize(loader);
    assertThat(reserialized.asyncLoadAll(Int.setOf(1, 2), Runnable::run))
        .succeedsWith(Int.mapOf(1, 1, 2, 2));
    assertThat(reserialized.asyncLoad(Int.valueOf(1), Runnable::run)).succeedsWith(1);
  }

  /** Returns whether the thread is waiting in a future's {@code join}. */
  private static boolean isJoining(Thread thread) {
    return (thread.getState() == WAITING) && Arrays.stream(thread.getStackTrace()).anyMatch(frame ->
        frame.getClassName().equals(CompletableFuture.class.getName())
            && frame.getMethodName().equals("join"));
  }

  @FunctionalInterface
  private interface SerializableBulkFunction
      extends Function<Set<? extends Int>, Map<Int, Int>>, Serializable {}

  @FunctionalInterface
  private interface SerializableBulkBiFunction extends BiFunction<Set<? extends Int>, Executor,
      CompletableFuture<Map<Int, Int>>>, Serializable {}

  /** A key that runs an action on its first hash lookup by the thread that loaded it. */
  private static final class RacingKey {
    volatile @Nullable Thread loadingThread;
    volatile @Nullable Runnable onHash;

    @Override public boolean equals(@Nullable Object o) {
      return (o == this);
    }
    @Override public int hashCode() {
      var action = onHash;
      if ((action != null) && (Thread.currentThread() == loadingThread)) {
        onHash = null;
        action.run();
      }
      return System.identityHashCode(this);
    }
  }

  private static final class LoadAllException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    LoadAllException() {
      super(/* message= */ null, /* cause= */ null,
          /* enableSuppression= */ false, /* writableStackTrace= */ false);
    }
  }
}
