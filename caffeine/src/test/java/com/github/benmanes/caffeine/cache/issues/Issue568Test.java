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
package com.github.benmanes.caffeine.cache.issues;

import static com.github.benmanes.caffeine.testing.Awaits.awaitFullGc;
import static com.github.benmanes.caffeine.testing.Threads.executor;

import java.lang.ref.Reference;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalCause;

/**
 * Issue #568: Incorrect handling of weak/soft reference caching.
 * <p>
 * It runs in a JVM of its own ({@code isolatedTest}), as it forces about a thousand full
 * collections, whose cost grows with the heap that earlier tests in a shared one leave behind.
 *
 * @author jhorvitz@google.com (Justin Horvitz)
 */
@Isolated
@Tag("isolated")
final class Issue568Test {

  /**
   * When an entry is updated then a concurrent reader should observe either the old or new value.
   * This operation replaces the {@link Reference} instance stored on the entry and the old referent
   * becomes eligible for garbage collection. A reader holding the stale Reference may therefore
   * return a null value, which is more likely due to the cache proactively clearing the referent to
   * assist the garbage collector.
   */
  @Test
  void intermittentNull() throws InterruptedException {
    Cache<String, String> cache = Caffeine.newBuilder()
        .executor(executor)
        .weakValues()
        .build();

    String key = "key";
    String val = "val";
    cache.put("key", "val");

    var error = new AtomicReference<@Nullable RuntimeException>();
    var threads = new ArrayList<Thread>();
    for (int i = 0; i < 10; i++) {
      int name = i;
      var thread = new Thread(() -> {
        for (int j = 0; j < 1000; j++) {
          if (Math.random() < .5) {
            cache.put(key, val);
          } else if (cache.getIfPresent(key) == null) {
            error.compareAndSet(null, new IllegalStateException(
                "Thread " + name + " observed null on iteration " + j));
            break;
          }
        }
      });
      threads.add(thread);
      thread.start();
    }

    for (Thread thread : threads) {
      thread.join();
    }
    var e = error.get();
    if (e != null) {
      throw e;
    }
  }

  /**
   * When an entry is eligible for removal due to its value being garbage collected, then during the
   * eviction's atomic map operation this eligibility must be verified. If concurrently the entry
   * was resurrected and a new value set, then the cache writer has already dispatched the removal
   * notification and established a live mapping. If the evictor does not detect that the cause is
   * no longer valid, then it would incorrectly discard the mapping with a removal notification
   * containing a non-null key, non-null value, and collected removal cause.
   */
  @Test
  @SuppressWarnings("ExtractMethodRecommender")
  void resurrect() throws InterruptedException {
    var error = new AtomicReference<@Nullable RuntimeException>();
    Cache<String, Object> cache = Caffeine.newBuilder()
        .weakValues()
        .executor(executor)
        .removalListener((k, v, cause) -> {
          if (cause == RemovalCause.COLLECTED && (v != null)) {
            error.compareAndSet(null, new IllegalStateException("Evicted a live value: " + v));
          }
        }).build();

    String key = "key";
    cache.put(key, new Object());

    var missing = new AtomicBoolean();
    var threads = new ArrayList<Thread>();
    for (int i = 0; i < 100; i++) {
      var thread = new Thread(() -> {
        for (int j = 0; j < 1000; j++) {
          if (error.get() != null) {
            break;
          }
          if (Math.random() < .01) {
            awaitFullGc();
            cache.cleanUp();
          } else if ((cache.getIfPresent(key) == null) && !missing.getAndSet(true)) {
            cache.put(key, new Object());
            missing.set(false);
          }
        }
      });
      threads.add(thread);
      thread.start();
    }

    for (var thread : threads) {
      thread.join();
    }
    var e = error.get();
    if (e != null) {
      throw e;
    }
  }
}
