/*
 * Copyright 2017 Yonik Seeley. All Rights Reserved.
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
package com.github.benmanes.caffeine.cache.issues;

import static com.github.benmanes.caffeine.testing.Awaits.await;
import static com.github.benmanes.caffeine.testing.Threads.executor;
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static java.util.Locale.US;

import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalListener;
import com.github.benmanes.caffeine.testing.Threads;
import com.google.common.base.MoreObjects;
import com.google.errorprone.annotations.Var;

/**
 * SOLR-10141: Removal listener notified with stale value
 * <p>
 * When an entry is chosen for eviction and concurrently updated, the value notified should be the
 * updated one if the <code>put</code> was successful.
 *
 * @author yseeley@gmail.com (Yonik Seeley)
 * @author ben.manes@gmail.com (Ben Manes)
 */
@Isolated
final class Solr10141Test {
  private static final int NUM_THREADS = 64;
  private static final int BLOCKS_IN_TEST = 400;
  private static final int NUM_READS = 10_000_000;
  private static final int MAX_ENTRIES = BLOCKS_IN_TEST / 2;
  private static final int READS_PER_THREAD = NUM_READS / NUM_THREADS;

  // odds (1 in N) of the next block operation being on the same block as the previous operation...
  // helps flush concurrency issues
  private static final int READ_LAST_BLOCK_ODDS = 10;
  // sometimes insert a new entry for the key even if one was found
  private static final boolean UPDATE_ANYWAY = true;

  private final Random rnd = new Random();

  @Test
  void eviction() {
    var hits = new AtomicLong();
    var inserts = new AtomicLong();
    var removals = new AtomicLong();
    var failed = new ConcurrentLinkedQueue<Throwable>();

    // The cache logs and swallows a listener's exception, so the listener records its own
    // failures where the test checks them
    RemovalListener<Long, Val> listener = (k, v, removalCause) -> {
      try {
        assertThat(v).isNotNull();
        assertThat(v.key).isEqualTo(k);
        if (v.live.compareAndSet(/* expectedValue= */ true, /* newValue= */ false)) {
          removals.incrementAndGet();
        } else {
          failed.add(new IllegalStateException(String.format(US,
              "listener called more than once! k=%s, v=%s, removalCause=%s", k, v, removalCause)));
        }
      } catch (Throwable t) {
        failed.add(t);
      }
    };

    Cache<Long, Val> cache = Caffeine.newBuilder()
        .removalListener(listener)
        .maximumSize(MAX_ENTRIES)
        .executor(executor)
        .build();
    var lastBlock = new AtomicLong();
    var maxObservedSize = new AtomicLong();
    Threads.runConcurrently(NUM_THREADS, new Runnable() {
      @Override public void run() {
        try {
          var r = new Random(rnd.nextLong());
          for (int i = 0; i < READS_PER_THREAD; i++) {
            test(r);
          }
        } catch (Throwable e) {
          failed.add(e);
        }
      }

      void test(Random r) {
        @Var long block = r.nextInt(BLOCKS_IN_TEST);
        if (READ_LAST_BLOCK_ODDS > 0 && r.nextInt(READ_LAST_BLOCK_ODDS) == 0) {
          // some percent of the time, try to read the last block another
          block = lastBlock.get();
        }
        // thread was just reading/writing
        lastBlock.set(block);

        long k = block;
        @Var Val v = cache.getIfPresent(k);
        if (v != null) {
          hits.incrementAndGet();
          assertThat(k).isEqualTo(v.key);
        }

        if ((v == null) || (UPDATE_ANYWAY && r.nextBoolean())) {
          v = new Val(k);
          cache.put(k, v);
          inserts.incrementAndGet();
        }

        long sz = cache.estimatedSize();
        if (sz > maxObservedSize.get()) {
          // race condition here, but an estimate is OK
          maxObservedSize.set(sz);
        }
      }
    });

    await().until(() -> (inserts.get() - removals.get()) == cache.estimatedSize());

    var message = String.format(US,
        "entries=%,d inserts=%,d removals=%,d hits=%,d maxEntries=%,d maxObservedSize=%,d%n",
        cache.estimatedSize(), inserts.get(), removals.get(), hits.get(), MAX_ENTRIES,
        maxObservedSize.get());
    assertWithMessage(message).that(failed).isEmpty();
  }

  @Test
  void clear() {
    var inserts = new AtomicLong();
    var removals = new AtomicLong();
    var failed = new ConcurrentLinkedQueue<Throwable>();

    // The cache logs and swallows a listener's exception, so the listener records its own
    // failures where the test checks them. It runs for each of about 10M removals, and a message
    // assertion for the duplicate check slows it enough to leave millions of them queued on the
    // common pool when the load ends
    RemovalListener<Long, Val> listener = (k, v, removalCause) -> {
      try {
        assertThat(v).isNotNull();
        assertThat(v.key).isEqualTo(k);
        if (v.live.compareAndSet(/* expectedValue= */ true, /* newValue= */ false)) {
          removals.incrementAndGet();
        } else {
          failed.add(new IllegalStateException(String.format(US,
              "listener called more than once! k=%s, v=%s, removalCause=%s", k, v, removalCause)));
        }
      } catch (Throwable t) {
        failed.add(t);
      }
    };

    Cache<Long, Val> cache = Caffeine.newBuilder()
        .maximumSize(Integer.MAX_VALUE)
        .removalListener(listener)
        .build();
    Threads.runConcurrently(NUM_THREADS, new Runnable() {
      @Override public void run() {
        try {
          var r = new Random(rnd.nextLong());
          for (int i = 0; i < READS_PER_THREAD; i++) {
            test(r);
          }
        } catch (Throwable e) {
          failed.add(e);
        }
      }
      void test(Random r) {
        long k = r.nextInt(BLOCKS_IN_TEST);
        @Var Val v = cache.getIfPresent(k);
        if (v != null) {
          assertThat(k).isEqualTo(v.key);
        }

        if ((v == null) || (UPDATE_ANYWAY && r.nextBoolean())) {
          v = new Val(k);
          cache.put(k, v);
          inserts.incrementAndGet();
        }

        if (r.nextInt(10) == 0) {
          cache.asMap().clear();
        }
      }
    });

    cache.asMap().clear();
    await().until(() -> inserts.get() == removals.get());
    assertThat(failed).isEmpty();
  }

  private static final class Val {
    private final AtomicBoolean live;
    private final long key;

    Val(long key) {
      this.live = new AtomicBoolean(true);
      this.key = key;
    }
    @Override public String toString() {
      return MoreObjects.toStringHelper(this)
          .add("key", key)
          .add("live", live.get())
          .toString();
    }
  }
}
