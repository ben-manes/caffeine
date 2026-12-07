/*
 * Copyright 2016 Ben Manes. All Rights Reserved.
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
package com.github.benmanes.caffeine.jcache.expiry;

import static com.github.benmanes.caffeine.jcache.JCacheFixture.ENTRIES;
import static com.github.benmanes.caffeine.jcache.JCacheFixture.EXPIRY_DURATION;
import static com.github.benmanes.caffeine.jcache.JCacheFixture.KEYS;
import static com.github.benmanes.caffeine.jcache.JCacheFixture.KEY_1;
import static com.github.benmanes.caffeine.jcache.JCacheFixture.VALUE_1;
import static com.github.benmanes.caffeine.jcache.JCacheFixture.VALUE_2;
import static com.github.benmanes.caffeine.jcache.JCacheFixture.VALUE_3;
import static com.github.benmanes.caffeine.jcache.JCacheFixture.getExpirable;
import static com.github.benmanes.caffeine.jcache.JCacheFixture.getNativeExpiresAfter;
import static com.github.benmanes.caffeine.jcache.JCacheFixture.getStatistics;
import static com.google.common.truth.Truth.assertThat;
import static java.util.Objects.requireNonNull;

import java.util.HashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import javax.cache.expiry.AccessedExpiryPolicy;
import javax.cache.expiry.Duration;
import javax.cache.expiry.ExpiryPolicy;
import javax.cache.integration.CompletionListenerFuture;
import javax.cache.processor.EntryProcessorResult;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.jcache.JCacheFixture;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Maps;

/**
 * The test cases that ensure the <code>expiry for access</code> time is updated for the accessed
 * entries. The TCK asserts that the {@link ExpiryPolicy#getExpiryForAccess()} is only called for
 * the following methods, but does not check that the expiration time was updated.
 * <ul>
 *   <li>get
 *   <li>getAll
 *   <li>invoke
 *   <li>invokeAll
 *   <li>conditional remove (failure)
 *   <li>conditional replace (failure)
 * </ul>
 *
 * @author ben.manes@gmail.com (Ben Manes)
 */
final class JCacheAccessExpiryTest {

  private static JCacheFixture jcacheFixture() {
    var fixture = JCacheFixture.builder()
        .configure(config -> {
          config.setExpiryPolicyFactory(() -> new AccessedExpiryPolicy(
              new Duration(TimeUnit.MILLISECONDS, EXPIRY_DURATION.toMillis())));
          config.setStatisticsEnabled(true);
        }).build();
    for (int i = 0; i < 100; i++) {
      fixture.jcacheLoading().put(i, -i);
      fixture.jcache().put(i, -i);
    }
    return fixture;
  }

  /* --------------- containsKey --------------- */

  @Test
  void containsKey_expired() {
    try (var fixture = jcacheFixture()) {
      fixture.jcache().put(KEY_1, VALUE_1);
      fixture.advanceHalfExpiry();
      assertThat(fixture.jcache().get(KEY_1)).isEqualTo(VALUE_1);
      fixture.advanceHalfExpiry();
      assertThat(fixture.jcache().containsKey(KEY_1)).isTrue();
      fixture.ticker().setAutoIncrementStep(EXPIRY_DURATION);

      assertThat(fixture.jcache().containsKey(KEY_1)).isFalse();
      assertThat(getExpirable(fixture.jcache(), KEY_1)).isNull();
    }
  }

  /* --------------- get --------------- */

  @Test
  void get_absent() {
    try (var fixture = jcacheFixture()) {
      assertThat(fixture.jcache().get(KEY_1)).isEqualTo(VALUE_1);

      fixture.advancePastExpiry();
      assertThat(fixture.jcache().get(KEY_1)).isNull();
      assertThat(getExpirable(fixture.jcache(), KEY_1)).isNull();
    }
  }

