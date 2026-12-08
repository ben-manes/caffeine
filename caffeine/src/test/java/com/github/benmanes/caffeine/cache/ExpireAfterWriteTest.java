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
import static com.github.benmanes.caffeine.cache.CacheContextSubject.assertThat;
import static com.github.benmanes.caffeine.cache.CacheSpec.Expiration.AFTER_WRITE;
import static com.github.benmanes.caffeine.cache.CacheSpec.Expiration.VARIABLE;
import static com.github.benmanes.caffeine.cache.CacheSubject.assertThat;
import static com.github.benmanes.caffeine.cache.RemovalCause.EXPIRED;
import static com.github.benmanes.caffeine.testing.Awaits.await;
import static com.github.benmanes.caffeine.testing.CollectionSubject.assertThat;
import static com.github.benmanes.caffeine.testing.FutureSubject.assertThat;
import static com.github.benmanes.caffeine.testing.MapSubject.assertThat;
import static com.github.benmanes.caffeine.testing.Nullness.nullFunction;
import static com.github.benmanes.caffeine.testing.Threads.executor;
import static com.google.common.base.Functions.identity;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static com.google.common.truth.Truth.assertThat;
import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.slf4j.event.Level.TRACE;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import org.junit.jupiter.params.ParameterizedTest;

import com.github.benmanes.caffeine.cache.CacheSpec.CacheExpiry;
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
import com.github.benmanes.caffeine.cache.Policy.FixedExpiration;
import com.github.benmanes.caffeine.testing.Int;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Maps;
import com.google.common.collect.Range;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * The test cases for caches that support the expire-after-write (time-to-live) policy.
 *
 * @author ben.manes@gmail.com (Ben Manes)
 */
@CheckMaxLogLevel(TRACE)
final class ExpireAfterWriteTest {

  /* --------------- Cache --------------- */

