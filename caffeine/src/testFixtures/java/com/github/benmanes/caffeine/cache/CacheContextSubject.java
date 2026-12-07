/*
 * Copyright 2021 Ben Manes. All Rights Reserved.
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

import static com.github.benmanes.caffeine.cache.CacheContextSubject.ListenerSubject.EVICTION_LISTENER_FACTORY;
import static com.github.benmanes.caffeine.cache.CacheContextSubject.ListenerSubject.LISTENERS_FACTORY;
import static com.github.benmanes.caffeine.cache.CacheContextSubject.ListenerSubject.REMOVAL_LISTENER_FACTORY;
import static com.github.benmanes.caffeine.cache.CacheContextSubject.StatsSubject.STATS_FACTORY;
import static com.github.benmanes.caffeine.testing.Awaits.await;
import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.collect.ImmutableListMultimap.toImmutableListMultimap;
import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static com.google.common.collect.ImmutableMultiset.toImmutableMultiset;
import static com.google.common.truth.Fact.simpleFact;
import static com.google.common.truth.Truth.assertAbout;
import static java.util.Objects.requireNonNull;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.function.Function.identity;

import java.util.AbstractMap.SimpleEntry;
import java.util.Arrays;
import java.util.Collection;
import java.util.Map;
import java.util.Map.Entry;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.ToLongFunction;

import org.awaitility.core.ConditionTimeoutException;
import org.jspecify.annotations.Nullable;

import com.github.benmanes.caffeine.cache.CacheSpec.CacheExecutor;
import com.github.benmanes.caffeine.cache.CacheSpec.Listener;
import com.github.benmanes.caffeine.cache.Policy.CacheEntry;
import com.github.benmanes.caffeine.cache.RemovalListeners.ConsumingRemovalListener;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import com.github.benmanes.caffeine.testing.Int;
import com.google.common.base.CaseFormat;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableMultiset;
import com.google.common.collect.Multimaps;
import com.google.common.truth.FailureMetadata;
import com.google.common.truth.StandardSubjectBuilder;
import com.google.common.truth.Subject;
import com.google.errorprone.annotations.CanIgnoreReturnValue;

/**
 * Propositions for {@link CacheContext} subjects.
 *
 * @author ben.manes@gmail.com (Ben Manes)
 */
public final class CacheContextSubject extends Subject {
  private final CacheContext actual;

  CacheContextSubject(FailureMetadata metadata, @Nullable CacheContext subject) {
    super(metadata, subject);
    this.actual = requireNonNull(subject);
  }

  public static Factory<CacheContextSubject, CacheContext> context() {
    return CacheContextSubject::new;
  }

  public static CacheContextSubject assertThat(CacheContext actual) {
    return assertAbout(context()).that(actual);
  }

  /** Fails if the cache does not have the given weighted size. */
  public void hasWeightedSize(long expectedSize) {
    checkArgument(expectedSize >= 0, "expectedSize (%s) must be >= 0", expectedSize);
    actual.cache().policy().eviction().ifPresentOrElse(policy -> {
      check("weightedSize()").that(policy.weightedSize()).hasValue(expectedSize);
    }, () -> {
      long weight = actual.cache().asMap().entrySet().stream()
          .mapToLong(entry -> actual.weigher().weigh(entry.getKey(), entry.getValue()))
          .sum();
      check("weight").that(weight).isEqualTo(expectedSize);
    });
  }

  /** Fails if the cache does not have less than the given weighted size. */
  public void hasWeightedSizeLessThan(long other) {
    checkArgument(other >= 0, "other (%s) must be >= 0", other);
    actual.cache().policy().eviction().ifPresentOrElse(policy -> {
      check("weightedSize()").that(policy.weightedSize()).isPresent();
      check("weightedSize()").that(policy.weightedSize().orElseThrow()).isLessThan(other);
    }, () -> {
      long weight = actual.cache().asMap().entrySet().stream()
          .mapToLong(entry -> actual.weigher().weigh(entry.getKey(), entry.getValue()))
          .sum();
      check("weight").that(weight).isLessThan(other);
    });
  }

