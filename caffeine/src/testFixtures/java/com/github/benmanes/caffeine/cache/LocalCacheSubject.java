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

import static com.github.benmanes.caffeine.cache.BLCHeader.DrainStatusRef.IDLE;
import static com.github.benmanes.caffeine.cache.ClimberInvariants.assertInvariants;
import static com.github.benmanes.caffeine.cache.LinkedDequeSubject.deque;
import static com.github.benmanes.caffeine.cache.WindowClimber.DensityClimber.DENSITY_THRESHOLD;
import static com.github.benmanes.caffeine.cache.WindowClimber.DensityClimber.SAMPLE_MULTIPLIER;
import static com.github.benmanes.caffeine.cache.WindowClimber.ReactiveClimber.SLOW_ADAPT_RATIO_CAP;
import static com.github.benmanes.caffeine.cache.WindowClimber.ReactiveClimber.SLOW_ADAPT_THRESHOLD;
import static com.github.benmanes.caffeine.cache.WindowClimber.Step.STEP_PERCENT;
import static com.github.benmanes.caffeine.testing.Awaits.await;
import static com.github.benmanes.caffeine.testing.MapSubject.map;
import static com.google.common.truth.Fact.simpleFact;
import static com.google.common.truth.Truth.assertThat;
import static java.util.Objects.requireNonNull;

import java.lang.ref.Reference;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;

import com.github.benmanes.caffeine.cache.Async.AsyncWeigher;
import com.github.benmanes.caffeine.cache.GuavaCacheFromContext.GuavaCache;
import com.github.benmanes.caffeine.cache.LocalAsyncCache.AbstractCacheView;
import com.github.benmanes.caffeine.cache.LocalAsyncCache.AsMapView;
import com.github.benmanes.caffeine.cache.References.WeakKeyEqualsReference;
import com.github.benmanes.caffeine.cache.References.WeakKeyReference;
import com.github.benmanes.caffeine.cache.TimerWheel.Sentinel;
import com.github.benmanes.caffeine.cache.Weighers.SkippedWeigher;
import com.github.benmanes.caffeine.cache.stats.StatsCounter;
import com.google.common.truth.FailureMetadata;
import com.google.common.truth.Subject;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.errorprone.annotations.Var;

/**
 * Propositions for {@link LocalCache}-based subjects.
 *
 * @author ben.manes@gmail.com (Ben Manes)
 */
@SuppressWarnings("GuardedBy")
public final class LocalCacheSubject extends Subject {
  private static final int NO_QUEUE_TYPE = -1;

  private final Object actual;

  /** Whether loads and refreshes may still be in flight. */
  private final boolean allowInFlight;

  private LocalCacheSubject(FailureMetadata metadata, @Nullable Object subject) {
    this(metadata, subject, /* allowInFlight= */ false);
  }

  private LocalCacheSubject(FailureMetadata metadata,
      @Nullable Object subject, boolean allowInFlight) {
    super(metadata, subject);
    this.actual = requireNonNull(subject);
    this.allowInFlight = allowInFlight;
  }

  public static Factory<LocalCacheSubject, AsyncCache<?, ?>> asyncLocal() {
    return LocalCacheSubject::new;
  }

  /** Returns the factory for an async cache whose loads and refreshes may be in flight. */
  public static Factory<LocalCacheSubject, AsyncCache<?, ?>> asyncLocalInFlight() {
    return (metadata, subject) ->
        new LocalCacheSubject(metadata, subject, /* allowInFlight= */ true);
  }

  public static Factory<LocalCacheSubject, Cache<?, ?>> syncLocal() {
    return LocalCacheSubject::new;
  }

  /** Returns the factory for a cache whose refreshes may be in flight. */
  public static Factory<LocalCacheSubject, Cache<?, ?>> syncLocalInFlight() {
    return (metadata, subject) ->
        new LocalCacheSubject(metadata, subject, /* allowInFlight= */ true);
  }

  public static Factory<LocalCacheSubject, Map<?, ?>> mapLocal() {
    return LocalCacheSubject::new;
  }

