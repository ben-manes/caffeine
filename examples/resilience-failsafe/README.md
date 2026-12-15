[Failsafe][failsafe] can retry a failed cache load, limit how long it runs, or provide a fallback.
The examples below use a `String load(int key)` method that calls a remote service.

### Retry
This [retry policy][retry] allows up to three attempts, one second apart.

```java
var retryPolicy = RetryPolicy.<String>builder()
    .withDelay(Duration.ofSeconds(1))
    .withMaxAttempts(3)
    .build();
var retry = Failsafe.with(retryPolicy);

// Retry outside the cache so other writes can proceed between attempts
Cache<Integer, String> cache = Caffeine.newBuilder().build();
retry.get(() -> cache.get(1, this::load));

// Retry inside the asynchronous load so callers share the same attempts
AsyncCache<Integer, String> asyncCache = Caffeine.newBuilder().buildAsync();
asyncCache.get(1, (key, executor) -> retry.getAsync(() -> load(key)));
```

### Timeout
Apply a [timeout][timeout] around the retry policy to give all attempts a shared time limit.

```java
var timeout = Timeout.<String>builder(Duration.ofSeconds(10)).withInterrupt().build();
Failsafe.with(timeout, retryPolicy).get(() -> cache.get(2, this::load));
```

### Fallback
A [fallback policy][fallback] supplies a value when the retries fail. For both synchronous and
asynchronous caches, a fallback applied outside `get` serves only the caller. A fallback returned
by the loader becomes the cached value.

```java
var failsafe = Failsafe.with(Fallback.of("fallback"), retryPolicy);

// The next request can try the service again
failsafe.get(() -> cache.get(3, this::load));

// Later requests for this key reuse the fallback
asyncCache.get(3, (key, executor) -> failsafe.getAsync(() -> load(key)));
```

Even after the service recovers, `asyncCache` keeps returning `"fallback"` until the entry is
replaced or removed. Set an expiration time to limit how long callers share a fallback.

[failsafe]: https://failsafe.dev
[retry]: https://failsafe.dev/retry
[timeout]: https://failsafe.dev/timeout
[fallback]: https://failsafe.dev/fallback