  /** Fails if the cache does not have the given entry and metadata. */
  public void containsEntry(CacheEntry<Int, Int> entry) {
    checkBasic(entry);
    checkWeight(entry);
    checkExpiresAt(entry);
    checkRefreshableAt(entry);
  }

  /** Propositions for {@link CacheStats} subjects. */
  public StatsSubject stats() {
    return actual.isRecordingStats()
        ? check("stats").about(STATS_FACTORY).that(actual)
        : ignoreCheck().about(STATS_FACTORY).that(actual);
  }

  /** Propositions for the removal listener's notifications. */
  public ListenerSubject removalNotifications() {
    return check("context").about(REMOVAL_LISTENER_FACTORY).that(actual);
  }

  /** Propositions for the eviction listener's notifications. */
  public ListenerSubject evictionNotifications() {
    return check("context").about(EVICTION_LISTENER_FACTORY).that(actual);
  }

  /** Propositions for the removal and eviction listener's notifications. */
  public ListenerSubject notifications() {
    return check("context").about(LISTENERS_FACTORY).that(actual);
  }

  private void checkBasic(CacheEntry<Int, Int> entry) {
    @SuppressWarnings("unchecked")
    var cache = (Cache<Int, Int>) actual.cache();
    check("entry").that(cache.policy().getIfPresentQuietly(entry.getKey()))
        .isEqualTo(entry.getValue());
    check("snapshotAt").that(entry.snapshotAt())
        .isEqualTo((actual.expires() || actual.refreshes()) ? actual.ticker().read() : 0L);
    try {
      entry.setValue(entry.getValue());
      failWithActual("setValue", entry);
    } catch (UnsupportedOperationException expected) { /* ignored */ }
  }

  private void checkWeight(CacheEntry<Int, Int> entry) {
    @SuppressWarnings("unchecked")
    var cache = (Cache<Int, Int>) actual.cache();
    cache.policy().eviction().ifPresent(policy -> {
      check("weight").that(entry.weight()).isEqualTo(policy.weightOf(entry.getKey()).orElse(1));
    });
  }

  private void checkExpiresAt(CacheEntry<Int, Int> entry) {
    @SuppressWarnings("unchecked")
    var cache = (Cache<Int, Int>) actual.cache();
    long expiresAt = entry.expiresAt();
    long now = actual.ticker().read();

    if (!actual.expires()) {
      check("expiresAt").that(expiresAt).isEqualTo(entry.snapshotAt() + Long.MAX_VALUE);
    }
    cache.policy().expireAfterAccess().ifPresent(policy -> {
      var duration = policy.getExpiresAfter().minus(
          policy.ageOf(entry.getKey()).orElseThrow());
      check("expiresAccessAt").that(NANOSECONDS.toSeconds(expiresAt))
          .isEqualTo(NANOSECONDS.toSeconds(now + duration.toNanos()));
      check("expiresAccessAfter")
          .that(entry.expiresAfter().toSeconds()).isEqualTo(duration.toSeconds());
    });
    cache.policy().expireAfterWrite().ifPresent(policy -> {
      var duration = policy.getExpiresAfter().minus(
          policy.ageOf(entry.getKey()).orElseThrow());
      check("expiresWriteAt").that(NANOSECONDS.toSeconds(expiresAt))
          .isEqualTo(NANOSECONDS.toSeconds(now + duration.toNanos()));
      check("expiresWriteAfter")
          .that(entry.expiresAfter().toSeconds()).isEqualTo(duration.toSeconds());
    });
    cache.policy().expireVariably().ifPresent(policy -> {
      long expected = now + policy.getExpiresAfter(entry.getKey(), NANOSECONDS).orElseThrow();
      check("expiresVariablyAt").that(expiresAt).isEqualTo(expected);
      check("expiresVariablyAfter").that(entry.expiresAfter())
          .isEqualTo(policy.getExpiresAfter(entry.getKey()).orElseThrow());
    });
  }