  @ParameterizedTest @ValueSource(booleans = {false, true})
  void get_present(boolean eternal) {
    try (var fixture = jcacheFixture()) {
      var expirable = getExpirable(fixture.jcache(), KEY_1);
      assertThat(expirable).isNotNull();
      if (eternal) {
        expirable.setExpireTimeMillis(Long.MAX_VALUE);
      }

      fixture.advanceHalfExpiry();
      assertThat(fixture.jcache().get(KEY_1)).isEqualTo(VALUE_1);
      assertThat(expirable.getExpireTimeMillis())
          .isEqualTo(fixture.currentTime().plus(EXPIRY_DURATION).toMillis());
    }
  }

  @Test
  void get_expired() {
    try (var fixture = jcacheFixture()) {
      fixture.jcache().put(KEY_1, VALUE_1);
      fixture.advanceHalfExpiry();
      assertThat(fixture.jcache().get(KEY_1)).isEqualTo(VALUE_1);
      fixture.advanceHalfExpiry();
      assertThat(fixture.jcache().containsKey(KEY_1)).isTrue();
      fixture.ticker().setAutoIncrementStep(EXPIRY_DURATION.dividedBy(2));

      assertThat(fixture.jcache().get(KEY_1)).isNull();
      assertThat(getExpirable(fixture.jcache(), KEY_1)).isNull();
    }
  }

  @Test
  @SuppressWarnings("CheckReturnValue")
  void get_concurrentRead_extendsNativeExpiration() {
    var fixtureRef = new AtomicReference<JCacheFixture>();
    var armed = new AtomicBoolean();
    try (var fixture = JCacheFixture.builder()
        .configure(config -> {
          config.setExpiryPolicyFactory(() -> new AccessedExpiryPolicy(
              new Duration(TimeUnit.MILLISECONDS, EXPIRY_DURATION.toMillis())));
          config.setExecutorFactory(() -> task -> {
            if (armed.getAndSet(false)) {
              // A core read re-derives the native deadline from the wrapper; a quiet one would not
              getExpirable(requireNonNull(fixtureRef.get()).jcache(), KEY_1);
            }
            task.run();
          });
        }).build()) {
      fixtureRef.set(fixture);
      fixture.jcache().put(KEY_1, VALUE_1);
      fixture.ticker().advance(EXPIRY_DURATION.dividedBy(2));
      fixture.jcache().unwrap(Cache.class).cleanUp();

      // The get's rescheduling of the native timer submits maintenance, where a read re-derives the
      // native deadline from the entry's timestamp; it must see the extended one
      armed.set(true);
      assertThat(fixture.jcache().get(KEY_1)).isEqualTo(VALUE_1);
      assertNativeExpiryExtended(fixture);
      fixture.ticker().advance(EXPIRY_DURATION.multipliedBy(3).dividedBy(4));

      assertThat(getExpirable(fixture.jcache(), KEY_1)).isNotNull();
    }
  }

  @Test
  void get_sameMillisecond_keepsNativeExpiration() {
    try (var fixture = JCacheFixture.builder()
        .configure(config -> config.setExpiryPolicyFactory(() -> new AccessedExpiryPolicy(
            new Duration(TimeUnit.MILLISECONDS, EXPIRY_DURATION.toMillis()))))
        .build()) {
      // Start at a millisecond's first nanosecond, so that the get below falls in the put's
      long now = fixture.ticker().read();
      long millis = TimeUnit.NANOSECONDS.toMillis(now);
      long start = (millis < 0)
          ? TimeUnit.MILLISECONDS.toNanos(millis) + 1
          : TimeUnit.MILLISECONDS.toNanos(millis + 1);
      fixture.ticker().advance(java.time.Duration.ofNanos(start - now));
      fixture.jcache().put(KEY_1, VALUE_1);

      // The access computes the deadline that the put stored, so the native timer is not rewritten
      fixture.ticker().advance(java.time.Duration.ofNanos(500_000));
      assertThat(fixture.jcache().get(KEY_1)).isEqualTo(VALUE_1);
      assertThat(getNativeExpiresAfter(fixture.jcache(), KEY_1))
          .isEqualTo(EXPIRY_DURATION.minusNanos(500_000));
    }
  }

