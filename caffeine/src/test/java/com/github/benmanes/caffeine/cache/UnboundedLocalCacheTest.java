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

import static com.google.common.truth.Truth.assertThat;
import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.slf4j.event.Level.TRACE;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;

import com.github.benmanes.caffeine.cache.CacheSpec.CacheWeigher;
import com.github.benmanes.caffeine.cache.CacheSpec.Expire;
import com.github.benmanes.caffeine.cache.CacheSpec.Maximum;
import com.github.benmanes.caffeine.cache.CacheSpec.Population;
import com.github.benmanes.caffeine.cache.CacheSpec.ReferenceType;
import com.google.common.testing.GcFinalization;

/**
 * The test cases for the implementation details of {@link UnboundedLocalCache}.
 *
 * @author ben.manes@gmail.com (Ben Manes)
 */
@CheckMaxLogLevel(TRACE)
final class UnboundedLocalCacheTest {

  @CacheSpec(population = Population.EMPTY, refreshAfterWrite = Expire.DISABLED,
      expireAfterAccess = Expire.DISABLED, expireAfterWrite = Expire.DISABLED,
      maximumSize = Maximum.DISABLED, weigher = CacheWeigher.DISABLED,
      keys = ReferenceType.STRONG, values = ReferenceType.STRONG)
  @ParameterizedTest
  void noPolicy(Cache<Integer, Integer> cache) {
    assertThat(cache.policy().eviction()).isEmpty();
    assertThat(cache.policy().expireAfterWrite()).isEmpty();
    assertThat(cache.policy().expireAfterAccess()).isEmpty();
    assertThat(cache.policy().refreshAfterWrite()).isEmpty();
  }

  @Test
  void computeIfAbsent_discardsRefresh() {
    var cache = new UnboundedLocalCache<Integer, Integer>(
        Caffeine.newBuilder(), /* isAsync= */ false, /* canRefresh= */ true);
    Integer key = 1;
    cache.refreshes().put(key, new CompletableFuture<>());

    var result = cache.computeIfAbsent(key, k -> 42,
        /* recordStats= */ false, /* recordLoad= */ false);
    assertThat(result).isEqualTo(42);
    assertThat(cache.refreshes()).doesNotContainKey(key);
  }

  @Test
  void computeIfAbsent_discardsRefresh_null() {
    var cache = new UnboundedLocalCache<Integer, Integer>(
        Caffeine.newBuilder(), /* isAsync= */ false, /* canRefresh= */ true);
    Integer key = 1;
    cache.refreshes().put(key, new CompletableFuture<>());

    Function<Integer, @Nullable Integer> mappingFunction = k -> null;
    var result = cache.computeIfAbsent(key, mappingFunction,
        /* recordStats= */ false, /* recordLoad= */ false);
    assertThat(result).isNull();
    assertThat(cache.refreshes()).doesNotContainKey(key);
  }

  @Test
  void computeIfAbsent_present() {
    var cache = new UnboundedLocalCache<Integer, Integer>(
        Caffeine.newBuilder(), /* isAsync= */ false, /* canRefresh= */ false);
    Integer key = 1;
    assertThat(cache.put(key, 2)).isNull();

    // The stats-free fast-path hit, as when a refresh races a concurrent insert.
    var result = cache.computeIfAbsent(key, k -> { throw new AssertionError(); },
        /* recordStats= */ false, /* recordLoad= */ false);
    assertThat(result).isEqualTo(2);
  }

  @Test
  void remap_preserveRefresh_discardsOnValueChange() {
    var cache = new UnboundedLocalCache<Integer, Integer>(
        Caffeine.newBuilder(), /* isAsync= */ false, /* canRefresh= */ true);
    Integer key = 1;
    cache.refreshes().put(key, new CompletableFuture<>());

    // The hint asks to preserve the refresh, but the remapping is not a no-op (newValue != value),
    // so the refresh is still discarded; a stale reload cannot overwrite the new mapping
    var hints = new LocalCache.RemapHints();
    hints.preserveRefresh = true;
    var result = cache.remap(key, (k, value) -> 2, hints, /* computeIfAbsent= */ true);

    assertThat(result).isEqualTo(2);
    assertThat(cache.refreshes()).doesNotContainKey(key);
  }

