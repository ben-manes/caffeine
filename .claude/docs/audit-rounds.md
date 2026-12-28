# Audit Rounds

Read when starting or triaging a batch `/audit-*` round.

Complete the audit batch before repairs. Keep [proposed changes](audit-output.md#proposed-changes)
under `.local/` until triage selects them for application. Use the
[consolidated queue format](audit-output.md#consolidated-queue), verify no claims or counterarguments
were dropped, then work one item at a time and revisit coverage affected by fixes. Keep the tracker
current across sessions. A full cycle has typically taken 2–3 weeks.

**Serialize audits sharing a quota pool.** Quota exhaustion interrupts an audit. The runner
serializes Claude lanes and runs Codex alongside them on its separate quota. Each run has
its own workspace. Budget roughly half a weekly quota for an eight-reviewer
`/audit-adversarial` run with evaluator challenges. Order the batch by expected value so an early cutoff
still banks the most bugs.

A blocked audit stays on hold while the lane continues with the remaining independent
audits. The runner exits unsuccessfully if any selected audit remains blocked. A new
invocation preserves those holds. Check `--status`, the attempt logs and
[workstream records](audit-output.md#workstream-records) and follow the
[interruption rules](audit-output.md#interruption-and-recovery) for each blocked operation.

**Prefer a second model on a skill over a third model repeating it.** Prior paired runs produced
model-unique findings, including their most severe claims. The preferred order is:
`subsystem-safety`, `liveness`, `feature-interaction`, `jcache-conformance`,
`sibling-divergence`. `build-ci` and `serialization` are the least worth it.

**Two audits are opt-in.** Run `/audit-jdk-seam` for an occasional JDK source review.
For compiler measurements on a quiet host, use
`.github/scripts/run-audits.sh --skills audit-jit --no-consolidate`. Selecting `audit-jit`
serializes the lanes for that entire invocation, including any other selected skills.
Separate runner processes and unrelated builds can still interfere. Invoke `/audit-jit`
directly to specify a JDK, workload or budget.

**Down-weight, but do not skip:** re-entrancy (a full pass has closed at zero, and callback
re-entrancy warnings are not wanted, which removes the remedy from most of what it finds);
simulator periphery (a testing tool — its bugs mislead benchmarks, they do not harm users);
and the formal-shape lenses (jmm, linearizability, arithmetic, correctness-proof,
map-contract), which are cheap to run but have gone several passes without a core defect.

**A report row is a claim, not a confirmed defect.** An earlier sweep reported 186 claims, 26 after
source review, and 7 after standing rulings; even high-rated claims were rejected. An external
scan's labels follow its threat model rather than value: of the second scan's 45 rows, the 22 it
rated as security led to 3 fixes, and the 23 it filed as not security or as follow-ups led to 9.
Those historical counts do not establish a rejection target or release confidence. Check the
contract and matching module rulings first. Keep [exact matches](ruled-out.md#applying-a-ruling)
as coverage evidence outside pending triage. Where a ruling rests on an observation (a trial
count, a measured rate, an untested bound), re-run it at [the refutation
bar](finding-taxonomy.md#a-refutation-must-be-able-to-detect-the-defect) before closing on it, since
every model that rediscovers the mechanism meets the same observation. Use a focused reproduction
for a behavior repair; a source/contract proof can settle a documentation correction or no-code
disposition. Preserve the trigger, controls, counterarguments, and evidence limits.

**Re-run the recorded observations once per full round.** Grep `ruled-out.md`, both
design-decisions files and the module rule files for counts, rates and bounds, and re-run each at
the refutation bar, as `/audit-jdk-seam` Step 4 does for JDK premises. A premise that fails
reopens its ruling. An external scan that did this overturned five recorded premises in one pass.

**Record a ruling's principle after triage.** A scan reads these documents at its scan commit
and re-raises whatever they do not yet say, so a ruling recorded only as its own row's entry is
met again in the next report. Most of the 26 rows the second scan's triage accepted rather than
fixed turned on rulings made during that triage; their principles are in `ruled-out.md`'s
*Standing principles*.

**Review a batch of repairs before pushing it.** A repair is new code in an area just shown to
hide defects: six of the seventeen real defects in that scan's report came from our own recent
changes, four of them hardening fixes. Run the built-in `/code-review max` over the range. Over the
seventeen repairs that followed the scan it found five regressions in four commits that targeted
tests and maintainer review had passed, because its verifiers reproduced candidates against the
builds before and after.

**A queue's repairs can be worked in parallel when quota allows.** Most of the unit-test review's
198 items were worked in one day by four agents, each with its own sections and git worktree. The
harness creates an `isolation: "worktree"` worktree from `master`, so each agent first resets it
to the working branch. Keep one Gradle build per checkout. A claim check applies its saved ablation
and stops if no `src/main` file changed: a saved patch had been overwritten with a fixture patch,
which made one check vacuous. A new test must fail, not hang, under its ablation; one hung an
agent's run for 80 minutes. The coordinator cherry-picks each agent's commits in its log order,
gates the push on `analyze.sh` over the integrated tip (a compile-only gate let a SpotBugs finding
reach CI), and pushes only after the running Build finishes, since a push cancels it. An agent that
stops at its turn limit resumes with its state intact when sent a message.

**Use `general-purpose`, not `auditor`, for verification, triage, and consolidation passes**
over existing reports. The auditor carries a mandatory-report-write gate (`SubagentStop`) that
will pick a canonical filename and overwrite the source report you are consolidating from. If
you must use it for reuse, assign it an explicit `-verification` path.
