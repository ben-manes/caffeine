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
package com.github.benmanes.caffeine.jcache;

import static com.github.benmanes.caffeine.jcache.JCacheFixture.await;
import static com.github.benmanes.caffeine.jcache.JCacheFixture.nullRef;
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static java.lang.Thread.State.BLOCKED;
import static java.lang.Thread.State.WAITING;
import static java.util.Locale.US;
import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.management.ManagementFactory;
import java.lang.ref.WeakReference;
import java.net.URI;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import javax.cache.Cache;
import javax.cache.CacheException;
import javax.cache.configuration.CompleteConfiguration;
import javax.cache.configuration.Configuration;
import javax.cache.configuration.Factory;
import javax.cache.configuration.MutableCacheEntryListenerConfiguration;
import javax.cache.configuration.MutableConfiguration;
import javax.cache.event.CacheEntryCreatedListener;
import javax.cache.event.CacheEntryListener;
import javax.cache.spi.CachingProvider;
import javax.management.ObjectName;
import javax.management.OperationsException;

import org.apache.commons.lang3.reflect.FieldUtils;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.facebook.infer.annotation.SuppressLint;
import com.github.benmanes.caffeine.jcache.configuration.CaffeineConfiguration;
import com.github.benmanes.caffeine.jcache.configuration.TypesafeConfigurator;
import com.github.benmanes.caffeine.jcache.spi.CaffeineCachingProvider;
import com.google.common.testing.GcFinalization;
import com.typesafe.config.ConfigFactory;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * @author eiden (Christoffer Eide)
 * @author ben.manes@gmail.com (Ben Manes)
 */
final class CacheManagerTest {

  @Test
  void jmxBeanIsRegistered_createCache() throws OperationsException {
    try (var fixture = JCacheFixture.builder().build()) {
      checkConfigurationJmx(fixture.cacheManager().createCache("cache-not-in-config-file",
          TypesafeConfigurator.from(ConfigFactory.load(), "test-cache").orElseThrow()));
    }
  }

  @Test
  @SuppressWarnings("try")
  void createCache_illegalObjectNameChar() {
    // a quote is illegal unquoted in an ObjectName; without sanitizing it createCache
    // throws after registering the cache, stranding an unclosable proxy
    var config = new MutableConfiguration<Integer, Integer>()
        .setManagementEnabled(true).setStatisticsEnabled(true);
    try (var fixture = JCacheFixture.builder().build();
         var cache = fixture.cacheManager().createCache("a\"b", config)) {
      cache.put(1, 2);
      assertThat(cache.get(1)).isEqualTo(2);
      cache.close();
      assertThat(cache.isClosed()).isTrue();
    }
  }

  @Test
  void jmxBeanIsRegistered_getCache() throws OperationsException {
    try (var fixture = JCacheFixture.builder().build()) {
      checkConfigurationJmx(requireNonNull(fixture.cacheManager().getCache("test-cache")));
    }
  }

  @Test
  void getCache_nullValueType_throwsNullPointer() {
    // keyType and valueType are validated independently; a non-null keyType with a null
    // valueType must still reach and fail its own check
    try (var fixture = JCacheFixture.builder().build()) {
      assertThrows(NullPointerException.class, () ->
          fixture.cacheManager().getCache("test-cache", Integer.class, nullRef()));
    }
  }

  @Test
  void getCache_typed_listenerConfigurationMutatedIntoDuplicate_returnsCache() {
    // The cache retains the caller's listener configurations, so a typed lookup must not depend
    // on copying them, which rejects two that the caller has since mutated into equality
    CacheEntryCreatedListener<Integer, Integer> listener = events -> {};
    Factory<CacheEntryListener<Integer, Integer>> factory = () -> listener;
    var synchronous = new MutableCacheEntryListenerConfiguration<Integer, Integer>(factory,
        /* filterFactory= */ null, /* isOldValueRequired= */ false, /* isSynchronous= */ true);
    var asynchronous = new MutableCacheEntryListenerConfiguration<Integer, Integer>(factory,
        /* filterFactory= */ null, /* isOldValueRequired= */ false, /* isSynchronous= */ false);
    try (var fixture = JCacheFixture.builder().build();
         var cacheManager = fixture.cacheManager();
         var cache = cacheManager.createCache("typed",
            new MutableConfiguration<Integer, Integer>().setTypes(Integer.class, Integer.class))) {
      cache.registerCacheEntryListener(synchronous);
      cache.registerCacheEntryListener(asynchronous);
      synchronous.setSynchronous(false);

      assertThat(cacheManager.getCache("typed", Integer.class, Integer.class))
          .isSameInstanceAs(cache);
    }
  }

