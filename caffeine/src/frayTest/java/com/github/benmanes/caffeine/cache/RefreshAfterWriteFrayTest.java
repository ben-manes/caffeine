/*
 * Copyright 2026 Ben Manes. All Rights Reserved.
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

import static com.github.benmanes.caffeine.cache.CacheSubject.assertThat;
import static com.google.common.base.MoreObjects.firstNonNull;
import static com.google.common.base.Preconditions.checkState;
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.pastalab.fray.junit.junit5.FrayTestExtension;
import org.pastalab.fray.junit.junit5.annotations.FrayTest;

import com.google.common.testing.FakeTicker;

/** Fray concurrency tests for Caffeine's refresh subsystem. */
@ExtendWith(FrayTestExtension.class)
@SuppressWarnings({"CheckReturnValue", "FutureReturnValueIgnored"})
final class RefreshAfterWriteFrayTest {

  @FrayTest(iterations = 10_000, resetClassLoaderPerIteration = false)
  void completion_concurrentPut() throws InterruptedException {
    var ticker = new FakeTicker();
    LoadingCache<Integer, Integer> cache = Caffeine.newBuilder()
        .refreshAfterWrite(Duration.ofMinutes(1))
        .executor(Runnable::run)
        .ticker(ticker::read)
        .maximumSize(10)
        .build(key -> key * 10);
    cache.get(1);
    ticker.advance(Duration.ofMinutes(2));

    var threadA = new Thread(() -> cache.get(1));
    var threadB = new Thread(() -> cache.put(1, 999));

    threadA.start();
    threadB.start();
    threadA.join();
    threadB.join();
    cache.cleanUp();

    var value = cache.getIfPresent(1);
    assertThat(value).isNotNull();
    assertWithMessage("Key 1 should be 10 or 999, but was %s", value)
        .that(value).isAnyOf(10, 999);
    assertThat(cache.policy().refreshes()).isEmpty();
    assertThat(cache).isValid();
  }

  /** An explicit refresh(k) racing a put, through the LoadingCache.refresh compute path. */
  @FrayTest(iterations = 10_000, resetClassLoaderPerIteration = false)
  void explicitRefresh_concurrentPut() throws InterruptedException {
    var ticker = new FakeTicker();
    LoadingCache<Integer, Integer> cache = Caffeine.newBuilder()
        .refreshAfterWrite(Duration.ofMinutes(1))
        .executor(Runnable::run)
        .ticker(ticker::read)
        .maximumSize(10)
        .build(key -> key * 10);
    cache.get(1);
    ticker.advance(Duration.ofMinutes(2));

    var threadA = new Thread(() -> cache.refresh(1));
    var threadB = new Thread(() -> cache.put(1, 999));

    threadA.start();
    threadB.start();
    threadA.join();
    threadB.join();
    cache.cleanUp();

    var value = cache.getIfPresent(1);
    assertThat(value).isNotNull();
    assertWithMessage("Key 1 should be 10 or 999, but was %s", value)
        .that(value).isAnyOf(10, 999);
    assertThat(cache.policy().refreshes()).isEmpty();
    assertThat(cache).isValid();
  }

  /** Explicit refresh(k) of an absent key racing writes that follow its source to a removal. */
  @FrayTest(iterations = 10_000, resetClassLoaderPerIteration = false)
  void explicitRefresh_absent_concurrentPutAndInvalidate() throws InterruptedException {
    var source = new AtomicInteger(10);
    LoadingCache<Integer, Integer> cache = Caffeine.newBuilder()
        .executor(Runnable::run)
        .maximumSize(10)
        .build(key -> source.get());

    var threadA = new Thread(() -> cache.refresh(1));
    var threadB = new Thread(() -> {
      source.set(999);
      cache.put(1, 999);
      source.set(0);
      cache.invalidate(1);
    });

    threadA.start();
    threadB.start();
    threadA.join();
    threadB.join();
    cache.cleanUp();

    var value = cache.getIfPresent(1);
    assertWithMessage("Key 1 should be absent or 0, but was %s", value)
        .that(value).isAnyOf(null, 0);
    assertThat(cache.policy().refreshes()).isEmpty();
    assertThat(cache).isValid();
  }