  /* --------------- get (loading) --------------- */

  @Test
  void get_loading_absent() {
    try (var fixture = jcacheFixture()) {
      assertThat(fixture.jcacheLoading().get(KEY_1)).isEqualTo(VALUE_1);

      fixture.advancePastExpiry();
      assertThat(fixture.jcacheLoading().get(KEY_1)).isEqualTo(KEY_1);

      var expirable = getExpirable(fixture.jcacheLoading(), KEY_1);
      assertThat(expirable).isNotNull();
      assertThat(expirable.getExpireTimeMillis())
          .isEqualTo(fixture.currentTime().plus(EXPIRY_DURATION).toMillis());
    }
  }

  @ParameterizedTest @ValueSource(booleans = {false, true})
  void get_loading_present(boolean eternal) {
    try (var fixture = jcacheFixture()) {
      var expirable = getExpirable(fixture.jcacheLoading(), KEY_1);
      assertThat(expirable).isNotNull();
      if (eternal) {
        expirable.setExpireTimeMillis(Long.MAX_VALUE);
      }

      fixture.advanceHalfExpiry();
      assertThat(fixture.jcacheLoading().get(KEY_1)).isEqualTo(VALUE_1);
      assertThat(expirable).isNotNull();
      assertThat(expirable.getExpireTimeMillis())
          .isEqualTo(fixture.currentTime().plus(EXPIRY_DURATION).toMillis());
    }
  }

  /* --------------- getAllPresent --------------- */

  @Test
  void getAll_absent() {
    try (var fixture = jcacheFixture()) {
      assertThat(fixture.jcache().getAll(KEYS)).isEqualTo(ENTRIES);

      fixture.advancePastExpiry();
      assertThat(fixture.jcache().getAll(KEYS)).isEmpty();

      for (Integer key : KEYS) {
        assertThat(getExpirable(fixture.jcache(), key)).isNull();
      }
    }
  }

  @ParameterizedTest @ValueSource(booleans = {false, true})
  void getAll_present(boolean eternal) {
    try (var fixture = jcacheFixture()) {
      for (Integer key : KEYS) {
        var expirable = getExpirable(fixture.jcache(), key);
        assertThat(expirable).isNotNull();
        if (eternal) {
          expirable.setExpireTimeMillis(Long.MAX_VALUE);
        }
      }

      fixture.advanceHalfExpiry();
      assertThat(fixture.jcache().getAll(KEYS)).isEqualTo(ENTRIES);

      for (Integer key : KEYS) {
        var expirable = getExpirable(fixture.jcache(), key);
        assertThat(expirable).isNotNull();
        assertThat(expirable.getExpireTimeMillis())
            .isEqualTo(fixture.currentTime().plus(EXPIRY_DURATION).toMillis());
      }
    }
  }

  /* --------------- loadAll --------------- */

  @ParameterizedTest @ValueSource(booleans = {false, true})
  void loadAll_present(boolean eternal) throws InterruptedException, ExecutionException {
    try (var fixture = jcacheFixture()) {
      var deadlines = new HashMap<Integer, Long>();
      for (Integer key : KEYS) {
        var expirable = requireNonNull(getExpirable(fixture.jcacheLoading(), key));
        if (eternal) {
          expirable.setExpireTimeMillis(Long.MAX_VALUE);
        }
        deadlines.put(key, expirable.getExpireTimeMillis());
      }
      fixture.advanceHalfExpiry();

      var listener = new CompletionListenerFuture();
      fixture.jcacheLoading().loadAll(KEYS, /* replaceExistingValues= */ false, listener);
      listener.get();

      for (Integer key : KEYS) {
        var expirable = getExpirable(fixture.jcacheLoading(), key);
        assertThat(expirable).isNotNull();
        assertThat(expirable.get()).isEqualTo(ENTRIES.get(key));
        assertThat(expirable.getExpireTimeMillis()).isEqualTo(deadlines.get(key));
      }
    }
  }

