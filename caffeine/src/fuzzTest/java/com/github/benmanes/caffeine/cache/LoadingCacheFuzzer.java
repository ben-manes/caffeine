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

import static com.github.benmanes.caffeine.testing.Nullness.nullRef;
import static java.util.Locale.US;
import static java.util.Objects.requireNonNull;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.jspecify.annotations.Nullable;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.FuzzTest;
import com.github.benmanes.caffeine.cache.FailurePlan.CacheCallback;
import com.github.benmanes.caffeine.cache.FailurePlan.InjectedFailure;
import com.google.errorprone.annotations.Var;

/**
 * A fuzzer for the synchronous and asynchronous loading caches, bounded or not and with or without
 * automatic refresh, loading key by key or in bulk. The cache runs its loads, reloads, maintenance
 * and notifications on an executor that only queues tasks, and the input decides when each queued
 * task runs and when each future that the loader handed out completes, with a value, with null,
 * with a failure, or by cancellation. A single thread then replays orders of completion against
 * reads, writes through the map views, invalidations and the clock that concurrent callers rarely
 * produce.
 * <p>
 * Besides the structural invariants and the callback failures that {@link CacheFuzzer} checks, a
 * reload's outcome must not replace a mapping written after the reload began, a failed reload must
 * leave the mapping in place unless it is evicted, completing a future that a write superseded
 * must leave its successor in place, and a bulk result must hold only requested keys and no null
 * values. Once the clock passes every deadline, maintenance must leave only loads in flight.
 * Once all loads settle, every bulk call must have completed, even if its keys were invalidated.
 */
final class LoadingCacheFuzzer {
  private static final long MAX_DURATION = TimeUnit.MINUTES.toNanos(5);
  private static final Operation[] OPERATIONS = Operation.values();
  private static final Outcome[] OUTCOMES = Outcome.values();
  private static final int KEYS = 8;

  // These tests require the environment variable JAZZER_FUZZ=1 to try new input arguments

  @FuzzTest(maxDuration = "2m")
  void loadingCache(FuzzedDataProvider data) {
    new Harness(data).run();
  }

  /** An input's cache, the tasks and futures it waits on, and the checks over its run. */
  private static final class Harness {
    final List<BulkLoad> bulkLoads = new ArrayList<>();
    final AtomicInteger pendingBulkCalls = new AtomicInteger();
    /** The keys evicted while the last task ran or the last future completed. */
    final Set<Object> evicted = new HashSet<>();
    final List<Pending> pending = new ArrayList<>();
    final List<Runnable> tasks = new ArrayList<>();
    final ErrorTracker errors = new ErrorTracker();
    final @Nullable AsyncLoadingCache<Integer, Integer> asyncCache;
    final @Nullable LoadingCache<Integer, Integer> cache;
    final LocalCache<?, ?> local;
    final FuzzedDataProvider data;
    final FailurePlan plan;
    final FuzzKeys keySpace;
    final AtomicLong ticker;
    final boolean expires;

    /** The reload whose outcome is being delivered, if any. */
    @Nullable Delivery delivery;
    /** The first violation that a callback which a future ran recorded, if any. */
    @Nullable String violation;
    @Var int nextValue = 1_000_000;

