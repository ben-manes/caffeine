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

import static java.util.Objects.requireNonNull;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executor;
import java.util.function.Function;

import javax.cache.Cache;
import javax.cache.configuration.CacheEntryListenerConfiguration;
import javax.cache.configuration.MutableCacheEntryListenerConfiguration;
import javax.cache.event.CacheEntryEventFilter;
import javax.cache.event.CacheEntryListener;
import javax.cache.event.CacheEntryListenerException;
import javax.cache.event.EventType;

import org.jspecify.annotations.Nullable;

import com.google.errorprone.annotations.Var;

/**
 * A dispatcher that publishes cache events to listeners for asynchronous execution.
 * <p>
 * A {@link CacheEntryListener} is required to receive events in the order of the actions being
 * performed on the associated key. This implementation supports this by using a dispatch queue for
 * each listener and key pair, and provides the following characteristics:
 * <ul>
 *   <li>A listener may be executed in parallel for events with different keys
 *   <li>A listener is executed sequentially for events with the same key. This creates a dependency
 *       relationship between events and waiting dependents do not consume threads.
 *   <li>A listener receives a single event per invocation; batch processing is not supported
 *   <li>Multiple listeners may be executed in parallel for the same event
 *   <li>Listeners process events at their own rate and do not explicitly block each other
 *   <li>Listeners share a pool of threads for event processing. A slow listener may limit the
 *       throughput if all threads are busy handling distinct events, causing the execution of other
 *       listeners to be delayed until the executor is able to process the work.
 * </ul>
 * <p>
 * Some listeners may be configured as <code>synchronous</code>, meaning that the publishing thread
 * should wait until the listener has processed the event. The calling thread should publish within
 * an atomic block that mutates the entry, and complete the operation by calling
 * {@link #awaitSynchronous()} or {@link #ignoreSynchronous()}.
 *
 * @author ben.manes@gmail.com (Ben Manes)
 */
public final class EventDispatcher<K, V> {
  static final Logger logger = System.getLogger(EventDispatcher.class.getName());
  static final int MAX_RETAINED_PENDING = 64;

  final ConcurrentMap<
      Registration<K, V>,
      ConcurrentMap<K, CompletableFuture<@Nullable CacheEntryListenerException>>> dispatchQueues;
  final ThreadLocal<List<CompletableFuture<@Nullable CacheEntryListenerException>>> pending;
  final ThreadLocal<@Nullable CompletableFuture<@Nullable Void>> gate;
  final ThreadLocal<Boolean> inCallback;
  final Executor executor;

  public EventDispatcher(Executor executor) {
    this.inCallback = ThreadLocal.withInitial(() -> Boolean.FALSE);
    this.pending = ThreadLocal.withInitial(ArrayList::new);
    this.dispatchQueues = new ConcurrentHashMap<>();
    this.executor = requireNonNull(executor);
    this.gate = new ThreadLocal<>();
  }

  /**
   * Marks the start of a computation, during which the cache's callbacks run and the events they
   * publish are staged rather than dispatched, except those published quietly.
   */
  public void beginComputation() {
    inCallback.set(true);
  }

  /** Releases the events staged by the computation, which has committed, and marks its end. */
  @SuppressWarnings("ThreadLocalSetWithNull")
  public void endComputation() {
    var barrier = gate.get();
    try {
      if (barrier != null) {
        gate.set(null);
        barrier.complete(null);
      }
    } finally {
      inCallback.set(false);
    }
  }

  /** Returns whether a callback of this cache is running on the current thread. */
  public boolean inCallback() {
    return inCallback.get();
  }

  /**
   * Returns what a published event waits on, chaining this thread's gate with the key's previous
   * event so that the per-key dispatch order is retained.
   */
  private @Nullable CompletableFuture<?> gated(@Nullable CompletableFuture<?> queue) {
    if (!inCallback()) {
      return queue;
    }
    @Var var barrier = gate.get();
    if (barrier == null) {
      barrier = new CompletableFuture<>();
      gate.set(barrier);
    }
    return (queue == null) ? barrier : CompletableFuture.allOf(barrier, queue);
  }

  /** Returns the cache entry listener registrations. */
  public Set<Registration<K, V>> registrations() {
    return Collections.unmodifiableSet(dispatchQueues.keySet());
  }