  @ParameterizedTest
  @CacheSpec(mustExpireWithAnyOf = { AFTER_WRITE, VARIABLE },
      expireAfterWrite = { Expire.DISABLED, Expire.ONE_MINUTE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.WRITE }, expiryTime = Expire.ONE_MINUTE,
      population = { Population.PARTIAL, Population.FULL })
  void getIfPresent(Cache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));
    var value = cache.getIfPresent(context.firstKey());
    assertThat(value).isEqualTo(context.original().get(context.firstKey()));

    context.ticker().advance(Duration.ofSeconds(45));
    assertThat(cache.getIfPresent(context.firstKey())).isNull();

    cache.cleanUp();
    assertThat(cache).isEmpty();
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.PARTIAL, Population.FULL },
      mustExpireWithAnyOf = { AFTER_WRITE, VARIABLE },
      expireAfterWrite = { Expire.DISABLED, Expire.ONE_MINUTE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.WRITE }, expiryTime = Expire.ONE_MINUTE)
  void get(Cache<Int, Int> cache, CacheContext context) {
    Function<Int, Int> mappingFunction = key -> requireNonNull(context.original().get(key));
    context.ticker().advance(Duration.ofSeconds(30));
    var value = cache.get(context.firstKey(), mappingFunction);
    assertThat(value).isEqualTo(context.original().get(context.firstKey()));

    context.ticker().advance(Duration.ofSeconds(45));
    var recreated = cache.get(context.lastKey(), mappingFunction);
    assertThat(recreated).isEqualTo(context.lastKey().negate());

    cache.cleanUp();
    assertThat(cache).hasSize(1);
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.PARTIAL, Population.FULL },
      mustExpireWithAnyOf = { AFTER_WRITE, VARIABLE },
      expireAfterWrite = { Expire.DISABLED, Expire.ONE_MINUTE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.WRITE }, expiryTime = Expire.ONE_MINUTE)
  void getAllPresent(Cache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));
    var results = cache.getAllPresent(context.firstMiddleLastKeys());
    assertThat(results).containsExactlyEntriesIn(Maps.filterKeys(
        context.original(), context.firstMiddleLastKeys()::contains));

    context.ticker().advance(Duration.ofSeconds(45));
    assertThat(cache.getAllPresent(context.firstMiddleLastKeys())).isExhaustivelyEmpty();

    cache.cleanUp();
    assertThat(cache).isEmpty();
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.PARTIAL, Population.FULL },
      mustExpireWithAnyOf = { AFTER_WRITE, VARIABLE },
      expireAfterWrite = { Expire.DISABLED, Expire.ONE_MINUTE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.WRITE }, expiryTime = Expire.ONE_MINUTE)
  void getAll(Cache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));
    var result1 = cache.getAll(List.of(context.firstKey(), context.absentKey()),
        keys -> Maps.toMap(keys, identity()));
    assertThat(result1).containsExactly(
        context.firstKey(), context.firstKey().negate(), context.absentKey(), context.absentKey());

    context.ticker().advance(Duration.ofSeconds(45));
    cache.cleanUp();
    var result2 = cache.getAll(List.of(context.firstKey(), context.absentKey()),
        keys -> Maps.toMap(keys, identity()));
    assertThat(result2).containsExactly(
        context.firstKey(), context.firstKey(), context.absentKey(), context.absentKey());
    assertThat(cache).hasSize(2);

    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  /* --------------- LoadingCache --------------- */

  @ParameterizedTest
  @CacheSpec(population = { Population.PARTIAL, Population.FULL },
      mustExpireWithAnyOf = { AFTER_WRITE, VARIABLE },
      expireAfterWrite = { Expire.DISABLED, Expire.ONE_MINUTE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.WRITE }, expiryTime = Expire.ONE_MINUTE)
  void get_loading(LoadingCache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));
    assertThat(cache.get(context.firstKey())).isEqualTo(context.original().get(context.firstKey()));
    assertThat(cache.get(context.absentKey())).isEqualTo(context.absentKey().negate());
    context.ticker().advance(Duration.ofSeconds(45));

    cache.cleanUp();
    assertThat(cache).hasSize(1);
    assertThat(cache).containsEntry(context.absentKey(), context.absentKey().negate());
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.PARTIAL, Population.FULL },
      mustExpireWithAnyOf = { AFTER_WRITE, VARIABLE },
      expireAfterWrite = { Expire.DISABLED, Expire.ONE_MINUTE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.WRITE }, expiryTime = Expire.ONE_MINUTE,
      loader = {Loader.IDENTITY, Loader.BULK_IDENTITY})
  void getAll_loading(LoadingCache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));
    assertThat(cache.getAll(List.of(context.firstKey(), context.absentKey())))
        .containsExactly(context.firstKey(), context.firstKey().negate(),
            context.absentKey(), context.absentKey());

    context.ticker().advance(Duration.ofSeconds(45));
    cache.cleanUp();

    assertThat(cache.getAll(List.of(context.firstKey(), context.absentKey())))
        .containsExactly(context.firstKey(), context.firstKey(),
            context.absentKey(), context.absentKey());
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
    assertThat(cache).hasSize(2);
  }

  /* --------------- AsyncCache --------------- */

  @ParameterizedTest
  @CacheSpec(population = { Population.PARTIAL, Population.FULL },
      mustExpireWithAnyOf = { AFTER_WRITE, VARIABLE },
      expireAfterWrite = { Expire.DISABLED, Expire.ONE_MINUTE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.WRITE }, expiryTime = Expire.ONE_MINUTE)
  void getIfPresent(AsyncCache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));
    assertThat(cache.getIfPresent(context.firstKey()))
        .succeedsWith(context.original().get(context.firstKey()));
    context.ticker().advance(Duration.ofSeconds(45));
    assertThat(cache).doesNotContainKey(context.firstKey());
    assertThat(cache).doesNotContainKey(context.lastKey());

    context.cleanUp();
    assertThat(cache).isEmpty();
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expireAfterWrite = Expire.ONE_MINUTE)
  void getAll_earlyProxyCompletion_datesBulkValue(
      AsyncCache<Int, Int> cache, CacheContext context) {
    // A proxy that a caller completed early, then read, is dated when the bulk load obtrudes its
    // own value onto it
    var bulk = new CompletableFuture<Map<Int, Int>>();
    var result = cache.getAll(List.of(context.absentKey()), (keys, executor) -> bulk);
    var proxy = requireNonNull(cache.asMap().get(context.absentKey()));
    proxy.complete(context.absentKey());
    assertThat(cache.synchronous().getIfPresent(context.absentKey()))
        .isEqualTo(context.absentKey());

    context.ticker().advance(Duration.ofSeconds(45));
    bulk.complete(Map.of(context.absentKey(), context.absentValue()));
    assertThat(result).succeedsWith(Map.of(context.absentKey(), context.absentValue()));

    context.ticker().advance(Duration.ofSeconds(30));
    assertThat(cache.synchronous().getIfPresent(context.absentKey()))
        .isEqualTo(context.absentValue());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, implementation = Implementation.Caffeine,
      compute = Compute.ASYNC, keys = ReferenceType.STRONG, values = ReferenceType.STRONG,
      stats = Stats.DISABLED, maximumSize = {Maximum.DISABLED, Maximum.UNREACHABLE},
      weigher = CacheWeigher.DISABLED, loader = Loader.DISABLED,
      removalListener = Listener.CONSUMING, evictionListener = Listener.DISABLED,
      expiry = CacheExpiry.DISABLED, expireAfterAccess = Expire.DISABLED,
      expireAfterWrite = Expire.ONE_MINUTE, refreshAfterWrite = Expire.DISABLED,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX,
          StartTime.ONE_MINUTE_BEFORE_ZERO})
  void getAll_earlyProxyCompletion_expiresEntriesBehind(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var keys = context.absentKeys().iterator();
    Int k1 = keys.next();
    Int k2 = keys.next();
    Int k3 = keys.next();
    var bulk = new CompletableFuture<Map<Int, Int>>();
    var result = cache.getAll(List.of(k1, k2), (keysToLoad, executor) -> bulk);

    // A proxy that its caller completed stays undated until the bulk load fills it, and the
    // sibling proxy in flight behind it keeps the scan from moving it for an expired successor
    requireNonNull(cache.asMap().get(k1)).complete(k1);
    assertThat(cache.synchronous().policy().expireAfterWrite().orElseThrow().ageOf(k1))
        .isEmpty();
    cache.put(k3, k3.toFuture());
    context.ticker().advance(Duration.ofMinutes(1));
    cache.synchronous().cleanUp();
    assertThat(cache.synchronous().estimatedSize()).isEqualTo(2);
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(Map.of(k3, k3)).exclusively();

    bulk.complete(Map.of(k1, k1, k2, k2));
    assertThat(result).succeedsWith(Map.of(k1, k1, k2, k2));
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, implementation = Implementation.Caffeine,
      compute = Compute.ASYNC, keys = ReferenceType.STRONG, values = ReferenceType.STRONG,
      stats = Stats.DISABLED, maximumSize = {Maximum.DISABLED, Maximum.UNREACHABLE},
      weigher = CacheWeigher.DISABLED, loader = Loader.DISABLED,
      removalListener = Listener.CONSUMING, evictionListener = Listener.DISABLED,
      expiry = CacheExpiry.DISABLED, expireAfterAccess = Expire.DISABLED,
      expireAfterWrite = Expire.ONE_MINUTE, refreshAfterWrite = Expire.DISABLED,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX,
          StartTime.ONE_MINUTE_BEFORE_ZERO})
  void cleanUp_asyncCompletion_doesNotExitEarly(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var keys = context.absentKeys().iterator();
    Int k0 = keys.next();
    Int k1 = keys.next();
    Int k2 = keys.next();
    Int k3 = keys.next();
    var f1 = new CompletableFuture<Int>();
    var f3 = new CompletableFuture<Int>();

    // Pending k3 is as fresh as k1, so k1 is not passed over for being fresher than the tail
    cache.put(k0, k0.toFuture());
    cache.put(k1, f1);
    cache.put(k2, k2.toFuture());
    cache.put(k3, f3);
    cache.synchronous().cleanUp();

    context.ticker().advance(Duration.ofMinutes(1));
    // Dependents run newest first, so this stage sees k1 before the completion handler dates it
    var hook = f1.thenRun(() -> {
      assertThat(cache.synchronous().policy().expireAfterWrite().orElseThrow().ageOf(k1))
          .isEmpty();
      cache.synchronous().cleanUp();
      assertThat(cache.synchronous().estimatedSize()).isEqualTo(2);
      assertThat(context).notifications().withCause(EXPIRED)
          .contains(Map.of(k0, k0, k2, k2)).exclusively();
    });
    var completion = CompletableFuture.runAsync(() -> f1.complete(k1), executor);
    await().until(completion::isDone);
    assertThat(hook).succeedsWithNull();

    cache.synchronous().cleanUp();
    assertThat(cache.synchronous().getIfPresent(k1)).isEqualTo(k1);
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(Map.of(k0, k0, k2, k2)).exclusively();
    f3.complete(k3);
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, implementation = Implementation.Caffeine,
      compute = Compute.ASYNC, keys = ReferenceType.STRONG, values = ReferenceType.STRONG,
      stats = Stats.DISABLED, maximumSize = {Maximum.DISABLED, Maximum.UNREACHABLE},
      weigher = CacheWeigher.DISABLED, loader = Loader.DISABLED,
      removalListener = Listener.CONSUMING, evictionListener = Listener.DISABLED,
      expiry = CacheExpiry.DISABLED, expireAfterAccess = Expire.DISABLED,
      expireAfterWrite = Expire.ONE_MINUTE, refreshAfterWrite = Expire.DISABLED,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX,
          StartTime.ONE_MINUTE_BEFORE_ZERO})
  void cleanUp_asyncCompletion_consecutivePending_doesNotExitEarly(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var keys = context.absentKeys().iterator();
    Int k0 = keys.next();
    Int k1 = keys.next();
    Int k2 = keys.next();
    Int k3 = keys.next();
    Int k4 = keys.next();
    var f1 = new CompletableFuture<Int>();
    var f2 = new CompletableFuture<Int>();
    cache.put(k0, k0.toFuture());
    cache.put(k1, f1);
    cache.put(k2, f2);
    cache.put(k3, k3.toFuture());
    context.ticker().advance(Duration.ofSeconds(30));
    cache.put(k4, k4.toFuture());
    cache.synchronous().cleanUp();

    context.ticker().advance(Duration.ofSeconds(30));
    // Rotating past completing k1 and still-pending k2 must reach expired k3 before live k4
    var hook = f1.thenRun(() -> {
      assertThat(cache.synchronous().policy().expireAfterWrite().orElseThrow().ageOf(k1))
          .isEmpty();
      cache.synchronous().cleanUp();
      assertThat(cache.synchronous().estimatedSize()).isEqualTo(3);
      assertThat(cache.synchronous().policy().getIfPresentQuietly(k4)).isEqualTo(k4);
      assertThat(context).notifications().withCause(EXPIRED)
          .contains(Map.of(k0, k0, k3, k3)).exclusively();
    });
    var completion = CompletableFuture.runAsync(() -> f1.complete(k1), executor);
    await().until(completion::isDone);
    assertThat(hook).succeedsWithNull();

    cache.synchronous().cleanUp();
    assertThat(cache.synchronous().getIfPresent(k1)).isEqualTo(k1);
    assertThat(cache.synchronous().getIfPresent(k4)).isEqualTo(k4);
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(Map.of(k0, k0, k3, k3)).exclusively();
    f2.complete(k2);
  }

  /* --------------- Map --------------- */

  @ParameterizedTest
  @CacheSpec(population = Population.FULL,
      mustExpireWithAnyOf = { AFTER_WRITE, VARIABLE },
      expireAfterWrite = { Expire.DISABLED, Expire.ONE_MINUTE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.WRITE }, expiryTime = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void putIfAbsent(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));
    assertThat(map.putIfAbsent(context.firstKey(), context.absentValue())).isNotNull();

    context.ticker().advance(Duration.ofSeconds(30));
    assertThat(map.putIfAbsent(context.lastKey(), context.absentValue())).isNull();

    assertThat(map).hasSize(1);
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expireAfterWrite = Expire.ONE_MINUTE)
  void computeIfAbsent_async_incomplete(AsyncCache<Int, Int> cache, CacheContext context) {
    Int key = context.absentKey();
    cache.put(key, CompletableFuture.completedFuture(context.absentValue()));
    context.ticker().advance(Duration.ofMinutes(2));

    // Recomputing the expired entry stores the in-flight future, which receives ASYNC_EXPIRY.
    var future = new CompletableFuture<Int>();
    var result = cache.asMap().computeIfAbsent(key, k -> future);
    assertThat(result).isSameInstanceAs(future);

    future.complete(context.absentValue());
    assertThat(result).succeedsWith(context.absentValue());
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(key, context.absentValue()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.SINGLETON, compute = Compute.SYNC,
      mustExpireWithAnyOf = { AFTER_WRITE, VARIABLE },
      expireAfterWrite = { Expire.DISABLED, Expire.ONE_MINUTE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.WRITE }, expiryTime = Expire.ONE_MINUTE)
  void compute_sameInstance(Map<Int, Int> map, CacheContext context) {
    Int value = context.original().get(context.firstKey());
    context.ticker().advance(Duration.ofSeconds(30));
    assertThat(map.compute(context.firstKey(), (key, oldValue) -> value)).isSameInstanceAs(value);

    // The same-instance return still resets the write time, so the entry has not expired.
    context.ticker().advance(Duration.ofSeconds(45));
    assertThat(map).containsEntry(context.firstKey(), value);
    assertThat(map).hasSize(1);
    assertThat(context).removalNotifications().isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.SINGLETON,
      mustExpireWithAnyOf = { AFTER_WRITE, VARIABLE },
      expireAfterWrite = { Expire.DISABLED, Expire.ONE_MINUTE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.WRITE }, expiryTime = Expire.ONE_MINUTE)
  void merge_sameInstance(Map<Int, Int> map, CacheContext context) {
    Int value = context.original().get(context.firstKey());
    context.ticker().advance(Duration.ofSeconds(30));
    assertThat(map.merge(context.firstKey(), context.absentValue(),
        (oldValue, v) -> value)).isSameInstanceAs(value);

    // The same-instance return is a setter no-op but still resets the write time (matching the
    // synchronous cache), so the entry has not expired. The async view must not freeze it.
    context.ticker().advance(Duration.ofSeconds(45));
    assertThat(map).containsEntry(context.firstKey(), value);
    assertThat(map).hasSize(1);
    assertThat(context).removalNotifications().isEmpty();
  }

  /* --------------- Policy --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expireAfterWrite = Expire.ONE_MINUTE)
  void getIfPresentQuietly(Cache<Int, Int> cache, CacheContext context,
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    var original = expireAfterWrite.ageOf(context.firstKey()).orElseThrow();
    var advancement = Duration.ofSeconds(30);
    context.ticker().advance(advancement);
    assertThat(cache.policy().getIfPresentQuietly(context.firstKey()))
        .isEqualTo(context.original().get(context.firstKey()));
    var current = expireAfterWrite.ageOf(context.firstKey()).orElseThrow();
    assertThat(current.minus(advancement)).isEqualTo(original);
  }

  @ParameterizedTest
  @CacheSpec(mustExpireWithAnyOf = AFTER_WRITE, expireAfterWrite = Expire.ONE_MINUTE)
  void getExpiresAfter(@ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    assertThat(expireAfterWrite.getExpiresAfter(TimeUnit.MINUTES)).isEqualTo(1);
  }

  @ParameterizedTest
  @CacheSpec(mustExpireWithAnyOf = AFTER_WRITE, expireAfterWrite = Expire.ONE_MINUTE)
  void getExpiresAfter_duration(
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    assertThat(expireAfterWrite.getExpiresAfter()).isEqualTo(Duration.ofMinutes(1));
  }

  @ParameterizedTest
  @CacheSpec(expireAfterWrite = Expire.ONE_MINUTE)
  void setExpiresAfter_negative(
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    assertThrows(IllegalArgumentException.class, () ->
        expireAfterWrite.setExpiresAfter(Duration.ofMinutes(-2)));
  }

  @ParameterizedTest
  @CacheSpec(expireAfterWrite = Expire.ONE_MINUTE)
  void setExpiresAfter_excessive(
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    expireAfterWrite.setExpiresAfter(ChronoUnit.FOREVER.getDuration());
    assertThat(expireAfterWrite.getExpiresAfter(TimeUnit.NANOSECONDS)).isEqualTo(Long.MAX_VALUE);
  }

  @ParameterizedTest
  @SuppressWarnings("PreferJavaTimeOverload")
  @CacheSpec(expireAfterWrite = Expire.ONE_MINUTE)
  void setExpiresAfter(Cache<Int, Int> cache, CacheContext context,
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    expireAfterWrite.setExpiresAfter(2, TimeUnit.MINUTES);
    assertThat(expireAfterWrite.getExpiresAfter(TimeUnit.MINUTES)).isEqualTo(2);

    context.ticker().advance(Duration.ofSeconds(90));
    cache.cleanUp();
    assertThat(cache).hasSize(context.initialSize());
  }

  @ParameterizedTest
  @CacheSpec(expireAfterWrite = Expire.ONE_MINUTE)
  void setExpiresAfter_duration(Cache<Int, Int> cache, CacheContext context,
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    expireAfterWrite.setExpiresAfter(Duration.ofMinutes(2));
    assertThat(expireAfterWrite.getExpiresAfter()).isEqualTo(Duration.ofMinutes(2));

    context.ticker().advance(Duration.ofSeconds(90));
    cache.cleanUp();
    assertThat(cache).hasSize(context.initialSize());
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      expireAfterWrite = Expire.ONE_MINUTE)
  void ageOf(CacheContext context,
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    assertThat(expireAfterWrite.ageOf(context.firstKey(), TimeUnit.SECONDS)).hasValue(0);
    context.ticker().advance(Duration.ofSeconds(30));
    assertThat(expireAfterWrite.ageOf(context.firstKey(), TimeUnit.SECONDS)).hasValue(30);
    context.ticker().advance(Duration.ofSeconds(45));
    assertThat(expireAfterWrite.ageOf(context.firstKey(), TimeUnit.SECONDS)).isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      expireAfterWrite = Expire.ONE_MINUTE)
  void ageOf_duration(CacheContext context,
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    // Truncated to seconds to ignore the LSB (nanosecond) used for refreshAfterWrite's lock
    assertThat(expireAfterWrite.ageOf(context.firstKey()).orElseThrow().toSeconds()).isEqualTo(0);
    context.ticker().advance(Duration.ofSeconds(30));
    assertThat(expireAfterWrite.ageOf(context.firstKey()).orElseThrow().toSeconds()).isEqualTo(30);
    context.ticker().advance(Duration.ofSeconds(45));
    assertThat(expireAfterWrite.ageOf(context.firstKey())).isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(expireAfterWrite = Expire.ONE_MINUTE)
  void ageOf_absent(CacheContext context,
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    assertThat(expireAfterWrite.ageOf(context.absentKey())).isEmpty();
    assertThat(expireAfterWrite.ageOf(context.absentKey(), TimeUnit.SECONDS)).isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expireAfterWrite = Expire.ONE_MINUTE,
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS })
  void ageOf_expired(Cache<Int, Int> cache, CacheContext context,
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    cache.put(context.absentKey(), context.absentValue());
    context.ticker().advance(Duration.ofMinutes(2));
    assertThat(expireAfterWrite.ageOf(context.absentKey(), TimeUnit.SECONDS)).isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expireAfterWrite = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX,
          StartTime.ONE_MINUTE_BEFORE_ZERO})
  void ageOf_async(AsyncCache<Int, Int> cache,
      CacheContext context, @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    var future = new CompletableFuture<Int>();
    cache.put(context.absentKey(), future);
    assertThat(expireAfterWrite.ageOf(context.absentKey())).isEmpty();
    assertThat(expireAfterWrite.ageOf(context.absentKey(), TimeUnit.SECONDS)).isEmpty();

    context.ticker().advance(Duration.ofSeconds(45));
    future.complete(context.absentValue());
    context.ticker().advance(Duration.ofSeconds(30));
    assertThat(expireAfterWrite.ageOf(context.absentKey()).orElseThrow())
        .isIn(Range.closed(Duration.ofSeconds(30), Duration.ofSeconds(31)));
    assertThat(expireAfterWrite.ageOf(context.absentKey(), TimeUnit.SECONDS)).hasValue(30);
  }

  @ParameterizedTest
  @SuppressFBWarnings("AFBR_ABNORMAL_FINALLY_BLOCK_RETURN")
  @CacheSpec(population = Population.EMPTY, expireAfterWrite = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX,
          StartTime.ONE_MINUTE_BEFORE_ZERO})
  void ageOf_async_pendingCompletion(AsyncCache<Int, Int> cache, CacheContext context,
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) throws Exception {
    var future = new CompletableFuture<Int>();
    cache.put(context.absentKey(), future);
    var localCache = (BoundedLocalCache<Int, CompletableFuture<Int>>)
        ((LocalAsyncCache<Int, Int>) cache).cache();
    var node = requireNonNull(localCache.data.get(
        localCache.nodeFactory.newLookupKey(context.absentKey())));
    var completion = new FutureTask<>(() -> future.complete(context.absentValue()));

    context.ticker().advance(Duration.ofSeconds(45));
    try {
      synchronized (node) {
        executor.execute(completion);
        await().until(future::isDone);
        // The value is ready, but its timestamps cannot be finalized until the monitor is released.
        assertThat(completion.isDone()).isFalse();
        assertThat(expireAfterWrite.ageOf(context.absentKey())).isEmpty();
        assertThat(expireAfterWrite.ageOf(context.absentKey(), TimeUnit.SECONDS)).isEmpty();
      }
    } finally {
      await().until(completion::isDone);
      assertThat(completion.get()).isTrue();
    }
    context.ticker().advance(Duration.ofSeconds(30));
    assertThat(expireAfterWrite.ageOf(context.absentKey()).orElseThrow())
        .isIn(Range.closed(Duration.ofSeconds(30), Duration.ofSeconds(31)));
    assertThat(expireAfterWrite.ageOf(context.absentKey(), TimeUnit.SECONDS)).hasValue(30);
  }

  /* --------------- Policy: oldest --------------- */

  @ParameterizedTest
  @CacheSpec(expireAfterWrite = Expire.ONE_MINUTE)
  void oldest_unmodifiable(@ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    var results = expireAfterWrite.oldest(Integer.MAX_VALUE);
    assertThrows(UnsupportedOperationException.class, results::clear);
  }

  @ParameterizedTest
  @CacheSpec(expireAfterWrite = Expire.ONE_MINUTE)
  void oldest_negative(@ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    assertThrows(IllegalArgumentException.class, () -> expireAfterWrite.oldest(-1));
  }

  @ParameterizedTest
  @CacheSpec(expireAfterWrite = Expire.ONE_MINUTE)
  void oldest_zero(@ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    assertThat(expireAfterWrite.oldest(0)).isExhaustivelyEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expireAfterWrite = Expire.ONE_MINUTE)
  void oldest_partial(CacheContext context,
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    int count = context.original().size() / 2;
    assertThat(expireAfterWrite.oldest(count)).hasSize(count);
  }

  @ParameterizedTest
  @CacheSpec(population = {Population.PARTIAL, Population.FULL},
      removalListener = { Listener.DISABLED, Listener.REJECTING },
      expireAfterWrite = Expire.ONE_MINUTE)
  void oldest_order(CacheContext context,
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    var oldest = expireAfterWrite.oldest(Integer.MAX_VALUE);
    assertThat(oldest.keySet()).containsExactlyElementsIn(context.original().keySet()).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(expireAfterWrite = Expire.ONE_MINUTE)
  void oldest_snapshot(Cache<Int, Int> cache, CacheContext context,
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    var oldest = expireAfterWrite.oldest(Integer.MAX_VALUE);
    cache.invalidateAll();
    assertThat(oldest).containsExactlyEntriesIn(context.original());
  }

  @ParameterizedTest
  @CacheSpec(expireAfterWrite = Expire.ONE_MINUTE)
  void oldestFunc_null(@ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    assertThrows(NullPointerException.class, () -> expireAfterWrite.oldest(nullFunction()));
  }

  @ParameterizedTest
  @CacheSpec(expireAfterWrite = Expire.ONE_MINUTE)
  void oldestFunc_nullResult(@ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    var result = expireAfterWrite.oldest(stream -> null);
    assertThat(result).isNull();
  }

  @ParameterizedTest
  @CacheSpec(expireAfterWrite = Expire.ONE_MINUTE)
  void oldestFunc_throwsException(
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    var expected = new IllegalStateException();
    var actual = assertThrows(IllegalStateException.class, () ->
        expireAfterWrite.oldest(stream -> { throw expected; }));
    assertThat(actual).isSameInstanceAs(expected);
  }

  @ParameterizedTest
  @CacheSpec(expireAfterWrite = Expire.ONE_MINUTE)
  void oldestFunc_concurrentModification(Cache<Int, Int> cache,
      CacheContext context, @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    assertThrows(ConcurrentModificationException.class, () -> {
      expireAfterWrite.oldest(stream -> {
        cache.put(context.absentKey(), context.absentValue());
        throw assertThrows(ConcurrentModificationException.class, stream::count);
      });
    });
  }

  @ParameterizedTest
  @CacheSpec(expireAfterWrite = Expire.ONE_MINUTE)
  void oldestFunc_closed(@ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    var stream = expireAfterWrite.oldest(identity());
    var exception = assertThrows(IllegalStateException.class, () -> stream.forEach(e -> {}));
    assertThat(exception).hasMessageThat().isEqualTo("source already consumed or closed");
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expireAfterWrite = Expire.ONE_MINUTE)
  void oldestFunc_closed_primedIterator(
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    var iterator = expireAfterWrite.oldest(stream -> {
      var entries = stream.iterator();
      entries.next();
      return entries;
    });
    var exception = assertThrows(IllegalStateException.class, iterator::next);
    assertThat(exception).hasMessageThat().isEqualTo("stream has already been closed");
  }

  @ParameterizedTest
  @CacheSpec(expireAfterWrite = Expire.ONE_MINUTE)
  void oldestFunc_partial(Cache<Int, Int> cache,
      CacheContext context, @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    var result = expireAfterWrite.oldest(stream -> stream
        .limit(context.initialSize() / 2)
        .collect(toImmutableMap(Map.Entry::getKey, Map.Entry::getValue)));
    assertThat(result).hasSize(context.initialSize() / 2);
    assertThat(cache.asMap()).containsAtLeastEntriesIn(result);
    assertThat(cache).containsExactlyEntriesIn(context.original());
  }

  @ParameterizedTest
  @CacheSpec(expireAfterWrite = Expire.ONE_MINUTE)
  void oldestFunc_full(Cache<Int, Int> cache,
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    var result = expireAfterWrite.oldest(stream -> stream
        .collect(toImmutableMap(Map.Entry::getKey, Map.Entry::getValue)));
    assertThat(cache).containsExactlyEntriesIn(result);
  }

  @ParameterizedTest
  @CacheSpec(population = {Population.PARTIAL, Population.FULL},
      removalListener = { Listener.DISABLED, Listener.REJECTING },
      expireAfterWrite = Expire.ONE_MINUTE)
  void oldestFunc_order(CacheContext context,
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    var oldest = expireAfterWrite.oldest(stream -> stream.map(Map.Entry::getKey)
        .collect(toImmutableList()));
    assertThat(oldest).containsExactlyElementsIn(context.original().keySet()).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(population = {Population.PARTIAL, Population.FULL},
      expireAfterWrite = Expire.ONE_MINUTE,
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE})
  void oldestFunc_metadata(CacheContext context,
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    context.ticker().advance(Duration.ofSeconds(30));
    var entries = expireAfterWrite.oldest(stream -> stream.collect(toImmutableList()));
    assertThat(entries).hasSize(context.initialSize());
    for (var entry : entries) {
      assertThat(context).containsEntry(entry);
    }
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expireAfterWrite = Expire.ONE_MINUTE)
  void oldestFunc_metadata_expiresInTraversal(CacheContext context,
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    context.ticker().setAutoIncrementStep(Duration.ofSeconds(30));
    var entries = expireAfterWrite.oldest(stream -> stream.collect(toImmutableList()));
    assertThat(context.cache()).hasSize(context.initialSize());
    assertThat(entries).hasSize(1);
  }

  /* --------------- Policy: youngest --------------- */

  @ParameterizedTest
  @CacheSpec(expireAfterWrite = Expire.ONE_MINUTE)
  void youngest_unmodifiable(@ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    var results = expireAfterWrite.youngest(Integer.MAX_VALUE);
    assertThrows(UnsupportedOperationException.class, results::clear);
  }

  @ParameterizedTest
  @CacheSpec(expireAfterWrite = Expire.ONE_MINUTE)
  void youngest_negative(@ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    assertThrows(IllegalArgumentException.class, () -> expireAfterWrite.youngest(-1));
  }

  @ParameterizedTest
  @CacheSpec(expireAfterWrite = Expire.ONE_MINUTE)
  void youngest_zero(@ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    assertThat(expireAfterWrite.youngest(0)).isExhaustivelyEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expireAfterWrite = Expire.ONE_MINUTE)
  void youngest_partial(CacheContext context,
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    int count = context.original().size() / 2;
    assertThat(expireAfterWrite.youngest(count)).hasSize(count);
  }

  @ParameterizedTest
  @CacheSpec(population = {Population.PARTIAL, Population.FULL},
      removalListener = { Listener.DISABLED, Listener.REJECTING },
      expireAfterWrite = Expire.ONE_MINUTE)
  void youngest_order(CacheContext context,
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    var youngest = expireAfterWrite.youngest(Integer.MAX_VALUE);
    var expected = ImmutableList.copyOf(context.original().keySet()).reverse();
    assertThat(youngest.keySet()).containsExactlyElementsIn(expected).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(expireAfterWrite = Expire.ONE_MINUTE)
  void youngest_snapshot(Cache<Int, Int> cache, CacheContext context,
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    var youngest = expireAfterWrite.youngest(Integer.MAX_VALUE);
    cache.invalidateAll();
    assertThat(youngest).containsExactlyEntriesIn(context.original());
  }

  @ParameterizedTest
  @CacheSpec(expireAfterWrite = Expire.ONE_MINUTE)
  void youngestFunc_null(@ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    assertThrows(NullPointerException.class, () -> expireAfterWrite.youngest(nullFunction()));
  }

  @ParameterizedTest
  @CacheSpec(expireAfterWrite = Expire.ONE_MINUTE)
  void youngestFunc_nullResult(
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    var result = expireAfterWrite.youngest(stream -> null);
    assertThat(result).isNull();
  }

  @ParameterizedTest
  @CacheSpec(expireAfterWrite = Expire.ONE_MINUTE)
  void youngestFunc_throwsException(
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    var expected = new IllegalStateException();
    var actual = assertThrows(IllegalStateException.class, () ->
        expireAfterWrite.youngest(stream -> { throw expected; }));
    assertThat(actual).isSameInstanceAs(expected);
  }

  @ParameterizedTest
  @CacheSpec(expireAfterWrite = Expire.ONE_MINUTE)
  void youngestFunc_concurrentModification(Cache<Int, Int> cache,
      CacheContext context, @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    assertThrows(ConcurrentModificationException.class, () -> {
      expireAfterWrite.youngest(stream -> {
        cache.put(context.absentKey(), context.absentValue());
        throw assertThrows(ConcurrentModificationException.class, stream::count);
      });
    });
  }

  @ParameterizedTest
  @CacheSpec(expireAfterWrite = Expire.ONE_MINUTE)
  void youngestFunc_closed(@ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    var stream = expireAfterWrite.youngest(identity());
    var exception = assertThrows(IllegalStateException.class, () -> stream.forEach(e -> {}));
    assertThat(exception).hasMessageThat().isEqualTo("source already consumed or closed");
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expireAfterWrite = Expire.ONE_MINUTE)
  void youngestFunc_closed_primedIterator(
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    var iterator = expireAfterWrite.youngest(stream -> {
      var entries = stream.iterator();
      entries.next();
      return entries;
    });
    var exception = assertThrows(IllegalStateException.class, iterator::next);
    assertThat(exception).hasMessageThat().isEqualTo("stream has already been closed");
  }

  @ParameterizedTest
  @CacheSpec(expireAfterWrite = Expire.ONE_MINUTE)
  void youngestFunc_partial(Cache<Int, Int> cache,
      CacheContext context, @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    var result = expireAfterWrite.youngest(stream -> stream
        .limit(context.initialSize() / 2)
        .collect(toImmutableMap(Map.Entry::getKey, Map.Entry::getValue)));
    assertThat(result).hasSize(context.initialSize() / 2);
    assertThat(cache.asMap()).containsAtLeastEntriesIn(result);
    assertThat(cache).containsExactlyEntriesIn(context.original());
  }

  @ParameterizedTest
  @CacheSpec(expireAfterWrite = Expire.ONE_MINUTE)
  void youngestFunc_full(Cache<Int, Int> cache,
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    var result = expireAfterWrite.youngest(stream -> stream
        .collect(toImmutableMap(Map.Entry::getKey, Map.Entry::getValue)));
    assertThat(cache).containsExactlyEntriesIn(result);
  }

  @ParameterizedTest
  @CacheSpec(population = {Population.PARTIAL, Population.FULL},
      removalListener = { Listener.DISABLED, Listener.REJECTING },
      expireAfterWrite = Expire.ONE_MINUTE)
  void youngestFunc_order(CacheContext context,
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    var youngest = expireAfterWrite.youngest(
        stream -> stream.map(Map.Entry::getKey).collect(toImmutableList()));
    var expected = ImmutableList.copyOf(context.original().keySet()).reverse();
    assertThat(youngest).containsExactlyElementsIn(expected).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(population = {Population.PARTIAL, Population.FULL},
      expireAfterWrite = Expire.ONE_MINUTE,
      expireAfterAccess = {Expire.DISABLED, Expire.ONE_MINUTE})
  void youngestFunc_metadata(CacheContext context,
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    context.ticker().advance(Duration.ofSeconds(30));
    var entries = expireAfterWrite.youngest(stream -> stream.collect(toImmutableList()));
    assertThat(entries).hasSize(context.initialSize());
    for (var entry : entries) {
      assertThat(context).containsEntry(entry);
    }
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expireAfterWrite = Expire.ONE_MINUTE)
  void youngestFunc_metadata_expiresInTraversal(CacheContext context,
      @ExpireAfterWrite FixedExpiration<Int, Int> expireAfterWrite) {
    context.ticker().setAutoIncrementStep(Duration.ofSeconds(30));
    var entries = expireAfterWrite.youngest(stream -> stream.collect(toImmutableList()));
    assertThat(context.cache()).hasSize(context.initialSize());
    assertThat(entries).hasSize(1);
  }
}