  /* --------------- invoke --------------- */

  @Test
  void invoke_absent() {
    try (var fixture = jcacheFixture()) {
      assertThat(fixture.jcache().get(KEY_1)).isEqualTo(VALUE_1);

      fixture.advancePastExpiry();
      var result = fixture.jcache().invoke(KEY_1, (entry, args) -> entry.getValue());
      assertThat(result).isNull();

      assertThat(getExpirable(fixture.jcache(), KEY_1)).isNull();
    }
  }

  @ParameterizedTest @ValueSource(booleans = {false, true})
  void invoke_present(boolean eternal) {
    try (var fixture = jcacheFixture()) {
      var expirable = getExpirable(fixture.jcache(), KEY_1);
      assertThat(expirable).isNotNull();
      if (eternal) {
        expirable.setExpireTimeMillis(Long.MAX_VALUE);
      }

      fixture.advanceHalfExpiry();
      Integer result = fixture.jcache().invoke(KEY_1, (entry, args) -> entry.getValue());
      assertThat(result).isEqualTo(VALUE_1);
      assertThat(expirable.getExpireTimeMillis())
          .isEqualTo(fixture.currentTime().plus(EXPIRY_DURATION).toMillis());
    }
  }

  @Test
  void invoke_present_extendsNativeExpiration() {
    try (var fixture = jcacheFixture()) {
      fixture.ticker().advance(EXPIRY_DURATION.dividedBy(2));

      // An EntryProcessor read extends the access expiry from inside invoke's compute lambda; the
      // native timer is rescheduled by the compute's expiry, not a bin-lock-held setExpiresAfter.
      Integer result = fixture.jcache().invoke(KEY_1, (entry, args) -> entry.getValue());
      assertThat(result).isEqualTo(VALUE_1);
      assertNativeExpiryExtended(fixture);
      fixture.ticker().advance(EXPIRY_DURATION.multipliedBy(3).dividedBy(4));

      assertThat(getExpirable(fixture.jcache(), KEY_1)).isNotNull();
    }
  }

  @Test
  void invoke_existsOnly_doesNotExtendAccessExpiry() {
    try (var fixture = jcacheFixture()) {
      var expirable = getExpirable(fixture.jcache(), KEY_1);
      requireNonNull(expirable);
      long expireTimeBefore = expirable.getExpireTimeMillis();

      // Advance the ticker so any access-expiry update would be observable as a
      // different expireTimeMillis (currentTime+duration != expireTimeBefore).
      fixture.advanceHalfExpiry();

      var result = fixture.jcache().invoke(KEY_1, (entry, args) -> entry.exists());
      assertThat(expirable.getExpireTimeMillis()).isEqualTo(expireTimeBefore);
      assertThat(result).isTrue();
    }
  }

  /* --------------- invokeAll --------------- */

  @Test
  void invokeAll_absent() {
    try (var fixture = jcacheFixture()) {
      assertThat(fixture.jcache().getAll(KEYS)).isEqualTo(ENTRIES);

      fixture.advancePastExpiry();
      assertThat(fixture.jcache().invokeAll(KEYS, (entry, args) -> entry.getValue())).isEmpty();

      for (Integer key : KEYS) {
        assertThat(getExpirable(fixture.jcache(), key)).isNull();
      }
    }
  }

  @Test
  void invokeAll_present() {
    try (var fixture = jcacheFixture()) {
      fixture.advanceHalfExpiry();
      var result = fixture.jcache().invokeAll(KEYS, (entry, args) -> entry.getValue());
      var unwrapped = ImmutableMap.copyOf(Maps.transformValues(result, EntryProcessorResult::get));
      assertThat(unwrapped).isEqualTo(ENTRIES);

      for (Integer key : KEYS) {
        var expirable = getExpirable(fixture.jcache(), key);
        assertThat(expirable).isNotNull();
        assertThat(expirable.getExpireTimeMillis())
            .isEqualTo(fixture.currentTime().plus(EXPIRY_DURATION).toMillis());
      }
    }
  }

