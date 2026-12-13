---
name: audit-state-machine
description: Audit explicit state machines (drain status, node lifecycle, async-value lifecycle) for illegal or missed transitions, model-checking those with a kept TLA+ spec
argument-hint: "[drain | node | async; default: all three]"
context: fork
agent: auditor
disable-model-invocation: true
---

Audit Caffeine's in-process cache state machines for **illegal transitions**, **missed
transitions** (lost wakeups), and **ABA across transitions**. The snapshot audits
trace fields and methods one at a time; this one builds the full transition table
for each machine and asks whether every reachable interleaving keeps the machine
legal. A missed transition wedges the cache (work buffered, never drained); an
illegal transition resurrects a dead node or strands a future.

Scope: `$ARGUMENTS` names one machine (`drain`, `node` or `async`), otherwise all three.

Trace the selected machines and the callers, callbacks, and maintenance tasks that can change
them. Source analysis, local Java regression and concurrency tests, and TLA+ models check
maintenance progress, node lifecycle, weight accounting, and async completion and expiration.
Test harnesses and model counterexamples provide diagnostic evidence for these cache properties
under the recorded configurations and bounds.

When auditing all three machines, start with Machine 1. A full write buffer makes
`afterWrite` run maintenance inline. The writer can restore `IDLE` while an earlier
drain task is still queued. Check that `evictionLock` serializes maintenance and
identify who drains pending work when a task defers to a lock waiter.

## Machine 1: Drain status (priority)

States: `IDLE`, `REQUIRED`, `PROCESSING_TO_IDLE`, `PROCESSING_TO_REQUIRED`.
Transition sites: `afterWrite`, `scheduleAfterWrite`, `scheduleDrainBuffers`,
`maintenance` and the budget re-arms inside its cycle, `rescheduleCleanUpIfIncomplete`,
`performCleanUp`, and `clear`, which resets a pending status and runs no maintenance under its lock.
`PerformCleanupTask.run` writes no status but decides who drives the exit: a copy returns when
another thread waits for the eviction lock. Access via
`drainStatusOpaque`/`drainStatusAcquire`, `casDrainStatus`,
`setDrainStatusOpaque`/`setDrainStatusRelease`.

Build the table: for each (state, event) pair — a write arrives, a read arrives,
maintenance starts/ends, the pacer fires, the executor rejects, the buffer-full
inline-assist path runs — what is the next state and who drives it? Then attack:

1. **Lost wakeup**: can the machine settle in `IDLE` while work remains buffered? Trace
   the maintenance-exit CAS (`PROCESSING_TO_IDLE → IDLE`) against a concurrent
   `scheduleAfterWrite` that observed `PROCESSING_TO_IDLE` and CAS'd it to
   `PROCESSING_TO_REQUIRED`. Which write loses, and does the fallback
   (`setDrainStatusOpaque(REQUIRED)`) re-arm it?
2. **Double schedule**: can two threads both schedule maintenance for the same epoch,
   or the inline-assist path run concurrently with an executor-scheduled drain?
3. **Opaque vs CAS staleness**: reads are opaque, transitions are CAS/release. For every
   decision that gates *scheduling*, can the opaque read be stale in a way that drops a
   reschedule? Verify the `PROCESSING_TO_IDLE → PROCESSING_TO_REQUIRED` CAS and the
   maintenance-exit re-check close the window on all paths.
4. **Pacer coupling**: `rescheduleCleanUpIfIncomplete` gates on `REQUIRED &&
   !pacer.isScheduled()`. Can `REQUIRED` coexist with no scheduled pacer and no in-flight
   maintenance — i.e. the cache wedged until the next user operation happens to drive it?

[specs/DrainMachine.tla](specs/DrainMachine.tla) models this machine under sequential
consistency: the write buffer's claim-then-publish offer, the eviction lock's wait set, queued
copies of the maintenance task, `cleanUp`, `clear` and a read that nudges. It cannot reach the
weak-memory strand, the pacer arm, a rejecting or same-thread executor, reentrant maintenance or a
throw inside a cycle, so attacks 3 and 4 are still settled by reading and by the tools under
*Output*. A new taker of the eviction lock, or a change to what a copy defers to, needs an action
there before its checks mean anything.

## Machine 2: Node lifecycle

States: alive → retired → dead. Strictly unidirectional. Sites: `makeDead`, the retire
paths, generated `isAlive`/`isRetired`/`isDead`, eviction cancellation in `evictEntry`, and
reuse of expired-but-alive nodes in `remap`/compute.

1. Can any path move `dead → retired`, `dead → alive`, or `retired → alive`?
   `evictEntry`'s `resurrect` flag declines eviction before retirement. `remap`/compute may
   reuse an expired-but-alive node under `synchronized(node)`; neither permits reversing
   a retired or dead state.