  public void isValid() {
    var cache = localCache();
    if (cache instanceof BoundedLocalCache<?, ?>) {
      checkBounded((BoundedLocalCache<?, ?>) cache);
    } else if (cache instanceof UnboundedLocalCache<?, ?>) {
      checkUnbounded((UnboundedLocalCache<?, ?>) cache);
    } else if (!(actual instanceof GuavaCache<?, ?>)) {
      failWithActual(simpleFact("expected a Caffeine or Guava cache"));
    }
  }

  @SuppressWarnings({"IfChainToSwitch", "PMD.ReturnEmptyCollectionRatherThanNull"})
  private @Nullable LocalCache<?, ?> localCache() {
    if (actual instanceof LocalCache<?, ?>) {
      return (LocalCache<?, ?>) actual;
    } else if (actual instanceof LocalManualCache<?, ?>) {
      return ((LocalManualCache<?, ?>) actual).cache();
    } else if (actual instanceof LocalAsyncCache<?, ?>) {
      return ((LocalAsyncCache<?, ?>) actual).cache();
    } else if (actual instanceof AbstractCacheView<?, ?>) {
      return ((AbstractCacheView<?, ?>) actual).asyncCache().cache();
    } else if (actual instanceof AsMapView<?, ?>) {
      return ((AsMapView<?, ?>) actual).delegate;
    }
    return null;
  }

  private static void checkStats(LocalCache<?, ?> cache) {
    if (cache.isRecordingStats()) {
      assertThat(cache.statsTicker()).isSameInstanceAs(Ticker.systemTicker());
      assertThat(cache.statsCounter()).isNotSameInstanceAs(StatsCounter.disabledStatsCounter());
    } else {
      assertThat(cache.statsTicker()).isSameInstanceAs(Ticker.disabledTicker());
      assertThat(cache.statsCounter()).isSameInstanceAs(StatsCounter.disabledStatsCounter());
    }
  }

  /* --------------- Bounded --------------- */

  private <K, V> void checkBounded(BoundedLocalCache<K, V> bounded) {
    drain(bounded);
    checkReadBuffer(bounded);

    checkCache(bounded);
    checkStats(bounded);
    checkTimerWheel(bounded);
    checkEvictionDeque(bounded);
  }

  private <K, V> void drain(BoundedLocalCache<K, V> bounded) {
    @Var long adjustment = 0;
    for (;;) {
      bounded.cleanUp();

      if (!bounded.writeBuffer.isEmpty()) {
        continue; // additional writes to drain
      } else if (bounded.evicts() && (bounded.climber().adjustment() != adjustment)) {
        adjustment = bounded.climber().adjustment();
        continue; // finish climbing
      } else if (bounded.drainStatusOpaque() != IDLE) {
        continue; // finish a re-armed cycle, e.g. a capped expiration backlog
      }
      break;
    }

    check("writeBuffer").withMessage("writeBuffer not empty after drain")
        .that(bounded.writeBuffer.isEmpty()).isTrue();
    // A queued maintenance task can start as soon as we observe IDLE
    if (bounded.drainStatusOpaque() != IDLE) {
      await().pollInSameThread().untilAsserted(() ->
          check("drainStatus").that(bounded.drainStatusOpaque()).isEqualTo(IDLE));
    }
  }

  private static <K, V> void checkReadBuffer(BoundedLocalCache<K, V> bounded) {
    if (!tryDrainBuffers(bounded)) {
      await().pollInSameThread().until(() -> tryDrainBuffers(bounded));
    }
  }

  private static <K, V> boolean tryDrainBuffers(BoundedLocalCache<K, V> bounded) {
    bounded.cleanUp();
    var buffer = bounded.readBuffer;
    return (buffer.size() == 0) && (buffer.reads() == buffer.writes());
  }

