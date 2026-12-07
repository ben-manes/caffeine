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
import static com.github.benmanes.caffeine.cache.StripedBuffer.MAXIMUM_TABLE_SIZE;
import static com.github.benmanes.caffeine.cache.StripedBuffer.NCPU;
import static com.google.common.truth.Truth.assertThat;
import static java.util.Objects.requireNonNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import com.github.benmanes.caffeine.testing.Threads;
import com.google.common.base.MoreObjects;
import com.google.errorprone.annotations.Var;

/**
 * @author ben.manes@gmail.com (Ben Manes)
 */
@SuppressWarnings("ClassEscapesDefinedScope")
final class StripedBufferTest {
  private static final Integer ELEMENT = 1;

  @ParameterizedTest @MethodSource("buffers")
  void init_null(FakeBuffer<Integer> buffer) {
    assertThat(buffer.table).isNull();

    int result = buffer.offer(ELEMENT);
    assertThat(buffer.table).hasLength(1);
    assertThat(result).isEqualTo(SUCCESS);
  }

  @ParameterizedTest @MethodSource("buffers")
  @SuppressWarnings({"rawtypes", "unchecked"})
  void init_empty(FakeBuffer<Integer> buffer) {
    buffer.table = new Buffer[0];

    int result = buffer.offer(ELEMENT);
    assertThat(buffer.table).hasLength(1);
    assertThat(result).isEqualTo(SUCCESS);
  }

  @Test
  @SuppressWarnings({"rawtypes", "unchecked"})
  void attach_lockHeld() {
    var buffer = new FakeBuffer<Integer>(FAILED);
    buffer.table = new Buffer[1];
    buffer.tableBusy = 1;

    assertThat(buffer.expandOrRetry(ELEMENT, 0, 1, /* wasUncontended= */ true)).isEqualTo(FAILED);
    assertThat(requireNonNull(buffer.table)[0]).isNull();
    assertThat(buffer.tableBusy).isEqualTo(1);
  }

  @Test
  @SuppressWarnings({"rawtypes", "unchecked"})
  void attach_lockLost() {
    var buffer = Mockito.spy(new FakeBuffer<Integer>(FAILED));
    buffer.table = new Buffer[1];
    doAnswer(invocation -> {
      // another producer takes the lock after this one saw it free
      buffer.tableBusy = 1;
      return invocation.callRealMethod();
    }).doCallRealMethod().when(buffer).casTableBusy();

    assertThat(buffer.expandOrRetry(ELEMENT, 0, 1, /* wasUncontended= */ true)).isEqualTo(FAILED);
    assertThat(requireNonNull(buffer.table)[0]).isNull();
    assertThat(buffer.tableBusy).isEqualTo(1);
    verify(buffer).casTableBusy();
  }

  @Test
  @SuppressWarnings({"rawtypes", "unchecked"})
  void attach_slotFilled() {
    var buffer = Mockito.spy(new FakeBuffer<Integer>(FULL));
    Buffer[] table = new Buffer[1];
    buffer.table = table;
    doAnswer(invocation -> {
      // another producer attaches a buffer to the slot after this one saw it empty
      table[0] = buffer.create(ELEMENT);
      return invocation.callRealMethod();
    }).doCallRealMethod().when(buffer).casTableBusy();

    assertThat(buffer.expandOrRetry(ELEMENT, 0, 1, /* wasUncontended= */ true)).isEqualTo(FULL);
    assertThat(buffer.table).isSameInstanceAs(table);
    assertThat(buffer.tableBusy).isEqualTo(0);
    verify(buffer).casTableBusy();
  }

  @ParameterizedTest @ValueSource(booleans = {false, true})
  @SuppressWarnings({"rawtypes", "unchecked"})
  void attach_tableCleared(boolean empty) {
    var buffer = Mockito.spy(new FakeBuffer<Integer>(FAILED));
    buffer.table = new Buffer[1];
    doAnswer(invocation -> {
      // the buffer never shrinks its table, so only a test can null or empty it
      buffer.table = empty ? new Buffer[0] : null;
      return invocation.callRealMethod();
    }).doCallRealMethod().when(buffer).casTableBusy();

    assertThat(buffer.expandOrRetry(ELEMENT, 0, 1, /* wasUncontended= */ true)).isEqualTo(SUCCESS);
    assertThat(buffer.table).hasLength(1);
    assertThat(buffer.tableBusy).isEqualTo(0);
    verify(buffer, times(2)).casTableBusy();
  }

