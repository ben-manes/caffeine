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

import static com.github.benmanes.caffeine.cache.LincheckOptions.modelChecking;
import static java.util.Objects.requireNonNull;
import static org.jetbrains.lincheck.LincheckSettings.MemoryModel.RelaxedJava;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.ConcurrentMap;

import org.jetbrains.lincheck.Lincheck;
import org.junit.jupiter.api.Test;

/**
 * Checks the memory consistency guarantee of {@link ConcurrentMap} for in-place replacements.
 *
 * @author ben.manes@gmail.com (Ben Manes)
 */
final class PublicationLincheckTest {

  /**
   * A replacement reuses the published node. A reader that gets the new value must also see
   * the writer's prior actions, even a write to a location independent of the value.
   */
  @Test
  @SuppressWarnings("CheckReturnValue")
  void compute_publishesPriorWrite() {
    // Initialize the generated factory outside the relaxed model checker
    newMap();
    Lincheck.runConcurrentTest(modelChecking().invocationsPerIteration, RelaxedJava, () -> {
      var map = newMap();
      var result = new Observation();
      var writer = new Thread(() -> map.compute(0, (key, oldValue) -> {
        result.marker = 1;
        return 2;
      }));
      var reader = new Thread(() -> {
        result.value = requireNonNull(map.get(0));
        result.observedMarker = result.marker;
      });
      try {
        writer.start();
        reader.start();
        writer.join();
        reader.join();
      } catch (InterruptedException e) {
        throw new AssertionError(e);
      }

      if (result.value == 2) {
        assertEquals(1, result.observedMarker, "replacement visible before the marker");
      } else {
        assertEquals(1, result.value);
      }
    });
  }

  private static ConcurrentMap<Integer, Integer> newMap() {
    Cache<Integer, Integer> cache = Caffeine.newBuilder()
        .maximumSize(10)
        .executor(task -> {})
        .build();
    cache.put(0, 1);
    return cache.asMap();
  }

  static final class Observation {
    int marker;
    int value;
    int observedMarker;
  }
}