  private <K, V> void checkCache(BoundedLocalCache<K, V> bounded) {
    @Var long remainingNanos = TimeUnit.SECONDS.toNanos(5);
    for (;;) {
      long end = System.nanoTime() + remainingNanos;
      try {
        if (bounded.evictionLock.tryLock(remainingNanos, TimeUnit.NANOSECONDS)) {
          try {
            maintain(bounded);
          } finally {
            bounded.evictionLock.unlock();
            bounded.rescheduleCleanUpIfIncomplete();
          }
        } else {
          failWithActual("Maintenance lock cannot be acquired", bounded.evictionLock);
        }
        break;
      } catch (InterruptedException ignored) {
        remainingNanos = end - System.nanoTime();
      }
    }

    checkRefreshes(bounded.refreshes);
    if (bounded.evicts()) {
      var lock = bounded.evictionLock;
      lock.lock();
      try {
        maintain(bounded);
        check("weightedSize()").that(bounded.weightedSize()).isAtMost(bounded.maximum());
        check("windowWeightedSize()").that(bounded.windowWeightedSize())
            .isAtMost(bounded.windowMaximum());
        check("mainProtectedWeightedSize()").that(bounded.mainProtectedWeightedSize())
            .isAtMost(bounded.mainProtectedMaximum());
        checkFrequencySketch(bounded);
        checkHillClimber(bounded);
      } finally {
        lock.unlock();
        bounded.rescheduleCleanUpIfIncomplete();
      }
    }

    if (bounded.isEmpty()) {
      check("bounded").about(map()).that(bounded).isExhaustivelyEmpty();
    }

    // Validate each node still mapped in the data store. A weakly consistent view may yield a node
    // that inline maintenance reaped mid-scan (e.g. a weak key collected during validation drains a
    // node); its mapping is gone, so skip it. A node genuinely stuck in the map (a leak) stays
    // mapped under its key reference and is still checked, so a real zombie is not masked.
    for (var entry : bounded.data.entrySet()) {
      if (bounded.data.get(entry.getKey()) == entry.getValue()) {
        checkNode(bounded, entry.getValue());
      }
    }
  }

  /**
   * Runs the maintenance pass that a thread taking the eviction lock owes the cache, which the
   * caller follows with a reschedule once it releases the lock, as the cache's own lock holders do.
   * A maintenance task that finds a thread waiting for the lock defers to it, and a write whose
   * submission lost the lock to the holder waits for later activity, so a holder that only reads
   * would strand both.
   */
  private static void maintain(BoundedLocalCache<?, ?> bounded) {
    bounded.cleanUp();
  }

  private <K, V> void checkFrequencySketch(BoundedLocalCache<K, V> bounded) {
    var sketch = bounded.frequencySketch();
    if (sketch.isNotInitialized()) {
      return;
    }
    check("sketch.size").that(sketch.size).isAtLeast(0);
    check("sketch.table").that(sketch.table).isNotNull();
    check("sketch.sampleSize").that(sketch.sampleSize).isAtLeast(10);
    check("sketch.size").that(sketch.size).isLessThan(sketch.sampleSize);
    check("sketch.blockShift").that(sketch.blockShift)
        .isEqualTo(Integer.numberOfLeadingZeros((sketch.table.length >>> 3) - 1));
  }