  /** Explicit refresh(k) racing writes that follow its source back to the value it reloads. */
  @FrayTest(iterations = 10_000, resetClassLoaderPerIteration = false)
  void explicitRefresh_present_concurrentWritesRestoringValue() throws InterruptedException {
    var source = new AtomicInteger(5);
    LoadingCache<Integer, Integer> cache = Caffeine.newBuilder()
        .executor(Runnable::run)
        .maximumSize(10)
        .build(key -> source.get());
    cache.get(1);

    var threadA = new Thread(() -> cache.refresh(1));
    var threadB = new Thread(() -> {
      source.set(6);
      cache.put(1, 6);
      source.set(5);
      cache.put(1, 5);
    });

    threadA.start();
    threadB.start();
    threadA.join();
    threadB.join();
    cache.cleanUp();

    assertThat(cache.getIfPresent(1)).isEqualTo(5);
    assertThat(cache.policy().refreshes()).isEmpty();
    assertThat(cache).isValid();
  }

  /** Explicit refresh(k) of an expired entry racing writes that follow its source to a removal. */
  @FrayTest(iterations = 10_000, resetClassLoaderPerIteration = false)
  void explicitRefresh_expired_concurrentPutAndInvalidate() throws InterruptedException {
    var ticker = new FakeTicker();
    var source = new AtomicInteger(10);
    LoadingCache<Integer, Integer> cache = Caffeine.newBuilder()
        .expireAfterWrite(Duration.ofMinutes(1))
        .executor(Runnable::run)
        .ticker(ticker::read)
        .maximumSize(10)
        .build(key -> source.get());
    cache.put(1, 5);
    ticker.advance(Duration.ofMinutes(2));

    var threadA = new Thread(() -> cache.refresh(1));
    var threadB = new Thread(() -> {
      source.set(999);
      cache.put(1, 999);
      source.set(0);
      cache.invalidate(1);
    });

    threadA.start();
    threadB.start();
    threadA.join();
    threadB.join();
    cache.cleanUp();

    var value = cache.getIfPresent(1);
    assertWithMessage("Key 1 should be absent or 0, but was %s", value)
        .that(value).isAnyOf(null, 0);
    assertThat(cache.policy().refreshes()).isEmpty();
    assertThat(cache).isValid();
  }

  /**
   * An explicit {@code refresh(k)} on an async cache racing a put. The
   * {@code LocalAsyncLoadingCache} reload completion holds the token across the value swap, rather
   * than removing it up front, so it can neither leak the token nor overwrite the concurrent write.
   */
  @FrayTest(iterations = 10_000, resetClassLoaderPerIteration = false)
  void asyncExplicitRefresh_concurrentPut() throws InterruptedException {
    var ticker = new FakeTicker();
    AsyncLoadingCache<Integer, Integer> cache = Caffeine.newBuilder()
        .refreshAfterWrite(Duration.ofMinutes(1))
        .executor(Runnable::run)
        .ticker(ticker::read)
        .maximumSize(10)
        .buildAsync(key -> key * 10);
    cache.synchronous().get(1);
    ticker.advance(Duration.ofMinutes(2));

    var threadA = new Thread(() -> cache.synchronous().refresh(1));
    var threadB = new Thread(() -> cache.synchronous().put(1, 999));

    threadA.start();
    threadB.start();
    threadA.join();
    threadB.join();
    cache.synchronous().cleanUp();

    var value = cache.synchronous().getIfPresent(1);
    assertThat(value).isNotNull();
    assertWithMessage("Key 1 should be 10 or 999, but was %s", value)
        .that(value).isAnyOf(10, 999);
    assertThat(cache.synchronous().policy().refreshes()).isEmpty();
    assertThat(cache.synchronous()).isValid();
  }

  @FrayTest(iterations = 10_000, resetClassLoaderPerIteration = false)
  void completion_concurrentEviction() throws InterruptedException {
    var ticker = new FakeTicker();
    LoadingCache<Integer, Integer> cache = Caffeine.newBuilder()
        .refreshAfterWrite(Duration.ofMinutes(1))
        .executor(Runnable::run)
        .ticker(ticker::read)
        .maximumSize(3)
        .build(key -> key * 10);
    cache.get(1);
    cache.get(2);
    cache.get(3);
    ticker.advance(Duration.ofMinutes(2));

    var threadA = new Thread(() -> cache.get(1));
    var threadB = new Thread(() -> {
      cache.put(4, 4);
      cache.put(5, 5);
    });

    threadA.start();
    threadB.start();
    threadA.join();
    threadB.join();
    cache.cleanUp();

    assertThat(cache.estimatedSize()).isAtMost(3);
    assertThat(cache.policy().refreshes()).isEmpty();
    assertThat(cache).isValid();
  }

