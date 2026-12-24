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

import static com.github.benmanes.caffeine.cache.Buffer.FULL;
import static com.github.benmanes.caffeine.cache.Buffer.SUCCESS;
import static com.google.common.truth.Truth.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

import org.junit.jupiter.api.Test;

import com.google.common.collect.Range;
import com.google.errorprone.annotations.Var;

/**
 * The test cases for the {@link DiscardingBuffer}.
 *
 * @author ben.manes@gmail.com (Ben Manes)
 */
final class DiscardingBufferTest {

  @Test
  void disabled() {
    var buffer = Buffer.<Integer>disabled();
    for (int i = 0; i < 64_000; i++) {
      assertThat(buffer.offer(i)).isEqualTo(SUCCESS);
    }
    checkStoresNothing(buffer);
  }

  @Test
  void sampled() {
    @Var int full = 0;
    var buffer = Buffer.<Integer>sampled();
    for (int i = 0; i < 64_000; i++) {
      int result = buffer.offer(i);
      assertThat(result).isAnyOf(SUCCESS, FULL);
      if (result == FULL) {
        full++;
      }
    }

    // Eight standard deviations around the expected 1,000 distinguish one in 64 from one in 128
    assertThat(full).isIn(Range.closed(750, 1_250));
    checkStoresNothing(buffer);
  }

  @Test
  void oneClass() {
    // The JIT inlines the cache's offers for at most two classes, and BoundedBuffer is the other
    assertThat(Buffer.sampled().getClass()).isEqualTo(Buffer.disabled().getClass());
  }

  private static void checkStoresNothing(Buffer<Integer> buffer) {
    assertThat(buffer.size()).isEqualTo(0);
    assertThat(buffer.reads()).isEqualTo(0);
    assertThat(buffer.writes()).isEqualTo(0);
    buffer.drainTo(e -> fail("Unexpected element: " + e));
  }
}
