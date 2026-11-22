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
package com.github.benmanes.caffeine.jcache;

import static java.util.Objects.requireNonNull;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.lang.ref.WeakReference;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;

import javax.cache.Cache;
import javax.cache.CacheException;
import javax.cache.CacheManager;
import javax.cache.configuration.CompleteConfiguration;
import javax.cache.configuration.Configuration;
import javax.cache.spi.CachingProvider;

import org.jspecify.annotations.Nullable;

/**
 * An implementation of JSR-107 {@link CacheManager} that manages Caffeine-based caches.
 *
 * @author ben.manes@gmail.com (Ben Manes)
 */
@SuppressWarnings("PMD.CloseResource")
public final class CacheManagerImpl implements CacheManager {
  private static final Logger logger = System.getLogger(CacheManagerImpl.class.getName());

  private final Object lock;

  final WeakReference<ClassLoader> classLoaderReference;
  final Map<String, CacheProxy<?, ?>> caches;
  final CachingProvider cacheProvider;
  final Properties properties;
  final URI uri;

  final boolean runsAsAnOsgiBundle;

  volatile boolean closed;

  public CacheManagerImpl(CachingProvider cacheProvider, boolean runsAsAnOsgiBundle,
      URI uri, ClassLoader classLoader, Properties properties) {
    this.classLoaderReference = new WeakReference<>(requireNonNull(classLoader));
    this.cacheProvider = requireNonNull(cacheProvider);
    this.runsAsAnOsgiBundle = runsAsAnOsgiBundle;
    this.properties = requireNonNull(properties);
    this.caches = new ConcurrentHashMap<>();
    this.uri = requireNonNull(uri);
    this.lock = new Object();
  }

  @Override
  public CachingProvider getCachingProvider() {
    return cacheProvider;
  }

  @Override
  public URI getURI() {
    return uri;
  }

  @Override
  public @Nullable ClassLoader getClassLoader() {
    return classLoaderReference.get();
  }

  @Override
  public Properties getProperties() {
    return properties;
  }

  @Override
  public <K, V, C extends Configuration<K, V>> Cache<K, V> createCache(
      String cacheName, C configuration) {
    requireNonNull(configuration);
    var classLoader = Thread.currentThread().getContextClassLoader();
    try {
      if (runsAsAnOsgiBundle) {
        // override the context class loader with the CachingManager's classloader
        Thread.currentThread().setContextClassLoader(getClassLoader());
      }

      synchronized (lock) {
        requireNotClosed();
        CacheProxy<?, ?> cache = requireNonNull(caches.compute(cacheName, (name, existing) -> {
          if (existing != null) {
            throw new CacheException("Cache " + cacheName + " already exists");
          } else if (CacheFactory.isDefinedExternally(this, cacheName)) {
            throw new CacheException("Cache " + cacheName + " is configured externally");
          }
          return CacheFactory.createCache(this, cacheName, configuration);
        }));

        @SuppressWarnings("unchecked")
        var config = cache.getConfiguration(CompleteConfiguration.class);
        enableManagement(cache.getName(), config.isManagementEnabled());
        enableStatistics(cache.getName(), config.isStatisticsEnabled());

        @SuppressWarnings("unchecked")
        var castedCache = (Cache<K, V>) cache;
        return castedCache;
      }
    } finally {
      Thread.currentThread().setContextClassLoader(classLoader);
    }
  }

  @Override
  public <K, V> @Nullable Cache<K, V> getCache(
      String cacheName, Class<K> keyType, Class<V> valueType) {
    requireNonNull(keyType);
    requireNonNull(valueType);
    var classLoader = Thread.currentThread().getContextClassLoader();
    try {
      if (runsAsAnOsgiBundle) {
        // override the context class loader with the CachingManager's classloader
        Thread.currentThread().setContextClassLoader(getClassLoader());
      }
      CacheProxy<K, V> cache = getCache(cacheName);
      if (cache == null) {
        return null;
      }

      if (keyType != cache.keyType()) {
        throw new ClassCastException("Incompatible cache key types specified, expected "
            + cache.keyType() + " but " + keyType + " was specified");
      } else if (valueType != cache.valueType()) {
        throw new ClassCastException("Incompatible cache value types specified, expected "
            + cache.valueType() + " but " + valueType + " was specified");
      }
      return cache;
    } finally {
      Thread.currentThread().setContextClassLoader(classLoader);
    }
  }

