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
import static com.github.benmanes.caffeine.cache.CacheSpec.Expiration.AFTER_ACCESS;
import static com.github.benmanes.caffeine.cache.CacheSpec.Expiration.VARIABLE;
import static com.github.benmanes.caffeine.cache.CacheSubject.assertThat;
import static com.github.benmanes.caffeine.cache.RemovalCause.EXPIRED;
import static com.github.benmanes.caffeine.testing.Awaits.await;
import static com.github.benmanes.caffeine.testing.CollectionSubject.assertThat;
import static com.github.benmanes.caffeine.testing.FutureSubject.assertThat;
import static com.github.benmanes.caffeine.testing.MapSubject.assertThat;
import static com.github.benmanes.caffeine.testing.Nullness.nullFunction;
import static com.github.benmanes.caffeine.testing.Nullness.nullKey;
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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.ConcurrentModificationException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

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
 * The test cases for caches that support the expire-after-read (time-to-idle) policy.
 *
 * @author ben.manes@gmail.com (Ben Manes)
 */
@CheckMaxLogLevel(TRACE)
final class ExpireAfterAccessTest {

  /* --------------- Cache --------------- */

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, implementation = Implementation.Caffeine,
      compute = Compute.ASYNC, keys = ReferenceType.STRONG, values = ReferenceType.STRONG,
      stats = Stats.DISABLED, maximumSize = {Maximum.DISABLED, Maximum.UNREACHABLE},
      weigher = {CacheWeigher.DISABLED, CacheWeigher.ZERO}, loader = Loader.IDENTITY,
      executor = CacheExecutor.DEFAULT, removalListener = Listener.CONSUMING,
      evictionListener = Listener.DISABLED, expiry = CacheExpiry.DISABLED,
      expireAfterAccess = Expire.ONE_MINUTE, expireAfterWrite = Expire.DISABLED,
      refreshAfterWrite = Expire.DISABLED)
  void quietCompletion_staleOrder_defersPhysicalExpiration(CacheContext context) {
    var tasks = new ArrayDeque<Runnable>();
    context.caffeine().executor(tasks::add);
    var cache = context.buildAsync(Loader.IDENTITY);
    Runnable drain = () -> {
      while (!tasks.isEmpty()) {
        tasks.removeFirst().run();
      }
    };
    var keys = context.absentKeys().iterator();
    Int a = keys.next();
    Int b = keys.next();
    Int c = keys.next();
    var future = new CompletableFuture<Int>();

    cache.put(a, future);
    context.ticker().advance(Duration.ofSeconds(6));
    cache.put(b, b.toFuture());
    context.ticker().advance(Duration.ofSeconds(24));
    future.complete(a);
    context.ticker().advance(Duration.ofSeconds(6));
    cache.put(c, c.toFuture());
    context.ticker().advance(Duration.ofSeconds(36));
    drain.run();
    cache.synchronous().cleanUp();
    drain.run();

    assertThat(cache.synchronous().policy().getIfPresentQuietly(b)).isNull();
    boolean sameWeight = (context.maximum() == Maximum.DISABLED) || context.isZeroWeighted();
    assertThat(cache.synchronous().estimatedSize()).isEqualTo(sameWeight ? 3 : 2);
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(sameWeight ? Map.of() : Map.of(b, b)).exclusively();

    context.ticker().advance(Duration.ofSeconds(18));
    cache.synchronous().cleanUp();
    drain.run();
    assertThat(cache.synchronous().estimatedSize()).isEqualTo(1);
    assertThat(cache.synchronous().policy().getIfPresentQuietly(c)).isEqualTo(c);
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(Map.of(a, a, b, b)).exclusively();

    context.ticker().advance(Duration.ofSeconds(6));
    cache.synchronous().cleanUp();
    drain.run();
    assertThat(cache).isEmpty();
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(Map.of(a, a, b, b, c, c)).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(mustExpireWithAnyOf = { AFTER_ACCESS, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.ACCESS }, expiryTime = Expire.ONE_MINUTE,
      expireAfterAccess = { Expire.DISABLED, Expire.ONE_MINUTE },
      population = { Population.PARTIAL, Population.FULL })
  void getIfPresent(Cache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));
    var value = cache.getIfPresent(context.firstKey());
    assertThat(value).isEqualTo(context.original().get(context.firstKey()));

    context.ticker().advance(Duration.ofSeconds(45));
    assertThat(cache.getIfPresent(context.firstKey())).isEqualTo(context.firstKey().negate());
    assertThat(cache.getIfPresent(context.lastKey())).isNull();

    cache.cleanUp();
    assertThat(cache).hasSize(1);

    var expected = new HashMap<>(context.original());
    expected.remove(context.firstKey());
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(expected).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(mustExpireWithAnyOf = { AFTER_ACCESS, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.ACCESS }, expiryTime = Expire.ONE_MINUTE,
      expireAfterAccess = { Expire.DISABLED, Expire.ONE_MINUTE },
      population = { Population.PARTIAL, Population.FULL })
  void get(Cache<Int, Int> cache, CacheContext context) {
    Function<Int, Int> mappingFunction = key -> requireNonNull(context.original().get(key));
    context.ticker().advance(Duration.ofSeconds(30));
    var value1 = cache.get(context.firstKey(), mappingFunction);
    assertThat(value1).isEqualTo(context.original().get(context.firstKey()));

    context.ticker().advance(Duration.ofSeconds(45));
    var value2 = cache.get(context.firstKey(), mappingFunction);
    assertThat(value2).isEqualTo(context.original().get(context.firstKey()));

    var value3 = cache.get(context.lastKey(), mappingFunction); // recreated
    assertThat(value3).isEqualTo(context.original().get(context.lastKey()));

    cache.cleanUp();
    assertThat(cache).hasSize(2);

    var expected = new HashMap<>(context.original());
    expected.remove(context.firstKey());
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(expected).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(mustExpireWithAnyOf = { AFTER_ACCESS, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.ACCESS }, expiryTime = Expire.ONE_MINUTE,
      expireAfterAccess = { Expire.DISABLED, Expire.ONE_MINUTE },
      population = { Population.PARTIAL, Population.FULL })
  void getAllPresent(Cache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));
    var present = Maps.filterKeys(context.original(), context.firstMiddleLastKeys()::contains);
    var results = cache.getAllPresent(context.firstMiddleLastKeys());
    assertThat(results).containsExactlyEntriesIn(present);

    context.ticker().advance(Duration.ofSeconds(45));
    assertThat(cache.getAllPresent(context.firstMiddleLastKeys()))
        .containsExactlyEntriesIn(present);

    cache.cleanUp();
    assertThat(cache).hasSize(3);

    var expected = new HashMap<>(context.original());
    expected.keySet().removeAll(context.firstMiddleLastKeys());
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(expected).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(mustExpireWithAnyOf = { AFTER_ACCESS, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.ACCESS }, expiryTime = Expire.ONE_MINUTE,
      expireAfterAccess = { Expire.DISABLED, Expire.ONE_MINUTE },
      population = { Population.PARTIAL, Population.FULL })
  void getAll(Cache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));
    var result1 = cache.getAll(List.of(context.firstKey(), context.middleKey()),
        keys -> Maps.toMap(keys, identity()));
    assertThat(result1).containsExactly(context.firstKey(), context.firstKey().negate(),
        context.middleKey(), context.middleKey().negate());

    context.ticker().advance(Duration.ofSeconds(45));
    cache.cleanUp();
    var result2 = cache.getAll(List.of(context.firstKey(), context.absentKey()),
        keys -> Maps.toMap(keys, identity()));
    assertThat(result2).containsExactly(context.firstKey(), context.firstKey().negate(),
        context.absentKey(), context.absentKey());

    context.ticker().advance(Duration.ofSeconds(45));
    cache.cleanUp();
    var result3 = cache.getAll(List.of(context.middleKey(), context.absentKey()),
        keys -> Maps.toMap(keys, identity()));
    assertThat(result3).containsExactly(context.middleKey(), context.middleKey(),
        context.absentKey(), context.absentKey());
    assertThat(cache).hasSize(3);

    var expected = new HashMap<>(context.original());
    expected.remove(context.firstKey());
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(expected).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(mustExpireWithAnyOf = { AFTER_ACCESS, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.ACCESS }, expiryTime = Expire.ONE_MINUTE,
      expireAfterAccess = { Expire.DISABLED, Expire.ONE_MINUTE },
      population = { Population.PARTIAL, Population.FULL })
  void getAll_nullKey(Cache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));
    var keys = Arrays.asList(context.firstKey(), nullKey());
    assertThrows(NullPointerException.class, () ->
        cache.getAll(keys, keysToLoad -> { throw new AssertionError(); }));

    context.ticker().advance(Duration.ofSeconds(45));
    cache.cleanUp();
    assertThat(cache).isEmpty();
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  /* --------------- LoadingCache --------------- */

  @ParameterizedTest
  @CacheSpec(mustExpireWithAnyOf = { AFTER_ACCESS, VARIABLE }, expiryTime = Expire.ONE_MINUTE,
      expiry = { CacheExpiry.DISABLED, CacheExpiry.ACCESS },
      expireAfterAccess = { Expire.DISABLED, Expire.ONE_MINUTE },
      loader = Loader.IDENTITY, population = { Population.PARTIAL, Population.FULL })
  void get_loading(LoadingCache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));
    var value = cache.get(context.firstKey());
    assertThat(value).isEqualTo(context.original().get(context.firstKey()));

    context.ticker().advance(Duration.ofSeconds(45));
    assertThat(cache.get(context.lastKey())).isEqualTo(context.lastKey());
    cache.cleanUp();
    assertThat(cache).hasSize(2);

    context.ticker().advance(Duration.ofSeconds(45));
    cache.cleanUp();

    assertThat(cache).hasSize(1);
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(mustExpireWithAnyOf = { AFTER_ACCESS, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.ACCESS }, expiryTime = Expire.ONE_MINUTE,
      expireAfterAccess = { Expire.DISABLED, Expire.ONE_MINUTE },
      loader = {Loader.IDENTITY, Loader.BULK_IDENTITY},
      population = { Population.PARTIAL, Population.FULL })
  void getAll_loading(LoadingCache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));
    assertThat(cache.getAll(List.of(context.firstKey(), context.middleKey())))
        .containsExactly(context.firstKey(), context.firstKey().negate(),
            context.middleKey(), context.middleKey().negate());

    context.ticker().advance(Duration.ofSeconds(45));
    cache.cleanUp();
    assertThat(cache.getAll(List.of(context.firstKey(), context.absentKey())))
        .containsExactly(context.firstKey(), context.firstKey().negate(),
            context.absentKey(), context.absentKey());

    context.ticker().advance(Duration.ofSeconds(45));
    cache.cleanUp();
    assertThat(cache.getAll(List.of(context.middleKey(), context.absentKey())))
        .containsExactly(context.middleKey(), context.middleKey(),
            context.absentKey(), context.absentKey());
    assertThat(cache).hasSize(3);

    var expected = new HashMap<>(context.original());
    expected.remove(context.firstKey());
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(expected).exclusively();
  }

  /* --------------- AsyncCache --------------- */

  @ParameterizedTest
  @CacheSpec(mustExpireWithAnyOf = { AFTER_ACCESS, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.ACCESS }, expiryTime = Expire.ONE_MINUTE,
      expireAfterAccess = { Expire.DISABLED, Expire.ONE_MINUTE },
      population = { Population.PARTIAL, Population.FULL })
  void getIfPresent_async(AsyncCache<Int, Int> cache, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));
    assertThat(cache.getIfPresent(context.firstKey()))
        .succeedsWith(context.original().get(context.firstKey()));

    context.ticker().advance(Duration.ofSeconds(45));
    assertThat(cache).containsKey(context.firstKey());
    assertThat(cache).doesNotContainKey(context.lastKey());

    context.cleanUp();
    assertThat(cache).hasSize(1);

    var expected = new HashMap<>(context.original());
    expected.remove(context.firstKey());
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(expected).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, implementation = Implementation.Caffeine,
      compute = Compute.ASYNC, keys = ReferenceType.STRONG, values = ReferenceType.STRONG,
      stats = Stats.DISABLED, maximumSize = {Maximum.DISABLED, Maximum.UNREACHABLE},
      weigher = CacheWeigher.DISABLED, loader = Loader.DISABLED,
      removalListener = Listener.CONSUMING, evictionListener = Listener.DISABLED,
      expiry = CacheExpiry.DISABLED, expireAfterAccess = Expire.ONE_MINUTE,
      expireAfterWrite = Expire.DISABLED, refreshAfterWrite = Expire.DISABLED,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX,
          StartTime.ONE_MINUTE_BEFORE_ZERO})
  void cleanUp_asyncCompletion_doesNotExitEarly(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var keys = context.absentKeys().iterator();
    Int k0 = keys.next();
    Int k1 = keys.next();
    Int k2 = keys.next();
    var f1 = new CompletableFuture<Int>();
    cache.put(k0, k0.toFuture());
    cache.put(k1, f1);
    cache.put(k2, k2.toFuture());
    cache.synchronous().cleanUp();

    context.ticker().advance(Duration.ofMinutes(1));
    // Dependents run newest first, so this stage sees k1 before the completion handler dates it
    var hook = f1.thenRun(() -> {
      assertThat(cache.synchronous().policy().expireAfterAccess().orElseThrow().ageOf(k1))
          .isEmpty();
      cache.synchronous().cleanUp();
      assertThat(cache.synchronous().estimatedSize()).isEqualTo(1);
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
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, implementation = Implementation.Caffeine,
      compute = Compute.ASYNC, keys = ReferenceType.STRONG, values = ReferenceType.STRONG,
      stats = Stats.DISABLED, maximumSize = {Maximum.DISABLED, Maximum.UNREACHABLE},
      weigher = CacheWeigher.DISABLED, loader = Loader.DISABLED,
      removalListener = Listener.CONSUMING, evictionListener = Listener.DISABLED,
      expiry = CacheExpiry.DISABLED, expireAfterAccess = Expire.ONE_MINUTE,
      expireAfterWrite = Expire.DISABLED, refreshAfterWrite = Expire.DISABLED,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX,
          StartTime.ONE_MINUTE_BEFORE_ZERO})
  void getAll_earlyProxyCompletion_expiresEntriesBehind(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var keys = context.absentKeys().iterator();
    Int k1 = keys.next();
    Int k2 = keys.next();
    var bulk = new CompletableFuture<Map<Int, Int>>();
    var result = cache.getAll(List.of(k1), (keysToLoad, executor) -> bulk);

    // A proxy that its caller completed stays undated until the bulk load fills it
    requireNonNull(cache.asMap().get(k1)).complete(k1);
    assertThat(cache.synchronous().policy().expireAfterAccess().orElseThrow().ageOf(k1))
        .isEmpty();

    // The lookup's reorder is applied before k2 is linked, so the proxy stays at the head
    cache.synchronous().cleanUp();
    cache.put(k2, k2.toFuture());
    context.ticker().advance(Duration.ofMinutes(1));
    cache.synchronous().cleanUp();
    assertThat(cache.synchronous().estimatedSize()).isEqualTo(1);
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(Map.of(k2, k2)).exclusively();

    bulk.complete(Map.of(k1, k1));
    assertThat(result).succeedsWith(Map.of(k1, k1));
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expireAfterAccess = Expire.ONE_MINUTE)
  void getAll_earlyProxyCompletion_datesBulkValue(
      AsyncCache<Int, Int> cache, CacheContext context) {
    // A proxy that a caller completed early, then read, is dated when the bulk load obtrudes its
    // own value onto it, as under expireAfterWrite
    var bulk = new CompletableFuture<Map<Int, Int>>();
    var result = cache.getAll(List.of(context.absentKey()), (keys, executor) -> bulk);
    var proxy = requireNonNull(cache.asMap().get(context.absentKey()));
    proxy.complete(context.absentKey());
    assertThat(cache.synchronous().getIfPresent(context.absentKey()))
        .isEqualTo(context.absentKey());

    context.ticker().advance(Duration.ofSeconds(61));
    bulk.complete(Map.of(context.absentKey(), context.absentValue()));
    assertThat(result).succeedsWith(Map.of(context.absentKey(), context.absentValue()));
    assertThat(cache.synchronous().getIfPresent(context.absentKey()))
        .isEqualTo(context.absentValue());
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expireAfterAccess = Expire.ONE_MINUTE)
  void getIfPresent_asyncCompletion_datesLoadedValue(
      AsyncCache<Int, Int> cache, CacheContext context) {
    var future = new CompletableFuture<Int>();
    cache.put(context.absentKey(), future);

    // Dependents run newest first, so this stage reads the ready value before the completion
    // handler finalizes the entry, and it outlasts the access duration
    var stage = future.thenRun(() -> {
      assertThat(cache.synchronous().getIfPresent(context.absentKey()))
          .isEqualTo(context.absentValue());
      context.ticker().advance(Duration.ofSeconds(61));
    });
    future.complete(context.absentValue());
    assertThat(stage).succeedsWithNull();
    assertThat(cache.synchronous().getIfPresent(context.absentKey()))
        .isEqualTo(context.absentValue());
  }

  /* --------------- Map --------------- */

  @ParameterizedTest
  @CacheSpec(mustExpireWithAnyOf = { AFTER_ACCESS, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.ACCESS }, expiryTime = Expire.ONE_MINUTE,
      expireAfterAccess = { Expire.DISABLED, Expire.ONE_MINUTE }, population = Population.FULL)
  void putIfAbsent(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));
    assertThat(map.putIfAbsent(context.firstKey(), context.absentValue())).isNotNull();

    context.ticker().advance(Duration.ofSeconds(30));
    assertThat(map.putIfAbsent(context.lastKey(), context.absentValue())).isNull();

    assertThat(map).hasSize(2);
    var expected = new HashMap<>(context.original());
    expected.remove(context.firstKey());
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(expected).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(mustExpireWithAnyOf = { AFTER_ACCESS, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.ACCESS }, expiryTime = Expire.ONE_MINUTE,
      expireAfterAccess = { Expire.DISABLED, Expire.ONE_MINUTE }, population = Population.FULL)
  void replaceConditionally_wrongOldValue(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));
    assertThat(map.replace(context.firstKey(), context.absentValue(), context.absentValue()))
        .isFalse();

    context.ticker().advance(Duration.ofSeconds(45));
    context.cleanUp();

    var expected = new HashMap<>(context.original());
    if (context.isGuava()) {
      // Guava records a read on a mismatched replace
      expected.remove(context.firstKey());
    }
    assertThat(map).hasSize(context.initialSize() - expected.size());
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(expected).exclusively();
  }

  @ParameterizedTest
  @CacheSpec(mustExpireWithAnyOf = { AFTER_ACCESS, VARIABLE },
      expiry = { CacheExpiry.DISABLED, CacheExpiry.ACCESS }, expiryTime = Expire.ONE_MINUTE,
      expireAfterAccess = { Expire.DISABLED, Expire.ONE_MINUTE }, population = Population.FULL)
  void removeConditionally_wrongValue(Map<Int, Int> map, CacheContext context) {
    context.ticker().advance(Duration.ofSeconds(30));
    assertThat(map.remove(context.firstKey(), context.absentValue())).isFalse();

    context.ticker().advance(Duration.ofSeconds(45));
    context.cleanUp();

    assertThat(map).isEmpty();
    assertThat(context).notifications().withCause(EXPIRED)
        .contains(context.original()).exclusively();
  }

  /* --------------- Policy --------------- */

  @CheckNoStats
  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expireAfterAccess = Expire.ONE_MINUTE)
  void getIfPresentQuietly(Cache<Int, Int> cache, CacheContext context,
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    var original = expireAfterAccess.ageOf(context.firstKey()).orElseThrow();
    var advancement = Duration.ofSeconds(30);
    context.ticker().advance(advancement);
    var value = cache.policy().getIfPresentQuietly(context.firstKey());
    assertThat(value).isEqualTo(context.original().get(context.firstKey()));

    var current = cache.policy().expireAfterAccess()
        .flatMap(policy -> policy.ageOf(context.firstKey())).orElseThrow();
    assertThat(current.minus(advancement)).isEqualTo(original);
  }

  @ParameterizedTest
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void getExpiresAfter(@ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    assertThat(expireAfterAccess.getExpiresAfter(TimeUnit.MINUTES)).isEqualTo(1);
  }

  @ParameterizedTest
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void getExpiresAfter_duration(
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    assertThat(expireAfterAccess.getExpiresAfter()).isEqualTo(Duration.ofMinutes(1));
  }

  @ParameterizedTest
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void setExpiresAfter_negative(
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    var duration = Duration.ofMinutes(-2);
    assertThrows(IllegalArgumentException.class, () -> expireAfterAccess.setExpiresAfter(duration));
  }

  @ParameterizedTest
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void setExpiresAfter_excessive(
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    expireAfterAccess.setExpiresAfter(ChronoUnit.FOREVER.getDuration());
    assertThat(expireAfterAccess.getExpiresAfter(TimeUnit.NANOSECONDS)).isEqualTo(Long.MAX_VALUE);
  }

  @ParameterizedTest
  @SuppressWarnings("PreferJavaTimeOverload")
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void setExpiresAfter(Cache<Int, Int> cache, CacheContext context,
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    expireAfterAccess.setExpiresAfter(2, TimeUnit.MINUTES);
    assertThat(expireAfterAccess.getExpiresAfter(TimeUnit.MINUTES)).isEqualTo(2);

    context.ticker().advance(Duration.ofSeconds(90));
    cache.cleanUp();
    assertThat(cache).hasSize(context.initialSize());
  }

  @ParameterizedTest
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void setExpiresAfter_duration(Cache<Int, Int> cache, CacheContext context,
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    expireAfterAccess.setExpiresAfter(Duration.ofMinutes(2));
    assertThat(expireAfterAccess.getExpiresAfter()).isEqualTo(Duration.ofMinutes(2));

    context.ticker().advance(Duration.ofSeconds(90));
    cache.cleanUp();
    assertThat(cache).hasSize(context.initialSize());
  }

  @ParameterizedTest
  @SuppressWarnings("CheckReturnValue")
  @CacheSpec(population = Population.EMPTY, implementation = Implementation.Caffeine,
      compute = Compute.ASYNC, executor = CacheExecutor.DISCARDING,
      expireAfterAccess = Expire.ONE_MINUTE, expireAfterWrite = Expire.ONE_MINUTE)
  void setExpiresAfter_declinedCompletion(AsyncCache<Int, Int> cache, CacheContext context,
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    var future = new CompletableFuture<Int>();
    cache.put(context.absentKey(), future);
    var stage = future.thenRun(() -> {
      assertThat(cache.synchronous().getIfPresent(context.absentKey()))
          .isEqualTo(context.absentValue());
      context.ticker().advance(Duration.ofSeconds(61));
    });
    future.complete(context.absentValue());
    assertThat(stage).succeedsWithNull();

    // The completion found the entry expired and declined to finalize it, and the extension lands
    // before the maintenance that would evict it, which the discarding executor leaves to cleanUp
    expireAfterAccess.setExpiresAfter(Duration.ofMinutes(2));
    for (int i = 0; i < 4; i++) {
      context.ticker().advance(Duration.ofSeconds(30));
      cache.synchronous().getIfPresent(context.absentKey());
    }
    context.cleanUp();
    assertThat(cache).doesNotContainKey(context.absentKey());
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      expireAfterAccess = Expire.ONE_MINUTE)
  void ageOf(CacheContext context,
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    assertThat(expireAfterAccess.ageOf(context.firstKey(), TimeUnit.SECONDS)).hasValue(0);
    context.ticker().advance(Duration.ofSeconds(30));
    assertThat(expireAfterAccess.ageOf(context.firstKey(), TimeUnit.SECONDS)).hasValue(30);
    context.ticker().advance(Duration.ofSeconds(45));
    assertThat(expireAfterAccess.ageOf(context.firstKey(), TimeUnit.SECONDS)).isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = { Population.SINGLETON, Population.PARTIAL, Population.FULL },
      expireAfterAccess = Expire.ONE_MINUTE)
  void ageOf_duration(CacheContext context,
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    assertThat(expireAfterAccess.ageOf(context.firstKey())).hasValue(Duration.ZERO);
    context.ticker().advance(Duration.ofSeconds(30));
    assertThat(expireAfterAccess.ageOf(context.firstKey())).hasValue(Duration.ofSeconds(30));
    context.ticker().advance(Duration.ofSeconds(45));
    assertThat(expireAfterAccess.ageOf(context.firstKey())).isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void ageOf_absent(CacheContext context,
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    assertThat(expireAfterAccess.ageOf(context.absentKey())).isEmpty();
    assertThat(expireAfterAccess.ageOf(context.absentKey(), TimeUnit.SECONDS)).isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expireAfterAccess = Expire.ONE_MINUTE,
      expiry = { CacheExpiry.DISABLED, CacheExpiry.CREATE, CacheExpiry.WRITE, CacheExpiry.ACCESS })
  void ageOf_expired(Cache<Int, Int> cache, CacheContext context,
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    cache.put(context.absentKey(), context.absentValue());
    context.ticker().advance(Duration.ofMinutes(2));
    assertThat(expireAfterAccess.ageOf(context.absentKey(), TimeUnit.SECONDS)).isEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, expireAfterAccess = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX,
          StartTime.ONE_MINUTE_BEFORE_ZERO})
  void ageOf_async(AsyncCache<Int, Int> cache,
      CacheContext context, @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    var future = new CompletableFuture<Int>();
    cache.put(context.absentKey(), future);
    assertThat(expireAfterAccess.ageOf(context.absentKey())).isEmpty();
    assertThat(expireAfterAccess.ageOf(context.absentKey(), TimeUnit.SECONDS)).isEmpty();

    context.ticker().advance(Duration.ofSeconds(45));
    future.complete(context.absentValue());
    context.ticker().advance(Duration.ofSeconds(30));
    assertThat(expireAfterAccess.ageOf(context.absentKey()).orElseThrow())
        .isIn(Range.closed(Duration.ofSeconds(30), Duration.ofSeconds(31)));
    assertThat(expireAfterAccess.ageOf(context.absentKey(), TimeUnit.SECONDS)).hasValue(30);
  }

  @ParameterizedTest
  @SuppressFBWarnings("AFBR_ABNORMAL_FINALLY_BLOCK_RETURN")
  @CacheSpec(population = Population.EMPTY, expireAfterAccess = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX,
          StartTime.ONE_MINUTE_BEFORE_ZERO})
  void ageOf_async_pendingCompletion(AsyncCache<Int, Int> cache, CacheContext context,
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) throws Exception {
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
        assertThat(expireAfterAccess.ageOf(context.absentKey())).isEmpty();
        assertThat(expireAfterAccess.ageOf(context.absentKey(), TimeUnit.SECONDS)).isEmpty();
      }
    } finally {
      await().until(completion::isDone);
      assertThat(completion.get()).isTrue();
    }
    context.ticker().advance(Duration.ofSeconds(30));
    assertThat(expireAfterAccess.ageOf(context.absentKey()).orElseThrow())
        .isIn(Range.closed(Duration.ofSeconds(30), Duration.ofSeconds(31)));
    assertThat(expireAfterAccess.ageOf(context.absentKey(), TimeUnit.SECONDS)).hasValue(30);
  }

  /* --------------- Policy: oldest --------------- */

  @ParameterizedTest
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void oldest_unmodifiable(@ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    var results = expireAfterAccess.oldest(Integer.MAX_VALUE);
    assertThrows(UnsupportedOperationException.class, results::clear);
  }

  @ParameterizedTest
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void oldest_negative(@ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    assertThrows(IllegalArgumentException.class, () -> expireAfterAccess.oldest(-1));
  }

  @ParameterizedTest
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void oldest_zero(@ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    assertThat(expireAfterAccess.oldest(0)).isExhaustivelyEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expireAfterAccess = Expire.ONE_MINUTE)
  void oldest_partial(CacheContext context,
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    int count = Math.toIntExact(context.initialSize() / 2);
    assertThat(expireAfterAccess.oldest(count)).hasSize(count);
  }

  @ParameterizedTest
  @CacheSpec(population = {Population.PARTIAL, Population.FULL},
      removalListener = {Listener.DISABLED, Listener.REJECTING},
      expireAfterAccess = Expire.ONE_MINUTE)
  void oldest_order(CacheContext context,
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    var oldest = expireAfterAccess.oldest(Integer.MAX_VALUE);
    assertThat(oldest.keySet()).containsExactlyElementsIn(context.original().keySet()).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, maximumSize = Maximum.FULL,
      removalListener = {Listener.DISABLED, Listener.REJECTING},
      expireAfterAccess = Expire.ONE_MINUTE,
      startTime = {StartTime.RANDOM, StartTime.ONE_MINUTE_FROM_MAX})
  void oldest_order_withMaximumSize(Cache<Int, Int> cache, CacheContext context,
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    // Insert with distinct access times so the merge across the W-TinyLFU
    // window/probation/protected deques has a real total order to sort by,
    // straddling the signed wrap when the ticker starts a minute before it.
    context.ticker().advance(Duration.ofSeconds(60 - (Maximum.FULL.max() / 2)));
    var keys = new ArrayList<Int>();
    for (int i = 0; i < Maximum.FULL.max(); i++) {
      var key = Int.valueOf(i);
      keys.add(key);
      cache.put(key, key.negate());
      context.ticker().advance(Duration.ofSeconds(1));
    }

    // Reading the oldest entries promotes them into the protected deque as the most recent
    var promoted = keys.subList(0, 5);
    for (var key : promoted) {
      assertThat(cache.getIfPresent(key)).isNotNull();
      context.ticker().advance(Duration.ofSeconds(1));
    }
    var expected = new ArrayList<>(keys.subList(5, keys.size()));
    expected.addAll(promoted);

    var oldest = expireAfterAccess.oldest(Integer.MAX_VALUE);
    assertThat(oldest.keySet()).containsExactlyElementsIn(expected).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void oldest_snapshot(Cache<Int, Int> cache, CacheContext context,
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    var oldest = expireAfterAccess.oldest(Integer.MAX_VALUE);
    cache.invalidateAll();
    assertThat(oldest).containsExactlyEntriesIn(context.original());
  }

  @ParameterizedTest
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void oldestFunc_null(@ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    assertThrows(NullPointerException.class, () -> expireAfterAccess.oldest(nullFunction()));
  }

  @ParameterizedTest
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void oldestFunc_nullResult(
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    var result = expireAfterAccess.oldest(stream -> null);
    assertThat(result).isNull();
  }

  @ParameterizedTest
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void oldestFunc_throwsException(
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    var expected = new IllegalStateException();
    var actual = assertThrows(IllegalStateException.class, () ->
        expireAfterAccess.oldest(stream -> { throw expected; }));
    assertThat(actual).isSameInstanceAs(expected);
  }

  @ParameterizedTest
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void oldestFunc_concurrentModification(Cache<Int, Int> cache,
      CacheContext context, @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    assertThrows(ConcurrentModificationException.class, () -> {
      expireAfterAccess.oldest(stream -> {
        cache.put(context.absentKey(), context.absentValue());
        throw assertThrows(ConcurrentModificationException.class, stream::count);
      });
    });
  }

  @ParameterizedTest
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void oldestFunc_closed(@ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    var stream = expireAfterAccess.oldest(identity());
    var exception = assertThrows(IllegalStateException.class, () -> stream.forEach(e -> {}));
    assertThat(exception).hasMessageThat().isEqualTo("source already consumed or closed");
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expireAfterAccess = Expire.ONE_MINUTE)
  void oldestFunc_closed_primedIterator(
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    var iterator = expireAfterAccess.oldest(stream -> {
      var entries = stream.iterator();
      entries.next();
      return entries;
    });
    var exception = assertThrows(IllegalStateException.class, iterator::next);
    assertThat(exception).hasMessageThat().isEqualTo("stream has already been closed");
  }

  @ParameterizedTest
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void oldestFunc_partial(Cache<Int, Int> cache,
      CacheContext context, @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    var result = expireAfterAccess.oldest(stream -> stream
        .limit(context.initialSize() / 2)
        .collect(toImmutableMap(Map.Entry::getKey, Map.Entry::getValue)));
    assertThat(result).hasSize(context.initialSize() / 2);
    assertThat(cache.asMap()).containsAtLeastEntriesIn(result);
    assertThat(cache).containsExactlyEntriesIn(context.original());
  }

  @ParameterizedTest
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void oldestFunc_full(Cache<Int, Int> cache,
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    var result = expireAfterAccess.oldest(stream -> stream
        .collect(toImmutableMap(Map.Entry::getKey, Map.Entry::getValue)));
    assertThat(cache).containsExactlyEntriesIn(result);
  }

  @ParameterizedTest
  @CacheSpec(population = {Population.PARTIAL, Population.FULL},
      removalListener = { Listener.DISABLED, Listener.REJECTING },
      expireAfterAccess = Expire.ONE_MINUTE)
  void oldestFunc_order(CacheContext context,
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    var oldest = expireAfterAccess.oldest(stream ->
        stream.map(Map.Entry::getKey).collect(toImmutableList()));
    assertThat(oldest).containsExactlyElementsIn(context.original().keySet()).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(population = {Population.PARTIAL, Population.FULL},
      expireAfterAccess = Expire.ONE_MINUTE,
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE})
  void oldestFunc_metadata(CacheContext context,
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    context.ticker().advance(Duration.ofSeconds(30));
    var entries = expireAfterAccess.oldest(stream -> stream.collect(toImmutableList()));
    assertThat(entries).hasSize(context.initialSize());
    for (var entry : entries) {
      assertThat(context).containsEntry(entry);
    }
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expireAfterAccess = Expire.ONE_MINUTE)
  void oldestFunc_metadata_expiresInTraversal(CacheContext context,
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    context.ticker().setAutoIncrementStep(Duration.ofSeconds(30));
    var entries = expireAfterAccess.oldest(stream -> stream.collect(toImmutableList()));
    assertThat(context.cache()).hasSize(context.initialSize());
    assertThat(entries).hasSize(1);
  }

  /* --------------- Policy: youngest --------------- */

  @ParameterizedTest
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void youngest_unmodifiable(
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    var results = expireAfterAccess.youngest(Integer.MAX_VALUE);
    assertThrows(UnsupportedOperationException.class, results::clear);
  }

  @ParameterizedTest
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void youngest_negative(@ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    assertThrows(IllegalArgumentException.class, () -> expireAfterAccess.youngest(-1));
  }

  @ParameterizedTest
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void youngest_zero(@ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    assertThat(expireAfterAccess.youngest(0)).isExhaustivelyEmpty();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expireAfterAccess = Expire.ONE_MINUTE)
  void youngest_partial(CacheContext context,
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    int count = context.original().size() / 2;
    assertThat(expireAfterAccess.youngest(count)).hasSize(count);
  }

  @ParameterizedTest
  @CacheSpec(population = {Population.PARTIAL, Population.FULL},
      removalListener = { Listener.DISABLED, Listener.REJECTING },
      expireAfterAccess = Expire.ONE_MINUTE)
  void youngest_order(CacheContext context,
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    var youngest = expireAfterAccess.youngest(Integer.MAX_VALUE);
    var expected = ImmutableList.copyOf(context.original().keySet()).reverse();
    assertThat(youngest.keySet()).containsExactlyElementsIn(expected).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(population = Population.EMPTY, maximumSize = Maximum.FULL,
      removalListener = { Listener.DISABLED, Listener.REJECTING },
      expireAfterAccess = Expire.ONE_MINUTE)
  void youngest_order_withMaximumSize(Cache<Int, Int> cache, CacheContext context,
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    var keys = new ArrayList<Int>();
    for (int i = 0; i < Maximum.FULL.max(); i++) {
      var key = Int.valueOf(i);
      keys.add(key);
      cache.put(key, key.negate());
      context.ticker().advance(Duration.ofSeconds(1));
    }

    // Reading the oldest entries promotes them into the protected deque as the most recent
    var promoted = keys.subList(0, 5);
    for (var key : promoted) {
      assertThat(cache.getIfPresent(key)).isNotNull();
      context.ticker().advance(Duration.ofSeconds(1));
    }
    var expected = new ArrayList<>(keys.subList(5, keys.size()));
    expected.addAll(promoted);

    var youngest = expireAfterAccess.youngest(Integer.MAX_VALUE);
    assertThat(youngest.keySet())
        .containsExactlyElementsIn(ImmutableList.copyOf(expected).reverse()).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void youngest_snapshot(Cache<Int, Int> cache, CacheContext context,
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    var youngest = expireAfterAccess.youngest(Integer.MAX_VALUE);
    cache.invalidateAll();
    assertThat(youngest).containsExactlyEntriesIn(context.original());
  }

  @ParameterizedTest
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void youngestFunc_null(@ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    assertThrows(NullPointerException.class, () -> expireAfterAccess.youngest(nullFunction()));
  }

  @ParameterizedTest
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void youngestFunc_nullResult(
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    var result = expireAfterAccess.youngest(stream -> null);
    assertThat(result).isNull();
  }

  @ParameterizedTest
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void youngestFunc_throwsException(
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    var expected = new IllegalStateException();
    var actual = assertThrows(IllegalStateException.class, () ->
        expireAfterAccess.youngest(stream -> { throw expected; }));
    assertThat(actual).isSameInstanceAs(expected);
  }

  @ParameterizedTest
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void youngestFunc_concurrentModification(Cache<Int, Int> cache,
      CacheContext context, @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    assertThrows(ConcurrentModificationException.class, () -> {
      expireAfterAccess.youngest(stream -> {
        cache.put(context.absentKey(), context.absentValue());
        throw assertThrows(ConcurrentModificationException.class, stream::count);
      });
    });
  }

  @ParameterizedTest
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void youngestFunc_closed(@ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    var stream = expireAfterAccess.youngest(identity());
    var exception = assertThrows(IllegalStateException.class, () -> stream.forEach(e -> {}));
    assertThat(exception).hasMessageThat().isEqualTo("source already consumed or closed");
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expireAfterAccess = Expire.ONE_MINUTE)
  void youngestFunc_closed_primedIterator(
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    var iterator = expireAfterAccess.youngest(stream -> {
      var entries = stream.iterator();
      entries.next();
      return entries;
    });
    var exception = assertThrows(IllegalStateException.class, iterator::next);
    assertThat(exception).hasMessageThat().isEqualTo("stream has already been closed");
  }

  @ParameterizedTest
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void youngestFunc_partial(Cache<Int, Int> cache,
      CacheContext context, @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    var result = expireAfterAccess.youngest(stream -> stream
        .limit(context.initialSize() / 2)
        .collect(toImmutableMap(Map.Entry::getKey, Map.Entry::getValue)));
    assertThat(result).hasSize(context.initialSize() / 2);
    assertThat(cache.asMap()).containsAtLeastEntriesIn(result);
    assertThat(cache).containsExactlyEntriesIn(context.original());
  }

  @ParameterizedTest
  @CacheSpec(expireAfterAccess = Expire.ONE_MINUTE)
  void youngestFunc_full(Cache<Int, Int> cache,
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    var result = expireAfterAccess.youngest(stream -> stream
        .collect(toImmutableMap(Map.Entry::getKey, Map.Entry::getValue)));
    assertThat(cache).containsExactlyEntriesIn(result);
  }

  @ParameterizedTest
  @CacheSpec(population = {Population.PARTIAL, Population.FULL},
      removalListener = { Listener.DISABLED, Listener.REJECTING },
      expireAfterAccess = Expire.ONE_MINUTE)
  void youngestFunc_order(CacheContext context,
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    var youngest = expireAfterAccess.youngest(
        stream -> stream.map(Map.Entry::getKey).collect(toImmutableList()));
    var expected = ImmutableList.copyOf(context.original().keySet()).reverse();
    assertThat(youngest).containsExactlyElementsIn(expected).inOrder();
  }

  @ParameterizedTest
  @CacheSpec(population = {Population.PARTIAL, Population.FULL},
      expireAfterAccess = Expire.ONE_MINUTE,
      expireAfterWrite = {Expire.DISABLED, Expire.ONE_MINUTE})
  void youngestFunc_metadata(CacheContext context,
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    context.ticker().advance(Duration.ofSeconds(30));
    var entries = expireAfterAccess.youngest(stream -> stream.collect(toImmutableList()));
    assertThat(entries).hasSize(context.initialSize());
    for (var entry : entries) {
      assertThat(context).containsEntry(entry);
    }
  }

  @ParameterizedTest
  @CacheSpec(population = Population.FULL, expireAfterAccess = Expire.ONE_MINUTE)
  void youngestFunc_metadata_expiresInTraversal(CacheContext context,
      @ExpireAfterAccess FixedExpiration<Int, Int> expireAfterAccess) {
    context.ticker().setAutoIncrementStep(Duration.ofSeconds(30));
    var entries = expireAfterAccess.youngest(stream -> stream.collect(toImmutableList()));
    assertThat(context.cache()).hasSize(context.initialSize());
    assertThat(entries).hasSize(1);
  }
}
