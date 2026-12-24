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

import static com.github.benmanes.caffeine.cache.Async.ASYNC_EXPIRY;
import static com.github.benmanes.caffeine.cache.BoundedLocalCache.MAXIMUM_EXPIRY;
import static com.github.benmanes.caffeine.testing.Awaits.await;
import static com.github.benmanes.caffeine.testing.Nullness.nullRef;
import static com.github.benmanes.caffeine.testing.Threads.executor;
import static com.google.common.truth.Truth.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.ArrayDeque;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mockito;

import com.github.benmanes.caffeine.cache.Async.AsyncEvictionListener;
import com.github.benmanes.caffeine.cache.Async.AsyncExpiry;
import com.github.benmanes.caffeine.cache.Async.AsyncRemovalListener;
import com.github.benmanes.caffeine.testing.Int;

/**
 * @author ben.manes@gmail.com (Ben Manes)
 */
final class AsyncTest {
  private static final long ONE_MINUTE = TimeUnit.MINUTES.toNanos(1);

  @Test
  @SuppressWarnings("PMD.AvoidAccessibilityAlteration")
  void reflectivelyConstruct() throws ReflectiveOperationException {
    var constructor = Async.class.getDeclaredConstructor();
    constructor.setAccessible(true);
    constructor.newInstance();
  }

  @Test
  void isReady_success() {
    assertThat(Async.isReady(CompletableFuture.completedFuture(1))).isTrue();
  }

  @ParameterizedTest @MethodSource("unsuccessful")
  void isReady_fails(@Nullable CompletableFuture<Integer> future) {
    assertThat(Async.isReady(future)).isFalse();
  }

  @Test
  void getIfReady_success() {
    assertThat(Async.getIfReady(CompletableFuture.completedFuture(1))).isEqualTo(1);
  }

  @ParameterizedTest @MethodSource("unsuccessful")
  void getIfReady_fails(@Nullable CompletableFuture<Integer> future) {
    assertThat(Async.getIfReady(future)).isNull();
  }

  @ParameterizedTest @MethodSource("obtruded")
  void getIfReady_obtrudedAfterCheck(RuntimeException obtruded) {
    // Obtruding from the readiness check schedules the race where another thread obtrudes an
    // exception onto a successful future after it was observed as ready
    var future = new CompletableFuture<Integer>() {
      @Override public boolean isCompletedExceptionally() {
        boolean completedExceptionally = super.isCompletedExceptionally();
        obtrudeException(obtruded);
        return completedExceptionally;
      }
    };
    future.complete(1);
    assertThat(Async.getIfReady(future)).isNull();
  }

  @Test
  void getWhenSuccessful_success() {
    assertThat(Async.getWhenSuccessful(CompletableFuture.completedFuture(1))).isEqualTo(1);
  }

  @Test
  void getWhenSuccessful_success_async() {
    var future = new CompletableFuture<Integer>();
    var result = new AtomicReference<@Nullable Integer>();
    var task = CompletableFuture.runAsync(() -> {
      result.set(1);
      result.set(Async.getWhenSuccessful(future));
    }, executor);
    await().untilAsserted(() -> assertThat(result.get()).isEqualTo(1));
    future.complete(2);
    await().until(task::isDone);
    task.join();
    assertThat(result.get()).isEqualTo(2);
  }

  @ParameterizedTest @MethodSource("unsuccessful")
  void getWhenSuccessful_fails(@Nullable CompletableFuture<?> future) {
    if ((future != null) && !future.isDone()) {
      var result = new AtomicInteger();
      var task = CompletableFuture.runAsync(() -> {
        result.set(1);
        Object value = Async.getWhenSuccessful(future);
        result.set((value == null) ? 2 : 3);
      }, executor);
      await().untilAsserted(() -> assertThat(result.get()).isEqualTo(1));
      future.obtrudeException(new IllegalStateException());
      await().until(task::isDone);
      task.join();
      assertThat(result.get()).isEqualTo(2);
    }
    assertThat(Async.getWhenSuccessful(future)).isNull();
  }

  @Test
  void asyncExpiry_pending() {
    var expiry = makeAsyncExpiry(ONE_MINUTE, ONE_MINUTE, ONE_MINUTE);
    var future = new CompletableFuture<Integer>();

    assertThat(expiry.expireAfterCreate(0, future, 1)).isEqualTo(ASYNC_EXPIRY);
    verify(expiry.delegate, never()).expireAfterCreate(any(), any(), anyLong());

    assertThat(expiry.expireAfterUpdate(0, future, 1, 2)).isEqualTo(ASYNC_EXPIRY);
    verify(expiry.delegate, never()).expireAfterUpdate(any(), any(), anyLong(), anyLong());

    assertThat(expiry.expireAfterRead(0, future, 1, 2)).isEqualTo(ASYNC_EXPIRY);
    verify(expiry.delegate, never()).expireAfterRead(any(), any(), anyLong(), anyLong());
  }

  @Test
  void asyncExpiry_completed() {
    var expiry = makeAsyncExpiry(ONE_MINUTE, 2 * ONE_MINUTE, 3 * ONE_MINUTE);
    var future = CompletableFuture.completedFuture(100);

    assertThat(expiry.expireAfterCreate(0, future, 1)).isEqualTo(ONE_MINUTE);
    verify(expiry.delegate).expireAfterCreate(0, 100, 1);

    assertThat(expiry.expireAfterUpdate(0, future, 1, 2)).isEqualTo(2 * ONE_MINUTE);
    verify(expiry.delegate).expireAfterUpdate(0, 100, 1, 2);

    assertThat(expiry.expireAfterRead(0, future, 1, 2)).isEqualTo(3 * ONE_MINUTE);
    verify(expiry.delegate).expireAfterRead(0, 100, 1, 2);
  }

