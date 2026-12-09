# Audit Output Location

Write reports and transient analysis under `.local/`, grouped by producing model:

```
.local/audits/<model>/<name>.md
```

- **`<model>`** — the short id of the model that produced the report, lowercased, no vendor
  prefix and no context-window suffix: `opus-5`, `fable-5`, `sonnet-5`, `haiku-4.5`,
  `gpt-5.6-sol`. When a run spans models (an auditor on one, an evaluator on another), use the
  model that **orchestrated** it. An assigned `AUDIT_REPORT_PATH` overrides this derivation
  entirely; see Rules for agents.
- **`shared`** occupies the `<model>` slot for artifacts that are not one model's output: the
  consolidated backlog, a bug spec worked across sessions, anything aggregating several runs.
- **`<name>`** — the invoking skill's name (`audit-adversarial.md`). A multi-agent run suffixes
  per agent (`audit-jcache-conformance-groupABC.md`, `audit-sibling-divergence-groupA.md`) and
  a verification pass adds `-verification`; the canonical unsuffixed name is the synthesis.
  **Never overwrite a report you were dispatched to verify, consolidate, or read.**

There is no date or cycle level. A rerun does not replace an existing report: archive the earlier
round's report first, since the batch runner holds a pair that already has one (see *Batch
runner*).

Examples:

```
.local/audits/opus-5/audit-jmm.md
.local/audits/gpt-5.6-sol/audit-jmm.md                  # same audit, other provider
.local/audits/fable-5/audit-adversarial.md
.local/audits/fable-5/audit-adversarial-evidence/r1-challenges.md
.local/audits/shared/audit-consolidated.md              # cross-model queue index
.local/audits/shared/queue/<section>/<item-id>.md       # one work item
```

Keep `.local/` between sessions for handoffs and cross-model comparison. It is gitignored and
machine-local; checked-in guidance must remain useful if that tree is absent.

## Run status and checkpoints

Every report's metadata header carries one plain `Audit status:` line, within the first 40 lines
and before the first `## ` section or code fence. It starts as `in-progress`; update it in place:

- `in-progress`: work has started; required investigation or review remains.
- `complete`: the requested scope, verification and required reviews are finished; any remaining
  intent questions and evidence limits are explicitly reported.
- `incomplete`: execution ended with required work unfinished.
- `blocked`: an explicit restriction prevents continuation; record its exact message and scope.

A report's length or existence does not establish completion. Unmarked historical reports are
unclassified until reviewed, and must not be overwritten or automatically rerun. An aggregate
cannot be complete while a required workstream is missing, incomplete or blocked. Keep verified
findings from partial runs, with their verification limits, when consolidating.

The orchestrator assigns each independent workstream a current-run checkpoint path under the run
workspace before dispatch. Record scope, source identity, completed evidence, open questions and
owned running tool/session identifiers there. Each leaf writes its initial status before substantive
work and updates it after results and before long operations. Its final chat reply is a relay of
the persisted evidence. The orchestrator checkpoints the coverage table and report before waiting
for children; finished sibling evidence survives an interrupted workstream.

## Interruption and recovery

Distinguish an ordinary tool failure or interruption from an explicit platform restriction. An
`aborted before dispatch` message without a reason does not identify which occurred. Record only
what the diagnostic establishes, including timestamp, model/provider, session and affected action
when known. A parent interruption may leave children or tool processes running; inspect their
status and stop the affected owned work when possible. Preserve logs, source files and results.

On an explicit screening or policy block, stop the identified operation and dependent work. If the
scope is unspecified or the parent audit turn was terminated, stop further execution for that run
and retain a blocked checkpoint. Do not retry, rephrase, split, switch models or delegate the same
operation to get around the restriction. Independent permitted work outside an identified block
may continue only when its scope is clear. Subagents isolate evidence and failures; they do not
exempt work from screening or guarantee that the parent can continue.

For an ordinary interruption, an explicitly assigned continuation may read this run's checkpoints
and resume its unfinished work after verifying source/artifact identity. This is a continuation,
not a fresh independent audit. Reports and workspaces from unrelated or earlier runs remain outside
the auditor's evidence boundary. A policy block requires the provider's supported resolution path;
checkpoint recovery does not authorize replaying the blocked operation.

Instructions cannot execute after their process has terminated. A surviving external runner records
the terminal status and partial-artifact paths without invoking another model to reconstruct the
blocked response. If the runner also stops, its in-progress record holds the run until it is
reconciled and released. Missing verification remains missing; report the useful partial results
and unrun stages instead of weakening the completion standard.

## Batch runner

