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

## Proposed changes

All `/audit-*` runs are report-only, including standalone runs and their subagents. Another
audit may be reading the same checkout. Leave the shared source tree and index untouched,
even temporarily. This includes tests, generated files, builds, specs and checked-in guidance.
Write reports, evidence and proposed changes under `.local/`.

The batch runner assigns a fresh `AUDIT_WORKSPACE` under `.local/experiments/` for each run.
Use that directory as `$W`. Record its path and the audited revision in the report.
Resolve both paths from the original checkout before changing directories. Give each
concurrent writer a separate subdirectory and pass these rules and the absolute paths
with its assignment. For a standalone run without an assignment, set
`skill` and `lane` to the skill name and report directory name, then run:

```sh
mkdir -p .local/experiments
W=$(mktemp -d "$PWD/.local/experiments/${skill:?}-${lane:?}.XXXXXX") || exit 1
mkdir -p "$W/checkpoints" "$W/patches"
```

Read source in place. For builds, generation, tests or edits, use a private copy or a detached
worktree under the workspace at the audited revision. If the audit includes uncommitted changes,
reproduce them in the private tree and record the difference from the commit. Keep that baseline
separate from the proposal. Run one Gradle build at a time per tree.

Save each proposed change as a patch in `$W/patches/`, outside the disposable tree.
Include new files (`git add -N` in the private worktree before `git diff --binary`).
Keep diagnostic ablations and instrumentation separate from fixes. Check the patch against
the unmodified baseline with `git apply --check` and link it from the finding with the base
revision, reproduction command and results. Preserve those files when removing private trees.
If validation failed or was blocked, say what remains unverified.

Consolidation carries the patch links into the queue. Only a separate, authorized repair after
triage applies selected changes to the repository. An audit never stages or commits fixes there.

## Run status and checkpoints

Before substantive work, create the synthesis, each group report and each workstream
checkpoint with this plain header. Use the invoking skill name for all writers. The
orchestrator reads the revision once and passes it on. Other writers copy it because HEAD
can move during a run. Keep one `Audit status:` line within the first 40 lines and before
the first `## ` section or code fence. Update that line in place.

```text
Audit: <skill-name>
Audit status: in-progress
Date: <ISO-8601>
Commit: <full audited revision>
```

- `in-progress`: work has started; required investigation or review remains.
- `complete`: the requested scope, verification and required reviews are finished; any remaining
  intent questions and evidence limits are explicitly reported.
- `incomplete`: execution ended with required work unfinished.
- `blocked`: an explicit restriction prevents continuation; record its exact message and scope.

A report's length or existence does not establish completion. Unmarked historical reports are
unclassified until reviewed, and must not be overwritten or automatically rerun. An aggregate
cannot be complete while a required workstream is missing, incomplete or blocked. Keep verified
findings from partial runs, with their verification limits, when consolidating.

### Workstream records

Register each planned assignment before dispatch by creating its header and a plain
`Scope: <paths, conditions and responsibility>` line under `$W/checkpoints/`. Hand the
absolute filename to its sole writer with these instructions, even when that writer receives
no project docs. Respect each writer's evidence boundaries. Use a distinct filename for
each group, pass and follow-up. A child that owns a group report still updates its checkpoint.

| File in `checkpoints/` | Owner |
|---|---|
| `discovery-<name>.md` | Each delegated discovery group. The synthesis covers discovery done directly by the parent. |
| `review-<name>.md` | Each evaluator, independent source reviewer and required follow-up. For custom workflows, include the prescribed review of the groups' results. |
| `verification-<name>.md` | Each verification or measurement assignment, including checks performed directly by the parent. |

Use level-two headings (`## Observations`, etc.) for the following sections in each checkpoint.
Keep one entry per observation with a stable local label. Cross-reference a longer report or
log by path and line. Include enough detail to preserve the claim if the writer stops before
returning it.

- **Observations.** Contract or measurement, configuration, trigger, affected observers and
  observed outcomes. Distinguish predictions from observations.
- **Evidence.** Source references, commands, controls, results and paths to logs. Label each
  patch as a diagnostic, test, proposed fix or guidance change.
- **Counterarguments.** Alternative explanations, review objections, corrections and their
  scope. Keep earlier results visible when a correction supersedes them.
- **Verification.** Checks completed, what they establish and what remains unverified.
- **Open questions.** Outstanding work, missing reviews, owned sessions and any stop diagnostic.

Update the file after each result and before long operations. The parent updates coverage
before waiting for children. Mark a checkpoint complete only for its assigned scope. A
verification record may describe a source proof or why no runtime check applied when the
skill permits it. All required witnesses, independent reviews and follow-ups still apply.
Do not imply verification from an empty file, a plan or a test count alone.

If a writer stops before closing its checkpoint, the parent closes it. Use `blocked` with the
exact diagnostic after a screening stop and `incomplete` otherwise. The Codex event log does
not report a reviewer's screening stop, so the runner relies on this record and the synthesis.

