/*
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
package com.github.benmanes.caffeine.jcache;

import static com.github.benmanes.caffeine.jcache.JCacheFixture.ENTRIES;
import static com.github.benmanes.caffeine.jcache.JCacheFixture.EXPIRY_DURATION;
import static com.github.benmanes.caffeine.jcache.JCacheFixture.KEYS;
import static com.github.benmanes.caffeine.jcache.JCacheFixture.KEY_1;
import static com.github.benmanes.caffeine.jcache.JCacheFixture.KEY_2;
import static com.github.benmanes.caffeine.jcache.JCacheFixture.KEY_3;
import static com.github.benmanes.caffeine.jcache.JCacheFixture.START_TIME;
import static com.github.benmanes.caffeine.jcache.JCacheFixture.VALUE_1;
import static com.github.benmanes.caffeine.jcache.JCacheFixture.VALUE_2;
import static com.github.benmanes.caffeine.jcache.JCacheFixture.VALUE_3;
import static com.github.benmanes.caffeine.jcache.JCacheFixture.await;
import static com.github.benmanes.caffeine.jcache.JCacheFixture.getExpirable;
import static com.github.benmanes.caffeine.jcache.JCacheFixture.getStatistics;
import static com.github.benmanes.caffeine.jcache.JCacheFixture.nullRef;
import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkState;
import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static java.lang.Thread.State.BLOCKED;
import static java.lang.Thread.State.TERMINATED;
import static java.lang.Thread.State.TIMED_WAITING;
import static java.lang.Thread.State.WAITING;
import static java.util.Locale.US;
import static java.util.Objects.requireNonNull;
import static javax.cache.expiry.Duration.ETERNAL;
import static javax.cache.expiry.Duration.ONE_DAY;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyIterable;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.slf4j.event.Level.WARN;

import java.io.Closeable;
import java.io.IOException;
import java.io.Serializable;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import javax.cache.Cache;
import javax.cache.CacheException;
import javax.cache.configuration.CacheEntryListenerConfiguration;
import javax.cache.configuration.Configuration;
import javax.cache.configuration.Factory;
import javax.cache.configuration.FactoryBuilder;
import javax.cache.configuration.MutableCacheEntryListenerConfiguration;
import javax.cache.configuration.MutableConfiguration;
import javax.cache.event.CacheEntryCreatedListener;
import javax.cache.event.CacheEntryEvent;
import javax.cache.event.CacheEntryEventFilter;
import javax.cache.event.CacheEntryExpiredListener;
import javax.cache.event.CacheEntryListener;
import javax.cache.event.CacheEntryListenerException;
import javax.cache.event.CacheEntryRemovedListener;
import javax.cache.event.CacheEntryUpdatedListener;
import javax.cache.expiry.AccessedExpiryPolicy;
import javax.cache.expiry.CreatedExpiryPolicy;
import javax.cache.expiry.Duration;
import javax.cache.expiry.EternalExpiryPolicy;
import javax.cache.expiry.ExpiryPolicy;
import javax.cache.integration.CacheLoader;
import javax.cache.integration.CacheLoaderException;
import javax.cache.integration.CacheWriter;
import javax.cache.integration.CacheWriterException;
import javax.cache.integration.CompletionListener;
import javax.cache.integration.CompletionListenerFuture;
import javax.cache.processor.EntryProcessor;
import javax.cache.processor.EntryProcessorException;
import javax.cache.processor.MutableEntry;

import org.apache.commons.lang3.mutable.MutableInt;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import com.github.benmanes.caffeine.cache.LoadingCache;
import com.github.benmanes.caffeine.cache.Ticker;
import com.github.benmanes.caffeine.jcache.configuration.CaffeineConfiguration;
import com.github.benmanes.caffeine.jcache.copy.Copier;
import com.github.benmanes.caffeine.jcache.management.JmxRegistration;
import com.github.benmanes.caffeine.jcache.processor.Action;
import com.github.benmanes.caffeine.jcache.processor.EntryProcessorEntry;
import com.github.valfirst.slf4jtest.TestLoggerFactory;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Iterables;
import com.google.common.collect.Iterators;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.google.common.util.concurrent.UncheckedTimeoutException;
import com.google.common.util.concurrent.Uninterruptibles;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * @author github.com/kdombeck (Ken Dombeck)
 */
@SuppressFBWarnings("SIC_INNER_SHOULD_BE_STATIC_ANON")
final class CacheProxyTest {

  private static JCacheFixture jcacheFixture(CloseableCacheLoader loader,
      CloseableCacheWriter writer, CloseableExpiryPolicy expiry) {
    when(expiry.getExpiryForCreation()).thenReturn(ETERNAL);
    return JCacheFixture.builder()
        .configure(config -> {
          config.setExecutorFactory(MoreExecutors::directExecutor);
          config.setExpiryPolicyFactory(() -> expiry);
          config.setCacheLoaderFactory(() -> loader);
          config.setCacheWriterFactory(() -> writer);
          config.setStatisticsEnabled(true);
          config.setWriteThrough(false);
          config.setReadThrough(false);
        }).loading(config -> config.setReadThrough(true)).build();
  }

  /**
   * Returns a fixture whose entries are eternal and whose clock reads below zero, where
   * {@code Expirable.hasExpired} overflows to expired unless the eternal check comes first.
   */
  private static JCacheFixture eternalFixtureWithNegativeClock() {
    return JCacheFixture.builder()
        .configure(config -> {
          config.setExpiryPolicyFactory(EternalExpiryPolicy.factoryOf());
          config.setTickerFactory(() -> () -> -TimeUnit.SECONDS.toNanos(1));
          config.setStatisticsEnabled(true);
        }).build();
  }

  @Test
  @SuppressFBWarnings("SPP_NON_USEFUL_TOSTRING")
  @SuppressWarnings({ "ObjectToString", "unchecked" })
  void getConfiguration_immutable() throws IOException {
    try (CloseableCacheEntryListener listener = Mockito.mock();
        var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      var config = fixture.jcache().getConfiguration(CaffeineConfiguration.class);
      var type = UnsupportedOperationException.class;

      assertThrows(type, () -> config.getCacheEntryListenerConfigurations().iterator().remove());
      assertThrows(type, () -> config.addCacheEntryListenerConfiguration(nullRef()));
      assertThrows(type, () -> config.setCacheLoaderFactory(nullRef()));
      assertThrows(type, () -> config.setCacheWriterFactory(nullRef()));
      assertThrows(type, () -> config.setCopierFactory(nullRef()));
      assertThrows(type, () -> config.setExecutorFactory(nullRef()));
      assertThrows(type, () -> config.setExpireAfterAccess(OptionalLong.empty()));
      assertThrows(type, () -> config.setExpireAfterWrite(OptionalLong.empty()));
      assertThrows(type, () -> config.setExpiryFactory(Optional.empty()));
      assertThrows(type, () -> config.setExpiryPolicyFactory(nullRef()));
      assertThrows(type, () -> config.setManagementEnabled(false));
      assertThrows(type, () -> config.setMaximumSize(OptionalLong.empty()));
      assertThrows(type, () -> config.setMaximumWeight(OptionalLong.empty()));
      assertThrows(type, () -> config.setNativeStatisticsEnabled(false));
      assertThrows(type, () -> config.setReadThrough(false));
      assertThrows(type, () -> config.setRefreshAfterWrite(OptionalLong.empty()));
      assertThrows(type, () -> config.setSchedulerFactory(nullRef()));
      assertThrows(type, () -> config.setStatisticsEnabled(false));
      assertThrows(type, () -> config.setStoreByValue(false));
      assertThrows(type, () -> config.setTickerFactory(nullRef()));
      assertThrows(type, () -> config.setTypes(String.class, String.class));
      assertThrows(type, () -> config.setWeigherFactory(Optional.empty()));
      assertThrows(type, () -> config.setWriteThrough(false));

      assertThat(config).isEqualTo(fixture.jcacheConfiguration());
      assertThat(config.toString()).isEqualTo(fixture.jcacheConfiguration().toString());

      var configuration = new MutableCacheEntryListenerConfiguration<>(
          /* listenerFactory= */ () -> listener, /* filterFactory= */ () -> event -> true,
          /* isOldValueRequired= */ false, /* isSynchronous= */ false);
      fixture.jcache().registerCacheEntryListener(configuration);
      assertThat(config.getCacheEntryListenerConfigurations()).hasSize(0);

      var config2 = fixture.jcache().getConfiguration(CaffeineConfiguration.class);
      assertThat(config2).isNotEqualTo(config);
      assertThat(config2.getCacheEntryListenerConfigurations()
          .spliterator().estimateSize()).isEqualTo(1);
      assertThat(config2.getCacheEntryListenerConfigurations()).hasSize(1);
      assertThat(config2.getCacheEntryListenerConfigurations().toString())
          .isEqualTo(List.of(configuration).toString());
    }
  }

  @Test
  void loadAll() throws IOException, InterruptedException, ExecutionException {
    try (CloseableCacheLoader loader = Mockito.mock();
        var fixture = jcacheFixture(loader, Mockito.mock(), Mockito.mock())) {
      fixture.jcache().put(KEY_1, VALUE_1);
      when(loader.loadAll(anyIterable()))
          .thenReturn(ImmutableMap.of(KEY_1, VALUE_3, KEY_2, VALUE_2, KEY_3, VALUE_3));

      // Keeping the existing values loads only the absent keys and leaves the present one alone
      var completionListener = new CompletionListenerFuture();
      fixture.jcache().loadAll(KEYS, /* replaceExistingValues= */ false, completionListener);
      completionListener.get();
      assertThat(fixture.jcache()).containsExactlyElementsIn(ENTRIES.entrySet());
      verify(loader).loadAll(List.of(KEY_2, KEY_3));
    }
  }

