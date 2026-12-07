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

import static java.util.Objects.requireNonNull;

import java.io.Serializable;
import java.util.Collection;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;

import org.jctools.queues.atomic.MpscUnboundedAtomicArrayQueue;
import org.jspecify.annotations.Nullable;

/**
 * Some common removal listener implementations for tests.
 *
 * @author ben.manes@gmail.com (Ben Manes)
 */
public final class RemovalListeners {

  private RemovalListeners() {}

  /** A removal listener that stores the notifications for inspection. */
  public static <K, V> ConsumingRemovalListener<K, V> consuming() {
    return new ConsumingRemovalListener<>(
        new MpscUnboundedAtomicArrayQueue<>(8), /* reject= */ false);
  }

  /** A removal listener that stores each notification for inspection and then throws. */
  public static <K, V> ConsumingRemovalListener<K, V> rejecting() {
    return new ConsumingRemovalListener<>(
        new MpscUnboundedAtomicArrayQueue<>(8), /* reject= */ true);
  }

  public static final class ConsumingRemovalListener<K, V>
      implements RemovalListener<K, V>, Serializable {
    private static final long serialVersionUID = 1L;

    @SuppressWarnings("serial")
    private final Collection<RemovalNotification<K, V>> removed;
    private final boolean reject;

    private ConsumingRemovalListener(
        Collection<RemovalNotification<K, V>> removed, boolean reject) {
      this.removed = requireNonNull(removed);
      this.reject = reject;
    }

    @Override
    public void onRemoval(@Nullable K key, @Nullable V value, RemovalCause cause) {
      validate(key, value, cause);
      var notification = new RemovalNotification<>(key, value, cause);
      removed.add(notification);
      if (reject) {
        throw new RejectedExecutionException("Rejected eviction of " + notification);
      }
    }

    public Collection<RemovalNotification<K, V>> removed() {
      return removed;
    }

    private Object writeReplace() {
      return new ConsumingRemovalListener<>(new CopyOnWriteArrayList<>(removed), reject);
    }

    private static void validate(@Nullable Object key, @Nullable Object value, RemovalCause cause) {
      if (cause != RemovalCause.COLLECTED) {
        requireNonNull(key);
        requireNonNull(value);
      }
      requireNonNull(cause);
    }
  }
}