Where the Agent tool can wait, dispatch children in the foreground so their results
return to the orchestrator. Send each batch of independent calls together, respecting
the skill's concurrency limit and available capacity. In `claude -p`, a sub-agent waits
only for foreground children. If a background child outlives its orchestrator, its result
goes to the main session ([nested sub-agents](https://code.claude.com/docs/en/sub-agents#let-subagents-spawn-their-own-subagents)).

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
`complete` only when its report says so, the engine reported success, and the assigned
checkpoints are complete. New batch runs require at least one review record and one
verification record. In every report and checkpoint, the `Audit` line must name the skill or
the file itself and the `Commit` line must start with the audited revision. Only the three
prefixes under [Workstream records](#workstream-records) are accepted in `checkpoints/`.
These checks supplement the skill's coverage and review requirements.
Existing report inventories keep their recorded statuses. When a run ends any other way
and a report exists, the runner rewrites the report's status line to `incomplete`, or
`blocked` after a screening stop, and appends a `Runner observation:` line with the reason
and the attempt's log. The body stays as written. An interrupt or TERM stops the battery.

The runner records the parent's terminal event, original report status, complete/total
workstream counts by stage, exit code and workspace in `logs/outcomes.tsv`. The first
five fields identify the run by start time, lane, skill, outcome and session. `--status`
shows this detail for matching manifest records. A successful parent can have a blocked
reviewer. A missing stage has no recorded assignments.

After a partial run the runner writes `<skill>-recovered.md` beside the synthesis when
workspace evidence exists, even if the synthesis is missing. It quotes saved checkpoints
matching the skill and revision and links the workspace, attempt log and patches. Keep
checkpoint links relative to the original file. The supplement adds no coverage and
is never a second vote for the same claim. Archive it with the report and workstream files.
The runner never asks a model to finish an interrupted response.

The Codex lane passes the absolute report path in the prompt and sets `AUDIT_REPORT_PATH`
for tool shells. With `inherit = "core"`, an export in the runner alone does not reach those
shells. If the expected report is missing, the runner lists recent same-name files as
unverified candidates. Other lanes can be writing the same skill. Check the attempt log,
session, revision, workspace, report status and terminal outcome before moving a misplaced
report and its workstream files into the lane. Preserve screening holds.
The consolidation inventory counts regular Markdown files in the model directories.
Keep the report itself in the lane. A symlink at its old path preserves existing links
without adding a second source.

For Codex batch discovery the runner disables saved memory reads and memory generation
for the invocation. The parent and all reviewers must also avoid manual memory lookups.
For Claude `audit-*` calls, the runner sets `CLAUDE_CODE_DISABLE_AUTO_MEMORY=1` to
prevent automatic loading of previous conclusions from the project memory index.
This also disables [subagent memory](https://code.claude.com/docs/en/sub-agents#enable-persistent-memory),
including the auditor's operational notes. Keep reusable procedures in the checked-in
guidance. Quota probes, consolidation and interactive sessions keep their usual settings.

A Claude run never moves to another model, even when the caller's settings would switch. If its
model is unavailable, overloaded or flags a request, that session or subagent fails, and a run
that ends this way is held. The consolidation compares lanes as independent models, so a report
finished by another model would count as evidence from the wrong one.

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
current decision and next step, original claim, source-report and patch links, finding IDs and earlier
evidence/counterarguments. Distinguish reported measurements from current checks.
Use `open` for pending work (including disputed claims), `unverified` for unresolved reachability,
contract, or impact, `resolved` for an applied and verified repair, and `closed` for an agreed
no-fix outcome. A patch that passes in a private tree still awaits application.

Extend the queue in place. Reuse IDs for matching claims; assign new numeric IDs above the section's
maximum, never recycling or renumbering them. Separate distinct subclaims without dropping their
parent ID. Preserve resolved/closed decisions when claims recur, and retain contrary evidence.
Never prune items to meet a survival ratio.

Check [exact matches to standing rulings](ruled-out.md#applying-a-ruling) before allocating
IDs. Keep the source report link and ruling with the existing item, preserving its status.
If there is no item, account for the match in the report inventory in `history.md`. It adds
no pending work. A changed trigger, consequence, configuration or call site outside the
ruling, an unsupported premise or contrary evidence still needs review. Preserve that evidence
even when the source report classified it as a match.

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

- The orchestrator checks `printenv AUDIT_REPORT_PATH` and `printenv AUDIT_WORKSPACE`
  before deriving either path. Use the supplied values when present. Otherwise use the
  paths assigned in the request or the defaults above. Only the orchestrator writes the
  synthesis. The runner leaves creation to the writer because the report guard accepts
  any non-empty file there.
- Assign each group or verification report a distinct suffix before the synthesis path's
  `.md` extension. Pass the resulting absolute path to its writer. A child uses its own
  assignment even if it inherits the parent's `AUDIT_REPORT_PATH`. Children without a report
  assignment write only their workspace checkpoints and evidence.
- A fresh auditor must not **read** anything under `.local/audits/` that it did not write (prior
  conclusions bias a fresh run), and it must **write** its own report there. An explicitly assigned
  same-run continuation has only the checkpoint access described in
  [Interruption and recovery](#interruption-and-recovery). When memory is enabled, the Claude
  Code auditor may keep operational notes in its own memory. Findings and coverage belong
  in the report.
  See [Evidence Boundaries](../agents/auditor.md#evidence-boundaries).
- For `audit-temporal-walk`, export the orchestrator's short model ID as `AUDIT_MODEL`
  to select the output directory. If unset, `audit_paths.reports_dir` reuses a module's
  directory only when it finds exactly one match. Select the model and effort for both
  stages with [`--model` and `--effort`](../skills/audit-temporal-walk/SKILL.md#how-to-run).
