/*
 * Copyright 2017 Ben Manes. All Rights Reserved.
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

import static com.github.benmanes.caffeine.cache.BoundedLocalCache.EXPIRATION_THRESHOLD;
import static com.github.benmanes.caffeine.cache.TimerWheel.SHIFT;
import static com.github.benmanes.caffeine.cache.TimerWheel.SPANS;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static java.util.Locale.US;
import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.lang.ref.ReferenceQueue;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.TreeMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.NullUnmarked;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import com.github.benmanes.caffeine.cache.TimerWheel.Sentinel;
import com.github.benmanes.caffeine.testing.Int;
import com.google.common.collect.Streams;
import com.google.common.hash.Hashing;
import com.google.errorprone.annotations.Var;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * @author ben.manes@gmail.com (Ben Manes)
 */
@SuppressWarnings({"ClassEscapesDefinedScope", "GuardedBy"})
final class TimerWheelTest {
  private static final long[] CLOCKS = {Long.MIN_VALUE, -SPANS[0] + 1, 0L, 0xfffffffc0000000L,
      Long.MAX_VALUE - SPANS[0] + 1, Long.MAX_VALUE, 5 * SPANS[1],
      ThreadLocalRandom.current().nextLong()};
  private static final long FUZZY_SPAN = TimeUnit.DAYS.toNanos(1) + SPANS[SPANS.length - 1];

  // Use printTimerWheel(timerWheel) to debug

  @ParameterizedTest @MethodSource("schedules")
  void schedule(long clock, long duration, int expired) {
    ArgumentCaptor<Node<Int, Int>> captor = ArgumentCaptor.captor();
    BoundedLocalCache<Int, Int> cache = Mockito.mock();
    var timerWheel = new TimerWheel<Int, Int>();

    when(cache.evictEntry(any(), any(), anyLong())).thenReturn(true);

    timerWheel.nanos = clock;
    for (int timeout : new int[] { 25, 90, 240 }) {
      timerWheel.schedule(new Timer(clock + TimeUnit.SECONDS.toNanos(timeout)));
    }
    timerWheel.advance(cache, clock + duration, Integer.MAX_VALUE);
    verify(cache, times(expired)).evictEntry(any(), any(), anyLong());
    verify(cache, times(expired)).evictEntry(captor.capture(), any(), anyLong());

    for (var node : captor.getAllValues()) {
      assertThat(node.getVariableTime()).isAtMost(clock + duration);
    }
  }

  @ParameterizedTest @MethodSource("fuzzySchedule")
  void schedule_fuzzy(long clock, long duration, long[] times) {
    ArgumentCaptor<Node<Int, Int>> captor = ArgumentCaptor.captor();
    BoundedLocalCache<Int, Int> cache = Mockito.mock();
    var timerWheel = new TimerWheel<Int, Int>();

    when(cache.evictEntry(any(), any(), anyLong())).thenReturn(true);
    timerWheel.nanos = clock;

    @Var int expired = 0;
    for (long timeout : times) {
      if (timeout <= duration) {
        expired++;
      }
      timerWheel.schedule(new Timer(timeout));
    }
    timerWheel.advance(cache, duration, Integer.MAX_VALUE);
    verify(cache, times(expired)).evictEntry(any(), any(), anyLong());
    verify(cache, times(expired)).evictEntry(captor.capture(), any(), anyLong());

    for (Node<?, ?> node : captor.getAllValues()) {
      assertThat(node.getVariableTime()).isAtMost(duration);
    }
    checkTimerWheel(timerWheel, duration);
  }

  @Test
  void advance_oneDeadlinePerTickAcrossCascades() {
    long tick = SPANS[0];
    for (int level = 1; level < SPANS.length; level++) {
      BoundedLocalCache<Int, Int> cache = Mockito.mock();
      when(cache.evictEntry(any(), any(), anyLong())).thenReturn(true);
      var timerWheel = new TimerWheel<Int, Int>();
      long boundary = SPANS[level];
      var timers = List.of(new Timer(boundary - tick), new Timer(boundary),
          new Timer(boundary + tick));
      timers.forEach(timerWheel::schedule);

      timerWheel.advance(cache, boundary - 2 * tick, EXPIRATION_THRESHOLD);
      verifyNoInteractions(cache);
      for (var timer : timers) {
        long now = timer.getVariableTime();
        assertThat(timerWheel.advance(cache, now, EXPIRATION_THRESHOLD))
            .isEqualTo(EXPIRATION_THRESHOLD - 1);
        verify(cache).evictEntry(timer, RemovalCause.EXPIRED, now);
      }
      assertThat(timerWheel).isEmpty();
    }
  }

  @Test
  void findBucket_expired() {
    var timerWheel = new TimerWheel<Int, Int>();
    long clock = ThreadLocalRandom.current().nextLong();
    long duration = ThreadLocalRandom.current().nextLong(Long.MIN_VALUE, 0);

    timerWheel.nanos = clock;
    var expected = timerWheel.findBucket(clock);
    var bucket = timerWheel.findBucket(clock + duration);
    assertThat(bucket).isSameInstanceAs(expected);
  }

  @Test
  void findBucket_largeDuration_returnsLastWheel() {
    var timerWheel = new TimerWheel<Int, Int>();
    timerWheel.nanos = 0L;
    // Duration exceeds all SPANS → must fall through the loop to the last wheel
    var bucket = timerWheel.findBucket(Long.MAX_VALUE / 2);
    assertThat(bucket).isSameInstanceAs(timerWheel.wheel[timerWheel.wheel.length - 1][0]);
  }