  @Test
  void remap_replaceAll_vanishedKey_preservesRefresh() {
    var cache = new UnboundedLocalCache<Integer, Integer>(
        Caffeine.newBuilder(), /* isAsync= */ false, /* canRefresh= */ true);
    Integer key = 1;
    cache.refreshes().put(key, new CompletableFuture<>());

    // A non-creating remap (replaceAll) on a vanished key is a skip, not a mutation, so a refresh
    // registered after the removal must survive, matching the bounded cache.
    var result = cache.remap(key, (k, value) -> (value == null) ? null : value,
        /* hints= */ null, /* computeIfAbsent= */ false);

    assertThat(result).isNull();
    assertThat(cache.refreshes()).containsKey(key);
  }

  @Test
  void remap_discardsRefresh_whenFunctionThrows() {
    var cache = new UnboundedLocalCache<Integer, Integer>(
        Caffeine.newBuilder(), /* isAsync= */ false, /* canRefresh= */ true);
    Integer key = 1;
    assertThat(cache.put(key, 2)).isNull();
    cache.refreshes().put(key, new CompletableFuture<>());

    // A throwing remap over a live entry discards a racing refresh, matching the bounded cache.
    var expected = new IllegalStateException();
    var thrown = assertThrows(IllegalStateException.class, () ->
        cache.remap(key, (k, value) -> { throw expected; },
            /* hints= */ null, /* computeIfAbsent= */ true));

    assertThat(thrown).isSameInstanceAs(expected);
    assertThat(cache.refreshes()).doesNotContainKey(key);
    assertThat(cache.getIfPresent(key, /* recordStats= */ false)).isEqualTo(2);
  }

  @Test
  void computeIfPresent_discardsRefresh_whenFunctionThrows() {
    var cache = new UnboundedLocalCache<Integer, Integer>(
        Caffeine.newBuilder(), /* isAsync= */ false, /* canRefresh= */ true);
    Integer key = 1;
    assertThat(cache.put(key, 2)).isNull();
    cache.refreshes().put(key, new CompletableFuture<>());

    var expected = new IllegalStateException();
    var thrown = assertThrows(IllegalStateException.class, () ->
        cache.computeIfPresent(key, (k, value) -> { throw expected; }));

    assertThat(thrown).isSameInstanceAs(expected);
    assertThat(cache.refreshes()).doesNotContainKey(key);
    assertThat(cache.getIfPresent(key, /* recordStats= */ false)).isEqualTo(2);
  }

  @Test
  void canRefresh_matchesVariant() {
    var manual = (UnboundedLocalCache.UnboundedLocalManualCache<?, ?>)
        Caffeine.newBuilder().build();
    var loading = (UnboundedLocalCache.UnboundedLocalLoadingCache<?, ?>)
        Caffeine.newBuilder().build(key -> key);
    var asyncManual = (UnboundedLocalCache.UnboundedLocalAsyncCache<?, ?>)
        Caffeine.newBuilder().buildAsync();
    var asyncLoading = (UnboundedLocalCache.UnboundedLocalAsyncLoadingCache<?, ?>)
        Caffeine.newBuilder().buildAsync(key -> key);

    assertThat(manual.cache().canRefresh).isFalse();
    assertThat(loading.cache().canRefresh).isTrue();
    assertThat(asyncManual.cache().canRefresh).isFalse();
    assertThat(asyncLoading.cache.canRefresh).isTrue();
  }

