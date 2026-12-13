---
name: climber-minimize
description: Price each algorithmic step of the window climber by removing it, to find steps that no longer earn their keep and branches that no longer fire
argument-hint: "[quick|standard|full|<cells>]"
context: fork
allowed-tools: Read, Grep, Glob, Bash, Write
---

# Climber minimization

The other climber skills ask whether a change is good. This one asks whether a **step should
exist**. It removes one algorithmic step at a time and reports what the machine loses, so a
mechanism that has stopped paying for itself can be found rather than waited for.

Later repairs can change a step's value or stop it firing. Compare with the
[2026-08-23 baseline and follow-up measurements](../../docs/hill-climber.md#what-each-step-is-worth-the-ablation-prices)
only after checking the revision, arms, cells, starts, seeds and counting method.

**Its usual output is "priced, kept", not a deletion.** Pricing a mechanism is the point; removing
one is the rare case. Run it before a release, or after the machine has taken several repairs in
a row.

## How to run

Start at the repository root. Use a fresh private worktree for the revision being
measured (here `HEAD`). Keep traces, results and any proposed changes under `$W`.

```bash
mkdir -p .local/experiments/climber-minimize || exit 1
W=$(mktemp -d "$PWD/.local/experiments/climber-minimize/run.XXXXXXXX") || exit 1
export CAF_TREE="$W/tree"
S="$W/traces"
G="$PWD/.claude/skills/climber-gate"
mkdir -p "$S" "$W/data" || exit 1
git worktree add --detach "$CAF_TREE" HEAD || exit 1
python3 "$G/harness.py" apply "$CAF_TREE" || exit 1
python3 "$G/harness.py" verify "$CAF_TREE" || exit 1
```

Generate the requested traces with [the gate's generation block](../climber-gate/SKILL.md#the-gate-3-families--the-must-always-re-run-set).
Reuse `W` from this setup. The [real corpus](../climber-gate/real.py) uses its own
paths and readers.
In the same shell, choose one command for the requested scope.

```bash
python3 .claude/skills/climber-minimize/ablate.py "$S" all quick 1 "$W/data/quick.csv"
python3 .claude/skills/climber-minimize/ablate.py "$S" all standard 1,2 "$W/data/std.csv"
python3 .claude/skills/climber-minimize/ablate.py "$S" all full 1,2 "$W/data/full.csv"
```

`quick` is a smoke test. `standard` adds selected constructed families and the whole real
corpus. `full` includes every gate and real cell. A comma-separated list of cell labels
can replace the preset, and a list of arms can replace `all`. The runner rotates the first
variant across cell-seed pairs and keeps variants adjacent within a pair. Equal seeds start
equal admission streams. Different contest schedules can consume draws on different requests.

Each CSV row holds the baseline, all requested arm rates and the baseline's firing counts
for one cell and seed. Missing traces or failed measurements leave an incomplete run with
no verdict. To resume, restore the inputs and repeat the command with the same worktree,
settings, traces and ordered arm list. Completed rows are reused. Only the selected cells
and seeds contribute to the summary. Use a fresh output path for a different revision,
plant, trace generation or arm list, and for older CSVs without firing counts.

## The arms

Each is a single disable at the step's own site. `noaudit` and the tier arms predate this skill;
most of the rest were wired 2026-08-18, `noreturncover` and `nowidecover` in 2026-08, and
`nostridecover` in 2026-11.

| arm | the step it removes |
|---|---|
| `cornerprobe` | *restores* the upper-corner probe deleted 2026-08-21 |
| `nostarve` | any blind corner arms a starvation probe |
| `noladder` | a completed experiment deepens its rung |
| `noscale` | deep rungs walk 2x/4x the flat stride |
| `nocommit` | deep rungs commit the walk past the stray zone |
| `norepeat` | a confirm that re-finds lost ground escalates instead of rewarding |
| `nowedge` | a confirm the density arm reverses escalates instead of rewarding |
| `nofollow` | a park's first audit follows the walk that confirmed it |
| `noshield` | a fresh park is shielded from crash-scale weather |
| `noveto` | the guard rail returns the window to the anchor |
| `noretest` | a veto's return re-tests the claim that sent it, on arrival |
| `noreturncover` | a veto's return's landing and settle samples wait for that retest instead of standing the anchor down |
| `nowidecover` | a retreat's cover runs without a held park (the 2026-08-21 widening) |
| `nostridecover` | a veto return's strides wait for the retest while the rate recovers toward the claim, instead of standing the return down |
| `nofreeze` | an up-probe is judged against probation frozen at the arm |
| `noaudit` | the whole equilibrium-audit layer |

When adding a step, update the harness, this table and `ablate.py`'s `ARMS`. Map a dedicated
baseline counter in `STEP_OF` when the harness can isolate the step.

## Reading the result, and the trap in it

**Never adjudicate on a battery mean.** The mean is the one summary that hides what makes a
mechanism worth keeping: a step that buys a great deal on a few workloads and costs a little on
many is insurance, and insurance always looks bad on average. `ablate.py` reports the asymmetry
instead. For each cell and seed the summary subtracts the rate with the step from the
rate without it. For `cornerprobe` this means `hybrid − cornerprobe`. The CSV keeps the
original rates. Differences below 0.005pp in magnitude count as ties. The ratio is the
step's total benefit divided by its total cost.

The verdicts:

- **LOAD-BEARING** — gains nowhere, losses somewhere. Keep, and update the recorded price.
- **PRICED** means a trade. Report the ratio and the worst row. A ratio under 1:1 warrants
  a closer look at where the step acts. Check the starting window before proposing removal.
- **NEGATIVE** — removing the step helps everywhere. That is a defect report, not a simplification.
  Hand it to `/audit-adaptivity`.
- **INERT** means no measured rate change at this precision. Equal rates alone cannot
  establish identical trajectories or justify deletion.

When one arm removes several mechanisms, price them separately before assigning the ratio
to any one step. For example, `noreturncover` removes the whole of `isReturnTest`.
Use `nowidecover` to isolate the retreat cover's widening and `nostridecover` for the
recovering strides. Include `longreturn` when evaluating the stride cover.

### Planted guard rail comparison

The default battery starts at 1%. Before judging a step that protects a position reached
later, rerun its own cells from that position. Include the planted `mainsat` comparison
whenever judging the veto, even if the default-start results suggest removing it.

Use the gate's 72-sample `mainsat_8192.lirs` (trace seed 7). Generate it even if the
selected preset omits it. With the same harness as above, run the two starts separately.

```bash
for start in 0.55 0.70
do
  CAF_EXTRA="${CAF_EXTRA:+$CAF_EXTRA }-Dcaffeine.climber.startwin=$start" \
    python3 .claude/skills/climber-minimize/ablate.py "$S" noveto mainsat 1,2,3,4,5,6,7,8 \
      "$W/data/mainsat-$start.csv" || exit 1
done
```

Compare `hybrid − noveto` in percentage points and check `fires_veto` for each admission
seed. Report each start separately from the default battery. The CSV key omits the
starting window. Keep the gate's 160-sample return-cover test on its own trace and
apply its bars only there.

### Investigating an inert step

The battery covers captured workloads and known failure modes. A step that changes
nothing on that sample may still prevent a substantial loss elsewhere. Investigate
that possibility before proposing a deletion.

1. **Count the firings, then prove the state unreachable.** Each seeded `hybrid` run emits
   `STEPFIRE` at exit. A missing counter invalidates the row. Only a full battery with
   unchanged rates and zero firings at the step's own site can read `DEAD`. A narrower
   sample reads `UNEXERCISED` in that case and marks all verdicts provisional. For example,
   `norepeat` never fires on `demoflood` and is worth 18.61pp on `absolve_p8`.
   `cornerprobe`, `noreturncover`, `nowidecover` and `noaudit` have no dedicated baseline
   counter and cannot earn a `DEAD` verdict.

   A zero count on the full set is still a fact about a **sample**, though, and a delete needs a
   fact about the **machine**. Close that gap with an argument from the gates themselves: read the
   conditions that guard the site and show they cannot hold together, or probe the machine's own
   readings for the state rather than the cells for the outcome. The worked example is external —
   the WaveCounter port's ADR-0055 rejected an input by probing 15,693 governor readings for the
   target state, finding it zero times, **and then** showing its two gates mutually exclusive by
   construction. The probe alone would have licensed the same delete on much thinner evidence.
2. **Name the shape it was for.** `hill-climber.md` §3 lists every family and what defeats it. A
   step whose family is still in the list and still passes is doing its job on a cell that the
   preset skipped; widen the cells before concluding anything.
3. **Check the graveyard.** §5 records what a step replaced. A step that is inert because a later
   rule subsumed it is a genuine prune; a step that is inert because its trap was retired is a
   prune plus a note that the trap should come back.
4. **Spend a holdout on the prune, not on the decision.** The battery is what the decision was
   made on, so it cannot also verify it. Check input identity and previous use against
   the [holdout rules](../../docs/hill-climber.md#6-methodology-the-discipline-that-kept-this-honest).

**One more asymmetry worth stating.** A wrong keep costs complexity, which is visible and
recoverable. A wrong prune costs hit rate on a workload nobody is measuring, which is neither. The
bar for removing a step should be higher than the bar for keeping one, and this skill is built to
be run often and to delete rarely.

## Reporting

A per-arm table with the four statistics and a verdict, the cells each arm moved, and — for
anything inert — the firing count and which of the four passes above was applied. Record a
mechanism's price in `hill-climber.md` §5 when it is priced and kept, so the next run can see
whether it has gone stale.
