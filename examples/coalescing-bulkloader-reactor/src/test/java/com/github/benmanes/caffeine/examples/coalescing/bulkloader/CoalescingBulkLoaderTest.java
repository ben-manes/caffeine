/*
 * Copyright 2019 Guus C. Bloemsma. All Rights Reserved.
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
package com.github.benmanes.caffeine.examples.coalescing.bulkloader;

import static com.google.common.truth.Truth.assertThat;
import static java.util.stream.Collectors.toMap;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.google.common.collect.Range;

/**
 * @author guus@bloemsma.net (Guus C. Bloemsma)
 * @author ben.manes@gmail.com (Ben Manes)
 */
final class CoalescingBulkLoaderTest {

  @Test
  void maxTime() throws Exception {
    var maxTime = Duration.ofMillis(50);
    var end = new AtomicReference<Long>();
    var loader = new CoalescingBulkLoader.Builder<Integer, Integer>()
        .mappingFunction(keys -> {
          end.set(System.nanoTime());
          return keys.stream().collect(toMap(key -> key, key -> -key));
        })
        .maxTime(maxTime)
        .parallelism(3)
        .maxSize(5)
        .build();
    var cache = Caffeine.newBuilder().buildAsync(loader);

    var start = System.nanoTime();
    assertThat(cache.get(1).get(5, TimeUnit.SECONDS)).isEqualTo(-1);

    long delay = TimeUnit.NANOSECONDS.toMillis(end.get() - start);
    assertThat(delay).isIn(Range.closed(maxTime.toMillis(), (long) (1.5 * maxTime.toMillis())));
  }

  @Test
  void maxSize() throws Exception {
    int maxSize = 5;
    int requests = 5 * maxSize;
    var maxTime = Duration.ofSeconds(1);
    var end = new AtomicReference<Long>();
    var batchSizes = new ConcurrentLinkedQueue<Integer>();
    var loader = new CoalescingBulkLoader.Builder<Integer, Integer>()
        .mappingFunction(keys -> {
          end.set(System.nanoTime());
          batchSizes.add(keys.size());
          return keys.stream().collect(toMap(key -> key, key -> -key));
        })
        .maxTime(maxTime)
        .maxSize(maxSize)
        .parallelism(3)
        .build();
    var cache = Caffeine.newBuilder().buildAsync(loader);

    var start = System.nanoTime();
    var results = new HashMap<Integer, CompletableFuture<Integer>>();
    for (int i = 0; i < requests; i++) {
      results.put(i, cache.get(i));
    }

    for (var result : results.entrySet()) {
      assertThat(result.getValue().get(5, TimeUnit.SECONDS)).isEqualTo(-result.getKey());
    }
    batchSizes.forEach(batchSize -> assertThat(batchSize).isAtMost(maxSize));
    assertThat(batchSizes).hasSize(requests / maxSize);

    long delay = TimeUnit.NANOSECONDS.toMillis(end.get() - start);
    assertThat(delay).isLessThan(maxTime.toMillis());
  }

  @Test
  void duplicateKeysInBatch() throws Exception {
    var loader = new CoalescingBulkLoader.Builder<Integer, Integer>()
        .mappingFunction(keys -> keys.stream().collect(toMap(key -> key, key -> -key)))
        .maxTime(Duration.ofMinutes(1))
        .parallelism(1)
        .maxSize(2)
        .build();
    var cache = Caffeine.newBuilder().buildAsync(loader);

    // Two loads of the same key fill one batch (invalidating the in-flight entry re-triggers a
    // load) so a duplicate key must complete both futures; size is the only trigger that can fire
    var first = cache.get(1);
    cache.synchronous().invalidate(1);
    var second = cache.get(1);

    assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(-1);
    assertThat(second.get(5, TimeUnit.SECONDS)).isEqualTo(-1);
    assertThat(cache.getAll(List.of(2, 3)).get(5, TimeUnit.SECONDS))
        .containsExactly(2, -2, 3, -3);
  }

  @Test
  void mappingFunctionThrows() {
    var loader = new CoalescingBulkLoader.Builder<Integer, Integer>()
        .mappingFunction(_ -> { throw new IllegalStateException("load failed"); })
        .maxTime(Duration.ofMillis(100))
        .parallelism(1)
        .maxSize(2)
        .build();
    var cache = Caffeine.newBuilder().buildAsync(loader);

    // A throwing mappingFunction must complete the futures exceptionally, not leave them hanging
    var error = assertThrows(ExecutionException.class, () -> cache.get(1).get(5, TimeUnit.SECONDS));
    assertThat(error).hasCauseThat().isInstanceOf(IllegalStateException.class);
  }

  @Test
  void mappingFunctionFailsThenRecovers() throws Exception {
    var calls = new AtomicInteger();
    var loader = new CoalescingBulkLoader.Builder<Integer, Integer>()
        .mappingFunction(keys -> {
          if (calls.getAndIncrement() == 0) {
            throw new IllegalStateException("load failed");
          }
          return keys.stream().collect(toMap(key -> key, key -> -key));
        })
        .maxTime(Duration.ofMinutes(1))
        .parallelism(1)
        .maxSize(2)
        .build();
    var cache = Caffeine.newBuilder().buildAsync(loader);

    // A failed batch must fail every future in it and leave the pipeline loading later batches
    var first = cache.get(1);
    var second = cache.get(2);
    var firstError = assertThrows(ExecutionException.class, () -> first.get(5, TimeUnit.SECONDS));
    var secondError = assertThrows(ExecutionException.class, () -> second.get(5, TimeUnit.SECONDS));
    assertThat(firstError).hasCauseThat().isInstanceOf(IllegalStateException.class);
    assertThat(secondError).hasCauseThat().isInstanceOf(IllegalStateException.class);
    assertThat(cache.getAll(List.of(3, 4)).get(5, TimeUnit.SECONDS))
        .containsExactly(3, -3, 4, -4);
  }

  @Test
  void invalidArguments() {
    var builder = new CoalescingBulkLoader.Builder<Integer, Integer>();
    assertThrows(IllegalArgumentException.class, () -> builder.maxSize(0));
    assertThrows(IllegalArgumentException.class, () -> builder.parallelism(0));
    assertThrows(IllegalArgumentException.class, () -> builder.maxTime(Duration.ZERO));
    assertThrows(IllegalArgumentException.class, () -> builder.maxTime(Duration.ofMillis(-1)));
  }

  @Test
  void missingRequiredFields() {
    assertThrows(NullPointerException.class, () ->
        new CoalescingBulkLoader.Builder<Integer, Integer>().build());
    assertThrows(IllegalStateException.class, () ->
        new CoalescingBulkLoader.Builder<Integer, Integer>()
            .mappingFunction(_ -> Map.of())
            .maxTime(Duration.ofMillis(1))
            .build());
  }
}
