# Variable refresh and absolute expiration

A service can receive snapshots with different validity windows. A fixed refresh interval
makes both snapshots eligible for refresh at the same age, even when one is valid much longer
than the other. This example uses synthetic catalogs and a deterministic clock to show the
difference between refresh eligibility and the absolute expiration deadline.

With lifetimes of 30 and 120 seconds and a fixed refresh interval of 10 seconds, reading
both entries at 11 seconds reloads both. Computing expiration from each snapshot’s absolute
deadline keeps the original lifetimes intact after the reload.

A per-entry refresh policy could make the short-lived snapshot eligible at 10 seconds and
the long-lived one at 90 seconds. At 11 seconds only the short-lived entry would be eligible.
Those thresholds illustrate the proposed behavior in [#504](https://github.com/ben-manes/caffeine/issues/504).
The example exercises the released fixed-refresh API.

Save the following code as `VariableRefreshExperiment.java` and run it using JDK 21 and a
Caffeine 3.x JAR with assertions enabled.

```sh
java -ea -cp path/to/caffeine.jar VariableRefreshExperiment.java
```

```java
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import com.github.benmanes.caffeine.cache.CacheLoader;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;

/** Compares per-entry expiration with the fixed refresh interval using a deterministic clock. */
class VariableRefreshExperiment {
  record Snapshot(String data, long expiresAtNanos) {}

  /** Runs the workload and validates source fetches and expiration of each entry. */
  public static void main(String[] args) {
    var now = new AtomicLong();
    var reloads = new HashMap<String, Integer>();
    var source = Map.of("short", new Snapshot("short-lived catalog", nanos(30)),
        "long", new Snapshot("long-lived catalog", nanos(120)));
    var cache = Caffeine.newBuilder()
        .ticker(now::get)
        .executor(Runnable::run)
        .expireAfter(Expiry.writing((String key, Snapshot snapshot) ->
            Duration.ofNanos(snapshot.expiresAtNanos() - now.get())))
        .refreshAfterWrite(Duration.ofSeconds(10))
        .build(new CacheLoader<String, Snapshot>() {
          @Override public Snapshot load(String key) {
            return source.get(key);
          }
          @Override public Snapshot reload(String key, Snapshot prior) {
            reloads.merge(key, 1, Integer::sum);
            return new Snapshot(prior.data(), prior.expiresAtNanos());
          }
        });

    cache.get("short");
    cache.get("long");
    now.set(nanos(11));
    cache.get("short");
    cache.get("long");
    assert reloads.equals(Map.of("short", 1, "long", 1)) : reloads;

    now.set(nanos(30));
    assert cache.getIfPresent("short") == null;
    assert cache.getIfPresent("long") != null;
    now.set(nanos(120));
    assert cache.getIfPresent("long") == null;
    System.out.println("Fixed refresh applied to both entries; both absolute deadlines held.");
  }

  /** Converts a simulated time in seconds to nanoseconds. */
  private static long nanos(long seconds) {
    return Duration.ofSeconds(seconds).toNanos();
  }
}
```
