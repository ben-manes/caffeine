/*
 * Copyright 2016 Ben Manes. All Rights Reserved.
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

import static com.github.benmanes.caffeine.testing.Threads.executor;
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.util.concurrent.Uninterruptibles.awaitUninterruptibly;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import com.github.benmanes.caffeine.testing.Threads;
import com.google.errorprone.annotations.Var;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * @author ben.manes@gmail.com (Ben Manes)
 */
@SuppressFBWarnings("SEC_SIDE_EFFECT_CONSTRUCTOR")
@SuppressWarnings({"ClassEscapesDefinedScope", "PMD.LooseCoupling"})
final class MpscGrowableArrayQueueTest {
  private static final int NUM_PRODUCERS = 10;
  private static final int PRODUCE = 100;

  private static final int POPULATED_SIZE = 10;
  private static final int FULL_SIZE = 32;

  /* --------------- Constructor --------------- */

  @Test
  void constructor_initialCapacity_tooSmall() {
    assertThrows(IllegalArgumentException.class, () ->
        new MpscGrowableArrayQueue<Integer>(/* initialCapacity= */ 1, /* maxCapacity= */ 4));
  }

  @Test
  void constructor_maxCapacity_tooSmall() {
    assertThrows(IllegalArgumentException.class, () ->
        new MpscGrowableArrayQueue<Integer>(/* initialCapacity= */ 2, /* maxCapacity= */ 2));
  }

  @Test
  void constructor_inverted() {
    assertThrows(IllegalArgumentException.class, () ->
        new MpscGrowableArrayQueue<Integer>(/* initialCapacity= */ 8, /* maxCapacity= */ 4));
  }

  @Test
  void constructor() {
    var queue = new MpscGrowableArrayQueue<Integer>(/* initialCapacity= */ 4, /* maxCapacity= */ 8);
    assertThat(queue.capacity()).isEqualTo(8);

    // Rounding the initial capacity to the maximum is valid
    assertThat(new MpscGrowableArrayQueue<>(3, 4).capacity()).isEqualTo(4);
  }

  /* --------------- Size --------------- */

  @Test
  void size_whenEmpty() {
    var queue = makePopulated(0);
    assertThat(queue.size()).isEqualTo(0);
  }

  @Test
  void size_whenPopulated() {
    var queue = makePopulated(POPULATED_SIZE);
    assertThat(queue.size()).isEqualTo(POPULATED_SIZE);
  }

  /* --------------- Offer --------------- */

  @Test
  void offer_whenEmpty() {
    var queue = makePopulated(0);
    assertThat(queue.offer(1)).isTrue();
    assertThat(queue).hasSize(1);
  }

  @Test
  void offer_whenPopulated() {
    var queue = makePopulated(POPULATED_SIZE);
    assertThat(queue.offer(1)).isTrue();
    assertThat(queue).hasSize(POPULATED_SIZE + 1);
  }

  @Test
  void offer_growAfterDrain() {
    var queue = new MpscGrowableArrayQueue<Integer>(4, 8);
    for (int i = 0; i < 3; i++) {
      assertThat(queue.offer(i)).isTrue();
      assertThat(queue.poll()).isEqualTo(i);
    }

    // The first resize now sees a nonzero consumer index
    for (int i = 0; i < queue.capacity(); i++) {
      assertThat(queue.offer(i)).isTrue();
    }
    assertThat(queue.offer(-1)).isFalse();
    for (int i = 0; i < queue.capacity(); i++) {
      assertThat(queue.relaxedPoll()).isEqualTo(i);
    }
    assertThat(queue.relaxedPoll()).isNull();
  }

  @Test
  void offer_whenFull() {
    var queue = makePopulated(FULL_SIZE);
    assertThat(queue.offer(1)).isFalse();
    assertThat(queue).hasSize(FULL_SIZE);
  }