  @Test
  void enableManagement_absent() {
    try (var fixture = JCacheFixture.builder().build()) {
      fixture.cacheManager().enableManagement("absent", /* enabled= */ true);
      assertThat(fixture.cacheManager().getCache("absent")).isNull();
    }
  }

  @Test
  void enableStatistics_absent() {
    try (var fixture = JCacheFixture.builder().build()) {
      fixture.cacheManager().enableStatistics("absent", /* enabled= */ true);
      assertThat(fixture.cacheManager().getCache("absent")).isNull();
    }
  }

  @Test
  void reservedNames_areNotCaches() {
    // The reference.conf's "default" overlay template and "listeners" catalog are reserved
    // configuration sections, not cache definitions
    try (var fixture = JCacheFixture.builder().build();
         var cacheManager = fixture.cacheManager()) {
      assertThat(cacheManager.getCache("default")).isNull();
      assertThat(cacheManager.getCache("listeners")).isNull();
      assertThat(cacheManager.getCacheNames()).containsNoneOf("default", "listeners");

      // A real config-defined cache is still materialized on demand, and a reserved name is not
      // "configured externally" so it may be created programmatically.
      assertThat(cacheManager.getCache("test-cache")).isNotNull();
      assertThat(cacheManager.createCache("default", new MutableConfiguration<>())).isNotNull();
    }
  }

  @Test
  void unsetDefinition_isNotCache() {
    // An override's null unsets an inherited definition, so the name is not configured externally
    var defaultConfigSource = TypesafeConfigurator.configSource();
    var merged = ConfigFactory.parseString("caffeine.jcache.test-cache = null")
        .withFallback(ConfigFactory.load());
    TypesafeConfigurator.setConfigSource(() -> merged);
    try (var fixture = JCacheFixture.builder().build();
         var cacheManager = fixture.cacheManager()) {
      assertThat(cacheManager.getCache("test-cache")).isNull();
      assertThat(cacheManager.createCache("test-cache", new MutableConfiguration<>())).isNotNull();
    } finally {
      TypesafeConfigurator.setConfigSource(defaultConfigSource);
    }
  }

  @Test
  void getCache_readThroughWithoutLoader_fails() {
    // a definition that reads through without a loader fails the lookup rather than creating a
    // cache that silently does not read through
    var defaultConfigSource = TypesafeConfigurator.configSource();
    var merged = ConfigFactory.parseString("caffeine.jcache.no-loader.read-through.enabled = true")
        .withFallback(ConfigFactory.load());
    TypesafeConfigurator.setConfigSource(() -> merged);
    try (var fixture = JCacheFixture.builder().build();
         var cacheManager = fixture.cacheManager()) {
      assertThrows(IllegalArgumentException.class, () -> cacheManager.getCache("no-loader"));
      assertThat(cacheManager.getCacheNames()).doesNotContain("no-loader");
    } finally {
      TypesafeConfigurator.setConfigSource(defaultConfigSource);
    }
  }

  @Test
  void getCache_definitionRemovedAfterLookup() {
    // The configuration is read on demand, so a reload can remove a definition after the lookup
    // found it and before the cache is created from it
    var defaultConfigSource = TypesafeConfigurator.configSource();
    var defined = ConfigFactory.load();
    var unset = ConfigFactory.parseString("caffeine.jcache.test-cache = null")
        .withFallback(defined);
    try (var fixture = JCacheFixture.builder().build();
         var cacheManager = fixture.cacheManager()) {
      var reloaded = new AtomicBoolean();
      TypesafeConfigurator.setConfigSource(() -> reloaded.getAndSet(true) ? unset : defined);
      assertThat(cacheManager.getCache("test-cache")).isNull();
      assertThat(cacheManager.getCacheNames()).doesNotContain("test-cache");
    } finally {
      TypesafeConfigurator.setConfigSource(defaultConfigSource);
    }
  }

  @Test
  void maximumWeight_noWeigher() {
    try (var fixture = JCacheFixture.builder().build()) {
      var config = new CaffeineConfiguration<>().setMaximumWeight(OptionalLong.of(1_000));
      assertThrows(IllegalStateException.class, () ->
          fixture.cacheManager().createCache("absent", config));
    }
  }

