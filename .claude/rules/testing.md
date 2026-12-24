# Testing Conventions

- Run a single test method with `--tests 'Class.method'` — fine even if it sweeps the full `@CacheSpec` matrix. Don't run a whole `@CacheSpec` class or the full suite locally; avoid them, or narrow with `-P` flags when you must (CI runs the full matrix, sharded across 40 workers)
- Tests use JUnit Jupiter with Truth assertions and Awaitility for async
- Test classes are parameterized via `@CacheSpec` + `CacheProvider` — use `-P` flags to filter
- New tests should follow the `@CacheSpec` parameterization pattern, not create caches manually
- Use `CacheContext` for test utilities: `context.ticker()`, `context.absentKey()`, etc.
- GC-dependent tests are inherently flaky — use `GcFinalization` and `Awaits.awaitFullGc()`
- A value the test itself creates (a loader returning `key.negate()`, a compute remapping) must
  be wrapped in `CacheContext.intern(...)` under `@CheckNoEvictions`, or the weak/soft cells
  can collect it between the test body and the teardown check and report it as a `COLLECTED`
  eviction. Values from `context.absentValue()` and `context.original()` are already pinned
- Notification assertions: cast to `ConsumingRemovalListener`, check `listener.removed()`
- Fray tests use direct thread creation with `@FrayTest(iterations = 10_000, resetClassLoaderPerIteration = false)`, no parameterization
- Tests: `caffeine/src/test/java/`, fixtures: `testFixtures/`
- `examples/` are sketches rather than production code the project owns, but not bad code: their
  tests cover the behavior each one shows, including a failure it documents handling (a failing
  write or load). Lifecycle, extreme-input, and concurrency hardening is left to the user.
- **Pin a user-visible contract at the API level, in the test class that owns it.** A
  `Policy`/`Cache`/`asMap` behaviour belongs in `ExpireAfterVarTest`, `CacheTest`, `EvictionTest`
  and so on, written as the user would hit it. A white-box pin in the data structure's own test
  (`TimerWheelTest`, `BoundedBufferTest`) asserts the mechanism but shows nobody what the change
  buys, and it is the wrong artifact to hand to a reviewer. Add the internal pin only for a case
  the API cannot reach, and say which case that is.
