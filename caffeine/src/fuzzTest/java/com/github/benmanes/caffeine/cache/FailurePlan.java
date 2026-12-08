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

import java.util.concurrent.CompletionException;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.google.errorprone.annotations.Var;

/**
 * Fails a fuzzed cache's callbacks at the calls that the input schedules: a first call and an
 * optional period. The cache passes on a failure of a callback whose result it needs, and
 * contains a failure of a listener, the executor, or the scheduler.
 */
final class FailurePlan {
  /** The index of the first call to fail, or -1 if none does. */
  private final int first;
  /** The calls from one failure to the next after the first, or 0 if only the first fails. */
  private final int period;

  @Var private boolean armed = true;
  @Var private int calls;
  @Var private int failures;

  FailurePlan(FuzzedDataProvider data) {
    first = data.consumeInt(-1, 1_000);
    period = data.consumeInt(0, 64);
  }

  /** Returns the number of failures injected so far. */
  int failures() {
    return failures;
  }

  /** Runs the action without injecting failures, such as a validation that calls the weigher. */
  void disarmed(Runnable action) {
    armed = false;
    try {
      action.run();
    } finally {
      armed = true;
    }
  }

  /** Throws if this call to the callback is scheduled to fail. */
  void call(CacheCallback callback) {
    if (!armed || (first < 0)) {
      return;
    }
    int sinceFirst = calls++ - first;
    if ((sinceFirst == 0) || ((period > 0) && (sinceFirst > 0) && (sinceFirst % period == 0))) {
      failures++;
      throw new InjectedFailure(callback, first + sinceFirst);
    }
  }

  /** A cache callback, and whether the cache contains its failure rather than passing it on. */
  enum CacheCallback {
    WEIGHER(/* contained= */ false),
    EXPIRY(/* contained= */ false),
    LOADER(/* contained= */ false),
    MAPPING_FUNCTION(/* contained= */ false),
    REMOVAL_LISTENER(/* contained= */ true),
    EVICTION_LISTENER(/* contained= */ true),
    EXECUTOR(/* contained= */ true),
    SCHEDULER(/* contained= */ true);

    final boolean contained;

    CacheCallback(boolean contained) {
      this.contained = contained;
    }
  }

  /** A failure that the fuzzer injected into a callback. */
  static final class InjectedFailure extends RuntimeException {
    private static final long serialVersionUID = 1L;

    final CacheCallback callback;

    InjectedFailure(CacheCallback callback) {
      super(callback + " failed");
      this.callback = callback;
    }

    InjectedFailure(CacheCallback callback, int call) {
      super(callback + " failed at call " + call);
      this.callback = callback;
    }

    /** Returns whether the exception, or the cause it wraps, is one the cache may pass on. */
    static boolean isPassedOn(Throwable e) {
      @Var Throwable failure = e;
      Throwable cause = e.getCause();
      if ((e instanceof CompletionException) && (cause != null)) {
        failure = cause;
      }
      return (failure instanceof InjectedFailure)
          && !((InjectedFailure) failure).callback.contained;
    }
  }
}
