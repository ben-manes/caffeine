---
name: audit-adaptivity
description: Audit the adaptive window hill-climber and region-resize logic for implementation defects (not algorithm quality)
context: fork
agent: auditor
disable-model-invocation: true
---

Audit the production W-TinyLFU window climber and the cache operations that apply its
adjustments. Look for arithmetic errors, invalid transitions, accounting drift and races.
Leave hit rate, convergence speed, oscillation and tuning choices to `/audit-regret` and
behavioral regressions to `/climber-gate`. A reachable state that permanently disables
adaptation is in scope.

## Derive the transitions in Phase 1

Start at `BoundedLocalCache.climb` and `setMaximumSize`. Follow the generated `climber`
field through the local-cache `AddMaximum` generator into `WindowClimber`. Trace both
tiers through `determineAdjustment`, including `DensityClimber.climb` and `route`.

Build the inventory from the audited revision. For each transition record its trigger,
branch priority, reads, writes, resulting state and published adjustment. Trace every
writer, including constructors, resets and helpers called through a shared type. Identify
which instance each call mutates. Derive bounds from the constants and their uses.
Check the lock held by each caller and look for readers outside `evictionLock` before
concluding that single-writer access suffices.

### Sampling and resizing

- Trace hit and miss recording through insertion, access and quiet completion. Follow a
  probation hit through promotion and the next access. Include zero-weight entries.
  Can window and probation hits together exceed total hits?
- Compare a fresh cache, an unchanged maximum and a resize in either direction across
  the slow-adaptation and density thresholds. Check the region split, step direction,
  sample state and pending motion. Resize during a walk, retreat and anchor return.
- Compare an uninitialized sketch, a partial sample, a full sample below half occupancy
  and a full sample that drives adaptation. Track counters, `previousHitRate`, the tier's
  state and any unapplied adjustment across the gap. Can a command be lost or applied twice?
- Exercise zero, tiny and near-limit maxima in both entry and weight units. Check counter
  sums, sample-period saturation, sketch caps, zero divisors and narrowing conversions.
  Trace reactive decay and restart through both signs of zero, including `Math.copySign`.
  Distinguish unseeded state from a non-finite value that reaches a decision.

### Probes, audits and recovery

- Trace steering and arming on either side of the starvation bar, with both regions
  starved, and with a starved large region. Check the density denominators against region
  targets, including probation after subtracting protected capacity. Distinguish a
  floor lift during a hold from a positive steering step. Check direction changes
  at a wall and a due audit during a refractory hold.
- For each direction, follow the references captured at arm through re-arming and
  adjudication. Vary sample length at fixed hit proportions, then vary live probation
  density through demotions. Include a zero baseline, neutral verdict, the exit bar
  and the commitment boundary. Check that the arming sample length is positive and
  the frozen density stays finite and non-negative. Check the units and sign of the verdict.
- Trace the first crash, consecutive crashes, a tolerated dip, reversal through the base,
  budget expiry and confirmation. Compare fresh progress with a repeat at the edge of
  the position band and a confirmation that steering would reverse. Check the next
  rung, wait and motion separately, including a deep starvation probe that also meets
  the audit's confirmation criteria. Can a walk at a wall outlive its sample budget?
- Interleave starvation probes and equilibrium audits. Check every write to both ladders,
  crash streaks, the refractory countdown and the audit clock, including non-crash
  endings. Can one layer erase the other's history or defer it? Distinguish changes
  caused by window movement from those charged to a walk ending.
- Follow calibration, the raw confirmation streak, the starting-rate comparison and
  best-position selection through parking. Trace a workload shift during a shield,
  a retreat or a veto return. Can a retest survive a move to a different anchor or
  judge a claim at a position the return never reached?

### Region accounting and undo

- Trace `increaseWindow`, `decreaseWindow` and `demoteFromMainProtected` through the
  eviction scans. After each resize or transfer the window, probation and protected
  targets must sum to the maximum. Account for each node's policy weight, region
  sizes, unused quota and any required maintenance re-arm. Check donor bounds, pinned
  entries, a head too heavy to move and the `QUEUE_TRANSFER_THRESHOLD` boundary.
- For a failed walk, sum the signed integral return commands and any `undoRemaining`
  against the original displacement. Track the movement the cache actually applies
  separately. Cross a sample boundary with unfinished transfers in both weighted and
  unweighted caches. Check rounding at the floor and base and at large weight limits.

## Adjudicate in Phase 1.5

Compare the recorded transitions with the write-owner map and walk endings in
[hill-climber.md](../../docs/hill-climber.md) §4, the relevant cases and rejected
alternatives in §3 and §5, and the
[climber review constraints](../../docs/design-decisions.md#climber-review-constraints).
Reconcile differences against the code, the stated reason and the applicable tests.
An outdated description can itself explain a mismatch.

- Check the asymmetric up/down verdicts, the frozen baseline scaled to the current sample,
  and attribution before promotion. Use `demoflood`, `nullchurn` and `lowmix` to check the
  scope of the accepted trade-offs.
- Check the documented exception for an audit confirmation rewarding the starvation
  ladder and clearing its refractory countdown. An audit undo must preserve that countdown.
  Revisit the H4-C1 pulse train, where repeated crashes used to double the audit wait.
  Check separately that intervening non-crash endings leave the other layer's crash
  streak intact, subject to the confirmation exception above.
- Apply the [eviction accounting rulings](../../docs/design-decisions.md#eviction).
  A transient negative `policyWeight` from reordered updates can overshoot region targets
  for many cycles (adjudicated 2026-07, measured 2026-08-22). Check convergence and the
  total bound. For
  [failed-probe returns](../../docs/hill-climber.md#reconciling-failed-probe-returns),
  integral commands must account for the displacement. Physical arrival is best effort.

## Verification and output

Compare the reachable states with `ClimberInvariants` and consecutive transitions with
`WindowClimberFuzzer`. Check these relationships in particular.

- Each walk uses its own layer's ladder and excludes a pending undo or veto return.
- The starvation countdown stays between zero and its rung. An audit wait can exceed
  the ladder's maximum only at the deepest audit rung. Check which ending deferred it.
- A fresh shield requires a held park, and a held park requires a planted anchor.
  A pending retest must belong to the current anchor.

Identify any state neither check observes. Follow the
[window climber test policy](../../docs/testing.md#window-climber-test-policy).

For each defect give the maximum, weights, access sequence and initial state. Trace the
arithmetic or interleaving to the violated invariant and observable effect. Include the
reproduction command and applicable test filters. Use `WindowClimberTest` for an isolated
transition and `BoundedLocalCacheTest` for cache integration. Verify user-visible effects
through the affected public API. Follow the auditor's reporting and coverage requirements.