  private void checkRefreshableAt(CacheEntry<Int, Int> entry) {
    @SuppressWarnings("unchecked")
    var cache = (Cache<Int, Int>) actual.cache();
    long refreshableAt = entry.refreshableAt();
    long now = actual.ticker().read();

    if (!actual.refreshes()) {
      check("refreshableAt").that(refreshableAt).isEqualTo(entry.snapshotAt() + Long.MAX_VALUE);
    }
    cache.policy().refreshAfterWrite().ifPresent(policy -> {
      var duration = policy.getRefreshesAfter().minus(
          policy.ageOf(entry.getKey()).orElseThrow());
      check("refreshableAt").that(NANOSECONDS.toSeconds(refreshableAt))
          .isEqualTo(NANOSECONDS.toSeconds(now + duration.toNanos()));
      check("refreshableAfter")
          .that(entry.refreshableAfter().toSeconds()).isEqualTo(duration.toSeconds());
    });
  }

  public static final class StatsSubject extends Subject {
    static final Factory<StatsSubject, CacheContext> STATS_FACTORY = StatsSubject::new;

    private final CacheContext actual;
    private final boolean isDirect;

    private StatsSubject(FailureMetadata metadata, @Nullable CacheContext context) {
      super(metadata, context);
      this.actual = requireNonNull(context);
      this.isDirect = !context.isRecordingStats()
          || (context.executorType() == CacheExecutor.DIRECT);
    }

    @CanIgnoreReturnValue
    public StatsSubject hits(long count) {
      return awaitStatistic("hitCount", CacheStats::hitCount, count);
    }

    @CanIgnoreReturnValue
    public StatsSubject misses(long count) {
      return awaitStatistic("missCount", CacheStats::missCount, count);
    }

    @CanIgnoreReturnValue
    public StatsSubject evictions(long count) {
      return awaitStatistic("evictionCount", CacheStats::evictionCount, count);
    }

    @CanIgnoreReturnValue
    public StatsSubject evictionWeight(long count) {
      return awaitStatistic("evictionWeight", CacheStats::evictionWeight, count);
    }

    @CanIgnoreReturnValue
    public StatsSubject success(long count) {
      return awaitStatistic("loadSuccessCount", CacheStats::loadSuccessCount, count);
    }

    @CanIgnoreReturnValue
    public StatsSubject failures(long count) {
      return awaitStatistic("loadFailureCount", CacheStats::loadFailureCount, count);
    }

    @CanIgnoreReturnValue
    private StatsSubject awaitStatistic(String label,
        ToLongFunction<CacheStats> supplier, long expectedValue) {
      if (!actual.isRecordingStats() || (supplier.applyAsLong(actual.stats()) == expectedValue)) {
        checkInternalConsistency();
        return this;
      } else if (!isDirect) {
        try {
          await().pollInSameThread().until(() ->
              supplier.applyAsLong(actual.stats()) == expectedValue);
          checkInternalConsistency();
          return this;
        } catch (ConditionTimeoutException expected) { /* ignored */ }
      }
      var stats = actual.stats();
      check(label).withMessage("%s", stats)
          .that(supplier.applyAsLong(stats)).isEqualTo(expectedValue);
      checkInternalConsistency();
      return this;
    }

    private void checkInternalConsistency() {
      if (!actual.isRecordingStats()) {
        return;
      }
      var stats = actual.stats();
      check("requestCount").withMessage("%s", stats).that(stats.requestCount())
          .isEqualTo(stats.hitCount() + stats.missCount());
      check("loadCount").withMessage("%s", stats).that(stats.loadCount())
          .isEqualTo(stats.loadSuccessCount() + stats.loadFailureCount());
    }
  }