    @SuppressWarnings("IfChainToSwitch")
    Harness(FuzzedDataProvider data) {
      this.data = data;
      ticker = new AtomicLong(data.consumeLong(0, Long.MAX_VALUE));
      plan = new FailurePlan(data);
      keySpace = data.pickValue(FuzzKeys.values());

      var builder = Caffeine.newBuilder().ticker(ticker::get).executor(this::enqueue);

      // Fuzz automatic refresh; without it, eviction, or expiration the cache is unbounded
      if (data.consumeBoolean()) {
        builder.refreshAfterWrite(Duration.ofNanos(data.consumeLong(1, MAX_DURATION)));
      }

      // Fuzz eviction: disabled, size-based, or weight-based
      int evictionMode = data.consumeInt(0, 2);
      if (evictionMode == 1) {
        builder.maximumSize(data.consumeInt(0, 10));
      } else if (evictionMode == 2) {
        builder.maximumWeight(data.consumeInt(0, 40));
        int maxWeight = data.consumeInt(0, 5);
        builder.weigher((Integer key, Integer value) -> {
          plan.call(CacheCallback.WEIGHER);
          return Math.floorMod(value, maxWeight + 1);
        });
      }

      // Fuzz expiration: fixed write, fixed access, variable, or none
      int expiryMode = data.consumeInt(0, 3);
      expires = (expiryMode != 0);
      if (expiryMode == 1) {
        builder.expireAfterWrite(Duration.ofNanos(data.consumeLong(0, MAX_DURATION)));
      } else if (expiryMode == 2) {
        builder.expireAfterAccess(Duration.ofNanos(data.consumeLong(0, MAX_DURATION)));
      } else if (expiryMode == 3) {
        long createNanos = data.consumeLong(0, MAX_DURATION);
        long updateNanos = data.consumeLong(0, MAX_DURATION);
        long readNanos = data.consumeLong(0, MAX_DURATION);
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

      builder.evictionListener((key, value, cause) -> {
        if (key != null) {
          evicted.add(key);
        }
        plan.call(CacheCallback.EVICTION_LISTENER);
      });
      if (data.consumeBoolean()) {
        builder.removalListener((key, value, cause) -> plan.call(CacheCallback.REMOVAL_LISTENER));
      }

      var loader = data.consumeBoolean() ? new BulkLoader() : new Loader();
      if (data.consumeBoolean()) {
        AsyncLoadingCache<Integer, Integer> built = builder.buildAsync(loader);
        local = ((LocalAsyncCache<?, ?>) built).cache();
        asyncCache = built;
        cache = null;
      } else {
        LoadingCache<Integer, Integer> built = builder.build(loader);
        local = ((LocalManualCache<?, ?>) built).cache();
        asyncCache = null;
        cache = built;
      }
    }

    void run() {
      int operations = data.consumeInt(0, 300);
      for (int i = 0; i < operations; i++) {
        var op = OPERATIONS[data.consumeInt(0, OPERATIONS.length - 1)];
        int failures = plan.failures();
        perform(op);
        if (plan.failures() != failures) {
          checkValid();
        }
        checkViolations();
      }

      drainTasks();
      if (expires) {
        checkExpired();
      }
      settle();
      checkViolations();
      errors.assertEmpty();
    }

    /** Executes a single fuzzed operation against the cache. */
    @SuppressWarnings({"CheckReturnValue", "FutureReturnValueIgnored"})
    void perform(Operation op) {
      int key = keySpace.key(data.consumeInt(0, KEYS - 1));
      try {
        switch (op) {
          case GET:
            if (asyncCache == null) {
              requireNonNull(cache).get(key);
            } else {
              asyncCache.get(key);
            }
            break;
          case GET_IF_PRESENT:
            if (asyncCache == null) {
              requireNonNull(cache).getIfPresent(key);
            } else {
              asyncCache.getIfPresent(key);
            }
            break;
          case PUT:
            if (asyncCache == null) {
              requireNonNull(cache).put(key, nextValue());
            } else {
              asyncCache.put(key, data.consumeBoolean()
                  ? CompletableFuture.completedFuture(nextValue())
                  : awaitCompletion(key, Kind.WRITE, /* start= */ null));
            }
            break;
          case INVALIDATE:
            synchronous().invalidate(key);
            break;
          case INVALIDATE_ALL:
            synchronous().invalidateAll();
            break;
          case REFRESH:
            synchronous().refresh(key);
            break;
          case CLEAN_UP:
            synchronous().cleanUp();
            break;
          case ADVANCE_TICKER:
            ticker.addAndGet(data.consumeLong(0, MAX_DURATION));
            break;
          case RUN_TASK:
            runTask(data.consumeInt(0, Math.max(0, tasks.size() - 1)));
            break;
          case COMPLETE:
            complete();
            break;
          case VALIDATE:
            checkValid();
            break;
          default:
            performBulkOrView(op, key);
            break;
        }
      } catch (RuntimeException e) {
        if (!InjectedFailure.isPassedOn(e)) {
          errors.record(op, key, e);
        }
      }
    }

    /** Executes a bulk operation or a write through a map view. */
    void performBulkOrView(Operation op, int key) {
      switch (op) {
        case GET_ALL: {
          var keys = keys();
          if (asyncCache == null) {
            checkBulkResult(keys, requireNonNull(cache).getAll(keys));
          } else {
            trackBulkResult(keys, asyncCache.getAll(keys));
          }
          break;
        }
        case REFRESH_ALL: {
          var keys = keys();
          trackBulkResult(keys, synchronous().refreshAll(keys));
          break;
        }
        case MAP_COMPUTE:
          computeMapping(key);
          break;
        case MAP_PUT_IF_ABSENT:
          if (asyncCache == null) {
            requireNonNull(cache).asMap().putIfAbsent(key, nextValue());
          } else {
            asyncCache.asMap().putIfAbsent(key, newFuture(key));
          }
          break;
        case MAP_REPLACE:
          if (asyncCache == null) {
            requireNonNull(cache).asMap().replace(key, nextValue());
          } else {
            asyncCache.asMap().replace(key, newFuture(key));
          }
          break;
        case MAP_REMOVE_CONDITIONAL: {
          var current = local.getIfPresentQuietly(key);
          if (current == null) {
            break;
          } else if (asyncCache == null) {
            requireNonNull(cache).asMap().remove(key, current);
          } else {
            asyncCache.asMap().remove(key, current);
          }
          break;
        }
        case COMPLETE_BULK:
          if (!bulkLoads.isEmpty()) {
            var load = bulkLoads.remove(data.consumeInt(0, bulkLoads.size() - 1));
            completeBulk(load, OUTCOMES[data.consumeInt(0, OUTCOMES.length - 1)]);
          }
          break;
        default:
          throw new IllegalStateException("Unexpected operation: " + op);
      }
    }

    /** Returns the synchronous view, which none of the operations that use it block on. */
    LoadingCache<Integer, Integer> synchronous() {
      return (asyncCache == null) ? requireNonNull(cache) : asyncCache.synchronous();
    }

    /** Queues the cache's task, unless the plan fails this call. */
    void enqueue(Runnable task) {
      plan.call(CacheCallback.EXECUTOR);
      tasks.add(task);
    }

    /** Queues the loader's task, unless the plan fails this call as the loader's failure. */
    void enqueueForLoader(Runnable task) {
      plan.call(CacheCallback.LOADER);
      tasks.add(task);
    }

    /** Runs the queued task at the index, then checks the reload it delivered, if any. */
    void runTask(int index) {
      if (tasks.isEmpty()) {
        return;
      }
      evicted.clear();
      tasks.remove(index).run();
      endDelivery();
    }

    /** Runs the queued tasks, including any that they queue, until none remain. */
    void drainTasks() {
      for (int i = 0; !tasks.isEmpty(); i++) {
        if (i == 100_000) {
          throw new AssertionError("The executor's queue never drained: " + tasks.size());
        }
        runTask(0);
      }
    }

    /** Completes the pending future that the input selects, as the input decides. */
    void complete() {
      if (!pending.isEmpty()) {
        var completion = pending.remove(data.consumeInt(0, pending.size() - 1));
        complete(completion, OUTCOMES[data.consumeInt(0, OUTCOMES.length - 1)]);
      }
    }

    /**
     * Completes the future with the outcome, checking a reload's effect on its mapping, or, for an
     * async cache's load or write that another write superseded, that the successor remains.
     */
    void complete(Pending completion, Outcome outcome) {
      var result = (outcome == Outcome.VALUE) ? nextValue() : null;
      var future = requireNonNull(completion.future);
      var successor = ((asyncCache == null) || (completion.kind == Kind.RELOAD))
          ? null : mapping(completion.key);
      int failures = plan.failures();
      evicted.clear();
      if (completion.kind == Kind.RELOAD) {
        beginDelivery(completion, outcome, result);
      }
      switch (outcome) {
        case FAILURE:
          future.completeExceptionally(new InjectedFailure(CacheCallback.LOADER));
          break;
        case CANCELLED:
          future.cancel(/* mayInterruptIfRunning= */ false);
          break;
        default:
          future.complete((result == null) ? nullRef() : result);
          break;
      }
      endDelivery();
      if ((successor != null) && (successor != future)) {
        checkSuccessor(completion.key, successor, failures);
      }
    }

    /** Checks that completing a superseded future left its successor in place. */
    void checkSuccessor(int key, Object successor, int failures) {
      Object after = mapping(key);
      if ((after != successor) && !((after == null) && evicted.contains(key))
          && (plan.failures() == failures)) {
        throw new AssertionError(String.format(US, "Completing a superseded future of key %d "
            + "turned its successor, %s, into %s", key, describe(successor), describe(after)));
      }
    }

    /** Returns a completed future or one that the input completes later. */
    CompletableFuture<Integer> newFuture(int key) {
      return data.consumeBoolean()
          ? CompletableFuture.completedFuture(nextValue())
          : awaitCompletion(key, Kind.WRITE, /* start= */ null);
    }

    /** Computes the mapping, which may remove, keep, or replace it, failing as the plan says. */
    @SuppressWarnings("CheckReturnValue")
    void computeMapping(int key) {
      int choice = data.consumeInt(0, 2);
      if (asyncCache == null) {
        requireNonNull(cache).asMap().compute(key, (k, value) -> {
          plan.call(CacheCallback.MAPPING_FUNCTION);
          return (choice == 0) ? null : (choice == 1) ? value : nextValue();
        });
      } else {
        asyncCache.asMap().compute(key, (k, future) -> {
          plan.call(CacheCallback.MAPPING_FUNCTION);
          return (choice == 0) ? null : (choice == 1) ? future : newFuture(k);
        });
      }
    }

    /** Returns a future for the key that the input completes later. */
    CompletableFuture<Integer> awaitCompletion(int key, Kind kind, @Nullable Object start) {
      var future = new CompletableFuture<Integer>();
      pending.add(new Pending(future, key, kind, start));
      return future;
    }

    /** Records the mapping before a reload's outcome takes effect. */
    void beginDelivery(Pending reload, Outcome outcome, @Nullable Integer result) {
      delivery = new Delivery(reload, mapping(reload.key),
          outcome, result, plan.failures());
    }

    /** Checks the reload whose outcome just took effect, if any. */
    void endDelivery() {
      var current = delivery;
      if (current != null) {
        delivery = null;
        checkDelivery(current);
      }
    }

    /**
     * Checks the mapping after a reload's outcome took effect. A reload commits only when the
     * mapping is still the one it began from: it may then replace it with its value or remove it
     * for a null, but it must otherwise leave the mapping as it was, unless the mapping was
     * evicted meanwhile. An injected failure while the outcome took effect may change it.
     */
    void checkDelivery(Delivery current) {
      Object before = current.before;
      Object after = mapping(current.reload.key);
      if ((before == null) || (after == before)
          || ((after == null) && evicted.contains(current.reload.key))
          || (plan.failures() != current.failures)) {
        return;
      }
      boolean committable = (before == current.reload.start);
      boolean committed = committable && ((current.outcome == Outcome.VALUE)
          ? holds(after, requireNonNull(current.result))
          : ((current.outcome == Outcome.NULL) && (after == null)));
      if (!committed) {
        throw new AssertionError(String.format(US, "A reload of key %d with outcome %s turned %s "
            + "into %s (began from it: %s)", current.reload.key, current.outcome,
            describe(before), describe(after), committable));
      }
    }

    /** Completes every pending future with a value, then validates the settled cache. */
    void settle() {
      for (int i = 0; !pending.isEmpty(); i++) {
        if (i == 10_000) {
          throw new AssertionError("The loads never settled: " + pending.size());
        }
        int last = pending.size() - 1;
        complete(pending.remove(last), Outcome.VALUE);
        drainTasks();
      }
      for (int i = 0; !bulkLoads.isEmpty(); i++) {
        if (i == 10_000) {
          throw new AssertionError("The bulk loads never settled: " + bulkLoads.size());
        }
        int last = bulkLoads.size() - 1;
        completeBulk(bulkLoads.remove(last), Outcome.VALUE);
        drainTasks();
      }
      if (pendingBulkCalls.get() != 0) {
        throw new AssertionError("Bulk calls still waiting after all loads settled: "
            + pendingBulkCalls);
      }
      if (asyncCache == null) {
        plan.disarmed(() -> CacheSubject.assertThat(requireNonNull(cache)).isValid());
      } else {
        plan.disarmed(() -> AsyncCacheSubject.assertThat(asyncCache).isValid());
      }
    }

    /**
     * Returns the key's mapping, including one that has expired but is not yet removed, as a value
     * that a reload installs can be.
     */
    @Nullable Object mapping(int key) {
      if (local instanceof UnboundedLocalCache<?, ?>) {
        return ((UnboundedLocalCache<?, ?>) local).data.get(key);
      }
      var bounded = (BoundedLocalCache<?, ?>) local;
      var node = bounded.data.get(bounded.nodeFactory.newLookupKey(key));
      return ((node == null) || !node.isAlive()) ? null : node.getValue();
    }

    /** Checks that once the clock passes every deadline, only in-flight loads remain. */
    void checkExpired() {
      ticker.addAndGet(TimeUnit.DAYS.toNanos(1));
      checkValid();
      for (var node : ((BoundedLocalCache<?, ?>) local).data.values()) {
        Object value = node.getValue();
        if (!(value instanceof CompletableFuture<?>) || ((CompletableFuture<?>) value).isDone()) {
          throw new AssertionError(String.format(US,
              "Key %s outlived every deadline with %s", node.getKey(), describe(value)));
        }
      }
    }

    /**
     * Validates the structural invariants, which calls the weigher, without injecting failures.
     * Loads and refreshes may still be in flight.
     */
    void checkValid() {
      if (asyncCache == null) {
        plan.disarmed(() -> CacheSubject.assertThat(requireNonNull(cache)).isValidInFlight());
      } else {
        plan.disarmed(() -> AsyncCacheSubject.assertThat(asyncCache).isValidInFlight());
      }
    }

    Integer nextValue() {
      return nextValue++;
    }

    /** Returns the nonempty set of keys that the input selects. */
    Set<Integer> keys() {
      int mask = data.consumeInt(1, (1 << KEYS) - 1);
      var keys = new LinkedHashSet<Integer>();
      for (int key = 0; key < KEYS; key++) {
        if ((mask & (1 << key)) != 0) {
          keys.add(keySpace.key(key));
        }
      }
      return keys;
    }

    /** Tracks the caller's future even if the cache no longer holds any of its mappings. */
    void trackBulkResult(Set<Integer> keys, CompletionStage<Map<Integer, Integer>> future) {
      pendingBulkCalls.incrementAndGet();
      future.whenComplete((result, error) -> {
        pendingBulkCalls.decrementAndGet();
        if (result != null) {
          checkBulkResult(keys, result);
        }
      });
    }

    /** Records a bulk result that holds a key not requested or a null value. */
    void checkBulkResult(Set<Integer> keys, Map<Integer, Integer> result) {
      for (var entry : result.entrySet()) {
        if ((violation == null)
            && (!keys.contains(entry.getKey()) || (entry.getValue() == null))) {
          violation = String.format(US, "A bulk result for %s was %s", keys, result);
          return;
        }
      }
    }

    /** Fails if a callback that a future ran recorded a violation. */
    void checkViolations() {
      if (violation != null) {
        throw new AssertionError(violation);
      }
    }

    /**
     * Completes the bulk load with the outcome, checking that a completed future which a write put
     * in place of a key's proxy remains.
     */
    void completeBulk(BulkLoad load, Outcome outcome) {
      var successors = new HashMap<Integer, Object>();
      for (Integer key : load.keys) {
        var mapping = mapping(key);
        if ((mapping instanceof CompletableFuture<?>)
            && ((CompletableFuture<?>) mapping).isDone()) {
          successors.put(key, mapping);
        }
      }
      int failures = plan.failures();
      evicted.clear();
      switch (outcome) {
        case FAILURE:
          load.future.completeExceptionally(new InjectedFailure(CacheCallback.LOADER));
          break;
        case CANCELLED:
          load.future.cancel(/* mayInterruptIfRunning= */ false);
          break;
        default:
          load.future.complete(results(load.keys, outcome));
          break;
      }
      successors.forEach((key, successor) -> checkSuccessor(key, successor, failures));
    }

    /**
     * Returns values for the keys that the input selects, and maybe for a key that was not
     * requested, or no values for a null outcome. A key left out means that it has no value.
     */
    Map<Integer, Integer> results(Set<? extends Integer> keys, Outcome outcome) {
      var results = new LinkedHashMap<Integer, Integer>();
      if (outcome == Outcome.VALUE) {
        for (Integer key : keys) {
          if (data.consumeBoolean()) {
            results.put(key, nextValue());
          }
        }
        if (data.consumeBoolean()) {
          results.put(keySpace.key(data.consumeInt(0, KEYS - 1)), nextValue());
        }
      }
      return results;
    }

    /** A loader whose outcomes the input chooses, and whose futures it completes in any order. */
    class Loader implements CacheLoader<Integer, Integer> {
      @Override public Integer load(Integer key) {
        var outcome = OUTCOMES[data.consumeInt(0, OUTCOMES.length - 1)];
        return produce(outcome, (outcome == Outcome.VALUE) ? nextValue() : null);
      }
      @Override public CompletableFuture<Integer> asyncLoad(Integer key, Executor executor) {
        return supply(key, Kind.LOAD, /* start= */ null);
      }
      @Override public CompletableFuture<Integer> asyncReload(
          Integer key, Integer oldValue, Executor executor) {
        return supply(key, Kind.RELOAD, mapping(key));
      }

      /**
       * Fails now, returns a future that the input completes, or queues a task, on the loader's
       * own executor so that a failure to queue it counts as the loader's.
       */
      CompletableFuture<Integer> supply(int key, Kind kind, @Nullable Object start) {
        int mode = data.consumeInt(0, 2);
        if (mode == 0) {
          throw new InjectedFailure(CacheCallback.LOADER);
        } else if (mode == 1) {
          return awaitCompletion(key, kind, start);
        }
        var task = new Pending(/* future= */ null, key, kind, start);
        return CompletableFuture.supplyAsync(() -> {
          var outcome = OUTCOMES[data.consumeInt(0, OUTCOMES.length - 1)];
          var result = (outcome == Outcome.VALUE) ? nextValue() : null;
          if (kind == Kind.RELOAD) {
            beginDelivery(task, outcome, result);
          }
          return produce(outcome, result);
        }, Harness.this::enqueueForLoader);
      }
    }

    /** A loader that also loads in bulk, which the cache then prefers to loading key by key. */
    final class BulkLoader extends Loader {
      @Override public Map<Integer, Integer> loadAll(Set<? extends Integer> keys) {
        var outcome = OUTCOMES[data.consumeInt(0, OUTCOMES.length - 1)];
        if ((outcome == Outcome.FAILURE) || (outcome == Outcome.CANCELLED)) {
          throw new InjectedFailure(CacheCallback.LOADER);
        }
        return results(keys, outcome);
      }
      @Override public CompletableFuture<Map<Integer, Integer>> asyncLoadAll(
          Set<? extends Integer> keys, Executor executor) {
        int mode = data.consumeInt(0, 2);
        if (mode == 0) {
          throw new InjectedFailure(CacheCallback.LOADER);
        } else if (mode == 1) {
          var load = new BulkLoad(Set.copyOf(keys));
          bulkLoads.add(load);
          return load.future;
        }
        return CompletableFuture.supplyAsync(
            () -> loadAll(keys), Harness.this::enqueueForLoader);
      }
    }
  }