  @Test
  void expand() {
    var buffer = new FakeBuffer<Integer>(FAILED);
    assertThat(buffer.offer(ELEMENT)).isEqualTo(SUCCESS);

    @Var boolean success = false;
    @Var boolean failed = false;
    for (int i = 0; i < 64; i++) {
      int result = buffer.offer(ELEMENT);
      success |= (result == SUCCESS);
      failed |= (result == FAILED);
    }
    assertThat(success).isTrue();
    assertThat(failed).isTrue();
    assertThat(buffer.reads()).isEqualTo(0);
    assertThat(buffer.writes()).isGreaterThan(1);
    assertThat(buffer.table).asList().contains(null);
  }

  @Test
  @SuppressWarnings({"rawtypes", "unchecked"})
  void expand_exceeds() {
    var striped = new FakeBuffer<>(FAILED);
    var buffer = Mockito.mock(Buffer.class);
    when(buffer.offer(any())).thenReturn(FAILED);
    var table = new Buffer[2 * MAXIMUM_TABLE_SIZE];
    Arrays.fill(table, buffer);
    striped.table = table;

    assertThat(striped.expandOrRetry(ELEMENT, 0, 1, /* wasUncontended= */ true)).isEqualTo(FAILED);
  }

  @Test
  @SuppressWarnings({"rawtypes", "unchecked"})
  void expand_lockHeld() {
    var buffer = new FakeBuffer<Integer>(FAILED);
    Buffer[] table = { buffer.create(ELEMENT) };
    buffer.table = table;
    buffer.tableBusy = 1;

    assertThat(buffer.expandOrRetry(ELEMENT, 0, 1, /* wasUncontended= */ true)).isEqualTo(FAILED);
    assertThat(buffer.table).isSameInstanceAs(table);
    assertThat(buffer.tableBusy).isEqualTo(1);
  }

  @Test
  @SuppressWarnings({"rawtypes", "unchecked"})
  void expand_lockLost() {
    var buffer = Mockito.spy(new FakeBuffer<Integer>(FAILED));
    Buffer[] table = { buffer.create(ELEMENT) };
    buffer.table = table;
    doAnswer(invocation -> {
      // another producer takes the lock after this one saw it free
      buffer.tableBusy = 1;
      return invocation.callRealMethod();
    }).doCallRealMethod().when(buffer).casTableBusy();

    assertThat(buffer.expandOrRetry(ELEMENT, 0, 1, /* wasUncontended= */ true)).isEqualTo(FAILED);
    assertThat(buffer.table).isSameInstanceAs(table);
    assertThat(buffer.tableBusy).isEqualTo(1);
    verify(buffer).casTableBusy();
  }

  @Test
  @SuppressWarnings({"rawtypes", "unchecked"})
  void expand_staleTable() {
    var buffer = new FakeBuffer<Integer>(FAILED);
    var stripe = Mockito.mock(Buffer.class);
    Buffer[] table = { stripe };
    Buffer[] expanded = Arrays.copyOf(table, 2);
    buffer.table = table;
    when(stripe.offer(any())).thenReturn(FAILED).thenAnswer(invocation -> {
      // another producer expands the table after this one collided
      buffer.table = expanded;
      return FAILED;
    }).thenReturn(FAILED);

    assertThat(buffer.expandOrRetry(ELEMENT, 0, 1, /* wasUncontended= */ true)).isEqualTo(FAILED);
    assertThat(buffer.table).isSameInstanceAs(expanded);
    assertThat(expanded[1]).isNull();
  }

  @Test
  @SuppressWarnings({"rawtypes", "unchecked"})
  void expand_staleUnderLock() {
    var buffer = Mockito.spy(new FakeBuffer<Integer>(FAILED));
    Buffer[] table = { buffer.create(ELEMENT) };
    Buffer[] expanded = Arrays.copyOf(table, 2);
    buffer.table = table;
    doAnswer(invocation -> {
      // another producer expands the table and unlocks after this one checked it
      buffer.table = expanded;
      return invocation.callRealMethod();
    }).doCallRealMethod().when(buffer).casTableBusy();

    assertThat(buffer.expandOrRetry(ELEMENT, 0, 1, /* wasUncontended= */ true)).isEqualTo(SUCCESS);
    assertThat(buffer.table).isSameInstanceAs(expanded);
    assertThat(expanded[1]).isNotNull();
    assertThat(buffer.tableBusy).isEqualTo(0);
    verify(buffer, times(2)).casTableBusy();
  }