  @SuppressWarnings("MathClampDouble")
  private <K, V> void checkHillClimber(BoundedLocalCache<K, V> bounded) {
    assertInvariants(bounded.climber(), bounded.maximum());
    if (bounded.frequencySketch().isNotInitialized()) {
      return;
    }
    long requestCount = bounded.climber().sample.hits + bounded.climber().sample.misses;
    @Var long effectiveSampleSize = bounded.frequencySketch().sampleSize;
    long maximum = bounded.maximum();
    // Mirror the adaptive sample-period gate in WindowClimber#determineAdjustment
    if (maximum > DENSITY_THRESHOLD) {
      // Large caches run the density climber on a short period, capped by the sketch's own
      // entry-denominated sample (mirrors determineAdjustment's saturated multiply)
      @Var long period = SAMPLE_MULTIPLIER * maximum;
      if ((period / SAMPLE_MULTIPLIER) != maximum) {
        period = Long.MAX_VALUE;
      }
      effectiveSampleSize = Math.min(period, bounded.frequencySketch().sampleSize);
    } else if ((maximum > 0) && (maximum <= SLOW_ADAPT_THRESHOLD)) {
      double initialStep = STEP_PERCENT * maximum;
      double magnitude = Math.max(
          initialStep / SLOW_ADAPT_RATIO_CAP,
          Math.abs(bounded.climber().tier.step.size));
      double ratio = Math.max(1.0, Math.min(
          SLOW_ADAPT_RATIO_CAP, initialStep / magnitude));
      effectiveSampleSize = (long) (effectiveSampleSize * ratio);
    }
    // Medium caches keep the sketch's standard period (effectiveSampleSize unchanged)
    check("sample.requestCount").that(requestCount).isLessThan(effectiveSampleSize);
  }

  private <K, V> void checkTimerWheel(BoundedLocalCache<K, V> bounded) {
    if (!bounded.expiresVariable()) {
      return;
    } else if (!doesTimerWheelMatch(bounded)) {
      await().pollInSameThread().until(() -> doesTimerWheelMatch(bounded));
    }

    var seen = Collections.newSetFromMap(new IdentityHashMap<>(bounded.size()));
    var wheel = bounded.timerWheel().wheel;
    for (Node<K, V>[] bucket : wheel) {
      for (Node<K, V> sentinel : bucket) {
        check("first").that(sentinel).isInstanceOf(Sentinel.class);
        check("previousInVariableOrder")
            .that(sentinel.getPreviousInVariableOrder().getNextInVariableOrder())
            .isSameInstanceAs(sentinel);
        check("nextInVariableOrder")
            .that(sentinel.getNextInVariableOrder().getPreviousInVariableOrder())
            .isSameInstanceAs(sentinel);

        // Variable expiry updates the timestamp via CAS and enqueues the reschedule through the
        // lossy read buffer, so a dropped reschedule leaves the node in its previous bucket while
        // variableTime moves on. The user's Expiry can return arbitrarily larger or smaller
        // durations, so the bucket can drift to either a higher or lower level than the current
        // variableTime would imply. When a read shortens the duration but its reschedule is
        // dropped, the node lingers in a higher bucket while time advances past its variableTime,
        // so it can appear arbitrarily stale until the next read evicts it or the wheel cycles to
        // its bucket. The wheel self-corrects on advance(), so neither the bucket placement nor how
        // stale a node appears relative to the current time are valid structural invariants here;
        // only the linkage and the node count are checked.
        @Var var node = sentinel.getNextInVariableOrder();
        while (node != sentinel) {
          var next = node.getNextInVariableOrder();
          var prev = node.getPreviousInVariableOrder();
          check("loopDetected").that(seen.add(node)).isTrue();
          check("wrongPrev").that(prev.getNextInVariableOrder()).isSameInstanceAs(node);
          check("wrongNext").that(next.getPreviousInVariableOrder()).isSameInstanceAs(node);
          node = node.getNextInVariableOrder();
        }
      }
    }
    check("cache.size() == timerWheel.size()").that(bounded).hasSize(seen.size());
  }

  private static <K, V> boolean doesTimerWheelMatch(BoundedLocalCache<K, V> bounded) {
    var lock = bounded.evictionLock;
    lock.lock();
    try {
      maintain(bounded);
      var seen = Collections.newSetFromMap(new IdentityHashMap<>(bounded.size()));
      for (int i = 0; i < bounded.timerWheel().wheel.length; i++) {
        for (int j = 0; j < bounded.timerWheel().wheel[i].length; j++) {
          var sentinel = bounded.timerWheel().wheel[i][j];
          @Var var node = sentinel.getNextInVariableOrder();
          while (node != sentinel) {
            if (!seen.add(node)) {
              return false;
            }
            node = node.getNextInVariableOrder();
          }
        }
      }
      return (bounded.size() == seen.size());
    } finally {
      lock.unlock();
      bounded.rescheduleCleanUpIfIncomplete();
    }
  }

