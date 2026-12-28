# Ruled Out

Adjudicated mechanisms and their scope. Most are accepted behavior; entries that describe a
repaired mechanism are marked as historical. Use the reason and current code, not an earlier
review's outcome.

The auditor reads this at Phase 1.5 alongside `design-decisions.md`, after recording its own
observations. Skills with their own adjudication steps follow their reading order. Read
*Applying a ruling*, *Standing principles* and your module's section.

Optimization experiments read *Performance* before selecting hypotheses, to avoid repeating
adjudicated experiments. This does not change the independent first pass of an audit.

## Applying a ruling

Check the current source and contract against the reason for the ruling, including rulings in
the module rules and design docs. An exact match requires the same mechanism and consequence
under a trigger, call site and configuration the reason covers. An observation (a trial count,
a measured rate or an untested bound) supports only the conditions tested. Recheck a weak or
out-of-scope premise at [the refutation bar](finding-taxonomy.md#a-refutation-must-be-able-to-detect-the-defect)
before relying on it. Investigate any difference, failed premise or contrary evidence. Keep
unresolved questions open.

Record an exact match in one line of coverage evidence naming the path, the ruling and why
it applies. It closes only that lead. Exclude it from findings and pending triage. A historical
repair does not excuse a regression.

Check coverage after adjudication in each assigned scope. If nothing survives, apply the
skill's zero-finding checks even if the initial pass raised candidates. Pursue uncovered
paths and different failure mechanisms, starting with the highest risk. Record what was
checked and what remains. A well-supported zero is a valid result.

Check claimed public wording mismatches against the public text as well as the implementation
ruling. Acceptance of behavior does not establish that the public text describes it, but silence
alone is not a contradiction. Preserve explicit decisions not to add qualifications or warnings.

Rulings can be overturned. Address the stated reason when new evidence changes the consequence,
trigger, or configuration. Write a measured reason with its attempts, CPU count and size, so the
next reader can tell what it covers.

---

## Standing principles

These dispose of whole families. Check them first. Most declined findings described a real
mechanism that a look at its scenario and intent would have dismissed: whether a user's
configuration reaches it, whether that configuration is already failing, and what the code is
for.

- **A JVM `Error` is not our problem.** OOME and SOE leave the JVM corrupt. A window that
  opens only between an OOME and the next statement is not a defect, and defensive
  containment for it is not wanted.
- **A contract-violating user component is the user's bug.** A hostile `CompletableFuture`
  (throwing `isDone`/`whenComplete`), a throwing `Ticker`, broken `equals`/`hashCode`, a
  mutating `Weigher`, or a key or value that the application mutates while the cache holds or
  copies it, legacy types that mutate themselves included (`Calendar`, `SimpleTimeZone`).
  Caffeine breaks reasonably and pushes back; it does not add defensive
  ceremony or a javadoc note. Precedent: Quarkus shipped a broken `CompletableFuture`,
  Caffeine pushed back, Quarkus fixed it.
- **Value-bearing callbacks propagate; fire-and-forget callbacks are guarded.** A loader,
  weigher, expiry or ticker returns a value, so there is no default to recover to and the
  throw propagates. Listeners and `StatsCounter` return nothing, so they are guarded. This
  asymmetry is deliberate; do not report it as inconsistency.
- **A broken or misconfigured executor is user error.** Silent-discard, `AbortPolicy` on a
  bounded pool, `shutdownNow()` dropping accepted tasks, a never-completing loader, or an
  `execute` that waits for its task or for queue room (one that joins the thread it dispatched
  to, a bounded pool whose rejection handler blocks). The executor is user-owned and its
  lifecycle is the user's choice. A waiting `execute` deadlocks because the drain task and
  eviction's removal notifications are submitted under `evictionLock` (`synchronization.md`,
  *notifyRemoval*). Submitting outside the lock would fix only the joining executor: maintenance
  runs on the executor, so a lone worker still waits on its own full queue. The same holds for the
  default common pool disabled JVM-wide (`java.util.concurrent.ForkJoinPool.common.parallelism=0`
  or a common-pool thread factory returning null). Removal notifications are never delivered, and
  each queued one retains its entry. Maintenance still runs inline when the write buffer fills and
  on `cleanUp()`, which expires up to `EXPIRATION_THRESHOLD` entries per policy per call, the wheel
  finishing its bucket in progress, and hands the rest to the dead pool. At parallelism 0 async
  loads keep running: `CompletableFuture` replaces an
  explicit `commonPool()` with a thread per task through JDK 24, and from 25 raises the pool's
  parallelism to 2 when it initializes, which also restores maintenance and notifications if no
  backlog has built up. A null factory stops async loads too. The library does not detect either
  ("Remove detection of JDK-8274349"): the JDK documents a zero setting as leaving unjoined tasks
  unexecuted, and from 25 strongly discourages it. A parallelism check, a caller-runs fallback, the
  `AsynchronousCompletionTask` marker and routing through `CompletableFuture.runAsync` were
  declined. So was more `Caffeine.executor` javadoc for any of these cases, a rejecting or
  caller-runs executor running listeners under the eviction lock included: its existing caution
  and the internal guidance suffice. Such an executor runs the removal listener under the lock and
  inside the expiration and eviction scans, so a listener that waits on another thread's
  `cleanUp()` deadlocks. Deferring those inline notifications to the lock's release fixes that and
  measured performance-neutral, but was declined: the eviction listener still runs inside the
  scans under the lock, so the scans keep their reentrancy defenses, and the tests that guard them
  (`ReentrancyFuzzer`, `BoundedLocalCacheTest.maintenance_recursive*`, the `ExpirationTest` scan
  pins) re-enter through a removal listener on `Runnable::run`. Under the deferral they reach no
  scan: with the deque scans' resume-from-head defense removed, the four deque `maintenance_*`
  pins and the four `ExpirationTest` scan cells fail at HEAD and pass with the deferral. Revisiting
  it starts with moving those tests onto the eviction listener.
- **Statistics are best-effort and lowest priority.** A counter that races, drifts, or
  double-counts is not a correctness defect. `CacheStats.missRate`'s
  `missCount >= loadSuccessCount + loadFailureCount` says a miss need not load (`getIfPresent`);
  a refresh or `asMap` compute counting a load without a miss does not make it a defect, and the
  same reading covers `loadSuccessCount`/`loadFailureCount`'s "always" wording, which the javadoc
  keeps deliberately rather than taking Guava's "usually".
- **Anything reachable only through `Cache.unwrap(...)` is out of scope.** By the JCache
  spec `unwrap` is an ill-defined hack; once used, behaviour is undefined, however real the
  symptom.
- **Do not construct the trigger and then report the result.** A `Factory` that calls
  `getCache`, a `Weigher` that mutates the cache, a loader that throws synchronously.
  Writing the misuse is manufacturing the defect. "Nothing warns the user" is not an
  argument: the omission is deliberate because the callback has no reason to do it.
- **Price severity on a production configuration.** A frozen `FakeTicker` and
  `executor(Runnable::run)` are instruments that manufacture impact nobody can reach. See
  `finding-taxonomy.md`, *Severity must be priced on a realistic configuration*. A real
  mechanism and a reachable impact are two separate claims.
- **An order that no contract promises is a design choice.** A deterministic reproduction of
  which of two writes lands first, or of a fill preceding a store, is a defect only when a
  javadoc, a specification or a design note promises that order. Otherwise compare what each
  order gets right and leave the choice to the maintainer: the bulk loader fills the requested
  proxies before it stores the unrequested entries, so callers get their values without waiting
  on those writes, which a concurrent compute on an unrequested key can block.
- **A per-cycle budget defers work; it does not drop it.** `EXPIRATION_THRESHOLD`,
  `REFERENCE_THRESHOLD`, `QUEUE_TRANSFER_THRESHOLD` and the write buffer's drain bound the work
  of one lock hold and re-arm `PROCESSING_TO_REQUIRED` for the rest; the common pool runs the
  next cycle at once, and a custom executor on the next write. A claim that a budget falls
  behind has to survive that next cycle on the default executor, and a harness that drops it
  (`CacheExecutor.DISCARDING`, one `cleanUp()` per batch) fails for any budget smaller than its
  batch. A fix that exempts work from a budget, by raising it or by not counting some of it,
  loosens the bound the budget exists for, so price it on that workload first: a large
  population expiring at once after an idle period, timed per lock hold rather than counted.
  Sizing the expiration cap from the write buffer and leaving the timer wheel's current tick
  uncounted were both declined for what they cost that workload (design-decisions,
  *Expiration*).
- **A saturated component fails either way.** When the measured rate equals the ceiling of the
  work being done, such as a synchronous listener's per-call cost or the single maintenance
  thread, no budget, buffer or ordering keeps up, and a change that bounds the backlog does it
  only by slowing the writers. An executor that holds every task for hundreds of milliseconds
  is in the same position for everything it runs. The configuration was failing before the
  change, and trading which symptom it shows is not a fix: a 20 µs `evictionListener` expires
  at most 50k entries/s however maintenance is scheduled.
- **A lock that looks redundant may be what makes a read fresh.** A claim that a monitor
  protects nothing is a claim about the access mode of every field read under it. A plain or
  opaque read needs the monitor, or another happens-before edge, to be sure of the latest write,
  so read the accessors before proposing to remove one: `AddTask` checks `isAlive()` under
  `synchronized (node)` because the key is read opaquely and every removal retires the node
  under that monitor.
- **Lossy and approximate by design.** Read-buffer drops, sketch counter saturation,
  eventual consistency of weight and size. Sub-1% hit-rate deltas on a probabilistic sketch
  are noise, not signal.
- **An adapter behavior that core shares is not the adapter's defect, and core does not pay for
  an adapter.** Compare the adapter's path with core's own before reporting it. A JCache
  read-through lookup returning an entry that expired while it waited for a lock, a write over an
  expired, vendor-held entry dated as an update, and an access that shortens the lifetime lost to
  a replace that keeps it all match core. JCache is a second-class surface: a fix that slows
  core or adds per-entry state for its sake is declined even when the adapter's symptom is real,
  as for an access-expiry hit that waits on `evictionLock` behind a full write buffer.
- **A read may return a value that was live when the call began.** An expiry that falls while
  the call waits on a lock, a load or a reload does not make its answer stale: a read-through
  `getAll` judging its batch at a clock read taken before a wait, and a read whose inline reload
  outlasts the entry returning the value it fetched, are linearizable at the call's start. A read
  is stale only if the entry had expired, or its removal had returned, before the call began.