  /* --------------- conditional remove --------------- */

  @Test
  void removeConditionally_mismatch() {
    try (var fixture = jcacheFixture()) {
      fixture.advanceHalfExpiry();
      assertThat(fixture.jcache().remove(KEY_1, VALUE_2)).isFalse();

      var expirable = getExpirable(fixture.jcache(), KEY_1);
      assertThat(expirable).isNotNull();
      assertThat(expirable.getExpireTimeMillis())
          .isEqualTo(fixture.currentTime().plus(EXPIRY_DURATION).toMillis());
    }
  }

  @Test
  void removeConditionally_mismatch_extendsNativeExpiration() {
    try (var fixture = jcacheFixture()) {
      fixture.ticker().advance(EXPIRY_DURATION.dividedBy(2));

      // A failed conditional remove extends the access expiry from inside its compute lambda. The
      // native timer must be rescheduled by the compute's expiry, not an explicit setExpiresAfter
      // under the bin lock, so the entry survives past its original deadline instead of being
      // evicted early.
      assertThat(fixture.jcache().remove(KEY_1, VALUE_2)).isFalse();
      assertNativeExpiryExtended(fixture);
      fixture.ticker().advance(EXPIRY_DURATION.multipliedBy(3).dividedBy(4));

      assertThat(getExpirable(fixture.jcache(), KEY_1)).isNotNull();
    }
  }

  @Test
  @SuppressWarnings("PreferJavaTimeOverload")
  void removeConditionally_stats() {
    try (var fixture = jcacheFixture()) {
      fixture.jcache().getCacheManager().enableStatistics(fixture.jcache().getName(), true);
      fixture.ticker().setAutoIncrementStep(1, TimeUnit.SECONDS);
      assertThat(fixture.jcache().remove(KEY_1, VALUE_1)).isTrue();
      assertThat(getStatistics(fixture.jcache()).getAverageRemoveTime()).isGreaterThan(0);
    }
  }

  @Test
  @SuppressWarnings("PreferJavaTimeOverload")
  void removeConditionally_noStats() {
    try (var fixture = jcacheFixture()) {
      fixture.jcache().getCacheManager().enableStatistics(fixture.jcache().getName(), false);
      fixture.ticker().setAutoIncrementStep(1, TimeUnit.SECONDS);
      assertThat(fixture.jcache().remove(KEY_1, VALUE_1)).isTrue();
      assertThat(getStatistics(fixture.jcache()).getAverageRemoveTime()).isEqualTo(0);
    }
  }

  @ParameterizedTest @ValueSource(booleans = {false, true})
  void removeConditionally_mismatchAfterLockWait(boolean statistics) {
    checkMismatchAfterLockWait(statistics, cache -> cache.remove(KEY_1, VALUE_2));
  }

  /* --------------- conditional replace --------------- */

  @Test
  void replaceConditionally_mismatch() {
    try (var fixture = jcacheFixture()) {
      fixture.advanceHalfExpiry();
      assertThat(fixture.jcache().replace(KEY_1, VALUE_2, VALUE_3)).isFalse();

      var expirable = getExpirable(fixture.jcache(), KEY_1);
      assertThat(expirable).isNotNull();
      assertThat(expirable.getExpireTimeMillis())
          .isEqualTo(fixture.currentTime().plus(EXPIRY_DURATION).toMillis());
    }
  }

  @Test
  void replaceConditionally_mismatch_extendsNativeExpiration() {
    try (var fixture = jcacheFixture()) {
      fixture.ticker().advance(EXPIRY_DURATION.dividedBy(2));

      // As with a failed conditional remove, the native timer is rescheduled by the compute's
      // expiry rather than a bin-lock-held setExpiresAfter.
      assertThat(fixture.jcache().replace(KEY_1, VALUE_2, VALUE_3)).isFalse();
      assertNativeExpiryExtended(fixture);
      fixture.ticker().advance(EXPIRY_DURATION.multipliedBy(3).dividedBy(4));

      assertThat(getExpirable(fixture.jcache(), KEY_1)).isNotNull();
    }
  }