  private <K, V> void checkEvictionDeque(BoundedLocalCache<K, V> bounded) {
    if (bounded.evicts()) {
      checkLinks(bounded, () -> {
        long mainProbation = bounded.weightedSize()
            - bounded.windowWeightedSize() - bounded.mainProtectedWeightedSize();
        return List.of(
            new DequeCheck<>("window", bounded.windowWeightedSize(),
                bounded.accessOrderWindowDeque(), Node.WINDOW),
            new DequeCheck<>("probation", mainProbation,
                bounded.accessOrderProbationDeque(), Node.PROBATION),
            new DequeCheck<>("protected", bounded.mainProtectedWeightedSize(),
                bounded.accessOrderProtectedDeque(), Node.PROTECTED));
      });
      check("accessOrderWindowDeque()").about(deque())
          .that(bounded.accessOrderWindowDeque()).isValid();
      check("accessOrderProbationDeque()").about(deque())
          .that(bounded.accessOrderProbationDeque()).isValid();
    } else if (bounded.expiresAfterAccess()) {
      checkLinks(bounded, () -> List.of(new DequeCheck<>("window",
          bounded.estimatedSize(), bounded.accessOrderWindowDeque(), Node.WINDOW)));
      check("accessOrderWindowDeque()").about(deque())
          .that(bounded.accessOrderWindowDeque()).isValid();
    }

    if (bounded.expiresAfterWrite()) {
      checkLinks(bounded, () -> List.of(new DequeCheck<>("writeOrder",
          bounded.evicts() ? bounded.weightedSize() : bounded.estimatedSize(),
          bounded.writeOrderDeque(), NO_QUEUE_TYPE)));
      check("writeOrderDeque()").about(deque())
          .that(bounded.writeOrderDeque()).isValid();
    }
  }

  /**
   * Checks the deques against expectations read under the same hold of the eviction lock as the
   * scan, after its maintenance pass, since that pass can evict entries (such as those whose weak
   * keys were collected) and so change what is expected.
   */
  private <K, V> void checkLinks(BoundedLocalCache<K, V> bounded,
      Supplier<List<DequeCheck<K, V>>> checks) {
    if (!doLinksMatch(bounded, checks)) {
      await().pollInSameThread().until(() -> doLinksMatch(bounded, checks));
    }

    var lock = bounded.evictionLock;
    lock.lock();
    try {
      maintain(bounded);
      @Var int totalSize = 0;
      @Var long totalWeightedSize = 0;
      Set<Node<K, V>> seen = Collections.newSetFromMap(
          new IdentityHashMap<>(bounded.size()));
      for (var dequeCheck : checks.get()) {
        long weightedSize = scanLinks(bounded, dequeCheck, seen);
        check("%s: %s in %s", dequeCheck.name, dequeCheck.deque, bounded.data)
            .that(weightedSize).isEqualTo(dequeCheck.expectedWeight);
        totalSize += dequeCheck.deque.size();
        totalWeightedSize += weightedSize;
      }
      check("linkSize").withMessage("cache.size() != links").that(bounded).hasSize(seen.size());
      check("totalSize").withMessage("cache.size() == deque.size()")
          .that(bounded).hasSize(totalSize);

      if (bounded.evicts()) {
        check("linkWeight").withMessage("weightedSize != link weights")
            .that(totalWeightedSize).isEqualTo(bounded.weightedSize());
        check("nonNegativeWeight").that(totalWeightedSize).isAtLeast(0);
      }
    } finally {
      lock.unlock();
      bounded.rescheduleCleanUpIfIncomplete();
    }
  }

