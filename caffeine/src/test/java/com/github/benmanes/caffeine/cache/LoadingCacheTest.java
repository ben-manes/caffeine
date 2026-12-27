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

import static com.github.benmanes.caffeine.cache.CacheContext.intern;
import static com.github.benmanes.caffeine.cache.CacheContextSubject.assertThat;
import static com.github.benmanes.caffeine.cache.CacheSpec.Expiration.AFTER_ACCESS;
import static com.github.benmanes.caffeine.cache.CacheSpec.Expiration.AFTER_WRITE;
import static com.github.benmanes.caffeine.cache.CacheSpec.Expiration.VARIABLE;
import static com.github.benmanes.caffeine.cache.CacheSubject.assertThat;
import static com.github.benmanes.caffeine.cache.RemovalCause.EXPIRED;
import static com.github.benmanes.caffeine.cache.RemovalCause.EXPLICIT;
import static com.github.benmanes.caffeine.cache.RemovalCause.REPLACED;
import static com.github.benmanes.caffeine.cache.RemovalCause.SIZE;
import static com.github.benmanes.caffeine.testing.Awaits.await;
import static com.github.benmanes.caffeine.testing.CollectionSubject.assertThat;
import static com.github.benmanes.caffeine.testing.FutureSubject.assertThat;
import static com.github.benmanes.caffeine.testing.IntSubject.assertThat;
import static com.github.benmanes.caffeine.testing.LoggingEvents.logEvents;
import static com.github.benmanes.caffeine.testing.MapSubject.assertThat;
import static com.github.benmanes.caffeine.testing.Nullness.nullCollection;
import static com.github.benmanes.caffeine.testing.Nullness.nullFunction;
import static com.github.benmanes.caffeine.testing.Nullness.nullFuture;
import static com.github.benmanes.caffeine.testing.Nullness.nullKey;
import static com.github.benmanes.caffeine.testing.Nullness.nullValue;
import static com.google.common.base.Preconditions.checkState;
import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.util.concurrent.Uninterruptibles.awaitUninterruptibly;
import static java.lang.Thread.State.BLOCKED;
import static java.lang.Thread.State.TERMINATED;
import static java.lang.Thread.State.WAITING;
import static java.util.Map.entry;
import static java.util.Objects.requireNonNull;
import static java.util.function.Function.identity;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Timeout.ThreadMode.SEPARATE_THREAD;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;
import static org.slf4j.event.Level.TRACE;
import static org.slf4j.event.Level.WARN;

import java.io.Serializable;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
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
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;

