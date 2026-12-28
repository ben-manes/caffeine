package com.github.benmanes.caffeine.cache;

import java.time.Duration;
import java.util.Locale;
import java.util.SplittableRandom;

/** Drives policy maintenance through public operations for inspection of the compiled callers. */
public final class PolicyProbe {
  private static final int CAPACITY = 16_384;
  private static final int BATCH = 8_192;
  private static final int BATCHES = 512;
  private static final Duration[] DELAYS = {
    Duration.ofSeconds(1), Duration.ofMinutes(2), Duration.ofHours(2),
    Duration.ofDays(3), Duration.ofDays(14)
  };

  private PolicyProbe() {}

  /** Run one profile per VM so that the branch histories stay separate. */
  public static void main(String[] args) {
    if (args.length != 1) {
      throw new IllegalArgumentException("Expected hot, mixed, scan or timer");
    }
    String profile = args[0];
    boolean hot = profile.equals("hot");
    boolean read = hot || profile.equals("mixed");
    var builder = Caffeine.newBuilder().initialCapacity(CAPACITY)
        .maximumSize(CAPACITY).executor(Runnable::run);
    if (profile.equals("timer")) {
      builder.ticker(() -> 0L).expireAfter(Expiry.creating(
          (Integer key, Boolean value) -> DELAYS[key % DELAYS.length]));
    } else if (!read && !profile.equals("scan")) {
      throw new IllegalArgumentException(profile);
    }
    Cache<Integer, Boolean> cache = builder.build();
    var map = (BoundedLocalCache<Integer, Boolean>) cache.asMap();
    var keys = new Integer[CAPACITY];
    for (int i = 0; i < CAPACITY; i++) {
      keys[i] = i;
      cache.put(keys[i], true);
    }
    cache.cleanUp();

    var random = new SplittableRandom(1);
    int unchanged = 0;
    int decreases = 0;
    long before = map.readBuffer.reads();
    for (int batch = 0; batch < BATCHES; batch++) {
      int size = sketchCount(map);
      if (read) {
        for (int i = 0; i < BATCH; i++) {
          int bound = (hot || random.nextBoolean()) ? 32 : CAPACITY;
          if (cache.getIfPresent(keys[random.nextInt(bound)]) == null) {
            throw new AssertionError("Unexpected miss");
          }
        }
      } else {
        int start = CAPACITY + batch * BATCH;
        for (int i = 0; i < BATCH; i++) {
          cache.put(start + i, true);
        }
      }
      cache.cleanUp();
      int after = sketchCount(map);
      unchanged += (size == after) ? 1 : 0;
      decreases += (size > after) ? 1 : 0;
    }
    long drained = map.readBuffer.reads() - before;
    if ((cache.estimatedSize() != CAPACITY) || (read && (drained == 0))) {
      throw new AssertionError("Check occupancy and read recording");
    }
    System.err.printf(Locale.ROOT, "%s: %,d requests, %,d reads drained, %d batches, "
        + "%d unchanged counts, %d decreases%n",
        profile, BATCH * BATCHES, drained, BATCHES, unchanged, decreases);
    if (hot ? (unchanged == 0) : (decreases == 0)) {
      throw new AssertionError("Check the sketch profile before interpreting the dump");
    }
  }

  /** Reads the number of successful updates counted toward the next sketch reset. */
  private static int sketchCount(BoundedLocalCache<?, ?> map) {
    map.evictionLock.lock();
    try {
      return map.frequencySketch().size;
    } finally {
      map.evictionLock.unlock();
    }
  }
}
