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
import static com.google.common.truth.Truth.assertWithMessage;
import static java.util.Locale.US;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.FuzzTest;
import com.google.errorprone.annotations.Var;

/**
 * A fuzzer that exercises the {@link Cache} by generating random sequences of cache operations
 * across different configurations. The cache's structural invariants are validated after each
 * batch of operations to detect corruption from unexpected feature interactions (eviction +
 * expiration, compute + invalidation, etc.).
 * <p>
 * The input also schedules failures of the cache's callbacks. The cache passes on a failure of
 * the weigher, the expiry, or a mapping function, since it needs their results, and contains a
 * failure of a listener, the executor, or the scheduler. Either way the cache must remain valid,
 * which is checked after every operation during which a callback failed.
 */
final class CacheFuzzer {
  private static final Operation[] OPERATIONS = Operation.values();

  // These tests require the environment variable JAZZER_FUZZ=1 to try new input arguments

  @FuzzTest(maxDuration = "2m")
  @SuppressWarnings("GuardedBy")
  void cache(FuzzedDataProvider data) {
    var ticker = new AtomicLong(data.consumeLong(0, Long.MAX_VALUE));
    var plan = new FailurePlan(data);
    var cache = buildCache(data, ticker, plan);
    var errors = new ErrorTracker();

    int operations = data.consumeInt(0, 300);
    for (int i = 0; i < operations; i++) {
      var op = OPERATIONS[data.consumeInt(0, OPERATIONS.length - 1)];
      int failures = plan.failures;
      execute(op, data, cache, ticker, plan, errors);
      if (plan.failures != failures) {
        checkValid(cache, plan);
      }
    }

    // Final validation after all operations
    checkValid(cache, plan);
    errors.assertEmpty();
  }

  /** Builds a cache with fuzzed configuration. */
  private static Cache<Integer, Integer> buildCache(FuzzedDataProvider data,
      AtomicLong ticker, FailurePlan plan) {
    var builder = Caffeine.newBuilder().ticker(ticker::get).executor(task -> {
      plan.call(Callback.EXECUTOR);
      task.run();
    });

    // Fuzz eviction: disabled, size-based, or weight-based
    int evictionMode = data.consumeInt(0, 2);
    if (evictionMode == 1) {
      builder.maximumSize(data.consumeInt(0, 50));
    } else if (evictionMode == 2) {
      builder.maximumWeight(data.consumeInt(0, 200));
      int maxWeight = data.consumeInt(0, 5);
      builder.weigher((Integer key, Integer value) -> {
        plan.call(Callback.WEIGHER);
        return Math.floorMod(value, maxWeight + 1);
      });
    }

    // Fuzz expiration: fixed write, fixed access, variable, or none
    int expiryMode = data.consumeInt(0, 3);
    if (expiryMode == 1) {
      builder.expireAfterWrite(fuzzDuration(data));
    } else if (expiryMode == 2) {
      builder.expireAfterAccess(fuzzDuration(data));
    } else if (expiryMode == 3) {
      long createNanos = data.consumeLong(0, TimeUnit.MINUTES.toNanos(5));
      long updateNanos = data.consumeLong(0, TimeUnit.MINUTES.toNanos(5));
      long readNanos = data.consumeLong(0, TimeUnit.MINUTES.toNanos(5));
      builder.expireAfter(new Expiry<Integer, Integer>() {
        @Override public long expireAfterCreate(Integer key, Integer value, long currentTime) {
          plan.call(Callback.EXPIRY);
          return createNanos;
        }
        @Override public long expireAfterUpdate(
            Integer key, Integer value, long currentTime, long currentDuration) {
          plan.call(Callback.EXPIRY);
          return updateNanos;
        }
        @Override public long expireAfterRead(
            Integer key, Integer value, long currentTime, long currentDuration) {
          plan.call(Callback.EXPIRY);
          return readNanos;
        }
      });
    }
    if ((expiryMode != 0) && data.consumeBoolean()) {
      builder.scheduler((executor, command, delay, unit) -> {
        plan.call(Callback.SCHEDULER);
        return Scheduler.disabledScheduler().schedule(executor, command, delay, unit);
      });
    }

    // Fuzz listeners: none, removal, eviction, or both
    int listeners = data.consumeInt(0, 3);
    if ((listeners & 1) != 0) {
      builder.removalListener((key, value, cause) -> plan.call(Callback.REMOVAL_LISTENER));
    }
    if ((listeners & 2) != 0) {
      builder.evictionListener((key, value, cause) -> plan.call(Callback.EVICTION_LISTENER));
    }

    return builder.build();
  }

  /** Returns a fuzzed duration in the range [0, 5 minutes]. */
  private static Duration fuzzDuration(FuzzedDataProvider data) {
    return Duration.ofNanos(data.consumeLong(0, TimeUnit.MINUTES.toNanos(5)));
  }

