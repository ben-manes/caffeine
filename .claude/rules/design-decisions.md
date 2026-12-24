---
paths:
  - "caffeine/src/main/java/**"
---

# Design Decisions (Quick Reference)

Check the relevant section before changing behavior or reporting a defect. These are review
invariants; the linked documents retain the rationale, measurements, and rejected alternatives.
For adjudication, also read your module's section of [ruled-out](../docs/ruled-out.md).

## Eviction and maintenance

- Weight 0 pins entries. Transient negative `weightedSize` and `policyWeight` are accepted;
  verify convergence through the telescoping sum. `makeDead` subtracts `getWeight`, and late
  `UpdateTask`s must run even on dead nodes. Keep these together.
- Policy weight uses a signed 62-bit payload returned as a `long`, packed between `policyWeight`
  and `metadata`. Truncation leaves a permanent region-size residue; a sign guard cannot detect
  every wrap.
- Each expiration policy defers its backlog after `EXPIRATION_THRESHOLD` (1000) evictions per
  cycle, the wheel at the end of the bucket in progress. Reference draining polls at most
  `REFERENCE_THRESHOLD` (1000) per queue. Preserve `PROCESSING_TO_REQUIRED` re-arms.
  These caps limit eviction/reference work per lock hold, not a waiter's latency on the
  non-fair lock.
- The wheel's expiration budget counts evictions, not cascades, and is checked only between
  buckets: a cycle flushes the bucket in progress whole before it rewinds. Checking within a
  bucket re-walked the rescheduled survivors once per 1,000 evictions. Rewinding after a cascade
  cap would repeatedly reprocess the moved nodes and can livelock. A flushed bucket makes one
  synchronous `evictionListener` call per eviction under `evictionLock`; that overshoot is
  accepted. The current tick's bucket counts too: its evictions are work the cap amortizes, even
  though a rewind on their account repeats while 1,000 come due there per cycle.
- With a custom executor and no `Scheduler`, an idle cache can remain over maximum by the
  bounded write-buffer debt. A scheduler requests prompt expiration; size-only caches have
  no pacer. Do not add another immediate re-arm or move submission into `PerformCleanupTask`.
- The inline assist's reset to `IDLE` recovers a lost submission, so copies of the maintenance
  task can queue. A copy that finds a thread waiting for `evictionLock` returns, since every
  waiter but `clear()` runs maintenance; `clear()` requests a follow-up instead, and a lock taker
  rejects bad arguments before it queues. A thread that only reads state, test tooling included,
  must not queue on the lock. A copy whose own thread holds the lock (a same-thread executor)
  still runs. Don't keep the status pending across the assist to stop the copies.
- The sketch's shrink retrack and reset's zero clamp are a pair. Keep the table grow-only;
  retained-table reset cost after a large shrink is accepted.
- Both write-buffer consumers (`drainWriteBuffer` and `clear`) use `relaxedPoll` so a stalled
  producer cannot spin the lock holder. The producer re-arms after publishing its task; a
  weak-memory interleaving can defeat that re-arm, leaving the task for the next drain.
- `StripedBuffer` expands on `FAILED` contention, not `FULL` backlog. A full home stripe
  returns `FULL` to request a drain; it does not search other stripes. A thread's starting
  stripe is fixed because the JDK's mutable thread probe is inaccessible.
- A fastpath cache starts with the disabled read buffer, and `recordReads()` swaps in a real
  one at every sketch-initialization site (`AddTask`, `UpdateTask`, `setMaximumSize` and the
  presized generated constructor). Keep the sketch check off the hit path because it loads the
  cache line that `size` dirties. A test that initializes the sketch directly must call
  `recordReads()` too. Keep `readBuffer` volatile because a plain swap is safe only while a new
  buffer's constructor writes nothing, and race detectors flag it.
- A weak or soft cache without a maximum or read expiration uses `Buffer.sampled()`, which stores
  nothing and requests a drain on one in 64 hits at random. Don't drop the trigger: a cache that is
  only read could then keep its collected entries indefinitely. Keep it a constant without a body in
  `DiscardingBuffer`, since C2 inlines `readBuffer.offer` for at most two receiver classes.