  /**
   * Registers a cache entry listener based on the supplied configuration.
   *
   * @param configuration the listener's configuration.
   */
  @SuppressWarnings("PMD.CloseResource")
  public void register(CacheEntryListenerConfiguration<K, V> configuration) {
    var listenerFactory = configuration.getCacheEntryListenerFactory();
    if (listenerFactory == null) {
      return;
    }
    var listener = new EventTypeAwareListener<K, V>(listenerFactory.create());

    CacheEntryEventFilter<K, V> filter;
    try {
      var factory = configuration.getCacheEntryEventFilterFactory();
      filter = (factory == null)
          ? event -> true
          : new GuardedCacheEntryEventFilter<>(factory.create());
    } catch (Throwable t) {
      closeQuietly(listener, t);
      throw t;
    }

    var registration = new Registration<>(configuration, filter, listener);
    if (dispatchQueues.putIfAbsent(registration, new ConcurrentHashMap<>()) != null) {
      closeQuietly(listener, /* outer= */ null);
    }
  }

  /**
   * Deregisters a cache entry listener based on the supplied configuration.
   *
   * @param configuration the listener's configuration.
   */
  public void deregister(CacheEntryListenerConfiguration<K, V> configuration) {
    requireNonNull(configuration);
    var key = new MutableCacheEntryListenerConfiguration<>(configuration);
    dispatchQueues.keySet().removeIf(registration -> key.equals(registration.getConfiguration()));
  }

  /**
   * Publishes a creation event for the entry to the interested listeners.
   *
   * @param cache the cache where the entry was created
   * @param key the entry's key
   * @param value the entry's value
   */
  public void publishCreated(Cache<K, V> cache, K key, V value) {
    publish(cache, EventType.CREATED, key, /* hasOldValue= */ false,
        /* oldValue= */ null, /* newValue= */ value, /* quiet= */ false);
  }

  /**
   * Publishes an update event for the entry to the interested listeners.
   *
   * @param cache the cache where the entry was updated
   * @param key the entry's key
   * @param oldValue the entry's old value
   * @param newValue the entry's new value
   */
  public void publishUpdated(Cache<K, V> cache, K key, V oldValue, V newValue) {
    publish(cache, EventType.UPDATED, key, /* hasOldValue= */ true,
        oldValue, newValue, /* quiet= */ false);
  }

  /**
   * Publishes an update event for the entry to the interested listeners. This method does not
   * register the synchronous listener's future with {@link #awaitSynchronous()}.
   *
   * @param cache the cache where the entry was updated
   * @param key the entry's key
   * @param oldValue the entry's old value
   * @param newValue the entry's new value
   */
  public void publishUpdatedQuietly(Cache<K, V> cache, K key, V oldValue, V newValue) {
    publish(cache, EventType.UPDATED, key, /* hasOldValue= */ true,
        oldValue, newValue, /* quiet= */ true);
  }

  /**
   * Publishes a removal event for the entry to the interested listeners.
   *
   * @param cache the cache where the entry was removed
   * @param key the entry's key
   * @param value the entry's value
   */
  public void publishRemoved(Cache<K, V> cache, K key, V value) {
    publish(cache, EventType.REMOVED, key, /* hasOldValue= */ true,
        /* oldValue= */ value, /* newValue= */ value, /* quiet= */ false);
  }

  /**
   * Publishes a removal event for the entry to the interested listeners. This method does not
   * register the synchronous listener's future with {@link #awaitSynchronous()}.
   *
   * @param cache the cache where the entry was removed
   * @param key the entry's key
   * @param value the entry's value
   */
  public void publishRemovedQuietly(Cache<K, V> cache, K key, V value) {
    publish(cache, EventType.REMOVED, key, /* hasOldValue= */ true,
        /* oldValue= */ value, /* newValue= */ value, /* quiet= */ true);
  }

  /**
   * Publishes an expiration event for the entry to the interested listeners.
   *
   * @param cache the cache where the entry expired
   * @param key the entry's key
   * @param value the entry's value
   */
  public void publishExpired(Cache<K, V> cache, K key, V value) {
    publish(cache, EventType.EXPIRED, key, /* hasOldValue= */ true,
        /* oldValue= */ value, /* newValue= */ value, /* quiet= */ false);
  }

  /**
   * Publishes an expiration event for the entry to the interested listeners. This method does not
   * register the synchronous listener's future with {@link #awaitSynchronous()}.
   *
   * @param cache the cache where the entry expired
   * @param key the entry's key
   * @param value the entry's value
   */
  public void publishExpiredQuietly(Cache<K, V> cache, K key, V value) {
    publish(cache, EventType.EXPIRED, key, /* hasOldValue= */ true,
        /* oldValue= */ value, /* newValue= */ value, /* quiet= */ true);
  }

