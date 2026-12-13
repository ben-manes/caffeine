---
name: review-change
description: Review uncommitted changes, staged changes, a branch or a revision range with three parallel reviewers and triage
argument-hint: "[--staged | branch | revision range] (default: all uncommitted changes)"
context: fork
disable-model-invocation: true
allowed-tools: Read, Grep, Glob, Bash, Write, Agent, WebSearch, WebFetch, AskUserQuestion
---

Review code changes using three parallel specialized reviewers, then triage
and deduplicate findings.

## Input

$ARGUMENTS

## Step 1: Gather the diff

From the repository root, select one scope. Keep the index and working tree unchanged.

| Input | Changes to review |
|---|---|
| No argument | All three parts below, labeled staged, unstaged and untracked |
| `--staged` | Only `git diff --cached --` |
| Branch | `git diff "master...$branch" --` from the merge base with `master` |
| Revision range | `git diff --end-of-options "$range" --` preserving the supplied `..` or `...` |

Use the supplied branch or range as a single quoted argument. For an explicit diff or pull
request, review just that diff. Keep local changes out of branch and range reviews.

For the default review, capture all three parts. An unstaged edit can undo a staged one,
leaving an empty diff against HEAD even though the next commit would change the file.

```bash
set -eo pipefail
git diff --cached --src-prefix=HEAD/ --dst-prefix=index/ --
git diff --src-prefix=index/ --dst-prefix=worktree/ --

# Non-ignored untracked files, including names containing whitespace
git ls-files --others --exclude-standard -z |
  while IFS= read -r -d '' file; do
    if [[ ! -L "$file" && ( ! -f "$file" || ! -r "$file" ) ]]; then
      printf 'Cannot review %q\n' "$file" >&2
      exit 2
    fi
    git diff --no-index -- /dev/null "./$file" || [ "$?" -eq 1 ] || exit 2
  done
```

For `--no-index`, exit 1 normally means a difference, but a missing file can also return 1.
Check diagnostics and account for every listed file. Report any failed command or missing
patch as a coverage gap. Say "No changes to review" and stop only if the selected scope
is empty and all checks succeeded.

## Step 2: Size the review before dispatch

If the combined diff exceeds about 3,000 lines, warn and offer to split it by file group
before launching reviewers. Keep related files and all versions of each file together.
For each group run Steps 3 and 4, then reconcile cross-group issues and report once in Step 5.

## Step 3: Launch three parallel review subagents

Give all three reviewers the same captured diff and scope. Launch them simultaneously.
When checking surrounding code, use the version under review (for example,
`git show ":$file"` for the index or `git show "$tip:$file"` for a branch or range tip).
Distinguish issues present only in the index from those present in the working tree.

### Layer 1: Independent Concurrency Reviewer

Give this reviewer the diff without design notes or other reviewers' conclusions.

Prompt:
```
Review the diff for Java concurrency issues. Use only the diff as evidence.
Leave design lookups and adjudication to the other layers and triage.
Project guidance may load automatically. Do not use it to dismiss a candidate.

1. For every shared mutable field touched: is the access mode sufficient?
2. For every lock acquisition: is the ordering safe? Can it deadlock?
3. For every state transition: is it atomic? Can it be observed partially?
4. For every callback/listener invocation: what locks are held?
5. For every exception path: is cleanup complete?

Return a JSON object. In "context", name any design guidance supplied automatically
or by required reads and when it arrived. Use "unknown" for uncertain timing.
Use an empty context array if none was observed. For a clean diff, return an
empty findings array and still include context.

{
  "context": [{"source": "file or instruction", "when": "when it became visible"}],
  "findings": [{"location": "file:line", "issue": "description", "severity": "critical|high|medium|low", "evidence": "the specific code pattern"}]
}

THE DIFF:
<diff content>
```

### Layer 2: Design-Aware Reviewer

Spawn a subagent WITH project read access. It reads the design docs first.

Prompt:
```
You are reviewing a code change to the Caffeine cache library. Before reviewing,
read these files to understand intentional design decisions:
- .claude/docs/design-decisions.md
- .claude/docs/synchronization.md
- .claude/rules/design-decisions.md
- .claude/docs/ruled-out.md (Applying a ruling, Standing principles and the relevant module)
If the diff touches jcache/, also read .claude/rules/jcache-adapter.md and the
divergence catalogue in .claude/docs/jsr107-conformance.md; guava/ →
.claude/rules/guava-adapter.md; simulator/ → .claude/rules/simulator.md;
examples/ → verify third-party API usage against the upstream contract.

Now review this diff. For each change:
1. Is it consistent with the documented invariants?
2. Does it maintain the lock ordering (evictionLock → CHM bin → synchronized(node))?
3. Does it preserve weight accounting convergence?
4. Does it preserve node lifecycle monotonicity (alive → retired → dead)?
5. Are VarHandle access modes correct for the fields touched?
6. If it touches callback invocation points, are they at the documented positions?

Leave filtering to triage. For a suspicious change that appears intentional,
return a design match with the specific ruling and why it covers this behavior.
Include the conditions behind a measured claim. Report partial matches and
unsupported premises as findings, identifying what the ruling leaves open.

Return both arrays, using [] for either that has no entries.

{
  "findings": [{
    "location": "file:line", "issue": "trigger and consequence",
    "severity": "critical|high|medium|low", "evidence": "code path and remaining concern",
    "design_ref": "relevant invariant or partial ruling, if any"
  }],
  "design_matches": [{
    "location": "file:line", "behavior": "trigger, mechanism and consequence",
    "design_ref": "file and section", "reason": "why the ruling covers this path and configuration"
  }]
}

THE DIFF:
<diff content>
```