  @Test
  void advance_doesNotEvictFutureTimers() {
    BoundedLocalCache<Int, Int> cache = Mockito.mock();
    var timerWheel = new TimerWheel<Int, Int>();
    timerWheel.nanos = 0L;
    timerWheel.schedule(new Timer(10 * SPANS[0]));

    // Advancing by less than the timer's duration evicts nothing
    timerWheel.advance(cache, SPANS[0], Integer.MAX_VALUE);
    verifyNoInteractions(cache);
  }

  @ParameterizedTest @MethodSource("clock")
  void advance(long clock) {
    BoundedLocalCache<Int, Int> cache = Mockito.mock();
    var timerWheel = new TimerWheel<Int, Int>();

    when(cache.evictEntry(any(), any(), anyLong())).thenReturn(true);

    timerWheel.nanos = clock;
    timerWheel.schedule(new Timer(timerWheel.nanos + SPANS[0]));

    timerWheel.advance(cache, clock + 13 * SPANS[0], Integer.MAX_VALUE);
    verify(cache).evictEntry(any(), any(), anyLong());
  }

  @Test
  void advance_overflow() {
    BoundedLocalCache<Int, Int> cache = Mockito.mock();
    var timerWheel = new TimerWheel<Int, Int>();

    when(cache.evictEntry(any(), any(), anyLong())).thenReturn(true);

    timerWheel.nanos = -TimeUnit.DAYS.toNanos(365) / 2;
    timerWheel.schedule(new Timer(timerWheel.nanos + SPANS[0]));

    timerWheel.advance(cache, timerWheel.nanos + TimeUnit.DAYS.toNanos(365), Integer.MAX_VALUE);
    verify(cache).evictEntry(any(), any(), anyLong());
  }

  @Test
  void advance_acrossZero() {
    BoundedLocalCache<Int, Int> cache = Mockito.mock();
    var timerWheel = new TimerWheel<Int, Int>();

    when(cache.evictEntry(any(), any(), anyLong())).thenReturn(true);

    // Advance from negative across the zero boundary with a small (2-tick) delta.
    // This verifies that the wrap-around compensation computes the correct tick delta
    // and that the bucket scanning aligns with where schedule() placed the timer.
    timerWheel.nanos = -SPANS[0];
    timerWheel.schedule(new Timer(0));

    timerWheel.advance(cache, SPANS[0], Integer.MAX_VALUE);
    verify(cache).evictEntry(any(), any(), anyLong());
  }

  @Test
  void advance_toExactlyZero() {
    BoundedLocalCache<Int, Int> cache = Mockito.mock();
    var timerWheel = new TimerWheel<Int, Int>();

    when(cache.evictEntry(any(), any(), anyLong())).thenReturn(true);

    // The currentTimeNanos == 0 case requires >= in the compensation condition
    timerWheel.nanos = -SPANS[0];
    timerWheel.schedule(new Timer(0));

    timerWheel.advance(cache, 0, Integer.MAX_VALUE);
    verify(cache).evictEntry(any(), any(), anyLong());
  }

  @Test
  void advance_fromMinValueAcrossZero() {
    BoundedLocalCache<Int, Int> cache = Mockito.mock();
    var timerWheel = new TimerWheel<Int, Int>();

    when(cache.evictEntry(any(), any(), anyLong())).thenReturn(true);

    // The degenerate wrap: previousTimeNanos == Long.MIN_VALUE. The delta bias must map it to
    // unsigned 0, not 2^64-1, else every wheel delta is <= 0 and the advance is a no-op.
    timerWheel.nanos = Long.MIN_VALUE;
    timerWheel.schedule(new Timer(Long.MIN_VALUE + SPANS[0]));

    timerWheel.advance(cache, SPANS[0], Integer.MAX_VALUE);
    verify(cache).evictEntry(any(), any(), anyLong());
  }

  @Test
  void advance_largeDelta() {
    BoundedLocalCache<Int, Int> cache = Mockito.mock();
    var timerWheel = new TimerWheel<Int, Int>();

    when(cache.evictEntry(any(), any(), anyLong())).thenReturn(true);

    // A delta that overflows (int) but is clamped to the wheel length before narrowing
    timerWheel.nanos = 0;
    timerWheel.schedule(new Timer(SPANS[0]));

    timerWheel.advance(cache, Long.MAX_VALUE, Integer.MAX_VALUE);
    verify(cache).evictEntry(any(), any(), anyLong());
  }

  @ParameterizedTest @MethodSource("clock")
  void advance_backwards(long clock) {
    BoundedLocalCache<Int, Int> cache = Mockito.mock();
    var timerWheel = new TimerWheel<Int, Int>();

    timerWheel.nanos = clock;
    for (int i = 0; i < 1_000; i++) {
      long duration = ThreadLocalRandom.current().nextLong(TimeUnit.DAYS.toNanos(10));
      timerWheel.schedule(new Timer(clock + duration));
    }
    for (int i = 0; i < TimerWheel.BUCKETS.length; i++) {
      timerWheel.advance(cache, clock - 3 * SPANS[i], Integer.MAX_VALUE);
    }

    verifyNoInteractions(cache);
  }