  /** Refresh completes on an entry that is concurrently chosen as the eviction victim. */
  @FrayTest(iterations = 10_000, resetClassLoaderPerIteration = false)
  void completion_evictedAsVictim() throws InterruptedException {
    var ticker = new FakeTicker();
    LoadingCache<Integer, Integer> cache = Caffeine.newBuilder()
        .refreshAfterWrite(Duration.ofMinutes(1))
        .executor(Runnable::run)
        .ticker(ticker::read)
        .maximumSize(3)
        .build(key -> key * 10);

    // Key 1 is loaded once (low frequency), keys 2-3 are accessed more (high frequency)
    cache.get(1);
    cache.get(2);
    cache.get(3);
    cache.get(2);
    cache.get(3);
    cache.get(2);
    cache.get(3);
    cache.cleanUp();

    ticker.advance(Duration.ofMinutes(2));

    // Thread A triggers a refresh of key 1, the least frequent entry
    // Thread B adds a new key, forcing an eviction whose likely victim is key 1
    var threadA = new Thread(() -> cache.get(1));
    var threadB = new Thread(() -> cache.put(4, 40));

    threadA.start();
    threadB.start();
    threadA.join();
    threadB.join();
    cache.cleanUp();

    assertThat(cache.estimatedSize()).isAtMost(3);
    assertThat(cache.policy().refreshes()).isEmpty();
    assertThat(cache).isValid();
  }

  /**
   * Two reads race the refresh of a due entry (issue #1970). With an incrementing loader the
   * applied value equals the number of loads, so a discarded reload (value lags loadCount) or a
   * stampede (a second reload) is caught deterministically. The completion's write-time check must
   * ignore the transient soft-lock marker a concurrent reader sets while probing, and the entry's
   * token must stay registered across the swap so the second reader cannot start a duplicate load.
   * <p>
   * Randomized scheduling reaches both the completion-side stampede and the deeper entry-path
   * straggler (a reader descheduled across an entire concurrent refresh completion before its
   * {@code computeIfAbsent} re-validates the soft-lock). The latter is beyond the bounded search of
   * the {@code RefreshAfterWriteLincheckTest} mirror, so this test is its reliable guard.
   */
  @FrayTest(iterations = 10_000, resetClassLoaderPerIteration = false)
  void completion_notDiscardedNorStampeded() throws InterruptedException {
    var ticker = new FakeTicker();
    var loadCount = new AtomicInteger();
    LoadingCache<Integer, Integer> cache = Caffeine.newBuilder()
        .refreshAfterWrite(Duration.ofMinutes(1))
        .executor(Runnable::run)
        .ticker(ticker::read)
        .maximumSize(10)
        .build(key -> loadCount.incrementAndGet());
    assertThat(cache.get(1)).isEqualTo(1);
    ticker.advance(Duration.ofMinutes(2));

    var threadA = new Thread(() -> cache.get(1));
    var threadB = new Thread(() -> cache.get(1));

    threadA.start();
    threadB.start();
    threadA.join();
    threadB.join();
    cache.cleanUp();

    assertWithMessage("a completed reload must be applied, not discarded")
        .that(cache.policy().getIfPresentQuietly(1)).isEqualTo(2);
    assertThat(cache.policy().refreshes()).isEmpty();
    assertWithMessage("exactly one refresh should run (no stampede)")
        .that(loadCount.get()).isEqualTo(2);
    assertThat(cache).isValid();
  }

  @FrayTest(iterations = 10_000, resetClassLoaderPerIteration = false)
  void refresh_doubleSubmission_prevention() throws InterruptedException {
    var ticker = new FakeTicker();
    var loadCount = new AtomicInteger();
    LoadingCache<Integer, Integer> cache = Caffeine.newBuilder()
        .refreshAfterWrite(Duration.ofMinutes(1))
        .executor(Runnable::run)
        .ticker(ticker::read)
        .maximumSize(10)
        .build(key -> {
          loadCount.incrementAndGet();
          return key * 10;
        });
    cache.get(1);
    ticker.advance(Duration.ofMinutes(2));

    var threadA = new Thread(() -> cache.get(1));
    var threadB = new Thread(() -> cache.get(1));

    threadA.start();
    threadB.start();
    threadA.join();
    threadB.join();

    var value = cache.getIfPresent(1);
    assertThat(value).isNotNull();
    assertThat(value).isEqualTo(10);
    assertWithMessage(
        "Expected at most 2 loads (initial + at most 1 refresh), but was %s", loadCount.get())
            .that(loadCount.get()).isAtMost(2);
    assertThat(cache.policy().refreshes()).isEmpty();
    assertThat(cache).isValid();
  }

