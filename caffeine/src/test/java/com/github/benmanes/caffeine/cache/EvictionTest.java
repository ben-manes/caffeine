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
import static com.github.benmanes.caffeine.cache.CacheSpec.Expiration.VARIABLE;
import static com.github.benmanes.caffeine.cache.CacheSubject.assertThat;
import static com.github.benmanes.caffeine.cache.RemovalCause.EXPLICIT;
import static com.github.benmanes.caffeine.cache.RemovalCause.SIZE;
import static com.github.benmanes.caffeine.testing.Awaits.await;
import static com.github.benmanes.caffeine.testing.CollectionSubject.assertThat;
import static com.github.benmanes.caffeine.testing.FutureSubject.assertThat;
import static com.github.benmanes.caffeine.testing.LoggingEvents.logEvents;
import static com.github.benmanes.caffeine.testing.MapSubject.assertThat;
import static com.github.benmanes.caffeine.testing.Nullness.nullFunction;
import static com.github.benmanes.caffeine.testing.Threads.executor;
import static com.google.common.base.Predicates.equalTo;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static com.google.common.truth.Truth.assertThat;
import static java.util.Objects.requireNonNull;
import static java.util.function.Function.identity;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.slf4j.event.Level.TRACE;
import static org.slf4j.event.Level.WARN;

import java.time.Duration;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.junit.jupiter.params.ParameterizedTest;

import com.github.benmanes.caffeine.cache.CacheSpec.CacheExecutor;
import com.github.benmanes.caffeine.cache.CacheSpec.CacheExpiry;
import com.github.benmanes.caffeine.cache.CacheSpec.CacheWeigher;
import com.github.benmanes.caffeine.cache.CacheSpec.Compute;
import com.github.benmanes.caffeine.cache.CacheSpec.Expire;
import com.github.benmanes.caffeine.cache.CacheSpec.Implementation;
import com.github.benmanes.caffeine.cache.CacheSpec.InitialCapacity;
import com.github.benmanes.caffeine.cache.CacheSpec.Listener;
import com.github.benmanes.caffeine.cache.CacheSpec.Loader;
import com.github.benmanes.caffeine.cache.CacheSpec.Maximum;
import com.github.benmanes.caffeine.cache.CacheSpec.Population;
import com.github.benmanes.caffeine.cache.CacheSpec.ReferenceType;
import com.github.benmanes.caffeine.cache.Policy.Eviction;
import com.github.benmanes.caffeine.testing.Int;
import com.google.common.collect.HashBiMap;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Iterables;
import com.google.common.collect.Maps;
import com.google.common.math.IntMath;
import com.google.errorprone.annotations.Var;

/**
 * The test cases for caches with a page replacement algorithm.
 *
 * @author ben.manes@gmail.com (Ben Manes)
 */
@CheckMaxLogLevel(TRACE)
final class EvictionTest {