  @ParameterizedTest @MethodSource("clock")
  void advance_reschedule(long clock) {
    BoundedLocalCache<Int, Int> cache = Mockito.mock();
    var timerWheel = new TimerWheel<Int, Int>();

    when(cache.evictEntry(any(), any(), anyLong())).thenReturn(true);
    timerWheel.nanos = clock;

    var t15 = new Timer(clock + TimeUnit.SECONDS.toNanos(15));
    var t80 = new Timer(clock + TimeUnit.SECONDS.toNanos(80));
    timerWheel.schedule(t15);
    timerWheel.schedule(t80);

    // discard T15, T80 in wheel[1]
    timerWheel.advance(cache, clock + TimeUnit.SECONDS.toNanos(45), Integer.MAX_VALUE);
    ArgumentCaptor<Node<Int, Int>> captor1 = ArgumentCaptor.captor();
    verify(cache).evictEntry(captor1.capture(), any(), anyLong());
    assertThat(captor1.getAllValues()).containsExactly(t15);
    assertThat(timerWheel).hasSize(1);

    // verify not discarded, T80 in wheel[0]
    timerWheel.advance(cache, clock + TimeUnit.SECONDS.toNanos(70), Integer.MAX_VALUE);
    assertThat(timerWheel).hasSize(1);

    // verify discarded T80
    timerWheel.advance(cache, clock + TimeUnit.SECONDS.toNanos(90), Integer.MAX_VALUE);
    ArgumentCaptor<Node<Int, Int>> captor2 = ArgumentCaptor.captor();
    verify(cache, times(2)).evictEntry(captor2.capture(), any(), anyLong());
    assertThat(captor2.getAllValues()).containsExactly(t15, t80);
    assertThat(timerWheel).isEmpty();
  }

  @Test
  void advance_exception() {
    ArgumentCaptor<Node<Int, Int>> captor = ArgumentCaptor.captor();
    BoundedLocalCache<Int, Int> cache = Mockito.mock();
    var timerWheel = new TimerWheel<Int, Int>();

    doThrow(new IllegalArgumentException())
        .when(cache).evictEntry(captor.capture(), any(), anyLong());
    var timer = new Timer(timerWheel.nanos + SPANS[1]);

    timerWheel.nanos = 0L;
    timerWheel.schedule(timer);
    assertThrows(IllegalArgumentException.class,
        () -> timerWheel.advance(cache, Long.MAX_VALUE, Integer.MAX_VALUE));
    assertThat(timerWheel.wheel[1][1].getNextInVariableOrder()).isSameInstanceAs(timer);
    assertThat(timerWheel.nanos).isEqualTo(0);
  }

  @Test
  void transfer_empty() {
    var timerWheel = new TimerWheel<Int, Int>();
    var from = new Sentinel<Int, Int>();
    var to = new Sentinel<Int, Int>();
    var timer = new Timer(0);
    timerWheel.link(to, timer);

    timerWheel.transfer(from, to);

    assertList(from);
    assertList(to, timer);
  }

  @Test
  void transfer_appendsAtTail() {
    var timerWheel = new TimerWheel<Int, Int>();
    var from = new Sentinel<Int, Int>();
    var to = new Sentinel<Int, Int>();
    var resident = new Timer(0);
    var first = new Timer(0);
    var second = new Timer(0);
    timerWheel.link(to, resident);
    timerWheel.link(from, first);
    timerWheel.link(from, second);

    timerWheel.transfer(from, to);

    assertList(from);
    assertList(to, resident, first, second);
  }

  @Test
  void advance_exception_restoresChain() {
    BoundedLocalCache<Int, Int> cache = Mockito.mock();
    var timerWheel = new TimerWheel<Int, Int>();
    when(cache.evictEntry(any(), any(), anyLong()))
        .thenReturn(true).thenThrow(new IllegalArgumentException());

    timerWheel.nanos = 0L;
    var first = new Timer(SPANS[0]);
    var second = new Timer(SPANS[0]);
    var third = new Timer(SPANS[0]);
    for (var timer : List.of(first, second, third)) {
      timerWheel.schedule(timer);
    }

    assertThrows(IllegalArgumentException.class,
        () -> timerWheel.advance(cache, 2 * SPANS[0], Integer.MAX_VALUE));

    // the entry that threw is restored with the unprocessed remainder, links intact
    assertList(timerWheel.wheel[0][1], third, second);
  }

  @Test
  void advance_boundedPerCycle() {
    BoundedLocalCache<Int, Int> cache = Mockito.mock();
    var timerWheel = new TimerWheel<Int, Int>();
    when(cache.evictEntry(any(), any(), anyLong())).thenReturn(true);

    timerWheel.nanos = 0L;
    int count = (2 * EXPIRATION_THRESHOLD) + 1;
    for (int i = 0; i < count; i++) {
      timerWheel.schedule(new Timer(SPANS[0]));
    }
    var next = new Timer(2 * SPANS[0]);
    timerWheel.schedule(next);

    // The limit is checked between buckets, so the advance flushes the first bucket whole and
    // rewinds before the next one
    long advanceTo = 13 * SPANS[0];
    assertThat(timerWheel.advance(cache, advanceTo, EXPIRATION_THRESHOLD)).isEqualTo(0);
    assertThat(timerWheel.nanos).isEqualTo(0L);
    verify(cache, times(count)).evictEntry(any(), any(), anyLong());
    assertList(timerWheel.wheel[0][2], next);

    // The final advance drains the last bucket and fully advances the clock with budget to spare.
    assertThat(timerWheel.advance(cache, advanceTo, EXPIRATION_THRESHOLD)).isGreaterThan(0);
    assertThat(timerWheel.nanos).isEqualTo(advanceTo);
    verify(cache, times(count + 1)).evictEntry(any(), any(), anyLong());
    checkTimerWheel(timerWheel, advanceTo);
  }