  /**
   * Blocks until all of the synchronous listeners have finished processing the events this thread
   * published.
   */
  @SuppressWarnings("PMD.PreserveStackTrace")
  public void awaitSynchronous() {
    if (pending.get().isEmpty()) {
      return;
    }
    try {
      var error = chainSynchronous().join();
      if (error != null) {
        throw error;
      }
    } catch (CompletionException e) {
      if (e.getCause() instanceof CacheEntryListenerException) {
        throw (CacheEntryListenerException) e.getCause();
      } else if (e.getCause() instanceof Error) {
        throw (Error) e.getCause();
      }
      throw new CacheEntryListenerException(e);
    }
  }

  /**
   * Ignores and clears the queued futures to the synchronous listeners that are processing events
   * this thread published.
   */
  public void ignoreSynchronous() {
    clearPending(pending.get());
  }

  /**
   * Returns a future that completes once this thread's synchronous listeners have finished
   * processing the events it published.
   */
  @SuppressWarnings("UnnamedVariable")
  public CompletableFuture<@Nullable CacheEntryListenerException> chainSynchronous() {
    var synchronous = pending.get();
    if (synchronous.isEmpty()) {
      return CompletableFuture.completedFuture(null);
    }
    @SuppressWarnings("unchecked")
    CompletableFuture<@Nullable CacheEntryListenerException>[] futures =
        synchronous.toArray(CompletableFuture[]::new);
    CompletableFuture<@Nullable CacheEntryListenerException> future =
        CompletableFuture.allOf(futures)
            .thenApply(new Function<@Nullable Void, @Nullable CacheEntryListenerException>() {
              @Override @SuppressWarnings("UnnamedVariable")
              public @Nullable CacheEntryListenerException apply(@Nullable Void unused) {
                return Arrays.stream(futures)
                    .map(CompletableFuture::join)
                    .filter(Objects::nonNull)
                    .reduce((e1, e2) -> {
                      if (e1 != e2) {
                        e1.addSuppressed(e2);
                      }
                      return e1;
                    }).orElse(null);
              }
            });
    clearPending(synchronous);
    return future;
  }

  /** Broadcasts the event to the interested listener's dispatch queues. */
  @SuppressWarnings({"FutureReturnValueIgnored", "NullAway"})
  private void publish(Cache<K, V> cache, EventType eventType, K key,
      boolean hasOldValue, @Nullable V oldValue, @Nullable V newValue, boolean quiet) {
    if (dispatchQueues.isEmpty()) {
      return;
    }

    @Var JCacheEntryEvent<K, V> event = null;
    for (var entry : dispatchQueues.entrySet()) {
      var registration = entry.getKey();
      if (!registration.getCacheEntryListener().isCompatible(eventType)) {
        continue;
      }
      if (event == null) {
        event = new JCacheEntryEvent<>(cache, eventType, key, hasOldValue, oldValue, newValue);
      }
      if (!registration.getCacheEntryFilter().evaluate(event)) {
        continue;
      }

      JCacheEntryEvent<K, V> e = event;
      var dispatchQueue = entry.getValue();
      @SuppressWarnings("PMD.CloseResource")
      var listener = registration.getCacheEntryListener();
      var future = dispatchQueue.compute(key, (k, queue) -> {
        var predecessor = quiet ? queue : gated(queue);
        var ready = (predecessor == null) ? CompletableFuture.completedFuture(null) : predecessor;
        return ready.handleAsync((result, error) -> listener.dispatch(e), executor);
      });
      future.whenComplete((result, error) -> {
        // optimistic check to avoid locking if not a match
        if (dispatchQueue.get(key) == future) {
          dispatchQueue.remove(key, future);
        }
      });
      if (registration.isSynchronous() && !quiet) {
        pending.get().add(future);
      }
    }
  }

  /** Discards this thread's pending futures. */
  private void clearPending(List<?> synchronous) {
    if (synchronous.size() > MAX_RETAINED_PENDING) {
      pending.remove();
    } else {
      synchronous.clear();
    }
  }

  /**
   * Closes a listener that no registration dispatches to, retaining a close failure as suppressed
   * by the outermost error.
   */
  private void closeQuietly(EventTypeAwareListener<K, V> listener, @Nullable Throwable outer) {
    for (var registration : dispatchQueues.keySet()) {
      if (registration.getCacheEntryListener().listener == listener.listener) {
        return;
      }
    }
    try {
      listener.close();
    } catch (Throwable t) {
      if (outer == null) {
        logger.log(Level.WARNING, "Failure when closing an unregistered listener", t);
      } else if (t != outer) {
        outer.addSuppressed(t);
      }
    }
  }
}