  /** Returns the outcome's value, or throws its failure, as a task does for a cancellation. */
  static Integer produce(Outcome outcome, @Nullable Integer result) {
    if ((outcome == Outcome.FAILURE) || (outcome == Outcome.CANCELLED)) {
      throw new InjectedFailure(CacheCallback.LOADER);
    }
    return (result == null) ? nullRef() : result;
  }

  /** Returns whether the mapping is the value, or a future completed with it. */
  static boolean holds(@Nullable Object mapping, Integer value) {
    if (mapping instanceof CompletableFuture<?>) {
      var future = (CompletableFuture<?>) mapping;
      return future.isDone() && !future.isCompletedExceptionally()
          && Objects.equals(future.getNow(null), value);
    }
    return value.equals(mapping);
  }

  /** Returns a mapping's description, which shows a future's state. */
  static String describe(@Nullable Object mapping) {
    if (mapping instanceof CompletableFuture<?>) {
      var future = (CompletableFuture<?>) mapping;
      if (!future.isDone()) {
        return "an in-flight future";
      } else if (future.isCompletedExceptionally()) {
        return "a failed future";
      }
      return "a future of " + future.getNow(null);
    }
    return String.valueOf(mapping);
  }

  /** A bulk load whose future the input completes. */
  static final class BulkLoad {
    final CompletableFuture<Map<Integer, Integer>> future = new CompletableFuture<>();
    final Set<Integer> keys;