  @Test
  void advance_boundedPerCycle_acrossBuckets() {
    BoundedLocalCache<Int, Int> cache = Mockito.mock();
    var timerWheel = new TimerWheel<Int, Int>();
    when(cache.evictEntry(any(), any(), anyLong())).thenReturn(true);

    // Spread the backlog across three finest-wheel buckets so a capped advance threads the budget
    // across buckets, spends it exactly at the end of the second, and rewinds
    timerWheel.nanos = 0L;
    int first = (3 * EXPIRATION_THRESHOLD) / 10;
    int second = EXPIRATION_THRESHOLD - first;
    int third = EXPIRATION_THRESHOLD / 2;
    int[] perBucket = { first, second, third };
    int count = first + second + third;
    for (int b = 0; b < perBucket.length; b++) {
      for (int i = 0; i < perBucket[b]; i++) {
        timerWheel.schedule(new Timer((b + 1) * SPANS[0]));
      }
    }

    // The first cycle drains buckets 1 and 2 (first + second == limit) and rewinds; bucket 3 waits.
    long advanceTo = 13 * SPANS[0];
    assertThat(timerWheel.advance(cache, advanceTo, EXPIRATION_THRESHOLD)).isEqualTo(0);
    assertThat(timerWheel.nanos).isEqualTo(0L);
    verify(cache, times(EXPIRATION_THRESHOLD)).evictEntry(any(), any(), anyLong());

    // The second cycle drains bucket 3 with budget to spare.
    assertThat(timerWheel.advance(cache, advanceTo, EXPIRATION_THRESHOLD)).isGreaterThan(0);
    assertThat(timerWheel.nanos).isEqualTo(advanceTo);
    verify(cache, times(count)).evictEntry(any(), any(), anyLong());
    checkTimerWheel(timerWheel, advanceTo);
  }

  @ParameterizedTest @MethodSource("clock")
  void getExpirationDelay_empty(long clock) {
    var timerWheel = new TimerWheel<Int, Int>();

    timerWheel.nanos = clock;
    assertThat(timerWheel.getExpirationDelay(clock)).isEqualTo(Long.MAX_VALUE);
  }

  @ParameterizedTest @MethodSource("clock")
  void getExpirationDelay_firstWheel(long clock) {
    var timerWheel = new TimerWheel<Int, Int>();

    timerWheel.nanos = clock;
    long delay = Duration.ofSeconds(1).toNanos();
    timerWheel.schedule(new Timer(clock + delay));
    long result = timerWheel.getExpirationDelay(clock);
    assertThat(result).isGreaterThan(0L);
    assertThat(result).isAtMost(SPANS[0]);
  }

  @ParameterizedTest @MethodSource("clock")
  void getExpirationDelay_lastWheel(long clock) {
    var timerWheel = new TimerWheel<Int, Int>();

    timerWheel.nanos = clock;
    long delay = Duration.ofDays(14).toNanos();
    timerWheel.schedule(new Timer(clock + delay));
    long result = timerWheel.getExpirationDelay(clock);
    assertThat(result).isGreaterThan(0L);
    assertThat(result).isAtMost(delay);
  }

  @Test
  void getExpirationDelay_singleTimerInFirstWheel_positiveDelay() {
    var timerWheel = new TimerWheel<Int, Int>();
    timerWheel.nanos = 0L;
    timerWheel.schedule(new Timer(SPANS[0] * 2));

    long result = timerWheel.getExpirationDelay(0L);
    assertThat(result).isGreaterThan(0L);
    assertThat(result).isLessThan(Long.MAX_VALUE);
  }

  @Test
  void getExpirationDelay_notInLastWheel_lessThanMax() {
    var timerWheel = new TimerWheel<Int, Int>();
    timerWheel.nanos = 0L;
    timerWheel.schedule(new Timer(SPANS[0]));

    assertThat(timerWheel.getExpirationDelay(0L)).isLessThan(SPANS[1]);
  }

  @Test
  void getExpirationDelay_occupiedCurrentBucket() {
    BoundedLocalCache<Int, Int> cache = Mockito.mock();
    var timerWheel = new TimerWheel<Int, Int>();

    long clock = SPANS[1];
    timerWheel.nanos = clock;

    // due at the next wheel[1] tick, so held one bucket ahead of the current one
    timerWheel.schedule(new Timer(clock + SPANS[1]));

    // advance to just shy of that tick, leaving the event SPANS[0] away
    long offset = SPANS[1] - SPANS[0];
    timerWheel.advance(cache, clock + offset, Integer.MAX_VALUE);

    // a timer a full wheel[1] revolution out wraps onto the current bucket
    timerWheel.schedule(new Timer(clock + offset + SPANS[2] - 1));

    assertThat(timerWheel.getExpirationDelay(clock + offset)).isAtMost(SPANS[1] - offset);
  }

