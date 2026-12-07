/*
 * Copyright 2014 Ben Manes. All Rights Reserved.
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
import static com.github.benmanes.caffeine.cache.CacheSpec.Expiration.AFTER_ACCESS;
import static com.github.benmanes.caffeine.cache.CacheSpec.Expiration.AFTER_WRITE;
import static com.github.benmanes.caffeine.cache.CacheSubject.assertThat;
import static com.github.benmanes.caffeine.cache.RemovalCause.EXPLICIT;
import static com.github.benmanes.caffeine.cache.RemovalCause.REPLACED;
import static com.github.benmanes.caffeine.testing.Awaits.await;
import static com.github.benmanes.caffeine.testing.LoggingEvents.logEvents;
import static com.github.benmanes.caffeine.testing.MapSubject.assertThat;
import static com.github.benmanes.caffeine.testing.Nullness.nullCollection;
import static com.github.benmanes.caffeine.testing.Nullness.nullFunction;
import static com.github.benmanes.caffeine.testing.Nullness.nullKey;
import static com.github.benmanes.caffeine.testing.Nullness.nullMap;
import static com.github.benmanes.caffeine.testing.Nullness.nullValue;
import static com.github.benmanes.caffeine.testing.Threads.executor;
import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static java.lang.Thread.State.BLOCKED;
import static java.lang.Thread.State.WAITING;
import static java.util.Objects.requireNonNull;
import static java.util.function.Function.identity;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.slf4j.event.Level.ERROR;
import static org.slf4j.event.Level.TRACE;
import static org.slf4j.event.Level.WARN;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InvalidObjectException;
import java.io.ObjectInputStream;
import java.io.ObjectStreamConstants;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.IntStream;

import org.apache.commons.lang3.tuple.Triple;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.mockito.Mockito;
import org.mockito.stubbing.Answer;

import com.github.benmanes.caffeine.cache.CacheSpec.CacheExecutor;
import com.github.benmanes.caffeine.cache.CacheSpec.CacheExpiry;
import com.github.benmanes.caffeine.cache.CacheSpec.Compute;
import com.github.benmanes.caffeine.cache.CacheSpec.ExecutorFailure;
import com.github.benmanes.caffeine.cache.CacheSpec.Expire;
import com.github.benmanes.caffeine.cache.CacheSpec.Implementation;
import com.github.benmanes.caffeine.cache.CacheSpec.Listener;
import com.github.benmanes.caffeine.cache.CacheSpec.Maximum;
import com.github.benmanes.caffeine.cache.CacheSpec.Population;
import com.github.benmanes.caffeine.cache.CacheSpec.Stats;
import com.github.benmanes.caffeine.cache.Policy.Eviction;
import com.github.benmanes.caffeine.cache.Policy.FixedExpiration;
import com.github.benmanes.caffeine.cache.Policy.FixedRefresh;
import com.github.benmanes.caffeine.cache.Policy.VarExpiration;
import com.github.benmanes.caffeine.cache.SnapshotEntry.CompleteEntry;
import com.github.benmanes.caffeine.cache.SnapshotEntry.ExpirableEntry;
import com.github.benmanes.caffeine.cache.SnapshotEntry.ExpirableWeightedEntry;
import com.github.benmanes.caffeine.cache.SnapshotEntry.RefreshableExpirableEntry;
import com.github.benmanes.caffeine.cache.SnapshotEntry.WeightedEntry;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import com.github.benmanes.caffeine.testing.ExpectedError;
import com.github.benmanes.caffeine.testing.Int;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSetMultimap;
import com.google.common.collect.Iterables;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;
import com.google.common.primitives.Ints;
import com.google.common.testing.EqualsTester;
import com.google.common.testing.NullPointerTester;
import com.google.common.testing.SerializableTester;
import com.google.errorprone.annotations.Var;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * The test cases for the {@link Cache} interface that simulate the most generic usages. These
 * tests do not validate eviction management, concurrency behavior, or the {@link Cache#asMap()}
 * view.
 *
 * @author ben.manes@gmail.com (Ben Manes)
 */
@CheckNoEvictions @CheckMaxLogLevel(TRACE)
final class CacheTest {

