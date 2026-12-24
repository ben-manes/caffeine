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
package com.github.benmanes.caffeine.cache;

import static com.github.benmanes.caffeine.cache.BoundedLocalCache.MAXIMUM_EXPIRY;
import static java.util.Objects.requireNonNull;

import java.io.Serializable;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;

import org.jspecify.annotations.Nullable;

/**
 * Static utility methods and classes pertaining to asynchronous operations.
 *
 * @author ben.manes@gmail.com (Ben Manes)
 */
@SuppressWarnings("serial")
final class Async {
  static final long ASYNC_EXPIRY = (Long.MAX_VALUE >> 1) + (Long.MAX_VALUE >> 2); // 220 years
  static final Logger logger = System.getLogger(Async.class.getName());

  private Async() {}

  /** Returns if the future has successfully completed with a non-null value. */
  static boolean isReady(@Nullable CompletableFuture<?> future) {
    return getIfReady(future) != null;
  }

  /** Returns the current value or null if either not done or failed. */
  static <V extends @Nullable Object> @Nullable V getIfReady(
      @Nullable CompletableFuture<V> future) {
    if ((future == null) || !future.isDone() || future.isCompletedExceptionally()) {
      return null;
    }
    try {
      return future.join();
    } catch (CancellationException | CompletionException e) {
      // not ready if the future's completion state was obtruded
      return null;
    }
  }

  /** Returns the value when completed successfully or null if failed. */
  static <V extends @Nullable Object> @Nullable V getWhenSuccessful(
      @Nullable CompletableFuture<V> future) {
    try {
      return (future == null) ? null : future.join();
    } catch (CancellationException | CompletionException e) {
      return null;
    }
  }

  /**
   * A removal listener that forwards the value stored in a {@link CompletableFuture} if successful
   * to the user-supplied removal listener. This must be called within the task submitted by
   * {@link LocalCache#notifyRemoval}, which logs a failure, as the value is forwarded in place if
   * the future is done.
   */
  static final class AsyncRemovalListener<K, V>
      implements RemovalListener<K, CompletableFuture<@Nullable V>>, Serializable {
    private static final long serialVersionUID = 1L;

    final RemovalListener<K, V> delegate;
    final Executor executor;

    AsyncRemovalListener(RemovalListener<K, V> delegate, Executor executor) {
      this.delegate = requireNonNull(delegate);
      this.executor = requireNonNull(executor);
    }

    @Override
    @SuppressWarnings({"FutureReturnValueIgnored", "PMD.AvoidInstanceofChecksInCatchClause"})
    public void onRemoval(@Nullable K key,
        @Nullable CompletableFuture<@Nullable V> future, RemovalCause cause) {
      if (future == null) {
        return;
      } else if (future.isDone()) {
        V value = getIfReady(future);
        if (value != null) {
          delegate.onRemoval(key, value, cause);
        }
      } else {
        future.thenAccept(value -> {
          if (value != null) {
            Runnable task = () -> {
              try {
                delegate.onRemoval(key, value, cause);
              } catch (Throwable t) {
                if (t instanceof InterruptedException) {
                  Thread.currentThread().interrupt();
                }
                logger.log(Level.WARNING, "Exception thrown by removal listener", t);
              }
            };
            try {
              executor.execute(task);
            } catch (Throwable t) {
              logger.log(Level.ERROR, "Exception thrown when submitting removal listener", t);
              task.run();
            }
          }
        });
      }
    }

    Object writeReplace() {
      return delegate;
    }
  }

  /**
   * An eviction listener that forwards the value stored in a {@link CompletableFuture} to the
   * user-supplied eviction listener.
   */
  static final class AsyncEvictionListener<K, V>
      implements RemovalListener<K, CompletableFuture<V>>, Serializable {
    private static final long serialVersionUID = 1L;

    final RemovalListener<K, V> delegate;

    AsyncEvictionListener(RemovalListener<K, V> delegate) {
      this.delegate = requireNonNull(delegate);
    }

    @Override
    public void onRemoval(@Nullable K key,
        @Nullable CompletableFuture<V> future, RemovalCause cause) {
      // Must have been completed and be non-null to be eligible for eviction
      V value = Async.getIfReady(future);
      if (value != null) {
        delegate.onRemoval(key, value, cause);
      }
    }

    Object writeReplace() {
      return delegate;
    }
  }

  /**
   * A weigher for asynchronous computations. When the value is being loaded this weigher returns
   * {@code 0} to indicate that the entry should not be evicted due to a size constraint. If the
   * value is computed successfully then the entry must be reinserted so that the weight is updated
   * and the expiration timeouts reflect the value once present. This can be done safely using
   * {@link java.util.Map#replace(Object, Object, Object)}.
   */
  static final class AsyncWeigher<K, V> implements Weigher<K, CompletableFuture<V>>, Serializable {
    private static final long serialVersionUID = 1L;

    final Weigher<K, V> delegate;

    AsyncWeigher(Weigher<K, V> delegate) {
      this.delegate = requireNonNull(delegate);
    }

    @Override
    public int weigh(K key, CompletableFuture<V> future) {
      V value = getIfReady(future);
      return (value == null) ? 0 : delegate.weigh(key, value);
    }

    Object writeReplace() {
      return delegate;
    }
  }

  /**
   * An expiry for asynchronous computations. When the value is being loaded this expiry returns
   * {@code ASYNC_EXPIRY} to indicate that the entry should not be evicted due to an expiry
   * constraint. If the value is computed successfully then the entry must be reinserted so that the
   * expiration is updated and the expiration timeouts reflect the value once present. The
   * duration's maximum range is reserved to coordinate with the asynchronous life cycle.
   */
  static final class AsyncExpiry<K, V> implements Expiry<K, CompletableFuture<V>>, Serializable {
    private static final long serialVersionUID = 1L;

    final Expiry<? super K, ? super V> delegate;

    AsyncExpiry(Expiry<? super K, ? super V> delegate) {
      this.delegate = requireNonNull(delegate);
    }

    @Override
    public long expireAfterCreate(K key, CompletableFuture<V> future, long currentTime) {
      V value = getIfReady(future);
      if (value != null) {
        long duration = delegate.expireAfterCreate(key, value, currentTime);
        return Math.min(duration, MAXIMUM_EXPIRY);
      }
      return ASYNC_EXPIRY;
    }

    @Override
    public long expireAfterUpdate(K key, CompletableFuture<V> future,
        long currentTime, long currentDuration) {
      V value = getIfReady(future);
      if (value != null) {
        long duration = (currentDuration > MAXIMUM_EXPIRY)
            ? delegate.expireAfterCreate(key, value, currentTime)
            : delegate.expireAfterUpdate(key, value, currentTime, currentDuration);
        return Math.min(duration, MAXIMUM_EXPIRY);
      }
      return ASYNC_EXPIRY;
    }

    @Override
    public long expireAfterRead(K key, CompletableFuture<V> future,
        long currentTime, long currentDuration) {
      V value = getIfReady(future);
      if (value != null) {
        long duration = delegate.expireAfterRead(key, value, currentTime, currentDuration);
        return Math.min(duration, MAXIMUM_EXPIRY);
      }
      return ASYNC_EXPIRY;
    }

    Object writeReplace() {
      return delegate;
    }
  }
}
