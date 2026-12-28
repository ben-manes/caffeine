---
name: audit-coverage-gaps
description: Discover test coverage gaps that could hide correctness defects
context: fork
agent: auditor
disable-model-invocation: true
---

For each behavior, ask what incorrect result could still pass the existing assertions.
For example, would a test that expects a callback to throw detect a wrong mapping
left behind after the exception?

If no findings remain, revisit the priority paths below. Check which tests reach
each edge case and which assertions would detect the incorrect result. Investigate
any gap between executing a path and checking its effects.

1. For each public method, identify the hardest-to-test edge cases:
   - Null values (where permitted)
   - Maximum/minimum weight
   - Zero-duration expiration
   - Mapping functions that return the same instance
   - Mapping functions that throw
   - Weighers that throw
   - Expiry callbacks that throw
   - CompletableFuture values (async cache edge cases)
   - Keys/values with colliding or slow hashCode/equals

2. For each edge case, trace the code path. Does the code handle it correctly?
   Follow the outcome to every observer. For each one, identify the assertion that
   would fail if only that observer saw the wrong result. Include fixture checks
   and Lincheck validators where they run.

   - When callers share a load, retain the futures they received. After a failure,
     check that each settled with the right cause, even if a write detached it
     from the cache. Check completion before joining so a stranded waiter fails fast.
   - When a newer operation takes over, complete or cancel the old one after the
     successor registers. Check both the successor's identity and its eventual effect.
   - When several views expose the same operation, exercise it through each distinct
     implementation. Entries from an iterator and a spliterator can have the same
     type and contents but route `setValue` through different maps.
   - For publication guarantees, check what the reader sees after observing a new
     mapping. The value alone cannot tell you whether an earlier independent write
     became visible to that reader.

3. Identify combinatorially hard behavioral dimensions:
   - Operation A on expired entry during concurrent operation B
   - Exception in user callback X while holding lock Y
   - GC collecting reference R between code points P and Q
   - Fast path falls through to slow path under contention (e.g.,
     entry appears expired on fast path, recovers under lock on slow path)
   - Async cache: future completes between check and action (e.g.,
     isComputingAsync returns true, but future completes before
     the code that depends on that check executes)

4. For each candidate gap, provide a minimal test case with the specific
   cache configuration and thread interleaving needed to reach the code path.
   Where feasible, break just the proposed guarantee in a private tree. Show which
   existing tests still pass, that the proposed test fails for the intended reason,
   and that it passes on the original code. Report the scope of the comparison.
   A gap in one suite may already be covered in another.

Priority ordering:
- Paths involving the catch-commit-rethrow pattern (doComputeIfAbsent, remap)
- Slow paths reachable only via contention (synchronized blocks after optimistic checks)
- Interactions between expiration and the async value lifecycle (ASYNC_EXPIRY, isComputingAsync)

Focus only on behavioral coverage gaps that could hide correctness bugs.
