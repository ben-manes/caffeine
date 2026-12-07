/*
 * Copyright 2016 Branimir Lambov. All Rights Reserved.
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
package com.github.benmanes.caffeine.cache.issues;

import static com.google.common.truth.Truth.assertThat;
import static java.util.function.Function.identity;

import java.util.Set;

import org.junit.jupiter.params.ParameterizedTest;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.CacheSpec;
import com.github.benmanes.caffeine.cache.CacheSpec.CacheWeigher;
import com.github.benmanes.caffeine.cache.CacheSpec.Implementation;
import com.github.benmanes.caffeine.cache.CacheSpec.Maximum;
import com.github.benmanes.caffeine.cache.CacheSpec.Population;
import com.github.benmanes.caffeine.cache.CacheSpec.ReferenceType;
import com.github.benmanes.caffeine.cache.CacheSpec.Stats;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * CASSANDRA-11452: Hash collisions cause the cache to not admit new entries.
 *
 * @author Branimir Lambov (github.com/blambov)
 * @author ben.manes@gmail.com (Ben Manes)
 */
final class HashClashTest {
  private static final int STEP = 5;
  private static final long LONG_1 = 1L;
  private static final long ITERS = 200_000;
  private static final long CLASH = (ITERS << 32) ^ ITERS ^ 1;

  private static final boolean debug = false;

  @ParameterizedTest
  @SuppressWarnings({"CheckReturnValue", "ResultOfMethodCallIgnored"})
  @CacheSpec(implementation = Implementation.Caffeine, keys = ReferenceType.STRONG,
      weigher = {CacheWeigher.DISABLED, CacheWeigher.TEN}, population = Population.EMPTY,
      maximumSize = Maximum.ONE_FIFTY, stats = Stats.ENABLED)
  void clash(Cache<Long, Long> cache) {
    for (long j = 0; j < 300; ++j) {
      cache.get(1L, identity());
      cache.get(j, identity());
    }
    printStats(cache);
    printKeys(cache);

    // add a hashcode clash for 1
    assertThat(Long.hashCode(CLASH)).isEqualTo(Long.hashCode(LONG_1));
    cache.get(CLASH, identity());
    printKeys(cache);

    // repeat some entries to let CLASH flow to the probation head
    for (long j = 0; j < 300; ++j) {
      cache.get(1L, identity());
      cache.get(j, identity());
    }
    printKeys(cache);

    // Now run a repeating sequence which has a longer length than window space size.
    for (long i = 0; i < ITERS; i += STEP) {
      cache.get(1L, identity());
      for (long j = 0; j < STEP; ++j) {
        cache.get(-j, identity());
      }
    }
    printKeys(cache);
    printStats(cache);

    assertThat(cache.stats().hitRate()).isGreaterThan(0.99d);
  }

  @SuppressWarnings("SystemOut")
  @SuppressFBWarnings("UP_UNUSED_PARAMETER")
  private static void printStats(Cache<Long, Long> cache) {
    if (debug) {
      System.out.printf("size %,d requests %,d hit ratio %f%n",
          cache.estimatedSize(), cache.stats().requestCount(), cache.stats().hitRate());
    }
  }

  @SuppressWarnings("SystemOut")
  @SuppressFBWarnings("UP_UNUSED_PARAMETER")
  private static void printKeys(Cache<Long, Long> cache) {
    if (debug) {
      Set<Long> keys = cache.policy().eviction()
          .map(policy -> policy.hottest(Integer.MAX_VALUE).keySet())
          .orElseGet(cache.asMap()::keySet);
      System.out.println(keys);
    }
  }
}
