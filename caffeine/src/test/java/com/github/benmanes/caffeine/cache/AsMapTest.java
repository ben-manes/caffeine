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
import static com.github.benmanes.caffeine.cache.CacheSubject.assertThat;
import static com.github.benmanes.caffeine.cache.RemovalCause.EXPLICIT;
import static com.github.benmanes.caffeine.cache.RemovalCause.REPLACED;
import static com.github.benmanes.caffeine.testing.Awaits.await;
import static com.github.benmanes.caffeine.testing.CollectionSubject.assertThat;
import static com.github.benmanes.caffeine.testing.FutureSubject.assertThat;
import static com.github.benmanes.caffeine.testing.IntSubject.assertThat;
import static com.github.benmanes.caffeine.testing.MapSubject.assertThat;
import static com.github.benmanes.caffeine.testing.Nullness.nullArray;
import static com.github.benmanes.caffeine.testing.Nullness.nullBiConsumer;
import static com.github.benmanes.caffeine.testing.Nullness.nullBiFunction;
import static com.github.benmanes.caffeine.testing.Nullness.nullCollection;
import static com.github.benmanes.caffeine.testing.Nullness.nullConsumer;
import static com.github.benmanes.caffeine.testing.Nullness.nullFunction;
import static com.github.benmanes.caffeine.testing.Nullness.nullKey;
import static com.github.benmanes.caffeine.testing.Nullness.nullMap;
import static com.github.benmanes.caffeine.testing.Nullness.nullPredicate;
import static com.github.benmanes.caffeine.testing.Nullness.nullRef;
import static com.github.benmanes.caffeine.testing.Nullness.nullValue;
import static com.github.benmanes.caffeine.testing.Threads.executor;
import static com.github.benmanes.caffeine.testing.Threads.isBlockedBy;
import static com.google.common.base.MoreObjects.firstNonNull;
import static com.google.common.base.Predicates.not;
import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static java.lang.Thread.State.BLOCKED;
import static java.lang.Thread.State.RUNNABLE;
import static java.lang.Thread.State.WAITING;
import static java.util.Objects.requireNonNull;
import static java.util.Spliterator.CONCURRENT;
import static java.util.Spliterator.DISTINCT;
import static java.util.Spliterator.NONNULL;
import static java.util.Spliterator.SIZED;
import static java.util.Spliterator.SUBSIZED;
import static java.util.function.Function.identity;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.slf4j.event.Level.ERROR;
import static org.slf4j.event.Level.TRACE;
import static org.slf4j.event.Level.WARN;

import java.io.IOException;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.IntStream;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.mockito.Mockito;