  @Test
  void loadAll_empty() throws InterruptedException, ExecutionException {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      var completionListener = new CompletionListenerFuture();
      fixture.jcache().loadAll(KEYS, /* replaceExistingValues= */ false, completionListener);
      completionListener.get();
      assertThat(fixture.jcache()).isEmpty();
    }
  }

  @Test
  void loadAll_listenerError() throws IOException {
    // a synchronous entry listener failing with an Error completes the dispatcher's chain
    // exceptionally, which is reported to the completion listener as a CacheLoaderException
    try (CloseableCacheLoader loader = Mockito.mock();
        var fixture = jcacheFixture(loader, Mockito.mock(), Mockito.mock())) {
      when(loader.loadAll(anyIterable())).thenReturn(ImmutableMap.of(KEY_1, VALUE_1));
      CacheEntryCreatedListener<Integer, Integer> listener = events -> {
        throw new AssertionError();
      };
      fixture.jcache().registerCacheEntryListener(new MutableCacheEntryListenerConfiguration<>(
          () -> listener, /* filterFactory= */ null,
          /* isOldValueRequired= */ false, /* isSynchronous= */ true));

      var completionListener = new CompletionListenerFuture();
      fixture.jcache().loadAll(Set.of(KEY_1),
          /* replaceExistingValues= */ true, completionListener);
      var e = assertThrows(ExecutionException.class, completionListener::get);
      assertThat(e).hasCauseThat().isInstanceOf(CacheLoaderException.class);
    }
  }

  @Test
  @SuppressWarnings("NullableProblems")
  void loadAll_nullMapping() throws IOException, InterruptedException, ExecutionException {
    try (CloseableCacheLoader loader = Mockito.mock();
        var fixture = jcacheFixture(loader, Mockito.mock(), Mockito.mock())) {
      var result = new HashMap<@Nullable Integer, @Nullable Integer>();
      result.put(null, VALUE_1);
      result.put(KEY_1, null);

      var completionListener = new CompletionListenerFuture();
      when(loader.loadAll(anyIterable())).thenReturn(result);
      fixture.jcache().loadAll(KEYS, /* replaceExistingValues= */ false, completionListener);
      completionListener.get();
      assertThat(fixture.jcache()).isEmpty();
    }
  }

  @Test
  @SuppressWarnings("NullableProblems")
  void loadAll_replaceExisting_nullMapping()
      throws IOException, InterruptedException, ExecutionException {
    try (CloseableCacheLoader loader = Mockito.mock();
        var fixture = jcacheFixture(loader, Mockito.mock(), Mockito.mock())) {
      var result = new HashMap<@Nullable Integer, @Nullable Integer>();
      result.put(KEY_1, VALUE_1);
      result.put(KEY_2, null);
      result.put(null, VALUE_3);

      var completionListener = new CompletionListenerFuture();
      when(loader.loadAll(anyIterable())).thenReturn(result);
      fixture.jcache().loadAll(KEYS, /* replaceExistingValues= */ true, completionListener);
      completionListener.get();
      assertThat(fixture.jcache()).containsExactlyElementsIn(Map.of(KEY_1, VALUE_1).entrySet());
    }
  }

  @Test
  void loadAll_doesNotRecordHitsOrMisses() throws Exception {
    // JSR-107 1.1.1 §12.4 records no puts, removals, hits, or misses for loadAll, so it must not
    // touch these counters, even on the keep-existing path that examines present entries
    try (var fixture = JCacheFixture.builder()
        .configure(config -> config.setExecutorFactory(MoreExecutors::directExecutor))
        .build()) {
      fixture.jcacheLoading().put(KEY_1, VALUE_1);
      fixture.cacheManager().enableStatistics(
          fixture.jcacheLoading().getName(), /* enabled = */ true);

      var stats = JCacheFixture.getStatistics(fixture.jcacheLoading());
      long hitsBefore = stats.getCacheHits();
      long missesBefore = stats.getCacheMisses();
      long putsBefore = stats.getCachePuts();

      var completionListener = new CompletionListenerFuture();
      fixture.jcacheLoading().loadAll(KEYS,
          /* replaceExistingValues= */ false, completionListener);
      completionListener.get();

      assertThat(stats.getCacheHits()).isEqualTo(hitsBefore);
      assertThat(stats.getCacheMisses()).isEqualTo(missesBefore);
      assertThat(stats.getCachePuts()).isEqualTo(putsBefore);
    }
  }

  @Test
  void iterator_recordsHitPerYield() {
    // JSR-107 1.1.1 §12.4 counts a hit for every entry that iterator() yields
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      fixture.jcache().put(KEY_1, VALUE_1);
      fixture.jcache().put(KEY_2, VALUE_2);
      fixture.jcache().put(KEY_3, VALUE_3);

      var stats = JCacheFixture.getStatistics(fixture.jcache());
      long hitsBefore = stats.getCacheHits();
      int size = Iterators.size(fixture.jcache().iterator());
      assertThat(size).isEqualTo(3);
      assertThat(stats.getCacheHits() - hitsBefore).isEqualTo(3);
    }
  }

  @Test
  void get_expired_statsDisabled_returnsNull() {
    // Covers the statsEnabled=false branch on the expired-entry early return.
    // The auto-increment pattern keeps the entry visible to cache.getIfPresent
    // (so JCache reaches its expiry check) while the subsequent ticker read
    // inside the get() flow pushes millis past the entry's expireTimeMillis.
    CacheEntryExpiredListener<Integer, Integer> listener = Mockito.mock();
    ExpiryPolicy expiry = Mockito.mock();
    when(expiry.getExpiryForCreation()).thenReturn(Duration.ONE_MINUTE);
    try (var fixture = JCacheFixture.builder()
        .configure(config -> {
          config.setExecutorFactory(MoreExecutors::directExecutor);
          config.setExpiryPolicyFactory(() -> expiry);
          config.addCacheEntryListenerConfiguration(new MutableCacheEntryListenerConfiguration<>(
              /* listenerFactory= */ () -> listener, /* filterFactory= */ null,
              /* isOldValueRequired= */ false, /* isSynchronous= */ true));
        }).build()) {
      fixture.jcache().put(KEY_1, VALUE_1);
      fixture.ticker().setAutoIncrementStep(EXPIRY_DURATION.dividedBy(2));
      assertThat(fixture.jcache().get(KEY_1)).isNull();

      // The get removes the expired entry itself and publishes EXPIRED, which native expiry's quiet
      // removal would not
      verify(listener).onExpired(any());
    }
  }

  @Test
  void loadAll_cacheLoaderException_unwrapped() {
    var cle = new CacheLoaderException("test");
    CacheLoader<Integer, Integer> loader = Mockito.mock();
    when(loader.loadAll(anyIterable())).thenThrow(cle);
    try (var fixture = JCacheFixture.builder()
        .configure(config -> {
          config.setExecutorFactory(MoreExecutors::directExecutor);
          config.setCacheLoaderFactory(() -> loader);
        }).build()) {
      CompletionListener listener = Mockito.mock();
      fixture.jcache().loadAll(KEYS, /* replaceExistingValues= */ true, listener);
      verify(listener).onException(cle);
    }
  }

  @Test
  void iterator_remove_calledTwice_throwsISE() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      fixture.jcache().put(KEY_1, VALUE_1);
      var iter = fixture.jcache().iterator();
      iter.next();
      iter.remove();
      assertThrows(IllegalStateException.class, iter::remove);
    }
  }

  @Test
  void iterator_remove_listenerFails_doesNotRemoveReplacement() {
    CacheEntryRemovedListener<Integer, Integer> listener = Mockito.mock();
    var failure = new CacheEntryListenerException("listener");
    doThrow(failure).doNothing().when(listener).onRemoved(anyIterable());
    try (var fixture = JCacheFixture.builder().build();
        var cache = fixture.jcache()) {
      cache.registerCacheEntryListener(new MutableCacheEntryListenerConfiguration<>(
          () -> listener, /* filterFactory= */ null,
          /* isOldValueRequired= */ false, /* isSynchronous= */ true));
      cache.put(KEY_1, VALUE_1);
      var iterator = cache.iterator();
      iterator.next();

      // Listener failure leaves the removal committed and consumes its one removal opportunity.
      assertThat(assertThrows(CacheEntryListenerException.class, iterator::remove))
          .isSameInstanceAs(failure);
      assertThat(cache.containsKey(KEY_1)).isFalse();

      cache.put(KEY_1, VALUE_2);
      assertThrows(IllegalStateException.class, iterator::remove);
      assertThat(cache.get(KEY_1)).isEqualTo(VALUE_2);
      verify(listener).onRemoved(anyIterable());
    }
  }

  @Test
  void iterator_remove_listenerFails_doesNotDeleteTwice() throws IOException {
    CacheEntryRemovedListener<Integer, Integer> listener = Mockito.mock();
    var failure = new CacheEntryListenerException("listener");
    doThrow(failure).when(listener).onRemoved(anyIterable());
    try (CloseableCacheWriter writer = Mockito.mock();
        var fixture = JCacheFixture.builder().configure(config -> {
          config.setCacheWriterFactory(() -> writer);
          config.setWriteThrough(true);
        }).build();
        var cache = fixture.jcache()) {
      cache.registerCacheEntryListener(new MutableCacheEntryListenerConfiguration<>(
          () -> listener, /* filterFactory= */ null,
          /* isOldValueRequired= */ false, /* isSynchronous= */ true));
      cache.put(KEY_1, VALUE_1);
      var iterator = cache.iterator();
      iterator.next();

      assertThat(assertThrows(CacheEntryListenerException.class, iterator::remove))
          .isSameInstanceAs(failure);
      assertThat(cache.containsKey(KEY_1)).isFalse();
      verify(writer).delete(KEY_1);

      assertThrows(IllegalStateException.class, iterator::remove);
      verify(writer).delete(KEY_1);
      verify(listener).onRemoved(anyIterable());
    }
  }

  @Test
  void iterator_remove_writerFails_remainsRetryable() throws IOException {
    try (CloseableCacheWriter writer = Mockito.mock();
        var fixture = JCacheFixture.builder().configure(config -> {
          config.setCacheWriterFactory(() -> writer);
          config.setWriteThrough(true);
        }).build();
        var cache = fixture.jcache()) {
      var failure = new CacheWriterException("writer");
      doThrow(failure).doNothing().when(writer).delete(KEY_1);
      cache.put(KEY_1, VALUE_1);
      var iterator = cache.iterator();
      iterator.next();

      assertThat(assertThrows(CacheWriterException.class, iterator::remove))
          .isSameInstanceAs(failure);
      assertThat(cache.get(KEY_1)).isEqualTo(VALUE_1);

      iterator.remove();
      assertThat(cache.containsKey(KEY_1)).isFalse();
      assertThrows(IllegalStateException.class, iterator::remove);
      verify(writer, Mockito.times(2)).delete(KEY_1);
    }
  }

  @Test
  void iterator_remove_valueChangedConcurrently_removesByKey() {
    // EntryIterator.remove removes the last-returned key unconditionally (weakly consistent
    // iterator, RI/BLC/ULC/CHM parity), even when the value was replaced between next() and
    // remove()
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      fixture.jcache().put(KEY_1, VALUE_1);
      var iter = fixture.jcache().iterator();
      iter.next();
      fixture.jcache().put(KEY_1, VALUE_2);
      iter.remove();
      assertThat(fixture.jcache().containsKey(KEY_1)).isFalse();
    }
  }

  @Test
  void iterator_next_copierFails_doesNotReturnTheEntry() {
    // An entry that fails to copy is never returned, so it is neither counted as a hit nor
    // removable
    var armed = new AtomicBoolean();
    var copier = new Copier() {
      @Override public <T> T copy(T object, ClassLoader classLoader) {
        if (armed.get() && object.equals(VALUE_1)) {
          throw new IllegalArgumentException("copy failed");
        }
        return object;
      }
    };
    try (var fixture = JCacheFixture.builder()
        .configure(config -> {
          config.setStatisticsEnabled(true);
          config.setStoreByValue(true);
          config.setCopierFactory(() -> copier);
        }).build();
        var cache = fixture.jcache()) {
      cache.put(KEY_1, VALUE_1);
      armed.set(true);

      var iterator = cache.iterator();
      assertThrows(CacheException.class, iterator::next);
      assertThrows(IllegalStateException.class, iterator::remove);
      assertThat(getStatistics(cache).getCacheHits()).isEqualTo(0);

      armed.set(false);
      assertThat(cache.containsKey(KEY_1)).isTrue();
    }
  }

  @Test
  void loadAll_listenerOnCompletionThrows_doesNotFireOnException() {
    // Per JSR-107 1.1.1 p.64: onCompletion and onException are the terminal
    // success/failure callbacks for one operation. If the user listener's
    // onCompletion throws, it must not also route through onException.
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      CompletionListener listener = Mockito.mock();
      doThrow(new RuntimeException("boom")).when(listener).onCompletion();
      fixture.jcache().loadAll(KEYS, /* replaceExistingValues= */ true, listener);
      verify(listener).onCompletion();
      verify(listener, Mockito.never()).onException(any());
    }
  }

  @ParameterizedTest @ValueSource(booleans = {false, true})
  void loadAll_noLoader_notifiesCompletion(boolean replaceExistingValues) throws Exception {
    try (var fixture = JCacheFixture.builder().build()) {
      var completionListener = new CompletionListenerFuture();
      fixture.jcache().loadAll(KEYS, replaceExistingValues, completionListener);

      completionListener.get(5, TimeUnit.SECONDS);
      assertThat(fixture.jcache().getAll(KEYS)).isEmpty();
    }
  }

  @Test
  void loadAll_synchronousListenerThrows_routesToOnException() {
    // A synchronous listener that throws while loadAll publishes CREATED is reported to onException
    // as a CacheException ("a problem performing the load"), and onCompletion runs after the
    // listeners rather than before them
    CacheEntryCreatedListener<Integer, Integer> throwing =
        events -> { throw new IllegalStateException("boom"); };
    CacheLoader<Integer, Integer> loader = new CacheLoader<>() {
      @Override public Integer load(Integer key) {
        return key;
      }
      @Override public Map<Integer, Integer> loadAll(Iterable<? extends Integer> keys) {
        var loaded = new HashMap<Integer, Integer>();
        keys.forEach(key -> loaded.put(key, key));
        return loaded;
      }
    };
    CompletionListener completion = Mockito.mock();
    try (var fixture = JCacheFixture.builder()
        .loading(config -> {
          config.setReadThrough(true);
          config.setExecutorFactory(MoreExecutors::directExecutor);
          config.setCacheLoaderFactory(() -> loader);
          config.addCacheEntryListenerConfiguration(new MutableCacheEntryListenerConfiguration<>(
              () -> throwing, /* filterFactory= */ null,
              /* isOldValueRequired= */ false, /* isSynchronous= */ true));
        }).build();
        var cache = fixture.jcacheLoading()) {
      cache.loadAll(Set.of(KEY_1), /* replaceExistingValues= */ true, completion);
      verify(completion).onException(any());
      verify(completion, never()).onCompletion();
    }
  }

  @Test
  void loadAll_executorRejects_notifiesListener() {
    Executor rejecting = task -> { throw new RejectedExecutionException("test"); };
    CacheLoader<Integer, Integer> loader = Mockito.mock();
    try (var fixture = JCacheFixture.builder()
        .configure(config -> {
          config.setExecutorFactory(() -> rejecting);
          config.setCacheLoaderFactory(() -> loader);
        }).build()) {
      // CacheProxy.loadAll wraps the rejection in CacheLoaderException to match its inner-catch
      // convention
      CompletionListener listener = Mockito.mock();
      fixture.jcache().loadAll(KEYS, /* replaceExistingValues= */ true, listener);
      verify(listener).onException(any(CacheLoaderException.class));
    }
  }

  @ParameterizedTest @MethodSource("loaderFailures")
  void loadAll_loaderFailure_notifiesListener(Throwable failure) {
    // An Error, or a checked exception thrown through the interface by another JVM language, still
    // reaches the CompletionListener rather than stranding a caller that waits on it
    CacheLoader<Integer, Integer> loader = Mockito.mock();
    when(loader.loadAll(anyIterable())).thenAnswer(invocation -> { throw failure; });
    try (var fixture = JCacheFixture.builder()
        .configure(config -> {
          config.setExecutorFactory(MoreExecutors::directExecutor);
          config.setCacheLoaderFactory(() -> loader);
        }).build()) {
      CompletionListener listener = Mockito.mock();
      fixture.jcache().loadAll(KEYS, /* replaceExistingValues= */ true, listener);

      var captor = ArgumentCaptor.forClass(Exception.class);
      verify(listener).onException(captor.capture());
      assertThat(captor.getValue()).isInstanceOf(CacheLoaderException.class);
      assertThat(captor.getValue()).hasCauseThat().isSameInstanceAs(failure);
    }
  }

  static Stream<Throwable> loaderFailures() {
    return Stream.of(new NoClassDefFoundError(), new IOException());
  }

  @Test
  void loadAll_loaderInterrupted_restoresInterruptStatus() {
    // The load runs on the caller under a direct executor, so the wrapped interruption must leave
    // the thread interrupted
    CacheLoader<Integer, Integer> loader = Mockito.mock();
    when(loader.loadAll(anyIterable())).thenAnswer(invocation -> {
      throw new InterruptedException();
    });
    try (var fixture = JCacheFixture.builder()
        .configure(config -> {
          config.setExecutorFactory(MoreExecutors::directExecutor);
          config.setCacheLoaderFactory(() -> loader);
        }).build()) {
      CompletionListener listener = Mockito.mock();
      boolean interrupted;
      try {
        fixture.jcache().loadAll(KEYS, /* replaceExistingValues= */ true, listener);
      } finally {
        interrupted = Thread.interrupted();
      }
      assertThat(interrupted).isTrue();
      verify(listener).onException(any(CacheLoaderException.class));
    }
  }

  @Test
  void loadAll_storeFailsMidway_notifiesAfterSynchronousListeners() {
    // A load that commits an entry and then fails notifies the CompletionListener only once that
    // entry's synchronous listeners have run, as a load that succeeds does
    var tasks = new ArrayDeque<Runnable>();
    var copier = new Copier() {
      @Override public <T> T copy(T object, ClassLoader classLoader) {
        checkState(!object.equals(VALUE_2), "copy failed");
        return object;
      }
    };
    var created = new ArrayList<Integer>();
    CacheEntryCreatedListener<Integer, Integer> listener = events -> {
      for (var event : events) {
        created.add(event.getKey());
      }
    };
    CacheLoader<Integer, Integer> loader = Mockito.mock();
    when(loader.loadAll(anyIterable()))
        .thenReturn(ImmutableMap.of(KEY_1, VALUE_1, KEY_2, VALUE_2));
    try (var fixture = JCacheFixture.builder()
        .configure(config -> {
          config.setExecutorFactory(() -> tasks::add);
          config.setCacheLoaderFactory(() -> loader);
          config.setCopierFactory(() -> copier);
          config.setStoreByValue(true);
          config.addCacheEntryListenerConfiguration(new MutableCacheEntryListenerConfiguration<>(
              () -> listener, /* filterFactory= */ null,
              /* isOldValueRequired= */ false, /* isSynchronous= */ true));
        }).build()) {
      CompletionListener completion = Mockito.mock();
      fixture.jcache().loadAll(KEYS, /* replaceExistingValues= */ true, completion);

      // run only the load, which commits KEY_1 and queues its listener before failing on KEY_2
      assertThat(tasks).hasSize(1);
      var load = requireNonNull(tasks.pollFirst());
      assertTimeoutPreemptively(java.time.Duration.ofSeconds(10), load::run);
      assertThat(created).isEmpty();
      verifyNoInteractions(completion);

      while (!tasks.isEmpty()) {
        requireNonNull(tasks.pollFirst()).run();
      }
      assertThat(created).containsExactly(KEY_1);
      verify(completion).onException(any(CacheLoaderException.class));
    }
  }

  @Test
  @SuppressFBWarnings("HES_LOCAL_EXECUTOR_SERVICE")
  void loadAll_completionListenerReadsKeyRemovedDuringStore_completes() throws Exception {
    // A removal committed while the load stores its batch queues its event behind the key's loaded
    // one. When the loaded event's listener finishes last, the CompletionListener must not run
    // inside that completion, where its read of the key waits for the removal's event, which is
    // dispatched only once the completion returns
    @SuppressWarnings("PMD.CloseResource")
    var pool = Executors.newCachedThreadPool(new ThreadFactoryBuilder().setDaemon(true).build());
    var counting = new AtomicBoolean();
    var finished = new AtomicInteger();
    Executor executor = task -> {
      boolean counted = counting.get();
      pool.execute(() -> {
        task.run();
        if (counted) {
          finished.incrementAndGet();
        }
      });
    };
    var storePaused = new AtomicBoolean();
    var letStoreProceed = new AtomicBoolean();
    var copier = new Copier() {
      @Override public <T> T copy(T object, ClassLoader classLoader) {
        if (object.equals(VALUE_2) && !storePaused.getAndSet(true)) {
          await().untilTrue(letStoreProceed);
        }
        return object;
      }
    };
    var listenerEntered = new AtomicBoolean();
    var letListenerProceed = new AtomicBoolean();
    CacheOperationListener listener = Mockito.mock();
    doAnswer(invocation -> {
      listenerEntered.set(true);
      await().untilTrue(letListenerProceed);
      return null;
    }).when(listener).onUpdated(any());
    CacheLoader<Integer, Integer> loader = Mockito.mock();
    when(loader.load(KEY_1)).thenReturn(VALUE_1);
    when(loader.loadAll(anyIterable()))
        .thenReturn(ImmutableMap.of(KEY_1, VALUE_1, KEY_2, VALUE_2));
    try {
      try (var fixture = JCacheFixture.builder()
          .loading(config -> {
            config.setReadThrough(true);
            config.setExecutorFactory(() -> executor);
            config.setCacheLoaderFactory(() -> loader);
            config.setCopierFactory(() -> copier);
            config.setStoreByValue(true);
            config.addCacheEntryListenerConfiguration(new MutableCacheEntryListenerConfiguration<>(
                () -> listener, /* filterFactory= */ null,
                /* isOldValueRequired= */ false, /* isSynchronous= */ true));
          }).build();
          var cache = fixture.jcacheLoading()) {
        cache.put(KEY_1, VALUE_3);

        var read = new CompletableFuture<@Nullable Integer>();
        counting.set(true);
        cache.loadAll(Set.of(KEY_1, KEY_2), /* replaceExistingValues= */ true,
            new CompletionListener() {
              @Override public void onCompletion() {
                read.complete(cache.get(KEY_1));
              }
              @Override public void onException(Exception e) {
                read.completeExceptionally(e);
              }
            });

        // the load replaces KEY_1, whose listener is held, and then pauses before storing KEY_2
        await().untilTrue(listenerEntered);
        await().untilTrue(storePaused);
        var removal = new FutureTask<>(() -> cache.remove(KEY_1));
        var remover = new Thread(removal);
        remover.setDaemon(true);
        remover.start();
        await().until(() -> remover.getState() == WAITING);

        // the load and KEY_2's listener finish, so KEY_1's listener is the batch's last to complete
        letStoreProceed.set(true);
        await().until(() -> finished.get() == 2);
        letListenerProceed.set(true);

        assertThat(read.get(5, TimeUnit.SECONDS)).isEqualTo(VALUE_1);
        assertThat(removal.get()).isTrue();
      }
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void invoke_readThroughLoad_recordsMissNotPut() {
    // Per the JSR-107 statistics table, invoke counts a put only if setValue was called; a
    // getValue() read-through load is a miss, not a put (the LOADED action).
    CacheLoader<Integer, Integer> loader = Mockito.mock();
    when(loader.load(KEY_1)).thenReturn(VALUE_1);
    var jcacheFixture = JCacheFixture.builder()
        .configure(config -> config.setExecutorFactory(MoreExecutors::directExecutor))
        .loading(config -> {
          config.setCacheLoaderFactory(() -> loader);
          config.setReadThrough(true);
          config.setStatisticsEnabled(true);
        });
    try (var fixture = jcacheFixture.build();
         var cache = fixture.jcacheLoading()) {
      Integer loaded = cache.invoke(KEY_1, (entry, args) -> entry.getValue());

      assertThat(loaded).isEqualTo(VALUE_1);
      assertThat(cache.containsKey(KEY_1)).isTrue();
      var stats = getStatistics(cache);
      assertThat(stats.getCachePuts()).isEqualTo(0L);
      assertThat(stats.getCacheMisses()).isEqualTo(1L);
      assertThat(stats.getCacheHits()).isEqualTo(0L);
    }
  }

  @Test
  void invoke_processorInterrupted_restoresInterruptStatus() {
    // A processor running in another JVM language can throw InterruptedException undeclared
    // through the non-throwing EntryProcessor interface (sneaky-throw). processorFailure wraps
    // it in EntryProcessorException but must first restore the interrupt flag, consistent with
    // the loader, writer, and expiry-policy boundaries that the rule file documents.
    EntryProcessor<Integer, Integer, Object> processor = Mockito.mock();
    when(processor.process(any())).thenAnswer(invocation -> {
      throw new InterruptedException();
    });
    try (var fixture = JCacheFixture.builder().build()) {
      boolean interrupted;
      try {
        assertThrows(EntryProcessorException.class,
            () -> fixture.jcache().invoke(KEY_1, processor));
      } finally {
        interrupted = Thread.interrupted();
      }
      assertThat(interrupted).isTrue();
    }
  }

  @Test
  @SuppressWarnings("PreferJavaTimeOverload")
  void get_miss_recordsGetTime() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      fixture.ticker().setAutoIncrementStep(1, TimeUnit.SECONDS);
      assertThat(fixture.jcache().get(KEY_1)).isNull();

      var stats = JCacheFixture.getStatistics(fixture.jcache());
      assertThat(stats.getCacheMisses()).isEqualTo(1);
      assertThat(stats.getCacheGets()).isEqualTo(1);
      assertThat(stats.getAverageGetTime()).isGreaterThan(0F);
    }
  }

  @Test
  @SuppressWarnings("PreferJavaTimeOverload")
  void get_expired_recordsGetTime() {
    try (var fixture = JCacheFixture.builder()
        .configure(config -> {
          config.setExpiryPolicyFactory(() -> new AccessedExpiryPolicy(
              new Duration(TimeUnit.MILLISECONDS, EXPIRY_DURATION.toMillis())));
          config.setStatisticsEnabled(true);
        }).build()) {
      fixture.jcache().put(KEY_1, VALUE_1);
      fixture.ticker().setAutoIncrementStep(EXPIRY_DURATION.dividedBy(2));
      assertThat(fixture.jcache().get(KEY_1)).isNull();

      var stats = JCacheFixture.getStatistics(fixture.jcache());
      assertThat(stats.getCacheMisses()).isEqualTo(1);
      assertThat(stats.getAverageGetTime()).isGreaterThan(0F);
    }
  }

  @Test
  @SuppressWarnings("PreferJavaTimeOverload")
  void replace_miss_recordsGetTime() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      fixture.ticker().setAutoIncrementStep(1, TimeUnit.SECONDS);
      assertThat(fixture.jcache().replace(KEY_1, VALUE_1)).isFalse();

      var stats = JCacheFixture.getStatistics(fixture.jcache());
      assertThat(stats.getCacheMisses()).isEqualTo(1);
      assertThat(stats.getAverageGetTime()).isGreaterThan(0F);
    }
  }

  @Test
  @SuppressWarnings("PreferJavaTimeOverload")
  void replace_hit_recordsGetTime() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      fixture.jcache().put(KEY_1, VALUE_1);
      fixture.ticker().setAutoIncrementStep(1, TimeUnit.SECONDS);
      assertThat(fixture.jcache().replace(KEY_1, VALUE_2)).isTrue();

      var stats = JCacheFixture.getStatistics(fixture.jcache());
      assertThat(stats.getCacheHits()).isEqualTo(1);
      assertThat(stats.getAverageGetTime()).isGreaterThan(0F);
      assertThat(stats.getAveragePutTime()).isGreaterThan(0F);
    }
  }

  @Test
  @SuppressWarnings("PreferJavaTimeOverload")
  void putTime_noOpOperations_notRecorded() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      fixture.ticker().setAutoIncrementStep(1, TimeUnit.SECONDS);
      fixture.jcache().put(KEY_1, VALUE_1);

      var stats = JCacheFixture.getStatistics(fixture.jcache());
      float baseline = stats.getAveragePutTime();
      assertThat(baseline).isGreaterThan(0F);

      // Operations that store nothing must not accumulate put time against the put count.
      assertThat(fixture.jcache().putIfAbsent(KEY_1, VALUE_2)).isFalse();
      assertThat(fixture.jcache().replace(KEY_2, VALUE_1)).isFalse();
      assertThat(fixture.jcache().replace(KEY_1, VALUE_2, VALUE_3)).isFalse();
      assertThat(fixture.jcache().getAndReplace(KEY_2, VALUE_1)).isNull();
      fixture.jcache().putAll(Map.of());

      assertThat(stats.getCachePuts()).isEqualTo(1);
      assertThat(stats.getAveragePutTime()).isEqualTo(baseline);
    }
  }

  @Test
  @SuppressWarnings("PreferJavaTimeOverload")
  void removeTime_noOpOperations_notRecorded() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      fixture.jcache().put(KEY_1, VALUE_1);
      fixture.ticker().setAutoIncrementStep(1, TimeUnit.SECONDS);
      assertThat(fixture.jcache().remove(KEY_1)).isTrue();

      var stats = JCacheFixture.getStatistics(fixture.jcache());
      float baseline = stats.getAverageRemoveTime();
      assertThat(baseline).isGreaterThan(0F);

      // Operations that remove nothing must not accumulate remove time against the removal count.
      assertThat(fixture.jcache().remove(KEY_2)).isFalse();
      assertThat(fixture.jcache().remove(KEY_2, VALUE_1)).isFalse();
      assertThat(fixture.jcache().getAndRemove(KEY_2)).isNull();
      fixture.jcache().removeAll(Set.of(KEY_2));

      assertThat(stats.getCacheRemovals()).isEqualTo(1);
      assertThat(stats.getAverageRemoveTime()).isEqualTo(baseline);
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  void registerCacheEntryListener_factoryThrows_isRetryable() {
    // the configuration must not advertise a listener that never registered; the spec rejects the
    // same configuration twice, so a retained entry would make the retry fail as a duplicate
    var failing = new AtomicBoolean(true);
    var listenerConfig = new MutableCacheEntryListenerConfiguration<Integer, Integer>(
        /* listenerFactory= */ () -> {
          if (failing.get()) {
            throw new IllegalStateException("factory");
          }
          return (CacheEntryCreatedListener<Integer, Integer>) events -> {};
        }, /* filterFactory= */ null,
        /* isOldValueRequired= */ false, /* isSynchronous= */ false);
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock());
        var cache = fixture.jcache()) {
      assertThrows(IllegalStateException.class,
          () -> cache.registerCacheEntryListener(listenerConfig));
      assertThat(cache.getConfiguration(CaffeineConfiguration.class)
          .getCacheEntryListenerConfigurations()).doesNotContain(listenerConfig);

      failing.set(false);
      cache.registerCacheEntryListener(listenerConfig);
      assertThat(cache.getConfiguration(CaffeineConfiguration.class)
          .getCacheEntryListenerConfigurations()).contains(listenerConfig);
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  void registerCacheEntryListener_nullListenerFactory_isListed() {
    // a configuration without a listener factory registers nothing, but is recorded and listed
    var listenerConfig = new MutableCacheEntryListenerConfiguration<Integer, Integer>(
        /* listenerFactory= */ null, /* filterFactory= */ null,
        /* isOldValueRequired= */ false, /* isSynchronous= */ false);
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock());
        var cache = fixture.jcache()) {
      cache.registerCacheEntryListener(listenerConfig);
      assertThat(cache.getConfiguration(CaffeineConfiguration.class)
          .getCacheEntryListenerConfigurations()).contains(listenerConfig);

      cache.put(KEY_1, VALUE_1);
      assertThat(cache.get(KEY_1)).isEqualTo(VALUE_1);
    }
  }

  @Test
  void registerCacheEntryListener_duplicate_failsBeforeTheFactoryRuns() {
    // the configuration is recorded first, so a true duplicate is rejected before its factory runs
    var created = new AtomicInteger();
    var listenerConfig = new MutableCacheEntryListenerConfiguration<Integer, Integer>(
        /* listenerFactory= */ () -> {
          created.incrementAndGet();
          return (CacheEntryCreatedListener<Integer, Integer>) events -> {};
        }, /* filterFactory= */ null,
        /* isOldValueRequired= */ false, /* isSynchronous= */ false);
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock());
        var cache = fixture.jcache()) {
      cache.registerCacheEntryListener(listenerConfig);
      assertThrows(IllegalArgumentException.class,
          () -> cache.registerCacheEntryListener(listenerConfig));
      assertThat(created.get()).isEqualTo(1);
    }
  }

  @Test
  void registerCacheEntryListener_filterFactoryThrows_closesTheListener() throws IOException {
    // the listener is created before the filter, so a filter failure leaves it unregistered and
    // close() would never reach it
    try (CloseableCacheEntryListener listener = Mockito.mock();
        var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock());
        var cache = fixture.jcache()) {
      var listenerConfig = new MutableCacheEntryListenerConfiguration<Integer, Integer>(
          /* listenerFactory= */ () -> listener,
          /* filterFactory= */ () -> { throw new IllegalStateException("filter"); },
          /* isOldValueRequired= */ false, /* isSynchronous= */ false);

      assertThrows(IllegalStateException.class,
          () -> cache.registerCacheEntryListener(listenerConfig));

      verify(listener).close();
    }
  }

  @Test
  void registerCacheEntryListener_filterFactoryAndCloseThrow_suppressesTheCloseFailure()
      throws IOException {
    var filterFailure = new IllegalStateException("filter");
    var closeFailure = new IllegalStateException("close");
    try (CloseableCacheEntryListener listener = Mockito.mock();
        var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock());
        var cache = fixture.jcache()) {
      doThrow(closeFailure).doNothing().when(listener).close();
      var listenerConfig = new MutableCacheEntryListenerConfiguration<Integer, Integer>(
          /* listenerFactory= */ () -> listener,
          /* filterFactory= */ () -> { throw filterFailure; },
          /* isOldValueRequired= */ false, /* isSynchronous= */ false);

      var thrown = assertThrows(IllegalStateException.class,
          () -> cache.registerCacheEntryListener(listenerConfig));
      assertThat(thrown).isSameInstanceAs(filterFailure);
      assertThat(thrown.getSuppressed()).asList().containsExactly(closeFailure);
    }
  }

  @Test
  void registerCacheEntryListener_filterFactoryAndCloseThrowSameFailure_doesNotSelfSuppress()
      throws IOException {
    var failure = new IllegalStateException("shared");
    try (CloseableCacheEntryListener listener = Mockito.mock();
        var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock());
        var cache = fixture.jcache()) {
      doThrow(failure).doNothing().when(listener).close();
      var listenerConfig = new MutableCacheEntryListenerConfiguration<Integer, Integer>(
          /* listenerFactory= */ () -> listener,
          /* filterFactory= */ () -> { throw failure; },
          /* isOldValueRequired= */ false, /* isSynchronous= */ false);

      var thrown = assertThrows(IllegalStateException.class,
          () -> cache.registerCacheEntryListener(listenerConfig));
      assertThat(thrown).isSameInstanceAs(failure);
      assertThat(thrown.getSuppressed()).isEmpty();
    }
  }

  @Test
  @SuppressWarnings("try")
  void registerCacheEntryListener_filterFactoryThrows_keepsASharedListenerOpen()
      throws IOException {
    // factoryOf(instance) returns the listener that the first registration still dispatches to
    try (SerializableCloseableListener listener = Mockito.mock();
        var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock());
        var cache = fixture.jcache()) {
      cache.registerCacheEntryListener(new MutableCacheEntryListenerConfiguration<Integer, Integer>(
          FactoryBuilder.factoryOf(listener), /* filterFactory= */ null,
          /* isOldValueRequired= */ false, /* isSynchronous= */ true));
      var failing = new MutableCacheEntryListenerConfiguration<Integer, Integer>(
          FactoryBuilder.factoryOf(listener),
          /* filterFactory= */ () -> { throw new IllegalStateException("filter"); },
          /* isOldValueRequired= */ false, /* isSynchronous= */ true);

      assertThrows(IllegalStateException.class, () -> cache.registerCacheEntryListener(failing));
      verify(listener, never()).close();

      cache.close();
      verify(listener).close();
    }
  }

  @Test
  @SuppressWarnings("try")
  void registerCacheEntryListener_normalizedDuplicate_keepsTheSharedListenerOpen()
      throws IOException {
    // configurations that are unequal to each other but equal once normalized register once
    try (SerializableCloseableListener listener = Mockito.mock();
        var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock());
        var cache = fixture.jcache()) {
      cache.registerCacheEntryListener(
          new IdentityListenerConfiguration(FactoryBuilder.factoryOf(listener)));
      cache.registerCacheEntryListener(
          new IdentityListenerConfiguration(FactoryBuilder.factoryOf(listener)));
      verify(listener, never()).close();

      cache.put(KEY_1, VALUE_1);
      verify(listener).onCreated(anyIterable());

      cache.close();
      verify(listener).close();
    }
  }

  @Test
  void createCache_normalizedDuplicate_keepsTheSharedListenerOpen() throws IOException {
    try (SerializableCloseableListener listener = Mockito.mock();
        var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      var configuration = new MutableConfiguration<Integer, Integer>()
          .addCacheEntryListenerConfiguration(
              new IdentityListenerConfiguration(FactoryBuilder.factoryOf(listener)))
          .addCacheEntryListenerConfiguration(
              new IdentityListenerConfiguration(FactoryBuilder.factoryOf(listener)));
      try (var cache = fixture.cacheManager().createCache("duplicate", configuration)) {
        verify(listener, never()).close();

        cache.put(KEY_1, VALUE_1);
        verify(listener).onCreated(anyIterable());
      }
      verify(listener).close();
    }
  }

  @Test
  void getAll_negativeClock_keepsEternalEntries() {
    // getAndFilterExpiredEntries caches the clock in a slot shared by the whole batch, so once a
    // non-eternal entry fills it an eternal entry is judged against that value rather than 0. The
    // subtraction in hasExpired underflows against Long.MAX_VALUE once the clock is at most -2.
    int eternalKey = 5;
    try (var fixture = JCacheFixture.builder()
             .configure(config -> config.setTickerFactory(
                 () -> () -> -TimeUnit.SECONDS.toNanos(1)))
             .build();
         var cache = fixture.jcache()) {
      for (int i = 1; i <= 10; i++) {
        cache.put(i, i);
      }
      // every entry but one is given a finite deadline, so the shared slot is filled
      for (int i = 1; i <= 10; i++) {
        if (i != eternalKey) {
          requireNonNull(JCacheFixture.getExpirable(cache, i))
              .setExpireTimeMillis(fixture.currentTime().toMillis() + 60_000);
        }
      }
      assertThat(requireNonNull(JCacheFixture.getExpirable(cache, eternalKey)).isEternal())
          .isTrue();

      var keys = IntStream.rangeClosed(1, 10).boxed().collect(toImmutableSet());
      assertWithMessage("an eternal entry was expired by a negative clock")
          .that(cache.getAll(keys)).containsKey(eternalKey);
    }
  }

  @Test
  void destroyCache_clearsBeforeClosing() {
    // destroyCache is specified as a clear followed by a close, so the contents are gone by the
    // time the cache's resources are torn down rather than only at the end of close()
    var cacheRef = new AtomicReference<CacheProxy<Integer, Integer>>();
    var clearedWhenClosed = new AtomicBoolean();
    class MockExpiryPolicy implements CloseableExpiryPolicy {
      @Override public Duration getExpiryForCreation() { return Duration.ETERNAL; }
      @Override public @Nullable Duration getExpiryForAccess() { return null; }
      @Override public @Nullable Duration getExpiryForUpdate() { return null; }
      @Override public void close() {
        clearedWhenClosed.set(JCacheFixture.getExpirable(cacheRef.get(), KEY_1) == null);
      }
    }
    try (var expiry = new MockExpiryPolicy();
         var fixture = JCacheFixture.builder()
             .configure(config -> config.setExpiryPolicyFactory(() -> expiry))
             .build();
        var cache = fixture.jcache()) {
      cacheRef.set(cache);
      cache.put(KEY_1, VALUE_1);
      assertThat(JCacheFixture.getExpirable(cache, KEY_1)).isNotNull();

      fixture.cacheManager().destroyCache(cache.getName());

      assertThat(clearedWhenClosed.get()).isTrue();
    }
  }

  @Test
  void putAll_writeThrough_copierThrows_doesNotWriteToTheStore() throws IOException {
    // CacheWriter.writeAll requires the cache mutation for every entry it accepted, and putAll is
    // specified as a sequence of puts, each of which copies ahead of its own write-through. So a
    // store-by-value failure must abort before the batch reaches the system of record.
    var copier = new Copier() {
      @Override public <T> T copy(T object, ClassLoader classLoader) {
        checkArgument(!object.equals(VALUE_2), "copy failed");
        return object;
      }
    };
    try (CloseableCacheWriter writer = Mockito.mock();
        var fixture = JCacheFixture.builder().configure(config -> {
          config.setStoreByValue(true);
          config.setCopierFactory(() -> copier);
          config.setCacheWriterFactory(() -> writer);
          config.setWriteThrough(true);
        }).build();
        var cache = fixture.jcache()) {
      assertThrows(CacheException.class,
          () -> cache.putAll(Map.of(KEY_1, VALUE_1, KEY_2, VALUE_2)));

      verifyNoInteractions(writer);
      assertThat(cache.containsKey(KEY_1)).isFalse();
      assertThat(cache.containsKey(KEY_2)).isFalse();
    }
  }

  @Test
  void putAll_writerPartiallyFails_storeThrows_retainsWriterFailure() throws IOException {
    var weigher = new AtomicBoolean();
    try (CloseableCacheWriter writer = Mockito.mock();
        var fixture = JCacheFixture.builder().configure(config -> {
          config.setCacheWriterFactory(() -> writer);
          config.setWriteThrough(true);
          config.setMaximumWeight(OptionalLong.of(1_000));
          config.setWeigherFactory(Optional.of(() -> (key, value) -> {
            if (weigher.get() && value.equals(VALUE_1)) {
              throw new IllegalStateException("weigher");
            }
            return 1;
          }));
        }).build();
        var cache = fixture.jcache()) {
      // the writer keeps KEY_1 (written) and reports KEY_2 as failed, then storing KEY_1 aborts
      var failure = new CacheWriterException("partial");
      Mockito.doAnswer(invocation -> {
        Collection<Cache.Entry<? extends Integer, ? extends Integer>> entries =
            invocation.getArgument(0);
        entries.removeIf(entry -> entry.getKey().equals(KEY_1));
        throw failure;
      }).when(writer).writeAll(any());

      weigher.set(true);
      var thrown = assertThrows(IllegalStateException.class,
          () -> cache.putAll(Map.of(KEY_1, VALUE_1, KEY_2, VALUE_2)));

      // the partial write-through must still be reported rather than replaced by the store failure
      assertThat(thrown.getSuppressed()).asList().contains(failure);
    }
  }

  @Test
  void removeAll_writerPartiallyFails_storeThrows_retainsWriterFailure() throws IOException {
    var failTicker = new AtomicBoolean();
    Ticker ticker = () -> {
      if (failTicker.get()) {
        throw new IllegalStateException("ticker");
      }
      return 0L;
    };
    try (CloseableCacheWriter writer = Mockito.mock();
        var fixture = JCacheFixture.builder().configure(config -> {
          config.setCacheWriterFactory(() -> writer);
          config.setWriteThrough(true);
          config.setTickerFactory(() -> ticker);
          // a non-eternal entry consults the clock on removal, which is where the loop breaks
          config.setExpiryPolicyFactory(CreatedExpiryPolicy.factoryOf(ONE_DAY));
        }).build();
        var cache = fixture.jcache()) {
      cache.put(KEY_1, VALUE_1);
      cache.put(KEY_2, VALUE_2);

      // the writer deletes KEY_1 and reports KEY_2 as failed, then removing KEY_1 aborts
      var failure = new CacheWriterException("partial");
      Mockito.doAnswer(invocation -> {
        Collection<?> keys = invocation.getArgument(0);
        keys.remove(KEY_1);
        throw failure;
      }).when(writer).deleteAll(any());

      failTicker.set(true);
      var thrown = assertThrows(IllegalStateException.class,
          () -> cache.removeAll(Set.of(KEY_1, KEY_2)));
      failTicker.set(false);

      // the partial write-through must still be reported rather than replaced by the store failure
      assertThat(thrown.getSuppressed()).asList().contains(failure);
    }
  }

  @ParameterizedTest @MethodSource("exceptions")
  void get_exception(Exception underlying,
      Class<Exception> thrown, boolean wrapped) throws IOException {
    LoadingCache<Object, @Nullable Expirable<Object>> cache = Mockito.mock();
    when(cache.getIfPresent(any())).thenThrow(underlying);
    try (CloseableExpiryPolicy expiry = Mockito.mock();
        var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), expiry);
        var proxy = new LoadingCacheProxy<>("dummy", Runnable::run, fixture.cacheManager(),
            Mockito.mock(), cache, Mockito.mock(), Mockito.mock(),
            expiry, Mockito.mock(), Mockito.mock(), Copier.identity())) {
      var actual = assertThrows(thrown, () -> proxy.get(KEY_1));
      if (wrapped) {
        assertThat(actual).hasCauseThat().isSameInstanceAs(underlying);
      } else {
        assertThat(actual).isSameInstanceAs(underlying);
      }
    }
  }

  @ParameterizedTest @MethodSource("exceptions")
  void getAll_exception(Exception underlying,
      Class<Exception> thrown, boolean wrapped) throws IOException {
    LoadingCache<Object, @Nullable Expirable<Object>> cache = Mockito.mock();
    when(cache.getAllPresent(any())).thenThrow(underlying);
    try (CloseableExpiryPolicy expiry = Mockito.mock();
        var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), expiry);
        var proxy = new LoadingCacheProxy<>("dummy", Runnable::run, fixture.cacheManager(),
            Mockito.mock(), cache, Mockito.mock(), Mockito.mock(),
            expiry, Mockito.mock(), Mockito.mock(), Copier.identity())) {
      var actual = assertThrows(thrown, () -> proxy.getAll(Set.of(KEY_1)));
      if (wrapped) {
        assertThat(actual).hasCauseThat().isSameInstanceAs(underlying);
      } else {
        assertThat(actual).isSameInstanceAs(underlying);
      }
    }
  }

  @Test
  void get_unexpired() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      checkReadWhenUnexpired(fixture.jcache(),
          fixture.currentTime().plus(EXPIRY_DURATION).toMillis(),
          key -> assertThat(fixture.jcache().get(key)).isEqualTo(VALUE_2));
      assertThat(fixture.jcache().statistics.getCacheMisses()).isEqualTo(0);
    }
  }

  @Test
  void getLoading_unexpired() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      checkReadWhenUnexpired(fixture.jcacheLoading(),
          fixture.currentTime().plus(EXPIRY_DURATION).toMillis(),
          key -> assertThat(fixture.jcacheLoading().get(key)).isNotNull());
      assertThat(fixture.jcacheLoading().statistics.getCacheMisses()).isEqualTo(1);
    }
  }

  @Test
  void get_replacedBeforeExpiry() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      replaceWhenCheckedForExpiry(fixture.jcache(),
          fixture.currentTime().plus(EXPIRY_DURATION).toMillis(),
          () -> fixture.jcache().put(KEY_1, VALUE_2));
      assertThat(fixture.jcache().get(KEY_1)).isEqualTo(VALUE_2);
      assertThat(fixture.jcache().statistics.getCacheEvictions()).isEqualTo(0);
    }
  }

  @Test
  void get_replacedBeforeExpiry_appliesAccessExpiry() throws IOException {
    try (CloseableCacheLoader loader = Mockito.mock();
        CloseableExpiryPolicy expiry = Mockito.mock();
        var fixture = jcacheFixture(loader, Mockito.mock(), expiry)) {
      when(expiry.getExpiryForAccess()).thenReturn(Duration.ZERO);
      replaceWhenCheckedForExpiry(fixture.jcache(),
          fixture.currentTime().plus(EXPIRY_DURATION).toMillis(),
          () -> fixture.jcache().put(KEY_1, VALUE_2));

      assertThat(fixture.jcache().get(KEY_1)).isEqualTo(VALUE_2);
      verifyNoInteractions(loader);
      verify(expiry).getExpiryForAccess();
      assertThat(fixture.jcache().containsKey(KEY_1)).isFalse();
    }
  }

  @Test
  void getLoading_replacedBeforeExpiry_skipsAccessExpiry() throws IOException {
    try (CloseableCacheLoader loader = Mockito.mock();
        CloseableExpiryPolicy expiry = Mockito.mock();
        var fixture = jcacheFixture(loader, Mockito.mock(), expiry)) {
      when(expiry.getExpiryForAccess()).thenReturn(Duration.ZERO);
      replaceWhenCheckedForExpiry(fixture.jcacheLoading(),
          fixture.currentTime().plus(EXPIRY_DURATION).toMillis(),
          () -> fixture.jcacheLoading().put(KEY_1, VALUE_2));

      assertThat(fixture.jcacheLoading().get(KEY_1)).isEqualTo(VALUE_2);
      verifyNoInteractions(loader);
      verify(expiry).getExpiryForUpdate();
      verify(expiry, never()).getExpiryForAccess();
      assertThat(fixture.jcacheLoading().containsKey(KEY_1)).isTrue();

      assertThat(fixture.jcacheLoading().get(KEY_1)).isEqualTo(VALUE_2);
      verify(expiry).getExpiryForAccess();
      assertThat(fixture.jcacheLoading().containsKey(KEY_1)).isFalse();
    }
  }

  @Test
  void get_replacedByExpired() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      long expireTimeMillis = fixture.currentTime().plus(EXPIRY_DURATION).toMillis();
      Expirable<Integer> replacement = Mockito.mock();
      when(replacement.hasExpired(anyLong())).thenReturn(true);
      when(replacement.getExpireTimeMillis()).thenReturn(expireTimeMillis);
      replaceWhenCheckedForExpiry(fixture.jcache(), expireTimeMillis,
          () -> fixture.jcache().cache.asMap().put(KEY_1, replacement));

      assertThat(fixture.jcache().get(KEY_1)).isNull();
      assertThat(fixture.jcache().cache.asMap()).containsEntry(KEY_1, replacement);
      assertThat(fixture.jcache().statistics.getCacheEvictions()).isEqualTo(0);
    }
  }

  @Test
  void getAll_unexpired() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      checkReadWhenUnexpired(fixture.jcache(),
          fixture.currentTime().plus(EXPIRY_DURATION).toMillis(),
          key -> assertThat(fixture.jcache().getAll(Set.of(key)))
              .isEqualTo(Map.of(key, VALUE_2)));
      assertThat(fixture.jcache().statistics.getCacheMisses()).isEqualTo(0);
    }
  }

  @Test
  void getAll_replacedBeforeExpiry() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      replaceWhenCheckedForExpiry(fixture.jcache(),
          fixture.currentTime().plus(EXPIRY_DURATION).toMillis(),
          () -> fixture.jcache().put(KEY_1, VALUE_2));
      assertThat(fixture.jcache().getAll(Set.of(KEY_1))).isEqualTo(Map.of(KEY_1, VALUE_2));
      assertThat(fixture.jcache().statistics.getCacheEvictions()).isEqualTo(0);
    }
  }

  @Test
  void getAll_replacedByExpired() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      long expireTimeMillis = fixture.currentTime().plus(EXPIRY_DURATION).toMillis();
      Expirable<Integer> replacement = Mockito.mock();
      when(replacement.hasExpired(anyLong())).thenReturn(true);
      when(replacement.getExpireTimeMillis()).thenReturn(expireTimeMillis);
      replaceWhenCheckedForExpiry(fixture.jcache(), expireTimeMillis,
          () -> fixture.jcache().cache.asMap().put(KEY_1, replacement));

      assertThat(fixture.jcache().getAll(Set.of(KEY_1))).isEmpty();
      assertThat(fixture.jcache().cache.asMap()).containsEntry(KEY_1, replacement);
      assertThat(fixture.jcache().statistics.getCacheEvictions()).isEqualTo(0);
    }
  }

  @Test
  void containsKey_extendedBeforeExpiry() throws IOException {
    try (CloseableExpiryPolicy expiry = Mockito.mock();
        var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), expiry)) {
      extendWhenCheckedForExpiry(fixture.jcache(), expiry,
          fixture.currentTime().plus(EXPIRY_DURATION).toMillis());
      assertThat(fixture.jcache().containsKey(KEY_1)).isFalse();
      assertThat(fixture.jcache().get(KEY_1)).isEqualTo(VALUE_1);
      assertThat(fixture.jcache().statistics.getCacheEvictions()).isEqualTo(0);
    }
  }

  @Test
  void get_extendedBeforeExpiry() throws IOException {
    try (CloseableExpiryPolicy expiry = Mockito.mock();
        var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), expiry)) {
      extendWhenCheckedForExpiry(fixture.jcache(), expiry,
          fixture.currentTime().plus(EXPIRY_DURATION).toMillis());
      assertThat(fixture.jcache().get(KEY_1)).isEqualTo(VALUE_1);
      assertThat(fixture.jcache().statistics.getCacheEvictions()).isEqualTo(0);
    }
  }

  @Test
  void getLoading_extendedBeforeExpiry() throws IOException {
    try (CloseableExpiryPolicy expiry = Mockito.mock();
        var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), expiry)) {
      extendWhenCheckedForExpiry(fixture.jcacheLoading(), expiry,
          fixture.currentTime().plus(EXPIRY_DURATION).toMillis());
      assertThat(fixture.jcacheLoading().get(KEY_1)).isEqualTo(VALUE_1);
      assertThat(fixture.jcacheLoading().statistics.getCacheEvictions()).isEqualTo(0);
    }
  }

  @Test
  void getAll_extendedBeforeExpiry() throws IOException {
    try (CloseableExpiryPolicy expiry = Mockito.mock();
        var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), expiry)) {
      extendWhenCheckedForExpiry(fixture.jcache(), expiry,
          fixture.currentTime().plus(EXPIRY_DURATION).toMillis());
      assertThat(fixture.jcache().getAll(Set.of(KEY_1))).isEqualTo(Map.of(KEY_1, VALUE_1));
      assertThat(fixture.jcache().statistics.getCacheEvictions()).isEqualTo(0);
    }
  }

  /**
   * Installs an entry whose first expiry check reads the entry, extending its access expiry, before
   * reporting it expired, as when a reader judges the entry's deadline passed while another reader
   * extends it.
   */
  private static void extendWhenCheckedForExpiry(CacheProxy<Integer, Integer> jcache,
      ExpiryPolicy expiry, long expireTimeMillis) {
    when(expiry.getExpiryForCreation()).thenReturn(Duration.ONE_MINUTE);
    when(expiry.getExpiryForAccess()).thenReturn(Duration.FIVE_MINUTES);
    var extended = new AtomicBoolean();
    var expirable = Mockito.spy(new Expirable<>(VALUE_1, expireTimeMillis));
    doAnswer(invocation -> {
      if (extended.compareAndSet(false, true)) {
        assertThat(jcache.get(KEY_1)).isEqualTo(VALUE_1);
        return true;
      }
      return invocation.callRealMethod();
    }).when(expirable).hasExpired(anyLong());
    jcache.cache.asMap().put(KEY_1, expirable);
  }

  @Test
  void getAll_partial() throws IOException {
    try (CloseableCacheLoader loader = Mockito.mock();
        var fixture = jcacheFixture(loader, Mockito.mock(), Mockito.mock())) {
      fixture.jcacheLoading().put(KEY_1, VALUE_1);
      fixture.jcacheLoading().put(KEY_2, VALUE_2);
      when(loader.loadAll(any())).thenReturn(Map.of(KEY_3, VALUE_3));
      var result = fixture.jcacheLoading().getAll(ENTRIES.keySet());
      assertThat(result).containsExactlyEntriesIn(ENTRIES);
    }
  }

  @Test
  void containsKey_eternal() {
    try (var fixture = eternalFixtureWithNegativeClock()) {
      fixture.jcache().put(KEY_1, VALUE_1);
      var expirable = getExpirable(fixture.jcache(), KEY_1);
      assertThat(expirable).isNotNull();
      assertThat(expirable.isEternal()).isTrue();
      assertThat(fixture.jcache().containsKey(KEY_1)).isTrue();
      assertThat(expirable.toString()).isEqualTo(String.format(
          US, "Expirable{value=%s, expireTimeMillis=%,d}", VALUE_1, Long.MAX_VALUE));
    }
  }

  @Test
  void containsKey_notExpired() throws IOException {
    try (CloseableExpiryPolicy expiry = Mockito.mock();
        var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), expiry)) {
      when(expiry.getExpiryForCreation()).thenReturn(Duration.FIVE_MINUTES);
      fixture.jcache().put(KEY_1, VALUE_1);

      var expirable = getExpirable(fixture.jcache(), KEY_1);
      assertThat(expirable).isNotNull();
      assertThat(expirable.isEternal()).isFalse();
      assertThat(fixture.jcache().containsKey(KEY_1)).isTrue();
      assertThat(expirable.toString()).isEqualTo(String.format(
          US, "Expirable{value=%s, expireTimeMillis=%,d}", VALUE_1,
          START_TIME.toMillis() + TimeUnit.MINUTES.toMillis(5)));
    }
  }

  @Test
  void containsKey_unexpired() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      checkReadWhenUnexpired(fixture.jcache(),
          fixture.currentTime().plus(EXPIRY_DURATION).toMillis(),
          key -> assertThat(fixture.jcache().containsKey(key)).isFalse());
      assertThat(fixture.jcache().statistics.getCacheMisses()).isEqualTo(0);
    }
  }

  private static void checkReadWhenUnexpired(
      CacheProxy<Integer, Integer> jcache, long expireTimeMillis, Consumer<Integer> read) {
    var done = new AtomicBoolean();
    var started = new AtomicBoolean();
    Expirable<Integer> expirable = Mockito.mock();
    when(expirable.get()).thenReturn(VALUE_1);
    when(expirable.hasExpired(anyLong())).thenReturn(true);
    when(expirable.getExpireTimeMillis()).thenReturn(expireTimeMillis);
    jcache.cache.asMap().put(KEY_1, expirable);
    jcache.cache.asMap().compute(KEY_1, (key, v) -> {
      var reader = new Thread(() -> {
        started.set(true);
        read.accept(key);
        done.set(true);
      });
      reader.start();
      await().untilTrue(started);
      var threadState = EnumSet.of(BLOCKED, WAITING);
      await().until(() -> threadState.contains(reader.getState()));
      return new Expirable<>(VALUE_2, expireTimeMillis);
    });
    await().untilTrue(done);
    assertThat(jcache.statistics.getCacheEvictions()).isEqualTo(0);
  }

  /**
   * Installs an entry whose first expiry check replaces it before reporting it expired, as when a
   * reader that captured the entry judges its deadline passed only after a writer replaced it. The
   * writer judges the entry live, and every later check still judges it expired.
   */
  private static void replaceWhenCheckedForExpiry(
      CacheProxy<Integer, Integer> jcache, long expireTimeMillis, Runnable replace) {
    var replaced = new AtomicBoolean();
    var replacing = new AtomicBoolean();
    Expirable<Integer> expirable = Mockito.mock();
    when(expirable.get()).thenReturn(VALUE_1);
    when(expirable.getExpireTimeMillis()).thenReturn(expireTimeMillis);
    when(expirable.hasExpired(anyLong())).thenAnswer(invocation -> {
      if (replacing.get()) {
        return false;
      } else if (replaced.compareAndSet(false, true)) {
        replacing.set(true);
        try {
          replace.run();
        } finally {
          replacing.set(false);
        }
      }
      return true;
    });
    jcache.cache.asMap().put(KEY_1, expirable);
  }

  @Test
  void putAll_nullValueMidMap_storesNothing() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      var map = new HashMap<Integer, Integer>();
      map.put(KEY_1, VALUE_1);
      // whole-map validation must reject before any entry is stored
      map.put(KEY_2, nullRef());

      assertThrows(NullPointerException.class, () -> fixture.jcache().putAll(map));
      assertThat(fixture.jcache().containsKey(KEY_1)).isFalse();
      assertThat(fixture.jcache().containsKey(KEY_2)).isFalse();
    }
  }

  @Test
  void remove_eternal() {
    try (var fixture = eternalFixtureWithNegativeClock()) {
      fixture.jcache().put(KEY_1, VALUE_1);
      var expirable = getExpirable(fixture.jcache(), KEY_1);
      assertThat(expirable).isNotNull();
      assertThat(expirable.isEternal()).isTrue();
      assertThat(fixture.jcache().remove(KEY_1)).isTrue();
    }
  }

  @Test
  void remove_notExpired() throws IOException {
    try (CloseableExpiryPolicy expiry = Mockito.mock();
        var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), expiry)) {
      when(expiry.getExpiryForCreation()).thenReturn(Duration.FIVE_MINUTES);
      fixture.jcache().put(KEY_1, VALUE_1);

      var expirable = getExpirable(fixture.jcache(), KEY_1);
      assertThat(expirable).isNotNull();
      assertThat(expirable.isEternal()).isFalse();
      assertThat(fixture.jcache().remove(KEY_1)).isTrue();
    }
  }

  @Test @Tag("isolated")
  @SuppressWarnings({"CheckReturnValue", "EnumOrdinal"})
  void postProcess_unknownAction() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock());
        var actionTypes = Mockito.mockStatic(Action.class)) {
      var unknown = Mockito.mock(Action.class);
      when(unknown.ordinal()).thenReturn(6);
      actionTypes.when(Action::values).thenReturn(new Action[] {
          Action.NONE, Action.READ, Action.CREATED, Action.UPDATED,
          Action.LOADED, Action.DELETED, unknown });
      EntryProcessorEntry<Integer, Integer> entry = Mockito.mock();
      when(entry.getAction()).thenReturn(unknown);
      assertThrows(IllegalStateException.class, () -> fixture.jcache().postProcess(null, entry));
    }
  }

  @Test @Tag("isolated")
  void enableManagement_disabled_doesNotTouchJmx() {
    // When management was never enabled, disabling it should not call unregisterMxBean,
    // which would otherwise bootstrap the JMX MBean server (issue #2009)
    try (var jmx = Mockito.mockStatic(JmxRegistration.class);
        var fixture = JCacheFixture.builder()
            .configure(config -> config.setManagementEnabled(false))
            .build()) {
      fixture.jcache().enableManagement(false);
      jmx.verifyNoInteractions();
    }
  }

  @Test @Tag("isolated")
  void enableStatistics_disabled_doesNotTouchJmx() {
    // When statistics was never enabled, disabling it should not call unregisterMxBean,
    // which would otherwise bootstrap the JMX MBean server (issue #2009)
    try (var jmx = Mockito.mockStatic(JmxRegistration.class);
        var fixture = JCacheFixture.builder()
            .configure(config -> config.setStatisticsEnabled(false))
            .build()) {
      fixture.jcache().enableStatistics(false);
      jmx.verifyNoInteractions();
    }
  }

  @Test @Tag("isolated")
  void statisticsToggle_stopsAndResumesCollection() {
    // Discriminates "counters frozen while disabled and resumed on re-enable" from a regression
    // that unregisters the MXBean while collection continues, or that resets counters on toggle
    try (var fixture = JCacheFixture.builder()
        .configure(config -> {
          config.setStatisticsEnabled(true);
          config.setMaximumSize(OptionalLong.of(1L));
          config.setExecutorFactory(MoreExecutors::directExecutor);
        }).build();
        var jcache = fixture.jcache()) {
      var stats = getStatistics(jcache);

      jcache.put(KEY_1, VALUE_1);
      assertThat(jcache.get(KEY_2)).isNull();
      assertThat(stats.getCachePuts()).isEqualTo(1L);
      assertThat(stats.getCacheMisses()).isEqualTo(1L);
      assertThat(stats.getCacheGets()).isEqualTo(1L);

      jcache.enableStatistics(false);

      // All performed while disabled: puts that force native evictions under maximumSize(1),
      // a removal, and a miss. None of this may be visible after re-enabling.
      for (int key = 0; key < 10; key++) {
        jcache.put(key, key);
      }
      assertThat(jcache.remove(KEY_3)).isFalse();
      assertThat(jcache.get(KEY_2)).isNull();

      jcache.enableStatistics(true);

      // The single get() below is the only enabled-period activity; it must be the only one
      // reflected in the resumed counters
      assertThat(jcache.get(KEY_2)).isNull();
      assertThat(stats.getCachePuts()).isEqualTo(1L);
      assertThat(stats.getCacheRemovals()).isEqualTo(0L);
      assertThat(stats.getCacheEvictions()).isEqualTo(0L);
      assertThat(stats.getCacheMisses()).isEqualTo(2L);
      assertThat(stats.getCacheGets()).isEqualTo(2L);
    }
  }

  @Test
  void postProcess_none() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      var expirable = new Expirable<>(VALUE_1,
          fixture.currentTime().plus(EXPIRY_DURATION).toMillis());
      EntryProcessorEntry<Integer, Integer> entry = Mockito.mock();
      when(entry.getAction()).thenReturn(Action.NONE);
      assertThat(fixture.jcache().postProcess(expirable, entry)).isSameInstanceAs(expirable);
    }
  }

  @Test
  void postProcess_deleted_present() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      var expirable = new Expirable<>(VALUE_1,
          fixture.currentTime().plus(EXPIRY_DURATION).toMillis());
      EntryProcessorEntry<Integer, Integer> entry = Mockito.mock();
      when(entry.getAction()).thenReturn(Action.DELETED);
      when(entry.getKey()).thenReturn(KEY_1);

      var stats = JCacheFixture.getStatistics(fixture.jcache());
      long removalsBefore = stats.getCacheRemovals();
      assertThat(fixture.jcache().postProcess(expirable, entry)).isNull();
      assertThat(stats.getCacheRemovals()).isEqualTo(removalsBefore + 1);
    }
  }

  @Test
  void postProcess_deleted_missing() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      EntryProcessorEntry<Integer, Integer> entry = Mockito.mock();
      when(entry.getAction()).thenReturn(Action.DELETED);
      when(entry.getKey()).thenReturn(KEY_1);

      var stats = JCacheFixture.getStatistics(fixture.jcache());
      long removalsBefore = stats.getCacheRemovals();
      assertThat(fixture.jcache().postProcess(null, entry)).isNull();
      assertThat(stats.getCacheRemovals()).isEqualTo(removalsBefore);
    }
  }

  @Test
  void postProcess_created() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      EntryProcessorEntry<Integer, Integer> entry = Mockito.mock();
      when(entry.getAction()).thenReturn(Action.CREATED);
      when(entry.getKey()).thenReturn(KEY_1);
      when(entry.getValue()).thenReturn(VALUE_2);

      var stats = JCacheFixture.getStatistics(fixture.jcache());
      long putsBefore = stats.getCachePuts();
      var result = fixture.jcache().postProcess(null, entry);
      assertThat(result).isNotNull();
      assertThat(result.get()).isEqualTo(VALUE_2);
      assertThat(stats.getCachePuts()).isEqualTo(putsBefore + 1);
    }
  }

  @Test
  void invoke_eternal_notEvicted() {
    try (var fixture = eternalFixtureWithNegativeClock()) {
      fixture.jcache().put(KEY_1, VALUE_1);

      // isEternal short-circuits before hasExpired, whose (now - MAX_VALUE) subtraction would
      // otherwise overflow to "expired" under the fixture's negative clock
      var stats = JCacheFixture.getStatistics(fixture.jcache());
      long evictionsBefore = stats.getCacheEvictions();
      var result = fixture.jcache().invoke(KEY_1, (entry, args) -> entry.getValue());

      assertThat(result).isEqualTo(VALUE_1);
      assertThat(stats.getCacheEvictions()).isEqualTo(evictionsBefore);
    }
  }

  @Test
  void adjustAccessExpireTime_eternal() throws IOException {
    try (CloseableExpiryPolicy expiry = Mockito.mock();
        var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), expiry)) {
      when(expiry.getExpiryForCreation()).thenReturn(ONE_DAY);
      when(expiry.getExpiryForAccess()).thenReturn(ETERNAL);
      fixture.jcache().put(KEY_1, VALUE_1);

      var expirable = requireNonNull(getExpirable(fixture.jcache(), KEY_1));
      assertThat(expirable.isEternal()).isFalse();

      var duration = fixture.jcache().getAccessExpireTime();
      fixture.jcache().setVariableExpiration(KEY_1, requireNonNull(duration));
      fixture.jcache().adjustAccessExpireTime(expirable, duration, 0);
      assertThat(expirable.isEternal()).isTrue();

      var policy = fixture.jcache().cache.policy().expireVariably().orElseThrow();
      assertThat(policy.getExpiresAfter(KEY_1, TimeUnit.NANOSECONDS).orElseThrow())
          .isAtLeast(Long.MAX_VALUE >> 1);
    }
  }

  @Test
  void adjustAccessExpireTime_exception() throws IOException {
    try (CloseableExpiryPolicy expiry = Mockito.mock();
        var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), expiry)) {
      when(expiry.getExpiryForAccess()).thenThrow(IllegalStateException.class);
      var expirable = new Expirable<>(KEY_1, 0);
      var duration = fixture.jcache().getAccessExpireTime();
      assertThat(duration).isNull();
      fixture.jcache().adjustAccessExpireTime(expirable, duration, 0);
      assertThat(expirable.getExpireTimeMillis()).isEqualTo(0);
    }
  }

  @Test
  void adjustAccessExpireTime_adjustedTimeSentinelZero() throws IOException {
    try (CloseableExpiryPolicy expiry = Mockito.mock();
        var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), expiry)) {
      fixture.jcache().put(KEY_1, VALUE_1);

      var duration = Mockito.spy(new Duration(TimeUnit.MILLISECONDS, 1));
      when(duration.getAdjustedTime(anyLong())).thenReturn(0L);

      var expirable = requireNonNull(getExpirable(fixture.jcache(), KEY_1));
      fixture.jcache().adjustAccessExpireTime(expirable, duration, 1L);
      assertThat(expirable.getExpireTimeMillis()).isEqualTo(-1L);
    }
  }

  @Test
  void adjustAccessExpireTime_adjustedTimeSentinelMaxValue() throws IOException {
    try (CloseableExpiryPolicy expiry = Mockito.mock();
        var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), expiry)) {
      fixture.jcache().put(KEY_1, VALUE_1);

      var duration = Mockito.spy(new Duration(TimeUnit.MILLISECONDS, 1));
      when(duration.getAdjustedTime(anyLong())).thenReturn(Long.MAX_VALUE);

      var expirable = requireNonNull(getExpirable(fixture.jcache(), KEY_1));
      fixture.jcache().adjustAccessExpireTime(expirable, duration, 1L);
      assertThat(expirable.getExpireTimeMillis()).isEqualTo(Long.MAX_VALUE - 1);
    }
  }

  @Test
  void getWriteExpireTime_exception_create() throws IOException {
    try (CloseableExpiryPolicy expiry = Mockito.mock();
        var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), expiry)) {
      when(expiry.getExpiryForCreation()).thenThrow(IllegalStateException.class);
      long time = fixture.jcache().getWriteExpireTimeMillis(true);
      assertThat(time).isEqualTo(Long.MAX_VALUE);
    }
  }

  @Test
  void getWriteExpireTime_exception_update() throws IOException {
    try (CloseableExpiryPolicy expiry = Mockito.mock();
        var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), expiry)) {
      when(expiry.getExpiryForUpdate()).thenThrow(IllegalStateException.class);
      long time = fixture.jcache().getWriteExpireTimeMillis(false);
      assertThat(time).isEqualTo(Long.MIN_VALUE);
    }
  }

  @Test
  void put_expiryThrowsCheckedException_storesWithDefaultExpiry() {
    // A checked exception thrown through the interface by another JVM language falls back to the
    // default expiry like a runtime one, rather than aborting the store after the writer persisted
    CacheWriter<Integer, Integer> writer = Mockito.mock();
    ExpiryPolicy expiry = Mockito.mock();
    when(expiry.getExpiryForCreation()).thenAnswer(invocation -> { throw new IOException(); });
    try (var fixture = JCacheFixture.builder()
        .configure(config -> {
          config.setExpiryPolicyFactory(() -> expiry);
          config.setCacheWriterFactory(() -> writer);
          config.setWriteThrough(true);
        }).build()) {
      fixture.jcache().put(KEY_1, VALUE_1);
      verify(writer).write(any());
      assertThat(fixture.jcache().get(KEY_1)).isEqualTo(VALUE_1);
    }
  }

  @Test
  void put_expiryInterrupted_restoresInterruptStatus() {
    // An interrupted expiry policy falls back to the default duration without failing the put, so
    // the thread's interrupt status is the only trace of the interruption
    ExpiryPolicy expiry = Mockito.mock();
    when(expiry.getExpiryForCreation()).thenAnswer(invocation -> {
      throw new InterruptedException();
    });
    try (var fixture = JCacheFixture.builder()
        .configure(config -> config.setExpiryPolicyFactory(() -> expiry))
        .build()) {
      boolean interrupted;
      try {
        fixture.jcache().put(KEY_1, VALUE_1);
      } finally {
        interrupted = Thread.interrupted();
      }
      assertThat(interrupted).isTrue();
      assertThat(fixture.jcache().get(KEY_1)).isEqualTo(VALUE_1);
    }
  }

  @Test
  void get_expiryInterrupted_restoresInterruptStatus() {
    // An interrupted access expiry leaves the expiration unchanged without failing the read, so
    // the thread's interrupt status is the only trace of the interruption
    ExpiryPolicy expiry = Mockito.mock();
    when(expiry.getExpiryForCreation()).thenReturn(ETERNAL);
    when(expiry.getExpiryForAccess()).thenAnswer(invocation -> {
      throw new InterruptedException();
    });
    try (var fixture = JCacheFixture.builder()
        .configure(config -> config.setExpiryPolicyFactory(() -> expiry))
        .build()) {
      fixture.jcache().put(KEY_1, VALUE_1);
      boolean interrupted;
      Integer value;
      try {
        value = fixture.jcache().get(KEY_1);
      } finally {
        interrupted = Thread.interrupted();
      }
      assertThat(interrupted).isTrue();
      assertThat(value).isEqualTo(VALUE_1);
    }
  }

  @Test
  void put_copierInterrupted_restoresInterruptStatus() {
    // An interrupted copier fails the put, and the wrapping CacheException would otherwise hide
    // the interruption from the caller
    Copier copier = Mockito.mock();
    when(copier.copy(any(), any())).thenAnswer(invocation -> {
      Object object = invocation.getArgument(0);
      if (object.equals(VALUE_1)) {
        throw new InterruptedException();
      }
      return object;
    });
    try (var fixture = JCacheFixture.builder()
        .configure(config -> {
          config.setStoreByValue(true);
          config.setCopierFactory(() -> copier);
        }).build()) {
      boolean interrupted;
      try {
        assertThrows(CacheException.class, () -> fixture.jcache().put(KEY_1, VALUE_1));
      } finally {
        interrupted = Thread.interrupted();
      }
      assertThat(interrupted).isTrue();
      assertThat(fixture.jcache().containsKey(KEY_1)).isFalse();
    }
  }

  @Test
  void getWriteExpireTimeMillis_adjustedTimeSentinelZero() throws IOException {
    try (CloseableExpiryPolicy expiry = Mockito.mock();
        var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), expiry)) {
      var duration = Mockito.spy(new Duration(TimeUnit.MILLISECONDS, 1));
      when(duration.getAdjustedTime(anyLong())).thenReturn(0L);
      when(expiry.getExpiryForCreation()).thenReturn(duration);

      long time = fixture.jcache().getWriteExpireTimeMillis(true);
      assertThat(time).isEqualTo(-1L);
    }
  }

  @Test
  void getWriteExpireTimeMillis_adjustedTimeSentinelMaxValue() throws IOException {
    try (CloseableExpiryPolicy expiry = Mockito.mock();
        var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), expiry)) {
      var duration = Mockito.spy(new Duration(TimeUnit.MILLISECONDS, 1));
      when(duration.getAdjustedTime(anyLong())).thenReturn(Long.MAX_VALUE);
      when(expiry.getExpiryForCreation()).thenReturn(duration);

      long time = fixture.jcache().getWriteExpireTimeMillis(true);
      assertThat(time).isEqualTo(Long.MAX_VALUE - 1);
    }
  }

  @Test
  void unwrap_fail() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      assertThrows(IllegalArgumentException.class, () ->
          fixture.jcache().unwrap(CaffeineConfiguration.class));
    }
  }

  @Test
  void unwrap() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      assertThat(fixture.jcache().unwrap(Cache.class)).isSameInstanceAs(fixture.jcache());
      assertThat(fixture.jcache().unwrap(CacheProxy.class)).isSameInstanceAs(fixture.jcache());
      assertThat(fixture.jcache().unwrap(com.github.benmanes.caffeine.cache.Cache.class))
          .isSameInstanceAs(fixture.jcache().cache);
    }
  }

  @Test
  void unwrap_configuration() {
    abstract class Dummy implements Configuration<Integer, Integer> {
      private static final long serialVersionUID = 1L;
    }
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      assertThrows(IllegalArgumentException.class, () ->
          fixture.jcache().getConfiguration(Dummy.class));
    }
  }

  @Test
  void unwrap_entry() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      fixture.jcache().put(KEY_1, VALUE_1);
      var item = fixture.jcache().iterator().next();
      assertThrows(IllegalArgumentException.class, () -> item.unwrap(String.class));
    }
  }

  @Test
  void put_zeroExpiryOnCreate_publishesCopiedValue() {
    CacheEntryExpiredListener<Integer, MutableInt> listener = Mockito.mock();
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      var config = new MutableConfiguration<Integer, MutableInt>()
          .setExpiryPolicyFactory(CreatedExpiryPolicy.factoryOf(
              new Duration(TimeUnit.MILLISECONDS, 0L)))
          .addCacheEntryListenerConfiguration(new MutableCacheEntryListenerConfiguration<>(
              /* listenerFactory= */ () -> listener, /* filterFactory= */ null,
              /* isOldValueRequired= */ true, /* isSynchronous= */ true));
      try (Cache<Integer, MutableInt> cache = fixture.cacheManager()
              .createCache("expire-on-create", config)) {
        var original = new MutableInt(42);
        cache.put(KEY_1, original);

        ArgumentCaptor<Iterable<CacheEntryEvent<? extends Integer, ? extends MutableInt>>> events =
            ArgumentCaptor.captor();
        verify(listener).onExpired(events.capture());
        var captured = events.getValue().iterator().next().getValue();
        assertThat(captured).isNotSameInstanceAs(original);
        assertThat(captured).isEqualTo(original);
      }
    }
  }

  @Test
  void replaceConditional_storesCopiedValue() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      var config = new MutableConfiguration<Integer, MutableInt>();
      try (Cache<Integer, MutableInt> cache = fixture.cacheManager()
              .createCache("replace-conditional", config)) {
        var original = new MutableInt(VALUE_1);
        var replacement = new MutableInt(VALUE_2);
        cache.put(KEY_1, original);
        assertThat(cache.replace(KEY_1, original, replacement)).isTrue();
        replacement.setValue(VALUE_3);
        assertThat(cache.get(KEY_1)).isEqualTo(new MutableInt(VALUE_2));
      }
    }
  }

  @Test
  void invoke_setValue_storesCopiedValue() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      var config = new MutableConfiguration<Integer, MutableInt>();
      try (Cache<Integer, MutableInt> cache = fixture.cacheManager()
              .createCache("invoke-set-value", config)) {
        var supplied = new MutableInt(VALUE_1);
        cache.invoke(KEY_1, (entry, args) -> {
          entry.setValue(supplied);
          return null;
        });
        supplied.setValue(VALUE_2);
        assertThat(cache.get(KEY_1)).isEqualTo(new MutableInt(VALUE_1));
      }
    }
  }

  @Test
  void readThrough_storesCopiedKey() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      CacheLoader<MutableInt, Integer> loader = Mockito.mock();
      when(loader.load(any())).thenReturn(VALUE_1);
      var config = new MutableConfiguration<MutableInt, Integer>()
          .setReadThrough(true)
          .setCacheLoaderFactory(() -> loader);
      try (Cache<MutableInt, Integer> cache = fixture.cacheManager()
              .createCache("read-through-key", config)) {
        var key = new MutableInt(1);
        assertThat(cache.get(key)).isEqualTo(VALUE_1);
        key.setValue(2);
        assertThat(cache.containsKey(new MutableInt(1))).isTrue();
        assertThat(cache.containsKey(new MutableInt(2))).isFalse();
      }
    }
  }

  @Test
  void readThrough_storesCopiedValue() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      CacheLoader<Integer, MutableInt> loader = Mockito.mock();
      var loaded = new MutableInt(VALUE_1);
      when(loader.load(any())).thenReturn(loaded);
      var config = new MutableConfiguration<Integer, MutableInt>()
          .setReadThrough(true)
          .setCacheLoaderFactory(() -> loader);
      try (Cache<Integer, MutableInt> cache = fixture.cacheManager()
              .createCache("read-through-value", config)) {
        assertThat(cache.get(KEY_1)).isEqualTo(new MutableInt(VALUE_1));
        loaded.setValue(VALUE_2);
        assertThat(cache.get(KEY_1)).isEqualTo(new MutableInt(VALUE_1));
      }
    }
  }

  @Test
  void reads_returnCopies_callerMutationDoesNotCorruptCache() {
    var config = new MutableConfiguration<Integer, MutableInt>();
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock());
         var cache = (CacheProxy<Integer, MutableInt>) fixture.cacheManager()
             .createCache("reads-return-copies", config)) {
      cache.put(KEY_1, new MutableInt(VALUE_1));

      // Each read path hands back a copy: mutating it leaves the stored value untouched.
      requireNonNull(cache.get(KEY_1)).setValue(VALUE_2);
      assertThat(cache.get(KEY_1)).isEqualTo(new MutableInt(VALUE_1));

      requireNonNull(cache.getAll(Set.of(KEY_1)).get(KEY_1)).setValue(VALUE_2);
      assertThat(cache.get(KEY_1)).isEqualTo(new MutableInt(VALUE_1));

      requireNonNull(cache.iterator().next().getValue()).setValue(VALUE_2);
      assertThat(cache.get(KEY_1)).isEqualTo(new MutableInt(VALUE_1));

      // The getAnd* trio returns a copy of the prior value too, the one output-copy surface the
      // above three left unpinned: the call replaces or removes the stored instance, so only its
      // identity can show that what it returns is not the instance its event carries.
      var beforePut = storedValue(cache, KEY_1);
      assertThat(cache.getAndPut(KEY_1, new MutableInt(VALUE_2))).isNotSameInstanceAs(beforePut);

      var beforeReplace = storedValue(cache, KEY_1);
      assertThat(cache.getAndReplace(KEY_1, new MutableInt(VALUE_1)))
          .isNotSameInstanceAs(beforeReplace);

      var beforeRemove = storedValue(cache, KEY_1);
      assertThat(cache.getAndRemove(KEY_1)).isNotSameInstanceAs(beforeRemove);
    }
  }

  /** Returns the instance that the cache stores for the key, read quietly. */
  private static MutableInt storedValue(CacheProxy<Integer, MutableInt> cache, Integer key) {
    return requireNonNull(cache.cache.policy().getIfPresentQuietly(key)).get();
  }

  @Test
  void writes_copyStoredValue_callerMutationDoesNotCorruptCache() {
    var config = new MutableConfiguration<Integer, MutableInt>();
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock());
         var cache = fixture.cacheManager().createCache("writes-copy-stored-value", config)) {
      // putIfAbsent stores a copy on its own compute path (not the shared put helper).
      var putIfAbsentValue = new MutableInt(VALUE_1);
      assertThat(cache.putIfAbsent(KEY_1, putIfAbsentValue)).isTrue();
      putIfAbsentValue.setValue(VALUE_2);
      assertThat(cache.get(KEY_1)).isEqualTo(new MutableInt(VALUE_1));

      // getAndReplace stores a copy of the new value (and returns a copy of the old one).
      var replaceValue = new MutableInt(VALUE_3);
      assertThat(cache.getAndReplace(KEY_1, replaceValue)).isEqualTo(new MutableInt(VALUE_1));
      replaceValue.setValue(VALUE_2);
      assertThat(cache.get(KEY_1)).isEqualTo(new MutableInt(VALUE_3));

      // an EntryProcessor's setValue stores a copy.
      var invokeValue = new MutableInt(VALUE_1);
      cache.invoke(KEY_1, (entry, args) -> {
        entry.setValue(invokeValue);
        return null;
      });
      invokeValue.setValue(VALUE_2);
      assertThat(cache.get(KEY_1)).isEqualTo(new MutableInt(VALUE_1));

      // putAll copies each value on its own path (not the shared put helper).
      var putAllValue = new MutableInt(VALUE_2);
      cache.putAll(Map.of(KEY_2, putAllValue));
      putAllValue.setValue(VALUE_3);
      assertThat(cache.get(KEY_2)).isEqualTo(new MutableInt(VALUE_2));
    }
  }

  @Test
  void iterator_returnsCopiedKey_callerMutationDoesNotCorruptLookup() {
    var config = new MutableConfiguration<MutableInt, Integer>();
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock());
         var cache = fixture.cacheManager().createCache("iterator-copies-key", config)) {
      cache.put(new MutableInt(1), VALUE_1);

      // The iterated key is a copy: mutating it must not change the stored key's identity.
      cache.iterator().next().getKey().setValue(2);
      assertThat(cache.containsKey(new MutableInt(1))).isTrue();
      assertThat(cache.containsKey(new MutableInt(2))).isFalse();
    }
  }

  @Test
  void invoke_priorValueIsCopy_processorMutationDoesNotCorruptCache() {
    var config = new MutableConfiguration<Integer, MutableInt>();
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock());
         var cache = fixture.cacheManager().createCache("invoke-prior-copy", config)) {
      cache.put(KEY_1, new MutableInt(VALUE_1));

      // The processor sees a copy of the stored value; mutating it without setValue is discarded.
      cache.invoke(KEY_1, (entry, args) -> {
        requireNonNull(entry.getValue()).setValue(VALUE_2);
        return null;
      });
      assertThat(cache.get(KEY_1)).isEqualTo(new MutableInt(VALUE_1));
    }
  }

  @Test
  void storeByReference_reads_returnSameInstance() {
    var config = new MutableConfiguration<Integer, MutableInt>().setStoreByValue(false);
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock());
         var cache = fixture.cacheManager().createCache("store-by-reference", config)) {
      var stored = new MutableInt(VALUE_1);
      cache.put(KEY_1, stored);

      // Store-by-reference (the identity copier) hands back the stored instance itself. The TCK
      // pins this for the common ops but not for iterator/invoke/getAndRemove.
      assertThat(cache.iterator().next().getValue()).isSameInstanceAs(stored);
      MutableInt fromInvoke = cache.invoke(KEY_1, (entry, args) -> entry.getValue());
      assertThat(fromInvoke).isSameInstanceAs(stored);
      assertThat(cache.getAndRemove(KEY_1)).isSameInstanceAs(stored);
    }
  }

  @Test
  void readThroughBulk_storesCopiedValue() {
    CacheLoader<Integer, MutableInt> loader = Mockito.mock();
    var loaded1 = new MutableInt(VALUE_1);
    var loaded2 = new MutableInt(VALUE_2);
    when(loader.loadAll(anyIterable())).thenReturn(Map.of(KEY_1, loaded1, KEY_2, loaded2));
    var config = new MutableConfiguration<Integer, MutableInt>()
        .setReadThrough(true)
        .setCacheLoaderFactory(() -> loader);
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock());
         var cache = fixture.cacheManager().createCache("read-through-bulk-value", config)) {
      assertThat(cache.getAll(Set.of(KEY_1, KEY_2)))
          .containsExactly(KEY_1, new MutableInt(VALUE_1), KEY_2, new MutableInt(VALUE_2));

      // The bulk read-through path copies each loaded value; mutating the loader's instance is
      // isolated
      loaded1.setValue(VALUE_3);
      loaded2.setValue(VALUE_3);
      assertThat(cache.get(KEY_1)).isEqualTo(new MutableInt(VALUE_1));
      assertThat(cache.get(KEY_2)).isEqualTo(new MutableInt(VALUE_2));
    }
  }

  @Test
  void readThroughBulk_dispatchesToLoaderLoadAll() {
    CacheLoader<Integer, Integer> loader = Mockito.mock();
    when(loader.loadAll(anyIterable())).thenReturn(Map.of(KEY_1, VALUE_1, KEY_2, VALUE_2));
    var config = new MutableConfiguration<Integer, Integer>()
        .setReadThrough(true)
        .setCacheLoaderFactory(() -> loader);
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock());
         var cache = fixture.cacheManager().createCache("read-through-bulk-dispatch", config)) {
      assertThat(cache.getAll(Set.of(KEY_1, KEY_2)))
          .containsExactly(KEY_1, VALUE_1, KEY_2, VALUE_2);

      // A bulk read-through dispatches once to the loader's loadAll, not per-key load.
      verify(loader).loadAll(anyIterable());
      verify(loader, never()).load(any());
    }
  }

  @Test
  @SuppressFBWarnings("HES_LOCAL_EXECUTOR_SERVICE")
  void close_awaitsInFlightLoadAll() throws InterruptedException {
    @SuppressWarnings("PMD.CloseResource")
    var executor = Executors.newSingleThreadExecutor();
    var letProceed = new CountDownLatch(1);
    var listenerNotified = new AtomicBoolean();
    var blockingLoader = new CacheLoader<Integer, Integer>() {
      @Override public Integer load(Integer key) {
        try {
          letProceed.await();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        return key;
      }
      @Override public Map<Integer, Integer> loadAll(Iterable<? extends Integer> keys) {
        var result = new HashMap<Integer, Integer>();
        keys.forEach(key -> result.put(key, load(key)));
        return result;
      }
    };
    var listener = new CompletionListener() {
      @Override public void onCompletion() {
        listenerNotified.set(true);
      }
      @Override public void onException(Exception e) { /* unused */ }
    };
    try {
      try (var fixture = JCacheFixture.builder()
          .loading(config -> {
            config.setCacheLoaderFactory(() -> blockingLoader);
            config.setReadThrough(true);
          })
          .configure(config -> config.setExecutorFactory(() -> executor))
          .build()) {
        fixture.jcacheLoading().loadAll(Set.of(KEY_1), /* replaceExistingValues= */ true, listener);

        var closeThread = new Thread(() -> fixture.jcacheLoading().close());
        closeThread.start();

        // close() waits for the in-flight loadAll, whose loader is blocked until released
        var blocked = EnumSet.of(BLOCKED, WAITING, TIMED_WAITING);
        await().until(() -> blocked.contains(closeThread.getState()));
        assertThat(closeThread.isAlive()).isTrue();

        letProceed.countDown();
        closeThread.join();
        assertThat(listenerNotified.get()).isTrue();
      }
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  @SuppressFBWarnings("HES_LOCAL_EXECUTOR_SERVICE")
  void close_racingLoadAllSubmission_awaitsTheLoad() throws InterruptedException {
    @SuppressWarnings("PMD.CloseResource")
    var pool = Executors.newSingleThreadExecutor();
    var cacheRef = new AtomicReference<Cache<Integer, Integer>>();
    var closer = new AtomicReference<Thread>();
    var closeReturned = new AtomicBoolean();
    var armed = new AtomicBoolean();
    var closedBeforeNotified = new AtomicReference<@Nullable Boolean>();
    Executor executor = task -> {
      if (armed.getAndSet(false)) {
        // close() runs between the load's submission and its first step, so the load must already
        // be registered for close() to wait for it
        var thread = new Thread(() -> {
          requireNonNull(cacheRef.get()).close();
          closeReturned.set(true);
        });
        closer.set(thread);
        thread.start();
        var settled = EnumSet.of(TIMED_WAITING, TERMINATED);
        await().until(() -> settled.contains(thread.getState()));
      }
      pool.execute(task);
    };
    var listener = new CompletionListener() {
      @Override public void onCompletion() {
        closedBeforeNotified.set(closeReturned.get());
      }
      @Override public void onException(Exception e) {
        closedBeforeNotified.set(closeReturned.get());
      }
    };
    try (var fixture = JCacheFixture.builder()
        .configure(config -> config.setExecutorFactory(() -> executor))
        .build()) {
      @SuppressWarnings("PMD.CloseResource")
      var cache = fixture.jcacheLoading();
      cacheRef.set(cache);
      armed.set(true);
      cache.loadAll(Set.of(KEY_1), /* replaceExistingValues= */ true, listener);
      requireNonNull(closer.get()).join();
      await().until(() -> closedBeforeNotified.get() != null);
      assertThat(closedBeforeNotified.get()).isFalse();
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void close_awaitsRejectedLoadAllNotification() throws InterruptedException {
    Executor rejecting = task -> { throw new RejectedExecutionException("rejected"); };
    CacheLoader<Integer, Integer> loader = Mockito.mock();
    var onExceptionStarted = new CountDownLatch(1);
    var letOnExceptionFinish = new CountDownLatch(1);
    var listenerFinished = new AtomicBoolean();

    var listener = new CompletionListener() {
      @Override public void onCompletion() {}
      @Override public void onException(Exception e) {
        onExceptionStarted.countDown();
        try {
          letOnExceptionFinish.await();
        } catch (InterruptedException ex) {
          Thread.currentThread().interrupt();
        }
        listenerFinished.set(true);
      }
    };

    try (var fixture = JCacheFixture.builder()
        .configure(config -> {
          config.setExecutorFactory(() -> rejecting);
          config.setCacheLoaderFactory(() -> loader);
        }).build()) {
      var loadAllThread = new Thread(() ->
          fixture.jcache().loadAll(KEYS, /* replaceExistingValues= */ true, listener));
      loadAllThread.start();

      onExceptionStarted.await();

      var closeThread = new Thread(() -> fixture.jcache().close());
      closeThread.start();

      var blocked = EnumSet.of(BLOCKED, WAITING, TIMED_WAITING);
      await().until(() -> blocked.contains(closeThread.getState()));
      assertThat(closeThread.isAlive()).isTrue();
      assertThat(listenerFinished.get()).isFalse();

      letOnExceptionFinish.countDown();
      closeThread.join();
      loadAllThread.join();
      assertThat(listenerFinished.get()).isTrue();
    }
  }

  @Test
  @SuppressFBWarnings("HES_LOCAL_EXECUTOR_SERVICE")
  void close_notifiesLoadAllWhoseListenerOutlastsShutdown() throws InterruptedException {
    // close() shuts the owned executor down before it awaits the load, so the executor rejects the
    // notification of a load whose synchronous listener is still running, and it runs in place
    var logger = TestLoggerFactory.getTestLogger(CacheProxy.class);
    logger.clearAll();
    @SuppressWarnings("PMD.CloseResource")
    var executor = Executors.newSingleThreadExecutor();
    var listenerEntered = new AtomicBoolean();
    var letListenerProceed = new AtomicBoolean();
    CacheEntryCreatedListener<Integer, Integer> listener = events -> {
      listenerEntered.set(true);
      await().untilTrue(letListenerProceed);
    };
    var listenerConfig = new MutableCacheEntryListenerConfiguration<>(
        /* listenerFactory= */ () -> listener, /* filterFactory= */ null,
        /* isOldValueRequired= */ false, /* isSynchronous= */ true);
    CompletionListener completion = Mockito.mock();
    try {
      try (var fixture = JCacheFixture.builder()
          .configure(config -> {
            config.setExecutorFactory(() -> executor);
            config.addCacheEntryListenerConfiguration(listenerConfig);
          }).build();
          var cache = fixture.jcacheLoading()) {
        cache.loadAll(Set.of(KEY_1), /* replaceExistingValues= */ false, completion);
        await().untilTrue(listenerEntered);

        var closeThread = new Thread(cache::close);
        closeThread.start();
        await().until(() -> closeThread.getState() == TIMED_WAITING);
        assertThat(executor.isShutdown()).isTrue();

        letListenerProceed.set(true);
        closeThread.join();
        verify(completion).onCompletion();

        var event = Iterables.getOnlyElement(logger.getAllLoggingEvents());
        assertThat(event.getLevel()).isEqualTo(WARN);
        assertThat(event.getThrowable().orElseThrow())
            .isInstanceOf(RejectedExecutionException.class);
      }
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  @SuppressFBWarnings("HES_LOCAL_EXECUTOR_SERVICE")
  void close_awaitsListenerReadingConfiguration() throws InterruptedException {
    @SuppressWarnings("PMD.CloseResource")
    var executor = Executors.newSingleThreadExecutor();
    var cacheRef = new AtomicReference<Cache<Integer, Integer>>();
    var listenerEntered = new CountDownLatch(1);
    CacheEntryCreatedListener<Integer, Integer> listener = events -> {
      listenerEntered.countDown();
      @SuppressWarnings("PMD.CloseResource")
      var cache = requireNonNull(cacheRef.get());
      await().until(cache::isClosed);
      @SuppressWarnings("unchecked")
      var configuration = cache.getConfiguration(Configuration.class);
      assertThat(configuration).isNotNull();
    };
    var listenerNotified = new AtomicBoolean();
    var completionListener = new CompletionListener() {
      @Override public void onCompletion() {
        listenerNotified.set(true);
      }
      @Override public void onException(Exception e) { /* unused */ }
    };
    var listenerConfig = new MutableCacheEntryListenerConfiguration<>(
        /* listenerFactory= */ () -> listener, /* filterFactory= */ null,
        /* isOldValueRequired= */ false, /* isSynchronous= */ true);
    try {
      try (var fixture = JCacheFixture.builder()
          .configure(config -> {
            config.setExecutorFactory(() -> executor);
            config.addCacheEntryListenerConfiguration(listenerConfig);
          }).build();
          var cache = fixture.jcacheLoading()) {
        cacheRef.set(cache);
        cache.loadAll(Set.of(KEY_1), /* replaceExistingValues= */ false, completionListener);
        assertThat(listenerEntered.await(10, TimeUnit.SECONDS)).isTrue();

        // close waits for the load's listener, which reads the configuration once it sees closure
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), cache::close);
        assertThat(listenerNotified.get()).isTrue();
      }
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  @SuppressFBWarnings("HES_LOCAL_EXECUTOR_SERVICE")
  void getAll_awaitsSynchronousListeners() throws InterruptedException, ExecutionException {
    @SuppressWarnings("PMD.CloseResource")
    var executor = Executors.newSingleThreadExecutor();
    try {
      var letProceed = new AtomicBoolean();
      var listenerEntered = new AtomicBoolean();
      CacheEntryCreatedListener<Integer, Integer> listener = events -> {
        listenerEntered.set(true);
        await().untilTrue(letProceed);
      };
      var listenerConfig = new MutableCacheEntryListenerConfiguration<>(
          /* listenerFactory= */ () -> listener, /* filterFactory= */ null,
          /* isOldValueRequired= */ false, /* isSynchronous= */ true);
      try (var fixture = JCacheFixture.builder()
          .configure(config -> {
            config.setExecutorFactory(() -> executor);
            config.addCacheEntryListenerConfiguration(listenerConfig);
          }).build()) {
        // Both publish and getAll must run on the same worker thread so that they share the
        // dispatcher's per-thread pending list. publish queues the listener on the executor's
        // thread, where it parks, so the future stays incomplete and getAll(emptySet) blocks in
        // awaitSynchronous waiting on it.
        var task = new FutureTask<>(() -> {
          fixture.jcache().dispatcher.publishCreated(fixture.jcache(), KEY_1, VALUE_1);
          assertThat(fixture.jcache().getAll(Set.of())).isEmpty();
        }, /* result= */ null);
        var worker = new Thread(task);
        worker.setDaemon(true);
        worker.start();
        try {
          await().untilTrue(listenerEntered);

          // Pre-fix: getAll returns immediately and the worker terminates without joining the
          // pending future. Post-fix: getAll blocks in awaitSynchronous.
          var settled = EnumSet.of(BLOCKED, WAITING, TERMINATED);
          await().until(() -> settled.contains(worker.getState()));
          assertThat(task.isDone()).isFalse();
        } finally {
          letProceed.set(true);
        }
        await().until(task::isDone);
        task.get();
      }
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void removeAll_awaitsSynchronousListenersWhenLoopThrows()
      throws InterruptedException, ExecutionException {
    @SuppressWarnings("PMD.CloseResource")
    var delegate = Executors.newSingleThreadExecutor();
    try {
      // not an ExecutorService, so close() leaves the shared executor running
      @SuppressWarnings("UnnecessaryMethodReference")
      Executor executor = delegate::execute;
      var failTicker = new AtomicBoolean();
      Ticker ticker = () -> {
        if (failTicker.get()) {
          throw new IllegalStateException("ticker");
        }
        return 0L;
      };
      var letProceed = new AtomicBoolean();
      var listenerEntered = new AtomicBoolean();
      CacheEntryRemovedListener<Integer, Integer> listener = events -> {
        listenerEntered.set(true);
        await().untilTrue(letProceed);
      };
      var listenerConfig = new MutableCacheEntryListenerConfiguration<>(
          /* listenerFactory= */ () -> listener, /* filterFactory= */ null,
          /* isOldValueRequired= */ false, /* isSynchronous= */ true);
      try (var fixture = JCacheFixture.builder()
          .configure(config -> {
            config.setExecutorFactory(() -> executor);
            config.setTickerFactory(() -> ticker);
            // a non-eternal entry consults the clock on removal, which is where the loop breaks
            config.setExpiryPolicyFactory(CreatedExpiryPolicy.factoryOf(ONE_DAY));
            config.addCacheEntryListenerConfiguration(listenerConfig);
          }).build();
          var cache = fixture.jcache();) {
        cache.put(KEY_2, VALUE_2);

        var task = new FutureTask<>(() -> {
          // Seed this thread's pending list with an in-flight synchronous future (a parked
          // listener), then break the removal with a throwing Ticker: the loop aborts, and the
          // finally must still await/clear the seeded future rather than leaking it.
          cache.dispatcher.publishRemoved(cache, KEY_1, VALUE_1);
          failTicker.set(true);
          try {
            assertThrows(IllegalStateException.class, () -> cache.removeAll(Set.of(KEY_2)));
          } finally {
            failTicker.set(false);
          }
        }, /* result= */ null);
        var worker = new Thread(task);
        worker.setDaemon(true);
        worker.start();
        try {
          await().untilTrue(listenerEntered);

          // Pre-fix the throw skipped awaitSynchronous and the worker terminated with the seeded
          // future stranded; post-fix the finally blocks in awaitSynchronous until it is released.
          var settled = EnumSet.of(BLOCKED, WAITING, TERMINATED);
          await().until(() -> settled.contains(worker.getState()));
          assertThat(task.isDone()).isFalse();
        } finally {
          letProceed.set(true);
        }
        await().until(task::isDone);
        task.get();
      }
    } finally {
      delegate.shutdownNow();
    }
  }

  @Test
  @SuppressWarnings("try")
  void invokeAll_emptyKeys_closed_throws() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock());
         var cache = fixture.jcache()) {
      cache.close();
      assertThrows(IllegalStateException.class, () ->
          cache.invokeAll(Set.of(), Mockito.mock()));
    }
  }

  @Test
  @SuppressWarnings("try")
  void clear_closed_throws() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock());
         var cache = fixture.jcache()) {
      cache.close();
      assertThrows(IllegalStateException.class, cache::clear);
    }
  }

  @Test
  void clear_waitsOnAnEntry_doesNotStallWriterOfClearedKey() throws InterruptedException {
    // clear() removes an expired entry and then waits on another entry's computation, which must
    // not stall a synchronous writer of the removed key
    CacheOperationListener listener = Mockito.mock();
    try (var fixture = JCacheFixture.builder().configure(config -> {
          config.setExecutorFactory(MoreExecutors::directExecutor);
          config.setExpiryPolicyFactory(() -> new CreatedExpiryPolicy(
              new Duration(TimeUnit.MILLISECONDS, EXPIRY_DURATION.toMillis())));
          config.addCacheEntryListenerConfiguration(new MutableCacheEntryListenerConfiguration<>(
              /* listenerFactory= */ () -> listener, /* filterFactory= */ null,
              /* isOldValueRequired= */ false, /* isSynchronous= */ true));
        }).build();
        var cache = fixture.jcache()) {
      cache.put(KEY_1, VALUE_1);
      cache.put(KEY_2, VALUE_2);
      fixture.advancePastExpiry();

      var holding = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var holder = CompletableFuture.runAsync(() ->
          cache.cache.asMap().compute(KEY_2, (key, expirable) -> {
            holding.countDown();
            Uninterruptibles.awaitUninterruptibly(release);
            return expirable;
          }));
      holding.await();
      var clear = CompletableFuture.runAsync(cache::clear);
      await().until(() -> cache.cache.asMap().size() == 1);

      try {
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(5),
            () -> cache.put(KEY_1, VALUE_3));
      } finally {
        release.countDown();
        holder.join();
        clear.join();
      }
    }
  }

  @Test
  @SuppressWarnings("try")
  void registerAndDeregisterCacheEntryListener_closed_throws() {
    CacheEntryCreatedListener<Integer, Integer> listener = Mockito.mock();
    var config = new MutableCacheEntryListenerConfiguration<>(() -> listener,
        /* filterFactory= */ null, /* isOldValueRequired= */ false, /* isSynchronous= */ false);
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock());
         var cache = fixture.jcache()) {
      cache.close();
      assertThrows(IllegalStateException.class, () -> cache.registerCacheEntryListener(config));
      assertThrows(IllegalStateException.class, () -> cache.deregisterCacheEntryListener(config));
    }
  }

  @Test
  void invokeAll_emptyKeys_nullProcessor_throws() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      assertThrows(NullPointerException.class, () ->
          fixture.jcache().invokeAll(Set.of(), nullRef()));
    }
  }

  @Test
  @SuppressFBWarnings("UVA_REMOVE_NULL_ARG")
  void invoke_nullArgumentsArray_forwarded() {
    try (var fixture = JCacheFixture.builder().build()) {
      boolean result = fixture.jcache().invoke(KEY_1,
          (entry, arguments) -> (arguments == null), (Object[]) null);
      int argumentCount = fixture.jcache().invoke(KEY_1,
          (entry, arguments) -> requireNonNull(arguments).length);

      assertThat(result).isTrue();
      assertThat(argumentCount).isEqualTo(0);
    }
  }

  @Test
  @SuppressFBWarnings("UVA_REMOVE_NULL_ARG")
  void invokeAll_nullArgumentsArray_forwarded() {
    try (var fixture = JCacheFixture.builder().build()) {
      var results = fixture.jcache().invokeAll(Set.of(KEY_1, KEY_2),
          (entry, arguments) -> (arguments == null), (Object[]) null);

      assertThat(requireNonNull(results.get(KEY_1)).get()).isTrue();
      assertThat(requireNonNull(results.get(KEY_2)).get()).isTrue();
    }
  }

  @Test
  void invokeAll_perKeyFailure_isolatedNotAborted() {
    var config = new MutableConfiguration<Object, Integer>();
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock());
         var cache = fixture.cacheManager().createCache("invokeAll-nonSerializableKey", config)) {
      var goodKey = KEY_1;
      var badKey = new Object();
      cache.put(goodKey, VALUE_1);
      var results = cache.invokeAll(Set.of(goodKey, badKey), (entry, args) -> entry.getValue());

      // The good key is processed and returned; one bad key does not abort the batch
      assertThat(requireNonNull(results.get(goodKey)).get()).isEqualTo(VALUE_1);
      // The store-by-value copy failure of the bad key is isolated to its own result.
      assertThrows(EntryProcessorException.class, () -> requireNonNull(results.get(badKey)).get());
    }
  }

  @Test
  void invokeAll_nullKeyElement_rejectedBeforeProcessing() {
    var calls = new AtomicInteger();
    try (var fixture = JCacheFixture.builder().build()) {
      var keys = new LinkedHashSet<Integer>();
      keys.add(KEY_1);
      keys.add(nullRef());
      fixture.jcache().put(KEY_1, VALUE_1);

      assertThrows(NullPointerException.class, () -> fixture.jcache().invokeAll(
          keys, (entry, args) -> {
            calls.incrementAndGet();
            return entry.getValue();
          }));

      // Caffeine's stronger behavior: the null element is prevalidated, so no processor call
      // happens for the valid key either, and the map is left unchanged.
      assertThat(calls.get()).isEqualTo(0);
      assertThat(fixture.jcache().get(KEY_1)).isEqualTo(VALUE_1);
    }
  }

  @ParameterizedTest @MethodSource("readOperations")
  void readOp_outputCopyTime_includedInGetTime(boolean readThrough, boolean bulk) {
    var onCopy = new AtomicReference<Runnable>(() -> {});
    var copier = new Copier() {
      @Override public <T> T copy(T object, ClassLoader classLoader) {
        if (object.equals(VALUE_1)) {
          onCopy.get().run();
        }
        return object;
      }
    };
    CacheOperationListener listener = Mockito.mock();
    var jcacheFixture = JCacheFixture.builder().configure(config -> {
      config.setStoreByValue(true);
      config.setStatisticsEnabled(true);
      config.setCopierFactory(() -> copier);
      config.setExpiryPolicyFactory(EternalExpiryPolicy.factoryOf());
    });
    try (var fixture = jcacheFixture.build();
         var cache = readThrough ? fixture.jcacheLoading() : fixture.jcache()) {
      cache.put(KEY_1, VALUE_1);
      cache.registerCacheEntryListener(new MutableCacheEntryListenerConfiguration<>(
          () -> listener, null, /* isOldValueRequired= */ true, /* isSynchronous= */ true));
      var statistics = getStatistics(cache);
      statistics.clear();
      onCopy.set(() -> fixture.ticker().advance(java.time.Duration.ofMillis(1)));

      if (bulk) {
        assertThat(cache.getAll(Set.of(KEY_1))).containsExactly(KEY_1, VALUE_1);
      } else {
        assertThat(cache.get(KEY_1)).isEqualTo(VALUE_1);
      }

      assertThat(cache.containsKey(KEY_1)).isTrue();
      assertThat(statistics.getCacheHits()).isEqualTo(1);
      assertThat(statistics.getCacheGets()).isEqualTo(1);
      assertThat(statistics.getCacheMisses()).isEqualTo(0);
      assertThat(statistics.getCachePuts()).isEqualTo(0);
      assertThat(statistics.getCacheRemovals()).isEqualTo(0);
      assertThat(statistics.getCacheEvictions()).isEqualTo(0);
      verifyNoInteractions(listener);
      assertThat(statistics.getAverageGetTime()).isEqualTo(1_000f);
    }
  }

  static Stream<Arguments> readOperations() {
    return Stream.of(arguments(false, false), arguments(false, true),
        arguments(true, false), arguments(true, true));
  }

  @ParameterizedTest @MethodSource("writeOperations")
  void writeOp_inputCopyTime_includedInPutTime(boolean bulk, boolean update, boolean statsEnabled) {
    var onCopy = new AtomicReference<Runnable>(() -> {});
    var copier = new Copier() {
      @Override public <T> T copy(T object, ClassLoader classLoader) {
        if (object.equals(VALUE_1)) {
          onCopy.get().run();
        }
        return object;
      }
    };
    CacheOperationListener listener = Mockito.mock();
    var jcacheFixture = JCacheFixture.builder().configure(config -> {
      config.setStoreByValue(true);
      config.setCopierFactory(() -> copier);
      config.setStatisticsEnabled(statsEnabled);
      config.setExpiryPolicyFactory(EternalExpiryPolicy.factoryOf());
    });
    try (var fixture = jcacheFixture.build();
         var cache = fixture.jcache()) {
      if (update) {
        cache.put(KEY_1, VALUE_2);
      }
      cache.registerCacheEntryListener(new MutableCacheEntryListenerConfiguration<>(
          () -> listener, null, /* isOldValueRequired= */ true, /* isSynchronous= */ true));
      var statistics = getStatistics(cache);
      statistics.clear();
      onCopy.set(() -> fixture.ticker().advance(java.time.Duration.ofMillis(1)));

      if (bulk) {
        cache.putAll(Map.of(KEY_1, VALUE_1));
      } else {
        cache.put(KEY_1, VALUE_1);
      }

      if (update) {
        verify(listener).onUpdated(anyIterable());
      } else {
        verify(listener).onCreated(anyIterable());
      }
      Mockito.verifyNoMoreInteractions(listener);
      assertThat(statistics.getCachePuts()).isEqualTo(statsEnabled ? 1 : 0);
      assertThat(statistics.getCacheHits()).isEqualTo(0);
      assertThat(statistics.getCacheGets()).isEqualTo(0);
      assertThat(statistics.getCacheMisses()).isEqualTo(0);
      assertThat(statistics.getCacheRemovals()).isEqualTo(0);
      assertThat(statistics.getCacheEvictions()).isEqualTo(0);
      float averagePutTime = statistics.getAveragePutTime();
      assertThat(cache.get(KEY_1)).isEqualTo(VALUE_1);
      assertThat(averagePutTime).isEqualTo(statsEnabled ? 1_000f : 0f);
    }
  }

  static Stream<Arguments> writeOperations() {
    return Stream.of(
        arguments(false, false, false), arguments(false, false, true),
        arguments(false, true, false), arguments(false, true, true),
        arguments(true, false, false), arguments(true, false, true),
        arguments(true, true, false), arguments(true, true, true));
  }

  interface CacheOperationListener extends CacheEntryCreatedListener<Integer, Integer>,
      CacheEntryUpdatedListener<Integer, Integer>, CacheEntryRemovedListener<Integer, Integer>,
      CacheEntryExpiredListener<Integer, Integer> {}

  @Test
  void copierFailure_wrappedInCacheException() {
    // A non-CacheException copier failure surfaces as CacheException across the API (spec: each op
    // @throws CacheException), matching LoadingCacheProxy and the reference implementation
    var armed = new AtomicBoolean(false);
    var copier = new Copier() {
      @Override public <T> T copy(T object, ClassLoader classLoader) {
        if (armed.get() && object.equals(VALUE_1)) {
          throw new IllegalArgumentException("copy failed");
        }
        return object;
      }
    };
    try (var fixture = JCacheFixture.builder()
        .configure(config -> {
          config.setStoreByValue(true);
          config.setCopierFactory(() -> copier);
        }).build();
        var cache = fixture.jcache()) {
      cache.put(KEY_1, VALUE_1);
      armed.set(true);
      // read copies (get, getAll, getAndRemove) and a write copy (put)
      assertThrows(CacheException.class, () -> cache.get(KEY_1));
      assertThrows(CacheException.class, () -> cache.getAll(Set.of(KEY_1)));
      assertThrows(CacheException.class, () -> cache.put(KEY_2, VALUE_1));
      assertThrows(CacheException.class, () -> cache.getAndRemove(KEY_1));
    }
  }

  @Test
  void replace_absent_copierFails_isNoOp() {
    // An absent key is not replaced, so the new value is not copied and cannot fail the operation
    var copier = new Copier() {
      @Override public <T> T copy(T object, ClassLoader classLoader) {
        checkArgument(!object.equals(VALUE_1), "copy failed");
        return object;
      }
    };
    try (var fixture = JCacheFixture.builder()
        .configure(config -> {
          config.setStoreByValue(true);
          config.setCopierFactory(() -> copier);
        }).build();
        var cache = fixture.jcache()) {
      assertThat(cache.replace(KEY_1, VALUE_2, VALUE_1)).isFalse();
      assertThat(cache.replace(KEY_1, VALUE_1)).isFalse();
      assertThat(cache.getAndReplace(KEY_1, VALUE_1)).isNull();
    }
  }

  @Test
  void invoke_created_copierThrows_doesNotWriteThrough() throws IOException {
    var copier = new Copier() {
      @Override public <T> T copy(T object, ClassLoader classLoader) {
        checkArgument(!object.equals(VALUE_1), "copy failed");
        return object;
      }
    };
    try (CloseableCacheWriter writer = Mockito.mock();
        var fixture = JCacheFixture.builder().configure(config -> {
          config.setStoreByValue(true);
          config.setCopierFactory(() -> copier);
          config.setCacheWriterFactory(() -> writer);
          config.setWriteThrough(true);
        }).build();
        var cache = fixture.jcache()) {
      // The store-by-value copy fails after the processor sets the value; it must abort before the
      // write-through, so a failed create leaves neither the store written nor the cache updated.
      assertThrows(EntryProcessorException.class, () ->
          cache.invoke(KEY_1, (entry, args) -> {
            entry.setValue(VALUE_1);
            return null;
          }));
      verifyNoInteractions(writer);
      assertThat(cache.containsKey(KEY_1)).isFalse();
    }
  }

  @Test
  void invoke_updated_copierThrows_doesNotWriteThrough() throws IOException {
    var armed = new AtomicBoolean(false);
    var copier = new Copier() {
      @Override public <T> T copy(T object, ClassLoader classLoader) {
        if (armed.get() && object.equals(VALUE_2)) {
          throw new IllegalArgumentException("copy failed");
        }
        return object;
      }
    };
    try (CloseableCacheWriter writer = Mockito.mock();
        var fixture = JCacheFixture.builder().configure(config -> {
          config.setStoreByValue(true);
          config.setCopierFactory(() -> copier);
          config.setCacheWriterFactory(() -> writer);
          config.setWriteThrough(true);
        }).build();
        var cache = fixture.jcache()) {
      cache.put(KEY_1, VALUE_1);
      armed.set(true);
      clearInvocations(writer);

      assertThrows(EntryProcessorException.class, () ->
          cache.invoke(KEY_1, (entry, args) -> {
            entry.setValue(VALUE_2);
            return null;
          }));
      verify(writer, never()).write(any());
    }
  }

  @Test
  void unwrap_nativeLoad_dispatchesAndDoesNotStallTheKey() {
    var events = new ArrayList<Integer>();
    CacheEntryCreatedListener<Integer, Integer> listener =
        published -> published.forEach(event -> events.add(event.getKey()));
    var listenerConfig = new MutableCacheEntryListenerConfiguration<>(
        /* listenerFactory= */ () -> listener, /* filterFactory= */ null,
        /* isOldValueRequired= */ false, /* isSynchronous= */ true);
    var jcacheFixture = JCacheFixture.builder()
        .configure(config -> {
          config.setExecutorFactory(MoreExecutors::directExecutor);
          config.addCacheEntryListenerConfiguration(listenerConfig);
        });
    try (var fixture = jcacheFixture.build();
         var cache = fixture.jcacheLoading()) {
      // a load driven through the native cache has no enclosing operation to release a deferred
      // dispatch, so it publishes immediately rather than queuing behind a gate nobody completes
      @SuppressWarnings("unchecked")
      var unwrapped = (LoadingCache<Integer, Expirable<Integer>>) cache.unwrap(LoadingCache.class);
      assertThat(unwrapped.get(KEY_1)).isNotNull();
      assertThat(events).containsExactly(KEY_1);

      // the key's dispatch chain must have drained, or the next operation on it would never return
      assertTimeoutPreemptively(java.time.Duration.ofSeconds(10), () -> cache.put(KEY_1, VALUE_1));
      assertThat(cache.get(KEY_1)).isEqualTo(VALUE_1);
    }
  }

  @Test
  void put_writeThrough_eventExecutorRejects_doesNotSplitTheStore() throws IOException {
    Executor rejecting = task -> { throw new RejectedExecutionException("test"); };
    CacheEntryCreatedListener<Integer, Integer> listener = events -> {};
    var listenerConfig = new MutableCacheEntryListenerConfiguration<>(
        /* listenerFactory= */ () -> listener, /* filterFactory= */ null,
        /* isOldValueRequired= */ false, /* isSynchronous= */ true);
    try (CloseableCacheWriter writer = Mockito.mock();
        var fixture = JCacheFixture.builder().configure(config -> {
          config.setExecutorFactory(() -> rejecting);
          config.setCacheWriterFactory(() -> writer);
          config.setWriteThrough(true);
          config.addCacheEntryListenerConfiguration(listenerConfig);
        }).build();
        var cache = fixture.jcache()) {
      // The writer commits inside the compute, so a rejected dispatch must not abort the cache
      // mutation and leave the system of record ahead of it. The rejection is a listener failure
      // and surfaces as one, after the store and the cache agree.
      var thrown = assertThrows(CacheEntryListenerException.class, () -> cache.put(KEY_1, VALUE_1));
      assertThat(thrown).hasCauseThat().hasCauseThat()
          .isInstanceOf(RejectedExecutionException.class);

      verify(writer).write(any());
      assertThat(cache.get(KEY_1)).isEqualTo(VALUE_1);
    }
  }

  @Test
  void publish_idleKey_rejectingExecutor_doesNotThrow() {
    Executor rejecting = task -> { throw new RejectedExecutionException("test"); };
    CacheEntryCreatedListener<Integer, Integer> listener = events -> {};
    try (var fixture = JCacheFixture.builder().configure(config -> {
          config.setExecutorFactory(() -> rejecting);
          config.addCacheEntryListenerConfiguration(new MutableCacheEntryListenerConfiguration<>(
              () -> listener, /* filterFactory= */ null,
              /* isOldValueRequired= */ false, /* isSynchronous= */ true));
        }).build()) {
      // Outside a computation there is no gate, so an idle key's first event takes the dependent
      // stage, which keeps the rejection for the synchronous awaiter instead of throwing it here
      fixture.jcache().dispatcher.publishCreated(fixture.jcache(), KEY_1, VALUE_1);
      assertThrows(CacheEntryListenerException.class,
          fixture.jcache().dispatcher::awaitSynchronous);
    }
  }

  @Test
  void invoke_writeThrough_writerReceivesImmutableEntry() throws IOException {
    var written = new ArrayList<Cache.Entry<? extends Integer, ? extends Integer>>();
    try (CloseableCacheWriter writer = Mockito.mock();
        var fixture = JCacheFixture.builder().configure(config -> {
          config.setCacheWriterFactory(() -> writer);
          config.setWriteThrough(true);
        }).build();
        var cache = fixture.jcache()) {
      doAnswer(invocation -> {
        written.add(invocation.getArgument(0));
        return null;
      }).when(writer).write(any());

      // postProcess must hand the writer an immutable EntryProxy, not the live EntryProcessorEntry
      // (a MutableEntry) the processor mutated, matching every other write-through site
      Integer created = cache.invoke(KEY_1, (entry, args) -> {
        entry.setValue(VALUE_1);
        return VALUE_1;
      });
      Integer updated = cache.invoke(KEY_1, (entry, args) -> {
        entry.setValue(VALUE_2);
        return VALUE_2;
      });
      assertThat(created).isEqualTo(VALUE_1);
      assertThat(updated).isEqualTo(VALUE_2);

      assertThat(written).hasSize(2);
      var values = new ArrayList<Integer>();
      for (Cache.Entry<? extends Integer, ? extends Integer> entry : written) {
        assertThat(entry).isNotInstanceOf(MutableEntry.class);
        values.add(entry.getValue());
      }
      assertThat(values).containsExactly(VALUE_1, VALUE_2).inOrder();
    }
  }

  @Test
  void put_nullCreationExpiry_defaultsToEternal() {
    // The spec leaves a null getExpiryForCreation() unspecified for a create (there is no prior
    // duration to keep), so it defaults to eternal, as on the read-through load path, rather than
    // the born-expired Long.MIN_VALUE sentinel that a negative ticker would expire immediately
    ExpiryPolicy expiry = Mockito.mock();
    when(expiry.getExpiryForCreation()).thenReturn(null);
    try (var fixture = JCacheFixture.builder().configure(config ->
            config.setExpiryPolicyFactory(() -> expiry)).build();
        var cache = fixture.jcache()) {
      cache.put(KEY_1, VALUE_1);
      // The MIN_VALUE sentinel isn't eternal and its native deadline (MIN_VALUE - ticker) can even
      // evict the entry born-expired under some clocks; assert presence first for a clean failure
      var expirable = getExpirable(cache, KEY_1);
      assertThat(expirable).isNotNull();
      assertThat(requireNonNull(expirable).isEternal()).isTrue();
    }
  }

  @Test
  void close_alreadyClosed() {
    LoadingCache<Integer, @Nullable Expirable<Integer>> underlying = Mockito.mock();
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      var cache = new CacheProxy<Integer, Integer>("mock", Mockito.mock(), fixture.cacheManager(),
          Mockito.mock(), underlying, Mockito.mock(), Mockito.mock(), Mockito.mock(),
          Mockito.mock(), Mockito.mock(), Copier.identity()) {
        int isClosed;
        @Override public boolean isClosed() {
          isClosed++;
          return (isClosed > 1);
        }
        boolean isReallyClosed() {
          return super.isClosed();
        }
      };
      try (cache) {
        cache.close();
        assertThat(cache.isClosed).isEqualTo(2);
        assertThat(cache.isReallyClosed()).isFalse();
      }
    }
  }

  @Test
  void close_executorShutdownThrows_stillClosesResources() throws IOException {
    // shutdown() is the one close step outside the tryClose chain, so a throwing executor left
    // closed=true with the expiry, writer, loader and listeners never closed, and a retry returned
    // at isClosed(). The sibling steps in this method are wrapped the same way.
    class ThrowingShutdown extends AbstractExecutorService {
      @Override public void shutdown() {
        throw new IllegalStateException("shutdown");
      }
      @Override public List<Runnable> shutdownNow() {
        return List.of();
      }
      @Override public boolean isShutdown() {
        return false;
      }
      @Override public boolean isTerminated() {
        return false;
      }
      @Override public boolean awaitTermination(long timeout, TimeUnit unit) {
        return true;
      }
      @Override public void execute(Runnable command) {
        command.run();
      }
    }
    try (CloseableCacheLoader loader = Mockito.mock();
        CloseableCacheWriter writer = Mockito.mock();
        CloseableExpiryPolicy expiry = Mockito.mock()) {
      var executor = new ThrowingShutdown();
      when(expiry.getExpiryForCreation()).thenReturn(ETERNAL);
      try (var fixture = JCacheFixture.builder()
          .configure(config -> {
            config.setExecutorFactory(() -> executor);
            config.setExpiryPolicyFactory(() -> expiry);
            config.setCacheLoaderFactory(() -> loader);
            config.setCacheWriterFactory(() -> writer);
          }).build()) {
        fixture.jcache().close();

        verify(expiry, atLeastOnce()).close();
        verify(loader, atLeastOnce()).close();
        verify(writer, atLeastOnce()).close();
      }
    }
  }

  @Test
  void close_fails() throws IOException {
    try (CloseableCacheLoader loader = Mockito.mock();
        CloseableCacheWriter writer = Mockito.mock();
        CloseableExpiryPolicy expiry = Mockito.mock();
        CloseableCacheEntryListener listener = Mockito.mock();
        var fixture = jcacheFixture(loader, writer, expiry)) {
      doThrow(IOException.class).when(loader).close();
      doThrow(IOException.class).when(writer).close();
      doThrow(IOException.class).when(expiry).close();
      doThrow(IOException.class).when(listener).close();
      fixture.jcacheLoading().inFlight.add(
          CompletableFuture.failedFuture(new IllegalStateException()));

      var configuration = new MutableCacheEntryListenerConfiguration<>(
          /* listenerFactory= */ () -> listener, /* filterFactory= */ () -> event -> true,
          /* isOldValueRequired= */ false, /* isSynchronous= */ false);
      fixture.jcacheLoading().registerCacheEntryListener(configuration);

      fixture.jcacheLoading().close();
      verify(expiry, atLeastOnce()).close();
      verify(loader, atLeastOnce()).close();
      verify(writer, atLeastOnce()).close();
      verify(listener, atLeastOnce()).close();
    } catch (IOException expected) { /* ignored */ }
  }

  @Test
  void close_resourcesThrowSameInstance_doesNotSelfSuppress() throws IOException {
    var failure = new IOException();
    try (CloseableCacheLoader loader = Mockito.mock();
        CloseableCacheWriter writer = Mockito.mock();
        CloseableExpiryPolicy expiry = Mockito.mock();
        var fixture = jcacheFixture(loader, writer, expiry)) {
      // Two resources throw the same Throwable instance on close(). tryClose must guard against
      // error.addSuppressed(error), which throws IllegalArgumentException ("Self-suppression not
      // permitted") and would abort close() before the remaining resources are released.
      doThrow(failure).when(expiry).close();
      doThrow(failure).when(writer).close();

      fixture.jcacheLoading().close();

      verify(expiry, atLeastOnce()).close();
      verify(writer, atLeastOnce()).close();

      // Reset so this test's own try-with-resources cleanup does not self-suppress on the shared
      // instance (the JDK's try-with-resources combines close failures the same way tryClose does).
      Mockito.doNothing().when(expiry).close();
      Mockito.doNothing().when(writer).close();
    }
  }

  static Stream<Arguments> exceptions() {
    return Stream.of(
        arguments(new IllegalStateException(), IllegalStateException.class, false),
        arguments(new NullPointerException(), NullPointerException.class, false),
        arguments(new ClassCastException(), ClassCastException.class, false),
        arguments(new CacheException(), CacheException.class, false),
        arguments(new UncheckedTimeoutException(), CacheException.class, true));
  }

  @Test
  void close_interrupted() {
    try (var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      var neverCompletes = new CompletableFuture<@Nullable Void>();
      fixture.jcache().inFlight.add(neverCompletes);

      // Interrupt before close() so get() throws InterruptedException immediately
      Thread.currentThread().interrupt();
      fixture.jcache().close();

      // close() restores the interrupt flag via Thread.currentThread().interrupt()
      assertThat(Thread.interrupted()).isTrue();
    }
  }

  @Test
  void close_singlePass_closeablesInvokedOnce() throws IOException {
    try (CloseableCacheLoader loader = Mockito.mock();
        CloseableCacheWriter writer = Mockito.mock();
        CloseableExpiryPolicy expiry = Mockito.mock();
        CloseableCacheEntryListener listener = Mockito.mock();
        var fixture = jcacheFixture(loader, writer, expiry)) {
      var configuration = new MutableCacheEntryListenerConfiguration<>(
          /* listenerFactory= */ () -> listener, /* filterFactory= */ () -> event -> true,
          /* isOldValueRequired= */ false, /* isSynchronous= */ false);
      fixture.jcacheLoading().registerCacheEntryListener(configuration);

      fixture.jcacheLoading().close();
      verify(expiry).close();
      verify(loader).close();
      verify(writer).close();
      verify(listener).close();
    }
  }

  @Test
  @SuppressWarnings("try")
  void close_afterManagerClosed_releasesResources() throws IOException {
    try (CloseableExpiryPolicy expiry = Mockito.mock();
        var fixture = jcacheFixture(Mockito.mock(), Mockito.mock(), Mockito.mock())) {
      when(expiry.getExpiryForCreation()).thenReturn(ETERNAL);
      try (var orphan = new CacheProxy<Integer, Integer>("orphan", Runnable::run,
          fixture.cacheManager(), new CaffeineConfiguration<>(), Mockito.mock(), Mockito.mock(),
          Optional.empty(), expiry, Mockito.mock(), Mockito.mock(), Copier.identity())) {
        fixture.cacheManager().close();
        orphan.close();

        assertThat(orphan.isClosed()).isTrue();
        verify(expiry).close();
      }
    }
  }

  /** A synchronous listener configuration whose equality is identity. */
  static final class IdentityListenerConfiguration
      implements CacheEntryListenerConfiguration<Integer, Integer> {
    private static final long serialVersionUID = 1L;

    final Factory<? extends CacheEntryListener<? super Integer, ? super Integer>> listenerFactory;

    IdentityListenerConfiguration(
        Factory<? extends CacheEntryListener<? super Integer, ? super Integer>> listenerFactory) {
      this.listenerFactory = listenerFactory;
    }
    @Override
    @SuppressWarnings("unchecked")
    public Factory<CacheEntryListener<? super Integer, ? super Integer>>
        getCacheEntryListenerFactory() {
      return (Factory<CacheEntryListener<? super Integer, ? super Integer>>) listenerFactory;
    }
    @Override
    public @Nullable Factory<CacheEntryEventFilter<? super Integer, ? super Integer>>
        getCacheEntryEventFilterFactory() {
      return null;
    }
    @Override public boolean isOldValueRequired() {
      return false;
    }
    @Override public boolean isSynchronous() {
      return true;
    }
  }

  interface CloseableExpiryPolicy extends ExpiryPolicy, Closeable {}
  interface CloseableCacheLoader extends CacheLoader<Integer, Integer>, Closeable {}
  interface CloseableCacheWriter extends CacheWriter<Integer, Integer>, Closeable {}
  @SuppressWarnings("PMD.ImplicitFunctionalInterface")
  interface CloseableCacheEntryListener extends CacheEntryListener<Integer, Integer>, Closeable {}
  interface SerializableCloseableListener
      extends CacheEntryCreatedListener<Integer, Integer>, Closeable, Serializable {}
}
