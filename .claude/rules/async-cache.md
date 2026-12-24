---
paths:
  - "caffeine/src/**/Async*.java"
  - "caffeine/src/**/LocalAsync*.java"
  - "caffeine/src/main/java/com/github/benmanes/caffeine/cache/LocalCache.java"
  - "caffeine/src/main/java/com/github/benmanes/caffeine/cache/BoundedLocalCache.java"
---

# Async Cache Patterns

## Delegation

- Values are `CompletableFuture<V>` in a wrapped `LocalCache<K, CompletableFuture<V>>`.
- `AsyncRemovalListener`, `AsyncWeigher`, and `AsyncExpiry` adapt user callbacks.
- `synchronous()` unwraps with `Async.getIfReady()`: readiness checks followed by `join()`,
  returning null for in-flight/failed futures or a future obtruded between the checks and join.
- Weak/soft values are unsupported: references would track the future, not its value.

## Future Lifecycle

- In-flight futures have weight 0 and `ASYNC_EXPIRY` (~220 years). Completion finalizes only
  deferred weight/expiry work; a future already complete at insertion was weighed and dated then.
  An incomplete replacement releases its predecessor's weight and receives creation expiry when
  its value materializes; it does not reserve the old weight or preserve update classification.
  While a node's expiration is still the sentinel, every value that lands on it through any write
  API is dated by `expireAfterCreate`, since `AsyncExpiry` has no current duration to pass to
  `expireAfterUpdate`; the synchronous cache, which orders the write after the load, updates.
  Finalization is a dependent action, so a caller can read the value while `Policy` reports weight
  0 and no expiration (`getExpiresAfter`, `ageOf` empty), the common case with a costly `Weigher`
  or `Expiry` since finalization runs them after the caller is released; a `setExpiresAfter` made
  in that window is kept. Dependents run newest first, so finalization also follows every
  synchronous stage that callers attached during the load, and the value stays readable past its
  write or variable lifetime by their run time; reads do not start that lifetime early (declined,
  see design-decisions, *Async Synchronous View*). A `Weigher` or `Expiry` that throws there is
  logged, counted as a load failure, and removes the mapping the caller already received.
  Single-key `handleCompletion` leaves the completed loader future successful. Bulk finalization
  continues through the proxies and fails the aggregate `getAll` future if it encounters an error.
  Failure cleanup preserves a distinct successor future in both single and bulk completions;
  the two `AsyncCacheTest.*weigherFails_preservesConcurrentReplacement` methods pin that boundary.
  Reinserting the same future creates no separate owner: its earlier finalizer may still remove
  it on failure, or move its fixed access and write times on success. Do not add per-insertion
  generation tracking for that case.
- Determine `handleCompletion`'s `deferred` flag **before storing the future**. Sampling only
  after insertion can miss a concurrent completion and leave weight 0 and the sentinel indefinitely.
  When there is no load to record (not `deferred`, and not `computed` or statistics are disabled),
  recheck readiness after storage before skipping the callback. An obtrusion during the write can
  require cleanup without a load failure.
  A future marked `deferred` can complete before insertion reads it, so a quiet
  `replace` rechecks the entry's sentinel. `AsyncExpiry` cannot distinguish completion from a
  genuine update. Do not defer every creation there: the synchronous `asMap()` compute family
  installs completed futures without completion handlers.
- `handleCompletion`, `AsyncBulkCompleter.fillProxies` and `handleRewrite` (a write of the same
  future that completed while the write ran) use `replace(..., quietly=true)`.
  `UpdateTask` updates weight/expiry without incrementing the sketch or climber hit counters.
  Loud completion double-counted admission frequency and added a synthetic window hit per miss,
  degrading measured hit rate (w50 -38.6pp; stress@512 -12.7pp). User replacements remain loud.
- Record a load when `computed || deferred`: `get`/`getAll` and map computations record their
  computation; `put`, `putIfAbsent`, and `replace` on either surface record only futures that are
  not already completed with a value at insertion: an in-flight future, or one already failed or
  completed with null, which counts as a load failure. A write completed with a value loads
  nothing, even when the future is later obtruded or broken (`handleCompletion_completedWrite_*`).
  Preserve failure accounting for in-flight writes (`computeIfAbsent_present_failed`,
  `handleCompletion_brokenFuture_*`); "writes never record loads" is incorrect.
- Null results and failed futures remove the mapping without invoking the user's removal
  listener. Refresh failure preserves the old value.
