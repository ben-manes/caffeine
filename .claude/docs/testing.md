# Test Infrastructure Guide

## Parameterized Test System

Tests use a custom JUnit Jupiter parameterization framework built on `@CacheSpec`.

### Writing a test

```java
@ParameterizedTest
@CacheSpec(population = Population.FULL, expireAfterWrite = Expire.ONE_MINUTE)
void myTest(Cache<Int, Int> cache, CacheContext context) {
  // cache is pre-populated per @CacheSpec
  // context holds configuration + test utilities
  assertThat(cache).hasSize(context.original().size());
}
```

Compile a new or changed test with `CI=true`, which adds `-Werror` as the ErrorProne job does. The
traps that have cost a rebuild:
- Truth's `IterableSubject.hasSize(int)` does not take a `long` such as `context.initialSize()`;
  `CollectionSubject.assertThat` (`hasSize(long)`) does.
- Refaster rejects `list.add(0, e)` and `deque.remove(e)`, and the `addFirst` it suggests does not
  exist at `--release 11`; build an expected order in an `ArrayDeque`.
- ErrorProne rejects `System.out` (`SystemOut`) and a `supplyAsync` whose supplier returns a
  future; use `runAsync` when the task's result is not needed.
- Deleting a class's last plain `@Test` can leave its imports unused.

### How it works

1. **`@CacheSpec`** declares test dimensions as enum values. Each dimension
   (implementation, compute, keys, values, maximum, expiry, loader, etc.)
   has a set of enum variants.

2. **`CacheGenerator`** computes the Cartesian product of all declared enum
   values, filtered by compatibility rules.

3. **`CacheProvider`** (implements `ArgumentsProvider`) feeds combinations to
   JUnit. It inspects the test method's parameter types to filter further —
   a method taking `AsyncCache` won't receive sync-only configurations.

4. **`CaffeineCacheFromContext`** constructs a `Caffeine` builder from each
   `CacheContext` configuration, populates it, and passes it to the test.

5. **`CacheValidationInterceptor`** runs post-test validation on every test
   via JUnit's `InvocationInterceptor`:
   - Validates internal cache structure (`CacheSubject.isValid()`)
   - Checks executor completion
   - Verifies statistics consistency
   - Validates removal/eviction notifications

### Key classes

| Class | Location | Purpose |
|-------|----------|---------|
| `CacheSpec` | testFixtures | Annotation declaring test dimensions |
| `CacheProvider` | testFixtures | JUnit ArgumentsProvider |
| `CacheGenerator` | testFixtures | Cartesian product + filtering |
| `CacheContext` | testFixtures | Configuration holder + utilities |
| `CaffeineCacheFromContext` | testFixtures | Context → Caffeine builder factory |
| `CacheValidationInterceptor` | testFixtures | Post-test validation |
| `Options` | testFixtures | `-P` system property filters |

### CacheContext utilities

- `context.ticker()` — FakeTicker for time control (`ticker.advance(Duration)`)
- `context.original()` — pre-populated entries (insertion order)
- `context.absentKey()` / `absentValue()` — guaranteed-absent values
- `context.firstKey()`, `middleKey()`, `lastKey()` — keys from population
- `context.intern(T)` — thread-local interning for weak/soft reference tests
- `context.evictionListener()` — cast to `ConsumingRemovalListener` for assertions

### Population sizes

- `EMPTY` = 0, `SINGLETON` = 1, `PARTIAL` = 25, `FULL` = 50
- Pre-populated caches never exceed max size (no evictions during setup)

### Filtering with -P flags

```bash
-Pimplementation=caffeine  # caffeine or guava
-Pkeys=strong              # strong or weak
-Pvalues=strong            # strong, weak, or soft
-Pcompute=sync             # sync or async
-Pstats=enabled            # enabled or disabled
```

Processed by `Options.java`. Case-insensitive enum matching.

### Sharding

```bash
-PshardCount=40 -PshardIndex=0
```

`ShardedTestFilter` partitions at method granularity (FarmHash) for balanced CI. A class tagged
`isolated` is left out of `test`, and so out of every shard, and runs in `isolatedTest` with a fresh
JVM per class, as jcache's isolated tests do; run one locally with
`./gradlew :caffeine:isolatedTest --tests 'Class.method'`. Unlike jcache's, the forks run one at a
time: with `Issue568Test`'s 100 threads and `MultiThreadedTest`'s 20 saturating a 4-CPU runner from
sibling JVMs, `ReferenceTest.put_async` once found none of its 50 weak-keyed entries removed after
its forced collection, which it never did when it ran last in a shard on an idle machine. Three
classes are tagged, because what ran before them in a shared JVM slowed them several-fold:

- `MultiThreadedTest` saturates the cache's hot path, which an earlier test's inline mock leaves
  instrumented (see [Inline mocks slow the whole JVM](#inline-mocks-slow-the-whole-jvm)).
- `ReferenceTest` waits on a forced full collection per case. JUnit runs `@Isolated` classes
  serially after the rest of a shard, against the heap it left, about 380 MB live, where each
  collection took a median 0.13 s on JDK 27. On JDK 11 its 23,605 cases cost 93 minutes across
  the shards, and the shards that drew its larger methods ran 14 to 21 minutes against a 6-minute
  median; in `isolatedTest` they took 14 minutes, at 0.035 s a case.
- `Issue568Test.resurrect` forces about a thousand full collections from 100 threads, which took
  6.4 minutes at the end of its shard.

The workflow lists those extra suites, longest first (Fray, then `isolatedTest`), ahead of the
shards. GitHub runs 20 jobs at a time, so a long job that starts late is the run's tail, as Fray's
21 minutes were when it started 27 minutes into a run whose shards took 4 to 6.

## Assertion Patterns

### Truth subjects

```java
import static com.github.benmanes.caffeine.cache.CacheSubject.assertThat;

assertThat(cache).isEmpty();
assertThat(cache).hasSize(5);
assertThat(cache).containsKey(key);
assertThat(cache).containsExactlyKeys(list);
```

Custom subjects: `CacheSubject`, `AsyncCacheSubject`, `CacheContextSubject`,
`MapSubject`, `CollectionSubject`, `FutureSubject`. `LocalCacheSubject` (reached via
`CacheSubject.isValid()`) is the deep internal oracle; its climber checks assert the probe-state
invariants — ladder bounds, `refractoryLeft ≤ starvation.rung` and the walk budget it was split
from (`Walk.samples`, on an object that exists only while walking), sample-counter sanity
including `sample.probationHits ≤ sample.hits − sample.windowHits`, and a finite, non-negative
frozen probation baseline.

`isValid()` expects settled async work: it fails on a future that is in flight or failed, and on
any registered refresh. `isValidInFlight()`, on `CacheSubject` and `AsyncCacheSubject`, makes the
same checks while loads and refreshes are pending, failing only on a completed refresh whose
token remains. `LoadingCacheFuzzer` uses it, since pending work is the state it explores. Both
also fail if an unbounded cache without a loader has allocated its refresh map, even an empty one:
the writes it sends straight to `ConcurrentHashMap` skip the refresh discard, which is safe only
while it can hold no refresh.

`AbstractLincheckCacheTest` calls `assertThat(cache).isValid()` from `@Validate` after each
execution in both model checking and stress mode. A linearizable history can still leave the
deques or weights inconsistent. The check drains maintenance, so check for stranded work
before cleanup. The model checker excludes `CacheSubject.isValid` from instrumentation to
avoid a snapshot restoration failure in Lincheck 4.0. The assertions still run.

### Removal listener verification

```java
var listener = (ConsumingRemovalListener<Int, Int>) context.evictionListener();
// ... cache operation ...
assertThat(listener.removed()).containsExactly(
    new RemovalNotification<>(key, value, RemovalCause.EXPIRED));
```

The cache logs and swallows a listener's exception, so a listener that checks each notification
records its failures where the test asserts them. Under load keep that check cheap: in
`Solr10141Test.clear` the listener runs for about 10M removals, and an `assertWithMessage` per
call left 4-5M of them queued on the common pool when the load ended, against 0.1-2M with a plain
comparison, which took the drain past Awaitility's 10 s bound on a slow CI runner.

### Async coordination

```java
import static com.github.benmanes.caffeine.testing.Awaits.await;

await().until(() -> cache.estimatedSize() == expected);
await().until(() -> executor.submitted() == executor.completed());
```

#### Pinning a non-termination bug

`@Timeout` cannot catch one. Jupiter's default thread mode is the same thread and the project sets
no `junit.jupiter.execution.timeout.thread.mode.default`, so the deadline is only checked after the
method returns and a spinning test hangs the build instead of failing it. The suite's futures are
also joined without a bound, so `FutureSubject.succeedsWith` blocks forever on its own.

Drive the completion that triggers the spin from `Threads.executor` and gate the
assertions behind a bounded `await()`, which fails with `ConditionTimeoutException` at Awaitility's
default. `AsyncLoadingCacheTest.refresh_bulkAbsentKey` is the worked example: the `await()` before
its `succeedsWith` calls is what makes a regression fail rather than hang, so do not remove it as
redundant.

### GC testing

```java
var ref = new SoftReference<>(target);
GcFinalization.awaitClear(ref);  // Forces GC + reference processing
```

Use `Awaits.awaitFullGc()` for full GC with cleaner registration.
Inherently flaky — use `GcFinalization` utilities, not `System.gc()`.

## Race Testing Patterns

These patterns force specific interleavings without Fray. Used for white-box
testing of internal paths, mostly in `BoundedLocalCacheTest`.

### Forcing the slow path (synchronized(node) block)

Hold the node monitor on the main thread, start a writer on another thread,
wait for it to block, then mutate state while it's blocked:

```java
synchronized (node) {
    var future = CompletableFuture.runAsync(() -> {
        cache.asMap().putIfAbsent(key, value);
    });
    await().until(() -> writerThread.getState() == BLOCKED);
    // node state is now accessible while writer is blocked
    node.setAccessTime(now);
}
// writer proceeds after releasing the monitor
```

A white-box race test that parks a thread should advance the ticker while it is parked when the
path under test stamps timestamps; a frozen `FakeTicker` hides any defect that needs time to pass
during a lock wait.

### Observing retired node state

Hold `evictionLock` to prevent maintenance, run a removal on another thread,
observe the intermediate retired state:

```java
cache.evictionLock.lock();
try {
    CompletableFuture.supplyAsync(() -> cache.remove(key)).join();
    assertThat(node.isRetired()).isTrue();
    cache.cleanUp();
    assertThat(node.isDead()).isTrue();
} finally {
    cache.evictionLock.unlock();
}
```

### Losing a CAS race

A branch taken only when another thread wins between a read and a CAS needs no second thread.
Spy the object and give its CAS helper a one-shot answer that makes the winner's change, then
calls the real method; Mockito's inline mock maker intercepts the helper even when it is `final`:

```java
var buffer = Mockito.spy(new FakeBuffer<Integer>(FAILED));
doAnswer(invocation -> {
    buffer.tableBusy = 1;  // another producer takes the lock first
    return invocation.callRealMethod();
}).doCallRealMethod().when(buffer).casTableBusy();
```

The answer can instead fill the slot or swap the table that the code rechecks under the lock, as
the `StripedBufferTest` lock tests do. Where the CAS's own effect does not matter, stubbing its
result is enough (`BoundedLocalCacheTest.refreshIfNeeded_skip_casWriteTime`).

#### Inline mocks slow the whole JVM

The inline mock maker retransforms a mocked or spied class and its superclasses, and the change
lasts for the rest of the JVM: every later call to their methods, on any instance and from any
test in that shard, first looks up whether the receiver is a mock. Spying a test double such as
`FakeBuffer` costs nothing elsewhere, but mocking `BoundedLocalCache` (as `TimerWheelTest` does)
or spying a node instruments the cache's hot path. In the CI shard that ran
`MultiThreadedTest.concurrent_expiryWrite` on JDK 27, that lookup took 57% of the JVM's CPU
samples, and its unbounded cells took 37-78 s there against at most 5.4 s alone, past its
timeout on a slow runner. A test that saturates the CPUs to look for races therefore runs in
its own JVM: tag the class `isolated` (see [Sharding](#sharding)).

### Thread state polling for race coordination

Use Awaitility instead of latches. When the test holds the lock that the other thread must reach,
wait until that thread is blocked by it: `Threads.isBlockedBy` compares the lock owner that
`ThreadMXBean` reports with the holding thread.

```java
var owner = Thread.currentThread();
await().until(() -> isBlockedBy(writer.get(), owner));
```

A `Thread.getState()` check says only that the thread waits, not where. In a fresh test JVM a thread
also blocks on the class loading lock while parallel cells load the same class, and an evictor that
stalls on any other lock passes a `BLOCKED`/`WAITING` check, failing
`evict_resurrect_expireAfterWrite` as CI did. A thread still in its own Awaitility wait is
`TIMED_WAITING` and does not pass it. Use a state check only when the outcome does not depend on
where the thread waits.

When the precondition is a lock that the other thread must hold rather than one it must wait for,
wait until it holds it: `CacheManagerTest`'s deadlock tests read the manager's monitor and check
`ThreadMXBean`'s locked monitors for the destroying or closing thread, which may then wait on the
entry or park behind the cache's eviction lock. Waiting for it to be `BLOCKED` timed out twice on
CI, each hidden by the retry.

### State reset after intentional corruption

When tests corrupt internal state (retiring nodes, clearing references),
always reset to prevent `CacheValidationInterceptor` failures:

```java
// after intentionally corrupting state
requireNonNull(context.build(key -> key));
```

### Accessing internals

Cast to `BoundedLocalCache` for white-box testing:

```java
var localCache = asBoundedLocalCache(cache);  // private helper
```

The frequency sketch can read a key high when other keys share all four of its counters. Ten
random keys in the 256-long minimum table do so in about one cell in 150,000, which fails a CI run
now and then. For a batch of keys, assert the sketch's `size` (one per increment) rather than each
key's frequency, as `BoundedLocalCacheTest.asyncBulkCompletion_doesNotRecordAccess` does. A key's
change across an operation that increments only that key is exact.

## Issue Regression Test Patterns

Tests in `issues/` use different interleaving techniques:

- **Issue568Test** (value visibility): 10 threads x 1000 iterations with random
  50% put/get probability. Detects stale null reads via brute-force contention.
- **Issue412Test** (incorrect cause): Zipfian key distribution + nanos-level TTL
  to maximize expiration-vs-invalidation race window.
- **Issue859Test** (liveness): 100K iterations with real `Scheduler` (wall-clock,
  not FakeTicker) to test that maintenance scheduling is not lost.
- **Solr10141Test** (eviction+update race): 64 threads x 156K reads each with
  `AtomicBoolean` per-value liveness flag to detect double-removal.

## Choosing the Dynamic Tool for an Escalated Finding

Static analysis escalates interleavings it cannot adjudicate. Pick the tool by
what the hypothesis needs, then port the skeleton into the source tree and run
it — an unported skeleton is a TODO, not a resolution.

| Hypothesis | Tool | Why |
|---|---|---|
| Interleaving of operations at synchronization points | Fray (`caffeine/src/frayTest/`) | Systematic scheduler exploration; cannot see plain-field data races (sync-point granularity) |
| Plain/opaque-field data race, SC-reachable | LinCheck model checking (`caffeine/src/lincheckTest/`) | Field-access granularity catches races Fray cannot |
| Weak-memory publication/reordering (store-buffer etc.) | jcstress (`caffeine/src/jcstress/`) | The only tool that exercises the hardware memory model |
| Fence or access-mode ordering between a writer's and a reader's steps | LinCheck with `MemoryModel.RelaxedJava`, driving the protocol's own methods | Explores Java memory model executions on any hardware; through whole cache operations the search misses within budget and runs 4-9x slower |

jcstress caveat: model the real structure, not an isolated primitive — isolated
shapes over-state reachability (a single-slot repro can be unreachable once the
real ring buffer's wrap gap is modeled). A reproduced result on a simplified
shape justifies a fix only if the real structure also reproduces or the fix is
free. For suspected JIT-dependent interleavings a single run is not evidence of
absence — vary seeds across many short launches instead of one long run.

LinCheck relaxed-model caveat: it models `loadLoadFence` and `storeStoreFence` as acquire and
release fences, so a fence is never treated as absent, but a bug that needs the weaker real fence
can pass. Its event-structure engine crashes on the generated factory lookup, so build a cache of
the same shape before `runConcurrentTest`, as
`ExpirationLincheckTest.relaxedMemory_expiringRewrite_neverReturnsExpiredValue` does.

These tools answer an escalated interleaving. A path that sequential tests pin and that no report
left ambiguous does not get a Fray, LinCheck or jcstress test for coverage.

Two instruments hold a transient state deterministically in a standalone witness. An executor
that queues tasks without running them (`deferred::add`, drained afterwards) keeps expired or
collected entries unreaped while view paths are compared; `CacheExecutor.DISCARDING` is the
in-suite form. A dependent registered with `whenComplete` after the cache inserts a future runs
before the cache's completion handler, so it observes a failed future that is still mapped. Both
are instruments: price a finding they expose on the default executor.

## Fray Concurrency Tests

Location: `caffeine/src/frayTest/`

```java
@ExtendWith(FrayTestExtension.class)
final class EvictionFrayTest {
  @FrayTest(iterations = 10_000, resetClassLoaderPerIteration = false)
  void concurrentPutAndEvict() throws InterruptedException {
    Cache<Integer, Integer> cache = Caffeine.newBuilder()
        .maximumSize(1).executor(Runnable::run).build();
    var t1 = new Thread(() -> cache.put(1, 1));
    var t2 = new Thread(() -> cache.put(2, 2));
    t1.start(); t2.start();
    t1.join(); t2.join();
    cache.cleanUp();
    assertThat(cache).isValid(); // CacheSubject / AsyncCacheSubject deep oracle
  }
}
```

- 10,000 iterations with systematic interleaving exploration
- Each test may run for 10 minutes (the `frayTest` task's JUnit timeout). A hung test fails with
  a dump of every thread, which the task logs even on CI, where test output is otherwise dropped.
  The stuck frames are on Fray's iteration thread (`Thread-N`), not on the failure's stack. A test
  JVM that hangs after its tests finish is not caught.
- Direct thread creation (no parameterization framework)
- `executor(Runnable::run)` for inline execution
- The `frayTest` source set has no `CacheValidationInterceptor`, so each test must
  call `assertThat(cache).isValid()` itself (the suite depends on `testFixtures`;
  use `AsyncCacheSubject.assertThat` for async caches). This is the deep oracle —
  it drains to quiescence and checks deque↔data consistency, the telescoping weight
  sum, and node lifecycle.
- Do NOT use `estimatedSize() == asMap().size()` as the consistency oracle: both
  read the same `ConcurrentHashMap` (`data.mappingCount()` vs `data.size()`), so the
  assertion is a tautology that cannot detect a node stranded or duplicated in a
  deque. Keep specific assertions (exact counts, weight bounds, values) alongside
  `isValid()`.

## Test Utilities

- **`TrackingExecutor`** — wraps executor with `pause()`/`resume()` gate
  and `submitted()`/`completed()`/`failed()` counters
- **`Threads`** — `executor` and `scheduledExecutor` are the shared daemon pools.
  `runConcurrently(nThreads, task)` starts the task on every thread at once and rethrows the
  first failure after all of them finish. Run a background task as
  `CompletableFuture.runAsync(task, executor)` and assert its future: an assertion in a task
  that nothing joins cannot fail the test. `runTest` fails a cell whose threads run past 60 s,
  a bound for a hang rather than for speed: alone in its JVM, `MultiThreadedTest`'s slowest cell
  takes 5 s on CI's JDK 11 and 8 s on JDK 27. A timed-out cell's threads keep running into the
  next cell
- **`FakeTicker`** (Guava) — `advance(Duration)` for time control
- **Validation annotations**: `@CheckNoEvictions`, `@CheckMaxLogLevel(WARN)`,
  `@CheckNoStats`
- **`LoggingEvents.logEvents()`** reads slf4j-test's events for the calling thread only, so a
  log written on an executor or helper thread matches nothing. Run the logging operation on the
  test thread (`AsyncCacheTest.put_sameInstance_completesDuringWrite_weigherFails` moves the
  load to a helper for this reason), or read `TestLoggerFactory.getAllLoggingEvents()`

## Coverage (JaCoCo)

The aggregate `jacocoFullReport` merges every `**/*<module>*/**/jacoco/*.exec` across
`:caffeine`, `:guava`, `:jcache` (main source sets only — not simulator/examples). Target is
100% line and branch. A branch that only a race reaches gets a sequential test that loses the
race on purpose (*Losing a CAS race*), since one CI run must cover it every time.
`StripedBuffer.expandOrRetry`'s spin-lock retry was the last accepted gap: under stress, the
branches it missed changed from run to run. Lincheck model checks of two threads reached them all
in about a minute at 1,200 invocations but missed one at 400, and the two rechecks that
production cannot fail needed a thread that nulled or emptied the table.

To re-measure a specific class without the full CI matrix, run the covering test class(es) then
that module's report, e.g. `:jcache:test --tests 'CacheLoaderTest' :jcache:jacocoTestReport`,
and read `<module>/build/reports/jacoco/test/jacocoTestReport.xml` (per-line `mi`/`ci`/`mb`/`cb`
counters). The merged CI HTML can show *internally inconsistent* line vs. branch markers when
shards drift — trust a fresh local run over a stale merged report.

### `throw alwaysThrows()` is uncoverable — a helper that never returns

A call site like `throw processorFailure(e)`, where the helper *always* throws (every path ends
in `throw`), reads as **fully uncovered** even when a test drives it. JaCoCo infers a line's
coverage from a probe placed *after* it; the `invokestatic` unwinds before that probe fires, so
the call site's instructions never count — and paradoxically the always-throwing helper itself
shows covered while its only callers show `mi>0, ci=0`. That impossible combination (a covered
callee with uncovered call sites) is the tell.

Fix by making the helper **return** the exception for the caller to throw (rethrowing only the
one case it must, e.g. `Error`), so `throw helper(e)` becomes a direct throw JaCoCo can probe:

```java
private static RuntimeException processorFailure(Throwable e) {
  if (e instanceof Error) {
    throw (Error) e;                        // must rethrow: can't return an Error as RuntimeException
  } else if (e instanceof EntryProcessorException) {
    return (EntryProcessorException) e;     // return, don't throw
  }
  return new EntryProcessorException(e);
}
```

Watch for this whenever an audit fix replaces direct `throw`s with a throw-helper — the behavior
is identical but the coverage silently drops. (A separate way audit fixes shed coverage: an added
upstream short-circuit makes a downstream guard dead — e.g. `remap` skipping a vanished key before
the `replaceAll` lambda runs left that lambda's `oldValue == null` branch unreachable. There the
fix is to delete the now-dead branch, not to test it.)

## Window Climber Test Policy

- Climber behavioral pins — `WindowClimberGateTest`: a three-cell deterministic subset of the
  `/climber-gate` battery (whisper escape, position-jam control, moat valley crossing) run as
  plain JUnit in the standard suite (~5s, seeded synthetic streams, generous bars). Each cell's
  bar is calibrated against a measured *broken* value, not against drift: the moat cell reads 60.5
  healthy and 46.2 with the audit layer ablated, and is barred at 53. A cell whose
  healthy-to-broken separation is under ~5pp belongs in the manual battery instead, where it is
  adjudicated on an N=8 mean (`whisper_mod_a12` is the worked example: 2pp of separation and
  already below LRU, so any CI bar there is loose or flaky). The demoflood cell left on that rule:
  its live-baseline verdict read 70.3 against 70.9 healthy (2026-12), so probe adjudication is
  pinned by `WindowClimberTest`'s `probeEnding_*` tests and by demoflood in the manual battery. It
  exists so audit-clock liveness and trap-escape regressions fail CI; the full battery, its
  sentinels, and the real corpus remain `/climber-gate` (manual). Kept separate
  from `WindowClimberTest` on purpose: pitest's `targetTests` allowlist names that class, so
  folding the workload cells in would run them against every WindowClimber mutant (tens of
  minutes) and distort the calibrated ~88% kill baseline (396/451 over the nested-class scope,
  re-baselined 2026-08-07). The survivor population is five documented equivalence classes
  (min/max/abs boundary mutants; unreachable float-threshold edges; veto band comparisons
  shadowed by the on-band resync; ±1 divide-vs-multiply; removed layer `reset()`s that are
  no-ops on an already-reset machine) plus three honest soft spots queued for a pinning pass:
  mid-flight state across `resized`, the starvation confirm's release, and the reactive
  tier's period read. `WindowClimberFuzzer` scenarios: random samples, teleporting positions,
  fuzzed region geometry, partial adjustment application, cross-tier resizes
- Behavioral regret (does the climber close the gap on a workload) is not the unit suite's job:
  `/climber-gate` holds the known traps and `/audit-regret` searches for new ones, both in the
  simulator against `product.Caffeine`
- `WindowClimber` state or schedule changes must ALSO run
  `./gradlew :caffeine:fuzzTest --tests 'WindowClimberFuzzer'` — its oracle (mirrored by
  `LocalCacheSubject.checkHillClimber`) pins the state-machine invariants and CI runs it; a
  stale bound there shipped as a red CI job in 2026-07 because class-scoped `test` runs never
  touch the `fuzzTest` source set
- **New climber state must arrive with its invariants, or the fuzz run is theatre.** The oracle
  lives in `ClimberInvariants` (shared by the fuzzer and `LocalCacheSubject`), and it only pins
  the fields someone wrote a line for. The retest shipped 2026-08-19 with two new fields and no
  invariants; the fuzzer then passed 808,898 runs against a reachable defect (issue #2002) purely
  because nothing was looking at them. Add the well-formedness pins to `ClimberInvariants` and any
  cross-sample ones to the fuzzer, which is the only oracle that sees two consecutive states.
- **The guard rail's recovery path is close to unreachable by fuzzing, and that is by design.**
  Reaching it needs the smoothed rate to cross from a full veto margin *below* the anchor's claim
  to a full margin *above* it inside one sample. The margin is `max(1pp, 3·MAD)` priced from the
  rate's own scatter, so any input distribution lively enough to produce the four-sample shortfall
  that arms the veto also inflates the margin past what an α=0.2 EMA can cross in a step; the two
  conditions are anti-correlated by the machine's own noise pricing. Measured 2026-08-20 over four
  generator variants and ~2.4M executions against a tree with the #2002 defect present, all clean.
  Pin that layer's lifetimes with deterministic tests that seed `rates.smoothed`, and do not
  re-tune the fuzzer's rate generator hoping to reach it

## Fuzz Testing (Jazzer)

- Jazzer cannot run 2+ fuzz tests in the same JVM process
  ([jazzer#599](https://github.com/CodeIntelligenceTesting/jazzer/issues/599))
- `forkEvery = 1` is set in `build.gradle.kts` so each test class gets its own fork
- A file with several `@FuzzTest`s gives each its own `static final` nested holder class, as
  `PacerFuzzer` and `CaffeineSpecFuzzer` do:
  ```java
  final class MyFuzzer {
    static final class FuzzA {
      @FuzzTest(maxDuration = "2m")
      void fuzz(FuzzedDataProvider data) { ... }
    }
    static final class FuzzB {
      @FuzzTest(maxDuration = "2m")
      void fuzz(FuzzedDataProvider data) { ... }
    }
  }
  ```
- **Take a fuzzer's `--tests` pattern from `.github/workflows/build.yml`, don't guess it.** Each
  fuzzer is listed there with the form it needs: `PacerFuzzer*` and `CaffeineSpecFuzzer*` carry a
  trailing wildcard because their `@FuzzTest`s sit in nested holder classes, while
  `TimerWheelFuzzer` and the rest match bare. The bare name of a holder fuzzer matches no test and
  fails with "No tests found for given includes"
- Fuzz tests require `JAZZER_FUZZ=1` environment variable (set by the Gradle task)
- Each `@FuzzTest` runs for two minutes when a push changes what it fuzzes; otherwise the build
  cache skips the job. In one five-minute run on JDK 11 CI runners, every fuzzer's edge coverage
  stopped growing within 92 seconds, and two minutes reached 93-99% of the features five found,
  but an hour from an empty corpus found `CacheFuzzer`'s last edge at 15 minutes and
  `WindowClimberFuzzer`'s at 44. `-PfuzzDuration=1h` overrides the annotation (Jazzer prefers
  `JAZZER_MAX_DURATION`) and is a task input, so a longer run is not served from the cache
- The weekly `fuzz.yml` workflow gives every fuzzer an hour on the minimum JDK. It finds the
  fuzzers itself (each file that declares a `@FuzzTest`, run as `--tests <File>*`), resumes from
  the `<File>-corpus` artifact of that fuzzer's last run on the branch, uploads the grown corpus
  for 30 days, and uploads a failing run's `crash-*` inputs as `<File>-findings`. The corpus is
  not kept in the Actions cache because the repository's 10 GB of Gradle caches keep it full, and
  its least recently used entry was hours old. The per-push runs are a regression check and this
  one supplies the depth: the stateful fuzzers (cache, reentrancy, window climber, deque) still
  found new features at five minutes, and OSS-Fuzz runs only its own copy of a
  `CaffeineSpec.parse` fuzzer
- `CacheFuzzer` also fails the cache's callbacks at calls its input schedules, a first call and
  an optional period, in the way SQLite fails each allocation in turn. Its oracle follows the
  exception rules in `design-decisions.md`: a failure of the weigher, the expiry or a mapping
  function may reach the caller, one of a listener, the executor or the scheduler must not, and
  after any operation in which a callback failed the cache must pass `isValid()`, with injection
  disarmed because that check calls the weigher. The ticker, key equality and JVM errors are not
  failed, since the cache does not contain them. Ablations each failed within a minute: a
  rethrowing eviction listener and a weight set before `remap`'s expiry call both left an invalid
  cache (the latter in 43 seconds from an empty corpus), and a rethrowing scheduler guard reached
  the caller of `merge`. The `@CacheSpec` matrix's failing callbacks fail on every call, which
  tests only a first call failing; the fuzzer also fails a later call after earlier ones
  succeeded, where half-updated state shows
- `CacheFuzzer` also drives the bulk methods (`getAll` with a mapping function, `putAll`,
  `invalidateAll(keys)`), the map view's conditional writes, `removeIf`, `replaceAll` and iterator
  removal, and the policy: resizing, per-entry and fixed expiration, writes with their own
  duration, and the order snapshots. Removed keys must be absent and `removeIf` must leave no
  match; ablations of `removeIf` and of `invalidateAll(keys)` each failed within seconds
- `ReentrancyFuzzer` expires after access, after write, both, or variably, so the timer wheel's
  scan runs under re-entry too, bounds by size or weight, and lets time pass inside the listener
  so a nested cycle can see a later clock. Half its inputs build an asynchronous cache holding
  futures in flight, which never expire; the expiration scans reposition only such an entry, one
  completed but not yet finalized, or a live head with an expired entry behind it, so a
  synchronous cache alone no longer reaches their resume after a callback. A completion may run
  the listener's operations in a stage ahead of the cache's handler, so they meet the completed
  entry before `complete` finalizes it
- `LoadingCacheFuzzer` covers the loading caches, synchronous and asynchronous, bounded or not and
  with or without `refreshAfterWrite`, the surface with most of the project's historical bugs (an
  input with neither a bound nor automatic refresh builds `UnboundedLocalCache`), loading key by key
  or in bulk (`getAll` and `refreshAll`, with a loader that overrides `loadAll` and `asyncLoadAll`
  or one that does not, since the cache picks the bulk path by override). Its executor only queues
  tasks, and the input chooses which queued task runs next and how each future the loader hands
  out completes (value, null, failure, cancellation, or never; a bulk result is a subset of the
  requested keys, maybe with one not requested), so a single thread replays orders of completion
  that real threads rarely produce. It also writes through the map views, the synchronous one
  while refreshes are in flight and the async one's futures directly. In addition to `CacheFuzzer`'s
  checks, it verifies that a reload changes only the mapping it began from, installing its value
  or removing the mapping for null. A failed reload leaves the mapping unless it was evicted.
  Completing a superseded future leaves its successor in place. A bulk result holds only requested
  keys and no nulls. After the clock passes every deadline, maintenance leaves only loads in flight.
  Once all loads settle, every future returned by `getAll` or `refreshAll` must be done, including
  failures and cancellations. The strict `isValid()` catches unfinished proxies still in the cache.
  Counting unfinished calls catches callers waiting on proxies removed by `invalidateAll`.
  Mappings are read raw, since a reload can install a value that has already expired. Ablations
  each failed within seconds: a commit guard
  reduced to `node.isAlive()` (a reload's null removed a newer value), a failed reload that
  removes its entry, the #373 mechanism (a refresh holding the write time ten years ahead until it
  completes; 23 seconds from an empty corpus), a bulk load that returns unrequested keys to the
  caller, `fillProxies` skipping a key the bulk load left out, a failed load's cleanup that removes
  whatever is mapped instead of only its own future, and an explicit refresh's commit guard
  (`RefreshOperation.commit`, which both cache types use) made unconditional
- A fuzz target runs every input in one JVM, so whatever an input leaves reachable accumulates
  for the whole run. Mockito's inline mock maker maps each mock weakly to a handler that holds
  its stubbing and the invocations it recorded, each with its stack location, so a mock whose
  answer captures the mock is never released. `TimerWheelFuzzer`'s eviction answer passes the
  mock back into the wheel, so it calls `Mockito.framework().clearInlineMocks()` at the start of
  each input. Without that, a five-minute JDK 26 run retained about 24 KB per input and ended
  with its 4 GB heap full, and the faster JDK 27 job ran out of memory. Read the heap after GC
  (`-Pjfr`, `jdk.GCHeapSummary`) before suspecting the cache of a fuzz job's memory growth
- `fuzzTest` disables log capture with `slf4jtest.capture.level=OFF`. The test fixtures bring in
  `slf4j-test`, and `CacheValidationInterceptor` clears its events only after Jazzer's fuzz loop
  returns. Adding `slf4j-nop` leaves two providers on the classpath and makes capture depend on
  which one SLF4J discovers first
- On JDK 27, Jazzer 0.30.0 instruments nothing: the pulse lines carry no `cov:`, the corpus stays
  at `1/1b`, and it warns "Is the code instrumented for coverage?". The latest-JDK fuzz jobs are
  then random mutation of inputs up to 4 KB, at two to five times the guided rate
- `-Pjfr` passes event settings in the `event#setting` form that JDK 17 introduced, so a JDK 11
  test JVM fails to start with it. Run the recording on a later JDK (`-PjavaVersion=26`)
- The current `fuzzTest` JaCoCo compatibility guard checks the configured Java toolchain
  language version, not a separately selected test launcher. With `-PjavaVersion=11
  -PjavaTestVersion=25`, it leaves JaCoCo enabled despite running Jazzer on JDK 25. The frozen
  retention study used a separate `-PjavaVersion=25 -PjavaTestVersion=25` fuzz build to follow
  that guard, preserving its Java 11 compile/unit evidence before the rebuild.
  Record each build's source identity and class-file version; a Java 25 fuzz pass is not
  Java 11 bytecode evidence.

## PIT Mutation Testing

- `./gradlew :caffeine:pitest` runs mutation testing on self-contained data structures:
  TimerWheel, FrequencySketch, Pacer, BoundedBuffer, StripedBuffer, MpscGrowableArrayQueue,
  AbstractLinkedDeque, Interner, Async, Scheduler, Caffeine (builder), CaffeineSpec (parser),
  WindowClimber
- PIT matches binary class names. Include nested classes and any sibling classes that
  implement the behavior under test. For example, `Async$*` selects the nested adapters
  without pulling in `AsyncCache`, and `BaseMpscLinkedArrayQueue` implements the write
  queue's `offer` and `relaxedPoll`. Check the class names in the mutation report when
  changing the targets.
- Keep `targetTests` limited to the focused unit tests. Collecting coverage for the full
  `@CacheSpec` matrix exhausted PIT's heap, so `BoundedLocalCache` and `UnboundedLocalCache`
  remain outside the PIT run. A `NO_COVERAGE` result applies only to the selected tests.
- `./gradlew :guava:pitest` runs it on the whole adapter package, which is at 120/120 killed
  (100% test strength) — a confirmation that the translation logic is asserted rather than
  merely executed, so re-running it can only show a regression
- **`testSourceSets` must name every suite that covers the target.** PIT runs the `test` task
  only, so a forked or spec suite registered as its own `JvmTestSuite` is invisible to it and
  everything that suite covers reports as `NO_COVERAGE` — a report full of phantoms rather than
  gaps. Scoped to `test` alone the guava adapter scored 85% with 17 "uncovered" cache methods;
  adding `compatibilityTest` gave 100%. The `pitest` block must also sit **after**
  `testing.suites` in the build file, or the source set does not exist yet
- **jcache is deliberately not wired up.** Its TCK sets `testClassesDirs` to a jar unzipped into
  `build/tck` rather than to a source set's output, so `testSourceSets` has nothing to point at
  and the TCK's ~493 tests cannot run under PIT: a run without them scores a misleading 77% (no
  kill is attributed to `org.jsr107.tck.*`), and roughly a quarter of the survivors are the
  statistics and JMX calls that are best-effort by policy. It also needs `skipFailingTests`,
  since a few tests reach unknown-enum branches through Mockito's static mocking, which fights
  PIT's agent. If jcache signal is ever wanted, scope `targetClasses` to the classes the unit
  suite owns outright (`CaffeineConfiguration`, `Expirable`, `EntryProcessorEntry`,
  `TypesafeConfigurator`), where the absent TCK does not distort the result
- Runtime: ~30-60 minutes. Use for ad-hoc runs, not CI
- For concurrency, change one ordering guarantee in a private tree and check that a focused
  Fray, Lincheck or JCStress test fails. For example, weakening either generated value
  accessor to opaque breaks `PublicationLincheckTest.compute_publishesPriorWrite`.