  @Test
  void relaxedOffer_whenEmpty() {
    var queue = makePopulated(0);
    assertThat(queue.relaxedOffer(1)).isTrue();
    assertThat(queue).hasSize(1);
  }

  @Test
  void relaxedOffer_whenPopulated() {
    var queue = makePopulated(POPULATED_SIZE);
    assertThat(queue.relaxedOffer(1)).isTrue();
    assertThat(queue).hasSize(POPULATED_SIZE + 1);
  }

  @Test
  void relaxedOffer_whenFull() {
    var queue = makePopulated(FULL_SIZE);
    assertThat(queue.relaxedOffer(1)).isFalse();
    assertThat(queue).hasSize(FULL_SIZE);
  }

  /* --------------- Poll --------------- */

  @Test
  void poll_whenEmpty() {
    var queue = makePopulated(0);
    assertThat(queue.poll()).isNull();
  }

  @Test
  void poll_whenPopulated() {
    var queue = makePopulated(POPULATED_SIZE);
    assertThat(queue.poll()).isEqualTo(0);
    assertThat(queue).hasSize(POPULATED_SIZE - 1);
  }

  @Test
  void poll_toEmpty() {
    var queue = makePopulated(FULL_SIZE);
    for (int i = 0; i < FULL_SIZE; i++) {
      assertThat(queue.poll()).isEqualTo(i);
    }
    assertThat(queue.poll()).isNull();
    assertThat(queue).isEmpty();
  }

  @Test
  void relaxedPoll_whenEmpty() {
    var queue = makePopulated(0);
    assertThat(queue.relaxedPoll()).isNull();
  }

  @Test
  void relaxedPoll_whenPopulated() {
    var queue = makePopulated(POPULATED_SIZE);
    assertThat(queue.relaxedPoll()).isEqualTo(0);
    assertThat(queue).hasSize(POPULATED_SIZE - 1);
  }

  @Test
  void relaxedPoll_toEmpty() {
    var queue = makePopulated(FULL_SIZE);
    for (int i = 0; i < FULL_SIZE; i++) {
      assertThat(queue.relaxedPoll()).isEqualTo(i);
    }
    assertThat(queue.relaxedPoll()).isNull();
    assertThat(queue).isEmpty();

    // The first drain crossed several arrays. Revisit every slot in the final array
    // while empty, before a producer can overwrite a stale element.
    for (int i = 0; i < FULL_SIZE; i++) {
      assertThat(queue.offer(i)).isTrue();
      assertThat(queue.relaxedPoll()).isEqualTo(i);
      assertThat(queue.relaxedPoll()).isNull();
    }
  }

  /* --------------- Peek --------------- */

  @Test
  void peek_whenEmpty() {
    var queue = makePopulated(0);
    assertThat(queue.peek()).isNull();
  }

  @Test
  void peek_whenPopulated() {
    var queue = makePopulated(POPULATED_SIZE);
    assertThat(queue.peek()).isEqualTo(0);
    assertThat(queue).hasSize(POPULATED_SIZE);
  }

  @Test
  void peek_toEmpty() {
    var queue = makePopulated(FULL_SIZE);
    for (int i = 0; i < FULL_SIZE; i++) {
      assertThat(queue.peek()).isEqualTo(i);
      assertThat(queue.poll()).isEqualTo(i);
    }
    assertThat(queue.peek()).isNull();
  }

  @Test
  void relaxedPeek_whenEmpty() {
    var queue = makePopulated(0);
    assertThat(queue.relaxedPeek()).isNull();
  }

  @Test
  void relaxedPeek_whenPopulated() {
    var queue = makePopulated(POPULATED_SIZE);
    assertThat(queue.relaxedPeek()).isEqualTo(0);
    assertThat(queue).hasSize(POPULATED_SIZE);
  }