import com.github.benmanes.caffeine.cache.CacheSpec.CacheExpiry;
import com.github.benmanes.caffeine.cache.CacheSpec.CacheWeigher;
import com.github.benmanes.caffeine.cache.CacheSpec.Compute;
import com.github.benmanes.caffeine.cache.CacheSpec.Expire;
import com.github.benmanes.caffeine.cache.CacheSpec.Implementation;
import com.github.benmanes.caffeine.cache.CacheSpec.Listener;
import com.github.benmanes.caffeine.cache.CacheSpec.Maximum;
import com.github.benmanes.caffeine.cache.CacheSpec.Population;
import com.github.benmanes.caffeine.cache.CacheSpec.ReferenceType;
import com.github.benmanes.caffeine.testing.ExpectedError;
import com.github.benmanes.caffeine.testing.Int;
import com.google.common.base.Splitter;
import com.google.common.collect.ForwardingMap;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;
import com.google.common.testing.SerializableTester;
import com.google.errorprone.annotations.Var;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * The test cases for the {@link Cache#asMap()} view.
 *
 * @author ben.manes@gmail.com (Ben Manes)
 */
@CheckNoEvictions @CheckMaxLogLevel(TRACE)
final class AsMapTest {
  // Statistics are recorded only for computing methods for loadSuccess and loadFailure

  /* --------------- is empty / size / clear --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void isEmpty(Map<Int, Int> map, CacheContext context) {
    if (context.original().isEmpty()) {
      assertThat(map).isExhaustivelyEmpty();
    } else {
      assertThat(map.isEmpty()).isFalse();
    }
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void size(Map<Int, Int> map, CacheContext context) {
    assertThat(map.size()).isEqualTo(context.initialSize());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void clear(Map<Int, Int> map, CacheContext context) {
    map.clear();
    assertThat(map).isExhaustivelyEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  /* --------------- contains --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void containsKey_null(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.containsKey(null));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void containsKey_present(Map<Int, Int> map, CacheContext context) {
    for (Int key : context.firstMiddleLastKeys()) {
      assertThat(map.containsKey(key)).isTrue();
    }
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void containsKey_absent(Map<Int, Int> map, CacheContext context) {
    assertThat(map.containsKey(context.absentKey())).isFalse();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void containsKey_inFlight(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<Int>();
    cache.put(context.absentKey(), future);
    assertThat(cache.synchronous().asMap().containsKey(context.absentKey())).isFalse();
    cache.synchronous().invalidate(context.absentKey());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void containsValue_null(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.containsValue(null));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void containsValue_present(Map<Int, Int> map, CacheContext context) {
    for (Int key : context.firstMiddleLastKeys()) {
      assertThat(map.containsValue(context.original().get(key))).isTrue();
    }
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void containsValue_absent(Map<Int, Int> map, CacheContext context) {
    assertThat(map.containsValue(context.absentValue())).isFalse();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL, values = {ReferenceType.WEAK, ReferenceType.SOFT})
  void containsValue_byIdentity(Map<Int, Int> map, CacheContext context) {
    Int value = requireNonNull(context.original().get(context.firstKey()));
    assertThat(map.containsValue(new Int(value))).isFalse();
    assertThat(map.containsValue(value)).isTrue();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, values = ReferenceType.STRONG)
  void containsValue_brokenCachedEquality(Map<Int, Object> map, CacheContext context) {
    // The probe is the equals receiver; the cached value's equals is never invoked
    map.put(context.absentKey(), new ThrowingEquality());
    assertThat(map.containsValue(Int.valueOf(0))).isFalse();
    assertThat(map).containsKey(context.absentKey());
  }

  /* --------------- get --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void get_null(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.get(null));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void get_absent(Map<Int, Int> map, CacheContext context) {
    assertThat(map.get(context.absentKey())).isNull();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void get_present(Map<Int, Int> map, CacheContext context) {
    for (Int key : context.firstMiddleLastKeys()) {
      assertThat(map.get(key)).isEqualTo(context.original().get(key));
    }
  }

  /* --------------- getOrDefault --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getOrDefault_nullKey(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.getOrDefault(null, Int.valueOf(1)));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getOrDefault_absent(Map<Int, Int> map, CacheContext context) {
    Int key = context.absentKey();
    assertThat(map.getOrDefault(key, nullValue())).isNull();
    assertThat(map.getOrDefault(key, key.negate())).isEqualTo(key.negate());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void getOrDefault_present(Map<Int, Int> map, CacheContext context) {
    for (Int key : context.firstMiddleLastKeys()) {
      assertThat(map.getOrDefault(key, context.absentKey())).isEqualTo(context.original().get(key));
    }
  }

  /* --------------- forEach --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void forEach_null(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.forEach(nullBiConsumer()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void forEach_scan(Map<Int, Int> map, CacheContext context) {
    var remaining = new HashMap<>(context.original());
    map.forEach((key, value) -> {
      assertThat(key).isNotNull();
      assertThat(value).isNotNull();
      assertThat(remaining.remove(key, value)).isTrue();
    });
    assertThat(remaining).isExhaustivelyEmpty();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void forEach_modify(Map<Int, Int> map, CacheContext context) {
    // non-deterministic traversal behavior with modifications, but shouldn't become corrupted
    map.forEach((key, value) -> {
      Int newKey = intern(context.lastKey().add(key));
      map.put(newKey, key);
    });
  }

  /* --------------- put --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void put_nullKey(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.put(nullKey(), Int.valueOf(1)));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void put_nullValue(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.put(Int.valueOf(1), nullValue()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void put_nullKeyAndValue(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.put(nullKey(), nullValue()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void put_insert(Map<Int, Int> map, CacheContext context) {
    assertThat(map.put(context.absentKey(), context.absentValue())).isNull();
    assertThat(map).containsEntry(context.absentKey(), context.absentValue());
    assertThat(map).hasSize(context.initialSize() + 1);
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void put_replace_sameValue(Map<Int, Int> map, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      Int value = intern(new Int(context.original().get(key)));
      assertThat(map.put(key, value)).isSameInstanceAs(context.original().get(key));
      assertThat(map).containsEntry(key, value);
      replaced.put(key, value);
    }
    assertThat(map).hasSize(context.initialSize());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void put_replace_sameInstance(Map<Int, Int> map, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      Int value = requireNonNull(context.original().get(key));
      assertThat(map.put(key, value)).isSameInstanceAs(context.original().get(key));
      assertThat(map).containsEntry(key, value);
      replaced.put(key, value);
    }
    assertThat(map).hasSize(context.initialSize());

    if (context.isGuava()) {
      assertThat(context).removalNotifications().withCause(REPLACED)
          .contains(replaced).exclusively();
    } else {
      assertThat(context).removalNotifications().isEmpty();
    }
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void put_replace_differentValue(Map<Int, Int> map, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      Int value = requireNonNull(context.original().get(key));
      assertThat(map.put(key, context.absentValue())).isEqualTo(value);
      assertThat(map).containsEntry(key, context.absentValue());
      replaced.put(key, value);
    }

    assertThat(map).hasSize(context.initialSize());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.SINGLETON,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void put_replace_concurrentlyRemoved(Map<Int, Int> map, CacheContext context) {
    // The writer weighs the new value after it finds the entry and before it locks it. If the entry
    // is removed in between then the writer must retry and insert the mapping, not lose its write
    var weighing = new AtomicBoolean();
    var removed = new AtomicBoolean();
    when(context.weigher().weigh(any(), any())).thenAnswer(invocation -> {
      weighing.set(true);
      await().untilTrue(removed);
      return 1;
    });

    Int key = context.firstKey();
    Int oldValue = requireNonNull(context.original().get(key));
    var writer = CompletableFuture.supplyAsync(
        () -> map.put(key, context.absentValue()), executor);
    await().untilTrue(weighing);
    try {
      assertThat(map.remove(key)).isEqualTo(oldValue);
    } finally {
      removed.set(true);
    }

    await().until(writer::isDone);
    assertThat(writer).succeedsWithNull();
    assertThat(map).containsExactly(key, context.absentValue());
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(key, oldValue).exclusively();
  }

  @ParameterizedTest
  @CheckMaxLogLevel(ERROR)
  @CacheSpec(population = Population.EMPTY)
  void put_recursiveUpdate(Map<Int, Int> map, CacheContext context) {
    map.put(context.absentKey(), context.absentValue());
    var result = map.computeIfPresent(context.absentKey(), (key, value) -> {
      var oldValue = map.put(key, intern(value.add(1)));
      assertThat(oldValue).isEqualTo(value);
      return key;
    });
    assertThat(result).isEqualTo(context.absentKey());
    assertThat(map).containsExactly(context.absentKey(), context.absentKey());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = {Listener.DISABLED, Listener.REJECTING})
  void put_async_null(AsyncCache<Int, Int> cache, CacheContext context) {
    Int key = context.absentKey();
    Int newValue = context.absentValue();
    var future = new CompletableFuture<@Nullable Int>();

    cache.put(key, future);
    var start = new AtomicBoolean();
    var writer = CompletableFuture.supplyAsync(() -> {
      start.set(true);
      return cache.synchronous().asMap().put(key, newValue);
    }, executor);

    await().untilTrue(start);
    future.complete(null);

    assertThat(writer).succeedsWithNull();
    assertThat(cache).containsEntry(key, newValue);
  }

  /* --------------- putAll --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void putAll_null(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.putAll(nullMap()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void putAll_empty(Map<Int, Int> map, CacheContext context) {
    map.putAll(Map.of());
    assertThat(map).hasSize(context.initialSize());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void putAll_insert(Map<Int, Int> map, CacheContext context) {
    int startKey = context.original().size() + 1;
    var entries = IntStream
        .range(startKey, 100 + startKey)
        .mapToObj(Int::valueOf)
        .collect(toImmutableMap(identity(), Int::negate));
    map.putAll(entries);

    var expected = new HashMap<>(context.original());
    expected.putAll(entries);
    assertThat(map).isEqualTo(expected);
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void putAll_replace(Map<Int, Int> map, CacheContext context) {
    var entries = new LinkedHashMap<>(context.original());
    entries.replaceAll((key, value) -> key);
    map.putAll(entries);
    assertThat(map).isEqualTo(entries);
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(context.original()).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.PARTIAL, Population.FULL })
  void putAll_mixed(Map<Int, Int> map, CacheContext context) {
    var entries = new HashMap<Int, Int>();
    var replaced = new HashMap<Int, Int>();
    context.original().forEach((var key, @Var var value) -> {
      if ((key.intValue() % 2) == 0) {
        value = intern(value.add(1));
        replaced.put(key, value);
      }
      entries.put(key, value);
    });

    map.putAll(entries);
    assertThat(map).isEqualTo(entries);
    var expect = context.isGuava() ? entries : replaced;
    for (var entry : expect.entrySet()) {
      entry.setValue(requireNonNull(context.original().get(entry.getKey())));
    }
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(expect).exclusively();
  }

  /* --------------- putIfAbsent --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void putIfAbsent_nullKey(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.putIfAbsent(nullKey(), Int.valueOf(2)));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void putIfAbsent_nullValue(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.putIfAbsent(Int.valueOf(1), nullValue()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void putIfAbsent_nullKeyAndValue(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.putIfAbsent(nullKey(), nullValue()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void putIfAbsent_present(Map<Int, Int> map, CacheContext context) {
    for (Int key : context.firstMiddleLastKeys()) {
      Int value = requireNonNull(context.original().get(key));
      assertThat(map.putIfAbsent(key, key)).isEqualTo(value);
      assertThat(map).containsEntry(key, value);
    }
    assertThat(map).hasSize(context.initialSize());
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void putIfAbsent_present_compute(Map<Int, Int> map, CacheContext context) {
    var started = new AtomicBoolean();
    var computing = new AtomicBoolean();
    var writer = new AtomicReference<@Nullable Thread>();

    var future = CompletableFuture.<@Nullable Int>supplyAsync(() -> {
      started.set(true);
      await().untilTrue(computing);
      writer.set(Thread.currentThread());
      return map.putIfAbsent(context.absentKey(), context.absentValue());
    }, executor);

    map.computeIfAbsent(context.absentKey(), key -> {
      await().untilTrue(started);
      computing.set(true);

      var threadState = EnumSet.of(BLOCKED, WAITING);
      await().until(() -> {
        var thread = writer.get();
        return (thread != null) && threadState.contains(thread.getState());
      });

      return context.absentKey();
    });

    assertThat(future).succeedsWith(context.absentKey());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void putIfAbsent_insert(Map<Int, Int> map, CacheContext context) {
    assertThat(map.putIfAbsent(context.absentKey(), context.absentValue())).isNull();
    assertThat(map).containsEntry(context.absentKey(), context.absentValue());
    assertThat(map).hasSize(context.initialSize() + 1);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = {Listener.DISABLED, Listener.REJECTING})
  void putIfAbsent_async_null(AsyncCache<Int, Int> cache, CacheContext context) {
    Int key = context.absentKey();
    Int newValue = context.absentValue();
    var future = new CompletableFuture<@Nullable Int>();

    cache.put(key, future);
    var worker = new AtomicReference<@Nullable Thread>();
    var writer = CompletableFuture.supplyAsync(() -> {
      worker.set(Thread.currentThread());
      return cache.synchronous().asMap().putIfAbsent(key, newValue);
    }, executor);

    // the worker must be waiting on the in-flight future when it completes with null
    var threadState = EnumSet.of(BLOCKED, WAITING);
    await().until(() -> {
      var thread = worker.get();
      return (thread != null) && threadState.contains(thread.getState());
    });
    future.complete(null);

    assertThat(writer).succeedsWithNull();
    assertThat(cache).containsEntry(key, newValue);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = {Listener.DISABLED, Listener.REJECTING})
  void putIfAbsent_async_null_replaced(AsyncCache<Int, Int> cache, CacheContext context) {
    Int key = context.absentKey();
    Int newValue = context.absentValue();
    Int replacement = context.absentKey();
    var future = new CompletableFuture<@Nullable Int>();

    cache.put(key, future);
    int dependents = future.getNumberOfDependents();
    var worker = new AtomicReference<@Nullable Thread>();
    var writer = CompletableFuture.supplyAsync(() -> {
      worker.set(Thread.currentThread());
      return cache.synchronous().asMap().putIfAbsent(key, newValue);
    }, executor);
    await().until(() -> future.getNumberOfDependents() > dependents);

    // The load completes with null while this computation holds the entry, so the worker reads it
    // as absent and waits to compute, and then finds the replacement instead
    var owner = Thread.currentThread();
    var completion = new AtomicReference<@Nullable CompletableFuture<?>>();
    cache.asMap().compute(key, (k, v) -> {
      completion.set(CompletableFuture.runAsync(() -> future.complete(null), executor));
      await().until(() -> isBlockedBy(worker.get(), owner));
      return CompletableFuture.completedFuture(replacement);
    });

    assertThat(writer).succeedsWith(replacement);
    assertThat(requireNonNull(completion.get())).succeedsWithNull();
    assertThat(cache).containsEntry(key, replacement);
  }

  /* --------------- remove --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void remove_nullKey(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.remove(null));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void remove_absent(Map<Int, Int> map, CacheContext context) {
    assertThat(map.remove(context.absentKey())).isNull();
    assertThat(map).hasSize(context.initialSize());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void remove_present(Map<Int, Int> map, CacheContext context) {
    var removed = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      Int value = requireNonNull(map.remove(key));
      removed.put(key, value);
    }
    int expectedSize = context.original().size() - context.firstMiddleLastKeys().size();
    assertThat(map).hasSize(expectedSize);

    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(removed).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = {Listener.DISABLED, Listener.REJECTING})
  void remove_async_null(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<@Nullable Int>();
    Int key = context.absentKey();

    cache.put(key, future);
    var start = new AtomicBoolean();
    var writer = CompletableFuture.supplyAsync(() -> {
      start.set(true);
      return cache.synchronous().asMap().remove(key);
    }, executor);

    await().untilTrue(start);
    future.complete(null);

    assertThat(writer).succeedsWithNull();
    assertThat(cache).doesNotContainKey(key);
  }

  /* --------------- remove conditionally --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void removeConditionally_nullKey(Map<Int, Int> map, CacheContext context) {
    assertThrows(NullPointerException.class, () -> map.remove(null, context.absentValue()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void removeConditionally_nullValue(Map<Int, Int> map, CacheContext context) {
    assertThat(map.remove(context.absentKey(), null)).isFalse(); // see ConcurrentHashMap
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void removeConditionally_nullKeyAndValue(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.remove(null, null));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void removeConditionally_absent(Map<Int, Int> map, CacheContext context) {
    assertThat(map.remove(context.absentKey(), context.absentValue())).isFalse();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void removeConditionally_presentKey(Map<Int, Int> map, CacheContext context) {
    for (Int key : context.firstMiddleLastKeys()) {
      assertThat(map.remove(key, key)).isFalse();
    }
    assertThat(map).hasSize(context.initialSize());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void removeConditionally_presentKeyAndValue(Map<Int, Int> map, CacheContext context) {
    var removed = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      Int value = requireNonNull(context.original().get(key));
      assertThat(map.remove(key, value)).isTrue();
      removed.put(key, value);
    }
    int count = context.firstMiddleLastKeys().size();
    assertThat(map).hasSize(context.initialSize() - count);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(removed).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY)
  void removeConditionally_sameInstance_badEquality(
      Map<Int, Object> map, CacheContext context) {
    var value = new BrokenEquality();
    map.put(context.absentKey(), value);
    assertThat(map.remove(context.absentKey(), value)).isTrue();
    assertThat(map).doesNotContainKey(context.absentKey());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      keys = ReferenceType.STRONG, values = ReferenceType.STRONG)
  void removeConditionally_byEquality(Map<Int, Int> map, CacheContext context) {
    // Strong values match the expected value of remove(k, v) by Objects.equals, not identity (the
    // *_byIdentity tests cover the weak and soft side). Int interning makes the populated value
    // identity-shared, so the probe must be a distinct but equal new Int(...); otherwise ==
    // short-circuits and a regression to identity matching passes every other test.
    var key = context.firstKey();
    var value = requireNonNull(context.original().get(key));

    assertThat(map.remove(key, new Int(value))).isTrue();
    assertThat(map).doesNotContainKey(key);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, values = ReferenceType.STRONG)
  void removeConditionally_brokenCachedEquality(Map<Int, Object> map, CacheContext context) {
    // The expected value is the equals receiver, as in ConcurrentHashMap and the bounded and async
    // caches; the cached value's equals throws here to catch a reversed receiver
    map.put(context.absentKey(), new ThrowingEquality());
    assertThat(map.remove(context.absentKey(), Int.valueOf(0))).isFalse();
    assertThat(map).containsKey(context.absentKey());
  }

  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("PMD.CollectionTypeMismatch")
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      values = ReferenceType.STRONG, removalListener = { Listener.DISABLED, Listener.REJECTING })
  void removeConditionally_failingExpectedEquality(Map<Int, Int> map, CacheContext context) {
    // the expected value's equals failing is not a load, so no view records it as one
    assertThrows(IllegalStateException.class, () ->
        map.remove(context.firstKey(), new FailingEquality()));
    assertThat(map).hasSize(context.initialSize());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = {Listener.DISABLED, Listener.REJECTING})
  void removeConditionally_async_null(AsyncCache<Int, Int> cache, CacheContext context) {
    Int key = context.absentKey();
    Int newValue = context.absentValue();
    var future = new CompletableFuture<@Nullable Int>();

    cache.put(key, future);
    var worker = new AtomicReference<@Nullable Thread>();
    var writer = CompletableFuture.supplyAsync(() -> {
      worker.set(Thread.currentThread());
      return cache.synchronous().asMap().remove(key, newValue);
    }, executor);

    // the worker must be waiting on the in-flight future when it completes with null
    var threadState = EnumSet.of(BLOCKED, WAITING);
    await().until(() -> {
      var thread = worker.get();
      return (thread != null) && threadState.contains(thread.getState());
    });
    future.complete(null);

    assertThat(writer).succeedsWith(false);
    assertThat(cache).doesNotContainKey(key);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY)
  void removeConditionally_async_incomplete(AsyncCache<Int, Int> cache, CacheContext context) {
    Int key = context.absentKey();
    Int value = context.absentValue();
    var future = new CompletableFuture<Int>();

    cache.put(key, future);
    var writer = new AtomicReference<@Nullable Thread>();
    var removal = CompletableFuture.supplyAsync(() -> {
      writer.set(Thread.currentThread());
      return cache.synchronous().asMap().remove(key, value);
    }, executor);

    // The conditional remove must block on the in-flight future (like replace), not short-circuit.
    var threadState = EnumSet.of(BLOCKED, WAITING);
    await().until(() -> {
      var thread = writer.get();
      return (thread != null) && threadState.contains(thread.getState());
    });
    future.complete(value);

    assertThat(removal).succeedsWith(true);
    assertThat(cache).doesNotContainKey(key);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(key, value).exclusively();
  }

  /* --------------- replace --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void replace_null(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.replace(nullKey(), Int.valueOf(1)));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void replace_nullValue(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.replace(Int.valueOf(1), nullValue()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void replace_nullKeyAndValue(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.replace(nullKey(), nullValue()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void replace_absent(Map<Int, Int> map, CacheContext context) {
    assertThat(map.replace(context.absentKey(), context.absentValue())).isNull();
    assertThat(map).doesNotContainKey(context.absentKey());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void replace_sameValue(Map<Int, Int> map, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      Int value = intern(new Int(context.original().get(key)));
      assertThat(map.replace(key, value)).isSameInstanceAs(context.original().get(key));
      assertThat(map).containsEntry(key, value);
      replaced.put(key, value);
    }
    assertThat(map).hasSize(context.initialSize());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void replace_sameInstance(Map<Int, Int> map, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      Int value = requireNonNull(context.original().get(key));
      assertThat(map.replace(key, value)).isSameInstanceAs(value);
      assertThat(map).containsEntry(key, value);
      replaced.put(key, value);
    }
    assertThat(map).hasSize(context.initialSize());

    if (context.isGuava()) {
      assertThat(context).removalNotifications().withCause(REPLACED)
          .contains(replaced).exclusively();
    } else {
      assertThat(context).removalNotifications().isEmpty();
    }
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void replace_differentValue(Map<Int, Int> map, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      Int oldValue = requireNonNull(context.original().get(key));
      assertThat(map.replace(key, context.absentValue())).isEqualTo(oldValue);
      assertThat(map).containsEntry(key, context.absentValue());
      replaced.put(key, oldValue);
    }
    assertThat(map).hasSize(context.initialSize());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = {Listener.DISABLED, Listener.REJECTING})
  void replace_async_null(AsyncCache<Int, Int> cache, CacheContext context) {
    Int key = context.absentKey();
    Int newValue = context.absentValue();
    var future = new CompletableFuture<@Nullable Int>();

    cache.put(key, future);
    var worker = new AtomicReference<@Nullable Thread>();
    var writer = CompletableFuture.supplyAsync(() -> {
      worker.set(Thread.currentThread());
      return cache.synchronous().asMap().replace(key, newValue);
    }, executor);

    // the worker must be waiting on the in-flight future when it completes with null
    var threadState = EnumSet.of(BLOCKED, WAITING);
    await().until(() -> {
      var thread = worker.get();
      return (thread != null) && threadState.contains(thread.getState());
    });
    future.complete(null);

    assertThat(writer).succeedsWithNull();
    assertThat(cache).doesNotContainKey(key);
  }

  /* --------------- replace conditionally --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void replaceConditionally_nullKey(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () ->
        map.replace(nullKey(), Int.valueOf(1), Int.valueOf(1)));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void replaceConditionally_nullOldValue(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () ->
        map.replace(Int.valueOf(1), nullValue(), Int.valueOf(1)));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void replaceConditionally_nullNewValue(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () ->
        map.replace(Int.valueOf(1), Int.valueOf(1), nullValue()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void replaceConditionally_nullKeyAndOldValue(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () ->
        map.replace(nullKey(), nullValue(), Int.valueOf(1)));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void replaceConditionally_nullKeyAndNewValue(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () ->
        map.replace(nullKey(), Int.valueOf(1), nullValue()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void replaceConditionally_nullOldAndNewValue(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () ->
        map.replace(Int.valueOf(1), nullValue(), nullValue()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void replaceConditionally_nullKeyAndValues(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () ->
        map.replace(nullKey(), nullValue(), nullValue()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void replaceConditionally_absent(Map<Int, Int> map, CacheContext context) {
    Int key = context.absentKey();
    assertThat(map.replace(key, key, key)).isFalse();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void replaceConditionally_wrongOldValue(Map<Int, Int> map, CacheContext context) {
    for (Int key : context.firstMiddleLastKeys()) {
      Int value = requireNonNull(context.original().get(key));
      assertThat(map.replace(key, key, context.absentKey())).isFalse();
      assertThat(map).containsEntry(key, value);
    }
    assertThat(map).hasSize(context.initialSize());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(compute = Compute.SYNC, implementation = Implementation.Caffeine,
      maximumSize = Maximum.FULL,
      population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void replaceConditionally_wrongOldValue_noMaintenance(
      Map<Int, Int> map, CacheContext context) {
    int submitted = context.executor().submitted();
    for (Int key : context.firstMiddleLastKeys()) {
      assertThat(map.replace(key, context.absentValue(), context.absentValue())).isFalse();
    }
    assertWithMessage("a healthy entry scheduled a maintenance cycle")
        .that(context.executor().submitted()).isEqualTo(submitted);
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void replaceConditionally_sameValue(Cache<Int, Int> cache, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      var oldValue = requireNonNull(cache.asMap().get(key));
      var newValue = intern(new Int(cache.asMap().get(key)));
      assertThat(cache.asMap().replace(key, oldValue, newValue)).isTrue();
      assertThat(cache).containsEntry(key, newValue);
      replaced.put(key, oldValue);
    }
    assertThat(cache).hasSize(context.initialSize());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void replaceConditionally_sameInstance(Map<Int, Int> map, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      Int value = requireNonNull(context.original().get(key));
      assertThat(map.replace(key, value, value)).isTrue();
      assertThat(map).containsEntry(key, value);
      replaced.put(key, value);
    }
    assertThat(map).hasSize(context.initialSize());

    if (context.isGuava()) {
      assertThat(context).removalNotifications().withCause(REPLACED)
          .contains(replaced).exclusively();
    } else {
      assertThat(context).removalNotifications().isEmpty();
    }
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY)
  void replaceConditionally_sameInstance_badEquality(
      Map<Int, Object> map, CacheContext context) {
    var value = new BrokenEquality();
    map.put(context.absentKey(), value);
    assertThat(map.replace(context.absentKey(), value, context.absentValue())).isTrue();
    assertThat(map).containsEntry(context.absentKey(), context.absentValue());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, values = ReferenceType.STRONG)
  void replaceConditionally_brokenCachedEquality(Map<Int, Object> map, CacheContext context) {
    // The expected old value is the equals receiver; the cached value's equals is never invoked.
    map.put(context.absentKey(), new ThrowingEquality());
    assertThat(map.replace(context.absentKey(), Int.valueOf(0), new Int(1))).isFalse();
    assertThat(map).containsKey(context.absentKey());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      keys = ReferenceType.STRONG, values = ReferenceType.STRONG)
  void replaceConditionally_byEquality(Map<Int, Int> map, CacheContext context) {
    // Strong values match the expected old value of replace(k, old, new) by Objects.equals, not
    // identity (the *_byIdentity tests cover the weak and soft side). Int interning makes the
    // populated value identity-shared, so the probe must be a distinct but equal new Int(...);
    // otherwise == short-circuits and a regression to identity matching passes every other test.
    var key = context.firstKey();
    var value = requireNonNull(context.original().get(key));

    assertThat(map.replace(key, new Int(value), context.absentValue())).isTrue();
    assertThat(map).containsEntry(key, context.absentValue());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void replaceConditionally_differentValue(Map<Int, Int> map, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      Int value = requireNonNull(context.original().get(key));
      assertThat(map.replace(key, value, context.absentValue())).isTrue();
      assertThat(map).containsEntry(key, context.absentValue());
      replaced.put(key, value);
    }
    assertThat(map).hasSize(context.initialSize());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = {Listener.DISABLED, Listener.REJECTING})
  void replaceConditionally_async_null(
      AsyncCache<Int, Int> cache, CacheContext context) {
    Int key = context.absentKey();
    Int newValue = context.absentValue();
    var future = new CompletableFuture<@Nullable Int>();

    cache.put(key, future);
    var worker = new AtomicReference<@Nullable Thread>();
    var writer = CompletableFuture.supplyAsync(() -> {
      worker.set(Thread.currentThread());
      return cache.synchronous().asMap().replace(key, key, newValue);
    }, executor);

    // the worker must be waiting on the in-flight future when it completes with null
    var threadState = EnumSet.of(BLOCKED, WAITING);
    await().until(() -> {
      var thread = worker.get();
      return (thread != null) && threadState.contains(thread.getState());
    });
    future.complete(null);

    assertThat(writer).succeedsWith(false);
    assertThat(cache).doesNotContainKey(key);
  }

  /* --------------- replaceAll --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void replaceAll_null(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.replaceAll(nullBiFunction()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void replaceAll_nullValue(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.replaceAll((key, value) -> nullValue()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void replaceAll_sameInstance(Map<Int, Int> map, CacheContext context) {
    map.replaceAll((key, value) -> value);
    assertThat(map).containsExactlyEntriesIn(context.original());

    if (context.isGuava()) {
      assertThat(context).removalNotifications().withCause(REPLACED)
          .contains(context.original()).exclusively();
    } else {
      assertThat(context).removalNotifications().isEmpty();
    }
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void replaceAll_differentValue(Map<Int, Int> map, CacheContext context) {
    map.replaceAll((key, value) -> key);
    map.forEach((key, value) -> assertThat(value).isEqualTo(key));
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.SINGLETON)
  void replaceAll_removed(Map<Int, Int> map, CacheContext context) {
    var started = new AtomicBoolean();
    var computing = new AtomicBoolean();
    var writer = new AtomicReference<@Nullable Thread>();

    var future = CompletableFuture.runAsync(() -> {
      started.set(true);
      await().untilTrue(computing);
      writer.set(Thread.currentThread());
      map.replaceAll((k, v) -> context.absentValue());
    }, executor);

    map.compute(context.firstKey(), (key, value) -> {
      await().untilTrue(started);
      computing.set(true);

      var threadState = EnumSet.of(BLOCKED, WAITING);
      await().until(() -> {
        var thread = writer.get();
        return (thread != null) && threadState.contains(thread.getState());
      });

      return null;
    });

    assertThat(map).isEmpty();
    assertThat(future).succeedsWithNull();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.firstKey(), requireNonNull(context.original().get(context.firstKey())))
        .exclusively();
  }

  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.SINGLETON,
      keys = ReferenceType.STRONG, values = ReferenceType.STRONG)
  void replaceAll_appliedOncePerKey(Map<Int, Int> map, CacheContext context) {
    var invocations = new AtomicInteger();
    var started = new AtomicBoolean();

    // a dedicated thread rather than the shared pool, which may not schedule it promptly
    var writer = new Thread(() -> {
      started.set(true);
      map.put(context.firstKey(), context.absentValue());
    });
    writer.setDaemon(true);

    map.replaceAll((key, value) -> {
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
    assertThat(map).containsEntry(context.firstKey(), context.absentValue());
  }

  /* --------------- computeIfAbsent --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void computeIfAbsent_nullKey(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.computeIfAbsent(nullKey(), Int::negate));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void computeIfAbsent_nullMappingFunction(Map<Int, Int> map, CacheContext context) {
    assertThrows(NullPointerException.class, () ->
        map.computeIfAbsent(context.absentKey(), nullFunction()));
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void computeIfAbsent_nullValue(Map<Int, Int> map, CacheContext context) {
    assertThat(map.computeIfAbsent(context.absentKey(), key -> null)).isNull();
    assertThat(context).stats().hits(0).misses(1).success(0).failures(1);
    assertThat(map).hasSize(context.initialSize());
  }

  @CacheSpec
  @ParameterizedTest
  void computeIfAbsent_recursive(Map<Int, Int> map, CacheContext context) {
    var mappingFunction = new Function<Int, Int>() {
      @Override public Int apply(Int key) {
        return map.computeIfAbsent(key, this);
      }
    };
    var error = assertThrows(Throwable.class,
        () -> map.computeIfAbsent(context.absentKey(), mappingFunction));
    assertThat(error.getClass()).isAnyOf(StackOverflowError.class, IllegalStateException.class);
  }

  @CacheSpec
  @ParameterizedTest
  void computeIfAbsent_pingpong(Map<Int, Int> map, CacheContext context) {
    var mappingFunction = new Function<Int, Int>() {
      @Override public Int apply(Int key) {
        return map.computeIfAbsent(key.negate(), this);
      }
    };
    var error = assertThrows(Throwable.class,
        () -> map.computeIfAbsent(context.absentKey(), mappingFunction));
    assertThat(error.getClass()).isAnyOf(StackOverflowError.class, IllegalStateException.class);
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void computeIfAbsent_error(Map<Int, Int> map, CacheContext context) {
    assertThrows(ExpectedError.class, () ->
        map.computeIfAbsent(context.absentKey(), key -> { throw ExpectedError.INSTANCE; }));
    assertThat(map).containsExactlyEntriesIn(context.original());
    assertThat(context).stats().hits(0).misses(1).success(0).failures(1);
    assertThat(map.computeIfAbsent(context.absentKey(), key -> key)).isEqualTo(context.absentKey());
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void computeIfAbsent_present(Map<Int, Int> map, CacheContext context) {
    for (Int key : context.firstMiddleLastKeys()) {
      Int value = requireNonNull(context.original().get(key));
      assertThat(map.computeIfAbsent(key, k -> { throw new AssertionError(); })).isEqualTo(value);
    }
    assertThat(map).hasSize(context.initialSize());
    int count = context.firstMiddleLastKeys().size();
    assertThat(context).stats().hits(count).misses(0).success(0).failures(0);
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void computeIfAbsent_absent(Map<Int, Int> map, CacheContext context) {
    assertThat(map.computeIfAbsent(context.absentKey(), key -> context.absentValue()))
        .isEqualTo(context.absentValue());
    assertThat(context).stats().hits(0).misses(1).success(1).failures(0);
    assertThat(map).containsEntry(context.absentKey(), context.absentValue());
    assertThat(map).hasSize(context.initialSize() + 1);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = {Listener.DISABLED, Listener.REJECTING})
  void computeIfAbsent_async_null(AsyncCache<Int, Int> cache, CacheContext context) {
    Int key = context.absentKey();
    Int newValue = context.absentValue();
    var future = new CompletableFuture<@Nullable Int>();

    cache.put(key, future);
    var worker = new AtomicReference<@Nullable Thread>();
    var writer = CompletableFuture.supplyAsync(() -> {
      worker.set(Thread.currentThread());
      return cache.synchronous().asMap().computeIfAbsent(key, k -> newValue);
    }, executor);

    // the worker must be waiting on the in-flight future when it completes with null
    var threadState = EnumSet.of(BLOCKED, WAITING);
    await().until(() -> {
      var thread = worker.get();
      return (thread != null) && threadState.contains(thread.getState());
    });
    future.complete(null);

    assertThat(writer).succeedsWith(newValue);
    assertThat(cache).containsEntry(key, newValue);
  }

  /* --------------- computeIfPresent --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void computeIfPresent_nullKey(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () ->
        map.computeIfPresent(nullValue(), (key, value) -> key.negate()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void computeIfPresent_nullMappingFunction(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () ->
        map.computeIfPresent(Int.valueOf(1), nullBiFunction()));
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void computeIfPresent_nullValue(Map<Int, Int> map, CacheContext context) {
    var removed = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      map.computeIfPresent(key, (k, v) -> null);
      removed.put(key, requireNonNull(context.original().get(key)));
    }

    int count = context.firstMiddleLastKeys().size();
    assertThat(map).hasSize(context.initialSize() - count);
    assertThat(context).stats().hits(0).misses(0).success(0).failures(count);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(removed).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void computeIfPresent_recursive(Map<Int, Int> map, CacheContext context) {
    // As we cannot provide immediate checking without an expensive solution, e.g. ThreadLocal,
    // instead we assert that a stack overflow error will occur to inform the developer (vs
    // a live-lock or deadlock alternative).
    var mappingFunction = new BiFunction<Int, Int, @Nullable Int>() {
      boolean recursed;

      @Override public @Nullable Int apply(Int key, Int value) {
        if (recursed) {
          throw ExpectedError.STACK_OVERFLOW;
        }
        recursed = true;
        return map.computeIfPresent(key, this);
      }
    };
    assertThrows(StackOverflowError.class, () ->
        map.computeIfPresent(context.firstKey(), mappingFunction));
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void computeIfPresent_pingpong(Map<Int, Int> map, CacheContext context) {
    // As we cannot provide immediate checking without an expensive solution, e.g. ThreadLocal,
    // instead we assert that a stack overflow error will occur to inform the developer (vs
    // a live-lock or deadlock alternative).
    var mappingFunction = new BiFunction<Int, Int, @Nullable Int>() {
      int recursed;

      @Override public @Nullable Int apply(Int key, Int value) {
        if (++recursed == 2) {
          throw ExpectedError.STACK_OVERFLOW;
        }
        return map.computeIfPresent(context.lastKey(), this);
      }
    };
    assertThrows(StackOverflowError.class, () ->
        map.computeIfPresent(context.firstKey(), mappingFunction));
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void computeIfPresent_error(Map<Int, Int> map, CacheContext context) {
    assertThrows(ExpectedError.class, () -> map.computeIfPresent(context.firstKey(),
        (key, value) -> { throw ExpectedError.INSTANCE; }));
    assertThat(map).isEqualTo(context.original());
    assertThat(context).stats().hits(0).misses(0).success(0).failures(1);
    assertThat(map.computeIfPresent(context.firstKey(), (k, v) -> k.negate()))
        .isEqualTo(context.firstKey().negate());
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void computeIfPresent_throwsCheckedException(Map<Int, Int> map, CacheContext context) {
    assertThrows(IOException.class, () -> map.computeIfPresent(context.firstKey(),
        (key, value) -> { throw uncheckedThrow(new IOException()); }));
    assertThat(map).isEqualTo(context.original());
    assertThat(context).stats().hits(0).misses(0).success(0).failures(1);
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void computeIfPresent_absent(Map<Int, Int> map, CacheContext context) {
    assertThat(map.computeIfPresent(context.absentKey(), (key, value) -> value)).isNull();
    assertThat(map).doesNotContainKey(context.absentKey());
    assertThat(map).hasSize(context.initialSize());
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void computeIfPresent_present_sameValue(Map<Int, Int> map, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      var value = intern(new Int(context.original().get(key)));
      assertThat(map.computeIfPresent(key, (k, v) -> value)).isSameInstanceAs(value);
      replaced.put(key, value);
    }
    int count = context.firstMiddleLastKeys().size();
    assertThat(context).stats().hits(0).misses(0).success(count).failures(0);

    assertThat(map).hasSize(context.initialSize());
    assertThat(map).containsAtLeastEntriesIn(replaced);
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void computeIfPresent_present_sameInstance(Map<Int, Int> map, CacheContext context) {
    for (Int key : context.firstMiddleLastKeys()) {
      assertThat(map.computeIfPresent(key, (k, v) -> v))
          .isSameInstanceAs(context.original().get(key));
    }
    int count = context.firstMiddleLastKeys().size();
    assertThat(context).stats().hits(0).misses(0).success(count).failures(0);

    for (Int key : context.firstMiddleLastKeys()) {
      assertThat(map).containsEntry(key, context.original().get(key));
    }
    assertThat(map).hasSize(context.initialSize());
    assertThat(context).removalNotifications().isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void computeIfPresent_present_differentValue(Map<Int, Int> map, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      assertThat(map.computeIfPresent(key, (k, v) -> k)).isEqualTo(key);
      replaced.put(key, requireNonNull(context.original().get(key)));
    }
    int count = context.firstMiddleLastKeys().size();
    assertThat(context).stats().hits(0).misses(0).success(count).failures(0);

    for (Int key : context.firstMiddleLastKeys()) {
      assertThat(map).containsEntry(key, key);
    }
    assertThat(map).hasSize(context.initialSize());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = {Listener.DISABLED, Listener.REJECTING})
  void computeIfPresent_async_null(AsyncCache<Int, Int> cache, CacheContext context) {
    Int key = context.absentKey();
    Int newValue = context.absentValue();
    var future = new CompletableFuture<@Nullable Int>();

    cache.put(key, future);
    var worker = new AtomicReference<@Nullable Thread>();
    var writer = CompletableFuture.supplyAsync(() -> {
      worker.set(Thread.currentThread());
      return cache.synchronous().asMap().computeIfPresent(key, (k, oldValue) -> newValue);
    }, executor);

    // the worker must be waiting on the in-flight future when it completes with null
    var threadState = EnumSet.of(BLOCKED, WAITING);
    await().until(() -> {
      var thread = worker.get();
      return (thread != null) && threadState.contains(thread.getState());
    });
    future.complete(null);

    assertThat(writer).succeedsWithNull();
    assertThat(cache).doesNotContainKey(key);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, keys = ReferenceType.STRONG,
      values = ReferenceType.STRONG, compute = Compute.SYNC, maximumSize = Maximum.FULL,
      weigher = CacheWeigher.MOCKITO, expiry = CacheExpiry.MOCKITO, expiryTime = Expire.FOREVER)
  void computeIfPresent_present_callerKey(Map<Int, Int> map, CacheContext context) {
    // The remapping function, weigher, and Expiry receive the caller's key instance, not the
    // equal-but-distinct stored one, so a key carrying hidden state is honored (matching CHM)
    when(context.weigher().weigh(any(), any())).thenReturn(1);
    when(context.expiry().expireAfterCreate(any(), any(), anyLong())).thenReturn(Long.MAX_VALUE);
    when(context.expiry().expireAfterUpdate(any(), any(), anyLong(), anyLong()))
        .thenReturn(Long.MAX_VALUE);

    var received = new Int[1];
    var caller = new Int(context.absentKey());
    map.put(context.absentKey(), context.absentKey());
    map.computeIfPresent(caller, (key, value) -> {
      received[0] = key;
      return context.absentValue();
    });

    assertThat(received[0]).isSameInstanceAs(caller);
    verify(context.weigher()).weigh(same(caller), any());
    verify(context.expiry()).expireAfterUpdate(same(caller), any(), anyLong(), anyLong());
  }

  /* --------------- compute --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void compute_nullKey(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () ->
        map.compute(nullKey(), (key, value) -> key.negate()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void compute_nullMappingFunction(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.compute(Int.valueOf(1), nullBiFunction()));
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void compute_remove(Map<Int, Int> map, CacheContext context) {
    var removed = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      assertThat(map.compute(key, (k, v) -> null)).isNull();
      removed.put(key, requireNonNull(context.original().get(key)));
    }

    int count = context.firstMiddleLastKeys().size();
    assertThat(map).hasSize(context.initialSize() - count);
    assertThat(context).stats().hits(0).misses(0).success(0).failures(count);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(removed).exclusively();
  }

  @CacheSpec
  @ParameterizedTest
  void compute_recursive(Map<Int, Int> map, CacheContext context) {
    var mappingFunction = new BiFunction<Int, @Nullable Int, @Nullable Int>() {
      @Override public @Nullable Int apply(Int key, @Nullable Int value) {
        return map.compute(key, this);
      }
    };
    var error = assertThrows(Throwable.class,
        () -> map.compute(context.absentKey(), mappingFunction));
    assertThat(error.getClass()).isAnyOf(StackOverflowError.class, IllegalStateException.class);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY)
  void compute_pingpong(Map<Int, Int> map) {
    var key1 = Int.valueOf(1);
    var key2 = Int.valueOf(2);
    var mappingFunction = new BiFunction<Int, @Nullable Int, @Nullable Int>() {
      @Override public @Nullable Int apply(Int key, @Nullable Int value) {
        return map.compute(key.equals(key1) ? key2 : key1, this);
      }
    };
    var error = assertThrows(Throwable.class, () -> map.compute(key1, mappingFunction));
    assertThat(error.getClass()).isAnyOf(StackOverflowError.class, IllegalStateException.class);
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void compute_error(Map<Int, Int> map, CacheContext context) {
    assertThrows(IllegalStateException.class, () ->
        map.compute(context.absentKey(), (key, value) -> { throw new IllegalStateException(); }));
    assertThat(map).isEqualTo(context.original());
    assertThat(context).stats().hits(0).misses(0).success(0).failures(1);
    assertThat(map.compute(context.absentKey(), (k, v) -> intern(k.negate())))
        .isEqualTo(context.absentKey().negate());
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void compute_throwsCheckedException(Map<Int, Int> map, CacheContext context) {
    assertThrows(IOException.class, () -> map.compute(context.absentKey(),
        (key, value) -> { throw uncheckedThrow(new IOException()); }));
    assertThat(map).isEqualTo(context.original());
    assertThat(context).stats().hits(0).misses(0).success(0).failures(1);
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void compute_absent_nullValue(Map<Int, Int> map, CacheContext context) {
    assertThat(map.compute(context.absentKey(), (key, value) -> null)).isNull();
    assertThat(context).stats().hits(0).misses(0).success(0).failures(1);
    assertThat(map.get(context.absentKey())).isNull();
    assertThat(map).hasSize(context.initialSize());
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void compute_absent(Map<Int, Int> map, CacheContext context) {
    assertThat(map.compute(context.absentKey(), (key, value) -> context.absentValue()))
        .isEqualTo(context.absentValue());
    assertThat(context).stats().hits(0).misses(0).success(1).failures(0);
    assertThat(map).containsEntry(context.absentKey(), context.absentValue());
    assertThat(map).hasSize(1 + context.initialSize());
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void compute_sameValue(Map<Int, Int> map, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      Int value = intern(new Int(context.original().get(key)));
      assertThat(map.compute(key, (k, v) -> value)).isSameInstanceAs(value);
      replaced.put(key, value);
    }
    int count = context.firstMiddleLastKeys().size();
    assertThat(context).stats().hits(0).misses(0).success(count).failures(0);

    assertThat(map).hasSize(context.initialSize());
    assertThat(map).containsAtLeastEntriesIn(replaced);
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void compute_sameInstance(Map<Int, Int> map, CacheContext context) {
    for (Int key : context.firstMiddleLastKeys()) {
      Int value = requireNonNull(context.original().get(key));
      assertThat(map.compute(key, (k, v) -> value)).isSameInstanceAs(value);
    }
    int count = context.firstMiddleLastKeys().size();
    assertThat(context).stats().hits(0).misses(0).success(count).failures(0);

    for (Int key : context.firstMiddleLastKeys()) {
      Int value = requireNonNull(context.original().get(key));
      assertThat(map).containsEntry(key, value);
    }
    assertThat(map).hasSize(context.initialSize());
    assertThat(context).removalNotifications().isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void compute_differentValue(Map<Int, Int> map, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      assertThat(map.compute(key, (k, v) -> k)).isEqualTo(key);
      replaced.put(key, requireNonNull(context.original().get(key)));
    }
    int count = context.firstMiddleLastKeys().size();
    assertThat(context).stats().hits(0).misses(0).success(count).failures(0);

    for (Int key : context.firstMiddleLastKeys()) {
      assertThat(map).containsEntry(key, key);
    }
    assertThat(map).hasSize(context.initialSize());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = {Listener.DISABLED, Listener.REJECTING})
  void compute_async_null(AsyncCache<Int, Int> cache, CacheContext context) {
    Int key = context.absentKey();
    Int newValue = context.absentValue();
    var future = new CompletableFuture<@Nullable Int>();

    cache.put(key, future);
    var worker = new AtomicReference<@Nullable Thread>();
    var compute = CompletableFuture.supplyAsync(() -> {
      worker.set(Thread.currentThread());
      return cache.synchronous().asMap().compute(key, (k, oldValue) -> newValue);
    }, executor);

    // the worker must be waiting on the in-flight future when it completes with null
    var threadState = EnumSet.of(BLOCKED, WAITING);
    await().until(() -> {
      var thread = worker.get();
      return (thread != null) && threadState.contains(thread.getState());
    });
    future.complete(null);

    assertThat(compute).succeedsWith(newValue);
    assertThat(cache).containsEntry(key, newValue);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, keys = ReferenceType.STRONG,
      values = ReferenceType.STRONG, compute = Compute.SYNC, maximumSize = Maximum.FULL,
      weigher = CacheWeigher.MOCKITO, expiry = CacheExpiry.MOCKITO, expiryTime = Expire.FOREVER)
  void compute_present_callerKey(Map<Int, Int> map, CacheContext context) {
    // The remapping function, weigher, and Expiry receive the caller's key instance, not the
    // equal-but-distinct stored one, so a key carrying hidden state is honored (matching CHM)
    when(context.weigher().weigh(any(), any())).thenReturn(1);
    when(context.expiry().expireAfterCreate(any(), any(), anyLong())).thenReturn(Long.MAX_VALUE);
    when(context.expiry().expireAfterUpdate(any(), any(), anyLong(), anyLong()))
        .thenReturn(Long.MAX_VALUE);

    var received = new Int[1];
    var caller = new Int(context.absentKey());
    map.put(context.absentKey(), context.absentKey());
    map.compute(caller, (key, value) -> {
      received[0] = key;
      return context.absentValue();
    });

    assertThat(received[0]).isSameInstanceAs(caller);
    verify(context.weigher()).weigh(same(caller), any());
    verify(context.expiry()).expireAfterUpdate(same(caller), any(), anyLong(), anyLong());
  }

  /* --------------- merge --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void merge_nullKey(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () ->
        map.merge(nullKey(), Int.valueOf(1), (oldValue, value) -> oldValue.negate()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void merge_nullValue(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () ->
        map.merge(Int.valueOf(1), nullValue(), (oldValue, value) -> oldValue.negate()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void merge_nullMappingFunction(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () ->
        map.merge(Int.valueOf(1), Int.valueOf(1), nullBiFunction()));
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void merge_remove(Map<Int, Int> map, CacheContext context) {
    var removed = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      Int value = requireNonNull(context.original().get(key));
      assertThat(map.merge(key, value, (oldValue, v) -> null)).isNull();
      removed.put(key, value);
    }
    int count = context.firstMiddleLastKeys().size();
    assertThat(map).hasSize(context.initialSize() - count);
    assertThat(context).stats().hits(0).misses(0).success(0).failures(count);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(removed).exclusively();
  }

  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  @ParameterizedTest
  void merge_recursive(Map<Int, Int> map, CacheContext context) {
    var mappingFunction = new BiFunction<Int, Int, @Nullable Int>() {
      boolean recursed;

      @Override public @Nullable Int apply(Int oldValue, Int value) {
        if (recursed) {
          throw ExpectedError.STACK_OVERFLOW;
        }
        recursed = true;
        return map.merge(context.firstKey(), oldValue, this);
      }
    };
    Int firstValue = requireNonNull(context.original().get(context.firstKey()));
    assertThrows(StackOverflowError.class, () ->
        map.merge(context.firstKey(), firstValue, mappingFunction));
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void merge_pingpong(Map<Int, Int> map, CacheContext context) {
    // As we cannot provide immediate checking without an expensive solution, e.g. ThreadLocal,
    // instead we assert that a stack overflow error will occur to inform the developer (vs
    // a live-lock or deadlock alternative).
    var mappingFunction = new BiFunction<Int, Int, @Nullable Int>() {
      int recursed;

      @Override public @Nullable Int apply(Int oldValue, Int value) {
        if (++recursed == 2) {
          throw ExpectedError.STACK_OVERFLOW;
        }
        return map.merge(context.lastKey(),
            requireNonNull(context.original().get(context.lastKey())), this);
      }
    };
    assertThrows(StackOverflowError.class, () ->
        map.merge(context.firstKey(),
            requireNonNull(context.original().get(context.firstKey())), mappingFunction));
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void merge_error(Map<Int, Int> map, CacheContext context) {
    assertThrows(ExpectedError.class, () ->
        map.merge(context.firstKey(), requireNonNull(context.original().get(context.firstKey())),
            (oldValue, value) -> { throw ExpectedError.INSTANCE; }));
    assertThat(map).containsExactlyEntriesIn(context.original());
    assertThat(context).stats().hits(0).misses(0).success(0).failures(1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void merge_throwsCheckedException(Map<Int, Int> map, CacheContext context) {
    assertThrows(IOException.class, () ->
        map.merge(context.firstKey(), requireNonNull(context.original().get(context.firstKey())),
            (oldValue, value) -> { throw uncheckedThrow(new IOException()); }));
    assertThat(map).containsExactlyEntriesIn(context.original());
    assertThat(context).stats().hits(0).misses(0).success(0).failures(1);
  }

  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void merge_absent(Map<Int, Int> map, CacheContext context) {
    Int result = map.merge(context.absentKey(),
        context.absentValue(), (oldValue, value) -> value);
    assertThat(result).isEqualTo(context.absentValue());

    assertThat(context).stats().hits(0).misses(0).success(context.isGuava() ? 1 : 0).failures(0);
    assertThat(map).containsEntry(context.absentKey(), context.absentValue());
    assertThat(map).hasSize(1 + context.initialSize());
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void merge_sameValue(Map<Int, Int> map, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      Int value = intern(new Int(context.original().get(key)));
      assertThat(map.merge(key, key.negate(), (oldValue, v) -> value)).isSameInstanceAs(value);
      replaced.put(key, value);
    }
    int count = context.firstMiddleLastKeys().size();
    assertThat(context).stats().hits(0).misses(0).success(count).failures(0);

    assertThat(map).hasSize(context.initialSize());
    assertThat(map).containsAtLeastEntriesIn(replaced);
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void merge_sameInstance(Map<Int, Int> map, CacheContext context) {
    for (Int key : context.firstMiddleLastKeys()) {
      Int value = requireNonNull(context.original().get(key));
      assertThat(map.merge(key, key.negate(), (oldValue, v) -> value)).isSameInstanceAs(value);
    }
    int count = context.isGuava() ? 0 : context.firstMiddleLastKeys().size();
    assertThat(context).stats().hits(0).misses(0).success(count).failures(0);

    for (Int key : context.firstMiddleLastKeys()) {
      Int value = requireNonNull(context.original().get(key));
      assertThat(map).containsEntry(key, value);
    }
    assertThat(map).hasSize(context.initialSize());
    assertThat(context).removalNotifications().isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void merge_differentValue(Map<Int, Int> map, CacheContext context) {
    var replaced = new HashMap<Int, Int>();
    for (Int key : context.firstMiddleLastKeys()) {
      assertThat(map.merge(key, key, (oldValue, v) -> intern(oldValue.add(v)))).isEqualTo(0);
      replaced.put(key, requireNonNull(context.original().get(key)));
    }
    int count = context.firstMiddleLastKeys().size();
    assertThat(context).stats().hits(0).misses(0).success(count).failures(0);

    for (Int key : context.firstMiddleLastKeys()) {
      assertThat(map).containsEntry(key, Int.valueOf(0));
    }
    assertThat(map).hasSize(context.initialSize());
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(replaced).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = {Listener.DISABLED, Listener.REJECTING})
  void merge_async_null(AsyncCache<Int, Int> cache, CacheContext context) {
    Int key = context.absentKey();
    Int newValue = context.absentValue();
    var future = new CompletableFuture<@Nullable Int>();

    cache.put(key, future);
    var worker = new AtomicReference<@Nullable Thread>();
    var writer = CompletableFuture.supplyAsync(() -> {
      worker.set(Thread.currentThread());
      return cache.synchronous().asMap()
          .merge(key, newValue, (k, oldValue) -> newValue.add(1));
    }, executor);

    // the worker must be waiting on the in-flight future when it completes with null
    var threadState = EnumSet.of(BLOCKED, WAITING);
    await().until(() -> {
      var thread = worker.get();
      return (thread != null) && threadState.contains(thread.getState());
    });
    future.complete(null);

    assertThat(writer).succeedsWith(newValue);
    assertThat(cache).containsEntry(key, newValue);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.EMPTY,
      removalListener = {Listener.DISABLED, Listener.REJECTING})
  void merge_async_incomplete(AsyncCache<Int, @Nullable Int> cache, CacheContext context) {
    var waiting = new AtomicBoolean();
    var writer = new AtomicReference<@Nullable Thread>();
    var future = new CompletableFuture<@Nullable Int>() {
      @Override public boolean isDone() {
        if (Thread.currentThread() == writer.get()) {
          waiting.set(true);
        }
        return super.isDone();
      }
    };
    var result = new AtomicReference<@Nullable CompletableFuture<Int>>();
    cache.synchronous().put(context.absentKey(), context.absentValue());
    cache.asMap().compute(context.absentKey(), (key, value) -> {
      result.set(CompletableFuture.supplyAsync(() -> {
        writer.set(Thread.currentThread());
        return requireNonNull(cache.synchronous().asMap().merge(context.absentKey(),
            context.absentKey(), (v1, v2) -> new Int(v1.intValue() * v2.intValue())));
      }, executor));

      var threadState = EnumSet.of(BLOCKED, WAITING);
      await().until(() -> {
        var thread = writer.get();
        return (thread != null) && threadState.contains(thread.getState());
      });
      return future;
    });

    // The load completes with a value, so only a merge that waited for it combines the two
    await().untilTrue(waiting);
    future.complete(context.absentValue());
    assertThat(result.get()).succeedsWith(
        new Int(context.absentValue().intValue() * context.absentKey().intValue()));
  }


  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, keys = ReferenceType.STRONG,
      values = ReferenceType.STRONG, compute = Compute.SYNC, maximumSize = Maximum.FULL,
      weigher = CacheWeigher.MOCKITO, expiry = CacheExpiry.MOCKITO, expiryTime = Expire.FOREVER)
  void merge_present_callerKey(Map<Int, Int> map, CacheContext context) {
    // merge's remapping function is value-only (no key), but the operation still routes the
    // caller's key to the weigher and Expiry
    when(context.weigher().weigh(any(), any())).thenReturn(1);
    when(context.expiry().expireAfterCreate(any(), any(), anyLong())).thenReturn(Long.MAX_VALUE);
    when(context.expiry().expireAfterUpdate(any(), any(), anyLong(), anyLong()))
        .thenReturn(Long.MAX_VALUE);

    var caller = new Int(context.absentKey());
    map.put(context.absentKey(), context.absentKey());
    map.merge(caller, context.absentValue(), Int::add);

    verify(context.weigher()).weigh(same(caller), any());
    verify(context.expiry()).expireAfterUpdate(same(caller), any(), anyLong(), anyLong());
  }

  /* --------------- equals / hashCode --------------- */

  @CheckNoStats
  @ParameterizedTest
  @SuppressFBWarnings("EC_NULL_ARG")
  @SuppressWarnings({"ConstantExpression", "ConstantValue"})
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void equals_null(Map<Int, Int> map) {
    assertThat(map.equals(null)).isFalse();
  }

  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings({"EqualsWithItself", "SelfEquals"})
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void equals_self(Map<Int, Int> map) {
    assertThat(map.equals(map)).isTrue();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void equals(Map<Int, Int> map, CacheContext context) {
    assertThat(map.equals(context.original())).isTrue();
    assertThat(context.original().equals(map)).isTrue();

    assertThat(map.equals(context.absent())).isFalse();
    assertThat(context.absent().equals(map)).isFalse();

    if (!map.isEmpty()) {
      var other = ImmutableMap.copyOf(Maps.transformValues(map, Int::negate));
      assertThat(map.equals(other)).isFalse();
      assertThat(other.equals(map)).isFalse();
    }
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void hashCode(Map<Int, Int> map, CacheContext context) {
    assertThat(map.hashCode()).isEqualTo(context.original().hashCode());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void equalsAndHashCodeFail_empty(Map<Int, Int> map) {
    var other = Int.mapOf(1, -1, 2, -2, 3, -3);
    assertThat(map.equals(other)).isFalse();
    assertThat(other.equals(map)).isFalse();
    assertThat(map.hashCode()).isNotEqualTo(other.hashCode());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void equalsAndHashCodeFail_present(Map<Int, Int> map) {
    var other = Int.mapOf(1, -1, 2, -2, 3, -3);
    assertThat(map.equals(other)).isFalse();
    assertThat(other.equals(map)).isFalse();
    assertThat(map.hashCode()).isNotEqualTo(other.hashCode());

    var empty = Map.<Int, Int>of();
    assertThat(map.equals(empty)).isFalse();
    assertThat(empty.equals(map)).isFalse();
    assertThat(map.hashCode()).isNotEqualTo(empty.hashCode());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine,
      population = { Population.PARTIAL, Population.FULL },
      maximumSize = Maximum.UNREACHABLE,
      removalListener = Listener.DISABLED)
  void equals_dropsLiveEntriesDuringTraversal(Cache<Int, Int> cache, CacheContext context) {
    // The argument map's size() invalidates two cache entries before reporting its size,
    // simulating concurrent maintenance trimming dead entries between BoundedLocalCache.equals'
    // size prescreen and the data.values() iteration. The traversal then visits fewer than
    // expectedSize entries and they all match (since the argument retains all originals); the
    // count postcondition is what catches the divergence.
    var keys = List.copyOf(context.original().keySet());
    var sideEffect = new ForwardingMap<Int, Int>() {
      @Override public int size() {
        cache.invalidateAll(keys.subList(0, 2));
        return delegate().size();
      }
      @Override protected Map<Int, Int> delegate() {
        return context.original();
      }
    };
    assertThat(cache.asMap().equals(sideEffect)).isFalse();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      removalListener = {Listener.DISABLED, Listener.REJECTING})
  void equals_incompatibleKeyType(Map<Int, Int> map, CacheContext context) {
    // A same-size foreign map whose get() rejects our key type must compare unequal, not
    // propagate the exception, matching ConcurrentHashMap and AbstractMap (JDK-8372256)
    @Var int i = 0;
    var incompatible = new TreeMap<Object, Int>();
    for (var value : context.original().values()) {
      incompatible.put("caffeine" + i++, value);
    }
    assertThat(map.equals(incompatible)).isFalse();
  }

  /* --------------- toString --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void toString(Map<Int, Int> map, CacheContext context) {
    assertThat(parseToString(map)).containsExactlyEntriesIn(parseToString(context.original()));
  }

  @ParameterizedTest
  @CheckMaxLogLevel(ERROR)
  @CacheSpec(implementation = Implementation.Caffeine)
  @SuppressWarnings({"CheckReturnValue", "CollectionAddedToSelf", "ResultOfMethodCallIgnored"})
  void toString_self_key(Map<Object, Object> map, CacheContext context) {
    map.put(map, context.absentValue());
    assertThat(map.toString()).contains("(this Map)=" + context.absentValue());
    context.build(key -> key);
  }

  @ParameterizedTest
  @SuppressWarnings("CollectionAddedToSelf")
  @CacheSpec(implementation = Implementation.Caffeine)
  void toString_self_value(Map<Object, Object> map, CacheContext context) {
    map.put(context.absentKey(), map);
    assertThat(map.toString()).contains(context.absentKey() + "=(this Map)");
  }

  private static Map<String, String> parseToString(Map<Int, Int> map) {
    return Splitter.on(',').trimResults().omitEmptyStrings().withKeyValueSeparator("=")
        .split(map.toString().replaceAll("[{}]", ""));
  }

  /* --------------- Key Set --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void keySet_toArray_null(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.keySet().toArray(nullArray()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void keySet_toArray(Map<Int, Int> map, CacheContext context) {
    var array = map.keySet().toArray();
    assertThat(array).asList().containsExactlyElementsIn(context.original().keySet());

    var ints = map.keySet().toArray(new Int[0]);
    assertThat(ints).asList().containsExactlyElementsIn(context.original().keySet());

    var func = map.keySet().toArray(Int[]::new);
    assertThat(func).asList().containsExactlyElementsIn(context.original().keySet());
  }

  @CheckNoStats
  @ParameterizedTest
  @SuppressFBWarnings("MUI_USE_CONTAINSKEY")
  @SuppressWarnings("RedundantCollectionOperation")
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void keySet_contains_absent(Map<Int, Int> map, CacheContext context) {
    assertThat(map.keySet().contains(context.absentKey())).isFalse();
  }

  @CheckNoStats
  @ParameterizedTest
  @SuppressFBWarnings("MUI_USE_CONTAINSKEY")
  @SuppressWarnings("RedundantCollectionOperation")
  @CacheSpec(population = Population.FULL,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void keySet_contains_present(Map<Int, Int> map, CacheContext context) {
    assertThat(map.keySet().contains(context.firstKey())).isTrue();
  }

  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("RedundantCollectionOperation")
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void keySet_contains_inFlight(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<Int>();
    cache.put(context.absentKey(), future);
    assertThat(cache.synchronous().asMap().keySet().contains(context.absentKey())).isFalse();
    cache.synchronous().invalidate(context.absentKey());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void keySet_containsAll_present(Map<Int, Int> map, CacheContext context) {
    assertThat(map.keySet().containsAll(context.firstMiddleLastKeys())).isTrue();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void keySet_containsAll_absent(Map<Int, Int> map, CacheContext context) {
    var keys = List.of(context.firstKey(), context.absentKey());
    assertThat(map.keySet().containsAll(keys)).isFalse();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void keySet_containsAll_nullKey(Map<Int, Int> map, CacheContext context) {
    assertThat(map.keySet().containsAll(Arrays.asList(context.firstKey(), null))).isFalse();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void keySet_whenEmpty(Map<Int, Int> map) {
    assertThat(map.keySet()).isExhaustivelyEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySet_addNotSupported(Map<Int, Int> map) {
    assertThrows(UnsupportedOperationException.class, () -> map.keySet().add(Int.valueOf(1)));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("RedundantCollectionOperation")
  void keySet_clear(Map<Int, Int> map, CacheContext context) {
    map.keySet().clear();
    assertThat(map).isExhaustivelyEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySet_removeAll_null(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.keySet().removeAll(nullCollection()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySet_removeAll_nullKey(Map<Int, Int> map, CacheContext context) {
    map.keySet().removeAll(Collections.singletonList(null));
    assertThat(map).isEqualTo(context.original());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySet_removeAll_none_empty(Map<Int, Int> map, CacheContext context) {
    assertThat(map.keySet().removeAll(Set.<Int>of())).isFalse();
    assertThat(map).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySet_removeAll_none_populated(Map<Int, Int> map, CacheContext context) {
    assertThat(map.keySet().removeAll(context.absentKeys())).isFalse();
    assertThat(map).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void keySet_removeAll_partial(Map<Int, Int> map, CacheContext context) {
    var expected = new HashMap<>(context.original());
    expected.keySet().removeAll(context.firstMiddleLastKeys());
    assertThat(map.keySet().removeAll(context.firstMiddleLastKeys())).isTrue();
    assertThat(map).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(Maps.toMap(context.firstMiddleLastKeys(),
            key -> requireNonNull(context.original().get(key))))
        .exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.FULL })
  void keySet_removeAll_mixed(Map<Int, Int> map, CacheContext context) {
    var keysToRemove = Sets.union(context.firstMiddleLastKeys(), context.absentKeys());
    var expected = new HashMap<>(context.original());
    expected.keySet().removeAll(keysToRemove);
    assertThat(map.keySet().removeAll(keysToRemove)).isTrue();
    assertThat(map).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(Maps.toMap(context.firstMiddleLastKeys(),
            key -> requireNonNull(context.original().get(key))))
        .exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void keySet_removeAll_all(Map<Int, Int> map, CacheContext context) {
    assertThat(map.keySet().removeAll(context.original().keySet())).isTrue();
    assertThat(map).isExhaustivelyEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void keySet_removeAll_self(Map<Int, Int> map, CacheContext context) {
    assertThat(map.keySet().removeAll(map.keySet())).isTrue();
    assertThat(map).isExhaustivelyEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL, keys = ReferenceType.STRONG)
  void keySet_removeAll_byCollection(Map<Int, Int> map, CacheContext context) {
    var keys = Mockito.spy(Sets.union(context.original().keySet(), context.absentKeys()));
    when(keys.size()).thenReturn(3);

    assertThat(map.keySet().removeAll(keys)).isTrue();
    assertThat(map).isExhaustivelyEmpty();
    verify(keys).iterator();
    verify(keys).size();
    verifyNoMoreInteractions(keys);
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL, keys = ReferenceType.STRONG)
  void keySet_removeAll_bySet(Map<Int, Int> map, CacheContext context) {
    var keys = Mockito.spy(Sets.union(context.original().keySet(), context.absentKeys()));

    assertThat(map.keySet().removeAll(keys)).isTrue();
    assertThat(map).isExhaustivelyEmpty();
    verify(keys).size();
    verify(keys, times(context.original().size())).contains(any());
    verifyNoMoreInteractions(keys);
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL, keys = ReferenceType.WEAK)
  void keySet_removeAll_byIdentity(Map<Int, Int> map, CacheContext context) {
    // For weak keys the cache compares by identity so removeAll must iterate the cache to use the
    // stored key reference. The singleton input forces the AbstractSet.removeAll size optimization
    // into iterating the user supplied collection that path calls remove(distinctKey), which would
    // miss by identity.
    var original = context.firstKey();
    var distinctKey = new Int(original.intValue());
    if (context.isGuava()) {
      // Inherited from AbstractSet.removeAll (see IdentityHashMap.KeySet.removeAll)
      assertThat(map.keySet().removeAll(Set.of(distinctKey))).isFalse();
      assertThat(map).containsKey(original);
    } else {
      assertThat(map.keySet().removeAll(Set.of(distinctKey))).isTrue();
      assertThat(map).doesNotContainKey(original);
    }
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("RedundantCollectionOperation")
  void keySet_remove_null(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.keySet().remove(null));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("RedundantCollectionOperation")
  void keySet_remove_none(Map<Int, Int> map, CacheContext context) {
    assertThat(map.keySet().remove(context.absentKey())).isFalse();
    assertThat(map).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  @SuppressWarnings("RedundantCollectionOperation")
  void keySet_remove(Map<Int, Int> map, CacheContext context) {
    var expected = new HashMap<>(context.original());
    expected.remove(context.firstKey());

    assertThat(map.keySet().remove(context.firstKey())).isTrue();
    assertThat(map).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.firstKey(), context.original().get(context.firstKey())).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, keys = ReferenceType.WEAK)
  void keySet_remove_byIdentity(Map<Int, Int> map, CacheContext context) {
    Int key = context.firstKey();
    Int value = requireNonNull(context.original().get(key));

    assertThat(map.keySet().remove(new Int(key))).isFalse();
    assertThat(map).containsEntry(key, value);

    assertThat(map.keySet().remove(key)).isTrue();
    assertThat(map).doesNotContainKey(key);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(key, value).exclusively();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySet_removeIf_null(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.keySet().removeIf(nullPredicate()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySet_removeIf_none(Map<Int, Int> map, CacheContext context) {
    assertThat(map.keySet().removeIf(v -> false)).isFalse();
    assertThat(map).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySet_removeIf_partial(Map<Int, Int> map, CacheContext context) {
    Predicate<Int> isEven = key -> (key.intValue() % 2) == 0;
    boolean hasEven = map.keySet().stream().anyMatch(isEven);

    boolean removedIfEven = map.keySet().removeIf(isEven);
    assertThat(map.keySet().stream().anyMatch(isEven)).isFalse();
    assertThat(removedIfEven).isEqualTo(hasEven);
    if (removedIfEven) {
      assertThat(map).hasSizeLessThan(context.initialSize());
    }
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.FULL })
  void keySet_removeIf_mixed(Map<Int, Int> map, CacheContext context) {
    var keysToRemove = Sets.union(context.firstMiddleLastKeys(), context.absentKeys());
    var expected = new HashMap<>(context.original());
    expected.keySet().removeIf(keysToRemove::contains);

    assertThat(map.keySet().removeIf(keysToRemove::contains)).isTrue();
    assertThat(map).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(Maps.toMap(context.firstMiddleLastKeys(),
            key -> requireNonNull(context.original().get(key))))
        .exclusively();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySet_removeIf_all(Map<Int, Int> map, CacheContext context) {
    if (context.population() == Population.EMPTY) {
      assertThat(map.keySet().removeIf(v -> true)).isFalse();
      assertThat(map).isEqualTo(context.original());
      assertThat(context).removalNotifications().isEmpty();
    } else {
      assertThat(map.keySet().removeIf(v -> true)).isTrue();
      assertThat(map).isExhaustivelyEmpty();
      assertThat(context).removalNotifications().withCause(EXPLICIT).contains(context.original());
    }
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void keySet_removeIf_absent(Map<Int, Int> map, CacheContext context) {
    var started = new AtomicBoolean();
    var computing = new AtomicBoolean();
    var writer = new AtomicReference<@Nullable Thread>();

    var future = CompletableFuture.runAsync(() -> {
      started.set(true);
      await().untilTrue(computing);
      writer.set(Thread.currentThread());
      boolean modified = map.keySet().removeIf(key -> key.equals(context.firstKey()));
      if (context.isGuava()) {
        assertThat(modified).isTrue();
      } else {
        assertThat(modified).isFalse();
      }
    }, executor);

    map.compute(context.firstKey(), (k, v) -> {
      await().untilTrue(started);
      computing.set(true);

      var owner = Thread.currentThread();
      await().until(() -> isBlockedBy(writer.get(), owner));
      return null;
    });
    assertThat(future).succeedsWithNull();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySet_retainAll_null(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.keySet().retainAll(nullCollection()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySet_retainAll_nullKey(Map<Int, Int> map) {
    map.keySet().retainAll(Collections.singletonList(null));
    assertThat(map).isExhaustivelyEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySet_retainAll_none_empty(Map<Int, Int> map, CacheContext context) {
    boolean modified = map.keySet().retainAll(Set.<Int>of());
    assertThat(map).isExhaustivelyEmpty();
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
  void keySet_retainAll_none_populated(Map<Int, Int> map, CacheContext context) {
    assertThat(map.keySet().retainAll(context.absentKeys())).isTrue();
    assertThat(map).isExhaustivelyEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void keySet_retainAll_partial(Map<Int, Int> map, CacheContext context) {
    var expected = new HashMap<>(context.original());
    expected.keySet().removeAll(context.firstMiddleLastKeys());
    assertThat(map.keySet().retainAll(expected.keySet())).isTrue();
    assertThat(map).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(Maps.toMap(context.firstMiddleLastKeys(),
            key -> requireNonNull(context.original().get(key))))
        .exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void keySet_retainAll_mixed(Map<Int, Int> map, CacheContext context) {
    var keysToKeep = Sets.union(context.firstMiddleLastKeys(), context.absentKeys());
    var expected = new HashMap<>(context.original());
    expected.keySet().retainAll(keysToKeep);

    assertThat(map.keySet().retainAll(keysToKeep)).isTrue();
    assertThat(map).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(Maps.filterKeys(context.original(), not(keysToKeep::contains)))
        .exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void keySet_retainAll_all(Map<Int, Int> map, CacheContext context) {
    assertThat(map.keySet().retainAll(context.original().keySet())).isFalse();
    assertThat(map).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void keySet_retainAll_self(Map<Int, Int> map, CacheContext context) {
    assertThat(map.keySet().retainAll(map.keySet())).isFalse();
    assertThat(map).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void keySet_retainAll_absent(Map<Int, Int> map, CacheContext context) {
    var started = new AtomicBoolean();
    var computing = new AtomicBoolean();
    var writer = new AtomicReference<@Nullable Thread>();

    map.put(context.absentKey(), context.absentValue());
    var future = CompletableFuture.runAsync(() -> {
      started.set(true);
      await().untilTrue(computing);
      writer.set(Thread.currentThread());
      boolean modified = map.keySet().retainAll(context.original().keySet());
      if (context.isGuava()) {
        assertThat(modified).isTrue();
      } else {
        assertThat(modified).isFalse();
      }
    }, executor);

    map.compute(context.absentKey(), (k, v) -> {
      await().untilTrue(started);
      computing.set(true);

      var owner = Thread.currentThread();
      await().until(() -> isBlockedBy(writer.get(), owner));
      return null;
    });
    assertThat(future).succeedsWithNull();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("SuspiciousMethodCalls")
  void keySet(Map<Int, Int> map, CacheContext context) {
    var keys = map.keySet();
    assertThat(keys).doesNotContain(new Object());
    assertThat(keys.remove(new Object())).isFalse();
    assertThat(keys).hasSize(context.initialSize());
    for (Int key : Set.copyOf(keys)) {
      assertThat(keys).contains(key);
      assertThat(keys.remove(key)).isTrue();
      assertThat(keys.remove(key)).isFalse();
      assertThat(keys).doesNotContain(key);
    }
    assertThat(map).isExhaustivelyEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySet_iterator(Map<Int, Int> map, CacheContext context) {
    @Var int iterations = 0;
    for (var i = map.keySet().iterator(); i.hasNext();) {
      assertThat(map).containsKey(i.next());
      iterations++;
      i.remove();
    }
    int count = iterations;
    assertThat(map).isExhaustivelyEmpty();
    assertThat(count).isEqualTo(context.initialSize());
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void keyIterator_noElement(Map<Int, Int> map) {
    assertThrows(IllegalStateException.class, () -> map.keySet().iterator().remove());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void keyIterator_noMoreElements(Map<Int, Int> map) {
    assertThrows(NoSuchElementException.class, () -> map.keySet().iterator().next());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySpliterator_forEachRemaining_null(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () ->
        map.keySet().spliterator().forEachRemaining(nullConsumer()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySpliterator_forEachRemaining(Map<Int, Int> map, CacheContext context) {
    int[] count = new int[1];
    map.keySet().spliterator().forEachRemaining(key -> count[0]++);
    assertThat(count[0]).isEqualTo(context.initialSize());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySpliterator_tryAdvance_null(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () ->
        map.keySet().spliterator().tryAdvance(nullConsumer()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySpliterator_tryAdvance(Map<Int, Int> map, CacheContext context) {
    var spliterator = map.keySet().spliterator();
    var consumed = new LinkedHashSet<Int>();
    @Var int advanced = 0;
    for (;;) {
      boolean remaining = spliterator.tryAdvance(key -> {
        assertThat(map).containsKey(key);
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
  @CheckNoStats
  @ParameterizedTest
  void keySpliterator_trySplit(Map<Int, Int> map, CacheContext context) {
    var spliterator = map.keySet().spliterator();
    var other = firstNonNull(spliterator.trySplit(), Spliterators.emptySpliterator());

    var consumed = new ArrayList<Object>();
    spliterator.forEachRemaining(consumed::add);
    other.forEachRemaining(consumed::add);
    assertThat(consumed).containsExactlyElementsIn(context.original().keySet());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySpliterator_estimateSize(Map<Int, Int> map, CacheContext context) {
    var spliterator = map.keySet().spliterator();
    assertThat(spliterator.estimateSize()).isEqualTo(context.initialSize());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void keySpliterator_characteristics(Map<Int, Int> map, CacheContext context) {
    var spliterator = map.keySet().spliterator();
    if (context.isGuava()) {
      assertThat(spliterator.characteristics()).isEqualTo(DISTINCT | SIZED | SUBSIZED);
    } else {
      assertThat(spliterator.characteristics()).isEqualTo(DISTINCT | NONNULL | CONCURRENT);
    }
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("SimplifyStreamApiCallChains")
  void keyStream_toArray(Map<Int, Int> map, CacheContext context) {
    assertThat(map.keySet().stream().toArray(Int[]::new)).asList()
        .containsExactlyElementsIn(context.original().keySet());
  }

  @CacheSpec
  @ParameterizedTest
  @SuppressWarnings("SimplifyStreamApiCallChains")
  void keyStream_toArray_async_incomplete(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<@Nullable Int>();
    cache.put(context.absentKey(), future);
    assertThat(cache.synchronous().asMap().keySet().stream().toArray(Int[]::new)).asList()
        .containsExactlyElementsIn(context.original().keySet());
    future.complete(null);
  }

  /* --------------- Values --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void values_toArray_null(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.values().toArray(nullArray()));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void values_toArray(Map<Int, Int> map, CacheContext context) {
    var array = map.values().toArray();
    assertThat(array).asList().containsExactlyElementsIn(context.original().values());

    var ints = map.values().toArray(new Int[0]);
    assertThat(ints).asList().containsExactlyElementsIn(context.original().values());

    var func = map.values().toArray(Int[]::new);
    assertThat(func).asList().containsExactlyElementsIn(context.original().values());
  }

  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("RedundantCollectionOperation")
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void values_contains_absent(Map<Int, Int> map, CacheContext context) {
    assertThat(map.values().contains(context.absentValue())).isFalse();
  }

  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("RedundantCollectionOperation")
  @CacheSpec(population = Population.FULL, values = {ReferenceType.WEAK, ReferenceType.SOFT})
  void values_contains_byIdentity(Map<Int, Int> map, CacheContext context) {
    Int value = requireNonNull(context.original().get(context.firstKey()));
    assertThat(map.values().contains(new Int(value))).isFalse();
    assertThat(map.values().contains(value)).isTrue();
  }

  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("RedundantCollectionOperation")
  @CacheSpec(population = Population.FULL,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void values_contains_present(Map<Int, Int> map, CacheContext context) {
    assertThat(map.values().contains(context.original().get(context.firstKey()))).isTrue();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void values_containsAll_present(Map<Int, Int> map, CacheContext context) {
    assertThat(map.values().containsAll(context.original().values())).isTrue();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void values_containsAll_absent(Map<Int, Int> map, CacheContext context) {
    var probe = Arrays.asList(context.original().get(context.firstKey()), context.absentValue());
    assertThat(map.values().containsAll(probe)).isFalse();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void values_containsAll_nullValue(Map<Int, Int> map, CacheContext context) {
    var probe = Arrays.asList(context.original().get(context.firstKey()), null);
    assertThat(map.values().containsAll(probe)).isFalse();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void values_empty(Map<Int, Int> map) {
    assertThat(map.values()).isExhaustivelyEmpty();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void values_addNotSupported(Map<Int, Int> map) {
    assertThrows(UnsupportedOperationException.class, () -> map.values().add(Int.valueOf(1)));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("RedundantCollectionOperation")
  void values_clear(Map<Int, Int> map, CacheContext context) {
    map.values().clear();
    assertThat(map).isExhaustivelyEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void values_removeAll_null(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.values().removeAll(nullCollection()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void values_removeAll_nullValue(Map<Int, Int> map, CacheContext context) {
    map.values().removeAll(Collections.singletonList(null));
    assertThat(map).isEqualTo(context.original());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void values_removeAll_none_empty(Map<Int, Int> map, CacheContext context) {
    assertThat(map.values().removeAll(Set.<Int>of())).isFalse();
    assertThat(map).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void values_removeAll_none_populated(Map<Int, Int> map, CacheContext context) {
    assertThat(map.values().removeAll(context.absent().values())).isFalse();
    assertThat(map).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void values_removeAll_partial(Map<Int, Int> map, CacheContext context) {
    var expected = new HashMap<>(context.original());
    expected.keySet().removeAll(context.firstMiddleLastKeys());
    var removed = Maps.toMap(context.firstMiddleLastKeys(),
        key -> requireNonNull(context.original().get(key)));

    assertThat(map.values().removeAll(removed.values())).isTrue();
    assertThat(map).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT).contains(removed).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void values_removeAll_all(Map<Int, Int> map, CacheContext context) {
    assertThat(map.values().removeAll(context.original().values())).isTrue();
    assertThat(map).isExhaustivelyEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void values_removeAll_self(Map<Int, Int> map, CacheContext context) {
    assertThat(map.values().removeAll(map.values())).isTrue();
    assertThat(map).isExhaustivelyEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void values_removeAll_absent(Map<Int, Int> map, CacheContext context) {
    var started = new AtomicBoolean();
    var computing = new AtomicBoolean();
    var writer = new AtomicReference<@Nullable Thread>();

    var future = CompletableFuture.runAsync(() -> {
      started.set(true);
      await().untilTrue(computing);
      writer.set(Thread.currentThread());
      var value = requireNonNull(context.original().get(context.firstKey()));
      boolean modified = map.values().removeAll(ImmutableSet.of(value));
      if (context.isGuava()) {
        assertThat(modified).isTrue();
      } else {
        assertThat(modified).isFalse();
      }
    }, executor);

    map.compute(context.firstKey(), (k, v) -> {
      await().untilTrue(started);
      computing.set(true);

      var owner = Thread.currentThread();
      await().until(() -> isBlockedBy(writer.get(), owner));
      return null;
    });
    assertThat(future).succeedsWithNull();
  }

  @CacheSpec
  @ParameterizedTest
  void values_removeAll_async_null(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<@Nullable Int>();
    cache.put(context.absentKey(), future);
    assertThat(cache.synchronous().asMap().values()
        .removeAll(context.absent().values())).isFalse();
    future.complete(null);

    assertThat(cache).containsExactlyEntriesIn(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void values_remove_null(Map<Int, Int> map, CacheContext context) {
    assertThat(map.values().remove(null)).isFalse();
    assertThat(map).isEqualTo(context.original());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void values_remove_none(Map<Int, Int> map, CacheContext context) {
    assertThat(map.values().remove(context.absentValue())).isFalse();
    assertThat(map).isEqualTo(context.original());
    assertThat(context).notifications().isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void values_remove_absent(Map<Int, Int> map, CacheContext context) {
    var started = new AtomicBoolean();
    var computing = new AtomicBoolean();
    var writer = new AtomicReference<@Nullable Thread>();

    var future = CompletableFuture.runAsync(() -> {
      started.set(true);
      await().untilTrue(computing);
      writer.set(Thread.currentThread());

      var value = requireNonNull(context.original().get(context.firstKey()));
      boolean modified = map.values().remove(value);
      if (context.isGuava()) {
        assertThat(modified).isTrue();
      } else {
        assertThat(modified).isFalse();
      }
    }, executor);

    map.compute(context.firstKey(), (k, v) -> {
      await().untilTrue(started);
      computing.set(true);

      var owner = Thread.currentThread();
      await().until(() -> isBlockedBy(writer.get(), owner));
      return context.absentValue();
    });
    assertThat(future).succeedsWithNull();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void values_remove(Map<Int, Int> map, CacheContext context) {
    var value = context.original().get(context.firstKey());
    assertThat(map.values().remove(value)).isTrue();
    var expected = new HashMap<>(context.original());
    expected.remove(context.firstKey());
    assertThat(map).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.firstKey(), value).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void values_remove_once(Map<Int, Int> map, CacheContext context) {
    var expected = new HashMap<>(context.original());
    for (Int key : context.firstMiddleLastKeys()) {
      expected.put(key, context.absentValue());
      map.put(key, context.absentValue());
    }
    context.clearRemovalNotifications();

    assertThat(map.values().remove(context.absentValue())).isTrue();
    var removedKey = context.firstMiddleLastKeys().stream()
        .filter(key -> !map.containsKey(key))
        .findAny().orElseThrow();
    expected.remove(removedKey);
    assertThat(map).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(removedKey, context.absentValue()).exclusively();
  }

  @CacheSpec
  @ParameterizedTest
  void values_remove_async_null(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<@Nullable Int>();
    cache.put(context.absentKey(), future);
    assertThat(cache.synchronous().asMap().values().remove(context.absentKey())).isFalse();
    future.complete(null);

    assertThat(cache).containsExactlyEntriesIn(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, values = {ReferenceType.WEAK, ReferenceType.SOFT})
  void values_remove_byIdentity(Map<Int, Int> map, CacheContext context) {
    Int value = requireNonNull(context.original().get(context.firstKey()));

    if (context.isGuava()) {
      // Guava uses equality-based remove (diverges from IdentityHashMap)
      assertThat(map.values().remove(new Int(value))).isTrue();
    } else {
      assertThat(map.values().remove(new Int(value))).isFalse();
      assertThat(map).containsEntry(context.firstKey(), value);
      assertThat(map.values().remove(value)).isTrue();
    }

    assertThat(map).doesNotContainKey(context.firstKey());
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.firstKey(), value).exclusively();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void values_removeIf_null(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.values().removeIf(nullPredicate()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void values_removeIf_none(Map<Int, Int> map, CacheContext context) {
    assertThat(map.values().removeIf(v -> false)).isFalse();
    assertThat(map).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void values_removeIf_partial(Map<Int, Int> map, CacheContext context) {
    Predicate<Int> isEven = value -> (value.intValue() % 2) == 0;
    boolean hasEven = map.values().stream().anyMatch(isEven);

    boolean removedIfEven = map.values().removeIf(isEven);
    assertThat(map.values().stream().anyMatch(isEven)).isFalse();
    assertThat(removedIfEven).isEqualTo(hasEven);
    if (removedIfEven) {
      assertThat(map.size()).isLessThan(context.original().size());
    }
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.FULL })
  void values_removeIf_mixed(Map<Int, Int> map, CacheContext context) {
    var removed = Maps.toMap(context.firstMiddleLastKeys(),
        key -> requireNonNull(context.original().get(key)));
    var expected = new HashMap<>(context.original());
    expected.keySet().removeAll(removed.keySet());

    assertThat(map.values().removeIf(removed.values()::contains)).isTrue();
    assertThat(map).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(Maps.toMap(context.firstMiddleLastKeys(),
            key -> requireNonNull(context.original().get(key))))
        .exclusively();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void values_removeIf_all(Map<Int, Int> map, CacheContext context) {
    if (context.population() == Population.EMPTY) {
      assertThat(map.values().removeIf(v -> true)).isFalse();
      assertThat(map).isEqualTo(context.original());
      assertThat(context).removalNotifications().isEmpty();
    } else {
      assertThat(map.values().removeIf(v -> true)).isTrue();
      assertThat(map).isExhaustivelyEmpty();
      assertThat(context).removalNotifications().withCause(EXPLICIT).contains(context.original());
    }
  }

  @CacheSpec
  @ParameterizedTest
  void values_removeIf_async_null(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<Int>();
    cache.put(context.absentKey(), future);

    // The predicate sees only the resident values, never the load still in flight
    assertThat(cache.synchronous().asMap().values().removeIf(value -> {
      assertThat(context.original()).containsValue(value);
      return false;
    })).isFalse();
    future.complete(context.absentValue());

    assertThat(cache).containsExactlyEntriesIn(new ImmutableMap.Builder<Int, Int>()
        .putAll(context.original()).put(context.absentKey(), context.absentValue()).buildOrThrow());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void values_retainAll_null(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () -> map.values().retainAll(nullCollection()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void values_retainAll_nullValue(Map<Int, Int> map) {
    map.values().retainAll(Collections.singletonList(null));
    assertThat(map).isExhaustivelyEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void values_retainAll_none_empty(Map<Int, Int> map, CacheContext context) {
    boolean modified = map.values().retainAll(Set.<Int>of());
    assertThat(map).isExhaustivelyEmpty();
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
  void values_retainAll_none_populated(Map<Int, Int> map, CacheContext context) {
    assertThat(map.values().retainAll(context.absent().values())).isTrue();
    assertThat(map).isExhaustivelyEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void values_retainAll_partial(Map<Int, Int> map, CacheContext context) {
    var expected = new HashMap<>(context.original());
    expected.keySet().removeAll(context.firstMiddleLastKeys());
    var removed = Maps.toMap(context.firstMiddleLastKeys(),
        key -> requireNonNull(context.original().get(key)));

    assertThat(map.values().retainAll(expected.values())).isTrue();
    assertThat(map).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(removed).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void values_retainAll_mixed(Map<Int, Int> map, CacheContext context) {
    var valuesToKeep = ImmutableSet.<Int>builder()
        .addAll(Maps.filterKeys(context.original(),
            context.firstMiddleLastKeys()::contains).values())
        .addAll(context.absent().values())
        .build();
    var expected = new HashMap<>(context.original());
    expected.keySet().retainAll(context.firstMiddleLastKeys());

    assertThat(map.values().retainAll(valuesToKeep)).isTrue();
    assertThat(map).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(Maps.filterKeys(context.original(), not(expected.keySet()::contains)))
        .exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void values_retainAll_absent(Map<Int, Int> map, CacheContext context) {
    var started = new AtomicBoolean();
    var computing = new AtomicBoolean();
    var writer = new AtomicReference<@Nullable Thread>();

    map.put(context.absentKey(), context.absentValue());
    var future = CompletableFuture.runAsync(() -> {
      started.set(true);
      await().untilTrue(computing);
      writer.set(Thread.currentThread());
      boolean modified = map.values().retainAll(context.original().values());
      if (context.isGuava()) {
        assertThat(modified).isTrue();
      } else {
        assertThat(modified).isFalse();
      }
    }, executor);

    map.compute(context.absentKey(), (k, v) -> {
      await().untilTrue(started);
      computing.set(true);

      var owner = Thread.currentThread();
      await().until(() -> isBlockedBy(writer.get(), owner));
      return null;
    });
    assertThat(future).succeedsWithNull();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void values_retainAll_all(Map<Int, Int> map, CacheContext context) {
    assertThat(map.values().retainAll(context.original().values())).isFalse();
    assertThat(map).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void values_retainAll_self(Map<Int, Int> map, CacheContext context) {
    assertThat(map.values().retainAll(map.values())).isFalse();
    assertThat(map).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CacheSpec(keys = ReferenceType.WEAK)
  @ParameterizedTest
  void values_retainAll_async_null(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<@Nullable Int>();
    cache.put(context.absentKey(), future);
    assertThat(cache.synchronous().asMap().values()
        .retainAll(context.original().values())).isFalse();
    future.complete(null);

    assertThat(cache).containsExactlyEntriesIn(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CacheSpec
  @ParameterizedTest
  void values_forEach_async_null(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<@Nullable Int>();
    cache.put(context.absentKey(), future);

    var values = new HashSet<Int>();
    cache.synchronous().asMap().values()
        .forEach(value -> assertThat(values.add(value)).isTrue());
    future.complete(null);

    assertThat(values).containsExactlyElementsIn(context.original().values());
    assertThat(cache).containsExactlyEntriesIn(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, values = ReferenceType.STRONG)
  void valuesRemove_brokenCachedEquality(Map<Int, Object> map, CacheContext context) {
    // The probe is the equals receiver; the cached value's equals is never invoked
    map.put(context.absentKey(), new ThrowingEquality());
    assertThat(map.values().remove(Int.valueOf(0))).isFalse();
    assertThat(map).containsKey(context.absentKey());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("SuspiciousMethodCalls")
  void values(Map<Int, Int> map, CacheContext context) {
    var values = map.values();
    assertThat(values).doesNotContain(new Object());
    assertThat(values.remove(new Object())).isFalse();
    assertThat(values).hasSize(context.initialSize());
    for (Int value : List.copyOf(values)) {
      assertThat(values).contains(value);
      assertThat(values.remove(value)).isTrue();
      assertThat(values.remove(value)).isFalse();
      assertThat(values).doesNotContain(value);
    }
    assertThat(map).isExhaustivelyEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void valueIterator(Map<Int, Int> map, CacheContext context) {
    @Var int iterations = 0;
    for (var i = map.values().iterator(); i.hasNext();) {
      assertThat(map.values()).contains(i.next());
      iterations++;
      i.remove();
    }
    int count = iterations;
    assertThat(map).isExhaustivelyEmpty();
    assertThat(count).isEqualTo(context.initialSize());
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void valueIterator_noElement(Map<Int, Int> map) {
    assertThrows(IllegalStateException.class, () -> map.values().iterator().remove());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void valueIterator_noMoreElements(Map<Int, Int> map) {
    assertThrows(NoSuchElementException.class, () -> map.values().iterator().next());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void valueSpliterator_forEachRemaining_null(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () ->
        map.values().spliterator().forEachRemaining(nullConsumer()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void valueSpliterator_forEachRemaining(Map<Int, Int> map, CacheContext context) {
    int[] count = new int[1];
    map.values().spliterator().forEachRemaining(value -> count[0]++);
    assertThat(count[0]).isEqualTo(context.initialSize());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void valueSpliterator_tryAdvance_null(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () ->
        map.values().spliterator().tryAdvance(nullConsumer()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void valueSpliterator_tryAdvance(Map<Int, Int> map, CacheContext context) {
    var spliterator = map.values().spliterator();
    var consumed = new LinkedHashSet<Int>();
    @Var int advanced = 0;
    for (;;) {
      boolean remaining = spliterator.tryAdvance(value -> {
        assertThat(map).containsValue(value);
        consumed.add(value);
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
  @CheckNoStats
  @ParameterizedTest
  void valueSpliterator_trySplit(Map<Int, Int> map, CacheContext context) {
    var spliterator = map.values().spliterator();
    var other = firstNonNull(spliterator.trySplit(), Spliterators.emptySpliterator());

    var consumed = new ArrayList<Object>();
    spliterator.forEachRemaining(consumed::add);
    other.forEachRemaining(consumed::add);
    assertThat(consumed).containsExactlyElementsIn(context.original().values());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void valueSpliterator_estimateSize(Map<Int, Int> map, CacheContext context) {
    var spliterator = map.values().spliterator();
    assertThat(spliterator.estimateSize()).isEqualTo(context.initialSize());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void valueSpliterator_characteristics(Map<Int, Int> map, CacheContext context) {
    var spliterator = map.values().spliterator();
    if (context.isGuava()) {
      assertThat(spliterator.characteristics()).isEqualTo(SIZED | SUBSIZED);
    } else {
      assertThat(spliterator.characteristics()).isEqualTo(NONNULL | CONCURRENT);
    }
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("SimplifyStreamApiCallChains")
  void valueStream_toArray(Map<Int, Int> map, CacheContext context) {
    assertThat(map.values().stream().toArray(Int[]::new)).asList()
        .containsExactlyElementsIn(context.original().values());
  }

  @CacheSpec
  @ParameterizedTest
  @SuppressWarnings("SimplifyStreamApiCallChains")
  void valueStream_toArray_async_incomplete(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<@Nullable Int>();
    cache.put(context.absentKey(), future);
    assertThat(cache.synchronous().asMap().values().stream().toArray(Int[]::new)).asList()
        .containsExactlyElementsIn(context.original().values());
    future.complete(null);
  }

  /* --------------- Entry Set --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void entrySet_toArray_null(Map<Int, Int> map) {
    Map.Entry<Int, Int>[] array = nullRef();
    assertThrows(NullPointerException.class, () -> map.entrySet().toArray(array));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void entrySet_toArray(Map<Int, Int> map, CacheContext context) {
    var array = map.entrySet().toArray();
    assertThat(array).asList().containsExactlyElementsIn(context.original().entrySet());

    var ints = map.entrySet().toArray(new Map.Entry<?, ?>[0]);
    assertThat(ints).asList().containsExactlyElementsIn(context.original().entrySet());

    var func = map.entrySet().toArray(Map.Entry<?, ?>[]::new);
    assertThat(func).asList().containsExactlyElementsIn(context.original().entrySet());

    if (context.isCaffeine()) {
      for (var entry : array) {
        assertThat(entry).isInstanceOf(WriteThroughEntry.class);
      }
      for (var entry : ints) {
        assertThat(entry).isInstanceOf(WriteThroughEntry.class);
      }
      for (var entry : func) {
        assertThat(entry).isInstanceOf(WriteThroughEntry.class);
      }
    }
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      removalListener = { Listener.DISABLED, Listener.CONSUMING })
  void entrySet_toArray_writeThrough(Map<Int, Int> map, CacheContext context) {
    var expected = new HashMap<>(context.original());
    expected.putAll(Maps.toMap(context.firstMiddleLastKeys(), key -> context.absentValue()));

    @SuppressWarnings("unchecked")
    var array = (Map.Entry<Int, Int>[]) map.entrySet().toArray(new Map.Entry<?, ?>[0]);
    for (var entry : array) {
      var value = requireNonNull(expected.get(entry.getKey()));
      if (!Objects.equals(entry.getValue(), value)) {
        entry.setValue(value);
        assertThat(entry.getValue()).isEqualTo(value);
      }
    }
    assertThat(map).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(Maps.toMap(context.firstMiddleLastKeys(),
            key -> requireNonNull(context.original().get(key))))
        .exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @SuppressFBWarnings("MUI_USE_CONTAINSKEY")
  @CacheSpec(population = Population.FULL,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void entrySet_contains_nullKey(Map<Int, Int> map, CacheContext context) {
    var entry = new AbstractMap.SimpleEntry<>(null, context.original().get(context.firstKey()));
    assertThat(map.entrySet().contains(entry)).isFalse();
  }

  @CheckNoStats
  @ParameterizedTest
  @SuppressFBWarnings("MUI_USE_CONTAINSKEY")
  @CacheSpec(population = Population.FULL,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void entrySet_contains_nullValue(Map<Int, Int> map, CacheContext context) {
    var entry = new AbstractMap.SimpleEntry<>(context.firstKey(), null);
    assertThat(map.entrySet().contains(entry)).isFalse();
  }

  @CheckNoStats
  @ParameterizedTest
  @SuppressFBWarnings("MUI_USE_CONTAINSKEY")
  @CacheSpec(removalListener = { Listener.DISABLED, Listener.REJECTING })
  void entrySet_contains_absent(Map<Int, Int> map, CacheContext context) {
    var entry = Map.entry(context.absentKey(), context.absentValue());
    assertThat(map.entrySet().contains(entry)).isFalse();
  }

  @CheckNoStats
  @ParameterizedTest
  @SuppressFBWarnings("MUI_USE_CONTAINSKEY")
  @CacheSpec(population = Population.FULL,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void entrySet_contains_present(Map<Int, Int> map, CacheContext context) {
    var entry = Map.entry(context.firstKey(),
        requireNonNull(context.original().get(context.firstKey())));
    assertThat(map.entrySet().contains(entry)).isTrue();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void entrySet_empty(Map<Int, Int> map) {
    assertThat(map.entrySet()).isExhaustivelyEmpty();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, removalListener = Listener.DISABLED)
  void entrySet_addIsNotSupported(Map<Int, Int> map) {
    assertThrows(UnsupportedOperationException.class, () ->
        map.entrySet().add(Map.entry(Int.valueOf(1), Int.valueOf(2))));
    assertThat(map).isExhaustivelyEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("RedundantCollectionOperation")
  void entrySet_clear(Map<Int, Int> map, CacheContext context) {
    map.entrySet().clear();
    assertThat(map).isExhaustivelyEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySet_removeAll_null(Map<Int, Int> map) {
    Collection<Map.Entry<Int, Int>> entries = nullRef();
    assertThrows(NullPointerException.class, () -> map.entrySet().removeAll(entries));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySet_removeAll_nullEntry(Map<Int, Int> map, CacheContext context) {
    map.entrySet().removeAll(Collections.singletonList(null));
    assertThat(map).isEqualTo(context.original());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySet_removeAll_none_empty(Map<Int, Int> map, CacheContext context) {
    assertThat(map.entrySet().removeAll(Set.of())).isFalse();
    assertThat(map).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySet_removeAll_none_populated(Map<Int, Int> map, CacheContext context) {
    assertThat(map.entrySet().removeAll(context.absent().entrySet())).isFalse();
    assertThat(map).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void entrySet_removeAll_partial(Map<Int, Int> map, CacheContext context) {
    var removed = Maps.toMap(context.firstMiddleLastKeys(),
        key -> requireNonNull(context.original().get(key)));
    var expected = new HashMap<>(context.original());
    expected.entrySet().removeAll(removed.entrySet());

    assertThat(map.entrySet().removeAll(removed.entrySet())).isTrue();
    assertThat(map).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(removed).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void entrySet_removeAll_all(Map<Int, Int> map, CacheContext context) {
    assertThat(map.entrySet().removeAll(context.original().entrySet())).isTrue();
    assertThat(map).isExhaustivelyEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void entrySet_removeAll_self(Map<Int, Int> map, CacheContext context) {
    assertThat(map.entrySet().removeAll(map.entrySet())).isTrue();
    assertThat(map).isExhaustivelyEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      keys = ReferenceType.STRONG, values = ReferenceType.STRONG)
  void entrySet_removeAll_byCollection(Map<Int, Int> map, CacheContext context) {
    var entries = Mockito.spy(
        Sets.union(context.original().entrySet(), context.absent().entrySet()));
    when(entries.size()).thenReturn(3);

    assertThat(map.entrySet().removeAll(entries)).isTrue();
    assertThat(map).isExhaustivelyEmpty();
    verify(entries).iterator();
    verify(entries).size();
    verifyNoMoreInteractions(entries);
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      keys = ReferenceType.STRONG, values = ReferenceType.STRONG)
  void entrySet_removeAll_bySet(Map<Int, Int> map, CacheContext context) {
    var entries = Mockito.spy(
        Sets.union(context.original().entrySet(), context.absent().entrySet()));

    assertThat(map.entrySet().removeAll(entries)).isTrue();
    assertThat(map).isExhaustivelyEmpty();
    verify(entries).size();
    verify(entries, times(context.original().size())).contains(any());
    verifyNoMoreInteractions(entries);
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL, keys = ReferenceType.WEAK)
  void entrySet_removeAll_byIdentity(Map<Int, Int> map, CacheContext context) {
    var original = context.firstKey();
    var value = requireNonNull(context.original().get(original));
    var distinctEntry = Map.entry(new Int(original.intValue()), value);

    if (context.isGuava()) {
      // Inherited from AbstractSet.removeAll (see IdentityHashMap.KeySet.removeAll)
      assertThat(map.entrySet().removeAll(Set.of(distinctEntry))).isFalse();
      assertThat(map).containsKey(original);
    } else {
      assertThat(map.entrySet().removeAll(Set.of(distinctEntry))).isTrue();
      assertThat(map).doesNotContainKey(original);
    }
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL, keys = ReferenceType.STRONG,
      values = {ReferenceType.WEAK, ReferenceType.SOFT})
  void entrySet_removeAll_byIdentity_value(Map<Int, Int> map, CacheContext context) {
    var key = context.firstKey();
    var value = requireNonNull(context.original().get(key));
    var distinctEntry = Map.entry(key, new Int(value.intValue()));

    if (context.isGuava()) {
      // Inherited from AbstractSet.removeAll, which asks whichever side is smaller
      assertThat(map.entrySet().removeAll(Set.of(distinctEntry))).isFalse();
      assertThat(map).containsKey(key);
    } else {
      assertThat(map.entrySet().removeAll(Set.of(distinctEntry))).isTrue();
      assertThat(map).doesNotContainKey(key);
    }
  }

  @CacheSpec
  @ParameterizedTest
  void entrySet_removeAll_async_null(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<@Nullable Int>();
    cache.put(context.absentKey(), future);
    var start = new AtomicBoolean();
    var writer = CompletableFuture.supplyAsync(() -> {
      start.set(true);
      return cache.synchronous().asMap().entrySet().removeAll(context.absent().entrySet());
    }, executor);

    await().untilTrue(start);
    future.complete(null);

    assertThat(writer).succeedsWith(false);
    assertThat(cache).containsExactlyEntriesIn(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void entrySet_removeAll_absent(Map<Int, Int> map, CacheContext context) {
    var started = new AtomicBoolean();
    var computing = new AtomicBoolean();
    var writer = new AtomicReference<@Nullable Thread>();

    var future = CompletableFuture.runAsync(() -> {
      started.set(true);
      await().untilTrue(computing);
      writer.set(Thread.currentThread());
      var mapping = ImmutableMap.of(context.firstKey(),
          requireNonNull(context.original().get(context.firstKey())));
      assertThat(map.entrySet().removeAll(mapping.entrySet())).isFalse();
    }, executor);

    map.compute(context.firstKey(), (k, v) -> {
      await().untilTrue(started);
      computing.set(true);

      var threadState = EnumSet.of(BLOCKED, WAITING);
      await().until(() -> {
        var thread = writer.get();
        return (thread != null) && threadState.contains(thread.getState());
      });
      return null;
    });
    assertThat(future).succeedsWithNull();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySet_remove_null(Map<Int, Int> map, CacheContext context) {
    assertThat(map.entrySet().remove(null)).isFalse();
    assertThat(map).isEqualTo(context.original());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("MapEntry")
  void entrySet_remove_nullKey(Map<Int, Int> map, CacheContext context) {
    var value = Iterables.getFirst(context.original().values(), context.absentValue());
    assertThat(map.entrySet().remove(Maps.immutableEntry(null, value))).isFalse();
    assertThat(map).isEqualTo(context.original());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("MapEntry")
  void entrySet_remove_nullValue(Map<Int, Int> map, CacheContext context) {
    var key = Iterables.getFirst(context.original().keySet(), context.absentKey());
    assertThat(map.entrySet().remove(Maps.immutableEntry(key, null))).isFalse();
    assertThat(map).isEqualTo(context.original());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("MapEntry")
  void entrySet_remove_nullKeyValue(Map<Int, Int> map, CacheContext context) {
    assertThat(map.entrySet().remove(Maps.immutableEntry(null, null))).isFalse();
    assertThat(map).isEqualTo(context.original());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySet_remove_none(Map<Int, Int> map, CacheContext context) {
    if (context.original().isEmpty()) {
      var entry = Map.entry(context.absentKey(), context.absentValue());
      assertThat(map.entrySet().remove(entry)).isFalse();
    } else {
      var entry1 = Map.entry(context.firstKey(), context.absentValue());
      var entry2 = Map.entry(context.absentKey(),
          requireNonNull(context.original().get(context.firstKey())));
      assertThat(map.entrySet().remove(entry1)).isFalse();
      assertThat(map.entrySet().remove(entry2)).isFalse();
    }
    assertThat(map).isEqualTo(context.original());
    assertThat(context).notifications().isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void entrySet_remove_absent(Map<Int, Int> map, CacheContext context) {
    var started = new AtomicBoolean();
    var computing = new AtomicBoolean();
    var writer = new AtomicReference<@Nullable Thread>();

    var future = CompletableFuture.runAsync(() -> {
      started.set(true);
      await().untilTrue(computing);
      writer.set(Thread.currentThread());
      var entry = Map.entry(context.firstKey(),
          requireNonNull(context.original().get(context.firstKey())));
      assertThat(map.entrySet().remove(entry)).isFalse();
    }, executor);

    map.compute(context.firstKey(), (k, v) -> {
      await().untilTrue(started);
      computing.set(true);

      var threadState = EnumSet.of(BLOCKED, WAITING);
      await().until(() -> {
        var thread = writer.get();
        return (thread != null) && threadState.contains(thread.getState());
      });
      return context.absentValue();
    });
    assertThat(future).succeedsWithNull();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void entrySet_remove(Map<Int, Int> map, CacheContext context) {
    var entry = Map.entry(context.firstKey(),
        requireNonNull(context.original().get(context.firstKey())));
    assertThat(map.entrySet().remove(entry)).isTrue();

    var expected = new HashMap<>(context.original());
    expected.remove(context.firstKey());
    assertThat(map).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(entry).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, keys = ReferenceType.WEAK)
  void entrySet_remove_keyByIdentity(Map<Int, Int> map, CacheContext context) {
    Int key = context.firstKey();
    Int value = requireNonNull(context.original().get(key));

    assertThat(map.entrySet().remove(Map.entry(new Int(key), value))).isFalse();
    assertThat(map).containsEntry(key, value);

    assertThat(map.entrySet().remove(Map.entry(key, value))).isTrue();
    assertThat(map).doesNotContainKey(key);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(key, value).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      keys = ReferenceType.STRONG, values = {ReferenceType.WEAK, ReferenceType.SOFT})
  void entrySet_remove_valueByIdentity(Map<Int, Int> map, CacheContext context) {
    Int key = context.firstKey();
    Int value = requireNonNull(context.original().get(key));

    assertThat(map.entrySet().remove(Map.entry(key, new Int(value)))).isFalse();
    assertThat(map).containsEntry(key, value);

    assertThat(map.entrySet().remove(Map.entry(key, value))).isTrue();
    assertThat(map).doesNotContainKey(key);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(key, value).exclusively();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySet_removeIf_null(Map<Int, Int> map) {
    Predicate<Map.Entry<Int, Int>> predicate = nullRef();
    assertThrows(NullPointerException.class, () -> map.entrySet().removeIf(predicate));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySet_removeIf_none(Map<Int, Int> map, CacheContext context) {
    assertThat(map.entrySet().removeIf(v -> false)).isFalse();
    assertThat(map).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySet_removeIf_partial(Map<Int, Int> map, CacheContext context) {
    Predicate<Map.Entry<Int, Int>> isEven = entry -> (entry.getValue().intValue() % 2) == 0;
    boolean hasEven = map.entrySet().stream().anyMatch(isEven);

    boolean removedIfEven = map.entrySet().removeIf(isEven);
    assertThat(map.entrySet().stream().anyMatch(isEven)).isFalse();
    assertThat(removedIfEven).isEqualTo(hasEven);
    if (removedIfEven) {
      assertThat(map).hasSizeLessThan(context.initialSize());
    }
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY)
  void entrySet_removeIf_async_incomplete(AsyncCache<Int, Int> cache, CacheContext context) {
    Int key = context.absentKey();
    var future = new CompletableFuture<Int>();
    cache.put(key, future);

    // An in-flight entry is invisible to removeIf (getIfReady returns null), so it is skipped.
    boolean removed = cache.synchronous().asMap().entrySet().removeIf(entry -> true);
    assertThat(removed).isFalse();
    assertThat(cache).containsKey(key);

    future.complete(context.absentValue());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.FULL })
  void entrySet_removeIf_mixed(Map<Int, Int> map, CacheContext context) {
    var removed = Maps.toMap(context.firstMiddleLastKeys(),
        key -> requireNonNull(context.original().get(key)));
    var expected = new HashMap<>(context.original());
    expected.keySet().removeAll(removed.keySet());

    assertThat(map.entrySet().removeIf(removed.entrySet()::contains)).isTrue();
    assertThat(map).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(Maps.toMap(context.firstMiddleLastKeys(),
            key -> requireNonNull(context.original().get(key))))
        .exclusively();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySet_removeIf_all(Map<Int, Int> map, CacheContext context) {
    if (context.population() == Population.EMPTY) {
      assertThat(map.entrySet().removeIf(v -> true)).isFalse();
      assertThat(map).isEqualTo(context.original());
      assertThat(context).removalNotifications().isEmpty();
    } else {
      assertThat(map.entrySet().removeIf(v -> true)).isTrue();
      assertThat(map).isExhaustivelyEmpty();
      assertThat(context).removalNotifications().withCause(EXPLICIT).contains(context.original());
    }
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void entrySet_removeIf_setValue(Map<Int, Int> map, CacheContext context) {
    // The predicate receives an immutable snapshot; setValue is unsupported in ConcurrentHashMap
    assertThrows(UnsupportedOperationException.class, () ->
        map.entrySet().removeIf(entry -> {
          entry.setValue(context.absentValue());
          return false;
        }));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySet_retainAll_null(Map<Int, Int> map) {
    Collection<Map.Entry<Int, Int>> entries = nullRef();
    assertThrows(NullPointerException.class, () -> map.entrySet().retainAll(entries));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySet_retainAll_nullEntry(Map<Int, Int> map) {
    map.entrySet().retainAll(Collections.singletonList(null));
    assertThat(map).isExhaustivelyEmpty();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySet_retainAll_none_empty(Map<Int, Int> map, CacheContext context) {
    boolean modified = map.entrySet().retainAll(Set.of());
    assertThat(map).isExhaustivelyEmpty();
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
  void entrySet_retainAll_none_populated(Map<Int, Int> map, CacheContext context) {
    assertThat(map.entrySet().retainAll(context.absent().entrySet())).isTrue();
    assertThat(map).isExhaustivelyEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void entrySet_retainAll_partial(Map<Int, Int> map, CacheContext context) {
    var removed = Maps.toMap(context.firstMiddleLastKeys(),
        key -> requireNonNull(context.original().get(key)));
    var expected = new HashMap<>(context.original());
    expected.entrySet().removeAll(removed.entrySet());

    assertThat(map.entrySet().retainAll(expected.entrySet())).isTrue();
    assertThat(map).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(removed).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void entrySet_retainAll_mixed(Map<Int, Int> map, CacheContext context) {
    var entriesToKeep = ImmutableSet.<Map.Entry<Int, Int>>builder()
        .addAll(Maps.filterKeys(context.original(),
            context.firstMiddleLastKeys()::contains).entrySet())
        .addAll(context.absent().entrySet())
        .build();
    var expected = new HashMap<>(context.original());
    expected.keySet().retainAll(context.firstMiddleLastKeys());

    assertThat(map.entrySet().retainAll(entriesToKeep)).isTrue();
    assertThat(map).isEqualTo(expected);
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(Maps.filterKeys(context.original(), not(expected.keySet()::contains)))
        .exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void entrySet_retainAll_all(Map<Int, Int> map, CacheContext context) {
    assertThat(map.entrySet().retainAll(context.original().entrySet())).isFalse();
    assertThat(map).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL)
  void entrySet_retainAll_self(Map<Int, Int> map, CacheContext context) {
    assertThat(map.entrySet().retainAll(map.entrySet())).isFalse();
    assertThat(map).isEqualTo(context.original());
    assertThat(context).removalNotifications().isEmpty();
  }

  @CacheSpec(population = Population.FULL)
  @ParameterizedTest
  void entrySet_retainAll_absent(Map<Int, Int> map, CacheContext context) {
    var started = new AtomicBoolean();
    var computing = new AtomicBoolean();
    var writer = new AtomicReference<@Nullable Thread>();

    map.put(context.absentKey(), context.absentValue());
    var future = CompletableFuture.runAsync(() -> {
      started.set(true);
      await().untilTrue(computing);
      writer.set(Thread.currentThread());
      boolean modified = map.entrySet().retainAll(context.original().entrySet());
      if (context.isGuava()) {
        assertThat(modified).isTrue();
      } else {
        assertThat(modified).isFalse();
      }
    }, executor);

    map.compute(context.absentKey(), (k, v) -> {
      await().untilTrue(started);
      computing.set(true);

      var owner = Thread.currentThread();
      await().until(() -> isBlockedBy(writer.get(), owner));
      return null;
    });
    assertThat(future).succeedsWithNull();
  }

  @ParameterizedTest
  @SuppressFBWarnings("MUI_USE_CONTAINSKEY")
  @CacheSpec(population = Population.EMPTY, values = ReferenceType.STRONG)
  void entrySetContains_brokenCachedEquality(Map<Int, Object> map, CacheContext context) {
    // The probe entry's value is the equals receiver; the cached value's equals is never invoked
    map.put(context.absentKey(), new ThrowingEquality());
    assertThat(map.entrySet().contains(Map.entry(context.absentKey(), Int.valueOf(0)))).isFalse();
    assertThat(map).containsKey(context.absentKey());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("SuspiciousMethodCalls")
  void entrySet(Map<Int, Int> map, CacheContext context) {
    var entries = map.entrySet();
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
    assertThat(map).isExhaustivelyEmpty();
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entryIterator(Map<Int, Int> map, CacheContext context) {
    @Var int iterations = 0;
    for (var i = map.entrySet().iterator(); i.hasNext();) {
      var entry = i.next();
      assertThat(map).containsEntry(entry.getKey(), entry.getValue());
      iterations++;
      i.remove();
    }
    int count = iterations;
    assertThat(map).isExhaustivelyEmpty();
    assertThat(count).isEqualTo(context.initialSize());
    assertThat(context).removalNotifications().withCause(EXPLICIT)
        .contains(context.original()).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void entryIterator_noElement(Map<Int, Int> map) {
    assertThrows(IllegalStateException.class, () -> map.entrySet().iterator().remove());
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      removalListener = { Listener.DISABLED, Listener.REJECTING })
  void entryIterator_noMoreElements(Map<Int, Int> map) {
    assertThrows(NoSuchElementException.class, () -> map.entrySet().iterator().next());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySpliterator_forEachRemaining_null(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () ->
        map.entrySet().spliterator().forEachRemaining(nullConsumer()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySpliterator_forEachRemaining(Map<Int, Int> map, CacheContext context) {
    int[] count = new int[1];
    map.entrySet().spliterator().forEachRemaining(entry -> {
      if (context.isCaffeine()) {
        assertThat(entry).isInstanceOf(WriteThroughEntry.class);
      }
      count[0]++;
      assertThat(context.original()).containsEntry(entry.getKey(), entry.getValue());
    });
    assertThat(count[0]).isEqualTo(context.initialSize());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySpliterator_tryAdvance_null(Map<Int, Int> map) {
    assertThrows(NullPointerException.class, () ->
        map.entrySet().spliterator().tryAdvance(nullConsumer()));
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySpliterator_tryAdvance(Map<Int, Int> map, CacheContext context) {
    var spliterator = map.entrySet().spliterator();
    var consumed = new LinkedHashMap<Int, Int>();
    @Var int advanced = 0;
    for (;;) {
      boolean remaining = spliterator.tryAdvance(entry -> {
        if (context.isCaffeine()) {
          assertThat(entry).isInstanceOf(WriteThroughEntry.class);
        }
        assertThat(map).containsEntry(entry.getKey(), entry.getValue());
        consumed.put(entry.getKey(), entry.getValue());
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
  @CheckNoStats
  @ParameterizedTest
  void entrySpliterator_trySplit(Map<Int, Int> map, CacheContext context) {
    var spliterator = map.entrySet().spliterator();
    var other = firstNonNull(spliterator.trySplit(), Spliterators.emptySpliterator());

    var consumed = new ArrayList<Object>();
    spliterator.forEachRemaining(consumed::add);
    other.forEachRemaining(consumed::add);
    assertThat(consumed).containsExactlyElementsIn(context.original().entrySet());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySpliterator_estimateSize(Map<Int, Int> map, CacheContext context) {
    var spliterator = map.entrySet().spliterator();
    assertThat(spliterator.estimateSize()).isEqualTo(context.initialSize());
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  void entrySpliterator_characteristics(Map<Int, Int> map, CacheContext context) {
    var spliterator = map.entrySet().spliterator();
    if (context.isGuava()) {
      assertThat(spliterator.characteristics()).isEqualTo(DISTINCT | SIZED | SUBSIZED);
    } else {
      assertThat(spliterator.characteristics()).isEqualTo(DISTINCT | NONNULL | CONCURRENT);
    }
  }

  @CacheSpec
  @CheckNoStats
  @ParameterizedTest
  @SuppressWarnings("SimplifyStreamApiCallChains")
  void entryStream_toArray(Map<Int, Int> map, CacheContext context) {
    assertThat(map.entrySet().stream().toArray(Map.Entry<?, ?>[]::new)).asList()
        .containsExactlyElementsIn(context.original().entrySet());
  }

  @CacheSpec
  @ParameterizedTest
  void entryStream_toArray_async_incomplete(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<@Nullable Int>();
    cache.put(context.absentKey(), future);
    var stream = cache.synchronous().asMap().entrySet().stream();
    assertThat(stream.toArray(Map.Entry<?, ?>[]::new)).asList()
        .containsExactlyElementsIn(context.original().entrySet());
    future.complete(null);
  }

  /* --------------- WriteThroughEntry --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void writeThroughEntry(Map<Int, Int> map, CacheContext context) {
    var entry = map.entrySet().iterator().next();
    var oldValue = entry.getValue();

    entry.setValue(Int.valueOf(3));
    assertThat(map).hasSize(context.initialSize());
    assertThat(map).containsEntry(entry.getKey(), Int.valueOf(3));
    assertThat(context).removalNotifications().withCause(REPLACED)
        .contains(entry.getKey(), oldValue).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void writeThroughEntry_null(Map<Int, @Nullable Int> map) {
    assertThrows(NullPointerException.class, () -> map.entrySet().iterator().next().setValue(null));
  }

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine,
      population = { Population.SINGLETON, Population.PARTIAL, Population.FULL })
  void writeThroughEntry_serialize(Map<Int, Int> map) {
    var entry = map.entrySet().iterator().next();
    var copy = SerializableTester.reserialize(entry);
    assertThat(entry).isEqualTo(copy);
  }

  @SuppressWarnings({"TypeParameterUnusedInFormals", "unchecked"})
  private static <E extends Throwable> E uncheckedThrow(Throwable throwable) throws E {
    throw (E) throwable;
  }

  private static final class BrokenEquality {
    @SuppressFBWarnings("EQ_ALWAYS_FALSE")
    @Override public boolean equals(@Nullable Object o) {
      return false;
    }
    @Override public int hashCode() {
      return System.identityHashCode(this);
    }
  }

  private static final class ThrowingEquality {
    @SuppressFBWarnings("EQ_UNUSUAL")
    @Override public boolean equals(@Nullable Object o) {
      throw new AssertionError("the cached value's equals must not be invoked");
    }
    @Override public int hashCode() {
      return System.identityHashCode(this);
    }
  }

  private static final class FailingEquality {
    @SuppressFBWarnings("EQ_UNUSUAL")
    @Override public boolean equals(@Nullable Object o) {
      throw new IllegalStateException();
    }
    @Override public int hashCode() {
      return System.identityHashCode(this);
    }
  }
}
