# Design Decisions

Intentional behavior and review invariants, with their rationale and evidence. Read the
relevant section before changing a mechanism; use [ruled-out](ruled-out.md) for adjudications.
A measurement that rules something out states its attempts, CPU count and size
([finding-taxonomy](finding-taxonomy.md#a-refutation-must-be-able-to-detect-the-defect)).

## Eviction

**Weight=0 is a pinning feature.** Entries with weight=0 are skipped during eviction
(`evictFromWindow`, `evictFromMain`, `evictEntry`) and by the window shrink (`decreaseWindow`).
This is an intentional user-facing API (inherited from ConcurrentLinkedHashMap where weight was
>=1, Guava's Cache where >= 0). Used internally for in-flight async futures, which is why the
shrink skips them too: in probation, a completion's quiet reorder is a promotion, so a load moved
there would reach protected at full weight without facing admission.

*The re-scan cost is accepted.* `evictFromWindow` and `decreaseWindow` restart at the deque head
each cycle and never relocate a zero-weight node, and `evictFromMain` skips its victim inline, so
cold pinned entries at the LRU end are re-traversed whenever a region is over budget or the window
is shrinking — O(pinned) per cycle in the worst case. A dedicated zero-weight queue to hold them
out of the scan was explored and rejected: it made the eviction paths messier for little value.
Don't propose it again without a measurement showing the scan actually costs something. One exists
for in-flight async loads on a one-worker common pool (JDK 25 and later, one or two CPUs), where a
cycle runs per completion: the walk made a burst quadratic, and a set-aside state that held passed
loads out of the window was measured and still declined (ruled-out, the pending-async scans).

**Region transfers are budgeted per maintenance cycle and re-armed.** `evictFromWindow` and
`demoteFromMainProtected` move at most `QUEUE_TRANSFER_THRESHOLD` entries per cycle and set
`PROCESSING_TO_REQUIRED` when a backlog remains, because a `setMaximum` shrink can leave either
region arbitrarily oversized and one cycle would otherwise drain it whole under `evictionLock`.
The climber's `increaseWindow` / `decreaseWindow` carry their remainder in `adjustment` instead
(see the climber entries below). A region briefly over its maximum right after a resize is the
budget, not a leak; the protected demotion lacked the re-arm from the 2019 adaptive commit until
the 2026-08 audit sweep, which is why an idle cache could sit with protected oversized until the
next access. Don't remove either re-arm.

**Transient negative weightedSize is acceptable.** `maximumSize` allows eviction
before/after threshold. Eventual consistency is fine given documented promises.
Weight convergence is guaranteed by the telescoping sum property across all write
buffer task orderings.

**Weights are static after computation.** The weigher is called at creation/update
time. The weight is not recalculated afterward — relative weights don't influence
eviction ordering, only total capacity accounting.

**Age the entire frequency sketch in one pass.** Chunking the reset would let admission compare
counters at different ages. The pass halves every counter under `evictionLock` and counts the
odd counters to correct the sample count. The sample threshold scales with the configured
maximum up to `Integer.MAX_VALUE`. Only updates that increment at least one counter advance
the sample. A direct executor charges the caller for the pass. Background maintenance can
hide it until the write buffer fills.

Keep the odd-counter correction. On JDK 27+35 (Apple M3 Max), C2 vectorized both the shifts
and the `Long.bitCount` reduction, including in the on-stack replacement compiled during
`EvictionBenchmark`. At maximum sizes of 1M and 10M, the warmed standalone reset took about
0.36 and 5.8 ms respectively, versus 1.9 and 32 ms with SuperWord disabled (three JVMs per
setting, 15 passes per size). Earlier measurements reached 238 ms at 100M. Check the compiled
loop on the target JVM before assuming a scalar reduction or extrapolating a pause.

**An element's block is chosen by the high bits of its hash.** Its counters are chosen by bytes of
`rehash`, a multiply and a shift, whose low bits depend only on the hash's low bits. While the block
was the hash's low bits, the elements of one block shared most of the bits that choose their
counters. Two of them met in all four rows about twice as often as independent rows would at tables
of up to 2^13, 3.5 to 14 times as often from 2^14 to 2^17, and 24 to 384 times from 2^18 to 2^22,
where row 0 reached 16, 8, 4, 2 and then 1 of its 32 counters and row 2 fell to 16, 8 and 4 from
2^22. Filled with distinct keys, a sketch above 131,072 entries estimated at least 3 for 11 to 24%
of never-seen keys, against 5%. With the block from the high bits, every row reaches all 32 counters
through a 2^27 table, and two rows coincide at most 1.13 times as often as independent rows through
2^23 (1.8 times from 2^24, where a block holds few distinct hashes). Starting `rehash` with
`Integer.reverseBytes` also restores the reach, and was rejected: it adds an instruction, pairs two
rows twice as often from 2^22 to 2^24, and leaves the low bits of `rehash(x + k)` unchanged across
256 consecutive `k`, so it stops serving as a per-call random draw. On 14 trace cells of 200,000 to
8M entries (3 runs each) the change moved hit rate by −0.66 to +0.82pp, a mean of +0.23. On the
climber gate it is a placement redraw: 58 of 83 battery cells moved by under 0.1pp, and the large
movers are basin rows whose odds follow the placement itself (`widepin`'s high basin, 17 of 24 seeds
before, is 6 under a redraw of the old layout and 5 under the fix). The losses that survive a redraw
are DS1 at 4M, −0.75 under both placements, and S3 at 65,536, about −0.3 as a basin. Pinned by
`FrequencySketchTest.increment_spreadsAcrossBlock`.

**A weak-key lookup can allocate, and that is accepted.** The weak-key node factories pass a new
`LookupKeyReference` to `ConcurrentHashMap.get` (20.0 ns/op and 24 B/op against 2.6 ns/op and 0 B/op
for strong keys). C2 eliminated the wrapper on a prefilled weak-key cache but kept it when the
lookup saw other key types. Even with a single cache, when C2 compiled `getIfPresent` during the
initial fill, subsequent hits allocated 24 B on JDK 25 and 16 B on JDK 27, 28 EA and 29 EA,
up from 0 B on each.
Caching a mutable wrapper in a thread-local would avoid the allocation but pin the wrapper to
the thread, even if each lookup cleared the referent afterwards. That idea was raised and
rejected in issue #294 over virtual threads, where an instance per virtual thread is unbounded,
and over classloader pinning. A young-generation allocation is the accepted trade.

**Policy weight uses a signed 62-bit payload returned as a `long`.** Reordered update tasks
are normal: the value is written under the node monitor but the task is queued after it is
released, so a second writer can queue first. The node's own field then walks past the true value
and back, which the design tolerates. What it cannot tolerate is truncation. Once the intermediate
sum leaves the int range, a `transfer` copies the truncated value into the long region totals, and
nothing replays that copy: the node settles at its real weight while `windowWeightedSize` or
`mainProtectedWeightedSize` keeps a permanent 2^32 residue. Measured 2026-09-08 with weights near
`Integer.MAX_VALUE`, the window then reads as permanently over its maximum, `evictFromWindow`
drains it every cycle, and every later arrival goes straight to probation, so the admission window
is dead for the life of the cache. The released 3.2.4 and 3.2.5 reproduce it, so it is not new.
A sign test on the transfer does not close it: half the wraps land positive, where the value is a
plausible weight. The write buffer bounds queued contributions, but not writers paused before
publishing their updates, including inside inline removal listeners. The historical witness
reached 34 bits; no practically reachable overflow of the packed payload has been demonstrated.
`policyWeight` holds the low 32 bits and `metadata`'s spare 30 bits the signed high portion, at no
extra layout cost (JOL over all 147 node classes is unchanged, where a plain `long` field grows the
16 strong-value weighted classes by 8 bytes). Pinned by
`BoundedLocalCacheTest.put_reorderedUpdates_leaveNoRegionResidue`, which orders two writers through
a removal listener on a direct executor. Don't re-narrow the field, and don't guard the transfer
on the sign instead.

**Two notions of "weighted", and the internal one gates on both.** The `isWeighted` field is whether
the caller configured a weigher, and it is what `Policy.Eviction` reads for `isWeighted()`,
`weightOf` and `weightedSize` (`CaffeineTest.maximumWeight_large` pins this for an explicit
`Weigher.singletonWeigher()`, where the method answers false). `BoundedLocalCache.isWeighted()`
answers a different question, whether entries may be assigned *different* weights, and that is what
decides whether the frequency sketch can be sized from the maximum or has to be sized from the live
entry count. Neither test alone answers it: an async cache always wraps its weigher in
`AsyncWeigher`, so identity against the singleton weigher says "varies" even for an unweighted one,
while a caller who passes `Weigher.singletonWeigher()` explicitly sets the field even though every
entry weighs the same. The method conjoins them. Sizing the sketch from the entry count is not free:
`ensureCapacity` forgets all counts when it grows, so filling a `maximumSize(10_000)` async cache
allocated the sketch twice (8192 then 16384) and discarded the frequencies gathered over the first
half, where the sync equivalent allocates 16384 once. It also called `data.mappingCount()` on every
insertion past half the maximum. The one case still answered wrongly is an async cache given an
explicit `Weigher.singletonWeigher()`, which needs unwrapping `AsyncWeigher` to reach and costs only
that same extra warmup allocation. `BoundedLocalCacheTest.isWeighted_onlyWhenWeightsVary` pins the
cases answered correctly.

**The climber has three size tiers, in the configured maximum's native units.** Weight units
are deliberate: the weighted stress track included about 200 entries of 25–100MB in a 10GB
cache and scored 14 wins / no losses. A later comparison on 18 byte-weighted trace cells found
no consistent reactive advantage at low resident counts. Grow-only entry-count selection gave
small, mixed changes; bidirectional selection repeatedly reset the controller on cells crossing
the threshold. Retain the configured-weight threshold on this evidence; see
[entry-count tier selection](hill-climber.md#entry-count-tier-selection-for-weighted-caches).
Many tiny entries under a small weight bound land on reactive, which remains safe there.

| Maximum | Controller | Reason |
|---|---|---|
| ≤512 | Slow reactive: grow first, minimum initial step 2, decay 0.995 rather than 0.98, period stretch capped at 4× | Integer windows and noisy samples make an initial shrink a no-op and prevent later reversal. |
| 513–4096 | Standard reactive | Density was near-neutral below ~2048 (+0.12–0.24pp), but lost up to 10pp on corda+loop at 513–1024. |
| >4096 | Goal-audited density | Added about 125pp across the large cells of the 48-trace set while accepting small frequency-trace regressions. |

The gates are `SLOW_ADAPT_THRESHOLD` and `DENSITY_THRESHOLD`; slow tuning uses
`SLOW_ADAPT_DECAY_RATE` and `SLOW_ADAPT_RATIO_CAP`.

**Density compares regions within one sample.** It uses
`ln((windowHits / windowMaximum) / (mainHits / (maximum - windowMaximum)))`, with a step
proportional to error (`DENSITY_GAIN = 0.03`), capped at `MAX_STEP_FRACTION` (30% of maximum).
This avoids the cross-sample workload swings
that obscure reactive gradients on a flat hit-rate curve, but it is average resident density,
not marginal value. Its equilibrium depends on the starting window; ghosts would supply a
different signal but were rejected for cost. Extending density below 4096, even with the probe
machine, lost 1.3pp on `cs@563`. Kickoff, regret, anneal, and wide-start variants traded one
small-cache trap for another rather than removing the bias.

**Blind corners require experiments.** A region with fewer than `requestCount >>
MIN_SIGNAL_SHIFT` hits (~0.1%) supplies too little evidence to hold position. Pure density
can pin at the floor about 28pp below LRU at any size. Probe only when the starved region is
small (≤¼ maximum), or the whole sample is dead; probing for a starved large main region
destroys the functioning window on corda. Deep refractory rungs increase both reach and
commitment, while cheap early adjudication protects thin-signal floors. Failures command a full
return and back off (`PROBE_BACKOFF_INITIAL` 16 through 64 samples), costing about 1pp on short
w50/S1 traces and amortizing toward
zero with longer runs. Preserve the current router and ownership rules in
[climber review constraints](#climber-review-constraints) and [hill-climber](hill-climber.md) §4.

The evidence behind the asymmetric verdicts and crash prices remains relevant:

- Starvation-walk interior noise pricing is `min(max(5pp, 3×rateDeviationEma), 15pp)`.
  It recovered 8.2pp on the dosed-mixture trap; dropping the cap lost 0.6pp on `metronome`.
- Audit crashes retain the depth bound and buy persistence in time. The first crash is cheap;
  an already-crashed equilibrium's retry tolerates two below-bar samples and aborts on the
  third. This raised the constructed moat from 41.97 to 44.3; a 22-cell real-corpus scan found
  no echo. Giving every walk tolerance failed `mixture_d025` / `mixmod` on short traces.
- Sharing crash state paired independent pulses into rung 64 / clock wait 128 and a
  130-sample floor pin, 6pp below LRU. Non-crash endings retire only their owner's streak;
  an audit confirm alone also clears starvation state when resetting that ladder. Pins:
  `audit_budgetExpiry_leavesTheStarvationLedger` and
  `walkStep_reversalThroughBase_leavesTheOtherLayersLedger`, and for the confirm,
  `audit_sustainedImprovement_confirmsAndParks`.
- An up-probe prices the capacity it takes from probation, frozen at arm. Main's protected
  average vetoed useful positions on `trickle` (14–17pp below its own engine); live probation
  became enriched by the walk's demotions and vetoed every escape on `demoflood`. Down-probes
  keep the average comparison. The low-hit-rate `lowmix` trade remains a gate sentinel, with
  no real-trace echo across the defended corpus.
- Crash veto precedes adjudication, so a destroyed region cannot win by a density ratio
  against another region earning nothing. A neutral verdict is not a success (`S3`). The
  current reversed-confirm rule is in the checklist below; older blanket reward rules no
  longer describe the machine.

**The density floor is 2% (`WINDOW_FLOOR_FRACTION`), with an upward clamp from below it.**
The initial window is 1%, so
a clamp that only blocks further shrink can wedge below the intended floor. At size 600 a
0.5% floor held only three entries and the recency phase scored about 23% versus 44% optimum.
The 2% large-cache safeguard cost at most 0.35pp on frequency-optimal workloads; kickoff and
EWMA-regret escapes lost up to 8pp on w50 or only moved transiently before retrapping.
Re-run corda+loop at 4097–8192 before lowering the floor. Resizing resets probe state and
`sample.previousHitRate`, so the new geometry is not judged against an old sample.

**The sketch's shrink retrack and `reset()`'s zero clamp are a matched pair.** `ensureCapacity`
keeps the table (it is grow-only, since reallocating wipes the counts and blacks out admission)
but re-points `sampleSize` at the new maximum, so a shrunken cache does not age on its old size's
cadence; the observed count is clamped to just below the sample to keep the equality reset test
reachable. That retrack breaks the precondition `reset()` was written under: `count/4 < size` held
only while the table matched the sample (`count/4 ≤ 8·maximum < 10·maximum = sampleSize`), so
without a floor at zero the correction underflows to a large negative `size` and no counter is
halved until `++size` climbs back — restoring exactly the old-size cadence the retrack removes,
and doing it for roughly `4 × tableLength` additions across successive resets. Measured
(2026-08-07, `/audit-arithmetic`): a 64K-entry cache shrunk to 256 lands at `size = −62,579`,
about 25 sample periods, and recovery is driven only by *novel* traffic — 1M requests against
saturated counters advanced it by 932. Replacing entries with heavier values can collapse the
entry count (200,000 → 20 measured) without a `Policy` call. At or above half capacity, additions
and updates retrack that count. During the stall `admit()` degrades to tie-breaking, so a
post-shrink working set cannot displace stale survivors. The clamp is inert whenever the table
matches the maximum, so it costs nothing on the normal path. Don't remove either half. Pinned by
`FrequencySketchTest.ensureCapacity_shrink_denseTable_agesOnSchedule` — note its neighbour
`_shrink_resetReachable` exercises the same flow on an *empty* table, where the correction is 1,
which is why the underflow shipped.

The retained table's reset cost after a large shrink is accepted. After a 1M-to-1K
shrink, an 8 MiB table took 1.94 ms under `evictionLock`, about 194 ns per increment amortized
against 0.19 ns when table and maximum match. Cost scales with peak/current ratio: a 10× swing
was negligible, while ~1000× was visible. This is reachable through unweighted
`Policy.Eviction.setMaximum` as well as weighted retracking. Hysteretic shrinking was declined
because it conflicts with weighted retracking and loses the admission history.

The large-cache **sample period is `SAMPLE_MULTIPLIER × maximum` (4×), decoupled from the
frequency sketch's own 10× reset** (they use separate counters — `sample.hits`/`sample.misses`
gate
the climber, `FrequencySketch.size` gates the sketch reset). At 10× a large cache gets only one to
three adaptations over a finite benchmark trace and never reaches a large (20–50%) optimal window; 4×
gives it enough steps to converge. It is kept at 4× rather than lower because a shorter period makes
the density estimate near a small converged window noisy enough to jitter a frequency-friendly
workload off its optimum — the `cs` trace craters at 2×. The density signal is inherently
recency-biased (it over-values the window), so frequency-optimal traces (`fiu_madmax`, `cs`,
`fiu_webmail`, several ARC traces) give back ~0.5–2pp versus the reactive climber; on every one they
still beat LRU and match/beat Merlin and stay near-optimal, and the trade buys large recency-workload
gains (corda's cliff, `OLTP`/`fiu_ikki`/`metaCDN`/`fiu_homes` converging to their ceiling). An
*adaptive* period (short while moving, long once settled) was tried and **rejected**: starting short
made dup-heavy/phasey traces jitter persistently and never lengthen, cratering `cs` worse than a fixed
2×. Don't reintroduce it.

**The climber is held until the cache is half full, and the gate is residency, not the sketch's
existence.** `climb()` skips `determineAdjustment` while `weightedSize() < (maximum() >>> 1)`, discarding the
sample through `WindowClimber.discardSample` once it fills, and still resets it outright when the
sketch is uninitialized. A cache below that
line is not evicting, so its sampled hit rate says nothing about the window/main split, and the
sketch's `sampleSize` caps the sample period, so a sketch sized for less than the maximum reads
that meaningless signal on a compressed cadence. `Caffeine.initialCapacity(n)` is one way in (the
generated constructor calls `ensureCapacity(min(maximum, n))`) and growing `maximum` through
`Policy.Eviction.setMaximum` is the other. Measured 2026-09-08 on `product.Caffeine`: a
`maximumSize(400_000)` cache hinted at `initialCapacity(1000)` scored 29.27 on `arc/S3` against
41.04 un-hinted, `arc/DS1@1M` 8.76 against 12.48, `arc/P3@100k` 33.50 against 40.43, and the
window sat at 47–80% of the maximum forty million operations later where the un-hinted arm rested
at 26%. The sketch reinflates on schedule at half fill; the window it drove to does not come back,
which is why the old acceptance ("a transient that self-heals as the cache fills") was wrong. Don't
weaken the gate back to the sketch's initialization alone, and don't latch it. The unlatched form
is what closes the `setMaximum` growth case, and it is two field reads under `evictionLock`. Pinned
by `BoundedLocalCacheTest.adapt_partiallyFilled_holdsWindow` / `adapt_filled_climbsWindow`.

**Climber `adjustment` is a multi-cycle carry-over, not stale state.** `increaseWindow` /
`decreaseWindow` transfer at most `QUEUE_TRANSFER_THRESHOLD` (e.g. 1000) nodes per maintenance
cycle, then store the *unfulfilled* remainder back into the climber's `adjustment`
(`quota` / `-quota`) — the leftover, not zero. On a large cache the per-decision step
(`≈ 0.0625 × maximum`, e.g. 62,500 at a 1M maximum) dwarfs the (e.g 1000) node cap, so a single
climber decision is deliberately drained across many later cycles. Each of those cycles
`determineAdjustment` early-returns at `requestCount < effectiveSampleSize` (the sample was
reset and has not refilled) **without touching `adjustment`**, and `climb` re-applies the
carried remainder. Once the sample refills, a fresh `determineAdjustment` overwrites
`adjustment` with a new decision. This looks like "a stale adjustment re-applied without a
fresh hit-rate sample," but it is the completion mechanism for a work-capped transfer.

The symmetric give-back after the transfer loop (`mainProtectedMaximum += quota;
windowMaximum -= quota`) keeps the partition sum (`windowMaximum + mainProtectedMaximum +
implicit-probation == maximum`) constant — the maxima track the *partial* transfer that
actually happened (added by "Fix bugs in adaptive policy"). Three consequences
worth not flagging:
- **Pinned leftover.** If the carried `quota` is smaller than the policy weight of every
  candidate (e.g. `quota = 1` while all entries weigh 100), the loop moves nothing and
  re-stores the same value, so the window stays put until a real sample overwrites
  `adjustment`. The window genuinely cannot grow by a fraction of an indivisible heavy entry.
  `increaseWindow` may already have demoted protected entries against its provisional cap.
  Giving back the quota restores the caps, not those entries' positions; later promotion depends
  on accesses and available protected capacity.
- **Probation is the implicit slack region.** The transfer draws from both probation and
  protected but only decrements `mainProtectedWeightedSize` for protected moves, so probation
  absorbs the difference between the window-maximum shift and the protected weight moved
  (`Δ windowMaximum == total weight transferred` holds exactly).
- **The quota is a soft knob, not an accounting invariant.** `quota` is how much room the
  climber may borrow from the other region for a probabilistic guess about an unknown future;
  taking a little too much or too little is meaningless. A node carrying a transient negative
  `policyWeight` (a same-key `UpdateTask` reordered against its predecessor — see "Two weight
  fields") passes `quota < weight` and *inflates* the quota via `quota -= weight`, so the
  give-back can overshoot and move `windowMaximum` / `mainProtectedMaximum` opposite to the
  commanded direction, or out of `[0, maximum]`. That is not a defect and must not be clamped:
  the partition sum still holds, the region *weighted sizes* stay exact (they debit the same
  snapshot they credited), a negative `windowMaximum` / `mainProtectedMaximum` only makes
  `evictFromWindow` / `demoteFromMainProtected` drain that region, a policy-quality wobble. An
  out-of-range cap walks back only by the weight each later transfer moves: the
  `min(adjustment, donor)`, `<= 1` and `max(0, …)` guards stop a call from pushing it further
  out, they do not pull it back. A swing larger than a cycle's transfer (one key's weight
  swinging by more than the window holds) therefore suspends the split for many cycles, the
  window cap above `maximum` idling `evictFromWindow` while `evictFromMain` still bounds the
  total; the verdict does not turn on the duration. The invariant that matters is
  that `policyWeight` *converges*, so a region's size keeps reflecting the entries inside it;
  how a mid-flight snapshot lands on the quota does not. Clamping the quota also would not
  restore a reservation — it just relocates the inaccuracy from the maxima to the transfer
  volume. The duration of the excursion does not change this ruling.

The hardening companion to this: `ReactiveClimber.samplePeriod` guards the small-cache
`ratio` against a `0/0` NaN (when both the maximum and step size are zero). The NaN would
otherwise zero the effective sample size, defeat the sample guard, and poison
`sample.previousHitRate`. Neither construction nor reactive decay reaches that state.
Generated constructors call `WindowClimber.resized(maximum())`, which seeds a step of at least
`2.0`, including for `maximumSize(0)`; decay never rounds it to exactly `0.0`. Keep the guard
as defensive hardening. `BoundedLocalCacheTest.adapt_smallCache_zeroMagnitudeDoesNotPoisonHitRate`
explicitly forces the zero step.

**The climber commands in `double`; the cache applies `(long)` of the command, truncated
toward zero once at publication.** Positions, region maxima, and the walk's base are `long`, and
position identity is band-based (`Reading.stableBand`, 2% of the maximum), so a command's lost
fraction is not itself an error. Two consequences follow and are accepted: `walkStep`'s
base-crossing predicate reads the continuous command, so a reversal whose truncated landing is
exactly the base fails the walk one sample earlier than an integer predicate would (the same
ending, one sample cheaper); and the 2% floor is a `double`, so the integer window rests one entry
below it (pinned by `walkStep_floorClamp_landsOnFloor` and
`walkStep_floorBasedWalk_endsAtBudgetWithAFullUndo`), and at maxima above 2^53 weight units the
floor comparison has a rounding band of a few units, which is unreachable.
Don't make the floor or the predicate integral.
**Undo accounting closes in integral published commands:**
`undoRemaining` is a `long` charged with each return command as published, not with the
fractional capped stride. Charged with the fraction it closed short of the base by the cap's
fraction per capped stride (8,192: 2,457 + 2,457 + 84 for a 5,000 return), and at a permanently
starved corner, where every deep-rung probe fails and undoes, that re-based each cycle 1–2 entries
toward the probed direction, a slow creep toward the corner boundary. Pinned by
`probeEnding_adjudication_wrongSignFailsAndDoubles` (the commands sum to the distance).

**Physical undo arrival is best effort.** The cache can retain unapplied movement when an entry
does not fit or the transfer budget runs out; the next completed sample replaces that carry.
Several capped strides can each lose a remainder, and later probes can inherit the resulting
landing. There is no one-entry bound per return or across returns, and the transfer-cap case also
affects unweighted caches. Retaining the base and reconciling actual movement was measured in two
forms: bounded to the original return duration, or continued until arrival/nonprogress. Across ten
weighted cells at eight seeds, mean object-hit-rate changes were only -0.050 to +0.060pp, while the
latter prolonged retreats and showed a throughput slowdown signal. Retain the approximation on
that evidence, not an assumption that displacement is harmless or confined to tiny caches. See
[reconciling failed-probe returns](hill-climber.md#reconciling-failed-probe-returns) for scope and costs.

**Async load completions replace quietly.** A completed future's `handleCompletion` (and the
bulk `fillProxies`) calls `replace(..., quietly= true)`: the UpdateTask finalizes the weight and
expiration but skips `onAccess`'s sketch increment and climber hit counters. The entry already
paid its miss at insertion; counting the completion as an access doubled the key's per-load
admission frequency and window-attributed one synthetic, write-buffer-lossless hit per miss —
measured at up to −38.6pp (w50) on the density climber and −12.7pp (corda+loop stress @ 512) on
the reactive climber. A
material quiet update (weight changed, or the write time moved beyond the 1s tolerance) routes
through the UpdateTask and still reorders the deques; an immaterial one skips policy work.
With access expiry alone, a slow same-weight completion can leave a live head ahead of older
expired entries when the tail is newer. Cleanup can defer reaping those entries until the head
is reordered or expires; reads still filter them. This is the same accepted delayed reaping as
when a read-buffer reorder is dropped. User-initiated writes remain loud by design. Don't re-add
access recording to the completion path, and don't flag the immaterial-completion skip as a
missing reorder/refresh. The quiet completions are pinned by
`BoundedLocalCacheTest.asyncCompletion_doesNotRecordAccess` and
`asyncBulkCompletion_doesNotRecordAccess`, the immaterial skip by
`ExpireAfterAccessTest.quietCompletion_staleOrder_defersPhysicalExpiration`.

The `tryRefresh` completion's remap is quiet the same way (`RemapHints.quietly`, honored at
`remap`'s update dispatch): the triggering read already recorded its access, so a loud reload
completion double-counted every refresh-eligible read into the sketch and the climber's hit
sample (1000 reads → 2000 of each once past the refresh interval). A reload finalization is
bookkeeping, not a usage. Manual `LoadingCache.refresh` / async `tryComputeRefresh` completions
are unchanged (explicit per-call API action, no read-stream amplification); revisit only with a
measured skew. Pinned by `BoundedLocalCacheTest.refreshCompletion_doesNotRecordAccess`.

A committed refresh completion always takes the material branch, so `remap`'s immaterial one is
quiet-capable but unreached in production (a rejected one returns at the `preserveTimestamps`
exit, before the dispatch). `refreshIfNeeded` requires `refreshAfterWrite`, which
makes `exceedsWriteTimeTolerance`'s refresh disjunct true at every completion: either the
configured duration is within the 1s tolerance, or the refresh fired because the entry aged past a
duration longer than the tolerance. The `quietly` guard on that branch is not defense-in-depth, it
is the same contract `replace` implements for the async completions, whose callers do not require
`refreshAfterWrite` and do settle immaterially. Don't delete it as dead code; it is pinned through
the `compute(..., hints)` seam by `BoundedLocalCacheTest.remap_quietly_doesNotRecordAccess` and its
loud twin.

**In-place reloads record a climber miss.** `computeIfAbsent`, `compute`, `put`, and `putIfAbsent`
reuse a node when its entry has expired or its value was collected. Their `UpdateTask` uses
`Access.RELOAD` to increment the sketch and record the miss an `AddTask` would record after
physical removal. `replace` rejects dead entries. `Access.QUIET` takes precedence for internal
refresh completions.

For caches with size eviction, a nonquiet reload must use `UpdateTask` even when the weight is
unchanged and timestamps are within tolerance: the read buffer always records `Access.HIT`.
Access expiration without write expiration exposed this missing case in `remap`;
`expiredRemap_recordsClimberMiss` covers both expiration modes.

Steady contamination can cancel in cross-sample rate differences, but it biases the density
tier's within-sample regional ratio. In an earlier synthetic reuse study (maximum 512, reuse
gap equal to expiry), misattribution moved the converged window from 402 entries to 5 across
all seeds and both maintenance lags. Nearly all false hits were in main, and reloads rose from
4.2% to 13.6%. Those measurements concern the earlier reload-accounting fix, not the
same-weight `remap` case. No end-user hit-rate loss has been established for either case.

The simulator's `product.Caffeine` uses neither expiration nor reference values, so its gate
cannot exercise this path. Pins: `BoundedLocalCacheTest.expiredReload_recordsClimberMiss`,
`expiredRemap_recordsClimberMiss`, `expiredPut_recordsClimberMiss`, and `put_recordsClimberHit`.
They also check the sketch increment, which a quiet update would incorrectly suppress.

**Random admission of rejected candidates.** The TinyLFU admission filter admits 1 in 128
candidates of frequency 6 or more that would otherwise be rejected. This is the HashDoS
protection: an entry whose frequency hash collisions have raised, whether it is the victim or was
admitted as an inflated candidate, is eventually evicted rather than holding its place, by a warm
candidate's draw or by a window increase that moves the probation head. It lets the inflated entry
leave the cache; it does not prevent its admission, nor keep a colder working set from losing hit
rate until then (see [ruled-out](ruled-out.md#core), *Eviction and maintenance*).

## Climber review constraints

The current machine and its rejected alternatives are described in [hill-climber](hill-climber.md)
§4–6. Preserve these distinctions when changing related branches:

- **Recovery takes samples.** A density sample is 4× maximum requests; typical log error of
  1.5–2 yields steps of 4–6% of maximum. Descending from an 80% window takes 13–16 samples,
  or 52–63× maximum requests. On ten frequency-optimal cells, 41 samples recovered 73% of
  an 80% plant, two samples recovered 2%, and 4× replay cut the deficit 3–8×. Density recovered
  roughly twice as much as reactive. Shortening the period needs a measurement of its jitter cost.
- **Reactive reversal substitutes for a floor.** The reactive tier can reach a one-entry
  window; `Reading.floor`'s 2% floor belongs only to density. A banded reactive law without a
  floor drove corda from 30.96 to 1.13. Any change that sustains its runs must revisit the floor.
- **Setpoint density has an accepted burst bias.** Budgeted transfers can leave actual window
  occupancy above `windowMaximum`, inflating its density. Candidates still pass `admit` and
  `LocalCacheSubject` checks the bound at quiescence. Do not substitute occupancy without measuring.
- **References differ by purpose.** Up-probes freeze probation density and its sample length
  at arm, scaling the baseline to the live sample length; down-probes compare one sample.
  Starvation-walk deviation pricing stays live. Audits freeze their rate reference and use a
  raw-sample streak plus one beat-base test. The rail's `3×deviation` price is separate.
- **Each layer owns its state.** Crash streaks and ladders belong to their walk. Non-crash
  endings clear only that layer's streak, so alternating crash/budget endings do not repeatedly
  get tolerance. Crashes never double the audit clock. Stillness alone advances that clock;
  moving samples decrement its run by one rather than reset it. Only interior-chosen directions
  update the alternation bit; a due audit pre-empts a refractory hold.
- **Walk exits use different bars.** Audit crash abort is a level test against the arm's frozen
  rate, with 5pp depth capped at `AUDIT_BAR_FRACTION` of that rate. Reversal is a first-difference
  test, priced by `AUDIT_BAR_FRACTION × max(baseHitRate, noiseBand)` under the same absolute cap.
  That fraction is `0.15 × VETO_MARGIN_SCALE`; widening the bars failed the measured controls.
  A floor-based walk can miss `crossesBase` through integer rounding; budget expiry gives the
  same FAILED price and full return command, pinned by
  `WindowClimberTest.walkStep_floorBasedWalk_endsAtBudgetWithAFullUndo`.
- **Anchor discard and metric reset stay paired on crash-scale shifts.** The inherited EMA is
  about 80% old regime. A distant crash keeps the claim and reference. On-anchor `resync` runs
  even during return drain; planting waits for both a walk and its pending undo to finish.
  Symmetric claim aging lost 11.9pp on the ramp control; one-sided aging disarmed the rail.
  The pairing also holds inside a starvation walk, whose crash and reversal bars the reset widens
  to their cap: a census of the battery found seven such stand-downs, all on gains, which neither
  bar judges, and skipping the reset through 38 of them on seeded runs changed no hit rate.
- **An audit judges against the position it leaves.** `Walk.baseSmoothedRate`, not `Anchor.rate`,
  is its baseline (`ghostclaim` 31.2 → 48.5; `cp_w100` +2.0). Discarding a claim on a still swing
  loses retreat recovery (`moat_h3000`, −0.7 to −1.9 on all eight seeds); resetting the metric
  while keeping the claim sends the rail to a dead anchor (`ghostclaim_p30` 41.2 vs 49.2).
- **A return retests its frozen claim only at its original position.** `RETEST_SETTLE = 2`
  avoided the seed losses of 1 and 3; `ghostclaim_p35/p40` improved 31.7 → 33.9 and 31.4 → 33.5.
  Retest follows `anchor.returning`, rechecks `isAt`, and is cleared by both `discard` and `plant`.
  Clearing only on stand-down misses budget-expired returns and confirmed-position replants
  (#2002). Do not retest a claim after its anchor has moved onto a position the return never reached.
- **A reversed starvation confirm is a completed experiment.** Escalate its ladder and hand
  to density with zero refractory; rewarding it restarted a recurring dither (668/881 confirms,
  `bandtrap2` −4.4pp and an absorbing `shallowmoat`). Accepted costs include `arc_DS1` −0.7,
  `deadphase` −0.2, and `norank_rep_r6` seed 3 falling 41 → 20 while seven seeds were unchanged.
  The unlanded `wedgeshift` guard needs a holdout. Only deepest-commitment, audit-grade confirms
  park; other starvation confirms keep their density handoff.
- **Park and refractory scopes remain narrow.** A parked audit covers its own walk's crash-scale
  move, but an external shift and undo arrival still judge the park (`demoflood` −1.9 if widened).
  Only a starvation undo arms the starvation refractory. Removing audit-undo rearming bought
  `widepin` +5.1, `rep_r6` seed 3 +5.4, `shallowmoat` +1.1 for `metronome` −0.9,
  `balloonflip` −0.3 and `cp_w050` −0.55.
- **Repeat confirms deepen rather than reward.** Per-direction memory tracks the farthest
  confirmed window; starvation failure/crash clears it, audit endings and anchor discard do not
  (`absolve_p8` 27.95 → 46.3). A park's first audit follows its confirming direction only while
  the park and smoothed-rate guard still hold. Consume that exception at arm; later audits
  alternate. Raw-rate substitution fails `absolve_p12`; unguarded direction costs `moat_h5000`
  1.75pp and fails `climbtrend_up` / `whisper_mod_p6`.
- **Main-space experiments already priced the alternatives.** Across 276 cells, plain-LRU main
  lost 93.1pp net (mean −0.337); SLRU won >1pp on 40 cells versus nine, 38/46 traces preferred it,
  and N=3 had no sign flips. Partial promotion gates were worse than either extreme (−25.7/
  −20.3pp tails), because sparse protected entries stay outside probation's victim pool.
  The 80/20 split and one-hit promotion beat alternative constants; a perfect per-cell oracle
  was only +0.21pp after the max-of-N noise floor, with winners changing across sizes on all
  46 traces. Wrong constants cost −6.16pp to −25.72pp. Probation stays near 19.8%; the density
  window borrows protected capacity over roughly [2%, 80.2%].

Audit confirms park without a parting steering step; starvation confirms normally do neither.
The room check and walk use `Ladder.stride`. Before changing floor-crossing arithmetic, use
seeded admission comparisons to distinguish a repair from a shifted probabilistic outcome.

## Expiration

**EXPIRE_TOLERANCE = 1 second.** Expiration is a maximum lifetime,
not a minimum hold time. Like ScheduledExecutorService, the timing is never exact.
The tolerance applies to multiple per-entry timestamps:
- `writeTime` reorder decisions when a write updates a live value
  (`exceedsWriteTimeTolerance`) — avoids write buffer saturation from rapid timer wheel
  rescheduling, ~4x throughput on write-heavy workloads. A write over an expired or collected
  value is a creation and restarts the write time.
- `accessTime` updates on the read path — avoids cache-line true-sharing on a hot
  entry under `expireAfterAccess`. When the configured duration is `<= tolerance`
  the skip is bypassed so tiny expiration windows still behave exactly.
- `variableTime` updates on the read path — the same saving under an `Expiry`, with the same
  bypass. Only an extension is skipped: a read that moves the deadline earlier is stored, since
  skipping it would serve the entry past the deadline the `Expiry` asked for. An unchanged
  deadline is not rewritten, even inside the bypass. Under `Expiry.creating` or `writing` every hit
  in an entry's last second keeps its deadline, and rewriting it was a CAS that cost ~45 ns per hit
  on 8 threads. The skip is pinned by
  `BoundedLocalCacheTest.expireTolerance_variableTime_skipsForUnchangedShortDuration`, and the
  bypass of a small extension by `expireTolerance_variableTime_bypassedForShortDuration`.

**A `put` dates a new entry from its call, not its insertion.** The create path reads the clock
when it builds the node, before `data.putIfAbsent`, and a retry after a node-monitor wait reuses
that node. An insertion that waits on another thread's bin (a same-key computation that returns
null, a bin neighbour's computation, a synchronous eviction listener in maintenance) publishes the
entry already aged by the wait, so it expires early by that much, or is a miss on the next read
and an `EXPIRED` notification when the wait outlasts its duration. That is not a defect: the
contract does not say when the clock starts, and either placement satisfies it. The caller obtained
the value before the call, so after an hour's wait the value is an hour older, and dating it from
the call does not overstate its freshness. A computation dates its result after the function
instead (#191), because the cache produced that value under the lock. The price of a back-dated
insert is in the order deques: appended at the tail with the oldest time, it can linger unreadable
behind live heads until they expire, in write order as in access order, with size eviction
reporting it as `EXPIRED`. The write-order scan used to relink every fresher live head to reach it,
a walk not charged to the expiration budget; it now moves a dated live head only when the entry
behind it has expired, so each relink precedes a counted eviction. A writer that waited for
`evictionLock` in its own assist links such a tail just before its scan, and the walk under the
lock aged the next waiting writer's entry in turn: with a 1s duration and thousands of inserting
callers the cache stayed collapsed after a burst in 4 of 5 runs, and in none of 4 with the narrower
check. Pinned by `BoundedLocalCacheTest.expireAfterWriteEntries_agedTail_keepsLiveOrder`, and the
requirement that the head be fresher than the tail, without which a head is moved behind a younger
live entry and outlives its expiration there, by
`expireAfterWriteEntries_headOlderThanTail_keepsLiveOrder`.

**ASYNC_EXPIRY = ~220 years** (`Async.java`). Computing futures get this sentinel
duration to prevent expiration during async computation. The `isComputingAsync()`
check tests both the `isAsync` flag AND whether the future is complete. A ready value
keeps the sentinel until its completion handler finalizes the entry, which runs after
the synchronous stages that callers attached during the load and, for a `getAll` proxy
that its caller completed early, only once the bulk load fills it. So the expiration
scans move a head that still holds the sentinel, not only one whose future is
incomplete: stopping there left the expired entries behind it resident and unnotified,
and armed the pacer for a full duration (#2035). Pinned by
`cleanUp_asyncCompletion_doesNotExitEarly` and
`getAll_earlyProxyCompletion_expiresEntriesBehind` in `ExpireAfterAccessTest` and
`ExpireAfterWriteTest`, and by `ExpirationTest.schedule_asyncCompletion_nextExpiration`.

**The sentinel also records that a load has not been accounted for, so every
read-extension path preserves it.** `AsyncExpiry.expireAfterUpdate` routes to the
user's `expireAfterCreate` when `currentDuration > MAXIMUM_EXPIRY`, which is how
`handleCompletion`'s quiet replace tells a first load from an update. `AsyncExpiry`
cannot make that distinction on a read: it keys off `getIfReady`, so once the value
arrives it delegates and returns a real duration. The guard therefore belongs in the
cache, and both `tryExpireAfterRead` and `expireAfterRead` carry it (`isAsync &&
currentDuration > MAXIMUM_EXPIRY` returns without consulting the `Expiry`). The
window it covers is not the in-flight state, which `AsyncExpiry` handles: it is the
value arriving while the completion waits on the node lock a `putIfAbsent` is
holding. Consuming the sentinel there also hands the user's callback a 220-year
`currentDuration`, and an `Expiry` that returns what it was given, `Expiry.creating`
among them, then pins the entry for that span instead of expiring it after its
configured duration.

**The completion finalizes only what the insertion deferred.** `handleCompletion`
finalizes an entry with a same-instance quiet `replace`, which lands on the update path.
For a future that was in flight when it was inserted that is the entry's first and only
evaluation, since the install stored the sentinel and `AsyncExpiry` routes it back to
`expireAfterCreate`. This includes an incomplete future replacing a ready value: it begins a
pending lifecycle, then receives creation expiry on materialization. `AsyncTest.asyncExpiry_pending`
pins a pending update discarding a real prior duration; `asyncExpiry_completion` pins the
subsequent creation callback. A future that was **already complete** when inserted was weighed and
dated by that write, so finalizing it again charged the creation as an update: the user's
`expireAfterCreate` ran at the install and their `expireAfterUpdate` a moment later, and
the update's duration is the one the entry kept. Measured with an `Expiry` of 1h on create
and 1m on update, `put(k, completedFuture(v))` and a loader returning a completed future
both produced a 1m entry where the synchronous cache and an in-flight future produced 1h.
So the callers pass whether the insertion deferred its accounting and the completion skips
the replace when it did not. A ready future replacing a live entry likewise takes one
update rather than two. Reachability is not exotic: any loader that can answer without I/O
returns a completed future.

Three things about the shape are load-bearing. **The readiness is read before the store**,
because a future observed as ready before the install was ready when the install evaluated
it, whereas one observed afterwards may have completed in between, and skipping there
leaves the entry holding weight 0 and the sentinel permanently (measured: moving the read
after the `put` stranded 2,950 of 20,000 entries against a completion race, versus 0 of
500,000 with the read where it is). **The decision cannot live in `AsyncExpiry`**: its
`expireAfterUpdate` receives the key, the new value and the current duration, so a
completion's `replace(k, f, f)` and a genuine `put` of an equal ready future are identical
from inside it; the sentinel test only works for the deferred case because the entry still
carries the mark. **And it must not be `AsyncExpiry.expireAfterCreate` deferring every
creation** — the synchronous view's `asMap()` compute family installs completed futures
with no completion handler at all, so deferring strands them at the sentinel and the user's
`expireAfterCreate` is never called (9,013 failures across the narrowed async matrix when
tried).

**The flag is conservative rather than exact, so the write re-tests the mark.** Reading
before the store rules out one direction only. A future observed as ready was ready at the
install, but one observed as unready may still complete before the install evaluates it, and
the stale flag then charges as an update a creation the install already accounted for.
Measured on the shipped defaults with an ordinary future and an `Integer` key, four to nine
puts in every 200,000 take that path, and a key whose `hashCode` completes the future makes
it deterministic, yielding a 59s entry for the 1h/1m `Expiry` above. No read point fixes it,
since readiness is monotonic and neither side of the store is the observation the install
used, and narrowing the window is not a repair. So `replace` asks the entry instead. A quiet
write, which only a completion performs, preserves the variable time when the entry no
longer carries the sentinel, and still finalizes the weight and the write time. Nothing else
can have cleared the mark, because the two read-extension paths above return early on it.

**MAXIMUM_EXPIRY = ~150 years** (`Long.MAX_VALUE >> 1`). User-provided variable expiration
durations are clamped to prevent nanoTime arithmetic overflow; fixed `expireAfterWrite` and
`expireAfterAccess` durations are stored as given (see *Timing and arithmetic* in
[ruled-out](ruled-out.md) for a near-`MAX` one under a scheduler). `now + ASYNC_EXPIRY`
overflows to negative after ~73 years of JVM uptime, but this is within the
documented assumption that JVM instances don't run for 73+ years continuously.

**accessTime uses opaque write, not CAS.** CAS on every read would cause contention
storms on hot entries. Backward movement only causes benign early expiration, which
is acceptable. Variable time CAS (`casVariableTime`) is justified because
`expireAfterRead` can change duration arbitrarily.

**Read-path expiry extension can briefly resurrect a just-expired entry — accepted.**
A reader that observed an entry live and then extends it (`tryExpireAfterRead`'s
`casVariableTime` for variable expiry, or `setAccessTime` for `expireAfterAccess`) can land
the extension just after the entry crossed its boundary, leaving it visible slightly later than
expiry. This is inherent to lock-free read-extension over lazy expiration: the expired entry
keeps its timestamp until maintenance removes it, so the CAS — which only checks the field is
unchanged — cannot reject an expired entry, and any fresh-clock guard before the write still
races a context switch between the read and the write; only a read-path lock (rejected) would
close it. The window is a few instructions for a normal `Expiry` callback; a wide one requires a
slow `expireAfterRead` (callback misuse, like a slow `Weigher`). So "never visible later than
expiry" is best-effort for read-extension — the over-stay is bounded by one duration and
self-heals on the next maintenance. The variable-expiry CAS does re-read the clock, for a
different trigger: a write that made the deadline due, such as `setExpiresAfter(key, ZERO)`. The
read loads the deadline its CAS expects after its own clock read, so without the re-read it
could expect the write's due deadline and replace it, losing the end (2.6-3.1% of ends with two
threads polling the key under `Expiry.accessing`). A due deadline stored before that load is due
by the later clock read, and one stored after fails the CAS, so this case is closed rather than
narrowed (none of 300,000 ends); for the clock alone crossing the deadline the re-read only
narrows the window above. Only an extending read pays it, which is every read when the duration
is within the tolerance (about 23% on such reads, single-threaded); loading the deadline before
the read's clock instead cost about 3% on every read whose `Expiry` never extends. Pinned by
`ExpirationFrayTest.variableExpiry_setExpiresAfterZero_concurrentRead` and, for the bulk scan,
`ExpireAfterVarTest.getAllPresent_concurrentEnd`.
(Distinct from the `node.getValue() == value` value-identity check that `casVariableTime`
*does* carry: it stops a read duration rebinding onto a *replaced* value and is load-bearing;
keep it. It covers a replacement during the `expireAfterRead` callback because a `loadLoadFence`
orders the deadline the CAS expects before the value it checks, pairing with `setValue`'s
`storeStoreFence` as `hasExpired`'s fence does. Without it, aarch64 satisfied the value load first,
so a reader saw the replacement's deadline with the old value, passed the check, and gave the
replacement the old value's read duration, later than its own when that duration is longer
(`ExpiredReadTear.ReadExtension`). It does not cover a replacement in the few instructions between
the check and the CAS: an update that keeps the exact deadline, as an `expireAfterUpdate`
returning `currentDuration` does, leaves the timestamp the CAS compares unchanged, so that
replacement takes the read's duration, a same-deadline rebind bounded by one duration like the
over-stay above. The adapter accepts the same race for its native timer.)

**Bulk reads evaluate expiry at a single scan-wide `now`, by design.** `getAllPresent`
(and `containsValue`) read `expirationTicker()` once and reuse that `now` for every
element's `hasExpired`/`setAccessTime`/`tryExpireAfterRead`. This gives the batch
*internal consistency* — every key judged at one instant, a point-in-time snapshot. A key
late in a long scan can therefore be returned present just after a concurrent single-key
`get` (fresh `now`) reported it expired (a LATE-direction over-stay). That's accepted
best-effort: a concurrent single-key read can always disagree with a bulk read on a
boundary entry under lock-free expiration, the over-stay self-heals on the next
maintenance/access, and it lasts no longer than the scan (measured at up to about 2 ms for
10,000 keys and 140 ms for 1,000,000), inside `EXPIRE_TOLERANCE` unless a *user*
`Expiry.expireAfterRead` callback is slow (callback misuse) or a refresh-due key's reload runs
inline, which adds the reload to the scan, so a later key that expired during it is still returned
(see [Refresh](#refresh)). An extending read re-reads the clock before its CAS (above), so a key
that expired, or that a write ended, during the scan is reported but not extended, at one clock
read per extension rather than per element. Don't "fix" this by re-reading the ticker per element
or after each inline reload: either judges keys of the same call at different instants (a
downgrade of the snapshot), and the first adds a `nanoTime` read per key on the hot path.

**A removal's cause is attributed at the instant that removal is performed, and `clear()` is not
an exception to that.** `clear()` reads the ticker once and passes that `now` to `removeNode`,
which amortizes the read across the entries it removes under the eviction lock and calls a
user-supplied `Ticker` once rather than once per entry while holding it. It is a cost decision,
not a point-in-time guarantee, and it cannot become one: the sweep breaks out as soon as
`writeBuffer.size()` reaches `WRITE_BUFFER_MAX / 2`, and every straggler goes through the public
per-key `remove(key)`, which reads its own clock. Measured on 200,000 entries with the deadline
crossed after the sweep began, one writer running: the prefix covered by the captured clock was 5
and 18 entries in two of three trials, with the remaining ~199,990 attributed `EXPIRED` by their
own reads. Uncontended, the same call reported all 200,000 `EXPLICIT`. Across methods the gap is
the same thing from outside: with a ticker stepping 1 ms per read and the deadline set midway
through, `invalidateAll()` reported 1,000 `EXPLICIT` where `invalidateAll(keys)`, a loop of
independent `remove(key)` calls, reported 250 `EXPLICIT` and 750 `EXPIRED`. So cause counts are
not comparable between the two bulk calls and are not stable within one `clear()`. The consequence
is confined to the removal cause and `evictionCount`, both best-effort. Don't read the captured
`now` as a snapshot: making it one needs an internal removal variant carrying it through the
straggler path, and dropping it puts a per-entry ticker call back under the eviction lock.

**A hit probes the value future's readiness only where the answer is consumed.** `hasExpired`
checks timestamps, so only an expired verdict needs a readiness check there. On a hit,
`getIfPresent`, `putIfAbsent` and both the optimistic and locked paths of `computeIfAbsent`
test `expiresAfterRead()` before probing the incumbent future. Without access or variable expiry,
`setAccessTimeOnRead` and `tryExpireAfterRead` both return immediately. Keep the check of the
incoming future in the async map separate from these probes. `Async.getIfReady` calls `isDone`,
`isCompletedExceptionally` and `join`, each an acquire load of `CompletableFuture.result`. C2 never
merges them. It also keeps them while every future has been seen ready, since it compiles the
other outcome as a trap, so a `maximumSize`-only async hit was paying six of them for
a result no branch could read. Measured on `AsyncGetPutBenchmark.read_only` (M3 Max, JDK 26, 8
threads, 3 forks, ABA): 238–246M ops/s before, 370–384M after, **+53%**; an acquire load is
`ldar` on arm64, so x86 should gain less. The probe count per healthy hit is 0 with no
expiration or with expire-after-write, 1 for expire-after-access and 2 for variable expiry (the
extra one is `AsyncExpiry.expireAfterRead`'s own `getIfReady`), pinned by
`BoundedLocalCacheTest.getIfPresent_readinessProbes`. Don't cache the first probe's answer to
save the second: a future can complete, or be obtruded, between the two observations.

On writes, `expirationTimeFor` skips its readiness probe when neither expiration nor refresh
is enabled. A refresh-only cache still needs the pending load's write-time sentinel.

On eviction, `evictEntry` probes only an expired victim, where the answer decides between evicting
the entry and keeping its load in flight. Without a removal or eviction listener, nothing else reads
the victim's future, so skipping the probe avoids a cache miss when that future is cold. Emptying a
1M-entry cache whose futures were scattered in memory fell from 152 to 62 ns per entry, while a
100K-entry cache with adjacent futures stayed at 30 ns (M3 Max, JDK 25). Pinned by
`BoundedLocalCacheTest.evictEntry_readinessProbes`.

**`expires` and `expiresAfterRead` are final fields, though the generated class could answer both.**
Every hit asks both questions. C2 can fold the answers into constants for one or two cache
classes. On JDK 29 EA, training the read evenly across three classes left virtual calls on the
hit path. When one class accounted for 80% or 90% of the training reads, C2 inlined the feature
checks but left a call to `getIfPresent` or its wrapper.

A copy of `GetPutBenchmark.read_only` trained on three size-bounded caches, one with
`expireAfterWrite`, one with `expireAfterAccess` and one without expiration. The expiring caches
used a fixed ticker. On the cache without expiration, the fields raised throughput from 273 to
311 M ops/s on JDK 25 and from 302 to 341 on JDK 27 (medians of five paired forks, 8 threads on
a 14-CPU M3 Max). With one class this benchmark showed no measurable change, though a separate
eight-reader test on JDK 25 took 3.8% longer per hit. The fields fit in padding, so no generated
class grew. Storing the ticker too made a hit on a lone size-bounded cache take 2 to 9% longer (ten
paired forks of another probe on JDK 25 and 27, one reader, 50,000 entries, maintenance disabled).

**The expiry read protocol pairs timestamp-before-value reads with value-before-timestamp
writes.** A lock-free read must never return a value whose EXPIRED notification a concurrent
rewrite already fired. `hasExpired` is therefore timestamp-only and every lock-free reader
consults it before loading the value; a `loadLoadFence` at the end of `hasExpired` (repeated
before `tryExpireAfterRead`'s value-identity check) and a `storeStoreFence` in the generated
`setValue` hold both orders on weak memory, and `put`
stores the value before `setWriteTime` (the other rewrite sites already did). A reader that
observes a fresh timestamp therefore observes the rewritten value, closing the LATE direction.
The EARLY direction (stale timestamp with the fresh value) is one spurious miss that
linearizes between the old value's expiry and the rewrite, a 64-bit timestamp read being
atomic, unless a reader already returned the fresh value: a writer preempted between its value
and timestamp stores across the old deadline shows the value, a miss, then the value again. The
other non-linearizable windows are the read-extension resurrection and same-deadline rebind
above, the bulk single-`now` scans, a read preempted after its clock sample (it judges a value
published later against that clock, so it can return a replacement past its deadline, even one
created expired), a compute whose function outlasts its input's remaining lifetime (a
concurrent read reports the input expired before the result is stamped with a fresh clock),
and a `put` or `replace` over a live entry, which judges liveness under the node monitor before
calling `expireAfterUpdate` (a read crossing the old deadline in between reports the key absent
while the write returns or replaces that value with `REPLACED`; a few instructions for fixed
expiry, the callback's run time for variable expiry).
Each is bounded; closing them needs a read-path lock or a second ticker read per read, both rejected
above, or applying the function twice, which the compute contract forbids. Two more are accepted for
an `Expiry` whose read shortens the deadline. An update that keeps the lifetime loads the deadline
before a concurrent read's CAS and stores it after, restoring the earlier deadline until the next
read shortens it again; and a read that returns a replacing write's value judges it against the old
value's deadline, so its shorter duration loses to the write's. Both stay within a deadline the
entry was given. Closing the first takes a CAS in every update of a live variable-expiry entry
(2-2.5% on single-thread updates); the second needs that and a reader retry, and still misses a read
whose answer depends on `currentDuration`. A caller
acting on an expired verdict must exempt an in-flight async load by
probing `isComputingAsync` against a value loaded after `hasExpired` returns. `writeTime`'s
setter is opaque (it was plain, a formal tearing gap on 32-bit VMs), and the swap in `put`
shifts a nanosecond `refreshIfNeeded` window from suppressing a refresh to launching one
wasted best-effort reload, absorbed by the reservation re-check and the ABA commit guards.
Pinned by `ExpirationFrayTest.getIfPresent_expiringRewrite_neverReturnsExpiredValue` (failed
on the first iteration before the reorder), the `ExpiredReadTear` jcstress test, whose
old-modes model reproduced the tear at 0.21% of samples on aarch64 while the fixed pairing
produced zero across a tough-mode soak, and, for the fences on any hardware,
`ExpirationLincheckTest.relaxedMemory_expiringRewrite_neverReturnsExpiredValue`, which fails
under Lincheck's relaxed Java memory model when either fence is deleted. The measured price on the M3 Max is nil: the reader
fence sits within run-to-run drift on `HotEntryBenchmark`'s expiring configs, and the writer
fence is below `GetPutBenchmark.write_only`'s noise floor (interleaved baseline/fixed forks;
that cell drifts more between forks than any fence effect, so judge it with paired runs, not a
plain before/after). Don't move a reader's `getValue()` above its `hasExpired` call, and don't
reorder a writer's `setValue` below its timestamp stores.

**Expiration eviction is capped at `EXPIRATION_THRESHOLD` (1000) entries per maintenance
cycle.** `expireAfterAccessEntries` (shared across its window/probation/protected deques),
`expireAfterWriteEntries`, and the variable `TimerWheel.advance` each evict at most this
many entries (the wheel after finishing the bucket in progress), then set
`PROCESSING_TO_REQUIRED` so `rescheduleCleanUpIfIncomplete` re-arms
and the backlog drains across subsequent cycles — mirroring `drainWriteBuffer`'s cap and the
climber's `QUEUE_TRANSFER_THRESHOLD`. The cap is high enough that normal traffic never
reaches it; it only bounds the abnormal spike where a cache with no `Scheduler` goes idle,
lets a large population expire logically, then returns to traffic — one maintenance cycle would
otherwise evict the whole backlog under `evictionLock`, stalling any writer that overflows the write
buffer and assists (post "Assist maintenance directly when the write buffer is full"). The deques'
work isn't reduced, only sliced, and since eviction runs async by default the slicing keeps a single
cycle from blocking a thread too long. Sustained traffic reaches the cap only when maintenance
falls behind. With 9 or more CPUs a cycle can apply up to `WRITE_BUFFER_MAX + 1` (2,049) inserts,
more than it expires, so an expiration-only cache then retains a growing overdue backlog; with
1–4 CPUs the write buffer fills first and the writers assist, which slows them instead. At 16
reported CPUs a 20 µs `evictionListener` under 64k inserts/s expired 50k/s, the listener's
ceiling, and without a listener growth began near 7M distinct inserts/s, where 4 CPUs expired at
the same rate. The cap itself is the limit only when the executor spaces the cycles out: one that
delays each task 500 ms held expiration to 2,000/s. In each case the listener, the insert rate,
or the executor already cannot keep up, so the cap changes the symptom from slowed writers to
retained entries. Sizing it from the write buffer was rejected: it bounds the backlog only by
slowing the writers, and an idle-recovery cycle grows to 4,096 evictions at 16 CPUs and 16,384
at 64. The **timer wheel** checks the budget only between buckets: a
cycle flushes the bucket it is in whole, so it can exceed the cap by that bucket's population,
then rewinds `nanos` to `previousTimeNanos` and the next advance repeats the sweep. The repeat
re-walks the survivors that the sweep rescheduled (wrap aliases and nodes cascaded into finer
wheels), at most once per bucket holding a backlog. The current tick's bucket is the exception:
entries keep coming due in it, so while 1,000 do per cycle each cycle rewinds to the same clock
and re-walks the elapsed buckets. A budget checked within a bucket re-walked
them once per 1,000 evictions instead: 2M entries with 1–3 h lifetimes after a 2 h idle took
1,008 cycles, 185M node visits and 13.2 s, against 20 cycles, 2.05M visits and 0.16 s by
bucket, whose largest cycle evicted 697k entries in 57 ms. The overshoot is also a count of
synchronous `evictionListener` calls, each made under `evictionLock` (in the JCache adapter, an
`EXPIRED` publish): 50k entries sharing a deadline make 50,000 in one cycle, about a second with a
20 µs listener. It is accepted as bounded by the bucket's population; before v3.3 a cycle evicted
the whole backlog. Three alternatives were measured and rejected: a sweep position held across
advances was linear with a strict cap but added state to the wheel; moving `nanos` to the stopping
bucket's start instead of rewinding stranded entries, as successive stops carried the clock past
coarse buckets that were never swept; and stopping at the budget while the advance has
rescheduled no survivor held such a cohort to 1,000 per cycle, but a mixed bucket reschedules a
survivor before it reaches the budget and is flushed whole, leaving the 2M workload's largest
cycle unchanged. Leaving the current tick's evictions uncounted was rejected too: they are work
the cap amortizes, and in a paired rerun the 2M workload drained in one cycle fewer but its worst
cycle took 49 ms against 43 (27–32 against 18 with 70 s–2.3 h lifetimes after a 73 min idle).
The stall it prevents needs 1,000 coming due per cycle without pause and a large population
filed a revolution ahead of the clock: 1M entries at 68.65 s with 150k expirations/s held the
clock in 5 of 6 runs, slowing a writer that fills the write buffer about 80-fold (14 CPUs,
common pool). Pinned
by `TimerWheelTest.advance_boundedPerCycle` and
`BoundedLocalCacheTest.expireVariableEntries_boundedPerCycle`. The eviction check keeps non-expired
nodes from being evicted early. A capped cycle can briefly leave expired entries counting
toward `weightedSize`, so a same-cycle
`evictEntries` could pick a live victim over an expired one; negligible — frequency-based
selection favors the cold expired entries and it self-corrects next cycle. Don't flag the
cap as under-expiring, and don't remove the `PROCESSING_TO_REQUIRED` re-arm.

**The expiration scans hold no entry across a callback except their captured tail.** `evictEntry`
delivers the removal notification; under `executor(Runnable::run)` or the rejection fallback the
listener runs inline, and a `RemovalListener` is permitted to modify the cache, so a nested
`maintenance()` can unlink, transfer, or reorder any entry before the scan continues. Reentrancy
is not a supported style and cannot be detected or refused, so the requirement is only that it
not corrupt or wedge the scan. After `evictEntry` a scan therefore resumes from its deque's head
rather than the successor it read before the callback, and it repositions with a bare
`moveToBack`, since the entry it holds is always its deque's head. Without a nested cycle the
head is that successor, because each step removes the head or moves it behind `last`; an entry
that `evictEntry` resurrects is examined again. Resuming on the held successor fails three ways:
- An *unlinked* entry has both links null, so `unlink` runs `first = next; last = prev` and
  discards the whole deque, leaving every entry in it live in `data` and in no eviction queue.
- A *transferred* entry carries the links of the deque that now holds it, so `unlink` splices
  that deque and assigns one of its nodes as this deque's `first`/`last`. The window, probation,
  and protected deques **share one pair of link fields on the node**, so
  `AccessOrderDeque.contains` answers "linked somewhere", not "linked here".
- A successor *moved behind `last`* (a listener that renews entries and runs `cleanUp()`) leaves
  every entry the walk meets fresher than `last`, so the walk reorders them forever.
Guarding the reposition with `contains` and the queue type covers only the first two. Counting
nested cycles would need a field and would see only relinks made by `maintenance()`. Pinned by
`BoundedLocalCacheTest.maintenance_recursive_accessOrder` / `_writeOrder`,
`expireAfterAccess_promotedDuringScan_inFlight`, and
`ExpirationTest.expire_removalListener_renewsScanSuccessors`, and searched by
`ReentrancyFuzzer`. The scans now move only a head that holds the async sentinel, or a live head
with an expired entry behind it, so only the fuzzer's asynchronous caches, which hold futures in
flight, reach these failures: with the scan resumed on the held successor, each of three runs from
an empty corpus failed within about a minute, where synchronous caches alone found nothing in
three. Don't resume a scan on an entry read before `evictEntry`.

**Expiration scans re-check their captured tail after callbacks.** A scan ends once it has
examined `last`, and reorders do not consume the eviction budget, so a nested cycle that removes
or transfers `last` leaves entries cycling indefinitely under `evictionLock`. While `last` stays
linked the walk reaches it, because between evictions every step moves one entry from in front of
`last` to behind it. After `evictEntry`, a scan with work remaining checks tail membership, and
for access order the tail's queue type as well, since membership answers only "linked somewhere";
the write-order links are exclusive to the one write-order deque, so `expireAfterWriteEntries`
needs only membership. If absent, it exhausts the budget so `PROCESSING_TO_REQUIRED` starts a
fresh scan. A scan that reached its own tail needs no re-arm. The timer wheel instead uses its
field-backed `pending` sentinel and rejects nested advances with `advancing`. Pins:
`maintenance_recursive_accessOrder_removedTail` and `maintenance_recursive_writeOrder_removedTail`
for membership, and `expireAfterAccess_transferredDuringScan_inFlight` for the queue type: a nested
cycle transfers the tail into a non-empty probation while in-flight loads stay in the window.

**Size eviction may continue from a successor read before the callback.** `evictAndAdvance` reads
the node's successor before `evictEntry`, and `evictFromMain` continues from it, so a nested cycle
may have evicted that successor or moved it to another queue. The walk never repositions it: it
reads the node's links and weight and passes it to `evictEntry`, which checks identity, unlinks by
queue type behind a membership test, and calls an idempotent `makeDead`. A moved successor
therefore changes only which entry is evicted, a dead one passes through `evictEntry` without
effect, and the null-terminated deques end the walk. `ReentrancyFuzzer` reaches both cases, and a
run with its accumulated corpus failed within a minute once the walk moved the held node to the
back of the queue it was in before the eviction. Don't reposition a node read before `evictEntry`.

The wheel budget counts **only evictions**, never the cascade (rescheduling a non-expired
node to a finer level) — mirroring the deque caps, which count `evictEntry` but not the
`moveToBack` reorder. Cascading a densely-populated coarse bucket is O(n) and *not* sliced,
but it's accepted: an O(1) pointer splice with no CHM write or listener (~1–2% of an
eviction), done at most once per node per advance, and a given coarse bucket cascades only
~once per its multi-day span. The only trigger is a whole cache landing in one coarse bucket
— entries scheduled past the ~6.5-day overflow span (a JVM won't outlive it) or bulk-loaded
at startup with periodic reload (a cache anti-pattern). Debated and declined (2026-07-03):
capping it bounds a lock-hold no worse than one already-accepted post-cap eviction cycle
(the equivalent threshold is ~50–100K), for the cost of new concurrently-mutated state in
the wheel. **Critically, a cascade cap must never reuse the eviction rewind:** the rewound
re-advance re-scans the finer levels the cascaded nodes moved to and re-cascades them,
starving the eviction drain (or livelocking). Evictions can rewind because an evicted node is
gone: each rewinding cycle finishes a bucket holding a backlog or has evicted the budget from the
current tick's, so the re-traversals are bounded by the buckets swept and the evictions. Don't cap
cascades via the rewind.

*If ever revisited (needs a repro — a coarse bucket with ~10^6 live entries pinning
`evictionLock` past the eviction cap while a writer-assist blocks):* a safe cascade cap needs
a **forward-carried backlog**, not a rewind — the wheel's analog of the climber's `adjustment`
carry-over. On hitting the budget, stitch the unprocessed remainder (the current bucket's tail
plus the un-visited buckets/levels, reusing the nodes' existing variable-order links) into a
backlog list held on the wheel, and let `nanos` advance **normally**. The next advance flushes
that backlog first (evict the due, reschedule the rest), then resumes the level walk — forward
progress, nothing re-scanned. The hard part is lifecycle reconciliation between advances: a
backlogged node that gets `deschedule`d unlinks transparently (same links), but `reschedule`
must move it out of the backlog and back into a wheel bucket, and the flush must tolerate the
list shrinking under it. That concurrent-mutation surface in the codebase's most intricate
structure is why it's deferred, not the mechanism itself.

**Each maintenance cycle polls at most `REFERENCE_THRESHOLD + 1` (1,001) references per queue.**
Exhausting that budget sets `PROCESSING_TO_REQUIRED` to re-arm the backlog. Counting *polls*
keeps stale references within the budget. Each queue gets its own so both make progress.
A garbage collection can clear an arbitrary number of keys or values at once. The drain used
to run to exhaustion under `evictionLock`. With 1M weak keys cleared and enqueued at once
(M3 Max, JDK 26), one `cleanUp()` held the lock **130–190 ms**. The cap reduced the hold to
0.12–0.5 ms per cycle over 1,000 cycles. A concurrent writer completed 2.8k–81k operations
during the backlog, up from ~1,100. The extra cycles cost ~45% more total drain time.

**The cap does not bound a concurrent operation's wait.** `rescheduleCleanUpIfIncomplete` re-submits
immediately on the common pool and `evictionLock` is not fair, so the drainer barges back in
and the backlog as a whole still holds the lock (a probe acquiring and releasing every 100 µs
got in 2–92 times over the backlog, capped or not). That residual is shared with the expiration
budget and is a lock-fairness question, not a reason to drop the cap or to widen it.

**The maintenance consumer never waits for a producer's publication.** `MpscGrowableArrayQueue`
publishes in two steps, a CAS of the producer index and then a release store of the element, and
the strong `poll()` spins on that element when the index says the queue is non-empty. Both
consumers (`drainWriteBuffer` and `clear`) hold `evictionLock`, so a producer descheduled
between those two instructions — a container throttling a thread, say — stalled every other
policy operation for its whole pause and burned a core doing it. Both use `relaxedPoll()`, which
returns null instead, and JCTools offers exactly that pairing for a consumer that must not
block. Nothing is stranded: every production `offer` is `afterWrite`'s, and `scheduleAfterWrite`
runs after `offer` returns, so the passed-over task is re-armed by its own producer (IDLE →
REQUIRED, or PROCESSING_TO_IDLE → PROCESSING_TO_REQUIRED, which makes maintenance's final CAS
fail). `clear` is safe for a second reason: it already abandons the buffer once a concurrent
writer refills it past `WRITE_BUFFER_MAX / 2`, `AddTask` links only `if (isAlive)`, deque
removal is contains-guarded, and `makeDead` takes the weight from the node rather than from the
policy precisely because an update may still be buffered, so a task that outlives the entry it
describes costs a weight swing that telescopes back to zero. It ends with
`rescheduleCleanUpIfIncomplete`, which is what carries the remainder forward.

## Exception Handling

**Checked-exception conversion and the listener guards restore interruption.** Kotlin, Scala,
and Groovy callbacks can throw `InterruptedException` through `Function`, `BiFunction`,
`CacheLoader`, or `RemovalListener`; checked exceptions are a javac rule, not a JVM constraint.
`Caffeine.toUnchecked` rethrows `Error`, returns `RuntimeException` by identity, restores the
current thread's interrupt status for `InterruptedException` (JDK interruptible waits clear it
when throwing), and otherwise wraps in `CompletionException`. The default
`CacheLoader.asyncLoad` converts inside its supplier, on whichever thread the executor uses.
Conversion is used by loader chains, catch-commit-rethrow for COLLECTED/EXPIRED recomputation,
and `AsyncBulkCompleter`. Absent-key paths and `UnboundedLocalCache` propagate unchanged and need
no conversion-side repair. The eviction and removal listener guards log the failure instead of
converting it, so they restore the status before logging: the eviction listener runs on the
thread doing the eviction, often the caller's own `put` or `compute`, and a removal listener
runs on the caller under a caller-runs executor or a rejected submission. Later interruptible
calls on that thread then fail at once, including the listener's for the next entry evicted in
the same pass; that is the interrupt taking effect, not a cascade to contain. The statistics,
scheduler, and future-completion guards do not restore, since the callbacks they wrap are not
expected to wait.

**Catch-commit-rethrow pattern** in `doComputeIfAbsent` and `remap`. Both catch
`Throwable`, not just RuntimeException. When user code
(mapping function, weigher, expiry) throws after `notifyEviction` was called, the
phantom eviction is made real: the node is retired, null is returned to CHM, and the
exception is deferred past cleanup.

**notifyEviction is called BEFORE user code**, not after. This can't be reordered —
it preserves linearizability for resource-based listeners (e.g., file delete before
recreate). The catch-commit-rethrow pattern handles the case where user code then
throws.

**wasEvicted flag** in `remap`: `boolean wasEvicted = (ctx.cause != null)` is captured
BEFORE the try block because `ctx.cause` can change from null to REPLACED
inside the try. The catch block uses `!wasEvicted` to distinguish eviction-path
exceptions (commit+defer) from non-eviction exceptions (immediate rethrow).

**`remap`'s no-op exit records itself in `ComputeContext.unmodified`; the post-write dispatch
must not re-derive it.** The in-lambda short-circuit takes the exit on four conditions
(`preserveTimestamps`, a same-instance return, and no removal cause); the dispatch used to test
only the hint, so a hinted call that *did* mutate committed the mutation and then skipped its
`AddTask`/`UpdateTask`. A hinted update left `weightedSize` short by the delta forever, and a
hinted create on an absent key (the absent branch has no short-circuit at all) installed a node
linked into no deque and counted in no weight, which `makeDead` later *subtracted* from
`weightedSize` anyway, relaxing the bound by that much per cycle. Not reachable from the public
API: every caller that sets `preserveTimestamps` returns the instance it was handed, and each
insert branch returns before the hint is set. It is latent because `RemapHints` is
package-private, so nothing warns a future caller. Pinned by
`BoundedLocalCacheTest.remap_preserveTimestamps_newValueDiffers_publishesTheUpdate` and
`remap_preserveTimestamps_absentCreate_publishesTheAddition`. Don't restore a second copy of the
predicate; the exit that skips the work is the one that says so.

**`remap` same-instance return is a setter no-op, NOT a metadata no-op**. When a
user `compute`/`merge` remapping function returns the same value instance as the
current value, `setValue` is skipped, but `weight`, `accessTime`, `variableTime`,
and `writeTime` still update. This is intentional: `compute` is a mutation API,
so a same-value return is still treated as a write for expiration, refresh eligibility,
and eviction policy, subject to timestamp tolerance. The only documented full no-op is the
explicit `preserveTimestamps` path. A reader expecting `compute(k, (k, v) -> v)` to leave eviction
ordering and expiration deadlines unchanged would be surprised; the source does not call this
out, so this entry is the canonical place the behavior is documented (preferred over a source
comment).

**Value-bearing user callbacks propagate; fire-and-forget callbacks are guarded.**
`Ticker`, `Weigher`, `Expiry`, and loaders return information the cache needs, with no safe
default. Stats, scheduling, and listener wrappers can instead return an empty/default result.
Do not add containment for broken equality, hostile futures, a logging backend that throws, or
JVM errors. Logging backends report their own write failures rather than throw them to the caller
(JUL's `ErrorManager` contract, Logback's appender base, Log4j2's default `ignoreExceptions`), and
most failure paths log before they clean up. The precedent is to fix the user component (as
Quarkus did for its broken future), not add defensive code or a must-not-throw note to `Ticker`.

A value-bearing throw can land after a commit. Examples include `AddTask` / `UpdateTask`
updating policy totals before a ticker read, and refresh/async prologues reading `statsTicker`
before cleanup. Such failures can skew accounting or strand tokens/proxies; those mechanisms
are accepted under this boundary, not denied. Broken key equality can cost the size bound. A
`hashCode` that throws in `evictEntry` during an `UpdateTask` skips that update's `weightedSize`
delta, relaxing the bound by the delta for the cache's lifetime; one that throws when admission
compares frequencies stops size eviction, logging each failed cycle, until it stops throwing,
because every removal hashes the key too. Containment often invokes the same broken component.
Preserve existing targeted cleanup, including refresh completion's own-token catch; the boundary
is not a reason to remove it.

**Concurrent standard-future obtrusion is the supported exception.** Between readiness checks
and `join`, an `obtrudeException` can make `Async.getIfReady` throw. A plain-future stress run
produced 3.5M throws in 1.28B query rounds. Its narrow `CancellationException` /
`CompletionException` catch now returns null as the method promises, including to maintenance
under `evictionLock`; other hostile-subclass exceptions propagate. Completion handlers are
one-shot, so obtruding after success can leave a physical entry that queries filter. That is
accepted, although the entry never expires: `evictEntry` reads the failed future as in flight and
re-dates it with the async sentinel, so only size eviction or an explicit removal reclaims it.
`AsyncBulkCompleter.failProxies` removes before obtruding.

**A maintenance throw defers buffered work; it does not drop it.** The final CAS can settle
`PROCESSING_TO_IDLE → IDLE` on a throw, leaving unprocessed tasks in the buffer. Later writes
re-arm, and a full buffer forces inline assist. Do not force `REQUIRED` or add a re-arm to
`performCleanUp`'s throw path. The inline fallback's own write task is different: it must run
in `maintenance`'s `finally`, preserving the repair for that task's former loss.

**Executor rejection and lock contention need different epilogues.**
`scheduleDrainBuffers` deliberately does not follow rejection-fallback maintenance with
`rescheduleCleanUpIfIncomplete`. The rejecting executor cannot use the common-pool arm; a
pacer would submit to the same broken executor, where its fire-time rejection is swallowed.
Recovery relies on later activity, as documented for discarded/never-run
tasks. A drain that merely bounces off `clear`'s held lock still has a healthy executor and
must reschedule. Do not generalize the rejection exception to that case.

## Buffers

**`MpscGrowableArrayQueue` is a shaded JCTools port and is not wrap-safe; that is accepted.** At
`pIndex == cIndex == 2^63 - 256` the "is there room" sum overflows and a resize is selected on an
empty maximum chunk, stranding the odd producer-index marker so every producer spins at 100% CPU. It
needs 2^62 offers on one never-reset queue (millennia at a measured 10-20M put/sec), and upstream
master is identical. Don't harden it: `(pIndex - cIndex) < bufferCapacity` does not suffice
(`producerLimit` stores the same wrapping sum), and rolling the index back after `producerBuffer =
newBuffer` strands the consumer, which is worse than the spin.

**`StripedBuffer.offer` treats `FULL` as success and only expands on `FAILED`.** A failed CAS is
a contention hint; weak CAS can also fail spuriously. A full buffer only means the drain is behind,
which striping does not fix. Routing `FULL` into `expandOrRetry` would let one thread's
routinely-full buffer grow the table and allocate stripes nobody contends for. So a `FULL` home
stripe returns `FULL` without probing a sibling, which is what makes a stalled stripe skip that
thread's reads until it drains. Both are intended: the `FULL` return is the signal that tells
`afterRead` to drain. Don't make `FULL` probe for another slot.

**A thread's starting stripe never moves.** The probe is re-derived from the thread id on every
`offer`, so the incremental hashing in `expandOrRetry` varies the slot only within one call. This is
forced, not chosen: `ThreadLocalRandom.getProbe`/`advanceProbe`, which `Striped64` uses to
permanently move a colliding thread, are package-private to `java.util.concurrent`. Don't "restore"
the convergence search; the only alternative is a `ThreadLocal` on the read hot path.

## References

**The keyReference in a weak/soft value reference is read and written opaquely.** The
field is set during construction and, under `synchronized(node)`, mutated to a sentinel
value (`RETIRED_*_KEY` / `DEAD_*_KEY`) when the node is retired or dies. Lock-free
readers tolerate the resulting staleness window as weakly-consistent observation, but a
strong-key weak/soft-value node keeps its key *inside* that reference, so `getKey()` and
`isAlive()` read the field independently: with plain reads, a reader that observed the
sentinel and then observed the older key would judge a retired node alive while handing
out an internal sentinel as its key. Opaque access forbids exactly that, since opaque
operations on one variable are coherent, and it costs nothing at runtime because the
constraint binds the compiler rather than the hardware (opaque loads compile to ordinary
loads on x86 and aarch64 alike). The field stays non-volatile and the constructor's store
stays plain, the object not yet being published; only the accessors are opaque. A jcstress
probe was written to arbitrate first and found no violation over both weak and soft values
while exercising the window (it observed the monotonic `key`-then-retired interleaving),
so it was discarded rather than kept as a pin: the hazard is a legal compiler
transformation that a green run cannot refute.

In `setValue`, a new `WeakValueReference` is installed via
`setRelease` followed by `VarHandle.storeStoreFence()`, then the old reference is
cleared via `ref.clear()`. The fence prevents the old reference's `clear()` from
being reordered before the publication of the new reference. Without the fence, a
reader that re-reads the same reference and observes a cleared referent cannot
distinguish "the clear was already committed" from "the clear's store buffer is
ahead of the new reference's publication" — breaking the `getValue` re-check loop
invariant. The reader's `loadLoadFence` pairs with that ordering through the observed clear;
this does not require first acquiring the replacement reference. See
[RA fences and their specializations](https://gee.cs.oswego.edu/dl/html/j9mm.html).
`setRelease` alone orders the new reference's constructor writes before
the publication, but does not constrain the subsequent `ref.clear()` against any
racing reader (#1820, confirmed on aarch64 M3 Max via JCStress IntermittentNull test).

In the constructor, a plain `VALUE.set` is used since the object itself is not yet
published. Strong-value setters also use a store-store fence, to order the value before
subsequent timestamp stores as required by the [expiry read protocol](#expiration);
they have no reference-clearing operation to order.

**Weigher.boundedWeigher** wraps all user weighers and enforces `weight >= 0` at
runtime via `requireArgument`.

## Concurrency

**`maximum`, `weightedSize` and the fixed expiration durations have a plain reader and an acquire
reader, and no public-facing path may use the plain one.**
`LocalCacheContext.addPlainAndAcquireField` emits the plain reader as a `VarHandle.get`, which
guarantees bitwise atomicity only up to 32 bits, so a plain read of a 64-bit field can tear against
its setter's release write on a 32-bit JVM. The plain reader is for callers already holding
`evictionLock`, where maintenance reads these fields on every cycle; everything reachable without
the lock takes the `Acquire` reader (`maximumAcquire`, `weightedSizeAcquire`,
`expiresAfterAccessNanosAcquire`, `expiresAfterWriteNanosAcquire`). The durations qualify because
`setExpiresAfter` stores them under the lock. The refresh duration's setter stores without it, so
`addAcquireReleaseField` gives that field only an acquire reader. There is no way to assert an
access mode in a test, so this is a review-time invariant: check the call site's lock state, not the
accessor's name.

**No debug-mode assertions.** Runtime invariant assertions are impractical for
concurrent code — too hard to assert on a running system. Correctness relies on
testing (Fray, LinCheck, JCStress) and static analysis (ErrorProne `@GuardedBy`).

**nanoTime is monotonic.** Per JVM spec, `System.nanoTime()` is monotonic. Backward
movement would be a JVM bug, not a cache issue.

**`scheduleAfterWrite`'s IDLE arm retries its failed swap rather than acting on what it read.**
The status can advance between the opaque read and the compare-and-swap, so a writer that read
`IDLE` may find `PROCESSING_TO_IDLE`. Dropping the failed swap and calling `scheduleDrainBuffers`
anyway leaves that write with no driver: the guard sees a drain in flight and returns, while the
drain has already passed the task's slot, and its exit swap then settles the machine at `IDLE`
with the task still buffered. Retrying against the observed status routes to the processing arm,
which converts the exit to `PROCESSING_TO_REQUIRED` — the same shape the processing arm has always
used, and why the two arms now look alike. The end state it prevents was benign (the task is not
lost; the next write, a `cleanUp`, or a read that reports `FULL` drains it, which is the deferral
already priced for the maintenance-throw path and the `WRITE_BUFFER_MAX` cap) and reaching it
needs the entry store's visibility to lag the drain's loads, so this is a tidiness fix, not a
correctness one — recorded because three audit runs have now reached for this machine. `IDLE` is
written in exactly one place, the value-checked `casDrainStatus(PROCESSING_TO_IDLE, IDLE)`, so no
`REQUIRED` is ever swallowed. Don't collapse the arm back to an unconditional swap. Pinned by
`BoundedLocalCacheTest.scheduleAfterWrite_staleIdle_retriesAgainstTheObservedStatus`.

**Read recording starts with the frequency sketch.** A fastpath cache (bounded, strong keys and
values, no access expiration) starts with the disabled read buffer, so its reads skip the eviction
policy until the sketch is initialized at half occupancy, when presized by `initialCapacity`, or
when `setMaximum` makes a size-bounded cache half full. Each site calls `recordReads()`, which swaps
in a `BoundedBuffer` under the eviction lock. A test that initializes the sketch directly must call
`recordReads()` as well. `BoundedLocalCacheTest.fastpath`, `fastpath_presized` and
`fastpath_setMaximum` cover insertion, presizing and resizing.

`AddTask` and `UpdateTask` both check capacity after applying the weight. An async bulk load can
insert every key at weight zero and fill the cache entirely through completions, which add weight
without recording hits. A synchronous cache can fill by replacing entries with heavier values.
Waiting for the next insertion loses the intervening reads if recording is disabled or if growing
the table clears its counters. `EvictionTest.evict_asyncBulk` and `evict_weighted_updates` check
which entry survives the first eviction.

A weighted `setMaximum` can leave the cache above half capacity with an absent or undersized
sketch. Even an update that reduces the weight can leave it above that threshold. Sizing by
entry count costs a `data.mappingCount()` on each such task.
`BoundedLocalCacheTest.frequencySketch_weightedUpdateAfterShrink` covers both cases.

`readBuffer` is volatile, so the swap is a safe publication. A plain field is also safe: a new
buffer's constructor writes nothing, and JLS §17.4.4 makes default values visible to every thread.
But that holds only while `StripedBuffer` stays stateless at construction, plain reads have no
guarantee of ever observing the swap, and race detectors flag it (a TSAN report, #2020). An
acquire read, as `drainStatus` uses, would also suffice, but C2 compiles the two identically on
every port except PPC64, the only one where a volatile load gets a leading `sync`. The volatile
read was kept because the JLS memory model formally defines it, while the other modes lack a full
formal specification
([Lea, JDK 9 memory order modes](https://gee.cs.oswego.edu/dl/html/j9mm.html)). On an Apple M3
Max, plain and volatile measured within 3% of each other on JDK 11 and 27 in
`GetPutBenchmark.read_only`, and on 11, 26 and 27 in a harness matching it. A JDK 26 JMH run with
release-26 bytecode showed volatile 24% faster under identical inlining; it did not reproduce on
11 or 27, so it is a C2 layout artifact rather than a cheaper read.

The hit path offers to the buffer without testing the sketch. The `skipReadBuffer()` check it
replaced loaded `sketch.table`, which shares a cache line with `size`, and the maintenance thread
writes `size` for nearly every drained read. On a read-only JMH sweep of a presized 65,536-entry
cache (Apple M3 Max), removing the check took a hit from 11.65 to 9.99 ns at one thread and from
11.13 to 7.00 ns per thread at eight, and a cache under half full was no slower. Two alternatives
were measured and rejected: padding `size` 128 bytes away from `table` recovered less (12.21 to
10.35 and 10.28 to 9.02 ns/op) at 128 bytes per cache, and keeping the count in the table's
trailing slot recovered a third of the gain at one thread and none at eight, for a reason not
established.

**A cache that only collects references samples its reads.** Without a maximum or an expiration that
reads extend, a weak or soft cache has no use for a recorded read, but its reads must still trigger
maintenance so that collected entries leave when there are no writes. `Buffer.sampled()` stores
nothing and returns `FULL` on one in 64 offers at random, the rate at which a Guava segment cleans
up after reads. These caches used to fill a `BoundedBuffer` for that signal and discard the records.
In a copy of `GetPutBenchmark.read_only` with weak keys, sampling took eight readers from 559 to 786
M ops/s and one reader from 38 to 64 (medians of five paired forks, JDK 25, 14-CPU M3 Max). It also
saves the buffer, 400 bytes per cache and 5 to 6 KB after eight readers contended for it.

The chance of no `FULL` signal in *n* independent offers is `(63/64)^n`, under 1% for 300 offers
and about one in seven million for 1,000. Sampling one in 256 took a single reader to 81 M ops/s
and left eight readers where they were, but quadrupled the mean wait for a signal.

A signal lets an idle cache request maintenance. Lock contention and executor delays can postpone
cleanup. A drain that exhausts either reference queue's budget leaves the status `REQUIRED`, so
the next read can request another drain without waiting for a sample.

`DiscardingBufferTest.sampled` checks the rate and `BoundedLocalCacheTest.readBuffer_sampled`
checks which caches sample. `ReferenceTest.getIfPresent_cleanUp` checks that reads of a live
entry trigger removal of the collected ones.

Both modes are constants of one class, `DiscardingBuffer`. Neither has a body, as that would make it
a subclass of its own. This leaves C2 two receiver classes at `readBuffer.offer`, including
`BoundedBuffer`. With a separate enum for the sampled mode, C2 left a virtual call in the
three-class benchmark. With eight readers, a size-bounded cache that had not begun to record its
reads fell from 543 to 497 M ops/s, and one that had, with a maximum of 65,536, from 327 to 232,
though that one varies more (medians of five paired forks, JDK 25, 14-CPU M3 Max).
`DiscardingBufferTest.oneClass` pins it.

The maximums and weighted sizes (`maximum`, `weightedSize`, and the window and protected pairs) are
padded from the fields that a hit loads, because the maintenance thread writes them for drained
writes, promotions and climber steps. Unpadded, they shared a 128-byte line with an expiring or
refreshing cache's `ticker` and duration (`expiresAfter*Nanos`, `refreshAfterWriteNanos`) at every
alignment, and with the stats counter and the base class's `data`, `nodeFactory` and `readBuffer`
at others; a line that also held `drainStatus`, which every drain writes anyway, cost little. On an
Apple M3 Max with eight readers and a writer doing 500k put+invalidate/s, averaged over the cache's
16 alignments in a line on JDK 27, padding cut the mean time per hit (eight readers over their
throughput) from 28.1 to 24.6 ns for a size and expire-after-access cache, from 23.1 to 21.8 ns
with stats, and from 17.1 to 16.0 ns for a size-only cache, whose put+invalidate fell from 399 to
329 ns. JDK 25 agreed, except that the size-only hit was within noise there.

So `AddMaximum.supertypes` puts a class of 15 longs (120 bytes) before the class that adds the six
fields, and another between that class and its expiring and refreshing subclasses: 120 bytes per
cache bounded by size or weight, 240 with expiration or refresh. The class that adds them holds only
those longs, and its climber, sketch and access-order deques go in a class before the first pad,
because HotSpot (JDK 15 and later) places a subclass's fields in its superclass's alignment gaps:
those references leave a 4-byte gap, and a subclass's `ticker` filled it beside the counters. Each
pad is a class of its own because a class's own fields of one size may be laid out in any order (JDK
17 and 21 sort them with the platform's `qsort`, which on macOS swaps the first and last of the run;
JDK 24 made the sort stable, JDK-8341471). A size-only cache's end is left unpadded: the object
after it is the collector's choice (the eviction lock at allocation, the write buffer's leading pad
after a young collection on G1 or Parallel), and the gains were the same with either beside it.
Moving the six fields into a separate object would cost about 20 bytes, but that object shares its
line with whatever the collector places beside it, which JOL cannot check. The JDK pads its own
separate counter objects (`ConcurrentHashMap.CounterCell`, `Striped64.Cell`) for that reason.
`BoundedLocalCacheTest.evictionFields_ownCacheLines` checks with JOL that each cache holds the six
fields itself and that no other field shares their line. A missing pad fails it on JDK 11 too, but
a field that fills an alignment gap fails it only on JDK 15 and later.

## Node State

**Two weight fields**: `weight` (entry's perspective, guarded by `synchronized(node)`)
and `policyWeight` (policy's perspective, guarded by evictionLock). They're correlated
but updated at different times — this is intentional for the telescoping sum to work.

`makeDead` subtracting the finalized `getWeight()` (not `policyWeight`) and `UpdateTask.run`
being deliberately dead-guard-free are a **matched pair**: a late-applied `UpdateTask` adds back
exactly the δ that `makeDead` over-subtracted. Don't add an `isDead` guard to `UpdateTask` and
don't switch `makeDead` to `policyWeight` — either one alone breaks the cancellation.
Both `retire()` and `die()` preserve the queue-type bits, so late updates use the same region
classification as `makeDead`. The same reconciliation applies to global and regional weighted
sizes; until late updates arrive, a region counter need not equal its deque's policy-weight sum.
Because racing updates offer their `UpdateTask`s outside the node lock, out-of-order
drains can leave a live node's `policyWeight` transiently negative; the climb transfer
loops then charge that weight to their quota and over-shift the region caps beyond the
commanded adjustment (the net can even invert the commanded direction). Adjudicated
tolerated, not guarded (2026-07, `/audit-adaptivity`): the caps are the controller's
policy targets, not capacity enforcement (eviction and the total bound compare `weightedSize`
and each node's `policyWeight` with `maximum`, and eviction on the same transient before it
telescopes is the premature eviction `ruled-out.md` §Core accepts), and the split coerces back
on its own: the next completed sample overwrites the inflated carry-over, the below-floor lift
is not step-capped, and the excursion is bounded by one weigher swing per writer racing on the
key. Don't
clamp the transfer quota against negative weights, and don't "fix" the offer ordering.

**Queue type constants** are plain ints, not enums: WINDOW=0, PROBATION=1, PROTECTED=2.
The field is plain (not volatile), guarded by evictionLock.

**A lock-free read treats a retired node as absent.** A removal retires its node inside the map
computation, and `ConcurrentHashMap.get` still finds the node until that computation returns. The
iterators skip a node that is not alive, so a bulk removal (`removeIf`, `clear`) passes over one
that another thread is removing, and a read that returned it would hand back, after the bulk
removal returned, the value it passed over. `getIfPresent`, `getIfPresentQuietly`,
`getAllPresent`, `containsKey`, `entrySet().contains` and the `computeIfAbsent` and `putIfAbsent`
fast paths therefore check `isAlive()`; the two fast paths fall through to their locked paths,
which wait for the removal. The check is an opaque load of the key, coherent with the iterator's
read of it, and single-threaded hits measured no cost (`GetPutBenchmark` reads 0.991 and
`ComputeBenchmark` computing hits 1.014 of the unscreened build, medians of four paired rounds on
an Apple M3 Max, Corretto 25). Only a strong key with a strong value needs it: retiring clears a weak key's referent,
so the lookup misses, and a weak or soft value's reference, so the value check does. An audit had
ruled the filter unnecessary because a node is never retired while mapped outside the removal's
lambda, which holds only for a reader that takes the bin lock. The `Policy` metadata reads
(`ageOf`, `getExpiresAfter`) and `isPendingEviction` are not screened. Pinned by
`EvictionFrayTest.removeIf_concurrentRemove_thenRead` with its `thenPutIfAbsent` and
`thenComputingGet` twins, and by `BoundedLocalCacheTest.getIfPresent_notAlive` and its siblings.

## ConcurrentHashMap Constraints

**No recursive computations.** Writing to the cache from inside an atomic
compute/computeIfAbsent/merge callback violates ConcurrentHashMap's contract; this is
not a Caffeine bug. Detection is best-effort: encountering an empty bin's ReservationNode
throws `IllegalStateException("Recursive update")` (surfaced raw, unwrapped), as does a
recursive append detected by `compute` or `computeIfAbsent` in a populated linked bin.
Other recursive updates, including tree-bin operations, can go undetected and silently
corrupt (lost inserts, double count updates, clobbered writes). A nested insert that crosses
the resize threshold runs the resize on the computing thread, which re-enters the held bin and
abandons the resize for the life of the map, leaving misplaced keys that iteration finds, `get`
misses, and `invalidateAll()` does not remove. Never rely on the ISE as a safety net. During a
refresh completion this can orphan the key's `refreshes` token (suppressing its auto-refresh)
only if `data.compute` throws *before* `remap`'s lambda — a broken `hashCode` or a rare
cross-bin ISE (same-key recursion silently re-enters a populated bin instead); in-lambda throws
self-clean on the exits a completion can reach (the create-branch `finally` and the
present-entry `catch`). The one exit that *preserves* — an absent-branch **user-function** throw
(both siblings; ULC guards its catch with `value != null`) — a refresh completion never hits,
because its own lambda cannot throw before materialization. Either way the orphan self-heals on
the next write/removal. Don't add a catch-side `refreshes.remove` — it re-throws on the
broken-`hashCode` sibling.

The same restriction covers a read inside a computation or eviction listener that triggers an
inline refresh update or inline maintenance. Two remappers reading each other's stale key can
deadlock when completed reloads commit under the enclosing computations' locks, even with a pure
loader and the default executor, and a commit that removes a bin neighbour (a `null` reload)
leaves the computed key mapped to a dead node if the computation removes it. On an executor that
runs tasks on the caller (`Runnable::run`, a saturated `CallerRunsPolicy` pool), any read that
schedules maintenance runs the whole cycle under the locks the callback inherits. Its eviction of
the entry under computation or of a bin neighbour loses the computed value while the call returns
it, notifies the old value twice, drifts the weight, or leaves a dead node mapped; from `put`'s
eviction listener it takes the bin under the node monitor and deadlocks against a concurrent
removal or load of that key. Both are still unsupported recursive modification under the existing
warnings that these callbacks must not modify the cache; neither calls for a dispatch change,
callback-scope tracking, or another API warning. A liveness check after the callback is too late:
the nested eviction has already unlinked the map's node, so the enclosing compute writes through
stale pointers whatever the lambda returns. The check could only choose between losing the value
silently and throwing, and it cannot detect a neighbour's eviction.

The **`evictionListener` runs inside the CHM compute lambda** — `notifyEviction` is called
within `data.compute`/`computeIfPresent`, holding the entry's bin lock — so it is subject to this
rule: a listener that modifies the cache (same-key *or* other-key) is a recursive update → an ISE
(caught + logged in `notifyEviction`, so the write is silently lost) or silent corruption. The
corruption can outlive the listener: a dead node left mapped makes every later `put` of its key
throw the broken-equality `IllegalStateException`, which blames the key's `equals` or `hashCode`,
and neither `invalidate` nor `invalidateAll` removes it. The `Caffeine.evictionListener` javadoc
says "must not modify this cache." That (and the parallel
`mappingFunction`/`remappingFunction` warnings across `Cache`/`AsyncCache`/`LoadingCache`/`Policy`)
was tightened from the wording inherited from ConcurrentHashMap's `compute` javadoc — "must not
attempt to update any *other* mappings" (CHM's phrasing through JDK 13; JDK-8232652 replaced it with
"must not modify this map" in JDK 14, though `merge` still carries the old form) — which by negation
wrongly implied a *same-key* mutation was safe. The `removalListener`, by contrast, runs outside the
atomic operation (async/after the fact) and *may* modify the cache. Don't flag a same-key mutation
from the eviction listener as a corruption bug — it's documented misuse.

**CHM never hands back a stored key, so the unbounded cache notifies with the caller's
instance.** `compute` and `computeIfPresent` pass the remapping function the key the caller
supplied, and the table keeps the instance it already held; there is no API that returns the
stored one. `UnboundedLocalCache` is a thin wrapper over that map, so its `Object`-accepting
removals notify with the argument, where `BoundedLocalCache` reads `node.getKey()` and Guava's
`LocalCache` reads `entry.getKey()`. A `RemovalListener` therefore receives an equal key, not a
particular instance. The visible consequence is a cross-type equal key: with a stored `HashSet`
and an equal `TreeSet` passed to `remove(Object)`, `remove(Object, Object)`,
`keySet().remove(Object)` or `entrySet().remove(Object)`, all eight bounded and unbounded cells
removed the entry, but a correctly typed listener ran on every bounded one and none of the
unbounded ones, where the checkcast throws and `notifyRemoval` logs it as a listener exception.
Recovering the canonical key there needs an O(n) scan or a per-entry node, which is the structure
the unbounded cache deliberately does not have, so this is a boundary rather than a repair.
Identity preference in cases that lose no notification is separately unspecified.

**CHM bin blocking is not a Caffeine bug.** `compute()` locks the hash bin. If the
mapping function (cache loader) is slow, all other operations on keys in the same
bin are blocked. This is the #1 recurring user issue (~20 reports). The answer is
always: use `AsyncCache` for slow loaders, increase `initialCapacity` to reduce
collisions, or make loaders faster.

**A refresh commit waits on its bin like any write.** The commit is a `compute` run by the thread
that sees the reload complete: the `refresh` caller, or the read that triggered an automatic
refresh, when the reload is already complete; otherwise the thread completing it, such as an
executor worker. It waits out any computation holding the key's bin. `refresh`'s "asynchronously"
describes the load. Dispatching the commit with `whenCompleteAsync` would add a task per refresh,
give up installing a completed reload before `refresh` returns and returning it from the
triggering read, and still run inline under a caller-runs executor. A load that holds the bin while
waiting for work on the executor completing the reload deadlocks with the commit, as when Guava's
`CacheLoader.asyncReloading` shares a single-thread executor with the loader's own fetches; that
wiring is the application's, under the executor rule in
[standing principles](ruled-out.md#standing-principles).

**A refresh's loader holds no `refreshes` bin, so it cannot close a two-map cycle.** A write takes
`data` and then `refreshes` through `discardRefresh`, while a refresh registration takes `refreshes`
only to publish its `PendingRefresh`, reading the entry lock-free, and calls the loader after it
(*Refresh Internals*). Until the automatic and async-view registrations took that form, their loader
ran inside the bin. A loader that read a stale key then registered a second `refreshes` bin, so two
such reloads deadlocked, CHM threw `Recursive update` on one thread, and maintenance evicting a key
with a registered refresh waited holding `evictionLock`, wedging every later writer. That was
declined as a forbidden loader, since `CacheLoader.reload` bolds that loading "**must not** attempt
to update any mappings of this cache directly or block waiting for other cache operations to
complete". The ruling was reversed because the read blocked only on the cache's own registration,
native Guava completes the same loader (the facade's default `reload` calls `load`), and the move
costs a placeholder allocation and one `replace` per refresh, where reordering the internal maps,
the alternative it rejected, was never needed. The completion `handle` that does the `data` work is
still attached outside the registration, so the `refreshes` monitor is not held while it runs. A
load still holds its `data` bin, which the doctrine above covers.

**`Expiry` must not call into the cache, and carries no javadoc saying so.** The callback is
invoked under `synchronized(prior)` in `put` and under the bin lock on the compute paths. A
calculator that calls `cleanUp()` or a `Policy` ordering method waits on `evictionLock` while
holding the node monitor, deadlocking against the maintenance thread's `evictEntry`, which takes
those locks in the documented order. One that calls `invalidate` re-enters the monitor on its own
thread, retires the node, and lets the outer `put` commit into the dead entry. Neither is guarded.
The omitted warning is deliberate: computing a duration has no reason to re-enter the cache, so
the note that fits `CacheLoader.reload` and `evictionListener` would be noise on `Expiry` and
`Weigher`. Hoisting the callback out of the monitor the way `Weigher` was hoisted is not available
either, since `expireAfterUpdate` and `expireAfterRead` read the node's variable time under it and
the compute-path invocations need the atomic context.

**A `Policy` ordering snapshot, `setMaximum`, or a fixed duration's `setExpiresAfter` inside an
atomic scope re-enters maintenance on any executor.** Each takes `evictionLock` and runs a
maintenance cycle, and `Cache.policy()` forbids policy operations within another operation's atomic
scope. The eviction listener runs while its victim is still linked and counted, so a nested cycle
there evicts the same victim again, through the reentrant lock, until `StackOverflowError`: one due
eviction became 407, and the drifted counters let a `maximumSize(2)` cache hold 407 entries. From a
remapping function the nested cycle corrupts the bin like an inline eviction (see *No recursive
computations*) or deadlocks against maintenance: the computation holds its bin while it waits for
`evictionLock`, and a cycle on another thread holds the lock while it waits for that bin. Not
guarded: a held-lock check in `snapshot` would miss the listener's `cleanUp()` and the
remapping-function arms.

**`clear()`/`invalidateAll()` make no promise about an in-flight `computeIfAbsent` insert.** A
clear that walks the keys or nodes cannot see an insert into an empty bin (the CHM Traverser skips
the in-flight `ReservationNode`), so that insert survives and serializes *after* the clear. An
insert into a bin that holds another entry makes the clear wait instead, since removing that entry
takes the bin lock the load holds, so whether a clear blocks depends on hashing. Once the load
finishes, a clear that copied the keys or nodes first keeps the new entry, but one over the live
key set (the unbounded cache with a loader and no removal listener) removes it when two or more
entries precede it in the bin, because CHM's iterator reads each node's successor as it returns
that node. An in-flight *update* on an existing node is always waited for, because removing its
key takes the same lock. The unbounded cache without a loader or removal listener delegates to
`ConcurrentHashMap.clear()`, which waits for every in-flight insert and removes it; the other paths
can't see CHM's per-bin state to do the same (a fix would require forking CHM). Both orderings are
linearizable, and the `invalidateAll()` javadoc ("behavior … is undefined for an entry that is
being loaded (or reloaded) and is otherwise not present") and the wiki leave it undefined so that
neither is relied on. Don't flag the divergence.

**Eviction is async, not immediate.** After `put`, the cache may temporarily exceed
`maximumSize` until the executor runs maintenance. Use `executor(Runnable::run)` for
inline eviction in tests, or call `cleanUp()` before assertions.

That determinism has a cost worth knowing before reaching for it under load. The expiration and
window scans bound *evictions*, not traversal: `remaining--` runs only on an eviction or a
transfer, so a node the scan relinks and skips (an in-flight async load, a zero-weight entry) is
free and the walk continues past it. The default executor usually hides that, since maintenance
coalesces through the drain status and many writes share one cycle. It does not on JDK 25 and later
at a common-pool parallelism of 1 (one or two CPUs): a load completes on the pool's only worker,
which runs the maintenance it just queued before the next load, a cycle per completion as under
`Runnable::run` (priced in the ruled-out entry). `Runnable::run` removes the coalescing,
so a burst of pending async loads pays a walk over the pending set on every write in the burst,
which is quadratic across it. Fine for a test with a handful of entries; not a knob to reach for
in a benchmark or a reproduction that holds thousands of loads in flight. The expiration scans are
self-correcting once any load is finalized (they relink entries that still hold the async sentinel
to the MRU end and stop at the first other unexpired node), so their cost needs a deque with no
finalized entry at all. The window scan relinks nothing, so its walk persists while pending
entries sit at the window head; its price under the default executor is in the pending-async scan
entry of [ruled-out](ruled-out.md#core).

**Expiration and cleanup are amortized, not instant.** Caffeine performs maintenance
during write operations and occasionally during reads. For idle caches, use
`Scheduler.systemScheduler()` to get prompt expiration. This is best-effort with
no hard timing guarantees.

**No close() by design.** The `Cache` interface deliberately does not extend
`Closeable`. The cache is a data structure that becomes GC-eligible when
unreferenced. `PerformCleanupTask` is a `WeakReference` to its cache, which breaks the
scheduler→cache reference chain, so scheduled maintenance becomes a no-op
when the cache is unreachable. (JCache's `CacheProxy` is the only component
with explicit close semantics, as required by JSR-107.)

## Refresh

**Refresh returns the stale value, not the fresh one.** `get()` returns the current
value immediately and triggers an async reload. The next `get()` returns the
refreshed value. This is the entire point — hiding reload latency from callers.

**A reload stands only while the value it was given is live.** A commit replaces only the value the
reload was given, so a reload that outlasts its entry is dropped, after expiry as after a write or
`invalidate`. Installing it into the empty slot is declined for two reasons:

- The key would return with no operation of the caller's to explain it. `containsKey`,
  `remove(k, v)`, `replace` and `computeIfPresent` do nothing on an absent key and discard no
  reload, so a decision based on their result would be undone later. The outcome of `remove(k, v)`
  would also depend on whether maintenance had reaped the entry, since removing an unreaped one
  discards the reload.
- `reload` receives the old value and may return it or follow logic that `load` does not: RocketMQ,
  Cassandra and Pulsar return it when their source is unreachable. That would restore a value
  already reported `EXPIRED` for another full lifetime, as native Guava does. `refresh` of an
  absent key calls `load`, so that result may fill an empty slot.

Holding off expiration until the reload completes, as cache2k's `refreshAhead` does, is declined
too, since a reload has no time limit. Caffeine 2.x did both, by moving a refreshing entry's write
time into the future and by installing into an empty slot, and users reported each (#282, #193).
Pinned by `RefreshAfterWriteTest.refreshIfNeeded_expired` and `LoadingCacheTest.refresh_expired`.

**A read's inline reload that outlasts the entry is dropped, and the read returns the old value.**
A read returns a reload that completed before `asyncReload` returned (#688), as one does under
`executor(Runnable::run)` with the default `asyncReload`, with an `asyncReload` that does its work
synchronously, and with the Guava adapter's default `reload`, which calls `load`. When that reload
runs past the entry's expiry, the commit's `compute` evicts the entry as `EXPIRED` and takes the
absent exit, so the reload is notified `EXPLICIT` rather than installed, and the read returns the
value it read before the reload. That value was live at the read's clock sample, so the read stays
linearizable, and the next read misses and loads. Native Guava returns the reload. Installing it is
declined for the reasons above, and treating the read as a miss costs a check after every read that
refreshes and a second load in `get`.

**Refresh only triggers on access.** An idle cache with no reads will never refresh.
For proactive refresh, use `ScheduledExecutorService` with `cache.refresh(key)`.

**"Logged and swallowed" is a promise about the future's result, not about producing it.**
`refresh` documents that a failed reload is logged and swallowed, and that covers the
`CompletableFuture` completing exceptionally: the load ran and failed, the mapping is unchanged,
and the caller who ignores the returned future sees nothing. It does not cover `asyncReload`
throwing *synchronously*, which happens before there is a future at all. Those are distinct
failures. Guava and early Caffeine did not hand the future back to the caller, which is the
wording's origin; a loader that throws while merely constructing its future has a bug in the most
basic step, and surfacing it is right. Do not "fix" `refresh`/`refreshAll` to swallow a
synchronous throw from `asyncReload`/`asyncLoad`, and do not cite the declared `throws Exception`
on those methods as evidence that it should be swallowed.

**`expireAfterAccess` + `expireAfterWrite` together is discouraged.** Inherited from
Guava for compatibility. The two timestamps are independent; whichever has the
shortest remaining duration wins. Prefer `expireAfter(Expiry)` for custom logic.

## Iteration

**`EntrySet.removeIf` predicates receive immutable snapshots** (`Map.entry(k,v)`), so
`setValue` throws. Like CHM and Guava's JDK-8078726 repair, removal is conditional on the
captured value. This applies to bounded, unbounded, async synchronous `AsMapView`, and raw
`AsyncEntrySet`; both async views delegate to the inner cache's `removeIf`, like their values
views. Keep write-through entries for `iterator` / `spliterator` / `toArray`, and do not
restore the positional `iterator.remove` default for predicate removal.

**Map equality uses size, iteration over this map, and `count == expectedSize`.** The
AbstractMap shape is symmetric with HashMap for `equals`-keyed caches and costs O(n), versus
CHM's O(n+m) two-sided scan. Under `weakKeys()` it is not: the cache equals a `HashMap` holding
an equal but distinct key, and that `HashMap` does not equal the cache (`IdentityHashMap` is
unequal both ways). Two equal-but-distinct keys also make the cache equal a map holding one of
them plus an entry the cache lacks, with unequal hash codes, as Guava's `weakKeys()` cache does;
only `IdentityHashMap`'s identity pass avoids that, at the cost of making the single-key case
false both ways. The final count catches maintenance trimming dead entries after the size
prescreen; otherwise a surviving subset can incorrectly compare equal. Preserve it in
`BoundedLocalCache.equals` and the future-typed `LocalAsyncCache.AsMapView.equals`.

**`asMap()` iteration is not a cache read.** Iterators do not update access times or
frequency counters. This prevents iteration from polluting the eviction policy.
Expired entries are skipped during iteration.

**View iterators keep the next key and value, not an entry.** An entry held in a field, whether
between `hasNext()` and `next()` or to remember its key for `remove()`, escapes, so C2 allocates one
per element. Key and value traversals of an async cache's synchronous view therefore use `nextKey()`
and `nextValue()`: on JDK 25, reading the key from `next()` still allocated the entry when that call
was not inlined. Iterating the keys when the cache is unbounded fell from 48 to 0 bytes and from 13
to 6 ns per element (M3 Max, JDK 25). Once a JVM has run every cache type through the loop, the
allocation still falls but the time barely does.

**Under `weakKeys()` the key and entry spliterators still claim `DISTINCT`, and must.** The
`weakKeys()` javadoc names `IdentityHashMap` as the model for its semantics, and the JDK's own
identity-keyed map advertises `DISTINCT` on exactly those two spliterators while omitting it on
`values()`, which is the shape Caffeine matches. It produces the same triple audits report as an
anomaly: two keys that are `equals` but not `==` give `size() == 2`,
`keySet().stream().distinct().count() == 2`, and `new HashSet<>(keySet()).size() == 1` (verified
on JDK 25). Removing the flag would not be a no-op, it would be wrong: `distinct()` would then run
with `equals`, merging two genuinely distinct live entries so the stream reports fewer elements
than the cache holds. Under identity semantics the keys *are* distinct, so the flag is the correct
claim.

**Identity comparison applies to one-sided queries, never to `equals` or `hashCode`.** A
one-sided query (`remove(k, v)`, `replace(k, old, new)`, `containsValue`, `values().remove`,
`keySet().removeAll`) can be identity-based unilaterally, because the worst case is declining to
act. A bilateral contract cannot: the other side is `AbstractMap` or `AbstractSet`, which compares
with `equals` and never reciprocates, so identity there breaks `Object.equals` symmetry and buys
nothing. Measured with the cache holding one value and a `HashMap` holding an equal-but-distinct
one: at HEAD both directions of `equals` are true, while an identity-comparing `equals` gives false
one way and true the other. This is the boundary of the `_byIdentity` convention, and every method
that convention covers is one-sided. No implementation anywhere compares keys by equality and
values by identity in `equals`: `IdentityHashMap` is reference-based on keys and values alike, and
Guava's `LocalCache` extends `AbstractMap` and declares no `equals` at all.

**So value identity is coherent with no map, and that is accepted.** Under `weakValues()` or
`softValues()` the value-bearing queries compare by identity (`containsValue`, `remove(k, v)`,
`replace(k, old, new)`, `values().contains`/`remove`, `entrySet().contains`/`remove`, and through
`AbstractSet` the entry view's `equals`), while `Map.equals`, `hashCode` and the
`WriteThroughEntry` objects the views emit compare with `equals`. The bulk removals compare with
`equals` as well: `values().removeAll`/`retainAll` ask the argument collection and
`entrySet().removeAll`/`retainAll` compare the emitted entries, so they can remove an entry
`contains` reports absent or keep one, under `weakKeys()` too; `IdentityHashMap`'s identity entries
do neither. Probed against
a `HashMap` holding an equal-but-distinct value: `equals` true both ways with matching hash codes,
`entrySet().equals` false one way and true the other, `contains` and `containsValue` false, and the
emitted entry equal to the probe entry. Guava's `weakValues()` cache reproduces that row element for
element, though its `values().remove` removes by equality where Caffeine's compares identity. Both
coherent alternatives are worse. `IdentityHashMap` buys internal coherence and is
still asymmetric against a `HashMap` (`equals` false one way, true the other, differing hash codes),
which is the bilateral case above. Making the queries `equals`-based would contradict the value
semantics `weakValues()` and `softValues()` document. Reference implementations do not agree with
each other here, and the cache is biased toward size eviction rather than reference collection, so
do not raise the disagreement as a defect or propose a consistency repair.

**View equality has an accepted physical-size/logical-content gap.** Key and entry views
inherit `AbstractSet.equals` / `hashCode`. `size()` includes expired or collected entries
pending maintenance; iteration, containment, and hash code skip them. With live `a` and
pending-dead `b`, `HashSet{a,b}.equals(keySet)` can return true while the reverse comparison
is false and hash codes differ. The argument's `HashSet.equals` performs the true-returning
comparison, so overriding the view's equality cannot repair it. A logical `size()` was
rejected to preserve the lock-free physical estimate; a physical hash is unavailable once a
weak key is collected. `WeakHashMap` has the same changes-during-comparison problem.
Values views use identity equality like CHM. The same gap lets `isEmpty()` disagree with
iteration (an `isEmpty()`-guarded `iterator().next()` can throw `NoSuchElementException`),
null-pads a `toArray(new T[size()])`, and lets a receiver that compares entry sets (Guava's
`ImmutableMap`) equal `asMap()` while holding a never-cached entry per pending one. The inherited
`AbstractSet.equals` can also return true under one concurrent `put` that lands after its size
reads; the mirrored shape (physical `size()` prescreen, iterate this view, probe the argument's
`contains`, `count == expectedSize`) was evaluated and declined, since it reverses two adjudicated
rows and moves the `weakKeys()` false positive to the view. For exact comparisons, call
`cleanUp()` with no concurrent operations; under variable expiration an entry that expired
within the current wheel tick stays until the next tick (see [TimerWheel](#timerwheel)). An
additional `asMap()` size warning was declined as redundant with the cache's existing
approximation contract.

The async synchronous view has the same gap for in-flight futures, which its `size()` counts and
its iteration skips. `cleanUp()` cannot remove them, so the gap lasts until the load settles.
Receivers split by algorithm: `AbstractMap`'s size check (`HashMap`, the bounded cache, the view
itself) makes the comparison false in both directions, while `ConcurrentHashMap`'s two-sided scan,
which the unbounded cache delegates to, makes `chm.equals(view)` true and `view.equals(chm)` false.
No equality on the view is symmetric with both, and moving the unbounded cache to the size check
would leave `ConcurrentHashMap` itself asymmetric.

## Maintenance nudges

**Read paths nudge `scheduleDrainBuffers()` when they observe an expired/collected
entry** (`getIfPresent`, `containsKey`, `containsValue`, `getAllPresent`, the iterator,
and the key/value/entry spliterators), so lazily-detected garbage is reclaimed promptly.
On a plain miss, `getIfPresent` still assists when the status is `REQUIRED`; `getAllPresent`
and membership reads have no corresponding absent-entry assist. The nudge is a cheap flag
check when maintenance is already running. On a caller-runs executor it runs maintenance **inline**,
so an in-progress scan of `data.values()` can have a node reaped underneath it — e.g.
`containsValue` is an O(n) scan and the internal `LocalCacheSubject` validator calls it
*per node* while iterating `data.values()`; a weak key collected mid-scan is then
drained, correctly removing and killing a node the weakly-consistent iterator still
yields. Production readers tolerate a dead node (they check `isAlive`/`getValue`), and
the validator was made robust to it: it iterates `data.entrySet()` and validates a node
only if it is still mapped under its key, so a node reaped mid-scan is skipped while a
node genuinely stuck in the map (a leak) stays mapped and is still caught. Inside a
computation or eviction listener the same inline cycle is unsupported nesting; see
[ConcurrentHashMap Constraints](#concurrenthashmap-constraints).

**A failed `replace` nudges only when the entry is garbage.** Both overloads signal "did not
update" by clearing `ReplaceContext.oldValue`, which alone cannot tell a dead or expired entry
from a caller's expected value that did not match. `ReplaceContext.garbage` separates the two so
that only the first schedules maintenance. "fix minor edge cases in put and remap" added the nudge
for the expired case but hung it on the shared signal, so `replace(k, expected, new)` also
submitted a task on every healthy CAS failure. Over 10⁶ failing replaces against a one-entry
cache, removing it took an unexpiring cache from 34 ms to 15 ms and an `expireAfterWrite` cache
from 33 ms to 28 ms. Both directions are pinned:
`AsMapTest.replaceConditionally_wrongOldValue_noMaintenance` and
`ExpirationTest.replaceConditionally_expired_maintenance`. The unconditional overload's nudge is
pinned by `BoundedLocalCacheTest.replace_expiredEntry_schedulesCleanup` and, with two replaces
racing, `ExpirationFrayTest.replace_schedulesCleanup`.

**The async synchronous view's conditional writes do not nudge.** `remove(k, v)` and both
`replace` overloads read through `getIfPresentQuietly`, which keeps them from extending an
entry's life, counting toward its frequency or starting a refresh, and they return on the miss an
expired entry reads as, so the garbage waits for the next maintenance cycle. The nudge is an
optimistic assist taken where it is safe and cheap, so its absence here is accepted; both pins
above are `Compute.SYNC` for this reason. Two repairs were rejected. A nudge inside
`getIfPresentQuietly` is unsafe: the refresh registrations (`LocalLoadingCache`'s `register` and
`LocalAsyncLoadingCache.tryComputeRefresh`) read through it inside a `refreshes()` computation, so
on a caller-runs executor maintenance would take an entry's `data` bin while holding a `refreshes`
bin, the reverse of `discardRefresh`'s order under a writer. Checking `isPendingEviction` on the
miss and running the view's `compute` to remove the entry would work, but special-cases the view to
get the assist.

The conditional overload tests `hasExpired` before `containsValue`, matching `remove(k, v)`'s
branch order, so an expired entry is reclaimed whether or not the caller's expectation held.
Testing `containsValue` first would let a healthy mismatch skip the ticker read and reach 16 ms
on the expiring cache, and it was rejected: the two conditional operations should read alike, and
the saving is one `System.nanoTime()` (9 ms per 10⁶ calls on the same machine). `containsValue`
cannot be tested before the null checks at all, since a cleared value reference fails it and the
entry would be misfiled as a mismatch.

## Known JDK Interactions

**StackOverflowError can leak the eviction lock.** If user code causes a
`StackOverflowError` inside a cache operation, the eviction lock can stay permanently held and
block all subsequent writes (JDK-8318888, open; JDK-8319309 is its duplicate). It happens at
release, when `unlock()` fails to run, and at acquisition: `lock()` and `tryLock()` are
`@ReservedStackAccess`, so an overflow inside them completes the acquisition and raises the error
on return, before the caller's `try`. The canonical `lock(); try { } finally { unlock(); }` leaks
the same way, so no call-site change removes it.

**`PerformCleanupTask` is not a `ForkJoinTask`.** `ForkJoinPool.execute(Runnable)` does not wrap a
`ForkJoinTask`, and its source comment says "avoid re-wrap". The steal path claims a slot with a
CAS on the slot content, then writes the absolute value `base = b + 1`. A worker can stall between
its `base` recheck and the CAS. If the pool receives the same task object again, the CAS can
succeed on a later copy, one or more laps around the array. The worker then moves `base` back by a
multiple of the array length, and every slot is null. No code in the pool repairs this state.

JDK 22 and later reject every submission to that queue with `Queue capacity exceeded` (#2021).
JDK 21 and earlier silently lose or overwrite the tasks in that queue. From v2.2.4 to v3.3.0, the
task extended `ForkJoinTask`, and `exec()` returned false. This reuse avoided the per-submission
adapter, which was a profiling hotspot in 2016. The reuse also made a throw from `exec()`
permanent: `run()` catches every `Throwable`, so only its own `logger.log` could throw, on a
`StackOverflowError` while logging or a logging backend that throws, and that completed the task
exceptionally so that a `ForkJoinPool` never ran it again, leaving maintenance to the write
buffer's inline assist and `cleanUp()`. A fresh wrapper per submission confines such a throw to
that submission.

A call to `reinitialize()` before each submission does not prevent the race. The race needs only
the same reference in the same slot, with any task status. A small set of rotated task objects
does not prevent it either. The fix is in the class and not in `scheduleDrainBuffers`, because the
pacer also submits the same object through `Scheduler.forScheduledExecutorService`.

The pool now allocates one `RunnableExecuteAction` for each submission. On JDK 25.0.1,
`GetPutBenchmark` and a `weakKeys()` copy ran with 3 forks and `-prof gc`. Every throughput change
was within the 99.9% confidence interval. Allocation increased by at most 0.06 B/op, and by 0.4
B/op for `weakKeys()` read/write. The 2016 result, that the adapter halved `weakKeys()` read
throughput, did not reproduce. Each bounded cache is 8 bytes smaller, because its task no longer
has the `ForkJoinTask` status field.

**The executor can hold several copies of the maintenance task, and a copy defers to a thread
already waiting for the eviction lock.** `drainStatus` does not bound the submissions. The writers'
inline assist ends its maintenance at `IDLE` while the submitted task may still be pending, which is
how the cache recovers from a submission the executor lost (a discarding policy, or a pool bug such
as JDK-8078490), so each later assist lets the next write submit another copy. That needs writes to
outrun the executor by a full write buffer (`128 * ceilingPowerOfTwo(NCPU)`) before it runs the
task: a sustained burst, or a pool that is slow to start it. A copy that finds a thread waiting for
`evictionLock` returns, because that thread performs the maintenance. The exception is a copy whose
own thread holds the lock: a same-thread executor runs the task inside the submission, where
returning would hand the maintenance to a waiter and leave the status at `PROCESSING_TO_IDLE`, so no
write schedules a drain until that waiter runs. The check is not atomic with the enqueue, so copies
that start together can each pass it; on 4 CPUs at most one waited. A copy that finds the lock held
but not yet awaited still parks, so a holder stalled on a bin occupies two workers, the whole common
pool on 3 CPUs. Every waiter except `clear()` runs maintenance, so a lock taker validates its
arguments before it queues (`setMaximum` rejected a negative maximum under the lock, and a copy that
deferred to it left the status at
`PROCESSING_TO_IDLE`), and none abandons the lock (`lock()` is uninterruptible and the assist's
timed wait retries), which is what makes `hasQueuedThreads()`, a monitoring method, safe to act on
here. `clear()` requests a follow-up when it finds a submission outstanding. A thread that only
reads state must not queue on the lock: the Stresser's status printout did, and once a copy deferred
to it the read-only workload ran no maintenance for the rest of the run. Before the check every copy
parked on the lock: on 4 CPUs all three common-pool workers waited there, an unrelated pool
task's p99 was 0.3 ms against 0.04 ms with the check (1.2-2.6 ms against 0.05 ms on 14 CPUs with 16
writers), and an eviction blocked on a 2 s load held all three workers for 1.8 s in 3 of 20 rounds.
Don't keep the status pending across the assist to stop the copies: one lost submission would then
end asynchronous maintenance for good, which
`BoundedLocalCacheTest.afterWrite_drainFullWriteBuffer_discarded` pins. Pinned by
`cleanupTask_run_lockAwaited`, `cleanupTask_run_sameThread`, `cleanupTask_run_rejectedMaximum` and
`clear_submitted_reschedules`.

The task extends `WeakReference` rather than holding one, which saves an object per cache (16
bytes with compressed oops). Its `clear()` and `enqueue()` do nothing, so only the garbage
collector clears the referent. `enqueue()` clears without calling `clear()`, so both overrides are
needed. Without them, an executor that cleared the task it receives would make every later
execution a no-op. This is a deliberate exception to treating a contract-violating component as
the user's bug: the overrides cost nothing on any path, and the `ForkJoinTask` version guarded the
same way with no-op `complete`, `completeExceptionally`, and `cancel`. An executor can still halt
maintenance by never running the task. `BoundedLocalCacheTest.cleanupTask_ignoreClear` pins the
overrides.

**`List.copyOf` can skip a concurrent collection.** Since JDK 21 it returns an empty list when
`isEmpty()` is true, without traversing. A `ConcurrentHashMap` view's `isEmpty()` sums the map's
counters without a lock, and `compute` updates them after releasing the bin lock, so a put and an
invalidate of another key can read zero while entries are present. Snapshot a concurrent
collection with a copy that traverses it, such as `new ArrayList<>(view)`. An unbounded cache with
a removal listener cleared from `List.copyOf(data.keySet())`: with one entry and four threads
writing other keys, `invalidateAll()` left the entry after 108 to 1,346 calls on JDK 21, 25 and 26
(2 and 14 CPUs), and JDK 11 and 17 left none in 3,000,000. `CacheManagerImpl.getCacheNames()` had
the same copy. `EvictionFrayTest.clear_unbounded_concurrentPutAndInvalidate` pins the unbounded
cache; the unit suites run on JDK 11, which cannot fail it.

## Pacer

The Pacer rate-limits expiration maintenance scheduling. It uses
`TOLERANCE = ceilingPowerOfTwo(1 second)` (~1.07s) as a minimum delay threshold,
preventing scheduling storms from rapid expirations.

`nextFireTime = 0L` is the unscheduled/cancelled sentinel. `calculateSchedule`
bumps any computed fire time that would equal `0L` up to `1L` to prevent a
collision with the sentinel — needed only in edge cases where `now + TOLERANCE`
or `scheduleAt` lands exactly on zero, but the guard removes the ambiguity for
readers of `schedule()`'s recursion check.

**`future == null && nextFireTime != 0L` is a deliberate transient, not a wedge —
and its safety leans on `GuardedScheduler`.** `schedule()` commits `nextFireTime`
(via `calculateSchedule`) *before* calling `scheduler.schedule()`, then publishes
the returned `future`. Between those two steps the pacer is momentarily in that
state, which the immediate-scheduler short-circuit relies on: an immediate scheduler
runs `command` synchronously inside `schedule()`, re-entering `schedule()` before the
`future` is published, and the `nextFireTime != 0L` check breaks the recursion.
**Reaching that state on the replacement path is what makes the short-circuit
complete, and it is why the reschedule arm calls `cancel()` rather than
`future.cancel(...)`.** `cancel()` clears `nextFireTime` and the field together, so a
re-entrant call meets a fully unscheduled pacer and takes the guard; cancelling the
future alone leaves the old one published, and then `!future.isDone()` is permanently
false for an immediate scheduler, so every re-entry cancels and reschedules without
bound. That was a live defect: a `Scheduler` running its command synchronously and
returning a *completed* future hung `put` on every executor including `commonPool`,
silently, because `GuardedScheduler` and `PerformCleanupTask.run` swallow the
`StackOverflowError` and the stack immediately re-descends. Pinned by
`ExpirationTest.schedule_immediate_completed`; its neighbour `schedule_immediate`
returns an *incomplete* future, which is the shape a real inline scheduler never
produces and is what masked this. If
`scheduler.schedule()` could *throw* on the first call, that same state would never
clear — every later `schedule()` early-returns and `cancel()` no-ops (`future` stays
null), permanently disabling prompt expiration. It can't: `GuardedScheduler` catches
every delegate throw and maps a null return to `DisabledFuture`. `Caffeine.getScheduler`
wraps a *user-supplied* scheduler this way, but passes the built-in `systemScheduler()`
and `disabledScheduler()` through unwrapped — Caffeine's own scheduler types are known
not to throw or return null, so only user types need guarding. Either way
`scheduler.schedule()` here never throws or returns null. The ordering is safe as written
— don't wrap it in a try/catch to "harden" an unreachable throw, and don't hand `Pacer`
an unguarded *user* scheduler (that, not the ordering, would be the bug).

**`SystemScheduler` returns a future separate from its timer, so that a cancel removes the JDK's
delayed task.** The timer is `orTimeout` on an internal future, and its timeout completes the
returned future and submits the task. The submission is attached before the timer is armed.
Attached after, a timer that fired first ran it on the scheduling thread, on most of a JVM's first
calls with a 1 ns delay and on about one warm call in 1,200; `SchedulerTest.scheduler_exception`
fails when it makes such a call. JDK 11 to 24 keep a narrower window, as their `orTimeout`
registers its canceller after arming and a timeout during that registration can run the
submission (about one call in a million at 1 ns; 25 registers first). The pacer's minimum delay
of `TOLERANCE` puts that out of reach. Any completion of the returned future, a cancel included,
completes the timer normally, the one completion on which `orTimeout`'s canceller removes the
delayed task on every JDK: on 11, and on 17 before 17.0.14, it ignores an exceptional completion
such as a cancel (JDK-8303742). `delayedExecutor` keeps no handle at all, so with it each
cancelled task stayed queued until its original fire time (896 B on JDK 25), one per cycle of a
cache emptying and refilling. `SchedulerTest.systemScheduler_cancel` pins the release of the
command and of the returned future; on JDK 11, the default test JVM, a single future fails it, as
the queued task keeps that future for its full delay. Revisit when the JDK baseline moves: from
21 one future suffices (`completeOnTimeout`, with the task chained by `thenRunAsync`), and from 25
`ForkJoinPool.commonPool().schedule` returns a cancellable future.

**The system scheduler has four accepted consequences.** A cache that is dropped leaves its
pending timer queued until it fires. The cache is held weakly and remains collectable, but a
process that churns caches with long expiries keeps about churn rate times remaining delay of
those timers. The timer submits the task from the JDK's shared delay thread, so with a direct
executor the maintenance cycle, eviction listener included, runs on that thread and delays every
other `orTimeout`, `completeOnTimeout` and `delayedExecutor` task in the JVM until it returns. A
rejection at fire time loses that cycle only: the returned future is complete before the
submission, so the next re-arm schedules normally, and the rejection is dropped in the timer's
discarded stage. The `executor(Executor)` javadoc warns that an executor "that discards tasks or
never runs them may experience non-deterministic behavior." On JDK 25.0.0 to 25.0.2 the cancel's
removal of the JDK task can trigger JDK-8370887: a removal from the interior of the common pool's
delay heap only sifts down, so once ten timers are pending an earlier one can fire with a later
one, and it may be any timer in the JVM. With ten caches on `systemScheduler()` and one
invalidated, another cache's entry due at 4 s was notified at 20 s on 25.0.0 and 25.0.1, and on
time on 26. The JDK fixed it in 25.0.3 and 26, so it is accepted rather than worked around (see
ruled-out, *Core*).

**`rescheduleCleanUpIfIncomplete` piggybacks an already-scheduled pacer fire, by design.** Its
immediate resubmission is limited to `executor == ForkJoinPool.commonPool()`, since it cannot tell a
transparent wrapper from a caller-runs executor, so a wrapper around the common pool (for context
propagation, say) takes the custom-executor arms: with a removal listener under continuous eviction
a forwarding wrapper measured 232.9 against 144.5 ns per insert, against about 8 ns without one. A
`drainStatus == REQUIRED` backlog re-arms the pacer only when `!pacer.isScheduled()`; if a fire is
already pending (the next expiration event), the backlog rides that fire rather than stacking a
second schedule. An *expiration* backlog stays prompt through the delay that `expireEntries` arms: a
deque's head is already expired, so `getExpirationDelay` returns `≤ 0`, which the pacer raises to
`TOLERANCE` (~1s), and the wheel measures its delay from the current time although a spent budget
rewinds its clock, so an overdue bucket reads as due too. Measured from the rewound clock, the fire
waited the distance from it to the next bucket: with `systemScheduler()` and a 2-thread pool, 1,000
entries due in each of five buckets drained one bucket per ~12s, and in 6s measured from the current
time (pin: `ExpirationTest.schedule_spentBudget_overdueBucket`). Do not signal a reached limit
through the drain status. Asking for the next run at once whenever the status was already
`PROCESSING_TO_REQUIRED` also fired for every write that landed during the cycle, which cancelled
the distant fire and pulled it forward to `TOLERANCE` about once a second under steady writes, and a
`ScheduledThreadPoolExecutor` without remove-on-cancel keeps each cancelled fire queued until its
original time. Skipping the arm on that status instead leaves the pacer's own fire with nothing
armed, since `rescheduleCleanUpIfIncomplete` runs inside that task and reads its still-running
future as scheduled (pin: `ExpirationTest.schedule_writeDuringCycle_nextExpiration`). A single
bucket's burst drains in one cycle, since buckets are flushed whole. Size eviction is uncapped
(drains fully in one cycle), so it never backlogs. A region transfer (`evictFromWindow`,
`demoteFromMainProtected`) is capped at `QUEUE_TRANSFER_THRESHOLD` and re-arms after `expireEntries`
armed the pacer, so a large window resize rides the pending fire too, delaying the rebalance rather
than overfilling the cache. A *reference* backlog defers the same way a write-buffer one does, and
the delay costs a late `COLLECTED` notification rather than a stale read, while the entry's other
half (a weak key's value, or a weak or soft value's key, node and table slot) stays reachable until
a cycle polls it. A GC schedules no maintenance, `cleanUp()` polls at most `REFERENCE_THRESHOLD + 1`
references per queue per call, and a cache with only reference collection has no pacer even with a
`Scheduler`. The shape is a *write-buffer* backlog on a cache whose next expiration is distant, that
then goes idle. It forms when a write is published after a cycle's drain, so the cycle exits
`REQUIRED`; when a `Policy` snapshot holds the lock across the user's function, so every write made
meanwhile loses `tryLock`; when a stale copy's empty drain precedes a burst; at `drainWriteBuffer`'s
`WRITE_BUFFER_MAX` cap, reached only when a concurrent writer refills during the drain; and when its
`relaxedPoll` passes over a slot a producer has not published. The buffered policy tasks, LRU and
weight bookkeeping over CHM mappings that are *already committed and visible*, wait for that
distant fire or any later read, write or `cleanUp`. Audit witnesses on custom executors
measured the transient at a few in a thousand isolated write pairs spaced within 300 µs, 0.5-3% of
burst endings on a warm JVM, 5-8% on a cold JVM or a same-thread executor, and 0.085-0.145% of
ten-put bursts after a `cleanUp()`; none on the default executor. If the pass over an unpublished
slot instead settles `IDLE` (the accepted weak-memory strand) while no other entry is expiring, no
fire is pending, and only a later operation drains the task. Worst observable is a transient
over-`maximumSize` on an idle cache, the documented async-eviction contract — plus, under *variable*
expiry, a deferred **expiration notification**: an entry whose `AddTask` is still buffered is not
yet in the timer wheel, so it was invisible to the `getExpirationDelay` that armed the pending fire,
and its removal listener waits for that fire (which can exceed the entry's own TTL, since the armed
time came from the policy-visible entries) or the next cache operation. An async load that completes
during a cycle parks its `UpdateTask` the same way, and when every other entry is in flight the
armed fire is the timer wheel's top bucket: with `systemScheduler()` and a custom executor a witness
measured 12.6 hours, and the span allows up to 6.5 days. Reads stay correct throughout — lazy
`hasExpired` gates every read. Best-effort amortized maintenance; don't drop the gate to force a ~1s
reschedule (it churns the distant fire's cancel+reschedule for a self-healing transient).

**A fixed duration's setter runs maintenance rather than riding the gate.** `setExpiresAfter` on
`expireAfterAccess` or `expireAfterWrite` stores the duration and runs `maintenance` under
`evictionLock`, then reschedules, as `setMaximum` does. Calling only `scheduleAfterWrite` met the
gate whenever a cycle or a `Policy` snapshot held the lock, so a shortened duration took effect at
the old duration's fire: entries it had already expired stayed resident and unnotified until then or
the next operation. The call is administrative, so the pass costs no churn. Taking the lock gives
the setters `setMaximum`'s restriction: one called within a computation can deadlock against a cycle
waiting on that computation's bin, which `Cache.policy()` forbids (see *ConcurrentHashMap
Constraints*). Pinned by `ExpirationTest.setExpiresAfter_duringSnapshot_expiresAtOnce`.

**Without a `Scheduler`, maintenance is amortized onto callers, by design.** The immediate
re-arm in `rescheduleCleanUpIfIncomplete` is restricted to `commonPool` because any other
executor may run the submission on the calling thread, where the work is no longer
amortized and the caller pays a whole cycle. The deferred pacer arm above is the fallback
for a custom executor, and it needs a `Scheduler`. Configuring one requests prompt expiration;
a size-only cache has no pacer. Without this arm, a `REQUIRED` backlog waits for the next cache
operation, so a quiesced cache stays over `maximumSize` until then. The excess is capped,
not unbounded: the backlog is write-buffer tasks, `MpscGrowableArrayQueue` is bounded at
`WRITE_BUFFER_MAX`, and a full buffer forces `afterWrite`'s inline assist, so a quiesced
cache's `estimatedSize()` cannot exceed `maximum + WRITE_BUFFER_MAX`. Measured with
`maximumSize(10)`, a single-thread executor and no scheduler, 200,000 writes then idle: 4
of 10 runs stayed over maximum, and the largest residue over 20 runs was 1,987 against a
2,058 bound. The live peak while writers run is higher. A drain applies up to
`WRITE_BUFFER_MAX + 1` insertions before `evictEntries` runs, producers refill the buffer
meanwhile, and each writer blocked in the inline assist has already committed its mapping, so
the peak is `maximum + 2 * WRITE_BUFFER_MAX + 1` plus the writers. With `WRITE_BUFFER_MAX` at
2,048, 16 writers peaked 4,080-4,113 over maximums of 10 to 10,000 and 64 writers 4,161 over,
converging to the maximum when they stopped. The model is a garbage collector's: the excess is
capped and reclaimed on the next operation rather than on a timer. Don't add a third arm. A caller
cannot know whether the executor would run the submission inline, and moving it into
`PerformCleanupTask`, where a held eviction lock does identify a caller-runs execution after the
fact, fails on the same ground: prompt size eviction in an idle cache is not a contract the cache
offers.

## Refresh Internals

**The loader's original future is both refresh token and public result.** Its identity
represents the generation. Per-generation copies would change `refresh(k)` / `policy.refreshes`
and stop cancellation reaching the loader's future. Any holder's completion reaches it the same
way: `complete(v)` is cached and counted as a load success, `orTimeout` fails every caller waiting
on that load and removes the entry, and completing a `Policy.refreshes()` future installs its value
and discards the loader's. Completion also precedes dependent
handlers, so awaiting that future cannot guarantee the cache-updating handler has run.

Reusing one pending future for two generations of the same key is outside this model: the
older handler can claim the successor's token and both can dispose of the produced value,
affecting a non-idempotent listener. Ordinary LIFO dependent completion makes the window
narrow; a coalescing loader can hand out copies itself. A write-time ownership condition
repairs neither double disposal nor orphaning across preserved timestamp changes.

Distinct future instances with custom equality are likewise unsupported. Map conditional
`remove` / `replace` and `refreshes.remove` use equality, which matches identity for standard
`CompletableFuture` but can remove a successor for a hostile subclass. Repair would require
identity-conditional operations throughout both caches and the refresh registry, not a local
ownership check.

**A manual synchronous-cache refresh uses one `LocalLoadingCache.RefreshOperation` per call.**
It carries the registration and completion state, while the loader's original future remains
the token and return value. Registration publishes a `PendingRefresh` placeholder from
`refreshes.compute`, and the loader is called after it returns. The loader's future then replaces
the placeholder by identity, so a write that discarded it or a refresh that replaced it meanwhile
leaves the load unowned. `PendingRefresh.publish` and `withdraw` carry that hand-off for all three
refresh paths (this one, the async view's reload and `tryRefresh`), so one pin covers each
withdraw's failed future. A refresh that coalesces onto a placeholder waits for the loader to
return, which is as long as it previously waited on the bin, and returns the loader's future, or a
failed future if the loader threw. On the placeholder's own thread, which is a loader refreshing
its own key, it throws `IllegalStateException` rather than wait on itself, as CHM's
`Recursive update` did.
`Policy.refreshes()` omits placeholders. Completion is attached after the swap, and coalescing onto
an existing refresh attaches no additional handler. Pinned by
`LoadingCacheTest.refresh_absent_coalesces*`, `refresh_recursive`, `refreshes_whileRegistering`,
and `refresh_nullFuture_withdrawsRegistration`, whose failed registration would otherwise suppress
automatic refresh through `tryRefresh`'s `containsKey` gate, and the completion's order by
`refresh_absent`, whose loader returns a completed future.
Both views coalesce with a completed registration too, one whose commit has not run, and replace a
registration only for an entry pending eviction. Replacing a completed one let a replacement whose
loader then threw withdraw its placeholder, leaving the completed refresh's commit unowned to
discard a reload no write had superseded; restoring the completed token on that failure instead
strands it when the commit has already read itself unowned. The pending-eviction replacement costs
nothing, since a commit's compute evicts the dead node without calling its function. Pinned by
`LoadingCacheTest.refresh_completedReload_coalesces` and its `AsyncLoadingCacheTest` counterpart.
The synchronous view never replaces a placeholder, whoever registered it: a refresh that arrives
while a loader runs joins it, even for an entry pending eviction, and takes the linearization
point of the refresh it joined. So a loader refreshing its own expired or collected key throws
too, where replacing its placeholder recursed until the stack overflowed
(`LoadingCacheTest.refresh_recursive_expired`); refreshes of a dead entry that arrive during its
load share that load rather than each loading (`refresh_expired_coalescesWhileLoading`); and a
joined reload whose entry expired during its prefix is discarded at commit, as it is when the
entry expires after the join (`refresh_expiredDuringReload_joinsReload`). The async view's
pending-eviction branch removes the registration and loads through `get`, inside the data bin
like any load.
The async view's absent-key branch registers with `putIfAbsent` rather than a compute and owes
the same rule: it attaches its by-key release only when it won the registration. Attaching that
release to whichever future it returns puts a `refreshes.remove` on a token this caller never
registered, and since dependents run most recently registered first it fires ahead of the owner's
commit, which then reads itself unowned and discards a reload no write had superseded. The
identity argument does not catch it, because the token removed is the owner's; only the caller is
wrong. A refresh completion that commits a mutation still discards the current registration by
key. Pinned by `AsyncLoadingCacheTest.refresh_absent_racingRefresh`.

**Automatic and async-view refreshes register the same way.** `tryRefresh` and the async view's
present-key `refresh` publish a `PendingRefresh` from `refreshes.computeIfAbsent` and call
`asyncReload` after it returns, so no reload runs under a `refreshes` bin. While they called it
inside, an inline reload (a caller-runs executor, a synchronous prefix, or the Guava facade's
default `reload`, which calls `load`) held its bin for the whole load. Two readers whose loads each
read a stale key sharing the other's bin deadlocked, where native Guava completes, and a slow reload
stalled every discard of a refresh registered in its bin, maintenance under `evictionLock` included.
The async view returned whatever future the registry held, so it now coalesces through
`PendingRefresh.resolve`, as the manual refresh does. Both read the old value once, inside the
registration, and pass that read to the loader: a readiness check followed by a later `join`
hands the loader null when the future is obtruded between them
(`BoundedLocalCacheTest.refreshIfNeeded_obtrudedAfterRegistration_reloadsReadValue`). Pinned by
`RefreshAfterWriteTest.refreshIfNeeded_inlineReload_readsCollidingKey`,
`CaffeinatedGuavaTest.refreshAfterWrite_loadReadsCollidingKey`,
`AsyncLoadingCacheTest.refresh_inlineReload_readsCollidingKey` and
`refresh_coalescesWithAutomaticRefresh`.

**Keep the refresh checks small enough to inline.** On JDK 28 and 29 EA, HotSpot C2 left a
call on every hit when the checks shared a 372-byte method with reload coordination. With
`refreshAfterWrite()` in `afterRead`, C2 folded away the call for a cache without refresh.
With refresh enabled, it inlined the 30-byte `refreshIfNeeded` age check so only a stale
entry reaches `tryRefresh`. Pass the observed write time through to the CAS. Reading it
again could apply the age verdict to a newer write.

**Automatic refresh is intentionally lock-free.** Reads of `writeTime`, `getKey`,
`getValue`, `getKeyReference`, `isAlive`, and the CAS of `writeTime` happen
without `synchronized(node)`. A stale observation could let `asyncReload` fire
on a just-retired node, but the completion-path ABA guards (`currentValue ==
oldValue` + `(node.getWriteTime() & ~1L) == writeTime`) discard the result. Cost
of the rare spurious loader call is accepted to keep the refresh fast path lock-free.
The write-time guard is itself immune to a same-instance overwrite reusing the old
value: a refresh-eligible entry's age exceeds `refreshAfterWriteNanos`, which makes
`exceedsWriteTimeTolerance` true in both of its refresh arms (a duration within the
tolerance takes the always-true disjunct, a longer one is exceeded by the age), so an
intervening write always moves `writeTime` and the stale completion cannot match it.
That arithmetic is load-bearing; a change letting an update skip `setWriteTime` on a
refresh-eligible entry would re-open the stale-reload commit.

**The low bit of `writeTime` is a soft-lock marker, and the completion ABA check
must mask it.** A reader probing for a refresh CASes `writeTime → writeTime | 1`
while it registers the token in `refreshes`, then resets it; it starts no load if
the token already exists, so its transient marker is invisible to any stampede check.
The completion compares the *base* write time (`& ~1L`), not the raw value — a
concurrent reader's transient soft-lock is not a modification, and comparing the raw
value discards a perfectly good reload (issue #1970). The completion also keeps the
token registered in `refreshes` across the value swap: it reads the token to confirm
ownership rather than removing it, and the compute machinery's `discardRefresh` clears
it *after* `setWriteTime`. Holding it for the swap keeps concurrent reads debounced so
none can trigger a stampede in the remove-then-refresh window. Finally, the
`computeIfAbsent` lambda re-validates the marker under its per-key atomicity and aborts
when a concurrent refresh already completed (its `setWriteTime` cleared our marker),
so a delayed reader that passed the `containsKey` gate does not launch a duplicate,
stale reload from the same prior value. On the absent-create path the token clear runs
in a `finally`, so a `weigher` or `expiry` callback that throws while creating the entry
cannot orphan the token (#1970).

**`discardRefresh` is deliberately over-aggressive.** A mutation that races a
refresh discards whatever token is in `refreshes` without trying to prove it's
the same generation. A refresh that registered before the mutation published its value was
launched against the old value, so killing it is correct for linearizability. Insertions and
unbounded writes release inside the map computation, before the new mapping is visible, so they
discard only such refreshes. A bounded update of an existing entry (`put`, both `replace`
methods, and `remap`'s present-entry write) publishes the value before its release, so a refresh
registered in that gap loaded the new value and is discarded as well. That over-discard is
accepted: the successor's reload is declined and the next refresh loads again.

**A refresh completion's mutating exits follow the same rule, and releasing only the completing
token was rejected.** A commit that replaces, creates, or removes the entry is a mutation. When
this was decided, a manual `refresh(k)` could replace a completed token while the commit ran.
Releasing only the completing token rescued a successor that loaded the published value, which only
a bounded update exposes, but kept one that loaded the replaced value and could never install: its
registration outlived the commit, so a later `refresh(k)` coalesced onto its load and was discarded
with it, and `refreshIfNeeded`'s `containsKey` gate suppressed automatic refresh until that load
finished. That was the residue the prescreen race below leaves, widened to any refresh that
registered during a commit before its value was published. In aligned races of 10,000 trials per
case, owner-conditional release removed 31 discarded successors when nothing followed and added 147
discarded later refreshes when one did. Since a refresh now coalesces with a completed registration
unless the entry is pending eviction, a refresh issued while the commit weighs its value joins the
completing refresh rather than replacing it, so a successor can register during a commit only for
an entry pending eviction, such as one whose write lifetime ends while the commit weighs. That
successor loads as if the entry were absent, so it can never install, and the by-key release
discards it (`RefreshAfterWriteTest.refresh_expiredWhileCommitting_discardsSuccessor`).
`RefreshAfterWriteTest.refresh_committingCompletion_coalescesWhileWeighing` and its
`refreshIfNeeded` and absent-create twins, which park the commit in its `Weigher`, pin the
coalescing.

**The bounded cache's `containsKey` prescreen stays, and the race it leaves open is
benign** (accepted). `ConcurrentHashMap.remove` takes the bin lock
whether or not the key is there, so the prescreen is what keeps an ordinary write
off that lock. It was added to the bounded cache only; the unbounded cache still
removes unconditionally. What the prescreen cannot see is an in-progress
`computeIfAbsent` reservation, which reads as absent, so a write landing inside
that window leaves a token launched from the generation it superseded. On the
automatic path nothing is committed wrongly: the completion's ABA guards reject
the value, and the registration re-validates `node.getWriteTime()` inside the
reservation, which rejects any write that lands earlier. That first clause is load-bearing and was
only true by accident until 2026-08-24. The completion's write-time term reads
the node captured when the reload started, and `retire()`/`die()` leave
`writeTime` frozen, so a remove and reinsert of the **same value instance**
presented an unchanged value and an unchanged write time and the guard committed
a reload launched from the dead generation. The commit branch now also requires
`node.isAlive()`, which is exactly the generation test the other two terms cannot
make; both remain necessary, since the write time still catches an in-place
update of a node that never died. Pinned by
`BoundedLocalCacheTest.refreshIfNeeded_reinsertedNode_rejectsStaleReload`. There the residue is
bounded by one load and is a delay rather than a loss: automatic refresh is
suppressed for that key while the orphan is in flight (`tryRefresh` gates on
the same `containsKey`), and a `refresh(k)` issued after the write coalesces onto
the superseded token and is discarded. Don't drop the prescreen to close it, and
don't add a registration-side re-check: it would fix only `tryRefresh`, whose
residue is a delay, and the manual registrations close the window without a
write-time marker, as below.

**A manual refresh registers before it calls its loader, so a write that races the load
discards it.** `LocalLoadingCache.RefreshOperation` has no node and no write time, so its only
ownership test is `currentValue == oldValue`. That cannot tell writes from no write when the key
was absent at registration (`null == null` after a `put` then an `invalidate`) or when they end on
the instance it read (`put(k, 6); put(k, 5)` after reading 5). So the registration must be visible
to every write that follows the loader's read of its source. A loader called inside the
registration's reservation was hidden from the prescreen, and its load installed over those writes
on the bounded cache: 2,864 of 2,880 cells for each shape, the rest being unbounded cells, whose
unconditional `remove` waited the load out. Fray found both on its first iteration. A pool
executor does not avoid it, since the task can read the source before the registration publishes.
A write inside the remaining window, between reading `oldValue` and publishing the placeholder,
precedes the loader's call, so at worst it discards a load that was current. Pinned by
`LoadingCacheTest.refresh_absent_writtenWhileRegistering`, its `present` twin, and
`RefreshAfterWriteFrayTest.explicitRefresh_absent_concurrentPutAndInvalidate` with its `present` and
`expired` twins. The asynchronous cache does not share the shape: its absent case installs an
in-flight future through `computeIfAbsent` on `data`, and its present case compares futures that
every write replaces. Its absent case registers that future after inserting it, so a write in
between leaves the superseded load registered until it completes, the residue the `containsKey`
prescreen leaves (accepted): a later `refresh(k)` joins it, but it never installs, since its
completion replaces only its own future
(`AsyncLoadingCacheTest.refresh_absent_writtenWhileRegistering`). See ruled-out for why the
registration does not take the entry's lock.

**The unbounded cache keeps the unconditional `remove`.** It has no automatic refresh, and a
manual refresh holds a `refreshes` bin only to register, so the `remove` waits for that compute
rather than for a load. `UnboundedLocalCache` is a light `ConcurrentHashMap` wrapper, and CHM's
`put` is pessimistic anyway, so there is no optimization proper to apply there. The bounded cache
takes the complexity because it already coordinates a great deal of metadata for speed.

**A cleared reference is equal only to itself.** `InternalReference`'s `equals` compares referents,
so two distinct references that have both been cleared used to compare equal (`null == null`) and
aliased whenever their cached `System.identityHashCode` values collided. Nothing in production
depends on that: every lookup that can involve a cleared reference (`drainKeyReferences`,
`drainValueReferences`, `evictEntry`) passes the *same* object, which the identity short-circuit
already answers. `referenceEquals` and `objectEquals` therefore require a live referent. The one
property this drops is cross-type null equality between a `WeakValueReference` and a
`SoftValueReference`, which cannot arise since a cache is one or the other; `ReferenceTest
.reference_equality` now asserts each cleared reference forms its own equality group.

**Automatic refresh uses `>` where expiration uses `>=`, and that stays.** `refreshIfNeeded` tests
`(now - writeTime) > refreshAfterWriteNanos()` while `hasExpired` tests `>=` on all three of its
predicates, so with equal durations an entry is expired one nanosecond before it is
refresh-eligible. The `>` matches Guava and is unobservable on a real ticker (only a `FakeTicker`
advanced by exactly the duration can see it). Ruled 2026-08-24: the javadoc's "once a fixed
duration has elapsed" is not wrong enough to reword, and other Guava-compatibility choices rank
ahead of this one. Don't re-raise the boundary or the asymmetry.

**All three refresh registrations key `refreshes` by `referenceKey(key)`, never by the node's own
key reference.** Under weak keys a node's `retire()`/`die()` calls `clear()` on the very
`WeakKeyReference` the node holds, and `InternalReference.equals` compares referents by identity,
so a cleared reference is equal to no reference built later for the same live key. A token
registered under the node's reference and preserved past `retire()` (the `preserveRefresh` exits
do exactly that) is then unreachable: the successor's own `discardRefresh` builds a fresh
reference and cannot match it, and `Policy.refreshes()` skips it because its referent is null, so
the registration and its future are retained for the cache's lifetime and the growth is invisible
through the public view. `LookupKeyReference` holds the key strongly and is never cleared, which
is why the two manual paths and `tryRefresh` use it. This costs no extra
retention: the loader call and the completion closure both capture the key strongly for the
future's lifetime. The `containsKey` prescreen still reads `node.getKeyReference()`, which is
free and equal to the lookup key while the key is live, so the allocation lands once per
registration rather than on every refresh-eligible read. Don't key `refreshes` by anything the
node owns. Pinned by
`BoundedLocalCacheTest.refreshIfNeeded_weakKeys_preservedTokenIsDiscardable`.

**A refresh completion releases its own token in its `catch`, not only through `remap`.** The
completion's commit normally clears the registration inside `remap`, so the outer `catch` looks
redundant. It is not: `remap` has throw sites that precede every `discardRefresh`, including
`requireIsAlive`'s broken-`equals` check and the ticker read behind `hasExpired`. A throw there leaves
the registration behind, and because `tryRefresh` gates on `refreshes.containsKey`, that key's
**automatic refresh is suppressed for the rest of the cache's life** from one transient
user-component failure. All three completions therefore mirror their own error branch with the
identity-conditional `refreshes.remove(keyReference, ownFuture)`, which cannot take a successor's
token. Note the throw sites *after* the discard are already safe, since the material tail discards
before returning from the map computation. Pinned by
`BoundedLocalCacheTest.refreshIfNeeded_completionThrows_releasesToken` and its `refresh` /
`refreshAsync` twins, which fail a refresh completion through a throwing `Ticker`.

**A rejected reload is notified even though it was never in the cache.** When the
completion's `compute` declines to install the reloaded value it sets a cause and calls
`notifyRemoval(key, value, cause)` — `EXPLICIT` on the absent exit, `REPLACED` on the reject
exit (a result identical to the current value is not notified). So a `RemovalListener` can see a
value that was never a mapping. That is intentional and follows from linearizability: the value
was produced, the cache decided not to keep it, and the listener is the disposal hook, so *not* notifying
would be the surprise — the value would be dropped with no chance to release what it holds.
Deliberately not spelled out in the public javadoc: the surrounding refresh ordering is
vague there (Guava was not linearizable either), and pinning this corner would over-specify it.
Don't "fix" the notification away, and don't treat the two causes as interchangeable.

Returning the captured `oldValue` still offers it as the new value to retain. If it is no
longer current, rejecting the refresh rejects that attempted resurrection and notifies again;
the earlier removal does not discharge disposal of this new offer. Do not suppress by comparing
with the captured old argument. Disposal after a user `Weigher` or `Expiry` throws during
installation is outside the cache's responsibilities; keep the existing failure cleanup.

The one exception is an internal **query-style no-op**, flagged with `RemapHints.preserveRefresh`:
`putIfAbsent` on a present key, a non-matching conditional `remove`/`replace`, or an async-view
retry that returns an unfinished future without invoking the user's remapping function. Public
remapping functions cannot set these hints; returning the same user value is still a write.
These internal no-op paths leave a racing refresh intact. Both
`BoundedLocalCache.remap` and `UnboundedLocalCache.remap` honor the hint (a same-instance
return with `preserveRefresh` set skips `discardRefresh`); a real mutation still discards.
The unbounded cache used to drop the hint and cancel the reload — the sibling caches must
stay in sync here.

The same hint also **owner-scopes a refresh completion**. When a refresh finishes it
re-enters `compute` to install or reject the reloaded value. Because `refreshes` holds one
future per key, a by-key `discardRefresh` from that completion is safe *only while the
completing refresh still owns the registration*. If a newer refresh has since registered — the
prior token was cleared by a racing write, or by an `invalidate` + `refresh` that re-registers
an `asyncLoad` on the now-absent key — the by-key discard would steal the successor's token,
dropping its freshly loaded value and leaving the cache stale (self-heals only on the next
refresh-eligible read). So each completion path (`LocalLoadingCache.refresh`,
`LocalAsyncLoadingCache.tryComputeRefresh`, `BoundedLocalCache.tryRefresh`) computes
`owned = refreshes.get(kr) == ownFuture` and sets `preserveRefresh = !owned` on its non-commit
exits — reject *and* absent — mirroring the error path, which was already owner-scoped
(`refreshes.remove(kr, ownFuture)`). The hint protects a successor already present at the
ownership check. A successor that registers between that check and the by-key no-op release
can still be discarded; tightening this residual was declined. A later refresh recovers, and
this interval does not justify restoring the rejected token-bearing hint.
Honoring the hint therefore extends beyond the
same-instance no-op block: `remap`'s two absent **null-return** exits (`n == null` and the
evicted-retire) and the unbounded absent exit skip the discard when `preserveRefresh` is set.
The absent-**create** exit does not, and must not: installing a value is a mutation, so the
over-aggressive-discard doctrine applies to it like any other write. Both manual paths create only
in their owned branch, but a successor can replace the completed token before the `finally` runs;
that successor loaded the key as absent, so discarding it is the doctrine rather than a steal.
Every one of the twelve callers that sets `preserveRefresh` either returns null or returns the
existing value of a present entry, so the exit is not reachable with the hint set. Pinned by
`BoundedLocalCacheTest.remap_absentCreate_discardsPendingRefresh`, which plants the registration
that the create discards.

The `!computeIfAbsent` evicted-retire exit is outside the rule for a second reason: it runs
*before* the remapping function, and the remapping function is the only thing that ever assigns
`preserveRefresh`, so no hint exists yet whatever the caller passed (`computeIfPresent` and
`replaceAll`, the only non-creating callers, pass none). Reaping a dead entry for a caller that
may not recreate it is a purge, so it discards, the same reading as `invalidate`/`clear` below.
Pinned by `BoundedLocalCacheTest.remap_evictedRetire_nonCreating_discardsPendingRefresh`.

On a **reject** exit the hint cannot stand alone. `remap` honors `preserveRefresh` for a
same-instance return only at its `preserveTimestamps` no-op exit, so all three completion paths
set `preserveTimestamps` unconditionally there. `refreshIfNeeded` used to set it only when the
value or write time had changed, which left the one sub-case owner-scoping exists for
(registration superseded, entry untouched) falling through to the material tail. Both halves of
the fix then failed together: the tail's by-key discard stole the successor's token, and its
`setWriteTime` moved the write time the successor's own ABA guard tests, so the successor's fresh
value was dropped too and `expireAfterWrite` was extended by the stale reload's in-flight
duration. Gating the tail's discard on `preserveRefresh` fixes only the first half, which is why
the bounded cache does not carry that gate; `UnboundedLocalCache.remap` does, because it has no
no-op exit to route to. There is no debounce lost: a write that discards a token moves the write
time anyway, and a superseded token blocks re-arming through `refreshes.containsKey`. Pinned by
`RefreshAfterWriteTest.refreshIfNeeded_staleAfterReinsert_preservesEntry`, which reaches the case
through a remove and reinsert of the same value instance, since a dead node's write time is
frozen and the completion's ABA guard therefore sees no change. A rejected completion now leaves
the entry refresh-eligible, so the next read arms a fresh reload instead of waiting out another
interval; `BoundedLocalCacheTest.refreshIfNeeded_skip_discarded` reads quietly for that reason.

The **absent-branch** steal is reachable in **sync mode only**: a successor `refresh(k)` on an
absent key registers an `asyncLoad` without inserting the entry, so the stale completion observes the entry absent;
in async mode the successor's `get` inserts an in-flight future, making the entry present so the
completion takes the reject branch instead. Don't reintroduce an unconditional by-key discard on
a non-mutating completion exit; a mutating exit keeps it (see the over-aggressive discard above).

The same sibling-sync covers a **vanished-key skip**: a non-creating caller (`replaceAll`,
`computeIfPresent`) whose key was concurrently removed hits `remap` with `value == null` and
returns null — a no-op, not a mutation, so it must **not** discard a refresh registered
*after* the removal (that refresh raced nothing). Both caches thread a `computeIfAbsent` flag
(`false` for `replaceAll`/`computeIfPresent`, `true` for `compute`/`merge`) and return early
without discarding on the absent branch when creation is disallowed. A creating caller
(`compute`/`merge`) that returns null on an absent key still discards (over-aggressive, as
above). `UnboundedLocalCache.remap` used to discard unconditionally on the absent+null path,
diverging from `BoundedLocalCache` on the `replaceAll`-races-remove race. The async views route
`computeIfPresent`, and the synchronous view's conditional writes when the key vanishes between
their quiet prescreen and the compute, through the creating `compute`, so they discard an absent
key's registration. That is harmless: an async registration for an absent key can only be an
orphan (the optimistic refresh inserts before registering, and eviction and expiry discard with
the entry), so a later `refresh(k)` starts a fresh load instead of joining it.

**`invalidate(k)`/`clear()` discard an *absent* key's pending refresh — a purge is not a
query.** A `refresh(k)` on an absent key registers a reload in `refreshes` with **no data-map
node** (sync `asyncLoad` only), so a `remove`/`clear` that reaches `discardRefresh` only through
a present-node lambda leaves the registration alive; its completion then commits (`owned` still
holds, `null == oldValue[0]`) and **resurrects the key past the purge** — sync-only, since an
async refresh-of-absent inserts a physical in-flight entry that `remove` does see.
The fix keeps `remove(Object)` on `data.compute` (not `computeIfPresent`) so an absent key still
enters the lambda **under the bin lock** and discards there — deliberately, because the refresh
*completion* commits under that same bin lock, so doing the discard outside it (after a
`computeIfPresent` miss) races: the completion can insert between the absence check and the
discard. `clear()` purges the whole `refreshes` map up front for the same reason (the node loop
can't reach node-less registrations). This is the over-aggressive-discard doctrine applied to a
purge, which is legitimate exactly as it is for present keys. Note `remove(k, v)` is **not**
extended: a conditional remove that matched nothing (absent or wrong value) is a query-style
no-op that "raced nothing," so it preserves the refresh (like `remove(k, wrongValue)` on a
present key). The traversal-based bulk removals (`removeIf` and `retainAll` on the key, value
and entry views) and `computeIfPresent` also preserve the node-less registration: the key is not
an element of any view, so they match nothing for it, and only a purge (`remove(k)`,
`invalidate`, `invalidateAll`, `clear()`, `compute -> null`) discards it. An unbounded cache
without a loader never registers a refresh, so when no removal listener is configured its
`remove(Object)` and `clear()` call `ConcurrentHashMap` directly. Don't move the absent-key discard
back outside the bin lock.

**A sync `refresh(k)` on an absent key is an isolated side-load; the async view makes it a
first-class in-flight entry — a structurally-forced divergence, not a bug.**
`LocalLoadingCache.refresh` on an absent key registers `asyncLoad` **only in `refreshes()`** and
leaves the data map untouched until the completion `compute` inserts. So the pending reload is
invisible to a concurrent `get(k)`, whose `computeIfAbsent` sees an absent map and loads **again**
— two loader invocations, and the refresh's value is then discarded with a **phantom `REPLACED`**
notification carrying a value that was never a mapping. The async view
(`LoadingCacheView.tryOptimisticRefresh`) instead side-loads via `asyncCache.get(...)`, inserting
the in-flight future into the data map immediately, so a concurrent `get` joins it (one load) and
the future is joinable / invalidatable / cancellable. This is inherent: a sync cache **cannot** join
an in-progress `computeIfAbsent` from outside the bin lock, so it cannot dedup a refresh against a
`get` the way the async view (whose loads are visible cache entries) can. The `LoadingCache.refresh`
javadoc — "Returns an existing future without doing anything if another thread is currently loading
the value for {@code key}" — holds under the **narrow** reading (another *refresh* in flight; both
siblings dedup via the `refreshes` map) but not the broad reading (any load, including a
`get`-initiated one); that scope gap is intentional and left as-is. Cancellation blast radius
differs accordingly: cancelling the future from async `refresh(absentKey)` cancels the *shared*
in-cache load (all `get` waiters get `CancellationException`, `handleCompletion` removes the entry),
while cancelling the sync refresh future only unregisters the isolated reload and leaves a
concurrent `get`'s own load untouched. An expired or collected entry that maintenance has not yet
removed takes the same absent route in both caches, and both remove it when the refresh begins:
the async view replaces it with its in-flight load, and the sync cache reaps it with a no-op
`compute` that keeps the new registration, so the loaded value installs in both. Without the
reap, `isPendingEviction` stayed true for the lingering entry, so every later sync refresh
replaced the in-flight load as if it were a stale reload of the dead value (200 calls, 200
loads), and a maintenance reap that won the race discarded the registration and notified the
loaded value as `EXPLICIT`. Pinned by `LoadingCacheTest.refresh_expired_coalesces`. The sync
reap runs while the refresh's placeholder is registered, as `register()` replaces any other
registration of a dead entry, and the placeholder is completed first, so a refresh that coalesces
gets the loader's future without waiting. The reap waits for whatever holds the entry's bin, such as
a `get` reloading the dead entry in place; publishing the future before the reap let each refresh
during that wait replace it (8 refreshes during one `get`: 8 loads, 8 blocked callers). A
same-thread removal listener that refreshes the reaped key joins the completed placeholder, since
`resolve` rejects recursion only until the loader has returned. Until the reap returns,
`Policy.refreshes()` omits the refresh and a write discards the placeholder, leaving the load
unowned as for an absent key. Only the first refresh waits. Leaving the dead entry to an
asynchronous maintenance run, as the iterators do, would spare that wait but let later refreshes
replace the load until the eviction lands, and let the eviction discard the load. Pinned by
`refresh_expired_coalescesWhileReaping` and, with a direct executor,
`refresh_expired_listenerCoalesces`. The async view needs no such order: its refresh loads through
the entry's compute, so one that waits there joins the load it finds. Don't try to make the sync
cache dedup a refresh against a `get`; pinned by `RefreshAfterWriteTest.refresh_absent_sideLoad_*`.

**Sync `getAll` discards an unloaded key's refresh only on the sequential path — by design,
and it reflects a real consistency difference, not a bug.** For a key that fails to load
while a refresh is in flight (an absent key whose refresh is still pending): the **sequential**
path (`loadSequentially`, no `loadAll` override) loads via `get(key)` → `computeIfAbsent`, so a
null load *discards* the refresh; the **bulk** path (an overridden `loadAll`) loads via
`loadAll` outside any lock and side-loads the results with `put`, so an *omitted* key never
reaches `compute` and its refresh *survives*. This is not an oversight to unify. A single
`get(k)` that loads null discards (same `computeIfAbsent`), and sequential `getAll` is exactly
N linearized `get(k)` calls — each observes absence *atomically under the bin lock*, which is
the standing that justifies discarding a racing refresh. The bulk path has no such standing:
`loadAll` cannot run under a lock (CHM won't let us hold a bin across the load, and we can't
lock entries), so it is a **non-linearizable side-load** — closer to `refreshAll` than to a
load. Its only linearized moments are the `put` insert/replace points (where we match Guava,
atomic or not); the "this key was absent" observations happen outside any lock and a key may
materialize afterward (we stomp the still-missing keys but do not remove ones that appeared).
So a `put`, `invalidate` or `clear()` issued while `loadAll` runs is overridden when its results
are stored, re-caching what the loader read, where a per-key load makes the writer wait on its bin.
With no atomic absence-observation instant, it has nothing to hang a discard on. So the
sequential path discards because it *can* judge; the bulk path preserves because it *can't* —
forcing bulk to discard would impose an absence-decision onto the one path structurally unable
to make one. Don't "fix" the split; don't add `discardRefresh` to the `LocalCache` interface
for it. The asynchronous bulk load does not stomp a write to a requested key that lands during the
load: `fillProxies` completes the proxy the write displaced, so the caller receives the loaded
value, the cache keeps the write, and the write's `REPLACED` notification carries the loaded value.
Unrequested keys it returns are stored with `put` and do stomp such a write, or another caller's
in-flight load of that key, whose waiters keep their own result. The completer fills the requested
proxies before it stores the unrequested keys, so the values that callers wait for are not delayed
behind those writes, which can be many and can wait on another computation's bin. A caller that
obtained a requested key's future while the load was in flight, or that future's dependent action,
can therefore write an unrequested key before the load stores it and have the write stomped, the
same accepted race as a write during the load; the future that `getAll` returns completes after the
stores. Storing the unrequested keys first was declined: it narrows that race without closing it,
delays every requested value behind every extra write, and hangs a computation on an unrequested key
whose function waits for a requested one.

**`doComputeIfAbsent`'s new-node path preserves a racing refresh on a weigher/expiry throw —
by design; don't add a `discardRefresh` there.** It discards on a clean value return (a real
mutation) and on a clean null return (the loader's authoritative "no value" verdict, same as a
single `get(k)` that loads null), but a `weigher.weigh`/`expireAfterCreate` throw aborts the
creation without installing anything, so it is *not* wrapped in a token-clearing `finally`. The
rule is coherent: a clean completion (value or null) is an authoritative verdict that discards a
racing refresh; a throw is an aborted op with no verdict, and an independent in-flight refresh
may still legitimately populate the absent key, so it is preserved. This is asymmetric with
`remap`'s create branch, which *does* discard on a throw (`try {…} finally { discardRefresh }`,
the #1970 fix) — but only because `remap` doubles as the **refresh-completion** path and must
self-clean *its own* token on every exit; it can't tell a user compute from a completion, so it
discards uniformly (a doctrine-safe over-discard). That uniform discard is scoped to the exits a
completion can reach — the present-entry `catch` and the create-branch `finally`; the
absent-branch **user-function** throw precedes any materialization and no completion throws there,
so both siblings *preserve* it. `UnboundedLocalCache.remap`'s catch used to discard on that path
too (a blanket `catch (Throwable)` from the "unbounded compute throws" fix whose intent was the
*present*-entry parity); it was narrowed to `if (value != null)` to match `BoundedLocalCache`,
which never had an absent-branch catch. `doComputeIfAbsent` is only ever a user load,
so it can afford the correct behavior. Adding the `finally` here would make a *failed*
`computeIfAbsent` also abort an unrelated legitimate refresh — the inverted direction. Pinned by
`BoundedLocalCacheTest.computeIfAbsent_absent_weigherThrows_keepsRefresh` and
`computeIfAbsent_absent_expiryThrows_keepsRefresh` (they extend the already-adjudicated
"mapping-function throw doesn't discard is correct" to the weigher and expiry throws).

**Quick reference — `discardRefresh` across the compute family** (verified consistent, both
siblings). `compute`/`merge`/`computeIfPresent`/`replaceAll` all route through `remap`;
`computeIfAbsent` uses `doComputeIfAbsent` (BLC) or `data.computeIfAbsent` (ULC). On the
wrapped unbounded path, the function records whether it ran. A thread that missed the initial
lookup but found another writer's value in the atomic lookup still records a hit when counting
statistics.
An unbounded cache without a loader cannot hold a refresh, so it calls `ConcurrentHashMap`
directly for all but `replaceAll` unless a removal listener or the statistics of `computeIfAbsent`
need the wrapping path.

| Verdict | `remap` (compute · merge · computeIfPresent · replaceAll) | `computeIfAbsent` |
|---|---|---|
| clean value (mutation) | discard | discard |
| clean null — present (removal) | discard | discard |
| clean null — absent (no-value verdict) | discard | discard |
| same-instance no-op (`preserveRefresh`) | preserve | preserve (returns existing) |
| user-function throw — present | discard | discard |
| user-function throw — absent | preserve | preserve |
| weigher/expiry throw — absent create | **discard** | **preserve** |

Cross-cutting rules layered on top: non-creating callers (`computeIfPresent`/`replaceAll`) on a
*vanished* key take the `computeIfAbsent=false` early return and preserve; refresh completions and
async-view no-ops set `preserveRefresh` so a stale completion can't steal a successor's registration
(owner-scoping); `invalidate`/`clear` discard an absent key's refresh (a purge, not a query). The
**only** intentional split is the last row — `remap` doubles as the completion path and self-cleans,
`doComputeIfAbsent` is a user-load-only path (and ULC, having no weigher/expiry, has no such case at
all). The unbounded `remap` catch is guarded by `value != null`, preserving an absent
user-function throw like the bounded implementation.

The **jcache adapter deliberately does not get this narrowing**: `RemapHints` does not cross the
package boundary, so the adapter's query-style operations (a failed `putIfAbsent`, a NONE-action
entry processor) do discard an in-flight refresh and reset the write time. Adjudicated won't-fix —
see `.claude/rules/jcache-adapter.md`.

## Async Synchronous View

**`AsyncCache.synchronous().asMap()` queries are logical, mutations are
physical.** `containsKey`, `get`, iteration, and `containsValue` treat in-flight
entries as absent (`Async.isReady` / `Async.getIfReady`). But `KeySet.remove`,
`removeAll`, `removeIf`, `retainAll`, and `EntryIterator.remove` operate on the
raw delegate map without blocking on in-flight futures. Blocking everywhere
would invite deadlock, and unlike `values()`'s removals and `entrySet().removeIf`/`retainAll`,
which skip an in-flight mapping, these discard it. That is deliberate: the view is best effort,
and it is better to discard too much than to keep stale contents on linearization assumptions
the async cache cannot support. `keySet().contains(k) != keySet().remove(k)`
on a loading entry is accepted. `size()`/`isEmpty()` are physical too — they delegate straight to
the backing map and count in-flight entries.

**Value-conditional CAS ops are the exception to "raw", and it is CHM-faithful.** `remove(k,v)`,
`replace(k,v)`, `replace(k,old,new)` and the `compute`/`merge` family **block** on an in-flight
future (resolved *outside* the `compute`, then CAS inside), mirroring CHM where a mutation must
take the bin lock an in-flight `compute` holds: in-flight is absent to *reads* but blocks
*mutations* as if present. Only the key-based removals above are raw. Bulk collection-view ops
split along the same line: `values().removeAll`/`remove`/`retainAll` are value-searches that skip
in-flight via the `getIfReady` filter (like CHM `ValuesView.remove`), so they do not block on a
mapping in flight when scanned (one replaced by a pending future between the scan and its
conditional `remove(k, v)` still waits in `remapWhenSettled`), while
`entrySet().removeAll`'s iterate-argument branch routes through the blocking `remove(k,v)` (like
CHM `EntrySetView.remove` → `map.remove(k,v)` → bin lock) so it can. It iterates the argument only
when the keys are strong and the argument is not a `Set` larger than the physical `size()`, which
counts in-flight entries, so whether it waits for and removes an in-flight entry depends on how many
other loads are in flight. Don't "fix" that asymmetry —
and a test on the blocking path must coordinate threads (complete the future off-thread), as the
`_async` conditional `remove`/`replace` tests do.

**A logical read can return the value of a superseded future — the synchronous
view is not linearizable.** Each read is a two-step composite (map read, then
`Async.getIfReady` unwrap) with no re-validation between. If the future found in
step one is in-flight, is superseded by a concurrent `put`/`invalidate`, and then
completes, the resumed unwrap returns that future's value even though it was the
mapping at no instant in the reader's window (the completion's identity-conditional
`replace`/`remove` no-ops once the future is unmapped). Only the raw
`AsyncCache.asMap()` view over the futures is linearizable; the synchronous view
reads "the future it found." Double-collecting (re-reading the mapping after the
unwrap and returning null on change) would close it but adds a map re-read to every
sync-view hit for a narrow, non-linearizable-by-design corner. Don't add the
re-check guard.

The same two-step shape is `AsMapView.computeIfAbsent`'s optimistic prior-future
branch, the one exit in its retry loop that does not re-read the mapping. A future
removed and completed while the caller sits between the map read and the `isDone`
test yields that future's value with no mapper call, where an unpaused caller would
have waited on the pending future, looped to `getIfPresentQuietly`, found the key
gone, and computed. Same adjudication: the value came from a future that was the
mapping when it was read, an in-flight mapping counts as present for
`computeIfAbsent` under the coalescing rule below, and `ConcurrentHashMap` promises
nothing about a mapping surviving the return either.

**The compute variants adopt the found future too — `synchronous().get(k, func)` /
`getAll` load-coalesce, they do not recompute.** The present-branch of
`LocalAsyncCache.get` returns any in-flight future it finds (no `isDone`/`isReady`
screen) and `AbstractCacheView.resolve` joins it, so the caller's function never runs
and the future's outcome is adopted — a null result, a rethrown *foreign* load
exception, a raw `CancellationException` (`resolve` doesn't unwrap it), or an
indefinite wait on a stuck future. This diverges from sync `Cache.get(k, func)` (=
`computeIfAbsent`, the ConcurrentHashMap family, which recomputes when the prior load
left no mapping) and from the *same view's* `asMap().computeIfAbsent` (whose retry loop
recomputes on null/exception/cancel). That is not a bug: `Cache.get`/`getAll` promise
neither model, load-coalescing is a legitimate policy (Guava's `LoadingCache` coalesces;
CHM does not), and the synchronous view cannot fully emulate the async view's
linearizability regardless — it "reads the future it found" for computes as well as
reads. Whether coalescing is better or worse is perspective-dependent; the point is only
that it *differs*. Don't "fix" `get(k, func)` by routing it through
`AsyncAsMapView.computeIfAbsent`'s retry loop.

The adopted outcome includes the caller's own failure. A failed future stays mapped until its
completion's dependent logs the failure and removes it, and the caller's `join` can return while
the completing thread is still in that dependent. An immediate retry, through the view or from a
dependent on the future, then rethrows the same exception without calling its function, in 85-99%
of immediate view retries on defaults. Computations are not special here: a future passed to `put`
that fails is visible to the same reads until its removal runs, which is why the public javadoc
does not name a failed computation's window. Removing the failure in the view before rethrowing
was declined: it helps only that caller's retry, since any other call in the window still finds
the future, and "the mapping is left unestablished" holds once the removal runs.

**Read bookkeeping happens only at the lookup that finds a ready value.** `asMap().putIfAbsent`
and `computeIfAbsent` record the access (access time, read expiry, frequency) on their first
lookup. A value they obtain by waiting on a load, or that their atomic step finds after that lookup
missed, is returned without it, so a variable `Expiry` sees no `expireAfterRead` until the next
read. Waiting matches `Cache.get(k, func)` and the future-typed API, neither of which applies read
expiry to an in-flight future. The raced exit is the one place a ready value skips the read
(`Cache.get` goes through `computeIfAbsent`, which reads the entry it finds); covering it needs a
second map read or a remap hint honoured by both caches, for a window between two steps.

**A write or read in the finalization window is accounted as meeting an in-flight load.** The
view's caller has the loaded value once the future completes, but `handleCompletion`'s quiet
finalization runs in a dependent registered at insertion, and `CompletableFuture` runs dependents
newest first, so it follows every stage that callers attached while the load was in flight. Until
then the node carries the async sentinel. A `put` there is dated by `expireAfterCreate` rather
than `expireAfterUpdate`, a read's `expireAfterRead` is dropped, and the loaded value's own
creation is then skipped or applied over the read. The mapping, listener and weight are correct;
which `Expiry` leg dates the entry differs, and its lifetime starts late (below). Telling a
delivered value from an in-flight one needs a readiness probe on every write and read.

In the same window the age and remaining-time accessors (`ageOf`, `getExpiresAfter(key)`) return
empty and every weight surface reports 0, while the value reads, `getEntryIfPresentQuietly` and
the snapshots report the entry present with its current deadline, which under variable expiry is
the insertion time plus `ASYNC_EXPIRY`. Both are deliberate: the write and variable lifetimes
cannot end before the handler runs, and the creation expiry has not been computed; hiding the
entry would make `getEntryIfPresentQuietly` disagree with `getIfPresentQuietly`, and a clamp
would still report about 146 years. Pinned by the `ageOf_async_pendingCompletion` tests and
`ExpireAfterVarTest.getExpiresAfter_async_pendingCompletion`.

**The window delays the lifetime, which then runs in full.** A ready value is served without
expiring until the handler dates it, so callers' synchronous stages on the completing thread extend
its visibility by their run time. With a 1 s `expireAfterWrite` and a 200 ms load, 20 joined
callers each running a 100 ms `thenApply` kept the value readable 3.0 s after the load (the same
under `expireAfter`, and when the stages hang off `copy()`, whose dependents still run ahead of
the handler; 2.9 s for a bulk load), and `thenApplyAsync` stages gave 1.0 s. The remedy is to run
expensive dependent work as an async stage on an executor.

A fixed `expireAfterAccess` waits for the handler too: a read in the window leaves the access
time's sentinel for the finalization to replace (`setAccessTimeOnRead`). When reads dated it, an
access duration shorter than the window expired the entry before the handler ran, so the handler's
`replace` found it expired and the loaded value was evicted without being served; a later read or
a `setExpiresAfter` extension could then revive it unfinalized, at weight 0 and with the write
sentinel, outside the size bound and the write lifetime. A read that passes the check just before
another writer installs an in-flight future on the node can still store over that future's
sentinel, like the other access-time store races. Pinned by
`getIfPresent_asyncCompletion_datesLoadedValue`, `getAll_earlyProxyCompletion_datesBulkValue` and
`setExpiresAfter_declinedCompletion` in `ExpireAfterAccessTest`.

Neither repair was worth its price. Starting the write and variable lifetimes at the first read
that finds the value ready bounds the overstay only when such a read lands in the window, not the
value's age, and it lets a lock-free reader clear the sentinel that the finalization and the timer
wheel rely on: a variable-only cache, where no read reschedules, left expired entries in the
wheel's overflow bucket until its sweep; a rejected `VarExpiration.putIfAbsent` dated the present
entry with its own duration; a caller-completed bulk proxy lent its date to the value
`fillProxies` obtrudes; a writer that skips its timestamp within the tolerance let a reader date
an in-flight successor; and the user's `expireAfterCreate` ran once per racing reader. Finalizing
at completion instead, from a task the cache completes itself after registering the handler as the
newest dependent, reaches only the futures the cache creates (`get(key, Function)`, the default
`CacheLoader` paths, bulk proxies), not `AsyncCacheLoader`, `get(key, BiFunction)` or `put`, and a
rule that holds for some loads and not others is more surprising than the window. Returning a
dependent or a copy in place of the stored future is declined for identity and cancellation.
`ExpireAfterVarTest.putIfAbsent_duration_joinedStage_keepsCreation` and
`ExpireAfterWriteTest.getAll_earlyProxyCompletion_datesBulkValue` pin two of the behaviours the
read-side start broke.



## Async Put Re-registration

**A ready future can skip its completion handler when it has no load to record.** The insertion
already weighed and dated the value. That covers a direct write, and a computation in a cache
without statistics. `handleCompletion` checks readiness again after storage because an obtrusion
during the write can require removal. An obtrusion after that check can still escape cleanup, as it
can after a one-shot handler runs. When `deferred` is set, or `computed` with statistics,
`handleCompletion` registers the handler even if the future is now ready.

**Reinserting an in-flight future can register two completion handlers.** `LocalAsyncCache.put`
skips registration when the same future is already mapped (`prior == castedFuture`). If a write
of `f2` separates two writes of a pending `f1`, both writes of `f1` register a handler.
A single completion then replays `replace` + `recordLoadSuccess` once per handler.
Accepted, because there is no correct dedup: we cannot inspect a future's already-registered
dependent actions, and tracking our own registration history would be wrong (unbounded, and stale
the moment the entry is replaced). It is benign regardless. Re-inserting a specific future instance
after replacing it is unusual, and the second `replace(k, f1, f1)` changes neither the value nor the
variable deadline: `notifyOnReplace` suppresses on identity, and because the first handler already
cleared the async sentinel, the user's `Expiry` sees one creation rather than a creation and an
update. A second handler that runs past the timestamp tolerance still moves the fixed access and
write times to its own time, as an old finalizer does for a reinsertion (below). The load is still
counted once per handler. Pinned by
`AsyncCacheTest.put_reregisteredInstance_completionRegisteredTwice`.

**A skipped registration re-finalizes a completion that the write raced.** `put` and both
`replace`s weigh the value before locking the entry, and an in-flight future weighs 0, so a
completion finalized in between (by the insertion's handler, or by a `get` that installed the
completed future) is overwritten by the in-flight weight. A consecutive same-instance write
registers no handler, so nothing would follow to correct it, and the completed entry would stay
at weight 0 outside the bound. When such a write found the future in flight and it is ready
afterwards, `handleRewrite` repeats the quiet `replace`, in `put` and the `asMap()` view's `put`
and `replace`s. Pinned by `AsyncCacheTest.put_sameInstance_completesDuringWrite`, its
`AsyncAsMapTest` twins, and `AsyncCacheFrayTest.completion_concurrentSameInstancePut`.

**Finalization is scoped to the future, not to each insertion.** A deferred finalizer that fails its
weigher or expiry removes `(key, future)` conditionally. If the same completed future was removed
and reinserted meanwhile, that cleanup can remove it again: reinsertion does not create a new
computation or cleanup owner. A finalizer that succeeds acts on the reinsertion the same way: its
quiet `replace` finds the same future and moves the reinsertion's fixed access and write times to
its own later time, while a variable deadline that the reinsertion set is kept. Both are the ABA of
a reused future, which the cache cannot tell apart cheaply, and both outcomes are accepted as fair
(Ben, 2026-12-09). A distinct successor survives, as pinned by
`AsyncCacheTest.handleCompletion_weigherFails_preservesConcurrentReplacement` and its `getAll` twin.
Do not add an insertion-generation token for the same-future case. Repurposing that future with
`obtrudeValue` does not establish an independent computation lifetime either; use a distinct future
for that. This does not change the intentional bulk-proxy obtrusion below.

**A cancelled bulk proxy stays mapped, and the completer re-asserts its lifecycle.**
`getAll` installs a proxy per absent key and gives its lifecycle to `AsyncBulkCompleter`
rather than to `handleCompletion`, so a caller who cancels the mapped proxy leaves the
entry in place. Measured: the entry stays mapped and counted while queries filter it, a
`get` in that window adopts the cancelled future instead of starting a fresh load, and
once the load settles `fillProxies` obtrudes the value onto that same future, leaving the
entry holding it and the proxy no longer cancelled. The single-key path differs because
its `handleCompletion` removes an entry whose future completed without a value, so
cancelling there is self-healing.

Accepted 2026-08-16 as the least bad of unsatisfactory options, and the reasoning is what to
re-read before proposing a change. Cancellation does not stop the computation, so the value
still materializes, and a cache that dropped the entry on cancel would have no way to hand that
value to a removal listener for cleanup, where an entry removed while in flight does have a
listener attached to notify. A later `refresh(key)`, `invalidate(key)`, or synchronous-view
write such as `putIfAbsent` or `compute` still treats the cancelled proxy as a completed
valueless mapping and replaces or removes it, so in that sequence the bulk value reaches
neither the cache nor the listener, as after a per-key cancel. Cancelling says downstream
chained actions may be abandoned, which still happens; removing the mapping directly says the
value is not cacheable. Obtruding is then the cache treating the value as having materialized
elsewhere and re-asserting its own lifecycle over it. Removal-on-cancel is not free either: the
cancellation happens outside the cache, so it takes a dependent action per proxy, and it would
leave the completer's `replace` unable to install the loaded value. `CompletableFuture` offers
no API that satisfies every case and there is no clean decision matrix, so don't add
cancel-aware completion logic to the bulk path, and don't screen the cancelled future out of
`LocalAsyncCache.get`'s present branch, which the adopt-the-found-future decision covers.

**The bulk fill overrides a caller's completion of its proxy; a single-key load does not.**
`fillProxies` obtrudes the loaded value even when a caller completed the proxy first, because the
cache was asked for the load and holds its result apart from the future it handed out. The likeliest
such completion is a timeout the caller meant for itself: `orTimeout` and `completeOnTimeout`
complete the future they are called on, and here that future is shared. Measured with either on the
in-flight future: a bulk load still installs its value and returns it from `getAll`, while a
single-key load caches the caller's fallback or, after `orTimeout`, discards the load. If the first
completion won, one caller's timeout would decide the mapping for every reader, and each outcome
would need its own decision: finalize a value the cache did not load, or remove the entry and drop
the load. Ordering does not favor the caller either, since completing a returned future is not a
cache operation and the fill takes effect after it. A `REPLACED` notification would need a choice of
which value, and a failure the caller sets leaves the proxy without a handler to remove it, so the
fill ignores the caller's completion as the choice least likely to leak or mishandle the entry (Ben,
2026-12-09). The cost is the hazard `obtrudeValue` documents: the caller's `complete` returns true,
and dependents that ran before the fill keep its outcome while later readers see the load's; those
dependents keep it under either rule. A change to the mapping still beats the load on both paths,
since a `put` of a distinct future or an `invalidate` leaves the completion's conditional `replace`
nothing to finalize; a caller that wants its own value replaces the mapping with a distinct future.

On a single-key load the mapped future is the loader's result, so `handleCompletion` cannot tell a
caller's completion from the loader's and keeps the first. Overriding it would need the result
recorded apart from the future, which the cache could do only for the futures it creates
(`get(key, Function)` and the default `CacheLoader` paths), not for `AsyncCacheLoader` or
`get(key, BiFunction)`, and storing a cache-owned future instead changes the returned future's
identity and cancellation. Both objections are recorded in *Async Synchronous View*. Accepted (Ben,
2026-12-09): a caller that wants a timeout applies it to `future.copy()`, the JDK's defensive copy
against client completion.

**A bulk proxy that the caller completes and writes back keeps the caller's deadline.** When the
caller that completed the proxy also writes it back with `put`, that write dates the caller's value
with `expireAfterCreate` and clears the sentinel, so the fill's quiet `replace` keeps that variable
deadline and the loaded value never gets its own `expireAfterCreate`: one whose creation duration is
shorter overstays by the difference. Without the write the proxy still carries the sentinel, and the
fill dates the loaded value itself. Accepted with the override (Ben, 2026-12-09).

## TimerWheel

**Wheel resolution is one level-0 tick: `2^30` ns (~1.074s).** An advance within a tick
(for example `0 → 1`) yields `delta = 0`; crossing `-1 → 0` after the wrap-bias repair crosses
a rebased boundary and yields 1. Hashed wheels process whole ticks to retain O(1) insertion
and deletion; see [research foundations](research-foundations.md) on timing wheels.

Queries filter an expired entry immediately, but physical removal and its notification can
wait until the next tick. On a fake ticker, expiries of 1ns, 1ms, and 500ms stayed resident
after `cleanUp`; `setExpiresAfter(k, 0)` was reaped at `2^30`, not `2^30 - 1`.
The bound is one tick, not a whole wheel revolution: `expire` scans `[start, start + delta]`
inclusively (`steps = 1 + delta`) and checks each node's deadline. `getIfPresent` and
`containsKey` filter without removing; the compute path (`get(k, fn)` through `remap`) reaps.
Fixed expiration is more eager because its deque has no tick boundary to wait for.

**That bound assumes a deadline that has not moved since the node was scheduled.** A
variable-expiry read applies its new duration through `tryExpireAfterRead`'s CAS and leaves the
matching `reschedule` to `onAccess`, which runs only when the read buffer accepted the node. A
dropped offer leaves the node in the bucket its previous deadline chose, so a shortened deadline
waits for that bucket's sweep. Measured with an `Expiry` of 1h on create and 2s on read, 400 keys
read once each on the default executor and system ticker: 208 to 368 keys across five trials kept
their original bucket and none were readable, and the deterministic fake-clock arm reaped them with
`EXPIRED` at 3574s against the 3s they had asked for. A `Scheduler` does not shorten the window,
because `getExpirationDelay` reads bucket occupancy rather than deadlines and reports the next flush
3569s out. The delay ends at the sweep of the previous deadline's bucket, at or before that deadline,
so a dropped read never makes an entry outlive the schedule it already had; a lengthened deadline
self-heals the same way, its node sitting in an earlier bucket whose sweep pushes it forward.
Accepted: the node reference is gone once the offer is dropped, routing the reschedule onto the write
buffer would put most reads of such a configuration on the MPSC queue, and declining the CAS instead
would leave the entry readable past the duration the user asked for.

**`setExpiresAfter` reschedules through the write buffer only for a shortening or for an extension
beyond the 1s tolerance.** A smaller extension relies on the same self-healing, so `oldest()` and
`youngest()` order the entry by a deadline at most a second stale. A shortening keeps the write
buffer: a lost reschedule would leave the entry resident past its new deadline. The JCache adapter
calls `setExpiresAfter` on every access-expiry hit, and the `UpdateTask` made each hit pay what a
write pays. Alone, the skip took such a hit from ~2.2 us to ~195 ns on 8 threads. Beside the
adapter's own millisecond skip it saves ~25 ns more. Pinned by
`BoundedLocalCacheTest.expireTolerance_setExpiresAfter` and
`ExpirationTest.setExpiresAfter_reschedules`.

The resolution is accepted for a cache's maximum-lifetime contract. It aligns with the 1s
expiration tolerance and pacer's minimum delay; a bounded cache can also reclaim by size.
An eager current-bucket sweep remains a possible optimization, not an approved change.
It costs O(bucket occupancy) per maintenance cycle: detach onto `pending`, deschedule, and
reschedule every not-yet-due node, instead of paying once per tick. Measure that cost before
removing `delta <= 0`; a nearest-bucket heap is another structure for stricter timer resolution.

**`expire` detaches its bucket onto a field-backed, circular `pending` sentinel.** Detachment
prevents a not-yet-due node from being rescheduled into the list being drained, especially on
the last wheel's single bucket. It does not prevent a nested `RemovalTask` from descheduling
an entry it already holds. A stack-local detached chain used to strand the remainder when
that operation cleared the carried successor's links. Preserve all three protections:

- The chain lives on a **field** (`pending.next`), not a local, so a nested `unlink` of the head
  repairs the walk's anchor through the ordinary path with no special case. The loop must re-read
  `pending.getNextInVariableOrder()` each iteration rather than carry `next` across the callback.
  This is the leg `advancing` cannot cover: a nested `deschedule`/`reschedule` arrives via
  `drainWriteBuffer` → `RemovalTask`/`UpdateTask` and never calls `advance`. Verified by keeping
  `advancing` while restoring the stack-frame detach — the regression test fails identically.
- Both lists stay **circular**. A linear or sentinel-less chain breaks `reschedule`'s
  `getNextInVariableOrder() != null` scheduled-check (a tail with a null `next` reads as
  unscheduled, so it gets linked into a bucket while still chained) and makes `unlink` a silent
  no-op on the tail. The invariant is *scheduled ⟺ non-null links*, which is also why the in-flight
  node's links are nulled before it is processed. A self-closing ring fixes the live-bucket splice
  but **not** the stranding — verified by building it and watching the regression test still fail.
- `advance` **defers while `advancing`**. A recursive advance would append its bucket to the same
  list and splice the combination into its own bucket, and — the leg that matters more — it moves
  `nanos` forward underneath the in-progress caller, which then rewinds or skips buckets and leaves
  entries permanently unexpired. It returns before touching `nanos`, so the nested call is a true
  no-op rather than skipping a time span. The predicate must be the explicit flag, **not** "is
  `pending` non-empty": the outer walk empties `pending` the moment it unlinks its last node, so
  the inferred version lets a nested advance through in exactly that window. That was a real
  defect in the first cut of this fix, found by the fuzzer in 559 runs.

Pinned by `BoundedLocalCacheTest.maintenance_recursive` (a removal listener on a same-thread
executor invalidating a sibling and calling `cleanUp()`) for the field-backed walk and the
circular lists. It passes with the `advancing` check deleted; `TimerWheelFuzzer`, whose eviction
answer advances the wheel again, fails within seconds without it. `ReentrancyFuzzer`'s variable
expiration fails in seconds when the walk carries `next` across the callback, where its fixed
expiration ran 1.3 million inputs without failing.

**`getExpirationDelay` returns when a bucket is next *flushed*, not when an entry is due.** A flush
either expires the entry or **cascades it towards a finer resolution**, so the wake-up is needed even
when nothing is due at it. `expire` covers ticks `[previousTicks, previousTicks + delta]`, so a bucket
at offset *b* flushes at `(b << SHIFT[i]) - (nanos & spanMask)` and the **current** bucket — whose tick
has already passed — flushes at offset **1**, one tick out, *not* a full `SPANS[i]`. Both places that
compute this must use that offset-by-one:
- The main scan clamps with `Math.max(1, j - start)`. It previously fell back to a whole `SPANS[i]`
  when the current bucket was occupied *and* returned before probing `start + 1`, hiding an event one
  bucket ahead that then fired up to a span late (68.7s / 1.22h / 1.63d on wheels 1–3; wheel 0 is
  absorbed because both values are ≤ `Pacer.TOLERANCE`). Reachable because `findBucket` chooses the
  **wheel by duration** but the **index by absolute time**: a duration within `nanos & spanMask` of
  `SPANS[i+1]` wraps a full revolution onto the current bucket, so a far-future entry masks an
  imminent one. Don't restore the `delay > 0 ? delay : SPANS[i]` ternary — with `buckets >= 1` the
  result is always positive, so the guard is dead.
- `peekAhead` checks the higher wheel's **current** bucket as well as `ticks + 1`; both flush at the
  same instant. This leg is benign on its own — only wrap-arounds land in a wheel ≥ 1 current bucket
  (measured: over 300 random wheels no entry there is ever due before that wheel's next tick), so the
  missed flush would only re-file an alias. It is honored anyway so the derivation "current bucket ⇒
  only aliases" isn't load-bearing, and so the contract is assertable.

On the common pool a partial drain does not depend on this delay: `expireVariableEntries` re-arms
via `PROCESSING_TO_REQUIRED` and the cleanup is resubmitted at once. With a `Scheduler` and
another executor the re-arm rides the pacer fire that this delay scheduled, so the delay is measured
from the current time, not from the clock that a spent budget rewound (see *Pacer*), pinned by
`ExpirationTest.schedule_spentBudget_overdueBucket`. The bucket rules are pinned by
`TimerWheelTest.getExpirationDelay_occupiedCurrentBucket`, and by `getExpirationDelay_fuzzy`, which
asserts **exact equality** against an oracle scanning every bucket of every wheel but draws one
schedule per run, so it caught the restored whole-span fallback in only 2 of 21 runs. That fuzzy
assertion was previously vacuous — it guarded the assert with its own condition and compared an
absolute `variableTime` against a relative delay — which is why the defect survived the fuzzer.
The fuzzy timers fill every higher-wheel bucket, so `peekAhead`'s choice of bucket is pinned by
`getExpirationDelay_occupiedCurrentBucket_higherWheel` and `getExpirationDelay_hierarchy`, whose
deterministic clocks sit in a wheel[1] bucket other than 0 or 1.

**The `VarExpiration` traversers list wheel 0's current bucket last.** It holds the entries due
within the current tick and aliases a revolution away, so `oldest()` lists the former after entries
due up to a minute later, and `youngest()` lists them first. That is accepted under the views'
"roughly ordered" contract. Starting at the current bucket misplaces the aliases instead, and
splitting it into two visits must classify each timer once, since a concurrent read can move a
deadline between the visits and list the entry twice or not at all; the buffering that needs is
not worth it for a best-guess order. The traversers are also wheel-major and unsorted within a
bucket, so they can invert two entries by up to one span of the higher wheel.

**Interner `drainKeyReferences` does not need a value-identity check.** Unlike values, keys on
interned nodes never rebind. Cleared references now compare equal only to themselves. In the old
implementation, hash-colliding cleared keys could alias, but both polls still evicted both nodes;
only attribution swapped, unobservable with uniform `Boolean.TRUE` values and no listener.

## Builder and bulk loading

**`LoadingCache.getAll` is not atomic.** Valid entries may commit before failure and are not
rolled back. Per-key null results omit that key; bulk maps must omit a key to mean no value.
An explicit null value fails the bulk load in both sync and async paths, matching Guava's failure,
though not its residue: Guava first stores every non-null entry, where the synchronous path keeps
only the entries before the first null and the asynchronous path keeps none.

**`Caffeine`'s builder mirrors Guava's `CacheBuilder` validation shape, asymmetries included.**
`refreshAfterWrite(long, TimeUnit)` checks the unit before state and requires `duration > 0`;
`expireAfterWrite` / `expireAfterAccess` do not check the unit first and allow zero.
Consequently `expireAfterWrite(-1, null)` throws `IllegalArgumentException` rather than NPE.
Changing either order diverges from `CacheBuilder` and the adapter's compatibility suite.

**`Caffeine.from(CaffeineSpec)` disables strict parsing**, matching `CacheBuilderSpec` and
allowing programmatic overrides such as a weigher after `maximumSize`. The possibility of
accidentally disabling eviction is accepted.

## Serialization

**The `SerializationProxy` captures configuration only, and intentionally drops
`executor`, `scheduler`, and custom `StatsCounter` suppliers.** Threads and
executors are runtime state, not serializable configuration; the deserialized
cache uses the defaults (common pool, disabled scheduler, default counter),
matching Guava's proxy behavior. Don't propose capturing them.

**Serialization is same-version only, and that is not a gap to close** (ruled
2026-08-15). The library never promises cross-version compatibility, and neither
does Guava; a promise of that kind has to be offered by the contract rather than
expected of it. So a finding of the shape "a stream written by an older release
deserializes into a broken or silently wrong cache" is closed on principle, not
on reachability or on whether the failure is loud. No `serialVersionUID` bump, no
`readObject` defaulting, no wire-format tolerance shim, no release note, no
javadoc qualifier. This covers `SerializationProxy`, `CaffeineConfiguration`, and
any serializable type added later.

**Proxy field names and sentinel values are still wire format within a version.**
Two changes broke cross-version streams: the `loader` → `cacheLoader` rename
(3.0.4) and the `0` → `UNSET_INT` sentinel change for the three duration fields
(3.2.4, the zero-duration fix). The reason to know this is not compatibility but
debugging a bug report: streams from ≤ 3.2.3 carry literal `0` for unset
durations, and a field *absent* from an old stream deserializes to the JVM
default (`0`/`null`), because field initializers do not run during
deserialization.
