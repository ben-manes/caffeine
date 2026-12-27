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

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.FuzzTest;
import com.github.benmanes.caffeine.cache.FailurePlan.CacheCallback;
import com.github.benmanes.caffeine.cache.FailurePlan.InjectedFailure;
import com.google.errorprone.annotations.Var;

/**
 * A fuzzer that exercises the {@link Cache} by generating random sequences of cache operations
 * across different configurations. The cache's structural invariants are validated after each
 * batch of operations to detect corruption from unexpected feature interactions (eviction +
 * expiration, compute + invalidation, etc.).
 * <p>
 * Besides the map operations, it drives the bulk methods, the map view's iterators and bulk
 * updates, and the policy: resizing, per-entry and fixed expiration, and the order snapshots.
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
    var keySpace = data.pickValue(FuzzKeys.values());

    int operations = data.consumeInt(0, 300);
    for (int i = 0; i < operations; i++) {
      var op = OPERATIONS[data.consumeInt(0, OPERATIONS.length - 1)];
      int failures = plan.failures();
      execute(op, data, cache, ticker, plan, errors, keySpace);
      if (plan.failures() != failures) {
        checkValid(cache, plan);
      }
    }

    // Final validation after all operations
    checkValid(cache, plan);
    errors.assertEmpty();
  }

  /** Builds a cache with fuzzed configuration. */
  @SuppressWarnings("IfChainToSwitch")
  private static Cache<Integer, Integer> buildCache(FuzzedDataProvider data,
      AtomicLong ticker, FailurePlan plan) {
    var builder = Caffeine.newBuilder().ticker(ticker::get).executor(task -> {
      plan.call(CacheCallback.EXECUTOR);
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
        plan.call(CacheCallback.WEIGHER);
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
          plan.call(CacheCallback.EXPIRY);
          return createNanos;
        }
        @Override public long expireAfterUpdate(
            Integer key, Integer value, long currentTime, long currentDuration) {
          plan.call(CacheCallback.EXPIRY);
          return updateNanos;
        }
        @Override public long expireAfterRead(
            Integer key, Integer value, long currentTime, long currentDuration) {
          plan.call(CacheCallback.EXPIRY);
          return readNanos;
        }
      });
    }
    if ((expiryMode != 0) && data.consumeBoolean()) {
      builder.scheduler((executor, command, delay, unit) -> {
        plan.call(CacheCallback.SCHEDULER);
        return Scheduler.disabledScheduler().schedule(executor, command, delay, unit);
      });
    }

    // Fuzz listeners: none, removal, eviction, or both
    int listeners = data.consumeInt(0, 3);
    if ((listeners & 1) != 0) {
      builder.removalListener((key, value, cause) -> plan.call(CacheCallback.REMOVAL_LISTENER));
    }
    if ((listeners & 2) != 0) {
      builder.evictionListener((key, value, cause) -> plan.call(CacheCallback.EVICTION_LISTENER));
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
      Cache<Integer, Integer> cache, AtomicLong ticker, FailurePlan plan, ErrorTracker errors,
      FuzzKeys keySpace) {
    int key = keySpace.key(data.consumeInt(0, 15));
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
            plan.call(CacheCallback.MAPPING_FUNCTION);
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
            plan.call(CacheCallback.MAPPING_FUNCTION);
            return remove ? null : value;
          });
          break;
        }
        case MERGE: {
          int value = data.consumeInt();
          cache.asMap().merge(key, value, (v1, v2) -> {
            plan.call(CacheCallback.MAPPING_FUNCTION);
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
        default:
          executeView(op, key, data, cache, plan, keySpace);
          break;
      }
    } catch (RuntimeException e) {
      // Cache operations throwing these are potential bugs; track them
      if (!InjectedFailure.isPassedOn(e)) {
        errors.record(op, key, e);
      }
    }
  }

  /** Executes an operation on the bulk methods, or on the map view's other writes and iterators. */
  private static void executeView(Operation op, int key, FuzzedDataProvider data,
      Cache<Integer, Integer> cache, FailurePlan plan, FuzzKeys keySpace) {
    switch (op) {
      case COMPUTE_IF_ABSENT: {
        int value = data.consumeInt();
        cache.asMap().computeIfAbsent(key, k -> {
          plan.call(CacheCallback.MAPPING_FUNCTION);
          return value;
        });
        break;
      }
      case COMPUTE_IF_PRESENT: {
        int value = data.consumeInt();
        boolean remove = data.consumeBoolean();
        cache.asMap().computeIfPresent(key, (k, v) -> {
          plan.call(CacheCallback.MAPPING_FUNCTION);
          return remove ? null : value;
        });
        break;
      }
      case REMOVE_CONDITIONAL: {
        var expected = data.consumeBoolean()
            ? cache.policy().getIfPresentQuietly(key)
            : (Integer) data.consumeInt();
        if ((expected != null) && cache.asMap().remove(key, expected)) {
          assertWithMessage("key %s should be absent after remove(key, value)", key)
              .that(cache.policy().getIfPresentQuietly(key)).isNull();
        }
        break;
      }
      case REPLACE_CONDITIONAL: {
        var expected = data.consumeBoolean()
            ? cache.policy().getIfPresentQuietly(key)
            : (Integer) data.consumeInt();
        if (expected != null) {
          cache.asMap().replace(key, expected, data.consumeInt());
        }
        break;
      }
      case GET_ALL: {
        var keys = keys(data, keySpace);
        var result = cache.getAll(keys, keysToLoad -> {
          plan.call(CacheCallback.MAPPING_FUNCTION);
          var loaded = new HashMap<Integer, Integer>();
          for (Integer k : keysToLoad) {
            if (data.consumeBoolean()) {
              loaded.put(k, data.consumeInt());
            }
          }
          if (data.consumeBoolean()) {
            loaded.put(keySpace.key(data.consumeInt(0, 15)), data.consumeInt());
          }
          return loaded;
        });
        for (var entry : result.entrySet()) {
          assertWithMessage("getAll(%s) returned %s", keys, result)
              .that(keys.contains(entry.getKey()) && (entry.getValue() != null)).isTrue();
        }
        break;
      }
      case PUT_ALL: {
        var map = new HashMap<Integer, Integer>();
        for (Integer k : keys(data, keySpace)) {
          map.put(k, data.consumeInt());
        }
        cache.putAll(map);
        break;
      }
      case INVALIDATE_KEYS: {
        var keys = keys(data, keySpace);
        cache.invalidateAll(keys);
        for (Integer k : keys) {
          assertWithMessage("key %s should be absent after invalidateAll(%s)", k, keys)
              .that(cache.policy().getIfPresentQuietly(k)).isNull();
        }
        break;
      }
      case REMOVE_IF: {
        int modulus = data.consumeInt(1, 4);
        int residue = data.consumeInt(0, modulus - 1);
        cache.asMap().entrySet().removeIf(entry -> {
          plan.call(CacheCallback.MAPPING_FUNCTION);
          return Math.floorMod(entry.getKey() + entry.getValue(), modulus) == residue;
        });
        for (var entry : cache.asMap().entrySet()) {
          assertWithMessage("removeIf left %s", entry)
              .that(Math.floorMod(entry.getKey() + entry.getValue(), modulus))
              .isNotEqualTo(residue);
        }
        break;
      }
      case REPLACE_ALL: {
        int salt = data.consumeInt();
        cache.asMap().replaceAll((k, v) -> {
          plan.call(CacheCallback.MAPPING_FUNCTION);
          return v ^ salt;
        });
        break;
      }
      case ITERATOR_REMOVE: {
        int stride = data.consumeInt(1, 4);
        @Var int index = 0;
        for (var iterator = cache.asMap().keySet().iterator(); iterator.hasNext(); index++) {
          Integer k = iterator.next();
          if (index % stride == 0) {
            iterator.remove();
            assertWithMessage("key %s should be absent after its iterator removed it", k)
                .that(cache.policy().getIfPresentQuietly(k)).isNull();
          }
        }
        break;
      }
      default:
        executePolicy(op, key, data, cache, plan);
        break;
    }
  }

  /** Executes an operation on the cache's policy. */
  private static void executePolicy(Operation op, int key, FuzzedDataProvider data,
      Cache<Integer, Integer> cache, FailurePlan plan) {
    switch (op) {
      case SET_MAXIMUM: {
        long maximum = data.consumeLong(0, 200);
        cache.policy().eviction().ifPresent(eviction -> eviction.setMaximum(maximum));
        break;
      }
      case SET_EXPIRES_AFTER: {
        var duration = fuzzDuration(data);
        var policy = cache.policy();
        policy.expireVariably().ifPresent(expiration ->
            expiration.setExpiresAfter(key, duration));
        policy.expireAfterWrite().ifPresent(expiration -> expiration.setExpiresAfter(duration));
        policy.expireAfterAccess().ifPresent(expiration -> expiration.setExpiresAfter(duration));
        break;
      }
      case VARIABLE_WRITE: {
        var duration = fuzzDuration(data);
        int value = data.consumeInt();
        int mode = data.consumeInt(0, 2);
        boolean remove = data.consumeBoolean();
        cache.policy().expireVariably().ifPresent(expiration ->
            writeVariably(expiration, key, value, duration, mode, remove, plan));
        break;
      }
      case POLICY_SNAPSHOT: {
        int limit = data.consumeInt(0, 20);
        var policy = cache.policy();
        policy.eviction().ifPresent(eviction -> {
          checkSnapshot(eviction.coldest(limit), limit);
          checkSnapshot(eviction.hottest(limit), limit);
        });
        policy.expireAfterWrite().ifPresent(expiration -> {
          checkSnapshot(expiration.oldest(limit), limit);
          checkSnapshot(expiration.youngest(limit), limit);
        });
        policy.expireAfterAccess().ifPresent(expiration -> {
          checkSnapshot(expiration.oldest(limit), limit);
          checkSnapshot(expiration.youngest(limit), limit);
        });
        policy.expireVariably().ifPresent(expiration -> {
          checkSnapshot(expiration.oldest(limit), limit);
          checkSnapshot(expiration.youngest(limit), limit);
        });
        break;
      }
      default:
        throw new IllegalStateException("Unexpected operation: " + op);
    }
  }

  /** Writes the entry with its own duration by put, putIfAbsent, or compute. */
  @SuppressWarnings("CheckReturnValue")
  private static void writeVariably(Policy.VarExpiration<Integer, Integer> expiration, int key,
      int value, Duration duration, int mode, boolean remove, FailurePlan plan) {
    if (mode == 0) {
      expiration.put(key, value, duration);
    } else if (mode == 1) {
      expiration.putIfAbsent(key, value, duration);
    } else {
      expiration.compute(key, (k, v) -> {
        plan.call(CacheCallback.MAPPING_FUNCTION);
        return remove ? null : value;
      }, duration);
    }
  }

  /** Returns the nonempty set of keys that the input selects. */
  private static Set<Integer> keys(FuzzedDataProvider data, FuzzKeys keySpace) {
    var keys = new LinkedHashSet<Integer>();
    int count = data.consumeInt(1, 4);
    for (int i = 0; i < count; i++) {
      keys.add(keySpace.key(data.consumeInt(0, 15)));
    }
    return keys;
  }

  /** Checks that a policy's order snapshot is within its limit and holds no null values. */
  private static void checkSnapshot(Map<Integer, Integer> snapshot, int limit) {
    assertWithMessage("snapshot exceeds its limit of %s", limit)
        .that(snapshot.size()).isAtMost(limit);
    assertWithMessage("snapshot holds a null value")
        .that(snapshot.containsValue(null)).isFalse();
  }

  /** Validates the structural invariants, which calls the weigher, without injecting failures. */
  private static void checkValid(Cache<Integer, Integer> cache, FailurePlan plan) {
    plan.disarmed(() -> assertThat(cache).isValid());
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
    COMPUTE_IF_ABSENT,
    COMPUTE_IF_PRESENT,
    REMOVE_CONDITIONAL,
    REPLACE_CONDITIONAL,
    GET_ALL,
    PUT_ALL,
    INVALIDATE_KEYS,
    REMOVE_IF,
    REPLACE_ALL,
    ITERATOR_REMOVE,
    SET_MAXIMUM,
    SET_EXPIRES_AFTER,
    VARIABLE_WRITE,
    POLICY_SNAPSHOT,
    ADVANCE_TICKER,
    SIZE_CHECK,
    ENTRY_CHECK,
  }
}
