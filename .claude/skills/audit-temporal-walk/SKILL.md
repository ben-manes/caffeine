---
name: audit-temporal-walk
description: Heavyweight history-mining bug audit. Walks the caffeine module's git history chronologically (oldest to HEAD), maintains a forward-tracked issue database, and surfaces concerns introduced by past commits that were never resolved. Catches bugs that snapshot mining cannot — half-fixes invisible from current state, latent+trigger pairs across multi-commit interactions, and partial refactors. Slow (model/effort-dependent; ~24h on Opus + max effort) and rare-run (every several months or before a major release).
disable-model-invocation: true
---

# Audit: Temporal Walk

This is a long-running CLI tool. It walks every commit affecting the caffeine
module from project inception to HEAD, asking Claude per commit to
flag/resolve/modify a forward-tracked issue database. Issues that survive to
HEAD are verified against current code and emitted as detail.dev-format
findings.

The default walk is one of several **variants** (see "Variant walks" below).
The variants are not run automatically by the default walk — so they are easy
to forget. The orchestrator (`run.py`) exists to make that impossible.

## When invoked interactively

When the user runs `/audit-temporal-walk`, do NOT silently start the default
walk. Instead, present the full battery so nothing is forgotten, then launch
the orchestrator:

1. Run `python3 .claude/skills/audit-temporal-walk/run.py --list` and show the
   variants with `AskUserQuestion` (multi-select; default to **all**). This
   menu is the reminder — the user consciously picks the battery each time.
2. Create one tracked task per selected variant so progress is visible.
3. Launch `run.py --variants <chosen>` (or `--all`) under `nohup` or `tmux` with
   explicit `--model` and `--effort`. For a quality-critical run, suggest the strongest
   available model and `max` effort if supported.
4. Point the user at the live logs and the combined `findings-ALL.md`.

## When to run

- Before a major release, as a final-pass audit
- After a long sequence of refactors, to catch half-fixes
- Once per several months as a baseline audit
- **Not** for routine pre-commit review (use `/review-change` for that)

## How to run

Each stage launches its own Claude CLI processes. The walker uses `--restricted`, which
ignores user, project and local settings files. The two stages can select different
defaults. To start or resume a battery, `run.py` requires both `--model` and `--effort`.
Listing variants and rebuilding reports need neither. When calling the drivers
directly, supply the same pair to each. Use a full model ID to avoid alias drift.

Set `WALK_MODEL` and `WALK_EFFORT` to the requested values in your shell. Export the
orchestrator's short ID as `AUDIT_MODEL` for output routing. Reuse all three values
on resume. These examples use the default caffeine scope. Run the setup once per
shell from the repository root, then choose a launch command.

```bash
WALK=.claude/skills/audit-temporal-walk
walk_flags=(--model "${WALK_MODEL:?}" --effort "${WALK_EFFORT:?}")
export AUDIT_MODEL="${AUDIT_MODEL:?}"
out=".local/audits/$AUDIT_MODEL/audit-temporal-walk-caffeine"
mkdir -p "$out"
```

For a single walk, choose one alternative. Use `--max-commits` for a chunk and
`--no-tools` for diff-only analysis.

```bash
python3 "$WALK/walker.py" "${walk_flags[@]}"
nohup python3 "$WALK/walker.py" "${walk_flags[@]}" > "$out/walk.log" 2>&1 &
python3 "$WALK/walker.py" "${walk_flags[@]}" --max-commits 200
python3 "$WALK/walker.py" "${walk_flags[@]}" --no-tools
```

Inspect the checkpoint with `--summary`. After the walk finishes, verify all
survivors (the default `--min-confidence=low`).

```bash
python3 "$WALK/walker.py" --summary
python3 "$WALK/verify.py" "${walk_flags[@]}"
cat "$out/findings.md"
```

Wall clock depends on model and effort and is dominated by model latency:
roughly 8-14 hours on a mid-tier config, and ~24 hours on Opus + max effort,
measured when the caffeine module had about 760 commits in scope. Tool-enabled
mode (default) adds modest overhead from per-commit Read/Grep round-trips.
Resumable from checkpoint after quota exhaustion or interruption.

## Variant walks

The default run is a broad bug hunt over `caffeine/src/main`. The same engine
drives several focused variants — each is a *separate* full (or filtered) walk
with its own multi-hour cost, not an addition to the main run. `--run-name`
gives each one a disjoint `state-<name>.json` / `log-<name>/` / `worktree-<name>/`
so they don't clobber the main walk and can run concurrently. Verify a variant
with the matching `--run-name` (and `WALKER_SCOPE` for the test walk).

### Orchestrated battery (recommended — the don't-forget path)

`run.py` runs a selected set of variants **sequentially** (walk + verify each),
then writes `findings-ALL.md`. The battery continues after ordinary failures,
marks the report provisional and exits nonzero. It includes partial results from
verification exit 3 and omits stale files for failed or skipped variants.
`--report-only` combines saved files without checking freshness.
Each variant has its own checkpoint. Use the same selection to resume after
an ordinary interruption.