  @Test
  void getExpirationDelay_occupiedCurrentBucket_higherWheel() {
    var timerWheel = new TimerWheel<Int, Int>();

    // just shy of a wheel[1] tick, in a bucket other than 0 or 1 so that peeking at fixed buckets
    // cannot pass for peeking at the current and next ones
    long clock = 6 * SPANS[1] - SPANS[0];
    timerWheel.nanos = clock;

    // a timer a full wheel[1] revolution out wraps onto the current bucket
    timerWheel.schedule(new Timer(clock + SPANS[2] - 1));

    // a later timer in wheel[0] is found first, so wheel[1] is only peeked at
    timerWheel.schedule(new Timer(clock + 10 * SPANS[0]));

    // the occupied current bucket is flushed when wheel[1] next ticks
    assertThat(timerWheel.getExpirationDelay(clock)).isEqualTo(SPANS[0]);
  }

  @ParameterizedTest @MethodSource("clock")
  void getExpirationDelay_hierarchy(long clock) {
    BoundedLocalCache<Int, Int> cache = Mockito.mock();
    var timerWheel = new TimerWheel<Int, Int>();

    when(cache.evictEntry(any(), any(), anyLong())).thenReturn(true);
    timerWheel.nanos = clock;

    long t15 = clock + Duration.ofSeconds(15).toNanos(); // in wheel[0]
    long t80 = clock + Duration.ofSeconds(80).toNanos(); // in wheel[1]
    timerWheel.schedule(new Timer(t15));
    timerWheel.schedule(new Timer(t80));

    long t45 = clock + Duration.ofSeconds(45).toNanos(); // discard T15, T80 in wheel[1]
    timerWheel.advance(cache, t45, Integer.MAX_VALUE);

    long t95 = clock + Duration.ofSeconds(95).toNanos(); // in wheel[0], but expires after T80
    timerWheel.schedule(new Timer(t95));

    long expectedDelay = (t80 - t45);
    long delay = timerWheel.getExpirationDelay(t45);
    assertThat(delay).isLessThan(expectedDelay + SPANS[0]); // cascaded T80 in wheel[1]
  }

  @ParameterizedTest @MethodSource("fuzzySchedule")
  void getExpirationDelay_fuzzy(long clock, long duration, long[] times) {
    BoundedLocalCache<Int, Int> cache = Mockito.mock();
    var timerWheel = new TimerWheel<Int, Int>();

    when(cache.evictEntry(any(), any(), anyLong())).thenReturn(true);
    timerWheel.nanos = clock;
    for (long timeout : times) {
      timerWheel.schedule(new Timer(timeout));
    }
    timerWheel.advance(cache, duration, Integer.MAX_VALUE);

    assertWithMessage("clock=%s, duration=%s", clock, duration)
        .that(timerWheel.getExpirationDelay(duration)).isEqualTo(nextFlushDelay(timerWheel));
  }

  /**
   * Returns when the wheel will next flush a bucket that holds a timer, which either expires the
   * entry or cascades it towards a finer resolution, or {@link Long#MAX_VALUE} if the wheel is
   * empty. A bucket is flushed when the wheel reaches its tick, so a current bucket, whose tick
   * has already passed, is flushed by the next tick.
   */
  private static long nextFlushDelay(TimerWheel<Int, Int> timerWheel) {
    @Var long delay = Long.MAX_VALUE;
    for (int i = 0; i < SHIFT.length; i++) {
      long ticks = (timerWheel.nanos >>> SHIFT[i]);
      int mask = timerWheel.wheel[i].length - 1;
      for (int j = 0; j < timerWheel.wheel[i].length; j++) {
        if (getTimers(timerWheel.wheel[i][j]).isEmpty()) {
          continue;
        }
        long buckets = Math.max(1, (j - ticks) & mask);
        delay = Math.min(delay, (buckets << SHIFT[i]) - (timerWheel.nanos & (SPANS[i] - 1)));
      }
    }
    return delay;
  }

  private static LongStream clock() {
    return LongStream.of(CLOCKS);
  }

  private static List<Arguments> schedules() {
    var params = new ArrayList<Arguments>();
    for (long clock : CLOCKS) {
      params.add(arguments(clock, TimeUnit.SECONDS.toNanos(10), 0));
      params.add(arguments(clock, TimeUnit.MINUTES.toNanos(3), 2));
      params.add(arguments(clock, TimeUnit.MINUTES.toNanos(10), 3));
    }
    return params;
  }

  private static Stream<Arguments> fuzzySchedule() {
    long clock = fuzzyClock();
    long[] times = fuzzyTimes(clock);
    long duration = ThreadLocalRandom.current().nextLong(clock + 1, clock + FUZZY_SPAN);
    return Stream.of(arguments(clock, duration, times));
  }

  private static long fuzzyClock() {
    // a clock this close to the maximum would wrap the bound, so the draws could not be made
    return ThreadLocalRandom.current().nextLong(Long.MIN_VALUE, Long.MAX_VALUE - FUZZY_SPAN);
  }

  private static long[] fuzzyTimes(long clock) {
    long[] times = new long[5_000];
    for (int i = 0; i < times.length; i++) {
      times[i] = ThreadLocalRandom.current().nextLong(clock + 1, clock + FUZZY_SPAN);
    }
    return times;
  }

  private static void checkTimerWheel(TimerWheel<?, ?> timerWheel, long duration) {
    for (int i = 0; i < timerWheel.wheel.length; i++) {
      for (int j = 0; j < timerWheel.wheel[i].length; j++) {
        for (long timer : getTimers(timerWheel.wheel[i][j])) {
          if (timer <= duration) {
            throw new AssertionError(String.format(US, "wheel[%s][%d] by %ss", i, j,
                TimeUnit.NANOSECONDS.toSeconds(duration - timer)));
          }
        }
      }
    }
  }

