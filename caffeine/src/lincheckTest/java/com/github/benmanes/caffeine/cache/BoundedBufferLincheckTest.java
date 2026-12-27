/*
 * Copyright 2015 Ben Manes. All Rights Reserved.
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

import static com.github.benmanes.caffeine.cache.Buffer.FAILED;
import static com.github.benmanes.caffeine.cache.Buffer.FULL;
import static com.github.benmanes.caffeine.cache.Buffer.SUCCESS;
import static com.github.benmanes.caffeine.cache.LincheckOptions.stress;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.function.ToIntBiFunction;

import org.jetbrains.lincheck.Lincheck;
import org.junit.jupiter.api.Test;

/**
 * The tests cases for the {@link BoundedBuffer}.
 *
 * @author ben.manes@gmail.com (Ben Manes)
 */
final class BoundedBufferLincheckTest {

  /** Each successful offer must have claimed its own slot. */
  @Test
  void ringBuffer_racingOffers() {
    Lincheck.runConcurrentTest(LincheckOptions.modelChecking().invocationsPerIteration, () -> {
      var ring = new BoundedBuffer.RingBuffer<>(0);
      int[] result = {FULL, FULL};
      var first = new Thread(() -> result[0] = ring.offer(1));
      var second = new Thread(() -> result[1] = ring.offer(2));
      try {
        first.start();
        second.start();
        first.join();
        second.join();
      } catch (InterruptedException e) {
        throw new AssertionError(e);
      }

      var drained = new ArrayList<Integer>();
      ring.drainTo(drained::add);
      assertEquals(0, drained.indexOf(0));
      for (int i = 0; i < result.length; i++) {
        assertEquals(drained.contains(i + 1) ? SUCCESS : FAILED, result[i]);
      }
      assertEquals(ring.writes(), drained.size());
    });
  }

  @Test
  void concurrent_offer() {
    Lincheck.runConcurrentTest(stress().invocationsPerIteration, () -> {
      try {
        int reads = 32;
        var buffer = new BoundedBuffer<Integer>();
        Runnable task = () -> {
          for (int i = 0; i < reads; i++) {
            int result = buffer.offer(i);
            assertTrue((result == SUCCESS) || (result == FAILED) || (result == FULL));
          }
        };
        var offer1 = new Thread(task);
        var offer2 = new Thread(task);
        offer1.start();
        offer2.start();
        offer1.join();
        offer2.join();
        assertTrue(buffer.size() >= BoundedBuffer.BUFFER_SIZE, () -> "Observed: " + buffer.size());
      } catch (InterruptedException e) {
        throw new AssertionError(e);
      }
    });
  }

  @Test
  void concurrent_drain_offer() {
    checkConcurrent(BoundedBuffer::offer);
  }

  @Test
  void concurrent_drain_expandOrRetry() {
    checkConcurrent((buffer, e) -> buffer.expandOrRetry(e, e, e, /* wasUncontended= */ false));
  }

  private static void checkConcurrent(ToIntBiFunction<BoundedBuffer<Integer>, Integer> writer) {
    Lincheck.runConcurrentTest(stress().invocationsPerIteration, () -> {
      try {
        int reads = 32;
        var drained = new ArrayList<Integer>();
        var accepted = new ArrayList<Integer>();
        var buffer = new BoundedBuffer<Integer>();
        var offer = new Thread(() -> {
          for (int i = 0; i < reads; i++) {
            int result = writer.applyAsInt(buffer, i);
            assertTrue((result == SUCCESS) || (result == FAILED) || (result == FULL));
            if (result == SUCCESS) {
              accepted.add(i);
            }
          }
        });
        var drain = new Thread(() -> buffer.drainTo(drained::add));
        offer.start();
        drain.start();
        offer.join();
        drain.join();

        // Every element the buffer took is drained once; FULL may also have taken the last slot
        buffer.drainTo(drained::add);
        assertTrue(drained.size() <= reads, () -> "Observed: " + drained);
        assertEquals(buffer.writes(), drained.size(), () -> "Drained: " + drained);
        assertEquals(buffer.reads(), buffer.writes());
        assertTrue(drained.containsAll(accepted), () -> accepted + " not in " + drained);
      } catch (InterruptedException e) {
        throw new AssertionError(e);
      }
    });
  }
}
