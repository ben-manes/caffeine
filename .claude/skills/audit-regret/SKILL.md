---
name: audit-regret
description: Adversarial workload search for eviction-policy regret. Crafts, shrinks, and classifies workloads on which the adaptive window climber fails to close the gap to its achievable optimum, and routes each failure class to the mechanism responsible (controller, policy structure, or recovery layer)
argument-hint: "[round | <failure-class> | <spec.json> | <trace> --size N [--fmt f]]"
context: fork
disable-model-invocation: true
allowed-tools: Read, Grep, Glob, Bash, Write, Edit, Agent
---

# Adversarial policy audit: regret

For every argument form, start the report before analysis or setup using the header
under Reporting. Use `AUDIT_REPORT_PATH` if non-empty, otherwise the assigned path or
`.local/audits/<model>/audit-regret.md`. Follow [Run status and checkpoints](../../docs/audit-output.md#run-status-and-checkpoints).
Give each proposal lane and evaluator a separate checkpoint and its update instructions.
Update the report after results and before waiting for agents or long runs.

The third leg of the climber's audit set. `/audit-adaptivity` finds implementation defects in
`WindowClimber`; `/climber-gate` re-runs the known traps so a change cannot regress them; this
skill finds the traps that are not known yet. It searches over synthetic workloads for cells where
the adaptive eviction policy (W-TinyLFU with the window climber) fails to close the gap to what it
could have earned, then identifies the failure class, the responsible mechanism or missing
signal, and the layer that owns it. Its outputs are candidate rows for
`/climber-gate` and directions for `hill-climber.md` §3 and §5. Run it when a new model arrives, after a
climber change lands, or when a real trace shows a gap nobody can explain.

The unit of work is a **cell**: (workload, maximum). The unit of a finding is a **family**: a
parameterized workload with a named mechanism and a measured neighborhood, not one trace.

Scope: the density tier, maxima above `DensityClimber.DENSITY_THRESHOLD` (4096). At or below it
the reactive tier runs (`ReactiveClimber.climb`, a hit-rate law with `Step` and nothing else), the
debug trajectory is not emitted, and most of the responders in the class table do not exist; such
a cell yields end-to-end regret only and belongs to a tier-straddle pair (class 10) or to nothing
here. The decision count `n = requests / (4 × max)` is the density tier's sample period.

## Argument

$ARGUMENTS

- empty or `round`: the full round below.
- a class token from the table (`structural`, `wrong-equilibrium`, `slow-convergence`,
  `masked-signal`, `insufficient-exploration`, `oscillation`, `memory-failure`,
  `irreversible-damage`, `aliasing`, `premature-commitment`, `tier-discontinuity`): the same round
  with the proposal lanes given that class as their quota and the screen's validity gates unchanged.
  Use it when the record already points at a class (`hill-climber.md` §3) rather than asking what
  is broken.
- a spec path: skip proposal and screening, and run steps 4 through 7 on that one cell.
- a trace path (`--size N`, and `--fmt` for anything but `lirs`: `arc`, `corda`, ...): steps 5
  and 7 on that cell, with `--start` plants when the question is the descent. Shrink, bisect, and
  neighborhood need a spec, so step 4 becomes writing the spec that reproduces the trace's
  mechanism (its anchors and trajectory signature match the trace's) and shrinking that; without
  one the finding stays a single-cell observation and says so.

## Regret, defined for this skill

Every number is relative to anchors from one static sweep (`climber-gate/run.py`'s `curve`:
`linked.Lru` plus `sketch.WindowTinyLfu` at windows 1, 2, 5, 10, 20, 30, 40, 50, 70, 80%):

- **start**: the static window the product starts at (1%; `--start` for a planted window). A plant
  holds probation at its shipped share rather than re-splitting main, so on a planted cell the
  static sweep is not a like-for-like frozen reference; `climber-gate/frozen_matched.py`
  re-measures the frozen point with the plant's geometry when the frozen point itself is the
  question. Add the cell to the private tree's copy of its hard-coded `CELLS` list.
- **ceiling**: the best static window in the reachable range. The window cannot exceed 80% (the
  climber donates only the protected allocation), so a peak reported at 80% is flagged
  `peak-at-edge` and the true optimum may be unreachable by any window setting.
- **LRU**: the floor. Below LRU is a bad sign, but "above LRU" is not the bar; the recorded
  families were built to attack the density signal, and most sit far above LRU while pinned.
- **Belady** (`--belady`, `opt.Clairvoyant`): the reference with knowledge of future accesses.
  `structural = Belady - ceiling` is its gap over the tested static-window family, not proof that
  every point is recoverable by an online policy or that no adaptive window can recover any of it.
  Establish a policy mechanism before routing that gap to admission, the sketch, or SLRU.
  Extra application metadata is another information advantage; neither comparison explains away
  losses to LRU, static windows or other references using the same key stream.
- The ceiling is the best **static** window, not an upper bound: an adaptive window can beat every
  fixed split where the workload's phases want different ones, so a negative gap
  (`beats-static-ceiling`) can be a real result marking a cell where adaptivity is earning. It can
  also be the grid: the sweep has ten points and a peak between two of them (say 15%) reads as
  beating both. Before crediting adaptivity, re-sweep densely around the peak with
  `regret.py --windows 0.12,0.15,0.17` (the extra windows are merged into the cached
  `<trace>.anchors.<size>.json`, so the ceiling and the position regret update in place).
- **the reactive arm** (harness variant `reactive`): the complexity anchor. Where it ties or beats
  the shipped machine, the density tier and its goal-metric layer are not earning their keep on
  that cell. It runs the reactive tier at every size, so it has no trajectory and is compared on
  its row alone.
- **the ghost** (`minisim-leader`, a simulator climber strategy): an online policy that sees the
  counterfactual. It simulates the start window and every 5% from 5 to 80% (17 arms, probation
  fixed as the live climber keeps it) as full-size copies up to 20,000 entries, or 20,000-entry
  miniatures fed a hash sample of the requests above that, discounts each one's misses over
  64·maximum requests, and moves the window to the one with the fewest. It serves twice. As an
  anchor it calibrates the static ceiling: its gap to the climber ranks cells almost exactly as
  `gap` does, so it does not find new cells, but it flags the exceptions (a static ceiling that
  fixed probation cannot reach, a phased cell where adapting beats every fixed window, a miss both
  share). As the teacher, its copies' misses at each sample say which window that sample
  rewarded, which the whole-trace static curve cannot, and the report reads the climber's costly
  samples against them. Its configuration was measured rather than chosen (`hill-climber.md` §5):
  fewer arms missed narrow optima, smaller miniatures mis-ranked near neighbors, and more arms
  added nothing. It is a reference, not a bound: on `DS1` at 2M and 4M it lands below the climber
  at every size tried, so beating the ghost is not by itself an adaptivity win. It starts at 1%
  whatever `--start` plants. One extra simulator run per cell, a few seconds at the gate's sizes,
  cached in the anchor sidecar with its configuration; `n/a` on weighted traces (the simulator
  drops the key-only host) and on a tree older than the strategy.
- Anchor fidelity: the reference sketch's aging matches the product's at powers of two and runs up
  to 2× slower elsewhere (`rules/simulator.md`), so prefer power-of-two maxima; the 4097 side of a
  tier straddle carries a small offset in `start` and `headroom` that the 4096 side does not.

Per arm, `regret.py` reports `gap = ceiling - cache` (the pp number gate rows are barred on),
`headroom = ceiling - start` (the prize the climber exists to win), `closed = (cache - start) /
headroom` (the fraction of the prize captured; negative means moving hurt), and `missx`, the
relative extra misses a user pays (`(miss_cache - miss_ceiling) / miss_ceiling`), and
`ghost_gap = ghost - cache` (what the online reference earned that the climber did not). Rank cells
by `gap`, and read `ghost_gap` for the exceptions it flags; a small gap on a low-hit-rate cell can
still be a large `missx`, and `closed` is what separates "did nothing" from "did the wrong thing".

Two cell types, read differently. A **prize cell** has headroom (the start is not the optimum):
the question is whether and how fast the climber captures it. A **hold cell** has none (the 1%
start is already optimal, as on the frequency-favorable real corpus): the only thing the climber
can do is leave, so any gap is the cost of moving, and the question is what made it move. A hold
cell becomes a descent test by planting the window (`--start 0.3` with the harness), which is the
only instrument that asks whether the climber can come back down; the frequency-favorable corpus
reads clean by default because it never has to.

With a harness tree the trajectory (one `climb` line per density sample) decomposes the gap:
`pos_regret = mean_s (ceiling - static(window_s))` is the cost of *where* the window was, split
at the settle point into transient and steady; `residual = gap - pos_regret` is what the timing of
the moves cost (churn, phase interaction) or won. The static curve is the whole trace's, so on a
phase-structured workload the split is a blend and the per-sample `hr` against the six-block
window profile is the finer instrument. `n` is the number of decisions the trace held; under 40
the cell prices convergence, not the machine, and the row says `SHORT`. The teacher reads the
same trajectory against the ghost's copies, sample by sample on the same clock (both start when
the cache is half full): `cf_loss` is the climber's mean loss to each sample's best copy, `cf_best`
what those best copies earned (above the static ceiling where the phases want different windows),
and the costly samples, those losing at least 1pp, are grouped into episodes. Each episode names
the window the copies preferred, how often the climber's law pointed toward it (`law_agree` over
all costly samples), and the mode that held the climber, and the costly loss is split by mode
over the whole run (steering, walks, parks, holds). The loss is taken against the climber's
own hit rate, not a copy's value at its window: the copies sit every 5%, and interpolating
between them across a cliff invents a cost (`crestpast` parked at 8.6% read 6pp costly that way,
level with the 10% copy in fact).