- The maximums and weighted sizes are padded from the fields that a hit loads
  (`AddMaximum.supertypes`): 120 bytes before the class that adds them, and 120 more before its
  expiring and refreshing subclasses, whose ticker and durations would otherwise follow them.
  Keep that class to those six longs, with the climber, sketch and deques in the class before the
  first pad, since HotSpot places a subclass's fields in its superclass's alignment gaps. Keep each
  pad a class of its own, since the JVM may reorder a class's own fields of one size (JDK 17 and 21
  sort them with `qsort`). The pads are not dead fields, and a size-only cache's unpadded end is
  deliberate. Do not move the six fields into a separate object, whose neighbours the collector
  chooses. `BoundedLocalCacheTest.evictionFields_ownCacheLines` pins the layout. A missing pad
  fails it on JDK 11 too, but only JDK 15 and later place a subclass's field in an alignment gap,
  so also run it on a recent JDK (`-PjavaTestVersion`).
- The shaded JCTools write queue's index overflow after 2^62 offers is accepted; a subtraction
  check alone does not fix the wrapping producer limit, and rollback can strand the consumer.

Details: [eviction](../docs/design-decisions.md#eviction),
[node state](../docs/design-decisions.md#node-state),
[expiration budgets](../docs/design-decisions.md#expiration),
[buffers](../docs/design-decisions.md#buffers), and [pacer](../docs/design-decisions.md#pacer).

## Expiration and publication

- The 1s tolerance can expire entries early, never late, and is bypassed for durations at or
  below it. Opaque access-time writes avoid read-path contention. Read-extension can briefly
  revive an entry the clock expired; the clock read before its CAS only narrows that, but keeps a
  read from reviving a deadline a write made due, so keep it. Keep the value-identity guard, which
  prevents applying a read duration to a replacement value, except one that keeps the exact
  deadline and lands between the check and the CAS.
- `put` dates a new entry from its call, before an insertion that may wait on another thread's bin
  or node monitor, so the wait shortens the entry's lifetime. Either placement meets the contract.
- A removal's cause is attributed when that removal happens. `clear()`'s single ticker read
  amortizes the call across the entries it removes under the eviction lock, not a point-in-time
  snapshot; its straggler fallback uses the public per-key `remove`, so cause counts are neither
  comparable across the bulk calls nor stable within one `clear()`.
- Readers load timestamps before values; writers store values before timestamps. Preserve the
  load-load fences in `hasExpired` and before `tryExpireAfterRead`'s value-identity check, and
  generated `setValue`'s store-store fence. Probe async
  readiness using a value loaded after an expired verdict, and only where it is consumed.
  Do not reuse readiness across observations: completion or obtrusion may intervene.
- The async expiry sentinel also means accounting is deferred. Both `expireAfterRead` and
  `tryExpireAfterRead` preserve it, and a read leaves the access time's sentinel to the
  finalization (`setAccessTimeOnRead`). Completion checks readiness before installation and quiet
  replacement checks the sentinel again, so the completion neither skips a creation nor charges
  it again as an update. A write or read that lands on the sentinel after a synchronous-view
  caller has the value is accounted as meeting an in-flight load. Only a writer holding the node
  lock clears the write or variable time's sentinel: a read that starts that lifetime early, to
  shorten the overstay that callers' synchronous stages cause, breaks the wheel position, bulk
  obtrusion and the `VarExpiration.putIfAbsent` duration.
- Weak/soft references' `keyReference` accessors are opaque, not plain or volatile. Preserve
  the fence between publishing a replacement value reference and clearing the old one.
- Outside `evictionLock`, use `maximumAcquire`, `weightedSizeAcquire` and the
  `expiresAfter*NanosAcquire` readers. Plain long reads can tear on 32-bit JVMs; accessor names
  alone do not establish the caller's lock state.
- `scheduleAfterWrite` retries a failed IDLE-state CAS against the observed status. Scheduling
  from the stale read can miss an in-flight drain that already passed the write's task.
- A wheel tick is `2^30` ns (~1.074s). Queries filter expired entries immediately; physical
  removal and notification may wait one tick, and longer when the deadline moved after the node
  was scheduled. A variable-expiry read that shortens a duration reschedules only if the lossy
  read buffer accepted the node, so a dropped offer defers the reaping to the previous deadline's
  bucket sweep and a `Scheduler` does not shorten that. `setExpiresAfter` uses the write buffer
  only for a shortening or an extension beyond the tolerance; a bucket's sweep pushes a smaller
  extension forward. Eager current-bucket sweeps need a cost measurement before replacing
  `delta <= 0`.
- `TimerWheel.expire` detaches onto the field-backed, circular `pending` sentinel and re-reads
  its head each iteration. `advance` defers on the explicit `advancing` flag, even when
  `pending` is empty. Deque scans instead resume from their head and re-check their captured
  tail after callbacks; access-order checks need both membership and queue type. Size eviction
  may continue from a successor read before `evictEntry`, since it never repositions that node.
- The access-order scan moves only a head that holds the async sentinel (in flight, or completed
  but not yet finalized), while the write-order scan also moves a head fresher than the tail when
  the entry behind it has expired, so an aged tail is not walked to. The access-order deques are
  the eviction order, which transfers and the tolerance keep out of access-time order, so don't
  mirror write order there. A lost read reorder defers reaping behind its head, without limit
  under a repeated over-stripe read and no maximum; variable expiration has no such stop.
- `getExpirationDelay` finds the next bucket flush, including cascades, measured from the current
  time rather than the clock that a spent budget rewinds. The current bucket flushes at offset 1;
  retain both the main-scan clamp and `peekAhead`'s current-bucket check.
- `Pacer.schedule` calls `cancel()`, not merely `future.cancel(...)`, before rescheduling.
  Preserve the `future == null && nextFireTime != 0L` recursion guard and the 0L-to-1L bump.
  User schedulers are guarded against throws/null; built-ins satisfy that contract directly.

Details: [expiration](../docs/design-decisions.md#expiration),
[references](../docs/design-decisions.md#references),
[concurrency](../docs/design-decisions.md#concurrency),
[timer wheel](../docs/design-decisions.md#timerwheel), and [pacer](../docs/design-decisions.md#pacer).

## Exceptions and refresh

- `notifyEviction` precedes user code for linearizability. Catch-commit-rethrow makes that
  irrevocable notification real when subsequent user code throws. `remap` dispatch uses
  `ComputeContext.unmodified`, not a second approximation of the no-op predicate.
- Value-bearing callbacks propagate failures; fire-and-forget callbacks are guarded. Do not add
  broad containment for broken tickers, equality, hostile futures, logging backends, or JVM errors.
  `PerformCleanupTask`'s no-op `clear()` and `enqueue()` are a deliberate, zero-cost exception:
  only the garbage collector clears its referent, so an executor cannot disable it that way.
  A maintenance throw defers buffered work; it does not require forcing `REQUIRED`.
- `Caffeine.toUnchecked` restores the current thread's interrupt status when converting
  `InterruptedException`. Functional interfaces can throw checked exceptions from other JVM
  languages. The absent-key and unbounded paths propagate unchanged rather than converting.
  The eviction and removal listener guards restore it before logging; the statistics,
  scheduler, and future-completion guards do not.
- Concurrent standard-future obtrusion reads as not-ready. Keep `Async.getIfReady`'s narrow
  cancellation/completion catch; a later obtrusion need not remove the physical entry.
- Automatic refresh stays lock-free. Commit requires the captured node alive, the same value,
  and matching write time with its soft-lock bit masked. Completion catches conditionally
  release their own token, including failures before `remap` reaches its discard. Only the
  registering call attaches refresh completion cleanup; coalescing onto an existing refresh
  attaches no handler, in the synchronous operation and in the async view's absent-key side-load
  alike.
- Real mutations discard refreshes. Query-style no-ops preserve them in both bounded and
  unbounded caches. Rejected completions set `preserveRefresh = !owned` and preserve timestamps,
  protecting a successor observed at the ownership check without resetting its write clock.
  The late-successor gap between that check and the no-op release is an accepted residual.
  A completion's mutating exit (replace, create, or remove) keeps its by-key release, even though
  a bounded update also discards a successor that loaded the published value: releasing only its
  own token keeps a load the commit superseded, which later refreshes join. Absent creates and
  purges still discard. Read the exit table before editing these paths.
- All refresh registrations use `referenceKey(key)`, never a node-owned weak reference that
  retirement clears. Keep the bounded cache's `containsKey` prescreen: its reservation race
  can defer one automatic load but cannot commit a stale value through the ABA guards. Every
  refresh but the async view's absent-key load calls its loader only after its registration
  is published, so the writes the race misses precede the load, and no loader runs under a
  `refreshes` bin. That load registers after its insert, so a write in between leaves it for
  later refreshes to join until it completes, never installed; like the prescreen's race, it is
  accepted rather than closed with the entry's lock.
- The token and public result are the loader's original future. Reusing one pending future
  across generations or overriding future equality is outside the supported model; wrapping
  per generation changes identity and cancellation semantics. Until its loader returns, a
  refresh's registration is a `PendingRefresh` placeholder: coalescing callers wait for the
  loader's future, a loader refreshing its own key throws, and `Policy.refreshes()` omits
  placeholders.
  A refresh coalesces with a completed registration too and replaces one only for an entry
  pending eviction: a replacement whose loader threw left the completed commit unowned. The
  synchronous view never replaces a placeholder: joining it rejects a self-refreshing loader,
  and a refresh of a dead entry during a load or reload shares that refresh's outcome.
- Async load and automatic-refresh completions are quiet bookkeeping updates. Manual refresh
  stays loud. Keep quiet replacement and remap behavior aligned, including immaterial updates.

Details: [exceptions](../docs/design-decisions.md#exception-handling),
[refresh internals](../docs/design-decisions.md#refresh-internals), and
[quiet completion accounting](../docs/design-decisions.md#eviction).

## API and views

- Async synchronous-view queries are logical; size and key removals are physical. Conditional
  value mutations and computes block on in-flight values. Logical reads may return the found
  future's value after replacement; `get(k, fn)` / `getAll` coalesce rather than recompute,
  including onto the caller's own failure before its removal runs. Do not add a double-collect
  check or an eager failure removal, or route `get` through the map's compute retry loop.
- `EntrySet.removeIf` predicates receive immutable snapshots and removal is conditional.
  Write-through entries belong to iteration, spliteration, and arrays. Preserve this in all
  four views.
- Map equality uses size, iteration over this map, and `count == expectedSize`. The final count
  prevents a surviving subset from passing after maintenance; do not replace it with CHM's
  two-sided iteration. The async future-typed view mirrors it.
- `getAll` is not atomic. Per-key null results omit that key; bulk maps reject explicit null
  values while valid entries may already have committed. An omitted bulk key means no value.
- Builder validation follows Guava, including duration/null-check order. `from(CaffeineSpec)`
  disables strict parsing for programmatic overrides; its disabled-eviction footgun is accepted.

Details: [async synchronous view](../docs/design-decisions.md#async-synchronous-view),
[iteration](../docs/design-decisions.md#iteration), and
[builder and bulk loading](../docs/design-decisions.md#builder-and-bulk-loading).

## Adaptive window

- Hold adaptation below half occupancy; discard filled samples without adapting. Do not latch
  the gate or narrow it to sketch initialization. `adjustment` carries unfinished transfers
  across maintenance cycles; a new sample replaces it. Transient negative policy weights can
  move region targets out of range; do not clamp the quota.
- Tiers use the configured maximum in native weight/entry units: slow reactive through 512,
  standard reactive through 4096, density above 4096. Density uses a 2% floor, 4× maximum
  sample period, gain 0.03, and 30% step cap. The reactive tier has no such floor; extending
  its runs requires revisiting that assumption.
- Density is resident-only and uses region setpoints, not occupancy. Preserve blind-corner
  probing, the refractory ladder, and the below-floor lift. A starved large region does not
  justify a probe. Count available samples before calling a slow descent defective.
- Probe, audit, and anchor state have different ownership and reference times. Preserve the
  shipped router order, frozen claim/baseline boundaries, separate crash and reversal bars,
  return retests, and confirm/refractory rules; do not unify them by appearance.
- Keep SLRU and its 80/20 split with one-hit promotion. Alternative splits, promotion gates,
  and plain-LRU main space have been measured. Probation is fixed near 19.8%; window growth
  borrows protected capacity, not probation.
- Use same-stream policies (LRU, static windows, ARC) to assess generic headroom. A specialized
  policy's additional request categories or prefix dependencies are a separate information
  advantage; OPT's future knowledge is another. Neither explains away losses to the same-stream
  references. Generic inference must earn its cold-start evidence, state and runtime costs;
  failed classifiers do not prove it impossible. Keep usable-prefix scoring separate from
  block-hit bars and replay semantics ([hill-climber](../docs/hill-climber.md) §1, §3 and §6).
- Warm-up on a short trace is accepted as JIT-like. Do not propose persisting learned climber
  or sketch state across restarts to skip it (the AOT-profile analogue, an operational burden);
  production often fronts the cache with a remote LRU tier that absorbs early misses. The
  start-up rules already priced are in [hill-climber](../docs/hill-climber.md) §5.

Before a change, read [eviction](../docs/design-decisions.md#eviction) and
[climber review constraints](../docs/design-decisions.md#climber-review-constraints), then
[hill-climber](../docs/hill-climber.md) §4 (machine), §5 (rejected alternatives), and §6
(methodology). Run `/climber-gate` after a climber or resize change; use seeded adjudication
or N=8 for bimodal cells.