  public static final class ListenerSubject extends Subject {
    static final Factory<ListenerSubject, CacheContext> REMOVAL_LISTENER_FACTORY =
        factoryOf(RemovalListenerType.REMOVAL_LISTENER);
    static final Factory<ListenerSubject, CacheContext> EVICTION_LISTENER_FACTORY =
        factoryOf(RemovalListenerType.EVICTION_LISTENER);
    static final Factory<ListenerSubject, CacheContext> LISTENERS_FACTORY =
        factoryOf(RemovalListenerType.values());

    private final ImmutableMap<RemovalListenerType, RemovalListener<Int, Int>> actual;
    private final CacheContext context;
    private final boolean isDirect;

    private ListenerSubject(FailureMetadata metadata, CacheContext context,
        ImmutableMap<RemovalListenerType, RemovalListener<Int, Int>> subject) {
      super(metadata, subject);
      this.context = context;
      this.actual = subject;
      this.isDirect = (context.executorType() == CacheExecutor.DIRECT);
    }

    private static Factory<ListenerSubject, CacheContext> factoryOf(
        RemovalListenerType... removalListenerTypes) {
      return (metadata, context) -> {
        requireNonNull(context);
        var subject = Arrays.stream(removalListenerTypes)
            .filter(listener -> listener.isConfigured(context))
            .collect(toImmutableMap(identity(), listener -> listener.instance(context)));
        return new ListenerSubject(metadata, context, subject);
      };
    }

    /** Returns a subject with a qualifying removal cause. */
    public WithCause withCause(RemovalCause cause) {
      return new WithCause(cause);
    }

    /**
     * Fails if there were notifications. Also asserts that the eviction stats counters are zero,
     * since no removals at all implies no eviction-cause removals.
     */
    public void isEmpty() {
      awaitUntil((type, listener) -> check(type).that(listener.removed()).isEmpty());
      assertNoEvictionStats();
    }

    /** Fails if the number of notifications does not have the given size. */
    public void hasSize(long expectedSize) {
      requireReadable();
      awaitUntil((type, listener) -> {
        check(type).that(listener.removed()).hasSize(Math.toIntExact(expectedSize));
      });
    }

    /** Fails if the notifications do not have the given values. */
    public void containsExactlyValues(Object... values) {
      requireReadable();
      awaitUntil((type, listener) -> {
        var stream = listener.removed().stream().map(RemovalNotification::value);
        check(type).that(stream).containsExactly(values);
      });
    }

    /**
     * Fails if any notification carries an eviction cause or the eviction stats counters are not
     * zero, since both record the same events and must agree.
     */
    public void hasNoEvictions() {
      awaitUntil((type, listener) -> {
        var stream = listener.removed().stream().filter(entry -> entry.cause().wasEvicted());
        check(type).that(stream).isEmpty();
      });
      assertNoEvictionStats();
    }

    private void assertNoEvictionStats() {
      statsSubject().evictions(0).evictionWeight(0);
    }

    /**
     * Fails if a listener does not record its notifications, such as a mock, because the
     * assertion would otherwise pass without checking it.
     */
    private void requireReadable() {
      actual.forEach((type, listener) -> {
        if (!(listener instanceof ConsumingRemovalListener<?, ?>)) {
          failWithoutActual(simpleFact("cannot read the notifications of a "
              + type.listenerType(context) + " " + type + "; verify it directly"));
        }
      });
    }

    private StatsSubject statsSubject() {
      return check("stats").about(STATS_FACTORY).that(context);
    }

    private void awaitUntil(
        BiConsumer<RemovalListenerType, ConsumingRemovalListener<Int, Int>> consumer) {
      actual.forEach((type, listener) -> {
        if (!(listener instanceof ConsumingRemovalListener<?, ?>)) {
          return;
        }
        var consuming = (ConsumingRemovalListener<Int, Int>) listener;
        if (isDirect) {
          consumer.accept(type, consuming);
        } else {
          await().untilAsserted(() -> consumer.accept(type, consuming));
        }
      });
    }