- A bulk proxy belongs to `AsyncBulkCompleter`, not `handleCompletion`. Cancellation leaves it
  mapped until `fillProxies` obtrudes the loaded value, and a caller's own completion of the proxy
  (`completeOnTimeout`) is served, without expiring, until then. This is accepted: cancellation may
  abandon dependent actions without making the value uncacheable, and dropping the mapping would
  prevent its eventual value from reaching a removal listener. Do not add cancellation cleanup to
  the bulk path, or let a caller's earlier completion win: the likeliest one is a timeout that
  caller meant for itself. A caller that completes the proxy and writes it back with `put` dates its
  own value, and the fill keeps that variable deadline for the loaded value. This is accepted too; a
  caller that wants its own value replaces the mapping with a distinct future.
- A single-key load's future is the loader's result, so a caller's `completeOnTimeout` on it becomes
  the cached value and its `orTimeout` discards the load. Accepted: storing a cache-owned future per
  load is declined, and callers apply a timeout to a `copy()`.
- If bulk setup fails before loader dispatch, remove only that call's installed proxies and
  complete them exceptionally. A read-expiry throw on another key must not leave those futures
  ownerless; conditional removal preserves a concurrent replacement. Propagate the original
  failure without a load statistic or load-failure log, since loading never started. Cleanup
  remains unguarded against a second failure from broken ticker or key operations.
- Treat a completed valueless mapping as absent. Completion precedes removal, and
  `fillProxies` can run a caller's dependent action between them. Waiting for that mapping in
  `tryComputeRefresh` cannot make progress; `AsyncLoadingCacheTest.refresh_bulkAbsentKey`
  pins refresh of an unfulfilled bulk key.
- `fillProxies` fills a batch's proxies one at a time on the thread running the completer, and
  each completion can run that proxy's non-async dependent actions before the next proxy is filled.
  It runs before the unrequested entries are stored, by design; see
  [refresh internals](../docs/design-decisions.md#refresh-internals).
  A dependent running inline in this loop that waits for a sibling proxy, directly or through a
  `synchronous()` read of its key, waits on its own completer. The batch stalls until that wait
  ends or the sibling is completed elsewhere. No fill order avoids this hazard of blocking in a
  non-async stage. Use `thenCombine` or an async stage with an executor that runs it off-thread.
  Filling proxies in separate off-thread tasks would decouple their completions, but changes
  dependent execution and adds a task per proxy.
- `handleCompletion`, the bulk completer's `failProxies` and the three refresh completions
  (`tryRefresh`, `RefreshOperation.complete`, `tryComputeRefresh`) suppress logging for a
  bare `CancellationException`/`TimeoutException`; for refresh this qualifies the javadoc's "all
  exceptions thrown during refresh will be logged", and the failure is still recorded.
  Do not unwrap a `CompletionException` from a user stage such as `orTimeout().thenApply(...)`:
  it is indistinguishable from a timeout thrown by loader code, which must remain reportable.

## Removal Listeners

- `AsyncRemovalListener` runs in `notifyRemoval`'s task, so it invokes the listener in place when
  the future is done. A pending future chains `thenAccept()` and dispatches through the executor,
  because the callback runs on the thread that completes the future, with inline fallback on
  rejection. It invokes the listener only for a successful, non-null value; listener exceptions are
  logged at WARNING and swallowed, an `InterruptedException` after restoring the interrupt status.
- `LocalCache.notifyOnReplace` captures `oldFuture` in `newFuture.whenComplete(...)` to suppress
  notifications when distinct futures resolve to the same value instance (#593). A listener may
  close that value, so early notification is unsafe. This retains predecessors until their
  successors complete: 50 replacements retained 50 predecessors while the newest was incomplete,
  and none after completion or with no listener.
- This retention is accepted for user-supplied futures that never complete; refresh begins only
  on ready futures and cannot grow the chain. Weak predecessors lose required REPLACED
  notifications, reversing the registration still captures them once they complete, and eager
  notification reopens #593. None is an acceptable repair.

## Map Views

Both async views override `replaceAll` with per-key computation. `ConcurrentMap`'s default
applies the function outside its CAS and retries on a lost race, as CHM's override also does.
That can discard computed values without removal notifications. The views use atomic remapping
like the native caches; the synchronous view passes `recordLoad = false` to match
`Cache.asMap().replaceAll`. Iterating `keySet()` preserves each view's entry eligibility,
including the synchronous view's filtering of in-flight values through `getIfReady`.