2. On every exception or early-return in the compute and eviction paths, does the node
   land in a legal terminal state — never stuck `retired` with no one left to finish
   `makeDead`?
3. Is weight / region accounting applied exactly once per transition — not twice on a
   retried path, not zero on an exception path?

## Machine 3: Async-value lifecycle

The cache dates an async entry's node in a step apart from its future's completion:

| State | Future | Timestamps |
|---|---|---|
| in flight | incomplete | `now + ASYNC_EXPIRY` |
| failed | done exceptionally or with null | the sentinel, until the entry is removed |
| ready, not finalized | done with a value | the sentinel, until the cache finalizes it |
| finalized | done with a value | real |

`handleCompletion`'s quiet replace finalizes a load or put, and `fillProxies` a `getAll` proxy
that its caller completed early, which stays ready but not finalized for the whole bulk load.
Dependents run newest first, so a stage that a caller chained onto the future runs before the
cache's handler, and maintenance it triggers sees the third state. The read paths leave the
access time's sentinel to the finalization (`setAccessTimeOnRead`), as `tryExpireAfterRead` does
for the variable time. When they did not, a read in the third state let `expireAfterAccess` expire
the entry before finalization, and the finalizing replace took its `garbage` exit. Sites:
`isComputingAsync` (`!Async.isReady`), `ASYNC_EXPIRY` and the `MAXIMUM_EXPIRY` tests of a
timestamp, `refreshes()`, the refresh bit in `writeTime` (`& 1L`).
[specs/AsyncExpiry.tla](specs/AsyncExpiry.tla) models the expiration scans over these states.

1. Can an entry be treated as both computing-async and expired/evicted in a way that
   strands the future or the `ASYNC_EXPIRY` timestamp? (Historical: timestamp stuck
   after executor rejection.)
2. The refresh-in-progress bit in `writeTime` and the `refreshes()` map: can they
   disagree — bit set but map entry gone, or vice versa — so a refresh is double-started
   or never cleared?
3. In a ready entry that is not finalized, `isComputingAsync` reports the load done while the
   timestamps still hold the sentinel. For each site that tests only one of them, can it stop,
   skip, expire or schedule wrongly on such an entry? (#2035: both expiration scans stopped at
   one, leaving the expired entries behind it resident and unnotified.)

## Model checking

A machine with a spec in [specs/](specs/) is also checked with TLC, the TLA+ model checker.
Run TLC and edit specs in the [private tree](../../docs/audit-output.md#proposed-changes).
If the machine lacks a spec and reading cannot settle an interleaving question, write one
in TLA+ or PlusCal with an action per method it models. TLC checks the model against its
stated bounds.

- **Recheck the spec against the code first.** Read each method that an action names and update
  any action that no longer matches. A spec that has drifted from the code proves nothing.
- **Run the controls before the checks.** A known bug is a constant that restores the code
  before its fix, and its config must still produce a counterexample. If a control passes, the
  spec or its bounds no longer reach that bug, so fix that before trusting a passing check.
- **Take the bounds from the code where it sets them**, and widen the others (keys, the clock)
  until the verdict stops changing.
- **A counterexample is a lead.** Reproduce it in Java with Fray, Lincheck or a unit test before
  reporting it, then add the bug as a control.
- **Save proposed spec changes** as a patch under `.local/`, including a config per check
  and per control and a header naming the model, omissions and bounds. Link the patch
  from the report for triage.

TLC is `tla2tools.jar` from a [tlaplus/tlaplus release](https://github.com/tlaplus/tlaplus/releases)
(1.8.0 or later). From the private tree, use the assigned workspace for TLC's working files:

```sh
S=.claude/skills/audit-state-machine/specs
java -XX:+UseParallelGC -cp tla2tools.jar tlc2.TLC -workers auto -noGenerateSpecTE \
  -metadir "${W:?}/states" \
  -config "$S/AsyncExpiry-write-2035.cfg" "$S/AsyncExpiry.tla"
```

## Output

For each finding: the interleaving (thread-by-thread), the illegal or missed
transition, the observable consequence (wedged cache, lost notification, stranded
future, resurrected dead node), and a Verification. Verify each interleaving is
JMM-legal, not merely sequentially consistent. If a transition cannot be resolved
statically, ESCALATE with a skeleton for the tool that `.claude/docs/testing.md` §*Choosing the
Dynamic Tool* selects. Fray explores the drain machine's sync-point interleavings but only
sequentially consistent ones. A store-buffering hypothesis needs jcstress, for example the
writer's publish-then-read of the status against the maintainer's store-then-drain.