    private StandardSubjectBuilder check(RemovalListenerType type) {
      return check(type.toString());
    }

    public final class WithCause {
      private final RemovalCause cause;

      private WithCause(RemovalCause cause) {
        this.cause = requireNonNull(cause);
      }

      @CanIgnoreReturnValue
      public Exclusive contains(@Nullable Int key, @Nullable Int value) {
        return contains(new SimpleEntry<>(key, value));
      }

      @CanIgnoreReturnValue
      public Exclusive contains(Map<Int, Int> map) {
        return contains(map.entrySet().toArray(Map.Entry[]::new));
      }

      @CanIgnoreReturnValue
      public Exclusive contains(Collection<? extends Entry<?, ?>> entries) {
        return contains(entries.toArray(Map.Entry[]::new));
      }

      @CanIgnoreReturnValue
      public Exclusive contains(Entry<?, ?>... entries) {
        requireReadable();
        awaitUntil((type, listener) -> {
          var notifications = Arrays.stream(entries)
              .map(entry -> new RemovalNotification<>(entry.getKey(), entry.getValue(), cause))
              .collect(toImmutableListMultimap(RemovalNotification::cause, identity()));
          var removed = Multimaps.index(listener.removed(), RemovalNotification::cause);
          check(type).that(removed).containsAtLeastEntriesIn(notifications);
        });
        return new Exclusive(entries);
      }

      public final class Exclusive {
        private final Entry<?, ?>[] entries;

        private Exclusive(Entry<?, ?>[] entries) {
          this.entries = entries;
        }

        /**
         * Fails if there are notifications with a different cause. When the cause is an eviction
         * cause (SIZE, EXPIRED, COLLECTED), also asserts that the eviction stats counters
         * (evictionCount and evictionWeight) match the notification set. Historically these have
         * been asserted independently and the pairing is easy to miss when a new test is added.
         */
        public void exclusively() {
          awaitUntil((type, listener) -> {
            var causes = listener.removed().stream()
                .map(RemovalNotification::cause)
                .collect(toImmutableMultiset());
            check(type).that(causes).isEqualTo(ImmutableMultiset.builder()
                .addCopies(cause, entries.length).build());
          });
          if (cause.wasEvicted()) {
            boolean canComputeWeight = context.isCaffeine() && Arrays.stream(entries)
                .allMatch(entry -> (entry.getKey() != null) && (entry.getValue() != null));
            if (canComputeWeight) {
              long expectedWeight = Arrays.stream(entries)
                  .mapToLong(entry -> context.weigher().weigh(
                      requireNonNull(entry.getKey()), requireNonNull(entry.getValue())))
                  .sum();
              statsSubject().evictions(entries.length).evictionWeight(expectedWeight);
            }
          }
        }
      }
    }
  }

  @SuppressWarnings("ImmutableEnumChecker")
  private enum RemovalListenerType {
    REMOVAL_LISTENER(CacheContext::removalListenerType, CacheContext::removalListener),
    EVICTION_LISTENER(CacheContext::evictionListenerType, CacheContext::evictionListener);

    private final Function<CacheContext, RemovalListener<Int, Int>> instance;
    private final Function<CacheContext, Listener> listener;

    RemovalListenerType(Function<CacheContext, Listener> listener,
        Function<CacheContext, RemovalListener<Int, Int>> instance) {
      this.listener = listener;
      this.instance = instance;
    }
    Listener listenerType(CacheContext context) {
      return listener.apply(context);
    }
    boolean isConfigured(CacheContext context) {
      return listenerType(context) != Listener.DISABLED;
    }
    RemovalListener<Int, Int> instance(CacheContext context) {
      return instance.apply(context);
    }
    @Override public String toString() {
      return CaseFormat.UPPER_UNDERSCORE.to(CaseFormat.LOWER_CAMEL, name());
    }
  }
}