  private static List<Long> getTimers(Node<?, ?> sentinel) {
    var timers = new ArrayList<Long>();
    for (var node = sentinel.getNextInVariableOrder();
         node != sentinel; node = node.getNextInVariableOrder()) {
      timers.add(node.getVariableTime());
    }
    return timers;
  }

  @ParameterizedTest @MethodSource("clock")
  void reschedule(long clock) {
    BoundedLocalCache<Int, Int> cache = Mockito.mock();
    var timerWheel = new TimerWheel<Int, Int>();

    when(cache.evictEntry(any(), any(), anyLong())).thenReturn(true);
    timerWheel.nanos = clock;

    var timer = new Timer(clock + TimeUnit.MINUTES.toNanos(15));
    timerWheel.schedule(timer);
    var startBucket = timer.getNextInVariableOrder();

    timer.setVariableTime(clock + TimeUnit.HOURS.toNanos(2));
    timerWheel.reschedule(timer);
    assertList(startBucket);
    assertThat(timer.getNextInVariableOrder()).isNotSameInstanceAs(startBucket);

    timerWheel.advance(cache, clock + TimeUnit.DAYS.toNanos(1), Integer.MAX_VALUE);
    verify(cache).evictEntry(any(), any(), anyLong());
    checkEmpty(timerWheel);
  }

  /** Asserts that the sentinel's list holds exactly these entries, with both links intact. */
  @SafeVarargs
  private static void assertList(Node<Int, Int> sentinel, Node<Int, Int>... nodes) {
    @Var var prev = sentinel;
    for (var node : nodes) {
      assertThat(prev.getNextInVariableOrder()).isSameInstanceAs(node);
      assertThat(node.getPreviousInVariableOrder()).isSameInstanceAs(prev);
      prev = node;
    }
    assertThat(prev.getNextInVariableOrder()).isSameInstanceAs(sentinel);
    assertThat(sentinel.getPreviousInVariableOrder()).isSameInstanceAs(prev);
  }

  private static void checkEmpty(TimerWheel<Int, Int> timerWheel) {
    for (var wheel : timerWheel.wheel) {
      for (var sentinel : wheel) {
        assertThat(sentinel.getNextInVariableOrder()).isSameInstanceAs(sentinel);
        assertThat(sentinel.getPreviousInVariableOrder()).isSameInstanceAs(sentinel);
      }
    }
  }

  @ParameterizedTest @MethodSource("clock")
  void deschedule(long clock) {
    var timerWheel = new TimerWheel<Int, Int>();

    var timer = new Timer(clock + 100);
    timerWheel.nanos = clock;
    timerWheel.schedule(timer);
    timerWheel.deschedule(timer);
    assertThat(timer.getNextInVariableOrder()).isNull();
    assertThat(timer.getPreviousInVariableOrder()).isNull();
  }

  @ParameterizedTest @MethodSource("clock")
  void deschedule_notScheduled(long clock) {
    var timerWheel = new TimerWheel<Int, Int>();
    var timer = new Timer(clock + 100);

    timerWheel.nanos = clock;
    timerWheel.deschedule(timer);
    assertThat(timer.prev).isNull();
    assertThat(timer.next).isNull();
  }

  @ParameterizedTest @MethodSource("fuzzyDeschedule")
  void deschedule_fuzzy(long clock, long[] times) {
    var timerWheel = new TimerWheel<Int, Int>();
    var timers = new ArrayList<Timer>();
    timerWheel.nanos = clock;

    for (long timeout : times) {
      var timer = new Timer(timeout);
      timerWheel.schedule(timer);
      timers.add(timer);
    }
    for (Timer timer : timers) {
      timerWheel.deschedule(timer);
    }
    checkEmpty(timerWheel);
  }

  private static Stream<Arguments> fuzzyDeschedule() {
    long clock = fuzzyClock();
    return Stream.of(arguments(clock, fuzzyTimes(clock)));
  }

  @ParameterizedTest @MethodSource("clock")
  void expire_reschedule(long clock) {
    ArgumentCaptor<Node<Int, Int>> captor = ArgumentCaptor.captor();
    BoundedLocalCache<Int, Int> cache = Mockito.mock();
    var timerWheel = new TimerWheel<Int, Int>();

    when(cache.evictEntry(any(), any(), anyLong())).then(invocation -> {
      Timer timer = invocation.getArgument(0);
      timer.setVariableTime(timerWheel.nanos + 100);
      return false;
    });

    timerWheel.nanos = clock;
    timerWheel.schedule(new Timer(clock + 100));
    timerWheel.advance(cache, clock + SPANS[0], Integer.MAX_VALUE);

    verify(cache).evictEntry(captor.capture(), any(), anyLong());
    assertThat(captor.getValue().getNextInVariableOrder()).isNotNull();
    assertThat(captor.getValue().getPreviousInVariableOrder()).isNotNull();
  }