An explicit CLI refusal stops the battery with exit 4. The affected variant
keeps the raw response and a `state-<name>.blocked` marker. Both stages stop
before dispatch while that marker exists. Follow the
[interruption rules](../../docs/audit-output.md#interruption-and-recovery)
and archive the marker only after the provider resolves the restriction.

```bash
# Use the setup under How to run. Choose --all or a subset.
python3 "$WALK/run.py" --list
nohup python3 "$WALK/run.py" --all "${walk_flags[@]}" > "$out/battery.log" 2>&1 &
python3 "$WALK/run.py" --variants fix-audit,lens-sibling "${walk_flags[@]}"
python3 "$WALK/run.py" --all --report-only
```

Sequential is deliberate: the variants are independent and `--run-name` makes
them parallel-safe, but running one at a time matches the one-active-script
discipline and avoids hammering quota — there is no quality gain from
parallelism (sharpness is per-prompt, not per-schedule).

### Individual variants (focused one-offs)

Use the [same setup](#how-to-run) to launch or resume a single variant directly.

```bash
SCOPE_TEST=caffeine/src/test/java/com/github/benmanes/caffeine/cache/

# (#2) Diff-shape lenses — main scope, one concentrated question each.
#      Run individually; sharpness is the point. Three separate walks.
python3 "$WALK/walker.py" "${walk_flags[@]}" --prompt "$WALK/lens-deletion.txt" --run-name lens-deletion
python3 "$WALK/walker.py" "${walk_flags[@]}" --prompt "$WALK/lens-sibling.txt"  --run-name lens-sibling
python3 "$WALK/walker.py" "${walk_flags[@]}" --prompt "$WALK/lens-intent.txt"   --run-name lens-intent
python3 "$WALK/verify.py" "${walk_flags[@]}" --run-name lens-deletion        # etc. per lens

# (#4) Fix-commit walk — only commits whose message looks like a fix
#      (~39% of history). Pass the SAME --grep on every resume.
python3 "$WALK/walker.py" "${walk_flags[@]}" --prompt "$WALK/fix-audit.txt" --run-name fix-audit \
  --grep 'fix|bug|regression|NPE|race|leak|incorrect|wrong|revert'
python3 "$WALK/verify.py" "${walk_flags[@]}" --run-name fix-audit

# (#1) Test-history walk — coverage-regression hunt over the TEST tree.
#      The test scope routes to a disjoint  ...-caffeine-test/  reports dir.
#      Pass WALKER_SCOPE to verify.py too.
WALKER_SCOPE=$SCOPE_TEST python3 "$WALK/walker.py" "${walk_flags[@]}" \
  --prompt "$WALK/test-walk.txt" --run-name coverage
WALKER_SCOPE=$SCOPE_TEST python3 "$WALK/verify.py" "${walk_flags[@]}" --run-name coverage

# (#3) Invariant ledger — carries load-bearing assumptions forward and flags a
#      distant commit that violates one. Violations materialize as issues, so
#      verify/findings work unchanged. Full re-walk (the ledger builds from
#      genesis; it can't be backfilled onto the main run).
python3 "$WALK/walker.py" "${walk_flags[@]}" --prompt "$WALK/invariant-ledger.txt" --run-name invariants
python3 "$WALK/verify.py" "${walk_flags[@]}" --run-name invariants
```

All variants require `resolved`, `modified` and `new` arrays, even when empty.
The invariant ledger also requires `establish`, `violate` and `retire` and materializes
violations as issues for verification. The prompt selects the schema, which each
driver passes to the CLI as `--json-schema` and reads back as the reply's structured
output. `--run-name` only names the outputs. Before applying any row, the walker checks
the entire response against the issue and invariant IDs supplied for that commit.
If the response fails that validation, the walker retries once with the validation
error and the rejected reply quoted as data. Only the validated replacement is
applied. Check an empty correction against the first reply for missed findings. A
second invalid response, or a reply without structured output, stops the variant at
the last successful checkpoint. Review the raw logs before resuming with the same
arguments.

## What the walker does

For each substantive commit (skipping doc/style/dep-bump only), the walker:
1. Checks out the commit into a managed detached worktree under
   `.local/audits/<model>/audit-temporal-walk-<module>/worktree/`
2. Invokes `claude -p --safe-mode --restricted --strict-mcp-config` in the
   snapshot worktree with `--tools "Read,Glob,Grep"`. With `--no-tools`,
   it skips the worktree and passes `--tools ""`.
3. Shows the commit's diff (scoped to the configured module) and the
   currently-open tracked issues whose files this commit touches

Claude returns deltas: which open issues this commit *resolves*, which it
*modifies* (e.g., a contract change makes the issue more dangerous), and any
*new* concerns the commit introduces. Each new concern requires a concrete
bug witness — the input or scenario that exposes the failure, expressed
strongly enough that a developer could write a failing unit test directly
from it.

The pattern catalog and design-priors in `per-commit.txt` are tuned to
caffeine's bug history (operator-order in halving formulas, sibling
divergence between sync/async paths, missing lifecycle guards, etc.) and
caffeine's documented intentional patterns (lossy buffers, best-effort
refresh, async-listener semantics).