- **Refresh is an optimistic best effort.** Its invariant is that a superseded value is never
  installed. It does not promise the newest value, an order between its completion and other
  writes, or an immediate retry, and it stays off the entry's lock: computed under its hash bin,
  it blocked other writes and deadlocked (#56, #69).
- **Eviction quality corrects itself; it is not guaranteed under hostile traffic.** Random
  admission and window resizing dislodge an inflated victim, the sketch ages, and the climber
  restarts on a large change. A hit-rate loss that a hostile or unusual stream causes while it
  lasts is degradation, not a defect, and re-tuning a threshold, period or seed against it is an
  opinion rather than a fix: colliding or precomputed keys, the small-cache sketch floor, a
  climber frozen at a bound. A defect is a cache that stops working, one that never hits again or
  whose cost grows without bound; serving below its best, down to the static configuration it
  starts from, is the accepted price.
- **A JDK design that a current JDK has changed is the JDK's.** When every caller of a JDK API
  pays a cost and a current release removes it, the remedy is to upgrade, not a library
  workaround, even a one-line one: `CompletableFuture` starting a thread per task on a one-worker
  common pool through JDK 24 costs the application everywhere it uses async stages. A JDK bug
  that corrupts Caffeine's own state still gets a fix, as the reused `ForkJoinTask` did (#2021).
- **A fix that covers only some paths of a behavior is worse than none.** Behavior that differs
  by how the same call was made surprises users more than a consistent limitation: finalizing an
  async value from a cache-owned completion would cover the cache's own loads but not a future the
  caller supplies, so the late expiry it addressed is documented instead (design-decisions,
  *Async Synchronous View*).

---

## Performance

These rulings concern an optimization mechanism and its evidence, not a permanent claim about
which code can become faster. Add a confirmed negative result with its affected path/configurations,
observations, reason for rejection, and the evidence that would justify reopening it. Include
enough detail to assess the ruling without local artifacts; raw runs stay in the experiment
workspace, and no `.local/` path is a durable evidence reference. Keep inconclusive measurements
labelled inconclusive rather than turning absence of a signal into a dead-code claim.

- **Caller-side relocation of constant-foldable expiration conditions is not demonstrated removed
  work.** `BoundedLocalCache.expireAfterUpdate` returns zero when variable expiry is disabled;
  `exceedsWriteTimeTolerance` returns false when write expiry, refresh, and variable expiry are
  absent. Duplicating those conditions in `put` changes compilation shape, but the disabled paths
  already have constant results. The source transformation and a better stress score do not
  establish useful work eliminated by C2. Reopen only with native-code evidence of an executed
  cost and paired confirmation across the affected read/write cells, not another source-layout
  sweep. A compiler-directed improvement with that evidence is a different claim.
- **Resident overwrite throughput does not establish write-queue contention.** In the size-only,
  strong-reference `GetPutBenchmark` configuration, existing unchanged-weight updates in `put`
  reach `afterRead`, without submitting an `UpdateTask`. Sharding the MPSC write queue cannot
  remove cost from an operation that does not enqueue there. Reopen for a workload that exercises
  actual write-buffer traffic, such as insertion or weight/expiry updates, with queue-specific
  contention or backpressure evidence. This does not rule out write-queue improvements generally.
- **Producer-side MPSC tricks in the read buffer do not help the cache.** Measured on an Apple M3 Max
  (JDK 27, 128-byte lines) with `GetPutBenchmark`-shaped read_only and readwrite cells, each arm a
  separate `RingBuffer`/`StripedBuffer` class selected per fork. On a quiet host, five paired rounds
  put a drain that never reads the write counter, with the array reference on the header's line and
  the array padded off the write counter's line, at +0.5% [-1.4, +2.5] (read_only) and -0.7%
  [-3.4, +2.0] (readwrite gets), and a cached consumer index beside the write counter (JCTools'
  `producerLimit`) at -0.1% [-1.8, +1.6] (readwrite gets). A FastForward slot check in place of the
  read counter also gained nothing and is lossy under a producer stall. The drain runs in scheduled
  batches, so the counter lines move once per batch per stripe; in saturation about 98% of offers
  return `FULL` from L1-resident lines. Only a stress where one producer races a continuously polling
  consumer rewarded keeping the consumer off the producers' line (offers from 33-54 ns to 4 ns).
  Reopen for a design that drains continuously against producers.
- **A different stripe hash only reshuffles which thread ids collide.** A one-multiply Fibonacci hash
  in place of `mix64` confirmed at +5.5% [+0.4, +10.9] on read_only and +6.3% [+2.2, +10.6] on
  readwrite gets (10 pairs), but because JMH's worker ids (31-38) share two home stripes under
  `mix64` and one under the new hash in the 16-stripe table the benchmark settles at. It is not a
  latency effect: the non-recording offer path moved +0.6% [-4.0, +5.4]. Over arbitrary runs of
  consecutive ids both hashes collide equally at 16 stripes, and the new hash is worse for
  power-of-two id strides. Growing the table on the first failed home CAS, which removed every home
  collision for those ids at 64 stripes, moved readwrite gets +3.0% [-1.1, +7.2] (5 pairs):
  inconclusive, and it creates more stripes. Reopen with a per-stripe CAS-failure count showing that
  home collisions cost throughput across thread-id sets, not for one benchmark's ids.
- **Plain slot clears in `BoundedBuffer.drainTo`.** Clearing each slot with a plain store instead
  of `setRelease(null)` is correct, since the release store of `readCounter` after the loop orders
  the clears, and on aarch64 it roughly halves the drain's cost per record: C2 emits each release
  store as a barrier plus a store, and the barrier waits on the previous element's `onAccess`
  writes to node lines that readers hold. Rejected anyway: tooling flags plain stores in the ring,
  and the gain is only maintenance time. When unsaturated, readers are unchanged. When saturated,
  the cheaper drain records more reads, so GetPut read cells score lower. Don't re-raise without
  a user-visible cost that the release clears cause.
- **Avoiding the policy's writes to hot nodes' cache lines.** A hit loads the node's `value`, which
  shares a line with the access-order links that `moveToBack` rewrites on the node, its neighbors,
  and the old tail, so a saturated read benchmark pays coherence misses on its hottest keys (the
  cost was never isolated). Deduplicating reorders within a drain needs a membership structure,
  such as a set of nodes or key hashes, whose allocation and lookup cost more than the moves; the
  sequential check is already there (`moveToBack` skips the tail). Moving the links off the node
  adds a mapping and a structure to size. In applications, the work between reads absorbs the
  invalidations. Accepted as the cost of LRU ordering.
- **Allocating the timer wheel's buckets lazily.** Every cache built with `expireAfter(Expiry)`,
  including a JCache cache with a non-eternal policy, allocates the wheel's 166 sentinels at
  construction: 4,800 B in 173 objects, about 72% of an empty variable-expiry cache (JOL, JDK 25,
  compressed oops). A cache that schedules one entry needs the whole wheel, so only caches that
  stay empty would save it, while lazy rows add mutable state to `schedule`, `advance`,
  `getExpirationDelay` and the traverser. Reopen on a report of many idle variable-expiry caches.
- **Skipping the timer-wheel move for a drained read under `Expiry.creating` or `writing`.** Such a
  read never moves the deadline, so `onAccess`'s `reschedule` only relinks the node within its
  bucket, writing the links of the node and its neighbors. Skipping it measured -2.2 ns/op
  (se 2.3, 8 of 12 pairs faster) on bounded `Expiry.writing` hits with 8 threads (M3 Max, JDK 27,
  a cached-clock ticker, a loaded host). The gain is maintenance time only, which the plain slot
  clears ruling above does not count. `Expiry.accessing` is excluded either way: `oldest()` reads
  the wheel's order, and an extended node would keep its old bucket until the sweep. Reopen with a
  reader-side gain on a quiet host.
- **Padding `StripedBuffer`'s `table` field (inconclusive).** Every hit loads `table` from a
  16-24 B object, a different object from the padded rings, whose neighbours the collector picks.
  After a young or full GC settle, JOL found the climber's `Sample` (written per drained read) or the
  eviction lock's `NonfairSync` (written per drain) on that 128-byte line in 31 of 48 placements
  across JDK 17/25/26/27, 18 of 48 with 64-byte lines. Padding the field by inheritance, BBHeader's
  shape, measured on JDK 27 with 20 natural-placement forks: read_only 15.29 vs 15.52 ns/op (paired
  +0.23, se 0.48), and readwrite 22.09 vs 22.51 with puts unchanged. The lock state beside the field,
  in 8 of 20 base forks, cost nothing measurable. The `Sample` never landed there on JDK 27, so that
  placement is unmeasured, and a padded object's header, which the hit's type check loads, stays
  exposed. Reopen with placement-controlled pairs at the `Sample`-adjacent placement (see
  `/audit-performance`'s pricing traps), on JDK 25 or 26 where it is common.
- **Batching removal notifications, or submitting them after the eviction lock's release.**
  Eviction and `removeNode` submit one executor task per notification while holding `evictionLock`
  (`synchronization.md`, *notifyRemoval*). With a no-op listener on the common pool, saturated
  inserts into a full 10k cache cost about 150 ns wall and 1.5 µs of process CPU each, most of it
  in waking pool workers (JDK 25, M3 Max). Collecting a lock hold's notifications and submitting
  them after the release was built in several shapes, and each trades one regime for another.
  Delivering a hold's calls in one task, or in chunks of 64, cut that CPU about tenfold, but runs a
  burst's calls one after another: an `invalidateAll` of 64 entries whose listener blocks for 1 ms
  finished delivering in 96 ms instead of 8. Chunks of 16 still cut it about sixfold and took
  21-24 ms. One task per notification after the release kept the burst, but doubled saturated CPU
  and raised the writer's p99 at 1M evictions/s from 2.3 to 13 µs. Dividing each hold into at most
  NCPU tasks kept the 64-entry burst, but regressed 1M/s like the per-notification shape and slowed
  a 1,024-entry burst from 100 to 171 ms. No shape holds both high-rate CPU and slow-listener
  parallelism, so the per-notification task stays. The drain task's own submission under the
  `tryLock`, which a worker that starts at once waits out, was not priced and stays too. Reopen
  with a shape that keeps the 64-entry burst and the saturated and 1M/s CPU together, or with a
  production workload whose cost is the in-lock submission. Deferring only the notifications that
  would run inline is under *A broken or misconfigured executor is user error*.
- **Moving the eviction lock away from the cache object.** The constructor allocates the lock
  first, so in allocation order the lock and its `Sync`, whose `state` every lock, unlock and
  `tryLock` CASes, follow the cache object. With the eviction counters padded, only an expiring or
  refreshing cache has fields that a hit loads at its end (its duration and ticker), 24 to 40 bytes
  before the `Sync`. On an Apple M3 Max (JDK 27, eight readers, a writer at 500k put+invalidate/s),
  a reachable 128-byte gap between the cache and the lock, which keeps every later object's
  alignment, left the hit unchanged (-0.21 ns [-0.83, +0.38]) and cut the writer's put+invalidate
  from 351 to 296 ns, most of it at the placements where the `Sync` shares the duration's
  128-byte line (78 ns there): the writer's lock CASes take a line that the readers hold. Allocating
  the write buffer first, which puts its leading padding after the cache at no memory cost, made the
  hit 1 ns slower (23.2 to 24.2 ns) and moved a writer cost of similar size elsewhere, since it also
  rearranges the objects that follow. No collector keeps this neighbour for a cache in use: G1 and
  Parallel put the write buffer after the cache at its first young collection, and ZGC relocates a
  cache that readers are touching on its own (nothing within 128 bytes of 9 of 10 caches). The cost
  lasts only until the cache first moves, so a pad would cost memory for nothing after that. Reopen
  with a collector or workload that keeps the lock beside a cache in use.
- **Opaque reads of the expiration and refresh durations.** The generated duration getters are
  `getAcquire` (the fields were plain `volatile` until #1897 gave `maximum` and `weightedSize`
  lock-free readers), although the durations publish nothing else, so `getOpaque` would keep the
  64-bit atomicity. C2 on JDK 27 emits each acquire load as `ldar`: two per expire-after-access hit
  (`hasExpired`, `setAccessTime`), one per expire-after-write hit, and the opaque build emits plain
  `ldr` instead. On an Apple M3 Max (eight readers and a writer, mean over 16 placements) opaque
  measured +0.34 ns [-0.56, +1.16] per expire-after-access hit and +0.32 [-0.42, +1.15] per
  expire-after-write hit on JDK 27, and +0.40 [-0.28, +0.92] on JDK 25; pooled over 64 pairs, +0.35
  [-0.16, +0.84]. That is within noise, and the `readBuffer` ruling keeps the better-specified mode
  when the weaker one is not measurably cheaper (`design-decisions.md`, "Read recording starts with
  the frequency sketch"). Reopen with a resolved gain, such as on a platform where an acquire load
  costs a fence.
- **Separating `ConcurrentStatsCounter`'s eviction adders from its hit and miss adders.** Under
  compact object headers, the default on JDK 27, a `LongAdder` is 24 bytes and the counter allocates
  its seven back to back, so `hitCount.cells` sits 108 bytes from `evictionCount.base` and
  `missCount.cells` 84: in allocation order they share a 128-byte line at 2 and 5 of the 16
  placements, and maintenance CASes `evictionCount.base` on every eviction. (Default headers give
  32-byte adders, with `hitCount` never on that line and `missCount` at 1 of 16; once the readers'
  contention has inflated `hitCount`, a young collection copies its cells right after it, away from
  the others.) On an Apple M3 Max (JDK 27, eight readers, a writer evicting about 500k entries/s),
  moving the eviction adders 120 bytes further gained nothing at the two placements where `hitCount`
  shares the line (-1.57 and +0.10 ns per lookup, against -0.95 at a control placement). Statistics
  are best-effort and lowest priority. Reopen with a measured cost at the sharing placements under an
  eviction rate an application reaches.
- **Reusing one `ForkJoinTask` as the maintenance task, to skip the pool's per-submission wrapper.**
  `ForkJoinPool.execute(Runnable)` wraps only a non-`ForkJoinTask`, and the maintenance task is one
  object resubmitted for the cache's lifetime, by `scheduleDrainBuffers` and by the pacer. A worker
  stalled between its base recheck and the slot CAS can match a later copy of the same object and
  move the queue's base back by a multiple of the array length; JDK 22 and later then reject every
  submission to that queue, and earlier JDKs lose tasks silently (#2021). `reinitialize()` before
  each submission and a rotated set of tasks do not help, since the race needs only the same
  reference in the same slot. A fresh `PerformCleanupTask` per submission would allocate on every
  executor, where a thread pool queues the raw `Runnable` and needs nothing, and is the same size as
  the pool's wrapper (32 bytes on JDK 25 and 26), so the pool's one wrapper costs no more. Measured
  on JDK 25.0.1 (`GetPutBenchmark` and a `weakKeys()` copy, 3 forks, `-prof gc`): throughput within
  the 99.9% confidence interval, allocation up by at most 0.06 B/op, 0.4 B/op for weak-key
  read/write. `BoundedLocalCacheTest.scheduleDrainBuffers_notForkJoinTask` and
  `pacer_notForkJoinTask` pin the type on both paths. Reopen only for a design that never hands the
  same object to the executor twice; an upstream fix does not reopen it while older JDKs are
  supported. Details in [Known JDK Interactions](design-decisions.md#known-jdk-interactions).
- **Reshaping `hasExpired` and `afterRead` when C2 compiles `getIfPresent` during the initial fill.**
  If fewer than a quarter of reads hit at compilation, C2 (JDK 18 and later) can leave both calls
  out of line even after the hit rate rises. Forcing the whole call chain inline saved 2.1 to 2.6 ns
  per hit on a quarter-full size-bounded cache (JDK 27 and 29 EA). Splitting the methods saved at
  most 0.3 ns because C2 then refused their callees. Testing `expires()` in the caller saved 1.2 ns
  there and nothing measurable on a full cache with the default executor. As a proxy for the
  profile at compilation, an unbounded cache hit on fewer than a quarter of the first 5,000 requests
  in 2 of 24 application traces and 168 of 191 block-storage traces. A later version left
  `afterRead` whole and wrapped `hasExpired`, `setAccessTimeOnRead` and `tryExpireAfterRead` in
  small feature checks. After such a fill it saved 7 to 9 ns per hit with `expireAfterAccess` (34.4
  to 26.8 on JDK 25, 34.9 to 26.9 on 27, 28.5 to 21.3 on 29 EA) and 1.4 to 2.2 ns with a size bound.
  It gained nothing on a warm cache and was inconclusive on JDK 17. With three cache types in the
  JVM, an experiment that stored the ticker, the statistics counter and every expiration check in
  fields took a size-bounded hit from 20.5 to 12.7 ns, but only to 16.2 together with this and the
  `put` split below, because the compiled read grew (29 EA). Each figure is the mean of 3 or 4
  paired forks with one thread on a 14-CPU M3 Max. The caches had a maximum of 100,000 and were
  filled by five million skewed requests over a million keys, or for two of the size-bounded results
  400,000 and 130,000 requests. Reopen for an application that shows the same refusals and a
  measurable gain from a source change.
- **Splitting the update of a live entry out of `put`.** After an insertion-heavy fill, C2 (JDK 18
  and later) leaves up to 12 methods out of line in `put`, because few of the profiled calls reached
  them. Moving the update into its own method saved 3.4 ns per update of a size-bounded cache on JDK
  25 (29.9 to 26.5) and 8.4 ns on 29 EA with the default executor (63.5 to 55.1), but cost 1.2 ns
  when the cache was mostly updated from the start (13.8 to 15.0 on JDK 25, a ratio of 1.02 to 1.15
  at 95%) and 1.9 ns after the fill on JDK 17. JDK 21 was inconclusive. These are 4 to 7 paired
  forks with one thread on a 14-CPU M3 Max, for a maximum of 100,000 entries after the fill and
  1,000 resident keys for the updates from the start. One such saving pays for about three of the
  losses, and no application profile says which case is common. Reopen with such a profile, or once
  JDK 29 is widely deployed, and compare both cases with the default executor and contended writes.
- **Testing for the singleton weigher, the disabled ticker or the disabled statistics counter before
  calling it.** When three receiver classes share a call site, C2 can leave a virtual call on the
  hot path. The weigher experiment used an unweighted cache, a weighted cache and an async cache
  with its `AsyncWeigher`. The other experiments added a custom ticker or counter to the two
  built-in ones. Testing for the default instance first avoids the call. In
  copies of `GetPutBenchmark` that had used all three classes, puts went from 55 to 57 M ops/s with
  eight writers (a ratio of 1.00 to 1.08 at 95%) and from 20.7 to 20.9 with one (0.92 to 1.11). With
  eight readers, a size-bounded cache went from 480 to 472 beside a custom counter (0.87 to 1.21)
  and from 382 to 439 beside a custom ticker (1.01 to 1.23). These are medians of five paired forks
  on JDK 25 and a 14-CPU M3 Max. The mixes are rare, and `Weigher.boundedWeigher` already keeps
  every custom weigher behind one class. Reopen for an application that uses a custom ticker beside
  the system one, reads caches that do not expire, and shows a measurable gain.

---

## Core

**Eviction and maintenance**

- Colliding keys inflating a new candidate's frequency so that TinyLFU admits it outright, before
  the jitter is consulted. Keys with equal `hashCode()` share every sketch counter, so distinct
  one-shot colliding keys read frequency 15 and displace colder probation victims; at 1% of traffic
  on a Zipf 0.99 workload with a 10,000-entry cache they cost about 4.6 points of hit rate
  (research-foundations, *Security*). The jitter exists to let an inflated entry be evicted, not to
  prevent its admission: an admitted candidate becomes an inflated probation victim like any other,
  and keys that are not reused never reach protected. No seed separates equal hash codes, and
  naming the candidate side in `BoundedLocalCache`'s class comment was declined.
- The jitter drawing only for candidates of frequency 6 or more, so an inflated probation victim
  holds out a working set read less often. With no warmer work the set gets no hits (150 one-shot
  keys sharing a hash code ahead of a 500-key set read four times, in a 150-entry cache), and
  colliding keys at 1% of traffic cost web07, web12, multi3@500 and scarab-recs 5.6 to 8.9 points.
  Accepted: the protection is that the cache corrects itself, not that it keeps its hit rate, and
  it does once a warmer candidate draws or a window increase moves the probation head into the
  window. Drawing for a hot victim too only moves the bound, since k colliding keys per sample
  period hold their counter between k and 2k, under any victim threshold above 2k: a threshold of
  15 still lost 15.7 points to 6.7 keys per period on a drifting-set construct, and thresholds of
  10, 8 and 6 cost loop@512 0.75, 2.9 and 4.3 points without an attack. A per-cache hash seed
  (dropped with the adaptive window in 2.7.0) would stop distinct ids chosen offline to share one
  sketch block and read as frequent before any request, but it cannot separate equal hash codes,
  so beyond the jitter it adds only obscurity and run-to-run nondeterminism.
- The sketch aging no faster than every 2,560 additions below 256 entries (`MIN_SKETCH_SIZE`), so
  in a tiny cache with churn a client's repeated keys tie popular ones at frequency 15 and outlast
  them: 14.6 points of the popular keys' hit rate at 20 entries, 8.7 at 50 and 1.6 at 100. The
  floor's longer memory is what small caches gain from. Aging by ten times the real maximum loses
  more without an attack than it saves (loop@64 -4.8, backf@50 -3.7, scan@128 -3.5, cs@100 -3.3,
  against gains up to +3.2 on address and orm traces at 20 to 50 entries).
- A weight change replayed after the fact evicting the mapping that replaced it. A weighted
  entry rewritten oversize and then rewritten small again can be removed as SIZE once the
  buffered deltas drain, because `UpdateTask` decides from the accumulated `policyWeight`
  while the node already carries the new weight. Deterministic with a discarding executor:
  under `maximumWeight(100)`, three puts of weight 1, 1000 and 1 leave the cache empty, and
  the notification carries the small value. `AddTask` does the same from its captured insert
  weight when an oversize insert is rewritten small before the drain (puts of 1000 then 1).
  `weight` and `policyWeight` are owned by
  different locking protocols, so the replay is inherent, and the javadoc's "may evict an
  entry before this limit is exceeded" covers the result. The transient heals itself, but it is not
  only an extra miss: `makeDead` takes back the node's new weight rather than the replayed one, and
  the next pass evicts every other entry to cover the excess, which no deque holds; a rewrite to
  weight 0 does the same. Deciding either task's check from `node.getWeight()` closes only that
  path: the same replay inflates the global `weightedSize` across drain cycles and evicts through
  `evictEntries` instead, measured still losing the entry in 2 of 3 default-executor runs, so it is
  a special case rather than a repair. Resurrecting a victim when size eviction no longer holds has
  the same gap, and does nothing for an update that is not itself oversize and pushes other entries
  out. Taking back the policy weight in `makeDead`, paired with an `isDead` guard in `UpdateTask`,
  closes all but the weight-0 rewrite and was declined: it rewrites the documented pairing of the
  two weight fields for a partial repair. Weight-0 pinning is unaffected for the pinned key itself.
- `AddTask` taking the node's monitor to read `isAlive()`, so maintenance waits on a slow
  computation of a just-inserted key. The read needs the monitor: `isAlive()` reads the key
  reference with opaque access, which promises no fresh value, and retirement writes it under that
  monitor. A computation that holds it long is outside `compute`'s "short and simple".
- `lock()`'s timed retry never reaching its uninterruptible fallback while another thread
  re-interrupts the writer faster than it loops, since `tryLock` checks the flag before trying.
  The loop rides out ordinary interrupts and restores the flag; a storm is a constructed trigger,
  and the writer acquires once it stops.
- The `Caffeine` class javadoc's list of configurations that "perform periodic maintenance"
  omitting `refreshAfterWrite`. A refresh-only cache is bounded so that it can refresh and
  submits a drain after writes, but that drain has nothing to evict, expire or collect; the list
  names maintenance that does work.
- Replacing `EvictContext.removed` with `ctx.cause != null` at `evictEntry`'s tail, as the
  siblings classify into a local cause. Equivalent today only because the resurrect return
  comes first; the explicit flag keeps the tail correct if an edit sets a cause on a path that
  neither removes nor resurrects, which is worth more than one field.
- Size eviction is uncapped and drains the whole excess in one cycle under `evictionLock`.
  Eager shrink is the published `Policy.Eviction.setMaximum` contract, and the uncapped
  property is load-bearing for the `rescheduleCleanUpIfIncomplete` piggyback: size eviction
  never arms the pacer, so a capped drain would be the one backlog shape with no driver.
- A `setMaximum` shrink below a resident's weight evicting entries that fit before it reaches
  that resident. Only the candidate has an oversize check, and every write that grows a weight
  past the maximum evicts that entry at once, so a shrink is the only trigger. The resident goes
  when the victim cursor reaches it: in probation when it loses a frequency duel, in protected in
  LRU order whatever its frequency, so a hot one can outlast the rest of the cache. The eager
  shrink holds, and weight "has no effect on selecting which entry should be evicted next". With
  Pareto weights capped at 3% of the old maximum no resident was oversized down to a 3% shrink,
  and at 2% and 1% the kept weight matched evicting the oversized residents first; only
  constructed populations flush (20-51 of 500 kept). Mirroring the candidate check on the victim
  fixes a probation victim only; a protected resident needs an O(n) pass per shrink.
- Without a `Scheduler`, maintenance is amortized onto callers and a quiesced cache stays
  over `maximumSize`. A `Scheduler` requests prompt expiration; a size-only cache has no pacer. The
  quiesced excess is capped by the write buffer (`estimatedSize() <= maximum + WRITE_BUFFER_MAX`),
  because a full buffer forces `afterWrite`'s inline assist. The live peak under concurrent
  writers is `maximum + 2 * WRITE_BUFFER_MAX + 1` plus the writers, since a drain applies its
  whole batch before evicting. The same debt can keep a removed value reachable: a removal that
  lands after a cycle's write-buffer drain leaves its `RemovalTask` queued, and the retired node
  holds a strong value until the next operation or `cleanUp()`. The removal is already notified,
  and weak or soft values are cleared at retirement. Do not add a third re-arm and do not move the
  resubmission into `PerformCleanupTask`; both were built and declined.
- `rescheduleCleanUpIfIncomplete`'s `!pacer.isScheduled()` gate deferring a REQUIRED backlog
  to the pacer's horizon is the same design. Same for the executor-reject catch in
  `scheduleDrainBuffers` not calling it.
- `rescheduleCleanUpIfIncomplete` missing a concurrent write's re-arm. Its inspection holds
  `evictionLock`, so a writer that sets REQUIRED after the status read can fail to schedule a
  drain. Accepted: the next write re-arms, and any debt left at quiescence is bounded by the
  write buffer. The controlled witness paused a generated subclass; 60 ordinary-runtime bursts
  did not reproduce it. Size-only caches have no pacer, as described above.
- The expiration and window scans are O(N) in the pending-async population. The walk is real
  (100k pending cost ~410 us per `cleanUp`). The expiration scans relink pending entries to the
  MRU end, so one completed entry takes `cleanUp` from 410,208 ns to 41 ns. `evictFromWindow`
  relinks nothing, so without `expireAfterAccess` a never-completing future or a weight-0 entry
  is walked on every over-budget cycle. Callers are unaffected unless writes saturate the write
  buffer (then 14-35x slower); the price is maintenance that never idles, a full core at 200k
  such entries even at 1k writes/s (18-30% at 10k). Both candidate fixes measured worse, and a
  pending-only relink would not reach weight-0 pinning. Residue that is real and documented:
  under `executor(Runnable::run)` the cost is linear per pending entry, so a burst is quadratic.
  On JDK 25 and later at a common-pool parallelism of 1 (one or two CPUs) the default executor is
  that case: a load completes on the pool's only worker, which runs the maintenance it just queued
  before the next load. Measured there (JDK 25, two CPUs), 100,000 unanswered loads made an
  unrelated miss wait 19.2s against 0.4s in a size-bounded cache, and a lookup 32.3s against 0.25s
  in an expiring cache whose loads returned null; with lookups continuing at 5,000-10,000/s
  afterwards, none was answered in 20s while the pool's queue grew. JDK 24 and earlier give each
  load a thread, so maintenance coalesces (3.4s for the same burst on 17). Accepted on the
  joining-loader entry's terms: the default stays the common pool, and a one-worker setup that takes
  such bursts needs its own executor. The window walk's measured fix, a set-aside queue state that
  unlinks an in-flight node when a scan passes it and relinks it on completion (visits from 2.24G to
  about 200k), adds a fourth queue type, changes four write-path sites and enqueues an `UpdateTask`
  for every write over a weight-0 entry. The expiration deques have no queue-type bits for it, and a
  per-cycle budget brings back #1954's head-of-line delay. Keeping in-flight loads out of the policy
  deques until they complete would remove both walks and #1954's blocking; that is a design change,
  not a repair of either scan.
- Recursive and nested maintenance in `afterWrite`.
- Maintenance that a read inside a computation or eviction listener runs inline on a caller-runs
  executor, and the corruption or deadlock that follows; see
  [ConcurrentHashMap Constraints](design-decisions.md#concurrenthashmap-constraints).
- Expired entries persisting in an idle cache.
- `FrequencySketch.reset()` sweeping under `evictionLock`. Chunking mixes counter ages.
  C2 can vectorize the full pass including the correction. Revisit on evidence of
  [reset pauses](design-decisions.md#eviction) reaching callers on the target JVM.
- `FrequencySketch.reset()`'s signed-shift quirk at extreme `maximumSize`, and
  `ensureCapacity` keeping a stale large `sampleSize` after a `setMaximum` shrink.
- `FrequencySketch` table/blockShift race via the `Policy` API. It is entirely under
  `evictionLock`: single-writer under one lock cannot race, and escalating it is a false
  positive.
- Transient negative `weightedSize`, and transient negative `policyWeight` over-shifting the
  climb transfer quotas or region caps. Convergence is via the telescoping sum; verify that
  instead. Confirming at a negative window can leave an anchor held but unplanted under its
  sentinel test. This lies outside the fuzzer's bounded geometry; no distinct harmful adaptation
  consequence was established, so the flag pairing alone does not justify a policy change.
- `DENSITY_EPSILON` attenuating proportional steering at extreme weight maxima. Production
  consumers use the verdict's sign; `steeringError()` contains no epsilon. Floating-point
  rounding can tie sufficiently close densities, but no harmful reachable tie was established.
- The reactive tier's window standing still once its step decays below one entry, so a gradual
  shift with no 5pp sample-to-sample change is never followed. The freeze can land at either
  bound: a source that never lets the sampled rate fall sends a 513-4,096 cache to its one-entry
  floor, where commands it cannot apply still decay the step, and the cache then reads as its
  static 1% start (15 points under LRU on a session construct). Accepted: bounded below by that
  start, it needs one source holding a monotone rate for about 240 samples, it is rare on real
  traces, and the measured repairs cost more than they recover (`hill-climber.md` §5, *Re-exploring
  a decayed step* and *Repairing the reactive law*).
- Weight=0 entries are a user-facing pinning feature.
- In-flight async entries are uncounted by any bound (weight 0 plus `ASYNC_EXPIRY`).
- In-flight async loads counting toward a weighted cache's sketch size. `AddTask` sizes a weighted
  cache's sketch from `data.mappingCount()`, which includes pending loads at weight 0, so 2,000 of
  them beside 50 resident entries stretch the aging period from 2,560 to 20,500 additions (a
  drifting-popularity repro fell from 0.52 to 0.385). It needs `maximumWeight` on an async cache
  with pending loads near twice the resident entries, held for thousands of requests, and the
  first `AddTask` after they complete restores the period. Counting only weighed entries needs a
  new generated counter and a change to `makeDead`'s weight accounting.
- The eviction-listener same-key mutation "corrupting or silently losing the write".
- A loader that joins a default-executor `CompletableFuture` deadlocking with maintenance on JDK 25
  and later at a common-pool parallelism of 1, the default on one or two CPUs. Through JDK 24,
  `CompletableFuture` replaced a common pool below parallelism 2 with a thread per task, including
  an explicit `commonPool()` argument; from 25 it uses the single worker (JDK-8319447; JDK-8360593
  was closed Won't Fix). Maintenance, notifications, async loads and the application's default
  futures then share that worker, so a loader that joins its own `supplyAsync` inside `compute`
  waits for a task queued behind maintenance, which holds `evictionLock` and waits for the loader's
  bin. A copy of the maintenance task that finds a thread already waiting for the lock returns
  rather than park, but one that finds the lock held and not yet awaited parks, so a blocked cache
  can occupy two workers: the whole pool at parallelism 2 (3 CPUs), where a loader that joins a
  pool stage can stall it the same way. Blocking async loads also run one at a time. Not ours to
  control: a loader that blocks a pooled thread is the application's problem, and one that must
  wait belongs on a virtual thread or a dedicated executor. The default executor stays the common
  pool until virtual threads are preemptive (#1898).

**Buffers and queues**

- `MpscGrowableArrayQueue.resize` stranding the odd producer-index marker on a non-OOME
  throw. It is a shaded JCTools port and is not wrap-safe; upstream master is identical. It
  needs 2^62 offers on one never-reset queue, millennia at 10-20M put/sec. Do not harden it:
  `(pIndex - cIndex) < bufferCapacity` does not suffice because `producerLimit` stores the
  same wrapping sum, and rolling the index back strands the consumer, which is worse.
- `StripedBuffer.offer` treating `FULL` as success and expanding only on `FAILED`. A failed
  CAS is a contention hint and may be spurious; a full buffer means the drain is behind, which
  striping does not fix. The `FULL` return is the signal that tells `afterRead` to drain.
- Replacing the read buffer's weak CAS solely because it can fail spuriously. No correctness
  failure or material cost was established; stronger CAS needs a measured benefit, not an
  assumption that its cost is identical on every architecture.
- A producer spinning on another producer's write-queue resize, including from an inline removal
  listener holding `evictionLock`. The resizer needs no cache lock and clears the marker before
  scheduling maintenance, so this is an owner-progress stall, not a lock cycle. Growth ends at
  maximum capacity; `onSpinWait()` would retain the dependency and has no demonstrated benefit.
- A thread's starting stripe never moving. `ThreadLocalRandom.getProbe`/`advanceProbe` are
  package-private to `java.util.concurrent`, so the permanent-move search is unavailable.
  The only alternative is a `ThreadLocal` on the read hot path.
- `BoundedBuffer.RingBuffer` stripes unusable during a producer stall, and
  `drainTo` leaving the slot nulled before `consumer.accept` stalls `readCounter` on a
  consumer throw.
- `StripedBuffer.expandOrRetry` attaching a stripe with a plain array store while the `RingBuffer`
  constructor stores its write counter plainly. A producer racing the attach can step that counter
  back and drop a bounded number of read records on the stripe until it passes the read counter;
  the drain does not spin and producers do not block, so the cost is the lossy read buffer's.
- Neither write-buffer consumer waiting for a producer's publication (`relaxedPoll`). The
  task is not lost: `scheduleAfterWrite` runs after `offer` returns and re-arms. Where a
  weak-memory interleaving defeats that re-arm (the IDLE strand below), the task waits in the
  buffer for the next write, `cleanUp`, or a read that reports `FULL`.
- `clear()`'s write-buffer drain loop being unbounded under `evictionLock`. It limits itself:
  every iteration applies a pending write, producers slower than the drain let the buffer empty,
  and faster ones fill it, when `afterWrite`'s inline assist blocks each of them on the lock that
  `clear()` holds. Thirteen writers making about 2.4 million puts left `clear()` returning in 30 to
  90 ms. Its `AddTask`s can accumulate sample observations without `climb`, so sample counters
  have no all-history bound; no practical long-counter overflow or impact was established.
- The write buffer's backpressure is a capacity limit, not a CAS.
- Reads polling the reference queues, in place of the random trigger of `Buffer.sampled()`. While
  references are waiting, every reader contends on the queue's lock, and what a reader polls
  needs a second queue to reach the thread that holds `evictionLock`. A prototype lost collected
  interner keys in that handoff, evicted outside the `REFERENCE_THRESHOLD` budget, and left the
  expired entries of an `expireAfterWrite` cache in place while its reference queues were empty.

**Timing and arithmetic**

- `EXPIRE_TOLERANCE` (1s) inexactness. Expiration is a maximum lifetime, not a minimum hold
  time; entries may expire up to 1s early from timestamp tolerance. Applies to `writeTime` reorder
  decisions and read-path `accessTime` and `variableTime` updates; the tolerance never skips a
  read that shortens the variable deadline, so it never makes an entry expire late. Read-extension's
  accepted over-stay, and a concurrent update restoring the deadline a read shortened, are separate
  races described in [expiration](design-decisions.md#expiration).
- A writer CAS on the variable deadline, or a reader retry after a failed extension, to keep a
  read's shorter deadline across a concurrent update or replacement: a CAS in every update of a live
  variable-expiry entry for an over-stay bounded by a deadline the entry was given. See
  [expiration](design-decisions.md#expiration).
- The fixed and refresh `ageOf` accessors returning empty for a present entry whose timestamp a
  concurrent read or write moved past the query's clock, while `getEntryIfPresentQuietly` and
  the ordered snapshots clamp that negative age to 0 and report the entry. Both are deliberate
  ("hide incomplete mappings from policy metadata queries"; `ageOf_negative`): the accessor
  answers for its own instant, where that stamp is not yet visible, as it does for a pending
  mapping, and the entry view reports a present entry with its full duration.
- Expiration eviction capped at `EXPIRATION_THRESHOLD` (1000) per cycle, re-armed via
  `PROCESSING_TO_REQUIRED`. The wheel finishes the bucket in progress, so a cycle can exceed the
  cap by that bucket's population, and then rewinds `nanos`, so a `schedule` inside that window
  measures against a behind clock. The budget counts only evictions, never the cascade, and a
  cascade cap must not reuse the rewind (it livelocks). The overshoot counts synchronous
  `evictionListener` calls too, each under `evictionLock`. A strict bound needs a sweep position
  held across advances, and stopping only while the advance has rescheduled nothing still flushes
  a mixed bucket whole. The current tick's bucket is counted although a rewind on its account
  repeats while 1,000 come due there per cycle; leaving it out lengthened the idle drain's worst
  cycle. From 9 CPUs a cycle can apply more inserts than the cap expires; only a
  listener, insert rate, or executor that cannot keep up sustains that, and a cap sized from the
  write buffer bounds the backlog only by slowing the writers. See
  [Expiration](design-decisions.md#expiration).
- Each maintenance cycle polls each reference queue up to `REFERENCE_THRESHOLD + 1` (1,001)
  times, including stale references. This bounds the work per lock hold. A backlog can still
  monopolize the non-fair lock across cycles.
- `nanoTime` overflow at ~73 years.
- `TimerWheel.advance` returning delta=0 within a tick. The rebased `-1 -> 0` crossing is a
  tick boundary and returns 1; see [TimerWheel](design-decisions.md#timerwheel).
- A dropped read-buffer offer deferring a variable-expiry reschedule. A read that shortens the
  duration CASes `variableTime` but leaves the node in its previous deadline's bucket, so the
  entry stays resident and unreadable until that bucket is swept (measured: 3574s against a 3s
  request, with a `Scheduler` arming 3569s out). Bounded by the previous deadline, so it never
  extends an entry's life; see [TimerWheel](design-decisions.md#timerwheel).
- A dropped read-buffer reorder leaving a live `expireAfterAccess` head in front of expired entries.
  The access-order scan moves only a head that holds the async sentinel, so the entries behind a
  head whose reorder was lost wait for that head's next recorded read or its own expiry. A read
  pattern that loses the same reorders on every pass (a bulk or burst read of more than a stripe's
  16 entries per thread between drains, repeated within the duration) keeps those heads stamped
  and unmoved, so without a maximum size the retention grows at the insert rate: 60,440 held
  against 6,100 readable after 40 s, for a client polling 48 sessions every 2.5 s alongside a login
  every 0.5 ms. A maximum size, the usual runaway threshold for sessions, bounds it. The timer
  wheel sweeps by bucket and has no such stop, so variable expiration is the answer when stricter
  reaping matters; see [TimerWheel](design-decisions.md#timerwheel). The write-order deque has the
  same face: a write time kept by the tolerance plus a weight change's `UpdateTask` reorder can
  leave an expired node behind a live head until that head expires, under the tolerance.
- Moving a live access-order head that is fresher than the tail, as the write-order scan does. The
  access-order deques are also the eviction order, and transfers into a region's tail and the
  tolerance leave them out of access-time order, so the comparison relinked live entries with
  nothing expired. On a Zipf(0.9) read-through of 30,000 keys over 3,000 entries the hit rate was
  60.3% with it and 66.1% without on 2 CPUs (3.7 pp lower on 14), most of it in protected, and an
  adversarial order walked 425-1,785 us per lookup. It released a lost reorder only when nothing
  fresher had reached the tail, so it never released the repeated pattern above. Two repairs for
  that pattern were also rejected: a per-entry marker on a lost offer (a timestamp bit, CAS, and a
  new buffer result), and moving a head stamped since its deque's previous scan, which also moves
  a head whose recorded reorder is still pending, so the LRU would follow drain timing, and which
  needs a clock read per key in `getAllPresent`.
- `Pacer.calculateSchedule`'s 0L sentinel collision.
- `Pacer.schedule`'s reschedule arm must call `cancel()`, not `future.cancel(...)`: the
  immediate-scheduler recursion guard is `future == null && nextFireTime != 0L` and only
  `cancel()` reaches it. Do not simplify it back. For a custom scheduler executing through an
  inline executor, recursion must terminate; autonomous rearming of a deadline discovered inside
  that callback is not guaranteed. This includes a scheduler that honors the requested delay.
  Later independent scheduling can recover; synchronous scheduling is not itself a contract violation.
- `Pacer` skipping its re-arm when the scheduler fires before the cache ticker reaches
  `nextFireTime`. The executing future still appears pending, so maintenance waits for the next
  operation. `systemScheduler()` completes its future before submitting the task, so this needs a
  scheduler whose future can still be pending while the task runs, such as
  `forScheduledExecutorService`. A one-second-granularity ticker reproduces; `systemTicker` and a
  one-millisecond cached clock did not in 20 trials each. Tickers are expected to advance between
  reads; a cheap clock can increment per read and resynchronise periodically. The `fired` flag was
  declined for this coarse-clock trigger, and for a monotonic `Ticker` that runs slower than the
  scheduler's clock, whose lag grows with the delay: `Caffeine.ticker` states a testing intent,
  the default pairs two `System.nanoTime` clocks, scheduling is best-effort, and the loss ends
  at the next cache operation.
- `Pacer` self-poison ordering (`nextFireTime` committed before `scheduler.schedule()`).
  User schedulers get `GuardedScheduler`'s no-throw/no-null guarantee; built-ins satisfy it
  directly. Do not add a catch for an unreachable synchronous scheduler failure.
- `forScheduledExecutorService` allowing a standalone shutdown-race rejection to escape. Its
  factory description states the task-drop policy, not blanket exception suppression;
  `guardedScheduler` supplies that guarantee and configured caches already use it. The shutdown
  precheck avoids log noise during orderly shutdown (#1449), without making submission atomic.
- A nested wheel sweep transiently cancelling the pacer while a bucket is detached. The normal
  outer pass recomputes scheduling, and listener/counter exceptions cannot bypass that step because
  they are caught. No supported escaping callback was established; broken keys, hostile futures
  and JVM failures remain within the standing exception exclusions.
- `TimerWheel.Traverser` detecting concurrent modification via `nanos` rather than a
  `modCount`, unlike the deque-backed `Policy` families. The "spins forever holding
  `evictionLock`" consequence is a frozen-ticker artifact: `advance()` sets
  `nanos = currentTimeNanos` unconditionally, so under `systemTicker` a re-entrant operation
  reaching maintenance throws CME. Two do not: `clear()`, whose result is a truncated snapshot,
  and one whose maintenance cycle exhausts the expiration budget, since the rewind restores the
  `nanos` the traverser captured. That second route need not truncate: when the write that reached
  maintenance rescheduled the node the traverser returned last, as a per-element `setExpiresAfter`
  does, the walk follows it into its new bucket and yields that bucket again on every
  budget-exhausting cycle, throwing CME on the first cycle that leaves budget unused. Measured on
  the system ticker and common pool, with a mapping function calling `setExpiresAfter` per element
  and 6,000 entries due: 12,294 elements over 2,049 distinct keys (the write buffer's capacity plus
  one), each six times (the backlog over the 1,000-entry expiration budget), then CME. That was
  measured while the budget stopped within a bucket; buckets are now flushed whole, so the
  budget-exhausting cycles number at most the buckets holding the backlog, plus those in which
  1,000 come due in the current tick's bucket. Both results
  fall within the best-effort view the `Policy` snapshot entry under *Views, iteration, and the Map
  contract* accepts, for a computation `Policy` already documents as throwing CME when it
  detectably writes an entry.
- `TimerWheel.expire()`'s catch block holding a stale `prev` pointer.
- A fixed expiry of about 146 years or more freezing the JDK's shared delay queue under
  `systemScheduler()` on JDK 11 through 23. `MAXIMUM_EXPIRY` clamps only variable expiry, so
  `expireAfterWrite` or `expireAfterAccess` of `Long.MAX_VALUE` units or `ChronoUnit.FOREVER`
  hands `CompletableFuture`'s delay queue a delay near `Long.MAX_VALUE`. Before JDK 24 its
  `overflowFree` moves such a delay to `Long.MAX_VALUE` past an overdue head (JDK-8338765), so a
  short task inserted moments later compares after it by overflow and never runs; enough of them
  stop every `orTimeout`, `completeOnTimeout` and `delayedExecutor` task in the JVM. The losses
  need tens of such schedules a second, from building caches or from one cache emptying and
  refilling; on JDK 21 at 10 a second nothing was lost in 300 s. A dropped cache's pending task
  never drains in this configuration, an unbounded case of the retention
  [Pacer](design-decisions.md#pacer) accepts.
  Clamping the delay avoids the freeze (`MAXIMUM_EXPIRY` suffices, and the timer wheel's 6.5-day
  span also bounds the retention) and was declined: the configuration is extremely rare, and the
  bug is the JDK's, fixed in 24, so an affected user should move to a current JDK.
- The pacer's cancel triggering JDK-8370887 on JDK 25.0.0 to 25.0.2, where removing a task from
  the interior of the common pool's delay heap can make an earlier timer anywhere in the JVM fire
  late ([Pacer](design-decisions.md#pacer)). Keeping `delayedExecutor`'s non-removing shape on
  those builds was declined: the bug is the JDK's, fixed in 25.0.3 and 26, and a JDK 25 user
  updates for its security fixes anyway, while that shape queued every cancelled task until its
  original fire time.

**Node lifecycle and access modes**

- Opaque `accessTime` writes, including "it avoids cache-line invalidation" framings and
  hot-entry true-sharing under `expireAfterAccess`. Deliberate, to avoid contention storms.
- Drain status terminal arms that skip the CAS, and a stale opaque read settling IDLE with a
  buffered task.
- `scheduleAfterWrite`'s weak-memory IDLE strand.
- `maintenance`'s entry store overwriting a writer's `PROCESSING_TO_REQUIRED` while the drain
  passes over that writer's slot, so the exit swap settles `IDLE` with the task buffered. It is the
  executor-run maintenance task's route to the same end state and heals the same way; jcstress
  reached it on aarch64 at about two per million racing pairs, where the direct `cleanUp` route
  measured about four per ten thousand. Three unmeasured routes the JMM permits end the same way or
  milder: `scheduleDrainBuffers`' blind `PROCESSING_TO_IDLE` store erasing a `REQUIRED` that a
  writer set after the store's status read; its opaque pre-check returning on a stale processing
  status, reached from `scheduleAfterWrite`'s `REQUIRED` arm and after its `IDLE` swap; and
  `rescheduleCleanUpIfIncomplete`'s post-unlock opaque read missing a writer's `REQUIRED`, which
  stays `REQUIRED` for the next read or write. The rates are aarch64's. x86 permits the strand
  too, since TSO lets the producer's slot store drain after its status load.
- Weak key identity semantics. Historical cleared-reference aliasing was harmless to the
  interner's uniform values; cleared references now compare equal only to themselves. See
  [refresh internals](design-decisions.md#refresh-internals).
- `weakKeys()` spliterators advertising `Spliterator.DISTINCT`. `IdentityHashMap`, the class
  the `weakKeys` javadoc names as its model, does the same on key and entry and omits it on
  values. Removing it makes `distinct()` merge distinct live entries.
- Bulk `Iterable` operations collapsing equal-but-distinct keys under `weakKeys()`. Measured
  2026-09-08 on two live keys equal by `equals` but distinct by identity: `refreshAll` issues one
  load and leaves the second entry stale, `getAll` issues one load and leaves the second key
  absent, `getAllPresent` reports one of the two. None of these methods documents the type of the
  map it returns, and a `Map<K, V>` cannot hold both keys, so the collapse is undefined behaviour
  rather than a defect (Ben, 2026-09-08). A caller who needs both operates per key; `refresh(key)`
  reaches each one. The equals-based dedup in `refreshAll` is not incidental either: dropping it
  costs a second load for a key repeated in the input, on the default and direct executors alike.
  `invalidateAll(Iterable)` returns void, has no such limit, and does reach both keys. A bulk
  loader's result is a `Map` too: the asynchronous `getAll` snapshots it, rejecting as
  `Map.copyOf` would an `IdentityHashMap` holding equal-but-distinct keys under either key
  strength, so that load fails loudly while the synchronous path, which iterates without a
  snapshot, stores both.
  Loaded entries are stored as returned, as Guava's `getAll` stores them: a requested hit the
  loader also returns comes back with its pre-load value while the loaded one replaces it (or is
  evicted as oversized), and under `weakKeys()` a rebuilt key is a distinct entry, so an
  over-delivered hit is duplicated and the synchronous path's requested key misses its own load.
  Weak keys and bulk loading follow Guava's precedent rather than a model of their own (Ben,
  2026-09-16). Guava's `getAll` returns an equals-based, ordered `ImmutableMap` and dedupes by
  `equals`; Caffeine returns a `LinkedHashMap` because users asked for that ordering, an identity
  result would need an `IdentityLinkedHashMap` the JDK lacks, and neither project has had a user
  report of what weak-key users expect. Match Guava's observable behavior before proposing identity
  semantics for a bulk path; the facade's `IdentityHashMap` copy of a loader's result does that for
  the extras Guava stores.
- Weak/soft value wrappers allegedly reaching their reference queue before the bookkeeping key
  is initialized. No supported-runtime null-key dequeue or cache failure has been established;
  the abstract construction window alone does not justify a change. Reconsider on a concrete
  runtime witness. This is separate from the fixed predecessor-clear ordering issue (#1820).
- Weak-key lookups allocating a `LookupKeyReference` (24 B/op). A thread-local mutable
  wrapper pins the instance to the thread, rejected in #294 for virtual threads and
  classloader pinning. Young-gen allocation is the better trade.
- `Interner.newWeakInterner()` losing `ConcurrentHashMap`'s tree-bin ordering for `Comparable`
  elements, so interning many same-hash strings is O(n) each: 4.7 s for 16,384 against 10 ms for
  the strong interner. Guava's weak interner chains its bins and degrades for every key type, and
  no contract promises collision resistance. Comparable wrappers are not a repair: CHM orders only
  a probe and stored key of one class, and a cleared referent cannot be ordered, so later inserts
  are tie-broken around it and, once it drains, live keys sit on the wrong side of each other.
  Measured with one comparable weak class in a plain CHM, that missed live keys and inserted
  duplicate equal keys in every trial; without comparison, or without clearing, never.
- A never-completing async or refresh loader retaining weak keys and values via callback
  capture.
- `computeIfPresent`'s fast path bypassing `requireIsAlive` for value==null nodes; `getKey(K)`
  lacking expiry, value and alive filtering.
- `BoundedLocalCache.put` missing an `isAlive()` re-check after the `Expiry` callback.
- `put` and `putIfAbsent` weighing and dating a candidate node before `data.putIfAbsent`, so a
  writer that loses that race has called `Weigher.weigh` and `Expiry.expireAfterCreate` for a node
  it discards (two of each for one installed entry, where `computeIfAbsent` makes one). The node
  must be complete when that call publishes it, and neither callback promises one call per entry.
  The same placement dates a new entry from the call, so an insertion that waits on another
  thread's bin or node monitor publishes it aged by the wait; see
  [expiration](design-decisions.md#expiration).
- `BoundedLocalCache.replace(K, V, V)` calling the weigher before the oldValue check.
- `BoundedLocalCache.getIfPresent` casting the lookup `Object` to `K` for
  `tryExpireAfterRead`.
- Read-path expiry extension resurrecting an entry whose deadline the clock just crossed. A
  deadline that a write made due is not extended: the clock read before the CAS closes that case.
- A read that returns a value already reported EXPIRED, during a concurrent rewrite. Real and
  historically deferred, then repaired by the timestamps-before-value protocol. The protocol
  orders a timestamp stored by the rewriting thread; a fixed `expireAfterAccess` reader's opaque
  `accessTime` store is ordered after the value only on multi-copy-atomic hardware (x86, ARMv8),
  not on POWER, where a third reader can pair it with the superseded value. Unmeasured and not
  repaired: POWER is not a tested target.

**Refresh**

- `refreshIfNeeded` being lock-free. A stale observation can fire `asyncReload` on a
  just-retired node; the completion-path ABA guards (`currentValue == oldValue` plus
  `(node.getWriteTime() & ~1L) == writeTime`) discard the result. The rare spurious loader
  call is accepted to keep the fast path lock-free.
- The "exceptions logged and swallowed" Javadocs on `LoadingCache.refresh` and the loader
  `asyncReload` methods when producing the future throws synchronously. The notes describe the
  refresh itself, not producing its future. Preserve the Javadocs; a construction-time throw
  remains a distinct caller failure.
- The `refreshes` to `data` lock inversion deadlock.
- `LocalAsyncLoadingCache.refresh(key)` retrying without bound or backoff. Each pass rereads,
  so a retry needs the entry to change between the two probes. The exception was a completed
  future holding no value, which satisfied both probes at once and could not terminate; the
  optimistic path now treats such a mapping as absent.
- Refresh eligibility using strict `>` while expiration uses `>=`.
- Refresh discard notification using the discarded value; refresh commit failure not
  surfaced on the future; `discardRefresh`'s `containsKey` prescreen missing a CHM
  `computeIfAbsent` reservation; `discardRefresh` invalidating a newer refresh generation.
- A rejected reload notifying again for the captured old instance after its removal. Returning
  that instance offers it for retention again, so rejection disposes of the new offer. Disposal
  after a throwing user weigher/expiry aborts installation is outside the cache's responsibilities.
- A successful refresh completion discarding a successor that registered after it published the
  new value, so that successor's reload is declined and the value waits for the next refresh.
  Every bounded update of an existing entry has that overlap between publishing its value and
  releasing the registration. Releasing only the completing token also keeps successors that
  loaded the replaced value, which later refreshes then join; see
  [refresh internals](design-decisions.md#refresh-internals).
- `UnboundedLocalCache.discardRefresh` removing unconditionally. It is a light
  `ConcurrentHashMap` wrapper and CHM's `put` is pessimistic regardless, so the bounded cache's
  prescreen is not a repair to port, and a manual refresh, its only kind, holds a `refreshes` bin
  only to register; see [refresh internals](design-decisions.md#refresh-internals).
- Removing the bounded `discardRefresh`'s `containsKey` prescreen as redundant work. `remove`
  reaches CHM's `replaceNode`, which returns without locking only when the target bin is empty,
  so an absent key that collides into an occupied bin still takes the bin monitor and walks the
  chain. The lock-free probe buys that miss, and on a hit it is not wasted either, since it warms
  the bin `remove` then touches. The `RedundantCollectionOperation` suppression is deliberate.
- A same-instance refresh leaking the completed future in `refreshes`.
- A user-initiated `LocalLoadingCache.refresh` lacking the `getWriteTime() == writeTime` ABA
  guard.
- `RefreshOperation.registration` replaced by comparing `register()`'s result with a placeholder
  allocated before the compute, as the async view and `tryRefresh` do. The field tells a
  refresh's own registration from one it joins, which the placeholder's owner thread cannot, since
  a recursive refresh is returned its own thread's placeholder. The identity form allocates a
  placeholder on every coalescing call (32 bytes), against the field's retaining one owner `Thread`
  until the reload completes.
- A refresh of an expired or collected entry joining another thread's in-flight placeholder,
  including a reload whose entry expired during its prefix, instead of replacing it with a fresh
  load. The joiner shares the refresh it joined, whose commit discards a reload of a dead entry as
  it does when the entry expires after the join. Replacing it made the outcome depend on which
  side of the expiry the join landed and loaded once per refresher. Pinned by
  `LoadingCacheTest.refresh_expiredDuringReload_joinsReload` and
  `refresh_expired_coalescesWhileLoading`.
- `put()`'s insert path missing `discardRefresh`.
- `doComputeIfAbsent`'s first-load path not calling `discardRefresh` when the mapping
  function throws.
- Quiet refresh or async completion skipping the timer-wheel reschedule under variable
  expiry plus `refreshAfterWrite`. The quiet exit issues an `UpdateTask` whenever
  `exceedsWriteTimeTolerance` finds the variable deadline moved by more than the tolerance, so a
  refresh that shortens a 100 s deadline to 8 s or 56 s, or extends it to 206 s, is removed at the
  new deadline. Only a move within the tolerance skips the task, and the old bucket's sweep then
  reschedules or removes the entry.
- Refresh only triggering on access, and returning the stale value rather than the fresh one.
- Installing a reload that completes after its entry expired, or serving the expired value until it
  completes. The key would return after a caller had seen it absent, and `reload` may return the old
  value it was given (Ben, 2026-12-16); see [refresh](design-decisions.md#refresh).
- A read whose reload completes inline but outlasts the entry returning the old value and
  dropping the reload, where native Guava returns the reload, and `getAllPresent` returning a
  later key that expired during an earlier key's inline reload. Each value was live at its
  read's clock sample, so the reads stay linearizable, and the cache is ephemeral (Ben,
  2026-11-25); see [refresh](design-decisions.md#refresh).
- A computation that blocks in `CompletableFuture.join()` or `get()` on a pool worker running the
  cache's own refresh inside it. A blocked worker runs the `AsynchronousCompletionTask`s at the
  base of its queue on its own stack (`helpAsyncBlocker`, JDK 9 and later). A reload or async load
  that worker submitted earlier is one, so its completion's `compute` runs under the outer
  computation's bin lock. With both keys in one bin and a `null` reload the outer insertion is lost
  (the returned value is not mapped, and the map's count stays one high); the helped completion's
  `afterWrite` can take `evictionLock` under that bin, inverting the lock order; and two workers
  can deadlock on each other's bins. Who helps varies by release: on 11 any caller, from a
  common-pool submission queue; on 17-24 only common-pool workers; on 25.0.0 and 25.0.1 also other
  pools' workers (JDK-8369656); from 25.0.2 every pool's workers, each in its own pool. It is
  helping rather than starvation, so a larger pool does not prevent it; a virtual thread or a
  separate executor for the cache does. Not ours to fix: the trigger is a computation blocking a
  pooled thread.

**Views, iteration, and the Map contract**

- `ValuesView.remove(o)` testing the node's current value and conditionally removing the
  iterator's captured value, so a writer alternating A and B can make `remove(B)` delete a
  mapping holding A. Measured on the bounded cache, 8,254 of 710,733 explicit removals
  against a B-only control of 0. Not a defect: the predicate established the node's value was
  equivalent to what was passed, and a conditional removal against either operand means
  "remove this entry if it still holds an equivalent value". The outcome is the ordinary
  value-changed-mid-call one, and `ConcurrentHashMap` produces it too, more freely, since its
  iterator removes by key unconditionally (`replaceNode(p.key, null, null)`) where ours is
  conditional. Two consequences that look distinguishing are not: failing to remove a
  stably-present B happens under CHM and under a matched-operand variant as well. The
  per-node predicate is deliberate, from "Fix removal in identity views", which gave weak and
  soft value caches `IdentityHashMap` equivalence; do not revert it to `o.equals(value)`. The
  open direction, if this is ever revisited, is the opposite one: removing by key only, to
  match what `AbstractCollection` does for non-concurrent usage, against which CHM's
  conditional `removeIf` is the counterweight.

- Map, entry-set and entry-object equality disagreeing under `weakValues()`/`softValues()`.
  The value-bearing queries are identity-based and `equals`/`hashCode`/emitted entries are
  `equals`-based, so `entrySet().equals` is false one way and true the other while `equals` is
  true both ways. Guava's `weakValues()` cache reproduces the row exactly, and `IdentityHashMap`
  buys coherence only by being asymmetric against a `HashMap` instead. Identity belongs to
  one-sided queries and never to a bilateral contract; see
  [iteration](design-decisions.md#iteration).

- `clear()` attributing `EXPLICIT` where `invalidateAll(keys)` attributes `EXPIRED` for an entry
  crossing its deadline during the sweep. The captured clock amortizes the ticker call under the
  eviction lock, and the straggler fallback reads per key anyway, so the same `clear()` reported 5
  `EXPLICIT` then 199,995 `EXPIRED` under a concurrent writer; see
  [expiration](design-decisions.md#expiration).
- `getAllPresent` and `containsValue` using one scan-wide `now` for every element's expiry
  check. This covers bounded single calls whose staleness window is the call. It does **not**
  extend to a user-paced traversal (an iterator or spliterator), where a slow terminal
  operation makes the window unbounded and `EntryIterator.hasNext()` reads per element.
- `AsMapView.KeySet.remove(k)`, `removeAll`, `removeIf` and `retainAll` bypassing the
  block-on-in-flight contract.
- The synchronous cache's `keySet().removeAll(Set)` skipping a key being loaded, refreshed while
  absent, or reloaded while expired, when the set is larger than the cache: the walk sees only
  mappings, so the load stores its value after the purge, while `removeAll(List)` and
  `invalidateAll(keys)` wait for or discard it. Undefined, as `invalidate` documents for an entry
  being loaded; `ConcurrentHashMap.keySet().removeAll` takes the same shortcut by table length, and
  the size-dependent asymmetry is the one accepted for the async view's `entrySet().removeAll`.
- View bulk-removal infinite-looping with a write-back removal listener.
- `clear()` / `invalidateAll()` preserving nodes recreated after its snapshot. Identity-checked
  removal targets the captured node and avoids reprocessing listener write-backs (#872).
  The by-key straggler pass and `invalidateAll(keys)` can remove newer mappings; these operations
  need not remove the same generation during concurrent writes.
- A prefetched iterator cursor returning an entry a fresh traversal skips.
- `ConcurrentMap.getOrDefault` not being overridden; the inherited default performs one `get` call.
- `ConcurrentMap.remove(k, null)` returning false rather than throwing NPE.
- `entrySet().add` throwing UOE rather than putting through. It matches
  `ConcurrentSkipListMap` and pre-v8 CHM; CHM's put-through violates `Set.add` by returning
  false yet replacing.
- Lazily created views (`AsyncCache.asMap()` and `synchronous()`, the synchronous view's `asMap()`,
  the Guava facade's `asMap()`) stored without synchronization, so racing first callers can
  receive distinct, equivalent instances (1 to 6 trials in 50,000). `ConcurrentHashMap.keySet()`
  and Guava's cache `keySet()` publish the same way; Guava's `asMap()` is the cache itself.
  Capture each lazy holder once and return that local or the newly created instance. Final-field
  initialization protects a view's backing state, but does not make repeated plain holder reads
  coherent; a second read could return null after the check observed a peer's initialized view.
- The access-reset javadoc ("reset by all cache read and write operations") not naming
  `containsKey`, `containsValue`, `forEach`, or a conditional `replace(k, old, new)` or
  `remove(k, v)` whose value does not match. A cache read means get-style access, as its get and
  put examples show: an operation records an access when it returns the entry's value, as
  `putIfAbsent` on a present key does, or writes it. Membership checks, traversal, and a failed
  conditional write do neither and stay quiet by design. Guava records a read on a mismatched
  `replace` but not on a mismatched `remove`. Enumerating the exceptions across the four javadocs
  was declined. Pins: `ExpireAfterAccessTest.replaceConditionally_wrongOldValue` and
  `removeConditionally_wrongValue`.
- Every `Policy` map overload (`coldest`/`hottest`, their weighted forms, `oldest`/`youngest`)
  collapsing equal-but-distinct weak keys. The collecting `LinkedHashMap.put` keeps the first
  key instance with the later key's value, a pair the cache does not hold, and the limit or
  weight budget counts both, so the map can come back short. The `Map` cannot hold both keys,
  so which pair survives is the same undefined collapse; the `Stream` overloads return all.
- `Policy` snapshots pairing a value with a weight from another moment. The snapshot reports the
  policy's weight under `evictionLock` while writers publish values under the node's monitor, so
  a concurrent update can hand `coldestWeighted`/`hottestWeighted` a stale weight, and the
  expiration timestamps are read after the value. It is a best-effort view of what the policy
  sees, which also omits an entry whose `AddTask` is still in the write buffer when the
  snapshot's maintenance pass ends; synchronizing every node to pair them was declined.
  The same replay can hold a weight no entry has, which the snapshot clamps into the `int` range: a
  negative transient reads as 0, and an over-count such as `2W - w` stays within this ruling.
- `expireAfterAccess().oldest()` misordering an evicting cache's entries. The snapshot merges the
  window, probation and protected deques by access time, but probation receives window victims and
  protected demotions out of access order, and a pending async entry's `ASYNC_EXPIRY` access time
  holds back the rest of its deque until the others are exhausted, after which the entry is
  filtered out. The order is the policy's best guess; each entry is still listed once.
- Message-less `requireArgument` on public API.

**Notifications**

- `notifyEviction` to `discardRefresh` ordering, and an exception during user
  `equals`/`hashCode`.
- The unbounded cache notifying with the caller's key instance, losing the notification when a
  cross-type equal key reaches a typed listener. `ConcurrentHashMap` never returns a stored key,
  and recovering it needs a scan or a per-entry node; see
  [CHM constraints](design-decisions.md#concurrenthashmap-constraints).
- `AsyncRemovalListener` notification on executor rejection.
- A `removalListener` slower than the eviction rate on an unbounded executor queueing one task per
  notification, each holding its key and value. Delivery is asynchronous on the executor the user
  chose: a bounded executor with `CallerRunsPolicy` gives backpressure, and `evictionListener` is
  the synchronous alternative. Bounding it inside the cache runs listeners under `evictionLock`,
  which deadlocked an ordinary application; *Performance* keeps the per-notification task.
- `LocalCache.notifyOnReplace` dropped when both old and new are async futures and the old
  completed exceptionally.
- A same-instance write over an expired entry notifying `EXPIRED` for the value it reinstalls. The
  mapping expired, and maintenance reaping it before the write delivers the same notification, so
  suppressing it would only make the notification depend on timing. `notifyOnReplace`'s identity
  check is for replacing a live value, which removes nothing, and on `compute` and
  `computeIfAbsent` the eviction listener runs before the function returns its value.
- Historical `afterWrite` inline-fallback loss when maintenance throws. The repair runs
  the write's own task in `maintenance`'s `finally`; buffered work remains deferred.
- `RemovalCause.EXPLICIT` and `REPLACED` saying "by the user" while an automatic refresh notifies
  both (`REPLACED` for a reloaded value, `EXPLICIT` for a `null` reload that removes the entry).
  "By the user" separates the two non-eviction causes from the eviction ones, and
  `Caffeine#refreshAfterWrite` delegates its semantics to `LoadingCache#refresh`, which both lists
  name; Guava's identical wording describes its identical refresh. Naming `refreshAfterWrite` in
  either javadoc was declined.
- Under the value-objects preview (JEP 401), `put`, `putIfAbsent`, `putAll` or
  `VarExpiration.put` over an expired or collected weak- or soft-value entry announcing the
  eviction twice. The eviction listener runs before `setValue`, whose new reference throws
  `IdentityException` for a value object, and nothing commits the eviction, so the next
  maintenance announces it again. `compute` and `get(key, fn)` catch, commit and rethrow around
  the same call. Deferred until the feature leaves preview (#1997); the likely shape is an
  `Objects.requireIdentity` precondition before any notification, as `WeakHashMap` does for its
  keys.

---

## Async

- In-flight entries uncounted by any bound; async sync-view `size()` vs `containsKey()`
  divergence; `size()` counting stale or in-flight entries.
- Async sync-view quiet-read divergences generally, and its key-set and iterator removals
  discarding an in-flight value without waiting for it. The conditional `remove(k,v)` (unless `v`
  is null), `replace` and the computes do wait, outside the atomic remap; see
  [async synchronous view](design-decisions.md#async-synchronous-view).
- An async value staying readable past `expireAfterWrite` or its `Expiry`'s creation by the run
  time of the synchronous stages that callers attached to its future, and then living a full
  lifetime. The finalizer is the future's oldest dependent and runs last. Starting the lifetime
  at the first read and finalizing from a cache-owned completion were both declined (Ben,
  2026-11-26); see [async synchronous view](design-decisions.md#async-synchronous-view).
- `AsyncAsMapView.computeIfAbsent` stats diverging from `AsyncCache.get`.
- `AsyncBulkCompleter.fillProxies` using 3-arg `replace` while `handleCompletion` uses the
  4-arg form with `shouldDiscardRefresh=false`.
- `AsyncBulkCompleter.fillProxies`'s `obtrudeValue` overriding a caller's `cancel()`, `orTimeout`,
  `completeOnTimeout` or `complete` on a shared proxy future. Letting the first completion win was
  declined (Ben, 2026-12-09).
- A caller's `completeOnTimeout` on a single-key load's shared future becoming the cached value, or
  its `orTimeout` discarding the load (Ben, 2026-12-09). The future is the loader's result; see
  [async put re-registration](design-decisions.md#async-put-re-registration).
- `fillProxies` keeping the variable deadline that a caller's `put` gave a bulk proxy it completed
  early, so the loaded value skips its own `expireAfterCreate` (Ben, 2026-12-09); see
  [async put re-registration](design-decisions.md#async-put-re-registration).
- An old successful finalizer moving a same-future reinsertion's fixed access and write times to
  its own time. Reinsertion is not a new owner, and generation tracking is declined.
- `AsyncBulkCompleter` double-evaluating a lazy bulk-load result.
- `LocalAsyncCache.put(k, null-future)` calling unconditional `cache().remove(key)`.
- `AsyncCache.asMap().entrySet()`'s `WriteThroughEntry.setValue(incompleteFuture)`
  divergence, and `WriteThroughEntry.setValue` not being fully atomic.
- Async load-failure WARNING not unwrapping `CompletionException` before the
  `instanceof Timeout/Cancellation` suppression check.
- General containment for `getAll` setup failures caused by a throwing `Ticker` or broken key
  equality: cleanup can fail on the same component. Setup does settle its earlier proxies when
  a later read-expiry callback throws, because conditional removal does not invoke that callback.
  This limited cleanup does not establish recovery from broken clocks, keys, or cleanup itself.
- Async `put(k, future)` completion-handler registration not being contained. For any
  spec-abiding `CompletableFuture`, `whenComplete` never throws at the registration site.
- A failing async finalizer removing a later reinsertion of the same completed future.
  Cleanup is conditional on the future object, not an insertion generation; a distinct
  successor is preserved. See [async re-registration](design-decisions.md#async-put-re-registration).
- A `loadAll` returning a map with null keys or values causing a partial commit, and null
  loader maps giving inconsistent diagnostics across `getAll` paths.
  `NullMapCompletionException` is an internal marker translated to
  `NullPointerException("null map")`; the sync path's JEP 358 helpful NPE names the variable.
  Preserve `LoadingCache.getAll`'s existing exception wording; adding a partial-commit
  qualification was declined.
- `loadAll` retaining the caller's mutable `Set` across the async boundary.
- A dropped or hung async load leaving a permanent in-flight mapping. Cancelling a per-key
  load's future removes its mapping; a cancelled bulk proxy stays mapped until the bulk loader's
  own future completes (see design-decisions, *Async Put Re-registration*), so a hung bulk load
  is released by completing that future or by `invalidate`.
- `synchronous().refresh(k)` on an absent key returning a write that completed between its
  absence check and its load, without calling the loader. A refresh of an absent key is a
  `get(key)`, which adopts the mapping it finds, and a load in that race could equally have been
  discarded by the write.
- An overlapping refresh adopting an older failed future while its original caller is still
  registering the absent-key load. Conditional registry cleanup preserves newer cached mappings
  and distinct refresh tokens; refresh does not promise the newest cached future or an immediate
  retry. Cleanup runs when the original invocation resumes; this is not permanent token poisoning.
- A `synchronous().refresh(k)` joining an absent-key refresh's load that a write superseded, even
  when it begins after the write returns, because the optimistic path registers the load after
  inserting it (design-decisions, *Refresh Internals*). The load is never installed, and completing
  releases its registration. Refresh has been a best effort since it became a non-blocking write
  (#56, #69: computed under its hash bin, it blocked other writes and deadlocked). Its invariant is
  that a superseded value is never installed; the future signals completion without an ordering
  promise, and `refresh` returns an existing future while another load of the key is in flight.
  Registering under the entry's lock closes the window but takes the data bin a second time, waiting
  behind any slow computation of a key that shares it. A strict reload uses `Map.compute`.
- Overlapping `getAll` calls sharing a per-key proxy and its failure or omitted result. Each loader
  owns only the proxies it installed; aggregates retain shared futures even after cache removal.
  A caller that owns additional missing keys records its own bulk load, not another load for the
  shared keys. Outcome sharing is the accepted coalescing policy, not a bulk-atomicity guarantee.
- The synchronous view's `asMap()` being equal to no other map while a load is in flight, and a
  `ConcurrentHashMap` or an unbounded cache comparing equal to it in one direction only. See
  [iteration](design-decisions.md#iteration).
- `synchronous()`'s javadoc that a modification to a loading mapping blocks, while `Cache.put`,
  `invalidate`, `invalidateAll`, `asMap().clear()` and key-set removals return at once: they
  return nothing that needs the loaded value. `asMap().put` and `remove(k)` store first and then
  wait for the displaced value they return; the wait is `join`'s, uninterruptible with the
  interrupt status kept, and a load that fails during it yields null. `WriteThroughEntry.setValue`
  waits the same way although it returns the traversal-time value, which the blanket blocking
  sentence permits.
  Callers occupying every worker of the load executor while waiting create thread starvation,
  even when the executor accepts and queues tasks correctly. That application dependency is
  covered by the executor-responsibility rule; the synchronous view promises no independent
  progress or finite wait for the load.
- `AsyncCache.synchronous().get(k, fn)` and `getAll(keys, fn)` running the function on the cache
  executor through `supplyAsync` (or on the caller when a blocked common-pool worker helps with
  its own task), so it can see none, its own, or another task's leftover thread-bound state, and
  interrupt status the function sets stays on that thread; the same view's
  `asMap().computeIfAbsent` runs it on the caller. The `AsyncLoadingCache` view's loads are
  documented to run on the executor through `CacheLoader.asyncLoad`.
- The synchronous view logging a failed load at WARNING that it also throws to the caller.
  Async load failures are logged because a future may go unobserved; the view reuses that
  completion, and the logger can be configured to drop it.
- `synchronous().get(k)`, `get(k, fn)` and `getAll` waiting on a load in flight without responding
  to interruption, the interrupt status kept. A synchronous cache's caller waits the same way at the
  bin lock for another thread's load, as Guava's does; only a thread running an interruptible
  loader returns early.
- `asMap().putIfAbsent` and `computeIfAbsent` returning an existing value without read expiry when
  they waited on a load or found the value after their first lookup missed. See
  [async synchronous view](design-decisions.md#async-synchronous-view).
- Adding a second lookup to avoid the `AsyncCache.get(K, Function)` adapter. Both overloads
  share one initial lookup in `getIfPresentForLoad`. Construct the adapter only on a miss
  before calling `doGet`. With the adapter ahead of the lookup, C2 eliminated its allocation
  only while the profile held no miss, and retained 16 bytes on every hit after one miss in
  100,000 calls. Keep argument validation before the lookup and leave miss accounting to the
  atomic computation.
- `synchronous().get(k, fn)` surfacing the cause of a `CompletionException` that the function threw
  itself, where the synchronous cache rethrows it unchanged. `supplyAsync` stores a thrown
  `CompletionException` as the wrapper it would otherwise add, so `resolve` cannot tell them apart.
  The view rethrows a `RuntimeException` or `Error` cause and otherwise retains the wrapper;
  a user-supplied wrapper therefore does not preserve its identity or exception category.

---

## jcache

Read `jsr107-conformance.md`'s topic sections with this section.

- **The 1.0 PDF is not authoritative.** The 1.1 and 1.1.1 maintenance releases revised
  normative behaviour without regenerating the formal PDF. Cross-check the 1.1.1 API javadoc
  before treating a 1.0 sentence as load-bearing; the specification's revision history records
  no 1.1 behaviour change. Confirmed relaxations: the `getCacheNames` iterator's ISE on
  modification removed; `getCache(String)` typed-cache IAE removed; the iterator EXPIRED firing
  requirement removed. Loader exception wrapping was not relaxed: the 1.1.1
  `CacheLoaderException` javadoc still requires it, and the TCK asserts it for `get` and `loadAll`.
- A listener, filter, loader, writer or other configured factory whose `create()` calls back into
  the caching API while the adapter holds a monitor or a registry computation: `getCache` or
  `createCache` on the same manager, or `CachingProvider.getCacheManager`. That is the standing
  principle's constructed trigger whatever the outcome: a deadlock against destroy or close, a
  loud `Recursive update`, or, when the nested insert resizes the registry under the outer
  computation's bin, a silently corrupted registry that loses a cache or holds two for one name.
  Moving construction out of the registry's mapping function was not proposed.
- Operations racing `close()`. The spec explicitly permits a closed cache to retain
  contents, governs only *future* use, and punts concurrent behaviour to implementation
  dependent. Local in-memory means no OS resource leaks.
- `EventDispatcher` starting a thread per event on JDK 11 to 24 when the common pool has one
  worker (one or two CPUs; 19,001 thread starts for 19,000 evictions on JDK 17). There every
  `CompletableFuture` async stage replaces that pool with a thread per task, so the whole
  application pays it, and JDK 25 removed it. Wrapping the pool as `executor::execute` would
  dispatch on the one worker as core does; declined, since the behaviour is the JDK's and users
  can upgrade (Ben, 2026-11-26). See the Core entry on a loader that joins a default-executor
  future.
- Manager close and `destroyCache` holding the manager's monitor while a child clears and closes, so
  a callback that creates a cache then, including a `getCache` that lazily instantiates an
  externally defined one, waits on the monitor and deadlocks if its computation holds a bin the
  clear needs. Creation must serialize with close, and creating a cache from a callback is the
  lifecycle-reentry boundary below. An ordinary lookup of a registered name, or of one with no
  external definition, takes no monitor.
- `CacheProxy.close()` calling `executor.shutdown()` and `tryClose`. Spec-silent rather than
  spec-required; defensible as a cache-owned resource.
- A jcache proxy "leaking" when abandoned without `close()`.
- Lifecycle-changing reentry from a user resource's `close()`, including creating another
  cache while its manager closes or reentering provider lifecycle under manager close. These
  user-created shutdown dependencies fall under the callback-trigger boundary; this does not
  classify an ordinary CompletionListener manager lookup as invalid.
- `CacheFactory` construction orphaning an owned executor, expiry, writer, loader or
  listeners when a later config validation throws. The trigger is a config error plus a user
  factory creating an owned resource. The centralize-ownership refactor was built, verified
  green, and discarded.
- The JMX `ObjectName` sanitize collision (`a:b` and `a=b` both to `a.b`). Inherent to any
  lossy sanitize and matches the RI. Never switch to `ObjectName.quote()`: the TCK's
  `TestSupport.calculateObjectName` hardcodes the unquoted RI-style format and looks the
  MBean up by it, so quoting fails the TCK.
- OSGi TCCL swap missing on `destroyCache` and `close`.
- `putNoCopyOrAwait` copying the value under the CHM bin lock, and lazy-expire
  `recordEvictions` drift.
- `CacheManagerImpl.getCache(String)` not throwing IAE for typed caches (relaxed in 1.1.1),
  and `getCacheNames()`'s iterator throwing UOE rather than ISE on `remove()` (relaxed).
- `LoadingCacheProxy.getAll` skipping access-expiry on loaded entries, unlike `get`.
- Read-through `get`/`getAll` finding a concurrent insertion or replacement on the loading
  lookup and skipping one JCache access-policy call, and, with a vendor expiration, returning a
  wrapper that expired while the lookup waited for the key's bin (live during the call); includes
  `getOrLoad`'s expired-wrapper recovery. See [access expiry](jsr107-conformance.md#access-expiry).
- `getAll` judging its batch at a clock read taken before a wait for another caller's lock, so it
  returns an entry that a concurrent `get` saw expire. Each entry was live and unchanged when the
  call began, as across core's bulk load (Ben, 2026-11-26); see
  [access expiry](jsr107-conformance.md#access-expiry).
- A write over a policy-expired entry that a vendor `Expiry` still holds reaching that `Expiry` as
  an update, so `Expiry.creating` gives the new value the prior's remaining lifetime, as core does
  for a write over a live entry. Marking the creation costs every `Expirable` 8 bytes or a
  thread-local; see [native extensions](jsr107-conformance.md#native-extensions).
- `CacheProxy.EntryIterator.hasNext` skipping expired entries without firing EXPIRED
  (requirement removed in 1.1.1).
- `JCacheLoaderAdapter.expireTimeMillis` and `CacheProxy.getWriteExpireTimeMillis` falling back
  to `Long.MAX_VALUE` (eternal) when `getExpiryForCreation` throws, and to `Long.MIN_VALUE`
  (unchanged) when `getExpiryForUpdate` throws.
- The deadline test `!isEternal() && hasExpired(now)` written out at each site (`CacheProxy`, the
  loader adapter's `reload`, the eviction listener) rather than shared. The guard skips the clock
  read for an eternal entry, so it cannot fold into `Expirable.hasExpired(long)`, whose caller has
  already read the clock; a shared form needs a public `Expirable` overload taking the ticker, and
  `Expirable` reaches users through `unwrap`.
- The provider's `WeakHashMap` ClassLoader retention. Proven, and not fixable: the value
  chain reaches its own key, and weak values would collect a live manager. JSR-107 provides
  `CachingProvider.close(ClassLoader)` for exactly this. Documentation only.
- `CacheManagerImpl.close()` deregistering by URI after it releases its lock. A lookup
  overlapping the close can return the closing manager, and a close racing a provider close and a
  fresh lookup can close the successor. Deregistering under the lock deadlocked against the
  provider's registry monitor, and the RI also releases by URI. Removing only this manager by
  identity, as the manager removes its caches, needs a hook from `CacheManagerImpl` into the
  provider's private registry across the `jcache` and `jcache.spi` packages. Its other half, a
  lookup that replaces a closed manager, must not land alone: `close()` sets `closed` before it
  deregisters, so the replacement would be the mapping its by-URI release removes and closes.
- `AbstractCopier` trusting an array's declared component type, so a `BigDecimal[]` holding a
  mutable subclass is copied shallowly. The subclass breaks the declared type's immutability.
- `JavaSerializationCopier` defining a proxy class in the manager's loader, which fails for a
  non-public interface from another loader when Caffeine is loaded above that loader. No report.
- A stored legacy date type changing itself under the copier or the cache's own comparisons.
  `Calendar` swaps its zone and `SimpleTimeZone` rewrites its rules while serialized, and a `Date`
  left unnormalized by a deprecated setter normalizes itself on its first `getTime()`, so under
  store-by-value a concurrent comparison or copy of the stored instance can see the change (a
  duplicate key, a stranded entry, a failed conditional write, a zone left rewritten, a copy with
  the old time). These types are not thread-safe and `java.time` replaces them. A calendar or zone
  reaches serialization only inside the application's own key or value class, since a top-level
  `GregorianCalendar` is cloned. Cloning them through `ObjectOutputStream.replaceObject`, a
  `SimpleTimeZone` deep-copy strategy, and copying a `Date` by its instant were declined. The
  strategies match the exact class, which is why the dead `Calendar.class` entry became
  `GregorianCalendar.class`.
- A deserialized `CaffeineConfiguration` not equal to its original, as the default factories are
  method-reference lambdas with identity equality. Nothing compares a round-tripped configuration.
- A write-through `putAll` batch that removes from its middle in constant time (a `LinkedList`, a
  keyed batch) for a writer that keeps the entries it refused ahead of those it removes. Only a
  failing batch reaches the `ArrayDeque`'s interior shifts, every provider that copies the entries
  into a list hands an `ArrayList`, which shifts on every removal, and a list node per entry would
  cost every write-through `putAll`. See [write-through](jsr107-conformance.md#write-through).
- Keeping a JCache access-expiry hit off the eviction lock when its timer extension queues an
  `UpdateTask` into a full write buffer. The change belongs to core's `setExpiresAfter` and costs
  every user snapshot accuracy and a direct extension's reorder, for a wait that the accepted
  bin-blocking stall already imposes on writes. See
  [access expiry](jsr107-conformance.md#access-expiry).

---

## guava adapter

- Guava-facade exception-translation divergences.
- Guava-facade statistics divergences, under the best-effort-stats rule.
- `CacheLoader.asyncReloading` making a scalar loader appear bulk-capable. Unsupported bulk
  loading falls back to direct per-key loader calls, followed by bulk insertion. It can duplicate
  concurrent loads or replace concurrent writes; these follow the adapter's bulk semantics.
- `caffeinate()`'s `ExternalBulkLoader` returning the loader's map uncopied, so a lazy view is
  evaluated more than once. Core tries to evaluate once, but Guava promises no single evaluation
  and itself evaluates twice in rare cases.
- The facade overrides only where native diverges from Guava. It overrides `contains`,
  `containsKey` and `remove` because native `contains(null)` throws NPE; it does not override
  `containsAll`, because native `containsAll` is null-lenient. `containsKey(null)` throwing
  NPE is deliberate null-hostility on a direct query.
- A loader that loads another key, deadlocking two threads on the bin lock or failing with
  CHM's `Recursive update`, where native Guava releases its segment lock before loading.
  Caffeine's `LoadingCache.get` forbids modifying this cache during the computation, and its
  documented `IllegalStateException` covers only detectably recursive updates. The facade
  retains this restriction as an accepted compatibility limit, including a loader or `Callable`
  that writes or invalidates its own key. Detection is best-effort, not a safety guarantee.
  Guava's `LoadingCache.get` and `Cache.get(Callable)` do not state Caffeine's prohibition.
  Guava does detect some same-entry recursive loads: `LocalCache.waitForLoadingValue` checks
  `Thread.holdsLock(e)` and throws `Recursive load of: ...` when the caller holds that entry's
  monitor. This does not reject a different key solely for sharing a segment, and plain `put`
  does not use that loading path. Guava's successful cases do not change the facade's accepted
  restriction. Migrating users do hit it. A `reload` that refreshes its own key fails the
  same way, because the facade's registration is pending while `reload` runs and a refresh that
  coalesces with it on its own thread throws `IllegalStateException`, while native Guava's
  loading reference turns the nested refresh into a no-op. Three further outcomes are
  covered by the same acceptance. A nested insert that crosses the map's resize threshold runs
  the resize on the loading thread and re-enters the held bin, so the resize is abandoned for the
  life of the map and misplaced keys are iterated but not gettable and survive `invalidateAll()`,
  leaving a bounded cache with an entry outside the policy and a `weightedSize` below the true
  weight. JDK 11 livelocks the loading thread in that resize instead. In a size-bounded cache a
  nested write that finds the write buffer full waits for `evictionLock` while holding the outer
  bin, which `evictEntry` waits on under that lock, so one thread stops eviction cache-wide.
  Supporting nested loads means loading outside the bin lock as Guava does, which would rebuild the
  facade on another loading model. A refresh is outside this acceptance: it registers before
  calling `reload` and holds no cache lock while it runs.

---

## simulator

The simulator is a testing tool. Its correctness matters only to avoid misleading benchmark
claims, not user harm. Weight effort toward the core and the adapters; sibling-divergence is
the one lens that stays productive here. A mechanism that no bundled trace, default run, or
reported issue reaches is won't-do until one does, however cleanly it reproduces. A loud abort
takes no number with it, so it waits for a report too. A documented but non-default setting is
not reach either.

- Approximate and lossy policies are intentional. `membership.bloom.FastFilter` is opt-in.
- `product.*` policies inheriting third-party libraries' wall-clock expiry defaults. This does not
  extend to a clock that ranks eviction victims, which the adapter drives with the event count
  (simulator rules, *Hit-Rate Validation*).
- The feedback TinyLFU policies' `Admit rate` leaving out a candidate their feedback override
  admits after `TinyLfu` rejected it (under half a point on the bundled traces). Counting it would
  need a way to undo the admitter's recorded rejection, for a secondary column of two experimental
  policies. GDSF's admissions are its own accounting, as its evictions are.
- `ClockProSimplePolicy` diverging from `ClockProPolicy`, as a deliberately simplified CLOCK-Pro.
  The hot warm-up is the exception: without it the policy degrades to Clock on a loop larger than
  the cache, and `ClockProSimpleWarmupTest` holds it near `ClockProPolicy` there.
- `Cache2kPolicy.finished()` not failing; LIRS and LIRS2 at `percent-hot = 1.0`;
  `(int) (percentSample * maximumSize)` truncating to zero in eight climbers, which is
  already loud.
- `GDWheelPolicy` reading `event.missPenalty()` and degenerating to LRU on equal or uniform
  penalties. Verified against both GD-Wheel papers; a mixed penalty/none trace is undefined
  input for a penalty-aware policy.
- Synthetic workloads being unseeded, so `random-seed` does not cover them.
- Dedup-of-duplicates in ClockPro is author-sanctioned (confirmed with Song Jiang).
- A multi-member gzip or bzip2 trace (`pbzip2`, `bgzip`, `cat`) reading only its first member, and
  a truncated gzip or xz trace of 4- or 8-byte records ending at a 64 KiB buffer boundary without an
  error. Neither has a use case; revisit when a real trace needs one.
- The TinyCache policies, Gil Einziger's contribution, are kept as contributed: neither repaired
  nor removed. That includes building `ceil(maximumSize / 64)` sets of 64 entries, so a cell runs
  at the next multiple of 64.

---

## examples

The examples are simple, illustrative starting points that show how to think about a problem, so
a need can be met without adding a feature to the library. They should not be bad code, but they
are not production code the project owns. A defect is an example failing at what it shows; missing
lifecycle handling, incomplete READMEs, extreme inputs, and unused configuration are not.

- The RxJava and Reactor examples having no backpressure or an unbounded buffer under a slow
  sink.
- `IndexedCache` enforcing unique secondary keys only sequentially: two values sharing a unique key
  are user error. A key held by an expired row that maintenance has not yet removed still counts as
  shared, so a put that claims it is rejected until then; invalidating the key releases it. Its
  alias lookups and `invalidate` read two maps under no shared lock, so a concurrent same-primary
  key change can briefly return or remove the entity through the alias it just left; an exact check
  would run every indexer on each hit.

---

## build and CI

- `tests-latest` (`LATEST_JDK`) gated to default-branch push only.
- `build.yml` and the weekly canaries (`build-arm.yml`, `build-ea.yml`) running each suite once;
  only the snapshot publish keeps a `run-gradle` retry. A retry absorbs the intermittent failure
  that CI is there to surface. The retries were for flaky network calls and Maven Central's rate
  limits, which the Google mirror ended: from June to October 2026 the canaries' retry absorbed
  five test failures and no network failure, and from 2026-11-17 to 12-07 `build.yml`'s absorbed
  nine test failures and no network failure across 1,495 job logs. Four routes still reached
  Central until 2026-12-11: the OSGi tests' runtime bundle downloads; Gradle's probe for the
  coveralls plugin's declared module metadata, which the plugin portal lacks and forwards to
  Central; the ErrorProne processor path's own download of the released Caffeine jar, which every
  `--rerun-tasks` job repeated; and ehcache's version range on `jaxb-runtime` in the benchmark and
  simulator classpaths, which Gradle looks up in every repository on a cold cache or once the
  cached version list is a day old. The OSGi tests now download through the mirror, the plugin
  resolves from its POM, the jar resolves through a detached configuration, and `jaxb-runtime` is
  excluded, since only ehcache's XML configuration uses it. Qodana's import never used the mirror
  until its workflow forwarded `CI` into the linter container, which receives none of the runner's
  environment. bnd creates its `baseline` configuration as consumable, so every resolution that
  reached a bundle project ran its default dependency, which looks up the released versions in
  every repository; bnd catches a failed lookup, but Gradle then disables Central for the rest of
  the build ("Repository MavenRepo is disabled due to earlier error"). The configuration is now
  resolvable only, so only the `baseline` task, which nothing runs, makes that lookup. Bring a
  retry back if that noise returns.
- `rerun-cancelled` re-running a Build job that hit its `timeout-minutes`. Every timeout it has
  re-run was the Fray leg stalling after its tests finished, on a remote build-cache store that
  hung (gradle/gradle#39064, a temporary network problem), and a re-run recovers it. A test hang
  that does not recur therefore ends green; one that does ends red at the third attempt.
- A jcstress run that tests nothing (no matching tests, or no JVM configurations) exiting 0. The
  weekly workflow passes no test filter, so it would take an empty test jar or a platform without
  configurations, and a grading failure already fails the task.
- The generated sources stamping the build year into their license header, so a release rebuilt
  in a later year has a different sources jar (the class files are identical). The generated code
  gains files and changes over time, so the header keeps the current year rather than a fixed one;
  a reproducibility rebuild of the sources jar holds within the release's year.
- A re-run of an older `master` Build publishing its snapshot after a newer run's. The re-run
  keeps its own concurrency group so that it cannot cancel the newer run, `rerun-cancelled`
  re-runs only the newest run, and the next push republishes the snapshot.
- jcstress, lincheck, `test`, `fuzzTest` and `frayTest` tasks being cacheable rather than
  `cacheIf { false }`, so identical inputs (one tree pushed to two branches, a re-run, a
  version-only change) replay a cached pass without re-fuzzing or re-exploring. The weekly canaries
  run with `--rerun-tasks` for fresh executions.
- `EclipseJavaCompile`'s `argumentProviders.add { lambda }` emitting absolute paths.
- `ShardedTestFilter` running non-`MethodSource` descriptors in every shard.
- `ShardedTestFilter` dropping every method without `@CacheSpec` when a `-P` filter is set. The
  filters select local subsets of the parameterized matrix; CI shards without them, so the plain
  tests run there.
- `configureondemand` is intentional.
- `run-gradle` and `build-ea.yml` expanding the suite list unquoted, so a `--tests` wildcard would
  glob against the repository root. Nothing there matches either wildcard, and a match would most
  likely fail loudly.
- The `Stress Tests` job asserting nothing: `Stresser` prints status and throughput and exits 0
  after `--duration`, so it is a smoke run that fails only if the JVM dies, not an invariant check.
- jcache publishing the OSGi DS annotations as `api` although bnd needs them only at build time.
  Like core's jspecify and Error Prone annotations, they stay on consumers' classpath because
  some compilers (scalac, kotlinc) have failed on a missing annotation class even though the JVM
  spec makes a CLASS-retention annotation optional.
- Dependency verification is not wanted; the egress allowances are intentional.
- The release restoring caches that other jobs write (the Develocity remote build cache, the
  Gradle home, the JDKs). The workflows are guarded against compromised actions and the
  configuration cache is encrypted, so a cache-free release is excessive for now; if that
  changes, disable caching for the release job only (`--no-build-cache` and no cache restores).
- `coverage` and `test-results` skipping after a failed `tests-minimum` matrix. The failed shard
  makes the Build fail; fix that failure. Keep downstream summaries skipped, since publishing
  partial results lowers test counts and coverage. Do not add an always-running downstream result
  gate solely because the required summary checks accept a skipped conclusion. The same holds when
  the early-access compile leg fails upstream (an EA JDK checksum mismatch in `setup-java`) and
  cancels the test matrix: the Build is red, the outage is temporary, and the next run tests every
  commit pushed during it.
- The cacheable `jmh` task behind the benchmark gists, `analysis.yml`'s SARIF merge keeping only
  the first input's `tool`, the GraalVM job passing with metadata entries that the example no longer
  needs, and the opt-in `-Pjfr` profile (JDK 16+ event settings, no declared recording output).
- Moving or deleting an IntelliJ token in `@SuppressWarnings` for an inspection that `qodana.yaml`
  excludes (`ConstantValue`, `DataFlowIssue`, `NullableProblems`), even one that suppresses nothing
  where it sits. Only the IDE reports those inspections, so no build or CI step shows what the
  change does, and checking it by hand costs more than the token. Take such a change only with an
  IDE result in hand.
- An automatic Java formatter. Spotless 8.10.4 with the Eclipse JDT formatter (4.41) and Google's
  classic Eclipse profile changed 510 of 723 files: the profile targets Google's patched Eclipse,
  and stock JDT ignores its annotation and generic-wrapping keys. A profile tuned to the tree still
  changed 237, mostly layouts JDT cannot express (`@Override` on the signature line, a break after
  a lambda arrow, compact nested classes), and the result read no better than the hand formatting.
  JDT 4.41's comment formatting also corrupts `{@snippet :` bodies, rewrites `// @start region=`
  markers, and splits `/* name= */` parameter comments. google-java-format stays limited to
  JavaPoet's output; [java-style.md](../rules/java-style.md) records the house layout instead.

---

## Code generation

- `AddFastPath.java` emitting `fastpath()` without `final`.
- Dropping `WEAK_VALUES` and `SOFT_VALUES` from `Feature.fastPathIncompatible`, which the
  local-cache generator never passes, and `AddFastPath.execute` recomputing the predicate
  `applies` evaluated. Output-neutral, with no clarity gain worth the edit; the `Rule` split
  between `applies` and `execute` is deliberate.
- Field declarations and method shapes for evicting caches live in the generators, not in
  `BoundedLocalCache`. Trace a generated field back to its `AddX.java` before drawing a
  conclusion about its type or storage.
- Keeping generated class names, or the `FACTORY` field, stable for GraalVM native images. Both are
  internal and Caffeine ships no native-image metadata, so whoever lists them updates the list when
  taking a new version, and the release notes announce a rename (#2038).
- A guard in `LocalCacheFactory.newFactory` for images with stale metadata, where GraalVM (through
  25.6.5.1) can return the parent class's `FACTORY` and silently drop the size bound. The JVM
  resolves the right field, so the fix is GraalVM's (oracle/graal#14346). Across all 576 builder
  configurations run with metadata for the old names, only caches with weak or soft references lost
  the bound, and the collector still reclaims their entries.

---

## Serialization

- The serialization proxy is internal. Its wire format is not a compatibility surface, and
  disclosure of it was declined.
- Serialization of an executor, scheduler, or non-serializable `BiFunction`.
- The proxy's `asMap()` view not being `Serializable`.
- A serializable component that refers back to its own cache. The component is read before
  `readResolve` rebuilds the cache, so its field receives the proxy: a cache-typed field throws
  `ClassCastException` and an untyped one keeps the stale proxy. It fails only when the stream
  reaches the cache before the rest of the cycle. Guava's proxy extends `ForwardingCache` for
  this case; both that shape and a javadoc qualifier were declined.
- Hand-built streams that no `writeReplace` produces: an internal async adapter
  (`AsyncRemovalListener`, `AsyncEvictionListener`, `AsyncWeigher`, `AsyncExpiry`) placed in a
  proxy's callback field, or a Guava facade whose `cache` is null or not a `LoadingCache`. A
  crafted stream already chooses its callbacks, so an adapter or a broken facade gives it nothing
  a hostile callback lacks; it fails on use rather than on read. `readObject` guards were
  declined.

---

## Low-yield lenses

Recorded so a run order can price them, not to discourage a fresh look.

- Re-entrancy as a whole has closed at zero for a full pass. Callback re-entrancy warnings
  are explicitly not wanted, which removes the remedy from most of what it finds.
- Simulator periphery, per the section above.
- Formal-shape lenses (jmm, linearizability, arithmetic, correctness-proof, map-contract)
  have gone several passes without a defect on the core. They are cheap; run them, but do
  not spend a scarce second model on them first.