  @Test
  void relaxedPeek_toEmpty() {
    var queue = makePopulated(FULL_SIZE);
    for (int i = 0; i < FULL_SIZE; i++) {
      assertThat(queue.relaxedPeek()).isEqualTo(i);
      assertThat(queue.poll()).isEqualTo(i);
    }
    assertThat(queue.relaxedPeek()).isNull();
  }

  /* --------------- Miscellaneous --------------- */

  @Test
  void iterator() {
    var queue = makePopulated(FULL_SIZE);
    assertThrows(UnsupportedOperationException.class, queue::iterator);
  }

  @Test
  void inspection() {
    var queue = makePopulated(POPULATED_SIZE);
    assertThat(queue.currentConsumerIndex()).isEqualTo(0);
    assertThat(queue.currentProducerIndex()).isEqualTo(POPULATED_SIZE);
    assertThat(queue.isEmpty()).isFalse();
    assertThat(queue.poll()).isEqualTo(0);
    assertThat(queue.currentConsumerIndex()).isEqualTo(1);
  }

  @Test
  void getNextBufferSize_invalid() {
    var queue = makePopulated(FULL_SIZE);
    var buffer = new Integer[FULL_SIZE + 1];
    assertThrows(IllegalStateException.class, () -> queue.getNextBufferSize(buffer));
  }

  @Test
  void toString_nondescript() {
    var empty = makePopulated(0);
    var full = makePopulated(FULL_SIZE);
    assertThat(empty.toString()).contains(empty.getClass().getSimpleName());
    assertThat(full.toString()).contains(empty.getClass().getSimpleName());
  }

  /* --------------- Concurrency --------------- */

  @Test
  @SuppressWarnings("StatementWithEmptyBody")
  void oneProducer_oneConsumer() {
    var queue = makePopulated(0);
    var latch = new CountDownLatch(2);
    var polled = new ArrayList<Integer>(PRODUCE);
    var producer = CompletableFuture.runAsync(() -> {
      latch.countDown();
      awaitUninterruptibly(latch);
      for (int i = 0; i < PRODUCE; i++) {
        while (!queue.offer(i)) { /* produce */ }
      }
    }, executor);
    var consumer = CompletableFuture.runAsync(() -> {
      latch.countDown();
      awaitUninterruptibly(latch);
      for (int i = 0; i < PRODUCE; i++) {
        @Var Integer e;
        while ((e = queue.poll()) == null) { /* consume */ }
        polled.add(e);
      }
    }, executor);

    // Checked after the join, so a failed check cannot stop the consumer while the producer spins
    // on a full queue; the bound turns a lost element into a failure rather than a hang
    CompletableFuture.allOf(producer, consumer).orTimeout(1, TimeUnit.MINUTES).join();
    assertThat(polled).hasSize(PRODUCE);
    assertThat(polled).isInStrictOrder();
    assertThat(queue).isEmpty();
  }

  @Test
  void manyProducers_noConsumer() {
    var queue = makePopulated(0);
    var count = new AtomicInteger();
    Threads.runConcurrently(NUM_PRODUCERS, () -> {
      for (int i = 0; i < PRODUCE; i++) {
        if (queue.offer(i)) {
          count.incrementAndGet();
        }
      }
    });
    assertThat(queue).hasSize(count.get());
  }

  @Test
  @SuppressWarnings("StatementWithEmptyBody")
  void manyProducers_oneConsumer() {
    var queue = makePopulated(0);
    var latch = new CountDownLatch(NUM_PRODUCERS + 1);
    var consumer = CompletableFuture.runAsync(() -> {
      latch.countDown();
      awaitUninterruptibly(latch);
      for (int i = 0; i < (NUM_PRODUCERS * PRODUCE); i++) {
        while (queue.poll() == null) { /* consume */ }
      }
    }, executor);
    Threads.runConcurrently(NUM_PRODUCERS, () -> {
      latch.countDown();
      awaitUninterruptibly(latch);
      for (int i = 0; i < PRODUCE; i++) {
        while (!queue.offer(i)) { /* produce */ }
      }
    });
    consumer.join();
    assertThat(queue).isEmpty();
  }