  @ParameterizedTest @ValueSource(booleans = {false, true})
  void replaceConditionally_mismatchAfterLockWait(boolean statistics) {
    checkMismatchAfterLockWait(statistics, cache -> cache.replace(KEY_1, VALUE_2, VALUE_3));
  }

  @Test
  @SuppressWarnings("PreferJavaTimeOverload")
  void replaceConditionally_stats() {
    try (var fixture = jcacheFixture()) {
      fixture.jcache().getCacheManager().enableStatistics(fixture.jcache().getName(), true);
      fixture.ticker().setAutoIncrementStep(1, TimeUnit.SECONDS);
      assertThat(fixture.jcache().replace(KEY_1, VALUE_1, VALUE_2)).isTrue();
      assertThat(getStatistics(fixture.jcache()).getAveragePutTime()).isGreaterThan(0);
    }
  }

  @Test
  @SuppressWarnings("PreferJavaTimeOverload")
  void replaceConditionally_noStats() {
    try (var fixture = jcacheFixture()) {
      fixture.jcache().getCacheManager().enableStatistics(fixture.jcache().getName(), false);
      fixture.ticker().setAutoIncrementStep(1, TimeUnit.SECONDS);
      assertThat(fixture.jcache().replace(KEY_1, VALUE_1, VALUE_2)).isTrue();
      assertThat(getStatistics(fixture.jcache()).getAveragePutTime()).isEqualTo(0);
    }
  }

  /**
   * Asserts that a conditional write that waits for the entry's lock and then mismatches dates the
   * access from when it holds the lock, whether or not statistics are enabled.
   */
  private static void checkMismatchAfterLockWait(
      boolean statistics, Predicate<javax.cache.Cache<Integer, Integer>> conditionalWrite) {
    try (var fixture = jcacheFixture()) {
      var cache = fixture.jcache();
      cache.getCacheManager().enableStatistics(cache.getName(), statistics);
      var holding = new CompletableFuture<@Nullable Void>();
      var release = new CompletableFuture<@Nullable Void>();
      var holder = CompletableFuture.runAsync(() -> cache.invoke(KEY_1, (entry, args) -> {
        holding.complete(null);
        return release.join();
      }));
      holding.join();

      var writer = new AtomicReference<@Nullable Thread>();
      var write = CompletableFuture.supplyAsync(() -> {
        writer.set(Thread.currentThread());
        return conditionalWrite.test(cache);
      });
      JCacheFixture.await().until(() -> {
        var thread = writer.get();
        return (thread != null) && (thread.getState() == Thread.State.BLOCKED);
      });
      fixture.ticker().advance(EXPIRY_DURATION.dividedBy(2));
      release.complete(null);
      assertThat(write.join()).isFalse();
      holder.join();

      var expirable = getExpirable(cache, KEY_1);
      assertThat(expirable).isNotNull();
      assertThat(requireNonNull(expirable).getExpireTimeMillis())
          .isEqualTo(fixture.currentTime().plus(EXPIRY_DURATION).toMillis());
    }
  }

  /**
   * Asserts that the access extended the native (Caffeine) timer to the full access duration, not
   * merely that the entry is still resident. The adapter holds its deadline in milliseconds while
   * the native timer is in nanoseconds, so the round trip loses a fraction of a millisecond.
   */
  private static void assertNativeExpiryExtended(JCacheFixture fixture) {
    var nativeExpiry = getNativeExpiresAfter(fixture.jcache(), KEY_1);
    assertThat(nativeExpiry).isNotNull();
    assertThat(requireNonNull(nativeExpiry).toMillis())
        .isAtLeast(EXPIRY_DURATION.toMillis() - 1);
    assertThat(requireNonNull(nativeExpiry).toMillis())
        .isAtMost(EXPIRY_DURATION.toMillis());
  }
}