  /* --------------- size --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void estimatedSize(Cache<Int, Int> cache, CacheContext context) {
    assertThat(cache.estimatedSize()).isEqualTo(context.initialSize());
  }

  /* --------------- getIfPresent --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getIfPresent_nullKey(Cache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.getIfPresent(nullKey()));
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getIfPresent_absent(Cache<Int, Int> cache, CacheContext context) {
    assertThat(cache.getIfPresent(context.absentKey())).isNull();
    assertThat(context).stats().hits(0).misses(1).success(0).failures(0);
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING },
      population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void getIfPresent_present(Cache<Int, Int> cache, CacheContext context) {
    assertThat(cache.getIfPresent(context.firstKey()))
        .isEqualTo(context.original().get(context.firstKey()));
    assertThat(cache.getIfPresent(context.middleKey()))
        .isEqualTo(context.original().get(context.middleKey()));
    assertThat(cache.getIfPresent(context.lastKey()))
        .isEqualTo(context.original().get(context.lastKey()));
    assertThat(context).stats().hits(3).misses(0).success(0).failures(0);
  }

  /* --------------- get --------------- */

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void get_nullKey(Cache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.get(nullKey(), identity()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void get_nullLoader(Cache<Int, Int> cache, CacheContext context) {
    assertThrows(NullPointerException.class, () -> cache.get(context.absentKey(), nullFunction()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void get_nullKeyAndLoader(Cache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.get(nullKey(), nullFunction()));
  }

  @CacheSpec
  @ParameterizedTest
  void get_absent_null(Cache<Int, @Nullable Int> cache, CacheContext context) {
    assertThat(cache.get(context.absentKey(), k -> nullValue())).isNull();
    assertThat(context).stats().hits(0).misses(1).success(0).failures(1);
  }

  @CacheSpec
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  void get_absent_throwsCheckedException(Cache<Int, Int> cache, CacheContext context) {
    var error = assertThrows(Exception.class, () ->
        cache.get(context.absentKey(), key -> { throw uncheckedThrow(new IOException()); }));
    if (context.isSync() && context.isCaffeine()) {
      assertThat(error).isInstanceOf(IOException.class);
    } else {
      assertThat(error).hasCauseThat().isInstanceOf(IOException.class);
    }
    assertThat(context).stats().hits(0).misses(1).success(0).failures(1);
  }

  @CacheSpec
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  void get_absent_throwsRuntimeException(Cache<Int, Int> cache, CacheContext context) {
    assertThrows(IllegalStateException.class, () ->
        cache.get(context.absentKey(), key -> { throw new IllegalStateException(); }));
    assertThat(context).stats().hits(0).misses(1).success(0).failures(1);
  }

  @CacheSpec
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  void get_absent_throwsError(Cache<Int, Int> cache, CacheContext context) {
    assertThrows(ExpectedError.class, () ->
        cache.get(context.absentKey(), key -> { throw ExpectedError.INSTANCE; }));
    assertThat(context).stats().hits(0).misses(1).success(0).failures(1);
  }

  @CacheSpec
  @ParameterizedTest
  void get_absent(Cache<Int, Int> cache, CacheContext context) {
    Int key = context.absentKey();
    Int value = cache.get(key, k -> context.absentValue());
    assertThat(value).isEqualTo(context.absentValue());
    assertThat(cache).containsEntry(key, context.absentValue());
    assertThat(context).stats().hits(0).misses(1).success(1).failures(0);
  }

  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, compute = Compute.SYNC,
      population = Population.EMPTY, stats = Stats.ENABLED,
      maximumSize = { Maximum.DISABLED, Maximum.UNREACHABLE })
  void get_absent_concurrent(Cache<Int, Int> cache, CacheContext context) {
    Int key = context.absentKey();
    Int value = context.absentValue();
    var started = new AtomicBoolean();
    var released = new AtomicBoolean();
    var invocations = new AtomicInteger();
    var waiterThread = new AtomicReference<@Nullable Thread>();
    Function<Int, Int> loader = k -> {
      invocations.incrementAndGet();
      started.set(true);
      await().untilTrue(released);
      return value;
    };

    var leader = CompletableFuture.supplyAsync(() -> cache.get(key, loader), executor);
    CompletableFuture<Int> waiter;
    try {
      await().untilTrue(started);
      waiter = CompletableFuture.supplyAsync(() -> {
        waiterThread.set(Thread.currentThread());
        return cache.get(key, loader);
      }, executor);
      var threadState = EnumSet.of(BLOCKED, WAITING);
      await().until(() -> {
        var thread = waiterThread.get();
        return (thread != null) && !waiter.isDone() && threadState.contains(thread.getState());
      });
    } finally {
      released.set(true);
    }

    await().until(() -> leader.isDone() && waiter.isDone());
    assertThat(leader.join()).isEqualTo(value);
    assertThat(waiter.join()).isEqualTo(value);
    assertThat(invocations.get()).isEqualTo(1);
    assertThat(context).stats().hits(1).misses(1).success(1).failures(0);
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void get_present(Cache<Int, Int> cache, CacheContext context) {
    Function<Int, Int> loader = key -> { throw new AssertionError(); };
    assertThat(cache.get(context.firstKey(), loader))
        .isEqualTo(context.original().get(context.firstKey()));
    assertThat(cache.get(context.middleKey(), loader))
        .isEqualTo(context.original().get(context.middleKey()));
    assertThat(cache.get(context.lastKey(), loader))
        .isEqualTo(context.original().get(context.lastKey()));
    assertThat(context).stats().hits(3).misses(0).success(0).failures(0);
  }

  /* --------------- getAllPresent --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllPresent_iterable_null(Cache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.getAllPresent(nullCollection()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllPresent_iterable_nullKey(Cache<Int, Int> cache) {
    var keys = Collections.singletonList(nullKey());
    assertThrows(NullPointerException.class, () -> cache.getAllPresent(keys));
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllPresent_iterable_empty(Cache<Int, Int> cache) {
    assertThat(cache.getAllPresent(List.of())).isExhaustivelyEmpty();
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllPresent_absent(Cache<Int, Int> cache, CacheContext context) {
    var result = cache.getAllPresent(context.absentKeys());
    assertThat(result).isExhaustivelyEmpty();

    int count = context.absentKeys().size();
    assertThat(context).stats().hits(0).misses(count).success(0).failures(0);
  }

  @CacheSpec
  @ParameterizedTest
  void getAllPresent_immutable(Cache<Int, Int> cache, CacheContext context) {
    var result = cache.getAllPresent(context.firstMiddleLastKeys());
    assertThrows(UnsupportedOperationException.class, result::clear);
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllPresent_nullLookup(Cache<Int, Int> cache, CacheContext context) {
    var result = cache.getAllPresent(context.firstMiddleLastKeys());
    assertThat(result.containsValue(null)).isFalse();
    assertThat(result.containsKey(null)).isFalse();
    assertThat(result.get(null)).isNull();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllPresent_present_partial(Cache<Int, Int> cache, CacheContext context) {
    var expect = new HashMap<Int, Int>();
    expect.put(context.firstKey(),
        requireNonNull(context.original().get(context.firstKey())));
    expect.put(context.middleKey(),
        requireNonNull(context.original().get(context.middleKey())));
    expect.put(context.lastKey(),
        requireNonNull(context.original().get(context.lastKey())));
    var result = cache.getAllPresent(expect.keySet());
    assertThat(result).containsExactlyEntriesIn(expect);
    assertThat(context).stats().hits(expect.size()).misses(0).success(0).failures(0);
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllPresent_present_full(Cache<Int, Int> cache, CacheContext context) {
    var result = cache.getAllPresent(context.original().keySet());
    assertThat(result).containsExactlyEntriesIn(context.original());
    assertThat(context).stats().hits(result.size()).misses(0).success(0).failures(0);
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllPresent_duplicates(Cache<Int, Int> cache, CacheContext context) {
    var keys = Iterables.concat(
        context.absentKeys(), context.absentKeys(),
        context.original().keySet(), context.original().keySet());
    var result = cache.getAllPresent(keys);

    long hits;
    long misses;
    if (context.isGuava()) {
      // Guava does not skip duplicates
      hits = 2L * context.initialSize();
      misses = 2L * context.absentKeys().size();
    } else {
      hits = context.initialSize();
      misses = context.absentKeys().size();
    }
    assertThat(result).containsExactlyEntriesIn(context.original());
    assertThat(context).stats().hits(hits).misses(misses).success(0).failures(0);
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAllPresent_ordered(Cache<Int, Int> cache, CacheContext context) {
    var keys = new ArrayList<>(context.original().keySet());
    Collections.shuffle(keys);

    var result = cache.getAllPresent(keys);
    assertThat(result).containsExactlyKeys(keys).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY)
  void getAllPresent_jdk8186171(Cache<Object, Int> cache, CacheContext context) {
    @SuppressFBWarnings("HE_HASHCODE_USE_OBJECT_EQUALS")
    @SuppressWarnings({"EqualsHashCode", "PMD.OverrideBothEqualsAndHashcode"})
    final class Key {
      @Override public int hashCode() {
        return 0; // to put keys in one bucket
      }
    }

    var keys = intern(new ArrayList<Key>());
    for (int i = 0; i < Math.toIntExact(Population.FULL.size()); i++) {
      keys.add(new Key());
    }

    Key key = requireNonNull(Iterables.getLast(keys));
    Int value = context.absentValue();
    cache.put(key, value);

    var result = cache.getAllPresent(keys);
    assertThat(result).containsExactly(key, value);
  }

  @CacheSpec
  @ParameterizedTest
  void getAllPresent_async_incomplete(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<Int>();
    cache.put(context.absentKey(), future);
    var keys = Sets.union(context.original().keySet(), ImmutableSet.of(context.absentKey()));
    assertThat(cache.synchronous().getAllPresent(keys))
        .containsExactlyEntriesIn(context.original());
    assertThat(context).stats().hits(context.initialSize()).misses(1).success(0).failures(0);
    future.complete(context.absentValue());
    assertThat(cache).containsEntry(context.absentKey(), context.absentValue());
  }

  /* --------------- getAll --------------- */

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_iterable_null(Cache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.getAll(nullCollection(), keys -> { throw new AssertionError(); }));
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_iterable_nullKey(Cache<Int, Int> cache, CacheContext context) {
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

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_iterable_empty(Cache<Int, Int> cache, CacheContext context) {
    var result = cache.getAll(List.of(), keys -> { throw new AssertionError(); });
    assertThat(result).isExhaustivelyEmpty();
    assertThat(context).stats().hits(0).misses(0);
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_function_null(Cache<Int, Int> cache, CacheContext context) {
    assertThrows(NullPointerException.class, () ->
        cache.getAll(context.absentKeys(), nullFunction()));
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_function_nullValue(Cache<Int, Int> cache, CacheContext context) {
    assertThrows(NullPointerException.class, () ->
        cache.getAll(context.absentKeys(), keys -> nullMap()));
    int misses = context.loader().isBulk() ? 1 : context.absentKeys().size();
    assertThat(context).stats().hits(0).misses(misses).success(0).failures(1);
  }

  @CacheSpec
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  void getAll_immutable_keys(Cache<Int, Int> cache, CacheContext context) {
    assertThrows(UnsupportedOperationException.class, () -> {
      cache.getAll(context.absentKeys(), keys -> {
        throw assertThrows(UnsupportedOperationException.class, keys::clear);
      });
    });
  }

  @CacheSpec
  @ParameterizedTest
  void getAll_immutable_result(Cache<Int, Int> cache, CacheContext context) {
    var result = cache.getAll(context.firstMiddleLastKeys(), CacheTest::bulkMapping);
    assertThrows(UnsupportedOperationException.class, result::clear);
  }

  @CacheSpec
  @ParameterizedTest
  void getAll_nullLookup(Cache<Int, Int> cache, CacheContext context) {
    var result = cache.getAll(context.firstMiddleLastKeys(), CacheTest::bulkMapping);
    assertThat(result.containsValue(null)).isFalse();
    assertThat(result.containsKey(null)).isFalse();
    assertThat(result.get(null)).isNull();
  }

  @CacheSpec
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  void getAll_absent_throwsCheckedException(Cache<Int, Int> cache, CacheContext context) {
    var error = assertThrows(Exception.class, () ->
        cache.getAll(context.absentKeys(), keys -> { throw uncheckedThrow(new IOException()); }));
    if (context.isSync()) {
      assertThat(error).isInstanceOf(IOException.class);
    } else {
      assertThat(error).hasCauseThat().isInstanceOf(IOException.class);
    }

    int misses = context.absentKeys().size();
    assertThat(context).stats().hits(0).misses(misses).success(0).failures(1);
  }

  @CacheSpec
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  void getAll_absent_throwsRuntimeException(Cache<Int, Int> cache, CacheContext context) {
    assertThrows(IllegalStateException.class, () ->
        cache.getAll(context.absentKeys(), keys -> { throw new IllegalStateException(); }));
    int misses = context.absentKeys().size();
    assertThat(context).stats().hits(0).misses(misses).success(0).failures(1);
  }

  @CacheSpec
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  void getAll_absent_throwsError(Cache<Int, Int> cache, CacheContext context) {
    assertThrows(ExpectedError.class, () ->
        cache.getAll(context.absentKeys(), keys -> { throw ExpectedError.INSTANCE; }));
    int misses = context.absentKeys().size();
    assertThat(context).stats().hits(0).misses(misses).success(0).failures(1);
  }

  @CacheSpec
  @ParameterizedTest
  void getAll_absent(Cache<Int, Int> cache, CacheContext context) {
    var result = cache.getAll(context.absentKeys(), CacheTest::bulkMapping);

    int count = context.absentKeys().size();
    var expected = Maps.toMap(context.absentKeys(), Int::negate);
    assertThat(result).containsExactlyEntriesIn(expected);
    assertThat(cache.asMap()).containsAtLeastEntriesIn(expected);
    assertThat(context).stats().hits(0).misses(count).success(1).failures(0);
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_present_partial(Cache<Int, Int> cache, CacheContext context) {
    var expect = new HashMap<Int, Int>();
    expect.put(context.firstKey(), context.firstKey().negate());
    expect.put(context.middleKey(), context.middleKey().negate());
    expect.put(context.lastKey(), context.lastKey().negate());
    var result = cache.getAll(expect.keySet(), CacheTest::bulkMapping);

    assertThat(result).containsExactlyEntriesIn(expect);
    assertThat(context).stats().hits(expect.size()).misses(0).success(0).failures(0);
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_present_full(Cache<Int, Int> cache, CacheContext context) {
    var result = cache.getAll(context.original().keySet(), CacheTest::bulkMapping);
    assertThat(result).containsExactlyEntriesIn(context.original());
    assertThat(context).stats().hits(result.size()).misses(0).success(0).failures(0);
  }

  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  @ParameterizedTest
  void getAll_exceeds(Cache<Int, Int> cache, CacheContext context) {
    var result = cache.getAll(Set.of(context.absentKey()), keys -> context.absent());

    var expected = new ImmutableMap.Builder<Int, Int>()
        .putAll(context.original())
        .putAll(context.absent())
        .buildOrThrow();
    assertThat(cache).containsExactlyEntriesIn(expected);
    assertThat(context).stats().hits(0).misses(result.size()).success(1).failures(0);
    assertThat(result).containsExactlyEntriesIn(Map.of(context.absentKey(), context.absentValue()));
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_different(Cache<Int, Int> cache, CacheContext context) {
    var actual = Maps.uniqueIndex(context.absentKeys(), key -> intern(key.negate()));
    var result = cache.getAll(context.absentKeys(), keys -> actual);

    assertThat(result).isEmpty();
    assertThat(cache.asMap()).containsAtLeastEntriesIn(actual);
    assertThat(cache).hasSize(context.initialSize() + actual.size());
    assertThat(context).stats().hits(0).misses(actual.size()).success(1).failures(0);
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_duplicates(Cache<Int, Int> cache, CacheContext context) {
    var absentKeys = ImmutableSet.copyOf(Iterables.limit(context.absentKeys(),
        Ints.saturatedCast(context.maximum().max() - context.initialSize())));
    var keys = Iterables.concat(absentKeys, absentKeys,
        context.original().keySet(), context.original().keySet());
    var result = cache.getAll(keys, CacheTest::bulkMapping);
    assertThat(result).containsExactlyKeys(keys);

    long hits;
    long misses;
    if (context.isGuava()) {
      // Guava does not skip duplicates
      hits = 2L * context.initialSize();
      misses = 2L * absentKeys.size();
    } else {
      hits = context.initialSize();
      misses = absentKeys.size();
    }
    assertThat(context).stats().hits(hits).misses(misses);
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_present_ordered_absent(Cache<Int, Int> cache, CacheContext context) {
    var keys = new ArrayList<>(context.absentKeys());
    Collections.shuffle(keys);

    var result = cache.getAll(keys, CacheTest::bulkMapping);
    assertThat(result).containsExactlyKeys(keys).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_present_ordered_partial(Cache<Int, Int> cache, CacheContext context) {
    var keys = new ArrayList<>(context.original().keySet());
    keys.addAll(context.absentKeys());
    Collections.shuffle(keys);

    var result = cache.getAll(keys, CacheTest::bulkMapping);
    assertThat(result).containsExactlyKeys(keys).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_present_ordered_present(Cache<Int, Int> cache, CacheContext context) {
    var keys = new ArrayList<>(context.original().keySet());
    Collections.shuffle(keys);

    var result = cache.getAll(keys, CacheTest::bulkMapping);
    assertThat(result).containsExactlyKeys(keys).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine,
      population = { Population.SINGLETON, Population.PARTIAL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  @SuppressWarnings("StreamToIterable") // intentional one-shot Iterable for this test
  void getAll_oneShotIterable(Cache<Int, Int> cache, CacheContext context) {
    var keys = new ArrayList<Int>();
    keys.addAll(context.original().keySet());
    keys.addAll(context.absentKeys());

    Iterable<Int> oneShot = keys.stream()::iterator;
    var result = cache.getAll(oneShot, CacheTest::bulkMapping);
    assertThat(result).containsExactlyKeys(keys);
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_present_ordered_exceeds(Cache<Int, Int> cache, CacheContext context) {
    var keys = new ArrayList<>(context.original().keySet());
    keys.addAll(context.absentKeys());
    Collections.shuffle(keys);

    var result = cache.getAll(keys, keysToLoad -> {
      var moreKeys = new ArrayList<Int>(keysToLoad);
      for (int i = 0; i < 10; i++) {
        moreKeys.add(Int.valueOf(ThreadLocalRandom.current().nextInt()));
      }
      return intern(Maps.toMap(moreKeys, Int::negate));
    });
    assertThat(result).containsExactlyKeys(keys).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_lazyResult_evaluatesEachValueOnce(Cache<Int, Int> cache, CacheContext context) {
    // A lazy view re-applies the transform on every value access; the bulk load must evaluate
    // each value once, not again when building the result
    var transforms = new AtomicInteger();
    Function<Set<? extends Int>, Map<Int, Int>> mappingFunction = keys -> Maps.transformValues(
        Maps.toMap(ImmutableSet.copyOf(keys), key -> intern(key.negate())), value -> {
          transforms.incrementAndGet();
          return value;
        });
    var result = cache.getAll(context.absentKeys(), mappingFunction);

    assertThat(result).hasSize(context.absentKeys().size());
    assertThat(transforms.get()).isEqualTo(context.absentKeys().size());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY)
  void getAll_jdk8186171(CacheContext context) {
    @SuppressFBWarnings("HE_HASHCODE_USE_OBJECT_EQUALS")
    @SuppressWarnings({"EqualsHashCode", "PMD.OverrideBothEqualsAndHashcode"})
    final class Key {
      @Override public int hashCode() {
        return 0; // to put keys in one bucket
      }
    }
    Cache<Object, Int> cache = context.build(key -> nullValue());

    var keys = new ArrayList<Key>();
    for (int i = 0; i < Math.toIntExact(Population.FULL.size()); i++) {
      keys.add(intern(new Key()));
    }
    Key key = requireNonNull(Iterables.getLast(keys));
    Int value = context.absentValue();
    cache.put(key, value);

    var result = cache.getAll(keys, keysToLoad -> Map.of());
    assertThat(result.values()).doesNotContain(null);
    assertThat(result).containsExactly(key, value);
  }

  private static ImmutableMap<Int, Int> bulkMapping(Set<? extends Int> keys) {
    ImmutableMap<Int, Int> result = keys.stream()
        .collect(toImmutableMap(identity(), Int::negate));
    CacheContext.interner().putAll(result);
    return result;
  }

  /* --------------- put --------------- */

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void put_insert(Cache<Int, Int> cache, CacheContext context) {
    cache.put(context.absentKey(), context.absentValue());
    assertThat(cache).hasSize(context.initialSize() + 1);
    assertThat(cache).containsEntry(context.absentKey(), context.absentValue());
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void put_replace_sameValue(Cache<Int, Int> cache, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      Int value = requireNonNull(context.original().get(key));
      cache.put(key, intern(new Int(value)));
      assertThat(cache).containsEntry(key, value);
      replaced.put(key, value);
    }
    assertThat(cache).hasSize(context.initialSize());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void put_replace_sameInstance(Cache<Int, Int> cache, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      Int value = requireNonNull(context.original().get(key));
      cache.put(key, value);
      assertThat(cache).containsEntry(key, value);
      replaced.put(key, value);
    }
    assertThat(cache).hasSize(context.initialSize());

    if (context.isGuava()) {
      assertThat(context).removalNotifications().withCause(REPLACED)
          .contains(replaced).exclusively();
    } else {
      assertThat(context).removalNotifications().isEmpty();
    }
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void put_replace_differentValue(Cache<Int, Int> cache, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      cache.put(key, context.absentValue());
      assertThat(cache).containsEntry(key, context.absentValue());
      replaced.put(key, requireNonNull(context.original().get(key)));
    }
    assertThat(cache).hasSize(context.initialSize());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void put_nullKey(Cache<Int, Int> cache, CacheContext context) {
    assertThrows(NullPointerException.class, () -> cache.put(nullKey(), context.absentValue()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void put_nullValue(Cache<Int, Int> cache, CacheContext context) {
    assertThrows(NullPointerException.class, () -> cache.put(context.absentKey(), nullValue()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void put_nullKeyAndValue(Cache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.put(nullKey(), nullValue()));
  }

  /* --------------- put all --------------- */

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void putAll_insert(Cache<Int, Int> cache, CacheContext context) {
    int startKey = context.original().size() + 1;
    var entries = IntStream
        .range(startKey, 100 + startKey)
        .mapToObj(Int::valueOf)
        .collect(toImmutableMap(identity(), Int::negate));
    cache.putAll(entries);
    assertThat(cache).hasSize(100 + context.initialSize());

    var expected = new HashMap<>(context.original());
    expected.putAll(entries);
    assertThat(cache).containsExactlyEntriesIn(expected);
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void putAll_replace(Cache<Int, Int> cache, CacheContext context) {
    var entries = new HashMap<>(context.original());
    entries.replaceAll((key, value) -> intern(value.add(1)));
    cache.putAll(entries);
    assertThat(cache).containsExactlyEntriesIn(entries);
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.PARTIAL, Population.FULL })
  void putAll_mixed(Cache<Int, Int> cache, CacheContext context) {
    var entries = new HashMap<Int, Int>();
    var replaced = new HashMap<Int, Int>();
    context.original().forEach((var key, @Var var value) -> {
      if ((key.intValue() % 2) == 0) {
        value = intern(value.add(1));
        replaced.put(key, value);
      }
      entries.put(key, value);
    });

    cache.putAll(entries);
    assertThat(cache).containsExactlyEntriesIn(entries);
    var expect = context.isGuava() ? entries : replaced;
    for (var entry : expect.entrySet()) {
      entry.setValue(requireNonNull(context.original().get(entry.getKey())));
    }
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(expect).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void putAll_empty(Cache<Int, Int> cache, CacheContext context) {
    cache.putAll(Map.of());
    assertThat(cache).hasSize(context.initialSize());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void putAll_null(Cache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.putAll(nullMap()));
  }

  /* --------------- invalidate --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void invalidate_absent(Cache<Int, Int> cache, CacheContext context) {
    cache.invalidate(context.absentKey());
    assertThat(cache).hasSize(context.initialSize());
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void invalidate_present(Cache<Int, Int> cache, CacheContext context) {
    var removed = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      cache.invalidate(key);
      removed.put(key, requireNonNull(context.original().get(key)));
    }
    int count = context.firstMiddleLastKeys().size();
    assertThat(cache).hasSize(context.initialSize() - count);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(removed).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void invalidate_nullKey(Cache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.invalidate(nullKey()));
  }

  /* --------------- invalidateAll --------------- */

  @CacheSpec
  @ParameterizedTest
  void invalidateAll(Cache<Int, Int> cache, CacheContext context) {
    cache.invalidateAll();
    assertThat(cache).isEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void invalidateAll_empty(Cache<Int, Int> cache, CacheContext context) {
    cache.invalidateAll(Set.of());
    assertThat(cache).containsExactlyEntriesIn(context.original());
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.PARTIAL, Population.FULL })
  void invalidateAll_partial(Cache<Int, Int> cache, CacheContext context) {
    var removals = ImmutableMap.copyOf(Maps.filterKeys(
        cache.asMap(), key -> (key.intValue() % 2) == 0));
    cache.invalidateAll(removals.keySet());
    assertThat(cache).hasSize(context.initialSize() - removals.size());
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(removals).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void invalidateAll_full(Cache<Int, Int> cache, CacheContext context) {
    cache.invalidateAll(context.original().keySet());
    assertThat(cache).isEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void invalidateAll_null(Cache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.invalidateAll(nullCollection()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CheckMaxLogLevel(ERROR)
  @CacheSpec(population = Population.FULL, compute = Compute.SYNC,
      executorFailure = ExecutorFailure.IGNORED, executor = CacheExecutor.REJECTING,
      removalListener = Listener.CONSUMING)
  void invalidateAll_removalListener_rejected(Cache<Int, Int> cache, CacheContext context) {
    cache.invalidateAll();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = Listener.MOCKITO)
  void invalidateAll_removalListener_writeback(Cache<Int, Int> cache, CacheContext context) {
    Answer<?> writeback = invocation -> {
      cache.put(invocation.getArgument(0), invocation.getArgument(0));
      return null;
    };
    doAnswer(writeback)
        .when(context.removalListener())
        .onRemoval(any(), any(), any());

    cache.invalidateAll();
    context.original().forEach((key, value) ->
        verify(context.removalListener()).onRemoval(key, value, EXPLICIT));
    verifyNoMoreInteractions(context.removalListener());
    assertThat(cache).containsExactlyEntriesIn(Maps.toMap(context.original().keySet(), key -> key));
  }

  /* --------------- cleanup --------------- */

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void cleanUp(Cache<Int, Int> cache, CacheContext context) {
    cache.cleanUp();
    assertThat(cache).containsExactlyEntriesIn(context.original());
  }

  /* --------------- misc --------------- */

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.SINGLETON, removalListener = Listener.REJECTING)
  void removalListener_error_log(Cache<Int, Int> cache) {
    cache.invalidateAll();
    assertThat(logEvents()
        .withMessage("Exception thrown by removal listener")
        .withThrowable(RejectedExecutionException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.SINGLETON,
      executor = CacheExecutor.DIRECT, removalListener = Listener.MOCKITO)
  void removalListener_interrupted(Cache<Int, Int> cache, CacheContext context) {
    // The listener's failure is logged rather than propagated, so a non-Java listener's
    // InterruptedException must restore the interrupt status of the thread it ran on
    doAnswer(invocation -> { throw uncheckedThrow(new InterruptedException()); })
        .when(context.removalListener()).onRemoval(any(), any(), any());
    try {
      cache.invalidateAll();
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
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.SINGLETON,
      executor = CacheExecutor.REJECTING, executorFailure = ExecutorFailure.EXPECTED,
      removalListener = Listener.CONSUMING)
  void removalListener_submit_error_log(Cache<Int, Int> cache, CacheContext context) {
    cache.invalidateAll();
    assertThat(logEvents()
        .withMessage("Exception thrown when submitting removal listener")
        .withThrowable(RejectedExecutionException.class)
        .withLevel(ERROR)
        .exclusively())
        .hasSize(context.isAsync() ? 2 : 1);
  }

  @ParameterizedTest
  @SuppressWarnings("resource")
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.SINGLETON,
      executor = CacheExecutor.DISCARDING, removalListener = Listener.CONSUMING)
  void removalListener_submit_discarded(Cache<Int, Int> cache, CacheContext context) {
    cache.invalidateAll();

    // The executor accepted the task but silently discarded it, so no callback is delivered.
    assertThat(context.executor().submitted()).isGreaterThan(0);
    assertThat(context.executor().completed()).isEqualTo(0);
    assertThat(context).removalNotifications().isEmpty();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, refreshAfterWrite = Expire.DISABLED,
      expireAfterAccess = Expire.DISABLED, expireAfterWrite = Expire.DISABLED,
      expiry = CacheExpiry.DISABLED, stats = Stats.DISABLED)
  void ticker_noStats(CacheContext context) {
    var caffeineTicker = Mockito.mock(Ticker.class);
    var guavaTicker = Mockito.mock(com.google.common.base.Ticker.class);
    when(guavaTicker.read()).thenAnswer(invocation -> context.ticker().read());
    when(caffeineTicker.read()).thenAnswer(invocation -> context.ticker().read());
    context.ticker().setAutoIncrementStep(Duration.ofSeconds(1));

    if (context.isGuava()) {
      context.guava().ticker(guavaTicker);
    } else {
      context.caffeine().ticker(caffeineTicker);
    }

    Cache<Int, @Nullable Int> cache = context.build(key -> key);
    assertThat(cache.getIfPresent(context.absentKey())).isNull();
    assertThat(cache.get(context.absentKey(), key -> null)).isNull();
    assertThat(cache.get(context.absentKey(), key -> key)).isNotNull();
    assertThat(cache.getIfPresent(context.absentKey())).isNotNull();

    if (context.isGuava()) {
      // Used for expiration timestamp and ignored
      verify(guavaTicker, times(4)).read();
    } else {
      verifyNoInteractions(caffeineTicker);
    }
  }

  /* --------------- serialize --------------- */

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void serialize(Cache<Int, Int> cache) {
    assertThat(cache).isReserialize();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY,
      expireAfterAccess = {Expire.DISABLED, Expire.IMMEDIATELY},
      expireAfterWrite = {Expire.DISABLED, Expire.IMMEDIATELY},
      mustExpireWithAnyOf = {AFTER_ACCESS, AFTER_WRITE})
  void serialize_zeroDurationExpiration(Cache<Int, Int> cache, CacheContext context) {
    var copy = SerializableTester.reserialize(cache);
    if (context.expireAfterWrite() != Expire.DISABLED) {
      assertThat(copy.policy().expireAfterWrite()).isPresent();
      assertThat(copy.policy().expireAfterWrite().orElseThrow()
          .getExpiresAfter()).isEqualTo(context.expireAfterWrite().duration());
    }
    if (context.expireAfterAccess() != Expire.DISABLED) {
      assertThat(copy.policy().expireAfterAccess()).isPresent();
      assertThat(copy.policy().expireAfterAccess().orElseThrow()
          .getExpiresAfter()).isEqualTo(context.expireAfterAccess().duration());
    }
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY)
  void readObject(CacheContext context) throws NoSuchMethodException {
    if (context.isSync()) {
      checkReadObject(context.cache(), context.cache().getClass());
    } else {
      checkReadObject(context.cache(),
          requireNonNull(context.cache().getClass().getSuperclass()));
      checkReadObject(context.asyncCache(), context.asyncCache().getClass());
    }
  }

  @SuppressWarnings("PMD.AvoidAccessibilityAlteration")
  private static void checkReadObject(Object cache, Class<?> clazz) throws NoSuchMethodException {
    var readObject = clazz.getDeclaredMethod("readObject", ObjectInputStream.class);
    readObject.setAccessible(true);

    var exception = assertThrows(InvocationTargetException.class,
        () -> readObject.invoke(cache, new ObjectInputStream() {}));
    assertThat(exception).hasCauseThat().isInstanceOf(InvalidObjectException.class);
    assertThat(exception).hasCauseThat().hasMessageThat().isEqualTo("Proxy required");
  }

  @Test
  void readObject_hierarchySkip_cacheView() throws IOException {
    var stream = craftHierarchySkipStream(
        "com.github.benmanes.caffeine.cache.LocalAsyncCache$CacheView",
        "Lcom/github/benmanes/caffeine/cache/LocalAsyncCache;");
    assertHierarchySkipRejected(stream);
  }

  @Test
  void readObject_hierarchySkip_loadingCacheView() throws IOException {
    var stream = craftHierarchySkipStream(
        "com.github.benmanes.caffeine.cache.LocalAsyncLoadingCache$LoadingCacheView",
        "Lcom/github/benmanes/caffeine/cache/LocalAsyncLoadingCache;");
    assertHierarchySkipRejected(stream);
  }

  private static void assertHierarchySkipRejected(byte[] stream) throws IOException {
    try (var input = new ObjectInputStream(new ByteArrayInputStream(stream))) {
      var exception = assertThrows(InvalidObjectException.class, input::readObject);
      assertThat(exception).hasMessageThat().isEqualTo("Proxy required");
    }
  }

  @Test
  void readObject_syncViewProxy_rejectsNullAsyncCache() throws IOException {
    // Java deserialization populates final fields directly from the stream, bypassing the
    // constructor's requireNonNull(asyncCache) guard. A crafted stream with asyncCache = null
    // would otherwise NPE in readResolve(); the readObject hook surfaces it as
    // InvalidObjectException with a clear message.
    var stream = craftHierarchySkipStream(
        "com.github.benmanes.caffeine.cache.LocalAsyncCache$SyncViewProxy",
        "Lcom/github/benmanes/caffeine/cache/AsyncCache;");
    try (var input = new ObjectInputStream(new ByteArrayInputStream(stream))) {
      var exception = assertThrows(InvalidObjectException.class, input::readObject);
      assertThat(exception).hasMessageThat().isEqualTo("asyncCache required");
    }
  }

  @Test
  void readObject_serializationProxy_rejectsMaximumWeightWithoutWeigher() {
    var proxy = new SerializationProxy<Object, Object>();
    proxy.maximumWeight = 100;

    var exception = assertThrows(IllegalStateException.class,
        () -> SerializableTester.reserialize(proxy));
    assertThat(exception).hasMessageThat().isEqualTo("maximumWeight requires weigher");
  }

  /**
   * Crafts a serialized object stream whose class-descriptor chain declares the named concrete
   * {@code AbstractCacheView} subclass but skips {@code AbstractCacheView} itself (superClassDesc =
   * {@code TC_NULL}). An attacker using this byte stream would bypass the
   * {@code readObject} defense if it were declared only on the concrete subclass; hence the
   * {@code readObjectNoData} hook must live on {@code AbstractCacheView} to reject this path.
   */
  private static byte[] craftHierarchySkipStream(
      String className, String asyncCacheFieldSignature) throws IOException {
    var bytes = new ByteArrayOutputStream();
    try (var stream = new DataOutputStream(bytes)) {
      stream.writeShort(ObjectStreamConstants.STREAM_MAGIC);
      stream.writeShort(ObjectStreamConstants.STREAM_VERSION);
      stream.writeByte(ObjectStreamConstants.TC_OBJECT);
      stream.writeByte(ObjectStreamConstants.TC_CLASSDESC);
      stream.writeUTF(className);
      stream.writeLong(1L);
      stream.writeByte(ObjectStreamConstants.SC_SERIALIZABLE);
      stream.writeShort(1);
      stream.writeByte('L');
      stream.writeUTF("asyncCache");
      stream.writeByte(ObjectStreamConstants.TC_STRING);
      stream.writeUTF(asyncCacheFieldSignature);
      stream.writeByte(ObjectStreamConstants.TC_ENDBLOCKDATA);
      stream.writeByte(ObjectStreamConstants.TC_NULL);
      stream.writeByte(ObjectStreamConstants.TC_NULL);
    }
    return bytes.toByteArray();
  }

  /* --------------- null parameter --------------- */

  private final ImmutableSetMultimap<Class<?>, Method> testMethods = getPublicMethods();
  private final NullPointerTester npeTester = new NullPointerTester();

  @CacheSpec
  @ParameterizedTest
  void nullParameters(Cache<Int, Int> cache, CacheContext context) {
    checkNullPointer(cache);
    checkNullPointer(cache.asMap());
    checkNullPointer(cache.stats());
    checkNullPointer(cache.policy());
    checkNullPointer(cache.asMap().keySet());
    checkNullPointer(cache.asMap().values());
    checkNullPointer(cache.asMap().entrySet());
    checkNullPointer(cache.policy().eviction().orElse(null));
    checkNullPointer(cache.policy().expireVariably().orElse(null));
    checkNullPointer(cache.policy().expireAfterWrite().orElse(null));
    checkNullPointer(cache.policy().expireAfterAccess().orElse(null));
    checkNullPointer(cache.policy().refreshAfterWrite().orElse(null));

    if (context.isAsync()) {
      checkNullPointer(context.asyncCache());
      checkNullPointer(context.asyncCache().asMap());
      checkNullPointer(context.asyncCache().asMap().keySet());
      checkNullPointer(context.asyncCache().asMap().values());
      checkNullPointer(context.asyncCache().asMap().entrySet());
    }
  }

  private void checkNullPointer(@Nullable Object o) {
    if (o == null) {
      return;
    }
    testMethods.asMap().entrySet().stream()
        .filter(entry -> entry.getKey().isInstance(o))
        .flatMap(entry -> entry.getValue().stream())
        .forEach(method -> npeTester.testMethod(o, method));
  }

  private static ImmutableSetMultimap<Class<?>, Method> getPublicMethods() {
    var classes = List.of(Cache.class, LoadingCache.class, AsyncCache.class,
        AsyncLoadingCache.class, CacheStats.class, Policy.class, Eviction.class,
        FixedRefresh.class, FixedExpiration.class, VarExpiration.class, Map.class,
        Collection.class, Set.class);
    var ignored = ImmutableSet.of(
        Triple.of(Map.class, "equals", List.of(Object.class)),
        Triple.of(Set.class, "equals", List.of(Object.class)),
        Triple.of(Set.class, "remove", List.of(Object.class)),
        Triple.of(Set.class, "contains", List.of(Object.class)),
        Triple.of(Collection.class, "equals", List.of(Object.class)),
        Triple.of(Collection.class, "remove", List.of(Object.class)),
        Triple.of(Collection.class, "contains", List.of(Object.class)),
        Triple.of(Map.class, "remove", List.of(Object.class, Object.class)),
        Triple.of(Map.class, "getOrDefault", List.of(Object.class, Object.class)));
    var builder = new ImmutableSetMultimap.Builder<Class<?>, Method>();
    for (var clazz : classes) {
      for (var method : clazz.getMethods()) {
        var key = Triple.of(clazz, method.getName(), List.of(method.getParameterTypes()));
        if (!ignored.contains(key) && !Modifier.isStatic(method.getModifiers())) {
          builder.put(clazz, method);
        }
      }
    }
    return builder.build();
  }

  /* --------------- Policy: stats --------------- */

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void stats(Cache<Int, Int> cache, CacheContext context) {
    var stats = cache.stats()
        .plus(CacheStats.of(1, 2, 3, 4, 5, 6, 7)
        .minus(CacheStats.of(6, 5, 4, 3, 2, 1, 0)));
    assertThat(stats).isEqualTo(CacheStats.of(0, 0, 0, 1, 3, 5, 7));
    assertThat(cache.policy().isRecordingStats()).isEqualTo(context.isRecordingStats());
  }

  /* --------------- Policy: getIfPresentQuietly --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getIfPresentQuietly_nullKey(Cache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.policy().getIfPresentQuietly(nullKey()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getIfPresentQuietly_absent(Cache<Int, Int> cache, CacheContext context) {
    assertThat(cache.policy().getIfPresentQuietly(context.absentKey())).isNull();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getIfPresentQuietly_present(Cache<Int, Int> cache, CacheContext context) {
    for (Int key : context.firstMiddleLastKeys()) {
      assertThat(cache.policy().getIfPresentQuietly(key)).isEqualTo(context.original().get(key));
    }
  }

  /* --------------- Policy: getEntryIfPresentQuietly --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getEntryIfPresentQuietly_nullKey(Cache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.policy().getEntryIfPresentQuietly(nullKey()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getEntryIfPresentQuietly_absent(Cache<Int, Int> cache, CacheContext context) {
    assertThat(cache.policy().getEntryIfPresentQuietly(context.absentKey())).isNull();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getEntryIfPresentQuietly_present(Cache<Int, Int> cache, CacheContext context) {
    for (Int key : context.firstMiddleLastKeys()) {
      var entry = requireNonNull(cache.policy().getEntryIfPresentQuietly(key));
      assertThat(context).containsEntry(entry);
    }
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY)
  void getEntryIfPresentQuietly_async(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<Int>();
    cache.put(context.absentKey(), future);
    assertThat(cache.synchronous().policy().getEntryIfPresentQuietly(context.absentKey())).isNull();

    future.complete(context.absentValue());
    var entry = cache.synchronous().policy().getEntryIfPresentQuietly(context.absentKey());
    assertThat(entry).isNotNull();
    assertThat(context).containsEntry(entry);
  }

  /* --------------- Policy: refreshes --------------- */

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void refreshes_empty(Cache<Int, Int> cache) {
    assertThat(cache.policy().refreshes()).isExhaustivelyEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void refreshes_unmodifiable(Cache<Int, Int> cache) {
    assertThrows(UnsupportedOperationException.class, () -> cache.policy().refreshes().clear());
  }

  @CacheSpec
  @ParameterizedTest
  @SuppressWarnings("CollectionUndefinedEquality")
  void refreshes_nullLookup(Cache<Int, Int> cache) {
    assertThat(cache.policy().refreshes().containsValue(null)).isFalse();
    assertThat(cache.policy().refreshes().containsKey(null)).isFalse();
    assertThat(cache.policy().refreshes().get(null)).isNull();
  }

  @SuppressWarnings({"TypeParameterUnusedInFormals", "unchecked"})
  private static <E extends Throwable> E uncheckedThrow(Throwable throwable) throws E {
    throw (E) throwable;
  }

  /* --------------- Policy: CacheEntry --------------- */

  @Test
  void cacheEntry_setValue() {
    var entry = SnapshotEntry.forEntry(1, 2);
    assertThrows(UnsupportedOperationException.class, () -> entry.setValue(3));
  }

  @Test
  void cacheEntry_equals_hashCode_toString() {
    int weight = 100;
    long snapshot = 200;
    long expiresAt = 300;
    long refreshableAt = 400;
    var tester = new EqualsTester();
    for (int key = 0; key < 10; key++) {
      for (int value = 0; value < 10; value++) {
        var group = List.of(Map.entry(key, value),
            new SnapshotEntry<>(key, value, snapshot),
            new WeightedEntry<>(key, value, snapshot, weight),
            new ExpirableEntry<>(key, value, snapshot, expiresAt),
            new ExpirableWeightedEntry<>(key, value, snapshot, weight, expiresAt),
            new RefreshableExpirableEntry<>(key, value, snapshot, expiresAt, refreshableAt),
            new CompleteEntry<>(key, value, snapshot, weight, expiresAt, refreshableAt));
        for (var entry : group) {
          assertWithMessage("%s", entry.getClass())
              .that(entry.toString()).isEqualTo(key + "=" + value);
        }
        tester.addEqualityGroup(group.toArray());
      }
    }
    tester.testEquals();
  }
}
