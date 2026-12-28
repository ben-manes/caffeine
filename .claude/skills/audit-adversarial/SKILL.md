---
name: audit-adversarial
description: Parallel correctness reviews of Caffeine subsystems, with independent source analysis before design adjudication
argument-hint: "[subsystem or file to focus on, default: all source files]"
context: fork
disable-model-invocation: true
allowed-tools: Read, Grep, Glob, Bash, Agent
---

Reviewers trace each subsystem independently and record what the code does.
The orchestrator checks the resulting candidates against design rulings in Step 5.

## Target

$ARGUMENTS

If no argument, review all source files in `caffeine/src/main/java/`,
`guava/src/main/java/`, `jcache/src/main/java/`, `simulator/src/main/java/`,
and `examples/*/src/main/java/`. The adapters hold the same quality bar as the
core. The examples are sketches: report one failing at what it shows, not
hardening it leaves to the user (`ruled-out.md` §examples).

Before inventory, start the Step 7 report and set up the workspace under
[Run status and checkpoints](../../docs/audit-output.md#run-status-and-checkpoints).
Use `AUDIT_REPORT_PATH` and `AUDIT_WORKSPACE` when assigned.
Give each reviewer and evaluator a separate checkpoint and its update instructions
inline. Update the report after each result and before waiting for agents.

## Step 1: Inventory source files

List every Java source file in scope. For a full review, partition the files
into 6–8 subsystems, with separate groups for Guava, JCache, the simulator and
the examples. Review the examples against the contracts of the third-party
libraries they compose. For a focused review, group only the requested files.

Start the report's coverage table with one row per subsystem. Record its file
list or link to the inventory. Check that every in-scope file has an owner.

## Step 2: Launch parallel reviewers

Assign one independent reviewer to each subsystem. Run up to six reviewers
concurrently, subject to available capacity. Queue the remaining subsystems
and dispatch them as slots open. Keep the assignments separate even when
only one slot is available.

Omit design rationale, `.claude/docs/` and other reviewers' conclusions from
the briefs. Project instructions and path-specific rules may still load.

Assign [private workspaces](../../docs/audit-output.md#proposed-changes) before dispatch.
Include the [functional contract questions](../../agents/auditor.md#functional-contracts)
inline when adapting this prompt to each subsystem.

```
You are a senior Java concurrency expert reviewing our caching library for correctness.
Treat no behavior as intentional until the code justifies it. Be precise:
cite methods, trace code paths, construct failing scenarios.

Rules:
- Derive observations from the source and applicable contracts. Record the
  trigger, path and consequence in your checkpoint before design adjudication.
  Leave design lookups and dismissals based on intent to the orchestrator.
- In the coverage summary, name any design guidance visible at startup or
  during review and when it arrived, including automatically loaded rules
  and required reads. Report this even with zero findings. If unsure, say so.
- Read the shared checkout without editing it. Use your assigned workspace
  under .local/ for private builds, tests and proposed patches for triage.
- With every review, list files inspected, methods traced, interleavings
  attempted and areas checked. Pursue gaps even if you found issues.
- Every finding must include: exact location, concrete evidence, a
  falsifiable scenario, and confidence (high/medium).
- Only report issues provable with code evidence
- Construct concrete interleavings, inputs, or scenarios
- Do not critique style — focus on correctness and robustness
- Read the actual source code before making claims
- Look for what's MISSING, not just what's wrong

Areas to check:
1. Memory model violations — insufficient access modes, missing happens-before
2. State corruption interleavings — weight divergence, deque corruption, stuck drain status
3. Resource leaks under failure — OOME/SOE leaving unrecoverable state
4. Silent data loss — values dropped without notification
5. Specification violations — ConcurrentMap contract, Javadoc promises
6. Unexpected cost — O(n) operations on O(1) paths
7. Sentinel value collisions — can valid input equal an internal sentinel?
8. Validation gaps — inputs accepted at parse time but rejected later
9. API surprises — public methods returning nonsensical values
10. Notification asymmetries — some paths notify, equivalent paths don't
11. Third-party API contract misuse — error/dispose paths, duplicate keys,
    empty batches, cancellation semantics assumed rather than verified

Rate each finding: critical/high/medium/low
Format: numbered list with file:method, description, evidence
```

## Step 3: Validate completeness

Check each subsystem against its assignment. Send shallow coverage back to the
reviewer with the specific gaps to trace. Zero findings with thorough coverage
is acceptable.

## Step 3.5: Evaluator challenge (per reviewer)

Assign a separate evaluator to every reviewer, including those with zero
findings. Reviewers and evaluators share the Step 2 limit. Queue excess
evaluators until slots open. Give each evaluator only its reviewer's report,
without source code or design docs.

```
You are a skeptical evaluator reviewing another auditor's report of a Java
cache library. Your job is to find what the auditor MISSED.
Base challenges on the report. Separately note any automatic design guidance
and when it appeared. Leave design adjudication to the orchestrator.

1. For each confirmed invariant, construct a 2-thread interleaving that
   would violate it. If you cannot, explain what prevents it.
2. Given the stated coverage, which failure mechanism was most likely
   missed? Consider paths beyond the reported candidates.
3. For each finding, check whether the evidence is concrete or hand-wavy.
   Flag findings that assert a bug without a specific interleaving.
4. Which observer could see a wrong outcome even if every reported check passed?

Output: prioritized list of challenges for the reviewer to address.
```

Have the original reviewer address each challenge by re-reading source code.
Drop findings the reviewer cannot defend. Add new findings from challenges
the reviewer confirms.

## Step 4: Consolidate and deduplicate

Collect findings and context disclosures from all reviewers and evaluators.
Deduplicate findings. Agreement between independent reviewers raises confidence.
Remove source misreadings. Keep possible design matches for Step 5.

**Escalation**: If any reviewer flagged issues they could not resolve statically
(e.g., "depends on JDK internal behavior"), mark these as ESCALATED for dynamic
testing (Fray, LinCheck, JCStress) rather than guessing.

## Step 5: Adjudicate against design docs

NOW read `.claude/docs/design-decisions.md`, `.claude/rules/design-decisions.md`,
the relevant module rules, and `.claude/docs/ruled-out.md`'s standing principles
and module section. For JCache, consult the relevant topic in
`.claude/docs/jsr107-conformance.md` and verify surviving conformance claims
against its JSR-107 1.1.1 specification and API sources. State any normative
source that was not consulted. For each finding, check whether it is an
intentional trade-off and reclassify it:
- **confirmed** — supported evidence violates an applicable contract or invariant;
  absence of a design explanation alone is insufficient
- **intentional** — an exact match to a supported design decision
- **ambiguous** — needs more evidence or maintainer input

Follow [Applying a ruling](../../docs/ruled-out.md#applying-a-ruling). Record exact
matches only in the subsystem's coverage summary. Keep ambiguous cases visible.
Recheck Step 3 per subsystem after adjudication. If all its candidates were
dismissed, check the evaluator's suggested failure mechanism against the traces.
Send uncovered paths back for source review without supplying the rulings.
Challenge and adjudicate new candidates before counting them.

For each reviewer with surviving findings, check the share of those findings
at medium confidence. Above 60%, flag the area for possible targeted follow-up.

## Step 6: Triage confirmed findings

Classify using `.claude/docs/finding-taxonomy.md` for severity and categories.
Additionally tag each confirmed finding:
- **bug** — incorrect behavior, provably wrong
- **api-issue** — public API returns surprising/incorrect values
- **validation-gap** — input accepted when it shouldn't be
- **robustness** — works but fragile, could break with minor changes
- **cosmetic** — dead code, wasteful patterns, poor diagnostics

## Step 7: Report

Reconcile the coverage table with the Step 1 inventory. Check the reviewer
and evaluator checkpoints and required follow-up for every row. Use `complete`
only when every file is covered and every row is finished. Otherwise name
the gaps, preserve partial results and update the status line in place to
`incomplete` or `blocked` as applicable.

After the [report header](../../docs/audit-output.md#run-status-and-checkpoints), use this body.

```
# Adversarial Review: Caffeine Source Code

[N] of [T] subsystems reviewed, covering [M] of [F] source files (~K lines).
Findings consolidated, deduplicated, and triaged by severity.

## Likely Bugs
...

## API/Behavioral Issues
...

## Robustness/Validation Gaps
...

## Design/Maintenance Concerns
...

## Coverage by subsystem
| Subsystem | Files | Reviewer checkpoint | Evaluator checkpoint | Follow-up and gaps |
|---|---|---|---|---|

[For each subsystem, record the paths and interleavings checked, design guidance
visible to the reviewer or evaluator and when it arrived, and exact matches with reasons.]

## Summary
[N] likely bugs, [M] API issues, [K] validation gaps, [J] concerns.
[N] evaluator challenges received across [M] reviewers.
```
