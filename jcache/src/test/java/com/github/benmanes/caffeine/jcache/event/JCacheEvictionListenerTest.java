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
package com.github.benmanes.caffeine.jcache.event;

import static com.google.common.truth.Truth.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import java.util.concurrent.TimeUnit;

import javax.cache.Cache;
import javax.cache.configuration.MutableCacheEntryListenerConfiguration;
import javax.cache.event.CacheEntryExpiredListener;
import javax.cache.event.CacheEntryRemovedListener;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mockito;

import com.github.benmanes.caffeine.cache.RemovalCause;
import com.github.benmanes.caffeine.cache.Ticker;
import com.github.benmanes.caffeine.jcache.Expirable;
import com.github.benmanes.caffeine.jcache.management.JCacheStatisticsMXBean;

/**
 * @author ben.manes@gmail.com (Ben Manes)
 */
final class JCacheEvictionListenerTest {

  @ParameterizedTest
  @EnumSource(names = {"COLLECTED", "EXPIRED", "SIZE"})
  void publishIfEvicted(RemovalCause cause) {
    var statistics = new JCacheStatisticsMXBean();
    EvictionListener entryListener = Mockito.mock();
    var dispatcher = new EventDispatcher<Integer, Integer>(Runnable::run);
    var listener = new JCacheEvictionListener<>(dispatcher, statistics, () -> 0L);
    dispatcher.register(new MutableCacheEntryListenerConfiguration<>(
        /* listenerFactory= */ () -> entryListener, /* filterFactory= */ null,
        /* isOldValueRequired= */ false, /* isSynchronous= */ false));
    try (Cache<Integer, Integer> cache = Mockito.mock()) {
      listener.setCache(cache);
    }
    statistics.enable(true);

    listener.onRemoval(1, new Expirable<>(2, 3), cause);
    if (cause == RemovalCause.EXPIRED) {
      verify(entryListener).onExpired(any());
    } else {
      verify(entryListener).onRemoved(any());
    }
    verifyNoMoreInteractions(entryListener);
    assertThat(statistics.getCacheEvictions()).isEqualTo(1L);
  }

  @ParameterizedTest
  @EnumSource(names = {"COLLECTED", "EXPIRED", "SIZE"})
  void publishIfEvicted_expired(RemovalCause cause) {
    var statistics = new JCacheStatisticsMXBean();
    EvictionListener entryListener = Mockito.mock();
    var dispatcher = new EventDispatcher<Integer, Integer>(Runnable::run);
    var listener = new JCacheEvictionListener<>(
        dispatcher, statistics, () -> TimeUnit.MILLISECONDS.toNanos(10));
    dispatcher.register(new MutableCacheEntryListenerConfiguration<>(
        /* listenerFactory= */ () -> entryListener, /* filterFactory= */ null,
        /* isOldValueRequired= */ false, /* isSynchronous= */ false));
    try (Cache<Integer, Integer> cache = Mockito.mock()) {
      listener.setCache(cache);
    }
    statistics.enable(true);

    // A vendor expiry can outlive the JCache deadline, so an eviction of an expired entry is one
    listener.onRemoval(1, new Expirable<>(2, 3), cause);
    verify(entryListener).onExpired(any());
    verifyNoMoreInteractions(entryListener);
    assertThat(statistics.getCacheEvictions()).isEqualTo(1L);
  }

  @ParameterizedTest
  @EnumSource(names = {"COLLECTED", "EXPIRED", "SIZE"})
  void publishIfEvicted_noListener(RemovalCause cause) {
    var statistics = new JCacheStatisticsMXBean();
    var dispatcher = new EventDispatcher<Integer, Integer>(Runnable::run);
    Ticker ticker = Mockito.mock();
    var listener = new JCacheEvictionListener<>(dispatcher, statistics, ticker);
    try (Cache<Integer, Integer> cache = Mockito.mock()) {
      listener.setCache(cache);
    }
    statistics.enable(true);

    // With no listener to publish to, an eviction does not read the ticker to date the deadline
    listener.onRemoval(1, new Expirable<>(2, 3), cause);
    verifyNoInteractions(ticker);
    assertThat(statistics.getCacheEvictions()).isEqualTo(1L);
  }

  interface EvictionListener extends CacheEntryRemovedListener<Integer, Integer>,
      CacheEntryExpiredListener<Integer, Integer> {}
}
