# Workload experiments for the informed lane

Use these observations to design a different test in
[/audit-regret](../skills/audit-regret/SKILL.md#open-directions-for-the-informed-lane).
The measurements describe the constructions that produced them. Use the
[gate](../skills/climber-gate/SKILL.md) for current bars and
[the design record](hill-climber.md) for accepted mechanisms and rejected changes.
Start from the [checked-in specs](../skills/audit-regret/specs/) and generators.
Names without a spec or generator identify observations to reconstruct.

## Aliasing at a decision

Class 8 requires two workloads with the same observations at the decision, different
optimal actions and a measured loss from the common action. Test each condition separately.

- **Hide the differing member until the decision.** In `s_twinwait_a/b`, a `pairs`
  member was absent from the first segment and drew no randomness at construction.
  All 40 trajectory lines through the decision matched byte for byte. A warmup trend
  had already caused a calibration park, so the pair incurred no regret. Keep the
  construction and try a flat prefix that leaves the machine in backoff at the floor.
- **Check what the controller saw.** Compare the dumps through the chosen decision,
  including `hr`, `wh`, `mh` and `ema`. `search.py pair` shows selected fields before
  the windows first differ by more than 2% of capacity. Identical windows alone prove
  little. In `s_alias_band` and `s_alias_scan`, window hits were 30 and 45 around a bar
  of 32. In `b_causepair_a/b`, the first stride gained 22pp and 6pp. A zero-share
  prefix in `s_pairup` and `s_pairdown` hid the difference until the shift (0.30 vs 0.55),
  when a stale claim explained the loss.
- **Measure reach on the generated trace.** In `s_twinloop_a/b`, the member sequences
  and all other streams matched, but a window the size of the loop failed to retain it.
  Both curves declined from the start. For a shared abort, first show that the common
  drawdown triggers the abort before either band is caught. At 2.2pp per stride the
  5pp abort never fired and the walk reached the differing band, exposing the difference.

## Static references and real traces

- **Check the split.** On flat Zipf-plus-scan traffic the parked product beat the
  same-window reference by about 4pp on `b_scarburn` (static range 0.5pp) and by 1.6pp
  at the 2% floor on the veil trace. Three cells beat every reference window by 1.2–3.8pp.
  Other gaps were −2.3, −5.6 and −0.7pp on `f_dipref`, `f_probetax` and `s_thrashundo`.
  Match window and probation with [the frozen comparison](../skills/climber-gate/frozen_matched.py)
  before investigating admission noise, sketch parameters and aging. In the private
  copy set both `CELLS` and `WINDOWS` for the comparison. A small gain here is ambiguous.
- **Check the grid.** Adding 15% and 25% windows on `demoflood` changed position
  regret from 6.44 to 5.91pp and the residual from −0.51 to +0.02pp. For a real
  counterpart to `needle`, try `P3@152508` and `fiu_webmail@195466`, with unimodal
  `OLTP@8192` as the control. Give [marginal.py](../skills/climber-gate/marginal.py)
  a `WINDOWS` list of fractions spaced by 0.01. Inspect the individual rates from
  `sweep` for interior peaks. Separate points beyond the reachable range, including
  the recorded 90% optimum on `fiu_webmail`. These cells are known controls.
- **Check the decision before interpreting a threshold.** On the veil below a share
  of 0.0003 and the lure near 0.016, regenerated traffic could change the outcome
  within two hits of the starvation bar. On `needle` a two-seed sweep hid a 3-in-12
  split at 0.10. Conversely, twelve admission seeds on the narrow face took one
  decision path. Compare the deciding samples before counting independent outcomes.
- **Check the valley.** A 77-cell screen at 1/2/5/10/20% plus the ceiling found no
  density-tier cell flat to 20% with a large gain at 50–70%. The nearest was
  `arc_DS1@256k` (0.1pp dip, 0.5pp gain). Sweep 30–70% before ruling out a real
  `shallowmoat` or `absolve`. In the synthetic `s_valefloor` the rates at 1/3/5%
  were 17.99/17.76/23.61 and `hybrid` tied `noaudit`. Reproducing FIU requires
  sustained residence in the near basin. `s_nearsettle` crossed after 30 samples.
  Compare the depth with the base-rate term in the audit bar as on `lowbar`.
- **Check timing against terrain.** `moatweather` needs both a long walk and a rate
  step during it. Look for both in real traces before proposing a repair. Vary phase
  beyond the two alignments at period 24 and vary reuse distance on `shallowmoat` or
  `lowbar`. In `b_moatnoise` calibration gained 1.7pp while later audits cost hits.
  In `s_farecho` a 20pp phase change crashed a walk against its frozen base at the
  right position for the returning phase.
- **Confirm individual episodes.** The teacher's single draw at seed 1 suggested
  retries from a low base on `P8` and `P1@65536`, probes on scan samples on `DS1@1M`,
  and a step in the right direction at the wrong pace on `cp_w058@16384`. Check
  each with an ablation. Count `cp_w097/098/100@16384` as one workload. Longer
  runs on `cp_w097` revealed cycling near 47% (§5), despite an apparent rest point.

## Recovery after a move

- **Separate recovery from a workload shift.** On `needle_wide` the two trajectories
  agreed through sample 115 before `pricedshift` preserved the park. The gain ranged
  from 2.8 to 5.9pp. On `pinnacle` it was 0.63pp at 129 samples and 1.80pp at twice
  the length with the capture tail zeroed. Compare `ghostclaim`, `regimeramp` and the
  other moat distances with the [known costs](hill-climber.md#releasing-a-park-that-the-workload-has-starved)
  on `cp_w081` and `moat_h7800`.
- **Measure damage at the restored position.** Compare rates within the same surviving
  park as on `needle_wide` (§3). `s_emberloss` showed a 1.06pp deficit inside 3.54pp
  scatter. `s_scorch` (1.95pp),
  `s_recoil`, `b_undodebt` and `s_emberfade` also failed to separate loss from noise.
- **Check calibration against a warmed cache.** On `b_causepair_b` a hot Zipf population
  entered main at sample 6. A level change confirmed a 33% window, then the next audit
  crashed. The reactive arm earned 48.7%, `hybrid` 42.9 ± 1.9% and `noaudit` 47.0%.
  On `s_fatbase` the cold reference left a park 21pp below the peak for 32 samples
  (whole trace 29.6%, static 44.3% at 45%, LRU 37.2%). `s_floorstraddle` exposed a
  13.8pp gap against about 1.3pp on `regimeramp`. These are candidate stress cases.
- **Separate arrival from steady state.** On `crestpast` the best moving sample often
  lagged the static crest by one or two strides. `settleflip` inverted the ranking at
  cold start and `pinnacle` overshot by one stride. A moving walk cannot tell a
  three-sample spike from a narrow peak that persists at rest. After `AUDITCONFIRM+home`,
  compare smoothed rates at confirmation and the next arm before attributing the next
  direction to the follow guard. The best sample alone cannot establish that.
- **Check how the park was reached.** In `b_creepclaim`, a 0.24pp difference between
  adjacent walk samples selected two basins (5 vs 3 seeds, 15pp apart). An insertion
  ramp eroded the nearer edge under the shield. Try to reach it without a veto.
  `b_slowfade` and `s_creepveto` failed to trigger the rail as intended. Check for
  an interior peak and inspect confirm and exit tests first.
- **Vary phase and duration.** `absolve` at period 20 (`absolve_p20`) escaped on two
  of eight seeds. Three period-32 neighbors at 64 samples showed a crash when the
  lure switched off.
  For `parkveil`, extend the 60-sample period sweep to 240 samples before generalizing
  from the long period-13 cell. On `hazefloor`, distinguish the forced downward
  corner audit from the subsequent discard. The blanket undo-landing exemption already
  lost on the moat controls in §5. The return cover on planted `mainsat` is a separate case.
- **Measure latency even after a correct decision.** In the 80-sample `ghostclaim`
  neighborhood with a 16-sample first phase, the 10.6pp gap was transient. Recovery took
  about 27 samples including a 16-sample wait and nine strides. On `latebloom`, compare the
  band's catch window with density's roughly 19% rest where the park releases, and with
  floor residency where it holds. The [schedule resets](hill-climber.md#a-detected-regime-change-must-not-restart-the-audit-schedule)
  have already been priced.

## Tenant losses and admission

On the `dilute-valley` mixture near a 95% hot-share setting, the band tenant earned
45.65% with `hybrid` and 49.99% with `noaudit` across eight seeds. A second trace
gave a 2.29pp difference with aggregate standard deviation 0.25pp. Use the
[per-tenant controls](hill-climber.md#6-methodology-the-discipline-that-kept-this-honest)
before proposing a sentinel. Vary distance at 95%, then hot share beyond 93% and 95%
at maximum 16384 and distance 0.5 × maximum. Measure the actual shares. Test more than
two tenants separately. In the original dedicated comparison, allocations above half
the minority's share left fewer than 40 samples. A byte-weighted test needs weighted input.

For a masked signal, establish the value of the band and an interior peak before
interpreting the absence of probes. In `s_mainmask` the band had no value at any
window. In `b_mainwhisper` main was sighted and probes stayed at zero, but the peak
was at the 80% edge. The [`mainsat` construction](../skills/audit-regret/specs/mainsat.json)
met both conditions by keeping the core out of the window even at 80% and inside
main at the peak. The 52% scan limited residency in the window.

Uniform and mildly Zipfian minorities at 2–3% both gained admission against a heavily
Zipfian majority. Check for refusals before attributing a loss to admission. On two other
traces a long-distance two-reference band put LRU more than 20pp above the whole static
curve. On `s_probcapgeo` at 8,050–9,850 requests between references, Belady earned 53.3%,
LRU 52.3% and the best reachable window 20.4%. Increasing probation from 328 to 1,638
entries moved the rate from 19.9% to 20.1%. Filtered full-size LRU earned 20.35%.
Only an 89–92% window caught the band. See [the main-space study](hill-climber.md#neither-main-space-knob-is-worth-adapting).