import com.github.benmanes.caffeine.cache.CacheSpec.CacheExecutor;
import com.github.benmanes.caffeine.cache.CacheSpec.CacheExpiry;
import com.github.benmanes.caffeine.cache.CacheSpec.CacheWeigher;
import com.github.benmanes.caffeine.cache.CacheSpec.Compute;
import com.github.benmanes.caffeine.cache.CacheSpec.Expire;
import com.github.benmanes.caffeine.cache.CacheSpec.Implementation;
import com.github.benmanes.caffeine.cache.CacheSpec.Listener;
import com.github.benmanes.caffeine.cache.CacheSpec.Loader;
import com.github.benmanes.caffeine.cache.CacheSpec.Maximum;
import com.github.benmanes.caffeine.cache.CacheSpec.Population;
import com.github.benmanes.caffeine.testing.Int;
import com.google.common.base.Functions;
import com.google.common.cache.CacheLoader.InvalidCacheLoadException;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.collect.Maps;
import com.google.common.primitives.Ints;
import com.google.common.testing.SerializableTester;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * The test cases for the {@link LoadingCache} interface that simulate the most generic usages.
 * These tests do not validate eviction management, concurrency behavior, or the
 * {@link Cache#asMap()} view.
 *
 * @author ben.manes@gmail.com (Ben Manes)
 */
@CheckMaxLogLevel(TRACE)
final class LoadingCacheTest {

  /* --------------- get --------------- */

  @CacheSpec
  @ParameterizedTest
  @CheckNoEvictions @CheckNoStats
  void get_null(LoadingCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.get(nullKey()));
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(loader = Loader.NULL)
  void get_absent_null(LoadingCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.get(context.absentKey())).isNull();
    assertThat(context).stats().hits(0).misses(1).success(0).failures(1);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(loader = Loader.EXCEPTIONAL)
  void get_absent_throwsException(LoadingCache<Int, Int> cache, CacheContext context) {
    assertThrows(IllegalStateException.class, () -> cache.get(context.absentKey()));
    assertThat(context).stats().hits(0).misses(1).success(0).failures(1);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(loader = Loader.CHECKED_EXCEPTIONAL)
  void get_absent_throwsCheckedException(
      LoadingCache<Int, Int> cache, CacheContext context) {
    var exception = assertThrows(CompletionException.class, () -> cache.get(context.absentKey()));
    assertThat(exception).hasCauseThat().isInstanceOf(ExecutionException.class);
    assertThat(context).stats().hits(0).misses(1).success(0).failures(1);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(compute = Compute.SYNC, loader = Loader.INTERRUPTED)
  void get_absent_interrupted(LoadingCache<Int, Int> cache, CacheContext context) {
    var exception = assertThrows(CompletionException.class, () -> cache.get(context.absentKey()));
    assertThat(Thread.interrupted()).isTrue();
    assertThat(exception).hasCauseThat().isInstanceOf(InterruptedException.class);
    assertThat(context).stats().hits(0).misses(1).success(0).failures(1);
  }

  @CacheSpec
  @CheckNoEvictions
  @ParameterizedTest
  void get_absent(LoadingCache<Int, Int> cache, CacheContext context) {
    Int key = context.absentKey();
    assertThat(cache.get(key)).isEqualTo(key.negate());
    assertThat(cache).containsEntry(key, key.negate());
    assertThat(context).stats().hits(0).misses(1).success(1).failures(0);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void get_present(LoadingCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.get(context.firstKey())).isEqualTo(context.firstKey().negate());
    assertThat(cache.get(context.middleKey())).isEqualTo(context.middleKey().negate());
    assertThat(cache.get(context.lastKey())).isEqualTo(context.lastKey().negate());
    assertThat(context).stats().hits(3).misses(0).success(0).failures(0);
  }

  /* --------------- getAll --------------- */

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_iterable_null(LoadingCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.getAll(nullCollection()));
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(loader = { Loader.NEGATIVE, Loader.BULK_NEGATIVE },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_iterable_nullKey(LoadingCache<Int, Int> cache, CacheContext context) {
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
      if (context.isCaffeine()) {
        assertThat(cache).doesNotContainKey(key1);
        assertThat(cache).doesNotContainKey(key2);
      }
    }
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(loader = { Loader.NEGATIVE, Loader.BULK_NEGATIVE },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_iterable_empty(LoadingCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.getAll(List.of())).isExhaustivelyEmpty();
    assertThat(context).stats().hits(0).misses(0);
  }

  @CheckNoEvictions
  @CheckMaxLogLevel(WARN)
  @ParameterizedTest
  @CacheSpec(loader = Loader.BULK_MODIFY_KEYS)
  void getAll_immutable_keys(LoadingCache<Int, Int> cache, CacheContext context) {
    assertThrows(UnsupportedOperationException.class, () -> cache.getAll(context.absentKeys()));
  }

  @CacheSpec
  @CheckNoEvictions
  @ParameterizedTest
  void getAll_immutable_result(LoadingCache<Int, Int> cache, CacheContext context) {
    var results = cache.getAll(context.firstMiddleLastKeys());
    assertThrows(UnsupportedOperationException.class, results::clear);
  }

  @CacheSpec
  @ParameterizedTest
  void getAll_nullLookup(LoadingCache<Int, Int> cache, CacheContext context) {
    var result = cache.getAll(context.firstMiddleLastKeys());
    assertThat(result.containsValue(null)).isFalse();
    assertThat(result.containsKey(null)).isFalse();
    assertThat(result.get(null)).isNull();
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(loader = Loader.NULL)
  void getAll_absent_null(LoadingCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.getAll(context.absentKeys())).isExhaustivelyEmpty();
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(loader = Loader.BULK_NULL)
  void getAll_absent_bulkNull(LoadingCache<Int, Int> cache, CacheContext context) {
    var exception = assertThrows(Exception.class, () -> cache.getAll(context.absentKeys()));
    assertThat(exception).isInstanceOf(
        context.isGuava() ? InvalidCacheLoadException.class : NullPointerException.class);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(loader = { Loader.EXCEPTIONAL, Loader.BULK_EXCEPTIONAL })
  void getAll_absent_throwsException(LoadingCache<Int, Int> cache, CacheContext context) {
    assertThrows(IllegalStateException.class, () -> cache.getAll(context.absentKeys()));
    int misses = context.absentKeys().size();
    int loadFailures = (context.loader().isBulk() || context.isSync()) ? 1 : misses;
    assertThat(context).stats().hits(0).misses(misses).success(0).failures(loadFailures);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(loader = { Loader.CHECKED_EXCEPTIONAL, Loader.BULK_CHECKED_EXCEPTIONAL })
  void getAll_absent_throwsCheckedException(
      LoadingCache<Int, Int> cache, CacheContext context) {
    var e = assertThrows(CompletionException.class, () -> cache.getAll(context.absentKeys()));
    assertThat(e).hasCauseThat().isInstanceOf(ExecutionException.class);

    int misses = context.absentKeys().size();
    int loadFailures = (context.loader().isBulk() || context.isSync()) ? 1 : misses;
    assertThat(context).stats().hits(0).misses(misses).success(0).failures(loadFailures);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @SuppressWarnings("UnnecessaryMethodReference")
  @CacheSpec(loader = { Loader.EXCEPTIONAL, Loader.BULK_EXCEPTIONAL })
  void getAll_absent_throwsException_iterable(
      LoadingCache<Int, Int> cache, CacheContext context) {
    assertThrows(IllegalStateException.class, () -> cache.getAll(context.absentKeys()::iterator));
    int misses = context.absentKeys().size();
    int loadFailures = (context.loader().isBulk() || context.isSync()) ? 1 : misses;
    assertThat(context).stats().hits(0).misses(misses).success(0).failures(loadFailures);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.EMPTY, implementation = Implementation.Caffeine)
  void getAll_absent_throwsException_notFound(CacheContext context) {
    int index = ThreadLocalRandom.current().nextInt(context.absentKeys().size());
    var badKey = Iterables.get(context.absentKeys(), index);
    LoadingCache<Int, @Nullable Int> cache = context.build(key -> {
      checkState(!key.equals(badKey), "Expected failure");
      return null;
    });
    assertThrows(IllegalStateException.class, () -> cache.getAll(context.absentKeys()));
    int misses = context.absentKeys().size();
    int loadFailures = context.isSync() ? (index + 1) : misses;
    assertThat(context).stats().hits(0).misses(misses).success(0).failures(loadFailures);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(loader = { Loader.INTERRUPTED, Loader.BULK_INTERRUPTED })
  void getAll_absent_interrupted(LoadingCache<Int, Int> cache, CacheContext context) {
    var e = assertThrows(CompletionException.class, () -> cache.getAll(context.absentKeys()));
    if (context.isSync()) {
      assertThat(Thread.interrupted()).isTrue();
    }
    assertThat(e).hasCauseThat().isInstanceOf(InterruptedException.class);

    int misses = context.absentKeys().size();
    int loadFailures = (context.loader().isBulk() || context.isSync()) ? 1 : misses;
    assertThat(context).stats().hits(0).misses(misses).success(0).failures(loadFailures);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(loader = { Loader.NEGATIVE, Loader.BULK_NEGATIVE },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_absent(LoadingCache<Int, Int> cache, CacheContext context) {
    var expect = Maps.toMap(context.absentKeys(), Int::negate);
    var result = cache.getAll(expect.keySet());
    assertThat(result).isEqualTo(expect);

    int misses = expect.size();
    int loads = context.loader().isBulk() ? 1 : misses;
    assertThat(context).stats().hits(0).misses(misses).success(loads).failures(0);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(loader = { Loader.NEGATIVE, Loader.BULK_NEGATIVE },
      population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_absent_partial(LoadingCache<Int, Int> cache, CacheContext context) {
    var expect = new ImmutableMap.Builder<Int, Int>()
        .putAll(Maps.toMap(context.firstMiddleLastKeys(), Int::negate))
        .putAll(Maps.toMap(context.absentKeys(), Int::negate))
        .buildOrThrow();
    var result = cache.getAll(expect.keySet());
    assertThat(result).isEqualTo(expect);

    int misses = context.absentKeys().size();
    int hits = context.firstMiddleLastKeys().size();
    int loads = context.loader().isBulk() ? 1 : misses;
    assertThat(context).stats().hits(hits).misses(misses).success(loads).failures(0);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(loader = { Loader.NEGATIVE, Loader.BULK_NEGATIVE },
      population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_present_partial(LoadingCache<Int, Int> cache, CacheContext context) {
    var expect = Maps.toMap(context.firstMiddleLastKeys(), Int::negate);
    var result = cache.getAll(expect.keySet());

    assertThat(result).containsExactlyEntriesIn(expect);
    assertThat(context).stats().hits(expect.size()).misses(0).success(0).failures(0);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(loader = { Loader.NEGATIVE, Loader.BULK_NEGATIVE },
      population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_present_full(LoadingCache<Int, Int> cache, CacheContext context) {
    var result = cache.getAll(context.original().keySet());
    assertThat(result).containsExactlyEntriesIn(context.original());
    assertThat(context).stats().hits(result.size()).misses(0).success(0).failures(0);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(loader = Loader.BULK_EXCEEDS_NEGATIVE,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_exceeds(LoadingCache<Int, Int> cache, CacheContext context) {
    var result = cache.getAll(context.absentKeys());

    assertThat(result.keySet()).containsExactlyElementsIn(context.absentKeys());
    assertThat(cache).hasSizeGreaterThan(context.initialSize() + context.absentKeys().size());
    assertThat(context).stats().hits(0).misses(result.size()).success(1).failures(0);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, loader = Loader.BULK_DIFFERENT,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_different(LoadingCache<Int, Int> cache, CacheContext context) {
    var result = cache.getAll(context.absentKeys());

    // The loader returns each requested key's negation as an interned key, so a weak-keyed cache
    // that compares keys by identity finds the stored entries only through those instances
    var expected = Maps.uniqueIndex(context.absentKeys(), key -> intern(key.negate()));
    assertThat(result).isEmpty();
    assertThat(cache).hasSize(context.initialSize() + expected.size());
    assertThat(cache.asMap()).containsAtLeastEntriesIn(expected);
    assertThat(context).stats().hits(0).misses(context.absent().size()).success(1).failures(0);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(loader = { Loader.NEGATIVE, Loader.BULK_NEGATIVE },
      population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_duplicates(LoadingCache<Int, Int> cache, CacheContext context) {
    var absentKeys = ImmutableSet.copyOf(Iterables.limit(context.absentKeys(),
        Ints.saturatedCast(context.maximum().max() - context.initialSize())));
    var keys = Iterables.concat(absentKeys, absentKeys,
        context.original().keySet(), context.original().keySet());
    var result = cache.getAll(keys);
    assertThat(result).containsExactlyKeys(keys);

    int loads = context.loader().isBulk() ? 1 : absentKeys.size();
    assertThat(context).stats().hits(context.initialSize())
        .misses(absentKeys.size()).success(loads).failures(0);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(loader = { Loader.NEGATIVE, Loader.BULK_NEGATIVE },
      population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_present_ordered_absent(LoadingCache<Int, Int> cache, CacheContext context) {
    var keys = new ArrayList<>(context.absentKeys());
    Collections.shuffle(keys);

    assertThat(cache.getAll(keys).keySet()).containsExactlyElementsIn(keys).inOrder();
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(loader = { Loader.NEGATIVE, Loader.BULK_NEGATIVE },
      population = { Population.SINGLETON, Population.PARTIAL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_present_ordered_partial(LoadingCache<Int, Int> cache, CacheContext context) {
    var keys = new ArrayList<>(context.original().keySet());
    keys.addAll(context.absentKeys());
    Collections.shuffle(keys);

    assertThat(cache.getAll(keys).keySet()).containsExactlyElementsIn(keys).inOrder();
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(loader = { Loader.NEGATIVE, Loader.BULK_NEGATIVE },
      population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_present_ordered_present(LoadingCache<Int, Int> cache, CacheContext context) {
    var keys = new ArrayList<>(context.original().keySet());
    Collections.shuffle(keys);

    assertThat(cache.getAll(keys).keySet()).containsExactlyElementsIn(keys).inOrder();
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(loader = Loader.BULK_EXCEEDS_NEGATIVE,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_present_ordered_exceeds(LoadingCache<Int, Int> cache, CacheContext context) {
    var keys = new ArrayList<>(context.original().keySet());
    keys.addAll(context.absentKeys());
    Collections.shuffle(keys);

    assertThat(cache.getAll(keys)).containsExactlyKeys(keys).inOrder();
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getAll_lazyResult_evaluatesEachValueOnce(CacheContext context) {
    var transforms = new AtomicInteger();
    var loader = new CacheLoader<Int, Int>() {
      @Override public Int load(Int key) {
        throw new IllegalStateException();
      }
      @Override public Map<? extends Int, Int> loadAll(Set<? extends Int> keys) {
        // A lazy view re-applies the transform on every value access; the bulk load must
        // evaluate each value once, not again when building the result
        return Maps.transformValues(Maps.toMap(keys, key -> intern(key.negate())), value -> {
          transforms.incrementAndGet();
          return value;
        });
      }
    };
    var cache = context.build(loader);
    var keys = context.absentKeys();
    var result = cache.getAll(keys);

    assertThat(result).hasSize(keys.size());
    assertThat(transforms.get()).isEqualTo(keys.size());
  }

  @CheckNoEvictions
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
    LoadingCache<Object, Int> cache = context.build(key -> nullValue());

    var keys = intern(new ArrayList<Key>());
    for (int i = 0; i < Math.toIntExact(Population.FULL.size()); i++) {
      keys.add(new Key());
    }
    Key key = requireNonNull(Iterables.getLast(keys));
    Int value = context.absentValue();
    cache.put(key, value);

    var result = cache.getAll(keys);
    assertThat(result).containsExactly(key, value);
    assertThat(result.values()).doesNotContain(null);
  }

  /* --------------- refresh --------------- */

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void refresh_null(LoadingCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.refresh(nullKey()));
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, loader = Loader.ASYNC_INCOMPLETE)
  void refresh_dedupe(LoadingCache<Int, Int> cache, CacheContext context) {
    var key = context.original().isEmpty() ? context.absentKey() : context.firstKey();
    var future1 = cache.refresh(key);
    var future2 = cache.refresh(key);
    assertThat(future1).isSameInstanceAs(future2);
    assertThat(cache.policy().refreshes()).containsKey(key);

    future1.complete(context.absentValue());
    assertThat(cache).containsEntry(key, context.absentValue());
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, loader = Loader.ASYNC_INCOMPLETE)
  void refresh_completed_clearsToken(LoadingCache<Int, Int> cache, CacheContext context) {
    var key = context.original().isEmpty() ? context.absentKey() : context.firstKey();
    var future = cache.refresh(key);
    assertThat(cache.policy().refreshes()).containsKey(key);

    // A clean completion (no racing mutation) applies the reload and clears its token, rather than
    // removing the token up front; the completion holds it across the value swap so a concurrent
    // refreshAfterWrite read cannot stampede, then the compute machinery discards it.
    future.complete(context.absentValue());

    assertThat(cache).containsEntry(key, context.absentValue());
    assertThat(cache.policy().refreshes()).doesNotContainKey(key);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO, loader = Loader.ASYNC_INCOMPLETE)
  void refresh_absentCreate_weigherThrows_clearsToken(
      LoadingCache<Int, Int> cache, CacheContext context) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    var key = context.absentKey();
    var future = cache.refresh(key);
    assertThat(cache.policy().refreshes()).containsKey(key);

    // The completion creates the absent entry, but the weigher throws while weighing it; the
    // failure is swallowed yet the refresh token must not be orphaned in refreshes() (#1970).
    future.complete(context.absentValue());

    assertThat(cache).doesNotContainKey(key);
    assertThat(cache.policy().refreshes()).doesNotContainKey(key);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.FULL,
      removalListener = Listener.CONSUMING, loader = Loader.ASYNC_INCOMPLETE)
  void refresh_replaced_sameValue(LoadingCache<Int, Int> cache, CacheContext context) {
    // An explicit refresh that resolves to the SAME value instance as a racing put must not fire a
    // second REPLACED notification: the discard is a value no-op, only the put itself is observable
    var future = cache.refresh(context.firstKey());
    cache.put(context.firstKey(), context.absentValue());
    future.complete(context.absentValue());

    assertThat(cache).containsEntry(context.firstKey(), context.absentValue());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(context.firstKey(), requireNonNull(context.original().get(context.firstKey())))
        .exclusively();
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, loader = Loader.NULL,
      population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void refresh_remove(LoadingCache<Int, Int> cache, CacheContext context) {
    var future = cache.refresh(context.firstKey());
    assertThat(future).succeedsWithNull();
    assertThat(cache).hasSize(context.initialSize() - 1);
    assertThat(cache).doesNotContainKey(context.firstKey());
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.firstKey(), context.original().get(context.firstKey()))
        .exclusively();
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine,
      loader = Loader.NULL, population = Population.EMPTY)
  void refresh_ignored(LoadingCache<Int, Int> cache, CacheContext context) {
    var future = cache.refresh(context.absentKey());
    assertThat(future).succeedsWithNull();
    assertThat(cache).isEmpty();
    assertThat(context).removalNotifications().isEmpty();
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      loader = Loader.EXCEPTIONAL, removalListener = { Listener.DISABLED, Listener.REJECTING })
  void refresh_failure(LoadingCache<Int, Int> cache, CacheContext context) {
    // Shouldn't leak exception to caller nor retain the future; should retain the stale entry
    var future1 = cache.refresh(context.absentKey());
    var future2 = cache.refresh(context.firstKey());
    var future3 = cache.refresh(context.lastKey());
    assertThat(future2).isNotSameInstanceAs(future3);
    assertThat(future1).hasCompletedExceptionally();
    assertThat(future2).hasCompletedExceptionally();
    assertThat(future3).hasCompletedExceptionally();
    assertThat(cache).hasSize(context.initialSize());
    assertThat(context).stats().success(0).failures(3);
  }

  @ParameterizedTest
  @CheckNoEvictions @CheckNoStats
  @CacheSpec(implementation = Implementation.Caffeine, loader = Loader.REFRESH_EXCEPTIONAL)
  void refresh_throwsException(LoadingCache<Int, Int> cache, CacheContext context) {
    assertThrows(IllegalStateException.class, () -> cache.refresh(context.absentKey()));
  }

  @CheckNoEvictions @CheckNoStats
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, loader = Loader.REFRESH_CHECKED_EXCEPTIONAL)
  void refresh_throwsCheckedException(LoadingCache<Int, Int> cache, CacheContext context) {
    var e = assertThrows(CompletionException.class, () -> cache.refresh(context.absentKey()));
    assertThat(e).hasCauseThat().isInstanceOf(ExecutionException.class);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(loader = Loader.REFRESH_INTERRUPTED)
  void refresh_interrupted(LoadingCache<Int, Int> cache, CacheContext context) {
    var e = assertThrows(CompletionException.class, () -> cache.refresh(context.absentKey()));
    assertThat(Thread.interrupted()).isTrue();
    assertThat(e).hasCauseThat().isInstanceOf(InterruptedException.class);

    int failures = context.isGuava() ? 1 : 0;
    assertThat(context).stats().hits(0).misses(0).success(0).failures(failures);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, loader = Loader.ASYNC_INCOMPLETE,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void refresh_cancel(LoadingCache<Int, Int> cache, CacheContext context) {
    var key = context.original().isEmpty() ? context.absentKey() : context.firstKey();
    var future1 = cache.refresh(key);
    assertThat(future1).isNotDone();
    future1.cancel(true);

    var future2 = cache.refresh(key);
    assertThat(future1).isNotSameInstanceAs(future2);

    future2.cancel(false);
    assertThat(cache).containsExactlyEntriesIn(context.original());
    assertThat(logEvents()).isEmpty();
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, loader = Loader.ASYNC_INCOMPLETE,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void refresh_timeout(LoadingCache<Int, Int> cache, CacheContext context) {
    var key = context.original().isEmpty() ? context.absentKey() : context.firstKey();
    var future1 = cache.refresh(key);
    assertThat(future1).isNotDone();

    // The refresh's handler runs on the thread that completes the future, so the futures time out
    // on this thread, whose log events the checks read
    future1.completeExceptionally(new TimeoutException());
    await().until(() -> cache.policy().refreshes().isEmpty());

    var future2 = cache.refresh(key);
    assertThat(future1).isNotSameInstanceAs(future2);

    future2.completeExceptionally(new TimeoutException());
    await().until(() -> cache.policy().refreshes().isEmpty());
    await().untilAsserted(() -> assertThat(cache).containsExactlyEntriesIn(context.original()));
    assertThat(logEvents()).isEmpty();
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(loader = Loader.NULL)
  void refresh_absent_null(LoadingCache<Int, Int> cache, CacheContext context) {
    var future = cache.refresh(context.absentKey());
    assertThat(future).succeedsWithNull();
    assertThat(cache).hasSize(context.initialSize());
    assertThat(cache.policy().refreshes()).isEmpty();
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(population = Population.SINGLETON, maximumSize = Maximum.UNREACHABLE,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void refresh_absent(LoadingCache<Int, Int> cache, CacheContext context) {
    Int key = context.absentKey();
    var future = cache.refresh(key);
    assertThat(future).succeedsWith(key.negate());
    assertThat(cache).hasSize(1 + context.initialSize());
    assertThat(cache).containsEntry(context.absentKey(), key.negate());
    assertThat(context).stats().hits(0).misses(0).success(1).failures(0);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, loader = Loader.NULL,
      population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void refresh_present_null(LoadingCache<Int, Int> cache, CacheContext context) {
    var removed = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      var future = cache.refresh(key);
      assertThat(future).succeedsWithNull();
      removed.put(key, requireNonNull(context.original().get(key)));
    }
    int count = context.firstMiddleLastKeys().size();
    assertThat(context).stats().hits(0).misses(0).success(0).failures(count);

    for (Int key : context.firstMiddleLastKeys()) {
      assertThat(cache).doesNotContainKey(key);
    }
    assertThat(cache).hasSize(context.initialSize() - count);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(removed).exclusively();
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void refresh_present_sameValue(LoadingCache<Int, Int> cache, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      var future = cache.refresh(key);
      assertThat(future).succeedsWith(context.original().get(key));
      replaced.put(key, requireNonNull(context.original().get(key)));
    }
    int count = context.firstMiddleLastKeys().size();
    assertThat(context).stats().hits(0).misses(0).success(count).failures(0);

    for (Int key : context.firstMiddleLastKeys()) {
      assertThat(cache).containsEntry(key, context.original().get(key));
    }
    assertThat(cache).hasSize(context.initialSize());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, loader = Loader.IDENTITY)
  void refresh_present_sameInstance(LoadingCache<Int, Int> cache, CacheContext context) {
    cache.put(context.absentKey(), context.absentKey());
    var future = cache.refresh(context.absentKey());

    assertThat(cache).hasSize(1);
    assertThat(future).succeedsWith(context.absentKey());
    assertThat(context).stats().hits(0).misses(0).success(1).failures(0);
    assertThat(cache).containsEntry(context.absentKey(), context.absentKey());

    if (context.isGuava()) {
      assertThat(context).removalNotifications().withCause(REPLACED)
          .contains(context.absentKey(), context.absentKey())
          .exclusively();
    } else {
      assertThat(context).removalNotifications().isEmpty();
    }
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(loader = Loader.IDENTITY,
      population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void refresh_present_differentValue(LoadingCache<Int, Int> cache, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      var future = cache.refresh(key);
      assertThat(future).succeedsWith(key);
      assertThat(cache).containsEntry(key, key);
      replaced.put(key, requireNonNull(context.original().get(key)));
    }
    int count = context.firstMiddleLastKeys().size();
    assertThat(cache).hasSize(context.initialSize());
    assertThat(context).stats().hits(0).misses(0).success(count).failures(0);
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      executor = CacheExecutor.THREADED, removalListener = Listener.CONSUMING)
  void refresh_conflict(CacheContext context) {
    var refresh = new AtomicBoolean();
    Int key = context.absentKey();
    Int original = Int.valueOf(1);
    Int updated = Int.valueOf(2);
    Int refreshed = Int.valueOf(3);
    LoadingCache<Int, Int> cache = context.build(k -> {
      await().untilTrue(refresh);
      return refreshed;
    });

    cache.put(key, original);
    var future = cache.refresh(key);
    assertThat(cache.asMap().put(key, updated)).isEqualTo(original);

    refresh.set(true);
    if (context.isGuava()) {
      future.join();
    } else {
      assertThat(future).succeedsWith(refreshed);
    }
    await().untilAsserted(() -> assertThat(context).removalNotifications().hasSize(2));

    assertThat(cache).containsEntry(key, updated);
    assertThat(context).stats().success(1).failures(0);
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(Map.entry(key, original), Map.entry(key, refreshed))
        .exclusively();
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      executor = CacheExecutor.THREADED, removalListener = Listener.CONSUMING)
  void refresh_put(CacheContext context) {
    var started = new AtomicBoolean();
    var refresh = new AtomicBoolean();
    Int key = context.absentKey();
    Int original = Int.valueOf(1);
    Int refreshed = Int.valueOf(2);
    Int updated = Int.valueOf(3);
    LoadingCache<Int, Int> cache = context.build(k -> {
      started.set(true);
      await().untilTrue(refresh);
      return refreshed;
    });

    cache.put(key, original);
    assertThat(started.get()).isFalse();

    var future = cache.refresh(key);
    await().untilTrue(started);
    cache.put(key, updated);
    refresh.set(true);

    if (context.isGuava()) {
      future.join();
    } else {
      assertThat(future).succeedsWith(refreshed);
    }

    await().untilAsserted(() ->
        assertThat(context).removalNotifications().withCause(REPLACED).contains(key, refreshed));

    assertThat(context).stats().success(1).failures(0);
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(Map.entry(key, original), Map.entry(key, refreshed))
        .exclusively();
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      executor = CacheExecutor.THREADED, removalListener = Listener.CONSUMING)
  void refresh_invalidate(CacheContext context) {
    var started = new AtomicBoolean();
    var done = new AtomicBoolean();
    Int key = context.absentKey();
    Int original = Int.valueOf(1);
    Int refreshed = Int.valueOf(2);
    LoadingCache<Int, Int> cache = context.build(k -> {
      started.set(true);
      await().untilTrue(done);
      return refreshed;
    });

    cache.put(key, original);
    var future = cache.refresh(key);
    await().untilTrue(started);

    cache.invalidate(key);
    done.set(true);

    if (context.isGuava()) {
      future.join();
    } else {
      assertThat(future).succeedsWith(refreshed);
    }

    if (context.isGuava()) {
      await().untilAsserted(() -> assertThat(cache).containsEntry(key, refreshed));
      assertThat(context).removalNotifications().withCause(EXPLICIT)
          .contains(key, original).exclusively();
    } else {
      // linearizable
      await().untilAsserted(() -> assertThat(cache).doesNotContainKey(key));
      assertThat(context).removalNotifications().withCause(EXPLICIT)
          .contains(Map.entry(key, original), Map.entry(key, refreshed))
          .exclusively();
    }
    assertThat(context).stats().success(1).failures(0);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY,
      compute = Compute.SYNC, executor = CacheExecutor.THREADED)
  void refresh_absent_writtenWhileRegistering(CacheContext context) throws InterruptedException {
    // The executor's task reads the source before the loader returns its future, and the writes
    // that follow must still discard the load
    Int key = context.absentKey();
    var writer = new AtomicReference<Thread>();
    var cache = new AtomicReference<LoadingCache<Int, Int>>();
    cache.set(context.build(new CacheLoader<Int, Int>() {
      @Override public Int load(Int k) {
        throw new IllegalStateException();
      }
      @Override public CompletableFuture<Int> asyncLoad(Int k, Executor executor) {
        var future = CompletableFuture.supplyAsync(context::absentValue, executor);
        future.join();
        var thread = new Thread(() -> {
          cache.get().put(k, context.absentValue());
          cache.get().invalidate(k);
        });
        writer.set(thread);
        thread.start();
        await().until(() -> (thread.getState() == TERMINATED) || (thread.getState() == BLOCKED));
        return future;
      }
    }));

    assertThat(cache.get().refresh(key)).succeedsWith(context.absentValue());
    requireNonNull(writer.get()).join();
    assertThat(cache.get()).doesNotContainKey(key);
    assertThat(cache.get().policy().refreshes()).isEmpty();
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY,
      compute = Compute.SYNC, executor = CacheExecutor.THREADED)
  void refresh_present_writtenWhileRegistering(CacheContext context) throws InterruptedException {
    // The writes that follow the executor's read end on the value that it reloads, which the
    // identity check alone cannot tell from no write
    Int key = context.absentKey();
    Int original = context.absentValue();
    Int replacement = CacheContext.intern(original.negate());
    Int refreshed = CacheContext.intern(original.add(1));
    var writer = new AtomicReference<Thread>();
    var cache = new AtomicReference<LoadingCache<Int, Int>>();
    cache.set(context.build(new CacheLoader<Int, Int>() {
      @Override public Int load(Int k) {
        throw new IllegalStateException();
      }
      @Override public CompletableFuture<Int> asyncReload(Int k, Int oldValue, Executor executor) {
        var future = CompletableFuture.supplyAsync(() -> refreshed, executor);
        future.join();
        var thread = new Thread(() -> {
          cache.get().put(k, replacement);
          cache.get().put(k, original);
        });
        writer.set(thread);
        thread.start();
        await().until(() -> (thread.getState() == TERMINATED) || (thread.getState() == BLOCKED));
        return future;
      }
    }));

    cache.get().put(key, original);
    assertThat(cache.get().refresh(key)).succeedsWith(refreshed);
    requireNonNull(writer.get()).join();
    assertThat(cache.get().getIfPresent(key)).isSameInstanceAs(original);
    assertThat(cache.get().policy().refreshes()).isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY,
      compute = Compute.SYNC)
  void refresh_absent_coalescesWhileRegistering(CacheContext context) {
    // A refresh that arrives while another's loader is starting waits for and returns its future
    Int key = context.absentKey();
    var loads = new AtomicInteger();
    var coalesced = new AtomicReference<@Nullable CompletableFuture<Int>>();
    var cache = new AtomicReference<LoadingCache<Int, Int>>();
    cache.set(context.build(new CacheLoader<Int, Int>() {
      @Override public Int load(Int k) {
        throw new IllegalStateException();
      }
      @Override public CompletableFuture<Int> asyncLoad(Int k, Executor executor) {
        if (loads.incrementAndGet() == 1) {
          var thread = new Thread(() -> coalesced.set(cache.get().refresh(k)));
          thread.start();
          await().until(() -> isJoining(thread));
        }
        return new CompletableFuture<>();
      }
    }));

    var future = cache.get().refresh(key);
    await().untilAsserted(() -> assertThat(coalesced.get()).isSameInstanceAs(future));
    assertThat(loads.get()).isEqualTo(1);
    future.complete(context.absentValue());

    // Only the registering refresh completes the load, so it is recorded once
    assertThat(context).stats().success(1).failures(0);
  }

  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY,
      compute = Compute.SYNC)
  void refresh_absent_coalescesFailedRegistration(CacheContext context) {
    // A refresh that waits for another's loader receives the loader's failure
    Int key = context.absentKey();
    var error = new IllegalStateException();
    var waiter = new AtomicReference<Thread>();
    var coalesced = new AtomicReference<@Nullable CompletableFuture<Int>>();
    var cache = new AtomicReference<LoadingCache<Int, Int>>();
    cache.set(context.build(new CacheLoader<Int, Int>() {
      @Override public Int load(Int k) {
        throw new UnsupportedOperationException();
      }
      @Override public CompletableFuture<Int> asyncLoad(Int k, Executor executor) {
        var thread = new Thread(() -> coalesced.set(cache.get().refresh(k)));
        waiter.set(thread);
        thread.start();
        await().until(() -> isJoining(thread));
        throw error;
      }
    }));

    var thrown = assertThrows(IllegalStateException.class, () -> cache.get().refresh(key));
    assertThat(thrown).isSameInstanceAs(error);
    await().until(() -> requireNonNull(waiter.get()).getState() == TERMINATED);
    assertThat(coalesced.get())
        .failsWith(CompletionException.class).hasCauseThat().isSameInstanceAs(error);
  }

  @Timeout(value = 5, threadMode = SEPARATE_THREAD)
  @ParameterizedTest
  @CheckNoEvictions @CheckNoStats
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY,
      compute = Compute.SYNC)
  void refresh_recursive(CacheContext context) {
    var cache = new AtomicReference<LoadingCache<Int, Int>>();
    cache.set(context.build(new CacheLoader<Int, Int>() {
      @Override public Int load(Int key) {
        throw new UnsupportedOperationException();
      }
      @Override public CompletableFuture<Int> asyncLoad(Int key, Executor executor) {
        return cache.get().refresh(key);
      }
    }));
    assertThrows(IllegalStateException.class, () -> cache.get().refresh(context.absentKey()));
    assertThat(cache.get().policy().refreshes()).isExhaustivelyEmpty();
  }

  @Timeout(value = 5, threadMode = SEPARATE_THREAD)
  @ParameterizedTest
  @CheckNoStats
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY,
      compute = Compute.SYNC, mustExpireWithAnyOf = {AFTER_ACCESS, AFTER_WRITE, VARIABLE},
      expiry = {CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS},
      expiryTime = Expire.ONE_MINUTE, expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE})
  void refresh_recursive_expired(CacheContext context) {
    var cache = new AtomicReference<LoadingCache<Int, Int>>();
    cache.set(context.build(new CacheLoader<Int, Int>() {
      @Override public Int load(Int key) {
        throw new UnsupportedOperationException();
      }
      @Override public CompletableFuture<Int> asyncLoad(Int key, Executor executor) {
        return cache.get().refresh(key);
      }
    }));
    cache.get().put(context.absentKey(), context.absentValue());
    context.ticker().advance(Duration.ofMinutes(10));

    assertThrows(IllegalStateException.class, () -> cache.get().refresh(context.absentKey()));
    assertThat(cache.get().policy().refreshes()).isExhaustivelyEmpty();
  }

  @Test
  void refresh_completedReload_coalesces() throws InterruptedException {
    // A reload that completed before its commit ran is returned rather than replaced, so a
    // replacement whose loader throws cannot discard it. The completing thread's first ticker
    // read is the commit's, before it checks ownership, so the ticker holds the commit open.
    var reload = new CompletableFuture<Integer>();
    var completer = new AtomicReference<@Nullable Thread>();
    var inCompletion = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var reloads = new AtomicInteger();
    LoadingCache<Integer, Integer> cache = Caffeine.newBuilder()
        .executor(Runnable::run)
        .expireAfterWrite(Duration.ofHours(1))
        .ticker(() -> {
          if (Thread.currentThread() == completer.get()) {
            inCompletion.countDown();
            awaitUninterruptibly(release);
          }
          return 0L;
        })
        .build(new CacheLoader<>() {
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
    cache.put(1, 0);
    var refresh = cache.refresh(1);

    var thread = new Thread(() -> reload.complete(100));
    completer.set(thread);
    thread.start();
    assertThat(inCompletion.await(5, TimeUnit.SECONDS)).isTrue();
    try {
      assertThat(cache.refresh(1)).isSameInstanceAs(refresh);
    } finally {
      release.countDown();
    }
    thread.join();
    assertThat(cache.getIfPresent(1)).isEqualTo(100);
    assertThat(reloads.get()).isEqualTo(1);
    assertThat(cache.policy().refreshes()).isEmpty();
    assertThat(cache).isValid();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, executor = CacheExecutor.THREADED,
      mustExpireWithAnyOf = {AFTER_ACCESS, AFTER_WRITE, VARIABLE},
      expiry = {CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS},
      expiryTime = Expire.ONE_MINUTE, expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, removalListener = Listener.CONSUMING)
  void refresh_expired(CacheContext context) {
    var started = new AtomicBoolean();
    var done = new AtomicBoolean();
    Int key = context.absentKey();
    Int original = Int.valueOf(1);
    Int refreshed = Int.valueOf(2);
    LoadingCache<Int, Int> cache = context.build(k -> {
      started.set(true);
      await().untilTrue(done);
      return refreshed;
    });

    cache.put(key, original);
    var future = cache.refresh(key);

    await().untilTrue(started);
    context.ticker().advance(Duration.ofMinutes(10));
    assertThat(cache).doesNotContainKey(key);

    done.set(true);
    if (context.isGuava()) {
      future.join();
    } else {
      assertThat(future).succeedsWith(refreshed);
    }

    if (context.isGuava()) {
      await().untilAsserted(() -> assertThat(cache).containsEntry(key, refreshed));
      assertThat(context).removalNotifications().withCause(EXPIRED)
          .contains(key, original).exclusively();
    } else {
      // linearizable
      await().untilAsserted(() -> assertThat(cache).doesNotContainKey(key));
      assertThat(context).removalNotifications().withCause(EXPIRED).contains(key, original);
      assertThat(context).removalNotifications().withCause(EXPLICIT).contains(key, refreshed);
      assertThat(context).removalNotifications().hasSize(2);
    }
    assertThat(context).stats().success(1).failures(0);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, loader = Loader.ASYNC_INCOMPLETE,
      mustExpireWithAnyOf = {AFTER_ACCESS, AFTER_WRITE, VARIABLE},
      expiry = {CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS},
      expiryTime = Expire.ONE_MINUTE, expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, removalListener = Listener.CONSUMING)
  void refresh_expired_inFlight(
      LoadingCache<Int, @Nullable Int> cache, CacheContext context) {
    var future1 = cache.refresh(context.firstKey());
    context.ticker().advance(Duration.ofMinutes(10));
    var future2 = cache.refresh(context.firstKey());

    future1.complete(null);
    future2.complete(null);
    assertThat(future2).isNotSameInstanceAs(future1);
  }

  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine,
      population = Population.FULL, loader = Loader.ASYNC_INCOMPLETE,
      mustExpireWithAnyOf = {AFTER_ACCESS, AFTER_WRITE, VARIABLE},
      expiry = {CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS},
      expiryTime = Expire.ONE_MINUTE, expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, removalListener = Listener.CONSUMING)
  void refresh_expired_coalesces(LoadingCache<Int, @Nullable Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofMinutes(10));
    var future1 = cache.refresh(context.firstKey());
    var future2 = cache.refresh(context.firstKey());

    future1.complete(null);
    future2.complete(null);
    assertThat(future2).isSameInstanceAs(future1);
  }

  @Timeout(value = 5, threadMode = SEPARATE_THREAD)
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine,
      population = Population.FULL, loader = Loader.ASYNC_INCOMPLETE,
      executor = CacheExecutor.DIRECT, mustExpireWithAnyOf = {AFTER_ACCESS, AFTER_WRITE, VARIABLE},
      expiry = {CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS},
      expiryTime = Expire.ONE_MINUTE, expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE},
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE}, removalListener = Listener.MOCKITO)
  void refresh_expired_listenerCoalesces(
      LoadingCache<Int, @Nullable Int> cache, CacheContext context) {
    // A same-thread removal listener that refreshes the reaped key joins the refresh that reaped it
    var reentrant = new AtomicReference<@Nullable CompletableFuture<@Nullable Int>>();
    doAnswer(invocation -> {
      reentrant.set(cache.refresh(context.firstKey()));
      return null;
    }).when(context.removalListener()).onRemoval(eq(context.firstKey()), any(), eq(EXPIRED));

    context.ticker().advance(Duration.ofMinutes(10));
    var future = cache.refresh(context.firstKey());
    assertThat(reentrant.get()).isSameInstanceAs(future);
    future.complete(null);
  }

  @Test
  void refresh_expired_coalescesWhileLoading() throws InterruptedException {
    // A refresh of an unreaped dead entry joins one whose loader is still running, rather than
    // replacing that registration with a load of its own
    var nanos = new AtomicLong();
    var inLoad = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var loads = new AtomicInteger();
    LoadingCache<Integer, Integer> cache = Caffeine.newBuilder()
        .expireAfterWrite(Duration.ofMinutes(1))
        .executor(Runnable::run)
        .ticker(nanos::get)
        .build(new CacheLoader<>() {
          @Override public Integer load(Integer key) {
            throw new UnsupportedOperationException();
          }
          @Override public CompletableFuture<Integer> asyncLoad(Integer key, Executor executor)
              throws InterruptedException {
            loads.incrementAndGet();
            inLoad.countDown();
            release.await();
            return CompletableFuture.completedFuture(-key);
          }
        });
    cache.put(1, 1);
    nanos.addAndGet(Duration.ofMinutes(2).toNanos());

    var loading = new AtomicReference<@Nullable CompletableFuture<Integer>>();
    var loader = new Thread(() -> loading.set(cache.refresh(1)));
    loader.start();
    assertThat(inLoad.await(5, TimeUnit.SECONDS)).isTrue();

    var joined = new AtomicReference<@Nullable CompletableFuture<Integer>>();
    var joiner = new Thread(() -> joined.set(cache.refresh(1)));
    joiner.start();
    try {
      await().until(() -> isJoining(joiner) || (loads.get() > 1));
    } finally {
      release.countDown();
    }
    loader.join();
    joiner.join();
    assertThat(loads.get()).isEqualTo(1);
    assertThat(joined.get()).isSameInstanceAs(loading.get());
    assertThat(cache.getIfPresent(1)).isEqualTo(-1);
    assertThat(cache).isValid();
  }

  @Test
  void refresh_expired_coalescesWhileReaping() throws InterruptedException {
    // A refresh of a dead entry joins one that is waiting to reap it behind a lookup loading the
    // entry in place, and the lookup's write then supersedes that refresh
    var nanos = new AtomicLong();
    var inLoad = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var loads = new AtomicInteger();
    LoadingCache<Integer, Integer> cache = Caffeine.newBuilder()
        .expireAfterWrite(Duration.ofMinutes(1))
        .executor(Runnable::run)
        .ticker(nanos::get)
        .build(new CacheLoader<>() {
          @Override public Integer load(Integer key) throws InterruptedException {
            inLoad.countDown();
            release.await();
            return -key;
          }
          @Override public CompletableFuture<Integer> asyncLoad(Integer key, Executor executor) {
            loads.incrementAndGet();
            return new CompletableFuture<>();
          }
        });
    cache.put(1, 1);
    nanos.addAndGet(Duration.ofMinutes(2).toNanos());

    var read = new AtomicReference<@Nullable Integer>();
    var reader = new Thread(() -> read.set(cache.get(1)));
    reader.start();
    assertThat(inLoad.await(5, TimeUnit.SECONDS)).isTrue();

    var reaping = new AtomicReference<@Nullable CompletableFuture<Integer>>();
    var reaper = new Thread(() -> reaping.set(cache.refresh(1)));
    reaper.start();
    await().until(() -> (loads.get() == 1) && (reaper.getState() == BLOCKED));

    var joined = new AtomicReference<@Nullable CompletableFuture<Integer>>();
    var joiner = new Thread(() -> joined.set(cache.refresh(1)));
    joiner.start();
    try {
      await().until(() -> (joined.get() != null) || (loads.get() > 1));
    } finally {
      release.countDown();
    }
    reader.join();
    reaper.join();
    joiner.join();
    assertThat(read.get()).isEqualTo(-1);
    assertThat(loads.get()).isEqualTo(1);
    assertThat(joined.get()).isSameInstanceAs(reaping.get());

    requireNonNull(reaping.get()).complete(100);
    assertThat(cache.getIfPresent(1)).isEqualTo(-1);
    assertThat(cache.policy().refreshes()).isEmpty();
    assertThat(cache).isValid();
  }

  @Test
  void refresh_expiredDuringReload_joinsReload() throws InterruptedException {
    // A refresh that arrives after the entry expired during another's reload joins that reload,
    // which the commit discards as it would had the entry expired after the join
    var nanos = new AtomicLong();
    var inReload = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var reloads = new AtomicInteger();
    var loads = new AtomicInteger();
    LoadingCache<Integer, Integer> cache = Caffeine.newBuilder()
        .expireAfterWrite(Duration.ofMinutes(1))
        .executor(Runnable::run)
        .ticker(nanos::get)
        .build(new CacheLoader<>() {
          @Override public Integer load(Integer key) {
            throw new UnsupportedOperationException();
          }
          @Override public CompletableFuture<Integer> asyncLoad(Integer key, Executor executor) {
            loads.incrementAndGet();
            return CompletableFuture.completedFuture(-key);
          }
          @Override public CompletableFuture<Integer> asyncReload(
              Integer key, Integer oldValue, Executor executor) throws InterruptedException {
            reloads.incrementAndGet();
            inReload.countDown();
            release.await();
            return CompletableFuture.completedFuture(100);
          }
        });
    cache.put(1, 1);

    var reloading = new AtomicReference<@Nullable CompletableFuture<Integer>>();
    var reloader = new Thread(() -> reloading.set(cache.refresh(1)));
    reloader.start();
    assertThat(inReload.await(5, TimeUnit.SECONDS)).isTrue();
    nanos.addAndGet(Duration.ofMinutes(2).toNanos());

    var joined = new AtomicReference<@Nullable CompletableFuture<Integer>>();
    var joiner = new Thread(() -> joined.set(cache.refresh(1)));
    joiner.start();
    try {
      await().until(() -> isJoining(joiner) || (loads.get() > 0));
    } finally {
      release.countDown();
    }
    reloader.join();
    joiner.join();
    assertThat(joined.get()).isSameInstanceAs(reloading.get());
    assertThat(reloads.get()).isEqualTo(1);
    assertThat(loads.get()).isEqualTo(0);
    assertThat(cache.getIfPresent(1)).isNull();
    assertThat(cache).isValid();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, executor = CacheExecutor.THREADED,
      maximumSize = Maximum.ONE, weigher = CacheWeigher.DISABLED,
      removalListener = Listener.CONSUMING)
  void refresh_evicted(CacheContext context) {
    var started = new AtomicBoolean();
    var done = new AtomicBoolean();
    Int key1 = context.absentKey();
    Int key2 = key1.add(1);
    Int original = Int.valueOf(1);
    Int refreshed = Int.valueOf(2);
    LoadingCache<Int, Int> cache = context.build(k -> {
      started.set(true);
      await().forever().untilTrue(done);
      return refreshed;
    });

    cache.put(key1, original);
    var future = cache.refresh(key1);

    await().untilTrue(started);
    cache.put(key2, original);
    cache.cleanUp();
    assertThat(cache).doesNotContainKey(key1);

    done.set(true);
    if (context.isGuava()) {
      future.join();
    } else {
      assertThat(future).succeedsWith(refreshed);
    }

    if (context.isGuava()) {
      await().untilAsserted(() -> assertThat(cache).containsEntry(key1, refreshed));
      await().untilAsserted(() -> assertThat(cache).doesNotContainKey(key2));
      assertThat(context).removalNotifications().withCause(SIZE)
          .contains(Map.of(key1, original, key2, original)).exclusively();
    } else {
      // linearizable
      await().untilAsserted(() -> assertThat(cache).doesNotContainKey(key1));
      await().untilAsserted(() -> assertThat(cache).containsEntry(key2, original));
      assertThat(context).removalNotifications().withCause(SIZE).contains(key1, original);
      assertThat(context).removalNotifications().withCause(EXPLICIT).contains(key1, refreshed);
      assertThat(context).removalNotifications().hasSize(2);
    }
    assertThat(context).stats().success(1).failures(0);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY)
  void refresh_cancel_noLog(CacheContext context) {
    var cacheLoader = new CacheLoader<Int, Int>() {
      @Override public Int load(Int key) {
        throw new AssertionError();
      }
      @Override public CompletableFuture<Int> asyncLoad(Int key, Executor executor) {
        var future = new CompletableFuture<Int>();
        future.cancel(false);
        return future;
      }
    };
    LoadingCache<Int, Int> cache = context.isAsync()
        ? context.buildAsync(cacheLoader).synchronous()
        : context.build(cacheLoader);
    cache.refresh(context.absentKey());
    assertThat(logEvents()).isEmpty();
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY)
  void refresh_timeout_noLog(CacheContext context) {
    var cacheLoader = new CacheLoader<Int, Int>() {
      @Override public Int load(Int key) {
        throw new AssertionError();
      }
      @Override public CompletableFuture<Int> asyncLoad(Int key, Executor executor) {
        var future = new CompletableFuture<Int>();
        future.orTimeout(0, TimeUnit.SECONDS);
        await().until(future::isDone);
        return future;
      }
    };
    LoadingCache<Int, Int> cache = context.isAsync()
        ? context.buildAsync(cacheLoader).synchronous()
        : context.build(cacheLoader);
    cache.refresh(context.absentKey());
    assertThat(logEvents()).isEmpty();
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY)
  void refresh_error_log(CacheContext context) {
    var expected = new RuntimeException();
    CacheLoader<Int, Int> cacheLoader = key -> { throw expected; };
    LoadingCache<Int, Int> cache = context.isAsync()
        ? context.buildAsync(cacheLoader).synchronous()
        : context.build(cacheLoader);
    cache.refresh(context.absentKey());
    assertThat(logEvents()
        .withMessage(msg -> msg.equals("Exception thrown during asynchronous load")
            || msg.equals("Exception thrown during refresh"))
        .withUnderlyingCause(expected)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY)
  void refresh_nullFuture_load(CacheContext context) {
    var cache = context.build(new CacheLoader<Int, Int>() {
      @Override public Int load(Int key) {
        throw new IllegalStateException();
      }
      @Override public CompletableFuture<Int> asyncLoad(Int key, Executor executor) {
        return nullFuture();
      }
    });
    assertThrows(NullPointerException.class, () -> cache.refresh(context.absentKey()));
  }

  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY)
  void refresh_nullFuture_reload(CacheContext context) {
    var cache = context.build(new CacheLoader<Int, Int>() {
      @Override public Int load(Int key) {
        throw new IllegalStateException();
      }
      @Override public CompletableFuture<Int> asyncReload(
          Int key, Int oldValue, Executor executor) {
        return nullFuture();
      }
    });
    cache.put(context.absentKey(), context.absentValue());
    assertThrows(NullPointerException.class, () -> cache.refresh(context.absentKey()));
  }

  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY,
      refreshAfterWrite = Expire.ONE_MINUTE)
  void refresh_nullFuture_withdrawsRegistration(CacheContext context) {
    // The failed refresh leaves no registration to suppress the next automatic refresh
    Int key = context.absentKey();
    var reloads = new AtomicInteger();
    var reload = new CompletableFuture<Int>();
    var cache = context.build(new CacheLoader<Int, Int>() {
      @Override public Int load(Int k) {
        throw new IllegalStateException();
      }
      @Override public CompletableFuture<Int> asyncReload(Int k, Int oldValue, Executor executor) {
        return (reloads.incrementAndGet() == 1) ? nullFuture() : reload;
      }
    });
    cache.put(key, context.absentValue());
    assertThrows(NullPointerException.class, () -> cache.refresh(key));

    context.ticker().advance(Duration.ofMinutes(2));
    assertThat(cache.get(key)).isEqualTo(context.absentValue());
    assertThat(reloads.get()).isEqualTo(2);
    reload.complete(context.absentValue());
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY,
      compute = Compute.SYNC, loader = Loader.ASYNC_INCOMPLETE,
      removalListener = Listener.CONSUMING)
  void refresh_discard_failure(
      LoadingCache<Int, @Nullable Int> cache, CacheContext context) {
    var loading = (LocalLoadingCache<Int, Int>) cache;
    cache.put(context.absentKey(), context.absentValue());
    var future = cache.refresh(context.absentKey());
    loading.cache().refreshes().clear();
    future.complete(null);

    assertThat(cache).containsEntry(context.absentKey(), context.absentValue());
    assertThat(context).removalNotifications().isEmpty();
    assertThat(context).stats().failures(1);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.SINGLETON,
      compute = Compute.SYNC, loader = Loader.ASYNC_INCOMPLETE,
      removalListener = { Listener.CONSUMING, Listener.DISABLED })
  void refresh_discard_put(LoadingCache<Int, Int> cache, CacheContext context) {
    var future = cache.refresh(context.firstKey());
    assertThat(cache.policy().refreshes()).containsKey(context.firstKey());
    cache.asMap().put(context.firstKey(), context.absentValue());
    assertThat(cache.policy().refreshes()).isEmpty();
    future.complete(context.firstKey());

    assertThat(cache).containsEntry(context.firstKey(), context.absentValue());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(
            entry(context.firstKey(), requireNonNull(context.original().get(context.firstKey()))),
            entry(context.firstKey(), context.firstKey()))
        .exclusively();
    assertThat(context).stats().success(1);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY,
      compute = Compute.SYNC, loader = Loader.ASYNC_INCOMPLETE,
      removalListener = { Listener.CONSUMING, Listener.DISABLED })
  void refresh_discard_putIfAbsent(LoadingCache<Int, Int> cache, CacheContext context) {
    var future = cache.refresh(context.absentKey());
    assertThat(cache.policy().refreshes()).containsKey(context.absentKey());
    assertThat(cache.asMap().putIfAbsent(context.absentKey(), context.absentValue())).isNull();
    assertThat(cache.policy().refreshes()).isEmpty();
    future.complete(context.absentKey());

    assertThat(cache).containsEntry(context.absentKey(), context.absentValue());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(context.absentKey(), context.absentKey())
        .exclusively();
    assertThat(context).stats().success(1);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.SINGLETON,
      compute = Compute.SYNC, loader = Loader.ASYNC_INCOMPLETE,
      removalListener = { Listener.CONSUMING, Listener.DISABLED })
  void refresh_discard_replace(LoadingCache<Int, Int> cache, CacheContext context) {
    var future = cache.refresh(context.firstKey());
    assertThat(cache.policy().refreshes()).containsKey(context.firstKey());
    cache.asMap().replace(context.firstKey(), context.absentValue());
    assertThat(cache.policy().refreshes()).isEmpty();
    future.complete(context.firstKey());

    assertThat(cache).containsEntry(context.firstKey(), context.absentValue());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(
            entry(context.firstKey(), requireNonNull(context.original().get(context.firstKey()))),
            entry(context.firstKey(), context.firstKey()))
        .exclusively();
    assertThat(context).stats().success(1);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.SINGLETON,
      compute = Compute.SYNC, loader = Loader.ASYNC_INCOMPLETE,
      removalListener = { Listener.CONSUMING, Listener.DISABLED })
  void refresh_discard_replaceConditionally(
      LoadingCache<Int, Int> cache, CacheContext context) {
    var future = cache.refresh(context.firstKey());
    assertThat(cache.policy().refreshes()).containsKey(context.firstKey());
    cache.asMap().replace(context.firstKey(),
        requireNonNull(context.original().get(context.firstKey())), context.absentValue());
    assertThat(cache.policy().refreshes()).isEmpty();
    future.complete(context.firstKey());

    assertThat(cache).containsEntry(context.firstKey(), context.absentValue());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(
            entry(context.firstKey(), requireNonNull(context.original().get(context.firstKey()))),
            entry(context.firstKey(), context.firstKey()))
        .exclusively();
    assertThat(context).stats().success(1);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.SINGLETON,
      compute = Compute.SYNC, loader = Loader.ASYNC_INCOMPLETE,
      removalListener = Listener.CONSUMING)
  void refresh_discard_replaceAll(LoadingCache<Int, Int> cache, CacheContext context) {
    var future = cache.refresh(context.firstKey());
    assertThat(cache.policy().refreshes()).containsKey(context.firstKey());
    cache.asMap().replaceAll((k, v) -> context.absentValue());
    assertThat(cache.policy().refreshes()).isEmpty();
    future.complete(context.firstKey());

    assertThat(cache).containsEntry(context.firstKey(), context.absentValue());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(new ImmutableList.Builder<Map.Entry<Int, Int>>()
            .add(entry(context.firstKey(), context.firstKey()))
            .addAll(context.original().entrySet())
            .build())
        .exclusively();
    assertThat(context).stats().success(1);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.SINGLETON,
      compute = Compute.SYNC, loader = Loader.ASYNC_INCOMPLETE,
      removalListener = { Listener.CONSUMING, Listener.DISABLED })
  void refresh_discard_remove(LoadingCache<Int, Int> cache, CacheContext context) {
    var future = cache.refresh(context.firstKey());
    assertThat(cache.policy().refreshes()).containsKey(context.firstKey());
    cache.asMap().remove(context.firstKey());
    assertThat(cache.policy().refreshes()).isEmpty();
    future.complete(context.firstKey());

    assertThat(cache).doesNotContainKey(context.firstKey());
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(
            entry(context.firstKey(), requireNonNull(context.original().get(context.firstKey()))),
            entry(context.firstKey(), context.firstKey()))
        .exclusively();
    assertThat(context).removalNotifications().hasSize(2);
    assertThat(context).stats().success(1);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.SINGLETON,
      compute = Compute.SYNC, loader = Loader.ASYNC_INCOMPLETE,
      removalListener = { Listener.CONSUMING, Listener.DISABLED })
  void refresh_discard_removeConditionally(
      LoadingCache<Int, Int> cache, CacheContext context) {
    var future = cache.refresh(context.firstKey());
    assertThat(cache.policy().refreshes()).containsKey(context.firstKey());
    cache.asMap().remove(context.firstKey(),
        requireNonNull(context.original().get(context.firstKey())));
    assertThat(cache.policy().refreshes()).isEmpty();
    future.complete(context.firstKey());

    assertThat(cache).doesNotContainKey(context.firstKey());
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(
            entry(context.firstKey(), requireNonNull(context.original().get(context.firstKey()))),
            entry(context.firstKey(), context.firstKey()))
        .exclusively();
    assertThat(context).removalNotifications().hasSize(2);
    assertThat(context).stats().success(1);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.SINGLETON,
      compute = Compute.SYNC, loader = Loader.ASYNC_INCOMPLETE,
      removalListener = { Listener.CONSUMING, Listener.DISABLED })
  void refresh_discard_invalidateAll(LoadingCache<Int, Int> cache, CacheContext context) {
    var future = cache.refresh(context.firstKey());
    assertThat(cache.policy().refreshes()).containsKey(context.firstKey());
    cache.invalidateAll();
    assertThat(cache.policy().refreshes()).isEmpty();
    future.complete(context.firstKey());

    assertThat(cache).doesNotContainKey(context.firstKey());
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(
            entry(context.firstKey(), requireNonNull(context.original().get(context.firstKey()))),
            entry(context.firstKey(), context.firstKey()))
        .exclusively();
    assertThat(context).removalNotifications().hasSize(2);
    assertThat(context).stats().success(1);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY,
      compute = Compute.SYNC, loader = Loader.ASYNC_INCOMPLETE,
      removalListener = { Listener.CONSUMING, Listener.DISABLED })
  void refresh_discard_computeIfAbsent(LoadingCache<Int, Int> cache, CacheContext context) {
    var future = cache.refresh(context.absentKey());
    assertThat(cache.policy().refreshes()).containsKey(context.absentKey());
    assertThat(cache.asMap().computeIfAbsent(context.absentKey(), key -> context.absentValue()))
        .isEqualTo(context.absentValue());
    assertThat(cache.policy().refreshes()).isEmpty();
    future.complete(context.absentKey());

    assertThat(cache).containsEntry(context.absentKey(), context.absentValue());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(context.absentKey(), context.absentKey())
        .exclusively();
    assertThat(context).stats().success(2);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.SINGLETON,
      compute = Compute.SYNC, loader = Loader.ASYNC_INCOMPLETE,
      removalListener = { Listener.CONSUMING, Listener.DISABLED })
  void refresh_discard_computeIfPresent(LoadingCache<Int, Int> cache, CacheContext context) {
    var future = cache.refresh(context.firstKey());
    assertThat(cache.policy().refreshes()).containsKey(context.firstKey());
    cache.asMap().computeIfPresent(context.firstKey(), (k, v) -> context.absentValue());
    assertThat(cache.policy().refreshes()).isEmpty();
    future.complete(context.firstKey());

    assertThat(cache).containsEntry(context.firstKey(), context.absentValue());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(
            entry(context.firstKey(), requireNonNull(context.original().get(context.firstKey()))),
            entry(context.firstKey(), context.firstKey()))
        .exclusively();
    assertThat(context).stats().success(2);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.SINGLETON,
      compute = Compute.SYNC, loader = Loader.ASYNC_INCOMPLETE,
      removalListener = { Listener.CONSUMING, Listener.DISABLED })
  void refresh_discard_compute(LoadingCache<Int, Int> cache, CacheContext context) {
    var future = cache.refresh(context.firstKey());
    assertThat(cache.policy().refreshes()).containsKey(context.firstKey());
    cache.asMap().compute(context.firstKey(), (k, v) -> context.absentValue());
    assertThat(cache.policy().refreshes()).isEmpty();
    future.complete(context.firstKey());

    assertThat(cache).containsEntry(context.firstKey(), context.absentValue());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(
            entry(context.firstKey(), requireNonNull(context.original().get(context.firstKey()))),
            entry(context.firstKey(), context.firstKey()))
        .exclusively();
    assertThat(context).stats().success(2);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.SINGLETON,
      compute = Compute.SYNC, loader = Loader.ASYNC_INCOMPLETE,
      removalListener = { Listener.CONSUMING, Listener.DISABLED })
  void refresh_discard_merge(LoadingCache<Int, Int> cache, CacheContext context) {
    var future = cache.refresh(context.firstKey());
    assertThat(cache.policy().refreshes()).containsKey(context.firstKey());
    cache.asMap().merge(context.firstKey(),
        context.absentValue(), (v1, v2) -> context.absentValue());
    assertThat(cache.policy().refreshes()).isEmpty();
    future.complete(context.firstKey());

    assertThat(cache).containsEntry(context.firstKey(), context.absentValue());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(
            entry(context.firstKey(), requireNonNull(context.original().get(context.firstKey()))),
            entry(context.firstKey(), context.firstKey()))
        .exclusively();
    assertThat(context).stats().success(2);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.SINGLETON,
      compute = Compute.SYNC, loader = Loader.ASYNC_INCOMPLETE, executor = CacheExecutor.DIRECT,
      weigher = CacheWeigher.DISABLED, removalListener = Listener.CONSUMING,
      expiry = CacheExpiry.DISABLED, expireAfterAccess = Expire.DISABLED,
      expireAfterWrite = Expire.DISABLED, refreshAfterWrite = Expire.DISABLED)
  void refresh_discard_compute_null(LoadingCache<Int, Int> cache, CacheContext context) {
    var key = context.firstKey();
    var original = requireNonNull(context.original().get(key));
    var future = cache.refresh(key);
    assertThat(cache.asMap().compute(key, (k, v) -> {
      assertThat(v).isSameInstanceAs(original);
      return null;
    })).isNull();
    assertThat(cache.policy().refreshes()).isEmpty();
    future.complete(key);

    assertThat(cache).doesNotContainKey(key);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(entry(key, original), entry(key, key)).exclusively();
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.SINGLETON,
      compute = Compute.SYNC, loader = Loader.ASYNC_INCOMPLETE, executor = CacheExecutor.DIRECT,
      weigher = CacheWeigher.DISABLED, removalListener = Listener.CONSUMING,
      expiry = CacheExpiry.DISABLED, expireAfterAccess = Expire.DISABLED,
      expireAfterWrite = Expire.DISABLED, refreshAfterWrite = Expire.DISABLED)
  void refresh_discard_compute_throws(LoadingCache<Int, Int> cache, CacheContext context) {
    var key = context.firstKey();
    var future = cache.refresh(key);
    var failure = new IllegalStateException();
    var thrown = assertThrows(IllegalStateException.class, () ->
        cache.asMap().compute(key, (k, v) -> { throw failure; }));
    assertThat(thrown).isSameInstanceAs(failure);
    assertThat(cache.policy().refreshes()).isEmpty();
    future.complete(key);

    assertThat(cache).containsExactlyEntriesIn(context.original());
    assertThat(context).removalNotifications().withCause(REPLACED).contains(key, key).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.SINGLETON,
      compute = Compute.SYNC, loader = Loader.ASYNC_INCOMPLETE, executor = CacheExecutor.DIRECT,
      weigher = CacheWeigher.DISABLED, removalListener = Listener.CONSUMING,
      expiry = CacheExpiry.DISABLED, expireAfterAccess = Expire.ONE_MINUTE,
      expireAfterWrite = Expire.DISABLED, refreshAfterWrite = Expire.DISABLED)
  void refresh_discard_putIfAbsent_expired(LoadingCache<Int, Int> cache, CacheContext context) {
    var key = context.firstKey();
    var original = requireNonNull(context.original().get(key));
    var future = cache.refresh(key);
    context.ticker().advance(Duration.ofMinutes(2));

    // The same value in a new lifetime must not let the old refresh commit
    assertThat(cache.asMap().putIfAbsent(key, original)).isNull();
    assertThat(cache.policy().refreshes()).isEmpty();
    assertThat(context).removalNotifications().withCause(EXPIRED)
        .contains(key, original).exclusively();
    future.complete(key);

    assertThat(cache.getIfPresent(key)).isSameInstanceAs(original);
    assertThat(context).removalNotifications().withCause(REPLACED).contains(key, key);
    assertThat(context).removalNotifications().hasSize(2);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.SINGLETON,
      compute = Compute.SYNC, loader = Loader.ASYNC_INCOMPLETE, executor = CacheExecutor.DIRECT,
      maximumSize = Maximum.TEN, weigher = CacheWeigher.MOCKITO,
      removalListener = Listener.CONSUMING, expiry = CacheExpiry.DISABLED,
      expireAfterAccess = Expire.DISABLED, expireAfterWrite = Expire.DISABLED,
      refreshAfterWrite = Expire.DISABLED)
  void refresh_put_weigherThrows_keepsRefresh(LoadingCache<Int, Int> cache, CacheContext context) {
    var key = context.firstKey();
    var original = requireNonNull(context.original().get(key));
    when(context.weigher().weigh(key, context.absentValue()))
        .thenThrow(IllegalStateException.class);
    when(context.weigher().weigh(key, key)).thenReturn(7);

    var future = cache.refresh(key);
    assertThrows(IllegalStateException.class, () -> cache.put(key, context.absentValue()));
    assertThat(cache.policy().refreshes().get(key)).isSameInstanceAs(future);
    assertThat(cache).containsEntry(key, original);
    assertThat(context).hasWeightedSize(1);
    assertThat(context).removalNotifications().isEmpty();

    future.complete(key);
    assertThat(cache).containsEntry(key, key);
    assertThat(context).hasWeightedSize(7);
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(key, original).exclusively();
  }

  /* --------------- refreshAll --------------- */

  @ParameterizedTest
  @CheckNoEvictions @CheckNoStats
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void refreshAll_null(LoadingCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.refreshAll(nullCollection()));
  }

  @ParameterizedTest
  @CheckNoEvictions @CheckNoStats
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void refreshAll_nullKey(LoadingCache<Int, Int> cache) {
    var keys = Collections.singletonList(nullKey());
    assertThrows(NullPointerException.class, () -> cache.refreshAll(keys));
  }

  @CacheSpec
  @CheckNoEvictions
  @ParameterizedTest
  void refreshAll_nullLookup(LoadingCache<Int, Int> cache, CacheContext context) {
    var result = cache.refreshAll(context.firstMiddleLastKeys()).join();
    assertThat(result.containsValue(null)).isFalse();
    assertThat(result.containsKey(null)).isFalse();
    assertThat(result.get(null)).isNull();
  }

  @CacheSpec
  @CheckNoEvictions
  @ParameterizedTest
  void refreshAll_immutable(LoadingCache<Int, Int> cache, CacheContext context) {
    var results = cache.refreshAll(context.firstMiddleLastKeys()).join();
    assertThrows(UnsupportedOperationException.class, results::clear);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void refreshAll_absent(LoadingCache<Int, Int> cache, CacheContext context) {
    var result = cache.refreshAll(context.absentKeys()).join();
    var expect = Maps.toMap(context.absentKeys(), Int::negate);
    assertThat(result).isEqualTo(expect);
    assertThat(cache).hasSize(context.initialSize() + expect.size());
    assertThat(cache.asMap()).containsAtLeastEntriesIn(expect);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.FULL, loader = Loader.IDENTITY,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void refreshAll_present(LoadingCache<Int, Int> cache, CacheContext context) {
    var result = cache.refreshAll(context.original().keySet()).join();
    int count = context.original().size();
    assertThat(result).hasSize(count);

    var expected = Maps.toMap(context.original().keySet(), Functions.identity());
    assertThat(cache).containsExactlyEntriesIn(expected);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      loader = Loader.EXCEPTIONAL, removalListener = { Listener.DISABLED, Listener.REJECTING })
  void refreshAll_failure(LoadingCache<Int, Int> cache, CacheContext context) {
    var future = cache.refreshAll(List.of(
        context.absentKey(), context.firstKey(), context.lastKey()));
    assertThat(future).hasCompletedExceptionally();
    assertThat(cache).hasSize(context.initialSize());
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(loader = Loader.REFRESH_INTERRUPTED)
  void refreshAll_interrupted(LoadingCache<Int, Int> cache, CacheContext context) {
    var e = assertThrows(CompletionException.class, () -> cache.refreshAll(context.absentKeys()));
    assertThat(Thread.interrupted()).isTrue();
    assertThat(e).hasCauseThat().isInstanceOf(InterruptedException.class);

    int failures = context.isGuava() ? 1 : 0;
    assertThat(context).stats().hits(0).misses(0).success(0).failures(failures);
  }

  @CheckNoEvictions
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, loader = Loader.ASYNC_INCOMPLETE,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void refreshAll_cancel(LoadingCache<Int, Int> cache, CacheContext context) {
    var key = context.original().isEmpty() ? context.absentKey() : context.firstKey();
    var future1 = cache.refresh(key);
    var future2 = cache.refreshAll(List.of(key));

    assertThat(future1).isNotDone();
    future1.cancel(true);

    assertThat(future2).hasCompletedExceptionally();
    assertThat(cache).containsExactlyEntriesIn(context.original());
  }

  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY)
  void refreshAll_nullFuture_load(CacheContext context) {
    var cache = context.build(new CacheLoader<Int, Int>() {
      @Override public Int load(Int key) {
        throw new IllegalStateException();
      }
      @Override public CompletableFuture<Int> asyncLoad(Int key, Executor executor) {
        return nullFuture();
      }
    });
    assertThrows(NullPointerException.class, () -> cache.refreshAll(context.absent().keySet()));
  }

  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY)
  void refreshAll_nullFuture_reload(CacheContext context) {
    var cache = context.build(new CacheLoader<Int, Int>() {
      @Override public Int load(Int key) {
        throw new IllegalStateException();
      }
      @Override public CompletableFuture<Int> asyncReload(
          Int key, Int oldValue, Executor executor) {
        return nullFuture();
      }
    });
    cache.put(context.absentKey(), context.absentValue());
    assertThrows(NullPointerException.class, () -> cache.refreshAll(context.absent().keySet()));
  }

  /* --------------- CacheLoader --------------- */

  @Test
  void loadAll() {
    CacheLoader<Object, Object> loader = key -> key;
    assertThrows(UnsupportedOperationException.class, () -> loader.loadAll(Set.of()));
  }

  @Test
  void reload() throws Exception {
    CacheLoader<Int, Int> loader = Int::negate;
    assertThat(loader.reload(Int.valueOf(1), Int.valueOf(2))).isEqualTo(-1);
  }

  @Test
  void asyncLoad_exception() throws Exception {
    var e = new Exception();
    CacheLoader<Int, Int> loader = key -> { throw e; };
    assertThat(loader.asyncLoad(Int.valueOf(1), Runnable::run))
        .failsWith(CompletionException.class).hasCauseThat().isSameInstanceAs(e);
  }

  @Test
  void asyncLoad() throws Exception {
    CacheLoader<Int, Int> loader = key -> key;
    assertThat(loader.asyncLoad(Int.valueOf(1), Runnable::run)).succeedsWith(1);
  }

  @Test
  void asyncLoadAll_exception() throws Exception {
    var e = new Exception();
    var loader = new CacheLoader<Int, Int>() {
      @Override public Int load(Int key) {
        throw new AssertionError();
      }
      @Override public Map<Int, Int> loadAll(Set<? extends Int> keys) throws Exception {
        throw e;
      }
    };
    assertThat(loader.asyncLoadAll(Int.setOf(1), Runnable::run))
        .failsWith(CompletionException.class).hasCauseThat().isSameInstanceAs(e);
  }

  @Test
  void asyncLoadAll() throws Exception {
    CacheLoader<Object, Object> loader = key -> key;
    assertThat(loader.asyncLoadAll(Set.of(), Runnable::run))
        .failsWith(CompletionException.class)
        .hasCauseThat().isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  void asyncReload_exception() throws Exception {
    for (var e : List.of(new Exception(), new RuntimeException())) {
      CacheLoader<Int, Int> loader = key -> { throw e; };
      assertThat(loader.asyncReload(Int.valueOf(1), Int.valueOf(1), Runnable::run))
          .failsWith(CompletionException.class).hasCauseThat().isSameInstanceAs(e);
    }
  }

  @Test
  void asyncReload() throws Exception {
    CacheLoader<Int, Int> loader = Int::negate;
    var future = loader.asyncReload(Int.valueOf(1), Int.valueOf(2), Runnable::run);
    assertThat(future).succeedsWith(-1);
  }

  @Test
  void bulk_null() {
    assertThrows(NullPointerException.class, () -> CacheLoader.bulk(nullFunction()));
  }

  @Test
  void bulk_absent() throws Exception {
    CacheLoader<Int, Int> loader = CacheLoader.bulk(keys -> Map.of());
    assertThat(loader.loadAll(Int.setOf(1))).isEmpty();
    assertThat(loader.load(Int.valueOf(1))).isNull();
  }

  @Test
  void bulk_present() throws Exception {
    CacheLoader<Int, Int> loader = CacheLoader.bulk(keys ->
        keys.stream().collect(toImmutableMap(identity(), identity())));
    assertThat(loader.loadAll(Int.setOf(1, 2))).containsExactlyEntriesIn(Int.mapOf(1, 1, 2, 2));
    assertThat(loader.load(Int.valueOf(1))).isEqualTo(1);
  }

  @Test
  void bulk_serialize() throws Exception {
    SerializableBulkFunction mappingFunction = keys ->
        keys.stream().collect(toImmutableMap(identity(), identity()));
    CacheLoader<Int, Int> loader = CacheLoader.bulk(mappingFunction);
    var reserialized = SerializableTester.reserialize(loader);
    assertThat(reserialized.loadAll(Int.setOf(1, 2)))
        .containsExactlyEntriesIn(Int.mapOf(1, 1, 2, 2));
    assertThat(reserialized.load(Int.valueOf(1))).isEqualTo(1);
  }

  /* --------------- Policy: refreshes --------------- */

  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, loader = Loader.ASYNC_INCOMPLETE)
  void refreshes(LoadingCache<Int, Int> cache, CacheContext context) {
    var key1 = requireNonNull(Iterables.get(context.absentKeys(), 0));
    var key2 = context.original().isEmpty()
        ? requireNonNull(Iterables.get(context.absentKeys(), 1))
        : context.firstKey();
    var future1 = cache.refresh(key1);
    var future2 = cache.refresh(key2);
    assertThat(cache.policy().refreshes()).containsExactly(key1, future1, key2, future2);

    future1.complete(Int.valueOf(1));
    future2.cancel(true);
    assertThat(cache.policy().refreshes()).isExhaustivelyEmpty();
  }

  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY,
      compute = Compute.SYNC)
  void refreshes_whileRegistering(CacheContext context) {
    // A refresh is listed once its loader has returned the future that the snapshot exposes
    Int key = context.absentKey();
    var cache = new AtomicReference<LoadingCache<Int, Int>>();
    var registering = new AtomicReference<@Nullable Map<Int, CompletableFuture<Int>>>();
    cache.set(context.build(new CacheLoader<Int, Int>() {
      @Override public Int load(Int k) {
        throw new IllegalStateException();
      }
      @Override public CompletableFuture<Int> asyncLoad(Int k, Executor executor) {
        registering.set(cache.get().policy().refreshes());
        return new CompletableFuture<>();
      }
    }));

    var future = cache.get().refresh(key);
    assertThat(registering.get()).isExhaustivelyEmpty();
    assertThat(cache.get().policy().refreshes()).containsExactly(key, future);
    future.complete(context.absentValue());
  }

  @ParameterizedTest
  @SuppressWarnings("CollectionUndefinedEquality")
  @CacheSpec(implementation = Implementation.Caffeine, loader = Loader.ASYNC_INCOMPLETE)
  void refreshes_nullLookup(LoadingCache<Int, Int> cache, CacheContext context) {
    cache.refreshAll(context.absentKeys());
    assertThat(cache.policy().refreshes().get(null)).isNull();
    assertThat(cache.policy().refreshes().containsKey(null)).isFalse();
    assertThat(cache.policy().refreshes().containsValue(null)).isFalse();

    for (var future : cache.policy().refreshes().values()) {
      future.cancel(true);
    }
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
}