    BulkLoad(Set<Integer> keys) {
      this.keys = keys;
    }
  }

  /** A load, reload or write that the input completes, by its future or by running its task. */
  static final class Pending {
    final @Nullable CompletableFuture<Integer> future;
    /** The mapping when a reload began, which its outcome may replace. */
    final @Nullable Object start;
    final Kind kind;
    final int key;

    Pending(@Nullable CompletableFuture<Integer> future,
        int key, Kind kind, @Nullable Object start) {
      this.future = future;
      this.start = start;
      this.kind = kind;
      this.key = key;
    }
  }

  /** A reload's outcome taking effect, with the mapping just before it. */
  static final class Delivery {
    final @Nullable Integer result;
    final @Nullable Object before;
    final Outcome outcome;
    final Pending reload;
    final int failures;

    Delivery(Pending reload, @Nullable Object before,
        Outcome outcome, @Nullable Integer result, int failures) {
      this.failures = failures;
      this.outcome = outcome;
      this.reload = reload;
      this.before = before;
      this.result = result;
    }
  }

  enum Kind { LOAD, RELOAD, WRITE }

  enum Outcome { VALUE, NULL, FAILURE, CANCELLED }

  private enum Operation {
    GET,
    GET_IF_PRESENT,
    PUT,
    INVALIDATE,
    INVALIDATE_ALL,
    REFRESH,
    CLEAN_UP,
    ADVANCE_TICKER,
    RUN_TASK,
    COMPLETE,
    GET_ALL,
    REFRESH_ALL,
    COMPLETE_BULK,
    MAP_COMPUTE,
    MAP_PUT_IF_ABSENT,
    MAP_REPLACE,
    MAP_REMOVE_CONDITIONAL,
    VALIDATE,
  }
}