  @Override
  public <K, V> @Nullable CacheProxy<K, V> getCache(String cacheName) {
    requireNonNull(cacheName);
    var classLoader = Thread.currentThread().getContextClassLoader();
    try {
      if (runsAsAnOsgiBundle) {
        // override the context class loader with the CachingManager's classloader
        Thread.currentThread().setContextClassLoader(getClassLoader());
      }

      requireNotClosed();
      CacheProxy<?, ?> registered = caches.get(cacheName);
      if ((registered != null) || !CacheFactory.isDefinedExternally(this, cacheName)) {
        @SuppressWarnings("unchecked")
        var castedCache = (CacheProxy<K, V>) registered;
        return castedCache;
      }

      synchronized (lock) {
        requireNotClosed();
        CacheProxy<?, ?> cache = caches.computeIfAbsent(cacheName, name -> {
          CacheProxy<?, ?> created = CacheFactory.tryToCreateFromExternalSettings(this, name);
          if (created != null) {
            @SuppressWarnings("unchecked")
            var config = created.getConfiguration(CompleteConfiguration.class);
            created.enableManagement(config.isManagementEnabled());
            created.enableStatistics(config.isStatisticsEnabled());
          }
          return created;
        });

        @SuppressWarnings("unchecked")
        var castedCache = (CacheProxy<K, V>) cache;
        return castedCache;
      }
    } finally {
      Thread.currentThread().setContextClassLoader(classLoader);
    }
  }

  @Override
  public Collection<String> getCacheNames() {
    requireNotClosed();
    return Collections.unmodifiableCollection(new ArrayList<>(caches.keySet()));
  }

  @Override
  public void destroyCache(String cacheName) {
    synchronized (lock) {
      requireNotClosed();

      var cache = caches.get(cacheName);
      if (cache != null) {
        cache.clear();
        cache.close();
      }
    }
  }

  /** Removes the cache from the registry if it is still the registered instance. */
  void destroyCache(String cacheName, CacheProxy<?, ?> cache) {
    requireNotClosed();
    caches.remove(cacheName, cache);
  }

  @Override
  public void enableManagement(String cacheName, boolean enabled) {
    requireNotClosed();

    CacheProxy<?, ?> cache = caches.get(cacheName);
    if (cache == null) {
      return;
    }
    cache.enableManagement(enabled);
  }

  @Override
  public void enableStatistics(String cacheName, boolean enabled) {
    requireNotClosed();

    CacheProxy<?, ?> cache = caches.get(cacheName);
    if (cache == null) {
      return;
    }
    cache.enableStatistics(enabled);
  }

  @Override
  public void close() {
    if (isClosed()) {
      return;
    }
    synchronized (lock) {
      if (isClosed()) {
        return;
      }
      for (Cache<?, ?> cache : caches.values()) {
        try {
          cache.close();
        } catch (RuntimeException e) {
          logger.log(Level.WARNING, "Exception thrown when closing cache " + cache.getName(), e);
        }
      }
      closed = true;
    }
    ClassLoader classLoader = classLoaderReference.get();
    if (classLoader != null) {
      cacheProvider.close(uri, classLoader);
    }
  }

  @Override
  public boolean isClosed() {
    return closed;
  }

  @Override
  public <T> T unwrap(Class<T> clazz) {
    if (clazz.isInstance(this)) {
      return clazz.cast(this);
    }
    throw new IllegalArgumentException("Unwrapping to " + clazz
        + " is not supported by this implementation");
  }

  /** Checks that the cache manager is not closed. */
  private void requireNotClosed() {
    if (isClosed()) {
      throw new IllegalStateException();
    }
  }
}