  @FrayTest(iterations = 10_000, resetClassLoaderPerIteration = false)
  void exception_concurrentGet() throws InterruptedException {
    var ticker = new FakeTicker();
    var callCount = new AtomicInteger();
    LoadingCache<Integer, Integer> cache = Caffeine.newBuilder()
        .refreshAfterWrite(Duration.ofMinutes(1))
        .executor(Runnable::run)
        .ticker(ticker::read)
        .maximumSize(10)
        .build(key -> {
          checkState(callCount.incrementAndGet() <= 1, "refresh failure");
          return key * 10;
        });
    cache.get(1);
    ticker.advance(Duration.ofMinutes(2));

    var threadA = new Thread(() -> {
      try {
        cache.get(1);
      } catch (IllegalStateException expected) {
        // May propagate if entry was evicted and get() triggers a fresh load
      }
    });
    var threadB = new Thread(() -> {
      try {
        cache.get(1);
      } catch (IllegalStateException expected) {
        // May propagate if entry was evicted and get() triggers a fresh load
      }
    });

    threadA.start();
    threadB.start();
    threadA.join();
    threadB.join();

    // Stale value should be returned during failed refresh, but the entry
    // may be absent if it was evicted and the reload also failed
    var value = cache.getIfPresent(1);
    if (value != null) {
      assertThat(value).isEqualTo(10);
    }
    assertThat(cache).isValid();
  }

  @FrayTest(iterations = 10_000, resetClassLoaderPerIteration = false)
  void concurrentInvalidate() throws InterruptedException {
    var ticker = new FakeTicker();
    LoadingCache<Integer, Integer> cache = Caffeine.newBuilder()
        .refreshAfterWrite(Duration.ofMinutes(1))
        .executor(Runnable::run)
        .ticker(ticker::read)
        .maximumSize(10)
        .build(key -> key * 10);
    cache.get(1);
    ticker.advance(Duration.ofMinutes(2));

    var threadA = new Thread(() -> cache.get(1));
    var threadB = new Thread(() -> cache.invalidate(1));

    threadA.start();
    threadB.start();
    threadA.join();
    threadB.join();
    cache.cleanUp();

    assertThat(cache).isValid();
  }

  /**
   * A refresh races a user {@code compute} that throws on an entry the remap sees as expired. The
   * remap notifies the eviction before invoking the mapping function, so the throw takes the
   * catch-commit-rethrow path that makes the phantom eviction real. The refresh must not leave a
   * registration behind nor double-count the removal, whichever order the two commits land in.
   */
  @FrayTest(iterations = 10_000, resetClassLoaderPerIteration = false)
  void completion_racingExpiredComputeThrow() throws InterruptedException {
    var ticker = new FakeTicker();
    var expired = new AtomicInteger();
    LoadingCache<Integer, Integer> cache = Caffeine.newBuilder()
        .evictionListener((@Nullable Integer key, @Nullable Integer value, RemovalCause cause) -> {
          if (cause == RemovalCause.EXPIRED) {
            expired.incrementAndGet();
          }
        })
        .expireAfterWrite(Duration.ofMinutes(1))
        .executor(Runnable::run)
        .ticker(ticker::read)
        .maximumSize(10)
        .build(key -> key * 10);
    cache.get(1);
    ticker.advance(Duration.ofMinutes(2));

    var threadA = new Thread(() -> cache.refresh(1));
    var threadB = new Thread(() -> {
      try {
        cache.asMap().compute(1, (k, v) -> {
          throw new IllegalStateException("compute failure");
        });
      } catch (IllegalStateException expected) { /* ignored */ }
    });

    threadA.start();
    threadB.start();
    threadA.join();
    threadB.join();
    cache.cleanUp();

    assertWithMessage("the expired entry must be evicted exactly once, but was %s", expired.get())
        .that(expired.get()).isEqualTo(1);
    assertThat(cache.policy().refreshes()).isEmpty();
    assertThat(cache).isValid();
  }

  @FrayTest(iterations = 10_000, resetClassLoaderPerIteration = false)
  void concurrentCompute() throws InterruptedException {
    var ticker = new FakeTicker();
    LoadingCache<Integer, Integer> cache = Caffeine.newBuilder()
        .refreshAfterWrite(Duration.ofMinutes(1))
        .executor(Runnable::run)
        .ticker(ticker::read)
        .maximumSize(10)
        .build(key -> key * 10);
    cache.get(1);
    ticker.advance(Duration.ofMinutes(2));

    var threadA = new Thread(() -> cache.get(1));
    var threadB = new Thread(() -> cache.asMap().compute(1, (k, v) -> firstNonNull(v, 0) + 100));

    threadA.start();
    threadB.start();
    threadA.join();
    threadB.join();
    cache.cleanUp();

    var value = cache.getIfPresent(1);
    assertThat(value).isNotNull();
    assertWithMessage("Key 1 should be 10, 110, or 100, but was %s", value)
        .that(value).isAnyOf(10, 110, 100);
    assertThat(cache).isValid();
  }
}