  private <K, V> boolean doLinksMatch(BoundedLocalCache<K, V> bounded,
      Supplier<List<DequeCheck<K, V>>> checks) {
    var lock = bounded.evictionLock;
    lock.lock();
    try {
      maintain(bounded);
      Set<Node<K, V>> seen = Collections.newSetFromMap(
          new IdentityHashMap<>(bounded.size()));
      for (var dequeCheck : checks.get()) {
        scanLinks(bounded, dequeCheck, seen);
      }
      return (bounded.size() == seen.size());
    } finally {
      lock.unlock();
      bounded.rescheduleCleanUpIfIncomplete();
    }
  }

  @CanIgnoreReturnValue
  private <K, V> long scanLinks(BoundedLocalCache<K, V> bounded,
      DequeCheck<K, V> dequeCheck, Set<Node<K, V>> seen) {
    @Var long weightedSize = 0;
    @Var Node<?, ?> prev = null;
    for (var node : dequeCheck.deque) {
      check("scanLinks").withMessage("Loop detected: %s, saw %s in %s", node, seen, bounded)
          .that(seen.add(node)).isTrue();
      check("getPolicyWeight()").that(node.getPolicyWeight()).isEqualTo(node.getWeight());
      check("getPrevious(node)").that(dequeCheck.deque.getPrevious(node)).isEqualTo(prev);
      check("dataContainment for %s", node)
          .that(bounded.data.get(node.getKeyReference())).isSameInstanceAs(node);
      if (dequeCheck.expectedQueueType != NO_QUEUE_TYPE) {
        check("queueType for %s", node)
            .that(node.getQueueType()).isEqualTo(dequeCheck.expectedQueueType);
      }
      weightedSize += node.getWeight();
      prev = node;
    }
    return weightedSize;
  }

  private <K, V> void checkNode(BoundedLocalCache<K, V> bounded, Node<K, V> node) {
    var key = node.getKey();
    var value = node.getValue();
    checkNodeState(node);
    checkKey(bounded, node, key, value);
    checkValue(bounded, node, key, value);
    checkWeight(bounded, node, key, value);
    checkRefreshAfterWrite(bounded, node);
  }

  private <K, V> void checkNodeState(Node<K, V> node) {
    check("isAlive").withMessage("node in data must be alive: %s", node)
        .that(node.isAlive()).isTrue();
    check("isRetired").withMessage("node in data must not be retired: %s", node)
        .that(node.isRetired()).isFalse();
    check("isDead").withMessage("node in data must not be dead: %s", node)
        .that(node.isDead()).isFalse();
  }

  private <K, V> void checkKey(BoundedLocalCache<K, V> bounded,
      Node<K, V> node, @Nullable K key, @Nullable V value) {
    if (bounded.collectKeys()) {
      if ((key != null) && (value != null)) {
        check("bounded").that(bounded.data).containsKey(node.getKeyReference());
        if (!bounded.hasExpired(node, bounded.expirationTicker().read())
            || bounded.isComputingAsync(value)) {
          check("bounded").that(bounded).containsKey(key);
        }
      }
      var clazz = node instanceof Interned ? WeakKeyEqualsReference.class : WeakKeyReference.class;
      check("keyReference").that(node.getKeyReference()).isInstanceOf(clazz);
      if (key == null) {
        check("keyReferenceOrNull").that(node.getKeyReferenceOrNull()).isNull();
      } else {
        check("keyReferenceOrNull").that(node.getKeyReferenceOrNull())
            .isSameInstanceAs(node.getKeyReference());
        var reference = (Reference<?>) node.getKeyReference();
        check("weakKeyReference.get()").that(reference.get()).isSameInstanceAs(key);
      }
    } else {
      check("key").that(key).isNotNull();
      check("keyReferenceOrNull").that(node.getKeyReferenceOrNull()).isSameInstanceAs(key);
    }
    check("data").that(bounded.data).containsEntry(node.getKeyReference(), node);
  }

  private <K, V> void checkValue(BoundedLocalCache<K, V> bounded,
      Node<K, V> node, @Nullable K key, @Nullable V value) {
    if (!bounded.collectValues()) {
      check("value").that(value).isNotNull();
      requireNonNull(value);
      if ((key != null) && (!bounded.hasExpired(node, bounded.expirationTicker().read())
          || bounded.isComputingAsync(value))) {
        check("containsValue(value) for key %s", key)
            .about(map()).that(bounded).containsValue(value);
      }
    }
    checkIfAsyncValue(bounded.isAsync(), value);
  }

