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
import static com.github.benmanes.caffeine.testing.Nullness.nullArray;
import static com.github.benmanes.caffeine.testing.Nullness.nullBiConsumer;
import static com.github.benmanes.caffeine.testing.Nullness.nullBiFunction;
import static com.github.benmanes.caffeine.testing.Nullness.nullCollection;
import static com.github.benmanes.caffeine.testing.Nullness.nullConsumer;
import static com.github.benmanes.caffeine.testing.Nullness.nullFunction;
import static com.github.benmanes.caffeine.testing.Nullness.nullFuture;
import static com.github.benmanes.caffeine.testing.Nullness.nullKey;
import static com.github.benmanes.caffeine.testing.Nullness.nullPredicate;
import static com.github.benmanes.caffeine.testing.Nullness.nullRef;
import static com.github.benmanes.caffeine.testing.Threads.executor;
import static com.google.common.base.MoreObjects.firstNonNull;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static com.google.common.truth.Truth.assertThat;
import static java.lang.Thread.State.BLOCKED;
import static java.lang.Thread.State.RUNNABLE;
import static java.lang.Thread.State.WAITING;
import static java.util.Objects.requireNonNull;
import static java.util.Spliterator.CONCURRENT;
import static java.util.Spliterator.DISTINCT;
import static java.util.Spliterator.NONNULL;
import static java.util.function.Function.identity;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.slf4j.event.Level.ERROR;
import static org.slf4j.event.Level.TRACE;
import static org.slf4j.event.Level.WARN;

import java.io.IOException;
import java.time.Duration;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.Spliterators;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.IntStream;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.mockito.Mockito;

