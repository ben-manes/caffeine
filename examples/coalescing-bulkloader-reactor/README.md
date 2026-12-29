Using [Reactor][reactor] data streams, you can combine independent asynchronous loads into batches.
This may reduce the amount of work that the source system has to perform, thereby improving its
scalability and response times. However, this comes at the cost of a small buffering delay to
consolidate the operations.

The [bufferTimeout][] operator accumulates requests until reaching a maximum size or time limit.
Since each request consists of a key and its pending result, when the subscriber is notified it
performs the batch load and completes the key's future with its corresponding value.

In some scenarios it may be desirable to only aggregate cache refreshes rather than imposing delays
on callers awaiting explicit loads. An automated reload initiated by `refreshAfterWrite` will occur
on the first stale request for an entry. While the key is being refreshed the previous value
continues to be returned, in contrast to eviction which forces retrievals to wait until the value
is loaded anew. In such cases, batching these optimistic reloads can minimize the impact on the
source system without adversely affecting the responsiveness of the explicit requests.

### Refresh coalescing
A [Sink][sink] collects requests, buffering them up to the configured threshold, and subsequently
delivers the batch to the subscriber. The `parallelism` setting determines the number of concurrent
bulk loads that can be executed if the size constraint results in multiple batches.

```java
public final class CoalescingBulkLoader<K, V> implements CacheLoader<K, V> {
  private final Function<Set<K>, Map<K, V>> mappingFunction;
  private final Sinks.Many<Entry<K, CompletableFuture<V>>> sink;

  /**
   * @param maxSize the maximum entries to collect before performing a bulk request
   * @param maxTime the maximum duration to wait before performing a bulk request
   * @param parallelism the number of parallel bulk loads that can be performed
   * @param mappingFunction the function to compute the values
   */
  public CoalescingBulkLoader(int maxSize, Duration maxTime, int parallelism,
      Function<Set<K>, Map<K, V>> mappingFunction) {
    this.sink = Sinks.many().unicast().onBackpressureBuffer();
    this.mappingFunction = requireNonNull(mappingFunction);
    sink.asFlux()
        .bufferTimeout(maxSize, maxTime, /* fairBackpressure= */ true)
        .map(requests -> requests.stream().collect(
            groupingBy(Entry::getKey, mapping(Entry::getValue, toList()))))
        .parallel(parallelism)
        .runOn(Schedulers.boundedElastic())
        .subscribe(this::handle);
  }
```

To ensure immediate responses for explicit loads these calls directly invoke the mapping function,
while the optimistic reloads are instead submitted to the sink. It's worth noting that this call is
`synchronized`, as a sink does not support concurrent submissions.

```java
  @Override public V load(K key) {
    return loadAll(Set.of(key)).get(key);
  }

  @Override public Map<K, V> loadAll(Set<? extends K> keys) {
    return mappingFunction.apply(keys);
  }

  @Override public synchronized CompletableFuture<V> asyncReload(K key, V oldValue, Executor e) {
    var entry = Map.entry(key, new CompletableFuture<V>());
    sink.tryEmitNext(entry).orThrow();
    return entry.getValue();
  }
```

The subscriber receives a batch of requests, each consisting of a key and its pending future results.
A key may have more than one future, such as when it is invalidated and reloaded before the batch is
delivered. The subscriber performs the synchronous load and then either completes the key's futures
with the corresponding value or an exception if a failure occurs.

```java
  private void handle(Map<K, List<CompletableFuture<V>>> requests) {
    try {
      var results = mappingFunction.apply(requests.keySet());
      requests.forEach((key, futures) -> {
        var value = results.get(key);
        futures.forEach(future -> future.complete(value));
      });
    } catch (Throwable t) {
      requests.values().stream().flatMap(List::stream)
          .forEach(future -> future.completeExceptionally(t));
    }
  }
```

### Async coalescing
The previous logic can be streamlined if all loads should be collected into batches. This approach
is most suitable for an `AsyncLoadingCache` since it does not block any other map operations while
an entry is being loaded.

```java
public final class CoalescingBulkLoader<K, V> implements AsyncCacheLoader<K, V> {
  private final Function<Set<K>, Map<K, V>> mappingFunction;
  private final Sinks.Many<Entry<K, CompletableFuture<V>>> sink;

  public CoalescingBulkLoader(int maxSize, Duration maxTime, int parallelism,
      Function<Set<K>, Map<K, V>> mappingFunction) {
    this.sink = Sinks.many().unicast().onBackpressureBuffer();
    this.mappingFunction = requireNonNull(mappingFunction);
    sink.asFlux()
        .bufferTimeout(maxSize, maxTime, /* fairBackpressure= */ true)
        .map(requests -> requests.stream().collect(
            groupingBy(Entry::getKey, mapping(Entry::getValue, toList()))))
        .parallel(parallelism)
        .runOn(Schedulers.boundedElastic())
        .subscribe(this::handle);
  }

  @Override public synchronized CompletableFuture<V> asyncLoad(K key, Executor e) {
    var entry = Map.entry(key, new CompletableFuture<V>());
    sink.tryEmitNext(entry).orThrow();
    return entry.getValue();
  }

  private void handle(Map<K, List<CompletableFuture<V>>> requests) {
    try {
      var results = mappingFunction.apply(requests.keySet());
      requests.forEach((key, futures) -> {
        var value = results.get(key);
        futures.forEach(future -> future.complete(value));
      });
    } catch (Throwable t) {
      requests.values().stream().flatMap(List::stream)
          .forEach(future -> future.completeExceptionally(t));
    }
  }
}
```

[reactor]: https://projectreactor.io
[bufferTimeout]: https://projectreactor.io/docs/core/release/api/reactor/core/publisher/Flux.html#bufferTimeout-int-java.time.Duration-
[sink]: https://projectreactor.io/docs/core/release/api/reactor/core/publisher/Sinks.html