  @ParameterizedTest @MethodSource("cascading")
  void cascade(long clock, long duration, long timeout, int span) {
    BoundedLocalCache<Int, Int> cache = Mockito.mock();
    var timerWheel = new TimerWheel<Int, Int>();

    timerWheel.nanos = clock;
    timerWheel.schedule(new Timer(clock + timeout));
    timerWheel.advance(cache, clock + duration, Integer.MAX_VALUE);

    @Var int count = 0;
    for (int i = 0; i <= span; i++) {
      for (int j = 0; j < timerWheel.wheel[i].length; j++) {
        count += getTimers(timerWheel.wheel[i][j]).size();
      }
    }
    assertThat(count).isEqualTo(1);
  }

  private static List<Arguments> cascading() {
    var params = new ArrayList<Arguments>();
    for (int i = 1; i < SPANS.length; i++) {
      long span = SPANS[i];
      long timeout = ThreadLocalRandom.current().nextLong(span + 1, 2 * span);
      long duration = ThreadLocalRandom.current().nextLong(span + 1, timeout - 1);
      for (long clock : CLOCKS) {
        params.add(arguments(clock, duration, timeout, i));
      }
    }
    return params;
  }

  @SuppressWarnings("ConstantValue")
  @ParameterizedTest @MethodSource("iterator")
  void iterator_hasNext(TimerWheel<Int, Int> timerWheel, Iterable<Node<Int, Int>> iterable) {
    @Var var iterator = iterable.iterator();
    assertThat(iterator.hasNext()).isFalse();

    timerWheel.schedule(new Timer(1));
    assertThat(iterator.hasNext()).isFalse();

    iterator = iterable.iterator();
    assertThat(iterator.hasNext()).isTrue();
    assertThat(iterator.hasNext()).isTrue();

    iterator.next();
    assertThat(iterator.hasNext()).isFalse();

    assertThrows(NoSuchElementException.class, iterator::next);
  }

  @SuppressWarnings({"MethodReferenceUsage", "UnnecessaryLocalVariable"})
  private static Stream<Arguments> iterator() {
    var ascendingTimerWheel = new TimerWheel<Int, Int>();
    var descendingTimerWheel = new TimerWheel<Int, Int>();
    Iterable<Node<Int, Int>> ascending = ascendingTimerWheel;
    Iterable<Node<Int, Int>> descending = descendingTimerWheel::descendingIterator;
    return Stream.of(
        arguments(ascendingTimerWheel, ascending),
        arguments(descendingTimerWheel, descending));
  }

  @ParameterizedTest @MethodSource("clock")
  void iterator_fixed(long clock) {
    var timerWheel = new TimerWheel<Int, Int>();

    timerWheel.nanos = clock;
    var input = IntStream.range(0, 21).mapToObj(i -> {
      var timer = new Timer(clock + TimeUnit.SECONDS.toNanos(2L << i));
      timerWheel.schedule(timer);
      return timer.getKey();
    }).collect(toImmutableList());

    var ascending = Streams.stream(timerWheel.iterator())
        .limit(input.size() + 1)
        .map(node -> requireNonNull(node.getKey())).collect(toImmutableList());
    assertThat(ascending).containsExactlyElementsIn(input).inOrder();

    var descending = Streams.stream(timerWheel.descendingIterator())
        .limit(input.size() + 1)
        .map(node -> requireNonNull(node.getKey())).collect(toImmutableList());
    assertThat(descending).containsExactlyElementsIn(input.reverse()).inOrder();
  }

  @RepeatedTest(25)
  void iterator_random() {
    var timerWheel = new TimerWheel<Int, Int>();

    int range = ThreadLocalRandom.current().nextInt(0, 1000);
    timerWheel.nanos = ThreadLocalRandom.current().nextLong(
        TimeUnit.MILLISECONDS.toNanos(500), TimeUnit.DAYS.toNanos(7));
    var timers = IntStream.range(0, range).mapToLong(i -> {
      return ThreadLocalRandom.current().nextLong(
          TimeUnit.SECONDS.toNanos(1), TimeUnit.DAYS.toNanos(7));
    }).sorted().mapToObj(Timer::new).collect(toImmutableList());
    for (var timer : timers) {
      timerWheel.schedule(timer);
    }

    var keys = timers.stream().map(Timer::getKey).collect(toImmutableList());
    var ascending = Streams.stream(timerWheel.iterator())
        .limit(range + 1).map(node -> requireNonNull(node.getKey())).collect(toImmutableList());
    assertThat(ascending).containsExactlyElementsIn(keys);
    @SuppressWarnings("null")
    var ascendingSnapshot = snapshot(timerWheel, /* ascending= */ true).stream()
        .map(TimerWheelTest::longToInt).collect(toImmutableList());
    assertThat(ascending).containsExactlyElementsIn(ascendingSnapshot).inOrder();

    var descending = Streams.stream(timerWheel.descendingIterator())
        .limit(range + 1).map(node -> requireNonNull(node.getKey())).collect(toImmutableList());
    assertThat(descending).containsExactlyElementsIn(keys);
    @SuppressWarnings("null")
    var descendingSnapshot = snapshot(timerWheel, /* ascending= */ false).stream()
        .map(TimerWheelTest::longToInt).collect(toImmutableList());
    assertThat(descending).containsExactlyElementsIn(descendingSnapshot).inOrder();
  }

  @Test
  void sentinel_ignored() {
    var node = new Sentinel<>();
    node.setValue(new Object(), null);
    node.retire();
    node.die();

    assertThat(node.getKey()).isNull();
    assertThat(node.getValue()).isNull();
    assertThat(node.containsValue(new Object())).isFalse();
    assertThat(node.isAlive()).isFalse();
    assertThat(node.isRetired()).isFalse();
    assertThat(node.isDead()).isFalse();
  }