import com.github.benmanes.caffeine.cache.CacheSpec.CacheExecutor;
import com.github.benmanes.caffeine.cache.CacheSpec.CacheExpiry;
import com.github.benmanes.caffeine.cache.CacheSpec.CacheWeigher;
import com.github.benmanes.caffeine.cache.CacheSpec.Expire;
import com.github.benmanes.caffeine.cache.CacheSpec.Listener;
import com.github.benmanes.caffeine.cache.CacheSpec.Maximum;
import com.github.benmanes.caffeine.cache.CacheSpec.Population;
import com.github.benmanes.caffeine.cache.CacheSpec.ReferenceType;
import com.github.benmanes.caffeine.cache.CacheSpec.Stats;
import com.github.benmanes.caffeine.testing.ExpectedError;
import com.github.benmanes.caffeine.testing.Int;
import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Iterables;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;
import com.google.errorprone.annotations.Var;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * The test cases for the {@link AsyncCache#asMap()} view.
 *
 * @author ben.manes@gmail.com (Ben Manes)
 */
@CheckNoEvictions @CheckMaxLogLevel(TRACE)
@SuppressFBWarnings("NP_NONNULL_PARAM_VIOLATION")
final class AsyncAsMapTest {
  // Statistics are recorded only for computing methods for loadSuccess and loadFailure

  /* ---------------- is empty / size / clear -------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void isEmpty(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().isEmpty()).isEqualTo(context.original().isEmpty());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void size(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().size()).isEqualTo(context.initialSize());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void clear(AsyncCache<Int, Int> cache, CacheContext context) {
    cache.asMap().clear();
    assertThat(cache).isEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  /* ---------------- contains -------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void containsKey_null(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.asMap().containsKey(null));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void containsKey_present(AsyncCache<Int, Int> cache, CacheContext context) {
    for (Int key : context.firstMiddleLastKeys()) {
      assertThat(cache.asMap().containsKey(key)).isTrue();
    }
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void containsKey_absent(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().containsKey(context.absentKey())).isFalse();
  }

  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("CollectionUndefinedEquality")
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void containsValue_null(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.asMap().containsValue(null));
  }

  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("CollectionUndefinedEquality")
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void containsValue_present(AsyncCache<Int, Int> cache, CacheContext context) {
    for (Int key : context.firstMiddleLastKeys()) {
      assertThat(cache.asMap().containsValue(cache.asMap().get(key))).isTrue();
    }
  }

  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("CollectionUndefinedEquality")
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void containsValue_absent(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().containsValue(context.absentValue().toFuture())).isFalse();
  }

  /* ---------------- get -------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void get_null(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.asMap().get(null));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void get_absent(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().get(context.absentKey())).isNull();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void get_present(AsyncCache<Int, Int> cache, CacheContext context) {
    for (Int key : context.firstMiddleLastKeys()) {
      assertThat(cache.asMap().get(key)).succeedsWith(context.original().get(key));
    }
  }

  /* ---------------- getOrDefault -------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getOrDefault_nullKey(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().getOrDefault(null, Int.valueOf(1).toFuture()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getOrDefault_absent(AsyncCache<Int, Int> cache, CacheContext context) {
    var value = context.absentValue().toFuture();
    assertThat(cache.asMap().getOrDefault(context.absentKey(), nullFuture())).isNull();
    assertThat(cache.asMap().getOrDefault(context.absentKey(), value)).isEqualTo(value);
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getOrDefault_present(AsyncCache<Int, Int> cache, CacheContext context) {
    var value = context.absentValue().toFuture();
    for (Int key : context.firstMiddleLastKeys()) {
      assertThat(cache.asMap().getOrDefault(key, value)).succeedsWith(context.original().get(key));
    }
  }

  /* ---------------- forEach -------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void forEach_null(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.asMap().forEach(nullBiConsumer()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void forEach_scan(AsyncCache<Int, Int> cache, CacheContext context) {
    var remaining = new HashMap<>(context.original());
    cache.asMap().forEach((key, future) -> {
      assertThat(key).isNotNull();
      assertThat(future).isNotNull();
      assertThat(future.join()).isNotNull();
      assertThat(remaining.remove(key, future.join())).isTrue();
    });
    assertThat(remaining).isExhaustivelyEmpty();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void forEach_modify(AsyncCache<Int, Int> cache, CacheContext context) {
    // non-deterministic traversal behavior with modifications, but shouldn't become corrupted
    cache.asMap().forEach((key, value) -> {
      Int newKey = intern(context.lastKey().add(key));
      cache.synchronous().put(newKey, key);
    });
  }

  /* ---------------- put -------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void put_nullKey(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().put(nullKey(), Int.valueOf(1).toFuture()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void put_nullValue(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().put(Int.valueOf(1), nullFuture()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void put_nullKeyAndValue(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.asMap().put(nullKey(), nullFuture()));
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void put_insert(AsyncCache<Int, Int> cache, CacheContext context) {
    var value = context.absentValue().toFuture();
    assertThat(cache.asMap().put(context.absentKey(), value)).isNull();
    assertThat(cache).containsEntry(context.absentKey(), value);
    assertThat(cache).hasSize(context.initialSize() + 1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void put_insert_failure_before(AsyncCache<Int, Int> cache, CacheContext context) {
    var failedFuture = CompletableFuture.<Int>failedFuture(new IllegalStateException());

    assertThat(cache.asMap().put(context.absentKey(), failedFuture)).isNull();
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
  @CheckMaxLogLevel(WARN)
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void put_insert_failure_after(AsyncCache<Int, Int> cache, CacheContext context) {
    var failedFuture = new CompletableFuture<Int>();

    assertThat(cache.asMap().put(context.absentKey(), failedFuture)).isNull();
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

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void put_replace_sameValue(AsyncCache<Int, Int> cache, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      var oldValue = requireNonNull(cache.asMap().get(key));
      var value = oldValue.thenApply(val -> intern(new Int(val)));
      assertThat(cache.asMap().put(key, value)).isSameInstanceAs(oldValue);
      assertThat(cache).containsEntry(key, value);
      replaced.put(key, requireNonNull(context.original().get(key)));
    }
    assertThat(cache).hasSize(context.initialSize());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void put_replace_sameInstance(AsyncCache<Int, Int> cache, CacheContext context) {
    for (Int key : context.firstMiddleLastKeys()) {
      var value = requireNonNull(cache.asMap().get(key));
      assertThat(cache.asMap().put(key, value)).isSameInstanceAs(value);
      assertThat(cache).containsEntry(key, value);
    }
    assertThat(cache).hasSize(context.initialSize());
    assertThat(context).removalNotifications().isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.UNREACHABLE, weigher = CacheWeigher.TEN)
  void put_sameInstance_completesDuringWrite(AsyncCache<Int, Int> cache, CacheContext context) {
    checkCompletesDuringWrite(cache, context, future ->
        assertThat(cache.asMap().put(context.absentKey(), future)).isSameInstanceAs(future));
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void put_replace_differentValue(AsyncCache<Int, Int> cache, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      var newValue = context.absentValue().toFuture();
      assertThat(cache.asMap().put(key, newValue)).succeedsWith(context.original().get(key));
      assertThat(cache).containsEntry(key, newValue);
      replaced.put(key, requireNonNull(context.original().get(key)));
    }

    assertThat(cache).hasSize(context.initialSize());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  @ParameterizedTest
  @CheckMaxLogLevel(ERROR)
  @CacheSpec(population = Population.EMPTY)
  void put_recursiveUpdate(AsyncCache<Int, Int> cache, CacheContext context) {
    cache.synchronous().put(context.absentKey(), context.absentValue());
    var result = cache.asMap().computeIfPresent(context.absentKey(), (key, future) -> {
      var oldValue = cache.synchronous().asMap().put(key, intern(future.join().add(1)));
      assertThat(oldValue).isEqualTo(future.join());
      return key.toFuture();
    });
    assertThat(result).succeedsWith(context.absentKey());
    assertThat(cache).containsEntry(context.absentKey(), context.absentKey());
  }

  /* ---------------- putAll -------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void putAll_null(AsyncCache<Int, Int> cache) {
    Map<Int, CompletableFuture<Int>> map = nullRef();
    assertThrows(NullPointerException.class, () -> cache.asMap().putAll(map));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void putAll_empty(AsyncCache<Int, Int> cache, CacheContext context) {
    cache.asMap().putAll(Map.of());
    assertThat(cache).hasSize(context.initialSize());
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void putAll_insert(AsyncCache<Int, Int> cache, CacheContext context) {
    int startKey = context.original().size() + 1;
    var entries = IntStream
        .range(startKey, 100 + startKey)
        .mapToObj(Int::valueOf)
        .collect(toImmutableMap(identity(), key -> key.negate().toFuture()));
    cache.asMap().putAll(entries);
    assertThat(cache).hasSize(100 + context.initialSize());

    var expected = new HashMap<>(context.original());
    expected.putAll(Maps.toMap(entries.keySet(), Int::negate));
    assertThat(cache).containsExactlyEntriesIn(expected);
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void putAll_replace(AsyncCache<Int, Int> cache, CacheContext context) {
    var entries = Maps.toMap(context.original().keySet(), Int::toFuture);
    cache.asMap().putAll(entries);
    assertThat(cache).containsExactlyEntriesIn(entries);
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.PARTIAL, Population.FULL })
  void putAll_mixed(AsyncCache<Int, Int> cache, CacheContext context) {
    var entries = new HashMap<Int, CompletableFuture<Int>>();
    var replaced = new HashMap<Int, Int>();
    context.original().forEach((key, value) -> {
      if ((key.intValue() % 2) == 0) {
        replaced.put(key, value);
        entries.put(key, value.add(1).toFuture());
      } else {
        entries.put(key, requireNonNull(cache.asMap().get(key)));
      }
    });

    cache.asMap().putAll(entries);
    assertThat(cache).containsExactlyEntriesIn(entries);
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, stats = Stats.ENABLED)
  @SuppressWarnings("SequencedCollectionGetFirst")
  void writes_readyFuture_doNotRecordALoad(AsyncCache<Int, Int> cache, CacheContext context) {
    var keys = List.copyOf(context.absentKeys());
    var map = cache.asMap();
    map.put(keys.get(0), context.absentValue().toFuture());
    map.replace(keys.get(0), context.absentValue().toFuture());
    map.replace(keys.get(0), map.get(keys.get(0)), context.absentValue().toFuture());
    map.putIfAbsent(keys.get(1), context.absentValue().toFuture());
    map.putAll(Map.of(keys.get(2), context.absentValue().toFuture()));
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, stats = Stats.ENABLED)
  @SuppressWarnings("SequencedCollectionGetFirst")
  void writes_inFlightFuture_recordTheLoad(AsyncCache<Int, Int> cache, CacheContext context) {
    var keys = List.copyOf(context.absentKeys());
    var futures = IntStream.range(0, 5).mapToObj(i -> new CompletableFuture<Int>())
        .collect(toImmutableList());
    var map = cache.asMap();
    map.put(keys.get(0), futures.get(0));
    map.replace(keys.get(0), futures.get(1));
    map.replace(keys.get(0), futures.get(1), futures.get(2));
    map.putIfAbsent(keys.get(1), futures.get(3));
    map.putAll(Map.of(keys.get(2), futures.get(4)));
    futures.forEach(future -> future.complete(context.absentValue()));

    assertThat(context).stats().hits(0).misses(0).success(5).failures(0);
  }

  /* ---------------- putIfAbsent -------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void putIfAbsent_nullKey(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().putIfAbsent(nullKey(), Int.valueOf(2).toFuture()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void putIfAbsent_nullValue(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().putIfAbsent(Int.valueOf(1), nullFuture()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void putIfAbsent_nullKeyAndValue(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().putIfAbsent(nullKey(), nullFuture()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void putIfAbsent_present(AsyncCache<Int, Int> cache, CacheContext context) {
    for (Int key : context.firstMiddleLastKeys()) {
      var value = requireNonNull(cache.asMap().get(key));
      assertThat(cache.asMap().putIfAbsent(key, key.toFuture())).isEqualTo(value);
      assertThat(cache).containsEntry(key, value);
    }
    assertThat(cache).hasSize(context.initialSize());
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void putIfAbsent_present_compute(AsyncCache<Int, Int> cache, CacheContext context) {
    var started = new AtomicBoolean();
    var computing = new AtomicBoolean();
    var writer = new AtomicReference<@Nullable Thread>();

    var future = CompletableFuture.supplyAsync(() -> {
      started.set(true);
      await().untilTrue(computing);
      writer.set(Thread.currentThread());
      var f = cache.asMap().putIfAbsent(context.absentKey(), context.absentValue().toFuture());
      return requireNonNull(f).join();
    }, executor);

    cache.asMap().computeIfAbsent(context.absentKey(), key -> {
      await().untilTrue(started);
      computing.set(true);

      var threadState = EnumSet.of(BLOCKED, WAITING);
      await().until(() -> {
        var thread = writer.get();
        return (thread != null) && threadState.contains(thread.getState());
      });

      return context.absentKey().toFuture();
    });

    assertThat(future).succeedsWith(context.absentKey());
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void putIfAbsent_insert(AsyncCache<Int, Int> cache, CacheContext context) {
    var value = context.absentValue().toFuture();
    assertThat(cache.asMap().putIfAbsent(context.absentKey(), value)).isNull();
    assertThat(cache).containsEntry(context.absentKey(), value);
    assertThat(cache).hasSize(context.initialSize() + 1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void putIfAbsent_insert_failure_before(AsyncCache<Int, Int> cache, CacheContext context) {
    var failedFuture = CompletableFuture.<Int>failedFuture(new IllegalStateException());

    assertThat(cache.asMap().putIfAbsent(context.absentKey(), failedFuture)).isNull();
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
  @CheckMaxLogLevel(WARN)
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void putIfAbsent_insert_failure_after(AsyncCache<Int, Int> cache, CacheContext context) {
    var failedFuture = new CompletableFuture<Int>();

    assertThat(cache.asMap().putIfAbsent(context.absentKey(), failedFuture)).isNull();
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
  @CacheSpec(population = Population.EMPTY)
  void putIfAbsent_incomplete(AsyncCache<Int, Int> cache, CacheContext context) {
    var started = new AtomicBoolean();
    var writing = new AtomicBoolean();
    var future = new CompletableFuture<@Nullable Int>();
    var writer = new AtomicReference<@Nullable Thread>();

    cache.put(context.absentKey(), future);
    var putIfAbsent = CompletableFuture.runAsync(() -> {
      writer.set(Thread.currentThread());
      started.set(true);
      await().untilTrue(writing);
      var result = cache.synchronous().asMap()
          .putIfAbsent(context.absentKey(), context.absentValue());
      assertThat(result).isNull();
    }, executor);

    writing.set(true);
    await().untilTrue(started);
    var thread = requireNonNull(writer.get());
    await().untilAsserted(() -> assertThat(thread.getState()).isAnyOf(BLOCKED, WAITING));

    future.complete(null);
    assertThat(putIfAbsent).succeedsWithNull();
    assertThat(cache).containsEntry(context.absentKey(), context.absentValue());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY)
  void putIfAbsent_incomplete_present(AsyncCache<Int, Int> cache, CacheContext context) {
    var started = new AtomicBoolean();
    var future = new CompletableFuture<Int>();
    var writer = new AtomicReference<@Nullable Thread>();

    cache.put(context.absentKey(), future);
    var putIfAbsent = CompletableFuture.supplyAsync(() -> {
      writer.set(Thread.currentThread());
      started.set(true);
      return cache.synchronous().asMap().putIfAbsent(context.absentKey(), context.absentValue());
    }, executor);
    await().untilTrue(started);
    var thread = requireNonNull(writer.get());
    await().untilAsserted(() -> assertThat(thread.getState()).isAnyOf(BLOCKED, WAITING));

    future.complete(context.absentKey());
    assertThat(putIfAbsent).succeedsWith(context.absentKey());
    assertThat(cache).containsEntry(context.absentKey(), context.absentKey());
  }

  @Nested @Isolated
  final class IsolatedPutIfAbsentTest {

    @ParameterizedTest
    @CacheSpec(population = Population.EMPTY)
    void putIfAbsent_incomplete_null(AsyncCache<Int, @Nullable Int> cache, CacheContext context) {
      var computeThread = new AtomicReference<@Nullable Thread>();
      var future1 = new CompletableFuture<@Nullable Int>();
      var future2 = new CompletableFuture<@Nullable Int>();
      var threadState = EnumSet.of(BLOCKED, WAITING);
      cache.put(context.absentKey(), future1);
      var computeTask = CompletableFuture.runAsync(() -> {
        computeThread.set(Thread.currentThread());
        var result = cache.asMap().computeIfPresent(context.absentKey(), (k, f) -> {
          f.join();
          return future2;
        });
        assertThat(result).isNotNull();
      }, executor);
      await().until(() -> {
        var thread = computeThread.get();
        return (thread != null) && threadState.contains(thread.getState());
      });

      var putIfAbsentThread = new AtomicReference<@Nullable Thread>();
      var putIfAbsentTask = CompletableFuture.runAsync(() -> {
        putIfAbsentThread.set(Thread.currentThread());
        var result = cache.synchronous().asMap()
            .putIfAbsent(context.absentKey(), context.absentValue());
        assertThat(result).isNull();
      }, executor);
      await().until(() -> {
        var thread = putIfAbsentThread.get();
        return (thread != null) && threadState.contains(thread.getState());
      });
      future1.complete(null);

      // LocalAsyncCache attaches handleCompletion; LocalCache's notifyOnReplace attaches only when
      // a removal listener is present, so its dependent is absent when the listener is disabled.
      int minDependents = (context.removalListenerType() == Listener.DISABLED) ? 1 : 2;
      await().until(() -> future2.getNumberOfDependents() >= minDependents);

      future2.complete(null);
      await().until(() -> computeTask.isDone() && putIfAbsentTask.isDone());
      assertThat(computeTask).succeedsWithNull();
      assertThat(putIfAbsentTask).succeedsWithNull();
      assertThat(cache).containsEntry(context.absentKey(), context.absentValue());
    }
  }

  /* ---------------- remove -------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void remove_nullKey(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.asMap().remove(null));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void remove_absent(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().remove(context.absentKey())).isNull();
    assertThat(cache).hasSize(context.initialSize());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void remove_present(AsyncCache<Int, Int> cache, CacheContext context) {
    var removed = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      var value = requireNonNull(context.original().get(key));
      assertThat(cache.asMap().remove(key)).succeedsWith(value);
      removed.put(key, value);
    }
    assertThat(cache).hasSize(context.initialSize() - context.firstMiddleLastKeys().size());
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(removed).exclusively();
  }

  /* ---------------- remove conditionally -------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void removeConditionally_nullKey(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().remove(nullKey(), context.absentValue().toFuture()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void removeConditionally_nullValue(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().remove(context.absentKey(), null)).isFalse(); // see ConcurrentHashMap
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void removeConditionally_nullKeyAndValue(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.asMap().remove(nullKey(), nullFuture()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void removeConditionally_absent(AsyncCache<Int, Int> cache, CacheContext context) {
    var value = context.absentValue().toFuture();
    assertThat(cache.asMap().remove(context.absentKey(), value)).isFalse();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void removeConditionally_presentKey(AsyncCache<Int, Int> cache, CacheContext context) {
    for (Int key : context.firstMiddleLastKeys()) {
      assertThat(cache.asMap().remove(key, key.toFuture())).isFalse();
    }
    assertThat(cache).hasSize(context.initialSize());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void removeConditionally_presentKeyAndValue(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var removed = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      var value = requireNonNull(cache.asMap().get(key));
      removed.put(key, requireNonNull(context.original().get(key)));
      assertThat(cache.asMap().remove(key, value)).isTrue();
    }
    int count = context.firstMiddleLastKeys().size();
    assertThat(cache).hasSize(context.initialSize() - count);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(removed).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY)
  void removeConditionally_sameInstance_badEquality(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new BrokenEqualityFuture<Int>();
    cache.put(context.absentKey(), future);
    assertThat(cache.asMap().remove(context.absentKey(), future)).isTrue();
    assertThat(cache).doesNotContainKey(context.absentKey());
  }

  /* ---------------- replace -------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void replace_null(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().replace(nullKey(), Int.valueOf(1).toFuture()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void replace_nullValue(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().replace(Int.valueOf(1), nullFuture()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void replace_nullKeyAndValue(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.asMap().replace(nullKey(), nullFuture()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void replace_absent(AsyncCache<Int, Int> cache, CacheContext context) {
    var result = cache.asMap().replace(context.absentKey(), context.absentValue().toFuture());
    assertThat(result).isNull();
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.SINGLETON, removalListener = Listener.CONSUMING)
  void replace_failure_before(AsyncCache<Int, Int> cache, CacheContext context) {
    var failedFuture = CompletableFuture.<Int>failedFuture(new IllegalStateException());
    var oldValue = requireNonNull(cache.asMap().get(context.firstKey()));

    assertThat(cache.asMap().replace(context.firstKey(), failedFuture)).isSameInstanceAs(oldValue);
    assertThat(cache).doesNotContainKey(context.firstKey());
    assertThat(cache).hasSize(context.initialSize() - 1);
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(context.firstKey(), context.original().get(context.firstKey()))
        .exclusively();
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withThrowable(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.SINGLETON, removalListener = Listener.CONSUMING)
  void replace_failure_after(AsyncCache<Int, Int> cache, CacheContext context) {
    var oldValue = requireNonNull(cache.asMap().get(context.firstKey()));
    var failedFuture = new CompletableFuture<Int>();

    assertThat(cache.asMap().replace(context.firstKey(), failedFuture)).isSameInstanceAs(oldValue);
    failedFuture.completeExceptionally(new IllegalStateException());
    assertThat(cache).hasSize(context.initialSize() - 1);
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(context.firstKey(), context.original().get(context.firstKey()))
        .exclusively();
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withThrowable(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void replace_sameValue(AsyncCache<Int, Int> cache, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      var oldValue = requireNonNull(cache.asMap().get(key));
      var newValue = oldValue.thenApply(val -> intern(new Int(val)));
      assertThat(cache.asMap().replace(key, newValue)).isSameInstanceAs(oldValue);
      assertThat(cache).containsEntry(key, newValue);
      replaced.put(key, requireNonNull(context.original().get(key)));
    }
    assertThat(cache).hasSize(context.initialSize());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void replace_sameInstance(AsyncCache<Int, Int> cache, CacheContext context) {
    for (Int key : context.firstMiddleLastKeys()) {
      var value = requireNonNull(cache.asMap().get(key));
      assertThat(cache.asMap().replace(key, value)).isSameInstanceAs(value);
      assertThat(cache).containsEntry(key, value);
    }
    assertThat(cache).hasSize(context.initialSize());
    assertThat(context).removalNotifications().isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.UNREACHABLE, weigher = CacheWeigher.TEN)
  void replace_sameInstance_completesDuringWrite(
      AsyncCache<Int, Int> cache, CacheContext context) {
    checkCompletesDuringWrite(cache, context, future ->
        assertThat(cache.asMap().replace(context.absentKey(), future)).isSameInstanceAs(future));
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void replace_sameValueDifferentFuture(AsyncCache<Int, Int> cache, CacheContext context) {
    for (Int key : context.firstMiddleLastKeys()) {
      var oldFuture = requireNonNull(cache.asMap().get(key));
      var newFuture = oldFuture.join().toFuture(); // new future, same resolved value
      assertThat(cache.asMap().replace(key, newFuture)).isSameInstanceAs(oldFuture);
      assertThat(cache).containsEntry(key, newFuture);
    }
    assertThat(cache).hasSize(context.initialSize());
    assertThat(context).removalNotifications().isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void replace_differentValue(AsyncCache<Int, Int> cache, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      var oldValue = requireNonNull(cache.asMap().get(key));
      var value = context.absentValue().toFuture();
      replaced.put(key, requireNonNull(context.original().get(key)));
      assertThat(cache.asMap().replace(key, value)).isEqualTo(oldValue);
      assertThat(cache).containsEntry(key, value);
    }
    assertThat(cache).hasSize(context.initialSize());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  /* ---------------- replace conditionally -------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void replaceConditionally_nullKey(AsyncCache<Int, Int> cache) {
    var value = Int.valueOf(1).toFuture();
    assertThrows(NullPointerException.class, () -> cache.asMap().replace(nullKey(), value, value));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void replaceConditionally_nullOldValue(AsyncCache<Int, Int> cache) {
    var value = Int.valueOf(1).toFuture();
    assertThrows(NullPointerException.class, () ->
        cache.asMap().replace(Int.valueOf(1), nullFuture(), value));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void replaceConditionally_nullNewValue(AsyncCache<Int, Int> cache) {
    var value = Int.futureOf(1);
    assertThrows(NullPointerException.class, () ->
        cache.asMap().replace(Int.valueOf(1), value, nullFuture()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void replaceConditionally_nullKeyAndOldValue(AsyncCache<Int, Int> cache) {
    var value = Int.futureOf(1);
    assertThrows(NullPointerException.class, () ->
        cache.asMap().replace(nullKey(), nullFuture(), value));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void replaceConditionally_nullKeyAndNewValue(AsyncCache<Int, Int> cache) {
    var value = Int.futureOf(1);
    assertThrows(NullPointerException.class, () ->
        cache.asMap().replace(nullKey(), value, nullFuture()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void replaceConditionally_nullOldAndNewValue(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().replace(Int.valueOf(1), nullFuture(), nullFuture()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void replaceConditionally_nullKeyAndValues(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().replace(nullKey(), nullFuture(), nullFuture()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void replaceConditionally_absent(AsyncCache<Int, Int> cache, CacheContext context) {
    var value = context.absentValue().toFuture();
    assertThat(cache.asMap().replace(context.absentKey(), value, value)).isFalse();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void replaceConditionally_wrongOldValue(AsyncCache<Int, Int> cache, CacheContext context) {
    for (Int key : context.firstMiddleLastKeys()) {
      var oldValue = requireNonNull(cache.asMap().get(key));
      var value = context.absentValue().toFuture();
      assertThat(cache.asMap().replace(key, value, value)).isFalse();
      assertThat(cache).containsEntry(key, oldValue);
    }
    assertThat(cache).hasSize(context.initialSize());
    assertThat(context).removalNotifications().isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void replaceConditionally_sameValue(AsyncCache<Int, Int> cache, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      var oldValue = requireNonNull(cache.asMap().get(key));
      var newValue = oldValue.thenApply(val -> intern(new Int(val)));
      assertThat(cache.asMap().replace(key, oldValue, newValue)).isTrue();
      assertThat(cache).containsEntry(key, newValue);
      replaced.put(key, requireNonNull(context.original().get(key)));
    }
    assertThat(cache).hasSize(context.initialSize());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void replaceConditionally_sameInstance(AsyncCache<Int, Int> cache, CacheContext context) {
    for (Int key : context.firstMiddleLastKeys()) {
      var value = requireNonNull(cache.asMap().get(key));
      assertThat(cache.asMap().replace(key, value, value)).isTrue();
      assertThat(cache).containsEntry(key, value);
    }
    assertThat(cache).hasSize(context.initialSize());
    assertThat(context).removalNotifications().isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.UNREACHABLE, weigher = CacheWeigher.TEN)
  void replaceConditionally_sameInstance_completesDuringWrite(
      AsyncCache<Int, Int> cache, CacheContext context) {
    checkCompletesDuringWrite(cache, context, future ->
        assertThat(cache.asMap().replace(context.absentKey(), future, future)).isTrue());
  }

  /**
   * Writes the future over itself while a computation installs it, so that the write weighs the
   * in-flight future and then waits for the entry, which the computation fills after completing
   * the future. The write registers no completion, so it must not leave the in-flight weight.
   */
  private static void checkCompletesDuringWrite(AsyncCache<Int, Int> cache,
      CacheContext context, Consumer<CompletableFuture<Int>> write) {
    var future = new CompletableFuture<Int>();
    var computing = new AtomicBoolean();
    var writer = new AtomicReference<@Nullable Thread>();
    var writing = CompletableFuture.runAsync(() -> {
      await().untilTrue(computing);
      writer.set(Thread.currentThread());
      write.accept(future);
    }, executor);

    var result = cache.asMap().computeIfAbsent(context.absentKey(), key -> {
      computing.set(true);
      await().until(() -> isBlockedOnBin(writer.get()));
      future.complete(context.absentValue());
      return future;
    });
    assertThat(result).isSameInstanceAs(future);
    assertThat(writing).succeedsWithNull();

    assertThat(cache).containsEntry(context.absentKey(), context.absentValue());
    assertThat(cache.synchronous().policy().eviction().orElseThrow()
        .weightOf(context.absentKey())).hasValue(10);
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
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void replaceConditionally_sameValueDifferentFuture(
      AsyncCache<Int, Int> cache, CacheContext context) {
    for (Int key : context.firstMiddleLastKeys()) {
      var oldFuture = requireNonNull(cache.asMap().get(key));
      var newFuture = oldFuture.join().toFuture(); // new future, same resolved value
      assertThat(cache.asMap().replace(key, oldFuture, newFuture)).isTrue();
      assertThat(cache).containsEntry(key, newFuture);
    }
    assertThat(cache).hasSize(context.initialSize());
    assertThat(context).removalNotifications().isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY)
  void replaceConditionally_sameInstance_badEquality(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new BrokenEqualityFuture<Int>();
    cache.put(context.absentKey(), future);
    assertThat(cache.asMap()
        .replace(context.absentKey(), future, context.absentValue().toFuture())).isTrue();
    assertThat(cache).containsEntry(context.absentKey(), context.absentValue());
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void replaceConditionally_differentValue(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      var oldValue = requireNonNull(cache.asMap().get(key));
      var value = context.absentValue().toFuture();
      assertThat(cache.asMap().replace(key, oldValue, value)).isTrue();
      assertThat(cache).containsEntry(key, value);
      replaced.put(key, requireNonNull(context.original().get(key)));
    }
    assertThat(cache).hasSize(context.initialSize());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.SINGLETON, removalListener = Listener.CONSUMING)
  void replaceConditionally_failure_before(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var failedFuture = CompletableFuture.<Int>failedFuture(new IllegalStateException());
    var oldValue = requireNonNull(cache.asMap().get(context.firstKey()));

    assertThat(cache.asMap().replace(context.firstKey(), oldValue, failedFuture)).isTrue();
    assertThat(cache).doesNotContainKey(context.firstKey());
    assertThat(cache).hasSize(context.initialSize() - 1);
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(context.firstKey(), context.original().get(context.firstKey()))
        .exclusively();
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withThrowable(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.SINGLETON, removalListener = Listener.CONSUMING)
  void replaceConditionally_failure_after(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var failedFuture = new CompletableFuture<Int>();
    var oldValue = requireNonNull(cache.asMap().get(context.firstKey()));

    assertThat(cache.asMap().replace(context.firstKey(), oldValue, failedFuture)).isTrue();
    failedFuture.completeExceptionally(new IllegalStateException());
    assertThat(cache).hasSize(context.initialSize() - 1);
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(context.firstKey(), context.original().get(context.firstKey()))
        .exclusively();
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withThrowable(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  /* ---------------- replaceAll -------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void replaceAll_null(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.asMap().replaceAll(nullBiFunction()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void replaceAll_nullValue(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().replaceAll((key, value) -> nullFuture()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void replaceAll_sameInstance(AsyncCache<Int, Int> cache, CacheContext context) {
    var futures = ImmutableMap.copyOf(cache.asMap());
    cache.asMap().replaceAll((key, value) -> value);

    // Futures compare by identity, so the view keeps the stored instances
    assertThat(cache.asMap()).isEqualTo(futures);
    assertThat(cache).containsExactlyEntriesIn(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CacheSpec
  @ParameterizedTest
  void replaceAll_differentValue(AsyncCache<Int, Int> cache, CacheContext context) {
    cache.asMap().replaceAll((key, value) -> key.toFuture());
    cache.asMap().forEach((key, value) ->
        assertThat(value).succeedsWith(key));
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.SINGLETON)
  void replaceAll_removed(AsyncCache<Int, Int> cache, CacheContext context) {
    var started = new AtomicBoolean();
    var computing = new AtomicBoolean();
    var writer = new AtomicReference<@Nullable Thread>();

    var future = CompletableFuture.runAsync(() -> {
      started.set(true);
      await().untilTrue(computing);
      writer.set(Thread.currentThread());
      cache.asMap().replaceAll((k, v) -> context.absentValue().toFuture());
    }, executor);

    cache.asMap().compute(context.firstKey(), (key, value) -> {
      await().untilTrue(started);
      computing.set(true);

      var threadState = EnumSet.of(BLOCKED, WAITING);
      await().until(() -> {
        var thread = writer.get();
        return (thread != null) && threadState.contains(thread.getState());
      });

      return null;
    });

    assertThat(cache).isEmpty();
    assertThat(future).succeedsWithNull();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.firstKey(), requireNonNull(context.original().get(context.firstKey())))
        .exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.SINGLETON)
  void replaceAll_appliedOncePerKey(AsyncCache<Int, Int> cache, CacheContext context) {
    var invocations = new AtomicInteger();
    var started = new AtomicBoolean();

    // a dedicated thread rather than the shared pool, which may not schedule it promptly
    var writer = new Thread(() -> {
      started.set(true);
      cache.asMap().put(context.firstKey(), context.absentValue().toFuture());
    });
    writer.setDaemon(true);

    cache.asMap().replaceAll((key, value) -> {
      if (invocations.incrementAndGet() == 1) {
        writer.start();
        await().untilTrue(started);
        // The writer either blocks behind this computation or completes before the CAS.
        await().until(() -> writer.getState() != RUNNABLE);
      }
      return value;
    });

    await().until(() -> !writer.isAlive());
    assertThat(invocations.get()).isEqualTo(1);
    assertThat(cache).containsEntry(context.firstKey(), context.absentValue());
  }

  /* ---------------- computeIfAbsent -------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void computeIfAbsent_nullKey(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().computeIfAbsent(nullKey(), key -> key.negate().toFuture()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void computeIfAbsent_nullMappingFunction(
      AsyncCache<Int, Int> cache, CacheContext context) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().computeIfAbsent(context.absentKey(), nullFunction()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void computeIfAbsent_present_nullMappingFunction(
      AsyncCache<Int, Int> cache, CacheContext context) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().computeIfAbsent(context.firstKey(), nullFunction()));
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void computeIfAbsent_nullValue(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().computeIfAbsent(context.absentKey(), key -> null)).isNull();
    assertThat(cache).hasSize(context.initialSize());
    assertThat(context).stats().hits(0).misses(1).success(0).failures(0);
  }

  @CacheSpec
  @ParameterizedTest
  void computeIfAbsent_recursive(AsyncCache<Int, Int> cache, CacheContext context) {
    var mappingFunction = new Function<Int, CompletableFuture<Int>>() {
      @Override public CompletableFuture<Int> apply(Int key) {
        return cache.asMap().computeIfAbsent(key, this);
      }
    };
    var error = assertThrows(Throwable.class,
        () -> cache.asMap().computeIfAbsent(context.absentKey(), mappingFunction));
    assertThat(error.getClass()).isAnyOf(StackOverflowError.class, IllegalStateException.class);
  }

  @CacheSpec
  @ParameterizedTest
  void computeIfAbsent_pingpong(AsyncCache<Int, Int> cache, CacheContext context) {
    var mappingFunction = new Function<Int, CompletableFuture<Int>>() {
      @Override public CompletableFuture<Int> apply(Int key) {
        return cache.asMap().computeIfAbsent(key.negate(), this);
      }
    };
    var error = assertThrows(Throwable.class,
        () -> cache.asMap().computeIfAbsent(context.absentKey(), mappingFunction));
    assertThat(error.getClass()).isAnyOf(StackOverflowError.class, IllegalStateException.class);
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void computeIfAbsent_error(AsyncCache<Int, Int> cache, CacheContext context) {
    var expected = new IllegalStateException();
    var actual = assertThrows(IllegalStateException.class, () ->
        cache.asMap().computeIfAbsent(context.absentKey(), key -> { throw expected; }));

    assertThat(actual).isSameInstanceAs(expected);
    assertThat(cache).containsExactlyEntriesIn(context.original());
    assertThat(context).stats().hits(0).misses(1).success(0).failures(1);
    var future = cache.asMap().computeIfAbsent(context.absentKey(), Int::toFuture);
    assertThat(future).succeedsWith(context.absentKey());
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void computeIfAbsent_present(AsyncCache<Int, Int> cache, CacheContext context) {
    for (Int key : context.firstMiddleLastKeys()) {
      var future = requireNonNull(cache.asMap().get(key));
      assertThat(cache.asMap().computeIfAbsent(key, k -> { throw new AssertionError(); }))
          .isSameInstanceAs(future);
    }
    int count = context.firstMiddleLastKeys().size();
    assertThat(cache).hasSize(context.initialSize());
    assertThat(context).stats().hits(count).misses(0).success(0).failures(0);
  }

  @ParameterizedTest
  @CacheSpec(stats = Stats.ENABLED)
  void computeIfAbsent_present_null(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<@Nullable Int>();
    cache.put(context.absentKey(), future);
    assertThat(cache.asMap().computeIfAbsent(context.absentKey(), key -> null)).isEqualTo(future);
    future.complete(null);
    assertThat(context).stats().hits(1).misses(0).success(0).failures(1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(stats = Stats.ENABLED)
  void computeIfAbsent_present_failed(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<Int>();
    cache.put(context.absentKey(), future);
    assertThat(cache.asMap().computeIfAbsent(context.absentKey(), key -> null)).isEqualTo(future);
    future.completeExceptionally(new IllegalStateException());
    assertThat(context).stats().hits(1).misses(0).success(0).failures(1);
  }

  @ParameterizedTest
  @CacheSpec(stats = Stats.ENABLED, removalListener = { Listener.DISABLED, Listener.REJECTING })
  void computeIfAbsent_absent(AsyncCache<Int, Int> cache, CacheContext context) {
    var value = context.absentValue().toFuture();
    assertThat(cache.asMap().computeIfAbsent(context.absentKey(), key -> value)).isEqualTo(value);
    assertThat(context).stats().hits(0).misses(1).success(1).failures(0);

    assertThat(cache).containsEntry(context.absentKey(), value);
    assertThat(cache).hasSize(1 + context.original().size());
  }

  @Nested @Isolated
  final class IsolatedComputeIfAbsentTest {

    @ParameterizedTest
    @CacheSpec(population = Population.EMPTY, executor = CacheExecutor.DISCARDING)
    void computeIfAbsent_incomplete_null(
        AsyncCache<Int, @Nullable Int> cache, CacheContext context) {
      var computeThread = new AtomicReference<@Nullable Thread>();
      var future1 = new CompletableFuture<@Nullable Int>();
      var future2 = new CompletableFuture<@Nullable Int>();
      var threadState = EnumSet.of(BLOCKED, WAITING);
      cache.put(context.absentKey(), future1);
      var computeTask = CompletableFuture.runAsync(() -> {
        computeThread.set(Thread.currentThread());
        var result = cache.asMap().computeIfPresent(context.absentKey(), (k, f) -> {
          f.join();
          return future2;
        });
        assertThat(result).isNotNull();
      }, executor);
      await().until(() -> {
        var thread = computeThread.get();
        return (thread != null) && threadState.contains(thread.getState());
      });

      var computeIfAbsentThread = new AtomicReference<@Nullable Thread>();
      var computeIfAbsentTask = CompletableFuture.runAsync(() -> {
        computeIfAbsentThread.set(Thread.currentThread());
        var result = cache.synchronous().asMap()
            .computeIfAbsent(context.absentKey(), k -> context.absentValue());
        assertThat(result).isNotNull();
      }, executor);
      await().until(() -> {
        var thread = computeIfAbsentThread.get();
        return (thread != null) && threadState.contains(thread.getState());
      });
      future1.complete(null);

      // LocalAsyncCache attaches handleCompletion; LocalCache's notifyOnReplace attaches only when
      // a removal listener is present, so its dependent is absent when the listener is disabled.
      int minDependents = (context.removalListenerType() == Listener.DISABLED) ? 1 : 2;
      await().until(() -> future2.getNumberOfDependents() >= minDependents);

      future2.complete(null);
      await().until(() -> computeTask.isDone() && computeIfAbsentTask.isDone());
      assertThat(computeTask).succeedsWithNull();
      assertThat(computeIfAbsentTask).succeedsWithNull();
      assertThat(cache).containsEntry(context.absentKey(), context.absentValue());
    }
  }

  /* ---------------- computeIfPresent -------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void computeIfPresent_nullKey(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().computeIfPresent(nullKey(), (key, value) -> key.negate().toFuture()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void computeIfPresent_nullMappingFunction(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().computeIfPresent(Int.valueOf(1), nullBiFunction()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void computeIfPresent_nullValue(AsyncCache<Int, Int> cache, CacheContext context) {
    var removed = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      cache.asMap().computeIfPresent(key, (k, v) -> null);
      removed.put(key, requireNonNull(context.original().get(key)));
    }

    int count = context.firstMiddleLastKeys().size();
    assertThat(cache).hasSize(context.initialSize() - count);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(removed).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void computeIfPresent_recursive(AsyncCache<Int, Int> cache, CacheContext context) {
    // As we cannot provide immediate checking without an expensive solution, e.g. ThreadLocal,
    // instead we assert that a stack overflow error will occur to inform the developer (vs
    // a live-lock or deadlock alternative).
    var mappingFunction = new BiFunction<
        Int, CompletableFuture<Int>, @Nullable CompletableFuture<Int>>() {
      boolean recursed;

      @Override public @Nullable CompletableFuture<Int> apply(
          Int key, CompletableFuture<Int> value) {
        if (recursed) {
          throw ExpectedError.STACK_OVERFLOW;
        }
        recursed = true;
        return cache.asMap().computeIfPresent(key, this);
      }
    };
    assertThrows(StackOverflowError.class, () ->
        cache.asMap().computeIfPresent(context.firstKey(), mappingFunction));
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void computeIfPresent_pingpong(AsyncCache<Int, Int> cache, CacheContext context) {
    // As we cannot provide immediate checking without an expensive solution, e.g. ThreadLocal,
    // instead we assert that a stack overflow error will occur to inform the developer (vs
    // a live-lock or deadlock alternative).
    var mappingFunction = new BiFunction<
        Int, CompletableFuture<Int>, @Nullable CompletableFuture<Int>>() {
      int recursed;

      @Override public @Nullable CompletableFuture<Int> apply(
          Int key, CompletableFuture<Int> value) {
        if (++recursed == 2) {
          throw ExpectedError.STACK_OVERFLOW;
        }
        return cache.asMap().computeIfPresent(context.lastKey(), this);
      }
    };
    assertThrows(StackOverflowError.class, () ->
        cache.asMap().computeIfPresent(context.firstKey(), mappingFunction));
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void computeIfPresent_error(AsyncCache<Int, Int> cache, CacheContext context) {
    var expected = new IllegalStateException();
    var actual = assertThrows(IllegalStateException.class, () ->
        cache.asMap().computeIfPresent(context.firstKey(), (key, value) -> { throw expected; }));
    assertThat(actual).isSameInstanceAs(expected);
    assertThat(cache).containsExactlyEntriesIn(context.original());
    assertThat(context).stats().hits(0).misses(0).success(0).failures(0);

    var future = cache.asMap().computeIfPresent(
        context.firstKey(), (k, v) -> k.negate().toFuture());
    assertThat(future).succeedsWith(context.firstKey().negate());
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void computeIfPresent_throwsCheckedException(AsyncCache<Int, Int> cache, CacheContext context) {
    var expected = new IOException();
    var actual = assertThrows(IOException.class, () -> cache.asMap().computeIfPresent(
        context.firstKey(), (key, value) -> { throw uncheckedThrow(expected); }));
    assertThat(actual).isSameInstanceAs(expected);
    assertThat(cache).containsExactlyEntriesIn(context.original());
    assertThat(context).stats().hits(0).misses(0).success(0).failures(0);
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void computeIfPresent_absent(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().computeIfPresent(context.absentKey(), (key, value) -> value)).isNull();
    assertThat(cache).doesNotContainKey(context.absentKey());
    assertThat(cache).hasSize(context.initialSize());
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void computeIfPresent_present_sameValue(AsyncCache<Int, Int> cache, CacheContext context) {
    var replaced = new HashMap<Int, CompletableFuture<Int>>();
    for (Int key : context.firstMiddleLastKeys()) {
      var value = intern(new Int(context.original().get(key))).toFuture();
      assertThat(cache.asMap().computeIfPresent(key, (k, v) -> value)).isSameInstanceAs(value);
      replaced.put(key, value);
    }
    int count = context.firstMiddleLastKeys().size();
    assertThat(context).stats().hits(0).misses(0).success(count).failures(0);

    assertThat(cache).hasSize(context.initialSize());
    assertThat(cache.asMap()).containsAtLeastEntriesIn(replaced);
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(Maps.transformValues(replaced, CompletableFuture::join))
        .exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void computeIfPresent_present_sameInstance(
      AsyncCache<Int, Int> cache, CacheContext context) {
    for (Int key : context.firstMiddleLastKeys()) {
      var value = requireNonNull(cache.asMap().get(key));
      assertThat(cache.asMap().computeIfPresent(key, (k, v) -> value)).isSameInstanceAs(value);
    }
    assertThat(context).stats().hits(0).misses(0).success(0).failures(0);
    assertThat(context).removalNotifications().isEmpty();
    assertThat(cache).hasSize(context.initialSize());
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void computeIfPresent_present_differentValue(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      var value = key.toFuture();
      replaced.put(key, requireNonNull(context.original().get(key)));
      assertThat(cache.asMap().computeIfPresent(key, (k, v) -> value)).isEqualTo(value);
    }
    int count = context.firstMiddleLastKeys().size();
    assertThat(context).stats().hits(0).misses(0).success(count).failures(0);

    for (Int key : context.firstMiddleLastKeys()) {
      assertThat(cache).containsEntry(key, key);
    }
    assertThat(cache).hasSize(context.initialSize());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, keys = ReferenceType.STRONG)
  void computeIfPresent_present_callerKey(AsyncCache<Int, Int> cache, CacheContext context) {
    // The async view routes the caller's key instance (not the equal-but-distinct stored one) to
    // the remapping function, matching the synchronous view and CHM
    var received = new Int[1];
    var caller = new Int(context.absentKey());
    cache.asMap().put(context.absentKey(), context.absentKey().toFuture());
    cache.asMap().computeIfPresent(caller, (key, future) -> {
      received[0] = key;
      return context.absentValue().toFuture();
    });
    assertThat(received[0]).isSameInstanceAs(caller);
  }

  /* ---------------- compute -------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void compute_nullKey(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().compute(nullKey(), (key, value) -> key.negate().toFuture()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void compute_nullMappingFunction(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().compute(Int.valueOf(1), nullBiFunction()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void compute_remove(AsyncCache<Int, Int> cache, CacheContext context) {
    var removed = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      assertThat(cache.asMap().compute(key, (k, v) -> null)).isNull();
      removed.put(key, requireNonNull(context.original().get(key)));
    }

    int count = context.firstMiddleLastKeys().size();
    assertThat(cache).hasSize(context.initialSize() - count);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(removed).exclusively();
  }

  @CacheSpec
  @ParameterizedTest
  void compute_recursive(AsyncCache<Int, Int> cache, CacheContext context) {
    var mappingFunction = new BiFunction<Int, @Nullable CompletableFuture<Int>,
        @Nullable CompletableFuture<Int>>() {
      @Override public @Nullable CompletableFuture<Int> apply(
          Int key, @Nullable CompletableFuture<Int> value) {
        return cache.asMap().compute(key, this);
      }
    };
    var error = assertThrows(Throwable.class,
        () -> cache.asMap().compute(context.absentKey(), mappingFunction));
    assertThat(error.getClass()).isAnyOf(StackOverflowError.class, IllegalStateException.class);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY)
  void compute_pingpong(AsyncCache<Int, Int> cache) {
    var key1 = Int.valueOf(1);
    var key2 = Int.valueOf(2);
    var mappingFunction = new BiFunction<Int, @Nullable CompletableFuture<Int>,
        @Nullable CompletableFuture<Int>>() {
      @Override public @Nullable CompletableFuture<Int> apply(
          Int key, @Nullable CompletableFuture<Int> value) {
        return cache.asMap().compute(key.equals(key1) ? key2 : key1, this);
      }
    };
    var error = assertThrows(Throwable.class, () -> cache.asMap().compute(key1, mappingFunction));
    assertThat(error.getClass()).isAnyOf(StackOverflowError.class, IllegalStateException.class);
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void compute_error(AsyncCache<Int, Int> cache, CacheContext context) {
    var expected = new IllegalStateException();
    var actual = assertThrows(IllegalStateException.class, () ->
        cache.asMap().compute(context.absentKey(), (key, value) -> { throw expected; }));

    assertThat(expected).isSameInstanceAs(actual);
    assertThat(cache).containsExactlyEntriesIn(context.original());
    assertThat(context).stats().hits(0).misses(0).success(0).failures(0);

    var future = context.absentKey().negate().toFuture();
    assertThat(cache.asMap().compute(context.absentKey(), (k, v) -> future)).isEqualTo(future);
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void compute_throwsCheckedException(AsyncCache<Int, Int> cache, CacheContext context) {
    var expected = new IOException();
    var actual = assertThrows(IOException.class, () -> cache.asMap().compute(
        context.absentKey(), (key, value) -> { throw uncheckedThrow(expected); }));
    assertThat(actual).isSameInstanceAs(expected);
    assertThat(cache).containsExactlyEntriesIn(context.original());
    assertThat(context).stats().hits(0).misses(0).success(0).failures(0);
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void compute_absent_nullValue(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().compute(context.absentKey(), (key, value) -> null)).isNull();
    assertThat(cache).doesNotContainKey(context.absentKey());
    assertThat(cache).hasSize(context.initialSize());
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void compute_absent(AsyncCache<Int, Int> cache, CacheContext context) {
    var value = context.absentValue().toFuture();
    assertThat(cache.asMap().compute(context.absentKey(), (k, v) -> value)).isEqualTo(value);
    assertThat(context).stats().hits(0).misses(0).success(1).failures(0);
    assertThat(cache).containsEntry(context.absentKey(), value);
    assertThat(cache).hasSize(1 + context.initialSize());
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void compute_sameValue(AsyncCache<Int, Int> cache, CacheContext context) {
    var replaced = new HashMap<Int, CompletableFuture<Int>>();
    for (Int key : context.firstMiddleLastKeys()) {
      var value = intern(new Int(context.original().get(key))).toFuture();
      assertThat(cache.asMap().compute(key, (k, v) -> value)).isSameInstanceAs(value);
      replaced.put(key, value);
    }
    int count = context.firstMiddleLastKeys().size();
    assertThat(context).stats().hits(0).misses(0).success(count).failures(0);

    assertThat(cache).hasSize(context.initialSize());
    assertThat(cache.asMap()).containsAtLeastEntriesIn(replaced);
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(Maps.transformValues(replaced, CompletableFuture::join))
        .exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void compute_sameInstance(AsyncCache<Int, Int> cache, CacheContext context) {
    for (Int key : context.firstMiddleLastKeys()) {
      var value = requireNonNull(cache.asMap().get(key));
      assertThat(cache.asMap().compute(key, (k, v) -> value)).isSameInstanceAs(value);
    }
    assertThat(context).stats().hits(0).misses(0).success(0).failures(0);

    for (Int key : context.firstMiddleLastKeys()) {
      Int value = requireNonNull(context.original().get(key));
      assertThat(cache).containsEntry(key, value);
    }
    assertThat(cache).hasSize(context.initialSize());
    assertThat(context).removalNotifications().isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, stats = Stats.ENABLED)
  void compute_sameInstance_completionRecordedOnce(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<Int>();
    assertThat(cache.asMap().compute(context.absentKey(),
        (k, v) -> future)).isSameInstanceAs(future);
    assertThat(cache.asMap().compute(context.absentKey(),
        (k, v) -> future)).isSameInstanceAs(future);

    future.complete(context.absentValue());
    assertThat(cache.asMap().get(context.absentKey())).succeedsWith(context.absentValue());
    assertThat(context).stats().hits(0).misses(0).success(1).failures(0);
    assertThat(context).removalNotifications().isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void compute_differentValue(AsyncCache<Int, Int> cache, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      var value = key.toFuture();
      assertThat(cache.asMap().compute(key, (k, v) -> value)).isEqualTo(value);
      replaced.put(key, requireNonNull(context.original().get(key)));
    }
    int count = context.firstMiddleLastKeys().size();
    assertThat(context).stats().hits(0).misses(0).success(count).failures(0);

    for (Int key : context.firstMiddleLastKeys()) {
      assertThat(cache).containsEntry(key, key);
    }
    assertThat(cache).hasSize(context.initialSize());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, keys = ReferenceType.STRONG)
  void compute_present_callerKey(AsyncCache<Int, Int> cache, CacheContext context) {
    // The async view routes the caller's key instance (not the equal-but-distinct stored one) to
    // the remapping function, matching the synchronous view and CHM
    var received = new Int[1];
    var caller = new Int(context.absentKey());
    cache.asMap().put(context.absentKey(), context.absentKey().toFuture());
    cache.asMap().compute(caller, (key, future) -> {
      received[0] = key;
      return context.absentValue().toFuture();
    });
    assertThat(received[0]).isSameInstanceAs(caller);
  }

  /* ---------------- merge -------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void merge_nullKey(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().merge(nullKey(), Int.valueOf(-1).toFuture(), (oldValue, value) -> value));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void merge_nullValue(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().merge(Int.valueOf(1), nullFuture(), (oldValue, value) -> null));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void merge_nullMappingFunction(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().merge(Int.valueOf(1), Int.valueOf(1).toFuture(), nullBiFunction()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void merge_remove(AsyncCache<Int, Int> cache, CacheContext context) {
    var removed = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      var value = requireNonNull(cache.asMap().get(key));
      assertThat(cache.asMap().merge(key, value, (oldValue, v) -> null)).isNull();
      removed.put(key, requireNonNull(context.original().get(key)));
    }
    int count = context.firstMiddleLastKeys().size();
    assertThat(cache).hasSize(context.initialSize() - count);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(removed).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void merge_recursive(AsyncCache<Int, Int> cache, CacheContext context) {
    var mappingFunction =
        new BiFunction<CompletableFuture<Int>, CompletableFuture<Int>,
            @Nullable CompletableFuture<Int>>() {
          boolean recursed;

          @Override public @Nullable CompletableFuture<Int> apply(
              CompletableFuture<Int> oldValue, CompletableFuture<Int> value) {
            if (recursed) {
              throw ExpectedError.STACK_OVERFLOW;
            }
            recursed = true;
            return cache.asMap().merge(context.firstKey(), oldValue, this);
          }
        };
    var firstValue = requireNonNull(cache.asMap().get(context.firstKey()));
    assertThrows(StackOverflowError.class, () ->
        cache.asMap().merge(context.firstKey(), firstValue, mappingFunction));
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void merge_pingpong(AsyncCache<Int, Int> cache, CacheContext context) {
    // As we cannot provide immediate checking without an expensive solution, e.g. ThreadLocal,
    // instead we assert that a stack overflow error will occur to inform the developer (vs
    // a live-lock or deadlock alternative).
    var mappingFunction =
        new BiFunction<CompletableFuture<Int>, CompletableFuture<Int>,
            @Nullable CompletableFuture<Int>>() {
          int recursed;

          @Override public @Nullable CompletableFuture<Int> apply(
              CompletableFuture<Int> oldValue, CompletableFuture<Int> value) {
            if (++recursed == 2) {
              throw ExpectedError.STACK_OVERFLOW;
            }
            var lastValue = requireNonNull(cache.asMap().get(context.lastKey()));
            return cache.asMap().merge(context.lastKey(), lastValue, this);
          }
        };
    var value = requireNonNull(cache.asMap().get(context.firstKey()));
    assertThrows(StackOverflowError.class, () ->
        cache.asMap().merge(context.firstKey(), value, mappingFunction));
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void merge_error(AsyncCache<Int, Int> cache, CacheContext context) {
    var key = context.firstKey();
    var future = key.toFuture();
    var expected = new IllegalStateException();
    var actual = assertThrows(IllegalStateException.class, () ->
        cache.asMap().merge(key, future, (oldValue, value) -> { throw expected; }));
    assertThat(actual).isSameInstanceAs(expected);
    assertThat(cache).containsExactlyEntriesIn(context.original());
    assertThat(context).stats().hits(0).misses(0).success(0).failures(0);

    var result = cache.asMap().merge(context.firstKey(), future,
        (oldValue, value) -> context.absentValue().toFuture());
    assertThat(result).succeedsWith(context.absentValue());
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void merge_throwsCheckedException(AsyncCache<Int, Int> cache, CacheContext context) {
    var key = context.firstKey();
    var expected = new IOException();
    var actual = assertThrows(IOException.class, () -> cache.asMap().merge(
        key, key.toFuture(), (oldValue, value) -> { throw uncheckedThrow(expected); }));
    assertThat(actual).isSameInstanceAs(expected);
    assertThat(cache).containsExactlyEntriesIn(context.original());
    assertThat(context).stats().hits(0).misses(0).success(0).failures(0);
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void merge_absent(AsyncCache<Int, Int> cache, CacheContext context) {
    var absent = context.absentValue().toFuture();
    var result = cache.asMap().merge(context.absentKey(), absent, (oldValue, value) -> value);
    assertThat(result).isEqualTo(absent);
    assertThat(cache).containsEntry(context.absentKey(), absent);
    assertThat(cache).hasSize(1 + context.initialSize());
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void merge_sameValue(AsyncCache<Int, Int> cache, CacheContext context) {
    var replaced = new HashMap<Int, CompletableFuture<Int>>();
    for (Int key : context.firstMiddleLastKeys()) {
      var value = requireNonNull(cache.asMap().get(key)).thenApply(Int::new);
      var result = cache.asMap().merge(key, key.negate().toFuture(), (oldValue, v) -> value);
      assertThat(result).isSameInstanceAs(value);
      replaced.put(key, value);
    }
    int count = context.firstMiddleLastKeys().size();
    assertThat(context).stats().hits(0).misses(0).success(count).failures(0);

    assertThat(cache).hasSize(context.initialSize());
    assertThat(cache.asMap()).containsAtLeastEntriesIn(replaced);
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(Maps.transformValues(replaced, CompletableFuture::join))
        .exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void merge_sameInstance(AsyncCache<Int, Int> cache, CacheContext context) {
    for (Int key : context.firstMiddleLastKeys()) {
      var value = requireNonNull(cache.asMap().get(key));
      var result = cache.asMap().merge(key, key.negate().toFuture(), (oldValue, v) -> value);
      assertThat(result).isSameInstanceAs(value);
    }
    assertThat(context).stats().hits(0).misses(0).success(0).failures(0);

    for (Int key : context.firstMiddleLastKeys()) {
      Int value = requireNonNull(context.original().get(key));
      assertThat(cache).containsEntry(key, value);
    }
    assertThat(cache).hasSize(context.initialSize());
    assertThat(context).removalNotifications().isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void merge_differentValue(AsyncCache<Int, Int> cache, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    Int mergedValue = context.absentValue();
    for (Int key : context.firstMiddleLastKeys()) {
      var result = cache.asMap().merge(key, key.toFuture(),
          (oldValue, v) -> mergedValue.toFuture());
      assertThat(result).succeedsWith(mergedValue);
      replaced.put(key, requireNonNull(context.original().get(key)));
    }
    int count = context.firstMiddleLastKeys().size();
    assertThat(context).stats().hits(0).misses(0).success(count).failures(0);

    for (Int key : context.firstMiddleLastKeys()) {
      assertThat(cache).containsEntry(key, mergedValue);
    }
    assertThat(cache).hasSize(context.initialSize());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  /* ---------------- equals / hashCode -------------- */

  @CheckNoStats
  @ParameterizedTest
  @SuppressFBWarnings("EC_NULL_ARG")
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void equals_null(AsyncCache<Int, Int> cache) {
    assertThat(cache.asMap().equals(null)).isFalse();
  }

  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("SelfEquals")
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void equals_self(AsyncCache<Int, Int> cache) {
    assertThat(cache.asMap().equals(cache.asMap())).isTrue();
  }

  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("SelfEquals")
  @CacheSpec(population = Population.FULL,
      expireAfterWrite = Expire.ONE_MINUTE, removalListener = Listener.DISABLED)
  void equals_self_expired(AsyncCache<Int, Int> cache, CacheContext context) {
    // Reflexivity must hold even with an expired-but-unreaped entry, which the delegated
    // cache().equals would otherwise treat as unequal
    context.ticker().advance(Duration.ofMinutes(2));
    var view = cache.asMap();
    assertThat(view.equals(view)).isTrue();
  }

  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("unlikely-arg-type")
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void equals(AsyncCache<Int, Int> cache, CacheContext context) {
    var map = ImmutableMap.copyOf(cache.asMap());
    assertThat(cache.asMap().equals(map)).isTrue();
    assertThat(map.equals(cache.asMap())).isTrue();

    var absent = Maps.toMap(context.absentKeys(), CompletableFuture::completedFuture);
    assertThat(cache.asMap().equals(absent)).isFalse();
    assertThat(absent.equals(cache.asMap())).isFalse();

    if (!cache.asMap().isEmpty()) {
      var other = Maps.toMap(cache.asMap().keySet(), CompletableFuture::completedFuture);
      assertThat(cache.asMap().equals(other)).isFalse();
      assertThat(other.equals(cache.asMap())).isFalse();
    }
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void hashCode(AsyncCache<Int, Int> cache) {
    assertThat(cache.asMap().hashCode()).isEqualTo(ImmutableMap.copyOf(cache.asMap()).hashCode());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void hashCode_self(AsyncCache<Int, Int> cache) {
    assertThat(cache.asMap().hashCode()).isEqualTo(cache.asMap().hashCode());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void equalsAndHashCodeFail_empty(AsyncCache<Int, Int> cache) {
    var other = Map.of(Int.valueOf(1), Int.futureOf(-1),
        Int.valueOf(2), Int.futureOf(-2), Int.valueOf(3), Int.futureOf(-3));
    assertThat(cache.asMap().equals(other)).isFalse();
    assertThat(other.equals(cache.asMap())).isFalse();
    assertThat(cache.asMap().hashCode()).isNotEqualTo(other.hashCode());
  }

  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("unlikely-arg-type")
  @CacheSpec(population = Population.FULL,
      removalListener = {Listener.DISABLED, Listener.REJECTING})
  void equals_incompatibleKeyType(AsyncCache<Int, Int> cache) {
    // A same-size foreign map whose get() rejects our key type must compare unequal, not
    // propagate the exception, matching ConcurrentHashMap and AbstractMap (JDK-8372256)
    @Var int i = 0;
    var incompatible = new TreeMap<Object, CompletableFuture<Int>>();
    for (var value : cache.asMap().values()) {
      incompatible.put("caffeine" + i++, value);
    }
    assertThat(cache.asMap().equals(incompatible)).isFalse();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void equalsAndHashCodeFail_present(AsyncCache<Int, Int> cache) {
    var other = Map.of(Int.valueOf(1), Int.futureOf(-1),
        Int.valueOf(2), Int.futureOf(-2), Int.valueOf(3), Int.futureOf(-3));
    assertThat(cache.asMap().equals(other)).isFalse();
    assertThat(other.equals(cache.asMap())).isFalse();
    assertThat(cache.asMap().hashCode()).isNotEqualTo(other.hashCode());

    var empty = Map.of();
    assertThat(cache.asMap().equals(empty)).isFalse();
    assertThat(empty.equals(cache.asMap())).isFalse();
    assertThat(cache.asMap().hashCode()).isNotEqualTo(empty.hashCode());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, keys = ReferenceType.STRONG, maximumSize = Maximum.FULL,
      weigher = CacheWeigher.MOCKITO, expiry = CacheExpiry.MOCKITO, expiryTime = Expire.FOREVER)
  void merge_present_callerKey(AsyncCache<Int, Int> cache, CacheContext context) {
    // merge's remapping function is value-only (no key), but the async operation still routes the
    // caller's key to the weigher and Expiry
    when(context.weigher().weigh(any(), any())).thenReturn(1);
    when(context.expiry().expireAfterCreate(any(), any(), anyLong())).thenReturn(Long.MAX_VALUE);
    when(context.expiry().expireAfterUpdate(any(), any(), anyLong(), anyLong()))
        .thenReturn(Long.MAX_VALUE);

    var caller = new Int(context.absentKey());
    cache.asMap().put(context.absentKey(), context.absentKey().toFuture());
    cache.asMap().merge(caller, context.absentValue().toFuture(), (oldValue, value) -> value);

    // The async view re-weighs on completion, so the weigher sees the caller's key more than once.
    verify(context.weigher(), atLeastOnce()).weigh(same(caller), any());
    verify(context.expiry(), atLeastOnce())
        .expireAfterUpdate(same(caller), any(), anyLong(), anyLong());
  }

  /* ---------------- toString -------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void toString(AsyncCache<Int, Int> cache) {
    var copy = ImmutableMap.copyOf(cache.asMap());
    assertThat(parseToString(cache.asMap())).containsExactlyEntriesIn(parseToString(copy));
  }

  private static Map<String, String> parseToString(Map<Int, CompletableFuture<Int>> map) {
    return Splitter.on(',').trimResults().omitEmptyStrings().withKeyValueSeparator("=")
        .split(map.toString().replaceAll("[{}]", ""));
  }

  /* ---------------- Key Set -------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void keySet_toArray_null(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.asMap().keySet().toArray(nullArray()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void keySet_toArray(AsyncCache<Int, Int> cache, CacheContext context) {
    var ints = cache.asMap().keySet().toArray(new Int[0]);
    assertThat(ints).asList().containsExactlyElementsIn(context.original().keySet());

    var array = cache.asMap().keySet().toArray();
    assertThat(array).asList().containsExactlyElementsIn(context.original().keySet());

    var func = cache.asMap().keySet().toArray(Int[]::new);
    assertThat(func).asList().containsExactlyElementsIn(context.original().keySet());
  }

  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("RedundantCollectionOperation")
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void keySet_contains_absent(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().keySet().contains(context.absentKey())).isFalse();
  }

  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("RedundantCollectionOperation")
  @CacheSpec(population = Population.FULL,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void keySet_contains_present(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().keySet().contains(context.firstKey())).isTrue();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void keySet_whenEmpty(AsyncCache<Int, Int> cache) {
    assertThat(cache.asMap().keySet()).isExhaustivelyEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySet_addNotSupported(AsyncCache<Int, Int> cache) {
    assertThrows(UnsupportedOperationException.class, () ->
        cache.asMap().keySet().add(Int.valueOf(1)));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("RedundantCollectionOperation")
  void keySet_clear(AsyncCache<Int, Int> cache, CacheContext context) {
    cache.asMap().keySet().clear();
    assertThat(cache).isEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySet_removeAll_null(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().keySet().removeAll(nullCollection()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySet_removeAll_nullKey(AsyncCache<Int, Int> cache, CacheContext context) {
    cache.asMap().keySet().removeAll(Collections.singletonList(null));
    assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySet_removeAll_none_empty(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().keySet().removeAll(Set.<Int>of())).isFalse();
    assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySet_removeAll_none_populated(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().keySet().removeAll(Set.of(context.absentKey()))).isFalse();
    assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void keySet_removeAll_partial(AsyncCache<Int, Int> cache, CacheContext context) {
    var expected = new HashMap<>(context.original());
    expected.keySet().removeAll(context.firstMiddleLastKeys());
    assertThat(cache.asMap().keySet().removeAll(context.firstMiddleLastKeys())).isTrue();
    assertThat(cache.synchronous().asMap()).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(Maps.toMap(context.firstMiddleLastKeys(),
            key -> requireNonNull(context.original().get(key))))
        .exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void keySet_removeAll_all(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().keySet().removeAll(context.original().keySet())).isTrue();
    assertThat(cache).isEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void keySet_removeAll_self(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().keySet().removeAll(cache.asMap().keySet())).isTrue();
    assertThat(cache).isEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL, keys = ReferenceType.STRONG)
  void keySet_removeAll_byCollection(AsyncCache<Int, Int> cache, CacheContext context) {
    var delegate = Sets.union(context.original().keySet(), context.absentKeys());
    Collection<Int> keys = Mockito.mock();
    when(keys.iterator()).thenReturn(delegate.iterator());

    assertThat(cache.asMap().keySet().removeAll(keys)).isTrue();
    verify(keys).iterator();
    verifyNoMoreInteractions(keys);
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL, keys = ReferenceType.STRONG)
  void keySet_removeAll_bySet(AsyncCache<Int, Int> cache, CacheContext context) {
    var delegate = Sets.union(context.original().keySet(), context.absentKeys());
    Set<Int> keys = Mockito.mock();
    when(keys.size()).thenReturn(delegate.size());
    when(keys.contains(any())).then(invocation -> delegate.contains(invocation.getArgument(0)));

    assertThat(cache.asMap().keySet().removeAll(keys)).isTrue();
    verify(keys).size();
    verify(keys, times(context.original().size())).contains(any());
    verifyNoMoreInteractions(keys);
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL, keys = ReferenceType.WEAK)
  void keySet_removeAll_byIdentity(AsyncCache<Int, Int> cache, CacheContext context) {
    // For weak keys the cache compares by identity so removeAll must iterate the cache to use the
    // stored key reference. The singleton input forces the AbstractSet.removeAll size optimization
    // into iterating the user supplied collection that path calls remove(distinctKey), which would
    // miss by identity.
    var original = context.firstKey();
    var distinctKey = new Int(original.intValue());
    assertThat(cache.asMap().keySet().removeAll(Set.of(distinctKey))).isTrue();
    assertThat(cache.asMap()).doesNotContainKey(original);
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("RedundantCollectionOperation")
  void keySet_remove_null(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () -> cache.asMap().keySet().remove(null));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("RedundantCollectionOperation")
  void keySet_remove_none(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().keySet().remove(context.absentKey())).isFalse();
    assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  @SuppressWarnings("RedundantCollectionOperation")
  void keySet_remove(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().keySet().remove(context.firstKey())).isTrue();
    var expected = new HashMap<>(context.original());
    expected.remove(context.firstKey());
    assertThat(cache.synchronous().asMap()).isEqualTo(expected);
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySet_removeIf_null(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().keySet().removeIf(nullPredicate()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySet_removeIf_none(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().keySet().removeIf(v -> false)).isFalse();
    assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySet_removeIf_partial(AsyncCache<Int, Int> cache, CacheContext context) {
    Predicate<Int> isEven = key -> (key.intValue() % 2) == 0;
    var expected = new HashMap<>(context.original());
    expected.keySet().removeIf(isEven);

    boolean removedIfEven = cache.asMap().keySet().removeIf(isEven);
    assertThat(removedIfEven).isEqualTo(expected.size() < context.original().size());
    assertThat(cache.synchronous().asMap()).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(Maps.filterKeys(context.original(), isEven::test)).exclusively();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySet_removeIf_all(AsyncCache<Int, Int> cache, CacheContext context) {
    if (context.population() == Population.EMPTY) {
      assertThat(cache.asMap().keySet().removeIf(v -> true)).isFalse();
      assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
      assertThat(context).removalNotifications().isEmpty();
    } else {
      assertThat(cache.asMap().keySet().removeIf(v -> true)).isTrue();
      assertThat(cache).isEmpty();
      assertThat(context).removalNotifications().withCause(EXPLICIT).contains(context.original());
    }
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySet_retainAll_null(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().keySet().retainAll(nullCollection()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySet_retainAll_nullKey(AsyncCache<Int, Int> cache) {
    cache.asMap().keySet().retainAll(Collections.singletonList(null));
    assertThat(cache).isEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySet_retainAll_none_empty(AsyncCache<Int, Int> cache, CacheContext context) {
    boolean modified = cache.asMap().keySet().retainAll(Set.of());
    assertThat(cache).isEmpty();
    if (context.original().isEmpty()) {
      assertThat(modified).isFalse();
      assertThat(context).removalNotifications().isEmpty();
    } else {
      assertThat(modified).isTrue();
      assertThat(context).removalNotifications().withCause(EXPLICIT)
          .contains(context.original()).exclusively();
    }
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void keySet_retainAll_none_populated(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().keySet().retainAll(Set.of(context.absentKey()))).isTrue();
    assertThat(cache).isEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void keySet_retainAll_partial(AsyncCache<Int, Int> cache, CacheContext context) {
    var expected = new HashMap<>(cache.asMap());
    expected.keySet().removeAll(context.firstMiddleLastKeys());

    assertThat(cache.asMap().keySet().retainAll(expected.keySet())).isTrue();
    assertThat(cache.asMap()).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(Maps.toMap(context.firstMiddleLastKeys(),
            key -> requireNonNull(context.original().get(key))))
        .exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void keySet_retainAll_all(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().keySet().retainAll(context.original().keySet())).isFalse();
    assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void keySet_retainAll_self(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().keySet().retainAll(cache.asMap().keySet())).isFalse();
    assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("SuspiciousMethodCalls")
  void keySet(AsyncCache<Int, Int> cache, CacheContext context) {
    var keys = cache.asMap().keySet();
    assertThat(keys).doesNotContain(new Object());
    assertThat(keys.remove(new Object())).isFalse();
    assertThat(keys).hasSize(context.initialSize());
    for (Int key : Set.copyOf(keys)) {
      assertThat(keys).contains(key);
      assertThat(keys.remove(key)).isTrue();
      assertThat(keys.remove(key)).isFalse();
      assertThat(keys).doesNotContain(key);
    }
    assertThat(cache).isEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySet_iterator(AsyncCache<Int, Int> cache, CacheContext context) {
    @Var int count = 0;
    for (var i = cache.asMap().keySet().iterator(); i.hasNext();) {
      assertThat(cache).containsKey(i.next());
      count++;
      i.remove();
    }
    assertThat(cache).isEmpty();
    assertThat(count).isEqualTo(context.initialSize());
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void keyIterator_noElement(AsyncCache<Int, Int> cache) {
    assertThrows(IllegalStateException.class, () -> cache.asMap().keySet().iterator().remove());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void keyIterator_noMoreElements(AsyncCache<Int, Int> cache) {
    assertThrows(NoSuchElementException.class, () -> cache.asMap().keySet().iterator().next());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySpliterator_forEachRemaining_null(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().keySet().spliterator().forEachRemaining(nullConsumer()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySpliterator_forEachRemaining(AsyncCache<Int, Int> cache, CacheContext context) {
    int[] count = new int[1];
    cache.asMap().keySet().spliterator().forEachRemaining(key -> count[0]++);
    assertThat(count[0]).isEqualTo(context.initialSize());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySpliterator_tryAdvance_null(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().keySet().spliterator().tryAdvance(nullConsumer()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySpliterator_tryAdvance(AsyncCache<Int, Int> cache, CacheContext context) {
    var spliterator = cache.asMap().keySet().spliterator();
    var consumed = new LinkedHashSet<Int>();
    @Var int advanced = 0;
    for (;;) {
      boolean remaining = spliterator.tryAdvance(key -> {
        assertThat(cache).containsKey(key);
        consumed.add(key);
      });
      if (remaining) {
        advanced++;
      } else {
        break;
      }
    }
    assertThat(advanced).isEqualTo(context.initialSize());
    assertThat(consumed).containsExactlyElementsIn(context.original().keySet());
  }

  @CacheSpec
  @ParameterizedTest
  void keySpliterator_tryAdvance_incomplete(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<Int>();
    var consumed = new LinkedHashSet<Int>();
    @Var int advanced = 0;
    for (var key : context.absentKeys()) {
      cache.put(key, future);
    }
    var spliterator = cache.synchronous().asMap().keySet().spliterator();
    for (;;) {
      boolean remaining = spliterator.tryAdvance(key -> {
        assertThat(cache).containsKey(key);
        consumed.add(key);
      });
      if (remaining) {
        advanced++;
      } else {
        break;
      }
    }
    future.complete(context.absentValue());
    assertThat(advanced).isEqualTo(context.initialSize());
    assertThat(consumed).containsExactlyElementsIn(context.original().keySet());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySpliterator_trySplit(AsyncCache<Int, Int> cache, CacheContext context) {
    var spliterator = cache.asMap().keySet().spliterator();
    var other = firstNonNull(spliterator.trySplit(), Spliterators.emptySpliterator());

    var consumed = new ArrayList<Object>();
    spliterator.forEachRemaining(consumed::add);
    other.forEachRemaining(consumed::add);
    assertThat(consumed).containsExactlyElementsIn(context.original().keySet());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySpliterator_estimateSize(AsyncCache<Int, Int> cache, CacheContext context) {
    var spliterator = cache.asMap().keySet().spliterator();
    assertThat(spliterator.estimateSize()).isEqualTo(context.initialSize());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySpliterator_characteristics(AsyncCache<Int, Int> cache) {
    var spliterator = cache.asMap().keySet().spliterator();
    assertThat(spliterator.characteristics()).isEqualTo(DISTINCT | NONNULL | CONCURRENT);
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("SimplifyStreamApiCallChains")
  void keyStream_toArray(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().keySet().stream().toArray(Int[]::new)).asList()
        .containsExactlyElementsIn(context.original().keySet());
  }

  @CacheSpec
  @ParameterizedTest
  @SuppressWarnings("SimplifyStreamApiCallChains")
  void keyStream_toArray_async_incomplete(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<@Nullable Int>();
    var expected = new ImmutableList.Builder<Int>()
        .addAll(cache.asMap().keySet())
        .add(context.absentKey())
        .build();
    cache.put(context.absentKey(), future);
    assertThat(cache.asMap().keySet().stream().toArray(Int[]::new)).asList()
        .containsExactlyElementsIn(expected);
    future.complete(null);
  }

  /* ---------------- Values -------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void values_toArray_null(AsyncCache<Int, Int> cache) {
    CompletableFuture<Int>[] array = nullRef();
    assertThrows(NullPointerException.class, () -> cache.asMap().values().toArray(array));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void values_toArray(AsyncCache<Int, Int> cache, CacheContext context) {
    var futures = cache.asMap().values().toArray(new CompletableFuture<?>[0]);
    var values1 = Arrays.stream(futures)
        .map(future -> requireNonNull(future.join())).collect(toImmutableList());
    assertThat(values1).containsExactlyElementsIn(context.original().values());

    var array = cache.asMap().values().toArray();
    var values2 = Arrays.stream(array)
        .map(element -> requireNonNull(((CompletableFuture<?>) requireNonNull(element)).join()))
        .collect(toImmutableList());
    assertThat(values2).containsExactlyElementsIn(context.original().values());

    var func = cache.asMap().values().toArray(CompletableFuture<?>[]::new);
    var values3 = Arrays.stream(func)
        .map(future -> requireNonNull(future.join())).collect(toImmutableList());
    assertThat(values3).containsExactlyElementsIn(context.original().values());
  }

  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings({"CollectionUndefinedEquality", "RedundantCollectionOperation"})
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void values_contains_absent(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().values().contains(context.absentValue().toFuture())).isFalse();
  }

  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings({"CollectionUndefinedEquality", "RedundantCollectionOperation"})
  @CacheSpec(population = Population.FULL,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void values_contains_present(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().values().contains(cache.asMap().get(context.firstKey()))).isTrue();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void values_empty(AsyncCache<Int, Int> cache) {
    assertThat(cache.asMap().values()).isExhaustivelyEmpty();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void values_addNotSupported(AsyncCache<Int, Int> cache) {
    assertThrows(UnsupportedOperationException.class, () ->
        cache.asMap().values().add(Int.valueOf(1).toFuture()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("RedundantCollectionOperation")
  void values_clear(AsyncCache<Int, Int> cache, CacheContext context) {
    cache.asMap().values().clear();
    assertThat(cache).isEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("CollectionUndefinedEquality")
  void values_removeAll_null(AsyncCache<Int, Int> cache) {
    Collection<CompletableFuture<Int>> values = nullRef();
    assertThrows(NullPointerException.class, () -> cache.asMap().values().removeAll(values));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("CollectionUndefinedEquality")
  void values_removeAll_nullValue(AsyncCache<Int, Int> cache, CacheContext context) {
    cache.asMap().values().removeAll(Collections.singletonList(null));
    assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("CollectionUndefinedEquality")
  void values_removeAll_none_empty(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().values().removeAll(Set.of())).isFalse();
    assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("CollectionUndefinedEquality")
  void values_removeAll_none_populated(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().values().removeAll(
        Set.of(context.absentValue().toFuture()))).isFalse();
    assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  @SuppressWarnings("CollectionUndefinedEquality")
  void values_removeAll_partial(AsyncCache<Int, Int> cache, CacheContext context) {
    var expected = new HashMap<>(context.original());
    expected.keySet().removeAll(context.firstMiddleLastKeys());
    var removed = Maps.toMap(context.firstMiddleLastKeys(),
        key -> requireNonNull(cache.asMap().get(key)));

    assertThat(cache.asMap().values().removeAll(removed.values())).isTrue();
    assertThat(cache.synchronous().asMap()).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(Maps.toMap(context.firstMiddleLastKeys(),
            key -> requireNonNull(context.original().get(key))))
        .exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  @SuppressWarnings("CollectionUndefinedEquality")
  void values_removeAll_all(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().values().removeAll(List.copyOf(cache.asMap().values()))).isTrue();
    assertThat(cache).isEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  @SuppressWarnings("CollectionUndefinedEquality")
  void values_removeAll_self(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().values().removeAll(cache.asMap().values())).isTrue();
    assertThat(cache).isEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("CollectionUndefinedEquality")
  void values_remove_null(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().values().remove(null)).isFalse();
    assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("CollectionUndefinedEquality")
  void values_remove_none(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().values().remove(context.absentValue().toFuture())).isFalse();
    assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  @SuppressWarnings("CollectionUndefinedEquality")
  void values_remove(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = requireNonNull(cache.asMap().get(context.firstKey()));
    assertThat(cache.asMap().values().remove(future)).isTrue();
    var expected = new HashMap<>(context.original());
    expected.remove(context.firstKey());
    assertThat(cache.synchronous().asMap()).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.firstKey(), future.join()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  @SuppressWarnings("CollectionUndefinedEquality")
  void values_remove_once(AsyncCache<Int, Int> cache, CacheContext context) {
    var expected = new HashMap<>(context.original());
    var future = context.absentValue().toFuture();
    for (Int key : context.firstMiddleLastKeys()) {
      expected.put(key, context.absentValue());
      cache.put(key, future);
    }
    context.clearRemovalNotifications();

    assertThat(cache.asMap().values().remove(future)).isTrue();
    var removedKey = context.firstMiddleLastKeys().stream()
        .filter(key -> !cache.asMap().containsKey(key))
        .findAny().orElseThrow();
    expected.remove(removedKey);
    assertThat(cache.synchronous().asMap()).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(removedKey, context.absentValue()).exclusively();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void values_removeIf_null(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().values().removeIf(nullPredicate()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void values_removeIf_none(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().values().removeIf(v -> false)).isFalse();
    assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void values_removeIf_partial(AsyncCache<Int, Int> cache, CacheContext context) {
    Predicate<Int> isEvenValue = value -> (value.intValue() % 2) == 0;
    Predicate<CompletableFuture<Int>> isEven = future -> isEvenValue.test(future.join());
    var expected = new HashMap<>(context.original());
    expected.values().removeIf(isEvenValue);

    boolean removedIfEven = cache.asMap().values().removeIf(isEven);
    assertThat(removedIfEven).isEqualTo(expected.size() < context.original().size());
    assertThat(cache.synchronous().asMap()).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(Maps.filterValues(context.original(), isEvenValue::test)).exclusively();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void values_removeIf_all(AsyncCache<Int, Int> cache, CacheContext context) {
    if (context.population() == Population.EMPTY) {
      assertThat(cache.asMap().values().removeIf(v -> true)).isFalse();
      assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
      assertThat(context).removalNotifications().isEmpty();
    } else {
      assertThat(cache.asMap().values().removeIf(v -> true)).isTrue();
      assertThat(cache).isEmpty();
      assertThat(context).removalNotifications().withCause(EXPLICIT).contains(context.original());
    }
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("CollectionUndefinedEquality")
  void values_retainAll_null(AsyncCache<Int, Int> cache) {
    Collection<CompletableFuture<Int>> values = nullRef();
    assertThrows(NullPointerException.class, () -> cache.asMap().values().retainAll(values));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("CollectionUndefinedEquality")
  void values_retainAll_nullValue(AsyncCache<Int, Int> cache) {
    cache.asMap().values().retainAll(Collections.singletonList(null));
    assertThat(cache).isEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("CollectionUndefinedEquality")
  void values_retainAll_none_empty(AsyncCache<Int, Int> cache, CacheContext context) {
    boolean modified = cache.asMap().values().retainAll(Set.of());
    assertThat(cache).isEmpty();
    if (context.original().isEmpty()) {
      assertThat(modified).isFalse();
      assertThat(context).removalNotifications().isEmpty();
    } else {
      assertThat(modified).isTrue();
      assertThat(context).removalNotifications().withCause(EXPLICIT)
          .contains(context.original()).exclusively();
    }
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  @SuppressWarnings("CollectionUndefinedEquality")
  void values_retainAll_none_populated(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().values().retainAll(Set.of(context.absentValue().toFuture()))).isTrue();
    assertThat(cache).isEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  @SuppressWarnings("CollectionUndefinedEquality")
  void values_retainAll_partial(AsyncCache<Int, Int> cache, CacheContext context) {
    var expected = new HashMap<>(cache.asMap());
    expected.keySet().removeAll(context.firstMiddleLastKeys());

    assertThat(cache.asMap().values().retainAll(expected.values())).isTrue();
    assertThat(cache.asMap()).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(Maps.toMap(context.firstMiddleLastKeys(),
            key -> requireNonNull(context.original().get(key))))
        .exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  @SuppressWarnings("CollectionUndefinedEquality")
  void values_retainAll_all(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().values().retainAll(List.copyOf(cache.asMap().values()))).isFalse();
    assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  @SuppressWarnings("CollectionUndefinedEquality")
  void values_retainAll_self(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().values().retainAll(cache.asMap().values())).isFalse();
    assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings({"CollectionUndefinedEquality", "SuspiciousMethodCalls"})
  void values(AsyncCache<Int, Int> cache, CacheContext context) {
    var values = cache.asMap().values();
    assertThat(values).doesNotContain(new Object());
    assertThat(values.remove(new Object())).isFalse();
    assertThat(values).hasSize(context.initialSize());
    for (var value : List.copyOf(values)) {
      assertThat(values).contains(value);
      assertThat(values.remove(value)).isTrue();
      assertThat(values.remove(value)).isFalse();
      assertThat(values).doesNotContain(value);
    }
    assertThat(cache).isEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void valueIterator(AsyncCache<Int, Int> cache, CacheContext context) {
    @Var int count = 0;
    for (var i = cache.asMap().values().iterator(); i.hasNext();) {
      assertThat(cache).containsValue(i.next());
      count++;
      i.remove();
    }
    assertThat(cache).isEmpty();
    assertThat(count).isEqualTo(context.initialSize());
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void valueIterator_noElement(AsyncCache<Int, Int> cache) {
    assertThrows(IllegalStateException.class, () -> cache.asMap().values().iterator().remove());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void valueIterator_noMoreElements(AsyncCache<Int, Int> cache) {
    assertThrows(NoSuchElementException.class, () -> cache.asMap().values().iterator().next());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void valueSpliterator_forEachRemaining_null(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().values().spliterator().forEachRemaining(nullConsumer()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void valueSpliterator_forEachRemaining(AsyncCache<Int, Int> cache, CacheContext context) {
    int[] count = new int[1];
    cache.asMap().values().spliterator().forEachRemaining(value -> count[0]++);
    assertThat(count[0]).isEqualTo(context.initialSize());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void valueSpliterator_tryAdvance_null(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().values().spliterator().tryAdvance(nullConsumer()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void valueSpliterator_tryAdvance(AsyncCache<Int, Int> cache, CacheContext context) {
    var spliterator = cache.asMap().values().spliterator();
    var consumed = new LinkedHashSet<Int>();
    @Var int advanced = 0;
    for (;;) {
      boolean remaining = spliterator.tryAdvance(value -> {
        assertThat(cache).containsValue(value);
        consumed.add(value.join());
      });
      if (remaining) {
        advanced++;
      } else {
        break;
      }
    }
    assertThat(advanced).isEqualTo(context.initialSize());
    assertThat(consumed).containsExactlyElementsIn(context.original().values());
  }

  @CacheSpec
  @ParameterizedTest
  void valuesSpliterator_tryAdvance_incomplete(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<Int>();
    var consumed = new LinkedHashSet<Int>();
    @Var int advanced = 0;
    for (var key : context.absentKeys()) {
      cache.put(key, future);
    }
    var spliterator = cache.synchronous().asMap().values().spliterator();
    for (;;) {
      boolean remaining = spliterator.tryAdvance(value -> {
        assertThat(cache).containsValue(value);
        consumed.add(value);
      });
      if (remaining) {
        advanced++;
      } else {
        break;
      }
    }
    future.complete(context.absentValue());
    assertThat(advanced).isEqualTo(context.initialSize());
    assertThat(consumed).containsExactlyElementsIn(context.original().values());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void valueSpliterator_trySplit(AsyncCache<Int, Int> cache) {
    var spliterator = cache.asMap().values().spliterator();
    var other = firstNonNull(spliterator.trySplit(), Spliterators.emptySpliterator());

    var consumed = new ArrayList<Object>();
    spliterator.forEachRemaining(consumed::add);
    other.forEachRemaining(consumed::add);
    assertThat(consumed).containsExactlyElementsIn(ImmutableList.copyOf(cache.asMap().values()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void valueSpliterator_estimateSize(AsyncCache<Int, Int> cache, CacheContext context) {
    var spliterator = cache.asMap().values().spliterator();
    assertThat(spliterator.estimateSize()).isEqualTo(context.initialSize());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void valueSpliterator_characteristics(AsyncCache<Int, Int> cache) {
    var spliterator = cache.asMap().values().spliterator();
    assertThat(spliterator.characteristics()).isEqualTo(NONNULL | CONCURRENT);
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("SimplifyStreamApiCallChains")
  void valueStream_toArray(AsyncCache<Int, Int> cache) {
    assertThat(cache.asMap().values().stream().toArray(CompletableFuture<?>[]::new)).asList()
        .containsExactlyElementsIn(ImmutableList.copyOf(cache.asMap().values()));
  }

  @CacheSpec
  @ParameterizedTest
  @SuppressWarnings("SimplifyStreamApiCallChains")
  void valueStream_toArray_async_incomplete(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<Int>();
    var expected = new ImmutableList.Builder<CompletableFuture<Int>>()
        .addAll(cache.asMap().values())
        .add(future)
        .build();
    cache.put(context.absentKey(), future);
    assertThat(cache.asMap().values().stream().toArray(CompletableFuture<?>[]::new)).asList()
        .containsExactlyElementsIn(expected);
    future.complete(nullRef());
  }

  /* ---------------- Entry Set -------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void entrySet_toArray_null(AsyncCache<Int, Int> cache) {
    Map.Entry<?, ?>[] array = nullRef();
    assertThrows(NullPointerException.class, () -> cache.asMap().entrySet().toArray(array));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void entrySet_toArray(AsyncCache<Int, Int> cache, CacheContext context) {
    @SuppressWarnings("unchecked")
    var entries = (Map.Entry<Int, CompletableFuture<Int>>[])
        cache.asMap().entrySet().toArray(new Map.Entry<?, ?>[0]);
    assertThat(entries).hasLength(context.original().size());
    for (var entry : entries) {
      assertThat(entry.getValue()).succeedsWith(context.original().get(entry.getKey()));
    }

    var array = cache.asMap().entrySet().toArray();
    assertThat(array).hasLength(context.original().size());
    for (var item : array) {
      @SuppressWarnings("unchecked")
      var entry = (Map.Entry<Int, CompletableFuture<Int>>) item;
      assertThat(entry.getValue()).succeedsWith(context.original().get(entry.getKey()));
    }

    @SuppressWarnings("unchecked")
    var func = (Map.Entry<Int, CompletableFuture<Int>>[])
        cache.asMap().entrySet().toArray(Map.Entry<?, ?>[]::new);
    assertThat(func).hasLength(context.original().size());
    for (var entry : func) {
      assertThat(entry.getValue()).succeedsWith(context.original().get(entry.getKey()));
    }

    if (context.isCaffeine()) {
      for (var entry : entries) {
        assertThat(entry).isInstanceOf(WriteThroughEntry.class);
      }
      for (var entry : array) {
        assertThat(entry).isInstanceOf(WriteThroughEntry.class);
      }
      for (var entry : func) {
        assertThat(entry).isInstanceOf(WriteThroughEntry.class);
      }
    }
  }

  @ParameterizedTest
  @SuppressWarnings("UndefinedEquals")
  @CacheSpec(population = Population.FULL,
      removalListener = { Listener.DISABLED, Listener.CONSUMING })
  void entrySet_toArray_writeThrough(AsyncCache<Int, Int> cache, CacheContext context) {
    var expected = new HashMap<Int, CompletableFuture<Int>>();
    for (Int key : context.original().keySet()) {
      expected.put(key, requireNonNull(cache.asMap().get(key)));
    }
    expected.putAll(Maps.toMap(context.firstMiddleLastKeys(),
        key -> context.absentValue().toFuture()));

    @SuppressWarnings("unchecked")
    var array = (Map.Entry<Int, CompletableFuture<Int>>[])
        cache.asMap().entrySet().toArray(new Map.Entry<?, ?>[0]);
    for (var entry : array) {
      var future = requireNonNull(expected.get(entry.getKey()));
      if (!Objects.equals(entry.getValue(), future)) {
        entry.setValue(future);
        assertThat(entry.getValue()).isEqualTo(future);
      }
    }
    assertThat(cache.asMap()).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(Maps.toMap(context.firstMiddleLastKeys(),
            key -> requireNonNull(context.original().get(key))))
        .exclusively();
    assertThat(context).stats().hits(0).misses(0).success(0).failures(0);
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void entrySet_empty(AsyncCache<Int, Int> cache) {
    assertThat(cache.asMap().entrySet()).isExhaustivelyEmpty();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void entrySet_contains_nullKey(AsyncCache<Int, Int> cache, CacheContext context) {
    var entry = new AbstractMap.SimpleEntry<>(null, cache.asMap().get(context.firstKey()));
    assertThat(cache.asMap().entrySet().contains(entry)).isFalse();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void entrySet_contains_nullValue(AsyncCache<Int, Int> cache, CacheContext context) {
    var entry = new AbstractMap.SimpleEntry<>(context.firstKey(), null);
    assertThat(cache.asMap().entrySet().contains(entry)).isFalse();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void entrySet_contains_absent(AsyncCache<Int, Int> cache, CacheContext context) {
    var entry = Map.entry(context.absentKey(), context.absentValue().toFuture());
    assertThat(cache.asMap().entrySet().contains(entry)).isFalse();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void entrySet_contains_present(AsyncCache<Int, Int> cache, CacheContext context) {
    var entry = Map.entry(context.firstKey(),
        requireNonNull(cache.asMap().get(context.firstKey())));
    assertThat(cache.asMap().entrySet().contains(entry)).isTrue();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, removalListener = Listener.DISABLED)
  void entrySet_addIsNotSupported(AsyncCache<Int, Int> cache) {
    assertThrows(UnsupportedOperationException.class, () ->
        cache.asMap().entrySet().add(Map.entry(Int.valueOf(1), Int.valueOf(2).toFuture())));
    assertThat(cache).isEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("RedundantCollectionOperation")
  void entrySet_clear(AsyncCache<Int, Int> cache, CacheContext context) {
    cache.asMap().entrySet().clear();
    assertThat(cache).isEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySet_removeAll_null(AsyncCache<Int, Int> cache) {
    Collection<Map.Entry<Int, CompletableFuture<Int>>> entries = nullRef();
    assertThrows(NullPointerException.class, () -> cache.asMap().entrySet().removeAll(entries));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySet_removeAll_nullEntry(AsyncCache<Int, Int> cache, CacheContext context) {
    cache.asMap().entrySet().removeAll(Collections.singletonList(null));
    assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySet_removeAll_none_empty(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().entrySet().removeAll(Set.of())).isFalse();
    assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySet_removeAll_none_populated(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().entrySet().removeAll(
        Set.of(Map.entry(context.absentKey(), context.absentKey().toFuture())))).isFalse();
    assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void entrySet_removeAll_partial(AsyncCache<Int, Int> cache, CacheContext context) {
    var removed = Maps.toMap(context.firstMiddleLastKeys(),
        key -> requireNonNull(cache.asMap().get(key)));
    var expected = new HashMap<>(context.original());
    expected.keySet().removeAll(removed.keySet());

    assertThat(cache.asMap().entrySet().removeAll(removed.entrySet())).isTrue();
    assertThat(cache.synchronous().asMap()).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(Maps.toMap(context.firstMiddleLastKeys(),
            key -> requireNonNull(context.original().get(key))))
        .exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void entrySet_removeAll_all(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().entrySet().removeAll(
        ImmutableMap.copyOf(cache.asMap()).entrySet())).isTrue();
    assertThat(cache).isEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void entrySet_removeAll_self(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().entrySet().removeAll(cache.asMap().entrySet())).isTrue();
    assertThat(cache).isEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL, keys = ReferenceType.STRONG)
  void entrySet_removeAll_byCollection(AsyncCache<Int, Int> cache, CacheContext context) {
    var delegate = Sets.union(cache.asMap().entrySet(),
        Maps.transformValues(context.absent(), Int::toFuture).entrySet());
    Collection<Map.Entry<Int, CompletableFuture<Int>>> entries = Mockito.mock();
    when(entries.iterator()).thenReturn(delegate.iterator());

    assertThat(cache.asMap().entrySet().removeAll(entries)).isTrue();
    verify(entries).iterator();
    verifyNoMoreInteractions(entries);
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL, keys = ReferenceType.STRONG)
  void entrySet_removeAll_bySet(AsyncCache<Int, Int> cache, CacheContext context) {
    var delegate = Sets.union(cache.asMap().entrySet(),
        Maps.transformValues(context.absent(), Int::toFuture).entrySet());
    Set<Map.Entry<Int, CompletableFuture<Int>>> entries = Mockito.mock();
    when(entries.size()).thenReturn(delegate.size());
    when(entries.contains(any())).then(invocation -> delegate.contains(invocation.getArgument(0)));

    assertThat(cache.asMap().entrySet().removeAll(entries)).isTrue();
    verify(entries).size();
    verify(entries, times(context.original().size())).contains(any());
    verifyNoMoreInteractions(entries);
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL, keys = ReferenceType.WEAK)
  void entrySet_removeAll_byIdentity(AsyncCache<Int, Int> cache, CacheContext context) {
    var original = context.firstKey();
    var future = requireNonNull(cache.asMap().get(original));
    var distinctEntry = Map.entry(new Int(original.intValue()), future);
    assertThat(cache.asMap().entrySet().removeAll(Set.of(distinctEntry))).isTrue();
    assertThat(cache.asMap()).doesNotContainKey(original);
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySet_remove_null(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().entrySet().remove(null)).isFalse();
    assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("MapEntry")
  void entrySet_remove_nullKey(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = Iterables.getFirst(cache.asMap().values(), context.absentValue().toFuture());
    assertThat(cache.asMap().entrySet().remove(Maps.immutableEntry(null, future))).isFalse();
    assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("MapEntry")
  void entrySet_remove_nullValue(AsyncCache<Int, Int> cache, CacheContext context) {
    var key = Iterables.getFirst(context.original().keySet(), context.absentKey());
    assertThat(cache.asMap().entrySet().remove(Maps.immutableEntry(key, null))).isFalse();
    assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("MapEntry")
  void entrySet_remove_nullKeyValue(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().entrySet().remove(Maps.immutableEntry(null, null))).isFalse();
    assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySet_remove_none(AsyncCache<Int, Int> cache, CacheContext context) {
    var entry = Map.entry(context.absentKey(), context.absentValue().toFuture());
    assertThat(cache.asMap().entrySet().remove(entry)).isFalse();
    assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void entrySet_remove(AsyncCache<Int, Int> cache, CacheContext context) {
    var entry = Map.entry(context.firstKey(),
        requireNonNull(cache.asMap().get(context.firstKey())));
    assertThat(cache.asMap().entrySet().remove(entry)).isTrue();

    var expected = new HashMap<>(context.original());
    expected.remove(context.firstKey());
    assertThat(cache.synchronous().asMap()).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.firstKey(), context.original().get(context.firstKey())).exclusively();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySet_removeIf_null(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().entrySet().removeIf(nullPredicate()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySet_removeIf_none(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().entrySet().removeIf(v -> false)).isFalse();
    assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySet_removeIf_partial(AsyncCache<Int, Int> cache, CacheContext context) {
    Predicate<Int> isEvenValue = value -> (value.intValue() % 2) == 0;
    Predicate<Map.Entry<Int, CompletableFuture<Int>>> isEven =
        entry -> isEvenValue.test(entry.getValue().join());
    var expected = new HashMap<>(context.original());
    expected.values().removeIf(isEvenValue);

    boolean removedIfEven = cache.asMap().entrySet().removeIf(isEven);
    assertThat(removedIfEven).isEqualTo(expected.size() < context.original().size());
    assertThat(cache.synchronous().asMap()).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(Maps.filterValues(context.original(), isEvenValue::test)).exclusively();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySet_removeIf_all(AsyncCache<Int, Int> cache, CacheContext context) {
    if (context.population() == Population.EMPTY) {
      assertThat(cache.asMap().entrySet().removeIf(v -> true)).isFalse();
      assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
      assertThat(context).removalNotifications().isEmpty();
    } else {
      assertThat(cache.asMap().entrySet().removeIf(v -> true)).isTrue();
      assertThat(cache).isEmpty();
      assertThat(context).removalNotifications().withCause(EXPLICIT).contains(context.original());
    }
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void entrySet_removeIf_setValue(AsyncCache<Int, Int> cache, CacheContext context) {
    // The predicate receives an immutable snapshot; setValue is unsupported in ConcurrentHashMap
    assertThrows(UnsupportedOperationException.class, () ->
        cache.asMap().entrySet().removeIf(entry -> {
          entry.setValue(context.absentValue().toFuture());
          return false;
        }));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySet_retainAll_null(AsyncCache<Int, Int> cache) {
    Collection<Map.Entry<Int, CompletableFuture<Int>>> entries = nullRef();
    assertThrows(NullPointerException.class, () -> cache.asMap().entrySet().retainAll(entries));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySet_retainAll_nullEntry(AsyncCache<Int, Int> cache) {
    cache.asMap().entrySet().retainAll(Collections.singletonList(null));
    assertThat(cache).isEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySet_retainAll_none_empty(AsyncCache<Int, Int> cache, CacheContext context) {
    boolean modified = cache.asMap().entrySet().retainAll(Set.of());
    assertThat(cache).isEmpty();
    if (context.original().isEmpty()) {
      assertThat(modified).isFalse();
      assertThat(context).removalNotifications().isEmpty();
    } else {
      assertThat(modified).isTrue();
      assertThat(context).removalNotifications().withCause(EXPLICIT)
          .contains(context.original()).exclusively();
    }
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void entrySet_retainAll_none_populated(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().entrySet().retainAll(
        Set.of(Map.entry(context.absentKey(), context.absentValue().toFuture())))).isTrue();
    assertThat(cache).isEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void entrySet_retainAll_partial(AsyncCache<Int, Int> cache, CacheContext context) {
    var expected = new HashMap<>(cache.asMap());
    expected.keySet().removeAll(context.firstMiddleLastKeys());

    assertThat(cache.asMap().entrySet().retainAll(expected.entrySet())).isTrue();
    assertThat(cache.asMap()).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(Maps.toMap(context.firstMiddleLastKeys(),
            key -> requireNonNull(context.original().get(key))))
        .exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void entrySet_retainAll_all(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().entrySet().retainAll(
        ImmutableMap.copyOf(cache.asMap()).entrySet())).isFalse();
    assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void entrySet_retainAll_self(AsyncCache<Int, Int> cache, CacheContext context) {
    assertThat(cache.asMap().entrySet().retainAll(cache.asMap().entrySet())).isFalse();
    assertThat(cache.synchronous().asMap()).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("SuspiciousMethodCalls")
  void entrySet(AsyncCache<Int, Int> cache, CacheContext context) {
    var entries = cache.asMap().entrySet();
    assertThat(entries).doesNotContain(new Object());
    assertThat(entries.remove(new Object())).isFalse();
    assertThat(entries).hasSize(context.initialSize());
    entries.forEach(entry -> {
      assertThat(entries).contains(entry);
      assertThat(entries.remove(entry)).isTrue();
      assertThat(entries.remove(entry)).isFalse();
      assertThat(entries).doesNotContain(entry);
      if (context.isCaffeine()) {
        assertThat(entry).isInstanceOf(WriteThroughEntry.class);
      }
    });
    assertThat(cache).isEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entryIterator(AsyncCache<Int, Int> cache, CacheContext context) {
    var i = cache.asMap().entrySet().iterator();
    @Var int iterations = 0;
    while (i.hasNext()) {
      var entry = i.next();
      assertThat(cache).containsEntry(entry.getKey(), entry.getValue());
      iterations++;
      i.remove();
    }
    int count = iterations;
    assertThat(cache).isEmpty();
    assertThat(count).isEqualTo(context.initialSize());
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void entryIterator_noElement(AsyncCache<Int, Int> cache) {
    assertThrows(IllegalStateException.class, () -> cache.asMap().entrySet().iterator().remove());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void entryIterator_noMoreElements(AsyncCache<Int, Int> cache) {
    assertThrows(NoSuchElementException.class, () -> cache.asMap().entrySet().iterator().next());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.SINGLETON, removalListener = Listener.DISABLED,
      evictionListener = Listener.DISABLED, stats = Stats.ENABLED, weigher = CacheWeigher.DISABLED,
      expireAfterAccess = Expire.DISABLED, expireAfterWrite = Expire.DISABLED,
      refreshAfterWrite = Expire.DISABLED, expiry = CacheExpiry.DISABLED)
  void entrySpliterator_tryAdvance_setValue(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<Int>();
    var entries = cache.asMap().entrySet().spliterator();
    assertThat(entries.tryAdvance(entry -> entry.setValue(future))).isTrue();
    assertThat(cache.asMap().get(context.firstKey())).isSameInstanceAs(future);

    future.cancel(false);
    assertThat(cache.asMap()).doesNotContainKey(context.firstKey());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.SINGLETON, removalListener = Listener.DISABLED,
      evictionListener = Listener.DISABLED, stats = Stats.ENABLED, weigher = CacheWeigher.DISABLED,
      expireAfterAccess = Expire.DISABLED, expireAfterWrite = Expire.DISABLED,
      refreshAfterWrite = Expire.DISABLED, expiry = CacheExpiry.DISABLED)
  void entrySpliterator_forEachRemaining_setValue(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<Int>();
    cache.asMap().entrySet().spliterator().forEachRemaining(entry -> entry.setValue(future));
    assertThat(cache.asMap().get(context.firstKey())).isSameInstanceAs(future);

    future.cancel(false);
    assertThat(cache.asMap()).doesNotContainKey(context.firstKey());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySpliterator_forEachRemaining_null(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().entrySet().spliterator().forEachRemaining(nullConsumer()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySpliterator_forEachRemaining(AsyncCache<Int, Int> cache, CacheContext context) {
    int[] count = new int[1];
    cache.asMap().entrySet().spliterator().forEachRemaining(entry -> {
      if (context.isCaffeine()) {
        assertThat(entry).isInstanceOf(WriteThroughEntry.class);
      }
      count[0]++;
      assertThat(entry.getValue()).succeedsWith(context.original().get(entry.getKey()));
    });
    assertThat(count[0]).isEqualTo(context.initialSize());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySpliterator_tryAdvance_null(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().entrySet().spliterator().tryAdvance(nullConsumer()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySpliterator_tryAdvance(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var spliterator = cache.asMap().entrySet().spliterator();
    var consumed = new LinkedHashMap<Int, Int>();
    @Var int advanced = 0;
    for (;;) {
      boolean remaining = spliterator.tryAdvance(entry -> {
        if (context.isCaffeine()) {
          assertThat(entry).isInstanceOf(WriteThroughEntry.class);
        }
        assertThat(cache).containsEntry(entry.getKey(), entry.getValue());
        consumed.put(entry.getKey(), entry.getValue().join());
      });
      if (remaining) {
        advanced++;
      } else {
        break;
      }
    }
    assertThat(advanced).isEqualTo(context.initialSize());
    assertThat(consumed).containsExactlyEntriesIn(context.original());
  }

  @CacheSpec
  @ParameterizedTest
  void entrySpliterator_tryAdvance_incomplete(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var consumed = new LinkedHashMap<Int, Int>();
    var future = new CompletableFuture<Int>();
    @Var int advanced = 0;
    for (var key : context.absentKeys()) {
      cache.put(key, future);
    }
    var spliterator = cache.synchronous().asMap().entrySet().spliterator();
    for (;;) {
      boolean remaining = spliterator.tryAdvance(entry -> {
        if (context.isCaffeine()) {
          assertThat(entry).isInstanceOf(WriteThroughEntry.class);
        }
        assertThat(cache).containsEntry(entry.getKey(), entry.getValue());
        consumed.put(entry.getKey(), entry.getValue());
      });
      if (remaining) {
        advanced++;
      } else {
        break;
      }
    }
    future.complete(context.absentValue());
    assertThat(advanced).isEqualTo(context.initialSize());
    assertThat(consumed).containsExactlyEntriesIn(context.original());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySpliterator_trySplit(AsyncCache<Int, Int> cache) {
    var spliterator = cache.asMap().entrySet().spliterator();
    var other = firstNonNull(spliterator.trySplit(), Spliterators.emptySpliterator());

    var consumed = new ArrayList<Object>();
    spliterator.forEachRemaining(consumed::add);
    other.forEachRemaining(consumed::add);
    assertThat(consumed).containsExactlyElementsIn(ImmutableList.copyOf(cache.asMap().entrySet()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySpliterator_estimateSize(AsyncCache<Int, Int> cache, CacheContext context) {
    var spliterator = cache.asMap().entrySet().spliterator();
    assertThat(spliterator.estimateSize()).isEqualTo(context.initialSize());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySpliterator_characteristics(AsyncCache<Int, Int> cache) {
    var spliterator = cache.asMap().entrySet().spliterator();
    assertThat(spliterator.characteristics()).isEqualTo(DISTINCT | NONNULL | CONCURRENT);
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("SimplifyStreamApiCallChains")
  void entryStream_toArray(AsyncCache<Int, Int> cache) {
    assertThat(cache.asMap().entrySet().stream().toArray(Map.Entry<?, ?>[]::new)).asList()
        .containsExactlyElementsIn(ImmutableList.copyOf(cache.asMap().entrySet()));
  }

  @CacheSpec
  @ParameterizedTest
  @SuppressWarnings("SimplifyStreamApiCallChains")
  void entryStream_toArray_async_incomplete(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<Int>();
    var expected = new ImmutableMap.Builder<Int, CompletableFuture<Int>>()
        .put(context.absentKey(), future)
        .putAll(cache.asMap())
        .buildOrThrow();
    cache.put(context.absentKey(), future);
    assertThat(cache.asMap().entrySet().stream().toArray(Map.Entry<?, ?>[]::new)).asList()
        .containsExactlyElementsIn(expected.entrySet());
    future.complete(nullRef());
  }

  /* ---------------- WriteThroughEntry -------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void writeThroughEntry(AsyncCache<Int, Int> cache, CacheContext context) {
    var entry = cache.asMap().entrySet().iterator().next();
    var oldValue = entry.getValue().join();
    var value = Int.valueOf(3).toFuture();

    entry.setValue(value);
    assertThat(cache).hasSize(context.initialSize());
    assertThat(cache).containsEntry(entry.getKey(), value);
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(entry.getKey(), oldValue).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void writeThroughEntry_null(AsyncCache<Int, Int> cache) {
    assertThrows(NullPointerException.class, () ->
        cache.asMap().entrySet().iterator().next().setValue(nullFuture()));
  }

  @ParameterizedTest
  @CacheSpec(population = Population.SINGLETON, removalListener = Listener.DISABLED,
      stats = Stats.ENABLED)
  void writeThroughEntry_incompleteFuture(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var entry = cache.asMap().entrySet().iterator().next();
    var future = new CompletableFuture<Int>();
    entry.setValue(future);

    // EntrySet's WriteThroughEntries route setValue through AsyncAsMapView.put,
    // which wires handleCompletion so weight/expiry are recomputed and load
    // stats are recorded when the future resolves.
    future.complete(Int.valueOf(42));
    assertThat(context).stats().hits(0).misses(0).success(1).failures(0);
  }

  // writeThroughEntry_serialize() - CompletableFuture is not serializable

  private static final class BrokenEqualityFuture<T> extends CompletableFuture<T> {
    @SuppressFBWarnings("EQ_ALWAYS_FALSE")
    @Override public boolean equals(@Nullable Object o) {
      return false;
    }
    @Override public int hashCode() {
      return System.identityHashCode(this);
    }
  }

  @SuppressWarnings({"TypeParameterUnusedInFormals", "unchecked"})
  private static <E extends Throwable> E uncheckedThrow(Throwable throwable) throws E {
    throw (E) throwable;
  }
}