`.github/scripts/run-audits.sh` runs one audit per (lane, skill) pair and appends each outcome to
`.local/audits/logs/manifest.tsv`, where a pair's last row is its current record. It never creates
the report: the auditor writes it, and an `in-progress` row records the launch. A run is recorded
`complete` only when its report says so and the engine reported success. When a run ends any other
way and a report exists, the runner rewrites the report's status line to `incomplete`, or `blocked`
after a screening stop, and appends a `Runner observation:` line with the reason and the attempt's
log; the body stays as written. A run that wrote no report keeps only its manifest row. An
interrupt or TERM records the current run as `incomplete` and stops the battery.

The runner dispatches a pair only when it has no report, no `<skill>-*` workstream files and no
record, and it banks one whose report says `complete` unless the manifest records another outcome.
Everything else is held: an unfinished or unclassified report, and an `in-progress`, `failed`,
`incomplete`, `quota-exhausted` or `blocked` record. Reconcile what the run left, then run
`--release lane/skill[,lane/skill...]`. It appends a `released` row, after which the report and
workstream files alone decide. Release a pair:

- that failed or was interrupted without writing anything, to retry it;
- whose report you reconciled and marked `complete` while an older record still holds it;
- whose report you archived to start a new round, once its workstream files went with it.

A blocked report anywhere in the tree, or a pair whose last record is `blocked`, holds the automatic
consolidation at the end of a battery. The hold clears once each blocked source is reconciled into
the queue, its report is archived out of `.local/audits/<model>/` and its pair is released.
`--consolidate` runs regardless, except after a blocked consolidation, which holds until
`--release shared/audit-consolidated` follows its reconciliation.

## Consolidated queue

Cross-audit consolidation, including `run-audits.sh --consolidate`, uses this layout:

- `.local/audits/shared/audit-consolidated.md`: brief workflow instructions, counts by status, and
  section tables with linked ID, status, and short subject. Claims and evidence go in item files.
- `.local/audits/shared/queue/<section>/<item-id>.md`: one item per file. Sections, in order, are
  `core`, `async`, `jcache`, `guava`, `simulator`, `examples`, `build-ci`, `docs`. ID prefixes match
  the section except `simulator` uses `sim`, `examples` uses `ex`, and `build-ci` uses `ci`.
- `.local/audits/shared/queue/history.md`: consolidation provenance, report inventory, coverage
  limits, and prior cross-item decisions. Consult relevant portions, not the entire history.

Each item starts with `# <item-id>: <short subject>`, `Status: <status>`, and `Severity: <severity>`.
Include a `Prior rulings and context` section linking to named anchors in `history.md`, then the
current decision and next step, original claim, source-report links and finding IDs, and earlier
evidence/counterarguments. Distinguish reported measurements from current checks.
Use `open` for pending work (including disputed claims), `unverified` for unresolved reachability,
contract, or impact, `resolved` for an evidenced repair, and `closed` for an agreed no-fix outcome.

Extend the queue in place. Reuse IDs for matching claims; assign new numeric IDs above the section's
maximum, never recycling or renumbering them. Separate distinct subclaims without dropping their
parent ID. Preserve resolved/closed decisions when claims recur, and retain contrary evidence.
Never prune items to meet a survival ratio.

Map history entries by mechanism and scope, including family members not named by ID. Label
near-matches and historical counterarguments without treating them as current dispositions.
Give each history entry a stable named anchor. When adding or revising one, update the affected
items' links. If a mechanism review finds no related entry, record that explicitly with the review
date; a missing section means unreviewed. Neither case exempts an item from canonical module rules.

After each pass, refresh index links and counts from item files, using an existing helper if
available. Verify report coverage, retained items/counterarguments, and relative links. Work from
the selected item and relevant rulings; use a fresh context for unrelated items and leave a concise
handoff. Per-skill synthesis reports remain in the producing model's directory.

## Rules for agents

- The orchestrator computes the output path once and passes it to every agent as
  **`AUDIT_REPORT_PATH`**. Use that path, not the agent's self-reported model name; group and
  verification siblings go beside it. `.github/scripts/run-audits.sh` exports it and never creates
  the file, since `.claude/hooks/audit-report-guard.sh` takes any non-empty file there as the
  written report; `.claude/agents/auditor.md` Phase 4 writes it.
- A fresh auditor must not **read** anything under `.local/audits/` that it did not write (prior
  conclusions bias a fresh run), and it must **write** its own report there. An explicitly assigned
  same-run continuation has only the checkpoint access described in
  [Interruption and recovery](#interruption-and-recovery). The memory prohibition is unchanged.
  See `.claude/agents/auditor.md` Evidence Boundaries.
- Long-running tooling (`audit-temporal-walk`) takes its model from the `AUDIT_MODEL`
  environment variable, since a shell-launched walk cannot know it; the invoking agent exports
  its own model id. `audit_paths.reports_dir` falls back to an existing tree for the module when
  that variable is missing, so a resumed walk still finds its `state.json`.