  @Test
  void manualFastPath_operationsPreserveMapContracts() {
    var cache = new UnboundedLocalCache<Integer, Integer>(
        Caffeine.newBuilder(), /* isAsync= */ false, /* canRefresh= */ false);

    assertThat(cache.put(1, 10)).isNull();
    assertThat(cache.put(1, 11)).isEqualTo(10);
    assertThat(cache.putIfAbsent(1, 12)).isEqualTo(11);
    assertThat(cache.putIfAbsent(2, 20)).isNull();
    assertThat(cache.replace(2, 21)).isEqualTo(20);
    assertThat(cache.replace(99, 1)).isNull();
    assertThat(cache.replace(2, 20, 22,
        /* shouldDiscardRefresh= */ true, /* quietly= */ false)).isFalse();
    assertThat(cache.replace(2, 21, 22,
        /* shouldDiscardRefresh= */ true, /* quietly= */ false)).isTrue();
    assertThat(cache.remove(2, 99)).isFalse();
    assertThat(cache.remove(2, 22)).isTrue();
    assertThat(cache.remove(1)).isEqualTo(11);

    Function<Integer, @Nullable Integer> absentFn = k -> null;
    assertThat(cache.computeIfAbsent(
        3, absentFn, /* recordStats= */ false, /* recordLoad= */ false)).isNull();
    assertThat(cache.getIfPresentQuietly(3)).isNull();
    assertThat(cache.computeIfAbsent(
        3, k -> 30, /* recordStats= */ false, /* recordLoad= */ false)).isEqualTo(30);
    assertThat(cache.computeIfPresent(3, (k, v) -> v + 1)).isEqualTo(31);
    assertThat(cache.compute(
        3, (k, v) -> (v == null) ? 0 : v + 1, null, /* recordLoad= */ true, null)).isEqualTo(32);
    assertThat(cache.merge(3, 1, Integer::sum)).isEqualTo(33);
    assertThat(cache.merge(4, 40, Integer::sum)).isEqualTo(40);

    assertThat(cache.data).containsExactly(3, 33, 4, 40);
    cache.clear();
    assertThat(cache.data).isEmpty();
    assertThat(cache.refreshes).isNull();
  }

  @Test
  void manualFastPath_statsTakeSlowPath() {
    var cache = new UnboundedLocalCache<Integer, Integer>(
        Caffeine.newBuilder().recordStats(), /* isAsync= */ false, /* canRefresh= */ false);
    assertThat(cache.computeIfAbsent(
        1, k -> 10, /* recordStats= */ false, /* recordLoad= */ false)).isEqualTo(10);
    assertThat(cache.statsCounter().snapshot().hitCount()).isEqualTo(0);
    assertThat(cache.statsCounter().snapshot().missCount()).isEqualTo(0);
    assertThat(cache.statsCounter().snapshot().loadSuccessCount()).isEqualTo(0);
    assertThat(cache.computeIfAbsent(
        2, k -> 20, /* recordStats= */ true, /* recordLoad= */ true)).isEqualTo(20);
    assertThat(cache.statsCounter().snapshot().loadSuccessCount()).isEqualTo(1);
    assertThat(cache.computeIfPresent(2, (k, v) -> v + 1)).isEqualTo(21);
    assertThat(cache.statsCounter().snapshot().loadSuccessCount()).isEqualTo(2);
    assertThat(cache.compute(
        3, (k, v) -> 30, null, /* recordLoad= */ false, null)).isEqualTo(30);
    assertThat(cache.statsCounter().snapshot().loadSuccessCount()).isEqualTo(2);
    assertThat(cache.compute(
        4, (k, v) -> 40, null, /* recordLoad= */ true, null)).isEqualTo(40);
    assertThat(cache.statsCounter().snapshot().loadSuccessCount()).isEqualTo(3);
    assertThat(cache.merge(4, 1, Integer::sum)).isEqualTo(41);
    assertThat(cache.statsCounter().snapshot().loadSuccessCount()).isEqualTo(4);
  }