  @Test
  void offer_unknownResult() {
    var queue = new MpscGrowableArrayQueue<Integer>(2, 8) {
      @Override int offerSlowPath(long mask, long pIndex, long producerLimit) {
        return -1;
      }
    };
    queue.producerLimit = 0;
    assertThat(queue.offer(1)).isTrue();
    assertThat(queue.poll()).isEqualTo(1);
  }

  @Test
  void offer_resizeFails() {
    var queue = new MpscGrowableArrayQueue<Integer>(2, 8) {
      @Override protected long availableInQueue(long pIndex, long cIndex) {
        return -1;
      }
      @Override int offerSlowPath(long mask, long pIndex, long producerLimit) {
        return 3;
      }
    };
    queue.producerLimit = 0;
    assertThrows(IllegalStateException.class, () -> queue.offer(1));
  }

  @Test
  void offer_resizeOutOfMemory() {
    var failOnAllocate = new AtomicBoolean();
    var queue = new MpscGrowableArrayQueue<>(4, 16) {
      @Override @Nullable Object[] allocate(int capacity) {
        if (failOnAllocate.get()) {
          throw new OutOfMemoryError();
        }
        return super.allocate(capacity);
      }
    };

    // Fill until the next offer triggers a resize
    while (queue.size() < 3) {
      assertThat(queue.offer(queue.size())).isTrue();
    }

    // Fail the resize allocation and verify OOME is thrown
    failOnAllocate.set(true);
    assertThrows(OutOfMemoryError.class, () -> queue.offer(99));

    // Verify the queue is still usable after the OOME
    failOnAllocate.set(false);
    assertThat(queue.offer(99)).isTrue();
    assertThat(queue).hasSize(4);
    for (int i = 0; i < 4; i++) {
      assertThat(queue.poll()).isNotNull();
    }
    assertThat(queue).isEmpty();
  }

  @Test
  void offer_resizeOutOfMemory_concurrent() throws Exception {
    var failOnAllocate = new AtomicBoolean();
    var resizing = new CountDownLatch(1);
    var releaseOome = new CountDownLatch(1);
    var queue = new MpscGrowableArrayQueue<>(4, 16) {
      @Override @Nullable Object[] allocate(int capacity) {
        if (failOnAllocate.compareAndSet(true, false)) {
          resizing.countDown();
          awaitUninterruptibly(releaseOome);
          throw new OutOfMemoryError();
        }
        return super.allocate(capacity);
      }
    };

    while (queue.size() < 3) {
      assertThat(queue.offer(queue.size())).isTrue();
    }
    failOnAllocate.set(true);

    // Producer A: triggers resize, blocks in allocate while producerIndex is odd
    var producerA = executor.submit(() ->
        assertThrows(OutOfMemoryError.class, () -> queue.offer(99)));
    awaitUninterruptibly(resizing);
    int sizeDuringResize = queue.size();

    // Producer B: offers while A holds producerIndex odd and must make progress after A throws
    var producerB = executor.submit(() -> assertThat(queue.offer(100)).isTrue());

    // Release A's OOME. The catch in resize() restores producerIndex, unblocking B.
    releaseOome.countDown();

    producerA.get(10, TimeUnit.SECONDS);
    producerB.get(10, TimeUnit.SECONDS);
    assertThat(sizeDuringResize).isEqualTo(3);

    assertThat(queue).hasSize(4);
    for (int i = 0; i < 4; i++) {
      assertThat(queue.poll()).isNotNull();
    }
    assertThat(queue).isEmpty();
  }

  private static MpscGrowableArrayQueue<Integer> makePopulated(int items) {
    var queue = new MpscGrowableArrayQueue<Integer>(4, FULL_SIZE);
    for (int i = 0; i < items; i++) {
      queue.add(i);
    }
    return queue;
  }
}