  @Test
  void createCache_definedExternally_throws() {
    // "test-cache" is defined in application.conf, so it cannot be created programmatically
    try (var fixture = JCacheFixture.builder().build()) {
      assertThrows(CacheException.class, () ->
          fixture.cacheManager().createCache("test-cache", new MutableConfiguration<>()));
    }
  }

  @Test
  @SuppressFBWarnings("SIC_INNER_SHOULD_BE_STATIC_ANON")
  void createCache_minimalConfiguration() {
    // A plain non-CompleteConfiguration (types + storeByValue only) exercises the basic
    // resolveConfigurationFor branch; the TCK only ever passes a MutableConfiguration
    var config = new Configuration<Integer, Integer>() {
      private static final long serialVersionUID = 1L;
      @Override public Class<Integer> getKeyType() { return Integer.class; }
      @Override public Class<Integer> getValueType() { return Integer.class; }
      @Override public boolean isStoreByValue() { return true; }
    };
    try (var fixture = JCacheFixture.builder().build()) {
      assertThat(fixture.cacheManager().createCache("minimal", config)).isNotNull();
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  void createCache_configurationIsSnapshotted() {
    // resolveConfigurationFor copies the caller's MutableConfiguration; mutating the original
    // afterwards must not retroactively change the created cache's own configuration
    var listenerConfig = new MutableCacheEntryListenerConfiguration<Integer, Integer>(
        /* listenerFactory= */ Mockito::mock, /* filterFactory= */ null,
        /* isOldValueRequired= */ false, /* isSynchronous= */ true);
    var config = new MutableConfiguration<Integer, Integer>()
        .setTypes(Integer.class, Integer.class)
        .setReadThrough(false)
        .setStatisticsEnabled(false);
    try (var fixture = JCacheFixture.builder().build();
         var cache = fixture.cacheManager().createCache("snapshotted", config)) {
      config.setReadThrough(true);
      config.setStatisticsEnabled(true);
      config.addCacheEntryListenerConfiguration(listenerConfig);

      var resolved = cache.getConfiguration(CompleteConfiguration.class);
      assertThat(resolved.isReadThrough()).isFalse();
      assertThat(resolved.isStatisticsEnabled()).isFalse();
      assertThat(resolved.getCacheEntryListenerConfigurations()).isEmpty();
    }
  }

  @Test
  void isReadThrough() {
    try (var fixture = JCacheFixture.builder().build()) {
      var config1 = new MutableConfiguration<>().setReadThrough(false);
      assertThat(fixture.cacheManager().createCache(getClass() + "-1", config1))
          .isNotInstanceOf(LoadingCacheProxy.class);

      var config2 = new MutableConfiguration<>().setReadThrough(true);
      assertThrows(IllegalArgumentException.class,
          () -> fixture.cacheManager().createCache(getClass() + "-2", config2));
      assertThat(fixture.cacheManager().getCache(getClass() + "-2")).isNull();

      var config3 = new MutableConfiguration<>()
          .setCacheLoaderFactory(Mockito::mock)
          .setReadThrough(true);
      assertThat(fixture.cacheManager().createCache(getClass() + "-3", config3))
          .isInstanceOf(LoadingCacheProxy.class);
    }
  }

  @Test
  void invalidThroughConfiguration_hasNoCreationSideEffects() {
    var writerCreated = new AtomicBoolean();
    var executorCreated = new AtomicBoolean();
    var missingLoader = new CaffeineConfiguration<>()
        .setReadThrough(true)
        .setWriteThrough(true)
        .setExecutorFactory(() -> {
          executorCreated.set(true);
          return Runnable::run;
        })
        .setCacheWriterFactory(() -> {
          writerCreated.set(true);
          return Mockito.mock();
        });
    var loaderCreated = new AtomicBoolean();
    var missingWriter = new MutableConfiguration<>()
        .setReadThrough(true)
        .setWriteThrough(true)
        .setCacheLoaderFactory(() -> {
          loaderCreated.set(true);
          return Mockito.mock();
        });
    CompleteConfiguration<Integer, Integer> custom = Mockito.mock();
    Mockito.when(custom.getKeyType()).thenReturn(Integer.class);
    Mockito.when(custom.getValueType()).thenReturn(Integer.class);
    Mockito.when(custom.isStoreByValue()).thenReturn(true);
    Mockito.when(custom.isReadThrough()).thenReturn(true);
    Mockito.when(custom.getCacheEntryListenerConfigurations()).thenReturn(List.of());
    Mockito.when(custom.getExpiryPolicyFactory())
        .thenReturn(new MutableConfiguration<Integer, Integer>().getExpiryPolicyFactory());

    try (var fixture = JCacheFixture.builder().build();
         var cacheManager = fixture.cacheManager()) {
      assertThrows(IllegalArgumentException.class,
          () -> cacheManager.createCache("missing-loader", missingLoader));
      assertThrows(IllegalArgumentException.class,
          () -> cacheManager.createCache("missing-writer", missingWriter));
      assertThrows(IllegalArgumentException.class,
          () -> cacheManager.createCache("custom-missing-loader", custom));

      assertThat(writerCreated.get()).isFalse();
      assertThat(executorCreated.get()).isFalse();
      assertThat(loaderCreated.get()).isFalse();
      assertThat(cacheManager.getCache("missing-loader")).isNull();
      assertThat(cacheManager.getCache("missing-writer")).isNull();
      assertThat(cacheManager.getCacheNames()).doesNotContain("missing-loader");
      assertThat(cacheManager.getCacheNames()).doesNotContain("missing-writer");
      assertThat(cacheManager.getCacheNames()).doesNotContain("custom-missing-loader");

      assertThat(cacheManager.createCache("missing-loader", new MutableConfiguration<>()))
          .isNotNull();
      assertThat(cacheManager.createCache("missing-writer", new MutableConfiguration<>()))
          .isNotNull();
    }
  }

  @Test
  void throughConfiguration_nullFactoryProduct_failsFast() {
    // A factory that produces nothing cannot read or write through, so the cache is not created
    // rather than silently bypassing the loader or the system of record
    var nullLoader = new MutableConfiguration<Integer, Integer>()
        .setCacheLoaderFactory(() -> null)
        .setReadThrough(true);
    var nullWriter = new MutableConfiguration<Integer, Integer>()
        .setCacheWriterFactory(() -> null)
        .setWriteThrough(true);
    try (var fixture = JCacheFixture.builder().build();
         var cacheManager = fixture.cacheManager()) {
      assertThrows(NullPointerException.class,
          () -> cacheManager.createCache("null-loader", nullLoader));
      assertThrows(NullPointerException.class,
          () -> cacheManager.createCache("null-writer", nullWriter));
      assertThat(cacheManager.getCacheNames()).containsNoneOf("null-loader", "null-writer");
    }
  }

  @Test
  void getCache_unreadableConfiguration_throwsCacheException() {
    // A configuration file that cannot be read is reported as a configuration failure through the
    // cache API, as a malformed setting within a readable file is
    try (var fixture = JCacheFixture.builder().build()) {
      @SuppressWarnings("PMD.CloseResource")
      var cacheManager = fixture.cachingProvider().getCacheManager(
          URI.create("file:/absent.conf"), fixture.cachingProvider().getDefaultClassLoader());
      assertThrows(CacheException.class, () -> cacheManager.getCache("absent"));
      assertThrows(CacheException.class,
          () -> cacheManager.createCache("absent", new MutableConfiguration<>()));
    }
  }

  @Test
  @SuppressLint("THREAD_SAFETY_VIOLATION")
  void isClosed() throws IllegalAccessException, InterruptedException, ExecutionException {
    try (var fixture = JCacheFixture.builder().build()) {
      @SuppressWarnings("PMD.CloseResource")
      var manager = (CacheManagerImpl) fixture.cachingProvider().getCacheManager(
          URI.create(getClass().getName()), fixture.cachingProvider().getDefaultClassLoader());
      var task = new FutureTask<>(manager::close, /* result= */ null);
      var lock = FieldUtils.readField(manager, "lock", /* forceAccess= */ true);
      var thread = new Thread(task);
      synchronized (lock) {
        thread.start();
        var threadState = EnumSet.of(BLOCKED, WAITING);
        await().until(() -> threadState.contains(thread.getState()));
        manager.close();
        assertThat(manager.isClosed()).isTrue();
      }
      task.get();
      assertThat(manager.isClosed()).isTrue();
    }
  }

  @Test
  void classLoader_readThrough_notRetained() {
    try (var fixture = JCacheFixture.builder().build()) {
      var reference = abandonReadThroughCache(fixture.cachingProvider());
      GcFinalization.awaitClear(reference);
    }
  }

  /**
   * Creates a read-through cache under its own class loader and returns a weak reference to that
   * loader, retaining no strong reference of its own. The provider holds the manager in a
   * {@link java.util.WeakHashMap} keyed by the loader, so any strong path from the cache back to
   * the loader would pin the entry for the life of the provider.
   */
  private static WeakReference<ClassLoader> abandonReadThroughCache(CachingProvider provider) {
    var classLoader = new ClassLoader() {};
    @SuppressWarnings("PMD.CloseResource")
    var cacheManager = provider.getCacheManager(
        URI.create("retained-" + CacheManagerTest.class.getName()), classLoader);
    cacheManager.createCache("read-through", new MutableConfiguration<>()
        .setCacheLoaderFactory(Mockito::mock)
        .setReadThrough(true));
    return new WeakReference<>(classLoader);
  }

  @Test
  @SuppressLint("THREAD_SAFETY_VIOLATION")
  void close_classLoaderGced_doesNotClosePeerManager() {
    try (var fixture = JCacheFixture.builder().build()) {
      var customLoader = new ClassLoader() {};
      var sharedUri = URI.create("shared-" + getClass().getName());

      @SuppressWarnings("PMD.CloseResource")
      var managerA = (CacheManagerImpl) fixture.cachingProvider()
          .getCacheManager(sharedUri, customLoader);
      @SuppressWarnings("PMD.CloseResource")
      var managerB = (CacheManagerImpl) fixture.cachingProvider().getCacheManager(
          sharedUri, fixture.cachingProvider().getDefaultClassLoader());
      assertThat(managerA).isNotSameInstanceAs(managerB);

      // Simulate managerA's custom ClassLoader being GC'd while managerA is still
      // strongly reachable. Pre-fix, managerA.close() would forward null to the
      // provider, which falls back to the default loader and closes managerB.
      managerA.classLoaderReference.clear();
      managerA.close();

      assertThat(managerA.isClosed()).isTrue();
      assertThat(managerB.isClosed()).isFalse();
      managerB.close();
    }
  }

  @Test
  @SuppressWarnings("PMD.CloseResource")
  void close_throwingCacheClose_continuesAndMarksClosed() {
    try (var fixture = JCacheFixture.builder().build()) {
      var manager = (CacheManagerImpl) fixture.cachingProvider().getCacheManager(
          URI.create(getClass().getName() + "-throwing-close"),
          fixture.cachingProvider().getDefaultClassLoader());

      // Every cache throws, so whichever closes first, the other is closed after its failure
      var bombs = new ArrayList<CacheProxy<?, ?>>();
      for (var name : List.of("bomb1", "bomb2")) {
        CacheProxy<?, ?> bomb = Mockito.mock();
        Mockito.doThrow(new RuntimeException("boom")).when(bomb).close();
        Mockito.when(bomb.getName()).thenReturn(name);
        manager.caches.put(name, bomb);
        bombs.add(bomb);
      }

      manager.close();

      // Per spec p.26: "If a Cache#close() call throws an exception, the exception
      // will be ignored. After executing this method, the isClosed() method will
      // return true."
      assertThat(manager.isClosed()).isTrue();
      for (var bomb : bombs) {
        Mockito.verify(bomb).close();
      }
    }
  }

  @Test
  void close_clearsCachesAndIsIdempotent() {
    try (var fixture = JCacheFixture.builder().build()) {
      @SuppressWarnings("PMD.CloseResource")
      var manager = (CacheManagerImpl) fixture.cachingProvider().getCacheManager(
          URI.create(getClass().getName()), fixture.cachingProvider().getDefaultClassLoader());
      assertThat(manager.createCache("a", new MutableConfiguration<>())).isNotNull();
      assertThat(manager.createCache("b", new MutableConfiguration<>())).isNotNull();

      manager.close();
      assertThat(manager.isClosed()).isTrue();
      assertThat(manager.caches).isEmpty();
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  void createCache_completeConfiguration_withDefaultListeners() {
    var defaultConfigSource = TypesafeConfigurator.configSource();
    var overlay = ConfigFactory.parseString("caffeine.jcache.default.listeners = ["
        + "caffeine.jcache.listeners.test-listener,"
        + "caffeine.jcache.listeners.test-listener2]");
    var merged = overlay.withFallback(ConfigFactory.load());
    TypesafeConfigurator.setConfigSource(() -> merged);
    try (var fixture = JCacheFixture.builder().build();
         var cache = fixture.cacheManager().createCache(
             "complete-defaults", new MutableConfiguration<String, String>())) {
      assertThat(cache).isNotNull();
      var resolved = cache.getConfiguration(CompleteConfiguration.class);
      assertThat(resolved.getCacheEntryListenerConfigurations()).isEmpty();
    } finally {
      TypesafeConfigurator.setConfigSource(defaultConfigSource);
    }
  }

  @Test
  @SuppressLint("THREAD_SAFETY_VIOLATION")
  void close_blocksConcurrentCreateCache() throws Exception {
    try (var fixture = JCacheFixture.builder().build()) {
      @SuppressWarnings("PMD.CloseResource")
      var manager = (CacheManagerImpl) fixture.cachingProvider().getCacheManager(
          URI.create(getClass().getName()), fixture.cachingProvider().getDefaultClassLoader());
      var closeTask = new FutureTask<>(manager::close, /* result= */ null);
      var createTask = new FutureTask<Cache<Integer, Integer>>(() ->
          manager.createCache("racing", new MutableConfiguration<>()));
      var closeThread = new Thread(closeTask);
      var createThread = new Thread(createTask);

      var threadState = EnumSet.of(BLOCKED, WAITING);
      var lock = FieldUtils.readField(manager, "lock", /* forceAccess= */ true);
      synchronized (lock) {
        closeThread.start();
        await().until(() -> threadState.contains(closeThread.getState()));
        createThread.start();
        await().until(() -> threadState.contains(createThread.getState()));
      }

      closeTask.get();
      // createCache must serialize with close: either it lost the race and threw,
      // or it inserted a cache that close subsequently closed and removed
      try {
        createTask.get();
      } catch (ExecutionException expected) {
        assertThat(expected).hasCauseThat().isInstanceOf(IllegalStateException.class);
      }
      assertThat(manager.isClosed()).isTrue();
      assertThat(manager.caches).isEmpty();
    }
  }

  @Test
  @SuppressWarnings("try")
  void close_doesNotEvictSameNamedReplacement() {
    var configuration = new MutableConfiguration<>();
    try (var fixture = JCacheFixture.builder().build();
         var manager = (CacheManagerImpl) fixture.cachingProvider().getCacheManager(
            URI.create(getClass().getName()), fixture.cachingProvider().getDefaultClassLoader());
         var stale = (CacheProxy<?, ?>) manager.createCache("cache", configuration);
         var replacement = (CacheProxy<?, ?>) manager.createCache("spare", configuration)) {
      // A same-named replacement took over "cache" (the close/createCache race outcome); the stale
      // proxy closing itself must deregister by identity and leave the replacement intact.
      manager.caches.put("cache", replacement);
      stale.close();

      assertThat(stale.isClosed()).isTrue();
      assertThat(replacement.isClosed()).isFalse();
      assertThat(manager.caches).containsEntry("cache", replacement);
    }
  }

  @Test
  @SuppressLint("THREAD_SAFETY_VIOLATION")
  void enableManagement_concurrentClose_doesNotReregister() throws Exception {
    try (var fixture = JCacheFixture.builder().build();
         var cache = (CacheProxy<?, ?>) fixture.cacheManager()
             .createCache("jmx-race", new MutableConfiguration<>())) {
      var configuration = FieldUtils.readField(cache, "configuration", /* forceAccess= */ true);
      var task = new FutureTask<@Nullable Void>(() -> {
        cache.enableManagement(true);
        return null;
      });
      var blocked = EnumSet.of(BLOCKED, WAITING);
      var thread = new Thread(task);

      // Park enableManagement past its (now in-lock) close check, then close the cache underneath.
      synchronized (configuration) {
        thread.start();
        await().until(() -> blocked.contains(thread.getState()));
        FieldUtils.writeField(cache, "closed", true, /* forceAccess= */ true);
      }

      // The re-check inside the lock must observe the close and refuse to (re)register the MBean.
      var failure = assertThrows(ExecutionException.class, task::get);
      assertThat(failure).hasCauseThat().isInstanceOf(IllegalStateException.class);
    }
  }

  @Test
  @SuppressWarnings("try")
  void close_executor_shutdown() {
    try (var fixture = JCacheFixture.builder().build();
         var executor = new TrackingExecutorService();
         var cache = fixture.cacheManager().createCache("shutdownExecutor",
             new CaffeineConfiguration<>().setExecutorFactory(() -> executor))) {
      cache.close();
      assertThat(executor.shutdown.get()).isTrue();
      assertThat(executor.closed.get()).isFalse();
    }
  }

  @Test
  @SuppressWarnings("try")
  void close_executor_closeable() {
    try (var fixture = JCacheFixture.builder().build();
         var executor = new TrackingExecutor();
         var cache = fixture.cacheManager().createCache("closeExecutor",
             new CaffeineConfiguration<>().setExecutorFactory(() -> executor))) {
      cache.close();
      assertThat(executor.closed.get()).isTrue();
    }
  }

  @Test
  void destroyCache_racingCreate_keepsTheReplacementsMBean() throws Exception {
    // destroyCache does not hold the manager lock that createCache does, so a create for the same
    // name can complete between the registry removal and the close() that unregisters the MBeans.
    // The object name is only the manager URI and the cache name, carrying no instance identity,
    // so the stale proxy's close unregisters the replacement's beans.
    var config = new MutableConfiguration<Integer, Integer>()
        .setManagementEnabled(true).setStatisticsEnabled(true).setStoreByValue(false);
    try (var fixture = JCacheFixture.builder().build();
         var cacheManager = fixture.cacheManager();
         var cache = cacheManager.createCache("racy", config)) {
      // populated by reference so that the clear() between the removal and the close is wide
      // enough for the creator to get in, which is the window the manager lock closes
      for (int i = 0; i < 50_000; i++) {
        cache.put(i, i);
      }
      var objectName = new ObjectName(String.format(US,
          "javax.cache:Cache=racy,CacheManager=%s,type=CacheConfiguration",
          cacheManager.getCachingProvider().getClass().getName()));
      var server = ManagementFactory.getPlatformMBeanServer();
      assertThat(server.isRegistered(objectName)).isTrue();

      var replacement = new AtomicReference<@Nullable Cache<Integer, Integer>>();
      var creator = new Thread(() -> {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (cacheManager.getCacheNames().contains("racy")) {
          if (System.nanoTime() > deadline) {
            return;
          }
          Thread.onSpinWait();
        }
        replacement.set(cacheManager.createCache("racy", config));
      });
      creator.setDaemon(true);
      creator.start();
      cacheManager.destroyCache("racy");
      creator.join();
      assertThat(replacement.get()).isNotNull();

      assertWithMessage("destroyCache unregistered the replacement's management bean")
          .that(server.isRegistered(objectName)).isTrue();
    }
  }

  @Test
  @SuppressLint("THREAD_SAFETY_VIOLATION")
  void destroyCache_computationLooksUpCache_doesNotDeadlock() throws Exception {
    // destroyCache waits for an entry's computation, whose loader, writer or processor may look up
    // another cache by name. The provider is closed only if nothing deadlocked, as it would hang.
    // The lookup starts once destroyCache holds the manager's monitor, which it keeps while waiting
    // on the entry or parked behind the cache's eviction lock
    @SuppressWarnings("PMD.CloseResource")
    var provider = new CaffeineCachingProvider();
    @SuppressWarnings("PMD.CloseResource")
    var manager = provider.getCacheManager(
        URI.create(getClass().getName()), provider.getDefaultClassLoader());
    manager.createCache("other", new MutableConfiguration<Integer, Integer>());
    @SuppressWarnings("PMD.CloseResource")
    Cache<Integer, Integer> cache = manager.createCache("destroyed", new MutableConfiguration<>());
    cache.put(1, 1);

    var lock = FieldUtils.readField(manager, "lock", /* forceAccess= */ true);
    var destroyer = new Thread(() -> manager.destroyCache("destroyed"));
    var invoke = new FutureTask<>(() -> cache.invoke(1, (entry, arguments) -> {
      destroyer.start();
      await().until(() -> holdsMonitor(destroyer, lock));
      return manager.getCache("other") != null;
    }));
    var invoker = new Thread(invoke);
    destroyer.setDaemon(true);
    invoker.setDaemon(true);
    invoker.start();

    invoker.join(TimeUnit.SECONDS.toMillis(10));
    destroyer.join(TimeUnit.SECONDS.toMillis(10));
    assertWithMessage("deadlocked").that(invoker.isAlive() || destroyer.isAlive()).isFalse();
    assertThat(invoke.get()).isTrue();
    assertThat(manager.getCacheNames()).containsExactly("other");
    provider.close();
  }

  @Test
  @SuppressLint("THREAD_SAFETY_VIOLATION")
  void close_computationLooksUpCache_doesNotDeadlock() throws Exception {
    // close waits for an entry's computation, whose loader, writer or processor may look up
    // another cache by name. The provider is closed only if nothing deadlocked, as it would hang.
    // The lookup starts once close holds the manager's monitor, which it keeps while waiting on the
    // entry or parked behind the cache's eviction lock
    @SuppressWarnings("PMD.CloseResource")
    var provider = new CaffeineCachingProvider();
    @SuppressWarnings("PMD.CloseResource")
    var manager = provider.getCacheManager(
        URI.create(getClass().getName()), provider.getDefaultClassLoader());
    @SuppressWarnings("PMD.CloseResource")
    Cache<Integer, Integer> cache = manager.createCache("closed", new MutableConfiguration<>());
    cache.put(1, 1);

    var lock = FieldUtils.readField(manager, "lock", /* forceAccess= */ true);
    var closer = new Thread(manager::close);
    var invoke = new FutureTask<>(() -> cache.invoke(1, (entry, arguments) -> {
      closer.start();
      await().until(() -> holdsMonitor(closer, lock));
      return manager.getCache("absent") == null;
    }));
    var invoker = new Thread(invoke);
    closer.setDaemon(true);
    invoker.setDaemon(true);
    invoker.start();

    invoker.join(TimeUnit.SECONDS.toMillis(10));
    closer.join(TimeUnit.SECONDS.toMillis(10));
    assertWithMessage("deadlocked").that(invoker.isAlive() || closer.isAlive()).isFalse();
    assertThat(invoke.get()).isTrue();
    assertThat(manager.isClosed()).isTrue();
    provider.close();
  }

  /** Returns whether the thread holds the object's monitor. */
  @SuppressWarnings("deprecation")
  private static boolean holdsMonitor(Thread thread, Object monitor) {
    var info = ManagementFactory.getThreadMXBean().getThreadInfo(new long[] {thread.getId()},
        /* lockedMonitors= */ true, /* lockedSynchronizers= */ false)[0];
    if (info == null) {
      return false;
    }
    for (var locked : info.getLockedMonitors()) {
      if (locked.getIdentityHashCode() == System.identityHashCode(monitor)) {
        return true;
      }
    }
    return false;
  }

  private static void checkConfigurationJmx(Cache<?, ?> cache) throws OperationsException {
    @SuppressWarnings("unchecked")
    CompleteConfiguration<?, ?> configuration = cache.getConfiguration(CompleteConfiguration.class);
    assertThat(configuration.isManagementEnabled()).isTrue();
    assertThat(configuration.isStatisticsEnabled()).isTrue();

    // The flags are read from the settings, so only the registered beans show that they took
    for (var type : List.of("CacheConfiguration", "CacheStatistics")) {
      ManagementFactory.getPlatformMBeanServer().getObjectInstance(new ObjectName(
          String.format(US, "javax.cache:Cache=%s,CacheManager=%s,type=%s", cache.getName(),
              cache.getCacheManager().getCachingProvider().getClass().getName(), type)));
    }
  }

  private static final class TrackingExecutor implements Executor, AutoCloseable {
    final AtomicBoolean closed = new AtomicBoolean();

    @Override public void execute(Runnable command) {
      command.run();
    }
    @Override public void close() {
      closed.set(true);
    }
  }

  @SuppressFBWarnings("RI_REDUNDANT_INTERFACES")
  @SuppressWarnings({"PMD.UnnecessaryInterfaceDeclaration", "unused"})
  private static final class TrackingExecutorService
      extends AbstractExecutorService implements AutoCloseable {
    final AtomicBoolean shutdown = new AtomicBoolean();
    final AtomicBoolean closed = new AtomicBoolean();

    @Override public void execute(Runnable command) {
      command.run();
    }
    @Override public void shutdown() {
      shutdown.set(true);
    }
    @Override public List<Runnable> shutdownNow() {
      shutdown.set(true);
      return List.of();
    }
    @Override public boolean isShutdown() {
      return shutdown.get();
    }
    @Override public boolean isTerminated() {
      return shutdown.get();
    }
    @Override public boolean awaitTermination(long timeout, TimeUnit unit) {
      return true;
    }
    @Override public void close() {
      closed.set(true);
    }
  }
}