  private void checkIfAsyncValue(boolean isAsync, @Nullable Object value) {
    if (isAsync && (value != null)) {
      check("asyncValueType").that(value).isInstanceOf(CompletableFuture.class);
    }
    if (value instanceof CompletableFuture<?>) {
      var future = (CompletableFuture<?>) value;
      if (allowInFlight && !future.isDone()) {
        return;
      } else if (!future.isDone() || future.isCompletedExceptionally()) {
        failWithActual("future was not completed successfully", actual);
      }
      check("future").that(future.join()).isNotNull();
    }
  }

  private <K, V> void checkWeight(BoundedLocalCache<K, V> bounded,
      Node<K, V> node, @Nullable K key, @Nullable V value) {
    check("node.getWeight").that(node.getWeight()).isAtLeast(0);
    if ((key == null) || (value == null)) {
      return;
    }

    @Var Weigher<?, ?> weigher = bounded.weigher;
    if (weigher instanceof AsyncWeigher) {
      weigher = ((AsyncWeigher<?, ?>) weigher).delegate;
    }
    if (weigher instanceof BoundedWeigher) {
      weigher = ((BoundedWeigher<?, ?>) weigher).delegate;
    }
    // An unweighted node reports a weight of one, which a future in flight weighs as zero
    boolean inFlight = (value instanceof CompletableFuture<?>)
        && !((CompletableFuture<?>) value).isDone();
    if (!(weigher instanceof SkippedWeigher) && (bounded.isWeighted() || !inFlight)) {
      int weight = bounded.weigher.weigh(key, value);
      check("node.getWeight()").that(node.getWeight()).isEqualTo(weight);
    }
  }

  private <K, V> void checkRefreshAfterWrite(BoundedLocalCache<K, V> bounded, Node<K, V> node) {
    if (bounded.refreshAfterWrite()) {
      check("node.getWriteTime()").that(node.getWriteTime()).isNotEqualTo(Long.MAX_VALUE);
    }
  }

  /* --------------- Unbounded --------------- */

  private void checkUnbounded(UnboundedLocalCache<?, ?> unbounded) {
    if (unbounded.canRefresh) {
      checkRefreshes(unbounded.refreshes);
    } else {
      check("refreshes").that(unbounded.refreshes).isNull();
    }
    if (unbounded.isEmpty()) {
      check("unbounded").about(map()).that(unbounded).isExhaustivelyEmpty();
    }
    unbounded.data.forEach((key, value) -> {
      check("key").that(key).isNotNull();
      check("value").that(value).isNotNull();
      checkIfAsyncValue(unbounded.isAsync(), value);
    });
    checkStats(unbounded);
  }

  /** Checks that no completed refresh still holds its token. */
  private void checkRefreshes(@Nullable ConcurrentMap<Object, CompletableFuture<?>> refreshes) {
    if ((refreshes != null) && allowInFlight) {
      for (var refresh : refreshes.values()) {
        check("refreshes").withMessage("refresh token not cleaned up after completion")
            .that(refresh.isDone()).isFalse();
      }
    } else if (refreshes != null) {
      check("refreshes").withMessage("refresh tokens not cleaned up after completion")
          .that(refreshes).isEmpty();
    }
  }

  private static final class DequeCheck<K, V> {
    final LinkedDeque<Node<K, V>> deque;
    final int expectedQueueType;
    final long expectedWeight;
    final String name;

    DequeCheck(String name, long expectedWeight,
        LinkedDeque<Node<K, V>> deque, int expectedQueueType) {
      this.name = requireNonNull(name);
      this.deque = requireNonNull(deque);
      this.expectedWeight = expectedWeight;
      this.expectedQueueType = expectedQueueType;
    }
  }
}