  @Test
  void manualFastPath_listenersTakeSlowPath() {
    var events = new ArrayList<Map.Entry<Integer, RemovalCause>>();
    var cache = new UnboundedLocalCache<Integer, Integer>(
        Caffeine.newBuilder()
            .executor(Runnable::run)
            .removalListener((@Nullable Integer k, @Nullable Integer v, RemovalCause cause) ->
                events.add(Map.entry(requireNonNull(k), cause))),
        /* isAsync= */ false, /* canRefresh= */ false);
    assertThat(cache.put(1, 10)).isNull();
    assertThat(cache.put(1, 11)).isEqualTo(10);
    assertThat(cache.replace(1, 12)).isEqualTo(11);
    assertThat(cache.replace(1, 12, 13,
        /* shouldDiscardRefresh= */ false, /* quietly= */ false)).isTrue();
    assertThat(cache.merge(1, 1, Integer::sum)).isEqualTo(14);
    assertThat(cache.computeIfPresent(1, (k, v) -> v + 1)).isEqualTo(15);
    assertThat(cache.compute(
        1, (k, v) -> requireNonNull(v) + 1, null, /* recordLoad= */ false, null)).isEqualTo(16);
    assertThat(cache.remove(1)).isEqualTo(16);
    assertThat(cache.put(2, 20)).isNull();
    assertThat(cache.remove(2, 20)).isTrue();
    assertThat(cache.put(3, 30)).isNull();
    cache.clear();

    assertThat(events).containsExactly(
        Map.entry(1, RemovalCause.REPLACED),
        Map.entry(1, RemovalCause.REPLACED),
        Map.entry(1, RemovalCause.REPLACED),
        Map.entry(1, RemovalCause.REPLACED),
        Map.entry(1, RemovalCause.REPLACED),
        Map.entry(1, RemovalCause.REPLACED),
        Map.entry(1, RemovalCause.EXPLICIT),
        Map.entry(2, RemovalCause.EXPLICIT),
        Map.entry(3, RemovalCause.EXPLICIT)).inOrder();
  }

  @Test
  void replace_respectsShouldDiscardRefresh() {
    var cache = new UnboundedLocalCache<Integer, Integer>(
        Caffeine.newBuilder(), /* isAsync= */ false, /* canRefresh= */ true);
    assertThat(cache.put(1, 10)).isNull();
    assertThat(cache.put(2, 20)).isNull();
    cache.refreshes().put(1, new CompletableFuture<>());
    cache.refreshes().put(2, new CompletableFuture<>());

    assertThat(cache.replace(1, 10, 11,
        /* shouldDiscardRefresh= */ false, /* quietly= */ true)).isTrue();
    assertThat(cache.refreshes()).containsKey(1);

    assertThat(cache.replace(2, 20, 21,
        /* shouldDiscardRefresh= */ true, /* quietly= */ false)).isTrue();
    assertThat(cache.refreshes()).doesNotContainKey(2);
  }

  @Test
  void notifyRemoval_allowGc() {
    // A queued notification must not retain the cache, or a backlogged executor keeps every live
    // entry reachable after the caller has dropped the cache
    var tasks = new ArrayList<Runnable>();
    var reference = notifyingCache(tasks);

    assertThat(tasks).hasSize(1);
    GcFinalization.awaitClear(reference);
  }

  private static WeakReference<UnboundedLocalCache<Integer, Integer>> notifyingCache(
      List<Runnable> tasks) {
    RemovalListener<Integer, Integer> listener = (key, value, cause) -> {};
    var cache = new UnboundedLocalCache<Integer, Integer>(
        Caffeine.newBuilder().executor(tasks::add).removalListener(listener),
        /* isAsync= */ false, /* canRefresh= */ false);
    cache.notifyRemoval(1, 2, RemovalCause.EXPLICIT);
    return new WeakReference<>(cache);
  }
}