  @Test
  void asyncExpiry_completion() {
    var expiry = makeAsyncExpiry(ONE_MINUTE, 2 * ONE_MINUTE, 3 * ONE_MINUTE);
    var future = CompletableFuture.completedFuture(100);

    assertThat(expiry.expireAfterUpdate(0, future, 1, ASYNC_EXPIRY)).isEqualTo(ONE_MINUTE);
    verify(expiry.delegate).expireAfterCreate(0, 100, 1);
    verify(expiry.delegate, never()).expireAfterUpdate(any(), any(), anyLong(), anyLong());
  }

  @Test
  void asyncExpiry_bounded() {
    var expiry = makeAsyncExpiry(Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE);
    var future = CompletableFuture.completedFuture(100);

    assertThat(expiry.expireAfterCreate(0, future, 1)).isEqualTo(MAXIMUM_EXPIRY);
    assertThat(expiry.expireAfterUpdate(0, future, 1, 2)).isEqualTo(MAXIMUM_EXPIRY);
    assertThat(expiry.expireAfterRead(0, future, 1, 2)).isEqualTo(MAXIMUM_EXPIRY);
  }

  @Test
  void asyncRemoval_null() {
    RemovalListener<Int, Int> delegate = Mockito.mock();
    var listener = new AsyncRemovalListener<>(delegate, Runnable::run);
    listener.onRemoval(Int.MAX_VALUE, null, RemovalCause.EXPLICIT);
    verifyNoInteractions(delegate);
  }

  @Test
  void asyncRemoval_ready() {
    Executor executor = Mockito.mock();
    RemovalListener<Int, Int> delegate = Mockito.mock();
    var listener = new AsyncRemovalListener<>(delegate, executor);
    listener.onRemoval(Int.valueOf(1),
        CompletableFuture.completedFuture(Int.valueOf(2)), RemovalCause.EXPLICIT);
    verify(delegate).onRemoval(Int.valueOf(1), Int.valueOf(2), RemovalCause.EXPLICIT);
    verifyNoInteractions(executor);
  }

  @ParameterizedTest @MethodSource("unsuccessful")
  void asyncRemoval_unsuccessful(@Nullable CompletableFuture<@Nullable Integer> future) {
    RemovalListener<Integer, Integer> delegate = Mockito.mock();
    var listener = new AsyncRemovalListener<>(delegate, Runnable::run);
    listener.onRemoval(1, future, RemovalCause.EXPLICIT);
    verifyNoInteractions(delegate);
  }

  @Test
  void asyncRemoval_pending() {
    var tasks = new ArrayDeque<Runnable>();
    var future = new CompletableFuture<@Nullable Int>();
    RemovalListener<Int, Int> delegate = Mockito.mock();
    var listener = new AsyncRemovalListener<>(delegate, tasks::add);
    listener.onRemoval(Int.valueOf(1), future, RemovalCause.EXPLICIT);
    future.complete(Int.valueOf(2));
    verifyNoInteractions(delegate);

    tasks.removeFirst().run();
    verify(delegate).onRemoval(Int.valueOf(1), Int.valueOf(2), RemovalCause.EXPLICIT);
  }

  @Test
  void asyncRemoval_executorRejection() {
    var future = new CompletableFuture<@Nullable Int>();
    var invoked = new AtomicReference<RemovalCause>();
    RemovalListener<Int, Int> delegate = (key, value, cause) -> invoked.set(cause);
    var listener = new AsyncRemovalListener<>(delegate, task -> {
      throw new RejectedExecutionException();
    });
    listener.onRemoval(Int.valueOf(1), future, RemovalCause.EXPLICIT);
    future.complete(Int.valueOf(2));
    assertThat(invoked.get()).isEqualTo(RemovalCause.EXPLICIT);
  }

  @Test
  void asyncEviction_null() {
    RemovalListener<Int, Int> delegate = Mockito.mock();
    var listener = new AsyncEvictionListener<>(delegate);
    listener.onRemoval(Int.MAX_VALUE, null, RemovalCause.SIZE);
    verifyNoInteractions(delegate);
  }

  static Stream<@Nullable CompletableFuture<Integer>> unsuccessful() {
    var cancelled = new CompletableFuture<Integer>();
    cancelled.cancel(/* mayInterruptIfRunning= */ false);
    return Stream.of(
        null,
        new CompletableFuture<>(),
        CompletableFuture.completedFuture(nullRef()),
        cancelled,
        newFailedFuture(new InterruptedException()),
        newFailedFuture(new IllegalStateException()));
  }

  /** Returns exceptions to obtrude: one that join() wraps and one that it throws as is. */
  static Stream<RuntimeException> obtruded() {
    return Stream.of(new IllegalStateException(), new CancellationException());
  }

  private static AsyncExpiry<Integer, Integer> makeAsyncExpiry(
      long create, long update, long read) {
    Expiry<Integer, Integer> mock = Mockito.mock();
    when(mock.expireAfterCreate(any(), any(), anyLong())).thenReturn(create);
    when(mock.expireAfterUpdate(any(), any(), anyLong(), anyLong())).thenReturn(update);
    when(mock.expireAfterRead(any(), any(), anyLong(), anyLong())).thenReturn(read);
    return new AsyncExpiry<>(mock);
  }

  private static CompletableFuture<Integer> newFailedFuture(Exception e) {
    var future = new CompletableFuture<Integer>();
    future.completeExceptionally(e);
    return future;
  }
}