  /** Executes a single fuzzed operation against the cache. */
  @SuppressWarnings("FutureReturnValueIgnored")
  private static void execute(Operation op, FuzzedDataProvider data,
      Cache<Integer, Integer> cache, AtomicLong ticker, FailurePlan plan, ErrorTracker errors) {
    // Small key space (0-15) maximizes collisions and interesting interactions
    int key = data.consumeInt(0, 15);
    try {
      switch (op) {
        case GET_IF_PRESENT: {
          var value = cache.getIfPresent(key);
          if (value != null) {
            assertWithMessage("getIfPresent(%s) returned wrong type", key)
                .that(value).isInstanceOf(Integer.class);
          }
          break;
        }
        case PUT: {
          cache.put(key, data.consumeInt());
          break;
        }
        case GET_COMPUTE: {
          int loadedValue = data.consumeInt();
          var value = cache.get(key, k -> {
            plan.call(Callback.MAPPING_FUNCTION);
            return loadedValue;
          });
          assertWithMessage("get(%s, loader) should not return null", key)
              .that(value).isNotNull();
          break;
        }
        case INVALIDATE: {
          cache.invalidate(key);
          assertWithMessage("key %s should be absent after invalidate", key)
              .that(cache.getIfPresent(key)).isNull();
          break;
        }
        case INVALIDATE_ALL: {
          cache.invalidateAll();
          assertWithMessage("cache should be empty after invalidateAll")
              .that(cache.estimatedSize()).isEqualTo(0);
          break;
        }
        case CLEAN_UP: {
          cache.cleanUp();
          break;
        }
        case COMPUTE: {
          int value = data.consumeInt();
          boolean remove = data.consumeBoolean();
          cache.asMap().compute(key, (k, v) -> {
            plan.call(Callback.MAPPING_FUNCTION);
            return remove ? null : value;
          });
          break;
        }
        case MERGE: {
          int value = data.consumeInt();
          cache.asMap().merge(key, value, (v1, v2) -> {
            plan.call(Callback.MAPPING_FUNCTION);
            return data.consumeBoolean() ? null : v1 + v2;
          });
          break;
        }
        case PUT_IF_ABSENT: {
          cache.asMap().putIfAbsent(key, data.consumeInt());
          break;
        }
        case REMOVE: {
          cache.asMap().remove(key);
          break;
        }
        case REPLACE: {
          cache.asMap().replace(key, data.consumeInt());
          break;
        }
        case CLEAR: {
          cache.asMap().clear();
          assertWithMessage("cache should be empty after clear")
              .that(cache.estimatedSize()).isEqualTo(0);
          break;
        }
        case ADVANCE_TICKER: {
          ticker.addAndGet(data.consumeLong(0, TimeUnit.MINUTES.toNanos(1)));
          break;
        }
        case SIZE_CHECK: {
          checkValid(cache, plan);
          break;
        }
        case ENTRY_CHECK: {
          // Every key visible in asMap should be retrievable
          for (var entry : cache.asMap().entrySet()) {
            assertWithMessage("value for key %s in asMap", entry.getKey())
                .that(cache.policy().getIfPresentQuietly(entry.getKey()))
                .isEqualTo(entry.getValue());
          }
          break;
        }
      }
    } catch (InjectedFailure e) {
      if (e.callback.contained) {
        errors.record(op, key, e);
      }
    } catch (RuntimeException e) {
      // Cache operations throwing these are potential bugs; track them
      errors.record(op, key, e);
    }
  }

  /** Validates the structural invariants, which calls the weigher, without injecting failures. */
  private static void checkValid(Cache<Integer, Integer> cache, FailurePlan plan) {
    plan.armed = false;
    assertThat(cache).isValid();
    plan.armed = true;
  }

  /** Tracks unexpected exceptions from cache operations for deferred assertion. */
  private static final class ErrorTracker {
    @Var private String firstError = "";
    @Var private int count;

    void record(Operation op, int key, Throwable error) {
      count++;
      if (count == 1) {
        firstError = String.format(US, "%s(key=%d): %s", op, key, error);
      }
    }

    void assertEmpty() {
      assertWithMessage("Unexpected exceptions during cache operations: %s", firstError)
          .that(count).isEqualTo(0);
    }
  }

  /** Fails the callbacks at the calls that the input schedules. */
  private static final class FailurePlan {
    /** The index of the first call to fail, or -1 if none does. */
    private final int first;
    /** The calls from one failure to the next after the first, or 0 if only the first fails. */
    private final int period;

    @Var private boolean armed = true;
    @Var private int calls;
    @Var private int failures;

    FailurePlan(FuzzedDataProvider data) {
      first = data.consumeInt(-1, 1_000);
      period = data.consumeInt(0, 64);
    }

    /** Throws if this call to the callback is scheduled to fail. */
    void call(Callback callback) {
      if (!armed || (first < 0)) {
        return;
      }
      int sinceFirst = calls++ - first;
      if ((sinceFirst == 0) || ((period > 0) && (sinceFirst > 0) && (sinceFirst % period == 0))) {
        failures++;
        throw new InjectedFailure(callback, first + sinceFirst);
      }
    }
  }

  /** A failure that the fuzzer injected into a callback. */
  private static final class InjectedFailure extends RuntimeException {
    private static final long serialVersionUID = 1L;

    final Callback callback;

    InjectedFailure(Callback callback, int call) {
      super(callback + " failed at call " + call);
      this.callback = callback;
    }
  }

  /** A cache callback, and whether the cache contains its failure rather than passing it on. */
  private enum Callback {
    WEIGHER(/* contained= */ false),
    EXPIRY(/* contained= */ false),
    MAPPING_FUNCTION(/* contained= */ false),
    REMOVAL_LISTENER(/* contained= */ true),
    EVICTION_LISTENER(/* contained= */ true),
    EXECUTOR(/* contained= */ true),
    SCHEDULER(/* contained= */ true);

    final boolean contained;

    Callback(boolean contained) {
      this.contained = contained;
    }
  }

  private enum Operation {
    GET_IF_PRESENT,
    PUT,
    GET_COMPUTE,
    INVALIDATE,
    INVALIDATE_ALL,
    CLEAN_UP,
    COMPUTE,
    MERGE,
    PUT_IF_ABSENT,
    REMOVE,
    REPLACE,
    CLEAR,
    ADVANCE_TICKER,
    SIZE_CHECK,
    ENTRY_CHECK,
  }
}