## What the verifier does

After the walk, `verify.py` reads each surviving open issue, grounds it
against current HEAD code (file-grep ranks files by symbol-match-count to
find code that has moved/renamed since introduction), and asks Claude
whether the bug witness still applies.

| Verdict | Evidence |
|---|---|
| `still_exists` | The current code demonstrates the failure. |
| `implicitly_resolved` | A specific change in current code prevents the failure or restores the missing coverage. |
| `false_positive` | The applicable contract or design ruling explains the behavior. |
| `uncertain` | The trace is incomplete. Name the missing evidence and how to obtain it. |

The verifier supplies the start of
`.claude/docs/design-decisions.md`, the standing principles in `ruled-out.md`
and selected module entries matching symbols or file names in the issue.
The excerpts are partial. A design-based dismissal must name the ruling and
show [why it covers the witness](../../docs/ruled-out.md#applying-a-ruling) in current code.

`verify.py --known-fps <file>` optionally supplies reviewed false positives with
their reasons and scope. The driver never discovers a file in project memory.
Keep mixed audit ledgers for triage. When comparing inputs on a finished walk,
reuse the same `--state` and choose fresh `--verified`, `--findings` and `--log-dir`
paths so the comparison runs without overwriting the original evidence.

The report includes the commit lineage for surviving findings and a separate
**Uncertain** section with the witness and missing evidence. The battery summary
counts surviving findings, uncertain cases and errors separately. Review uncertain
cases with the additional evidence they need. Resume keeps all four verdicts,
including earlier resolutions, and retries only execution or response errors.
When errors remain, `verify.py` marks the counts provisional and exits 3.
A refusal stops verification immediately and preserves completed verdicts.

## Output

The output directory is `.local/audits/<model>/audit-temporal-walk-<module>/`.
[`AUDIT_MODEL`](../../docs/audit-output.md#rules-for-agents) selects the directory only.
When unset, the driver can resume an existing module directory if exactly one matches.
The `<module>` suffix is auto-derived from `WALKER_SCOPE`: the first path
segment (the module name) plus a `-test` discriminator when the scope is a
test tree. So `caffeine/src/main/...` writes to
`…/audit-temporal-walk-caffeine/`, `caffeine/src/test/...` to
`audit-temporal-walk-caffeine-test/`, jcache to `audit-temporal-walk-jcache/`,
etc. All outputs are gitignored via `.local/`:

- `state.json` — walker's issue database (and the invariant ledger, when used)
- `state.blocked` — on refusal, points to the raw response
- `verified.json` — per-issue verdicts
- `findings.md` — detail.dev-format report
- `worktree/` — managed detached worktree used for per-commit snapshots
  (deleting it is safe; the next walk re-creates it)
- `log/<sha>.raw.json` and, on retry, `log/<sha>.retry.raw.json` — the two attempts
  for that commit. A resume can replace these logs.
- `verify-log/<id>.raw.json` — per-issue verifier responses

A `--run-name <name>` variant writes the same set under `<name>`-suffixed
paths in the same module dir: `state-<name>.json`, `verified-<name>.json`,
`findings-<name>.md`, `log-<name>/`, `verify-log-<name>/`, `worktree-<name>/`.

## What to do with a finding

Review each `still_exists` candidate in `findings.md` against its lineage and current source.
Check the design decisions, module rules and [standing rulings](../../docs/ruled-out.md#applying-a-ruling).
Keep exact matches as coverage evidence in the review and exclude them from pending triage.
For the remaining candidates, reproduce the witness in a [private tree](../../docs/audit-output.md#proposed-changes)
at the verified revision. The walker replaces its own checkout on every step, so keep the
test and proposed fix separate from it. Save patches under `.local/` and link them from
the review for triage. A passing test alone cannot justify a new ruling. For a verified
false positive, propose a scoped addition to `ruled-out.md` if no existing entry covers it.

If nothing survives in a selected variant, check for skipped commits, missing verification
and unexamined paths in that variant before reporting zero. Preserve the original walk output
and identify any remaining coverage limits.

## Design notes

- **Forward-tracked, not snapshot-mined.** Catches half-fixes and latent+trigger pairs invisible from current state. See `README.md` for the design rationale and how this differs from `/audit-*` snapshot-style audits.
- **Resumable.** State is persisted after every commit. Quota exhaustion or interruption leaves the next-commit pointer at the last successful commit; re-running picks up from there.
- **Session context.** The walker and verifier use `--safe-mode` only for their inner
  Claude calls. This keeps project instructions and auto-memory from introducing
  later knowledge into the walk. The templates still supply explicit design priors.
  The walker uses `--restricted` to keep file tools within the snapshot and
  `--strict-mcp-config` to exclude configured MCP servers. The verifier receives
  current source and references directly and has no tools.
- **Self-grounding.** Quote code verbatim from the supplied source. An early verifier
  cited a nonexistent file. Missing or truncated source leaves the issue `uncertain`
  unless other supplied code settles the witness.