  @Test
  @SuppressWarnings("ThreadPriorityCheck")
  void expand_concurrent() {
    var invalid = new AtomicReference<Integer>();
    var buffer = new FakeBuffer<Boolean>(FAILED);
    Threads.runConcurrently(10 * NCPU, () -> {
      for (int i = 0; i < 1000; i++) {
        int added = buffer.offer(true);
        if ((added != SUCCESS) && (added != FULL) && (added != FAILED)) {
          invalid.set(added);
        }
        Thread.yield();
      }
    });
    assertThat(invalid.get()).isNull();
    assertThat(buffer.table).hasLength(MAXIMUM_TABLE_SIZE);
  }

  @SuppressWarnings("ThreadPriorityCheck")
  @ParameterizedTest @MethodSource("buffers")
  void produce(FakeBuffer<Integer> buffer) {
    var invalid = new AtomicReference<Integer>();
    Threads.runConcurrently(NCPU, () -> {
      for (int i = 0; i < 10; i++) {
        int added = buffer.offer(ELEMENT);
        if ((added != SUCCESS) && (added != FULL) && (added != FAILED)) {
          invalid.set(added);
        }
        Thread.yield();
      }
    });
    assertThat(invalid.get()).isNull();
    assertThat(buffer.table).isNotNull();
    assertThat(requireNonNull(buffer.table).length).isAtMost(MAXIMUM_TABLE_SIZE);
  }

  @ParameterizedTest @MethodSource("buffers")
  void drain(FakeBuffer<Integer> buffer) {
    buffer.drainTo(e -> {});
    assertThat(buffer.drains).isEqualTo(0);

    // Expand and drain
    assertThat(buffer.offer(ELEMENT)).isEqualTo(SUCCESS);

    buffer.drainTo(e -> {});
    assertThat(buffer.drains).isEqualTo(1);
  }

  @Test
  void counts() {
    var buffer = new FakeBuffer<Integer>(SUCCESS);
    assertThat(buffer.writes()).isEqualTo(0);
    assertThat(buffer.reads()).isEqualTo(0);
    assertThat(buffer.size()).isEqualTo(0);

    for (int i = 0; i < 64; i++) {
      assertThat(buffer.offer(ELEMENT)).isEqualTo(SUCCESS);
    }
    assertThat(buffer.writes()).isEqualTo(64);
    assertThat(buffer.reads()).isEqualTo(0);
    assertThat(buffer.size()).isEqualTo(64);
    buffer.drainTo(e -> {});
    assertThat(buffer.reads()).isEqualTo(64);
    assertThat(buffer.size()).isEqualTo(0);
  }

  @Test
  void mix64_knownValues() {
    // Stafford variant 13: verify the specific output for well-known inputs. Any mutation
    // to the shift amounts, multipliers, or XOR operations changes these outputs.
    assertThat(StripedBuffer.mix64(0L)).isEqualTo(0L);
    assertThat(StripedBuffer.mix64(1L)).isEqualTo(0x5692161d100b05e5L);
    assertThat(StripedBuffer.mix64(-1L)).isEqualTo(0xb4d055fcf2cbbd7bL);
    assertThat(StripedBuffer.mix64(Long.MAX_VALUE)).isEqualTo(0x5a682afe7965debdL);
  }

  @Test
  void casTableBusy_failsWhenAlreadyHeld() {
    var buffer = new FakeBuffer<Integer>(SUCCESS);
    assertThat(buffer.casTableBusy()).isTrue();
    assertThat(buffer.casTableBusy()).isFalse();
  }

  private static Stream<Buffer<Integer>> buffers() {
    return Stream.of(new FakeBuffer<>(SUCCESS), new FakeBuffer<>(FAILED), new FakeBuffer<>(FULL));
  }

  private static final class FakeBuffer<E> extends StripedBuffer<E> {
    private final int result;

    private int drains;
    private int writes;
    private int reads;

    FakeBuffer(int result) {
      this.result = result;
      this.writes = 1;
    }

    @Override protected Buffer<E> create(E e) {
      return new Buffer<>() {
        @Override public int offer(E e) {
          if (result == SUCCESS) {
            writes++;
          }
          return result;
        }
        @Override public void drainTo(Consumer<E> consumer) {
          reads = writes;
          drains++;
        }
        @Override public long reads() {
          return reads;
        }
        @Override public long writes() {
          return writes;
        }
      };
    }

    @Override public String toString() {
      return MoreObjects.toStringHelper(this).addValue(result).toString();
    }
  }
}
