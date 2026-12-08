---
name: audit-test-efficacy
description: Audit whether tests can fail on the behavior they claim, with an ablation and a control behind every blind-test finding
argument-hint: "[test path, class, or git range; default: every project-owned test]"
context: fork
agent: auditor
disable-model-invocation: true
---

Find tests that cannot fail on what they claim. A test claims a behavior through its name, its
comment and its assertions; it is blind when that behavior can break and the test still passes.
A blind test is counted as coverage and can be cited as a pin: `.claude/docs` name tests as the
reason a rule holds, and audits close findings on those citations. `/audit-coverage-gaps` owns
behaviors no test claims and PIT owns whether the suite kills a mutant; this lens owns whether
each test does what it says.

Scope: `$ARGUMENTS` (a path, a test class, or a git range), otherwise every project-owned test,
fixture and oracle. A test goes blind when the code under it changes as often as when the test
does: a guard moves, a later fix makes the branch unreachable, the setup stops reaching the state.
A scope of recently changed tests misses those, so the default is the full suite (about 3,700
methods), worth repeating as models improve. Split it into batches of about 200 methods by class,
keeping a class and its sibling together, and give each batch its own reviewer; merge their
findings into the one report. External suites are out of scope: googleTest, apacheTest,
eclipseTest, jctoolsTest, jsr166Test, openjdkTest, guava's compatibilityTest and jcache's tckTest.

**Report-only, with private trees.** Ablations and runs happen in git worktrees this run creates
at HEAD under `.local/experiments/test-efficacy-<date>/`, one per reviewer, never in the shared
tree (the auditor's *Evidence Boundaries*). Keep every ablation and proposed test as a patch
there, describe each in the report, and remove the worktrees before finishing.

## Read first

- `.claude/rules/testing.md` §*A test must be able to fail*: its list of causes is the starting
  checklist. Then `.claude/docs/testing.md`.
- `CacheValidationInterceptor` in `caffeine/src/testFixtures`. Every `@CacheSpec` test, and any
  test taking a cache argument, is followed by `isValid()` (the deep oracle in
  `LocalCacheSubject`), the executor failure check, and the `@CheckNoStats`, `@CheckNoEvictions`
  and `@CheckMaxLogLevel` checks when annotated. A body without an assertion can be pinned by
  these, so read what they check before calling a test blind, and confirm they reach the cache
  shape the test builds: the deep `isValid()` once did nothing for async loading caches and for
  the synchronous views of async caches, which blinded every test that relied on it there.
- `CacheSpec`'s defaults. An unset dimension sweeps its whole default set, and `CacheGenerator`
  and `CacheProvider` drop cells. Work out which cells run and which branch each takes.
- The production code each test exercises. Judge the test against the code, not its name.
- Outside the core, the module's rule file. Read `design-decisions.md` and `ruled-out.md` only at
  Phase 1.5.

## Method

For each test name the claim, the trigger (setup and matrix) and the oracle (assertions plus
interceptor checks), then ask: if the claimed behavior broke in the cells meant to cover it, which
line would fail? A test with no such line is a candidate.

Mechanical checks per file: `assertThrows` lambdas with more than one call that can throw the
asserted type; assertions behind `if`; a loop holding the only assertion; `Thread.sleep`; a
`catch` that swallows `AssertionError` or `Throwable`; threads and futures whose failure is never
joined; waits with no bound; a `cleanUp()` or a read before an assertion on a maintenance effect;
test methods that are `private`, `static` or non-void, or shaped like tests but unannotated.

Two causes need the matrix rather than the body: an assertion that holds only in cells the claim
does not need (the populated cells pass and the empty ones check nothing, or the reverse), and a
shared fixture or oracle that is blind for one cache shape, which blinds every test using it.

Check every `.claude/` document that cites a test in scope as a pin: the cited test must fail
under the regression the document says it pins. Ablate the rule the document names, not the test's
own claim, since a test sound for its own claim can be cited for a rule it never reaches. A
`.claude/` document given as the scope means every test it cites.

## Categories

- **A, not useful.** `A1` duplicate: the same trigger and oracle as a named test, including a copy
  that differs only in a dimension its matrix already sweeps. `A2` dead: it never runs or never
  reaches its body. `A3` third-party only: no Caffeine code on the path it pins. `A4` cannot fail:
  neither its assertions nor the interceptor can observe a failure of what it calls. A white-box
  test of an internal branch is not A, since the project targets full line and branch coverage.
- **B, does not verify its claim**, in every cell (`B-all`) or in the cells meant to cover it
  (`B-some`).
- **C, improvement.** One change in the file's idiom that lets the test detect a defect class it
  misses (a negative pair, `inOrder()`, an exact count, the value and not only the size), removes a
  real cost (a matrix dimension the test ignores, a wall-clock sleep, a GC dependency that can be
  deterministic), or fixes a name or comment that describes something the test does not do. Not C:
  style, a rewrite into another testing style, a test of a behavior the test does not claim, or a
  check the code means to be lossy (statistics, the read buffer, the sketch).

Compare siblings when one is in scope (`AsMapTest`/`AsyncAsMapTest`, `CacheTest`/`AsyncCacheTest`,
`LoadingCacheTest`/`AsyncLoadingCacheTest`, `ExpireAfterAccessTest`/`ExpireAfterWriteTest`): a test
weaker than its counterpart is a C finding.

## Evidence

Every B and A4 finding carries an ablation, a claim run and a control:
- **The ablation** breaks the claimed behavior in a `src/main` file: delete the guard, reorder the
  write, drop the notification. Before running, check that `git diff -- '*/src/main/*'` in the
  worktree is not empty; an ablation that changes nothing makes the claim run vacuous.
- **The claim run**: the target test passes under the ablation in the cells meant to cover it.
  Report the run counts.
- **The control**: another test, or the proposed version of this one, fails under the same
  ablation, so the ablation is known to break something observable. A proposed test must fail, not
  hang, so bound its waits.

Run single test methods, narrowed with `-P` flags where the matrix is large; a method sweeping its
matrix is fine, a whole `@CacheSpec` class or the suite is not. One Gradle build at a time in the
worktree. The `frayTest` task runs only `@FrayTest`-tagged methods. Shorten a fuzzer's run with
`-PfuzzDuration=30s` rather than by editing its `maxDuration`.

## Severity

Price what the suite loses, under the category `test-efficacy`:
- **high**: the claimed behavior can regress with no test failing, a shared oracle defect blinds
  many tests, or the test hangs the build instead of failing.
- **medium**: the test cannot fail on its claim but another test catches the regression, only some
  cells are blind, or a `.claude/` document cites it as a pin.
- **low**: a strengthening where coverage exists, a duplicate, a cost, or wording.

In the auditor's output contract, the location is the test method, the invariant is the behavior
the test claims, the evidence is the ablation with its claim run and control, and the
verification is the proposed change in the file's idiom with its result under the ablation.
