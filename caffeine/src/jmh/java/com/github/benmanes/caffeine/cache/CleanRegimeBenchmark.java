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

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BiFunction;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.BenchmarkParams;
import org.openjdk.jmh.infra.Blackhole;
import org.openjdk.jmh.infra.ThreadParams;

import com.google.errorprone.annotations.Var;

/**
 * Two-regime JMH benchmark separating isolated single-cache JVMs ({@code 1C}) from a
 * three-cache JVM ({@code 3C}), modeled on {@link GetPutBenchmark}.
 * <p>
 * {@snippet lang="shell" :
 * ./gradlew jmh -PincludePattern=CleanRegimeBenchmark --rerun
 * }
 * <p>
 * Design invariants:
 * <ul>
 *   <li><b>Strict 1C class isolation:</b> Each {@code *1C*} benchmark binds exclusively to its own
 *       dedicated {@code @State(Scope.Benchmark)} class, and this outer class holds no static
 *       Caffeine references. Each forked JVM loads and warms one cache configuration with no
 *       synthetic type-profile pollution.
 *   <li><b>Three-cache (3C) regime:</b> All {@code *3C*} benchmarks share {@link State3C}, which
 *       constructs and interleaves warmup across three cache configurations: (a)
 *       {@code maximumSize}, (b) {@code maximumSize + expireAfterWrite}, and (c)
 *       {@code maximumSize + weakKeys + recordStats}.
 *   <li><b>Executor policy:</b> Every cache uses the default {@code ForkJoinPool.commonPool()}
 *       executor unless explicitly noted. Only the logical-ticker benchmarks ({@code
 *       expiryWrite1C_1T}, {@code expiryWrite3C_1T}, and {@code refresh1C_4T}) use {@code
 *       Runnable::run} so logical-clock maintenance and write-order reordering run
 *       deterministically on the measured threads without background-thread clock races or
 *       unbounded async reload queues.
 * </ul>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(NANOSECONDS)
@Warmup(iterations = 4, time = 500, timeUnit = MILLISECONDS)
@Measurement(iterations = 5, time = 650, timeUnit = MILLISECONDS)
@Fork(3)
@SuppressWarnings({"CanonicalAnnotationSyntax", "IdentifierName",
    "LexicographicalAnnotationAttributeListing", "NotNullFieldNotInitialized", "NullAway",
    "PMD.MethodNamingConventions", "ReturnValueIgnored", "Varifier", "unused"})
public class CleanRegimeBenchmark {

  private static final int TRACE_LEN = 1 << 17;
  private static final int TRACE_MASK = TRACE_LEN - 1;

  // Matches GetPutBenchmark (SIZE = 2 << 14 = 32_768; cap = 2 * SIZE; ITEMS = SIZE / 3).
  private static final int GET_PUT_CAP = 1 << 16;
  private static final int GET_PUT_DOMAIN = (1 << 15) / 3; // 10_922 resident keys (100% hit)

  private static final int SMALL_CAP = 4_096;
  private static final int EVICT_TOTAL_KEYS = 32_768;
  private static final int MIXED_DOMAIN = 6_144;
  private static final int ALT_OFFSET = 1_000_000;

  private static final int BATCH_COUNT = 1 << 12;
  private static final int BATCH_MASK = BATCH_COUNT - 1;

  private static final int OVERSHOOT_3C = 1_024;
  private static final int WARMUP_3C_OPS = 16_384;

  private static final long INITIAL_NOW = 10_000_000_000L;
  // Exceeds BoundedLocalCache.EXPIRE_TOLERANCE (1 << 30 = 1_073_741_824 ns).
  private static final long EXPIRY_TICK_STEP_NANOS = 1_100_000_000L;
  private static final long REFRESH_TICK_STEP_NANOS = 250_000_000L;

  /* ---------------- Pure Deterministic Workload Helpers (Zero Caffeine Refs) ---------------- */

  private static long splitMix64(@Var long z) {
    z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
    z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
    return z ^ (z >>> 31);
  }

  private static Integer[] buildIntegerPool(int size, int offset) {
    Integer[] pool = new Integer[size];
    for (int i = 0; i < size; i++) {
      pool[i] = i + offset;
    }
    return pool;
  }

  private static Object[] buildObjectPool(int size) {
    Object[] pool = new Object[size];
    for (int i = 0; i < size; i++) {
      pool[i] = new Object();
    }
    return pool;
  }

  private static int[] buildZipfianTrace(int len, int domainSize, double skew, long seed) {
    double[] cumulative = new double[domainSize];
    @Var double sum = 0.0;
    for (int i = 1; i <= domainSize; i++) {
      sum += 1.0 / Math.pow(i, skew);
      cumulative[i - 1] = sum;
    }
    double inverseSum = 1.0 / sum;
    for (int i = 0; i < domainSize; i++) {
      cumulative[i] *= inverseSum;
    }
    cumulative[domainSize - 1] = 1.0;

    int[] permutation = new int[domainSize];
    for (int i = 0; i < domainSize; i++) {
      permutation[i] = i;
    }
    @Var long state = seed;
    for (int i = domainSize - 1; i > 0; i--) {
      state = splitMix64(state + 0x9E3779B97F4A7C15L);
      int j = (int) Long.remainderUnsigned(state, i + 1);
      int temp = permutation[i];
      permutation[i] = permutation[j];
      permutation[j] = temp;
    }

    int[] trace = new int[len];
    for (int i = 0; i < len; i++) {
      state = splitMix64(state + 0x9E3779B97F4A7C15L);
      double u = (state >>> 11) * 0x1.0p-53;
      int index = Arrays.binarySearch(cumulative, u);
      @Var int rank = (index >= 0) ? index : (-index - 1);
      if (rank >= domainSize) {
        rank = domainSize - 1;
      }
      trace[i] = permutation[rank];
    }
    return trace;
  }

  @SuppressWarnings("PMD.AvoidArrayLoops")
  private static int[] buildScanTrace(
      int len, int hotDomain, int totalKeys, int scanPercent, double skew, long seed) {
    int[] hot = buildZipfianTrace(len, hotDomain, skew, seed);
    int[] trace = new int[len];
    int coldSpan = totalKeys - hotDomain;
    @Var long state = seed ^ 0x123456789ABCDEF0L;
    @Var int coldCursor = 0;
    for (int i = 0; i < len; i++) {
      state = splitMix64(state + 0x9E3779B97F4A7C15L);
      int percent = (int) Long.remainderUnsigned(state, 100);
      if (percent < scanPercent) {
        trace[i] = hotDomain + (coldCursor % coldSpan);
        coldCursor++;
      } else {
        trace[i] = hot[i];
      }
    }
    return trace;
  }

  private static byte[] buildPercentMask(int len, int percent, long seed) {
    byte[] mask = new byte[len];
    @Var long state = seed;
    for (int i = 0; i < len; i++) {
      state = splitMix64(state + 0x9E3779B97F4A7C15L);
      mask[i] = (byte) ((Long.remainderUnsigned(state, 100) < percent) ? 1 : 0);
    }
    return mask;
  }

  private static byte[] buildBucketMask(int len, long seed) {
    byte[] mask = new byte[len];
    @Var long state = seed;
    for (int i = 0; i < len; i++) {
      state = splitMix64(state + 0x9E3779B97F4A7C15L);
      mask[i] = (byte) Long.remainderUnsigned(state, 100);
    }
    return mask;
  }

  private static List<List<Integer>> buildFixedBatches(
      int count, int batchSize, int[] trace, Integer[] keys, int keyLimit) {
    List<List<Integer>> batches = new ArrayList<>(count);
    @Var int position = 0;
    for (int b = 0; b < count; b++) {
      Set<Integer> set = new LinkedHashSet<>(batchSize * 2);
      while (set.size() < batchSize) {
        int id = trace[position & TRACE_MASK];
        position++;
        if (id < keyLimit) {
          set.add(keys[id]);
        }
      }
      batches.add(Collections.unmodifiableList(new ArrayList<>(set)));
    }
    return Collections.unmodifiableList(batches);
  }

  private static List<List<Integer>> buildMixedSmallBatches(
      int count, int[] trace, Integer[] keys, long seed) {
    List<List<Integer>> batches = new ArrayList<>(count);
    @Var long state = seed;
    @Var int position = 0;
    for (int b = 0; b < count; b++) {
      state = splitMix64(state + 0x9E3779B97F4A7C15L);
      int bucket = (int) Long.remainderUnsigned(state, 8);
      if (bucket == 0) {
        // 12.5% empty batches
        batches.add(Collections.emptyList());
      } else if (bucket <= 4) {
        // 50.0% singleton batches
        batches.add(Collections.singletonList(keys[trace[position++ & TRACE_MASK]]));
      } else {
        // 37.5% 4-key batches
        Set<Integer> set = new LinkedHashSet<>(8);
        while (set.size() < 4) {
          set.add(keys[trace[position++ & TRACE_MASK]]);
        }
        batches.add(Collections.unmodifiableList(new ArrayList<>(set)));
      }
    }
    return Collections.unmodifiableList(batches);
  }

  /**
   * Primes a size-bounded cache past {@code cap >>> 1} so Caffeine transitions out of initial
   * fastpath into steady state (initialized {@code readBuffer} and {@code frequencySketch}), then
   * resets and populates {@code residentCount} keys.
   */
  private static void primeAndPopulateGetPut(
      Cache<Integer, Integer> cache,
      int cap,
      int residentCount,
      Integer[] keys,
      Integer[] valuesA) {
    for (int i = 0; i < cap; i++) {
      Integer k = (i < keys.length) ? keys[i] : i;
      cache.put(k, valuesA[i % valuesA.length]);
    }
    cache.cleanUp();
    cache.invalidateAll();
    cache.cleanUp();
    for (int i = 0; i < residentCount; i++) {
      cache.put(keys[i], valuesA[i]);
    }
    cache.cleanUp();
  }

  /**
   * Single-threaded logical ticker (no volatile/atomic overhead; used with {@code Runnable::run}).
   */
  static final class LocalTicker implements Ticker {
    long nanos = INITIAL_NOW;

    @Override
    public long read() {
      return nanos;
    }

    void advance(long delta) {
      nanos += delta;
    }

    void reset() {
      nanos = INITIAL_NOW;
    }
  }

  /**
   * Cache-line-padded logical ticker for multi-threaded benchmarks. Only worker slot 0 advances it
   * infrequently so readers stay in shared L1 with zero atomic read-modify-write contention.
   */
  @SuppressWarnings("unused")
  static final class PaddedTicker implements Ticker {
    long p00;
    long p01;
    long p02;
    long p03;
    long p04;
    long p05;
    long p06;
    long p07;
    volatile long nanos = INITIAL_NOW;
    long p08;
    long p09;
    long p10;
    long p11;
    long p12;
    long p13;
    long p14;
    long p15;

    @Override
    public long read() {
      return nanos;
    }

    void advance(long delta) {
      synchronized (this) {
        nanos += delta;
      }
    }
  }

  @State(Scope.Thread)
  public static class ThreadState {
    int slot;
    int index;
    int step;

    @Setup(Level.Trial)
    public void init(ThreadParams params) {
      slot = params.getThreadIndex();
      index = slot * 9_973;
      step = 0;
    }

    int nextPosition() {
      step++;
      return index++ & TRACE_MASK;
    }
  }

  /* ========================================================================================== */
  /*                                   1C REGIME (10 METHODS)                                   */
  /* ========================================================================================== */

  @State(Scope.Benchmark)
  public static class ReadOnlySingleCacheState {
    Integer[] keys;
    Integer[] valuesA;
    int[] zipfianTrace;
    Cache<Integer, Integer> cache;

    @Setup(Level.Trial)
    public void setup() {
      keys = buildIntegerPool(GET_PUT_DOMAIN, 0);
      valuesA = buildIntegerPool(GET_PUT_DOMAIN, 0);
      zipfianTrace = buildZipfianTrace(TRACE_LEN, GET_PUT_DOMAIN, 0.99, 101L);
      cache = Caffeine.newBuilder().maximumSize(GET_PUT_CAP).build();
      primeAndPopulateGetPut(cache, GET_PUT_CAP, GET_PUT_DOMAIN, keys, valuesA);
    }

    @TearDown(Level.Iteration)
    public void tearDown() {
      cache.cleanUp();
    }
  }

  @Benchmark
  @Threads(8)
  public @Nullable Integer getPut1C_readOnly8T(ReadOnlySingleCacheState s, ThreadState t) {
    return s.cache.getIfPresent(s.keys[s.zipfianTrace[t.nextPosition()]]);
  }

  @State(Scope.Benchmark)
  public static class ReadWriteSingleCacheState {
    Integer[] keys;
    Integer[] valuesA;
    Integer[] valuesB;
    int[] zipfianTrace;
    byte[] writeMask25;
    Cache<Integer, Integer> cache;

    @Setup(Level.Trial)
    public void setup() {
      keys = buildIntegerPool(GET_PUT_DOMAIN, 0);
      valuesA = buildIntegerPool(GET_PUT_DOMAIN, 0);
      valuesB = buildIntegerPool(GET_PUT_DOMAIN, ALT_OFFSET);
      zipfianTrace = buildZipfianTrace(TRACE_LEN, GET_PUT_DOMAIN, 0.99, 102L);
      writeMask25 = buildPercentMask(TRACE_LEN, 25, 202L);
      cache = Caffeine.newBuilder().maximumSize(GET_PUT_CAP).build();
      primeAndPopulateGetPut(cache, GET_PUT_CAP, GET_PUT_DOMAIN, keys, valuesA);
    }

    @TearDown(Level.Iteration)
    public void tearDown() {
      cache.cleanUp();
    }
  }

  @Benchmark
  @Threads(8)
  public @Nullable Integer getPut1C_readWrite8T(ReadWriteSingleCacheState s, ThreadState t) {
    int position = t.nextPosition();
    int id = s.zipfianTrace[position];
    Integer key = s.keys[id];
    if (s.writeMask25[position] == 0) {
      return s.cache.getIfPresent(key);
    } else {
      Integer val = ((t.step & 1) == 0) ? s.valuesA[id] : s.valuesB[id];
      s.cache.put(key, val);
      return val;
    }
  }

  @State(Scope.Benchmark)
  public static class ReadHeavySingleCacheState {
    Integer[] keys;
    Integer[] valuesA;
    Integer[] valuesB;
    int[] zipfianTrace;
    byte[] writeMask5;
    Cache<Integer, Integer> cache;

    @Setup(Level.Trial)
    public void setup() {
      keys = buildIntegerPool(GET_PUT_DOMAIN, 0);
      valuesA = buildIntegerPool(GET_PUT_DOMAIN, 0);
      valuesB = buildIntegerPool(GET_PUT_DOMAIN, ALT_OFFSET);
      zipfianTrace = buildZipfianTrace(TRACE_LEN, GET_PUT_DOMAIN, 0.99, 103L);
      writeMask5 = buildPercentMask(TRACE_LEN, 5, 203L);
      cache = Caffeine.newBuilder().maximumSize(GET_PUT_CAP).build();
      primeAndPopulateGetPut(cache, GET_PUT_CAP, GET_PUT_DOMAIN, keys, valuesA);
    }

    @TearDown(Level.Iteration)
    public void tearDown() {
      cache.cleanUp();
    }
  }

  @Benchmark
  @Threads(1)
  public @Nullable Integer getPut1C_readHeavy1T(ReadHeavySingleCacheState s, ThreadState t) {
    int position = t.nextPosition();
    int id = s.zipfianTrace[position];
    Integer key = s.keys[id];
    if (s.writeMask5[position] == 0) {
      return s.cache.getIfPresent(key);
    } else {
      Integer val = ((t.step & 1) == 0) ? s.valuesA[id] : s.valuesB[id];
      s.cache.put(key, val);
      return val;
    }
  }

  @State(Scope.Benchmark)
  public static class EvictScanSingleCacheState {
    Integer[] keys;
    Integer[] valuesA;
    Integer[] valuesB;
    int[] scanTrace;
    byte[] writeMask5;
    Cache<Integer, Integer> cache;

    @Setup(Level.Trial)
    public void setup() {
      keys = buildIntegerPool(EVICT_TOTAL_KEYS, 0);
      valuesA = buildIntegerPool(EVICT_TOTAL_KEYS, 0);
      valuesB = buildIntegerPool(EVICT_TOTAL_KEYS, ALT_OFFSET);
      scanTrace = buildScanTrace(TRACE_LEN, SMALL_CAP, EVICT_TOTAL_KEYS, 20, 0.99, 104L);
      writeMask5 = buildPercentMask(TRACE_LEN, 5, 204L);
      cache = Caffeine.newBuilder().maximumSize(SMALL_CAP).build();
      for (int i = 0; i < SMALL_CAP; i++) {
        cache.put(keys[i], valuesA[i]);
      }
      cache.cleanUp();
    }

    @TearDown(Level.Iteration)
    public void tearDown() {
      cache.cleanUp();
    }
  }

  @Benchmark
  @Threads(1)
  public Integer evict1C_scan1T(EvictScanSingleCacheState s, ThreadState t) {
    int position = t.nextPosition();
    int id = s.scanTrace[position];
    Integer key = s.keys[id];
    Integer existing = s.cache.getIfPresent(key);
    if (existing == null || s.writeMask5[position] != 0) {
      Integer val = ((t.step & 1) == 0) ? s.valuesA[id] : s.valuesB[id];
      s.cache.put(key, val);
      return val;
    } else {
      return existing;
    }
  }

  @State(Scope.Benchmark)
  public static class ExpiryWriteSingleCacheState {
    Integer[] keys;
    Integer[] valuesA;
    Integer[] valuesB;
    int[] zipfianTrace;
    byte[] writeMask50;
    LocalTicker ticker;
    Cache<Integer, Integer> cache;

    @Setup(Level.Trial)
    public void setup() {
      keys = buildIntegerPool(SMALL_CAP, 0);
      valuesA = buildIntegerPool(SMALL_CAP, 0);
      valuesB = buildIntegerPool(SMALL_CAP, ALT_OFFSET);
      zipfianTrace = buildZipfianTrace(TRACE_LEN, SMALL_CAP, 0.99, 105L);
      writeMask50 = buildPercentMask(TRACE_LEN, 50, 205L);
      ticker = new LocalTicker();
      // Uses Runnable::run so logical-ticker UpdateTask/WriteOrderDeque reordering is synchronous.
      cache =
          Caffeine.newBuilder()
              .executor(Runnable::run)
              .ticker(ticker)
              .maximumSize(SMALL_CAP)
              .expireAfterWrite(Duration.ofSeconds(30))
              .build();
      for (int i = 0; i < SMALL_CAP; i++) {
        cache.put(keys[i], valuesA[i]);
      }
      cache.cleanUp();
    }

    @TearDown(Level.Iteration)
    public void tearDown() {
      cache.cleanUp();
    }
  }

  @Benchmark
  @Threads(1)
  public @Nullable Integer expiryWrite1C_1T(ExpiryWriteSingleCacheState s, ThreadState t) {
    int position = t.nextPosition();
    if ((t.step & 255) == 0) {
      s.ticker.advance(EXPIRY_TICK_STEP_NANOS);
    }
    int id = s.zipfianTrace[position];
    Integer key = s.keys[id];
    if (s.writeMask50[position] == 0) {
      return s.cache.getIfPresent(key);
    } else {
      Integer val = ((t.step & 1) == 0) ? s.valuesA[id] : s.valuesB[id];
      s.cache.put(key, val);
      return val;
    }
  }

  @State(Scope.Benchmark)
  public static class RefreshSingleCacheState {
    Integer[] keys;
    Integer[] valuesA;
    Integer[] valuesB;
    int[] zipfianTrace;
    byte[] writeMask25;
    PaddedTicker ticker;
    LoadingCache<Integer, Integer> cache;

    @Setup(Level.Trial)
    public void setup() {
      keys = buildIntegerPool(SMALL_CAP, 0);
      valuesA = buildIntegerPool(SMALL_CAP, 0);
      valuesB = buildIntegerPool(SMALL_CAP, ALT_OFFSET);
      zipfianTrace = buildZipfianTrace(TRACE_LEN, SMALL_CAP, 0.80, 106L);
      writeMask25 = buildPercentMask(TRACE_LEN, 25, 206L);
      ticker = new PaddedTicker();
      // Uses Runnable::run so logical-ticker refreshes do not flood ForkJoinPool.commonPool().
      cache =
          Caffeine.newBuilder()
              .executor(Runnable::run)
              .ticker(ticker)
              .maximumSize(SMALL_CAP)
              .refreshAfterWrite(Duration.ofSeconds(2))
              .build(
                  new CacheLoader<Integer, Integer>() {
                    @Override
                    public Integer load(Integer key) {
                      return valuesA[key];
                    }

                    @Override
                    public Integer reload(Integer key, Integer oldValue) {
                      int id = key;
                      return (oldValue < ALT_OFFSET) ? valuesB[id] : valuesA[id];
                    }
                  });
      for (int i = 0; i < SMALL_CAP; i++) {
        cache.put(keys[i], valuesA[i]);
      }
      cache.cleanUp();
    }

    @TearDown(Level.Iteration)
    public void tearDown() {
      cache.cleanUp();
    }
  }

  @Benchmark
  @Threads(4)
  public Integer refresh1C_4T(RefreshSingleCacheState s, ThreadState t) {
    int position = t.nextPosition();
    if (t.slot == 0 && (t.step & 1023) == 0) {
      s.ticker.advance(REFRESH_TICK_STEP_NANOS);
    }
    int id = s.zipfianTrace[position];
    Integer key = s.keys[id];
    if (s.writeMask25[position] == 0) {
      return s.cache.get(key);
    } else {
      Integer val = ((t.step & 1) == 0) ? s.valuesA[id] : s.valuesB[id];
      s.cache.put(key, val);
      return val;
    }
  }

  @State(Scope.Benchmark)
  public static class WeakKeysSingleCacheState {
    // Strong references prevent GC collection of weak keys during the benchmark.
    Object[] weakKeys;
    Integer[] valuesA;
    Integer[] valuesB;
    int[] zipfianTrace;
    byte[] writeMask30;
    Cache<Object, Integer> cache;

    @Setup(Level.Trial)
    public void setup() {
      weakKeys = buildObjectPool(SMALL_CAP);
      valuesA = buildIntegerPool(SMALL_CAP, 0);
      valuesB = buildIntegerPool(SMALL_CAP, ALT_OFFSET);
      zipfianTrace = buildZipfianTrace(TRACE_LEN, SMALL_CAP, 0.99, 107L);
      writeMask30 = buildPercentMask(TRACE_LEN, 30, 207L);
      // Matches State3C's weak-keys cache config for direct 1C-vs-3C comparison.
      cache = Caffeine.newBuilder().maximumSize(SMALL_CAP).weakKeys().recordStats().build();
      for (int i = 0; i < SMALL_CAP; i++) {
        cache.put(weakKeys[i], valuesA[i]);
      }
      cache.cleanUp();
    }

    @TearDown(Level.Iteration)
    public void tearDown() {
      cache.cleanUp();
    }
  }

  @Benchmark
  @Threads(1)
  public @Nullable Integer weakKeys1C_1T(WeakKeysSingleCacheState s, ThreadState t) {
    int position = t.nextPosition();
    int id = s.zipfianTrace[position];
    Object key = s.weakKeys[id];
    if (s.writeMask30[position] == 0) {
      return s.cache.getIfPresent(key);
    } else {
      Integer val = ((t.step & 1) == 0) ? s.valuesA[id] : s.valuesB[id];
      s.cache.put(key, val);
      return val;
    }
  }

  @State(Scope.Benchmark)
  public static class AsyncSingleCacheState {
    Integer[] keys;
    Integer[] valuesA;
    Integer[] valuesB;
    List<CompletableFuture<Integer>> readyFuturesA;
    List<CompletableFuture<Integer>> readyFuturesB;
    int[] zipfianTrace;
    byte[] opBucket;
    List<List<Integer>> batches4;
    BiFunction<Integer, Executor, CompletableFuture<Integer>> asyncLoader;
    BiFunction<Set<? extends Integer>, Executor, CompletableFuture<Map<Integer, Integer>>>
        asyncBulkLoader;
    AsyncCache<Integer, Integer> cache;
    Cache<Integer, Integer> syncView;

    @Setup(Level.Trial)
    public void setup() {
      keys = buildIntegerPool(MIXED_DOMAIN, 0);
      valuesA = buildIntegerPool(MIXED_DOMAIN, 0);
      valuesB = buildIntegerPool(MIXED_DOMAIN, ALT_OFFSET);
      readyFuturesA = new ArrayList<>(MIXED_DOMAIN);
      readyFuturesB = new ArrayList<>(MIXED_DOMAIN);
      for (int i = 0; i < MIXED_DOMAIN; i++) {
        readyFuturesA.add(CompletableFuture.completedFuture(valuesA[i]));
        readyFuturesB.add(CompletableFuture.completedFuture(valuesB[i]));
      }
      zipfianTrace = buildZipfianTrace(TRACE_LEN, MIXED_DOMAIN, 0.99, 108L);
      opBucket = buildBucketMask(TRACE_LEN, 208L);
      batches4 = buildFixedBatches(BATCH_COUNT, 4, zipfianTrace, keys, SMALL_CAP / 2);

      asyncLoader = (k, ex) -> readyFuturesA.get(k);
      asyncBulkLoader =
          (missingKeys, ex) -> {
            Map<Integer, Integer> loaded = new LinkedHashMap<>(missingKeys.size() * 2);
            for (Integer k : missingKeys) {
              loaded.put(k, valuesA[k]);
            }
            return CompletableFuture.completedFuture(loaded);
          };

      cache = Caffeine.newBuilder().maximumSize(SMALL_CAP).recordStats().buildAsync();
      syncView = cache.synchronous();
      for (int i = 0; i < SMALL_CAP; i++) {
        cache.put(keys[i], readyFuturesA.get(i));
      }
      syncView.cleanUp();
    }

    @TearDown(Level.Iteration)
    public void tearDown() {
      syncView.cleanUp();
    }
  }

  @Benchmark
  @Threads(4)
  @SuppressWarnings("FutureReturnValueIgnored")
  public @Nullable Object async1C_4T(AsyncSingleCacheState s, ThreadState t) {
    int position = t.nextPosition();
    int bucket = s.opBucket[position];
    int id = s.zipfianTrace[position];
    Integer key = s.keys[id];
    if (bucket < 45) {
      // 45% synchronous ready-future hit
      return s.syncView.getIfPresent(key);
    } else if (bucket < 70) {
      // 25% async get (hits and misses returning ready futures)
      return s.cache.get(key, s.asyncLoader).getNow(null);
    } else if (bucket < 90) {
      // 20% ready-future put overwriting with distinct CompletableFuture
      CompletableFuture<Integer> future =
          ((t.step & 1) == 0) ? s.readyFuturesA.get(id) : s.readyFuturesB.get(id);
      s.cache.put(key, future);
      return future;
    } else {
      // 10% 4-key getAll
      return s.cache.getAll(s.batches4.get(position & BATCH_MASK), s.asyncBulkLoader).getNow(null);
    }
  }

  @State(Scope.Benchmark)
  public static class ComputeFillRemoveSingleCacheState {
    Integer[] keys;
    Integer[] valuesA;
    Integer[] valuesB;
    int[] zipfianTrace;
    byte[] opBucket;
    List<List<Integer>> invalidateBatches;
    BiFunction<Integer, @Nullable Integer, Integer> computeFn;
    BiFunction<Integer, Integer, Integer> mergeFn;
    Function<Integer, Integer> computeIfAbsentFn;
    Cache<Integer, Integer> cache;

    @Setup(Level.Trial)
    public void setup() {
      keys = buildIntegerPool(MIXED_DOMAIN, 0);
      valuesA = buildIntegerPool(MIXED_DOMAIN, 0);
      valuesB = buildIntegerPool(MIXED_DOMAIN, ALT_OFFSET);
      zipfianTrace = buildZipfianTrace(TRACE_LEN, MIXED_DOMAIN, 0.80, 109L);
      opBucket = buildBucketMask(TRACE_LEN, 209L);
      invalidateBatches = buildFixedBatches(BATCH_COUNT, 8, zipfianTrace, keys, MIXED_DOMAIN);

      computeFn =
          (k, oldVal) -> {
            int id = k;
            if (oldVal == null) {
              return valuesA[id];
            } else {
              return (oldVal < ALT_OFFSET) ? valuesB[id] : valuesA[id];
            }
          };
      mergeFn =
          (oldVal, newVal) -> {
            int raw = oldVal;
            return (raw < ALT_OFFSET) ? valuesB[raw] : valuesA[raw - ALT_OFFSET];
          };
      computeIfAbsentFn = k -> valuesA[k];

      cache = Caffeine.newBuilder().maximumSize(SMALL_CAP).build();
      for (int i = 0; i < SMALL_CAP; i++) {
        cache.put(keys[i], valuesA[i]);
      }
      cache.cleanUp();
    }

    @TearDown(Level.Iteration)
    public void tearDown() {
      cache.cleanUp();
    }
  }

  @Benchmark
  @Threads(4)
  public @Nullable Integer computeFillRemove1C_4T(
      ComputeFillRemoveSingleCacheState s, ThreadState t) {
    int position = t.nextPosition();
    int bucket = s.opBucket[position];
    int id = s.zipfianTrace[position];
    Integer key = s.keys[id];
    if (bucket < 35) {
      // 35% asMap().compute (insert and update)
      return s.cache.asMap().compute(key, s.computeFn);
    } else if (bucket < 70) {
      // 35% asMap().merge (insert and update)
      Integer val = ((t.step & 1) == 0) ? s.valuesA[id] : s.valuesB[id];
      return s.cache.asMap().merge(key, val, s.mergeFn);
    } else if (bucket < 85) {
      // 15% get(key, fn) computeIfAbsent (hits and misses)
      return s.cache.get(key, s.computeIfAbsentFn);
    } else if (bucket < 93) {
      // 8% single-key remove
      return s.cache.asMap().remove(key);
    } else {
      // 7% 8-key invalidateAll
      s.cache.invalidateAll(s.invalidateBatches.get(position & BATCH_MASK));
      return key;
    }
  }

  @State(Scope.Benchmark)
  public static class LoadGetAllSingleCacheState {
    Integer[] keys;
    Integer[] valuesA;
    int[] zipfianTrace;
    List<List<Integer>> batches;
    LoadingCache<Integer, Integer> cache;

    @Setup(Level.Trial)
    public void setup() {
      keys = buildIntegerPool(MIXED_DOMAIN, 0);
      valuesA = buildIntegerPool(MIXED_DOMAIN, 0);
      zipfianTrace = buildZipfianTrace(TRACE_LEN, MIXED_DOMAIN, 0.99, 110L);
      batches = buildMixedSmallBatches(BATCH_COUNT, zipfianTrace, keys, 210L);
      // Single-key CacheLoader (no loadAll override) routes getAll through loadSequentially.
      cache = Caffeine.newBuilder().maximumSize(SMALL_CAP).build(k -> valuesA[k]);
      for (int i = 0; i < SMALL_CAP; i++) {
        cache.put(keys[i], valuesA[i]);
      }
      cache.cleanUp();
    }

    @TearDown(Level.Iteration)
    public void tearDown() {
      cache.cleanUp();
    }
  }

  @Benchmark
  @Threads(1)
  public Map<Integer, Integer> loadGetAll1C_1T(LoadGetAllSingleCacheState s, ThreadState t) {
    return s.cache.getAll(s.batches.get(t.nextPosition() & BATCH_MASK));
  }

  /* ========================================================================================== */
  /*                                   3C REGIME (6 METHODS)                                    */
  /* ========================================================================================== */

  /**
   * Shared state for the three-cache JVM regime ({@code 3C}). Constructs and warms three cache
   * configurations:
   * <ol>
   *   <li>{@code sizeCache}: {@code maximumSize}
   *   <li>{@code expiryCache}: {@code maximumSize + expireAfterWrite}
   *   <li>{@code weakCache}: {@code maximumSize + weakKeys + recordStats}
   * </ol>
   */
  @State(Scope.Benchmark)
  public static class State3C {
    Integer[] keys;
    Integer[] valuesA;
    Integer[] valuesB;
    // Strong references prevent GC collection of weak keys during the benchmark.
    Object[] weakKeys;

    int[] zipfianGetPutTrace;
    int[] zipfianSmallTrace;
    int[] scanTrace;
    byte[] writeMask5;
    byte[] writeMask25;
    byte[] writeMask30;
    byte[] writeMask50;

    LocalTicker expiryTicker;
    Cache<Integer, Integer> sizeCache;
    Cache<Integer, Integer> expiryCache;
    Cache<Object, Integer> weakCache;

    @Setup(Level.Trial)
    public void setup(BenchmarkParams params, Blackhole bh) {
      boolean isEvict = params.getBenchmark().endsWith("evict3C_scan1T");

      keys = buildIntegerPool(EVICT_TOTAL_KEYS, 0);
      valuesA = buildIntegerPool(EVICT_TOTAL_KEYS, 0);
      valuesB = buildIntegerPool(EVICT_TOTAL_KEYS, ALT_OFFSET);
      weakKeys = buildObjectPool(SMALL_CAP);

      zipfianGetPutTrace = buildZipfianTrace(TRACE_LEN, GET_PUT_DOMAIN, 0.99, 301L);
      zipfianSmallTrace = buildZipfianTrace(TRACE_LEN, SMALL_CAP, 0.99, 302L);
      scanTrace = buildScanTrace(TRACE_LEN, SMALL_CAP, EVICT_TOTAL_KEYS, 20, 0.99, 303L);
      writeMask5 = buildPercentMask(TRACE_LEN, 5, 401L);
      writeMask25 = buildPercentMask(TRACE_LEN, 25, 402L);
      writeMask30 = buildPercentMask(TRACE_LEN, 30, 403L);
      writeMask50 = buildPercentMask(TRACE_LEN, 50, 404L);

      expiryTicker = new LocalTicker();

      int sizeCap = isEvict ? SMALL_CAP : GET_PUT_CAP;
      sizeCache = Caffeine.newBuilder().maximumSize(sizeCap).build();
      // Uses Runnable::run to match expiryWrite1C_1T and keep logical-ticker maintenance sync.
      expiryCache =
          Caffeine.newBuilder()
              .executor(Runnable::run)
              .ticker(expiryTicker)
              .maximumSize(SMALL_CAP)
              .expireAfterWrite(Duration.ofSeconds(30))
              .build();
      weakCache = Caffeine.newBuilder().maximumSize(SMALL_CAP).weakKeys().recordStats().build();

      // 1. Prime all three caches past maximum/2 and through eviction so all three configurations
      //    initialize readBuffer, frequencySketch, and AccessOrderDeque / eviction paths.
      if (isEvict) {
        for (int i = 0; i < SMALL_CAP + OVERSHOOT_3C; i++) {
          sizeCache.put(keys[i], valuesA[i]);
        }
        sizeCache.cleanUp();
      } else {
        for (int i = 0; i < GET_PUT_CAP + OVERSHOOT_3C; i++) {
          Integer k = (i < keys.length) ? keys[i] : i;
          sizeCache.put(k, valuesA[i % valuesA.length]);
        }
        sizeCache.cleanUp();
        sizeCache.invalidateAll();
        sizeCache.cleanUp();
        for (int i = 0; i < GET_PUT_DOMAIN; i++) {
          sizeCache.put(keys[i], valuesA[i]);
        }
        sizeCache.cleanUp();
      }

      for (int i = 0; i < SMALL_CAP + OVERSHOOT_3C; i++) {
        expiryCache.put(keys[i], valuesA[i]);
      }
      expiryCache.cleanUp();

      Object[] extraWeakKeys = buildObjectPool(OVERSHOOT_3C);
      for (int i = 0; i < SMALL_CAP; i++) {
        weakCache.put(weakKeys[i], valuesA[i]);
      }
      for (int i = 0; i < OVERSHOOT_3C; i++) {
        weakCache.put(extraWeakKeys[i], valuesA[i]);
      }
      weakCache.cleanUp();

      // 2. Interleaved warmup across all three caches so Tier 3/C2 records all three
      //    receiver types naturally.
      for (int i = 0; i < WARMUP_3C_OPS; i++) {
        int idSize = isEvict ? zipfianSmallTrace[i] : zipfianGetPutTrace[i];
        int idSmall = zipfianSmallTrace[i];
        bh.consume(sizeCache.getIfPresent(keys[idSize]));
        bh.consume(expiryCache.getIfPresent(keys[idSmall]));
        bh.consume(weakCache.getIfPresent(weakKeys[idSmall]));
        if ((i & 7) == 0) {
          Integer v = ((i & 8) == 0) ? valuesA[idSmall] : valuesB[idSmall];
          sizeCache.put(keys[idSize], v);
          expiryCache.put(keys[idSmall], v);
          weakCache.put(weakKeys[idSmall], v);
        }
      }

      // 3. Reset each cache to a clean initial steady state matching its 1C counterpart.
      if (isEvict) {
        sizeCache.invalidateAll();
        sizeCache.cleanUp();
        for (int i = 0; i < SMALL_CAP; i++) {
          sizeCache.put(keys[i], valuesA[i]);
        }
      } else {
        for (int i = 0; i < GET_PUT_DOMAIN; i++) {
          sizeCache.put(keys[i], valuesA[i]);
        }
      }
      sizeCache.cleanUp();

      expiryTicker.reset();
      expiryCache.invalidateAll();
      expiryCache.cleanUp();
      for (int i = 0; i < SMALL_CAP; i++) {
        expiryCache.put(keys[i], valuesA[i]);
      }
      expiryCache.cleanUp();

      weakCache.invalidateAll();
      weakCache.cleanUp();
      for (int i = 0; i < SMALL_CAP; i++) {
        weakCache.put(weakKeys[i], valuesA[i]);
      }
      weakCache.cleanUp();
    }

    @TearDown(Level.Iteration)
    public void tearDown() {
      sizeCache.cleanUp();
      expiryCache.cleanUp();
      weakCache.cleanUp();
    }
  }

  @Benchmark
  @Threads(8)
  public @Nullable Integer getPut3C_readOnly8T(State3C s, ThreadState t) {
    return s.sizeCache.getIfPresent(s.keys[s.zipfianGetPutTrace[t.nextPosition()]]);
  }

  @Benchmark
  @Threads(8)
  public @Nullable Integer getPut3C_readWrite8T(State3C s, ThreadState t) {
    int position = t.nextPosition();
    int id = s.zipfianGetPutTrace[position];
    Integer key = s.keys[id];
    if (s.writeMask25[position] == 0) {
      return s.sizeCache.getIfPresent(key);
    } else {
      Integer val = ((t.step & 1) == 0) ? s.valuesA[id] : s.valuesB[id];
      s.sizeCache.put(key, val);
      return val;
    }
  }

  @Benchmark
  @Threads(1)
  public @Nullable Integer getPut3C_readHeavy1T(State3C s, ThreadState t) {
    int position = t.nextPosition();
    int id = s.zipfianGetPutTrace[position];
    Integer key = s.keys[id];
    if (s.writeMask5[position] == 0) {
      return s.sizeCache.getIfPresent(key);
    } else {
      Integer val = ((t.step & 1) == 0) ? s.valuesA[id] : s.valuesB[id];
      s.sizeCache.put(key, val);
      return val;
    }
  }

  @Benchmark
  @Threads(1)
  public Integer evict3C_scan1T(State3C s, ThreadState t) {
    int position = t.nextPosition();
    int id = s.scanTrace[position];
    Integer key = s.keys[id];
    Integer existing = s.sizeCache.getIfPresent(key);
    if (existing == null || s.writeMask5[position] != 0) {
      Integer val = ((t.step & 1) == 0) ? s.valuesA[id] : s.valuesB[id];
      s.sizeCache.put(key, val);
      return val;
    } else {
      return existing;
    }
  }

  @Benchmark
  @Threads(1)
  public @Nullable Integer expiryWrite3C_1T(State3C s, ThreadState t) {
    int position = t.nextPosition();
    if ((t.step & 255) == 0) {
      s.expiryTicker.advance(EXPIRY_TICK_STEP_NANOS);
    }
    int id = s.zipfianSmallTrace[position];
    Integer key = s.keys[id];
    if (s.writeMask50[position] == 0) {
      return s.expiryCache.getIfPresent(key);
    } else {
      Integer val = ((t.step & 1) == 0) ? s.valuesA[id] : s.valuesB[id];
      s.expiryCache.put(key, val);
      return val;
    }
  }

  @Benchmark
  @Threads(1)
  public @Nullable Integer weakKeys3C_1T(State3C s, ThreadState t) {
    int position = t.nextPosition();
    int id = s.zipfianSmallTrace[position];
    Object key = s.weakKeys[id];
    if (s.writeMask30[position] == 0) {
      return s.weakCache.getIfPresent(key);
    } else {
      Integer val = ((t.step & 1) == 0) ? s.valuesA[id] : s.valuesB[id];
      s.weakCache.put(key, val);
      return val;
    }
  }
}