- During an audit, keep the reproducer and proposed fix as [patches under `.local/`](../docs/audit-output.md#proposed-changes).
  Once the maintainer selects the repair in triage, put the reproducer in the repository before
  presenting the fix. Include the test method and exact command so the maintainer can debug it.
- **Match the conventions of the file you are editing.** Reuse its `@MethodSource` shape, its
  fixtures, and its naming rather than importing a different style (a static direction table, a
  `named(...)` `Consumer` source) that the file does not already use. A reviewer who has to
  reverse-engineer a test, or ablate production code to find out what it pins, has been handed
  work rather than evidence.
- For full test infrastructure details, see `.claude/docs/testing.md`

## A test must be able to fail

Before adding or changing a test, break the production behavior it claims (an ablation of
`src/main`), see the test fail, and restore. A test that passes either way is blind, and a `.claude`
doc that cites a blind test as a pin lets an audit close the regression it names. The ways tests
here have gone blind:

- **The setup never reaches the state.** The ticker is not advanced past the deadline, or between
  the inserts an ordering assertion depends on; the population is empty where a loop holds the only
  assertion (assert the size first); setup already expired or evicted the entry; the future is
  complete where the test means in-flight.
- **Something else does the work.** A `cleanUp()`, or a read that nudges maintenance (such as
  `doesNotContainKey` on an expired entry), runs before the assertion on a maintenance effect.
  Assert notifications and sizes before reading.
- **The oracle cannot tell.** `estimatedSize()` against `asMap().size()` reads one map; an
  assertion on the test's own fixture or a copy; an expected value computed by the code under test;
  `isAtLeast` where the count is exact; a size where the values matter.
- **The assertion is guarded away.** It sits behind `if (context.isCaffeine())`, `isAsync()` or
  the like, and the spec makes the guard false in the cells that matter.
- **The failure happens elsewhere.** Async work is not awaited before a negative assertion; an
  exception on an executor, harness thread or dependent stage never reaches the test; a log is
  written on another thread, and `TestLoggerFactory` keeps events per thread.
- **`assertThrows` wraps several calls**, so an earlier one can throw the expected type.
- **The spec fixes a dimension the code branches on**, so the other branch never runs. The
  `refresh_discard_*` tests fixed `Listener.CONSUMING`, and a listener-less unbounded write that
  skipped the refresh discard passed them all. Include each value the change branches on.
- **It hangs instead of failing.** Bound every wait (`await` with a timeout, `orTimeout` before a
  `join`). `@Timeout` in its default `SAME_THREAD` mode cannot end a blocked `join()`.

`/audit-test-efficacy` applies this check across the suite.

## Test Discovery Guide

When a change touches an area, these are the test classes to run first. This is a
living guide at the class level — update it when reorganizations happen, don't treat
it as a static contract.

**Pick the set from the surface you changed, not the contract you were reasoning about.**
They are often different classes. A repair aimed at an `Expiry` defect still changes what
`AsyncCache.put`'s completion does, so it owes `AsyncCacheTest` as much as `ExpireAfterVarTest`;
choosing only the latter shipped a commit whose sole failure was 240 cells of the class that names
the changed surface. Ask which public method's behaviour moved, then read this guide for that
method.

### Public API surfaces
- `Cache` — `CacheTest`
- `LoadingCache` — `LoadingCacheTest`
- `AsyncCache` — `AsyncCacheTest`
- `AsyncLoadingCache` — `AsyncLoadingCacheTest`
- `asMap()` view — `AsMapTest`, `AsyncAsMapTest`
- Builder / spec — `CaffeineTest`, `CaffeineSpecTest`

### Feature areas
- Eviction (size/weight, admission, hill climber) — `EvictionTest`, plus `BoundedLocalCacheTest` for white-box paths
- Expiration — `ExpirationTest` for cross-cutting, plus `ExpireAfterAccessTest` / `ExpireAfterWriteTest` / `ExpireAfterVarTest` for the specific policy
- Refresh — `RefreshAfterWriteTest`
- Weak/soft references — `ReferenceTest`, in `:caffeine:isolatedTest`
- Stats — tests under `stats/`
- Scheduler — `SchedulerTest`
- Async helpers — `AsyncTest`

### Internal / white-box
- `BoundedLocalCache` internals — `BoundedLocalCacheTest`
- `UnboundedLocalCache` internals — `UnboundedLocalCacheTest`
- Data structures — `FrequencySketchTest`, `TimerWheelTest`, `BoundedBufferTest`,
  `DiscardingBufferTest`, `StripedBufferTest`, `MpscGrowableArrayQueueTest`, `LinkedDequeTest`,
  `PacerTest`, `InternerTest`, `WindowClimberTest`
- Climber behavioral pins — `WindowClimberGateTest` (a deterministic three-cell subset of the
  `/climber-gate` battery, run in the standard suite) and `WindowClimberFuzzer`. Bars, the
  pitest separation, and the fuzzer's oracle contract are in `.claude/docs/testing.md`
  §*Window Climber Test Policy*. Read it before touching any of them.
- `WindowClimber` state or schedule changes must ALSO run the `WindowClimberFuzzer` fuzz
  target (`:caffeine:fuzzTest`); a class-scoped run never touches the `fuzzTest` source set.
  New climber state must arrive with its invariants in `ClimberInvariants`, or the fuzz run
  proves nothing.
- Changes to maintenance that a removal listener can re-enter (the expiration and eviction
  scans, the timer wheel, the buffer drains) must ALSO run `:caffeine:fuzzTest --tests
  ReentrancyFuzzer`. Its listener re-enters the cache inline, and an input fails when it hangs,
  throws, corrupts the policy, or leaves an entry that never expires; the unit pins cover only
  the cases found so far. A change to `TimerWheel.advance` also owes `TimerWheelFuzzer`, the only
  test that fails without its `advancing` check.
- Behavioral regret (does the climber close the gap on a workload) is not the unit suite's job:
  `/climber-gate` holds the known traps and `/audit-regret` searches for new ones, both in the
  simulator against `product.Caffeine`

### Regressions and stress
- Issue-specific regression tests live under `issues/` (e.g., `Issue568Test`) — search
  there when touching code named in a historical GitHub issue
- Cross-feature stress — `MultiThreadedTest`, in `:caffeine:isolatedTest`. Classes tagged
  `isolated` run there, a fresh JVM each, and `:caffeine:test` skips them, so name that task
  when running one (`./gradlew :caffeine:isolatedTest --tests 'MultiThreadedTest.method'`)
- Concurrency interleavings — specialized suites (`frayTest`, `lincheckTest`, `jcstress`)

### Narrowing a class or suite run
A single method runs as-is (`--tests 'Class.method'`) — sweeping its matrix is fine.
It's whole classes and the full suite that must be avoided, or narrowed with `-P`
flags (e.g., `-Pcompute=sync -Pkeys=strong -Pvalues=strong -Pstats=disabled`) when
you can't. Over-pinning can empty a method's matrix (JUnit `initializationError`) —
e.g., `ReferenceTest` needs `values=weak/soft`. A filter also drops every method without
`@CacheSpec` and reports nothing skipped, so a narrowed `BoundedLocalCacheTest` run leaves out
its plain tests; run those by name without a flag.

## Fuzz Testing and PIT

Jazzer's one-`@FuzzTest`-per-JVM constraint, each fuzzer's selector pattern, and PIT's
target and `testSourceSets` scoping are in `.claude/docs/testing.md` §*Fuzz Testing (Jazzer)*
and §*PIT Mutation Testing*. Two traps worth carrying here:

- **Take a fuzzer's selector pattern from `.github/workflows/build.yml`, don't guess it.** The
  bare name of a fuzzer whose `@FuzzTest`s sit in nested holder classes matches no test and fails
  with "No tests found for given includes"; `PacerFuzzer*` needs its wildcard.
- PIT's `testSourceSets` must name every suite that covers the target, or everything that
  suite covers reports as `NO_COVERAGE`, which is a report full of phantoms rather than gaps.

## Full Details

For test infrastructure (CacheSpec internals, Truth subjects, race-testing patterns, Fray,
coverage) see `.claude/docs/testing.md`.