  @Test
  void sentinel_unsupported() {
    var node = new Sentinel<>();
    assertThrows(UnsupportedOperationException.class, node::getKeyReference);
    assertThrows(UnsupportedOperationException.class, node::getValueReference);
    assertThrows(UnsupportedOperationException.class, node::getKeyReferenceOrNull);
  }

  /** Returns a snapshot roughly ordered by the expiration time. */
  private static List<Long> snapshot(TimerWheel<Int, Int> timerWheel, boolean ascending) {
    var snapshot = new ArrayList<Long>();
    int startLevel = ascending ? 0 : timerWheel.wheel.length - 1;
    Function<Node<?, ?>, Node<?, ?>> successor =
        ascending ? Node::getNextInVariableOrder : Node::getPreviousInVariableOrder;
    for (int i = 0; i < timerWheel.wheel.length; i++) {
      int indexOffset = ascending ? i : -i;
      int index = startLevel + indexOffset;
      @SuppressWarnings("Varifier")
      int ticks = (int) (timerWheel.nanos >>> SHIFT[index]);
      int bucketMask = (timerWheel.wheel[index].length - 1);
      int startBucket = (ticks & bucketMask) + (ascending ? 1 : 0);
      for (int j = 0; j < timerWheel.wheel[index].length; j++) {
        int bucketOffset = ascending ? j : -j;
        var sentinel = timerWheel.wheel[index][(startBucket + bucketOffset) & bucketMask];
        for (var node = successor.apply(sentinel); node != sentinel; node = successor.apply(node)) {
          if ((node.getKey() != null) && (node.getValue() != null) && node.isAlive()) {
            snapshot.add(node.getVariableTime());
          }
        }
      }
    }
    return snapshot;
  }

  @SuppressWarnings({"SystemOut", "unused"})
  @SuppressFBWarnings("UPM_UNCALLED_PRIVATE_METHOD")
  private static void printTimerWheel(TimerWheel<?, ?> timerWheel) {
    var builder = new StringBuilder();
    for (int i = 0; i < timerWheel.wheel.length; i++) {
      @SuppressWarnings("Varifier")
      int ticks = (int) (timerWheel.nanos >>> SHIFT[i]);
      int bucketMask = (timerWheel.wheel[i].length - 1);
      int index = (ticks & bucketMask);
      var buckets = new TreeMap<String, List<Object>>();
      for (int j = 0; j < timerWheel.wheel[i].length; j++) {
        var events = new ArrayList<>();
        for (var node = timerWheel.wheel[i][j].getNextInVariableOrder();
             node != timerWheel.wheel[i][j]; node = node.getNextInVariableOrder()) {
          events.add(requireNonNull(node.getKey()));
        }
        if (j == index) {
          buckets.put("*" + j, events);
        } else if (!events.isEmpty()) {
          buckets.put(Integer.toString(j), events);
        }
      }
      builder.append(" - Wheel #").append(i + 1).append(": ").append(buckets).append('\n');
    }
    System.err.printf(US, "%nCurrent state:%n%s%n%n", builder.deleteCharAt(builder.length() - 1));
  }

  private static Int longToInt(long l) {
    return Int.valueOf(Hashing.murmur3_128().hashLong(l).asInt());
  }

  @NullUnmarked
  private static final class Timer extends Node<@NonNull Int, @NonNull Int> {
    @Nullable Node<@NonNull Int, @NonNull Int> prev;
    @Nullable Node<@NonNull Int, @NonNull Int> next;
    long variableTime;

    Timer(long accessTime) {
      setVariableTime(accessTime);
    }

    @Override public long getVariableTime() {
      return variableTime;
    }
    @Override public void setVariableTime(long variableTime) {
      this.variableTime = variableTime;
    }
    @Override public Node<@NonNull Int, @NonNull Int> getPreviousInVariableOrder() {
      return prev;
    }
    @SuppressFBWarnings("NP_METHOD_PARAMETER_TIGHTENS_ANNOTATION")
    @Override public void setPreviousInVariableOrder(
        @Nullable Node<@NonNull Int, @NonNull Int> prev) {
      this.prev = prev;
    }
    @Override public Node<@NonNull Int, @NonNull Int> getNextInVariableOrder() {
      return next;
    }
    @SuppressFBWarnings("NP_METHOD_PARAMETER_TIGHTENS_ANNOTATION")
    @Override public void setNextInVariableOrder(@Nullable Node<@NonNull Int, @NonNull Int> next) {
      this.next = next;
    }

    @Override public Int getKey() { return longToInt(variableTime); }
    @Override public Object getKeyReference() { throw new UnsupportedOperationException(); }
    @Override public Object getKeyReferenceOrNull() { throw new UnsupportedOperationException(); }
    @Override public Int getValue() { return requireNonNull(getKey()).negate(); }
    @Override public Object getValueReference() { throw new UnsupportedOperationException(); }
    @Override public void setValue(Int value, ReferenceQueue<Int> referenceQueue) {}
    @Override public boolean containsValue(@NonNull Object value) { return false; }
    @Override public boolean isAlive() { return true; }
    @Override public boolean isRetired() { return false; }
    @Override public boolean isDead() { return false; }
    @Override public void retire() {}
    @Override public void die() {}
  }
}
