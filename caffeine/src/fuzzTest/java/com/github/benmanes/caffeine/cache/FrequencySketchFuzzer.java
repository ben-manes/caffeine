/*
 * Copyright 2025 Ben Manes. All Rights Reserved.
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

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static java.util.Objects.requireNonNull;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.FuzzTest;
import com.google.common.collect.Range;
import com.google.errorprone.annotations.Var;

/**
 * A fuzzer that exercises the {@link FrequencySketch} by generating random sequences of increment
 * and ensureCapacity operations. The sketch's frequency estimates are validated against a reference
 * model to ensure the count-min sketch invariants hold: frequencies are bounded [0, 15], never
 * negative, and the sketch correctly ages counters on reset.
 */
final class FrequencySketchFuzzer {
  private static final Range<Integer> FREQUENCY_RANGE = Range.closed(0, 15);
  private static final Operation[] OPERATIONS = Operation.values();

  // These tests require the environment variable JAZZER_FUZZ=1 to try new input arguments

  @FuzzTest(maxDuration = "2m")
  void sketch(FuzzedDataProvider data) {
    long capacity = data.consumeInt(1, 4096);
    var sketch = new FrequencySketch();
    sketch.ensureCapacity(capacity);

    // Reference model: exact counts per item, capped at 15
    var counts = new HashMap<Integer, Integer>();
    @Var boolean hasReset = false;
    @Var boolean aged = false;

    int operations = data.consumeInt(0, 500);
    for (int i = 0; i < operations; i++) {
      var operation = OPERATIONS[data.consumeInt(0, OPERATIONS.length - 1)];
      switch (operation) {
        case ENSURE_CAPACITY: {
          hasReset = ensureCapacity(data, sketch, counts, hasReset);
          break;
        }
        case INCREMENT: {
          hasReset = increment(data, sketch, counts, hasReset);
          break;
        }
        case QUERY: {
          query(data, sketch, counts);
          break;
        }
        case AGE: {
          if (!aged) {
            aged = true;
            hasReset = age(data, sketch);
          }
          break;
        }
      }
    }

    validate(sketch, counts, hasReset);
  }

  private static boolean ensureCapacity(FuzzedDataProvider data,
      FrequencySketch sketch, Map<Integer, Integer> counts, boolean hasReset) {
    long newCapacity = data.consumeInt(1, 8192);
    int sizeBefore = sketch.table.length;
    sketch.ensureCapacity(newCapacity);

    if (sketch.table.length > sizeBefore) {
      // Resized: all counts were cleared
      counts.clear();
      return false;
    }
    return hasReset;
  }

  @SuppressWarnings("null")
  private static boolean increment(FuzzedDataProvider data,
      FrequencySketch sketch, Map<Integer, Integer> counts, boolean hasReset) {
    int item = data.consumeInt();
    boolean reset = incrementAndCheck(sketch, item);
    int count = requireNonNull(counts.merge(item, 1, Integer::sum));
    if (!hasReset && !reset) {
      checkLowerBound(sketch, item, count);
    }
    return hasReset || reset;
  }

  /** Checks the counters and sample clock, returning whether this increment aged the sketch. */
  private static boolean incrementAndCheck(FrequencySketch sketch, int item) {
    // The minimum is saturated only when none of the four counters can advance
    int frequency = sketch.frequency(item);
    int expectedSize = sketch.size + ((frequency < 15) ? 1 : 0);
    int expectedFrequency = Math.min(15, frequency + 1);
    boolean reset = (expectedSize == sketch.sampleSize);
    sketch.increment(item);
    if (reset) {
      assertThat(sketch.size).isAtMost(expectedSize / 2);
      assertThat(sketch.frequency(item)).isEqualTo(expectedFrequency >>> 1);
    } else {
      assertThat(sketch.size).isEqualTo(expectedSize);
      assertThat(sketch.frequency(item)).isEqualTo(expectedFrequency);
    }
    return reset;
  }

  /** Increments distinct items until the sketch ages its counters, which it must do in time. */
  private static boolean age(FuzzedDataProvider data, FrequencySketch sketch) {
    int start = data.consumeInt();
    int sampleSize = sketch.sampleSize;
    for (int i = 0; i < (2 * sampleSize); i++) {
      int sizeBefore = sketch.size;
      if (sizeBefore < (sampleSize - 1)) {
        sketch.increment(start + i);
        if (sketch.size < sizeBefore) {
          throw new AssertionError("premature reset at size " + sizeBefore);
        }
      } else if (incrementAndCheck(sketch, start + i)) {
        return true;
      }
    }
    throw new AssertionError("no reset after " + (2 * sampleSize) + " increments");
  }

  /** A count-min estimate is never below the item's exact count, short of saturation. */
  private static void checkLowerBound(FrequencySketch sketch, int item, int count) {
    assertWithMessage("frequency(%s) undercounts %s increments", item, count)
        .that(sketch.frequency(item)).isAtLeast(Math.min(count, FREQUENCY_RANGE.upperEndpoint()));
  }

  private static void query(FuzzedDataProvider data,
      FrequencySketch sketch, Map<Integer, Integer> counts) {
    int item = data.consumeInt();
    int freq = sketch.frequency(item);

    // Frequency must be in [0, 15]
    assertWithMessage("frequency(%s) out of bounds on query", item)
        .that(freq).isIn(FREQUENCY_RANGE);

    // If this item was never incremented, frequency should be low (probabilistic,
    // so we allow some false positives but it should never exceed max)
    if (!counts.containsKey(item)) {
      assertWithMessage("frequency(%s) for never-incremented item", item).that(freq)
          .isAtMost(FREQUENCY_RANGE.upperEndpoint());
    }
  }

  private static void validate(FrequencySketch sketch,
      Map<Integer, Integer> counts, boolean hasReset) {
    // After all operations, validate global invariants
    // 1. Every item in the reference model should have a non-negative frequency
    for (var entry : counts.entrySet()) {
      int freq = sketch.frequency(entry.getKey());
      assertWithMessage("frequency(%s) is negative", entry.getKey())
          .that(freq).isAtLeast(FREQUENCY_RANGE.lowerEndpoint());
      assertWithMessage("frequency(%s) exceeds max", entry.getKey())
          .that(freq).isAtMost(FREQUENCY_RANGE.upperEndpoint());
    }

    // 2. Size should be non-negative and bounded by sampleSize
    assertWithMessage("sketch.size should be non-negative")
        .that(sketch.size).isAtLeast(0);
    assertWithMessage("sketch.size should be at most sampleSize")
        .that(sketch.size).isAtMost(sketch.sampleSize);

    // 3. Until a reset ages the counters, no estimate is below its item's exact count. Collisions
    // only raise estimates, so items are not ranked against each other.
    if (!hasReset) {
      for (var entry : counts.entrySet()) {
        checkLowerBound(sketch, entry.getKey(), entry.getValue());
      }
    }
  }

  @Test
  void collisionsDoNotFailTheOracle() {
    // A valid sketch whose collisions lift item 0's estimate above item 1's, though item 1 was
    // incremented more often
    var sketch = new FrequencySketch();
    sketch.ensureCapacity(256);
    var counts = new HashMap<Integer, Integer>();
    for (int item : new int[] {0, 1, 1, 839, 1101, 2084, 2138, 2735, 2933, 2951}) {
      sketch.increment(item);
      counts.merge(item, 1, Integer::sum);
    }
    validate(sketch, counts, /* hasReset= */ false);
  }

  private enum Operation { INCREMENT, ENSURE_CAPACITY, QUERY, AGE }
}