  /* --------------- RemovalListener --------------- */

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.FULL, maximumSize = Maximum.FULL,
      weigher = {CacheWeigher.DISABLED, CacheWeigher.TEN}, removalListener = Listener.REJECTING)
  void removalListener_fails(Cache<Int, Int> cache, CacheContext context) {
    // Guava-style caches reject before the max size is reached & are unpredictable
    context.clearRemovalNotifications();
    @Var long size = cache.estimatedSize();
    for (Int key : context.absentKeys()) {
      cache.put(key, key);
      if (cache.estimatedSize() != ++size) {
        break;
      }
    }
    assertThat(context).removalNotifications().hasSize(1);
  }

  /* --------------- Evict (size/weight) --------------- */

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, maximumSize = {Maximum.ZERO, Maximum.ONE, Maximum.FULL},
      weigher = {CacheWeigher.DISABLED, CacheWeigher.TEN})
  void evict(Cache<Int, Int> cache, CacheContext context) {
    cache.putAll(context.absent());
    if (context.isWeighted()) {
      assertThat(context).hasWeightedSize(context.maximumWeight());
    } else {
      assertThat(cache).hasSize(context.maximumSize());
    }

    var evicted = new HashMap<Int, Int>();
    evicted.putAll(Maps.difference(context.original(), cache.asMap()).entriesOnlyOnLeft());
    evicted.putAll(Maps.difference(context.absent(), cache.asMap()).entriesOnlyOnLeft());
    assertThat(context).stats().evictions(evicted.size());
    assertThat(evicted).hasSize(context.absentKeys().size());
    assertThat(context).notifications().withCause(SIZE)
        .contains(evicted).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY,
      keys = ReferenceType.STRONG, maximumSize = Maximum.TEN, weigher = CacheWeigher.COLLECTION,
      initialCapacity = InitialCapacity.EXCESSIVE)
  void evict_weighted(Cache<Int, List<Int>> cache, CacheContext context) {
    // Enforce full initialization of internal structures
    for (int i = 0; i < Math.toIntExact(context.maximumSize()); i++) {
      cache.put(Int.valueOf(i), List.of());
    }
    cache.invalidateAll();

    var value1 = intern(Int.listOf(8, 9, 10));
    var value2 = intern(Int.listOf(3, 4, 5, 6, 7));
    var value3 = intern(Int.listOf(1, 2));
    var value4 = intern(Int.listOf(11));
    var value5 = intern(Int.listOf(12, 13, 14, 15, 16, 17, 18, 19, 20));

    // Never evicted
    cache.put(Int.valueOf(0), List.of());

    cache.put(Int.valueOf(1), value1);
    cache.put(Int.valueOf(2), value2);
    cache.put(Int.valueOf(3), value3);
    assertThat(cache).hasSize(4);
    assertThat(context).hasWeightedSize(10);

    // [0(0) | 1(3), 2(5), 3(2)] -> [4(1), 0(0) | 3(2), 2(5), 1(3)] -> [0(0) | 3(2), 2(5), 1(3)]
    // #1: candidate=0 vs victim=1 -> skip candidate due to zero weight
    // #2: candidate=4 vs victim=1 -> f(4) == f(1) -> evict candidate
    cache.put(Int.valueOf(4), value4);
    assertThat(cache).hasSize(4);
    assertThat(context).hasWeightedSize(10);
    assertThat(cache).doesNotContainKey(Int.valueOf(4));

    // [0(0) | 3(2), 2(5), 1(3)] -> [4(1), 0(0) | 3(2), 2(5), 1(3)] -> [4(1), 0(0) | 3(2), 2(5)]
    // #1: candidate=0 vs victim=1 => skip candidate due to zero weight
    // #2: candidate=4 vs victim=1 -> f(4) > f(1) -> evict victim
    cache.put(Int.valueOf(4), value4);
    assertThat(cache).hasSize(4);
    assertThat(context).hasWeightedSize(8);
    assertThat(cache).doesNotContainKey(Int.valueOf(1));

    // [4(1), 0(0) | 3(2), 2(5)] -> [4(1), 0(0), 5(9) | 3(2), 2(5)] -> [4(1), 0(0) | 3(2), 2(5)]
    // 5 exceeds window (9 >> 1), so it is inserted at the LRU position for immediate promotion
    // #1: candidate=5 vs victim=2 => f(5) == f(2) -> evict candidate
    cache.put(Int.valueOf(5), value5);
    assertThat(cache).hasSize(4);
    assertThat(context).hasWeightedSize(8);
    assertThat(context).stats().evictions(3).evictionWeight(13);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, initialCapacity = InitialCapacity.EXCESSIVE,
      maximumSize = Maximum.TEN, weigher = CacheWeigher.COLLECTION)
  void evict_weighted_reorder(Cache<Int, List<Int>> cache,
      CacheContext context, Eviction<?, ?> eviction) {
    eviction.setMaximum(3);
    for (int i = 1; i <= 3; i++) {
      cache.put(Int.valueOf(i), intern(Int.listOf(1)));
    }

    // Reads make the window's candidate outrank both probation entries, so the update's reorder
    // decides which of them heads probation and is evicted
    for (int i = 0; i < 2; i++) {
      assertThat(cache.getIfPresent(Int.valueOf(3))).isNotNull();
    }
    cache.asMap().computeIfPresent(Int.valueOf(1), (k, v) -> intern(Int.listOf(1, 2)));
    assertThat(cache).containsEntry(Int.valueOf(1), intern(Int.listOf(1, 2)));
    assertThat(context).hasWeightedSize(3);
    assertThat(cache).hasSize(2);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, removalListener = Listener.CONSUMING,
      maximumSize = Maximum.TEN, weigher = CacheWeigher.VALUE)
  void evict_weighted_entryTooBig(Cache<Int, Int> cache, CacheContext context) {
    cache.put(Int.valueOf(9), Int.valueOf(9));
    cache.put(Int.valueOf(1), Int.valueOf(1));
    assertThat(cache).hasSize(2);
    cache.policy().eviction().ifPresent(eviction -> {
      assertThat(context).hasWeightedSize(10);
    });

    cache.put(Int.valueOf(20), Int.valueOf(20));
    assertThat(cache).hasSize(2);
    cache.policy().eviction().ifPresent(eviction -> {
      assertThat(context).hasWeightedSize(10);
    });
    assertThat(context).notifications().withCause(SIZE)
        .contains(Int.valueOf(20), Int.valueOf(20)).exclusively();
    if (context.isCaffeine()) {
      assertThat(context).stats().evictionWeight(20);
    }
  }

  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY,
      compute = Compute.SYNC, keys = ReferenceType.STRONG, values = ReferenceType.STRONG,
      maximumSize = Maximum.ONE_FIFTY, weigher = CacheWeigher.VALUE,
      removalListener = Listener.MOCKITO, executor = CacheExecutor.DIRECT)
  void evict_weighted_removedBeforeInsertApplied(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    // An insert of 1000 is removed before the policy applies it. Nothing the policy holds exceeds
    // the maximum, so the other entries stay
    var others = putOthers(cache);
    var releaseLock = holdEvictionLock(eviction);
    cache.put(context.absentKey(), Int.valueOf(1000));

    var arrived = new AtomicBoolean();
    var release = new AtomicBoolean();
    parkOnRemoval(context, Int.valueOf(1000), EXPLICIT, arrived, release);
    var remover = CompletableFuture.runAsync(() ->
        cache.asMap().computeIfPresent(context.absentKey(), (k, v) -> null), executor);
    await().untilTrue(arrived);

    releaseLock.run();
    cache.cleanUp();
    release.set(true);
    remover.join();
    cache.cleanUp();

    assertThat(cache).containsExactlyEntriesIn(others);
    assertThat(context).hasWeightedSize(100);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, maximumSize = Maximum.TEN,
      keys = ReferenceType.STRONG, weigher = CacheWeigher.DISABLED, loader = Loader.BULK_IDENTITY)
  void evict_asyncBulk(AsyncLoadingCache<Int, Int> cache) {
    // The bulk load installs every entry at zero weight before completing any of them
    var keys = Int.listOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10);
    assertThat(cache.getAll(keys).join()).hasSize(10);

    makeHot(cache.synchronous(), Int.valueOf(10));
    cache.put(Int.valueOf(11), Int.futureOf(11));
    assertThat(cache).containsKey(Int.valueOf(10));
    assertThat(cache).doesNotContainKey(Int.valueOf(1));
  }

  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, compute = Compute.SYNC,
      population = Population.EMPTY, maximumSize = Maximum.TEN, weigher = CacheWeigher.VALUE,
      keys = ReferenceType.STRONG, values = ReferenceType.STRONG)
  void evict_weighted_updates(Cache<Int, Int> cache, Eviction<Int, Int> eviction) {
    eviction.setMaximum(2);
    cache.putAll(Int.mapOf(1, 0, 2, 0, 3, 0));
    cache.put(Int.valueOf(1), Int.valueOf(1));
    cache.put(Int.valueOf(2), Int.valueOf(1));

    makeHot(cache, Int.valueOf(2));
    cache.put(Int.valueOf(3), Int.valueOf(1));
    assertThat(cache).containsKey(Int.valueOf(2));
    assertThat(cache).doesNotContainKey(Int.valueOf(1));
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, maximumSize = Maximum.TEN,
      weigher = CacheWeigher.VALUE, removalListener = Listener.CONSUMING)
  void evict_weighted_async(AsyncCache<Int, Int> cache, CacheContext context) {
    var ready = new AtomicBoolean();
    var done = new AtomicBoolean();
    var valueFuture = CompletableFuture.supplyAsync(() -> {
      await().untilTrue(ready);
      return Int.valueOf(6);
    }, executor);
    var completed = valueFuture.whenComplete((r, e) -> done.set(true));

    cache.put(Int.valueOf(5), Int.futureOf(5));
    cache.put(Int.valueOf(4), Int.futureOf(4));
    cache.put(Int.valueOf(6), valueFuture);
    assertThat(context).hasWeightedSize(9);
    assertThat(cache).hasSize(3);

    ready.set(true);
    await().untilTrue(done);
    await().until(completed::isDone);
    await().untilAsserted(() -> assertThat(cache).hasSize(2));
    await().untilAsserted(() -> assertThat(context)
        .hasWeightedSizeLessThan(context.maximumWeight() + 1));

    int expected = 15 - cache.synchronous().asMap().values().stream().mapToInt(Int::intValue).sum();
    assertThat(context).stats().evictionWeight(expected);
    assertThat(context).notifications().withCause(SIZE)
        .contains(Int.valueOf(expected), Int.valueOf(expected)).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.ZERO, weigher = CacheWeigher.COLLECTION)
  void evict_zero_async(AsyncCache<Int, List<Int>> cache, CacheContext context) {
    var ready = new AtomicBoolean();
    var done = new AtomicBoolean();
    var valueFuture = CompletableFuture.supplyAsync(() -> {
      await().untilTrue(ready);
      return Int.listOf(1, 2, 3, 4, 5);
    }, executor);
    var completed = valueFuture.whenComplete((r, e) -> done.set(true));

    cache.put(context.absentKey(), valueFuture);
    assertThat(context).hasWeightedSize(0);
    assertThat(cache).hasSize(1);

    ready.set(true);
    await().untilTrue(done);
    await().until(completed::isDone);
    await().untilAsserted(() -> assertThat(cache).isEmpty());
    assertThat(context).notifications().withCause(SIZE)
        .contains(Map.entry(context.absentKey(), Int.listOf(1, 2, 3, 4, 5)))
        .exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.ZERO, weigher = CacheWeigher.DISABLED)
  void evict_zero_unweighted_async(AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<Int>();
    cache.put(context.absentKey(), future);
    assertThat(cache).hasSize(1);

    future.complete(context.absentValue());
    assertThat(cache).isEmpty();
    assertThat(context).notifications().withCause(SIZE)
        .contains(context.absentKey(), context.absentValue()).exclusively();
  }

  @CheckNoStats
  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.FULL, maximumSize = Maximum.FULL,
      weigher = CacheWeigher.DISABLED, evictionListener = Listener.REJECTING)
  void evict_evictionListener_failure(Cache<Int, Int> cache, CacheContext context) {
    cache.policy().eviction().ifPresent(policy -> policy.setMaximum(0));
    assertThat(context).evictionNotifications().hasSize(context.original().size());
    assertThat(logEvents()
        .withMessage("Exception thrown by eviction listener")
        .withThrowable(RejectedExecutionException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(context.original().size());
  }

  /* --------------- Weighted --------------- */

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void getAll_weigherFails(Cache<Int, Int> cache, CacheContext context) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    assertThrows(IllegalStateException.class, () ->
        cache.getAll(context.absentKeys(), keys -> Maps.toMap(keys, Int::negate)));
    assertThat(cache).containsExactlyEntriesIn(context.original());
    if (context.isCaffeine()) {
      assertThat(logEvents()
          .withMessage("Exception thrown during asynchronous load")
          .withThrowable(IllegalStateException.class)
          .withLevel(WARN)
          .exclusively())
          .hasSize(context.isAsync() ? context.absentKeys().size() : 0);
    }
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void getAll_weigherFails_async(AsyncCache<Int, Int> cache, CacheContext context) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    var future = new CompletableFuture<Map<Int, Int>>();
    var result = cache.getAll(context.absentKeys(), (keys, executor) -> future);
    future.complete(Maps.toMap(context.absentKeys(), Int::negate));

    assertThat(context).stats().failures(1);
    assertThat(result).failsWith(CompletionException.class)
        .hasCauseThat().isInstanceOf(IllegalStateException.class);
    assertThat(cache).containsExactlyEntriesIn(context.original());
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withThrowable(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(context.absentKeys().size());
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.FULL,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void getAll_weigherFails_newEntries(Cache<Int, Int> cache, CacheContext context) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    assertThrows(IllegalStateException.class, () ->
        cache.getAll(context.absentKeys(), keys -> HashBiMap.create(context.original()).inverse()));
    assertThat(cache).containsExactlyEntriesIn(context.original());
    if (context.isCaffeine()) {
      assertThat(logEvents()
          .withMessage("Exception thrown during asynchronous load")
          .withThrowable(IllegalStateException.class)
          .withLevel(WARN)
          .exclusively())
          .hasSize(context.isAsync() ? context.original().size() : 0);
    }
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.FULL,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void getAll_weigherFails_newEntries_async(
      AsyncCache<Int, Int> cache, CacheContext context) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    var future = new CompletableFuture<Map<Int, Int>>();
    var result = cache.getAll(context.absentKeys(), (keys, executor) -> future);
    future.complete(HashBiMap.create(context.original()).inverse());

    assertThat(context).stats().failures(1);
    assertThat(result).failsWith(CompletionException.class)
        .hasCauseThat().isInstanceOf(IllegalStateException.class);
    assertThat(cache).containsExactlyEntriesIn(context.original());
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withThrowable(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(context.original().size());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.NEGATIVE)
  void put_negativeWeight(Cache<Int, Int> cache, CacheContext context) {
    assertThrows(IllegalArgumentException.class, () ->
        cache.put(context.absentKey(), context.absentValue()));
    assertThat(cache).doesNotContainKey(context.absentKey());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void put_weigherFails_insert(Cache<Int, Int> cache, CacheContext context) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    assertThrows(IllegalStateException.class, () ->
        cache.put(context.absentKey(), context.absentValue()));
    assertThat(cache).doesNotContainKey(context.absentKey());
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void put_weigherFails_insert_async(AsyncCache<Int, Int> cache, CacheContext context) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    var future = new CompletableFuture<Int>();
    cache.put(context.absentKey(), future);
    future.complete(context.absentValue());
    assertThat(context).stats().failures(1);
    assertThat(cache).doesNotContainKey(context.absentKey());
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withThrowable(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void put_weigherFails_update(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    assertThrows(IllegalStateException.class, () ->
        cache.put(context.firstKey(), context.absentValue()));
    assertThat(cache).containsExactlyEntriesIn(context.original());
    assertThat(eviction.weightOf(context.firstKey())).hasValue(1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.FULL,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void put_weigherFails_update_async(AsyncCache<Int, Int> cache, CacheContext context) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    var future = new CompletableFuture<Int>();
    cache.put(context.firstKey(), future);
    future.complete(context.absentValue());
    assertThat(context).stats().failures(1);
    assertThat(cache).doesNotContainKey(context.firstKey());
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withThrowable(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @ParameterizedTest
  @SuppressWarnings("unchecked")
  @CacheSpec(population = Population.FULL,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void putIfAbsent_hit_skipsWeigher(Cache<Int, Int> cache, CacheContext context) {
    clearInvocations(context.weigher());
    var previous = cache.asMap().putIfAbsent(context.firstKey(), context.absentValue());
    assertThat(previous).isEqualTo(context.original().get(context.firstKey()));
    assertThat(cache).containsEntry(context.firstKey(), context.original().get(context.firstKey()));
    verifyNoInteractions(context.weigher());
  }

  @ParameterizedTest
  @CacheSpec(maximumSize = Maximum.FULL,
      weigher = CacheWeigher.ZERO, population = Population.EMPTY)
  void put_zeroWeight(Cache<Int, Int> cache, CacheContext context) {
    cache.put(context.absentKey(), context.absentValue());
    assertThat(cache).containsEntry(context.absentKey(), context.absentValue());
    assertThat(context).hasWeightedSize(0L);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.COLLECTION)
  void put(Cache<String, List<Int>> cache, CacheContext context) {
    cache.put("a", intern(Int.listOf(1, 2, 3)));
    assertThat(context).hasWeightedSize(3);
    assertThat(cache).hasSize(1);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.COLLECTION)
  void put_sameWeight(Cache<String, List<Int>> cache, CacheContext context) {
    cache.putAll(intern(Map.of("a", Int.listOf(1, 2, 3), "b", Int.listOf(1))));
    cache.put("a", intern(Int.listOf(-1, -2, -3)));
    assertThat(context).hasWeightedSize(4);
    assertThat(cache).hasSize(2);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.COLLECTION)
  void put_changeWeight(Cache<String, List<Int>> cache, CacheContext context) {
    cache.putAll(intern(Map.of("a", Int.listOf(1, 2, 3), "b", Int.listOf(1))));
    cache.put("a", intern(Int.listOf(-1, -2, -3, -4)));
    assertThat(context).hasWeightedSize(5);
    assertThat(cache).hasSize(2);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.COLLECTION)
  void put_asyncWeight(AsyncCache<Int, List<Int>> cache, CacheContext context) {
    var ready = new AtomicBoolean();
    var done = new AtomicBoolean();
    var valueFuture = CompletableFuture.supplyAsync(() -> {
      await().untilTrue(ready);
      return Int.listOf(1, 2, 3, 4, 5);
    }, executor);
    var completed = valueFuture.whenComplete((r, e) -> done.set(true));

    cache.put(context.absentKey(), valueFuture);
    assertThat(context).hasWeightedSize(0);
    assertThat(cache).hasSize(1);

    ready.set(true);
    await().untilTrue(done);
    await().until(completed::isDone);
    await().untilAsserted(() -> assertThat(cache).hasSize(1));
    await().untilAsserted(() -> assertThat(context).hasWeightedSize(5));
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void replace_weigherFails_absent(Cache<Int, Int> cache, CacheContext context) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    Runnable replace = () -> cache.asMap().replace(context.absentKey(), context.absentValue());
    if (context.isAsync() || context.isGuava()) {
      replace.run();
    } else {
      assertThrows(IllegalStateException.class, replace::run);
    }
    assertThat(cache).doesNotContainKey(context.absentKey());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void replace_weigherFails_present(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    assertThrows(IllegalStateException.class, () ->
        cache.asMap().replace(context.firstKey(), context.absentValue()));
    assertThat(cache).containsExactlyEntriesIn(context.original());
    assertThat(eviction.weightOf(context.firstKey())).hasValue(1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.FULL,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void replace_weigherFails_present_async(AsyncCache<Int, Int> cache, CacheContext context) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    var future = new CompletableFuture<Int>();
    cache.asMap().replace(context.firstKey(), future);
    future.complete(context.absentValue());
    assertThat(context).stats().failures(1);
    assertThat(cache).doesNotContainKey(context.firstKey());
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withThrowable(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.COLLECTION)
  void replace_sameWeight(Cache<String, List<Int>> cache, CacheContext context) {
    cache.putAll(intern(Map.of("a", Int.listOf(1, 2, 3), "b", Int.listOf(1))));
    cache.asMap().replace("a", intern(Int.listOf(-1, -2, -3)));
    assertThat(context).hasWeightedSize(4);
    assertThat(cache).hasSize(2);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.COLLECTION)
  void replace_changeWeight(Cache<String, List<Int>> cache, CacheContext context) {
    cache.putAll(intern(Map.of("a", Int.listOf(1, 2, 3), "b", Int.listOf(1))));
    cache.asMap().replace("a", intern(Int.listOf(-1, -2, -3, -4)));
    assertThat(context).hasWeightedSize(5);
    assertThat(cache).hasSize(2);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.COLLECTION)
  void replaceConditionally_sameWeight(
      Cache<String, List<Int>> cache, CacheContext context) {
    var oldValue = intern(Int.listOf(1, 2, 3));
    var newValue = intern(Int.listOf(4, 5, 6));
    cache.putAll(intern(Map.of("a", oldValue, "b", Int.listOf(1))));
    assertThat(cache.asMap().replace("a", oldValue, newValue)).isTrue();
    assertThat(context).hasWeightedSize(4);
    assertThat(cache).hasSize(2);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.COLLECTION)
  void replaceConditionally_changeWeight(
      Cache<String, List<Int>> cache, CacheContext context) {
    List<Int> oldValue = intern(Int.listOf(1, 2, 3));
    List<Int> newValue = intern(Int.listOf(-1, -2, -3, -4));
    cache.putAll(intern(Map.of("a", oldValue, "b", Int.listOf(1))));
    cache.asMap().replace("a", oldValue, newValue);
    assertThat(context).hasWeightedSize(5);
    assertThat(cache).hasSize(2);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void replaceConditionally_weigherFails_absent(
      Cache<Int, Int> cache, CacheContext context) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    Runnable replace = () -> cache.asMap().replace(
        context.absentKey(), context.absentValue(), context.absentValue());
    if (context.isAsync() || context.isGuava()) {
      replace.run();
    } else {
      assertThrows(IllegalStateException.class, replace::run);
    }
    assertThat(cache).doesNotContainKey(context.absentKey());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void replaceConditionally_weigherFails_presentKey(
      Cache<Int, Int> cache, CacheContext context, Eviction<Int, Int> eviction) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    assertThrows(IllegalStateException.class, () ->
        cache.asMap().replace(context.firstKey(),
            requireNonNull(context.original().get(context.firstKey())),
            context.absentValue()));
    assertThat(cache).containsExactlyEntriesIn(context.original());
    assertThat(eviction.weightOf(context.firstKey())).hasValue(1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.FULL,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void replaceConditionally_weigherFails_presentKey_async(
      AsyncCache<Int, Int> cache, CacheContext context) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    var future = new CompletableFuture<Int>();
    cache.asMap().replace(context.firstKey(),
        requireNonNull(cache.getIfPresent(context.firstKey())), future);
    future.complete(context.absentValue());
    assertThat(context).stats().failures(1);
    assertThat(cache).doesNotContainKey(context.firstKey());
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withThrowable(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.COLLECTION)
  void replaceConditionally_fails(Cache<String, List<Int>> cache, CacheContext context) {
    List<Int> oldValue = intern(Int.listOf(1));
    List<Int> newValue = intern(Int.listOf(4, 5));
    cache.putAll(intern(Map.of("a", Int.listOf(1, 2, 3), "b", oldValue)));
    assertThat(cache.asMap().replace("a", oldValue, newValue)).isFalse();
    assertThat(context).hasWeightedSize(4);
    assertThat(cache).hasSize(2);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.COLLECTION)
  void remove(Cache<String, List<Int>> cache, CacheContext context) {
    cache.putAll(intern(Map.of("a", Int.listOf(1, 2, 3), "b", Int.listOf(1))));
    assertThat(cache.asMap().remove("a")).containsExactlyElementsIn(Int.listOf(1, 2, 3)).inOrder();
    assertThat(context).hasWeightedSize(1);
    assertThat(cache).hasSize(1);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.COLLECTION)
  void removeConditionally(Cache<String, List<Int>> cache, CacheContext context) {
    var oldValue = intern(Int.listOf(1, 2, 3));
    cache.putAll(intern(Map.of("a", oldValue, "b", Int.listOf(1))));
    assertThat(cache.asMap().remove("a", oldValue)).isTrue();
    assertThat(context).hasWeightedSize(1);
    assertThat(cache).hasSize(1);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.COLLECTION)
  void removeConditionally_fails(Cache<String, List<Int>> cache, CacheContext context) {
    cache.putAll(intern(Map.of("a", Int.listOf(1, 2, 3), "b", Int.listOf(1))));
    assertThat(cache.asMap().remove("a", Int.listOf(-1, -2, -3))).isFalse();
    assertThat(context).hasWeightedSize(4);
    assertThat(cache).hasSize(2);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.COLLECTION)
  void invalidateAll(Cache<String, List<Int>> cache) {
    cache.putAll(Map.of("a", intern(Int.listOf(1, 2, 3)), "b", intern(Int.listOf(1))));
    cache.invalidateAll();
    assertThat(cache).isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void computeIfAbsent_weigherFails(Cache<Int, Int> cache, CacheContext context) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    assertThrows(IllegalStateException.class, () ->
        cache.asMap().computeIfAbsent(context.absentKey(), key -> context.absentValue()));
    assertThat(cache).doesNotContainKey(context.absentKey());
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void computeIfAbsent_weigherFails_async(AsyncCache<Int, Int> cache, CacheContext context) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    var future = new CompletableFuture<Int>();
    cache.asMap().computeIfAbsent(context.absentKey(), key -> future);
    future.complete(context.absentValue());
    assertThat(context).stats().failures(1);
    assertThat(cache).doesNotContainKey(context.absentKey());
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withThrowable(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.TEN)
  void computeIfAbsent(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    cache.asMap().computeIfAbsent(context.absentKey(), key -> context.absentValue());
    assertThat(eviction.weightOf(context.absentKey())).hasValue(10);
    assertThat(context).hasWeightedSize(10);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void computeIfPresent_weigherFails(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    assertThrows(IllegalStateException.class, () ->
        cache.asMap().computeIfPresent(context.firstKey(), (key, value) -> context.absentValue()));
    assertThat(cache).containsExactlyEntriesIn(context.original());
    assertThat(eviction.weightOf(context.firstKey())).hasValue(1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.FULL,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void computeIfPresent_weigherFails_async(AsyncCache<Int, Int> cache, CacheContext context) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    var future = new CompletableFuture<Int>();
    cache.asMap().computeIfPresent(context.firstKey(), (key, value) -> future);
    future.complete(context.absentValue());
    assertThat(context).stats().failures(1);
    assertThat(cache).doesNotContainKey(context.firstKey());
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withThrowable(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      maximumSize = Maximum.UNREACHABLE, weigher = CacheWeigher.VALUE)
  void computeIfPresent(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    long weightedSize = eviction.weightedSize().orElseThrow()
        + Math.abs(context.absentValue().intValue()) - context.firstKey().intValue();
    cache.asMap().computeIfPresent(context.firstKey(), (key, value) -> context.absentValue());
    assertThat(eviction.weightOf(context.firstKey()))
        .hasValue(Math.abs(context.absentValue().intValue()));
    assertThat(context).hasWeightedSize(weightedSize);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void compute_weigherFails_absent(Cache<Int, Int> cache, CacheContext context) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    assertThrows(IllegalStateException.class, () ->
        cache.asMap().compute(context.absentKey(), (key, value) -> context.absentValue()));
    assertThat(cache).doesNotContainKey(context.absentKey());
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void compute_weigherFails_absent_async(AsyncCache<Int, Int> cache, CacheContext context) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    var future = new CompletableFuture<Int>();
    cache.asMap().compute(context.absentKey(), (key, value) -> future);
    future.complete(context.absentValue());
    assertThat(context).stats().failures(1);
    assertThat(cache).doesNotContainKey(context.absentKey());
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withThrowable(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void compute_weigherFails_present(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    assertThrows(IllegalStateException.class, () ->
        cache.asMap().compute(context.firstKey(), (key, value) -> context.absentValue()));
    assertThat(cache).containsExactlyEntriesIn(context.original());
    assertThat(eviction.weightOf(context.firstKey())).hasValue(1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.FULL,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void compute_weigherFails_present_async(AsyncCache<Int, Int> cache, CacheContext context) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    var future = new CompletableFuture<Int>();
    cache.asMap().compute(context.firstKey(), (key, value) -> future);
    future.complete(context.absentValue());
    assertThat(context).stats().failures(1);
    assertThat(cache).doesNotContainKey(context.firstKey());
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withThrowable(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      maximumSize = Maximum.UNREACHABLE, weigher = CacheWeigher.VALUE)
  void compute_insert(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    long weightedSize = eviction.weightedSize().orElseThrow()
        + Math.abs(context.absentValue().intValue());
    cache.asMap().compute(context.absentKey(), (key, value) -> context.absentValue());
    assertThat(eviction.weightOf(context.absentKey()))
        .hasValue(Math.abs(context.absentValue().intValue()));
    assertThat(context).hasWeightedSize(weightedSize);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      maximumSize = Maximum.UNREACHABLE, weigher = CacheWeigher.VALUE)
  void compute_update(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    long weightedSize = eviction.weightedSize().orElseThrow()
        + Math.abs(context.absentValue().intValue()) - context.firstKey().intValue();
    cache.asMap().compute(context.firstKey(), (key, value) -> context.absentValue());
    assertThat(eviction.weightOf(context.firstKey()))
        .hasValue(Math.abs(context.absentValue().intValue()));
    assertThat(context).hasWeightedSize(weightedSize);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, compute = Compute.SYNC,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.COLLECTION)
  void compute_sameInstance_changeWeight(Cache<String, List<Int>> cache,
      CacheContext context, Eviction<String, List<Int>> eviction) {
    var value = new ArrayList<>(Int.listOf(1));
    cache.put("a", value);
    assertThat(context).hasWeightedSize(1);

    // Mutating the value in place then returning it re-weighs even though the instance is unchanged
    value.addAll(Int.listOf(2, 3));
    assertThat(cache.asMap().compute("a", (key, oldValue) -> oldValue)).isSameInstanceAs(value);
    assertThat(eviction.weightOf("a")).hasValue(3);
    assertThat(context).hasWeightedSize(3);
    assertThat(cache).hasSize(1);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void merge_weigherFails_absent(Cache<Int, Int> cache, CacheContext context) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    assertThrows(IllegalStateException.class, () -> {
      cache.asMap().merge(context.absentKey(), context.absentKey(), (key, value) -> {
        throw new AssertionError();
      });
    });
    assertThat(cache).doesNotContainKey(context.absentKey());
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void merge_weigherFails_absent_async(AsyncCache<Int, Int> cache, CacheContext context) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    var future = new CompletableFuture<Int>();
    cache.asMap().merge(context.absentKey(), future, (key, value) -> {
      throw new AssertionError();
    });
    future.complete(context.absentValue());
    assertThat(context).stats().failures(1);
    assertThat(cache).doesNotContainKey(context.absentKey());
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withThrowable(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void merge_weigherFails_present(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    assertThrows(IllegalStateException.class, () -> {
      cache.asMap().merge(context.firstKey(),
          context.absentValue(), (key, value) -> context.absentValue());
    });
    assertThat(cache).containsExactlyEntriesIn(context.original());
    assertThat(eviction.weightOf(context.firstKey())).hasValue(1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.FULL,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void merge_weigherFails_present_async(AsyncCache<Int, Int> cache, CacheContext context) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    var future = new CompletableFuture<Int>();
    cache.asMap().merge(context.firstKey(), future, (key, value) -> future);
    future.complete(context.absentValue());
    assertThat(context).stats().failures(1);
    assertThat(cache).doesNotContainKey(context.firstKey());
    assertThat(logEvents()
        .withMessage("Exception thrown during asynchronous load")
        .withThrowable(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      maximumSize = Maximum.UNREACHABLE, weigher = CacheWeigher.VALUE)
  void merge_absent(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    long weightedSize = eviction.weightedSize().orElseThrow()
        + Math.abs(context.absentValue().intValue());
    cache.asMap().merge(context.absentKey(),
        context.absentKey(), (key, value) -> context.absentKey().add(1));
    assertThat(eviction.weightOf(context.absentKey()))
        .hasValue(IntMath.saturatedAbs(context.absentKey().intValue()));
    assertThat(context).hasWeightedSize(weightedSize);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      maximumSize = Maximum.UNREACHABLE, weigher = CacheWeigher.VALUE)
  void merge_update(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    long weightedSize = eviction.weightedSize().orElseThrow()
        + Math.abs(context.absentValue().intValue()) - context.firstKey().intValue();
    cache.asMap().merge(context.firstKey(),
        context.absentKey(), (key, value) -> context.absentValue());
    assertThat(eviction.weightOf(context.firstKey()))
        .hasValue(Math.abs(context.absentValue().intValue()));
    assertThat(context).hasWeightedSize(weightedSize);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void refresh_weigherFails_absent(LoadingCache<Int, Int> cache, CacheContext context) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    if (context.isAsync()) {
      assertThrows(IllegalStateException.class, () -> cache.refresh(context.absentKey()).join());
    } else if (context.isCaffeine()) {
      assertThat(cache.refresh(context.absentKey())).succeedsWith(context.absentKey().negate());
    } else {
      assertThat(cache.refresh(context.absentKey())).succeedsWithNull();
    }
    assertThat(cache).doesNotContainKey(context.absentKey());
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.EMPTY, implementation = Implementation.Caffeine,
      loader = Loader.ASYNC_INCOMPLETE, maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void refresh_weigherFails_absent_async(
      LoadingCache<Int, Int> cache, CacheContext context) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    var future = cache.refresh(context.absentKey());
    future.complete(context.absentValue());
    assertThat(cache).doesNotContainKey(context.absentKey());
    assertThat(logEvents()
        .withMessage(equalTo("Exception thrown during asynchronous load")
            .or(equalTo("Exception thrown during refresh")))
        .withThrowable(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.FULL, loader = Loader.IDENTITY,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void refresh_weigherFails_present(LoadingCache<Int, Int> cache, CacheContext context) {
    // the refresh's reload is successful but updating the cache fails, is logged, and is discarded
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    if (context.isGuava()) {
      // an artifact of poor emulation by looking up the current value once completed.
      assertThat(cache.refresh(context.firstKey())).succeedsWith(context.firstKey().negate());
    } else {
      assertThat(cache.refresh(context.firstKey())).succeedsWith(context.firstKey());
    }
    assertThat(cache).containsExactlyEntriesIn(context.original());
  }

  @ParameterizedTest
  @CheckMaxLogLevel(WARN)
  @CacheSpec(population = Population.FULL, implementation = Implementation.Caffeine,
      loader = Loader.ASYNC_INCOMPLETE, maximumSize = Maximum.FULL, weigher = CacheWeigher.MOCKITO)
  void refresh_weigherFails_present_async(
      LoadingCache<Int, Int> cache, CacheContext context) {
    when(context.weigher().weigh(any(), any())).thenThrow(IllegalStateException.class);
    var future = cache.refresh(context.firstKey());
    future.complete(context.absentValue());
    assertThat(cache).containsExactlyEntriesIn(context.original());
    assertThat(logEvents()
        .withMessage("Exception thrown during refresh")
        .withThrowable(IllegalStateException.class)
        .withLevel(WARN)
        .exclusively())
        .hasSize(1);
  }

  /* --------------- Policy --------------- */

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, maximumSize = Maximum.UNREACHABLE)
  void getIfPresentQuietly(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    var expected = eviction.hottest(Integer.MAX_VALUE).keySet();
    assertThat(cache.policy().getIfPresentQuietly(context.firstKey())).isNotNull();
    assertThat(cache.policy().getIfPresentQuietly(context.middleKey())).isNotNull();
    assertThat(cache.policy().getIfPresentQuietly(context.lastKey())).isNotNull();
    var actual = eviction.hottest(Integer.MAX_VALUE).keySet();
    assertThat(actual).containsExactlyElementsIn(expected).inOrder();
  }

  /* --------------- Policy: IsWeighted --------------- */

  @ParameterizedTest
  @CacheSpec(maximumSize = Maximum.FULL, population = Population.EMPTY)
  void isWeighted(CacheContext context, Eviction<Int, Int> eviction) {
    assertThat(eviction.isWeighted()).isEqualTo(context.isWeighted());
  }

  /* --------------- Policy: WeightOf --------------- */

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.UNREACHABLE, weigher = CacheWeigher.VALUE)
  void weightOf(Cache<Int, Int> cache, Eviction<Int, Int> eviction) {
    Int key = Int.valueOf(1);
    cache.put(key, Int.valueOf(1));
    assertThat(eviction.weightOf(key)).hasValue(1);

    cache.put(key, Int.valueOf(2));
    assertThat(eviction.weightOf(key)).hasValue(2);

    cache.put(key, Int.valueOf(0));
    assertThat(eviction.weightOf(key)).hasValue(0);
  }

  @ParameterizedTest
  @CacheSpec(maximumSize = Maximum.FULL)
  void weightOf_absent(CacheContext context, Eviction<Int, Int> eviction) {
    assertThat(eviction.weightOf(context.absentKey())).isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, maximumSize = Maximum.FULL,
      weigher = CacheWeigher.VALUE, mustExpireWithAnyOf = {AFTER_ACCESS, AFTER_WRITE, VARIABLE},
      expiry = {CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS},
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE}, expiryTime = Expire.ONE_MINUTE,
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE})
  void weightOf_expired(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    cache.put(context.absentKey(), Int.valueOf(1));
    context.ticker().advance(Duration.ofMinutes(2));
    assertThat(eviction.weightOf(context.absentKey())).isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY,
      maximumSize = Maximum.UNREACHABLE, weigher = CacheWeigher.VALUE)
  void weightOf_async(AsyncCache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    var future = new CompletableFuture<Int>();
    cache.put(context.absentKey(), future);
    assertThat(eviction.weightOf(context.absentKey())).isEmpty();

    future.complete(Int.valueOf(2));
    assertThat(eviction.weightOf(context.absentKey())).hasValue(2);
  }

  /* --------------- Policy: WeightedSize --------------- */

  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      maximumSize = Maximum.FULL, weigher = CacheWeigher.DISABLED)
  void weightedSize_absent(CacheContext context, Eviction<Int, Int> eviction) {
    assertThat(eviction.weightedSize()).isEmpty();
    assertThat(eviction.weightOf(context.firstKey())).isEmpty();
    assertThat(eviction.weightOf(context.absentKey())).isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(maximumSize = Maximum.FULL, weigher = CacheWeigher.TEN)
  void weightedSize(Cache<Int, Int> cache, Eviction<Int, Int> eviction) {
    @Var long weightedSize = 0;
    for (Int key : cache.asMap().keySet()) {
      weightedSize += eviction.weightOf(key).orElseThrow();
    }
    assertThat(eviction.weightedSize()).hasValue(weightedSize);
    assertThat(weightedSize).isEqualTo(10 * cache.estimatedSize());
  }

  /* --------------- Policy: MaximumSize --------------- */

  @ParameterizedTest
  @CacheSpec(maximumSize = Maximum.FULL)
  void maximumSize_decrease(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    long newSize = context.maximumWeightOrSize() / 2;
    eviction.setMaximum(newSize);
    assertThat(eviction.getMaximum()).isEqualTo(newSize);

    // The halved maximum holds half the entries whether it counts entries or weight
    if (context.isZeroWeighted()) {
      assertThat(cache).hasSize(context.initialSize());
      assertThat(context).notifications().isEmpty();
    } else if (context.initialSize() > (context.maximumSize() / 2)) {
      assertThat(cache).hasSize(context.maximumSize() / 2);
      assertThat(context).notifications().withCause(SIZE)
          .contains(Maps.difference(context.original(), cache.asMap()).entriesOnlyOnLeft())
          .exclusively();
    }
  }

  @ParameterizedTest
  @CacheSpec(maximumSize = Maximum.FULL, weigher = { CacheWeigher.DISABLED, CacheWeigher.TEN })
  void maximumSize_decrease_min(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    eviction.setMaximum(0);
    assertThat(eviction.getMaximum()).isEqualTo(0);
    if (context.initialSize() > 0) {
      long expectedSize = context.isZeroWeighted() ? context.initialSize() : 0;
      assertThat(cache).hasSize(expectedSize);
    }
    assertThat(context).notifications().withCause(SIZE)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(maximumSize = Maximum.FULL)
  void maximumSize_decrease_negative(CacheContext context, Eviction<Int, Int> eviction) {
    assertThrows(IllegalArgumentException.class, () -> eviction.setMaximum(-1));
    assertThat(eviction.getMaximum()).isEqualTo(context.maximumWeightOrSize());
    assertThat(context).notifications().isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(maximumSize = Maximum.FULL, removalListener = {Listener.DISABLED, Listener.REJECTING})
  void maximumSize_increase(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    eviction.setMaximum(2 * context.maximumWeightOrSize());
    assertThat(cache).hasSize(context.initialSize());
    assertThat(eviction.getMaximum()).isEqualTo(2 * context.maximumWeightOrSize());
  }

  @ParameterizedTest
  @CacheSpec(maximumSize = Maximum.FULL, removalListener = Listener.REJECTING)
  void maximumSize_increase_max(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    eviction.setMaximum(Long.MAX_VALUE);
    assertThat(cache).hasSize(context.initialSize());
    assertThat(eviction.getMaximum()).isEqualTo(Long.MAX_VALUE - Integer.MAX_VALUE); // impl detail
  }

  /* --------------- Policy: Coldest --------------- */

  @ParameterizedTest
  @CacheSpec(maximumSize = Maximum.FULL)
  void coldest_unmodifiable(Eviction<Int, Int> eviction) {
    var result = eviction.coldest(Integer.MAX_VALUE);
    assertThrows(UnsupportedOperationException.class, result::clear);
  }

  @ParameterizedTest
  @CacheSpec(maximumSize = Maximum.FULL)
  void coldest_negative(Eviction<Int, Int> eviction) {
    assertThrows(IllegalArgumentException.class, () -> eviction.coldest(-1));
  }

  @ParameterizedTest
  @CacheSpec(maximumSize = Maximum.FULL)
  void coldest_zero(Eviction<Int, Int> eviction) {
    assertThat(eviction.coldest(0)).isExhaustivelyEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      initialCapacity = InitialCapacity.EXCESSIVE, maximumSize = Maximum.FULL)
  void coldest_partial(CacheContext context, Eviction<Int, Int> eviction) {
    int count = context.original().size() / 2;
    assertThat(eviction.coldest(count)).hasSize(count);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, initialCapacity = InitialCapacity.EXCESSIVE,
      maximumSize = Maximum.FULL, weigher = {CacheWeigher.DISABLED, CacheWeigher.TEN},
      removalListener = {Listener.DISABLED, Listener.REJECTING})
  void coldest_order(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    makeHot(cache, context.lastKey());
    var coldest = eviction.coldest(Integer.MAX_VALUE).keySet();
    assertThat(coldest).containsExactlyElementsIn(context.original().keySet()).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(initialCapacity = InitialCapacity.EXCESSIVE, maximumSize = Maximum.FULL)
  void coldest_snapshot(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    var coldest = eviction.coldest(Integer.MAX_VALUE);
    cache.invalidateAll();
    assertThat(coldest).containsExactlyEntriesIn(context.original());
  }

  @ParameterizedTest
  @CacheSpec(initialCapacity = InitialCapacity.EXCESSIVE, maximumSize = Maximum.FULL)
  void coldestFunc_null(Eviction<Int, Int> eviction) {
    assertThrows(NullPointerException.class, () -> eviction.coldest(nullFunction()));
  }

  @ParameterizedTest
  @CacheSpec(initialCapacity = InitialCapacity.EXCESSIVE, maximumSize = Maximum.FULL)
  void coldestFunc_nullResult(Eviction<Int, Int> eviction) {
    var result = eviction.coldest(stream -> null);
    assertThat(result).isNull();
  }

  @ParameterizedTest
  @CacheSpec(initialCapacity = InitialCapacity.EXCESSIVE, maximumSize = Maximum.FULL)
  void coldestFunc_throwsException(Eviction<Int, Int> eviction) {
    var expected = new IllegalStateException();
    var actual = assertThrows(IllegalStateException.class, () ->
        eviction.coldest(stream -> { throw expected; }));
    assertThat(actual).isSameInstanceAs(expected);
  }

  @ParameterizedTest
  @CacheSpec(initialCapacity = InitialCapacity.EXCESSIVE, maximumSize = Maximum.FULL)
  void coldestFunc_concurrentModification(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    assertThrows(ConcurrentModificationException.class, () -> {
      eviction.coldest(stream -> {
        cache.put(context.absentKey(), context.absentValue());
        throw assertThrows(ConcurrentModificationException.class, stream::count);
      });
    });
  }

  @ParameterizedTest
  @CacheSpec(initialCapacity = InitialCapacity.EXCESSIVE, maximumSize = Maximum.FULL)
  void coldestFunc_closed(Eviction<Int, Int> eviction) {
    var stream = eviction.coldest(identity());
    var exception = assertThrows(IllegalStateException.class, () -> stream.forEach(e -> {}));
    assertThat(exception).hasMessageThat().isEqualTo("source already consumed or closed");
  }

  @ParameterizedTest
  @CacheSpec(initialCapacity = InitialCapacity.EXCESSIVE,
      population = Population.FULL, maximumSize = Maximum.FULL)
  void coldestFunc_closed_primedIterator(Eviction<Int, Int> eviction) {
    // The sibling above is refused by the stream's own consumed check, which works only because
    // an untouched iterator has not yet resolved the pipeline's source. One advanced inside the
    // computation has, so it would walk the policy's structures after the lock was released.
    var iterator = eviction.coldest(stream -> {
      var entries = stream.iterator();
      entries.next();
      return entries;
    });
    var exception = assertThrows(IllegalStateException.class, iterator::next);
    assertThat(exception).hasMessageThat().isEqualTo("stream has already been closed");
  }

  @ParameterizedTest
  @CacheSpec(initialCapacity = InitialCapacity.EXCESSIVE, maximumSize = Maximum.FULL)
  void coldestFunc_partial(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    var result = eviction.coldest(stream -> stream
        .limit(context.initialSize() / 2)
        .collect(toImmutableMap(Map.Entry::getKey, Map.Entry::getValue)));
    assertThat(result).hasSize(context.initialSize() / 2);
    assertThat(cache.asMap()).containsAtLeastEntriesIn(result);
    assertThat(cache).containsExactlyEntriesIn(context.original());
  }

  @ParameterizedTest
  @CacheSpec(initialCapacity = InitialCapacity.EXCESSIVE, maximumSize = Maximum.FULL)
  void coldestFunc_full(Cache<Int, Int> cache, Eviction<Int, Int> eviction) {
    var result = eviction.coldest(stream -> stream
        .collect(toImmutableMap(Map.Entry::getKey, Map.Entry::getValue)));
    assertThat(cache).containsExactlyEntriesIn(result);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, initialCapacity = InitialCapacity.EXCESSIVE,
      maximumSize = Maximum.FULL, weigher = {CacheWeigher.DISABLED, CacheWeigher.TEN},
      removalListener = {Listener.DISABLED, Listener.REJECTING})
  void coldestFunc_order(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    makeHot(cache, context.lastKey());
    var coldest = eviction.coldest(stream ->
        stream.map(Map.Entry::getKey).collect(toImmutableList()));
    assertThat(coldest).containsExactlyElementsIn(context.original().keySet()).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(population = {Population.SINGLETON, Population.PARTIAL, Population.FULL},
      initialCapacity = InitialCapacity.EXCESSIVE, maximumSize = Maximum.FULL)
  void coldestFunc_metadata(CacheContext context, Eviction<Int, Int> eviction) {
    var entries = eviction.coldest(stream -> stream.collect(toImmutableList()));
    assertThat(entries).hasSize(context.initialSize());
    for (var entry : entries) {
      assertThat(context).containsEntry(entry);
    }
  }

  @ParameterizedTest
  @CacheSpec(compute = Compute.ASYNC, population = Population.EMPTY,
      maximumSize = Maximum.UNREACHABLE, weigher = CacheWeigher.DISABLED)
  void coldestFunc_metadata_inFlightCompletion(AsyncCache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    var future = new CompletableFuture<Int>();
    cache.put(context.absentKey(), future);
    var entries = eviction.coldest(stream -> {
      // The completion's policy task waits for the eviction lock that the snapshot holds
      CompletableFuture.runAsync(() -> future.complete(context.absentValue()), executor).join();
      return stream.collect(toImmutableList());
    });
    assertThat(context).containsEntry(Iterables.getOnlyElement(entries));
  }

  @ParameterizedTest
  @CacheSpec(maximumSize = Maximum.FULL)
  void coldestWeight_unmodifiable(Eviction<Int, Int> eviction) {
    var results = eviction.coldestWeighted(Long.MAX_VALUE);
    assertThrows(UnsupportedOperationException.class, results::clear);
  }

  @ParameterizedTest
  @CacheSpec(maximumSize = Maximum.FULL)
  void coldestWeighted_negative(Eviction<Int, Int> eviction) {
    assertThrows(IllegalArgumentException.class, () -> eviction.coldestWeighted(-1));
  }

  @ParameterizedTest
  @CacheSpec(maximumSize = Maximum.FULL)
  void coldestWeighted_zero(CacheContext context, Eviction<Int, Int> eviction) {
    if (context.cacheWeigher() == CacheWeigher.ZERO) {
      assertThat(eviction.coldestWeighted(0)).isEqualTo(context.original());
    } else {
      assertThat(eviction.coldestWeighted(0)).isExhaustivelyEmpty();
    }
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      initialCapacity = InitialCapacity.EXCESSIVE, maximumSize = Maximum.FULL)
  void coldestWeighted_partial(CacheContext context, Eviction<Int, Int> eviction) {
    long weightedSize = context.original().entrySet().stream()
        .mapToLong(entry -> context.weigher().weigh(entry.getKey(), entry.getValue()))
        .limit(context.original().size() / 2)
        .sum();
    var coldest = eviction.coldestWeighted(weightedSize);
    long actualWeighedSize = coldest.entrySet().stream()
        .mapToLong(entry -> context.weigher().weigh(entry.getKey(), entry.getValue()))
        .sum();
    assertThat(coldest).hasSize(context.isZeroWeighted()
        ? context.original().size() : context.original().size() / 2);
    assertThat(actualWeighedSize).isEqualTo(weightedSize);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, initialCapacity = InitialCapacity.EXCESSIVE,
      maximumSize = Maximum.FULL, weigher = {CacheWeigher.DISABLED, CacheWeigher.TEN},
      removalListener = {Listener.DISABLED, Listener.REJECTING})
  void coldestWeighted_order(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    makeHot(cache, context.lastKey());
    var coldest = eviction.coldestWeighted(Long.MAX_VALUE).keySet();
    assertThat(coldest).containsExactlyElementsIn(context.original().keySet()).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(initialCapacity = InitialCapacity.EXCESSIVE, maximumSize = Maximum.FULL)
  void coldestWeighted_snapshot(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    var coldest = eviction.coldestWeighted(Long.MAX_VALUE);
    cache.invalidateAll();
    assertThat(coldest).containsExactlyEntriesIn(context.original());
  }

  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY,
      compute = Compute.SYNC, maximumSize = Maximum.ONE_FIFTY, weigher = CacheWeigher.VALUE,
      removalListener = Listener.MOCKITO, executor = CacheExecutor.DIRECT)
  void coldestWeighted_reorderedUpdates(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    var coldest = snapshotWhileReplayingWeight(cache, context, 1, 100, 1,
        () -> eviction.coldestWeighted(eviction.getMaximum()));
    assertThat(coldest).containsExactlyEntriesIn(cache.asMap());
  }

  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY,
      compute = Compute.SYNC, maximumSize = Maximum.UNREACHABLE, weigher = CacheWeigher.VALUE,
      removalListener = Listener.MOCKITO, executor = CacheExecutor.DIRECT)
  void coldestWeighted_reorderedUpdates_beyondIntRange(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    var coldest = snapshotWhileReplayingWeight(cache, context,
        Integer.MAX_VALUE, 1, Integer.MAX_VALUE, () -> eviction.coldestWeighted(Integer.MAX_VALUE));
    assertThat(coldest).containsExactlyEntriesIn(cache.asMap());
  }

  /* --------------- Policy: Hottest --------------- */

  @ParameterizedTest
  @CacheSpec(maximumSize = Maximum.FULL)
  void hottest_unmodifiable(Eviction<Int, Int> eviction) {
    var result = eviction.hottest(Integer.MAX_VALUE);
    assertThrows(UnsupportedOperationException.class, result::clear);
  }

  @ParameterizedTest
  @CacheSpec(maximumSize = Maximum.FULL)
  void hottest_negative(Eviction<Int, Int> eviction) {
    assertThrows(IllegalArgumentException.class, () -> eviction.hottest(-1));
  }

  @ParameterizedTest
  @CacheSpec(maximumSize = Maximum.FULL)
  void hottest_zero(Eviction<Int, Int> eviction) {
    assertThat(eviction.hottest(0)).isExhaustivelyEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      initialCapacity = InitialCapacity.EXCESSIVE, maximumSize = Maximum.FULL)
  void hottest_partial(CacheContext context, Eviction<Int, Int> eviction) {
    int count = context.original().size() / 2;
    assertThat(eviction.hottest(count)).hasSize(count);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, initialCapacity = InitialCapacity.EXCESSIVE,
      maximumSize = Maximum.FULL, removalListener = {Listener.DISABLED, Listener.REJECTING})
  void hottest_order(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    makeHot(cache, context.lastKey());
    var hottest = eviction.hottest(Integer.MAX_VALUE).keySet();
    var coldest = ImmutableList.copyOf(hottest).reverse();
    assertThat(coldest).containsExactlyElementsIn(context.original().keySet()).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(initialCapacity = InitialCapacity.EXCESSIVE, maximumSize = Maximum.FULL)
  void hottest_snapshot(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    var hottest = eviction.hottest(Integer.MAX_VALUE);
    cache.invalidateAll();
    assertThat(hottest).containsExactlyEntriesIn(context.original());
  }

  @ParameterizedTest
  @CacheSpec(initialCapacity = InitialCapacity.EXCESSIVE, maximumSize = Maximum.FULL)
  void hottestFunc_null(Eviction<Int, Int> eviction) {
    assertThrows(NullPointerException.class, () -> eviction.hottest(nullFunction()));
  }

  @ParameterizedTest
  @CacheSpec(initialCapacity = InitialCapacity.EXCESSIVE, maximumSize = Maximum.FULL)
  void hottestFunc_nullResult(Eviction<Int, Int> eviction) {
    var result = eviction.hottest(stream -> null);
    assertThat(result).isNull();
  }

  @ParameterizedTest
  @CacheSpec(initialCapacity = InitialCapacity.EXCESSIVE, maximumSize = Maximum.FULL)
  void hottestFunc_throwsException(Eviction<Int, Int> eviction) {
    var expected = new IllegalStateException();
    var actual = assertThrows(IllegalStateException.class, () ->
        eviction.hottest(stream -> { throw expected; }));
    assertThat(actual).isSameInstanceAs(expected);
  }

  @ParameterizedTest
  @CacheSpec(initialCapacity = InitialCapacity.EXCESSIVE, maximumSize = Maximum.FULL)
  void hottestFunc_concurrentModification(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    assertThrows(ConcurrentModificationException.class, () -> {
      eviction.hottest(stream -> {
        cache.put(context.absentKey(), context.absentValue());
        throw assertThrows(ConcurrentModificationException.class, stream::count);
      });
    });
  }

  @ParameterizedTest
  @CacheSpec(initialCapacity = InitialCapacity.EXCESSIVE, maximumSize = Maximum.FULL)
  void hottestFunc_closed(Eviction<Int, Int> eviction) {
    var stream = eviction.hottest(identity());
    var exception = assertThrows(IllegalStateException.class, () -> stream.forEach(e -> {}));
    assertThat(exception).hasMessageThat().isEqualTo("source already consumed or closed");
  }

  @ParameterizedTest
  @CacheSpec(initialCapacity = InitialCapacity.EXCESSIVE,
      population = Population.FULL, maximumSize = Maximum.FULL)
  void hottestFunc_closed_primedIterator(Eviction<Int, Int> eviction) {
    var iterator = eviction.hottest(stream -> {
      var entries = stream.iterator();
      entries.next();
      return entries;
    });
    var exception = assertThrows(IllegalStateException.class, iterator::next);
    assertThat(exception).hasMessageThat().isEqualTo("stream has already been closed");
  }

  @ParameterizedTest
  @CacheSpec(initialCapacity = InitialCapacity.EXCESSIVE, maximumSize = Maximum.FULL)
  void hottestFunc_partial(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    var result = eviction.hottest(stream -> stream
        .limit(context.initialSize() / 2)
        .collect(toImmutableMap(Map.Entry::getKey, Map.Entry::getValue)));
    assertThat(result).hasSize(context.initialSize() / 2);
    assertThat(cache.asMap()).containsAtLeastEntriesIn(result);
    assertThat(cache).containsExactlyEntriesIn(context.original());
  }

  @ParameterizedTest
  @CacheSpec(initialCapacity = InitialCapacity.EXCESSIVE, maximumSize = Maximum.FULL)
  void hottestFunc_full(Cache<Int, Int> cache, Eviction<Int, Int> eviction) {
    var result = eviction.hottest(stream -> stream
        .collect(toImmutableMap(Map.Entry::getKey, Map.Entry::getValue)));
    assertThat(cache).containsExactlyEntriesIn(result);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, initialCapacity = InitialCapacity.EXCESSIVE,
      maximumSize = Maximum.FULL, removalListener = {Listener.DISABLED, Listener.REJECTING})
  void hottestFunc_order(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    makeHot(cache, context.lastKey());
    var hottest = eviction.hottest(stream ->
        stream.map(Map.Entry::getKey).collect(toImmutableList()));
    var coldest = hottest.reverse();
    assertThat(coldest).containsExactlyElementsIn(context.original().keySet()).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(population = {Population.SINGLETON, Population.PARTIAL, Population.FULL},
      initialCapacity = InitialCapacity.EXCESSIVE, maximumSize = Maximum.FULL)
  void hottestFunc_metadata(CacheContext context, Eviction<Int, Int> eviction) {
    var entries = eviction.hottest(stream -> stream.collect(toImmutableList()));
    assertThat(entries).hasSize(context.initialSize());
    for (var entry : entries) {
      assertThat(context).containsEntry(entry);
    }
  }

  @ParameterizedTest
  @CacheSpec(initialCapacity = InitialCapacity.EXCESSIVE, maximumSize = Maximum.FULL)
  void hottestWeighted_snapshot(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    var hottest = eviction.hottestWeighted(Integer.MAX_VALUE);
    cache.invalidateAll();
    assertThat(hottest).containsExactlyEntriesIn(context.original());
  }

  @ParameterizedTest
  @CacheSpec(maximumSize = Maximum.FULL)
  void hottestWeighted_unmodifiable(Eviction<Int, Int> eviction) {
    var result = eviction.hottestWeighted(Long.MAX_VALUE);
    assertThrows(UnsupportedOperationException.class, result::clear);
  }

  @ParameterizedTest
  @CacheSpec(maximumSize = Maximum.FULL)
  void hottestWeighted_negative(Eviction<Int, Int> eviction) {
    assertThrows(IllegalArgumentException.class, () -> eviction.hottestWeighted(-1));
  }

  @ParameterizedTest
  @CacheSpec(maximumSize = Maximum.FULL)
  void hottestWeighted_zero(CacheContext context, Eviction<Int, Int> eviction) {
    if (context.cacheWeigher() == CacheWeigher.ZERO) {
      assertThat(eviction.hottestWeighted(0)).isEqualTo(context.original());
    } else {
      assertThat(eviction.hottestWeighted(0)).isExhaustivelyEmpty();
    }
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      initialCapacity = InitialCapacity.EXCESSIVE, maximumSize = Maximum.FULL)
  void hottestWeighted_partial(CacheContext context, Eviction<Int, Int> eviction) {
    long weightedSize = context.original().entrySet().stream()
        .mapToLong(entry -> context.weigher().weigh(entry.getKey(), entry.getValue()))
        .limit(context.original().size() / 2)
        .sum();
    var hottest = eviction.hottestWeighted(weightedSize);
    long actualWeighedSize = hottest.entrySet().stream()
        .mapToLong(entry -> context.weigher().weigh(entry.getKey(), entry.getValue()))
        .sum();
    assertThat(hottest).hasSize(context.isZeroWeighted()
        ? context.original().size() : context.original().size() / 2);
    assertThat(actualWeighedSize).isEqualTo(weightedSize);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, initialCapacity = InitialCapacity.EXCESSIVE,
      maximumSize = Maximum.FULL, removalListener = {Listener.DISABLED, Listener.REJECTING})
  void hottestWeighted_order(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    makeHot(cache, context.lastKey());
    var hottest = eviction.hottestWeighted(Long.MAX_VALUE).keySet();
    var coldest = ImmutableList.copyOf(hottest).reverse();
    assertThat(coldest).containsExactlyElementsIn(context.original().keySet()).inOrder();
  }

  /**
   * Reads the key until it is hotter than every entry that was written once, by more than a
   * collision in the frequency sketch can make up.
   */
  private static void makeHot(Cache<Int, Int> cache, Int key) {
    for (int i = 0; i < 4; i++) {
      assertThat(cache.getIfPresent(key)).isNotNull();
    }
  }

  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY,
      compute = Compute.SYNC, maximumSize = Maximum.ONE_FIFTY, weigher = CacheWeigher.VALUE,
      removalListener = Listener.MOCKITO, executor = CacheExecutor.DIRECT)
  void hottestWeighted_reorderedUpdates(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    var hottest = snapshotWhileReplayingWeight(cache, context, 1, 100, 1,
        () -> eviction.hottestWeighted(eviction.getMaximum()));
    assertThat(hottest).containsExactlyEntriesIn(cache.asMap());
  }

  @ParameterizedTest
  @CacheSpec(implementation = Implementation.Caffeine, population = Population.EMPTY,
      compute = Compute.SYNC, maximumSize = Maximum.UNREACHABLE, weigher = CacheWeigher.VALUE,
      removalListener = Listener.MOCKITO, executor = CacheExecutor.DIRECT)
  void hottestWeighted_reorderedUpdates_beyondIntRange(Cache<Int, Int> cache,
      CacheContext context, Eviction<Int, Int> eviction) {
    var hottest = snapshotWhileReplayingWeight(cache, context,
        Integer.MAX_VALUE, 1, Integer.MAX_VALUE, () -> eviction.hottestWeighted(Integer.MAX_VALUE));
    assertThat(hottest).containsExactlyEntriesIn(cache.asMap());
  }

  /**
   * Returns the snapshot taken while an entry's policy weight is one that none of its values
   * weighs. A writer replacing the {@code first} value with {@code parked} is parked by the removal
   * listener before it queues its weight change, so the policy applies the change to {@code next}
   * first.
   */
  private static Map<Int, Int> snapshotWhileReplayingWeight(Cache<Int, Int> cache,
      CacheContext context, int first, int parked, int next, Supplier<Map<Int, Int>> snapshot) {
    Int key = context.absentKey();
    Int firstValue = intern(Int.valueOf(first));
    Int parkedValue = intern(Int.valueOf(parked));
    Int nextValue = intern(Int.valueOf(next));
    cache.put(key, firstValue);

    var park = new AtomicBoolean(true);
    var arrived = new AtomicBoolean();
    var release = new AtomicBoolean();
    doAnswer(invocation -> {
      if (park.compareAndSet(true, false)) {
        arrived.set(true);
        await().untilTrue(release);
      }
      return null;
    }).when(context.removalListener()).onRemoval(any(), any(), any());

    var writer = CompletableFuture.runAsync(() -> cache.put(key, parkedValue), executor);
    await().untilTrue(arrived);
    cache.put(key, nextValue);
    try {
      return snapshot.get();
    } finally {
      release.set(true);
      writer.join();
    }
  }

  /** Adds ten entries that weigh 10 each and returns them. */
  private static Map<Int, Int> putOthers(Cache<Int, Int> cache) {
    var others = new HashMap<Int, Int>();
    for (int i = 0; i < 10; i++) {
      others.put(Int.valueOf(i), Int.valueOf(10));
    }
    cache.putAll(others);
    return others;
  }

  /**
   * Parks the writer that notifies the removal of {@code value} for {@code cause}, which it does
   * before it queues the task for its write, until {@code release} is set.
   */
  private static void parkOnRemoval(CacheContext context, Int value,
      RemovalCause cause, AtomicBoolean arrived, AtomicBoolean release) {
    doAnswer(invocation -> {
      if ((invocation.<RemovalCause>getArgument(2) == cause)
          && value.equals(invocation.getArgument(1))) {
        arrived.set(true);
        await().untilTrue(release);
      }
      return null;
    }).when(context.removalListener()).onRemoval(any(), any(), any());
  }

  /**
   * Holds the eviction lock in a policy snapshot, so that writes leave their tasks buffered, and
   * returns the action that releases it.
   */
  private static Runnable holdEvictionLock(Eviction<Int, Int> eviction) {
    var held = new AtomicBoolean();
    var release = new AtomicBoolean();
    var snapshot = CompletableFuture.supplyAsync(() -> eviction.coldest(entries -> {
      held.set(true);
      await().untilTrue(release);
      return true;
    }), executor);
    await().untilTrue(held);
    return () -> {
      release.set(true);
      snapshot.join();
    };
  }
}