### Layer 3: Regression Pattern Matcher

Spawn a subagent WITH project read access. It reads historical bug patterns.

Prompt:
```
You are checking whether a code change resembles historical bug patterns in
the Caffeine cache. Read these first:
- .claude/docs/design-decisions.md (the "References" section about keyReference visibility)

Then check the diff against these known bug patterns:

1. REFRESH + EXPIRATION RACE: Does the change touch refresh or expiration paths?
   Could it allow a dead key to be passed to a loader, or a refresh to prevent
   expiration indefinitely?

2. VALUE REFERENCE VISIBILITY: Does the change modify how weak/soft values are
   published? Is setRelease + storeStoreFence used (not just setRelease)?

3. ASYNC COMPLETION RACE: Does the change touch async value handling? Could a
   future complete between a check and an action?

4. WRITE BUFFER TASK LOSS: Does the change modify afterWrite or task creation?
   Could a task be lost without the inline fallback firing?

5. NOTIFICATION ORDERING: Does the change move notifyEviction or notifyRemoval
   relative to user code? notifyEviction MUST be before user code.

6. WEIGHT ACCOUNTING: Does the change modify weight tracking? Does it preserve
   the telescoping sum property?

7. BUILD CACHE RELOCATABILITY: Does the change add inputs.files() without
   .withPathSensitivity(PathSensitivity.RELATIVE)?

8. OBLIGATION PAIRING (jcache): Does the change publish events via the
   EventDispatcher? Every publishing thread must drain via awaitSynchronous()/
   ignoreSynchronous() or use the Quietly variants — otherwise pending
   synchronous-listener futures accumulate in the ThreadLocal.

For each match, explain which historical bug it resembles and why.

Output findings as a JSON array:
[{"location": "file:line", "issue": "description", "severity": "critical|high|medium|low", "historical_bug": "issue number or description of the original bug"}]

Return [] if no patterns match.

THE DIFF:
<diff content>
```

## Step 4: Triage

Combine the `findings` arrays from Layers 1 and 2 with Layer 3's array. Carry Layer 1's
`context` into the report even for chunks with no findings. Layer 2's `design_matches`
are evidence for triage. Neither context nor a design match counts as a finding or
as another reviewer agreeing. Silence from any layer is inconclusive.

1. **Deduplicate** claims about the same mechanism and consequence. Keep the most
   specific location, combine evidence and record which layers agree. Separate claims
   when the trigger, configuration or revision changes the outcome, even at the same line.

2. **Check design matches** against the reviewed revision, contract and cited ruling.
   Apply [the ruling criteria](../../docs/ruled-out.md#applying-a-ruling) to each
   candidate from any layer. Filter only when the reason covers the mechanism,
   consequence, trigger, call site and configuration. Record the location, ruling and
   reason in one line under Filtered. Keep any uncovered part for investigation.
   A measurement supports only the conditions tested. If the premise is weak, the
   evidence conflicts or the reference is missing, investigate before deciding.
   Check standalone design matches too. A verified match with no corresponding
   finding adds nothing to the counts. If the ruling leaves a concrete concern
   unanswered, include that concern as a candidate even if no other layer raised it.

3. **Classify** each surviving finding:
   - **patch** — real issue, fixable in this change
   - **defer** — real issue but pre-existing, not introduced by this change
   - **escalated** — unresolved after review, with the evidence or test still needed
   - **reject** — noise, false positive, or handled elsewhere

4. **Track dispositions** once per distinct claim across all chunks. Explain rejections
   and any disagreement that affected the decision. The five counts, including filtered
   claims, must sum to the candidate total.

5. **Rank** patches by: critical > high > medium > low, then by layer agreement count.

## Step 5: Report

Present findings grouped by classification:

```
══════════════════════════════════════════════════════════
REVIEW: [N] candidates ([M] patch, [K] defer, [E] escalated, [J] rejected, [F] filtered)
Scope: [parts or revisions reviewed, including any coverage gaps]
Layer 1 context: [design guidance and timing, or none observed]
══════════════════════════════════════════════════════════

## Patch (actionable in this change)
#1 [critical] [concurrency+design] file:line — description
   Source: concurrency + design (2 layers agree)
   Evidence: ...
   Historical: ... (if regression match)

## Defer (pre-existing, not from this change)
...

## Escalated
- [location] — [unresolved consequence and evidence still needed]

## Rejected ([J] findings classified as noise)
- [location] — [reason for rejection and any disagreement]
- ...

## Filtered (explained by design docs)
- [location] — [ruling file and section] — [why it covers this case]
══════════════════════════════════════════════════════════
```

If no findings survive, still report the counts and reasons. Call out any
coverage gaps or escalations before drawing a conclusion.
