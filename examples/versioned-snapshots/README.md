# Cache snapshots by tenant and revision

A service can reuse immutable catalog snapshots across requests. Include both the tenant and the
source revision in the cache key so each request retrieves the snapshot for its own tenant and
revision. A request that learns about a committed update uses a new key, even if a load for the
previous revision is still in progress.

```java
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

/** Caches immutable catalog snapshots under their source revisions. */
class VersionedSnapshots {
  record CatalogKey(String tenant, long revision) {}

  /** Demonstrates tenant isolation, revision changes, and reuse of a cached snapshot. */
  public static void main(String[] args) {
    var original = new CatalogKey("north", 1);
    var updated = new CatalogKey("north", 2);
    var otherTenant = new CatalogKey("south", 1);
    var source = new HashMap<CatalogKey, List<String>>(Map.of(
        original, new ArrayList<>(List.of("notebook")),
        updated, List.of("notebook", "pencil"),
        otherTenant, List.of("pen")));

    Cache<CatalogKey, List<String>> cache = Caffeine.newBuilder()
        .maximumSize(1_000)
        .expireAfterWrite(Duration.ofMinutes(10))
        .build();

    var northSnapshot = cache.get(original, key -> List.copyOf(source.get(key)));
    assert northSnapshot.equals(List.of("notebook"));
    assert cache.get(otherTenant, key -> List.copyOf(source.get(key))).equals(List.of("pen"));
    assert cache.get(updated, key -> List.copyOf(source.get(key)))
        .equals(List.of("notebook", "pencil"));

    source.get(original).clear();
    assert northSnapshot.equals(List.of("notebook"));
    assert cache.get(original, key -> { throw new AssertionError("Expected a cache hit"); })
        .equals(List.of("notebook"));
  }
}
```

Save the snippet as `VersionedSnapshots.java`. With JDK 21 and a Caffeine 3.x JAR on disk, run
`java -ea -cp path/to/caffeine.jar VersionedSnapshots.java`. The example completes silently when
the assertions pass.

In a real service, read the committed revision from the authoritative store and load data for
that exact revision. If the store only serves the latest snapshot, read the revision and data
together or verify the revision during the load and retry on a mismatch. Otherwise a concurrent
update can cause newer data to be cached under an older revision.

The size limit and expiration reclaim old snapshots. An application can also invalidate an old
key after an update commits to reclaim it sooner. Each process still needs a way to observe the
new committed revision. Cache keys identify snapshots, and tenant access is checked independently.