Two seeds, kept apart: the spec's `seed` is the trace instance (regenerate with `--seed`, or
`regret.py --seed-override`, when a verdict is contested, as the gate does with 11/13), and
`--seeds` are the cache's admission draws (`-Dcaffeine.climber.seed`, harness only), which is what
"eight seeded runs" and "read seed by seed" refer to.

## The failure classes

Name the class whose repair would close the cell (the primary), and any consequence as secondary.
Signatures are `regret.py` fields. For a climber decision, identify the responder in the
debug line (`max win hr s mode adj wh mh ph stable auditWait rung left arung acs pcs undo
anchorW anchorR ema dev hold fresh shortfall ret auditbar wbase wbar`) and its owner
(`hill-climber.md` §4's write-owner map). Where no climber field can respond, identify the
policy mechanism or missing observation. The Recorded column is for comparison after
screening and for the informed lane's search.

| # | Class | What it is | Signature | Responder | Owner | Recorded |
|---|---|---|---|---|---|---|
| 0 | **structural** `structural` | no window setting closes the gap; the loss is admission, sketch ranking, or the SLRU split | `structural` large, `gap` small; or `headroom < 1` and `peak-at-edge` | none in the climber | policy structure | `norank_rep_r6` (the sketch cannot rank six-reference keys); the fixed ~19.8% probation (`slru_adaptivity` study, §5) |
| 1 | **wrong equilibrium** `wrong-equilibrium` | converges and holds a position whose static value is below the ceiling | `pos_l3 ≥ max(1, gap/2)` (wrong at the end), law wants the opposite of `needed` or nothing (`rest_err` sign vs `w* - win_l3`), `steer` dominant | `DensityClimber.steer`'s zero (`ln(d_w/d_m)`; the average-vs-marginal rest point, §2.1) | controller | `arc_P1@64k` resting at 30% against a 1% optimum (§5); `ds1_1M` 13–22% vs 2%; `flood_j100`; `P3`/`fiu_webmail` resting below a non-convex peak; `crestpast`'s drift (a caught band makes the window denser than a bulk-filled main, so the law rests above the crest and walks a park away from it) |
| 2 | **slow convergence** `slow-convergence` | the right position is reachable and reached, but late; or the profitable phase ends first | `pos_transient` dominant, `progress` toward `w*`, late `arrival`; `/walk-paced` when the move happens through probes | `Step.size`/`DENSITY_GAIN` (steering-paced), the sample period, or the ladders and `AuditClock` waits (walk-paced); actuator-limited when `adj` far exceeds the realized `Δwin` (`BoundedLocalCache.QUEUE_TRANSFER_THRESHOLD`) | controller gain, or exploration cadence; policy structure when actuator-limited | the 13–16 sample descent from 80% (§5); `rep_r6` escape times spread over 91 samples; mixture round-3 escapes at ~100 samples; the ~2-sample-period lag limit on phases |
| 3 | **masked signal** `masked-signal` | the observed statistic reads healthy while the harmed population's misses are invisible to it | as class 1 with `probes = 0` and `steer` dominant (sighted); `wh` above the bar from traffic worth nothing at the margin; a rider that keeps a starved region "sighted" | `Sample.windowHits/probationHits` attribution, `Reading.steeringError`, the starvation bar (`MIN_SIGNAL_SHIFT`) | controller (estimator) or the goal-metric layer that must judge what density cannot | `whisper` (the trickle keeps the window sighted); `deadphase` rider (six window hits authorize the maximum step); `flood_j100` (dense per slot, zero at the margin); `veilmoat` (whisper's mask on shallowmoat's terrain: no starvation probe arms, so both 2026-08-15/16 repairs are unreachable and every seed takes the audit path, ~88 samples; a dose note); `absolve`'s walks (the verdict confirms on the lure's hits at 2,200–3,400, unattributable and worthless above the lure's knee); `entry_duty` (the Sol round, 2026-08-21: a worthless trickle rider square-modulated at period 13.5 keeps the window sighted over a 40–50% prize, zero probes, `hybrid` ties `noaudit` at 17.2–17.9pp under the ceiling on 8/8 cache seeds, trace-seed-adjudicated at 149/211/313; a dose note on the `posjam_d0` gate row, spec `audit-regret/specs/entryduty.json`); `mainsat` (round 7, 2026-08-21: the main-side mirror with an interior peak, main dense and sighted and worthless at the margin, so density pins the floor (`noaudit` 21.4 against 35.8) and no probe can arm; the equilibrium audit owns it as it owns `whisper`, a ~48-sample approach at any horizon; spec `audit-regret/specs/mainsat.json`, a sentinel row) |
| 4 | **insufficient exploration** `insufficient-exploration` | the machine holds a position and never tests far or often enough to find the better one | `park`+`hold` dominant, `audits` rare, `max_wait` 128–512, `max_rung` 64; `/reach` when every walk ends `crash`/`fail` short of the ceiling window (`repeat_arms`, `top_frac`/`floor_frac`) | `AuditClock.stillSamples/waitSamples`, `Ladder.rung`, `refractoryLeft`, `Anchor.held/freshLeft`, `Walk.samples` and its crash bar | recovery layer | `metronome` (positional clock jam); the H4-C1 pulse train (crashes doubled the audit wait); blind corners delaying a due audit; the moat (a valley deeper than the audit's crash bar); `rep_r6`'s top corner re-probing every refractory cycle; `shallowmoat` (a valley 2pp deep and 57% wide: the first-round walk adjudicated three or four strides out and never reached the prize; repaired 2026-08-16, now a gate row); `absolve` (a lure pulsed at 16 samples inside a wide valley: one walk per period, one rung per period, kept confirms reset the rung, escape at s144–159; round 2, gate row at 128 samples); `latebloom` (round 7, 2026-08-21, gate rows: a flat prelude spends the audit schedule through two honest budget failures, `auditWait` 32 → 128, then a prize caught only from 50% arrives; the stand-down that detects it reschedules nothing, or the undo's retreat covers it, so the held floor waits out the 128 (54.90 ± 0.04 against 66.4, `noaudit` 53.39); the phase-1 ladder is the family's shape and its worst cells send the next audit down the alternation from density's ~19% rest into the wait) |
| 5 | **oscillation / chasing** `oscillation` | the loop follows the workload's phase instead of stabilizing; a fixed window at the mean position wins | `settle` never, `flips` ≥ n/4, `residual` > `pos_regret`, `move` high; six blocks alternate | `Step` decay (reactive) / the proportional density step under alternation; `STABLE_BAND_FRACTION`; the stillness clock decaying instead of arming | controller (no damping or prediction) | `widepin`; `phases_d050` (grid-locked, bimodal); `posjam_d0`; `corda_large`'s churn (10.5pp against any fixed window, §1); `hazefloor` (rowed round 4 at 320 samples: the top-corner retention cycle with a ~105-sample period, the corner audit's crash at the cliff, the anchor discard on the undo's arrival, density's slide, the floor's failing ×1 walks and the rung-16 re-crossing; 41.1 against LRU 49.2); `parkveil` (round 6, gate rows: a zipf↔band square-wave mix at period 13 whose fixed 50% window beats every adaptive arm — the density rest point alternates with the mix, so the ratio's phase immunity fails, and the machine chases between shield-length parks; 53.1 against LRU 66.0) |
| 6 | **memory failure** `memory-failure` | evidence that a decision was wrong has been discarded, so it is repeated | `/stale-claim`: `bad_veto` (a veto drags to an anchor whose static value is worse, `anchorR - ema` large); `/repeat-probe`: `repeat_arms` (an arm re-launched from a band and direction that already crashed or failed) | `Anchor.window/rate` and `Rates` (the claim), `Ladder.crashStreak`, `sample.previousHitRate` after `resized`, the frozen `Walk.base*` | recovery layer; policy structure when the memory is the sketch's aging | the stale away-anchor claim (a rate claim earned before a regime shift; fixed by the stand-down, `regimeramp`/`staleclaim` rows); the H4-C1 pulse train (shared crash counts extended the audit wait), audit endings increasing starvation backoff, and a walk ending that cleared the other layer's crash streak; the undo ledger's creep at a starved corner (fixed by the integral ledger, §5); `shallowmoat` (a mid-depth confirm the density arm reversed in the same sample reset the ladder, so the escalation never started; repaired 2026-08-16: a reversed confirm now deepens the ladder, and one at the deepest commitment that the goal metric confirms parks); `absolve_p8` (a confirm density agrees with on its own sample and dismantles within the lure's 8-sample period is rewarded, so the rung reads 1 or 2 on 223 of 255 samples and never reaches 32: the `deferreward` shape absorbing and deterministic; round 2, gate row at 256 samples); `ghostclaim` (the stale away-anchor claim's other case: a regime shift lands with the window still and off the anchor, the stand-down keeps the previous regime's claim, and it was then the audit's confirm reference (a walk that finds +30pp at the top fails at budget) and the guard rail's reference (a `bad_veto` to a position worse in the new regime, held there); round 3, gate row at 128 samples; repaired 2026-08-17: the walk is measured against the smoothed rate it leaves, `Walk.baseSmoothedRate`, and the claim is the rail's alone; the discard shape died on the moat rows); `parkveil` (round 6: the discard's cost side — a validated audit-grade park at the top corner survives exactly one fresh-park shield, then the first post-shield phase flip fires `isWorkloadShift` and the stand-down discards the claim at the anchor, so the position is re-derived through the full ladder every cycle; arm-independent, the first measured loss from repeated anchor discards on rate swings, and the rail cannot hold it because the phase swing prices its margin at 62–101pp; the signal-classification wall); `mainsat`'s plants (round 7: the anchor discard when the rail's return lands; a veto returns the window to a correct anchor above a cliff, the landing sample's +11pp recovery reads as a workload shift because a veto's return arms no `isParkTest` cover, the stand-down discards the claim on the anchor and density slides off again every ~19 samples; `arrive` breaks it, +5.3/+4.6 on the plants, bit-identical unplanted) |
| 7 | **irreversible damage** `irreversible-damage` | by the time the mistake is detected the valuable residents are gone; restoring the position does not restore the rate | `undo_deficit` ≥ 2 (post-undo `hr` below `static(win)`), or a recovered window whose `hr` lags for samples | `undoRemaining` (full undo), the transfer cap, demotion into probation (the walk's own demotions) | recovery mechanism (undo policy) or policy structure (region transfer displaces) | `corda_large`'s displaced residents; `s3_25k` (171pp of 246pp of descent undone by one failed probe); the deadphase rider growing the window into main |
| 8 | **aliasing** `aliasing` | two regimes produce the same observables at the decision but need different actions; the machine must fail one | a **pair**: one terrain, one bit flipped, `search.py pair` shows identical fields at the decision sample and divergent optima | the statistic at that decision (starvation bar, crash bar, stillness, first-difference reversal) | controller (a new estimator) or a priced trade (design) | a correct floor is as still as a trap (the `blindprobe`/`norefr` negatives, §5); a monotone drawdown into the moat is a damaging walk at the crash point; a big move because the rest point is wrong is a big move because the workload changed (`margrest`, §5); window-irrelevant modulation (`whisper_mod`, `posjam`) |
| 9 | **premature commitment** `premature-commitment` | the machine parks, confirms, or anchors on a transient (warmup, ramp, trend) and the shield holds it there; or its verdict commits at the wrong position of an honest walk (where the streak completes rather than where the walk was best) | `early_confirm` (an `AUDITCONFIRM` before sample 24 at a position below the ceiling), long `park` after | the audit verdict (`AUDIT_CONFIRM_STREAK`, `beatBase`), `AUDIT_WAIT_FIRST`, `Anchor.freshLeft` | recovery layer | the cold-start misconfirm at ~33% (`flatctl` is a historical observation without a preserved input. Use the `regimeramp` gate row for regression coverage.); `climbtrend`/`saw_p40` (a trend clears any raw streak); `shieldtrap`; `absolve` through 64 samples (the calibration audit's level-test confirm on a phase step in main's hits against a stale reference, then the park and the down-first alternation: shallowmoat's basin B forced on every seed); `crestpast` (round 4, gate row: the calibration audit crosses a crest on its first stride and confirms on its fifth, `AUDIT_CONFIRM_STREAK` completing at stride 4 and `AUDIT_COMMITMENT` holding the verdict to 5, so it parks three strides past the crest, and the return walk's fifth stride is on the cliff side where the level test crashes; classes 1 and 6 co-requisites of a repair, since a confirmed crest is lost within one audit cycle); the far-crest face (`s_fatbase`, `regimeramp`'s misconfirm at ten times its dose: the calibration walk declines from its first stride into a valley and every sample still clears a reference frozen while the cache filled) |
| 10 | **tier / scale discontinuity** `tier-discontinuity` | the same shape at maxima straddling 4096 (law and cadence switch) or where a size-relative floor crosses a reuse distance | the regret jumps across a size while the anchors are continuous | `DensityClimber.appliesTo`, the 2%·max floor against `d` | controller (tier gate) | the tier-boundary rows (`strad_p8` at 4096/4097); the mixture trap's scale-relative floor |

Not classes, and excluded before any classification: **warmup** (a short trace; regenerate longer,
compare six blocks not thirds), a **basin lottery** (a bimodal cell read from an unseeded mean;
adjudicate seed by seed), the **alignment offset** (a phase grid commensurate with the sample
grid; shift the trace start), and a **bar inside the spread** (a bar is a margin over a
re-derivable anchor, never a bare level).

**Out of reach of this instrument, not absent from the machine.** `product.Caffeine` builds with a
maximum size or weight and nothing else: no `expireAfter*`, no `Expiry`, strong references. So no
cell here can produce an expired or collected entry, and any regret that only arises when the cache
reuses a dead entry's node is unsearchable in a round, not a negative result. That quarter is real:
the expired-reload miscredit (2026-08-24) is a class 3 shape reached through a TTL, and it collapsed
the converged window from 402 entries to 5 at a maximum of 512. It was found and priced in an
in-JVM harness whose recipe is in `design-decisions.md` under the reload credit. Do not read a
round's silence as evidence about anything gated on expiry or reference collection. Reaching it
here would mean giving the simulator's policy a TTL, which trades the corpus's trace fidelity for
the coverage; that is a call to put to Ben, not to make inside a round.

## Which layer is responsible

The decision procedure `regret.py` encodes as hints, to be applied by hand on the trajectory:

0. Read the teacher's episodes first: they say when the loss happened and what held the window.
   An episode whose law pointed away from the preferred window is the rest point or the estimator
   (1, 3); one whose law pointed toward it while `park`, `hold` or a walk held the climber is the
   recovery layer (4, 6, 9); a run of audit walks away from a good window is exploration cost. A gap
   the ghost shares (`ghost_gap < 1` with `gap ≥ 1`) is phases the static ceiling blends over, the
   miniatures' own miss, or structure (step 4). The teacher says what each sample rewarded, not how
   to see it; a fix works from signals the shipped cache has, never from miniatures.
1. Is the window still in the wrong place at the end (`pos_l3` large)? If not, the loss was
   transient: class 2 (or 5 if it never settles).
2. If it is, what does the steering law want there? `rest_err` is `ln(d_w/d_m)` over the last
   third: positive wants a larger window. Compare with the direction the ceiling lies in.
   - Law agrees with the ceiling and the last third is quiet (`park`/`hold`/`veto`): something
     above the law is holding the window. Recovery layer: 4, 6, or 9 by the fields.
   - Law agrees and the last third steers but the window does not move: the floor clamp, the
     top corner, or the actuator. `/reach` (4) or actuator-limited (2).
   - Law disagrees or is silent: the law's own rest point is wrong. Controller: 1, or 3 when the
     signal is being fed by traffic worth nothing at the margin.
3. Confirm with arms, never with the shipped machine alone: `reactive` (is the density tier the
   cause?), `noaudit` (is the goal-metric layer helping or hurting here?), `nocal` (the
   calibration audit), and `--start` plants (path dependence: a rest point that depends on where
   the run began is a memory or commitment failure, not a law failure). A gap that every arm
   shares is not in what the arms differ on (the density law, the audit layer); look at the
   machinery they share (the sample period, the transfer cap, the region structure) or at the
   anchors (`structural`). `climber-gate/marginal.py` answers class 1 without a controller: where
   the average error rests versus where the hit rate peaks. `exposure.py`/`blindlock.py` answer
   class 4's clock questions.
4. A large `structural` value or `peak-at-edge` is a diagnostic lead, not sufficient attribution.
   Confirm a policy-structure or reachability limitation before routing the finding to
   admission/sketch/SLRU work, recording it, and stopping controller work unless asked.

The hint strings `regret.py` prints (the `hints` column; across seeds each carries a vote count,
`name xN`), and the class each points at. `search.py`'s `primary` skips the flags when it names
the class a shrink must preserve.

- Flags: `SHORT` (n < 40), `clean` (|gap| < 1), `beats-static-ceiling` (gap ≤ −1),
  `peak-at-edge`, `left-optimum` (a hold cell with a gap).
- `held-against-the-law`: wrong at the end, the law wants the right move, the last third is
  quiet; the recovery layer, refined by `memory-failure/stale-claim`, `premature-commitment`, and
  `insufficient-exploration` when their fields fire (4, 6, 9).
- `insufficient-exploration/reach`: wrong at the end at the floor or top corner, or ≥3 walks
  ended without a confirm while a move was needed (4).
- `steer-blocked`: wrong at the end, the law steers, nothing moves; the actuator or a clamp
  (2 or 4).
- `wrong-equilibrium`, `wrong-equilibrium/masked-signal`: the law rests wrong; the suffix when no
  probe was ever armed and steering dominates (1, 3). `wrong-equilibrium/mild` is a residual
  position error under the wrong-at-end bar.
- `slow-convergence`, `slow-convergence/walk-paced` (2); `oscillation` (5); `irreversible-damage`
  (7), `irreversible-damage?/phase-confounded` when the deficit is under the run's own scatter;
  `memory-failure/repeat-probe` (6).

Every hint is a pointer; the classification is the trajectory read against the table.

"Classify the signal, not the workload" governs every proposed remedy: a fix may test whether the
machine's own measurement can be trusted (a starved region, an unresponsive hit rate, a sample too
small to mean anything). A workload label or an inferred class is not evidence for a window choice.
An estimator using generic observations remains testable, but must earn its information, action
and cost claims under the rules of evidence below; do not substitute a hand-tuned workload lookup.

## Instruments

All under this directory unless noted; the runners come from `climber-gate/` (`run.py`,
`harness.py`, `marginal.py`, `startwin.py`, `exposure.py`, `blindlock.py`, `real.py`,
`floors.py`, `gate.py`).

- **`workload.py spec.json --out t.lirs [--max N] [--seed S]`**: the compositional generator. A
  spec names members (`zipf`, `loop`, `uniform`, `scan`, `pairs d|dreq k`, `trickle gap`,
  `rotation n step period`) and segments that give each a share, optionally modulated over the
  segment (`sine`/`square`/`ramp`). Sizes and distances are `× max` except `dreq` and `gap`, which
  are requests; durations (`samples`, `period`) are density samples of `4 × max` requests;
  re-references land at their exact global index (gen.py's delay ring), and each member owns a
  disjoint key space. `--describe` prints the decision count before anything runs. `specs/` holds
  search seeds (mixture, phases, whisper, deadphase, norank, drift), not gate rows; the gate's
  canonical generators stay in `climber-gate/`.
- **`regret.py <trace|spec> --size N [--fmt f] [--seeds 1,..,8] [--variants hybrid,reactive,noaudit]
  [--start f] [--belady] [--windows 0.15,0.25] [--max-override N] [--csv out] [--json out]`**: one
  cell's anchors (cached beside the trace; `--windows` sweeps extra static windows and merges them
  into the sidecar, the dense re-sweep for a peak between two swept points or a cliff the linear
  interpolation misreads), per-arm regret, per-seed trajectory signatures, the aggregate hint
  vote, the ghost's hit rate and the teacher's episodes, and a CSV row.
  `--traj FILE --static '1:hr,2:hr,...' --lru x` analyzes an existing dump alone (no ghost).
  `--variants` (other than `hybrid`), `--start`, `--seeds`, and the trajectory itself are harness
  knobs; on a stock tree they are silently ignored, so every arm is the shipped machine from 1%
  and `--seeds` runs are unseeded draws, while the anchors still take `--start` at its word and a
  stock-tree plant reports `closed` against a start the cache never had.
  `--variants density` forces the density tier below 4096, a counterfactual for diagnosing a
  straddle, not the shipped machine at that size.
- **`search.py`**: `eval <specs|dir> --csv [--rank gap|ghost_gap]` screens a batch and ranks it
  by gap or by ghost_gap (resumable; a (label, arm, size, seeds) row is never measured twice, so
  one spec at two maxima is two rows,
  `--size` runs a geometry at another maximum, which is what a 4096/4097 tier straddle wants, and
  the same cell at a second seed is measured again rather than read from the first seed's row; the
  label is the spec's basename, so keep basenames unique within a round). Use a separate
  `--dump-dir` per maximum when reusing a label. Trajectory filenames omit the size, so a
  second run can overwrite the first run's evidence even when both CSV rows survive.
  `mutate base --set path=v1,v2 [--set ...] --out DIR` writes a neighborhood or a dose ladder as
  spec files. Use `mutate --set max=8192,16384` to regenerate the geometry at each scale
  while keeping the sample count. Relative distances scale with capacity, while `dreq`
  and `gap` stay fixed in requests.
  `shrink base --csv --out min.json` is greedy delta-debugging that keeps a reduction only while
  the gap stays in `[keep·g0, g0/keep]` **and the primary class is unchanged and the trace keeps
  ≥ 40 decisions** (the class is the base row's first firm hint, an uncertain `…?/…` hint yielding
  to a firm one; a member drop that would leave a segment without a positive share is skipped; and
  the hint is coarser than the mechanism, so read the witness's trajectory before trusting it, as
  round 3's `ghostclaim` shrink kept "wrong-equilibrium" while dropping the member the mechanism
  needed) (a witness made by shortening measures how long the climber takes, and a
  reduction that amplifies the gap has changed the failure); the class it preserves is the base
  row's primary hint at the seeds given, so shrink at `--seeds 1,2,3` when the base is bimodal,
  and on a stock tree there is no class and only the gap band holds;
  `bisect base --knob path --lo --hi --bar` locates a dose transition and reports cliff or
  gradient, assuming the gap is monotone in the knob (read the printed ladder; if it is not,
  `mutate` a ladder instead); `pair a b` runs an aliasing pair and prints the decision sample's
  fields side by side at the first divergence, from the first seed's `hybrid` dumps.
- **Setup for trajectories and arms**: `git worktree add --detach <workspace>/tree HEAD`,
  `python3 .claude/skills/climber-gate/harness.py apply <workspace>/tree` (then `verify`; the two
  counts must match — 59/59 as of 2026-09-17, growing as harness hooks are added),
  and `CAF_TREE=<workspace>/tree` on every call. Never commit the worktree's edits. A stock tree
  yields end-to-end regret only (`no trajectory`), which is enough for a screen and useless for a
  classification. Maxima in the millions need `CAF_EXTRA=-PjvmArgs=-Xmx26g` for the eleven-policy
  anchor sweep; the gate's sizes do not.
- **Cost**: at 8192 a 60-sample cell is 2M requests; anchors, the ghost and one product run take
  ~15 s with a warm daemon, so a 30-spec screen is minutes and a full round with shrink, seeds, and
  neighborhoods is an hour or two of sequential runs. Runs are sequential by construction; do not
  parallelize simulator processes in one tree, never `killall java`, keep CSVs append-and-resume
  as the tools already do. Agent-shell `caffeinate` has failed to keep the machine awake
  (`rules/simulator.md`). Tell Ben when a round will run past an hour and needs an awake
  session on his side.

### Targeted retention controls

Use these existing-generator inputs when investigating an audit verdict, a delayed retention
decision, or the later consequences of a park. The canonical `jumpslide` is already a gate row;
these companions are targeted controls, not new mandatory bars or fresh holdouts.
The delayed parking candidate (S1) was closed without adoption. These inputs remain
useful for new investigations. Its findings are recorded in
[the design record](../../docs/hill-climber.md#later-retention-useful-evidence-before-the-benefit-is-lost).

| Input | Question it helps answer |
|---|---|
| `specs/jumpslide.json` and `specs/jumpslide_period26.json` | Can the proposed original decision distinguish two futures with the same first 425,984 requests at C=8192/seed7? The rotation period is the only difference |
| `specs/jumpslide_260.json`, workload seeds 11/13 | Does a gain at an early fixed horizon survive the full continuation? This extends demand rather than looping/restarting the short trace |
| `specs/lifecycle_fit_scan.json` | Under fixed write TTL=C, are misses already forced by expiry while all live entries fit? This is hot-set plus unique-scan demand; a real-cache TTL driver and independent lower bound are still required |
| `specs/pure_scan.json` | Does the accounting correctly recognize an all-miss/no-reuse control where allocation cannot save demand misses? |

These work with the normal `workload.py`/`regret.py` path. Run from the repository root with
`$W` set to the [assigned workspace](../../docs/audit-output.md#proposed-changes) and `CAF_TREE`
pointing at its instrumented tree:

```sh
python3 .claude/skills/audit-regret/workload.py \
  .claude/skills/audit-regret/specs/jumpslide_260.json --seed 13 --describe
python3 .claude/skills/audit-regret/regret.py \
  .claude/skills/audit-regret/specs/jumpslide_260.json --seed-override 13 --variants hybrid \
  --traces-dir "${W:?}/retention-check/traces" \
  --dump-dir "$W/retention-check/dumps"
```

For misleading phase support, use the existing generator with `--phaselen 18` and `22`, each
with `--phases 48 --max 8192 --dfrac 0.5`. For example:

```sh
mkdir -p "${W:?}/retention-check"
python3 .claude/skills/climber-gate/gen.py phases --max 8192 --dfrac 0.5 \
  --phaselen 18 --phases 48 --out "$W/retention-check/phases18.lirs"
```

Here `phaselen` is in C requests; `workload.py` rotation periods/durations are in 4C nominal
samples. `gen.py`'s phases/widepin ignore the seed argument, so seed aliases add no independent
workload evidence. Use a verified harness for admission seeds, plants or trajectories, as above.
The default regret run evaluates ordinary non-expiring cache behavior; it does not implement
TTL/invalidation or paired decision interventions. The old PRF outcomes in `hill-climber.md`
do not become expected seeded-stream results or gate thresholds. For cumulative decision
attribution, build and validate current-source instrumentation in the new local workspace,
following [the paired-replay protocol](../../docs/hill-climber.md#decision-attribution-and-later-retention).

## The round

Use the [assigned workspace](../../docs/audit-output.md#proposed-changes) (`$W`) with
`LEDGER.md` (one row per candidate, status updated in place), `tree/` (the harness worktree),
`specs/`, `traces/`, `dumps/` and `data/`. Keep workspace pointers out of checked-in files.
Start at the repository root. After setup, run from the workspace so `regret.py` and
`search.py` default to `./traces` and `./dumps`.

```
mkdir -p "${W:?}/specs" "$W/data" "$W/traces"
git worktree add --detach "$W/tree" HEAD || exit 1
cd "$W" || exit 1
export CAF_TREE="$W/tree"
A=$CAF_TREE/.claude/skills/audit-regret
G=$CAF_TREE/.claude/skills/climber-gate
python3 "$G/harness.py" apply "$CAF_TREE" && python3 "$G/harness.py" verify "$CAF_TREE"
python3 $G/<generator> ... --out traces/<row>.lirs                                   # 0: a gate row
python3 $A/regret.py traces/<row>.lirs --size 8192 --seeds 1
python3 $A/search.py eval specs --csv data/screen.csv --seeds 1                      # 2: screen
python3 $A/search.py shrink specs/<c>.json --csv data/shrink.csv --out specs/<c>_min.json  # 4
python3 $A/search.py bisect specs/<c>_min.json --knob <path> --lo <a> --hi <b> --bar 2 \
    --csv data/bisect.csv
python3 $A/regret.py specs/<c>_min.json --seeds 1,2,3,4,5,6,7,8 \
    --variants hybrid,reactive,noaudit --csv data/classify.csv --json data/<c>_min.json   # 5
python3 $A/search.py mutate specs/<c>_min.json --set <knob>=<lo>,<hi> --set max=8192,16384 \
    --out specs/nbhd && python3 $A/search.py eval specs/nbhd --csv data/nbhd.csv --seeds 1  # 6
```

**0. Baseline.** Record the tree (`git rev-parse HEAD`), build the harness worktree, and reproduce
one recorded gate row to prove the instruments read the same numbers: regenerate it from the
gate's generation block and pick a low-spread row (`straywall2_8192_d050`; `demoflood_8192` is
bimodal since the 2026-08-18 re-base and no longer qualifies), not a lottery cell, since the
recorded means are unseeded and a `--seeds 1` draw must land inside the row's spread.
The orchestrator reads `hill-climber.md` §3 and §5, including the latest entries, and
keeps the family list and gate table for step 3.

**1. Propose.** Dispatch two proposal lanes in separate fresh contexts. Run them in parallel
when capacity permits. Give each the requested scope, six to eight specs as the target,
the class quota if specified, and its own workspace and checkpoint. Neither lane runs
experiments or sees the other lane's proposals.

The orchestrator prepares both briefs from the original checkout. Supply uninstrumented
`WindowClimber.java` and the relevant portions of `BoundedLocalCache.java` and
`FrequencySketch.java` for admission, sketch ranking and region transfers. Extract the
workload grammar and the number, class and definition columns at the repository root:

```sh
sed -n '/^BLOCK = /,/^    return g$/p' .claude/skills/audit-regret/workload.py
sed -n '/^| # | Class | What it is |/,/^$/p' .claude/skills/audit-regret/SKILL.md | cut -d '|' -f 2-4
```

- **Independent lane.** Pass the source and extracts inline in a fresh agent's brief.
  Check for recorded examples before sending it. The generator's docstring and the
  design chapters contain worked examples. Omit the full skill, design docs, gate table,
  stored specs, baseline and previous results. Instruct the reviewer to work from the brief
  alone and disclose any prior examples or results supplied automatically.
- **Informed lane.** Also provide the full class table, the research in `hill-climber.md`
  §2–4 and the [open directions](#open-directions-for-the-informed-lane) below. Point to §5
  and the gate table by heading. Consult the relevant entries, identify the nearest recorded
  family and explain what differs. Avoid repeating a rejected approach without a new mechanism.

Give both lanes this task:

> Propose workload JSON for the cache simulator. Use at least 40 nominal samples of
> `4 × max` requests. Target the requested class or choose a class for each spec.
> Predict the mechanism or missing signal, the observable consequence, the comparison
> that would expose it and the expected hit-rate loss in percentage points. Explain why
> a different window would help, or why no window can fix a structural loss. Trace the responsible
> decision in the supplied source where possible. Consider admission, sketch ranking,
> the SLRU split, tier selection and transfer limits as well as the climber.
> Write the spec and its prediction together before returning them.

Keep the original predictions in the lane checkpoints. Give the specs distinct filenames
across lanes when collecting them in `$W/specs/`, since the screen uses the filename stem
as its label. Screen only specs with saved predictions. A loss caused by a different
mechanism is a new hypothesis and requires its own evidence.

Give each proposal lane an explicit time limit of about twenty minutes. In Claude Code,
dispatch both on Opus (`model: opus`). Step 7's evaluators use the model running the audit
session. In Codex, follow the repository's model and effort override for both roles.

On 2026-08-17 Ben prioritized finding issues over assigning one lane per model.
In round 1 an Opus evaluator confirmed "the plant at 70% holds" without opening
the trajectory, which showed one audit park inside a 64-sample horizon. It also missed a
post-tick misreading of the audit clock. In round 2 (2026-08-16), Fable evaluators corrected
both writeups materially. On the open-ended proposal task, Fable spent four consecutive
96,000-token thinking turns and hit the output-token cap after two hours without writing a
spec. Opus delivered eight specs in fourteen minutes on the same prompt. An earlier Fable
attempt on 2026-07-30 tripped a safety classifier on the construction framing. These
observations are of the releases the `opus` and `fable` aliases named in July and August 2026.
A later release may behave differently on either task.

If a Fable lane is requested for proposal diversity, run it as a third, non-blocking lane.
Ask for three or four specs, each written to disk as soon as it is designed so the harness
can deliver a time reminder between writes. Screen whatever it has written when step 2
starts. Never wait for it.
Keep every prompt concrete about the domain it is in (simulator request traces, a cache policy's
hit rate, a window-sizing loop) rather than generic red-team language.

**2. Screen.** `search.py eval <specs> --csv screen.csv --seeds 1` on the harness tree at the
spec's own maximum (8192 unless the attack is about scale), so every row carries a hint. Apply the
validity gates before reading a gap: `n ≥ 40`, no `peak-at-edge` unless the attack is structural,
and a `headroom ≥ 1` prize or a deliberate hold cell. Keep every cell with `gap ≥ 2` (or
`missx ≥ 20%` on a low-rate cell) as a candidate.

**3. Deduplicate.** After screening, compare candidates across both lanes and preserve both
predictions for a shared discovery. For each candidate, name the nearest recorded family
(§3, the gate table, the frontier sentinels) and the difference. Use `pair` to check a claimed
match. Record a repeated mechanism at a known dose on the family's row and exclude it from
new findings. Keep new doses
and changed mechanisms for investigation. If only repeats remain, check the requested class
for untested mechanisms within the round's limits. Report what was tried even if none survive.

**4. Shrink and parameterize.** `search.py shrink` to the minimal witness (class-preserving), then
`bisect` the one continuous knob that carries the effect for its transition and shape, then
express the witness as a family with one to three knobs (dose, distance or period relative to
max, phase length in samples). Record the transition; a threshold and a gradient are different
mechanisms.

**5. Classify.** `regret.py` at eight seeds with `--variants hybrid,reactive,noaudit`, the
trajectory read per seed (a bimodal cell has a class per basin; the reactive arm has no
trajectory). Use the procedure above to identify the layer. Compare the measured loss with
any recorded prediction and check the mechanism against the relevant source and controls.
Use the debug trace when it exposes the decision. For structural loss, establish why changing
the window cannot close the gap before attributing it to a policy mechanism.
If the adjudicated class is not the hint the shrink preserved, the witness may hold a
different mechanism than its parent: shrink again from the parent at more seeds. Add `--start`
plants when the question is path dependence, `marginal.py` when it is the rest point,
`exposure.py`/`blindlock.py` when it is the clock. Where the arms tie the shipped machine, say so,
and name what they share.

**6. Neighborhood.** `mutate` the family's knobs one step each way and to a second maximum
(16384 or 32768; 4096/4097 when the tier is implicated), `eval`, and record the surface. The
neighborhood is what a fix will be judged on.

**7. Challenge.** Spawn one evaluator per finding using the session model as specified in
step 1. Give it the finding's writeup, CSV rows, anchor sidecars and dumps. Withhold source
and ask it to refute the finding. Is it warmup, a basin, an alignment artifact, a peak
beyond 80% or between two swept windows, a recorded family re-dosed, or an anchor error?
Every objection is answered by a run or the finding is downgraded.

**8. Fix, only when asked.** Leave repairs for a separate request after triage. Ben decides
which class to work, one at a time. A candidate change is the smallest one that closes the **class**: it must
close the whole neighborhood (step 6), not the witness, or it has fit the benchmark; it must hold
`gate.py` on the full battery, `real.py`, `floors.py`, and the reactive anchor column where the
change touches shared state; and it needs a fresh holdout per `hill-climber.md` §6 (check the
unspent inventory first). Two things at once is two rounds.

**9. Propose promotions for triage.** Save a patch under `$W/patches/` for each confirmed family.
Include its spec, the `workload.py` command in the gate's generation block and a `gate.py`
`CELLS` row with its seeded record, or propose a frontier sentinel for accepted residue.
Include the mechanism and class in the proposed `hill-climber.md` §3 or §5 entry. Keep harness
instrumentation out of the patch. Link the patch from the report and update the local ledger.

## Open directions for the informed lane

Pick leads that fit the requested scope. Consult only the linked sections needed to
distinguish a proposal from a previous attempt. Keep these leads and the reference out
of the independent brief. Fresh rounds do not read prior reports.

- [Aliasing](../../docs/regret-experiments.md#aliasing-at-a-decision). Can a shared prefix
  reach floor backoff without a warmup trend, hiding a difference that changes the right move?
- [Real traces](../../docs/regret-experiments.md#static-references-and-real-traces). Look for
  narrow peaks or long valleys between swept windows. Check the reference at the same split
  before attributing a small gain to movement.
- [Recovery](../../docs/regret-experiments.md#recovery-after-a-move). Separate the cost of
  discarding a valid park from the cost of keeping an obsolete claim after a real shift.
- [Sharing and admission](../../docs/regret-experiments.md#tenant-losses-and-admission).
  Can the aggregate hide a repeatable loss for a minority tenant? Which layer causes it?

Propose additions and retirements in the step 9 patch. Keep the question here, the controls
and unsuccessful constructions in the reference, and design conclusions in `hill-climber.md`.

## Rules of evidence

- **A new predictor needs controls for the information it adds.** Freeze its query population,
  horizon, weighting and cold-start learning before outcomes. Compare age, authentic aged
  frequency, their combination, and an equally deep estimator with no new feature; use common
  queries, complete negative outcomes and explicit censoring. Check what survives the actual
  maintenance stream, and count learner state and observation work as well as sampled keys.
  Better reuse prediction or ranking does not establish a mode trigger or a profitable window
  move; evaluate that action separately. See [methodology](../../docs/hill-climber.md#6-methodology-the-discipline-that-kept-this-honest)
  and the [gate's prefix-scoring precautions](../climber-gate/SKILL.md#harness) for application traces.
- A claim about a particular decision needs a feasible paired continuation, not just a static
  ceiling gap. Follow §6's
  [decision-replay protocol](../../docs/hill-climber.md#decision-attribution-and-later-retention)
  for attribution and retention studies. `regret.py`'s trajectory hints and the canonical
  seeded-stream harness do not themselves establish equivalent decision state or request/contest
  pairing. Implement the needed hooks against the current source in the local experiment,
  verify prefix/randomness/observer controls, and propose useful workload specs and conclusions
  in the step 9 patch. Reports, raw runs, build snapshots and experiment-specific
  runners belong in `.local`; preserving them is not integration into this workflow.
- A gap under 2.5pp needs eight seeded, paired runs; a bimodal cell is read seed by seed and never
  from a mean; seeded arms pair by seed (`regret.py`), unseeded comparisons rotate arms inside
  each run (`gate.py`), and neither compares across sweeps.
  Ladder rungs used to establish a classification threshold need the same eight admission
  seeds as classification cells. Read them seed by seed; a one-seed screen does not establish
  the boundary. Compare the deciding samples as well. The generator uses one random stream
  across members, so changing a share can also change the base traffic. Near the starvation
  bar even two hits can flip a verdict.
- A trace holds `requests / (4 × max)` decisions; classify nothing under 40 and re-check any
  finding at `repeat` ×2 before calling it steady state.
  Repetition restarts the segment-local modulation clock, so it can introduce a phase jump.
  For a single sine- or square-modulated segment, also lengthen `samples` with `repeat=1` and
  verify that the original request prefix is unchanged. Keep restarted and continuous controls
  separate; recovery after a restart does not establish recovery under uninterrupted demand.
- Sign-uniform losses across a family are a mechanism, not noise, whatever their size, and a
  result that contradicts the round's hypothesis is written up as the result rather than
  reframed into one the data supports.
- Uniform across seeds is not uniform across a family. Seeds vary admission draws, not a spec's
  schedule, so where a regime changes at a fixed sample every seed meets it at the same audit
  phase, and a loss on all eight seeds can be one timing draw. Move the change (its segment's
  `samples`) before classifying it as a mechanism: on the gate's slowswap step the shipped climber
  reads 33.3–41.8 as the swap moves ±24 samples.
- Do not rebuild §5's graveyard, and do not reopen anything in it without a new
  mechanism; when a proposal resembles one, say which and what differs.
- Holdout discipline is §6's: freeze before tuning by LRU-only characterization
  (`run.py --anchors --variants ''`), spend once, and match the holdout to the change.
- After triage, update the docs (`hill-climber.md`, the gate table, `rules/design-decisions.md`)
  with the accepted repair in the same commit.

## Reporting

```
Audit: audit-regret
Audit status: in-progress
Date: <ISO-8601>
Commit: <audited revision>
```

Update the status line in place. Use `complete` only after the steps and challenges required
by the selected argument are finished. Preserve partial results with the applicable
`incomplete` or `blocked` status.

Below the header, record the requested model and the model ID confirmed by the runtime
for the orchestrator, each proposal lane and each finding's evaluator. Update this record
as results arrive, retaining separate entries for retries or fallbacks. If the runtime
does not expose the resolved ID, mark it `unknown`. A requested alias or report directory
does not establish which model ran.

Keep the applicable sections in this order.

1. The screen table (label, size, n, LRU, start, ceiling@w, cache, gap, headroom, closed,
   missx, hint vote).
2. One section per finding with the family and its knobs, the minimal witness spec, the
   transition, the class and secondary classes, the mechanism or missing signal and its
   owner, the original prediction where applicable, the measured outcome, the arm table at
   eight seeds, the neighborhood surface, the nearest recorded family and the difference,
   the evaluator's objections and how each was answered, and the promotion status.
   Address structural findings separately to the admission/sketch/SLRU owner.
3. Candidates dropped and why (dedup, validity gate, unreproduced).
4. What was not tried and any prior examples or results visible to the independent lane.

Close the ledger row with the report's path. Leave the shared checkout unchanged.
